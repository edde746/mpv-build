// Behavioral regression for the libass series' static-event layout cache:
// rendering the same static frame twice must report the second render as
// unchanged (ass_render_frame's detect_change == 0). The cache captures
// owned-buffer images (opaque boxes, vector clips) on the miss frame; a copy
// there would hand the next frame a clone with a different bitmap pointer,
// which ass_detect_change reports as changed content, and every consumer
// keyed on that flag (mpv's sub bitmap packer) would redo the frame.
// Also exercise live renderer handoffs: releasing layout snapshots must leave
// retained output intact and let the next owner cache unchanged frames normally.
#include "libass/ass.h"
#include <stdio.h>
#include <stdint.h>
#include <string.h>

// libass's frame-retention API is declared in its private ass_render.h.
// This fixture links the static library without depending on private structs.
void ass_frame_ref(ASS_Image *img);
void ass_frame_unref(ASS_Image *img);

static const char script[] =
    "[Script Info]\nScriptType: v4.00+\nPlayResX: 640\nPlayResY: 360\n\n"
    "[V4+ Styles]\n"
    "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, "
    "BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, "
    "BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
    "Style: Default,Sans,40,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,1,2,10,10,10,1\n"
    "Style: Box,Sans,40,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,3,2,1,2,10,10,10,1\n\n"
    "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
    "Dialogue: 0,0:00:00.00,0:00:10.00,Box,,0,0,0,,Opaque box background\n"
    "Dialogue: 1,0:00:00.00,0:00:10.00,Default,,0,0,0,,{\\blur2\\pos(320,100)}Blurred over the box\n"
    "Dialogue: 2,0:00:00.00,0:00:10.00,Default,,0,0,0,,{\\clip(m 100 100 l 500 100 500 300 100 300)\\pos(320,200)}Vector clipped\n"
    "Dialogue: 3,0:00:00.00,0:00:10.00,Default,,0,0,0,,{\\an5\\pos(320,220)\\bord0\\shad0\\p1\\c&H0000FF&}m 0 0 l 200 0 200 60 0 60{\\p0}\n";

static void quiet(int level, const char *fmt, va_list args, void *data)
{
    (void)level; (void)fmt; (void)args; (void)data;
}

// Compare the observable image output, not allocation addresses or uninitialized
// stride padding. Retained frames must keep both their geometry and mask pixels.
static uint64_t frame_hash(const ASS_Image *img)
{
    uint64_t hash = UINT64_C(14695981039346656037);
    for (; img; img = img->next) {
        uint32_t fields[] = {
            img->w, img->h, img->color, img->dst_x, img->dst_y,
        };
        for (size_t i = 0; i < sizeof(fields) / sizeof(fields[0]); i++) {
            for (int shift = 0; shift < 32; shift += 8) {
                hash ^= (fields[i] >> shift) & 255;
                hash *= UINT64_C(1099511628211);
            }
        }
        for (int y = 0; y < img->h; y++) {
            for (int x = 0; x < img->w; x++) {
                hash ^= img->bitmap[(size_t)y * img->stride + x];
                hash *= UINT64_C(1099511628211);
            }
        }
    }
    return hash;
}

static int check_frame(ASS_Renderer *renderer, ASS_Track *track, long long now,
                       uint64_t expected, int expected_change, const char *label)
{
    int changed = -1;
    ASS_Image *img = ass_render_frame(renderer, track, now, &changed);
    if (!img || frame_hash(img) != expected ||
        (expected_change >= 0 && changed != expected_change)) {
        fprintf(stderr, "FAIL: %s at %lld ms: pixels or change detection (%d)\n",
                label, now, changed);
        return 1;
    }
    return 0;
}

static int check_retained(const ASS_Image *img, uint64_t expected,
                          const char *label)
{
    if (!img || frame_hash(img) != expected) {
        fprintf(stderr, "FAIL: retained %s image geometry or pixels changed\n", label);
        return 1;
    }
    return 0;
}

