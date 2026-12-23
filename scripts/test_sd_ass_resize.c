// Behavioral regression for mpv patch 0263, built by test_sd_ass_resize.sh from
// get_bitmaps() of sub/sd_ass.c, with patch 0013's two renderers.
//
// What must hold: libass renders on the canvas and margins the VO asked for in
// that render, also if they changed in one that had nothing to render (no time
// yet, or only forced events), and it is configured only when they change.
#include <math.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>

#define MP_NOPTS_VALUE (-0x1p+63)

struct mp_osd_res { int w, h, mt, mb, ml, mr; double display_par; };
static bool osd_res_equals(struct mp_osd_res a, struct mp_osd_res b)
{
    return a.w == b.w && a.h == b.h && a.ml == b.ml && a.mt == b.mt &&
           a.mr == b.mr && a.mb == b.mb && a.display_par == b.display_par;
}

// --- libass: a renderer that remembers what it was configured for

typedef struct { struct mp_osd_res res; int configured; } ASS_Renderer;
typedef struct { int dummy; } ASS_Track;
typedef struct { struct mp_osd_res res; } ASS_Image;
static ASS_Image rendered;
static ASS_Image *ass_render_frame(ASS_Renderer *r, ASS_Track *t, long long ts, int *changed)
{
    *changed = 2;
    rendered.res = r->res;
    return &rendered;
}
static void ass_set_pixel_aspect(ASS_Renderer *r, double par) {}
static void ass_set_storage_size(ASS_Renderer *r, int w, int h) {}
static void ass_renderer_clear_layout_cache(ASS_Renderer *r) {}
static void ass_renderer_share_placement(ASS_Renderer *r, ASS_Renderer *o) {}

// --- mpv, as far as it is used

enum { SUBBITMAP_LIBASS = 1, SUBBITMAP_BGRA };
enum { ASS_STYLE_OVERRIDE_STRIP = 5 };
struct mp_sub_packer { int dummy; };
struct sub_bitmaps { int change_id; ASS_Image *image; };
struct mp_subtitle_opts { bool ass_enabled, sub_forced_events_only; int ass_use_video_data; double ass_video_aspect; };
struct mp_subtitle_shared_opts { int ass_style_override[2]; };
struct mp_image_params { int w, h, p_w, p_h; };
struct lavc_conv;
struct sd { void *priv; struct mp_subtitle_opts *opts; struct mp_subtitle_shared_opts *shared_opts; int order; };

#include "types.inc"

struct sd_ass_priv {
    struct ass_render_state *renderers[2];
    int active_renderer, last_renderer;
    bool prefetched, is_converted;
    double prefetch_pts;
    ASS_Track *ass_track, *shadow_track;
    struct lavc_conv *converter;
    struct mp_image_params video_params;
};

static bool lavc_conv_is_styled(struct lavc_conv *c) { return true; }
static bool mangle_colors(struct sd *sd, struct sub_bitmaps *parts) { return false; }
static void fill_plaintext(struct sd *sd, double pts) {}
static long long find_timestamp(struct sd *sd, double pts) { return pts * 1000; }
static void configure_ass(struct sd *sd, ASS_Renderer *r, struct mp_osd_res *dim, bool converted, ASS_Track *track)
{
    r->res = *dim;
    r->configured++;
}
static void mp_sub_packer_pack_ass(struct mp_sub_packer *p, ASS_Image **images, int num, int changed,
                                   bool video_color_space, int format, struct sub_bitmaps *out)
{
    out->image = *images;
}
static struct sub_bitmaps *sub_bitmaps_copy(void *cache, struct sub_bitmaps *in)
{
    static struct sub_bitmaps copy;
    copy = *in;
    return in->image ? &copy : NULL;
}
static struct ass_render_state *get_renderer(struct sd *sd, int index)
{
    return ((struct sd_ass_priv *)sd->priv)->renderers[index];
}

#include "get_bitmaps.inc"

static int failures;
#define CHECK(cond, ...) do { if (!(cond)) { printf("FAIL: " __VA_ARGS__); printf("\n"); failures++; } } while (0)

int main(void)
{
    // A turned 720p clip on an 840x2289 screen, and the 1080p file after it.
    const struct mp_osd_res turned = {840, 2289, 398, 398, 0, 0, 1}, next = {840, 2289, 908, 909, 0, 0, 1};
    for (int prefetch = 0; prefetch < 2; prefetch++) {
        for (int forced = 0; forced < 2; forced++) {
            ASS_Renderer ass[2] = {0};
            struct ass_render_state r[2] = {{.renderer = &ass[0]}, {.renderer = &ass[1]}};
            ASS_Track track;
            struct sd_ass_priv ctx = {.renderers = {&r[0], &r[1]}, .last_renderer = -1, .ass_track = &track, .video_params = {1920, 1080, 1, 1}};
            struct mp_subtitle_opts opts = {.ass_enabled = true};
            struct mp_subtitle_shared_opts shared = {0};
            struct sd sd = {.priv = &ctx, .opts = &opts, .shared_opts = &shared};
            const char *how = forced ? "only forced events" : "no time";

            struct sub_bitmaps *b = get_bitmaps(&sd, turned, 1 << SUBBITMAP_LIBASS, 0, prefetch);
            CHECK(b && osd_res_equals(b->image->res, turned), "the first render is not on the VO's canvas");

            opts.sub_forced_events_only = forced;
            b = get_bitmaps(&sd, next, 1 << SUBBITMAP_LIBASS, forced ? 0 : MP_NOPTS_VALUE, prefetch);
            CHECK(!b, "%s: something was rendered", how);
            opts.sub_forced_events_only = false;
            ctx.prefetched = false;

            for (int n = 0; n < 3; n++) {
                b = get_bitmaps(&sd, next, 1 << SUBBITMAP_LIBASS, 0.04 * n, prefetch);
                CHECK(b && osd_res_equals(b->image->res, next),
                      "the canvas changed in a render with %s: the next has margins %d/%d, not %d/%d", how,
                      b ? b->image->res.mt : -1, b ? b->image->res.mb : -1, next.mt, next.mb);
            }
            CHECK(ass[prefetch].configured == 2, "%s: configured %d times for two canvases", how, ass[prefetch].configured);
        }
    }
    if (failures)
        return 1;
    printf("test_sd_ass_resize: ok\n");
    return 0;
}
