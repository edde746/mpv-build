// Exercise the production HEVC half of FFmpeg's VideoToolbox hwaccel, built by
// test_videotoolbox_dovi.sh: the samples it assembles and its Dolby Vision
// session policy. No Apple framework is needed: a stand-in session records
// each sample and fails what VideoToolbox was seen to fail, a Dolby Vision
// access unit without an RPU and a picture whose reference was lost.
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define AVERROR(value) (-(value))
#define AVERROR_UNKNOWN (-1000)
#define AVERROR_INVALIDDATA (-1001)
#define FF_ARRAY_ELEMS(a) (sizeof(a) / sizeof((a)[0]))
#define av_log(...) ((void)0)
#define av_free free
#define AV_WB32(p, v) do { \
        uint8_t *p_ = (p); unsigned v_ = (v); \
        p_[0] = v_ >> 24; p_[1] = v_ >> 16; p_[2] = v_ >> 8; p_[3] = v_; \
    } while (0)

#define CHECK(cond) do { \
        if (!(cond)) { \
            fprintf(stderr, "%s:%d: check failed: %s\n", __FILE__, __LINE__, #cond); \
            exit(1); \
        } \
    } while (0)

enum {
    HEVC_NAL_TRAIL_R = 1, HEVC_NAL_BLA_W_LP = 16, HEVC_NAL_IDR_W_RADL = 19,
    HEVC_NAL_RSV_IRAP_VCL23 = 23, HEVC_NAL_PPS = 34, HEVC_NAL_SEI_PREFIX = 39,
    HEVC_NAL_UNSPEC62 = 62,
};
enum { kCMVideoCodecType_HEVC = 1, kCMVideoCodecType_DolbyVisionHEVC_FF };
enum { AV_PKT_DATA_DOVI_CONF = 1 };

typedef struct AVDOVIDecoderConfigurationRecord {
    uint8_t dv_version_major, dv_version_minor, dv_profile, dv_level;
    uint8_t rpu_present_flag, el_present_flag, bl_present_flag;
    uint8_t dv_bl_signal_compatibility_id;
} AVDOVIDecoderConfigurationRecord;
typedef struct { uint8_t *data; size_t size; int type; } AVPacketSideData;
typedef struct AVVideotoolboxContext { int cm_codec_type; } AVVideotoolboxContext;
typedef struct { size_t crop_left, crop_right, crop_top, crop_bottom; } AVFrame;
typedef struct { int unused; } AVBufferRef;
typedef void *CVImageBufferRef;
typedef struct { const uint8_t *raw_data; int raw_size, type; } H2645NAL;
typedef struct { AVFrame *f; } HEVCFrame;
typedef struct {
    struct { H2645NAL *nals; int nb_nals; } pkt;
    HEVCFrame *cur_frame;
    int first_nal_type;
} HEVCContext;
typedef struct { void *hwaccel_priv_data; } AVCodecInternal;
typedef struct { HEVCContext *priv_data; AVCodecInternal *internal; } AVCodecContext;

#include "vt_context.inc"

static AVVideotoolboxContext session;
static AVDOVIDecoderConfigurationRecord conf;
static AVPacketSideData conf_sd = { (uint8_t *)&conf, sizeof(conf), AV_PKT_DATA_DOVI_CONF };

static AVVideotoolboxContext *videotoolbox_get_context(AVCodecContext *avctx) { return &session; }

static const AVPacketSideData *ff_get_coded_side_data(AVCodecContext *avctx, int type)
{
    return conf.dv_profile ? &conf_sd : NULL;
}

// Like the original, a no-op while the allocation is large enough.
static void *fast_realloc(void *ptr, unsigned *size, size_t min_size)
{
    if (min_size <= *size)
        return ptr;
    *size = min_size;
    return realloc(ptr, min_size);
}
#define av_fast_realloc(ptr, size, min) fast_realloc(ptr, (unsigned *)(size), min)

// A converted RPU starts with 0xC1 behind its NAL header; one with 0xBA there
// does not convert.
static int ff_dovi_convert_p7_rpu_to_p81(const uint8_t *nal, size_t size,
                                         uint8_t **out, size_t *out_size, void *logctx)
{
    if (nal[2] == 0xBA)
        return AVERROR_INVALIDDATA;
    *out = malloc(size);
    memcpy(*out, nal, size);
    (*out)[2] = 0xC1;
    *out_size = size;
    return 0;
}

static int ff_videotoolbox_common_end_frame(AVCodecContext *avctx, AVFrame *frame);
static int videotoolbox_reconfig(AVCodecContext *avctx);
#include "videotoolbox_dovi.inc"

static int opens, samples;
static bool data_is_bad;      // no session decodes the pictures
static bool have_reference;
static char sample[256];      // NAL types and third bytes of the last sample

