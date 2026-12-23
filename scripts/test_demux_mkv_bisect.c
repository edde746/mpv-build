// Behavioral regression for how demux_mkv seeks in a Matroska file without
// Cues, extracted by test_demux_mkv_bisect.sh from demux/demux_mkv.c and
// demux/ebml.c: demux_mkv_seek(), create_index_until() with the search for a
// cluster near the target, seek_with_cues(), and the loop that reads clusters.
// The block parser and the stream are stand-ins, the stream one that counts
// what a real one would read; the files are generated.
//
// Without Cues mpv used to read a file from its start to the target of the
// first seek: 259 MiB to resume at 90 % of a 286 MiB remux.
//
// What must hold:
//   - a seek goes to exactly the cluster, and skips to exactly the timestamp,
//     that the linear read finds, for any target, any order of seeks and any
//     amount of playback between them; also with subtitle preroll, sparse
//     keyframes, clusters of unknown size, elements before the cluster's
//     timestamp, cluster IDs in the payload, damage, timestamps that do not
//     start at 0, a wrong duration or none, and a file that is cut off,
//     preallocated or still growing;
//   - it reads a few MiB for that, not the file;
//   - a stream that cannot seek or has no size is read linearly, as before;
//   - a seek that is interrupted because another one waits ends at once, and
//     the next one still goes where it should.
#include <inttypes.h>
#include <limits.h>
#include <math.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MiB (1024 * 1024)

#define MATROSKA_ID_SEEKHEAD    0x114D9B74
#define MATROSKA_ID_INFO        0x1549A966
#define MATROSKA_ID_TRACKS      0x1654AE6B
#define MATROSKA_ID_CUES        0x1C53BB6B
#define MATROSKA_ID_ATTACHMENTS 0x1941A469
#define MATROSKA_ID_CHAPTERS    0x1043A770
#define MATROSKA_ID_TAGS        0x1254C367
#define MATROSKA_ID_CLUSTER     0x1F43B675
#define MATROSKA_ID_TIMECODE    0xE7
#define MATROSKA_ID_SIMPLEBLOCK 0xA3
#define MATROSKA_ID_BLOCKGROUP  0xA0
#define MATROSKA_ID_BLOCK       0xA1
#define MATROSKA_ID_BLOCKDURATION 0x9B
#define EBML_ID_EBML            0x1A45DFA3
#define EBML_ID_VOID            0xEC
#define EBML_ID_INVALID         0xFFFFFFFF
#define EBML_UINT_INVALID       UINT64_MAX
#define EBML_INT_INVALID        INT64_MAX

// ---- stand-ins for what the extracted functions reach -------------------

struct mp_log { int dummy; };
static struct mp_log *mp_null_log;
static void log_sink(const char *fmt, ...) { (void)fmt; }
#define mp_err(log, ...) ((void)(log), log_sink(__VA_ARGS__))
#define MP_VERBOSE(ctx, ...) ((void)(ctx), log_sink(__VA_ARGS__))
#define MP_WARN MP_VERBOSE
#define MP_ASSERT_UNREACHABLE() abort()
#define mp_assert(c) do { if (!(c)) { printf("assertion failed: %s\n", #c); abort(); } } while (0)
#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define MPMIN(a, b) ((a) > (b) ? (b) : (a))
#define MPCLAMP(a, min, max) ((a) < (min) ? (min) : (a) > (max) ? (max) : (a))
#define MP_TARRAY_GROW(ctx, p, idx) ((p) = realloc((p), ((idx) + 1 + ((idx) & ~255) + 256) * sizeof(*(p))))
#define MP_TARRAY_APPEND(ctx, p, n, v) do { MP_TARRAY_GROW(ctx, p, n); (p)[(n)++] = (v); } while (0)
#define MP_TARRAY_REMOVE_AT(p, n, at) \
    (memmove(&(p)[at], &(p)[(at) + 1], ((n) - (at) - 1) * sizeof(*(p))), (n)--)

static int mp_log2(uint32_t v) { return 31 - __builtin_clz(v); }

struct file {
    uint8_t *data;
    int64_t size, first_cluster;
    double duration, start;
};

// mpv's stream: pos is where the connection reads on, cur the caller's
// position behind it, in a buffer of requested_buffer_size.
#define STREAM_EOF (-256)
typedef struct stream {
    struct file *file;
    bool seekable, eof, unknown_size;
    int requested_buffer_size;
    int64_t pos, cur, start;
    int64_t bytes, budget;      // read so far; past what a read is interrupted
    int seeks;
    bool broken;                // reads fail, and nothing interrupts them
    int refused;                // reads tried while interrupted or broken
} stream_t;

