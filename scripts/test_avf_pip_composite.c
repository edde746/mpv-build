// Draws a subtitle canvas into CoreVideo buffers with vo_avfoundation's own
// composite_frame() (see test_avf_pip_composite.sh): in every biplanar format
// VideoToolbox decodes to, the subtitle covers the luma and all of its chroma,
// the picture around it stays, and the decoder's own buffer is not written.

#include <assert.h>
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <CoreFoundation/CoreFoundation.h>
#include <CoreGraphics/CoreGraphics.h>
#include <CoreVideo/CoreVideo.h>

#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define MPMIN(a, b) ((a) > (b) ? (b) : (a))
#define MPCLAMP(a, min, max) (((a) > (max)) ? (max) : (((a) < (min)) ? (min) : (a)))
#define MP_ARRAY_SIZE(s) ((int)(sizeof(s) / sizeof((s)[0])))
#define MP_ERR(vo, ...) ((void)(vo), printf(__VA_ARGS__))
#define MP_WARN(vo, ...) ((void)(vo), warnings++, printf(__VA_ARGS__))
#define talloc_zero(ctx, type) ((void)(ctx), (type *)calloc(1, sizeof(type)))
#define mp_tag_str(t) tag_str(t)

static int warnings;

static const char *tag_str(uint32_t t)
{
    static char s[5];
    memcpy(s, &t, 4);
    return s;
}

// What the extracted code uses of mpv's types and of the VO's state.
struct mp_rect {
    int x0, y0, x1, y1;
};

struct mp_osd_res {
    int w, h;
    int mt, mb, ml, mr;
    double display_par;
};

struct avf_render_geometry {
    int w, h;
    struct mp_rect src, dst;
    struct mp_osd_res osd_res;
};

struct avf_hdr_osd;

struct priv {
    struct avf_hdr_osd *hdr_osd;
    CVPixelBufferPoolRef outputPool;
    CVPixelBufferRef cachedSubtitleBuffer;
    int subtitle_x0, subtitle_y0, subtitle_x1, subtitle_y1;
    bool has_subtitle;
    bool composite_format_logged;
};

struct vo {
    struct priv *priv;
};

static struct avf_render_geometry get_render_geometry(struct vo *vo, int w, int h);

