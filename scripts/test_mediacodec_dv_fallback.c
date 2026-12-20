// End-to-end regression tests for Android MediaCodec Dolby Vision base-layer
// fallback across FFmpeg (dovi_convert + mediacodecdec) and mpv (vd_lavc),
// compiled verbatim from the patched trees by test_mediacodec_dv_fallback.sh.
#include <assert.h>
#include <errno.h>
#include <inttypes.h>
#include <limits.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// --- Minimal shared FFmpeg + mpv types for the extracted production code

#define CONFIG_HEVC_MEDIACODEC_DECODER 1
#define CONFIG_LIBDOVI 1

#define AVERROR(e) (-(e))
#define AVERROR_EOF (-0x20464F45)
#define AVERROR_EXTERNAL (-0x54584520)
#define AVERROR_BUG (-0x21475542)
#define AVERROR_UNKNOWN (-0x4E4B4E55)

#define AV_LOG_INFO 32
#define AV_LOG_VERBOSE 40
#define AV_CODEC_ID_H264 27
#define AV_CODEC_ID_HEVC 173
#define AVMEDIA_TYPE_VIDEO 0
#define AV_CODEC_PROP_INTRA_ONLY (1 << 0)
#define AV_CODEC_FLAG_BITEXACT (1 << 23)
#define AV_CODEC_FLAG_OUTPUT_CORRUPT (1 << 3)
#define AV_CODEC_FLAG2_FAST (1 << 0)
#define AV_CODEC_EXPORT_DATA_FILM_GRAIN (1 << 3)
#define AV_HWACCEL_FLAG_IGNORE_LEVEL (1 << 0)
#define AV_HWACCEL_FLAG_ALLOW_PROFILE_MISMATCH (1 << 1)
#define AV_HWACCEL_FLAG_UNSAFE_OUTPUT (1 << 3)
#define AV_OPT_SEARCH_CHILDREN (1 << 0)
#define AV_PIX_FMT_NONE (-1)
#define AV_PIX_FMT_MEDIACODEC 165
#define AV_PIX_FMT_YUV420P10 62
#define AV_VERSION_INT(a, b, c) (((a) << 16) | ((b) << 8) | (c))
#define LIBAVCODEC_VERSION_INT AV_VERSION_INT(62, 11, 100)

#define HWDEC_DELAY_QUEUE_COUNT 2
#define IMGFMT_CUDA 999
#define MP_FRAME_VIDEO 1
#define VO_CAP_FILM_GRAIN (1 << 0)
#define MSGL_V 50
#define MSGL_WARN 20
#define CONTROL_OK 1
#define CONTROL_TRUE 1
#define CONTROL_FALSE 0
#define CONTROL_ERROR (-1)
#define CONTROL_UNKNOWN (-2)

typedef struct AVRational { int num, den; } AVRational;
enum AVDiscard { AVDISCARD_DEFAULT = 0, AVDISCARD_NONREF = 8, AVDISCARD_ALL = 48 };
enum AVPixelFormat { _AV_PIX_FMT_DUMMY = 0 };
enum AVHWDeviceType { AV_HWDEVICE_TYPE_NONE = 0, AV_HWDEVICE_TYPE_MEDIACODEC = 9 };

typedef struct AVDOVIDecoderConfigurationRecord {
    uint8_t dv_version_major;
    uint8_t dv_version_minor;
    uint8_t dv_profile;
    uint8_t dv_level;
    uint8_t rpu_present_flag;
    uint8_t el_present_flag;
    uint8_t bl_present_flag;
    uint8_t dv_bl_signal_compatibility_id;
    uint8_t dv_md_compression;
} AVDOVIDecoderConfigurationRecord;

typedef struct AVCodec {
    const char *name;
    int id;
    const char *wrapper_name;
} AVCodec;

typedef struct AVCodecDescriptor {
    int props;
    const char *long_name;
} AVCodecDescriptor;

typedef struct AVBufferRef { int refcount; } AVBufferRef;

typedef struct AVFrame {
    AVBufferRef *buf[1];
    int64_t pts, pkt_dts, duration;
    int format;
    int width, height;
} AVFrame;

typedef struct AVPacket {
    int64_t pts;
    int seq;
} AVPacket;

typedef struct FFAMediaFormat {
    int profile;
    int level;
} FFAMediaFormat;

typedef struct MediaCodecDecContext {
    int opened;
} MediaCodecDecContext;

typedef struct MediaCodecH264DecContext {
    MediaCodecDecContext *ctx;
    int dolby_vision;
    int dv_p7_mode;
    int dv_filter;
    const char *dv_route;
    int dv_strip_hdr10plus;
    int operating_rate;
} MediaCodecH264DecContext;

typedef struct AVCodecContext {
    const AVCodec *codec;
    int codec_type;
    int codec_id;
    void *priv_data;
    void *opaque;
    AVRational pkt_timebase;
    int hwaccel_flags;
    AVBufferRef *hw_device_ctx;
    enum AVPixelFormat (*get_format)(struct AVCodecContext *, const enum AVPixelFormat *);
    int (*get_buffer2)(struct AVCodecContext *, AVFrame *, int);
    int flags, flags2;
    enum AVDiscard skip_loop_filter, skip_idct, skip_frame;
    int apply_cropping;
    int export_side_data;
    int has_b_frames;
    int width, height;
    const AVDOVIDecoderConfigurationRecord *test_dovi;
    // Recorded by our fake avcodec_open2 for assertions:
    char opened_mime[32];
    int opened_profile_override;
    int opened_dv_filter;
} AVCodecContext;

static int av_codec_is_encoder(const AVCodec *c) { return 0; }
static void av_log(void *ctx, int level, const char *fmt, ...) {}

