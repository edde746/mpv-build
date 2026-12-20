// Focused regression tests for Android MediaCodec Dolby Vision base-layer
// fallback across FFmpeg (dovi_convert + mediacodecdec) and mpv (vd_lavc +
// player/command.c cmd_hwdec_dv_fallback), extracted verbatim by
// test_mediacodec_dv_fallback.sh.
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
#define AV_CODEC_PROP_INTRA_ONLY 1
#define AV_CODEC_FLAG_BITEXACT (1 << 23)
#define AV_CODEC_FLAG_OUTPUT_CORRUPT (1 << 3)
#define AV_CODEC_FLAG2_FAST 1
#define AV_CODEC_EXPORT_DATA_FILM_GRAIN (1 << 3)
#define AV_HWACCEL_FLAG_IGNORE_LEVEL 1
#define AV_HWACCEL_FLAG_ALLOW_PROFILE_MISMATCH 2
#define AV_HWACCEL_FLAG_UNSAFE_OUTPUT 8
#define AV_OPT_SEARCH_CHILDREN 1
#define AV_PIX_FMT_NONE (-1)
#define AV_PIX_FMT_MEDIACODEC 165
#define AV_VERSION_INT(a, b, c) (((a) << 16) | ((b) << 8) | (c))
#define LIBAVCODEC_VERSION_INT AV_VERSION_INT(62, 11, 100)

#define HWDEC_DELAY_QUEUE_COUNT 2
#define IMGFMT_CUDA 999
#define MP_FRAME_VIDEO 1
#define VO_CAP_FILM_GRAIN 1
#define MSGL_V 50
#define MSGL_WARN 20
#define CONTROL_OK 1
#define CONTROL_TRUE 1
#define CONTROL_FALSE 0
#define CONTROL_ERROR (-1)
#define CONTROL_UNKNOWN (-2)
#define STREAM_VIDEO 0
#define MPV_EVENT_VIDEO_RECONFIG 21

enum AVPacketSideDataType { AV_PKT_DATA_OTHER = 1, AV_PKT_DATA_DOVI_CONF = 31 };
typedef struct AVPacketSideData { uint8_t *data; size_t size; enum AVPacketSideDataType type; } AVPacketSideData;
typedef struct AVRational { int num, den; } AVRational;
enum AVDiscard { AVDISCARD_DEFAULT = 0, AVDISCARD_NONREF = 8, AVDISCARD_ALL = 48 };
enum AVPixelFormat { _AV_PIX_FMT_DUMMY = 0 };
enum AVHWDeviceType { AV_HWDEVICE_TYPE_NONE = 0, AV_HWDEVICE_TYPE_MEDIACODEC = 9 };

typedef struct AVDOVIDecoderConfigurationRecord {
    uint8_t dv_version_major, dv_version_minor, dv_profile, dv_level;
    uint8_t rpu_present_flag, el_present_flag, bl_present_flag;
    uint8_t dv_bl_signal_compatibility_id, dv_md_compression;
} AVDOVIDecoderConfigurationRecord;

typedef struct AVCodec { const char *name; int id; const char *wrapper_name; } AVCodec;
typedef struct AVCodecDescriptor { int props; const char *long_name; } AVCodecDescriptor;
typedef struct AVBufferRef { int refcount; } AVBufferRef;
typedef struct AVFrame { AVBufferRef *buf[1]; int64_t pts, pkt_dts, duration; int format, width, height; } AVFrame;
typedef struct AVPacket { int64_t pts; int seq; } AVPacket;
typedef struct FFAMediaFormat { char mime[32]; int profile, level; } FFAMediaFormat;
typedef struct MediaCodecDecContext {
    int opened, delay_flush, use_ndk_codec, use_async, media3_rate, profile_override, reorder;
    char *codec_name;
} MediaCodecDecContext;
typedef struct MediaCodecH264DecContext {
    MediaCodecDecContext *ctx;
    int delay_flush, amlogic_mpeg2_api23_workaround, use_ndk_codec, use_async;
    int operating_rate, priority, dolby_vision, dv_p7_mode, dv_filter, dv_strip_hdr10plus;
    int shed, shed_inited, reorder_depth, media3_rate, media3_rate_pending;
    float frame_rate;
    const char *dv_route;
} MediaCodecH264DecContext;
typedef struct AVChannelLayout { int nb_channels; } AVChannelLayout;
typedef struct AVCodecContext {
    const AVCodec *codec;
    int codec_type, codec_id, hwaccel_flags, flags, flags2;
    void *priv_data, *opaque;
    AVRational pkt_timebase;
    AVBufferRef *hw_device_ctx;
    enum AVPixelFormat (*get_format)(struct AVCodecContext *, const enum AVPixelFormat *);
    int (*get_buffer2)(struct AVCodecContext *, AVFrame *, int);
    enum AVDiscard skip_loop_filter, skip_idct, skip_frame;
    int apply_cropping, export_side_data, has_b_frames, width, height, sample_rate;
    AVChannelLayout ch_layout;
    AVPacketSideData *coded_side_data;
    int nb_coded_side_data;
    char opened_mime[32];
} AVCodecContext;