static bool create_output_pool(struct vo *vo, int w, int h, OSType format)
{
    struct priv *p = vo->priv;
    const void *keys[] = {kCVPixelBufferWidthKey, kCVPixelBufferHeightKey,
                          kCVPixelBufferPixelFormatTypeKey,
                          kCVPixelBufferIOSurfacePropertiesKey};
    CFDictionaryRef none = CFDictionaryCreate(NULL, NULL, NULL, 0,
        &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
    const void *values[] = {CFNumberCreate(NULL, kCFNumberIntType, &w),
                            CFNumberCreate(NULL, kCFNumberIntType, &h),
                            CFNumberCreate(NULL, kCFNumberSInt32Type, &format), none};
    CFDictionaryRef attrs = CFDictionaryCreate(NULL, keys, values, 4,
        &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
    CVPixelBufferPoolRelease(p->outputPool);
    p->outputPool = NULL;
    return CVPixelBufferPoolCreate(NULL, NULL, attrs, &p->outputPool) == kCVReturnSuccess;
}

#include "avf_pip_composite.inc"

static struct avf_render_geometry get_render_geometry(struct vo *vo, int w, int h)
{
    (void)vo;
    return avf_frame_space_geometry((struct mp_rect){0, 0, w, h}, 1, 1);
}

#define W 64
#define H 32
// The subtitle: opaque red.
#define X0 16
#define Y0 8
#define X1 48
#define Y1 24

static CVPixelBufferRef new_buffer(OSType format)
{
    struct priv p = {0};
    struct vo vo = {&p};
    CVPixelBufferRef buf = NULL;
    assert(create_output_pool(&vo, W, H, format));
    assert(CVPixelBufferPoolCreatePixelBuffer(NULL, p.outputPool, &buf) == kCVReturnSuccess);
    CVPixelBufferPoolRelease(p.outputPool);
    return buf;
}

// Sample c (0: luma, 1: Cb, 2: Cr) at luma position x, y, as 8 bits.
static int *sample(CVPixelBufferRef buf, int bits, int c, int x, int y, int set)
{
    static int value;
    int plane = c > 0;
    int sx = CVPixelBufferGetWidthOfPlane(buf, plane) < W;
    int sy = CVPixelBufferGetHeightOfPlane(buf, plane) < H;
    uint8_t *row = (uint8_t *)CVPixelBufferGetBaseAddressOfPlane(buf, plane) +
                   (size_t)(y >> sy) * CVPixelBufferGetBytesPerRowOfPlane(buf, plane);
    int i = plane ? (x >> sx) * 2 + (c - 1) : x;
    if (set >= 0) {
        if (bits == 8)
            row[i] = set;
        else
            ((uint16_t *)row)[i] = set << 8;
    }
    value = bits == 8 ? row[i] : (((uint16_t *)row)[i] + 0x80) >> 8;
    return &value;
}

static void check(CVPixelBufferRef buf, int bits, const int red[3], const int bg[3],
                  bool drawn, const char *name)
{
    CVPixelBufferLockBaseAddress(buf, kCVPixelBufferLock_ReadOnly);
    for (int y = 0; y < H; y++) {
        for (int x = 0; x < W; x++) {
            bool in = drawn && x >= X0 && x < X1 && y >= Y0 && y < Y1;
            for (int c = 0; c < 3; c++) {
                int want = in ? red[c] : bg[c], have = *sample(buf, bits, c, x, y, -1);
                if (abs(have - want) > 1) {
                    printf("%s: sample %d at %d,%d is %d, not %d\n", name, c, x, y, have, want);
                    exit(1);
                }
            }
        }
    }
    CVPixelBufferUnlockBaseAddress(buf, kCVPixelBufferLock_ReadOnly);
}

int main(void)
{
    struct priv p = {.has_subtitle = true, .subtitle_x0 = X0, .subtitle_y0 = Y0,
                     .subtitle_x1 = X1, .subtitle_y1 = Y1};
    struct vo vo = {&p};

    p.cachedSubtitleBuffer = new_buffer(kCVPixelFormatType_32BGRA);
    CVPixelBufferLockBaseAddress(p.cachedSubtitleBuffer, 0);
    uint8_t *base = CVPixelBufferGetBaseAddress(p.cachedSubtitleBuffer);
    size_t stride = CVPixelBufferGetBytesPerRow(p.cachedSubtitleBuffer);
    memset(base, 0, stride * H);
    for (int y = Y0; y < Y1; y++) {
        for (int x = X0; x < X1; x++) {
            base[y * stride + x * 4 + 2] = 255;
            base[y * stride + x * 4 + 3] = 255;
        }
    }
    CVPixelBufferUnlockBaseAddress(p.cachedSubtitleBuffer, 0);

    const struct {
        OSType format;
        int bits;
        bool full;
        const char *name;
    } formats[] = {
        {kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, 8, false, "4:2:0 8 bit"},
        {kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, 8, true, "4:2:0 8 bit full"},
        {kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange, 10, false, "4:2:0 10 bit"},
        {kCVPixelFormatType_422YpCbCr8BiPlanarVideoRange, 8, false, "4:2:2 8 bit"},
        {kCVPixelFormatType_422YpCbCr10BiPlanarVideoRange, 10, false, "4:2:2 10 bit"},
        {kCVPixelFormatType_422YpCbCr10BiPlanarFullRange, 10, true, "4:2:2 10 bit full"},
        {kCVPixelFormatType_444YpCbCr8BiPlanarVideoRange, 8, false, "4:4:4 8 bit"},
        {kCVPixelFormatType_444YpCbCr10BiPlanarVideoRange, 10, false, "4:4:4 10 bit"},
    };
    // BT.709 red; the background is a colour of its own in every plane.
    const int red_limited[3] = {63, 102, 240}, red_full[3] = {54, 99, 255};
    const int bg[3] = {180, 90, 160};

    for (int i = 0; i < MP_ARRAY_SIZE(formats); i++) {
        for (int in_place = 0; in_place < 2; in_place++) {
            CVPixelBufferRef frame = new_buffer(formats[i].format);
            CVBufferSetAttachment(frame, kCVImageBufferYCbCrMatrixKey,
                                  kCVImageBufferYCbCrMatrix_ITU_R_709_2,
                                  kCVAttachmentMode_ShouldPropagate);
            CVPixelBufferLockBaseAddress(frame, 0);
            for (int y = 0; y < H; y++)
                for (int x = 0; x < W; x++)
                    for (int c = 0; c < 3; c++)
                        sample(frame, formats[i].bits, c, x, y, bg[c]);
            CVPixelBufferUnlockBaseAddress(frame, 0);

            CVPixelBufferRef out = composite_frame(&vo, frame, in_place);
            if (!out) {
                printf("%s: nothing drawn\n", formats[i].name);
                return 1;
            }
            assert(CVPixelBufferGetPixelFormatType(out) == formats[i].format);
            assert((out == frame) == in_place);
            const int *red = formats[i].full ? red_full : red_limited;
            check(out, formats[i].bits, red, bg, true, formats[i].name);
            check(frame, formats[i].bits, red, bg, in_place, formats[i].name);
            CFTypeRef matrix = CVBufferGetAttachment(out, kCVImageBufferYCbCrMatrixKey, NULL);
            assert(matrix && CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_709_2));
            CVPixelBufferRelease(out);
            CVPixelBufferRelease(frame);
        }
    }

    // A format it cannot draw into keeps its frames, and says so once.
    CVPixelBufferRef frame = new_buffer(kCVPixelFormatType_422YpCbCr16BiPlanarVideoRange);
    assert(!warnings);
    assert(!composite_frame(&vo, frame, false) && !composite_frame(&vo, frame, false));
    assert(warnings == 1);

    puts("avf pip composite: OK");
    return 0;
}