// Render once without snapshots at every timestamp, then replay with a
// warm cache. Include both sides of steps, seeks into a different still
// interval, an initially empty event and overlapping independent effects.
static int check_animation(ASS_Library *lib, ASS_Renderer *r)
{
    static const char cues[] =
        "Dialogue: 4,0:00:00.00,0:00:04.00,Default,,0,0,0,,"
        "{\\move(130,100,390,100,800,800)\\t(1300,1600,\\frz45)"
        "\\clip(m 0 0 l 600 0 600 300 0 300)}Move\n"
        "Dialogue: 5,0:00:00.00,0:00:04.00,Default,,0,0,0,,"
        "{\\alpha&HFF&\\t(900,900,\\alpha&H00&)\\t(2000,2400,\\alpha&HFF&)}Appear\n"
        "Dialogue: 6,0:00:00.00,0:00:04.00,Default,,0,0,0,,"
        "{\\fad(200,300)\\move(140,200,300,200,1800,1200)}Fade\n"
        "Dialogue: 7,0:00:00.00,0:00:04.00,Default,,0,0,0,,"
        "{\\fade(255,0,128,400,600,2800,3200)\\pos(320,270)}Fade again\n"
        "Dialogue: 8,0:00:00.00,0:00:04.00,Default,,0,0,0,,"
        "{\\kf100}One {\\kf200}two\n";
    static const int times[] = {
        0, 100, 201, 399, 400, 510, 601, 799, 800, 801, 899, 900, 901,
        1250, 1300, 1400, 1600, 1700, 1801, 2001, 2260, 2401, 2799,
        3000, 3201, 3699, 3700, 3800, 3999, 3300, 1950, 901, 799, 0,
    };
    char input[sizeof(script) + sizeof(cues)];
    snprintf(input, sizeof(input), "%s%s", script, cues);
    ASS_Track *track = ass_read_memory(lib, input, sizeof(input) - 2, NULL);
    if (!track || track->n_events != 9) {
        fprintf(stderr, "FAIL: animation cues did not parse\n");
        return 1;
    }

    uint64_t expected[sizeof(times) / sizeof(times[0])];
    for (size_t i = 0; i < sizeof(times) / sizeof(times[0]); i++) {
        ass_renderer_clear_layout_cache(r);
        expected[i] = frame_hash(ass_render_frame(r, track, times[i], NULL));
    }
    int failed = 0;
    for (size_t i = 0; i < sizeof(times) / sizeof(times[0]); i++)
        failed |= check_frame(r, track, times[i], expected[i], -1, "animation");

    // A changed duration moves the implicit start of \fad's fade-out.
    ass_render_frame(r, track, 3300, NULL);
    track->events[6].Duration = 3400;
    uint64_t shortened = frame_hash(ass_render_frame(r, track, 3300, NULL));
    ass_renderer_clear_layout_cache(r);
    failed |= check_frame(r, track, 3300, shortened, -1, "shortened fade");
    ass_free_track(track);
    return failed;
}

// The highest row of the first image in this color, or -1.
static int line_top(ASS_Renderer *r, ASS_Track *track, long long now, uint32_t color)
{
    int top = -1;
    for (ASS_Image *img = ass_render_frame(r, track, now, NULL); img; img = img->next) {
        if ((img->color >> 8) == color && img->h && (top < 0 || img->dst_y < top))
            top = img->dst_y;
    }
    return top;
}

