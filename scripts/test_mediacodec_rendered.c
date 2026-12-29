// Behavioral regressions for the production rendered-frame feedback ring
// extracted by test_mediacodec_rendered.sh: the codec-thread producer, the
// consumer av_mediacodec_drain_rendered hands the VO, the source string, and
// which codec is asked to report. The codec context is a fake carrying the
// fields they use.
#include <errno.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define AVERROR(e) (-(e))
#define FF_MEDIACODEC_RENDERED_RING 64

typedef struct AVMediaCodecRendered {
    int64_t media_time_us;
    int64_t system_nano;
} AVMediaCodecRendered;

enum AVMediaType { AVMEDIA_TYPE_VIDEO, AVMEDIA_TYPE_AUDIO };
#define AV_LOG_VERBOSE 40
#define AV_LOG_WARNING 24
#define av_err2str(e) ""
#define av_log(...) ((void)0)

typedef struct AVCodecContext {
    enum AVMediaType codec_type;
} AVCodecContext;

typedef struct FFAMediaCodec FFAMediaCodec;
typedef void (*FFAMediaCodecOnFrameRendered)(FFAMediaCodec *codec, void *userdata,
                                             int64_t media_time_us, int64_t system_nano);

// The codec's answer to a registration, and the callback it was given.
static int registration;
static FFAMediaCodecOnFrameRendered registered;

static int ff_AMediaCodec_setOnFrameRenderedCallback(FFAMediaCodec *codec,
                                                     FFAMediaCodecOnFrameRendered callback,
                                                     void *userdata)
{
    registered = callback;
    return registration;
}

typedef struct MediaCodecDecContext MediaCodecDecContext;

// The asynchronous registration: whether it was asked for and its answer.
typedef struct AVFifo { int unused; } AVFifo;
enum { AV_FIFO_FLAG_AUTO_GROW = 1 };
typedef struct MediaCodecAsyncOutput { int32_t index; } MediaCodecAsyncOutput;
typedef struct FFAMediaCodecOnAsyncNotifyCallback {
    void (*onAsyncInputAvailable)(void), (*onAsyncOutputAvailable)(void);
    void (*onAsyncFormatChanged)(void), (*onAsyncError)(void);
} FFAMediaCodecOnAsyncNotifyCallback;
static void mediacodec_dec_on_input_available(void) {}
static void mediacodec_dec_on_output_available(void) {}
static void mediacodec_dec_on_format_changed(void) {}
static void mediacodec_dec_on_error(void) {}
static int async_registration;
static AVFifo *av_fifo_alloc2(size_t nb, size_t size, unsigned flags)
{
    return calloc(1, sizeof(AVFifo));
}
static void av_fifo_freep2(AVFifo **fifo)
{
    free(*fifo);
    *fifo = NULL;
}
static int ff_AMediaCodec_setAsyncNotifyCallback(FFAMediaCodec *codec,
                                                 const FFAMediaCodecOnAsyncNotifyCallback *callback,
                                                 void *userdata)
{
    return async_registration;
}

struct MediaCodecDecContext {
    const char *rendered_source;
    AVMediaCodecRendered rendered[FF_MEDIACODEC_RENDERED_RING];
    atomic_uint rendered_head;
    atomic_uint rendered_tail;
    void *surface;
    bool use_ndk_codec;
    bool use_async;
    int async_mode, async_generation;
    AVFifo *async_input, *async_output;
    FFAMediaCodec *codec;
};

typedef struct MediaCodecBuffer {
    MediaCodecDecContext *ctx;
} AVMediaCodecBuffer;

#include "mediacodec_rendered.inc"

static void check(bool ok, const char *scenario)
{
    if (!ok) {
        fprintf(stderr, "FAIL: %s\n", scenario);
        exit(1);
    }
}

static MediaCodecDecContext ctx;
static AVMediaCodecBuffer buffer = { &ctx };

static void reset(const char *source)
{
    memset(&ctx, 0, sizeof(ctx));
    ctx.rendered_source = source;
}

static void test_reports_drain_in_delivery_order(void)
{
    AVMediaCodecRendered out[8];
    reset("jni");
    check(av_mediacodec_drain_rendered(&buffer, out, 8) == 0,
          "an idle ring drains nothing");
    for (int n = 0; n < 5; n++)
        check(mediacodec_dec_rendered_push(&ctx, 1000 * n, 2000 * n) == 1,
              "a report fits while the ring has room");
    check(av_mediacodec_drain_rendered(&buffer, out, 3) == 3 &&
          out[0].media_time_us == 0 && out[2].media_time_us == 2000 &&
          out[2].system_nano == 4000,
          "a bounded drain returns the oldest reports first");
    check(av_mediacodec_drain_rendered(&buffer, out, 8) == 2 &&
          out[0].media_time_us == 3000 && out[1].media_time_us == 4000,
          "the next drain continues where the bounded one stopped");
    check(av_mediacodec_drain_rendered(&buffer, out, 8) == 0,
          "a drained ring is empty");
    check(strcmp(av_mediacodec_rendered_source(&buffer), "jni") == 0,
          "the source names the registered callback");
}

