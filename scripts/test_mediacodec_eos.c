// Behavioral regressions for the production asynchronous MediaCodec output
// path extracted by test_mediacodec_eos.sh: the flush-generation filter that
// drops output the codec finished before a flush, and end of stream, which
// the codec reports by a buffer flag and whose timestamp it need not echo. A
// codec that answered a drain with an EOS carrying timestamp 0 used to have
// that answer discarded as stale once the session had flushed even once
// (every resume and seek does), so the decoder never returned EOF, mpv never
// ended the file, and the player sat on the last frame. A codec that reports
// no end of stream at all did the same. The MediaCodec
// wrapper is a recording fake; the input side is driven through the
// production send so the EOS is queued the way a real drain queues it.
#include <errno.h>
#include <inttypes.h>
#include <pthread.h>
#include <limits.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>

#define AVERROR(e) (-(e))
#define AVERROR_EXTERNAL (-0x6C787445)
#define AVERROR_EOF (-0x20464F45)
#define AV_NOPTS_VALUE INT64_MIN
#define AV_PKT_FLAG_KEY 1
#define KEY_WAIT_PACKETS 300
#define AV_LOG_ERROR 16
#define AV_LOG_WARNING 24
#define AV_LOG_INFO 32
#define AV_LOG_DEBUG 48
#define AV_LOG_TRACE 56
#define FFMIN(a, b) ((a) > (b) ? (b) : (a))
#define av_clip64(a, lo, hi) ((a) < (lo) ? (lo) : (a) > (hi) ? (hi) : (a))

typedef struct AVRational { int num, den; } AVRational;
static const AVRational AV_TIME_BASE_Q = { 1, 1000000 };

enum AVMediaType { AVMEDIA_TYPE_VIDEO, AVMEDIA_TYPE_AUDIO };

typedef struct AVCodecContext {
    enum AVMediaType codec_type;
    AVRational pkt_timebase;
    int has_b_frames;
} AVCodecContext;

typedef struct AVPacket {
    uint8_t *data;
    int size;
    int64_t pts, dts;
    int flags;
} AVPacket;

typedef struct AVFrame { int unused; } AVFrame;

typedef struct FFAMediaCodec FFAMediaCodec;
typedef struct FFAMediaFormat FFAMediaFormat;

typedef struct FFAMediaCodecBufferInfo {
    int32_t offset;
    int32_t size;
    int64_t presentationTimeUs;
    uint32_t flags;
} FFAMediaCodecBufferInfo;

typedef pthread_mutex_t AVMutex;
typedef pthread_cond_t AVCond;
#define ff_mutex_lock(m)   pthread_mutex_lock(m)
#define ff_mutex_unlock(m) pthread_mutex_unlock(m)

// The two queues the codec's callbacks fill in production; here the test
// fills them, standing in for the codec thread.
typedef struct AVFifo {
    size_t elem_size, capacity, head, count;
    uint8_t *buf;
} AVFifo;

static AVFifo *fifo_new(size_t elem_size)
{
    AVFifo *f = calloc(1, sizeof(*f));
    f->elem_size = elem_size;
    f->capacity = 64;
    f->buf = calloc(f->capacity, elem_size);
    return f;
}

static void fifo_push(AVFifo *f, const void *elem)
{
    if (f->count == f->capacity) {
        fprintf(stderr, "FAIL: fake fifo overflow\n");
        exit(1);
    }
    size_t at = (f->head + f->count) % f->capacity;
    memcpy(f->buf + at * f->elem_size, elem, f->elem_size);
    f->count++;
}

static int av_fifo_read(AVFifo *f, void *buf, size_t nb_elems)
{
    if (nb_elems != 1 || !f->count)
        return AVERROR(EINVAL);
    memcpy(buf, f->buf + f->head * f->elem_size, f->elem_size);
    f->head = (f->head + 1) % f->capacity;
    f->count--;
    return 0;
}

static int av_fifo_write(AVFifo *f, const void *buf, size_t nb_elems)
{
    if (nb_elems != 1)
        return AVERROR(EINVAL);
    fifo_push(f, buf);
    return 0;
}

