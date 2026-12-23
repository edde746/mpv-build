// Behavioral regression for the colour of PGS subtitles over HDR video (mpv
// patch 0258), extracted from sub/sd_lavc.c by test_pgs_palette.sh.
//
// The graphics of a UHD Blu-ray are in the colour of its video, BT.2020 PQ. A
// VO whose subtitle plane is shown as sRGB (vo_mediacodec, vo_avfoundation) got
// those code values as they are: white came out grey, colours pale.
//
// What must hold: a colour mastered at SDR white (203 nits) reaches such a plane
// as the same sRGB colour, a brighter one with its hue, black and alpha as they
// are; and only PGS over HDR video on such a plane is converted, the rest left
// to the VO or alone.
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

#define MPMAX(a, b) ((a) > (b) ? (a) : (b))

// --- libplacebo, as far as it is used

enum pl_color_primaries { PL_COLOR_PRIM_BT_709 = 3, PL_COLOR_PRIM_BT_2020 = 6 };
enum pl_color_transfer {
    PL_COLOR_TRC_UNKNOWN, PL_COLOR_TRC_BT_1886, PL_COLOR_TRC_PQ, PL_COLOR_TRC_HLG,
};
enum pl_color_system { PL_COLOR_SYSTEM_BT_709 = 2, PL_COLOR_SYSTEM_BT_2020_NC = 4 };
enum { PL_INTENT_RELATIVE_COLORIMETRIC };
struct pl_color_space { enum pl_color_primaries primaries; enum pl_color_transfer transfer; };
struct pl_color_repr { enum pl_color_system sys; };
struct pl_raw_primaries { enum pl_color_primaries prim; };
typedef struct { float m[3][3]; } pl_matrix3x3;

static bool pl_color_transfer_is_hdr(enum pl_color_transfer t)
{
    return t == PL_COLOR_TRC_PQ || t == PL_COLOR_TRC_HLG;
}

static const struct pl_raw_primaries *pl_raw_primaries_get(enum pl_color_primaries prim)
{
    static struct pl_raw_primaries p[8];
    p[prim].prim = prim;
    return &p[prim];
}

static pl_matrix3x3 pl_get_color_mapping_matrix(const struct pl_raw_primaries *src,
                                                const struct pl_raw_primaries *dst, int intent)
{
    if (src->prim != PL_COLOR_PRIM_BT_2020 || dst->prim != PL_COLOR_PRIM_BT_709)
        abort();
    return (pl_matrix3x3){{{1.660491, -0.587641, -0.072850},
                           {-0.124550, 1.132900, -0.008349},
                           {-0.018151, -0.100579, 1.118730}}};
}

static void pl_matrix3x3_apply(const pl_matrix3x3 *mat, float v[3])
{
    float in[3] = {v[0], v[1], v[2]};
    for (int i = 0; i < 3; i++)
        v[i] = mat->m[i][0] * in[0] + mat->m[i][1] * in[1] + mat->m[i][2] * in[2];
}

#define PL_COLOR_SDR_WHITE 203.0f
#define PL_COLOR_HLG_PEAK 1000.0f

// 1.0 is SDR white, but for HLG its peak (libplacebo 7.387).
static void pl_color_linearize(const struct pl_color_space *csp, float v[3])
{
    if (csp->primaries != PL_COLOR_PRIM_BT_2020)
        abort();
    if (csp->transfer == PL_COLOR_TRC_HLG) {
        for (int i = 0; i < 3; i++)
            v[i] = v[i] <= 0.5 ? v[i] * v[i] / 3 : (exp((v[i] - 0.55991073) / 0.17883277) + 0.28466892) / 12;
        double y = 0.2627 * v[0] + 0.6780 * v[1] + 0.0593 * v[2];
        for (int i = 0; i < 3; i++)
            v[i] *= pow(y, 0.2);
        return;
    }
    for (int i = 0; i < 3; i++) {
        double p = pow(v[i], 32 / 2523.0);
        v[i] = pow(fmax(p - 3424 / 4096.0, 0) / (2413 / 128.0 - 2392 / 128.0 * p),
                   16384 / 2610.0) * 10000 / 203;
    }
}

