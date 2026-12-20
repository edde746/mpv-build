// End-to-end regression tests for Android MediaCodec Dolby Vision base-layer
// fallback across FFmpeg (dovi_convert + mediacodecdec) and mpv (vd_lavc,
// player/command.c cmd_hwdec_dv_fallback, player/video.c check_for_refresh_seek),
// compiled verbatim from the patched trees by test_mediacodec_dv_fallback.sh.
#include <assert.h>
#include <errno.h>
#include <inttypes.h>
#include <limits.h>
#include <math.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// --- Minimal shared FFmpeg + mpv types for the extracted production code

#define CONFIG_HEVC_MEDIACODEC_DECODER 1
#define CONFIG_AV1_MEDIACODEC_DECODER 0
#define CONFIG_H264_MEDIACODEC_DECODER 0
#define CONFIG_MPEG2_MEDIACODEC_DECODER 0
#define CONFIG_MPEG4_MEDIACODEC_DECODER 0
#define CONFIG_VP8_MEDIACODEC_DECODER 0
#define CONFIG_VP9_MEDIACODEC_DECODER 0
#define CONFIG_AAC_MEDIACODEC_DECODER 0
#define CONFIG_AMRNB_MEDIACODEC_DECODER 0
#define CONFIG_AMRWB_MEDIACODEC_DECODER 0
#define CONFIG_MP3_MEDIACODEC_DECODER 0
#define CONFIG_LIBDOVI 1

#define av_cold
#define av_assert0(x) assert(x)
#define FFMAX(a, b) ((a) > (b) ? (a) : (b))

#define AVERROR(e) (-(e))
#define AVERROR_EOF (-0x20464F45)
#define AVERROR_EXTERNAL (-0x54584520)
#define AVERROR_BUG (-0x21475542)
#define AVERROR_UNKNOWN (-0x4E4B4E55)

#define AV_LOG_WARNING 24
#define AV_LOG_INFO 32
#define AV_LOG_VERBOSE 40
#define AV_LOG_ERROR 16
#define AV_CODEC_ID_H264 27
#define AV_CODEC_ID_HEVC 173
#define AV_CODEC_ID_MPEG2VIDEO 2
#define AV_CODEC_ID_MPEG4 12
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
#define STREAM_VIDEO 0
#define MP_NOPTS_VALUE (-0x1p63)
#define MPV_EVENT_VIDEO_RECONFIG 21

enum seek_type { MPSEEK_RELATIVE = 1, MPSEEK_ABSOLUTE = 2 };
enum seek_precision { MPSEEK_EXACT = 1 };

enum AVPacketSideDataType {
    AV_PKT_DATA_OTHER = 1,
    AV_PKT_DATA_DOVI_CONF = 31,
};

typedef struct AVPacketSideData {
    uint8_t *data;
    size_t size;
    enum AVPacketSideDataType type;
} AVPacketSideData;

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
    char mime[32];
    int profile;
    int level;
} FFAMediaFormat;

typedef struct MediaCodecDecContext {
    int opened;
    int delay_flush;
    int use_ndk_codec;
    int use_async;
    int media3_rate;
    int profile_override;
    char *codec_name;
    int reorder;
} MediaCodecDecContext;

typedef struct MediaCodecH264DecContext {
    MediaCodecDecContext *ctx;
    int delay_flush;
    int amlogic_mpeg2_api23_workaround;
    int use_ndk_codec;
    int use_async;
    int operating_rate;
    float frame_rate;
    int priority;
    int dolby_vision;
    int dv_p7_mode;
    int dv_filter;
    const char *dv_route;
    int dv_strip_hdr10plus;
    int shed;
    int shed_inited;
    int reorder_depth;
    int media3_rate;
    int media3_rate_pending;
} MediaCodecH264DecContext;

typedef struct AVChannelLayout { int nb_channels; } AVChannelLayout;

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
    int sample_rate;
    AVChannelLayout ch_layout;
    AVPacketSideData *coded_side_data;
    int nb_coded_side_data;
    // Recorded by our fake ff_mediacodec_dec_init for assertions:
    char opened_mime[32];
    int opened_dv_filter;
} AVCodecContext;

static int av_codec_is_encoder(const AVCodec *c) { return 0; }
static void av_log(void *ctx, int level, const char *fmt, ...) {}
static void *av_mallocz(size_t sz) { return calloc(1, sz); }
static void av_freep(void *ptr) { void **p = ptr; free(*p); *p = NULL; }
static void *av_jni_get_java_vm(void *ctx) { return (void *)1; }

static const AVPacketSideData *av_packet_side_data_get(const AVPacketSideData *sd,
                                                       int nb_sd,
                                                       enum AVPacketSideDataType type)
{
    for (int i = 0; i < nb_sd; i++) {
        if (sd[i].type == type)
            return &sd[i];
    }
    return NULL;
}

