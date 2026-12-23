// The VideoToolbox rotate filter (patch 0062) on real CoreVideo buffers: a
// hardware-decoded phone video comes out upright, in the same pixel format and
// range, with its colour, HDR and Dolby Vision attachments, its crop and its
// pixel aspect turned with it. See test_vt_rotate.sh.

#include "vt_rotate_stubs.h"

#ifndef HARNESS
// --- stubs
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <CoreVideo/CoreVideo.h>
#include <IOSurface/IOSurface.h>

#define MP_ARRAY_SIZE(s) ((int)(sizeof(s) / sizeof((s)[0])))
#define MPSWAP(type, a, b) do { type t_ = a; a = b; b = t_; } while (0)
#define MP_ERR(obj, ...) printf(__VA_ARGS__)

enum { AV_PIX_FMT_NV12 = 1, AV_PIX_FMT_P010, AV_PIX_FMT_VIDEOTOOLBOX };
typedef struct AVBuffer AVBuffer;
typedef struct AVBufferRef { uint8_t *data; AVBuffer *buffer; } AVBufferRef;
typedef struct AVHWFramesContext {
    AVBufferRef *device_ref;
    int format, sw_format, width, height;
} AVHWFramesContext;
typedef struct AVFrame {
    uint8_t *data[8];
    AVBufferRef *buf[8], *hw_frames_ctx;
    int format, width, height;
} AVFrame;

AVBufferRef *av_hwframe_ctx_alloc(AVBufferRef *device);
int av_hwframe_ctx_init(AVBufferRef *frames);
AVBufferRef *av_buffer_create(uint8_t *data, size_t size,
                              void (*release)(void *opaque, uint8_t *data),
                              void *opaque, int flags);
AVBufferRef *av_buffer_ref(AVBufferRef *ref);
void av_buffer_unref(AVBufferRef **ref);
AVFrame *av_frame_alloc(void);
void av_frame_free(AVFrame **frame);

struct mp_rect { int x0, y0, x1, y1; };
struct mp_image_params { int rotate, p_w, p_h; struct mp_rect crop; };
#define IMGFMT_VIDEOTOOLBOX 100
struct mp_image {
    int imgfmt, w, h;
    void *planes[4];
    AVBufferRef *bufs[4], *hwctx;
    struct mp_image_params params;
};
struct mp_image *mp_image_from_av_frame(AVFrame *frame);
void mp_image_copy_attributes(struct mp_image *dst, struct mp_image *src);
bool mp_image_crop_valid(const struct mp_image_params *p);
void mp_rect_rotate(struct mp_rect *rc, int w, int h, int rotation);
void talloc_free(void *p);

enum { MP_FRAME_NONE, MP_FRAME_VIDEO };
enum { MP_PIN_IN, MP_PIN_OUT };
struct mp_frame { int type; void *data; };
#define MAKE_FRAME(t, d) ((struct mp_frame){(t), (d)})
struct mp_pin { struct mp_frame frame; };
struct mp_filter;
struct mp_filter_info {
    const char *name;
    void (*process)(struct mp_filter *f);
    void (*reset)(struct mp_filter *f);
    void (*destroy)(struct mp_filter *f);
    size_t priv_size;
};
struct mp_filter {
    void *priv;
    const struct mp_filter_info *info;
    struct mp_pin *ppins[2];
    bool failed;
};
struct mp_filter *mp_filter_create(struct mp_filter *parent,
                                   const struct mp_filter_info *info);
void mp_filter_add_pin(struct mp_filter *f, int dir, const char *name);
void mp_filter_internal_mark_failed(struct mp_filter *f);
bool mp_pin_can_transfer_data(struct mp_pin *dst, struct mp_pin *src);
struct mp_frame mp_pin_out_read(struct mp_pin *p);
void mp_pin_in_write(struct mp_pin *p, struct mp_frame frame);
bool mp_frame_is_signaling(struct mp_frame frame);
void mp_frame_unref(struct mp_frame *frame);
// --- end stubs
#endif

#include "vf_vtrotate.c"

