// Behavioral regression for mpv patch 0267, built by test_sub_paused_switch.sh.
//
// A subtitle track of the file is switched on. The demuxer has read the file
// past the position shown, keeps no packets of a track that was off, and takes
// a while to start the seek that reads them again and to reach them. The
// decoder takes a while to open.
//
// What must hold:
//   - while paused, the last picture drawn has the subtitles, whenever their
//     packets come, also with the video at its end or the file read to its end;
//   - it is drawn once if they come within the wait of reinit_sub(), otherwise
//     once without and once with them, and then no more, also with a second
//     subtitle track whose packets are not in;
//   - while playing nothing waits, and nothing is drawn beyond what the switch
//     itself asks for: the next frame shows them;
//   - any other seek doesn't wait for subtitles while it is queued: with a
//     negative subtitle delay each question has a position to reach, and the
//     wait held up the first picture after the seek. Nor does a track switched
//     on in a live stream, which has no seek to wait for.
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

#include "demux/packet.h"

#define MP_NOPTS_VALUE (-0x1p+63)
#define MP_TIME_MS_TO_NS(ms) ((ms) * INT64_C(1000000))
#define MP_PTS_OR_DEF(a, def) ((a) == MP_NOPTS_VALUE ? (def) : (a))
#define MP_ADD_PTS(a, b) ((a) == MP_NOPTS_VALUE ? (a) : ((a) + (b)))
#define MP_HANDLE_OOM(x) ((void)(x))
#define mp_assert(x) ((void)0)
#define MP_VERBOSE(in, ...) ((void)0)
#define MP_PTS_MIN(a, b) ((a) == MP_NOPTS_VALUE ? (b) : (b) == MP_NOPTS_VALUE ? (a) : (a) < (b) ? (a) : (b))
#define mp_cond_signal(cond) ((void)(cond))
#define talloc_free(p) ((void)(p))

enum stream_type { STREAM_VIDEO, STREAM_AUDIO, STREAM_SUB, STREAM_TYPE_COUNT };
enum { STATUS_PLAYING, STATUS_EOF };
enum { SD_CTRL_SET_VIDEO_PARAMS, SD_CTRL_SET_ANIMATED_CHECK, SD_TEXT_TYPE_PLAIN };
static const int num_ptracks[STREAM_TYPE_COUNT] = {1, 1, 2};

enum { SEEK_HR = 1 };
struct demuxer_desc { bool seek; };
struct demuxer {
    int64_t filepos, filesize;
    const struct demuxer_desc *desc;
    bool seekable, partially_seekable;
};
struct demux_packet_pool;
struct demux_cached_range { struct demux_queue **streams; };
struct index_entry;
struct sh_stream {
    enum stream_type type;
    int index;
    struct demux_packet *attached_picture;
    struct demux_stream *ds;
};
// What dequeue_packet() reaches of the real struct.
struct demux_internal {
    struct demuxer *d_user, *d_thread;
    struct sh_stream *streams[2];
    int num_streams;
    struct demux_cached_range *ranges[1], *current_range;
    int num_ranges;
    bool after_seek, after_seek_to_start, tracks_switched;
    int seek_flags;
    double seek_pts;
    struct demux_packet_pool *packet_pool;
    bool back_demuxing, blocked, eof, hyst_active, reading, seeking;
    double demux_ts, hyst_secs, ts_offset;
    int64_t stream_size;
    int wakeup;
};
#include "sub_paused_switch_types.inc"
struct mp_image_params { int imgfmt; };
struct filter { struct mp_image_params input_params; };
struct vo_chain { struct filter *filter; };
struct vo { int dummy; };
struct dec_sub { int packets; };
struct track {
    enum stream_type type;
    struct sh_stream *stream;
    struct dec_sub *d_sub;
    bool selected, image, dec_failed, redraw_subs, demuxer_ready;
};
struct subs_rend { bool sub_past_video_end; };
struct MPOpts { struct subs_rend *subs_rend; };
struct osd_state { bool want_redraw; };
struct MPContext {
    struct MPOpts *opts;
    struct osd_state *osd;
    struct vo *video_out;
    struct vo_chain *vo_chain;
    int video_status;
    bool paused, playback_initialized;
    double playback_pts;
    struct track **tracks;
    int num_tracks;
    struct track *current_track[2][STREAM_TYPE_COUNT];
};

// --- the demuxer thread: at seek_at it takes the queued seek, and if told to
// read, reads from before the position shown. At read_at it reads the track's
// packet.
#define SHOWN 30.0
static int64_t now, decoder_ns, seek_at, read_at;
static const struct demuxer_desc desc = {.seek = true};
static struct demuxer demuxer = {.desc = &desc};
static struct demux_internal in;
static struct demux_queue queue = {.correct_pos = true};
static struct demux_stream ds, video_ds;
static struct sh_stream vsh = {.type = STREAM_VIDEO, .ds = &video_ds};
static struct sh_stream ssh = {.type = STREAM_SUB, .index = 1, .ds = &ds};
static struct demux_packet line;
static struct dec_sub dec, second_dec;
static bool core_awake;