static int av_codec_is_encoder(const AVCodec *c) { return 0; }
static void av_log(void *ctx, int level, const char *fmt, ...) {}
static void *av_mallocz(size_t sz) { return calloc(1, sz); }
static void av_freep(void *ptr) { void **p = ptr; free(*p); *p = NULL; }
static void *av_jni_get_java_vm(void *ctx) { return (void *)1; }
static const AVPacketSideData *av_packet_side_data_get(const AVPacketSideData *sd, int n, enum AVPacketSideDataType t)
{
    for (int i = 0; i < n; i++)
        if (sd[i].type == t) return &sd[i];
    return NULL;
}
static FFAMediaFormat *ff_AMediaFormat_new(int ndk) { return calloc(1, sizeof(FFAMediaFormat)); }
static void ff_AMediaFormat_delete(FFAMediaFormat *f) { free(f); }
static void ff_AMediaFormat_setString(FFAMediaFormat *f, const char *k, const char *v) { if (!strcmp(k, "mime") && v) snprintf(f->mime, sizeof(f->mime), "%s", v); }
static void ff_AMediaFormat_setInt32(FFAMediaFormat *f, const char *k, int32_t v) { if (!strcmp(k, "profile")) f->profile = v; else if (!strcmp(k, "level")) f->level = v; }
static void ff_AMediaFormat_setFloat(FFAMediaFormat *f, const char *k, float v) {}
static int ff_mediacodec_shed_init(int *s, AVCodecContext *a) { return 0; }
static int hevc_set_extradata(AVCodecContext *a, FFAMediaFormat *f) { return 0; }
static int video_max_input_size(const AVCodecContext *a) { return 0; }
static int media3_rate_resolve(AVCodecContext *a, int opt, const char *name) { return opt > 0 ? 1 : 0; }
static void ff_mediacodec_reorder_init(int *r, int d, int h, int o) {}
static int ff_Build_SDK_INT(AVCodecContext *a) { return 34; }
static int mediacodec_decode_close(AVCodecContext *avctx);

static int dev_has_p5_dv, dev_has_p7_dv, dev_has_p8_dv;
static char *ff_AMediaCodecList_getCodecNameByType(const char *mime, int profile, int enc, int exact, void *log)
{
    if (strcmp(mime, "video/dolby-vision") != 0) return NULL;
    if (profile == (1 << 5) && dev_has_p5_dv) return strdup("c2.mtk.dvhe.stn.decoder");
    if (profile == (1 << 7) && dev_has_p7_dv) return strdup("c2.mtk.dvhe.dtb.decoder");
    if (profile == (1 << 8) && dev_has_p8_dv) return strdup("c2.mtk.dvhe.st.decoder");
    return NULL;
}
static char *ff_mediacodec_dec_codec_name(AVCodecContext *a, const char *mime, int p)
{
    return (mime && !strcmp(mime, "video/hevc")) ? strdup("c2.mtk.hevc.decoder") : NULL;
}
static int ff_mediacodec_dec_init(AVCodecContext *avctx, MediaCodecDecContext *s, const char *mime, FFAMediaFormat *fmt);

#include "ffmpeg_mediacodec_dv.inc"

static int mediacodec_decode_close(AVCodecContext *avctx)
{
    MediaCodecH264DecContext *s = avctx->priv_data;
    if (s && s->ctx) { free(s->ctx->codec_name); free(s->ctx); s->ctx = NULL; }
    return 0;
}
static const char *av_mediacodec_dv_route(const AVCodecContext *a) { return ff_mediacodec_dec_dv_route(a); }
static int av_mediacodec_dv_base_layer_fallback_eligible(const AVCodecContext *a) { return ff_mediacodec_dec_dv_base_layer_fallback_eligible(a); }

// --- Minimal mpv shims for vd_lavc + cmd_hwdec_dv_fallback

typedef struct bstr { unsigned char *start; size_t len; } bstr;
#define BSTR_P(s) (int)((s).len), (s).start
static bstr bstr0(const char *s) { return (bstr){ (unsigned char *)s, s ? strlen(s) : 0 }; }
static bstr bstrdup(void *ctx, bstr s) { unsigned char *p = malloc(s.len + 1); memcpy(p, s.start, s.len); p[s.len] = 0; return (bstr){ p, s.len }; }
static bool bstr_equals0(bstr a, const char *b) { return strlen(b) == a.len && !memcmp(a.start, b, a.len); }
static bool bstr_endswith0(bstr a, const char *s) { size_t n = strlen(s); return a.len >= n && !memcmp(a.start + a.len - n, s, n); }

#define talloc_free(p) free(p)
#define TA_FREEP(p) do { free(*(p)); *(p) = NULL; } while (0)
#define MP_TARRAY_APPEND(ctx, arr, num, val) do { (arr) = realloc((arr), ((num) + 1) * sizeof(*(arr))); (arr)[(num)++] = (val); } while (0)
#define MP_TARRAY_REMOVE_AT(arr, num, idx) do { memmove(&(arr)[(idx)], &(arr)[(idx) + 1], ((num) - (idx) - 1) * sizeof(*(arr))); (num)--; } while (0)
#define mp_assert(x) assert(x)
#define MP_WARN(ctx, ...) ((void)0)
#define MP_ERR(ctx, ...) ((void)0)
#define MP_INFO(ctx, ...) ((void)0)
#define MP_VERBOSE(ctx, ...) ((void)0)
#define MP_MSG(ctx, ...) ((void)0)
#define mp_msg(log, lev, ...) ((void)(lev))

