// Behavioral regression for mpv patch 0261, built by test_sub_redecode.sh.
//
// What must hold:
//   - a redecode hands the decoder every line that still shows, in order, also
//     one that several others have started after, and those that are to come;
//   - a line that has ended goes when a later one is the current one;
//   - a line stays over seeks that do not read it again, once, unless seeks clear
//     the track (--sub-clear-on-seek);
//   - a file decoded ahead of time is decoded as a whole again;
//   - an image is dropped once the next one shows;
//   - each packet is freed once;
//   - while paused, an image is read also if a render has the decoder: nothing
//     would read it later (patch 0267). While playing the read doesn't wait.
#include <limits.h>
#include <math.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef int mp_mutex;
#define mp_mutex_lock(m) ((void)(m))
#define mp_mutex_unlock(m) ((void)(m))
#define talloc_free(p) _Generic((p), struct demux_packet *: release, default: free)((void *)(p))
#define TA_FREEP(p) do { release(*(p)); *(p) = NULL; } while (0)
#define MP_TARRAY_APPEND(ctx, a, n, v) \
    do { (a) = realloc(a, ((n) + 1) * sizeof(*(a))); (a)[(n)++] = (v); } while (0)
#define MP_TARRAY_REMOVE_AT(a, n, at) \
    do { memmove(&(a)[at], &(a)[(at) + 1], ((n) - (at) - 1) * sizeof(*(a))); (n)--; } while (0)

#define MP_NOPTS_VALUE (-0x1p+63)

struct demux_packet {
    double pts, sub_duration; int animated; char name; double duration, start;
    unsigned char *buffer; size_t len;
};
struct sd;
struct sd_functions {
    bool accept_packets_in_advance;
    void (*decode)(struct sd *sd, struct demux_packet *pkt);
    bool (*accepts_packet)(struct sd *sd, double pts);
    void (*reset)(struct sd *sd);
};
struct sd { const struct sd_functions *driver; bool preload_ok; };
struct mp_subtitle_shared_opts { double sub_delay[2]; };
struct mp_subtitle_opts { bool sub_clear_on_seek; };
struct dec_sub {
    mp_mutex lock;
    struct sd *sd;
    struct mp_subtitle_shared_opts *shared_opts;
    struct mp_subtitle_opts *opts;
    int order;
    void *packet_pool;
    struct demux_packet **cached_pkts;
    int cached_pkt_pos, num_cached_pkts;
    struct demux_packet **shown_pkts;
    int num_shown_pkts;
    bool rendering, preload_attempted, sub_visible;
    struct demux_packet *new_segment;
    double last_vo_pts, last_pkt_pts;
    int first_pending_pkt, num_pending_pkts;
    void *recorder_sink, *sh;
    // Of patch 0011, where the series has it.
    void *demuxer;
    double read_horizon;
    bool demux_eof;
};
struct demux_reader_state { bool eof; struct { double end; } ts_info; };

static int live;
static void release(void *pkt)
{
    live -= !!pkt;
    free(pkt);
}
static void demux_packet_pool_push(void *pool, struct demux_packet *pkt)
{
    (void)pool;
    release(pkt);
}
static void wait_render_done(struct dec_sub *sub) { sub->rendering = false; }

static double pts_to_subtitle(struct dec_sub *sub, double pts) { return pts; }
static void update_segment(struct dec_sub *sub) {}
static bool is_new_segment(struct dec_sub *sub, struct demux_packet *p) { return false; }
static struct demux_packet *demux_copy_packet(void *pool, struct demux_packet *p) { return p; }
static void mp_recorder_feed_packet(void *sink, struct demux_packet *p) {}
static int demux_read_packet_async_until(void *sh, double min_pts, struct demux_packet **pkt);
static void demux_get_reader_state(void *demuxer, struct demux_reader_state *st) { *st = (struct demux_reader_state){0}; }