static int64_t stream_get_size(stream_t *s) { return s->unknown_size ? -1 : s->file->size; }
static int64_t stream_tell(stream_t *s) { return s->cur; }

static bool fill(stream_t *s)
{
    int64_t n = MPMIN(32768, s->file->size - s->pos);
    if (n <= 0 || s->bytes > s->budget || s->broken) {
        s->refused += n > 0;
        s->eof = true;
        return false;
    }
    s->pos += n;
    s->bytes += n;
    s->start = MPMAX(s->start, s->pos - s->requested_buffer_size);
    return true;
}

static bool skip_to(stream_t *s, int64_t pos)
{
    while (s->pos < pos) {
        if (!fill(s))
            return false;
    }
    s->cur = pos;
    return true;
}

static int stream_read_char(stream_t *s)
{
    if (s->cur >= s->pos && !fill(s))
        return STREAM_EOF;
    return s->file->data[s->cur++];
}

static bool stream_seek(stream_t *s, int64_t pos)
{
    s->eof = false;
    if (pos <= s->pos && pos >= s->start) {
        s->cur = pos;
        return true;
    }
    if (pos > s->pos && pos - s->pos <= s->requested_buffer_size)
        return skip_to(s, pos);
    s->seeks++;
    s->start = s->pos = s->cur = pos;
    return true;
}
static bool stream_seek_skip(stream_t *s, int64_t pos) { return stream_seek(s, pos); }
static int stream_read_peek(stream_t *s, void *buf, int size)
{
    int c = stream_read_char(s);
    if (c != STREAM_EOF)
        s->cur--;
    return c != STREAM_EOF;
}

enum stream_type { STREAM_VIDEO, STREAM_AUDIO, STREAM_SUB, STREAM_TYPE_COUNT };
enum { MATROSKA_TRACK_VIDEO = 1, MATROSKA_TRACK_AUDIO = 2, MATROSKA_TRACK_SUBTITLE = 0x11 };
#define SEEK_FACTOR  (1 << 1)
#define SEEK_FORWARD (1 << 2)
#define SEEK_HR      (1 << 5)
#define NUM_SUB_PREROLL_PACKETS 500
#define MAX_NUM_LACES 1

struct sh_stream { enum stream_type type; bool selected; };
static bool demux_stream_is_selected(struct sh_stream *sh) { return sh->selected; }

typedef struct mkv_track {
    uint64_t tnum;
    int type;
    struct sh_stream *stream;
    size_t last_index_entry;
} mkv_track_t;
typedef struct AVBufferRef AVBufferRef;
struct demux_mkv_opts {
    int subtitle_preroll;
    double subtitle_preroll_secs, subtitle_preroll_secs_index;
};
typedef struct demuxer {
    void *priv;
    stream_t *stream;
    struct mp_log *log;
    double start_time;
} demuxer_t;
#include "mkv_types.inc"

static bool demux_cancel_test(struct demuxer *d) { return false; }
static bool demux_read_interrupted(struct demuxer *d) { return d->stream->bytes > d->stream->budget; }
static void free_block(struct block_info *block) { block->num_laces = 0; }
static void read_deferred_cues(demuxer_t *demuxer) {}
static void mkv_seek_reset(demuxer_t *demuxer)
{
    struct mkv_demuxer *mkv_d = demuxer->priv;
    mkv_d->num_blocks = 0;
    mkv_d->skip_to_timecode = INT64_MIN;
}
static int read_block(demuxer_t *demuxer, int64_t end, struct block_info *block);
static int read_block_group(demuxer_t *demuxer, int64_t end, struct block_info *block);
uint64_t ebml_read_length(stream_t *s);
#include "mkv_seek.inc"

static int read_block(demuxer_t *demuxer, int64_t end, struct block_info *block)
{
    struct mkv_demuxer *mkv_d = demuxer->priv;
    stream_t *s = demuxer->stream;
    uint64_t len = ebml_read_length(s);
    if (len < 4 || len > 500000000 || s->cur + len > (uint64_t)end)
        return -1;
    int64_t endpos = s->cur + len;
    uint64_t num = ebml_read_length(s);
    int hi = stream_read_char(s), lo = stream_read_char(s);
    int flags = stream_read_char(s);
    if (block->simple)
        block->keyframe = flags & 0x80;
    block->timecode = (int16_t)(hi << 8 | lo) * mkv_d->tc_scale + mkv_d->cluster_tc;
    for (int n = 0; n < mkv_d->num_tracks; n++) {
        if (mkv_d->tracks[n]->tnum == num)
            block->track = mkv_d->tracks[n];
    }
    if (!skip_to(s, endpos))
        return -1;
    return block->track ? 1 : 0;
}