#include "mpv_dec_ctrl.inc"

struct mp_log { int dummy; };
struct m_config_cache { void *opts; };
struct mp_codec_params { const char *codec, *codec_desc; struct demux_packet *first_packet; AVDOVIDecoderConfigurationRecord *dovi; };
struct demux_packet { int seq; };
struct mp_image { int imgfmt; void *planes[1], *hwctx; double pts, dts, pkt_duration; };
struct mp_frame { int type; struct mp_image *data; };
#define MAKE_FRAME(t, d) ((struct mp_frame){ .type = (t), .data = (d) })
struct vo_driver { int caps; };
struct vo { const struct vo_driver *driver; };
struct mp_hwdec_devices { int dummy; };
struct mp_image_pool { int dummy; };
struct mp_filter { void *priv; struct mp_log *log; void *packet_pool; };
struct mp_decoder { struct mp_filter *f; int (*control)(struct mp_filter *, enum dec_ctrl, void *); };
struct vd_lavc_params {
    bool fast, show_all, bitexact, old_x264, apply_cropping, check_hw_profile;
    int film_grain, skip_loop_filter, skip_idct, skip_frame, framedrop, threads, dr;
    char **avopts;
};
struct hwdec_opts { int software_fallback, hwdec_image_format, hwdec_extra_frames, hwdec_threads, mediacodec_operating_rate; char **hwdec_api, *hwdec_codecs; };
struct hwdec_info {
    char name[64], method_name[24];
    const AVCodec *codec;
    enum AVHWDeviceType lavc_device;
    bool copying, use_hw_frames, use_hw_device;
    enum AVPixelFormat pix_fmt;
    unsigned int flags;
    int auto_pos, rank;
};
enum lavc_busy_policy { LAVC_BUSY_UNEXPECTED = 0, LAVC_BUSY_WAKEUP };
struct lavc_state { bool eof_returned, packets_sent; enum lavc_busy_policy busy_policy; };
struct vd_framedrop_stats { int64_t performed; int pending; };

typedef struct lavc_ctx {
    struct mp_log *log;
    struct m_config_cache *opts_cache, *hwdec_opts_cache;
    struct vd_lavc_params *opts;
    struct hwdec_opts *hwdec_opts;
    struct mp_codec_params *codec;
    AVCodecContext *avctx;
    AVFrame *pic;
    AVPacket *avpkt;
    bool use_hwdec, flushing, requeue_progress, hwdec_failed, hwdec_notified, force_eof, intra_only;
    bool hw_probing, sent_packets_overflow, mediacodec_dv_fallback, mediacodec_dv_fallback_eligible, hwdec_request_reinit;
    struct hwdec_info hwdec;
    bstr *attempted_hwdecs;
    int num_attempted_hwdecs, framedrop_flags, applied_operating_rate, num_sent_packets, num_requeue_packets, num_delay_queue, max_delay_queue, hwdec_fail_count;
    AVRational codec_timebase;
    enum AVDiscard skip_frame;
    struct lavc_state state;
    const char *decoder, *hwdec_dv_route;
    struct demux_packet **sent_packets, **requeue_packets;
    struct mp_image **delay_queue;
    struct vo *vo;
    struct mp_hwdec_devices *hwdec_devs;
    AVBufferRef *hwdec_dev, *cached_hw_frames_ctx;
    struct mp_image_pool *hwdec_swpool;
    struct mp_decoder public;
} vd_ffmpeg_ctx;

struct mp_decoder_wrapper { struct mp_filter *vd; };
struct track { struct mp_decoder_wrapper *dec; };
struct MPContext { struct track *current_track[1][1]; };
struct mp_cmd_ctx { struct MPContext *mpctx; bool success; };

static const AVCodec codec_hevc_mc = { "hevc_mediacodec", AV_CODEC_ID_HEVC, "mediacodec" };
static const AVCodec codec_hevc_sw = { "hevc", AV_CODEC_ID_HEVC, NULL };
static const AVCodecDescriptor desc_hevc = { 0, "HEVC" };

typedef struct OpenRecord {
    char hwdec_name[64], mime[32], dv_route[32];
    int dolby_vision_opt, dv_filter;
    bool succeeded;
} OpenRecord;

static OpenRecord open_log[32];
static int open_log_count, wakeup_calls, core_wakeup_calls, reconfig_notify_calls, decoded_frames_count;
static int current_open_received_seqs[64], current_open_received_count, queued_for_output;
static bool fail_dv_open, fail_plain_hevc_open, fail_dv_decode_async, fail_plain_after_first_pkt, stall_dv_decode;

static int control(struct mp_filter *vd, enum dec_ctrl cmd, void *arg);
static int mp_decoder_wrapper_control(struct mp_decoder_wrapper *d, enum dec_ctrl cmd, void *arg) { return control(d->vd, cmd, arg); }
static void mp_notify(struct MPContext *m, int ev, void *a) { if (ev == MPV_EVENT_VIDEO_RECONFIG) reconfig_notify_calls++; }
static void mp_wakeup_core(struct MPContext *m) { core_wakeup_calls++; }