// FFmpeg's reference counted buffers; buffers_alive counts them.
struct AVBuffer {
    int refs;
    void (*release)(void *opaque, uint8_t *data);
};
static int buffers_alive;

AVBufferRef *av_buffer_create(uint8_t *data, size_t size,
                              void (*release)(void *opaque, uint8_t *data),
                              void *opaque, int flags)
{
    AVBufferRef *ref = calloc(1, sizeof(*ref));
    ref->data = data;
    ref->buffer = calloc(1, sizeof(*ref->buffer));
    *ref->buffer = (struct AVBuffer){1, release};
    buffers_alive++;
    return ref;
}
AVBufferRef *av_buffer_ref(AVBufferRef *ref)
{
    AVBufferRef *copy = calloc(1, sizeof(*copy));
    *copy = *ref;
    ref->buffer->refs++;
    return copy;
}
void av_buffer_unref(AVBufferRef **ref)
{
    if (!*ref)
        return;
    AVBuffer *buffer = (*ref)->buffer;
    if (!--buffer->refs) {
        buffer->release(NULL, (*ref)->data);
        free(buffer);
        buffers_alive--;
    }
    free(*ref);
    *ref = NULL;
}
static void free_frames_ctx(void *opaque, uint8_t *data) { free(data); }
AVBufferRef *av_hwframe_ctx_alloc(AVBufferRef *device)
{
    AVHWFramesContext *ctx = calloc(1, sizeof(*ctx));
    ctx->device_ref = device;
    return av_buffer_create((uint8_t *)ctx, sizeof(*ctx), free_frames_ctx, NULL, 0);
}
int av_hwframe_ctx_init(AVBufferRef *frames) { return 0; }
static CVPixelBufferRef new_buffer(int w, int h, OSType format)
{
    CFDictionaryRef surface = CFDictionaryCreate(NULL, NULL, NULL, 0,
        &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
    const void *key = kCVPixelBufferIOSurfacePropertiesKey, *value = surface;
    CFDictionaryRef attrs = CFDictionaryCreate(NULL, &key, &value, 1,
        &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
    CVPixelBufferRef buf = NULL;
    CVPixelBufferCreate(NULL, w, h, format, attrs, &buf);
    CFRelease(attrs);
    CFRelease(surface);
    return buf;
}
AVFrame *av_frame_alloc(void) { return calloc(1, sizeof(AVFrame)); }
void av_frame_free(AVFrame **frame)
{
    av_buffer_unref(&(*frame)->buf[0]);
    av_buffer_unref(&(*frame)->hw_frames_ctx);
    free(*frame);
    *frame = NULL;
}
struct mp_image *mp_image_from_av_frame(AVFrame *frame)
{
    struct mp_image *img = calloc(1, sizeof(*img));
    *img = (struct mp_image){
        .imgfmt = frame->format == AV_PIX_FMT_VIDEOTOOLBOX ? IMGFMT_VIDEOTOOLBOX : 0,
        .w = frame->width, .h = frame->height,
        .planes = {[3] = frame->data[3]},
        .bufs = {av_buffer_ref(frame->buf[0])},
        .hwctx = av_buffer_ref(frame->hw_frames_ctx),
    };
    return img;
}
void mp_image_copy_attributes(struct mp_image *dst, struct mp_image *src)
{
    dst->params = src->params;
}
bool mp_image_crop_valid(const struct mp_image_params *p)
{
    return p->crop.x1 > p->crop.x0 && p->crop.y1 > p->crop.y0;
}
// common/common.c's.
void mp_rect_rotate(struct mp_rect *rc, int w, int h, int rotation)
{
    rotation %= 360;
    if (rotation >= 180) {
        rotation -= 180;
        MPSWAP(int, rc->x0, rc->x1);
        MPSWAP(int, rc->y0, rc->y1);
    }
    if (rotation == 90)
        *rc = (struct mp_rect){.x0 = rc->y1, .y0 = rc->x0, .x1 = rc->y0, .y1 = rc->x1};
    if (rc->x1 < rc->x0) {
        rc->x0 = w - rc->x0;
        rc->x1 = w - rc->x1;
    }
    if (rc->y1 < rc->y0) {
        rc->y0 = h - rc->y0;
        rc->y1 = h - rc->y1;
    }
}
// Only images are freed.
void talloc_free(void *p)
{
    struct mp_image *img = p;
    av_buffer_unref(&img->bufs[0]);
    av_buffer_unref(&img->hwctx);
    free(img);
}
struct mp_filter *mp_filter_create(struct mp_filter *parent,
                                   const struct mp_filter_info *info)
{
    struct mp_filter *f = calloc(1, sizeof(*f));
    f->priv = calloc(1, info->priv_size);
    f->info = info;
    f->ppins[0] = calloc(1, sizeof(struct mp_pin));
    f->ppins[1] = calloc(1, sizeof(struct mp_pin));
    return f;
}
void mp_filter_add_pin(struct mp_filter *f, int dir, const char *name) {}
void mp_filter_internal_mark_failed(struct mp_filter *f) { f->failed = true; }
bool mp_pin_can_transfer_data(struct mp_pin *dst, struct mp_pin *src)
{
    return src->frame.type != MP_FRAME_NONE;
}
struct mp_frame mp_pin_out_read(struct mp_pin *p)
{
    struct mp_frame frame = p->frame;
    p->frame = (struct mp_frame){0};
    return frame;
}
void mp_pin_in_write(struct mp_pin *p, struct mp_frame frame) { p->frame = frame; }
bool mp_frame_is_signaling(struct mp_frame frame) { return frame.type == MP_FRAME_NONE; }
void mp_frame_unref(struct mp_frame *frame) { *frame = (struct mp_frame){0}; }

static int failures;

static void check(bool ok, const char *what, int degrees)
{
    printf("%s: %d degrees: %s\n", ok ? "ok" : "FAIL", degrees, what);
    failures += !ok;
}

enum { W = 640, H = 368, BLOCK = 16, MARK = 700, BACK = 100 };

// A buffer with a bright block in its top left corner.
static CVPixelBufferRef marked(OSType format)
{
    CVPixelBufferRef buf = new_buffer(W, H, format);
    CVPixelBufferLockBaseAddress(buf, 0);
    uint8_t *y = CVPixelBufferGetBaseAddressOfPlane(buf, 0);
    size_t stride = CVPixelBufferGetBytesPerRowOfPlane(buf, 0);
    for (int row = 0; row < H; row++) {
        for (int x = 0; x < W; x++)
            ((uint16_t *)(y + row * stride))[x] = (x < BLOCK && row < BLOCK ? MARK : BACK) << 6;
    }
    CVPixelBufferUnlockBaseAddress(buf, 0);
    return buf;
}

static int luma(CVPixelBufferRef buf, int x, int y)
{
    CVPixelBufferLockBaseAddress(buf, kCVPixelBufferLock_ReadOnly);
    uint8_t *base = CVPixelBufferGetBaseAddressOfPlane(buf, 0);
    int v = ((uint16_t *)(base + y * CVPixelBufferGetBytesPerRowOfPlane(buf, 0)))[x] >> 6;
    CVPixelBufferUnlockBaseAddress(buf, kCVPixelBufferLock_ReadOnly);
    return v;
}

static struct mp_image *turn(struct mp_filter *f, CVPixelBufferRef buf, int w, int h)
{
    AVHWFramesContext ctx = {.sw_format = AV_PIX_FMT_P010, .width = w, .height = h};
    AVBufferRef frames = {.data = (uint8_t *)&ctx};
    struct mp_image img = {
        .imgfmt = IMGFMT_VIDEOTOOLBOX, .w = w, .h = h,
        .planes = {[3] = buf}, .hwctx = &frames, .params = {.rotate = 90},
    };
    f->ppins[0]->frame = MAKE_FRAME(MP_FRAME_VIDEO, &img);
    f->info->process(f);
    struct mp_image *out = f->ppins[1]->frame.data;
    f->ppins[1]->frame = (struct mp_frame){0};
    return out;
}

static void fill(CVPixelBufferRef buf, int v)
{
    CVPixelBufferLockBaseAddress(buf, 0);
    uint8_t *y = CVPixelBufferGetBaseAddressOfPlane(buf, 0);
    size_t stride = CVPixelBufferGetBytesPerRowOfPlane(buf, 0);
    for (size_t row = 0; row < CVPixelBufferGetHeight(buf); row++) {
        for (size_t x = 0; x < CVPixelBufferGetWidth(buf); x++)
            ((uint16_t *)(y + row * stride))[x] = v << 6;
    }
    CVPixelBufferUnlockBaseAddress(buf, 0);
}

// The player drops a frame soon after it handed its buffer to the display
// layer, which retains it until it was shown, QUEUED frames later.
static void test_queued_buffers(void)
{
    enum { FRAMES = 60, QUEUED = 8 };
    int alive = buffers_alive;
    struct mp_filter *f = mp_vt_rotate_create(NULL, 90);
    CVPixelBufferRef in = new_buffer(W, H, kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange);
    CVPixelBufferRef layer[QUEUED] = {0};
    IOSurfaceID surfaces[FRAMES];
    int wrong = 0, shared = 0, used = 0;
    bool stale = false;
    for (int n = 0; n < FRAMES + QUEUED; n++) {
        CVPixelBufferRef *slot = &layer[n % QUEUED];
        if (*slot) {
            wrong += luma(*slot, H / 2, W / 2) != 100 + n - QUEUED;
            CVPixelBufferRelease(*slot);
            *slot = NULL;
        }
        if (n >= FRAMES)
            continue;
        fill(in, 100 + n);
        // Only the first frame carries this one.
        if (n == 0) {
            CVBufferSetAttachment(in, CFSTR("DolbyVisionRPUData"), CFSTR("rpu"),
                                  kCVAttachmentMode_ShouldPropagate);
        } else {
            CVBufferRemoveAttachment(in, CFSTR("DolbyVisionRPUData"));
        }
        struct mp_image *out = turn(f, in, W, H);
        CVPixelBufferRef o = CVPixelBufferRetain((CVPixelBufferRef)out->planes[3]);
        talloc_free(out);
        for (int i = 0; i < QUEUED; i++)
            shared += layer[i] == o;
        CFTypeRef rpu = CVBufferCopyAttachment(o, CFSTR("DolbyVisionRPUData"), NULL);
        stale |= n && rpu;
        if (rpu)
            CFRelease(rpu);
        *slot = o;
        IOSurfaceID id = IOSurfaceGetID(CVPixelBufferGetIOSurface(o));
        int i = 0;
        while (i < used && surfaces[i] != id)
            i++;
        if (i == used)
            surfaces[used++] = id;
    }
    check(!shared, "a buffer the layer holds is not handed out again", 90);
    check(!wrong, "every queued frame is shown with its own picture", 90);
    check(!stale, "a reused buffer has nothing left of its last frame", 90);
    check(used <= QUEUED + 4, "buffers are reused once shown", 90);

    // Another size, then a reset: the pool follows, the old frame stays whole.
    struct mp_image *old = turn(f, in, W, H);
    CVPixelBufferRef small = new_buffer(W / 2, H / 2, kCVPixelFormatType_420YpCbCr10BiPlanarFullRange);
    struct mp_image *out = turn(f, small, W / 2, H / 2);
    f->info->reset(f);
    check(out && out->w == H / 2 && out->h == W / 2 &&
          CVPixelBufferGetPixelFormatType((CVPixelBufferRef)out->planes[3]) ==
              kCVPixelFormatType_420YpCbCr10BiPlanarFullRange,
          "another size and format get a pool of their own", 90);
    f->info->destroy(f);
    check(luma((CVPixelBufferRef)old->planes[3], H / 2, W / 2) == 100 + FRAMES - 1,
          "a frame outlives its pool and its filter", 90);
    talloc_free(old);
    talloc_free(out);
    check(buffers_alive == alive, "nothing leaks", 90);
    CVPixelBufferRelease(small);
    CVPixelBufferRelease(in);
}

int main(void)
{
    const struct {
        int degrees, w, h;
        int mark_x, mark_y;     // where the top left corner goes
        struct mp_rect crop;    // of 40,8-600,328
    } turns[] = {
        {90, H, W, H - 1, 0, {40, 40, 360, 600}},
        {180, W, H, W - 1, H - 1, {40, 40, 600, 360}},
        {270, H, W, 0, W - 1, {8, 40, 328, 600}},
    };
    const uint8_t rpu[40] = {0x19, 0x08, 0x09};
    CFDataRef rpu_data = CFDataCreate(NULL, rpu, sizeof(rpu));

    for (int n = 0; n < 6; n++) {
        int i = n % 3;
        OSType format = n < 3 ? kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
                              : kCVPixelFormatType_420YpCbCr10BiPlanarFullRange;
        CVPixelBufferRef buf = marked(format);
        CVBufferSetAttachment(buf, CFSTR("DolbyVisionRPUData"), rpu_data,
                              kCVAttachmentMode_ShouldPropagate);
        CVBufferSetAttachment(buf, kCVImageBufferTransferFunctionKey,
                              kCVImageBufferTransferFunction_ITU_R_2100_HLG,
                              kCVAttachmentMode_ShouldPropagate);
        AVHWFramesContext ctx = {.sw_format = AV_PIX_FMT_P010, .width = W, .height = H};
        AVBufferRef frames = {.data = (uint8_t *)&ctx};
        struct mp_image img = {
            .imgfmt = IMGFMT_VIDEOTOOLBOX, .w = W, .h = H,
            .planes = {[3] = buf}, .hwctx = &frames,
            .params = {.rotate = turns[i].degrees, .p_w = 4, .p_h = 3,
                       .crop = {40, 8, 600, 328}},
        };

        int d = turns[i].degrees;
        struct mp_filter *f = mp_vt_rotate_create(NULL, d);
        check(f, "the filter is created", d);
        if (!f)
            return 1;
        f->ppins[0]->frame = MAKE_FRAME(MP_FRAME_VIDEO, &img);
        f->info->process(f);
        struct mp_image *out = f->ppins[1]->frame.data;
        check(out && !f->failed, "a frame comes out", d);
        if (!out)
            return 1;
        CVPixelBufferRef o = out->planes[3];
        check(out->w == turns[i].w && out->h == turns[i].h, "its size", d);
        check(CVPixelBufferGetPixelFormatType(o) == format, "format and range stay", d);
        check(luma(o, turns[i].mark_x, turns[i].mark_y) == MARK &&
              luma(o, turns[i].w / 2, turns[i].h / 2) == BACK,
              "the top left corner turns clockwise, levels untouched", d);
        check(out->params.rotate == 0, "nothing is left to rotate", d);
        bool quarter = d != 180;
        check(out->params.p_w == (quarter ? 3 : 4) && out->params.p_h == (quarter ? 4 : 3),
              "the pixel aspect turns", d);
        check(!memcmp(&out->params.crop, &turns[i].crop, sizeof(turns[i].crop)),
              "the crop turns", d);
        CFTypeRef rpu_out = CVBufferCopyAttachment(o, CFSTR("DolbyVisionRPUData"), NULL);
        CFTypeRef trc_out = CVBufferCopyAttachment(o, kCVImageBufferTransferFunctionKey, NULL);
        check(rpu_out && CFEqual(rpu_out, rpu_data), "the Dolby Vision RPU stays", d);
        check(trc_out && CFEqual(trc_out, kCVImageBufferTransferFunction_ITU_R_2100_HLG),
              "the transfer stays", d);
        f->info->destroy(f);
    }
    test_queued_buffers();
    check(!mp_vt_rotate_create(NULL, 45), "only quarter turns are taken", 45);

    if (failures) {
        fprintf(stderr, "%d failure(s)\n", failures);
        return 1;
    }
    printf("vt rotate: all checks passed\n");
    return 0;
}