static int read_block_group(demuxer_t *demuxer, int64_t end, struct block_info *block)
{
    struct mkv_demuxer *mkv_d = demuxer->priv;
    stream_t *s = demuxer->stream;
    int res = 0;
    *block = (struct block_info){ .keyframe = true };
    while (s->cur < end) {
        uint32_t id = ebml_read_id(s);
        if (id == MATROSKA_ID_BLOCK) {
            res = read_block(demuxer, end, block);
        } else if (id == MATROSKA_ID_BLOCKDURATION) {
            for (int n = ebml_read_length(s); n > 0; n--)
                block->duration = block->duration << 8 | stream_read_char(s);
            block->duration *= mkv_d->tc_scale;
        } else {
            return -1;
        }
    }
    return res;
}

// ---- files --------------------------------------------------------------

struct spec {
    const char *name;
    int mib, secs;
    int keyint_ms;              // between video keyframes
    int cluster_ms;
    bool aligned;               // clusters start at the keyframes
    bool unknown_size;          // of the clusters
    bool prefixed;              // CRC-32, PrevSize and Void before the timestamp
    bool decoys;                // cluster IDs in the payload
    int damage_mib;             // zeroed in the middle
    int start_secs;
    double duration;            // what the header says; 0: the truth, -1: nothing
    int zero_mib;               // preallocated and empty at the end
    int cut_pct;                // the file ends here
    int buffer;                 // stream-buffer-size
    // What one seek may read on average, and at most.
    double avg_mib, max_mib;
};

static uint32_t rnd_state;
static uint32_t rnd(void)
{
    rnd_state ^= rnd_state << 13;
    rnd_state ^= rnd_state >> 17;
    rnd_state ^= rnd_state << 5;
    return rnd_state;
}

static uint8_t *wp;
static void put(uint64_t v, int bytes)
{
    while (bytes--)
        *wp++ = v >> (8 * bytes);
}
static void put_size(uint8_t *at, uint64_t len)     // 8 bytes long
{
    uint8_t *save = wp;
    wp = at;
    put(len | (1ull << 56), 8);
    wp = save;
}

static void put_payload(int size, bool decoys)
{
    uint8_t *start = wp;
    for (; wp - start < size; wp++)
        *wp = rnd() >> 7;
    if (decoys && size > 64) {
        // The ID alone, one with a plausible size, and one with a block where
        // the timestamp should be.
        static const uint8_t bytes[] = {
            0x1F, 0x43, 0xB6, 0x75, 0x00, 0x00,
            0x1F, 0x43, 0xB6, 0x75, 0x42, 0x00, 0xA3, 0x50, 0x00,
            0x1F, 0x43, 0xB6, 0x75, 0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xAA, 0xAA, 0xAA,
        };
        memcpy(start + size / 2, bytes, sizeof(bytes));
    }
}

