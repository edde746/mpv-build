// Behavioral test for deinterlace=ivtc (patch 0207), extracted by
// test_ivtc_timing.sh from filters/f_auto_filters.c.
//
// The inverse telecine graph is built around the timestamp of its first frame
// and counts on from it, so it has to be rebuilt for the frame after a seek,
// a long gap or a step back in timestamps, and for no other. It stays engaged
// over that, whatever the new frame is flagged as.
//
// "test graph <pts>" prints the graph for a first frame at pts.
#include <assert.h>
#include <math.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MP_NOPTS_VALUE (-0x1p+63)
#define MP_ERR(...) ((void)0)
#define MP_WARN(...) ((void)0)
#define mp_assert assert
#define MP_ARRAY_SIZE(s) (sizeof(s) / sizeof((s)[0]))
#define MP_IMGFIELD_INTERLACED 0x20
enum { MP_FIELD_PARITY_AUTO = -1, MP_FIELD_PARITY_TFF, MP_FIELD_PARITY_BFF };
enum { MP_OUTPUT_CHAIN_VIDEO };
enum { IMGFMT_YV12 = 1, IMGFMT_VDPAU, IMGFMT_D3D11, IMGFMT_CUDA, IMGFMT_VULKAN, IMGFMT_VAAPI };
enum AVPixelFormat { AV_PIX_FMT_YUV420P, AV_PIX_FMT_YUV422P, AV_PIX_FMT_YUV444P,
                     AV_PIX_FMT_YUV411P, AV_PIX_FMT_YUV410P };
enum mp_frame_type { MP_FRAME_NONE = 0, MP_FRAME_VIDEO, MP_FRAME_EOF };
struct mp_frame { enum mp_frame_type type; void *data; };
struct mp_image { int imgfmt, fields; double pts, nominal_fps; };
struct filter_opts { int deinterlace, field_parity; };
struct m_config_cache { struct filter_opts *opts; };
struct mp_filter { void *priv; void *ppins[2]; char graph[512]; bool ivtc; };
struct mp_autoconvert { struct mp_filter *f; };
struct mp_subfilter { struct mp_filter *filter; struct mp_frame frame; bool draining; };

static struct mp_filter chain, lavfi, conv;
static struct mp_autoconvert autoconvert = {&conv};
static int builds, passed;

static bool mp_frame_is_signaling(struct mp_frame f) { return f.type == MP_FRAME_EOF; }
static void m_config_cache_update(struct m_config_cache *c) {}
static const char *mp_imgfmt_to_name(int f) { return "fmt"; }
static void mp_filter_internal_mark_failed(struct mp_filter *f) { abort(); }
static int pixfmt2imgfmt(enum AVPixelFormat f) { return f + 1; }
static struct mp_filter *mp_bidir_dummy_filter_create(struct mp_filter *f) { return &chain; }
static struct mp_autoconvert *mp_autoconvert_create(struct mp_filter *f) { return &autoconvert; }
static void mp_autoconvert_add_imgfmt(struct mp_autoconvert *c, int f, int s) {}
static void mp_autoconvert_add_all_sw_imgfmts(struct mp_autoconvert *c) {}
static bool mp_autoconvert_probe_input_video(struct mp_autoconvert *c, struct mp_image *i) { return true; }
static void mp_chain_filters(void *in, void *out, struct mp_filter **f, int n) {}
static void talloc_free(void *p) {}
static char text[512];
static char *talloc_asprintf(void *ctx, const char *fmt, ...)
{
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(text, sizeof(text), fmt, ap);
    va_end(ap);
    return text;
}
static struct mp_filter *mp_create_user_filter(struct mp_filter *f, int type,
                                               const char *name, char **args)
{
    builds++;
    chain.ivtc = strcmp(name, "lavfi") == 0;
    snprintf(chain.graph, sizeof(chain.graph), "%s", chain.ivtc ? args[1] : name);
    return &lavfi;
}