static const AVDOVIDecoderConfigurationRecord *ff_dovi_get_conf(const AVCodecContext *avctx)
{
    return avctx ? avctx->test_dovi : NULL;
}

static void ff_AMediaFormat_setInt32(FFAMediaFormat *f, const char *key, int32_t value)
{
    if (!strcmp(key, "profile")) f->profile = value;
    else if (!strcmp(key, "level")) f->level = value;
}

// Configurable device DV decoder capabilities for ff_AMediaCodecList_getCodecNameByType.
static int dev_has_p5_dv, dev_has_p7_dv, dev_has_p8_dv;

static char *ff_AMediaCodecList_getCodecNameByType(const char *mime, int profile,
                                                   int encoder, int exact_profile,
                                                   void *log_ctx)
{
    if (strcmp(mime, "video/dolby-vision") != 0)
        return NULL;
    if (profile == (1 << 5) && dev_has_p5_dv) return strdup("c2.mtk.dvhe.stn.decoder");
    if (profile == (1 << 7) && dev_has_p7_dv) return strdup("c2.mtk.dvhe.dtb.decoder");
    if (profile == (1 << 8) && dev_has_p8_dv) return strdup("c2.mtk.dvhe.st.decoder");
    return NULL;
}

#include "ffmpeg_mediacodec_dv.inc"

// Public FFmpeg wrappers matching mediacodec.c
static const char *av_mediacodec_dv_route(const AVCodecContext *avctx)
{
    return ff_mediacodec_dec_dv_route(avctx);
}

static int av_mediacodec_dv_base_layer_fallback_eligible(const AVCodecContext *avctx)
{
    return ff_mediacodec_dec_dv_base_layer_fallback_eligible(avctx);
}

// --- Minimal mpv stubs for the extracted vd_lavc.c functions

typedef struct bstr { unsigned char *start; size_t len; } bstr;
#define BSTR_P(s) (int)((s).len), (s).start
static bstr bstr0(const char *s) { return (bstr){ (unsigned char *)s, s ? strlen(s) : 0 }; }
static bstr bstrdup(void *ctx, bstr s)
{
    unsigned char *p = malloc(s.len + 1);
    memcpy(p, s.start, s.len);
    p[s.len] = 0;
    return (bstr){ p, s.len };
}
static bool bstr_equals0(bstr a, const char *b) { return strlen(b) == a.len && !memcmp(a.start, b, a.len); }
static bool bstr_endswith0(bstr a, const char *s)
{
    size_t n = strlen(s);
    return a.len >= n && !memcmp(a.start + a.len - n, s, n);
}

#define talloc_free(p) free(p)
#define TA_FREEP(p) do { free(*(p)); *(p) = NULL; } while (0)
#define MP_TARRAY_APPEND(ctx, arr, num, val) do { \
    (arr) = realloc((arr), ((num) + 1) * sizeof(*(arr))); \
    (arr)[(num)++] = (val); \
} while (0)
#define MP_TARRAY_REMOVE_AT(arr, num, idx) do { \
    memmove(&(arr)[(idx)], &(arr)[(idx) + 1], ((num) - (idx) - 1) * sizeof(*(arr))); \
    (num)--; \
} while (0)
#define mp_assert(x) assert(x)
#define MP_WARN(ctx, ...) ((void)0)
#define MP_ERR(ctx, ...) ((void)0)
#define MP_INFO(ctx, ...) ((void)0)
#define MP_VERBOSE(ctx, ...) ((void)0)
#define MP_MSG(ctx, ...) ((void)0)
#define mp_msg(log, lev, ...) ((void)(lev))

struct mp_log { int dummy; };
struct m_config_cache { void *opts; };
struct mp_codec_params {
    const char *codec;
    const char *codec_desc;
    struct demux_packet *first_packet;
    const AVDOVIDecoderConfigurationRecord *dovi;
};
struct demux_packet {
    int seq;
};
struct mp_image {
    int imgfmt;
    void *planes[1];
    void *hwctx;
    double pts, dts, pkt_duration;
};
struct mp_frame {
    int type;
    struct mp_image *data;
};
#define MAKE_FRAME(t, d) ((struct mp_frame){ .type = (t), .data = (d) })
struct vo_driver { int caps; };
struct vo { const struct vo_driver *driver; };
struct mp_hwdec_devices { int dummy; };
struct mp_image_pool { int dummy; };
struct mp_decoder { struct mp_filter *f; int (*control)(struct mp_filter *, int, void *); };
struct mp_filter {
    void *priv;
    struct mp_log *log;
    void *packet_pool;
};

struct vd_lavc_params {
    bool fast;
    int film_grain;
    bool show_all;
    int skip_loop_filter, skip_idct, skip_frame, framedrop;
    int threads;
    bool bitexact, old_x264, apply_cropping, check_hw_profile;
    char **avopts;
    int dr;
};

struct hwdec_opts {
    int software_fallback;
    char **hwdec_api;
    char *hwdec_codecs;
    int hwdec_image_format;
    int hwdec_extra_frames;
    int hwdec_threads;
    int mediacodec_operating_rate;
};

struct hwdec_info {
    char name[64];
    char method_name[24];
    const AVCodec *codec;
    enum AVHWDeviceType lavc_device;
    bool copying;
    enum AVPixelFormat pix_fmt;
    bool use_hw_frames;
    bool use_hw_device;
    unsigned int flags;
    int auto_pos, rank;
};

enum lavc_busy_policy { LAVC_BUSY_UNEXPECTED = 0, LAVC_BUSY_WAKEUP };
struct lavc_state {
    bool eof_returned;
    bool packets_sent;
    enum lavc_busy_policy busy_policy;
};
struct vd_framedrop_stats { int64_t performed; int pending; };