static void open_session(AVCodecContext *avctx)
{
    videotoolbox_dovi_latch_conf(avctx);
    session.cm_codec_type = videotoolbox_dovi_is_apple_hevc(videotoolbox_dovi_get_conf(avctx)) ?
                            kCMVideoCodecType_DolbyVisionHEVC_FF : kCMVideoCodecType_HEVC;
    have_reference = false;
    opens++;
}

static int videotoolbox_reconfig(AVCodecContext *avctx)
{
    VTContext *vtctx = avctx->internal->hwaccel_priv_data;

    if (vtctx->reconfig_needed) {
        vtctx->reconfig_needed = false;
        open_session(avctx);
    }
    return 0;
}

static int ff_videotoolbox_common_end_frame(AVCodecContext *avctx, AVFrame *frame)
{
    VTContext *vtctx = avctx->internal->hwaccel_priv_data;
    bool rpu = false, irap = false;

    videotoolbox_reconfig(avctx);
    samples++;
    sample[0] = 0;
    for (int i = 0; i < vtctx->bitstream_size;) {
        const uint8_t *p = vtctx->bitstream + i;
        int size = p[0] << 24 | p[1] << 16 | p[2] << 8 | p[3], type = p[4] >> 1 & 63;
        rpu  |= type == HEVC_NAL_UNSPEC62;
        irap |= type == HEVC_NAL_IDR_W_RADL;
        snprintf(sample + strlen(sample), sizeof(sample) - strlen(sample),
                 "%s%d:%x", i ? " " : "", type, p[6]);
        i += 4 + size;
    }
    if (data_is_bad || (!rpu && videotoolbox_session_is_dovi(avctx))) {
        vtctx->reconfig_needed = true;
        return AVERROR_UNKNOWN;
    }
    if (!irap && !have_reference)
        return AVERROR_UNKNOWN;
    have_reference = true;
    return 0;
}

static VTContext *vt;
static AVFrame frame;
static HEVCFrame hevc_frame = { &frame };
static HEVCContext hevc = { .cur_frame = &hevc_frame };
static AVCodecInternal internal;
static AVCodecContext avctx = { &hevc, &internal };

static void hwaccel_close(void)
{
    if (vt) {
        free(vt->bitstream);
        free(vt->dovi_rpu);
        free(vt);
    }
    vt = internal.hwaccel_priv_data = NULL;
}

static void stream(int profile, int compatibility)
{
    hwaccel_close();
    conf = (AVDOVIDecoderConfigurationRecord){ .dv_profile = profile, .rpu_present_flag = 1,
        .bl_present_flag = 1, .dv_bl_signal_compatibility_id = compatibility };
    opens = samples = 0;
    data_is_bad = false;
}

// Decode one access unit the way hevcdec.c drives the hwaccel. `nals` holds
// (type, third byte) pairs up to a zero type.
static int decode(const int (*nals)[2])
{
    uint8_t raw[8][4];
    H2645NAL list[8];
    int nb = 0;

    for (; nals[nb][0]; nb++) {
        memcpy(raw[nb], (uint8_t[]){ nals[nb][0] << 1, 1, nals[nb][1], 0x80 }, 4);
        list[nb] = (H2645NAL){ raw[nb], 4, nals[nb][0] };
    }
    hevc.pkt.nals    = list;
    hevc.pkt.nb_nals = nb;
    for (int i = 0; i < nb; i++) {
        if (list[i].type == HEVC_NAL_SEI_PREFIX || list[i].type == HEVC_NAL_PPS) {
            if (vt)
                CHECK(!videotoolbox_hevc_decode_params(&avctx, list[i].type, raw[i], 4));
        } else if (list[i].type <= HEVC_NAL_RSV_IRAP_VCL23) {
            if (!vt) { // the first slice is what opens the hwaccel
                internal.hwaccel_priv_data = vt = calloc(1, sizeof(*vt));
                open_session(&avctx);
            }
            hevc.first_nal_type = list[i].type;
            CHECK(!videotoolbox_hevc_start_frame(&avctx, NULL, NULL, 0));
            CHECK(!videotoolbox_hevc_decode_slice(&avctx, raw[i], 4));
        }
    }
    int ret = videotoolbox_hevc_end_frame(&avctx);
    CHECK(!vt->bitstream_size);
    return ret;
}
#define AU(...) decode((const int[][2]){ __VA_ARGS__, { 0 } })
#define KEY { HEVC_NAL_IDR_W_RADL, 0x10 }
#define PIC { HEVC_NAL_TRAIL_R, 0x20 }
#define SEI(x) { HEVC_NAL_SEI_PREFIX, x }
#define RPU(x) { HEVC_NAL_UNSPEC62, x }
#define SAMPLE_IS(s) CHECK(!strcmp(sample, s))
#define IS_DOVI() (session.cm_codec_type == kCMVideoCodecType_DolbyVisionHEVC_FF)

