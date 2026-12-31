// Cuts crops out of CoreVideo buffers with vo_avfoundation's own
// copy_cropped_buffer() (see test_avf_crop.sh): in every biplanar format
// VideoToolbox decodes to, the copy has the crop's size and exactly its code
// values, evenly cropped or not, and the frame's metadata but no clean aperture.
// A crop with odd edges, which halved chroma falls between, keeps its luma's
// place. A virtual Mac has no scaler, and VideoToolbox's software resamples all
// but the luma of 8-bit 4:2:0 and 4:2:2: there only that luma is compared.

#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#import <Foundation/Foundation.h>
#include <CoreGraphics/CoreGraphics.h>
#include <CoreVideo/CoreVideo.h>
#include <VideoToolbox/VideoToolbox.h>
#include <sys/sysctl.h>

#define MP_ARRAY_SIZE(s) ((int)(sizeof(s) / sizeof((s)[0])))
#define MP_ERR(vo, ...) ((void)(vo), printf(__VA_ARGS__))
#define MP_VERBOSE(vo, ...) ((void)(vo))

// What the extracted code uses of mpv's types and of the VO's state.
struct mp_rect {
    int x0, y0, x1, y1;
};
#define mp_rect_w(r) ((r).x1 - (r).x0)
#define mp_rect_h(r) ((r).y1 - (r).y0)

struct priv {
    CFTypeRef cropSession;
    CVPixelBufferPoolRef cropPool;
    int crop_pool_w, crop_pool_h;
    OSType crop_pool_format;
    bool crop_failed_logged;
};

struct vo {
    struct priv *priv;
};

#include "avf_crop.inc"

#define W 1920
#define H 1080

// A code value of the format's range that differs between neighbouring samples,
// rows and planes.
static int sample(int x, int y, int plane, int bits)
{
    int v = 16 + (x * 7 + y * 13 + plane * 50) % 200;
    return bits == 10 ? (v * 4 + x % 4) << 6 : v;
}

static int read_sample(CVPixelBufferRef buf, int x, int y, int plane, int bits)
{
    uint8_t *row = (uint8_t *)CVPixelBufferGetBaseAddressOfPlane(buf, plane) +
                   y * CVPixelBufferGetBytesPerRowOfPlane(buf, plane);
    return bits == 10 ? ((uint16_t *)row)[x] : row[x];
}

static CVPixelBufferRef new_frame(OSType format, int bits)
{
    NSDictionary *attrs = @{(id)kCVPixelBufferIOSurfacePropertiesKey: @{}};
    CVPixelBufferRef buf = NULL;
    assert(!CVPixelBufferCreate(NULL, W, H, format, (__bridge CFDictionaryRef)attrs, &buf));
    CVPixelBufferLockBaseAddress(buf, 0);
    for (int plane = 0; plane < 2; plane++) {
        int w = (int)CVPixelBufferGetWidthOfPlane(buf, plane) * (plane + 1);
        int h = (int)CVPixelBufferGetHeightOfPlane(buf, plane);
        for (int y = 0; y < h; y++) {
            uint8_t *row = (uint8_t *)CVPixelBufferGetBaseAddressOfPlane(buf, plane) +
                           y * CVPixelBufferGetBytesPerRowOfPlane(buf, plane);
            for (int x = 0; x < w; x++) {
                if (bits == 10) {
                    ((uint16_t *)row)[x] = (uint16_t)sample(x, y, plane, bits);
                } else {
                    row[x] = (uint8_t)sample(x, y, plane, bits);
                }
            }
        }
    }
    CVPixelBufferUnlockBaseAddress(buf, 0);
    return buf;
}

static bool has(CVPixelBufferRef buf, CFStringRef key, CFTypeRef value)
{
    CFTypeRef have = CVBufferGetAttachment(buf, key, NULL);
    return have && CFEqual(have, value);
}

// out has crop's size and, in its first planes, crop's samples: of an odd crop
// without the last column and row, which may repeat the ones before them.
static void check_pixels(CVPixelBufferRef out, struct mp_rect crop, int bits, bool odd, int planes)
{
    assert(CVPixelBufferGetWidth(out) == (size_t)mp_rect_w(crop));
    assert(CVPixelBufferGetHeight(out) == (size_t)mp_rect_h(crop));
    CVPixelBufferLockBaseAddress(out, kCVPixelBufferLock_ReadOnly);
    for (int plane = 0; plane < planes; plane++) {
        int w = (int)CVPixelBufferGetWidthOfPlane(out, plane);
        int h = (int)CVPixelBufferGetHeightOfPlane(out, plane);
        // Where the crop starts in this plane, which may have half the samples.
        int x0 = crop.x0 * w / mp_rect_w(crop) * (plane + 1);
        int y0 = crop.y0 * h / mp_rect_h(crop);
        w -= odd;
        h -= odd;
        int wrong = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w * (plane + 1); x++)
                wrong += read_sample(out, x, y, plane, bits) != sample(x0 + x, y0 + y, plane, bits);
        }
        if (wrong)
            printf("plane %d: %d of %d samples differ\n", plane, wrong, w * h * (plane + 1));
        assert(!wrong);
    }
    CVPixelBufferUnlockBaseAddress(out, kCVPixelBufferLock_ReadOnly);
}