static void av_fifo_reset2(AVFifo *f)
{
    f->head = f->count = 0;
}

static size_t av_fifo_can_read(const AVFifo *f)
{
    return f->count;
}

#include "mediacodec_reorder.h"
#include "mediacodec_input_types.inc"

typedef struct MediaCodecDecContext {
    atomic_int hw_buffer_count;
    FFAMediaCodec *codec;
    FFAMediaFormat *format;
    void *surface;
    int draining;
    int flushing;
    int eos;
    int key_wait;
    uint64_t output_buffer_count;
    ssize_t current_input_buffer;
    int input_since_flush;
    uint64_t progress; // the polled dequeues count it (ff_mediacodec_dec_busy)
    atomic_int serial;
    int async_mode;
    AVMutex async_lock;
    AVCond async_cond;
    AVFifo *async_input;
    AVFifo *async_output;
    int async_error;
    int async_generation;
    int64_t newest_input_pts;
    int64_t pending_drop_pts[8];
    int pending_drops;
    MediaCodecReorder reorder;
    MediaCodecInputTime input_times[FF_MEDIACODEC_INPUT_TIMES];
    unsigned input_times_next;
    int64_t last_output_pts;
    enum MediaCodecTimestamps timestamps;
    bool eos_due;
    int64_t eos_deadline;
} MediaCodecDecContext;

typedef struct MediaCodecAsyncOutput {
    int32_t index;
    FFAMediaCodecBufferInfo info;
    int64_t output_ns;
} MediaCodecAsyncOutput;

// Diagnostic timing (0028) is not what this harness exercises; send and
// receive stamp it on the way.
typedef struct AVMediaCodecBufferTiming {
    int64_t input_ns, output_ns, dequeue_ns;
    int queued_outputs, held_buffers;
} AVMediaCodecBufferTiming;

static int64_t mediacodec_monotonic_ns(void)
{
    return 0;
}

// A virtual clock, which only the waits advance. The test queues every
// notification ahead of the call it answers, so a wait runs to its end.
static int64_t now_us;

static int64_t av_gettime_relative(void)
{
    return now_us;
}

static int mediacodec_dec_async_wait(MediaCodecDecContext *s, AVFifo *fifo,
                                     int64_t timeout_us)
{
    if (!s->async_error && !av_fifo_can_read(fifo))
        now_us += timeout_us;
    return s->async_error;
}

// A flush the codec failed becomes the sticky error the dequeues answer;
// test_mediacodec_error.c drives the production helper.
static void mediacodec_dec_fail(MediaCodecDecContext *s, int err)
{
    if (!s->async_error)
        s->async_error = err;
}

// No host registered a wakeup: the drain waits as long as the codec lets it,
// which the wait above never does. test_mediacodec_paused.c drives a host
// that registered, mpv's decoder filter, through a drain it cannot finish.
static int ff_mediacodec_dec_host_polls(MediaCodecDecContext *s)
{
    return 0;
}

static int64_t av_rescale_q(int64_t a, AVRational bq, AVRational cq)
{
    return (int64_t)((__int128)a * bq.num * cq.den / ((int64_t)bq.den * cq.num));
}

static void av_freep(void *p)
{
    void **pp = p;
    free(*pp);
    *pp = NULL;
}

static int errors;
static void av_log(void *avctx, int level, const char *fmt, ...)
{
    if (level <= AV_LOG_ERROR)
        errors++;
}

// --- MediaCodec fake: records what is queued and released, hands out the
// output events the test lined up (synchronous mode) and the frames the
// decoder wrapped.

enum {
    INFO_TRY_AGAIN_LATER = -1,
    INFO_OUTPUT_FORMAT_CHANGED = -2,
    INFO_OUTPUT_BUFFERS_CHANGED = -3,
    EOS_FLAG = 4,
    FRAMES = 32,
};