typedef struct lavc_ctx {
    struct mp_log *log;
    struct m_config_cache *opts_cache;
    struct vd_lavc_params *opts;
    struct m_config_cache *hwdec_opts_cache;
    struct hwdec_opts *hwdec_opts;
    struct mp_codec_params *codec;
    AVCodecContext *avctx;
    AVFrame *pic;
    AVPacket *avpkt;
    bool use_hwdec;
    struct hwdec_info hwdec;
    bstr *attempted_hwdecs;
    int num_attempted_hwdecs;
    AVRational codec_timebase;
    enum AVDiscard skip_frame;
    bool flushing;
    struct lavc_state state;
    bool requeue_progress;
    const char *decoder;
    bool hwdec_failed;
    bool hwdec_notified;
    bool force_eof;
    bool intra_only;
    int framedrop_flags;
    int applied_operating_rate;
    bool hw_probing;
    bool sent_packets_overflow;
    struct demux_packet **sent_packets;
    int num_sent_packets;
    bool mediacodec_dv_fallback;
    bool mediacodec_dv_fallback_eligible;
    const char *hwdec_dv_route;
    struct demux_packet **requeue_packets;
    int num_requeue_packets;
    struct mp_image **delay_queue;
    int num_delay_queue;
    int max_delay_queue;
    struct vo *vo;
    struct mp_hwdec_devices *hwdec_devs;
    AVBufferRef *hwdec_dev;
    bool hwdec_request_reinit;
    int hwdec_fail_count;
    struct mp_image_pool *hwdec_swpool;
    AVBufferRef *cached_hw_frames_ctx;
    struct mp_decoder public;
} vd_ffmpeg_ctx;

// --- Scripted MediaCodec + FFmpeg decoder simulator

static const AVCodec codec_hevc_mc = { .name = "hevc_mediacodec", .id = AV_CODEC_ID_HEVC, .wrapper_name = "mediacodec" };
static const AVCodec codec_hevc_sw = { .name = "hevc", .id = AV_CODEC_ID_HEVC, .wrapper_name = NULL };
static const AVCodecDescriptor desc_hevc = { .props = 0, .long_name = "HEVC" };

typedef struct OpenRecord {
    char hwdec_name[64];
    char mime[32];
    int dolby_vision_opt;
    int dv_p7_mode_opt;
    int dv_filter;
    char dv_route[32];
    bool succeeded;
} OpenRecord;

static OpenRecord open_log[16];
static int open_log_count;
static int wakeup_calls;

// Scripted failure switches for the current test scenario
static bool fail_dv_open;
static bool fail_plain_hevc_open;
static bool fail_dv_decode_async;   // returns AVERROR_EXTERNAL on receive/send for DV decoder
static bool fail_plain_decode;
static bool stall_dv_decode;        // returns EAGAIN on receive (silent stall)
static int decoded_frames_count;
static int current_open_received_seqs[64];
static int current_open_received_count;
static int queued_for_output;

static int m_config_cache_update(struct m_config_cache *c) { return 0; }
static const AVCodec *avcodec_find_decoder_by_name(const char *name) { return &codec_hevc_sw; }
static const AVCodecDescriptor *avcodec_descriptor_get(int id) { return &desc_hevc; }
static AVRational mp_get_codec_timebase(struct mp_codec_params *c) { return (AVRational){1, 1000}; }
static void mp_set_avcodec_threads(struct mp_log *l, AVCodecContext *avctx, int t) {}
static AVFrame *av_frame_alloc(void) { return calloc(1, sizeof(AVFrame)); }
static void av_frame_free(AVFrame **f) { free(*f); *f = NULL; }
static void av_frame_unref(AVFrame *f) { memset(f, 0, sizeof(*f)); }
static AVPacket *av_packet_alloc(void) { return calloc(1, sizeof(AVPacket)); }
static void mp_free_av_packet(AVPacket **p) { free(*p); *p = NULL; }
static AVBufferRef *av_buffer_ref(AVBufferRef *r) { if (r) r->refcount++; return r; }
static void av_buffer_unref(AVBufferRef **r) { if (*r && --(*r)->refcount == 0) free(*r); *r = NULL; }
static int av_mediacodec_set_wakeup_callback(AVCodecContext *avctx, void (*cb)(void *), void *op)
{
    MediaCodecH264DecContext *s = avctx && avctx->codec == &codec_hevc_mc ? avctx->priv_data : NULL;
    return (s && s->ctx) ? 1 : AVERROR(ENOSYS);
}
static int av_mediacodec_input_drop_stats(AVCodecContext *avctx, int64_t *p, int *pend) { return AVERROR(ENOSYS); }
static void decoder_wakeup(void *opaque) {}
static void mp_filter_wakeup(struct mp_filter *vd) { wakeup_calls++; }
static void avcodec_flush_buffers(AVCodecContext *avctx) {}
static void reset_avctx(struct mp_filter *vd) {}
static void prepare_decoding(struct mp_filter *vd) {}
static void mp_codec_info_from_av(AVCodecContext *avctx, struct mp_codec_params *c) {}
static double mp_pts_from_av(int64_t pts, AVRational *tb) { return (double)pts; }
static int av_opt_set(void *obj, const char *name, const char *val, int flags) { return 0; }
static enum AVPixelFormat get_format_hwdec(AVCodecContext *a, const enum AVPixelFormat *f) { return AV_PIX_FMT_MEDIACODEC; }
static int get_buffer2_direct(AVCodecContext *a, AVFrame *p, int f) { return 0; }

