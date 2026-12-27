// Behavioral regression for mpv patch 0162, built by test_gpu_padded_buffer.sh
// from video/out/gpu/video.c: how a hardware decoder's buffer becomes a plane,
// and where dumb mode and the full path sample it.
//
// What must hold: a buffer larger than its picture is sampled at the very
// pixels a buffer of the picture's size is, in both paths, for every rotation
// and crop; the offscreen texture has the picture's size; no sample reaches
// into the padding; and a buffer without padding keeps the shader it had.
#include <math.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define mp_assert(c) do { if (!(c)) { printf("assertion failed: %s\n", #c); _Exit(1); } } while (0)
#define MPMIN(a, b) ((a) > (b) ? (b) : (a))
#define MPSWAP(type, a, b) do { type t_ = b; b = a; a = t_; } while (0)
#define mp_tprintf(size, ...) tprintf_((char[size]){0}, size, __VA_ARGS__)
static char *tprintf_(char *buf, size_t size, const char *format, ...)
{
    va_list ap;
    va_start(ap, format);
    vsnprintf(buf, size, format, ap);
    va_end(ap);
    return buf;
}

// --- mpv and libplacebo, as far as they are used

struct mp_rect_f { float x0, y0, x1, y1; };
struct mp_rect { int x0, y0, x1, y1; };
enum { RA_CTYPE_UNKNOWN, RA_CTYPE_UNORM, RA_CTYPE_UINT, RA_CTYPE_FLOAT };
enum { PL_COLOR_SYSTEM_RGB = 1, PL_COLOR_SYSTEM_XYZ };
enum { PL_CHROMA_CENTER = 1 };
struct ra_format { int ctype; const char *swizzle; };
struct ra_tex_params { int w, h; const struct ra_format *format; bool non_normalized, external_oes; };
struct ra_tex { struct ra_tex_params params; };
struct ra_imgfmt_desc { int component_type, component_bits, component_pad, chroma_w, chroma_h; uint8_t components[4][4]; };
struct mp_image_params { int w, h, rotate, chroma_location; bool vflip; struct { int sys; } repr; };
struct mp_image { int w, h; };
struct ra_hwdec_mapper { struct ra_tex *tex[4]; };
static void mp_image_set_params(struct mp_image *img, const struct mp_image_params *p) { img->w = p->w; img->h = p->h; }
static int mp_image_plane_w(struct mp_image *img, int plane) { return img->w; }
static int mp_image_plane_h(struct mp_image *img, int plane) { return img->h; }
static void pl_chroma_location_offset(int loc, float *x, float *y) { *x = *y = 0; }
static double mp_get_csp_mul(int csp, int in_bits, int out_bits) { return 1.0; }
static int chroma_upsize(int size, int pixel) { return (size + pixel - 1) / pixel * pixel; }
static bool image_is_emulated16_(void) { return false; }

#include "types.inc"

struct gl_video {
    struct mp_image_params image_params;
    struct ra_imgfmt_desc ra_format;
    struct video_image image;
    struct ra_hwdec_mapper *hwdec_mapper;
    int plane_count;
    int texture_w, texture_h;
    struct gl_transform texture_offset;
    struct mp_rect src_rect;
    void *sc;
    struct image pass_imgs[4];
    int num_pass_imgs;
};

// The shader: whether the sample position is clamped, and to what.
static char shader[1024];
static float edge[2];
static bool has_edge;
static void gl_sc_addf(void *sc, const char *format, ...)
{
    va_list ap;
    va_start(ap, format);
    size_t len = strlen(shader);
    vsnprintf(shader + len, sizeof(shader) - len, format, ap);
    va_end(ap);
}
#define GLSLF(...) gl_sc_addf(p->sc, __VA_ARGS__)
static void gl_sc_uniform_vec2(void *sc, char *name, float f[2])
{
    has_edge = true;
    edge[0] = f[0];
    edge[1] = f[1];
}
static int pass_bind(struct gl_video *p, struct image img)
{
    p->pass_imgs[p->num_pass_imgs] = img;
    return p->num_pass_imgs++;
}
static const char *get_tex_swizzle(struct image *img) { return "rgba"; }
#define image_is_emulated16(img) image_is_emulated16_()
static void pass_convert_yuv(struct gl_video *p) {}

#include "functions.inc"

static void map_planes(struct gl_video *p, struct video_image *vimg)
{
    if (true) {
#include "map.inc"
    }
}

// --- the test

struct sampled { float x[4], y[4]; int w, h; bool clamped; float max_x, max_y; char shader[1024]; };