static struct {
    // input side
    int queued;
    int64_t queued_pts;
    uint32_t queued_flags;
    size_t queued_size;
    int flushes, starts;
    uint8_t buffer[4096];
    // synchronous-mode output events, in delivery order
    MediaCodecAsyncOutput sync_outputs[FRAMES];
    int sync_count, sync_head;
    // releases
    int releases;
    int32_t released_index[8];
    int released_render[8];
    // frames the decoder wrapped
    int frames;
    int64_t frame_pts[FRAMES];
    uint32_t frame_flags[FRAMES];
    int sw_wraps;
} codec;

static ssize_t ff_AMediaCodec_dequeueInputBuffer(FFAMediaCodec *c, int64_t timeout)
{
    return 0;
}

static int ff_AMediaCodec_infoTryAgainLater(FFAMediaCodec *c, ssize_t index)
{
    return index == INFO_TRY_AGAIN_LATER;
}

static int ff_AMediaCodec_infoOutputFormatChanged(FFAMediaCodec *c, ssize_t index)
{
    return index == INFO_OUTPUT_FORMAT_CHANGED;
}

static int ff_AMediaCodec_infoOutputBuffersChanged(FFAMediaCodec *c, ssize_t index)
{
    return index == INFO_OUTPUT_BUFFERS_CHANGED;
}

static uint8_t *ff_AMediaCodec_getInputBuffer(FFAMediaCodec *c, size_t index, size_t *size)
{
    *size = sizeof(codec.buffer);
    return codec.buffer;
}

static int ff_AMediaCodec_queueInputBuffer(FFAMediaCodec *c, size_t index, off_t offset,
                                          size_t size, uint64_t pts, uint32_t flags)
{
    codec.queued++;
    codec.queued_size = size;
    codec.queued_pts = (int64_t)pts;
    codec.queued_flags = flags;
    return 0;
}

static ssize_t ff_AMediaCodec_dequeueOutputBuffer(FFAMediaCodec *c, FFAMediaCodecBufferInfo *info,
                                                  int64_t timeout)
{
    if (codec.sync_head == codec.sync_count) {
        now_us += timeout;
        return INFO_TRY_AGAIN_LATER;
    }
    MediaCodecAsyncOutput *o = &codec.sync_outputs[codec.sync_head++];
    *info = o->info;
    return o->index;
}

static int ff_AMediaCodec_releaseOutputBuffer(FFAMediaCodec *c, size_t index, int render)
{
    if (codec.releases == 8) {
        fprintf(stderr, "FAIL: too many releases\n");
        exit(1);
    }
    codec.released_index[codec.releases] = (int32_t)index;
    codec.released_render[codec.releases] = render;
    codec.releases++;
    return 0;
}

static int ff_AMediaCodec_getBufferFlagEndOfStream(FFAMediaCodec *c)
{
    return EOS_FLAG;
}

static int ff_AMediaCodec_flush(FFAMediaCodec *c)
{
    codec.flushes++;
    return 0;
}

static int ff_AMediaCodec_start(FFAMediaCodec *c)
{
    codec.starts++;
    return 0;
}

static uint8_t *ff_AMediaCodec_getOutputBuffer(FFAMediaCodec *c, size_t index, size_t *size)
{
    return NULL;
}

static FFAMediaFormat *ff_AMediaCodec_getOutputFormat(FFAMediaCodec *c)
{
    return (FFAMediaFormat *)&codec;
}

static int ff_AMediaCodec_cleanOutputBuffers(FFAMediaCodec *c)
{
    return 0;
}

static int ff_AMediaFormat_delete(FFAMediaFormat *format)
{
    return 0;
}

static char *ff_AMediaFormat_toString(FFAMediaFormat *format)
{
    return calloc(1, 1);
}

static int mediacodec_dec_parse_format(AVCodecContext *avctx, MediaCodecDecContext *s)
{
    return 0;
}

static int ff_mediacodec_dec_flush(AVCodecContext *avctx, MediaCodecDecContext *s)
{
    return 1;
}

static int64_t mediacodec_dec_frame_pts(AVCodecContext *avctx, MediaCodecDecContext *s,
                                        int64_t presentation_time_us);

