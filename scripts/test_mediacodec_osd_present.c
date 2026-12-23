// The OSD plane's present stage in vo_mediacodec, extracted verbatim: when a
// presented slot is repainted after a resize, and composing ahead when the GPU
// has no memory for a canvas. GL, EGL and the texture caches are host stubs.
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

typedef int GLsizei;
typedef unsigned GLenum;
typedef unsigned GLuint;
typedef int EGLint;
typedef void *EGLSyncKHR;
#define EGL_NO_SYNC_KHR NULL
enum { EGL_WIDTH, EGL_HEIGHT, EGL_SYNC_FENCE_KHR };
enum { GL_TEXTURE_2D, GL_RGBA, GL_UNSIGNED_BYTE, GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
       GL_FRAMEBUFFER_COMPLETE, GL_COLOR_BUFFER_BIT };
#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define MP_TIME_MS_TO_NS(ms) ((ms) * INT64_C(1000000))
#define OSD_COMP_BATCH_FRAGMENTS (2 << 20)

struct GL {
    void (*GenFramebuffers)(GLsizei, GLuint *);
    void (*BindTexture)(GLenum, GLuint);
    void (*TexImage2D)(GLenum, int, int, GLsizei, GLsizei, int, GLenum, GLenum, const void *);
    void (*BindFramebuffer)(GLenum, GLuint);
    void (*FramebufferTexture2D)(GLenum, GLenum, GLenum, GLuint, int);
    GLenum (*CheckFramebufferStatus)(GLenum);
    void (*Viewport)(int, int, GLsizei, GLsizei);
    void (*Clear)(unsigned);
    void (*Flush)(void);
    void (*Finish)(void);
    void (*Uniform1f)(int, float);
};

struct sub_bitmap { int dw, dh; };
struct sub_bitmaps { int num_parts; struct sub_bitmap *parts; };
struct osd_tex { bool complete; };
struct osd_comp_key { int num_items; int items[1]; int canvas_w, canvas_h; };
struct osd_comp {
    GLuint tex, fbo;
    int w, h;
    struct osd_comp_key key;
    bool complete;
    uint64_t used;
    struct sub_bitmaps **items;
    int item, part;
    EGLSyncKHR fence;
};
struct osd_slot { int canvas_w, canvas_h; };
struct osd_gl {
    int display, surface;
    struct GL *gl;
    int u_gain;
    int64_t band_ns;
    struct osd_comp *composing;
    bool comp_failed;
    int surface_w, surface_h;
    int repaint_w, repaint_h;
    EGLSyncKHR (*create_sync)(int, int, const void *);
    void (*destroy_sync)(int, EGLSyncKHR);
};
struct osd_ahead {
    int lock;
    bool terminate;
    struct { int count; } results;
    struct osd_slot slots[1];
};
struct priv { struct osd_ahead osd; };
struct vo { struct priv *priv; };

static struct osd_comp entry;
static struct sub_bitmap part = {100, 100};
static struct sub_bitmaps item = {1, &part};
static struct osd_tex atlas = {true};
static bool out_of_memory;
static int allocations, query_w = 1920, query_h = 1080;

static void mp_mutex_lock(int *lock) { (*lock)++; }
static void mp_mutex_unlock(int *lock) { (*lock)--; }
static int64_t mp_time_ns(void) { return 1; }
static void eglQuerySurface(int d, int s, int what, EGLint *v)
{ (void)d; (void)s; *v = what == EGL_WIDTH ? query_w : query_h; }
static void *talloc_free(void *p) { (void)p; return NULL; }
#define TA_FREEP(p) (free(*(p)), *(p) = NULL)

static void gl_gen(GLsizei n, GLuint *id) { (void)n; *id = 1; }
static void gl_bind(GLenum t, GLuint id) { (void)t; (void)id; }
static void gl_image(GLenum t, int l, int i, GLsizei w, GLsizei h, int b, GLenum f, GLenum ty,
                     const void *d)
{
    (void)t; (void)l; (void)i; (void)w; (void)h; (void)b; (void)f; (void)ty; (void)d;
    if (++allocations > 100) {
        fprintf(stderr, "FAIL: the idle present thread keeps allocating a canvas it cannot have\n");
        exit(1);
    }
}
static void gl_attach(GLenum t, GLenum a, GLenum k, GLuint id, int l)
{ (void)t; (void)a; (void)k; (void)id; (void)l; }
static GLenum gl_status(GLenum t) { (void)t; return out_of_memory ? 0 : GL_FRAMEBUFFER_COMPLETE; }
static void gl_viewport(int x, int y, GLsizei w, GLsizei h) { (void)x; (void)y; (void)w; (void)h; }
static void gl_clear(unsigned m) { (void)m; }
static void gl_nop(void) {}
static void gl_uniform(int location, float v) { (void)location; (void)v; }
static struct GL gl = {gl_gen, gl_bind, gl_image, gl_bind, gl_attach, gl_status, gl_viewport,
                       gl_clear, gl_nop, gl_nop, gl_uniform};

