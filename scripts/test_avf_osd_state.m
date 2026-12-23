// What vo_avfoundation puts on its OSD layer when its options change or the
// layers are flushed (see test_avf_osd_state.sh). The render thread posts a
// list only when it changes, so a line that ends just after the canvas was
// forgotten must still be cleared, a subtitle that waits for a frame the layer
// takes must outlive a recovery of the layers, and a paused frame must be drawn
// again for picture in picture.

#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

#import <Foundation/Foundation.h>

#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define MP_TIME_MS_TO_NS(ms) ((int64_t)(ms) * 1000000)
#define MP_VERBOSE(vo, ...) ((void)(vo))
#define MP_WARN(vo, ...) ((void)(vo), (void)sizeof(printf(__VA_ARGS__)))
#define MSGL_V 1
#define dispatch_main_sync_safe(block) (block)()
#define CMTimebaseGetTime(tb) (*(tb))
#define CMTimebaseGetRate(tb) ((double)*(tb))
#define cm_time_to_ns(t) ((int64_t)(t))

typedef struct { int dummy; } *CVPixelBufferRef;

// The layers and their renderers; none is ever drawn to.
typedef NSObject AVSampleBufferDisplayLayer;
typedef enum { AVQueuedSampleBufferRenderingStatusUnknown }
    AVQueuedSampleBufferRenderingStatus;
#define sample_buffer_renderer_status(l) ((void)(l), AVQueuedSampleBufferRenderingStatusUnknown)
#define sample_buffer_renderer_requires_flush(l) ((void)(l), false)
#define sample_buffer_renderer_is_ready(l) ((void)(l), true)
#define sample_buffer_renderer_flush(l) ((void)(l))
#define current_media_time_ns(p) ((void)(p), (int64_t)0)

struct sub_bitmaps { int num_parts; };

struct sub_bitmap_list {
    int64_t change_id;
    int num_items;
    struct sub_bitmaps **items;
};

struct opts {
    bool pip_composite_osd, osd_video_res;
    int queue_slack_ms;
};

struct priv {
    struct opts *opts;
    void *opts_cache;
    struct opts next_opts;
    CVPixelBufferRef cachedSubtitleBuffer;
    bool has_subtitle, osd_needs_enqueue, osd_layer_dirty, ahead_canvas_valid;
    int64_t osd_change_id;
    int osd_w, osd_h;
    int subtitle_x0, subtitle_y0, subtitle_x1, subtitle_y1;
    double ahead_last_pts;
    AVSampleBufferDisplayLayer *displayLayer, *osdLayer;
    int *timebase;
    int64_t last_display_recovery_ns, last_not_ready_drop_ns, last_video_enqueue_ns;
    int not_ready_drop_count;
    bool timebase_anchor_valid;
    struct {
        int64_t empty, skipped, renders, total_ns, max_ns, bounds_ns, last_spike_ns;
    } perf;
};

struct vo {
    struct priv *priv;
    void *log;
    bool want_redraw;
};

static void CVPixelBufferRelease(CVPixelBufferRef buf) { free(buf); }
static int64_t mp_time_ns(void) { return 0; }
static bool mp_msg_test(void *log, int level) { return !log && level < 0; }
static void ahead_invalidate(struct priv *p, double pts) { p->ahead_last_pts = pts; }
static void reset_subtitle_bounds(struct priv *p) { p->subtitle_x0 = 0; }
static void sync_osd_layer_frame(struct vo *vo) { (void)vo; }
static void vo_set_queue_slack(struct vo *vo, int64_t ns) { (void)vo; (void)ns; }

static void extend_subtitle_bounds(struct priv *p, struct sub_bitmaps *item)
{
    p->subtitle_x1 = item->num_parts;
}

static bool should_use_inline_osd_layer(struct priv *p)
{
    return !p->opts->pip_composite_osd;
}

static CVPixelBufferRef render_subtitle_list_pixel_buffer(struct vo *vo,
                                                          struct sub_bitmap_list *list)
{
    (void)vo; (void)list;
    return calloc(1, sizeof(int));
}

static bool m_config_cache_update(void *cache)
{
    struct priv *p = cache;
    *p->opts = p->next_opts;
    return true;
}

// As the VO does it: an inline layer that got a sample gets a clear one.
static void clear_osd_layer(struct vo *vo)
{
    struct priv *p = vo->priv;
    if (p->osd_layer_dirty)
        p->osd_needs_enqueue = true;
}

#include "avf_osd_state.inc"

// The next frame's sample for the OSD layer: 1 a subtitle, 0 a clear, -1 none.
static int enqueue(struct priv *p)
{
    if (!p->osd_needs_enqueue)
        return -1;
    p->osd_needs_enqueue = false;
    p->osd_layer_dirty = true;
    return p->has_subtitle && p->cachedSubtitleBuffer;
}

int main(void)
{
    struct opts opts = {0};
    struct priv p = {.opts = &opts, .ahead_canvas_valid = true};
    p.displayLayer = [NSObject new];
    p.osdLayer = [NSObject new];
    struct vo vo = {.priv = &p};
    p.opts_cache = &p;
    struct sub_bitmaps part = {1}, *items[] = {&part};
    struct sub_bitmap_list line = {.change_id = 7, .num_items = 1, .items = items};
    struct sub_bitmap_list none = {.change_id = 8};

    present_osd_list(&vo, &line);
    assert(enqueue(&p) == 1);
    present_osd_list(&vo, &line);
    assert(enqueue(&p) == -1);
    present_osd_list(&vo, &none);
    assert(enqueue(&p) == 0);
    present_osd_list(&vo, &none);
    assert(enqueue(&p) == -1);

    // The canvas is forgotten (a VO option or panscan changed) and the line
    // ends before another frame drew it.
    present_osd_list(&vo, &line);
    assert(enqueue(&p) == 1);
    clear_subtitle_cache(&p);
    present_osd_list(&vo, &none);
    if (enqueue(&p) != 0) {
        puts("a line that ended after an option change stays on the layer");
        return 1;
    }

    // A line that goes on is drawn again.
    present_osd_list(&vo, &line);
    assert(enqueue(&p) == 1);
    clear_subtitle_cache(&p);
    present_osd_list(&vo, &line);
    assert(enqueue(&p) == 1);

    // The layer takes no frame, the line waits for one, and the layers are
    // flushed. The same after the line, for its clear.
    present_osd_list(&vo, &none);
    assert(enqueue(&p) == 0);
    present_osd_list(&vo, &line);
    recover_display_layer(&vo, "test", true);
    if (enqueue(&p) != 1) {
        puts("a line that waited for its frame is lost with a recovery");
        return 1;
    }
    present_osd_list(&vo, &none);
    recover_display_layer(&vo, "test", true);
    if (enqueue(&p) != 0) {
        puts("the end of a line that waited for its frame is lost with a recovery");
        return 1;
    }
    present_osd_list(&vo, &line);
    assert(enqueue(&p) == 1);

    // Picture in picture starts while paused: the frame is asked for again, and
    // the canvas of the layer is not drawn into it.
    p.next_opts.pip_composite_osd = true;
    update_avfoundation_options(&vo);
    if (!vo.want_redraw || p.ahead_canvas_valid) {
        puts("a paused frame is not drawn again for picture in picture");
        return 1;
    }

    // Nothing changed: no redraw.
    vo.want_redraw = false;
    update_avfoundation_options(&vo);
    assert(!vo.want_redraw);

    clear_subtitle_cache(&p);
    [p.displayLayer release];
    [p.osdLayer release];
    puts("avf osd state: OK");
    return 0;
}