static int mediacodec_wrap_hw_buffer(AVCodecContext *avctx, MediaCodecDecContext *s,
                                     ssize_t index, FFAMediaCodecBufferInfo *info,
                                     const AVMediaCodecBufferTiming *timing,
                                     AVFrame *frame)
{
    if (codec.frames == FRAMES) {
        fprintf(stderr, "FAIL: too many frames\n");
        exit(1);
    }
    // What the production wrapper stamps on the frame.
    codec.frame_pts[codec.frames] = mediacodec_dec_frame_pts(avctx, s, info->presentationTimeUs);
    codec.frame_flags[codec.frames] = info->flags;
    codec.frames++;
    return 0;
}

static int mediacodec_wrap_sw_buffer(AVCodecContext *avctx, MediaCodecDecContext *s,
                                     uint8_t *data, size_t size, ssize_t index,
                                     FFAMediaCodecBufferInfo *info, AVFrame *frame)
{
    codec.sw_wraps++;
    return AVERROR_EXTERNAL;
}

#include "mediacodec_eos.inc"

// --- harness

static void check(bool ok, const char *scenario)
{
    if (!ok) {
        fprintf(stderr, "FAIL: %s\n", scenario);
        exit(1);
    }
}

static AVCodecContext avctx;
static MediaCodecDecContext ctx;
static AVFrame frame;
static int surface_token;

static void reset(int async_mode)
{
    memset(&codec, 0, sizeof(codec));
    memset(&ctx, 0, sizeof(ctx));
    pthread_mutex_init(&ctx.async_lock, NULL);
    ctx.surface = &surface_token;
    ctx.current_input_buffer = -1;
    ctx.async_mode = async_mode;
    ctx.async_generation = async_mode;  // as mediacodec_dec_init_async starts it
    ctx.last_output_pts = INT64_MIN;    // as ff_mediacodec_dec_init does
    ff_mediacodec_reorder_init(&ctx.reorder, 0, 1);
    now_us = 1000000;
    ctx.async_input = fifo_new(sizeof(int32_t));
    ctx.async_output = fifo_new(sizeof(MediaCodecAsyncOutput));
    avctx.pkt_timebase = AV_TIME_BASE_Q;
    errors = 0;
}

// A seek or resume: the production flush, which opens the next generation.
static void flush(void)
{
    check(mediacodec_dec_flush_codec(&avctx, &ctx) == 0 && !ctx.draining && !ctx.eos,
          "a flush leaves the decoder idle");
}

// The codec offering an input slot, then the decoder's own end-of-stream
// submission on it: what the wrapper does when its packet source hits EOF.
static void queue_eos(void)
{
    int32_t slot = 0;
    if (ctx.async_mode)
        fifo_push(ctx.async_input, &slot);
    AVPacket eos = { .data = NULL, .size = 0, .pts = 0 };
    int before = codec.queued;
    int ret = ff_mediacodec_dec_send(&avctx, &ctx, &eos, true);
    check(ret == 0 && codec.queued == before + 1 && codec.queued_size == 0 &&
          codec.queued_flags == EOS_FLAG && ctx.draining,
          "the drain queues an empty end-of-stream buffer");
}

// The codec reporting a finished output buffer.
static void deliver(int32_t index, int64_t pts, int32_t size, uint32_t flags)
{
    MediaCodecAsyncOutput o = {
        .index = index,
        .info = { .offset = 0, .size = size, .presentationTimeUs = pts, .flags = flags },
    };
    if (ctx.async_mode) {
        fifo_push(ctx.async_output, &o);
    } else {
        check(codec.sync_count < FRAMES, "fake output queue has room");
        codec.sync_outputs[codec.sync_count++] = o;
    }
}

static int receive(bool wait)
{
    return ff_mediacodec_dec_receive(&avctx, &ctx, &frame, wait);
}

// A timestamp as the codec would echo it for a frame queued this generation.
static int64_t tagged(int64_t pts)
{
    return mediacodec_dec_tag_pts(&ctx, pts);
}

static bool released_unrendered(int nth, int32_t index)
{
    return codec.releases > nth && codec.released_index[nth] == index && !codec.released_render[nth];
}

// --- cases

