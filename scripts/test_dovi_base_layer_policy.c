// Regression tests for the shared FFmpeg Dolby Vision side-data lookup and
// base-layer fallback policy (libavcodec/dovi_convert.{h,c}) and Apple
// VideoToolbox's DV->HEVC fallback behavior (libavcodec/videotoolbox.c),
// extracted verbatim by test_dovi_base_layer_policy.sh.
#include <assert.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define AV_LOG_WARNING 24
#define HEVC_NAL_UNSPEC62 62
#define HEVC_NAL_UNSPEC63 63

#define kCMVideoCodecType_HEVC               0x68766331u
#define kCMVideoCodecType_DolbyVisionHEVC_FF 0x64766831u

typedef uint32_t CMVideoCodecType;
typedef int32_t OSStatus;
typedef void *CFDictionaryRef;
typedef void *CMFormatDescriptionRef;
typedef void *VTDecompressionSessionRef;
typedef struct VTDecompressionOutputCallbackRecord { int dummy; } VTDecompressionOutputCallbackRecord;

enum AVPacketSideDataType {
    AV_PKT_DATA_OTHER = 1,
    AV_PKT_DATA_DOVI_CONF = 31,
};

typedef struct AVPacketSideData {
    uint8_t *data;
    size_t size;
    enum AVPacketSideDataType type;
} AVPacketSideData;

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

typedef struct H2645NAL {
    int type;
    const uint8_t *raw_data;
    int raw_size;
} H2645NAL;

typedef struct HEVCContext {
    struct {
        H2645NAL nals[8];
        int nb_nals;
    } pkt;
} HEVCContext;

typedef struct AVVideotoolboxContext {
    CMVideoCodecType cm_codec_type;
    CMFormatDescriptionRef cm_fmt_desc;
    VTDecompressionSessionRef session;
} AVVideotoolboxContext;

typedef struct AVCodecContext {
    HEVCContext *priv_data;
    AVVideotoolboxContext *vt;
    AVPacketSideData *coded_side_data;
    int nb_coded_side_data;
} AVCodecContext;

static void av_log(void *ctx, int level, const char *fmt, ...) {}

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

#include "dovi_policy.inc"

// --- VideoToolbox stubs

static int vt_slice_calls, vt_rpu_convert_calls;
static int vt_create_attempts;
static CMVideoCodecType vt_tried_codecs[4];
static OSStatus vt_create_results[4];
static int vt_spec_token, vt_fmt_token, vt_session_token;

static AVVideotoolboxContext *videotoolbox_get_context(AVCodecContext *avctx)
{
    return avctx ? avctx->vt : NULL;
}

static int videotoolbox_common_decode_slice(AVCodecContext *avctx,
                                            const uint8_t *buffer,
                                            uint32_t size)
{
    vt_slice_calls++;
    return 0;
}

static int videotoolbox_hevc_decode_dovi_p81_rpu(AVCodecContext *avctx,
                                                 const uint8_t *buffer,
                                                 uint32_t size)
{
    vt_rpu_convert_calls++;
    return 0;
}

static CFDictionaryRef videotoolbox_session_setup(AVCodecContext *avctx,
                                                  AVVideotoolboxContext *videotoolbox,
                                                  CMVideoCodecType codec_type)
{
    assert(vt_create_attempts < 4);
    vt_tried_codecs[vt_create_attempts] = codec_type;
    videotoolbox->cm_codec_type = codec_type;
    videotoolbox->cm_fmt_desc = &vt_fmt_token;
    return &vt_spec_token;
}

static void CFRelease(void *ref) {}

static OSStatus VTDecompressionSessionCreate(void *allocator,
                                             CMFormatDescriptionRef fmt_desc,
                                             CFDictionaryRef decoder_spec,
                                             CFDictionaryRef buf_attr,
                                             VTDecompressionOutputCallbackRecord *cb,
                                             VTDecompressionSessionRef *session_out)
{
    int idx = vt_create_attempts++;
    assert(idx < 4);
    OSStatus st = vt_create_results[idx];
    if (!st)
        *session_out = &vt_session_token;
    return st;
}

// Forward declaration matching videotoolbox.c's ordering.
static int videotoolbox_dovi_needs_p81_conversion(const AVDOVIDecoderConfigurationRecord *dovi);

#include "videotoolbox_dovi.inc"

// Run VideoToolbox's exact session creation + retry loop verbatim.
static OSStatus run_vt_session_retry(AVCodecContext *avctx, CMVideoCodecType initial)
{
    AVVideotoolboxContext *videotoolbox = avctx->vt;
    CMVideoCodecType cm_codec_type = initial;
    CFDictionaryRef decoder_spec = NULL;
    CFDictionaryRef buf_attr = NULL;
    VTDecompressionOutputCallbackRecord decoder_cb = { 0 };
    OSStatus status = -1;

    vt_create_attempts = 0;
    memset(vt_tried_codecs, 0, sizeof(vt_tried_codecs));

    #include "videotoolbox_retry.inc"

    (void)decoder_spec;
    return status;
}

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