static int av_opt_set_int(void *obj, const char *name, int64_t val, int flags)
{
    MediaCodecH264DecContext *s = obj;
    if (!strcmp(name, "dolby_vision")) { s->dolby_vision = (int)val; return 0; }
    if (!strcmp(name, "dv_p7_mode"))   { s->dv_p7_mode = (int)val; return 0; }
    if (!strcmp(name, "operating_rate")) { s->operating_rate = (int)val; return 0; }
    return -1;
}

static void mp_set_avopts(struct mp_log *log, AVCodecContext *avctx, char **avopts)
{
    if (avctx->codec != &codec_hevc_mc || !avctx->priv_data || !avopts)
        return;
    MediaCodecH264DecContext *s = avctx->priv_data;
    for (int i = 0; avopts[i] && avopts[i + 1]; i += 2) {
        if (!strcmp(avopts[i], "dolby_vision"))
            s->dolby_vision = atoi(avopts[i + 1]);
        else if (!strcmp(avopts[i], "dv_p7_mode")) {
            if (!strcmp(avopts[i + 1], "native")) s->dv_p7_mode = DV_P7_NATIVE;
            else if (!strcmp(avopts[i + 1], "convert")) s->dv_p7_mode = DV_P7_CONVERT;
            else if (!strcmp(avopts[i + 1], "strip")) s->dv_p7_mode = DV_P7_STRIP;
            else s->dv_p7_mode = DV_P7_AUTO;
        }
    }
}

static int mp_set_avctx_codec_headers(AVCodecContext *avctx, struct mp_codec_params *c)
{
    avctx->test_dovi = c->dovi;
    return 0;
}

static AVCodecContext *avcodec_alloc_context3(const AVCodec *codec)
{
    AVCodecContext *avctx = calloc(1, sizeof(*avctx));
    avctx->codec = codec;
    if (codec == &codec_hevc_mc) {
        MediaCodecH264DecContext *s = calloc(1, sizeof(*s));
        s->dolby_vision = 1; // FFmpeg default
        s->dv_p7_mode = DV_P7_AUTO;
        avctx->priv_data = s;
    }
    return avctx;
}

static void avcodec_free_context(AVCodecContext **pavctx)
{
    if (!*pavctx) return;
    AVCodecContext *avctx = *pavctx;
    if (avctx->codec == &codec_hevc_mc && avctx->priv_data) {
        MediaCodecH264DecContext *s = avctx->priv_data;
        free(s->ctx);
        free(s);
    }
    av_buffer_unref(&avctx->hw_device_ctx);
    free(avctx);
    *pavctx = NULL;
}

static int avcodec_open2(AVCodecContext *avctx, const AVCodec *codec, void *opts)
{
    assert(open_log_count < 16);
    OpenRecord *rec = &open_log[open_log_count++];
    memset(rec, 0, sizeof(*rec));
    struct mp_filter *vd = avctx->opaque;
    vd_ffmpeg_ctx *vctx = vd ? vd->priv : NULL;
    snprintf(rec->hwdec_name, sizeof(rec->hwdec_name), "%s",
             (vctx && vctx->use_hwdec) ? vctx->hwdec.name : "software");

    current_open_received_count = 0;
    queued_for_output = 0;

    if (codec == &codec_hevc_mc) {
        MediaCodecH264DecContext *s = avctx->priv_data;
        const char *mime = "video/hevc";
        int profile_override = 0;
        char *codec_name = NULL;
        FFAMediaFormat fmt = { 0 };

        rec->dolby_vision_opt = s->dolby_vision;
        rec->dv_p7_mode_opt = s->dv_p7_mode;

        // Run FFmpeg's REAL dolby_vision_override() verbatim!
        dolby_vision_override(avctx, &fmt, &mime, &profile_override, &codec_name);
        free(codec_name);

        snprintf(rec->mime, sizeof(rec->mime), "%s", mime);
        rec->dv_filter = s->dv_filter;
        snprintf(rec->dv_route, sizeof(rec->dv_route), "%s", s->dv_route ? s->dv_route : "");

        bool is_dv_mime = strcmp(mime, "video/dolby-vision") == 0;
        if ((is_dv_mime && fail_dv_open) || (!is_dv_mime && fail_plain_hevc_open)) {
            // Simulate ff_codec_close() freeing priv_data and clearing codec on open failure.
            free(s);
            avctx->priv_data = NULL;
            avctx->codec = NULL;
            rec->succeeded = false;
            return AVERROR_EXTERNAL;
        }

        s->ctx = calloc(1, sizeof(MediaCodecDecContext));
        s->ctx->opened = 1;
        snprintf(avctx->opened_mime, sizeof(avctx->opened_mime), "%s", mime);
        avctx->opened_profile_override = profile_override;
        avctx->opened_dv_filter = s->dv_filter;
        rec->succeeded = true;
        return 0;
    }

    snprintf(rec->mime, sizeof(rec->mime), "software");
    rec->succeeded = true;
    return 0;
}

static void mp_set_av_packet(AVPacket *dst, struct demux_packet *src, AVRational *tb)
{
    dst->pts = src ? src->seq : 0;
    dst->seq = src ? src->seq : -1;
}

static struct demux_packet *demux_copy_packet(void *pool, struct demux_packet *pkt)
{
    struct demux_packet *c = malloc(sizeof(*c));
    *c = *pkt;
    return c;
}
static void demux_packet_pool_push(void *pool, struct demux_packet *pkt) { free(pkt); }

static int avcodec_send_packet(AVCodecContext *avctx, const AVPacket *pkt)
{
    if (!pkt) return 0;
    bool is_dv = avctx->codec == &codec_hevc_mc && strcmp(avctx->opened_mime, "video/dolby-vision") == 0;
    if (is_dv && fail_dv_decode_async)
        return AVERROR_EXTERNAL;
    if (!is_dv && avctx->codec == &codec_hevc_mc && fail_plain_decode)
        return AVERROR_EXTERNAL;
    if (current_open_received_count < 64)
        current_open_received_seqs[current_open_received_count++] = pkt->seq;
    queued_for_output++;
    return 0;
}