static FFAMediaFormat *ff_AMediaFormat_new(int ndk) { return calloc(1, sizeof(FFAMediaFormat)); }
static void ff_AMediaFormat_delete(FFAMediaFormat *f) { free(f); }
static void ff_AMediaFormat_setString(FFAMediaFormat *f, const char *key, const char *val)
{
    if (!strcmp(key, "mime") && val)
        snprintf(f->mime, sizeof(f->mime), "%s", val);
}
static void ff_AMediaFormat_setInt32(FFAMediaFormat *f, const char *key, int32_t value)
{
    if (!strcmp(key, "profile")) f->profile = value;
    else if (!strcmp(key, "level")) f->level = value;
}
static void ff_AMediaFormat_setFloat(FFAMediaFormat *f, const char *key, float value) {}

static int ff_mediacodec_shed_init(int *shed, AVCodecContext *avctx) { return 0; }
static int hevc_set_extradata(AVCodecContext *avctx, FFAMediaFormat *f) { return 0; }
static int video_max_input_size(const AVCodecContext *avctx) { return 0; }
static int media3_rate_resolve(AVCodecContext *avctx, int opt, const char *name) { return opt > 0 ? 1 : 0; }
static void ff_mediacodec_reorder_init(int *r, int d, int h, int o) {}
static int ff_Build_SDK_INT(AVCodecContext *avctx) { return 34; }
static int mediacodec_decode_close(AVCodecContext *avctx);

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

static char *ff_mediacodec_dec_codec_name(AVCodecContext *avctx, const char *mime, int prof)
{
    if (mime && !strcmp(mime, "video/hevc"))
        return strdup("c2.mtk.hevc.decoder");
    return NULL;
}

// Forward declaration; records every ff_mediacodec_dec_init attempt.
static int ff_mediacodec_dec_init(AVCodecContext *avctx, MediaCodecDecContext *s,
                                  const char *mime, FFAMediaFormat *format);

#include "ffmpeg_mediacodec_dv.inc"

static int mediacodec_decode_close(AVCodecContext *avctx)
{
    MediaCodecH264DecContext *s = avctx->priv_data;
    if (s && s->ctx) {
        free(s->ctx->codec_name);
        free(s->ctx);
        s->ctx = NULL;
    }
    return 0;
}

// Public FFmpeg wrappers matching mediacodec.c
static const char *av_mediacodec_dv_route(const AVCodecContext *avctx)
{
    return ff_mediacodec_dec_dv_route(avctx);
}

static int av_mediacodec_dv_base_layer_fallback_eligible(const AVCodecContext *avctx)
{
    return ff_mediacodec_dec_dv_base_layer_fallback_eligible(avctx);
}

// --- Minimal mpv stubs for the extracted vd_lavc.c, command.c, and video.c functions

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
    AVDOVIDecoderConfigurationRecord *dovi;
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
struct mp_filter {
    void *priv;
    struct mp_log *log;
    void *packet_pool;
};
#include "mpv_dec_ctrl.inc"