struct mp_dispatch_queue;
static struct mp_dispatch_queue *mp_dispatch_create(void *parent) { return NULL; }
static void mp_dispatch_queue_process(struct mp_dispatch_queue *q, double timeout) {}
static void demux_set_stream_wakeup_cb(void *sh, void *cb, void *ctx) {}
static void wakeup_demux(void *ctx) {}
static int demux_read_packet_async(void *sh, struct demux_packet **pkt);

#include "sub_redecode.inc"

static char decoded[64];
static void decode(struct sd *sd, struct demux_packet *pkt)
{
    (void)sd;
    pkt->sub_duration = pkt->duration; // as sd_ass.c does
    if (!strchr(decoded, pkt->name)) // a line it has is ignored
        strncat(decoded, &pkt->name, 1);
}

static const struct demux_packet *next_line;
static int left;
static int demux_read_packet_async_until(void *sh, double min_pts, struct demux_packet **pkt)
{
    if (!left)
        return -1;
    *pkt = malloc(sizeof(**pkt));
    **pkt = *next_line++;
    (*pkt)->duration = (*pkt)->sub_duration;
    (*pkt)->sub_duration = -1; // as demux/packet.c makes it
    live++;
    left--;
    return 1;
}

static int demux_read_packet_async(void *sh, struct demux_packet **pkt)
{
    return demux_read_packet_async_until(sh, 0, pkt);
}

static int failures;

static const struct demux_packet overlap[] = {
    {0.5, 8.5, 0, 'A'}, {1.0, 0.5, 0, 'D'}, {1.2, 6.8, 0, 'B'}, {1.8, 5.2, 0, 'C'},
    {12, 1, 0, 'E'},
};

static void read_from(struct dec_sub *sub, int first, double now)
{
    next_line = overlap + first;
    left = 5 - first;
    for (int n = 0; n < 6; n++) {
        bool read, updated;
        sub_read_packets(sub, now, true, &read, &updated);
    }
}

static void expect(const char *what, const char *want)
{
    if (strcmp(decoded, want)) {
        printf("FAIL: %s: decoded %s, want %s\n", what, decoded, want);
        failures++;
    }
    decoded[0] = 0;
}

static void finish(struct dec_sub *sub)
{
    decoded[0] = 0;
    destroy_cached_pkts(sub);
    destroy_shown_pkts(sub);
    if (live) {
        printf("FAIL: %d packets left\n", live);
        failures++;
    }
    live = 0;
    free(sub->cached_pkts);
    free(sub->shown_pkts);
}

// A seek in the demuxer cache reads only the last line before its target again.
static void check_seek(bool text, bool clear, const char *want)
{
    struct sd_functions driver = {text, decode};
    struct sd sd = {&driver, true};
    struct mp_subtitle_shared_opts shared = {{0}};
    struct mp_subtitle_opts opts = {clear};
    struct dec_sub sub = {.sd = &sd, .shared_opts = &shared, .opts = &opts};
    read_from(&sub, 0, 5);
    for (int n = 0; n < 3; n++) {
        sub_reset(&sub);
        read_from(&sub, 3, 5);
    }
    decoded[0] = 0;
    sub_redecode_cached_packets(&sub);
    expect(text ? clear ? "cleared by a seek" : "text after a seek" : "images after a seek", want);
    if (sub.num_shown_pkts > 5) {
        printf("FAIL: %d packets kept of 5 lines\n", sub.num_shown_pkts);
        failures++;
    }
    // They still go once they have ended.
    sub_reset(&sub);
    read_from(&sub, 3, 20);
    if (sub.num_shown_pkts) {
        printf("FAIL: %d packets of lines that ended are kept\n", sub.num_shown_pkts);
        failures++;
    }
    finish(&sub);
}