static AVBufferRef frame_buf_token = { .refcount = 1 };

static int avcodec_receive_frame(AVCodecContext *avctx, AVFrame *pic)
{
    bool is_dv = avctx->codec == &codec_hevc_mc && strcmp(avctx->opened_mime, "video/dolby-vision") == 0;
    if (is_dv && fail_dv_decode_async)
        return AVERROR_EXTERNAL;
    if (is_dv && stall_dv_decode)
        return AVERROR(EAGAIN);
    if (!is_dv && avctx->codec == &codec_hevc_mc && fail_plain_decode)
        return AVERROR_EXTERNAL;
    if (queued_for_output <= 0)
        return AVERROR(EAGAIN);
    queued_for_output--;
    pic->buf[0] = &frame_buf_token;
    pic->pts = ++decoded_frames_count;
    return 0;
}

static struct mp_image *mp_image_from_av_frame(AVFrame *pic)
{
    return calloc(1, sizeof(struct mp_image));
}
static struct mp_image *mp_img_swap_to_native(struct mp_image *img) { return img; }
static struct mp_image *mp_image_hw_download(struct mp_image *img, struct mp_image_pool *p) { return calloc(1, sizeof(*img)); }
static void mp_image_unrefp(struct mp_image **img) { free(*img); *img = NULL; }

// Scripted select_and_set_hwdec matching Android's `hwdec=mediacodec,mediacodec-copy`
// ordering: tries hevc_mediacodec-mediacodec first, then hevc_mediacodec-mediacodec-copy,
// then software.
static void select_and_set_hwdec(struct mp_filter *vd)
{
    vd_ffmpeg_ctx *ctx = vd->priv;
    const struct {
        const char *name;
        const char *method;
        bool copying;
    } candidates[] = {
        { "hevc_mediacodec-mediacodec",      "mediacodec",      false },
        { "hevc_mediacodec-mediacodec-copy", "mediacodec-copy", true  },
    };

    ctx->use_hwdec = false;
    for (size_t i = 0; i < 2; i++) {
        bool attempted = false;
        for (int j = 0; j < ctx->num_attempted_hwdecs; j++) {
            if (bstr_equals0(ctx->attempted_hwdecs[j], candidates[i].name)) {
                attempted = true;
                break;
            }
        }
        if (attempted) continue;

        MP_TARRAY_APPEND(ctx, ctx->attempted_hwdecs, ctx->num_attempted_hwdecs,
                         bstrdup(ctx, bstr0(candidates[i].name)));
        ctx->use_hwdec = true;
        ctx->hwdec = (struct hwdec_info){
            .codec = &codec_hevc_mc,
            .copying = candidates[i].copying,
            .pix_fmt = candidates[i].copying ? AV_PIX_FMT_NONE : AV_PIX_FMT_MEDIACODEC,
            .use_hw_device = !candidates[i].copying,
        };
        snprintf(ctx->hwdec.name, sizeof(ctx->hwdec.name), "%s", candidates[i].name);
        snprintf(ctx->hwdec.method_name, sizeof(ctx->hwdec.method_name), "%s", candidates[i].method);
        if (ctx->hwdec.use_hw_device) {
            ctx->hwdec_dev = calloc(1, sizeof(AVBufferRef));
            ctx->hwdec_dev->refcount = 1;
        }
        return;
    }
}

static void init_avctx(struct mp_filter *vd);
static void uninit_avctx(struct mp_filter *vd);

#include "mpv_vd_lavc_dv.inc"

// --- Harness helpers

static AVDOVIDecoderConfigurationRecord make_dovi(uint8_t profile, uint8_t rpu,
                                                  uint8_t el, uint8_t bl,
                                                  uint8_t compat_id)
{
    AVDOVIDecoderConfigurationRecord d = { 0 };
    d.dv_profile = profile;
    d.rpu_present_flag = rpu;
    d.el_present_flag = el;
    d.bl_present_flag = bl;
    d.dv_bl_signal_compatibility_id = compat_id;
    return d;
}

typedef struct TestEnv {
    struct mp_filter vd;
    vd_ffmpeg_ctx ctx;
    struct mp_log log;
    struct vd_lavc_params opts;
    struct m_config_cache opts_cache;
    struct hwdec_opts hwdec_opts;
    struct m_config_cache hwdec_opts_cache;
    struct mp_codec_params codec;
    char *avopts[8];
} TestEnv;

static void env_init(TestEnv *e, const AVDOVIDecoderConfigurationRecord *dovi,
                     const char *dv_opt, const char *p7_mode)
{
    memset(e, 0, sizeof(*e));
    open_log_count = 0;
    wakeup_calls = 0;
    decoded_frames_count = 0;
    fail_dv_open = fail_plain_hevc_open = fail_dv_decode_async = fail_plain_decode = stall_dv_decode = false;

    int k = 0;
    if (dv_opt)  { e->avopts[k++] = "dolby_vision"; e->avopts[k++] = (char *)dv_opt; }
    if (p7_mode) { e->avopts[k++] = "dv_p7_mode";   e->avopts[k++] = (char *)p7_mode; }
    e->avopts[k] = NULL;

    e->opts.avopts = e->avopts;
    e->opts_cache.opts = &e->opts;
    e->hwdec_opts.software_fallback = 3;
    e->hwdec_opts_cache.opts = &e->hwdec_opts;
    e->codec.codec = "hevc";
    e->codec.dovi = dovi;

    e->vd.priv = &e->ctx;
    e->vd.log = &e->log;
    e->ctx.log = &e->log;
    e->ctx.opts_cache = &e->opts_cache;
    e->ctx.opts = &e->opts;
    e->ctx.hwdec_opts_cache = &e->hwdec_opts_cache;
    e->ctx.hwdec_opts = &e->hwdec_opts;
    e->ctx.codec = &e->codec;
    e->ctx.decoder = "hevc";
}