static int m_config_cache_update(struct m_config_cache *c) { return 0; }
static const AVCodec *avcodec_find_decoder_by_name(const char *n) { return &codec_hevc_sw; }
static const AVCodecDescriptor *avcodec_descriptor_get(int id) { return &desc_hevc; }
static AVRational mp_get_codec_timebase(struct mp_codec_params *c) { return (AVRational){1, 1000}; }
static void mp_set_avcodec_threads(struct mp_log *l, AVCodecContext *a, int t) {}
static AVFrame *av_frame_alloc(void) { return calloc(1, sizeof(AVFrame)); }
static void av_frame_free(AVFrame **f) { free(*f); *f = NULL; }
static void av_frame_unref(AVFrame *f) { memset(f, 0, sizeof(*f)); }
static AVPacket *av_packet_alloc(void) { return calloc(1, sizeof(AVPacket)); }
static void mp_free_av_packet(AVPacket **p) { free(*p); *p = NULL; }
static AVBufferRef *av_buffer_ref(AVBufferRef *r) { if (r) r->refcount++; return r; }
static void av_buffer_unref(AVBufferRef **r) { if (*r && --(*r)->refcount == 0) free(*r); *r = NULL; }
static int av_mediacodec_set_wakeup_callback(AVCodecContext *a, void (*cb)(void *), void *o)
{
    MediaCodecH264DecContext *s = a && a->codec == &codec_hevc_mc ? a->priv_data : NULL;
    return (s && s->ctx) ? 1 : AVERROR(ENOSYS);
}
static int av_mediacodec_input_drop_stats(AVCodecContext *a, int64_t *p, int *pend) { return AVERROR(ENOSYS); }
static void decoder_wakeup(void *o) {}
static void mp_filter_wakeup(struct mp_filter *vd) { wakeup_calls++; }
static void avcodec_flush_buffers(AVCodecContext *a) {}
static void reset_avctx(struct mp_filter *vd) {}
static void prepare_decoding(struct mp_filter *vd) {}
static void mp_codec_info_from_av(AVCodecContext *a, struct mp_codec_params *c) {}
static double mp_pts_from_av(int64_t pts, AVRational *tb) { return (double)pts; }
static int av_opt_set(void *obj, const char *n, const char *v, int f) { return 0; }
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
    if (avctx->codec != &codec_hevc_mc || !avctx->priv_data || !avopts) return;
    MediaCodecH264DecContext *s = avctx->priv_data;
    for (int i = 0; avopts[i] && avopts[i + 1]; i += 2) {
        if (!strcmp(avopts[i], "dolby_vision")) s->dolby_vision = atoi(avopts[i + 1]);
        else if (!strcmp(avopts[i], "dv_p7_mode"))
            s->dv_p7_mode = !strcmp(avopts[i + 1], "native") ? DV_P7_NATIVE :
                            !strcmp(avopts[i + 1], "convert") ? DV_P7_CONVERT :
                            !strcmp(avopts[i + 1], "strip") ? DV_P7_STRIP : DV_P7_AUTO;
    }
}
static int mp_set_avctx_codec_headers(AVCodecContext *avctx, struct mp_codec_params *c)
{
    if (c->dovi) {
        avctx->coded_side_data = calloc(1, sizeof(AVPacketSideData));
        avctx->coded_side_data[0] = (AVPacketSideData){ (uint8_t *)c->dovi, sizeof(*c->dovi), AV_PKT_DATA_DOVI_CONF };
        avctx->nb_coded_side_data = 1;
    }
    return 0;
}
static AVCodecContext *avcodec_alloc_context3(const AVCodec *codec)
{
    AVCodecContext *a = calloc(1, sizeof(*a));
    a->codec = codec;
    if (codec == &codec_hevc_mc) {
        MediaCodecH264DecContext *s = calloc(1, sizeof(*s));
        s->dolby_vision = 1; s->dv_p7_mode = DV_P7_AUTO; s->media3_rate = -1;
        a->priv_data = s;
    }
    return a;
}
static void avcodec_free_context(AVCodecContext **pa)
{
    if (!*pa) return;
    if ((*pa)->codec == &codec_hevc_mc && (*pa)->priv_data) { mediacodec_decode_close(*pa); free((*pa)->priv_data); }
    free((*pa)->coded_side_data);
    av_buffer_unref(&(*pa)->hw_device_ctx);
    free(*pa);
    *pa = NULL;
}
static int ff_mediacodec_dec_init(AVCodecContext *avctx, MediaCodecDecContext *ctx, const char *mime, FFAMediaFormat *fmt)
{
    OpenRecord *rec = &open_log[open_log_count++];
    vd_ffmpeg_ctx *vctx = avctx->opaque ? ((struct mp_filter *)avctx->opaque)->priv : NULL;
    MediaCodecH264DecContext *s = avctx->priv_data;
    *rec = (OpenRecord){ .dolby_vision_opt = s->dolby_vision, .dv_filter = s->dv_filter };
    snprintf(rec->hwdec_name, sizeof(rec->hwdec_name), "%s", (vctx && vctx->use_hwdec) ? vctx->hwdec.name : "software");
    snprintf(rec->mime, sizeof(rec->mime), "%s", mime);
    snprintf(rec->dv_route, sizeof(rec->dv_route), "%s", s->dv_route ? s->dv_route : "");
    bool is_dv = !strcmp(mime, "video/dolby-vision");
    if ((is_dv && fail_dv_open) || (!is_dv && fail_plain_hevc_open)) {
        free(ctx->codec_name); free(ctx);
        return AVERROR_EXTERNAL;
    }
    ctx->opened = 1;
    snprintf(avctx->opened_mime, sizeof(avctx->opened_mime), "%s", mime);
    rec->succeeded = true;
    return 0;
}
static int avcodec_open2(AVCodecContext *avctx, const AVCodec *codec, void *opts)
{
    current_open_received_count = queued_for_output = 0;
    if (codec == &codec_hevc_mc) {
        int ret = mediacodec_decode_init(avctx);
        if (ret < 0) {
            free(avctx->priv_data); avctx->priv_data = NULL;
            free(avctx->coded_side_data); avctx->coded_side_data = NULL; avctx->nb_coded_side_data = 0;
            avctx->codec = NULL;
        }
        return ret;
    }
    OpenRecord *rec = &open_log[open_log_count++];
    *rec = (OpenRecord){ .succeeded = true };
    snprintf(rec->hwdec_name, sizeof(rec->hwdec_name), "software");
    snprintf(rec->mime, sizeof(rec->mime), "software");
    return 0;
}
static void mp_set_av_packet(AVPacket *dst, struct demux_packet *src, AVRational *tb) { dst->pts = src ? src->seq : 0; dst->seq = src ? src->seq : -1; }
static struct demux_packet *demux_copy_packet(void *pool, struct demux_packet *pkt) { struct demux_packet *c = malloc(sizeof(*c)); *c = *pkt; return c; }
static void demux_packet_pool_push(void *pool, struct demux_packet *pkt) { free(pkt); }