static void set_avctx_dovi(AVCodecContext *avctx, AVPacketSideData *sd,
                           AVDOVIDecoderConfigurationRecord *dovi)
{
    if (!dovi) {
        avctx->coded_side_data = NULL;
        avctx->nb_coded_side_data = 0;
        return;
    }
    sd->type = AV_PKT_DATA_DOVI_CONF;
    sd->data = (uint8_t *)dovi;
    sd->size = sizeof(*dovi);
    avctx->coded_side_data = sd;
    avctx->nb_coded_side_data = 1;
}

static void test_shared_side_data_lookup(void)
{
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);
    uint8_t dummy[4] = { 1, 2, 3, 4 };
    AVCodecContext avctx = { 0 };

    // NULL avctx or empty coded_side_data -> NULL
    assert(ff_dovi_get_conf(NULL) == NULL);
    assert(ff_dovi_get_conf(&avctx) == NULL);
    assert(videotoolbox_dovi_get_conf(&avctx) == NULL);

    // Unrelated side data -> NULL
    AVPacketSideData unrelated = { .data = dummy, .size = sizeof(dummy), .type = AV_PKT_DATA_OTHER };
    avctx.coded_side_data = &unrelated;
    avctx.nb_coded_side_data = 1;
    assert(ff_dovi_get_conf(&avctx) == NULL);

    // Truncated AV_PKT_DATA_DOVI_CONF -> NULL
    AVPacketSideData truncated = {
        .data = (uint8_t *)&p8,
        .size = sizeof(p8) - 1,
        .type = AV_PKT_DATA_DOVI_CONF,
    };
    avctx.coded_side_data = &truncated;
    avctx.nb_coded_side_data = 1;
    assert(ff_dovi_get_conf(&avctx) == NULL);
    assert(videotoolbox_dovi_get_conf(&avctx) == NULL);

    // Valid AV_PKT_DATA_DOVI_CONF alongside unrelated side data -> exact record
    AVPacketSideData mixed[2] = {
        unrelated,
        { .data = (uint8_t *)&p8, .size = sizeof(p8), .type = AV_PKT_DATA_DOVI_CONF },
    };
    avctx.coded_side_data = mixed;
    avctx.nb_coded_side_data = 2;
    assert(ff_dovi_get_conf(&avctx) == &p8);
    assert(videotoolbox_dovi_get_conf(&avctx) == &p8);
}

static void test_shared_policy(void)
{
    // NULL and missing base layer: ineligible
    assert(ff_dovi_base_layer_fallback(NULL) == FF_DOVI_FALLBACK_NONE);
    assert(!ff_dovi_has_compatible_base_layer(NULL));

    AVDOVIDecoderConfigurationRecord p8_nobl = make_dovi(8, 1, 0, 0, 1);
    assert(ff_dovi_base_layer_fallback(&p8_nobl) == FF_DOVI_FALLBACK_NONE);

    // Profile 5: IPT/ICtCp base layer, never eligible
    AVDOVIDecoderConfigurationRecord p5 = make_dovi(5, 1, 0, 1, 0);
    assert(ff_dovi_base_layer_fallback(&p5) == FF_DOVI_FALLBACK_NONE);
    assert(!ff_dovi_has_compatible_base_layer(&p5));

    // Profile 8 (compat 0, 1, 2, 4): eligible, preserve base layer as-is
    for (uint8_t cid = 0; cid <= 4; cid++) {
        AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, cid);
        assert(ff_dovi_base_layer_fallback(&p8) == FF_DOVI_FALLBACK_BASE_LAYER);
        assert(ff_dovi_has_compatible_base_layer(&p8));
    }

    // Profile 7 (RPU + BL): eligible, must strip EL/RPU
    AVDOVIDecoderConfigurationRecord p7 = make_dovi(7, 1, 1, 1, 6);
    assert(ff_dovi_base_layer_fallback(&p7) == FF_DOVI_FALLBACK_BASE_LAYER_STRIP);
    assert(ff_dovi_has_compatible_base_layer(&p7));

    // Profile 7 without RPU or without BL: ineligible
    AVDOVIDecoderConfigurationRecord p7_norpu = make_dovi(7, 0, 1, 1, 6);
    assert(ff_dovi_base_layer_fallback(&p7_norpu) == FF_DOVI_FALLBACK_NONE);
    AVDOVIDecoderConfigurationRecord p7_nobl = make_dovi(7, 1, 1, 0, 6);
    assert(ff_dovi_base_layer_fallback(&p7_nobl) == FF_DOVI_FALLBACK_NONE);

    // Other profiles (4, 9, 10): ineligible
    AVDOVIDecoderConfigurationRecord p4 = make_dovi(4, 1, 1, 1, 2);
    AVDOVIDecoderConfigurationRecord p10 = make_dovi(10, 1, 0, 1, 1);
    assert(ff_dovi_base_layer_fallback(&p4) == FF_DOVI_FALLBACK_NONE);
    assert(ff_dovi_base_layer_fallback(&p10) == FF_DOVI_FALLBACK_NONE);
}