static void env_cleanup(TestEnv *e)
{
    uninit_avctx(&e->vd);
    for (int i = 0; i < e->ctx.num_attempted_hwdecs; i++)
        free(e->ctx.attempted_hwdecs[i].start);
    free(e->ctx.attempted_hwdecs);
}

static bool pump_until_frame(TestEnv *e, struct mp_frame *out)
{
    for (int step = 0; step < 32; step++) {
        memset(out, 0, sizeof(*out));
        int r = receive_frame(&e->vd, out);
        if (out->type == MP_FRAME_VIDEO) {
            free(out->data);
            return true;
        }
        if (r == AVERROR(EAGAIN))
            return false;
    }
    return false;
}

static const char *get_dv_route(TestEnv *e)
{
    const char *route = NULL;
    if (control(&e->vd, VDCTRL_GET_DV_ROUTE, &route) != CONTROL_TRUE)
        return NULL;
    return route;
}

// --- Test cases

// 1. Direct FFmpeg MediaCodec dolby_vision_override: P7 strip guaranteed when
//    dolby_vision=0 even with dv_p7_mode=convert, and when no DV decoder exists.
static void test_mediacodec_override_p7_and_p8(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p7 = make_dovi(7, 1, 1, 1, 6);
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    // P7 with dolby_vision=0 + dv_p7_mode=convert -> MUST strip and report base-layer
    {
        TestEnv e;
        env_init(&e, &p7, "0", "convert");
        reinit(&e.vd);
        assert(open_log_count == 1);
        assert(!strcmp(open_log[0].mime, "video/hevc"));
        assert(open_log[0].dv_filter == DV_FILTER_STRIP);
        assert(!strcmp(open_log[0].dv_route, "base-layer"));
        assert(!e.ctx.mediacodec_dv_fallback_eligible);
        env_cleanup(&e);
    }

    // P7 with dolby_vision=1 + dv_p7_mode=auto on a device with NO DV decoders -> MUST strip
    {
        dev_has_p7_dv = dev_has_p8_dv = 0;
        TestEnv e;
        env_init(&e, &p7, "1", "auto");
        reinit(&e.vd);
        assert(open_log_count == 1);
        assert(!strcmp(open_log[0].mime, "video/hevc"));
        assert(open_log[0].dv_filter == DV_FILTER_STRIP);
        assert(!strcmp(open_log[0].dv_route, "base-layer"));
        env_cleanup(&e);
        dev_has_p7_dv = dev_has_p8_dv = 1;
    }

    // P8 with dolby_vision=0 -> preserves base layer (DV_FILTER_NONE)
    {
        TestEnv e;
        env_init(&e, &p8, "0", "auto");
        reinit(&e.vd);
        assert(open_log_count == 1);
        assert(!strcmp(open_log[0].mime, "video/hevc"));
        assert(open_log[0].dv_filter == DV_FILTER_NONE);
        assert(!strcmp(open_log[0].dv_route, "base-layer"));
        env_cleanup(&e);
    }
}

// 2. P8 init failure -> retries mediacodec zero-copy on plain HEVC BEFORE
//    mediacodec-copy or software; preserves base layer and leaves vd-lavc-o intact.
static void test_p8_init_failure_fallback(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    TestEnv e;
    env_init(&e, &p8, "1", "auto");
    fail_dv_open = true;
    reinit(&e.vd);

    assert(open_log_count == 2);
    assert(!strcmp(open_log[0].hwdec_name, "hevc_mediacodec-mediacodec"));
    assert(!strcmp(open_log[0].mime, "video/dolby-vision"));
    assert(!open_log[0].succeeded);
    assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec"));
    assert(!strcmp(open_log[1].mime, "video/hevc"));
    assert(open_log[1].dolby_vision_opt == 0);
    assert(open_log[1].dv_filter == DV_FILTER_NONE);
    assert(open_log[1].succeeded);

    // vd-lavc-o was NOT mutated!
    assert(!strcmp(e.avopts[1], "1"));
    assert(e.ctx.use_hwdec && !strcmp(e.ctx.hwdec.method_name, "mediacodec"));

    struct demux_packet pkt = { .seq = 1 };
    assert(send_packet(&e.vd, &pkt) == 0);
    struct mp_frame out;
    assert(pump_until_frame(&e, &out));
    assert(!strcmp(get_dv_route(&e), "base-layer"));
    env_cleanup(&e);
}

// 3. P7 (dv_p7_mode=convert) init failure -> retries mediacodec with dolby_vision=0
//    and strips EL/RPU NALs (DV_FILTER_STRIP).
static void test_p7_init_failure_strips_el_rpu(void)
{
    dev_has_p5_dv = dev_has_p8_dv = 1;
    dev_has_p7_dv = 0; // P7 converts to P8.1 on P8 DV decoder
    AVDOVIDecoderConfigurationRecord p7 = make_dovi(7, 1, 1, 1, 6);

    TestEnv e;
    env_init(&e, &p7, "1", "convert");
    fail_dv_open = true;
    reinit(&e.vd);

    assert(open_log_count == 2);
    assert(!strcmp(open_log[0].mime, "video/dolby-vision"));
    assert(!strcmp(open_log[0].dv_route, "dv-decoder-p81"));
    assert(open_log[0].dv_filter == DV_FILTER_CONVERT);
    assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec"));
    assert(!strcmp(open_log[1].mime, "video/hevc"));
    assert(open_log[1].dv_filter == DV_FILTER_STRIP);
    assert(!strcmp(open_log[1].dv_route, "base-layer"));
    assert(open_log[1].succeeded);
    env_cleanup(&e);
}