// --- mpv and FFmpeg

enum AVColorSpace { AVCOL_SPC_UNSPECIFIED = 2, AVCOL_SPC_BT2020_NCL = 9 };
enum AVCodecID { AV_CODEC_ID_DVD_SUBTITLE, AV_CODEC_ID_DVB_SUBTITLE, AV_CODEC_ID_HDMV_PGS_SUBTITLE };
typedef struct { enum AVCodecID codec_id; } AVCodecContext;
struct mp_image_params { struct pl_color_space color; struct pl_color_repr repr; bool dovi_hdr; };
struct sd_lavc_priv { AVCodecContext *avctx; struct mp_image_params video_params; };
struct mp_osd_res { bool srgb_plane; };

#include "pgs_srgb.inc"

// --- test driver

static int failures;

// The palette entry of an sRGB colour whose white is that many nits, in BT.2020
// PQ as a UHD Blu-ray has it, or in HLG.
static uint32_t master(const int srgb[3], double nits, enum pl_color_transfer transfer)
{
    static const double mat[3][3] = {{0.627404, 0.329283, 0.043313},
                                     {0.069097, 0.919540, 0.011362},
                                     {0.016391, 0.088013, 0.895595}};
    double lin[3];
    for (int i = 0; i < 3; i++) {
        double c = srgb[i] / 255.0;
        lin[i] = c <= 0.04045 ? c / 12.92 : pow((c + 0.055) / 1.055, 2.4);
    }
    double rgb[3];
    for (int i = 0; i < 3; i++)
        rgb[i] = (mat[i][0] * lin[0] + mat[i][1] * lin[1] + mat[i][2] * lin[2]) * nits;
    double luma = (0.2627 * rgb[0] + 0.6780 * rgb[1] + 0.0593 * rgb[2]) / 1000;
    uint32_t out = 0;
    for (int i = 0; i < 3; i++) {
        double code;
        if (transfer == PL_COLOR_TRC_HLG) {
            double e = luma > 0 ? rgb[i] / 1000 * pow(luma, 1 / 1.2 - 1) : 0;
            code = e <= 1 / 12.0 ? sqrt(3 * e) : 0.17883277 * log(12 * e - 0.28466892) + 0.55991073;
        } else {
            double y = pow(rgb[i] / 10000, 2610 / 16384.0);
            code = pow((3424 / 4096.0 + 2413 / 128.0 * y) / (1 + 2392 / 128.0 * y), 2523 / 32.0);
        }
        out = out << 8 | (uint32_t)(code * 255 + 0.5);
    }
    return out;
}

static void check_transfer(const char *what, int r, int g, int b, double nits,
                           enum pl_color_transfer transfer)
{
    const int want[3] = {r, g, b};
    uint32_t c = 0x80000000 | master(want, nits, transfer), in = c;
    convert_pal_to_srgb(&c, 1, transfer);
    bool ok = c >> 24 == 0x80;
    // 8 bits of PQ are coarse: a step of the largest channel moves a small one far.
    for (int i = 0; i < 3; i++) {
        int got = c >> (16 - 8 * i) & 0xFF;
        ok &= abs(got - want[i]) <= (want[i] ? 5 : 32);
    }
    if (!ok) {
        fprintf(stderr, "FAIL: %s: %08x became %08x, want 80%02x%02x%02x\n", what, in, c, r, g, b);
        failures++;
    }
}

static void check_color(const char *what, int r, int g, int b, double nits)
{
    check_transfer(what, r, g, b, nits, PL_COLOR_TRC_PQ);
}

static void check_video(const char *what, enum AVCodecID codec, struct mp_image_params video,
                        bool plane, enum AVColorSpace matrix, enum pl_color_transfer conversion)
{
    AVCodecContext avctx = {codec};
    struct sd_lavc_priv priv = {&avctx, video};
    if (get_conversion(&priv, (struct mp_osd_res){plane}) != conversion) {
        fprintf(stderr, "FAIL: %s: the wrong conversion\n", what);
        failures++;
    }
    if (get_pgs_matrix(&priv.video_params) != matrix) {
        fprintf(stderr, "FAIL: %s: the wrong matrix\n", what);
        failures++;
    }
}