static void test_prefix_seis_reach_vt_once(void)
{
    stream(0, 0);
    CHECK(!AU(SEI(4), SEI(5), KEY));
    SAMPLE_IS("39:4 39:5 19:10");
    CHECK(!AU(SEI(6), PIC));
    SAMPLE_IS("39:6 1:20");
    CHECK(!AU(PIC));
    SAMPLE_IS("1:20");
}

static void test_missing_rpu_repeats_the_last_one(void)
{
    stream(8, 1);
    CHECK(!AU(KEY, RPU(7)));
    CHECK(!AU(PIC, RPU(8)));
    CHECK(!AU(PIC));
    SAMPLE_IS("1:20 62:8");
    CHECK(!AU(PIC, RPU(9)));
    SAMPLE_IS("1:20 62:9");
    CHECK(opens == 1 && samples == 4 && IS_DOVI());
}

static void test_rpu_that_does_not_convert(void)
{
    stream(7, 6);
    CHECK(!AU(KEY, RPU(7)));
    SAMPLE_IS("19:10 62:c1");
    CHECK(!AU(PIC, RPU(0xBA)));
    SAMPLE_IS("1:20 62:c1");
    CHECK(opens == 1 && IS_DOVI());

    // None ever converted: the base layer plays instead, first picture included.
    stream(7, 6);
    CHECK(!AU(KEY, RPU(0xBA)));
    CHECK(!IS_DOVI());
    CHECK(!AU(PIC, RPU(7)));
    SAMPLE_IS("1:20");
    CHECK(opens == 2 && samples == 3);
}

static void test_session_that_decodes_nothing(void)
{
    stream(8, 1);
    CHECK(!AU(KEY));
    CHECK(!IS_DOVI() && opens == 2);
    vt->reconfig_needed = true; // a later restart stays with plain HEVC
    CHECK(!AU(KEY, RPU(7)));
    CHECK(!IS_DOVI());
    SAMPLE_IS("19:10");

    // A picture neither session decodes says nothing about Dolby Vision.
    stream(8, 1);
    data_is_bad = true;
    CHECK(AU(KEY, RPU(7)) < 0);
    data_is_bad = false;
    CHECK(!AU(KEY, RPU(8)));
    CHECK(IS_DOVI());

    // Nor does one that lacks its reference.
    stream(8, 1);
    CHECK(AU(PIC, RPU(7)) < 0);
    CHECK(opens == 1);
    CHECK(!AU(KEY, RPU(8)));
    CHECK(IS_DOVI());

    // Once pictures came out, a failure is the picture's.
    data_is_bad = true;
    CHECK(AU(KEY, RPU(7)) < 0);
    data_is_bad = false;
    CHECK(!AU(KEY, RPU(8)));
    CHECK(IS_DOVI());

    // Profile 5 has no base layer to show.
    stream(5, 0);
    CHECK(AU(KEY) < 0);
    CHECK(opens == 1 && samples == 1);
}

static void test_profile_8_compatibility(void)
{
    static const bool dovi[] = { [0] = true, [1] = true, [2] = false, [4] = true, [6] = true };
    for (int id = 0; id < 7; id++) {
        if (id == 3 || id == 5)
            continue;
        stream(8, id);
        CHECK(!AU(KEY, RPU(7)));
        CHECK(IS_DOVI() == dovi[id]);
    }
}

static void test_conversion_mode_is_the_sessions(void)
{
    stream(7, 6);
    setenv("PLEZY_DV_CONVERSION_MODE", "auto", 1);
    CHECK(!AU(KEY, RPU(7)));
    setenv("PLEZY_DV_CONVERSION_MODE", "disabled", 1);
    CHECK(!AU(PIC, RPU(7)));
    SAMPLE_IS("1:20 62:c1");
    CHECK(opens == 1);

    static const char *const off[] = { "disabled", "hevc_strip" };
    for (int i = 0; i < 2; i++) {
        setenv("PLEZY_DV_CONVERSION_MODE", off[i], 1);
        stream(7, 6);
        CHECK(!AU(KEY, RPU(7)));
        CHECK(!IS_DOVI() && opens == 1);
        SAMPLE_IS("19:10");
    }
    // The mode is about profile 7 alone.
    stream(8, 1);
    CHECK(!AU(KEY, RPU(7)));
    CHECK(IS_DOVI());
    unsetenv("PLEZY_DV_CONVERSION_MODE");
}

int main(void)
{
    test_prefix_seis_reach_vt_once();
    test_missing_rpu_repeats_the_last_one();
    test_rpu_that_does_not_convert();
    test_session_that_decodes_nothing();
    test_profile_8_compatibility();
    test_conversion_mode_is_the_sessions();
    hwaccel_close();
    puts("videotoolbox dovi: ok");
    return 0;
}