// 4. P5 init failure -> NEVER retries plain HEVC; advances past mediacodec.
static void test_p5_excluded_on_init_and_async_error(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p5 = make_dovi(5, 1, 0, 1, 0);

    // 4a. Init failure on P5: tries mediacodec (DV), then mediacodec-copy (DV),
    // then software -- NEVER opens video/hevc!
    {
        TestEnv e;
        env_init(&e, &p5, "1", "auto");
        fail_dv_open = true;
        reinit(&e.vd);

        assert(open_log_count == 3);
        assert(!strcmp(open_log[0].hwdec_name, "hevc_mediacodec-mediacodec"));
        assert(!strcmp(open_log[0].mime, "video/dolby-vision"));
        assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec-copy"));
        assert(!strcmp(open_log[1].mime, "video/dolby-vision"));
        assert(!strcmp(open_log[2].hwdec_name, "software"));
        assert(!e.ctx.use_hwdec);
        env_cleanup(&e);
    }

    // 4b. Async error on P5: never retries plain HEVC; moves to mediacodec-copy.
    {
        TestEnv e;
        env_init(&e, &p5, "1", "auto");
        reinit(&e.vd);
        assert(open_log_count == 1);
        assert(!e.ctx.mediacodec_dv_fallback_eligible);

        fail_dv_decode_async = true;
        struct demux_packet p1 = { .seq = 10 }, p2 = { .seq = 20 }, p3 = { .seq = 30 };
        send_packet(&e.vd, &p1);
        send_packet(&e.vd, &p2);
        send_packet(&e.vd, &p3);
        struct mp_frame out;
        receive_frame(&e.vd, &out); // triggers fallback
        assert(open_log_count == 2);
        assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec-copy"));
        assert(!strcmp(open_log[1].mime, "video/dolby-vision"));
        env_cleanup(&e);
    }
}

// 5. Sony Bravia 8 II scenario: P8 DV decoder opens cleanly, errors asynchronously
//    after start() while probing -> retries mediacodec zero-copy on plain HEVC
//    BEFORE mediacodec-copy/software, replays buffered sent_packets, and exposes
//    "base-layer" via VDCTRL_GET_DV_ROUTE.
static void test_p8_async_error_replays_packets_before_copy_or_sw(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    TestEnv e;
    env_init(&e, &p8, "1", "auto");
    reinit(&e.vd);
    assert(open_log_count == 1);
    assert(!strcmp(open_log[0].mime, "video/dolby-vision"));
    assert(e.ctx.mediacodec_dv_fallback_eligible);
    assert(get_dv_route(&e) == NULL); // not notified before first frame

    // Codec reports async error (error_1100) before any frame is produced.
    fail_dv_decode_async = true;
    struct demux_packet p1 = { .seq = 101 }, p2 = { .seq = 102 }, p3 = { .seq = 103 };
    send_packet(&e.vd, &p1);
    send_packet(&e.vd, &p2);
    send_packet(&e.vd, &p3);
    assert(e.ctx.hwdec_failed);

    struct mp_frame out;
    assert(pump_until_frame(&e, &out));

    // Retried on the SAME mediacodec zero-copy hwdec with plain video/hevc!
    assert(open_log_count == 2);
    assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec"));
    assert(!strcmp(open_log[1].mime, "video/hevc"));
    assert(open_log[1].dolby_vision_opt == 0);
    assert(e.ctx.use_hwdec && !strcmp(e.ctx.hwdec.method_name, "mediacodec"));
    assert(!strcmp(get_dv_route(&e), "base-layer"));

    // Buffered sent_packets were replayed into the replacement plain HEVC decoder!
    assert(current_open_received_count >= 1);
    assert(current_open_received_seqs[0] == 101);
    env_cleanup(&e);
}

// 6. Plain HEVC also fails after DV fallback -> advances cleanly to mediacodec-copy
//    (with dolby_vision=0) and then software, never looping.
static void test_plain_hevc_failure_advances_to_copy_and_sw(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    TestEnv e;
    env_init(&e, &p8, "1", "auto");
    fail_dv_open = true;
    fail_plain_hevc_open = true;
    reinit(&e.vd);

    // 1: mediacodec DV -> fail
    // 2: mediacodec plain HEVC -> fail
    // 3: mediacodec-copy plain HEVC (keeps dolby_vision=0) -> fail
    // 4: software -> succeeds
    assert(open_log_count == 4);
    assert(!strcmp(open_log[0].hwdec_name, "hevc_mediacodec-mediacodec"));
    assert(!strcmp(open_log[0].mime, "video/dolby-vision"));
    assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec"));
    assert(!strcmp(open_log[1].mime, "video/hevc"));
    assert(!strcmp(open_log[2].hwdec_name, "hevc_mediacodec-mediacodec-copy"));
    assert(!strcmp(open_log[2].mime, "video/hevc"));
    assert(!strcmp(open_log[3].hwdec_name, "software"));
    assert(!e.ctx.use_hwdec);
    env_cleanup(&e);
}