struct mp_decoder {
    struct mp_filter *f;
    int (*control)(struct mp_filter *, enum dec_ctrl, void *);
    void (*request_refresh_seek)(void *ctx);
    void *request_refresh_seek_ctx;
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

// Minimal player structs for verbatim cmd_hwdec_dv_fallback & check_for_refresh_seek
struct mp_decoder_wrapper {
    struct mp_filter *vd;
    bool need_refresh_seek;
};
struct track {
    struct mp_decoder_wrapper *dec;
};
struct mp_output_chain {
    struct mp_filter *vd; // child decoder filter, mirroring real parent->child reset
};
struct vo_chain {
    struct track *track;
    struct mp_output_chain *filter;
};
struct MPContext {
    struct track *current_track[1][1];
    struct vo_chain *vo_chain;
    double video_pts;
};
struct mp_cmd_ctx {
    struct MPContext *mpctx;
    bool success;
};

// --- Scripted MediaCodec + FFmpeg + player simulator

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

static OpenRecord open_log[32];
static int open_log_count;
static int wakeup_calls;
static int core_wakeup_calls;
static int reconfig_notify_calls;
static int reset_harder_calls;
static int seek_calls;
static enum seek_type last_seek_type;
static double last_seek_amount;
static enum seek_precision last_seek_precision;

// Scripted failure switches for the current test scenario
static bool fail_dv_open;
static bool fail_plain_hevc_open;
static bool fail_dv_decode_async;
static bool fail_plain_decode;
static bool fail_plain_after_first_pkt; // fails plain HEVC on mediacodec after consuming 1st pkt
static bool stall_dv_decode;
static int decoded_frames_count;
static int current_open_received_seqs[64];
static int current_open_received_count;
static int queued_for_output;

static void flush_all(struct mp_filter *vd);
static int control(struct mp_filter *vd, enum dec_ctrl cmd, void *arg);

static int mp_decoder_wrapper_control(struct mp_decoder_wrapper *d, enum dec_ctrl cmd, void *arg)
{
    return control(d->vd, cmd, arg);
}

static bool mp_decoder_wrapper_take_refresh_seek(struct mp_decoder_wrapper *d)
{
    bool v = d->need_refresh_seek;
    d->need_refresh_seek = false;
    return v;
}

static void on_decoder_refresh_seek(void *ctx)
{
    struct mp_decoder_wrapper *d = ctx;
    d->need_refresh_seek = true;
}

// Mirrors mpv's real parent->child mp_filter_reset recursion: resetting
// vo_chain->filter recursively resets its child track->dec / vd_lavc,
// calling flush_all() and freeing requeue_packets!
static void mp_output_chain_reset_harder(struct mp_output_chain *c)
{
    reset_harder_calls++;
    if (c && c->vd)
        flush_all(c->vd);
}

static void mp_notify(struct MPContext *mpctx, int event, void *arg)
{
    if (event == MPV_EVENT_VIDEO_RECONFIG)
        reconfig_notify_calls++;
}

static void mp_wakeup_core(struct MPContext *mpctx)
{
    core_wakeup_calls++;
}

static void queue_seek(struct MPContext *mpctx, enum seek_type type, double amount,
                       enum seek_precision prec, int flags)
{
    seek_calls++;
    last_seek_type = type;
    last_seek_amount = amount;
    last_seek_precision = prec;
}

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
    if (c->dovi) {
        avctx->coded_side_data = calloc(1, sizeof(AVPacketSideData));
        avctx->coded_side_data[0].type = AV_PKT_DATA_DOVI_CONF;
        avctx->coded_side_data[0].data = (uint8_t *)c->dovi;
        avctx->coded_side_data[0].size = sizeof(*c->dovi);
        avctx->nb_coded_side_data = 1;
    }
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
        s->media3_rate = -1;
        avctx->priv_data = s;
    }
    return avctx;
}

static void avcodec_free_context(AVCodecContext **pavctx)
{
    if (!*pavctx) return;
    AVCodecContext *avctx = *pavctx;
    if (avctx->codec == &codec_hevc_mc && avctx->priv_data) {
        mediacodec_decode_close(avctx);
        free(avctx->priv_data);
    }
    free(avctx->coded_side_data);
    av_buffer_unref(&avctx->hw_device_ctx);
    free(avctx);
    *pavctx = NULL;
}

static int ff_mediacodec_dec_init(AVCodecContext *avctx, MediaCodecDecContext *ctx,
                                  const char *mime, FFAMediaFormat *format)
{
    assert(open_log_count < 32);
    OpenRecord *rec = &open_log[open_log_count++];
    memset(rec, 0, sizeof(*rec));
    struct mp_filter *vd = avctx->opaque;
    vd_ffmpeg_ctx *vctx = vd ? vd->priv : NULL;
    MediaCodecH264DecContext *s = avctx->priv_data;

    snprintf(rec->hwdec_name, sizeof(rec->hwdec_name), "%s",
             (vctx && vctx->use_hwdec) ? vctx->hwdec.name : "software");
    snprintf(rec->mime, sizeof(rec->mime), "%s", mime);
    rec->dolby_vision_opt = s->dolby_vision;
    rec->dv_p7_mode_opt = s->dv_p7_mode;
    rec->dv_filter = s->dv_filter;
    snprintf(rec->dv_route, sizeof(rec->dv_route), "%s", s->dv_route ? s->dv_route : "");

    bool is_dv_mime = strcmp(mime, "video/dolby-vision") == 0;
    if ((is_dv_mime && fail_dv_open) || (!is_dv_mime && fail_plain_hevc_open)) {
        free(ctx->codec_name);
        free(ctx);
        rec->succeeded = false;
        return AVERROR_EXTERNAL;
    }

    ctx->opened = 1;
    snprintf(avctx->opened_mime, sizeof(avctx->opened_mime), "%s", mime);
    avctx->opened_dv_filter = s->dv_filter;
    rec->succeeded = true;
    return 0;
}