static void test_drain_after_a_flush_ends_on_an_unechoed_eos(void)
{
    // The reported failure: one flush earlier in the session, then the file
    // runs out. The codec hands over the frame it still held and reports EOS
    // on an empty buffer whose timestamp is its own (0 here).
    reset(1);
    flush();
    queue_eos();
    deliver(3, tagged(40000), 1, 0);
    deliver(4, 0, 0, EOS_FLAG);

    int ret = receive(true);
    check(ret == 0 && codec.frames == 1 && codec.frame_pts[0] == 40000 && !codec.frame_flags[0],
          "the frame the codec still held comes out first, with its own timestamp");
    ret = receive(true);
    check(ret == AVERROR_EOF, "an EOS whose timestamp the codec did not echo ends the drain");
    check(released_unrendered(0, 4) && codec.releases == 1, "the EOS buffer goes back unrendered");
    check(receive(true) == AVERROR_EOF, "the decoder stays at EOF");
    check(!errors, "nothing was logged as an error");

    // The same on a codec that reports EOS with a timestamp of -1.
    reset(1);
    flush();
    queue_eos();
    deliver(5, -1, 0, EOS_FLAG);
    check(receive(true) == AVERROR_EOF && released_unrendered(0, 5) && !errors,
          "an EOS at timestamp -1 ends the drain too");
}

static void test_drain_without_a_flush_is_unchanged(void)
{
    // A fresh session (no seek, no resume) always worked; it must still.
    reset(1);
    queue_eos();
    deliver(2, tagged(40000), 1, 0);
    deliver(6, 0, 0, EOS_FLAG);
    check(receive(true) == 0 && codec.frames == 1 && codec.frame_pts[0] == 40000,
          "the last frame is delivered in a session that never flushed");
    check(receive(true) == AVERROR_EOF && released_unrendered(0, 6) && !errors,
          "the EOS ends the drain in a session that never flushed");
}

static void test_echoed_eos_keeps_its_frame(void)
{
    // A codec that flags EOS on its last real frame, timestamp echoed: the
    // frame must reach the caller before EOF does.
    reset(1);
    flush();
    queue_eos();
    deliver(7, tagged(80000), 1, EOS_FLAG);
    check(receive(true) == 0 && codec.frames == 1 && codec.frame_pts[0] == 80000 &&
          (codec.frame_flags[0] & EOS_FLAG) && !codec.releases,
          "a last frame flagged EOS is delivered as a frame");
    check(receive(true) == AVERROR_EOF && !errors, "and the call after it reports EOF");
}

static void test_stale_output_is_still_dropped_outside_a_drain(void)
{
    // A flush cancelled a drain: the frame and the EOS the codec had already
    // finished for it may still be reported. Neither belongs to the new
    // generation, and the EOS must not pre-empt the drain that has not
    // started.
    reset(1);
    flush();
    deliver(1, tagged(40000) - ((int64_t)1 << MEDIACODEC_GENERATION_SHIFT), 1, 0);
    deliver(2, 0, 0, EOS_FLAG);
    int ret = receive(false);
    check(ret == AVERROR(EAGAIN) && !codec.frames && !ctx.eos,
          "output from before the flush yields neither a frame nor EOF");
    check(codec.releases == 1 && released_unrendered(0, 2),
          "the buffer the flush had taken back is not given back again: the codec may have "
          "put a new frame in it; one with a timestamp of the codec's own is");

    // The new generation's own drain then ends on its own EOS.
    queue_eos();
    deliver(3, tagged(0), 0, EOS_FLAG);
    check(receive(true) == AVERROR_EOF && released_unrendered(1, 3) && !errors,
          "the drain that follows ends on the EOS it asked for");
}

static void test_synchronous_mode_reads_only_the_flag(void)
{
    // The polled decoder never tagged timestamps, so the generation means
    // nothing to it; an EOS at timestamp 0 ends its drain whatever the
    // count says.
    reset(0);
    ctx.async_generation = 3;
    queue_eos();
    deliver(9, 0, 0, EOS_FLAG);
    check(receive(true) == AVERROR_EOF && released_unrendered(0, 9) && !errors,
          "the synchronous decoder ends its drain on the flag alone");
}