static bool mp_subfilter_read(struct mp_subfilter *s) { return !s->draining && s->frame.type; }
static void mp_subfilter_continue(struct mp_subfilter *s) { passed++; s->frame.type = MP_FRAME_NONE; }
static void mp_subfilter_destroy(struct mp_subfilter *s) { s->filter = NULL; s->draining = false; }
static bool mp_subfilter_drain_destroy(struct mp_subfilter *s)
{
    if (s->filter)
        s->draining = true;
    return !s->filter;
}
static void mp_subfilter_reset(struct mp_subfilter *s)
{
    if (s->draining)
        s->filter = NULL;
    s->draining = false;
    s->frame.type = MP_FRAME_NONE;
}

#include "ivtc_types.inc"
bool mp_deint_ivtc_active(struct mp_filter *f);
#include "ivtc.inc"

static struct filter_opts opts = {2, MP_FIELD_PARITY_AUTO};
static struct m_config_cache cache = {&opts};
static struct deint_priv priv = {.opts = &cache};
static struct mp_filter deint = {.priv = &priv};
static int failures;

// Returns how many filters the frame made the deinterlacer build.
static int feed(double pts, bool interlaced)
{
    struct mp_image img = {IMGFMT_YV12, interlaced ? MP_IMGFIELD_INTERLACED : 0,
                           pts, 30000.0 / 1001};
    int before = builds, went = passed;
    priv.sub.frame = (struct mp_frame){MP_FRAME_VIDEO, &img};
    deint_process(&deint);
    if (priv.sub.draining) { // the old filter ran dry
        priv.sub.filter = NULL;
        priv.sub.draining = false;
        deint_process(&deint);
    }
    if (passed != went + 1) {
        printf("FAIL: the frame at %f was not passed on\n", pts);
        failures++;
    }
    return builds - before;
}

static void expect(const char *what, int got, int want)
{
    if (got != want) {
        printf("FAIL: %s: %d, expected %d\n", what, got, want);
        failures++;
    }
}

int main(int argc, char **argv)
{
    if (argc == 3) {
        feed(atof(argv[2]), true);
        puts(chain.graph);
        return failures;
    }

    expect("a progressive frame builds nothing", feed(0, false), 0);
    expect("not engaged", mp_deint_ivtc_active(&deint), false);
    expect("the first interlaced frame engages", feed(1, true), 1);
    expect("inverse telecine", chain.ivtc && mp_deint_ivtc_active(&deint), true);
    expect("a progressive frame keeps it", feed(1.033, false), 0);
    expect("a repeated timestamp keeps it", feed(1.033, false), 0);
    expect("a short gap is left to the graph", feed(1.9, false), 0);
    expect("a frame without a timestamp keeps it", feed(MP_NOPTS_VALUE, false), 0);
    expect("a long gap restarts it", feed(60, false), 1);
    expect("still engaged after a gap", mp_deint_ivtc_active(&deint), true);
    expect("a step back restarts it", feed(59, false), 1);

    deint_reset(&deint);
    expect("still engaged after a seek", mp_deint_ivtc_active(&deint), true);
    expect("the frame after a seek restarts it", feed(59.033, false), 1);
    expect("inverse telecine after a seek", chain.ivtc, true);
    expect("the next one does not", feed(59.066, false), 0);

    opts.deinterlace = -1;
    expect("auto replaces it with a deinterlacer", feed(59.1, true), 1);
    expect("a deinterlacer", !chain.ivtc && !mp_deint_ivtc_active(&deint), true);
    opts.deinterlace = 0;
    feed(59.133, true);
    opts.deinterlace = 2;
    expect("disengaged by a mode change", feed(59.166, false), 0);
    expect("not engaged again yet", mp_deint_ivtc_active(&deint), false);

    if (!failures)
        puts("inverse telecine restarts where its timestamps do");
    return failures != 0;
}