// A line that collision handling moved keeps its place when the line it
// avoided ends, whichever of two renderers taking turns draws it: one renders
// the next line ahead of time and then takes over. The first renderer has been
// configured more often, as after an option change.
static int check_shared_placement(ASS_Library *lib)
{
    static const char cues[] =
        "Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,{\\1c&H0000FF&\\bord0}First\n"
        "Dialogue: 0,0:00:03.00,0:00:10.00,Default,,0,0,0,,{\\1c&H00FF00&\\bord0}Second\n"
        "Dialogue: 0,0:00:08.00,0:00:12.00,Default,,0,0,0,,{\\1c&HFF0000&\\bord0}Third\n";
    const uint32_t second = 0x00FF00;
    // The header and styles of script, without its events.
    size_t head = (size_t)(strstr(script, "Dialogue:") - script);
    char input[sizeof(script) + sizeof(cues)];
    int len = snprintf(input, sizeof(input), "%.*s%s", (int)head, script, cues);
    ASS_Track *track = ass_read_memory(lib, input, len, NULL);
    ASS_Renderer *r[2];
    for (int i = 0; i < 2; i++) {
        r[i] = ass_renderer_init(lib);
        ass_set_frame_size(r[i], 1280, 720);
        ass_set_fonts(r[i], NULL, "sans-serif", ASS_FONTPROVIDER_AUTODETECT, NULL, 1);
    }
    ass_set_line_position(r[0], 5);
    ass_set_line_position(r[0], 0);

    int alone = line_top(r[0], track, 3000, second);
    int after_first = line_top(r[0], track, 5100, second);
    ass_renderer_share_placement(r[1], r[0]);
    int ahead = line_top(r[1], track, 8001, second);
    ass_renderer_share_placement(r[0], r[1]);
    int current = line_top(r[0], track, 5200, second);
    ass_renderer_share_placement(r[1], r[0]);
    int taken_over = line_top(r[1], track, 8001, second);

    int failed = 0;
    if (alone < 0 || after_first != alone || ahead != alone || current != alone ||
        taken_over != alone)
    {
        fprintf(stderr, "FAIL: a line moved between renderers: %d %d %d %d %d\n",
                alone, after_first, ahead, current, taken_over);
        failed = 1;
    }
    ass_free_track(track);
    ass_renderer_done(r[0]);
    ass_renderer_done(r[1]);
    return failed;
}