static void test_drain_takes_every_event_it_was_woken_for(void)
{
    // The format change, the last frame and the EOS all reported before the
    // decoder is asked: no further report comes, so EAGAIN here would be the
    // last answer.
    reset(1);
    queue_eos();
    deliver(MEDIACODEC_ASYNC_FORMAT_CHANGED, 0, 0, 0);
    deliver(1, tagged(40000), 1, 0);
    deliver(2, tagged(0), 0, EOS_FLAG);
    check(receive(true) == 0 && codec.frames == 1,
          "a format change is not answered EAGAIN with the last frame queued behind it");
    check(receive(true) == AVERROR_EOF, "and the drain ends");
}

static void test_format_change_survives_a_flush(void)
{
    // MediaCodec does not report its output format again after a flush.
    reset(1);
    deliver(1, tagged(40000), 1, 0);
    deliver(MEDIACODEC_ASYNC_FORMAT_CHANGED, 0, 0, 0);
    deliver(2, tagged(80000), 1, 0);
    flush();
    MediaCodecAsyncOutput o;
    check(av_fifo_can_read(ctx.async_output) == 1 && av_fifo_read(ctx.async_output, &o, 1) >= 0 &&
          o.index == MEDIACODEC_ASYNC_FORMAT_CHANGED,
          "a flush keeps a format change not taken in yet, and only that");
    flush();
    check(!av_fifo_can_read(ctx.async_output), "a flush makes up no format change");
}

// Queue an access unit and return the timestamp the codec was given.
static int64_t queue_unit(int64_t pts_us, int64_t dts_us)
{
    static uint8_t payload[16];
    int32_t slot = 0;
    AVPacket pkt = { .data = payload, .size = sizeof(payload), .pts = pts_us, .dts = dts_us };
    if (ctx.async_mode)
        fifo_push(ctx.async_input, &slot);
    check(ff_mediacodec_dec_send(&avctx, &ctx, &pkt, true) == sizeof(payload),
          "an access unit is queued");
    return codec.queued_pts;
}

static void test_timestamps_of_any_size(void)
{
    // A stream stamped with the time of day, one from before the epoch, and
    // one that jumps between them; and a session of many seeks. The codec
    // must be able to convert what it is given to nanoseconds, and each
    // frame must come back with its own time.
    static const int64_t times[] = { 0, -400000, 1766400000000000, 1766400000040000,
                                     -1766400000000000, 8796093022200, 8796093022210 };
    reset(1);
    for (int i = 0; i < 2000; i++) {
        int64_t pts = times[i % 7];
        int64_t given = queue_unit(pts, pts);
        check(given <= INT64_MAX / 1000 && given >= INT64_MIN / 1000,
              "the timestamp given to the codec fits 64 bits in nanoseconds");
        codec.frames = 0;
        deliver(1, given, 1, 0);
        check(receive(false) == 0 && codec.frames == 1 && codec.frame_pts[0] == pts,
              "a frame comes out with the timestamp it went in with");
        // The same report again after a seek is stale.
        flush();
        deliver(1, given, 1, 0);
        check(receive(false) == AVERROR(EAGAIN) && codec.frames == 1,
              "output from before a seek is not shown after it");
    }
}

// The access units of an I P B B P B B stream in decode order, by their
// display positions, which is the order they come out in. The last one out is
// a P, two before the end in decode order. A frame is shown DELAY frames after
// its DTS at the earliest.
enum { UNITS = 7, DELAY = 1, FD = 40000 };
static const int display[UNITS] = { 0, 3, 1, 2, 6, 4, 5 };

static int decoded_at(int position)
{
    for (int i = 0; i < UNITS; i++)
        if (display[i] == position)
            return i;
    check(false, "every display position is decoded");
    return -1;
}