// One frame to compose, its atlas on the GPU, and one cache entry for it.
static int osd_ahead_slots(const struct osd_ahead *s, int slots[3])
{ (void)s; slots[0] = 0; slots[1] = slots[2] = -1; return 3; }
static struct osd_comp_key osd_comp_key_of(const struct osd_slot *slot)
{ return (struct osd_comp_key){1, {1}, slot->canvas_w, slot->canvas_h}; }
static struct osd_comp *osd_comp_find(struct osd_gl *g, const struct osd_comp_key *key)
{ (void)g; (void)key; return entry.key.num_items ? &entry : NULL; }
static struct osd_comp *osd_comp_begin(struct osd_gl *g, const struct osd_slot *slot,
                                       const struct osd_comp_key *key)
{
    (void)g; (void)slot;
    entry.key = *key;
    entry.item = entry.part = 0;
    entry.items = malloc(sizeof(entry.items[0]));
    entry.items[0] = &item;
    return &entry;
}
static bool osd_comp_atlases_ready(struct osd_gl *g, const struct osd_comp *c)
{ (void)g; (void)c; return true; }
static void osd_comp_pin_live(struct priv *p, struct osd_gl *g) { (void)p; (void)g; }
static bool osd_comp_batch_done(struct osd_gl *g, struct osd_comp *c, bool wait)
{ (void)g; (void)c; (void)wait; return true; }
static void osd_gl_bind_texture(struct GL *g, GLuint *tex) { (void)g; *tex = 1; }
static struct osd_tex *osd_tex_find(struct osd_gl *g, int key) { (void)g; (void)key; return &atlas; }
static struct osd_tex *osd_upload_work(struct priv *p, struct osd_gl *g) { (void)p; (void)g; return NULL; }
static bool osd_tex_band(struct osd_gl *g, struct osd_tex *e) { (void)g; (void)e; return true; }
static void osd_tex_trim(struct osd_gl *g, struct osd_tex *e) { (void)g; (void)e; }
static void osd_gl_draw_parts(struct osd_gl *g, const struct sub_bitmaps *imgs, const struct osd_tex *e,
                              float cw, float ch, int first, int count)
{ (void)g; (void)imgs; (void)e; (void)cw; (void)ch; (void)first; (void)count; }

#include "mediacodec_osd_present.inc"

static void check(bool condition, const char *message)
{
    if (!condition) {
        fprintf(stderr, "FAIL: %s\n", message);
        exit(1);
    }
}

static bool present(struct osd_gl *g, int canvas_w, int canvas_h, int surface_w, int surface_h,
                    int window_w, int window_h)
{
    struct osd_slot slot = {canvas_w, canvas_h};
    g->surface_w = surface_w;
    g->surface_h = surface_h;
    return osd_gl_needs_repaint(g, &slot, window_w, window_h);
}

static void test_every_resize_that_goes_wrong_is_repainted(void)
{
    struct osd_gl g = {0};
    check(!present(&g, 600, 270, 600, 270, 600, 270), "a matching present needs nothing");
    for (int n = 0; n < 2; n++) {
        // PiP to fullscreen: the buffer still had the old size.
        check(present(&g, 2400, 1080, 600, 270, 2400, 1080), "a mismatch is repainted");
        check(!present(&g, 2400, 1080, 600, 270, 2400, 1080),
              "a surface that never agrees with its window does not spin");
        check(!present(&g, 2400, 1080, 2400, 1080, 2400, 1080), "the repaint lands");
        check(!present(&g, 600, 270, 600, 270, 600, 270), "the way back needs none");
    }
    check(present(&g, 1080, 2400, 2400, 1080, 2400, 1080), "a canvas of another size is stale");
}

static void test_a_canvas_that_cannot_be_had_leaves_the_thread_idle(void)
{
    struct priv p = {.osd = {.slots = {{1920, 1080}}}};
    struct vo vo = {&p};
    struct osd_gl g = {.gl = &gl, .surface_w = 1920, .surface_h = 1080};

    out_of_memory = true;
    p.osd.lock = 1;
    check(!osd_upload_ahead(&vo, &g, 0) && allocations == 1, "a failed canvas is tried once");
    check(!osd_upload_ahead(&vo, &g, 0) && allocations == 1, "and not at the next wakeup");
    check(!entry.items && !g.composing, "its entry is released");

    // Another surface size allows another try, with storage of its own.
    out_of_memory = false;
    g.comp_failed = false;
    check(!osd_upload_ahead(&vo, &g, 0) && allocations == 2, "a later try allocates again");
    check(entry.complete && entry.w == 1920 && entry.h == 1080, "and composes the frame");

    // A surface without a size.
    osd_comp_release(&g, &entry);
    g.surface_w = g.surface_h = query_w = query_h = 0;
    check(!osd_upload_ahead(&vo, &g, 0) && allocations == 2, "no surface size, nothing composed");
    check(p.osd.lock == 1, "the lock is held on return");
}

int main(void)
{
    test_every_resize_that_goes_wrong_is_repainted();
    test_a_canvas_that_cannot_be_had_leaves_the_thread_idle();
    puts("PASS: the OSD plane repaints each resize that went wrong, once, and gives up on a "
         "canvas the GPU has no memory for");
    return 0;
}