// An external file is decoded ahead of time, not by a seek, and all of it when
// the track is made again.
static void check_preload(void)
{
    struct sd_functions driver = {true, decode};
    struct sd sd = {&driver, true};
    struct mp_subtitle_shared_opts shared = {{0}};
    struct mp_subtitle_opts opts = {0};
    struct dec_sub sub = {.sd = &sd, .shared_opts = &shared, .opts = &opts};
    next_line = overlap;
    left = 5;
    sub_preload(&sub);
    expect("preload", "ADBCE");
    sub_reset(&sub);
    read_from(&sub, 3, 5);
    expect("a seek after the preload", "");
    next_line = overlap;
    left = 5;
    sub_preload(&sub);
    expect("another preload", "ADBCE");
    if (sub.num_cached_pkts + sub.num_shown_pkts != 5) {
        printf("FAIL: %d packets kept of 5 lines\n", sub.num_cached_pkts + sub.num_shown_pkts);
        failures++;
    }
    finish(&sub);
}

static void check(bool text, double delay, double now, const char *want)
{
    // A, B and C overlap, D ends early, E is to come.
    static const struct demux_packet lines[] = {
        {0.5, 8.5, 0, 'A'}, {1.0, 0.5, 0, 'D'}, {1.2, 6.8, 0, 'B'}, {1.8, 5.2, 0, 'C'},
        {12, 1, 0, 'E'},
    };
    struct sd_functions driver = {text, decode};
    struct sd sd = {&driver};
    struct mp_subtitle_shared_opts opts = {{delay}};
    struct dec_sub sub = {.sd = &sd, .shared_opts = &opts};
    for (int n = 0; n < 5; n++) {
        struct demux_packet *pkt = malloc(sizeof(*pkt));
        *pkt = lines[n];
        pkt->duration = pkt->sub_duration;
        live++;
        MP_TARRAY_APPEND(&sub, sub.cached_pkts, sub.num_cached_pkts, pkt);
    }
    for (double t = 0; t <= now + 0.01; t += 0.04)
        update_pkt_cache(&sub, t);
    decoded[0] = 0;
    sub_redecode_cached_packets(&sub);
    if (strcmp(decoded, want)) {
        printf("FAIL: %s at %g s, delay %g: decoded %s, want %s\n",
               text ? "text" : "images", now, delay, decoded, want);
        failures++;
    }
    destroy_cached_pkts(&sub);
    destroy_shown_pkts(&sub);
    if (live) {
        printf("FAIL: %d packets left\n", live);
        failures++;
    }
    free(sub.cached_pkts);
    free(sub.shown_pkts);
}

static bool accepts_packet(struct sd *sd, double pts) { return true; }

static void check_read_while_rendering(bool paused, const char *want)
{
    struct sd_functions driver = {.decode = decode, .accepts_packet = accepts_packet};
    struct sd sd = {&driver};
    struct mp_subtitle_shared_opts shared = {{0}};
    struct mp_subtitle_opts opts = {0};
    struct dec_sub sub = {.sd = &sd, .shared_opts = &shared, .opts = &opts, .rendering = true};
    bool read, updated;
    next_line = overlap;
    left = 1;
    sub_read_packets(&sub, 0.6, paused, &read, &updated);
    expect(paused ? "an image read while paused and rendering" : "an image read while playing and rendering", want);
    finish(&sub);
}

int main(void)
{
    check(true, 0, 3, "ABCE");
    check(true, 0, 8.2, "ABE");     // (B has ended after C, the last to go.)
    check(true, 2, 3, "ADBCE");     // (All were current before they showed.)
    check(true, 0, 0.1, "ADBCE");
    check(false, 0, 3, "CE");
    check_seek(true, false, "ABCE");
    check_seek(true, true, "CE");
    check_seek(false, false, "CE");
    check_preload();
    check_read_while_rendering(true, "A");
    check_read_while_rendering(false, "");
    if (failures)
        return 1;
    printf("test_sub_redecode: ok\n");
    return 0;
}