// Queue the stream; given[i] is what the codec was given for the unit at
// decode position i. A unit's DTS is its decode position. Of its PTS, the
// display position two frames on, the packet carries what `has_pts` says.
static void queue_stream(int64_t given[UNITS], const bool has_pts[UNITS], bool has_dts)
{
    avctx.has_b_frames = DELAY;
    for (int i = 0; i < UNITS; i++) {
        given[i] = queue_unit(has_pts[i] ? (display[i] + 2) * (int64_t)FD : AV_NOPTS_VALUE,
                              has_dts ? i * (int64_t)FD : AV_NOPTS_VALUE);
        for (int j = 0; j < i; j++)
            check(given[i] != given[j], "no two access units go in with one timestamp");
    }
}

static void output(const int64_t given[UNITS], int position)
{
    deliver(position + 1, given[decoded_at(position)], 1, 0);
    int before = codec.frames;
    check(receive(true) == 0 && codec.frames == before + 1, "a frame comes out");
}

static const bool all_pts[UNITS] = { 1, 1, 1, 1, 1, 1, 1 };
static const bool no_pts[UNITS] = { 0 };

static void test_a_stream_without_pts(int async_mode)
{
    // H.264 in AVI: every packet has a DTS and none a PTS. The frames come
    // out reordered and, from the first on, each has the DTS that lies the
    // stream's reordering delay after its place, as from a decoder of
    // FFmpeg's own: a DTS precedes its PTS by that. Nothing was queued that
    // late for the last ones.
    int64_t given[UNITS];
    for (int round = 0; round < 2; round++) {
        if (!round)
            reset(async_mode);
        else
            flush(); // and after a seek
        codec.frames = 0;
        codec.sync_head = codec.sync_count = 0;
        queue_stream(given, no_pts, true);
        for (int i = 0; i < UNITS; i++) {
            output(given, i);
            check(codec.frame_pts[i] == (i + DELAY < UNITS ? (i + DELAY) * (int64_t)FD :
                                         AV_NOPTS_VALUE),
                  "without a PTS the frames get the decode times, in display order");
        }
    }
}

static void test_a_stream_that_lacks_some_pts(int async_mode)
{
    // MPEG program streams stamp only some pictures. The others come out
    // without a timestamp instead of at 0 or at one that looks real: the P
    // at decode position 4, whose DTS is the PTS of the frame shown third.
    static const bool some[UNITS] = { 1, 1, 1, 1, 0, 1, 0 };
    int64_t given[UNITS];
    for (int has_dts = 0; has_dts < 2; has_dts++) {
        reset(async_mode);
        queue_stream(given, some, has_dts);
        for (int i = 0; i < UNITS; i++) {
            int64_t want = some[decoded_at(i)] ? (i + 2) * (int64_t)FD : AV_NOPTS_VALUE;
            output(given, i);
            check(codec.frame_pts[i] == want,
                  "a frame has its packet's PTS or, when that had none, none");
        }
    }

    // The first PTS comes after packets without one, which are still in the
    // codec: they were given their DTS, but that is not when they are shown.
    static const bool late[UNITS] = { 0, 0, 1, 1, 1, 1, 1 };
    reset(async_mode);
    queue_stream(given, late, true);
    for (int i = 0; i < UNITS; i++) {
        int64_t want = late[decoded_at(i)] ? (i + 2) * (int64_t)FD : AV_NOPTS_VALUE;
        output(given, i);
        check(codec.frame_pts[i] == want, "packets before the first PTS come out without one");
    }

    // Neither a PTS nor a DTS on any packet (a raw stream).
    reset(async_mode);
    queue_stream(given, no_pts, false);
    for (int i = 0; i < UNITS; i++) {
        output(given, i);
        check(codec.frame_pts[i] == AV_NOPTS_VALUE, "no timestamp in, none out");
    }
}

// How long the drain waits from now until it reports EOF; -1 when it does not
// within ten seconds.
static int64_t drain_time(void)
{
    int64_t start = now_us;
    while (now_us - start < 10000000) {
        int ret = receive(true);
        if (ret == AVERROR_EOF)
            return now_us - start;
        check(ret == AVERROR(EAGAIN), "nothing but the end is waited for");
    }
    return -1;
}

