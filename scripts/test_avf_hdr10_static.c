// Behavioral regression for vo_avfoundation's static HDR10 metadata, compiled
// verbatim from the final Apple series by test_avf_hdr10_static.sh. The
// attachments must be the bytes the system reads from a file with the same
// metadata, a stream without metadata must not get the values mpv guesses for
// its own tone mapping, a pool buffer must lose the metadata of the frame
// before, and a sample buffer must refuse a format description made for other
// metadata, which is what makes the VO rebuild it.
#include <CoreFoundation/CoreFoundation.h>
#include <CoreMedia/CoreMedia.h>
#include <CoreVideo/CoreVideo.h>
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

// The parts of libplacebo/colorspace.h the region uses.
#define PL_COLOR_HDR_BLACK 1e-6f
struct pl_cie_xy { float x, y; };
struct pl_raw_primaries { struct pl_cie_xy red, green, blue, white; };
struct pl_hdr_metadata {
    struct pl_raw_primaries prim;
    float min_luma, max_luma, max_cll, max_fall;
};
static bool pl_raw_primaries_equal(const struct pl_raw_primaries *a,
                                   const struct pl_raw_primaries *b)
{
    return memcmp(a, b, sizeof(*a)) == 0;
}

#include "avf_hdr10_static.inc"

static const struct pl_raw_primaries bt2020 = {
    {0.708, 0.292}, {0.170, 0.797}, {0.131, 0.046}, {0.31270, 0.32900},
};
static const struct pl_raw_primaries p3 = {
    {0.680, 0.320}, {0.265, 0.690}, {0.150, 0.060}, {0.31270, 0.32900},
};

static int failures;

static void check(bool ok, const char *what)
{
    if (!ok) {
        fprintf(stderr, "FAIL: %s\n", what);
        failures++;
    }
}

static CVPixelBufferRef buffer(void)
{
    CVPixelBufferRef pb = NULL;
    CVPixelBufferCreate(NULL, 64, 36, kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange, NULL, &pb);
    return pb;
}

static bool holds(CVPixelBufferRef pb, CFStringRef key, const void *bytes, CFIndex size)
{
    CFTypeRef value = CVBufferGetAttachment(pb, key, NULL);
    if (!value || !bytes)
        return !value && !bytes;
    return CFGetTypeID(value) == CFDataGetTypeID() && CFDataGetLength(value) == size &&
           memcmp(CFDataGetBytePtr(value), bytes, size) == 0;
}

static bool has(CVPixelBufferRef pb, const uint8_t *display, const uint8_t *light)
{
    return holds(pb, kCVImageBufferMasteringDisplayColorVolumeKey, display, 24) &&
           holds(pb, kCVImageBufferContentLightLevelInfoKey, light, 4);
}

static void show(CVPixelBufferRef pb, struct pl_hdr_metadata hdr, bool decoded)
{
    struct avf_hdr10_static md = avf_hdr10_static_pack(&hdr, &bt2020);
    avf_hdr10_static_apply(pb, &md, decoded);
}

static OSStatus sample(CVPixelBufferRef pb, CMVideoFormatDescriptionRef format)
{
    CMSampleTimingInfo timing = {kCMTimeInvalid, kCMTimeZero, kCMTimeInvalid};
    CMSampleBufferRef buf = NULL;
    OSStatus err = CMSampleBufferCreateReadyWithImageBuffer(NULL, pb, format, &timing, &buf);
    if (buf)
        CFRelease(buf);
    return err;
}