static int avcodec_send_packet(AVCodecContext *avctx, const AVPacket *pkt)
{
    if (!pkt) return 0;
    vd_ffmpeg_ctx *vctx = avctx->opaque ? ((struct mp_filter *)avctx->opaque)->priv : NULL;
    bool is_mc = avctx->codec == &codec_hevc_mc;
    bool is_dv = is_mc && !strcmp(avctx->opened_mime, "video/dolby-vision");
    bool is_zc = vctx && vctx->use_hwdec && !vctx->hwdec.copying;
    if (is_dv && fail_dv_decode_async) return AVERROR_EXTERNAL;
    if (is_mc && !is_dv && is_zc && fail_plain_after_first_pkt) {
        current_open_received_seqs[current_open_received_count++] = pkt->seq;
        return AVERROR_EXTERNAL;
    }
    current_open_received_seqs[current_open_received_count++] = pkt->seq;
    queued_for_output++;
    return 0;
}
static AVBufferRef frame_buf_token = { 1 };
static int avcodec_receive_frame(AVCodecContext *avctx, AVFrame *pic)
{
    vd_ffmpeg_ctx *vctx = avctx->opaque ? ((struct mp_filter *)avctx->opaque)->priv : NULL;
    bool is_mc = avctx->codec == &codec_hevc_mc;
    bool is_dv = is_mc && !strcmp(avctx->opened_mime, "video/dolby-vision");
    bool is_zc = vctx && vctx->use_hwdec && !vctx->hwdec.copying;
    if (is_dv && fail_dv_decode_async) return AVERROR_EXTERNAL;
    if (is_dv && stall_dv_decode) return AVERROR(EAGAIN);
    if (is_mc && !is_dv && is_zc && fail_plain_after_first_pkt) return AVERROR_EXTERNAL;
    if (queued_for_output <= 0) return AVERROR(EAGAIN);
    queued_for_output--;
    pic->buf[0] = &frame_buf_token;
    pic->pts = ++decoded_frames_count;
    return 0;
}
static struct mp_image *mp_image_from_av_frame(AVFrame *p) { return calloc(1, sizeof(struct mp_image)); }
static struct mp_image *mp_img_swap_to_native(struct mp_image *i) { return i; }
static struct mp_image *mp_image_hw_download(struct mp_image *i, struct mp_image_pool *p) { return calloc(1, sizeof(*i)); }
static void mp_image_unrefp(struct mp_image **i) { free(*i); *i = NULL; }

static void select_and_set_hwdec(struct mp_filter *vd)
{
    vd_ffmpeg_ctx *ctx = vd->priv;
    static const struct { const char *name, *method; bool copying; } list[] = {
        { "hevc_mediacodec-mediacodec", "mediacodec", false },
        { "hevc_mediacodec-mediacodec-copy", "mediacodec-copy", true },
    };
    ctx->use_hwdec = false;
    for (int i = 0; i < 2; i++) {
        bool seen = false;
        for (int j = 0; j < ctx->num_attempted_hwdecs; j++)
            if (bstr_equals0(ctx->attempted_hwdecs[j], list[i].name)) seen = true;
        if (seen) continue;
        MP_TARRAY_APPEND(ctx, ctx->attempted_hwdecs, ctx->num_attempted_hwdecs, bstrdup(ctx, bstr0(list[i].name)));
        ctx->use_hwdec = true;
        ctx->hwdec = (struct hwdec_info){
            .codec = &codec_hevc_mc, .copying = list[i].copying,
            .pix_fmt = list[i].copying ? AV_PIX_FMT_NONE : AV_PIX_FMT_MEDIACODEC,
            .use_hw_device = !list[i].copying,
        };
        snprintf(ctx->hwdec.name, sizeof(ctx->hwdec.name), "%s", list[i].name);
        snprintf(ctx->hwdec.method_name, sizeof(ctx->hwdec.method_name), "%s", list[i].method);
        if (ctx->hwdec.use_hw_device) { ctx->hwdec_dev = calloc(1, sizeof(AVBufferRef)); ctx->hwdec_dev->refcount = 1; }
        return;
    }
}