static void test_a_codec_that_never_reports_the_end(int async_mode)
{
    // Whatever timestamps the stream has: with a frame still to come the
    // codec has all the time it takes, and once the last one is out 100 ms.
    static const struct {
        const char *what;
        bool pts[UNITS];
        bool dts;
    } streams[] = {
        { "with PTS",         { 1, 1, 1, 1, 1, 1, 1 }, true },
        { "without PTS",      { 0 },                   true },
        { "with some PTS",    { 1, 1, 1, 1, 0, 1, 1 }, true },
        { "without PTS, DTS", { 0 },                   false },
    };
    char what[200];
    for (int n = 0; n < 4; n++) {
        for (int out = UNITS - 3; out <= UNITS; out++) {
            // `out` frames came out, some before and some after the EOS went
            // in, and then nothing more.
            for (int before = 0; before <= out; before += out) {
                int64_t given[UNITS];
                reset(async_mode);
                queue_stream(given, streams[n].pts, streams[n].dts);
                for (int i = 0; i < before; i++)
                    output(given, i);
                now_us += 5000000;
                queue_eos();
                for (int i = before; i < out; i++)
                    output(given, i);
                int64_t took = drain_time();
                snprintf(what, sizeof(what), "%s, %d of %d frames out, %d before the end: "
                         "the drain %s (%" PRId64 " us)", streams[n].what, out, UNITS, before,
                         out < UNITS ? "waits for the rest" : "ends after 100 ms", took);
                check(out < UNITS ? took == -1 : took == 100000, what);
                if (out < UNITS) {
                    // Slow, not stuck.
                    for (int i = out; i < UNITS; i++)
                        output(given, i);
                    check(drain_time() == 100000, "a slow codec's last frames are not lost");
                }
                check(codec.frames == UNITS, "every frame was delivered");
                check(receive(true) == AVERROR_EOF, "the decoder stays at EOF");
            }
        }
    }

    // Decode-order PTS (an MP4 without composition offsets): the frame with
    // the largest one, a B-frame, is out before its anchor.
    int64_t given[4];
    static const int shown[4] = { 0, 2, 3, 1 }; // decode positions, in display order
    reset(async_mode);
    for (int i = 0; i < 4; i++)
        given[i] = queue_unit(i * (int64_t)FD, i * (int64_t)FD);
    queue_eos();
    for (int i = 0; i < 3; i++) {
        deliver(i + 1, given[shown[i]], 1, 0);
        check(receive(true) == 0, "a frame comes out");
    }
    check(drain_time() == -1, "the anchor of the last B-frames is waited for");
    deliver(4, given[shown[3]], 1, 0);
    check(receive(true) == 0 && drain_time() == 100000, "and the drain ends after it");

    // A seek takes the deadline back.
    flush();
    check(receive(true) == AVERROR(EAGAIN), "a flushed decoder is not at its end");

    // An end of stream that does come is taken at once.
    reset(async_mode);
    int64_t unused[UNITS];
    queue_stream(unused, all_pts, true);
    queue_eos();
    deliver(9, tagged(0), 0, EOS_FLAG);
    check(drain_time() == 0, "an end of stream the codec reports ends the drain at once");
}

int main(void)
{
    test_drain_after_a_flush_ends_on_an_unechoed_eos();
    test_drain_without_a_flush_is_unchanged();
    test_echoed_eos_keeps_its_frame();
    test_stale_output_is_still_dropped_outside_a_drain();
    test_synchronous_mode_reads_only_the_flag();
    test_drain_takes_every_event_it_was_woken_for();
    test_format_change_survives_a_flush();
    test_timestamps_of_any_size();
    for (int async_mode = 0; async_mode < 2; async_mode++) {
        test_a_stream_without_pts(async_mode);
        test_a_stream_that_lacks_some_pts(async_mode);
        test_a_codec_that_never_reports_the_end(async_mode);
    }
    puts("PASS: a MediaCodec drain ends on the end-of-stream flag whatever "
         "timestamp the codec put on it, and stale output is still dropped; "
         "a format change outlives a flush, and timestamps of any size and any number "
         "of seeks keep frames apart; a codec that reports no end of stream has 100 ms "
         "after its last frame, a slow one all its time; packets without a PTS get their "
         "decode times in display order, or no timestamp where others have one");
    return 0;
}