int main(void)
{
    ASS_Library *lib = ass_library_init();
    ass_set_message_cb(lib, quiet, NULL);
    ASS_Renderer *r = ass_renderer_init(lib);
    ass_set_threads(r, 2);
    ass_set_frame_size(r, 1280, 720);
    ass_set_fonts(r, NULL, "sans-serif", ASS_FONTPROVIDER_AUTODETECT, NULL, 1);
    ASS_Track *t = ass_read_memory(lib, (char *)script, sizeof(script) - 1, NULL);
    if (!t) {
        fprintf(stderr, "FAIL: the script did not parse\n");
        return 1;
    }

    int failed = 0;
    for (int i = 0; i < 4; i++) {
        int changed = -1;
        ASS_Image *img = ass_render_frame(r, t, 1000 + i * 40, &changed);
        int images = 0;
        for (ASS_Image *c = img; c; c = c->next)
            images++;
        printf("render %d: changed=%d images=%d\n", i, changed, images);
        if (i == 0 && images < 4) {
            fprintf(stderr, "FAIL: %d images; are fonts available?\n", images);
            failed = 1;
        }
        if (i == 0 && changed != 2) {
            fprintf(stderr, "FAIL: the first render must report changed content\n");
            failed = 1;
        }
        if (i > 0 && changed != 0) {
            fprintf(stderr, "FAIL: render %d of an unchanged frame reported %d\n", i, changed);
            failed = 1;
        }
    }

    uint64_t overlap = frame_hash(ass_render_frame(r, t, 1160, NULL));

    // The old renderer owns the long-lived box/blur events; the warm renderer
    // first sees the clip/drawing events in their overlapping final second.
    // Unlike a blank old frame, this forces release of live owned-buffer
    // snapshots while preserving the warm renderer's independently owned ones.
    for (int i = 0; i < t->n_events; i++) {
        t->events[i].Start = i < 2 ? 0 : 2000;
        t->events[i].Duration = 3000 - t->events[i].Start;
    }
    ass_render_frame(r, t, 0, NULL);
    ASS_Image *old_frame = ass_render_frame(r, t, 40, NULL);
    ass_frame_ref(old_frame);
    uint64_t early = frame_hash(old_frame);
    if (!old_frame || early == overlap) {
        fprintf(stderr, "FAIL: the early and overlapping cues must have distinct pixels\n");
        failed = 1;
    }
    ASS_Renderer *warm = ass_renderer_init(lib);
    ass_set_threads(warm, 2);
    ass_set_frame_size(warm, 1280, 720);
    ass_set_fonts(warm, NULL, "sans-serif", ASS_FONTPROVIDER_AUTODETECT, NULL, 1);
    ASS_Image *warm_frame = ass_render_frame(warm, t, 2001, NULL);
    ass_frame_ref(warm_frame);
    failed |= check_retained(warm_frame, overlap, "prefetched overlap");
    failed |= check_frame(r, t, 80, early, 0, "old owner before release");
    failed |= check_frame(r, t, 120, early, 0, "old owner before release");

    ass_renderer_clear_layout_cache(r);
    failed |= check_retained(old_frame, early, "old owner after release");
    failed |= check_retained(warm_frame, overlap, "warm owner after old release");
    // Reacquiring formerly foreign snapshots can change bitmap identities on
    // this first render; the next static frame must be unchanged.
    failed |= check_frame(warm, t, 2042, overlap, -1, "forward handoff");
    failed |= check_frame(warm, t, 2082, overlap, 0, "forward handoff repeat");
    ass_renderer_clear_layout_cache(r);
    failed |= check_frame(warm, t, 2122, overlap, 0, "released owner stays detached");

    // Hand the same live track back without destroying either renderer.
    ass_renderer_clear_layout_cache(warm);
    failed |= check_retained(warm_frame, overlap, "warm owner after release");
    failed |= check_frame(r, t, 2162, overlap, 2, "reverse handoff");
    failed |= check_frame(r, t, 2202, overlap, 0, "reverse handoff repeat");
    failed |= check_retained(old_frame, early, "old owner after reuse");

    ASS_Renderer *renderers[] = {r, warm};
    for (size_t i = 0; i < sizeof(renderers) / sizeof(renderers[0]); i++) {
        int changed = -1;
        if (ass_render_frame(renderers[i], t, 3001, &changed) || changed == 0) {
            fprintf(stderr, "FAIL: renderer %zu did not signal cue clearing\n", i);
            failed = 1;
        }
        changed = -1;
        if (ass_render_frame(renderers[i], t, 3041, &changed) || changed != 0) {
            fprintf(stderr, "FAIL: renderer %zu did not keep the cleared frame unchanged\n", i);
            failed = 1;
        }
    }
    failed |= check_frame(r, t, 0, early, 2, "old renderer replay after clearing");
    failed |= check_frame(r, t, 40, early, 0, "old renderer replay repeat");
    failed |= check_retained(old_frame, early, "old owner after cue clearing and replay");
    failed |= check_retained(warm_frame, overlap, "warm owner after cue clearing and replay");

    // The drawing pins a raw glyph bitmap, not a composite. Its retained
    // pixels must survive destruction of the renderer's bitmap cache.
    ass_set_frame_size(warm, 640, 360);
    failed |= check_retained(warm_frame, overlap, "warm frame after resize");
    ass_frame_unref(old_frame);
    ass_frame_unref(warm_frame);

    ass_free_track(t);
    failed |= check_animation(lib, r);
    failed |= check_shared_placement(lib);
    ass_renderer_done(r);
    ass_renderer_done(warm);
    ass_library_done(lib);
    if (failed)
        return 1;
    printf("PASS: libass preserves pixels across animation boundaries, seeks and renderer handoffs\n");
    return 0;
}