static void init_avctx(struct mp_filter *vd);
static void uninit_avctx(struct mp_filter *vd);

#include "mpv_vd_lavc_dv.inc"

// --- Harness & scenarios

typedef struct TestEnv {
    struct mp_filter vd;
    vd_ffmpeg_ctx ctx;
    struct mp_log log;
    struct vd_lavc_params opts;
    struct m_config_cache opts_cache, hwdec_opts_cache;
    struct hwdec_opts hwdec_opts;
    struct mp_codec_params codec;
    char *avopts[8];
    struct mp_decoder_wrapper wrapper;
    struct track track;
    struct MPContext mpctx;
} TestEnv;

static AVDOVIDecoderConfigurationRecord mk_dovi(uint8_t prof, uint8_t rpu, uint8_t el, uint8_t bl, uint8_t cid)
{
    return (AVDOVIDecoderConfigurationRecord){
        .dv_profile = prof, .rpu_present_flag = rpu, .el_present_flag = el,
        .bl_present_flag = bl, .dv_bl_signal_compatibility_id = cid,
    };
}

static void env_init(TestEnv *e, AVDOVIDecoderConfigurationRecord *dovi, const char *dv_opt, const char *p7_mode)
{
    memset(e, 0, sizeof(*e));
    open_log_count = wakeup_calls = core_wakeup_calls = reconfig_notify_calls = decoded_frames_count = 0;
    fail_dv_open = fail_plain_hevc_open = fail_dv_decode_async = fail_plain_after_first_pkt = stall_dv_decode = false;
    int k = 0;
    if (dv_opt)  { e->avopts[k++] = "dolby_vision"; e->avopts[k++] = (char *)dv_opt; }
    if (p7_mode) { e->avopts[k++] = "dv_p7_mode";   e->avopts[k++] = (char *)p7_mode; }
    e->opts.avopts = e->avopts; e->opts_cache.opts = &e->opts;
    e->hwdec_opts.software_fallback = 3; e->hwdec_opts_cache.opts = &e->hwdec_opts;
    e->codec.codec = "hevc"; e->codec.dovi = dovi;
    e->vd.priv = &e->ctx; e->vd.log = &e->log;
    e->ctx.log = &e->log; e->ctx.opts_cache = &e->opts_cache; e->ctx.opts = &e->opts;
    e->ctx.hwdec_opts_cache = &e->hwdec_opts_cache; e->ctx.hwdec_opts = &e->hwdec_opts;
    e->ctx.codec = &e->codec; e->ctx.decoder = "hevc";
    e->wrapper.vd = &e->vd; e->track.dec = &e->wrapper;
    e->mpctx.current_track[0][STREAM_VIDEO] = &e->track;
}

static void env_cleanup(TestEnv *e)
{
    uninit_avctx(&e->vd);
    for (int i = 0; i < e->ctx.num_attempted_hwdecs; i++) free(e->ctx.attempted_hwdecs[i].start);
    free(e->ctx.attempted_hwdecs);
}

static bool pump_frame(TestEnv *e)
{
    for (int i = 0; i < 64; i++) {
        struct mp_frame out = { 0 };
        int r = receive_frame(&e->vd, &out);
        if (out.type == MP_FRAME_VIDEO) { free(out.data); return true; }
        if (r == AVERROR(EAGAIN)) return false;
    }
    return false;
}

static const char *get_dv_route(TestEnv *e)
{
    const char *r = NULL;
    return control(&e->vd, VDCTRL_GET_DV_ROUTE, &r) == CONTROL_TRUE ? r : NULL;
}

static bool run_cmd(TestEnv *e)
{
    struct mp_cmd_ctx cmd = { .mpctx = &e->mpctx, .success = true };
    cmd_hwdec_dv_fallback(&cmd);
    return cmd.success;
}