static int avcodec_open2(AVCodecContext *avctx, const AVCodec *codec, void *opts)
{
    current_open_received_count = 0;
    queued_for_output = 0;

    if (codec == &codec_hevc_mc) {
        // Run FFmpeg's REAL mediacodec_decode_init() verbatim!
        int ret = mediacodec_decode_init(avctx);
        if (ret < 0) {
            // Simulate ff_codec_close() freeing priv_data, coded_side_data, and codec.
            free(avctx->priv_data);
            avctx->priv_data = NULL;
            free(avctx->coded_side_data);
            avctx->coded_side_data = NULL;
            avctx->nb_coded_side_data = 0;
            avctx->codec = NULL;
        }
        return ret;
    }

    assert(open_log_count < 32);
    OpenRecord *rec = &open_log[open_log_count++];
    memset(rec, 0, sizeof(*rec));
    snprintf(rec->hwdec_name, sizeof(rec->hwdec_name), "software");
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
    struct mp_filter *vd = avctx->opaque;
    vd_ffmpeg_ctx *vctx = vd ? vd->priv : NULL;
    bool is_mc = avctx->codec == &codec_hevc_mc;
    bool is_dv = is_mc && strcmp(avctx->opened_mime, "video/dolby-vision") == 0;
    bool is_zero_copy = vctx && vctx->use_hwdec && !vctx->hwdec.copying;

    if (is_dv && fail_dv_decode_async)
        return AVERROR_EXTERNAL;
    if (is_mc && !is_dv && fail_plain_decode)
        return AVERROR_EXTERNAL;
    if (is_mc && !is_dv && is_zero_copy && fail_plain_after_first_pkt) {
        if (current_open_received_count < 64)
            current_open_received_seqs[current_open_received_count++] = pkt->seq;
        // Return error so send_packet appends pkt to sent_packets and triggers fallback!
        return AVERROR_EXTERNAL;
    }
    if (current_open_received_count < 64)
        current_open_received_seqs[current_open_received_count++] = pkt->seq;
    queued_for_output++;
    return 0;
}

static AVBufferRef frame_buf_token = { .refcount = 1 };

static int avcodec_receive_frame(AVCodecContext *avctx, AVFrame *pic)
{
    struct mp_filter *vd = avctx->opaque;
    vd_ffmpeg_ctx *vctx = vd ? vd->priv : NULL;
    bool is_mc = avctx->codec == &codec_hevc_mc;
    bool is_dv = is_mc && strcmp(avctx->opened_mime, "video/dolby-vision") == 0;
    bool is_zero_copy = vctx && vctx->use_hwdec && !vctx->hwdec.copying;

    if (is_dv && fail_dv_decode_async)
        return AVERROR_EXTERNAL;
    if (is_dv && stall_dv_decode)
        return AVERROR(EAGAIN);
    if (is_mc && !is_dv && fail_plain_decode)
        return AVERROR_EXTERNAL;
    if (is_mc && !is_dv && is_zero_copy && fail_plain_after_first_pkt)
        return AVERROR_EXTERNAL;
    if (queued_for_output <= 0)
        return AVERROR(EAGAIN);
    queued_for_output--;
    pic->buf[0] = &frame_buf_token;
    pic->pts = ++decoded_frames_count;
    return 0;
}

static struct mp_image *mp_image_from_av_frame(AVFrame *pic) { return calloc(1, sizeof(struct mp_image)); }
static struct mp_image *mp_img_swap_to_native(struct mp_image *img) { return img; }
static struct mp_image *mp_image_hw_download(struct mp_image *img, struct mp_image_pool *p) { return calloc(1, sizeof(*img)); }
static void mp_image_unrefp(struct mp_image **img) { free(*img); *img = NULL; }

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
    struct mp_decoder_wrapper wrapper;
    struct track track;
    struct mp_output_chain filter_chain;
    struct vo_chain vo_c;
    struct MPContext mpctx;
} TestEnv;