int main(void)
{
    const struct { OSType format; int bits; } formats[] = {
        {kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, 8},
        {kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, 8},
        {kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange, 10},
        {kCVPixelFormatType_420YpCbCr10BiPlanarFullRange, 10},
        {kCVPixelFormatType_422YpCbCr8BiPlanarVideoRange, 8},
        {kCVPixelFormatType_422YpCbCr8BiPlanarFullRange, 8},
        {kCVPixelFormatType_422YpCbCr10BiPlanarVideoRange, 10},
        {kCVPixelFormatType_422YpCbCr10BiPlanarFullRange, 10},
        {kCVPixelFormatType_444YpCbCr8BiPlanarVideoRange, 8},
        {kCVPixelFormatType_444YpCbCr8BiPlanarFullRange, 8},
        {kCVPixelFormatType_444YpCbCr10BiPlanarVideoRange, 10},
        {kCVPixelFormatType_444YpCbCr10BiPlanarFullRange, 10},
    };
    const struct mp_rect crops[] = {
        {0, 138, W, H - 138},           // letterbox
        {240, 0, W - 240, H},           // pillarbox
        {100, 60, W - 80, H - 120},     // all sides, unevenly
        {0, 0, W, H - 140},             // one side
    };
    int virtual = 0;
    size_t size = sizeof(virtual);
    sysctlbyname("kern.hv_vmm_present", &virtual, &size, NULL, 0);
    struct priv p = {0};
    struct vo vo = {&p};
    NSDictionary *par = @{(id)kCVImageBufferPixelAspectRatioHorizontalSpacingKey: @4,
                          (id)kCVImageBufferPixelAspectRatioVerticalSpacingKey: @3};
    NSData *rpu = [@"rpu" dataUsingEncoding:NSUTF8StringEncoding];

    for (int f = 0; f < MP_ARRAY_SIZE(formats); f++) {
        CVPixelBufferRef frame = new_frame(formats[f].format, formats[f].bits);
        bool full = CVPixelBufferGetWidthOfPlane(frame, 1) == W;
        int planes = !virtual ? 2 : formats[f].bits == 8 && !full ? 1 : 0;
        for (int c = 0; c < MP_ARRAY_SIZE(crops); c++) {
            CVBufferSetAttachment(frame, kCVImageBufferColorPrimariesKey,
                                  kCVImageBufferColorPrimaries_ITU_R_2020, kCVAttachmentMode_ShouldPropagate);
            CVBufferSetAttachment(frame, kCVImageBufferTransferFunctionKey,
                                  kCVImageBufferTransferFunction_SMPTE_ST_2084_PQ, kCVAttachmentMode_ShouldPropagate);
            CVBufferSetAttachment(frame, kCVImageBufferPixelAspectRatioKey,
                                  (__bridge CFTypeRef)par, kCVAttachmentMode_ShouldPropagate);
            // As VideoToolbox tags the frames it decodes.
            CVBufferSetAttachment(frame, kCVImageBufferChromaLocationTopFieldKey,
                                  kCVImageBufferChromaLocation_Left, kCVAttachmentMode_ShouldPropagate);
            CVBufferSetAttachment(frame, kCVImageBufferChromaLocationBottomFieldKey,
                                  kCVImageBufferChromaLocation_Left, kCVAttachmentMode_ShouldPropagate);
            CVBufferSetAttachment(frame, CFSTR("DolbyVisionRPUData"),
                                  (__bridge CFTypeRef)rpu, kCVAttachmentMode_ShouldNotPropagate);
            CVPixelBufferRef out = copy_cropped_buffer(&vo, frame, crops[c]);
            assert(out);
            assert(CVPixelBufferGetPixelFormatType(out) == formats[f].format);
            check_pixels(out, crops[c], formats[f].bits, false, planes);
            assert(has(out, kCVImageBufferColorPrimariesKey, kCVImageBufferColorPrimaries_ITU_R_2020));
            assert(has(out, kCVImageBufferTransferFunctionKey, kCVImageBufferTransferFunction_SMPTE_ST_2084_PQ));
            assert(has(out, kCVImageBufferPixelAspectRatioKey, (__bridge CFTypeRef)par));
            assert(has(out, kCVImageBufferChromaLocationTopFieldKey, kCVImageBufferChromaLocation_Left));
            assert(has(frame, kCVImageBufferChromaLocationTopFieldKey, kCVImageBufferChromaLocation_Left));
            assert(has(frame, kCVImageBufferChromaLocationBottomFieldKey, kCVImageBufferChromaLocation_Left));
            assert(has(out, CFSTR("DolbyVisionRPUData"), (__bridge CFTypeRef)rpu));
            assert(!CVBufferGetAttachment(out, kCVImageBufferCleanApertureKey, NULL));
            CVPixelBufferRelease(out);

            // The pool's recycled buffer keeps nothing of the frame before.
            CVBufferRemoveAttachment(frame, CFSTR("DolbyVisionRPUData"));
            out = copy_cropped_buffer(&vo, frame, crops[c]);
            assert(out && !CVBufferGetAttachment(out, CFSTR("DolbyVisionRPUData"), NULL));
            check_pixels(out, crops[c], formats[f].bits, false, planes);
            CVPixelBufferRelease(out);
        }
        struct mp_rect odd = {1, 3, W, H - 4};
        CVPixelBufferRef out = copy_cropped_buffer(&vo, frame, odd);
        assert(out);
        check_pixels(out, odd, formats[f].bits, true, MIN(planes, 1));
        CVPixelBufferRelease(out);
        CVPixelBufferRelease(frame);
    }
    printf("container crop: ok\n");
    return 0;
}