static void test_override_and_init_retry(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = mk_dovi(8, 1, 0, 1, 0), p7 = mk_dovi(7, 1, 1, 1, 6), p5 = mk_dovi(5, 1, 0, 1, 0);
    AVDOVIDecoderConfigurationRecord bad_p8 = mk_dovi(8, 0, 1, 1, 0); // malformed P8 with EL, no RPU

    // Real ff_dovi_get_conf: NULL, empty, truncated
    AVCodecContext tmp = { 0 };
    assert(!ff_dovi_get_conf(NULL) && !ff_dovi_get_conf(&tmp));
    AVPacketSideData trunc = { (uint8_t *)&p8, sizeof(p8) - 1, AV_PKT_DATA_DOVI_CONF };
    tmp.coded_side_data = &trunc; tmp.nb_coded_side_data = 1;
    assert(!ff_dovi_get_conf(&tmp));

    // P7 with dolby_vision=0 + dv_p7_mode=convert MUST strip; malformed P8 with EL MUST strip
    TestEnv e;
    env_init(&e, &p7, "0", "convert"); reinit(&e.vd);
    assert(open_log_count == 1 && !strcmp(open_log[0].mime, "video/hevc") && open_log[0].dv_filter == DV_FILTER_STRIP);
    env_cleanup(&e);

    env_init(&e, &bad_p8, "1", "auto"); reinit(&e.vd);
    assert(open_log_count == 1 && !strcmp(open_log[0].mime, "video/hevc") && open_log[0].dv_filter == DV_FILTER_STRIP);
    env_cleanup(&e);

    // P8 init failure -> retries plain HEVC once (DV_FILTER_NONE), vd-lavc-o untouched
    env_init(&e, &p8, "1", "auto"); fail_dv_open = true; reinit(&e.vd);
    assert(open_log_count == 2 && !strcmp(open_log[0].mime, "video/dolby-vision") && !strcmp(open_log[1].mime, "video/hevc"));
    assert(open_log[1].dv_filter == DV_FILTER_NONE && open_log[1].succeeded && !strcmp(e.avopts[1], "1"));
    struct demux_packet pkt = { 1 }; assert(send_packet(&e.vd, &pkt) == 0 && pump_frame(&e));
    assert(!strcmp(get_dv_route(&e), "base-layer"));
    env_cleanup(&e);

    // P7 (dv_p7_mode=convert) init failure -> retries plain HEVC once with DV_FILTER_STRIP
    dev_has_p7_dv = 0;
    env_init(&e, &p7, "1", "convert"); fail_dv_open = true; reinit(&e.vd);
    assert(open_log_count == 2 && !strcmp(open_log[0].dv_route, "dv-decoder-p81") && open_log[1].dv_filter == DV_FILTER_STRIP && open_log[1].succeeded);
    env_cleanup(&e);
    dev_has_p7_dv = 1;

    // P5 init failure -> never opens video/hevc; falls through mediacodec -> mediacodec-copy -> software
    env_init(&e, &p5, "1", "auto"); fail_dv_open = true; reinit(&e.vd);
    assert(open_log_count == 3 && !strcmp(open_log[0].mime, "video/dolby-vision") &&
           !strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec-copy") &&
           !strcmp(open_log[2].hwdec_name, "software") && e.ctx.avctx != NULL && !e.ctx.use_hwdec);
    env_cleanup(&e);

    // No DV decoder on device: plain HEVC failure is NOT retried a second time
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 0;
    env_init(&e, &p8, "1", "auto"); fail_plain_hevc_open = true; reinit(&e.vd);
    assert(open_log_count == 3 && !strcmp(open_log[0].hwdec_name, "hevc_mediacodec-mediacodec") &&
           !strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec-copy") &&
           !strcmp(open_log[2].hwdec_name, "software") && e.ctx.avctx != NULL && !e.ctx.use_hwdec);
    env_cleanup(&e);
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
}