static void env_init(TestEnv *e, AVDOVIDecoderConfigurationRecord *dovi,
                     const char *dv_opt, const char *p7_mode)
{
    memset(e, 0, sizeof(*e));
    open_log_count = 0;
    wakeup_calls = 0;
    core_wakeup_calls = 0;
    reconfig_notify_calls = 0;
    reset_harder_calls = 0;
    seek_calls = 0;
    last_seek_type = 0;
    last_seek_amount = 0;
    last_seek_precision = 0;
    decoded_frames_count = 0;
    fail_dv_open = fail_plain_hevc_open = fail_dv_decode_async = false;
    fail_plain_decode = fail_plain_after_first_pkt = stall_dv_decode = false;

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

    e->wrapper.vd = &e->vd;
    e->ctx.public.request_refresh_seek = on_decoder_refresh_seek;
    e->ctx.public.request_refresh_seek_ctx = &e->wrapper;
    e->track.dec = &e->wrapper;
    e->filter_chain.vd = &e->vd;
    e->vo_c.track = &e->track;
    e->vo_c.filter = &e->filter_chain;
    e->mpctx.current_track[0][STREAM_VIDEO] = &e->track;
    e->mpctx.vo_chain = &e->vo_c;
    e->mpctx.video_pts = MP_NOPTS_VALUE;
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
    for (int step = 0; step < 64; step++) {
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

static bool run_cmd_dv_fallback(TestEnv *e)
{
    struct mp_cmd_ctx cmd = { .mpctx = &e->mpctx, .success = true };
    cmd_hwdec_dv_fallback(&cmd);
    return cmd.success;
}

// --- Test cases

// 1. Real ff_dovi_get_conf side-data lookup + direct MediaCodec dolby_vision_override.
static void test_side_data_and_mediacodec_override(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p7 = make_dovi(7, 1, 1, 1, 6);
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    // Real ff_dovi_get_conf handles NULL, empty, truncated, and valid side data.
    AVCodecContext tmp = { 0 };
    assert(ff_dovi_get_conf(NULL) == NULL);
    assert(ff_dovi_get_conf(&tmp) == NULL);
    AVPacketSideData trunc = { .data = (uint8_t *)&p8, .size = sizeof(p8) - 1, .type = AV_PKT_DATA_DOVI_CONF };
    tmp.coded_side_data = &trunc;
    tmp.nb_coded_side_data = 1;
    assert(ff_dovi_get_conf(&tmp) == NULL);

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

// 2. Real mediacodec_decode_init() init-failure retry:
//    - P8 DV open failure -> retries plain HEVC once inside mediacodec_decode_init,
//      preserves base layer (DV_FILTER_NONE), stays on mediacodec zero-copy.
//    - P7 DV open failure -> retries plain HEVC once with DV_FILTER_STRIP.
//    - P5 DV open failure -> NEVER retries plain HEVC.
//    - Device with NO DV decoder whose plain HEVC open fails -> NEVER retries plain HEVC twice!
static void test_init_failure_fallback_and_no_redundant_retry(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);
    AVDOVIDecoderConfigurationRecord p7 = make_dovi(7, 1, 1, 1, 6);
    AVDOVIDecoderConfigurationRecord p5 = make_dovi(5, 1, 0, 1, 0);

    // 2a. P8 DV init failure
    {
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
        assert(open_log[1].dv_filter == DV_FILTER_NONE);
        assert(open_log[1].succeeded);
        assert(!strcmp(e.avopts[1], "1")); // vd-lavc-o untouched
        assert(!e.ctx.mediacodec_dv_fallback_eligible); // already on base-layer

        struct demux_packet pkt = { .seq = 1 };
        assert(send_packet(&e.vd, &pkt) == 0);
        struct mp_frame out;
        assert(pump_until_frame(&e, &out));
        assert(!strcmp(get_dv_route(&e), "base-layer"));
        env_cleanup(&e);
    }

    // 2b. P7 (dv_p7_mode=convert) DV init failure -> retries with DV_FILTER_STRIP
    {
        dev_has_p7_dv = 0;
        TestEnv e;
        env_init(&e, &p7, "1", "convert");
        fail_dv_open = true;
        reinit(&e.vd);

        assert(open_log_count == 2);
        assert(!strcmp(open_log[0].mime, "video/dolby-vision"));
        assert(!strcmp(open_log[0].dv_route, "dv-decoder-p81"));
        assert(open_log[0].dv_filter == DV_FILTER_CONVERT);
        assert(!strcmp(open_log[1].mime, "video/hevc"));
        assert(open_log[1].dv_filter == DV_FILTER_STRIP);
        assert(!strcmp(open_log[1].dv_route, "base-layer"));
        assert(open_log[1].succeeded);
        env_cleanup(&e);
        dev_has_p7_dv = 1;
    }

    // 2c. P5 DV init failure -> NEVER opens video/hevc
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

    // 2d. Device with NO DV decoder whose plain HEVC fails -> must NOT retry plain HEVC twice!
    {
        dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 0;
        TestEnv e;
        env_init(&e, &p8, "1", "auto");
        fail_plain_hevc_open = true;
        reinit(&e.vd);

        // Exactly 1 attempt on mediacodec (plain HEVC), 1 on mediacodec-copy, then software.
        assert(open_log_count == 3);
        assert(!strcmp(open_log[0].hwdec_name, "hevc_mediacodec-mediacodec"));
        assert(!strcmp(open_log[0].mime, "video/hevc"));
        assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec-copy"));
        assert(!strcmp(open_log[1].mime, "video/hevc"));
        assert(!strcmp(open_log[2].hwdec_name, "software"));
        env_cleanup(&e);
        dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    }
}

// 3. Sony Bravia 8 II scenario: P8 DV opens, errors asynchronously while probing
//    -> retries mediacodec zero-copy on plain HEVC, replays sent_packets without
//    seeking, and reports "base-layer".
static void test_p8_async_error_replays_packets_before_copy_or_sw(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    TestEnv e;
    env_init(&e, &p8, "1", "auto");
    reinit(&e.vd);
    assert(open_log_count == 1);
    assert(e.ctx.mediacodec_dv_fallback_eligible);
    assert(get_dv_route(&e) == NULL);

    fail_dv_decode_async = true;
    struct demux_packet p1 = { .seq = 101 }, p2 = { .seq = 102 }, p3 = { .seq = 103 };
    send_packet(&e.vd, &p1);
    send_packet(&e.vd, &p2);
    send_packet(&e.vd, &p3);
    assert(e.ctx.hwdec_failed);

    struct mp_frame out;
    assert(pump_until_frame(&e, &out));
    assert(!check_for_refresh_seek(&e.mpctx)); // complete replay -> no seek!
    assert(seek_calls == 0);

    assert(open_log_count == 2);
    assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec"));
    assert(!strcmp(open_log[1].mime, "video/hevc"));
    assert(open_log[1].dolby_vision_opt == 0);
    assert(!strcmp(get_dv_route(&e), "base-layer"));
    assert(current_open_received_count >= 1);
    assert(current_open_received_seqs[0] == 101);
    env_cleanup(&e);
}

// 4. Cascaded failure during replay (P2 finding):
//    Decoder 1 (DV) buffers [101, 102, 103] and fails -> Decoder 2 (plain HEVC
//    on mediacodec) consumes 101 and fails while [102, 103] are still in
//    requeue_packets -> Decoder 3 (mediacodec-copy) MUST receive ALL THREE
//    [101, 102, 103] in exact order with no lost tail!
static void test_cascaded_failure_during_replay_preserves_packet_tail(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    TestEnv e;
    env_init(&e, &p8, "1", "auto");
    e.hwdec_opts.software_fallback = 1; // fail immediately on 1st error
    reinit(&e.vd);

    // Decoder 1 (DV on mediacodec) takes 3 packets (101, 102, 103) while stalled,
    // then errors on receive_frame.
    stall_dv_decode = true;
    struct demux_packet p1 = { .seq = 101 }, p2 = { .seq = 102 }, p3 = { .seq = 103 };
    assert(send_packet(&e.vd, &p1) == 0);
    assert(send_packet(&e.vd, &p2) == 0);
    assert(send_packet(&e.vd, &p3) == 0);
    assert(e.ctx.num_sent_packets == 3);

    // Trigger failure on Decoder 1 -> Decoder 2 (plain HEVC on mediacodec)
    // gets requeue_packets = [101, 102, 103].
    stall_dv_decode = false;
    fail_dv_decode_async = true;
    fail_plain_after_first_pkt = true; // Decoder 2 fails on pkt 101 while [102, 103] remain queued!

    struct mp_frame out;
    assert(pump_until_frame(&e, &out)); // cascades to Decoder 3 (mediacodec-copy) and decodes!

    // Pump remaining frames so all 3 replayed packets are consumed by Decoder 3.
    pump_until_frame(&e, &out);
    pump_until_frame(&e, &out);

    assert(open_log_count == 3);
    assert(!strcmp(open_log[0].hwdec_name, "hevc_mediacodec-mediacodec"));
    assert(!strcmp(open_log[0].mime, "video/dolby-vision"));
    assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec"));
    assert(!strcmp(open_log[1].mime, "video/hevc"));
    assert(!strcmp(open_log[2].hwdec_name, "hevc_mediacodec-mediacodec-copy"));
    assert(!strcmp(open_log[2].mime, "video/hevc"));

    // Decoder 3 received ALL 3 packets [101, 102, 103] in exact order!
    assert(current_open_received_count == 3);
    assert(current_open_received_seqs[0] == 101);
    assert(current_open_received_seqs[1] == 102);
    assert(current_open_received_seqs[2] == 103);
    env_cleanup(&e);
}

// 5. Silent stalls through the REAL player/command.c cmd_hwdec_dv_fallback:
//    - At open with buffered packets: does NOT call mp_output_chain_reset_harder
//      (which would call flush_all and wipe requeue_packets!), does NOT seek,
//      wakes core, and replays [1, 2] cleanly into plain HEVC!
//    - Mid-stream: calls mp_output_chain_reset_harder AND queues exact absolute seek.
//    - Plain HEVC open failure during stall (falls through to copy/software):
//      cmd_hwdec_dv_fallback returns false so watchdog moves straight to software!
//    - On P5: returns false.
static void test_silent_stalls_through_player_command(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);
    AVDOVIDecoderConfigurationRecord p5 = make_dovi(5, 1, 0, 1, 0);

    // 5a. Silent stall at open on P8 via cmd_hwdec_dv_fallback
    {
        TestEnv e;
        env_init(&e, &p8, "1", "auto");
        stall_dv_decode = true;
        reinit(&e.vd);

        struct demux_packet p1 = { .seq = 1 }, p2 = { .seq = 2 };
        assert(send_packet(&e.vd, &p1) == 0);
        assert(send_packet(&e.vd, &p2) == 0);
        struct mp_frame out;
        assert(!pump_until_frame(&e, &out));

        assert(run_cmd_dv_fallback(&e));
        assert(reset_harder_calls == 0); // CRITICAL: must NOT wipe requeue_packets!
        assert(seek_calls == 0);
        assert(reconfig_notify_calls == 1);
        assert(core_wakeup_calls == 1);
        assert(e.ctx.num_requeue_packets == 2); // buffered packets survived intact!

        // Second stall command refuses so watchdog falls back to software.
        assert(!run_cmd_dv_fallback(&e));

        // Pump replays [1, 2] into plain HEVC and decodes frame 1!
        assert(pump_until_frame(&e, &out));
        assert(current_open_received_seqs[0] == 1);
        assert(!strcmp(get_dv_route(&e), "base-layer"));

        // Track switch / reinit to P5: vd-lavc-o untouched, P5 opens DV cleanly!
        e.codec.dovi = &p5;
        stall_dv_decode = false;
        reinit(&e.vd);
        assert(!strcmp(open_log[open_log_count - 1].mime, "video/dolby-vision"));
        assert(open_log[open_log_count - 1].dolby_vision_opt == 1);
        assert(!run_cmd_dv_fallback(&e)); // P5 excluded!
        env_cleanup(&e);
    }

    // 5b. Mid-stream silent stall via cmd_hwdec_dv_fallback -> resets chain + exact absolute seek
    {
        TestEnv e;
        env_init(&e, &p8, "1", "auto");
        reinit(&e.vd);
        struct demux_packet p1 = { .seq = 1 };
        assert(send_packet(&e.vd, &p1) == 0);
        struct mp_frame out;
        assert(pump_until_frame(&e, &out));
        assert(!strcmp(get_dv_route(&e), "dv-decoder"));

        e.mpctx.video_pts = 42.5;
        assert(run_cmd_dv_fallback(&e));
        assert(reset_harder_calls == 1);
        assert(seek_calls == 1);
        assert(last_seek_type == MPSEEK_ABSOLUTE);
        assert(last_seek_amount == 42.5);
        assert(last_seek_precision == MPSEEK_EXACT);
        assert(!strcmp(get_dv_route(&e), "base-layer"));

        // After the seek feeds a new keyframe, plain HEVC resumes decoding!
        struct demux_packet kf = { .seq = 500 };
        assert(send_packet(&e.vd, &kf) == 0);
        assert(pump_until_frame(&e, &out));
        assert(current_open_received_seqs[0] == 500);
        env_cleanup(&e);
    }

    // 5c. Silent stall when plain HEVC init fails and falls through to software:
    //     cmd_hwdec_dv_fallback MUST return false (accurate watchdog reporting).
    {
        TestEnv e;
        env_init(&e, &p8, "1", "auto");
        stall_dv_decode = true;
        reinit(&e.vd);
        fail_plain_hevc_open = true; // retry on mediacodec fails, falls through to software!

        assert(!run_cmd_dv_fallback(&e));
        assert(!e.ctx.use_hwdec); // fell through to software
        env_cleanup(&e);
    }
}

// 6. Mid-stream automatic async error and sent_packets_overflow (>32 packets):
//    vd_lavc requests a refresh seek via check_for_refresh_seek, which notifies
//    MPV_EVENT_VIDEO_RECONFIG and queues an exact seek so playback resumes from
//    a valid keyframe!
static void test_midstream_and_overflow_automatic_fallback_request_seek(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    // 6a. Mid-stream automatic async error -> exact absolute seek at video_pts
    {
        TestEnv e;
        env_init(&e, &p8, "1", "auto");
        reinit(&e.vd);
        struct demux_packet p1 = { .seq = 1 };
        assert(send_packet(&e.vd, &p1) == 0);
        struct mp_frame out;
        assert(pump_until_frame(&e, &out));
        assert(!strcmp(get_dv_route(&e), "dv-decoder"));

        e.mpctx.video_pts = 123.25;
        fail_dv_decode_async = true;
        struct demux_packet p2 = { .seq = 2 }, p3 = { .seq = 3 }, p4 = { .seq = 4 };
        send_packet(&e.vd, &p2);
        send_packet(&e.vd, &p3);
        send_packet(&e.vd, &p4);
        assert(e.ctx.hwdec_failed);

        memset(&out, 0, sizeof(out));
        assert(receive_frame(&e.vd, &out) == AVERROR(EAGAIN));
        assert(check_for_refresh_seek(&e.mpctx));
        assert(reconfig_notify_calls == 1);
        assert(seek_calls == 1);
        assert(last_seek_type == MPSEEK_ABSOLUTE);
        assert(last_seek_amount == 123.25);
        assert(last_seek_precision == MPSEEK_EXACT);
        assert(!strcmp(get_dv_route(&e), "base-layer"));

        // Simulate seek flushing decoder and delivering keyframe -> playback resumes cleanly!
        flush_all(&e.vd);
        struct demux_packet kf = { .seq = 900 };
        assert(send_packet(&e.vd, &kf) == 0);
        assert(pump_until_frame(&e, &out));
        assert(current_open_received_seqs[0] == 900);
        env_cleanup(&e);
    }

    // 6b. Probing overflow (>32 packets sent before first frame) -> exact relative seek
    {
        TestEnv e;
        env_init(&e, &p8, "1", "auto");
        stall_dv_decode = true;
        reinit(&e.vd);
        for (int i = 1; i <= 35; i++) {
            struct demux_packet p = { .seq = i };
            assert(send_packet(&e.vd, &p) == 0);
        }
        assert(e.ctx.sent_packets_overflow);

        stall_dv_decode = false;
        fail_dv_decode_async = true;
        struct demux_packet e1 = { .seq = 36 }, e2 = { .seq = 37 }, e3 = { .seq = 38 };
        send_packet(&e.vd, &e1);
        send_packet(&e.vd, &e2);
        send_packet(&e.vd, &e3);
        assert(e.ctx.hwdec_failed);

        struct mp_frame out = { 0 };
        assert(receive_frame(&e.vd, &out) == AVERROR(EAGAIN));
        assert(check_for_refresh_seek(&e.mpctx));
        assert(seek_calls == 1);
        assert(last_seek_type == MPSEEK_RELATIVE);
        assert(last_seek_amount == 0.0);
        assert(last_seek_precision == MPSEEK_EXACT);
        env_cleanup(&e);
    }
}

// 7. VDCTRL_GET_DV_ROUTE "none" semantics on non-DV and software tracks +
//    VDCTRL_FORCE_HWDEC_FALLBACK skips DV retry.
static void test_none_route_semantics_and_format_rejection(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);

    // 7a. Non-DV HEVC: unavailable before first frame, "none" once settled
    {
        TestEnv e;
        env_init(&e, NULL, "1", "auto");
        reinit(&e.vd);
        assert(get_dv_route(&e) == NULL);
        struct demux_packet p1 = { .seq = 1 };
        assert(send_packet(&e.vd, &p1) == 0);
        struct mp_frame out;
        assert(pump_until_frame(&e, &out));
        assert(!strcmp(get_dv_route(&e), "none"));
        env_cleanup(&e);
    }

    // 7b. Software decode on DV stream: "none" once settled
    {
        TestEnv e;
        env_init(&e, &p8, "1", "auto");
        fail_dv_open = true;
        fail_plain_hevc_open = true;
        reinit(&e.vd);
        assert(!e.ctx.use_hwdec);
        struct demux_packet p1 = { .seq = 1 };
        assert(send_packet(&e.vd, &p1) == 0);
        struct mp_frame out;
        assert(pump_until_frame(&e, &out));
        assert(!strcmp(get_dv_route(&e), "none"));
        env_cleanup(&e);
    }

    // 7c. VDCTRL_FORCE_HWDEC_FALLBACK (VO format rejection) skips plain-HEVC retry
    {
        TestEnv e;
        env_init(&e, &p8, "1", "auto");
        reinit(&e.vd);
        assert(open_log_count == 1);
        assert(control(&e.vd, VDCTRL_FORCE_HWDEC_FALLBACK, NULL) == CONTROL_OK);
        assert(open_log_count == 2);
        assert(!strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec-copy"));
        env_cleanup(&e);
    }
}

int main(void)
{
    test_side_data_and_mediacodec_override();
    test_init_failure_fallback_and_no_redundant_retry();
    test_p8_async_error_replays_packets_before_copy_or_sw();
    test_cascaded_failure_during_replay_preserves_packet_tail();
    test_silent_stalls_through_player_command();
    test_midstream_and_overflow_automatic_fallback_request_seek();
    test_none_route_semantics_and_format_rejection();
    printf("PASS: Android MediaCodec DV fallback satisfies the replay-or-seek invariant across init, async, cascaded replay, silent-stall command, refresh-seek, P7 strip, P5 exclusion, and live route reporting\n");
    return 0;
}