static void mp_wakeup_core(struct MPContext *mpctx) { core_awake = true; }

static void wakeup_ds(struct demux_stream *stream)
{
    core_awake |= stream->need_wakeup;
    stream->need_wakeup = false;
}

static bool lazy_stream_needs_wait(struct demux_stream *stream);

static void demux_run(void)
{
    if (in.seeking && now >= seek_at) {
        in.seeking = in.eof = false;
        in.demux_ts = MP_NOPTS_VALUE;
    }
    if (in.seeking || !in.reading)
        return;
    // As read_packet(): what nobody waits for doesn't hold playback up.
    if (!lazy_stream_needs_wait(&ds) && !ds.eof) {
        ds.eof = true;
        wakeup_ds(&ds);
    }
    if (now >= read_at && in.demux_ts != SHOWN + 1) {
        in.demux_ts = SHOWN + 1;
        ds.reader_head = &line;
        ds.eof = false;
        wakeup_ds(&ds);
    }
}

static int64_t mp_time_ns(void)
{
    now += MP_TIME_MS_TO_NS(1);
    demux_run();
    return now;
}

// --- fakes: the rest of the demuxer, and the player around the extracted code.
static void update_stream_eager_state(struct demux_internal *d) {}
static void clear_queue(struct demux_queue *q) {}
static void update_seek_ranges(struct demux_cached_range *range) {}
static void free_empty_cached_ranges(struct demux_internal *d) {}
static const char *stream_type_name(enum stream_type type) { return ""; }
static struct demux_packet *advance_reader_head(struct demux_stream *stream)
{
    struct demux_packet *pkt = stream->reader_head;
    stream->reader_head = NULL;
    return pkt;
}
static struct demux_packet *read_packet_from_cache(struct demux_internal *d, struct demux_packet *pkt) { return pkt; }
struct demux_packet *demux_copy_packet(struct demux_packet_pool *pool, struct demux_packet *pkt) { abort(); }
static void find_backward_restart_pos(struct demux_stream *stream) { abort(); }
static void prune_old_packets(struct demux_internal *d) {}
static int dequeue_packet(struct demux_stream *stream, double min_pts, struct demux_packet **res);

static void sub_read_packets(struct dec_sub *sub, double video_pts, bool force,
                             bool *packets_read, bool *sub_updated)
{
    *sub_updated = false;
    if (sub == &second_dec) {
        *packets_read = !force;
        return;
    }
    struct demux_packet *pkt;
    int st;
    while ((st = dequeue_packet(&ds, force ? video_pts : MP_NOPTS_VALUE, &pkt)) > 0)
        sub->packets++;
    *packets_read = st < 0;
}

static int changes;
static void osd_changed(struct osd_state *osd)
{
    osd->want_redraw = true;
    changes++;
}
static void osd_set_sub(struct osd_state *osd, int order, struct dec_sub *sub) { osd->want_redraw = true; }
static bool osd_query_and_reset_want_redraw(struct osd_state *osd)
{
    bool r = osd->want_redraw;
    osd->want_redraw = false;
    return r;
}
static double osd_get_force_video_pts(struct osd_state *osd) { return SHOWN; }
static void osd_set_force_video_pts(struct osd_state *osd, double pts) {}
static void vo_redraw(struct vo *vo) {}
static void sub_control(struct dec_sub *sub, int cmd, void *arg) {}
static void sub_redecode_cached_packets(struct dec_sub *sub) {}
static char *sub_get_text(struct dec_sub *sub, double pts, int type) { return NULL; }
static void sub_select(struct dec_sub *sub, bool selected) {}
static void term_osd_set_subs(struct MPContext *mpctx, const char *text, int order) {}
static bool preload_subtitle(struct track *track) { return false; }
static int get_order(struct MPContext *mpctx, struct track *track) { return 0; }
static void error_on_track(struct MPContext *mpctx, struct track *track) {}
static bool init_subdec(struct MPContext *mpctx, struct track *track)
{
    dec = (struct dec_sub){0};
    track->d_sub = &dec;
    for (int64_t end = now + decoder_ns; now < end;)
        mp_time_ns();
    return true;
}

#include "sub_paused_switch.inc"

// --- harness

static int failures;

// A video playing at SHOWN, the file read up to demux_ts, the subtitles off.
static void setup(bool seekable, bool eof, double demux_ts)
{
    demuxer.seekable = seekable;
    in = (struct demux_internal){.d_user = &demuxer, .d_thread = &demuxer, .streams = {&vsh, &ssh}, .num_streams = 2,
                                  .eof = eof, .reading = !eof, .demux_ts = demux_ts};
    video_ds = (struct demux_stream){.in = &in, .sh = &vsh, .type = STREAM_VIDEO, .queue = &queue, .selected = true,
                                     .eager = true, .base_ts = SHOWN, .last_ret_pos = 1};
    ds = (struct demux_stream){.in = &in, .sh = &ssh, .type = STREAM_SUB, .queue = &queue,
                               .force_read_until = MP_NOPTS_VALUE};
}