static void test_probing_async_error_and_cascaded_replay(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = mk_dovi(8, 1, 0, 1, 0);

    // Sony Bravia error_1100: async error during probing replays sent_packets on mediacodec zero-copy
    TestEnv e;
    env_init(&e, &p8, "1", "auto"); reinit(&e.vd);
    assert(get_dv_route(&e) == NULL && e.ctx.mediacodec_dv_fallback_eligible);
    fail_dv_decode_async = true;
    struct demux_packet p1 = { 101 }, p2 = { 102 }, p3 = { 103 };
    send_packet(&e.vd, &p1); send_packet(&e.vd, &p2); send_packet(&e.vd, &p3);
    assert(e.ctx.hwdec_failed && pump_frame(&e));
    assert(open_log_count == 2 && !strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec") &&
           !strcmp(open_log[1].mime, "video/hevc") && !strcmp(get_dv_route(&e), "base-layer") &&
           current_open_received_seqs[0] == 101);
    env_cleanup(&e);

    // Cascaded failure during replay preserves unsent tail [102, 103] across DV -> plain HEVC -> mediacodec-copy
    env_init(&e, &p8, "1", "auto"); e.hwdec_opts.software_fallback = 1; reinit(&e.vd);
    stall_dv_decode = true;
    assert(send_packet(&e.vd, &p1) == 0 && send_packet(&e.vd, &p2) == 0 && send_packet(&e.vd, &p3) == 0);
    stall_dv_decode = false; fail_dv_decode_async = true; fail_plain_after_first_pkt = true;
    assert(pump_frame(&e)); pump_frame(&e); pump_frame(&e);
    assert(open_log_count == 3 && !strcmp(open_log[2].hwdec_name, "hevc_mediacodec-mediacodec-copy") &&
           current_open_received_count == 3 && current_open_received_seqs[0] == 101 &&
           current_open_received_seqs[1] == 102 && current_open_received_seqs[2] == 103);
    env_cleanup(&e);

    // Mid-stream async error (after frame 1) must NOT trigger DV retry on mediacodec OR on a
    // subsequent mediacodec-copy probe (where hw_probing resets to true while hwdec_notified stays true).
    env_init(&e, &p8, "1", "auto"); reinit(&e.vd);
    assert(send_packet(&e.vd, &p1) == 0 && pump_frame(&e));
    assert(!strcmp(get_dv_route(&e), "dv-decoder") && e.ctx.hwdec_notified && !e.ctx.hw_probing);
    fail_dv_decode_async = true;
    send_packet(&e.vd, &p1); send_packet(&e.vd, &p2); send_packet(&e.vd, &p3);
    assert(e.ctx.hwdec_failed);
    struct mp_frame out = { 0 };
    assert(receive_frame(&e.vd, &out) == 0);
    assert(open_log_count == 2 && !strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec-copy"));
    // mediacodec-copy now has hw_probing=true, hwdec_notified=true: failing before a frame must
    // advance straight to software rather than retrying mediacodec-copy as plain HEVC!
    assert(e.ctx.hw_probing && e.ctx.hwdec_notified);
    send_packet(&e.vd, &p1); send_packet(&e.vd, &p2); send_packet(&e.vd, &p3);
    assert(e.ctx.hwdec_failed && receive_frame(&e.vd, &out) == 0);
    assert(open_log_count == 3 && !strcmp(open_log[2].hwdec_name, "software") && e.ctx.avctx != NULL && !e.ctx.use_hwdec);
    env_cleanup(&e);

    // Overflowed probing buffer (>32 packets): automatic retry must NOT replay an incomplete buffer.
    env_init(&e, &p8, "1", "auto"); stall_dv_decode = true; reinit(&e.vd);
    for (int i = 1; i <= 35; i++) { struct demux_packet p = { i }; assert(send_packet(&e.vd, &p) == 0); }
    assert(e.ctx.sent_packets_overflow);
    stall_dv_decode = false; fail_dv_decode_async = true;
    send_packet(&e.vd, &p1); send_packet(&e.vd, &p2); send_packet(&e.vd, &p3);
    assert(e.ctx.hwdec_failed && receive_frame(&e.vd, &out) == 0);
    assert(open_log_count == 2 && !strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec-copy"));
    env_cleanup(&e);
}

static void test_probing_stall_command_and_route_semantics(void)
{
    dev_has_p5_dv = dev_has_p7_dv = dev_has_p8_dv = 1;
    AVDOVIDecoderConfigurationRecord p8 = mk_dovi(8, 1, 0, 1, 0), p5 = mk_dovi(5, 1, 0, 1, 0);

    // Silent stall during probing via cmd_hwdec_dv_fallback: preserves replay buffer, wakes core,
    // and keeps state.packets_sent=true so immediate EOF still drains the replayed packets.
    TestEnv e;
    env_init(&e, &p8, "1", "auto"); stall_dv_decode = true; reinit(&e.vd);
    struct demux_packet p1 = { 1 }, p2 = { 2 };
    assert(send_packet(&e.vd, &p1) == 0 && send_packet(&e.vd, &p2) == 0 && !pump_frame(&e));
    e.ctx.state.packets_sent = true;
    assert(run_cmd(&e) && e.ctx.num_requeue_packets == 2 && e.ctx.state.packets_sent &&
           reconfig_notify_calls == 1 && core_wakeup_calls == 1);
    assert(!run_cmd(&e)); // second attempt refuses
    assert(pump_frame(&e) && current_open_received_seqs[0] == 1 && !strcmp(get_dv_route(&e), "base-layer"));

    // Mid-stream stall command refused (hw_probing == false)
    assert(!run_cmd(&e));

    // Track switch / reinit to P5 opens DV cleanly (vd-lavc-o never mutated); P5 excluded from stall command
    e.codec.dovi = &p5; stall_dv_decode = false; reinit(&e.vd);
    assert(!strcmp(open_log[open_log_count - 1].mime, "video/dolby-vision") && !run_cmd(&e));

    // Track switch / reinit to non-DV HEVC reports "none" once settled (clears dolbyVisionDecoder)
    e.codec.dovi = NULL; reinit(&e.vd);
    assert(get_dv_route(&e) == NULL && send_packet(&e.vd, &p1) == 0 && pump_frame(&e));
    assert(!strcmp(get_dv_route(&e), "none"));
    env_cleanup(&e);

    // Stall fallback where plain HEVC open fails: reaches software (avctx != NULL) and reports false!
    env_init(&e, &p8, "1", "auto"); stall_dv_decode = true; reinit(&e.vd);
    fail_plain_hevc_open = true;
    assert(!run_cmd(&e) && e.ctx.avctx != NULL && !e.ctx.use_hwdec);
    assert(send_packet(&e.vd, &p1) == 0 && pump_frame(&e) && !strcmp(get_dv_route(&e), "none"));
    env_cleanup(&e);

    // VDCTRL_FORCE_HWDEC_FALLBACK (VO format rejection) skips plain HEVC retry
    env_init(&e, &p8, "1", "auto"); reinit(&e.vd);
    assert(control(&e.vd, VDCTRL_FORCE_HWDEC_FALLBACK, NULL) == CONTROL_OK &&
           !strcmp(open_log[1].hwdec_name, "hevc_mediacodec-mediacodec-copy"));
    env_cleanup(&e);
}

int main(void)
{
    test_override_and_init_retry();
    test_probing_async_error_and_cascaded_replay();
    test_probing_stall_command_and_route_semantics();
    printf("PASS: Android MediaCodec DV startup/probing fallback, packet replay, P7 strip, P5 exclusion, and live route reporting\n");
    return 0;
}
