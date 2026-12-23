// What a MediaCodec video decoder is told of the container's colour, built by
// test_mediacodec_configure.sh. A decoder takes it where the bitstream says
// nothing (VP9 has no transfer to say), and Android's own defaults where the
// wrapper says nothing either: an HDR file then comes out tagged SDR.
#include <errno.h>
#include <limits.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "libavutil/common.h"
#include "libavutil/intreadwrite.h"
#include "libavutil/mastering_display_metadata.h"
#include "libavutil/pixfmt.h"

#define FF_COMPLIANCE_STRICT 1

enum AVPacketSideDataType { AV_PKT_DATA_MASTERING_DISPLAY_METADATA = 20, AV_PKT_DATA_CONTENT_LIGHT_LEVEL = 22 };
typedef struct AVPacketSideData {
    uint8_t *data;
    size_t size;
    enum AVPacketSideDataType type;
} AVPacketSideData;

typedef struct AVCodecContext {
    int width, height;
    enum AVColorRange color_range;
    enum AVColorPrimaries color_primaries;
    enum AVColorTransferCharacteristic color_trc;
    enum AVColorSpace colorspace;
    AVPacketSideData coded_side_data[2];
    int nb_coded_side_data;
    int strict_std_compliance;
} AVCodecContext;

static const AVPacketSideData *ff_get_coded_side_data(const AVCodecContext *avctx,
                                                      enum AVPacketSideDataType type)
{
    for (int i = 0; i < avctx->nb_coded_side_data; i++)
        if (avctx->coded_side_data[i].type == type)
            return &avctx->coded_side_data[i];
    return NULL;
}

// MediaFormat, as far as the colour keys go: -1 for a key never set.
typedef struct FFAMediaFormat {
    int range, standard, transfer;
    uint8_t hdr[64];
    size_t hdr_size;
} FFAMediaFormat;

static void ff_AMediaFormat_setInt32(FFAMediaFormat *format, const char *name, int32_t value)
{
    if (!strcmp(name, "color-range"))
        format->range = value;
    else if (!strcmp(name, "color-standard"))
        format->standard = value;
    else if (!strcmp(name, "color-transfer"))
        format->transfer = value;
}

static void ff_AMediaFormat_setBuffer(FFAMediaFormat *format, const char *name, void *data, size_t size)
{
    if (strcmp(name, "hdr-static-info") || size > sizeof(format->hdr))
        exit(1);
    memcpy(format->hdr, data, size);
    format->hdr_size = size;
}

#include "mediacodec_configure.inc"

static FFAMediaFormat configure(AVCodecContext *avctx)
{
    FFAMediaFormat f = { .range = -1, .standard = -1, .transfer = -1 }, *format = &f;
    int ret, max_input_size = 0;
#include "mediacodec_configure_init.inc"
    if (ret) {
        fprintf(stderr, "FAIL: the colour hints leave an error behind: %d\n", ret);
        exit(1);
    }
    return f;
}

static int failures;
#define CHECK(cond, ...) do { \
    if (!(cond)) { \
        fprintf(stderr, "FAIL %s:%d: ", __func__, __LINE__); \
        fprintf(stderr, __VA_ARGS__); \
        fputc('\n', stderr); \
        failures++; \
    } \
} while (0)

static void test_colour(void)
{
    // MediaFormat's COLOR_RANGE_*, COLOR_STANDARD_* and COLOR_TRANSFER_*
    // values; -1 where the decoder is told nothing.
    static const struct {
        const char *what;
        enum AVColorRange range;
        enum AVColorPrimaries primaries;
        enum AVColorSpace space;
        enum AVColorTransferCharacteristic trc;
        int want_range, want_standard, want_transfer;
    } cases[] = {
        { "HDR10", AVCOL_RANGE_MPEG, AVCOL_PRI_BT2020, AVCOL_SPC_BT2020_NCL, AVCOL_TRC_SMPTE2084, 2, 6, 6 },
        { "HLG", AVCOL_RANGE_MPEG, AVCOL_PRI_BT2020, AVCOL_SPC_BT2020_NCL, AVCOL_TRC_ARIB_STD_B67, 2, 6, 7 },
        { "full range BT.709", AVCOL_RANGE_JPEG, AVCOL_PRI_BT709, AVCOL_SPC_BT709, AVCOL_TRC_SMPTE170M, 1, 1, 3 },
        { "PAL", AVCOL_RANGE_MPEG, AVCOL_PRI_BT470BG, AVCOL_SPC_SMPTE170M, AVCOL_TRC_SMPTE170M, 2, 2, 3 },
        { "NTSC", AVCOL_RANGE_MPEG, AVCOL_PRI_SMPTE170M, AVCOL_SPC_BT470BG, AVCOL_TRC_SMPTE170M, 2, 4, 3 },
        { "untagged", AVCOL_RANGE_UNSPECIFIED, AVCOL_PRI_UNSPECIFIED, AVCOL_SPC_UNSPECIFIED,
          AVCOL_TRC_UNSPECIFIED, -1, -1, -1 },
        { "primaries and matrix that disagree", AVCOL_RANGE_MPEG, AVCOL_PRI_BT2020, AVCOL_SPC_BT709,
          AVCOL_TRC_SMPTE2084, 2, -1, 6 },
        { "primaries alone", AVCOL_RANGE_UNSPECIFIED, AVCOL_PRI_BT470BG, AVCOL_SPC_UNSPECIFIED,
          AVCOL_TRC_UNSPECIFIED, -1, -1, -1 },
    };
    for (int i = 0; i < FF_ARRAY_ELEMS(cases); i++) {
        AVCodecContext avctx = { .color_range = cases[i].range, .color_primaries = cases[i].primaries,
                                 .colorspace = cases[i].space, .color_trc = cases[i].trc };
        FFAMediaFormat f = configure(&avctx);
        CHECK(f.range == cases[i].want_range && f.standard == cases[i].want_standard &&
              f.transfer == cases[i].want_transfer, "%s: range %d standard %d transfer %d",
              cases[i].what, f.range, f.standard, f.transfer);
        CHECK(!f.hdr_size, "%s: no HDR metadata in the container, none for the decoder", cases[i].what);
    }
}