int main(void)
{
    // P3 mastering at 0.0001 to 1000 nits, MaxCLL 1000, MaxFALL 41: the bytes
    // AVFoundation reads from an MP4 of the clip (its mdcv and clli boxes).
    const struct pl_hdr_metadata graded = {p3, 0.0001, 1000, 1000, 41};
    const uint8_t display[24] = {
        0x33, 0xc2, 0x86, 0xc4, 0x1d, 0x4c, 0x0b, 0xb8, 0x84, 0xd0, 0x3e, 0x80,
        0x3d, 0x13, 0x40, 0x42, 0x00, 0x98, 0x96, 0x80, 0x00, 0x00, 0x00, 0x01,
    };
    const uint8_t light[4] = {0x03, 0xe8, 0x00, 0x29};
    CVPixelBufferRef pb = buffer();
    show(pb, graded, false);
    check(has(pb, display, light), "the attachments are the payloads of the SEI messages");

    // A format description made for this metadata fits only such a buffer.
    CMVideoFormatDescriptionRef format = NULL;
    CMVideoFormatDescriptionCreateForImageBuffer(NULL, pb, &format);
    check(sample(pb, format) == noErr, "a buffer with the same metadata fits its description");
    struct pl_hdr_metadata brighter = graded;
    brighter.max_luma = 4000;
    show(pb, brighter, false);
    check(sample(pb, format) == kCMSampleBufferError_InvalidMediaFormat,
          "another mastering display asks for a new description");
    show(pb, graded, false);
    check(sample(pb, format) == noErr, "and the first one fits its description again");

    // What pl_color_space_infer() leaves in a stream without metadata.
    const struct pl_hdr_metadata none = {bt2020, PL_COLOR_HDR_BLACK, 10000, 0, 0};
    show(pb, none, false);
    check(has(pb, NULL, NULL), "a pool buffer loses the metadata of the frame before");
    check(sample(pb, format) == kCMSampleBufferError_InvalidMediaFormat,
          "and asks for a description without it");

    // Light level alone: mpv takes MaxCLL for the peak it does not know.
    struct pl_hdr_metadata light_only = {bt2020, PL_COLOR_HDR_BLACK, 1000, 1000, 41};
    show(pb, light_only, false);
    check(has(pb, NULL, light), "a light level alone gives no mastering display");

    // A mastering display alone, one whose peak equals MaxCLL, and one that
    // goes to 10000 nits, are real.
    struct pl_hdr_metadata real = graded;
    real.max_cll = real.max_fall = 0;
    show(pb, real, false);
    check(has(pb, display, NULL), "a mastering display alone gives no light level");
    real = graded;
    real.min_luma = PL_COLOR_HDR_BLACK;
    uint8_t black[24];
    memcpy(black, display, sizeof(black));
    black[23] = 0;
    show(pb, real, false);
    check(has(pb, black, light), "a display with a black of 0 and MaxCLL for its peak is kept");
    real = (struct pl_hdr_metadata){bt2020, 0.005, 10000, 0, 0};
    const uint8_t widest[24] = {
        0x21, 0x34, 0x9b, 0xaa, 0x19, 0x96, 0x08, 0xfc, 0x8a, 0x48, 0x39, 0x08,
        0x3d, 0x13, 0x40, 0x42, 0x05, 0xf5, 0xe1, 0x00, 0x00, 0x00, 0x00, 0x32,
    };
    show(pb, real, false);
    check(has(pb, widest, NULL), "a BT.2020 display of 0.005 to 10000 nits is kept");

    // Values past their field stay at its end instead of wrapping.
    struct pl_hdr_metadata over = graded;
    over.max_cll = 70000;
    over.max_fall = 65535;
    const uint8_t full[4] = {0xff, 0xff, 0xff, 0xff};
    show(pb, over, false);
    check(has(pb, display, full), "a light level past 65535 nits stays there");

    // A decoder's buffer: VideoToolbox's metadata stays when mpv knows none,
    // and a buffer it left without gets the stream's.
    CVPixelBufferRef vt = buffer();
    show(vt, graded, true);
    check(has(vt, display, light), "a decoded frame without metadata gets the stream's");
    show(vt, none, true);
    check(has(vt, display, light), "a decoded frame keeps what the decoder gave it");

    if (failures) {
        fprintf(stderr, "%d failure(s)\n", failures);
        return 1;
    }
    printf("avf hdr10 static metadata: all checks passed\n");
    return 0;
}