static void switch_on(const char *name, bool second, bool paused, int video_status, bool eof,
                      int decoder_ms,
                      int seek_ms, int read_ms, int want_drawn)
{
    struct subs_rend subs_rend = {0};
    struct MPOpts opts = {.subs_rend = &subs_rend};
    struct osd_state osd = {0};
    struct vo vo;
    struct track video = {.type = STREAM_VIDEO, .stream = &vsh, .selected = true};
    struct track sub = {.type = STREAM_SUB, .stream = &ssh, .selected = true};
    struct track off = {.type = STREAM_SUB, .stream = &ssh};
    struct track pending = {.type = STREAM_SUB, .stream = &ssh, .selected = true, .d_sub = &second_dec};
    struct track *tracks[] = {&video, &off, &sub, &pending};
    struct MPContext mpctx = {
        .opts = &opts, .osd = &osd, .video_out = &vo, .video_status = video_status,
        .paused = paused, .playback_initialized = true, .playback_pts = SHOWN,
        .tracks = tracks, .num_tracks = 4,
    };
    mpctx.current_track[0][STREAM_VIDEO] = &video;
    mpctx.current_track[0][STREAM_SUB] = &sub;
    mpctx.current_track[1][STREAM_SUB] = second ? &pending : NULL;

    now = changes = 0;
    decoder_ns = MP_TIME_MS_TO_NS(decoder_ms);
    seek_at = MP_TIME_MS_TO_NS(seek_ms);
    read_at = MP_TIME_MS_TO_NS(read_ms);
    line = (struct demux_packet){.pts = SHOWN - 1, .dts = SHOWN - 1};
    setup(true, eof, SHOWN + 20);
    select_track(&in, &ssh, SHOWN - 10, true);

    reinit_sub(&mpctx, &sub);
    int waited = now / 1000000 - decoder_ms;

    // The playloop as long as the picture stands: once for the switch, then
    // only when the demuxer wakes it.
    int drawn = 0;
    bool shown = false;
    core_awake = true;
    while (now < MP_TIME_MS_TO_NS(1000)) {
        mp_time_ns();
        if (!core_awake)
            continue;
        core_awake = false;
        handle_update_subtitles(&mpctx);
        if (osd_query_and_reset_want_redraw(&osd)) {
            drawn++;
            shown = dec.packets;
        }
    }

    if (drawn != want_drawn || (paused && !shown) || (!paused && waited > 2) ||
        changes > paused)
    {
        failures++;
        fprintf(stderr, "FAIL: %s: drawn %d times (expected %d), subtitles %s, waited %d ms, "
                "%d requests to draw\n",
                name, drawn, want_drawn, shown ? "shown" : "missing", waited, changes);
    }
}

static void expect_no_wait(const char *name)
{
    struct demux_packet *pkt;
    if (dequeue_packet(&ds, SHOWN, &pkt) != -1) {
        failures++;
        fprintf(stderr, "FAIL: %s: waits for subtitles\n", name);
    }
}

// The user seeks, and the seek is still queued.
static void seek_elsewhere(const char *name, double asked_before)
{
    setup(true, false, SHOWN + 20);
    ds.selected = in.seeking = true;
    ds.force_read_until = asked_before;
    expect_no_wait(name);
}

// A stream that can't seek, read to 9 s before the position asked for. The
// demuxer went on without subtitles while the decoder opened.
static void select_live(void)
{
    setup(false, false, SHOWN - 9);
    select_track(&in, &ssh, SHOWN - 10, true);
    ds.eof = true;
    expect_no_wait("switched on in a live stream");
}

int main(void)
{
    switch_on("paused, packets at 20 ms", false, true, STATUS_PLAYING, false, 0, 5, 20, 1);
    switch_on("paused, second track pending", true, true, STATUS_PLAYING, false, 0, 5, 20, 1);
    switch_on("paused, packets at 300 ms", false, true, STATUS_PLAYING, false, 0, 5, 300, 2);
    switch_on("paused, seek taken after 80 ms", false, true, STATUS_PLAYING, false, 0, 80, 300, 2);
    switch_on("paused, slow decoder", false, true, STATUS_PLAYING, false, 30, 5, 300, 2);
    switch_on("paused, packets before the decoder", false, true, STATUS_PLAYING, false, 30, 5, 20, 1);
    switch_on("paused, file read to its end", false, true, STATUS_PLAYING, true, 0, 5, 300, 2);
    switch_on("paused, file read to its end, seek taken after 80 ms", false, true, STATUS_PLAYING, true, 0, 80, 300, 2);
    switch_on("paused at the end of the video", false, true, STATUS_EOF, true, 0, 5, 300, 2);
    switch_on("playing, packets at 300 ms", false, false, STATUS_PLAYING, false, 0, 5, 300, 1);

    seek_elsewhere("a seek", MP_NOPTS_VALUE);
    seek_elsewhere("a seek with a negative delay", SHOWN - 5);
    select_live();

    if (failures) {
        fprintf(stderr, "%d failure(s)\n", failures);
        return 1;
    }
    printf("paused subtitle switch harness: ok\n");
    return 0;
}