static void test_videotoolbox_fallback_and_apple_behavior(void)
{
    HEVCContext hevc = { 0 };
    AVVideotoolboxContext vt = { 0 };
    AVCodecContext avctx = { .priv_data = &hevc, .vt = &vt };
    AVPacketSideData sd = { 0 };

    const uint8_t rpu_nal[] = { (uint8_t)(HEVC_NAL_UNSPEC62 << 1), 1, 0x19, 0x08 };
    const uint8_t el_nal[]  = { (uint8_t)(HEVC_NAL_UNSPEC63 << 1), 1, 0xAA, 0xBB };
    const uint8_t vcl_nal[] = { (uint8_t)(19 << 1), 1, 0x11, 0x22 };

    hevc.pkt.nb_nals = 1;
    hevc.pkt.nals[0].type = HEVC_NAL_UNSPEC62;
    hevc.pkt.nals[0].raw_data = rpu_nal;
    hevc.pkt.nals[0].raw_size = sizeof(rpu_nal);

    unsetenv("PLEZY_DV_CONVERSION_MODE");

    // 1. P8.0 DV session failure -> retries plain HEVC once
    AVDOVIDecoderConfigurationRecord p8 = make_dovi(8, 1, 0, 1, 0);
    set_avctx_dovi(&avctx, &sd, &p8);
    assert(videotoolbox_dovi_is_apple_hevc(&p8));
    vt_create_results[0] = -12906;
    vt_create_results[1] = 0;
    assert(run_vt_session_retry(&avctx, kCMVideoCodecType_DolbyVisionHEVC_FF) == 0);
    assert(vt_create_attempts == 2);
    assert(vt_tried_codecs[0] == kCMVideoCodecType_DolbyVisionHEVC_FF);
    assert(vt_tried_codecs[1] == kCMVideoCodecType_HEVC);
    assert(!videotoolbox_session_is_dovi(&avctx));
    vt_slice_calls = vt_rpu_convert_calls = 0;
    assert(videotoolbox_hevc_append_dovi_rpus(&avctx) == 0);
    assert(vt_slice_calls == 0 && vt_rpu_convert_calls == 0);

    // 2. P5 DV session failure -> must NOT retry plain HEVC
    AVDOVIDecoderConfigurationRecord p5 = make_dovi(5, 1, 0, 1, 0);
    set_avctx_dovi(&avctx, &sd, &p5);
    assert(videotoolbox_dovi_is_apple_hevc(&p5));
    vt_create_results[0] = -12906;
    vt_create_results[1] = 0;
    assert(run_vt_session_retry(&avctx, kCMVideoCodecType_DolbyVisionHEVC_FF) == -12906);
    assert(vt_create_attempts == 1);
    assert(vt_tried_codecs[0] == kCMVideoCodecType_DolbyVisionHEVC_FF);

    // 3. P7 (auto mode) DV session failure -> retries plain HEVC; EL/RPU stripped, no RPU append
    AVDOVIDecoderConfigurationRecord p7 = make_dovi(7, 1, 1, 1, 6);
    set_avctx_dovi(&avctx, &sd, &p7);
    assert(videotoolbox_dovi_is_apple_hevc(&p7));
    vt_create_results[0] = -12906;
    vt_create_results[1] = 0;
    assert(run_vt_session_retry(&avctx, kCMVideoCodecType_DolbyVisionHEVC_FF) == 0);
    assert(vt_create_attempts == 2);
    assert(vt_tried_codecs[1] == kCMVideoCodecType_HEVC);
    assert(!videotoolbox_session_is_dovi(&avctx));

    vt_slice_calls = vt_rpu_convert_calls = 0;
    assert(videotoolbox_hevc_decode_slice(&avctx, el_nal, sizeof(el_nal)) == 0);
    assert(videotoolbox_hevc_decode_slice(&avctx, rpu_nal, sizeof(rpu_nal)) == 0);
    assert(vt_slice_calls == 0);
    assert(videotoolbox_hevc_decode_slice(&avctx, vcl_nal, sizeof(vcl_nal)) == 0);
    assert(vt_slice_calls == 1);
    assert(videotoolbox_hevc_append_dovi_rpus(&avctx) == 0);
    assert(vt_rpu_convert_calls == 0);

    // 4. Apple preservation: PLEZY_DV_CONVERSION_MODE=disabled leaves P7 untouched
    setenv("PLEZY_DV_CONVERSION_MODE", "disabled", 1);
    assert(!videotoolbox_dovi_is_apple_hevc(&p7));
    vt_slice_calls = 0;
    assert(videotoolbox_hevc_decode_slice(&avctx, el_nal, sizeof(el_nal)) == 0);
    assert(vt_slice_calls == 1);
    unsetenv("PLEZY_DV_CONVERSION_MODE");
}

int main(void)
{
    test_shared_side_data_lookup();
    test_shared_policy();
    test_videotoolbox_fallback_and_apple_behavior();
    printf("PASS: shared Dolby Vision lookup/policy and VideoToolbox fallback preserve P8/P7 fallback and exclude P5\n");
    return 0;
}