static void test_full_ring_drops_the_newest(void)
{
    AVMediaCodecRendered out[FF_MEDIACODEC_RENDERED_RING + 8];
    reset("jni");
    for (int n = 0; n < FF_MEDIACODEC_RENDERED_RING + 3; n++)
        mediacodec_dec_rendered_push(&ctx, n, n);
    int n = av_mediacodec_drain_rendered(&buffer, out, FF_MEDIACODEC_RENDERED_RING + 8);
    check(n == FF_MEDIACODEC_RENDERED_RING &&
          out[0].media_time_us == 0 &&
          out[FF_MEDIACODEC_RENDERED_RING - 1].media_time_us == FF_MEDIACODEC_RENDERED_RING - 1,
          "the ring keeps the oldest reports, so a stalled consumer still sees what came first");
    check(mediacodec_dec_rendered_push(&ctx, 500, 500) == 1 &&
          av_mediacodec_drain_rendered(&buffer, out, 8) == 1 && out[0].media_time_us == 500,
          "the ring wraps and accepts reports again once drained");
}

static void test_feedback_off_is_enosys(void)
{
    AVMediaCodecRendered out[4];
    reset("off:api");
    mediacodec_dec_rendered_push(&ctx, 1, 1);
    check(av_mediacodec_drain_rendered(&buffer, out, 4) == AVERROR(ENOSYS),
          "a codec without feedback answers ENOSYS, whatever the ring holds");
    check(strcmp(av_mediacodec_rendered_source(&buffer), "off:api") == 0,
          "the source explains why feedback is off");
    reset("jni");
    check(av_mediacodec_drain_rendered(&buffer, out, -1) == AVERROR(EINVAL),
          "a negative capacity is rejected");
}

// One producer racing one consumer across many wraps: every report drained is
// one that was pushed, in push order, with none repeated. The producer
// retries a full ring, which the production callback never does; the retry
// only keeps the sequence dense so gaps would be visible.
static void *producer(void *arg)
{
    for (int n = 0; n < 20000; n++) {
        while (!mediacodec_dec_rendered_push(&ctx, n, n))
            sched_yield();
    }
    return arg;
}

static void test_single_producer_single_consumer_is_lossless_when_drained(void)
{
    AVMediaCodecRendered out[16];
    pthread_t thread;
    reset("jni");
    check(pthread_create(&thread, NULL, producer, NULL) == 0, "producer thread starts");
    int64_t expect = 0;
    while (expect < 20000) {
        int n = av_mediacodec_drain_rendered(&buffer, out, 16);
        for (int i = 0; i < n; i++) {
            check(out[i].media_time_us == expect && out[i].system_nano == expect,
                  "reports drain in push order without duplicates or gaps");
            expect++;
        }
        if (!n)
            sched_yield();
    }
    pthread_join(thread, NULL);
    check(av_mediacodec_drain_rendered(&buffer, out, 16) == 0,
          "nothing is left once every pushed report has drained");
}

// Registers what a decoder does between configure and start; [async_answer] is
// the codec's to the asynchronous callback, [answer] its to the listener.
static const char *register_rendered(bool async, int async_answer, void *surface, int answer)
{
    AVCodecContext avctx = { AVMEDIA_TYPE_VIDEO };
    reset(NULL);
    ctx.use_async = async;
    async_registration = async_answer;
    ctx.surface = surface;
    registration = answer;
    registered = NULL;
    register_callbacks(&avctx, &ctx);
    av_fifo_freep2(&ctx.async_input);
    av_fifo_freep2(&ctx.async_output);
    return ctx.rendered_source;
}

static void test_a_synchronous_java_codec_gets_no_listener(void)
{
    AVMediaCodecRendered out[4];
    int surface;
    check(!strcmp(register_rendered(false, 0, &surface, 0), "off:sync") && !registered,
          "a synchronous Java codec is asked for no reports, which would stop its looper");
    check(av_mediacodec_drain_rendered(&buffer, out, 4) == AVERROR(ENOSYS),
          "and the player learns that none will come");
    check(!strcmp(register_rendered(true, AVERROR(ENOSYS), &surface, 0), "off:sync") && !registered,
          "nor is one that refused to run asynchronously");
    check(!strcmp(register_rendered(true, 0, &surface, 0), "jni") && registered,
          "an asynchronous Java codec reports");
    registered(NULL, &ctx, 7, 8);
    check(av_mediacodec_drain_rendered(&buffer, out, 4) == 1 && out[0].media_time_us == 7,
          "and its reports reach the player");
    check(!strcmp(register_rendered(true, 0, &surface, AVERROR(ENOSYS)), "off:api"),
          "a wrapper without the callback says so");
    check(!strcmp(register_rendered(true, 0, &surface, AVERROR(EINVAL)), "off:codec"),
          "a codec that refuses the listener says so");
    check(!strcmp(register_rendered(true, 0, NULL, 0), "off:surface") && !registered,
          "a codec without a surface renders nothing to report");
}

int main(void)
{
    test_reports_drain_in_delivery_order();
    test_full_ring_drops_the_newest();
    test_feedback_off_is_enosys();
    test_single_producer_single_consumer_is_lossless_when_drained();
    test_a_synchronous_java_codec_gets_no_listener();
    puts("PASS: rendered-frame reports drain in order, a full ring drops the "
         "newest, a codec without feedback answers ENOSYS, and a synchronous "
         "Java codec is asked for none");
    return 0;
}
