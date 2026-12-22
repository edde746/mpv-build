// Behavioral test for the hwdec fallback after a decode-error burst (patch
// 0025), extracted by test_vd_hwdec_fallback.sh from video/decode/vd_lavc.c.
//
// Packets go in as lavc_process() sends them. A decoder that delivered frames
// may fail up to the next keyframe and through one whole keyframe interval;
// the keyframe after that must reach the next decoding method unconsumed. One
// still probing, which includes the next method after a fallback, is given up
// after --hwdec-software-fallback errors.
#include <errno.h>
#include <limits.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define AVERROR(e) (-(e))
#define AVERROR_EOF (-1000)
#define AVERROR_INVALIDDATA (-1001)
#define AVDISCARD_ALL 48
#define MP_WARN(...) ((void)0)
#define MP_DBG(...) ((void)0)
#define MP_TARRAY_APPEND(ctx, arr, n, v) ((void)(v), (n)++)

struct demux_packet { bool keyframe; };
typedef struct AVPacket { int unused; } AVPacket;
typedef struct AVCodecContext { int skip_frame; bool broken; } AVCodecContext;
struct hwdec_opts { int software_fallback; };
struct mp_filter { void *priv; void *packet_pool; };
typedef struct lavc_ctx {
    AVCodecContext *avctx;
    AVPacket *avpkt;
    struct hwdec_opts *hwdec_opts;
    int codec_timebase;
    bool use_hwdec, hwdec_failed, hwdec_notified, hw_probing;
    int hwdec_fail_count, hwdec_err_keyframes;
    bool intra_only;       // these two only in linux's mpv pin
    int wait_for_keyframe;
    void *delay_queue[1];
    struct demux_packet *sent_packets[1], *requeue_packets[1];
    int num_delay_queue, num_sent_packets, num_requeue_packets;
} vd_ffmpeg_ctx;

static void talloc_free(void *p) {}
static void reset_avctx(struct mp_filter *vd) {}
static void prepare_decoding(struct mp_filter *vd) {}
static void mp_set_av_packet(AVPacket *dst, struct demux_packet *src, int *tb) {}
static struct demux_packet *demux_copy_packet(void *pool, struct demux_packet *p) { return p; }
static int avcodec_send_packet(AVCodecContext *c, const AVPacket *p)
{
    return c->broken ? AVERROR_INVALIDDATA : 0;
}

#include "fallback_defines.inc"
#include "fallback.inc"

static AVPacket avpkt;
static AVCodecContext avctx;
static struct hwdec_opts opts = {3};
static vd_ffmpeg_ctx ctx;
static struct mp_filter vd = {.priv = &ctx};
static int failures;

static void start(bool probing)
{
    avctx = (AVCodecContext){0};
    ctx = (vd_ffmpeg_ctx){.avctx = &avctx, .avpkt = &avpkt, .hwdec_opts = &opts,
                          .use_hwdec = true, .hw_probing = probing,
                          .hwdec_notified = true};
}

// Sends broken packets from position "from" with a keyframe every gop packets,
// up to the one that is refused or makes the decoder count as failed. Returns
// its position, or -1 if there was none.
static int run(int from, int count, int gop, bool *consumed)
{
    avctx.broken = true;
    for (int n = from; n < from + count; n++) {
        struct demux_packet pkt = {n % gop == 0};
        int r = send_packet(&vd, &pkt);
        if (ctx.hwdec_failed) {
            *consumed = r != AVERROR(EAGAIN);
            return n;
        }
    }
    return -1;
}

static void expect(const char *what, int got, int want)
{
    if (got != want) {
        printf("FAIL: %s: %d, expected %d\n", what, got, want);
        failures++;
    }
}

int main(void)
{
    bool consumed;

    start(false);
    expect("burst from 10, keyframe every 48", run(10, 500, 48, &consumed), 96);
    expect("the keyframe is left for the next method", consumed, false);

    start(false);
    expect("a burst that ends at the next keyframe", run(10, 38, 48, &consumed), -1);

    start(false);
    expect("no keyframes", run(1, 500, 10000, &consumed), HWDEC_ERR_MAX_RUN);

    start(true);
    expect("probing", run(1, 500, 48, &consumed), 3);

    start(false);
    opts.software_fallback = INT_MAX;
    ctx.hwdec_fail_count = INT_MAX - 1; // a frame could not be downloaded
    handle_err(&vd);
    expect("a failed download falls back at once", ctx.hwdec_failed, true);
    opts.software_fallback = 3;

    // Seeking about a spot that fails does not add up keyframes.
    start(false);
    for (int n = 0; n < 5; n++) {
        expect("seek into a failing spot", run(0, 20, 48, &consumed), -1);
        flush_all(&vd);
    }

    // Every packet is a keyframe: the configured error count still holds.
    start(false);
    expect("intra-only", run(0, 500, 1, &consumed), 3);
    expect("intra-only: left for the next method", consumed, false);

    if (!failures)
        puts("hwdec falls back at a keyframe");
    return failures != 0;
}