static struct file make_file(const struct spec *t)
{
    struct file f = {0};
    int frames = t->secs * 25;
    int frame_size = (int64_t)t->mib * MiB / frames;
    f.data = wp = malloc((int64_t)(t->mib + t->mib / 8 + t->zero_mib + 8) * MiB);
    rnd_state = 0x12345678;
    put_payload(5000, false);
    f.first_cluster = wp - f.data;
    f.start = t->start_secs;
    uint8_t *cluster = NULL, *cluster_size = NULL;
    int cluster_time = 0;
    for (int n = 0; n < frames; n++) {
        int ms = n * 40;
        bool key = ms / t->keyint_ms != (ms - 40) / t->keyint_ms || !n;
        if (!cluster || (ms - cluster_time >= t->cluster_ms && (key || !t->aligned)) ||
            ms - cluster_time > 30000)
        {
            if (cluster && !t->unknown_size)
                put_size(cluster_size, wp - cluster_size - 8);
            cluster = wp;
            cluster_time = ms;
            put(MATROSKA_ID_CLUSTER, 4);
            cluster_size = wp;
            put(0x01FFFFFFFFFFFFFF, 8);
            if (t->prefixed) {
                put(0xBF84, 2);
                put(rnd(), 4);
                put(0xAB82, 2);
                put(1234, 2);
                put(0xEC83, 2);
                put(0, 3);
            }
            put(0xE784, 2);
            put(t->start_secs * 1000 + ms, 4);
        }
        // A keyframe is eight times the size of the others.
        int size = key ? frame_size * 4 : MPMAX(frame_size * 7 / 8, 16);
        put(MATROSKA_ID_SIMPLEBLOCK, 1);
        put((size + 4) | (1u << 28), 4);
        put(0x81, 1);
        put(ms - cluster_time, 2);
        put(key ? 0x80 : 0, 1);
        put_payload(size, t->decoys && n % 7 == 3);
        for (int i = 0; i < 2; i++) {       // audio
            put(MATROSKA_ID_SIMPLEBLOCK, 1);
            put(104 | (1u << 28), 4);
            put(0x82, 1);
            put(ms + i * 20 - cluster_time, 2);
            put(0x80, 1);
            put_payload(100, false);
        }
        if (n % 60 == 11) {                 // subtitles, some of them long
            put(MATROSKA_ID_BLOCKGROUP, 1);
            put(0x80 + 2 + 4 + 40 + 1 + 1 + 4, 1);
            put(MATROSKA_ID_BLOCK, 1);
            put(0x80 + 44, 1);
            put(0x83, 1);
            put(ms - cluster_time, 2);
            put(0, 1);
            put_payload(40, false);
            put(0x9B84, 2);
            put(n % 480 == 11 ? 9500 : 2000, 4);
        }
    }
    if (!t->unknown_size)
        put_size(cluster_size, wp - cluster_size - 8);
    f.size = wp - f.data;
    if (t->damage_mib)
        memset(f.data + f.size / 2, 0, t->damage_mib * MiB);
    f.duration = t->duration ? MPMAX(t->duration, 0) : t->secs;
    if (t->cut_pct)
        f.size = f.size * t->cut_pct / 100;
    memset(f.data + f.size, 0, t->zero_mib * MiB);
    f.size += t->zero_mib * MiB;
    return f;
}

// ---- one opened file ----------------------------------------------------

struct player {
    demuxer_t demuxer;
    stream_t stream;
    struct mkv_demuxer mkv;
    struct demux_mkv_opts opts;
    struct sh_stream sh[3];
    mkv_track_t track[3], *tracks[3];
};

static void open_file(struct player *p, struct file *f, int buffer, bool seekable, bool subs)
{
    *p = (struct player){
        .stream = { .file = f, .seekable = seekable, .requested_buffer_size = buffer,
                    .budget = INT64_MAX, .cur = f->first_cluster, .pos = f->first_cluster,
                    .start = f->first_cluster },
        .opts = { 2, 1.0, 10.0 },
        .sh = { { STREAM_VIDEO, true }, { STREAM_AUDIO, true }, { STREAM_SUB, subs } },
    };
    static const int types[] = { MATROSKA_TRACK_VIDEO, MATROSKA_TRACK_AUDIO, MATROSKA_TRACK_SUBTITLE };
    for (int n = 0; n < 3; n++) {
        p->track[n] = (mkv_track_t){ n + 1, types[n], &p->sh[n], (size_t)-1 };
        p->tracks[n] = &p->track[n];
    }
    p->mkv = (struct mkv_demuxer){
        .opts = &p->opts, .tracks = p->tracks, .num_tracks = 3, .tc_scale = 1000000,
        .duration = f->duration,
        .cluster_start = f->first_cluster, .first_cluster = f->first_cluster,
        .index_start = f->first_cluster, .skip_to_timecode = INT64_MIN,
    };
    p->demuxer = (demuxer_t){ .priv = &p->mkv, .stream = &p->stream };
    // probe_first_timestamp()
    read_next_block_into_queue(&p->demuxer);
    p->demuxer.start_time = p->mkv.cluster_tc / 1e9;
}

static void close_file(struct player *p)
{
    free(p->mkv.indexes);
    free(p->mkv.blocks);
}

static bool play(struct player *p, int blocks)
{
    struct block_info b;
    while (blocks-- > 0) {
        if (read_next_block(&p->demuxer, &b) < 0)
            return false;
    }
    return true;
}

static int failures;
static const char *scenario = "";
static void fail(const char *fmt, ...)
{
    va_list ap;
    if (++failures > 40)
        return;
    va_start(ap, fmt);
    printf("FAIL: %s: ", scenario);
    vprintf(fmt, ap);
    printf("\n");
    va_end(ap);
}

struct landing { int64_t pos, skip_to; };