// 7. Silent stalls (VDCTRL_FALLBACK_DV_BASE_LAYER):
//    - At open with buffered sent_packets: replays packets, need_seek=false,
//      wakes filter; second call returns CONTROL_FALSE.
//    - Mid-stream after frames delivered: need_seek=true, updates live route.
//    - On P5: returns CONTROL_FALSE.
static void test_silent_stalls_and_track_switch_reinit(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);
    AVDOVIDecoderConfigurationRecord p5 = make_dovi(5, 1, 0, 1, 0);

    // 7a. Silent stall at open on P8
    {
        TestEnv e;
        env_init(&e, &p8, "1", "auto");
        stall_dv_decode = true;
        reinit(&e.vd);

        struct demux_packet p1 = { .seq = 1 }, p2 = { .seq = 2 };
        assert(send_packet(&e.vd, &p1) == 0);
        assert(send_packet(&e.vd, &p2) == 0);
        struct mp_frame out;
        assert(!pump_until_frame(&e, &out)); // stalled (EAGAIN)

        bool need_seek = true;
        assert(control(&e.vd, VDCTRL_FALLBACK_DV_BASE_LAYER, &need_seek) == CONTROL_OK);
        assert(!need_seek); // packets replayed without seeking!
        assert(wakeup_calls == 1);
        assert(open_log_count == 2);
        assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec"));
        assert(!strcmp(open_log[1].mime, "video/hevc"));

        // Second stall fallback request must refuse so watchdog moves to software.
        assert(control(&e.vd, VDCTRL_FALLBACK_DV_BASE_LAYER, &need_seek) == CONTROL_FALSE);

        // Pump replays buffered packets and produces frame 1 on plain HEVC!
        assert(pump_until_frame(&e, &out));
        assert(current_open_received_seqs[0] == 1);
        assert(!strcmp(get_dv_route(&e), "base-layer"));

        // Track switch / reinit to P5: vd-lavc-o was NEVER mutated, so P5 opens DV cleanly!
        e.codec.dovi = &p5;
        stall_dv_decode = false;
        reinit(&e.vd);
        assert(open_log_count == 3);
        assert(!strcmp(open_log[2].hwdec_name, "hevc_mediacodec-mediacodec"));
        assert(!strcmp(open_log[2].mime, "video/dolby-vision"));
        assert(open_log[2].dolby_vision_opt == 1);
        assert(!strcmp(open_log[2].dv_route, "dv-decoder"));
        // P5 is excluded from silent stall base-layer fallback!
        assert(control(&e.vd, VDCTRL_FALLBACK_DV_BASE_LAYER, &need_seek) == CONTROL_FALSE);
        env_cleanup(&e);
    }

    // 7b. Mid-stream silent stall on P8 (after frames delivered) -> need_seek=true
    {
        TestEnv e;
        env_init(&e, &p8, "1", "auto");
        reinit(&e.vd);
        struct demux_packet p1 = { .seq = 1 };
        assert(send_packet(&e.vd, &p1) == 0);
        struct mp_frame out;
        assert(pump_until_frame(&e, &out));
        assert(!strcmp(get_dv_route(&e), "dv-decoder"));

        bool need_seek = false;
        assert(control(&e.vd, VDCTRL_FALLBACK_DV_BASE_LAYER, &need_seek) == CONTROL_OK);
        assert(need_seek); // hw_probing already ended -> seek required
        assert(!strcmp(get_dv_route(&e), "base-layer"));
        env_cleanup(&e);
    }
}

// 8. Mid-stream async error on P8 updates live DV route from "dv-decoder" to "base-layer".
static void test_midstream_async_error_updates_route(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    TestEnv e;
    env_init(&e, &p8, "1", "auto");
    reinit(&e.vd);
    struct demux_packet p1 = { .seq = 1 };
    assert(send_packet(&e.vd, &p1) == 0);
    struct mp_frame out;
    assert(pump_until_frame(&e, &out));
    assert(!strcmp(get_dv_route(&e), "dv-decoder"));

    // Mid-stream DV decoder error burst
    fail_dv_decode_async = true;
    struct demux_packet p2 = { .seq = 2 }, p3 = { .seq = 3 }, p4 = { .seq = 4 };
    send_packet(&e.vd, &p2);
    send_packet(&e.vd, &p3);
    send_packet(&e.vd, &p4);
    assert(e.ctx.hwdec_failed);
    receive_frame(&e.vd, &out); // runs force_fallback -> plain HEVC on mediacodec

    assert(open_log_count == 2);
    assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec"));
    assert(!strcmp(open_log[1].mime, "video/hevc"));
    assert(!strcmp(get_dv_route(&e), "base-layer"));
    env_cleanup(&e);
}

// 9. VDCTRL_FORCE_HWDEC_FALLBACK (VO output format rejection) skips plain-HEVC
//    retry on the same mediacodec zero-copy path and advances to mediacodec-copy.
static void test_format_rejection_skips_dv_retry(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    TestEnv e;
    env_init(&e, &p8, "1", "auto");
    reinit(&e.vd);
    assert(open_log_count == 1);
    assert(control(&e.vd, VDCTRL_FORCE_HWDEC_FALLBACK, NULL) == CONTROL_OK);
    assert(open_log_count == 2);
    assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec-copy"));
    env_cleanup(&e);
}

int main(void)
{
    test_mediacodec_override_p7_and_p8();
    test_p8_init_failure_fallback();
    test_p7_init_failure_strips_el_rpu();
    test_p5_excluded_on_init_and_async_error();
    test_p8_async_error_replays_packets_before_copy_or_sw();
    test_plain_hevc_failure_advances_to_copy_and_sw();
    test_silent_stalls_and_track_switch_reinit();
    test_midstream_async_error_updates_route();
    test_format_rejection_skips_dv_retry();
    printf("PASS: Android MediaCodec DV fallback handles init failure, async errors, silent stalls, packet replay, P7 strip, P5 exclusion, and live route reporting\n");
    return 0;
}