static void check_case(const char *what, enum AVCodecID codec, enum pl_color_transfer trc,
                       enum pl_color_system sys, bool plane, enum AVColorSpace matrix,
                       enum pl_color_transfer conversion)
{
    check_video(what, codec, (struct mp_image_params){.color.transfer = trc, .repr.sys = sys},
                plane, matrix, conversion);
}

int main(void)
{
    check_color("white", 255, 255, 255, 203);
    check_color("white of 1000 nits", 255, 255, 255, 1000);
    check_color("grey", 128, 128, 128, 203);
    check_color("black", 0, 0, 0, 203);
    check_color("yellow", 255, 255, 0, 203);
    check_color("red", 255, 0, 0, 203);
    check_color("blue", 0, 128, 255, 203);
    check_color("amber of 600 nits", 255, 200, 0, 600);

    check_transfer("HLG white", 255, 255, 255, 203, PL_COLOR_TRC_HLG);
    check_transfer("HLG grey", 128, 128, 128, 203, PL_COLOR_TRC_HLG);
    check_transfer("HLG yellow", 255, 255, 0, 203, PL_COLOR_TRC_HLG);
    check_transfer("HLG amber of 600 nits", 255, 200, 0, 600, PL_COLOR_TRC_HLG);

    uint32_t none = 0x00808080;
    convert_pal_to_srgb(&none, 1, PL_COLOR_TRC_PQ);
    if (none != 0x00808080) {
        fprintf(stderr, "FAIL: a transparent entry changed to %08x\n", none);
        failures++;
    }

    const enum AVCodecID pgs = AV_CODEC_ID_HDMV_PGS_SUBTITLE;
    const enum pl_color_system bt709 = PL_COLOR_SYSTEM_BT_709, bt2020 = PL_COLOR_SYSTEM_BT_2020_NC;
    check_case("PQ video, sRGB plane", pgs, PL_COLOR_TRC_PQ, bt2020, true,
               AVCOL_SPC_BT2020_NCL, PL_COLOR_TRC_PQ);
    check_case("HLG video, sRGB plane", pgs, PL_COLOR_TRC_HLG, bt2020, true,
               AVCOL_SPC_BT2020_NCL, PL_COLOR_TRC_HLG);
    // An Amlogic Dolby Vision decoder calls its output of profile 5 SDR (0160).
    check_video("Dolby Vision called SDR, sRGB plane", pgs,
                (struct mp_image_params){.color.transfer = PL_COLOR_TRC_BT_1886,
                                         .repr.sys = bt2020, .dovi_hdr = true},
                true, AVCOL_SPC_BT2020_NCL, PL_COLOR_TRC_PQ);
    check_case("PQ video, a VO that converts", pgs, PL_COLOR_TRC_PQ, bt2020, false,
               AVCOL_SPC_BT2020_NCL, PL_COLOR_TRC_UNKNOWN);
    check_case("SDR video, sRGB plane", pgs, PL_COLOR_TRC_BT_1886, bt709, true,
               AVCOL_SPC_UNSPECIFIED, PL_COLOR_TRC_UNKNOWN);
    check_case("video not known yet", pgs, PL_COLOR_TRC_UNKNOWN, 0, true,
               AVCOL_SPC_UNSPECIFIED, PL_COLOR_TRC_UNKNOWN);
    check_case("DVB over PQ video", AV_CODEC_ID_DVB_SUBTITLE, PL_COLOR_TRC_PQ, bt2020, true,
               AVCOL_SPC_BT2020_NCL, PL_COLOR_TRC_UNKNOWN);
    check_case("VobSub over PQ video", AV_CODEC_ID_DVD_SUBTITLE, PL_COLOR_TRC_PQ, bt2020, true,
               AVCOL_SPC_BT2020_NCL, PL_COLOR_TRC_UNKNOWN);

    if (failures) {
        fprintf(stderr, "%d check(s) failed\n", failures);
        return 1;
    }
    printf("PASS: pgs colours on an sRGB plane\n");
    return 0;
}