// Where a seek goes with the index read from the start of the file on; whole:
// all of it, not only up to the target.
static struct landing linear(struct file *f, double pts, int flags, bool subs, bool whole)
{
    struct player p;
    open_file(&p, f, 1 << 17, false, subs);
    if (whole)
        play(&p, INT_MAX);
    demux_mkv_seek(&p.demuxer, pts, flags);
    struct landing l = { stream_tell(&p.stream), p.mkv.skip_to_timecode };
    close_file(&p);
    return l;
}

static bool same(struct landing a, struct landing b) { return a.pos == b.pos && a.skip_to == b.skip_to; }

static void check_seek(struct player *p, struct file *f, double pts, int flags, bool subs)
{
    demux_mkv_seek(&p->demuxer, pts, flags);
    struct landing got = { stream_tell(&p->stream), p->mkv.skip_to_timecode };
    struct landing want = linear(f, pts, flags, subs, false);
    // A forward seek takes the keyframe behind the target only if the index
    // happens to have it, and the one before it otherwise.
    if (same(got, want) || ((flags & SEEK_FORWARD) && same(got, linear(f, pts, flags, subs, true))))
        return;
    fail("seek to %.3f, flags %d, subtitles %d: at %" PRId64 ", from TC %" PRId64
         "; the linear read finds %" PRId64 ", %" PRId64, pts, flags, subs, got.pos, got.skip_to,
         want.pos, want.skip_to);
}

static void test_spec(const struct spec *t)
{
    scenario = t->name;
    struct file f = make_file(t);
    int buffer = t->buffer ? t->buffer : 1 << 17;
    double total = 0, most = 0;
    int num = 0;

    // The first seek of a file, to every tenth of it and past its end.
    for (int subs = 0; subs < 2; subs++) {
        for (int n = 0; n <= 11; n++) {
            struct player p;
            open_file(&p, &f, buffer, true, subs);
            p.stream.bytes = 0;
            check_seek(&p, &f, t->start_secs + t->secs * n / 10.0 + 0.3, 0, subs);
            double mib = p.stream.bytes / (double)MiB;
            if (!subs) {
                total += mib;
                most = MPMAX(most, mib);
                num++;
            }
            close_file(&p);
        }
    }
    printf("%-34s %4d MiB, %4d s: the first seek reads %5.1f MiB on average, %5.1f at most\n",
           t->name, (int)(f.size / MiB), t->secs, total / num, most);
    if (total / num > t->avg_mib || most > t->max_mib)
        fail("want at most %.1f on average, %.1f for one", t->avg_mib, t->max_mib);

    // Seeks one after the other, with playback and byte seeks between them.
    rnd_state = 0x9E3779B9;
    for (int subs = 0; subs < 2; subs++) {
        struct player p;
        open_file(&p, &f, buffer, true, subs);
        for (int n = 0; n < 40; n++) {
            if (rnd() % 3 == 0)
                play(&p, rnd() % 3000);
            if (rnd() % 5 == 0) {
                demux_mkv_seek(&p.demuxer, rnd() % 1000 / 1000.0, SEEK_FACTOR);
                play(&p, rnd() % 200);
            }
            double pts = t->start_secs + rnd() % (t->secs * 1000) / 1000.0;
            check_seek(&p, &f, pts, rnd() % 4 == 0 ? SEEK_FORWARD : 0, subs);
        }
        close_file(&p);
    }
    free(f.data);
}