// Where the corners of the drawn picture come from, in the buffer's pixels.
static struct sampled draw(int film_w, int film_h, int buf_w, int buf_h, int rotate, struct mp_rect src, bool dumb)
{
    static const struct ra_format unorm = {RA_CTYPE_UNORM, "rgba"};
    struct ra_tex tex = {{buf_w, buf_h, &unorm, .external_oes = true}};
    struct ra_hwdec_mapper mapper = {{&tex}};
    struct gl_video v = {
        .image_params = {film_w, film_h, rotate, PL_CHROMA_CENTER, .repr = {PL_COLOR_SYSTEM_RGB}},
        .ra_format = {RA_CTYPE_UNORM, 8, 0, 1, 1, {{1, 2, 3, 0}}},
        .hwdec_mapper = &mapper,
        .plane_count = 1,
        .texture_w = film_w,
        .texture_h = film_h,
        .texture_offset = identity_trans,
        .src_rect = src,
    }, *p = &v;
    static struct mp_image picture;
    v.image.mpi = &picture;
    shader[0] = 0;
    has_edge = false;

    map_planes(p, &p->image);
    if (rotate % 180 == 90)
        MPSWAP(int, p->texture_w, p->texture_h);
    if (dumb) {
        pass_render_frame_dumb(p);
    } else {
        // pass_read_video(): the plane, copied to an offscreen texture of its size
        struct image img[4];
        struct gl_transform off[4];
        pass_get_images(p, &p->image, img, off);
        copy_image(p, &(int){0}, img[0]);
    }

    struct image *s = &p->pass_imgs[0];
    struct sampled r = {.w = s->w, .h = s->h, .clamped = has_edge, .max_x = edge[0] * buf_w, .max_y = edge[1] * buf_h};
    // As render_pass_quad() does it
    for (int n = 0; n < 4; n++) {
        r.x[n] = (n / 2) * s->w;
        r.y[n] = (n % 2) * s->h;
        gl_transform_vec(s->transform, &r.x[n], &r.y[n]);
    }
    strcpy(r.shader, shader);
    return r;
}

static int failures;
#define CHECK(c, ...) do { if (!(c)) { printf("FAIL %s: ", name); printf(__VA_ARGS__); printf("\n"); failures++; } } while (0)

static void compare(const char *film, int fw, int fh, int bw, int bh, int rotate, bool crop, bool dumb)
{
    char name[128];
    snprintf(name, sizeof(name), "%s %dx%d in %dx%d, turned %d%s, %s", film, fw, fh, bw, bh, rotate, crop ? ", cropped" : "", dumb ? "dumb mode" : "full path");
    int w = rotate % 180 ? fh : fw, h = rotate % 180 ? fw : fh;
    struct mp_rect src = crop ? (struct mp_rect){w / 8, h / 4, w - w / 16, h - h / 8} : (struct mp_rect){0, 0, w, h};
    struct sampled exact = draw(fw, fh, fw, fh, rotate, src, dumb);
    struct sampled got = draw(fw, fh, bw, bh, rotate, src, dumb);

    CHECK(!exact.clamped && !strstr(exact.shader, "min("), "a buffer without padding got another shader: %s", exact.shader);
    CHECK(got.w == w && got.h == h, "the texture is %dx%d, the picture %dx%d", got.w, got.h, w, h);
    for (int n = 0; n < 4; n++)
        CHECK(fabsf(got.x[n] - exact.x[n]) < 0.01 && fabsf(got.y[n] - exact.y[n]) < 0.01,
              "corner %d is taken from %.1f,%.1f instead of %.1f,%.1f", n, got.x[n], got.y[n], exact.x[n], exact.y[n]);
    bool padded = bw > fw || bh > fh;
    CHECK(got.clamped == padded && !strstr(got.shader, "min(") == !padded, "the padding is %s the linear filter's reach", padded ? "within" : "not in");
    if (padded) {
        // A chroma sample is two pixels wide and centred between them.
        CHECK(bw == fw || fabsf(got.max_x - (fw - 1)) < 0.01, "samples reach x %.2f", got.max_x);
        CHECK(bh == fh || fabsf(got.max_y - (fh - 1)) < 0.01, "samples reach y %.2f", got.max_y);
        // The side without padding is left alone.
        CHECK(bw > fw || got.max_x >= fw - 0.01, "x is cut at %.2f", got.max_x);
        CHECK(bh > fh || got.max_y >= fh - 0.01, "y is cut at %.2f", got.max_y);
    }
}

int main(void)
{
    static const struct { const char *name; int fw, fh, bw, bh; } cases[] = {
        {"no padding",   1920, 1080, 1920, 1080},
        {"16 lines",     1920, 1080, 1920, 1088},
        {"a small film",  640,  360, 1920, 1088},
        {"4:3",          1440, 1080, 1920, 1088},
        {"scope",        1920,  800, 1920, 1088},
        {"4K",           3840, 2160, 4096, 2176},
    };
    int runs = 0;
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++) {
        for (int rotate = 0; rotate < 360; rotate += 90) {
            for (int k = 0; k < 4; k++, runs++)
                compare(cases[i].name, cases[i].fw, cases[i].fh, cases[i].bw, cases[i].bh, rotate, k & 1, k & 2);
        }
    }
    if (failures) {
        printf("%d checks failed\n", failures);
        return 1;
    }
    printf("padded decoder buffers: %d cases OK\n", runs);
    return 0;
}