// A P3-D65 display at 1000/0.0001 cd/m2, MaxCLL 1000, MaxFALL 41: what a
// Matroska file states in decimals and a decoder's own report spells in these
// 25 bytes (the descriptor test_mediacodec_hdr.c has from a SHIELD).
static const uint8_t descriptor[25] = {
    0, 0xd0, 0x84, 0x80, 0x3e, 0xc2, 0x33, 0xc4, 0x86, 0x4c, 0x1d, 0xb8, 0x0b,
    0x13, 0x3d, 0x42, 0x40, 0xe8, 0x03, 0x01, 0x00, 0xe8, 0x03, 0x29, 0x00,
};

static void test_hdr_static_info(void)
{
    AVMasteringDisplayMetadata mastering = {
        .display_primaries = { { { 680, 1000 }, { 320, 1000 } }, { { 265, 1000 }, { 690, 1000 } },
                               { { 150, 1000 }, { 60, 1000 } } },
        .white_point = { { 3127, 10000 }, { 3290, 10000 } },
        .max_luminance = { 1000, 1 }, .min_luminance = { 1, 10000 },
        .has_primaries = 1, .has_luminance = 1,
    };
    AVContentLightMetadata light = { .MaxCLL = 1000, .MaxFALL = 41 };
    AVCodecContext avctx = {
        .coded_side_data = {
            { (uint8_t *)&mastering, sizeof(mastering), AV_PKT_DATA_MASTERING_DISPLAY_METADATA },
            { (uint8_t *)&light, sizeof(light), AV_PKT_DATA_CONTENT_LIGHT_LEVEL },
        },
        .nb_coded_side_data = 2,
    };
    AVMasteringDisplayMetadata read;
    AVContentLightMetadata read_light;

    FFAMediaFormat f = configure(&avctx);
    CHECK(f.hdr_size == sizeof(descriptor) && !memcmp(f.hdr, descriptor, sizeof(descriptor)),
          "the container's metadata is the descriptor Android defines");
    CHECK(mediacodec_dec_hdr_static_info(&avctx, f.hdr, f.hdr_size, &read, &read_light) &&
          read.has_primaries && read.has_luminance && read_light.MaxCLL == 1000 && read_light.MaxFALL == 41,
          "and the output format's parser reads it back whole");

    // Only a part is known: the rest reads back as unknown.
    avctx.nb_coded_side_data = 1;
    mastering.has_primaries = 0;
    f = configure(&avctx);
    CHECK(mediacodec_dec_hdr_static_info(&avctx, f.hdr, f.hdr_size, &read, &read_light) &&
          !read.has_primaries && read.has_luminance && !read_light.MaxCLL,
          "a container without primaries or light levels leaves them unknown");

    // Beyond what the descriptor holds: the most it can say, not a small
    // number left of the overflow.
    mastering.max_luminance = av_make_q(100000, 1);
    light.MaxCLL = 70000;
    avctx.nb_coded_side_data = 2;
    f = configure(&avctx);
    CHECK(AV_RL16(f.hdr + 17) == 65535 && AV_RL16(f.hdr + 21) == 65535, "values are clipped");

    // Metadata that says nothing is not passed on.
    mastering = (AVMasteringDisplayMetadata){ 0 };
    light = (AVContentLightMetadata){ 0 };
    f = configure(&avctx);
    CHECK(!f.hdr_size, "all-unknown metadata is left out");
}

int main(void)
{
    test_colour();
    test_hdr_static_info();
    if (failures)
        return 1;
    puts("PASS: a MediaCodec decoder is configured with the container's range, standard, "
         "transfer and static HDR metadata, and with nothing the container does not say");
    return 0;
}