int main(void)
{
    setvbuf(stdout, NULL, _IOLBF, 0);
    static const struct spec specs[] = {
        { "remux", 300, 600, 2000, 5000, .avg_mib = 9, .max_mib = 14 },
        { "clusters at the keyframes", 120, 600, 4800, 1000, .aligned = true, .avg_mib = 8, .max_mib = 13 },
        { "keyframes 9.6 s apart", 120, 600, 9600, 5000, .avg_mib = 9, .max_mib = 14 },
        { "keyframes 45 s apart", 120, 900, 45000, 5000, .avg_mib = 22, .max_mib = 45 },
        { "clusters of unknown size", 120, 600, 2000, 1000, .unknown_size = true, .avg_mib = 8, .max_mib = 12 },
        { "CRC-32 and PrevSize first", 120, 600, 2000, 2000, .prefixed = true, .avg_mib = 8, .max_mib = 12 },
        { "cluster IDs in the payload", 120, 600, 2000, 5000, .decoys = true, .avg_mib = 8, .max_mib = 12 },
        { "... and of unknown size", 120, 600, 2000, 5000, .unknown_size = true, .decoys = true, .avg_mib = 8,
          .max_mib = 12 },
        { "9 MiB zeroed in the middle", 120, 600, 2000, 5000, .damage_mib = 9, .avg_mib = 12, .max_mib = 35 },
        { "starts at 2 h", 120, 600, 2000, 5000, .start_secs = 7200, .avg_mib = 8, .max_mib = 12 },
        { "no duration", 120, 600, 2000, 5000, .duration = -1, .avg_mib = 9, .max_mib = 14 },
        { "a duration ten times too long", 120, 600, 2000, 5000, .duration = 6000, .avg_mib = 9, .max_mib = 14 },
        { "a duration ten times too short", 120, 600, 2000, 5000, .duration = 60, .avg_mib = 9, .max_mib = 14 },
        { "cut off at 40 %", 240, 1200, 2000, 5000, .cut_pct = 40, .avg_mib = 9, .max_mib = 14 },
        { "preallocated", 60, 300, 2000, 5000, .duration = -1, .zero_mib = 200, .avg_mib = 170, .max_mib = 350 },
        { "with a buffer of 32 MiB", 286, 600, 2000, 5000, .buffer = 32 * MiB, .avg_mib = 45, .max_mib = 90 },
        { "a short clip", 3, 20, 2000, 5000, .avg_mib = 4, .max_mib = 4 },
    };
    for (size_t n = 0; n < sizeof(specs) / sizeof(specs[0]); n++)
        test_spec(&specs[n]);

    scenario = "streams that cannot be searched";
    struct file f = make_file(&specs[1]);
    for (int unseekable = 0; unseekable < 2; unseekable++) {
        struct player p;
        open_file(&p, &f, 1 << 17, !unseekable, false);
        p.stream.unknown_size = !unseekable;
        p.stream.seeks = 0;
        check_seek(&p, &f, 300, 0, false);
        int64_t bytes = p.stream.bytes;
        if (bytes < 55 * MiB || bytes > 75 * MiB || p.stream.seeks > 2)
            fail("read %" PRId64 " bytes with %d seeks, want the first half of the file once", bytes, p.stream.seeks);
        close_file(&p);
    }

    scenario = "a file that is still written";
    struct player p;
    int64_t whole = f.size;
    f.size = whole / 2;
    f.duration = 0;
    open_file(&p, &f, 1 << 17, true, false);
    check_seek(&p, &f, 290, 0, false);
    while (play(&p, 1)) {}
    f.size = whole;
    check_seek(&p, &f, 580, 0, false);
    check_seek(&p, &f, 295, 0, false);
    play(&p, 100);
    check_seek(&p, &f, 299, 0, false);
    close_file(&p);

    scenario = "an interrupted seek";
    for (int subs = 0; subs < 2; subs++) {
        for (int n = 0; n < 40; n++) {
            open_file(&p, &f, 1 << 17, true, subs);
            if (n % 2)
                check_seek(&p, &f, 120, 0, subs);
            int64_t budget = p.stream.budget = p.stream.bytes + n * MiB / 4;
            demux_mkv_seek(&p.demuxer, n % 4 < 2 ? 540 : 60, 0);
            if (p.stream.bytes > budget + 65536)
                fail("read on after %d KiB", n * 256);
            if (p.stream.refused > 3)
                fail("tried %d more reads after %d KiB", p.stream.refused, n * 256);
            p.stream.budget = INT64_MAX;
            check_seek(&p, &f, n % 3 ? 555 : 30, 0, subs);
            play(&p, 500);
            check_seek(&p, &f, 200, 0, subs);
            check_seek(&p, &f, 545, 0, subs);
            close_file(&p);
        }
    }

    // The server is gone when a seek goes back before the index: it gets
    // nothing, and playback goes on where it was. What that reads is no index
    // of the part before it.
    scenario = "a seek back that fails";
    open_file(&p, &f, 1 << 17, true, false);
    check_seek(&p, &f, 400, 0, false);
    play(&p, 300);
    p.stream.broken = true;
    demux_mkv_seek(&p.demuxer, 5, 0);
    p.stream.broken = false;
    play(&p, 3000);
    check_seek(&p, &f, 100, 0, false);
    check_seek(&p, &f, 300, 0, false);
    close_file(&p);
    free(f.data);

    if (failures) {
        printf("%d failure(s)\n", failures);
        return 1;
    }
    printf("test_demux_mkv_bisect: ok\n");
    return 0;
}
