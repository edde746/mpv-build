// Exercise the production request dispatcher with immutable subtitle snapshots.
// Rendering, clocks and locks are synchronous host seams; selection, slot
// ownership, queueing, release publication and invalidation are extracted
// verbatim from the shared render-ahead pipeline (video/out/osd_ahead.c).
#include <assert.h>
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "mediacodec_osd_core.inc"

#define MP_VERBOSE(vo, ...) ((void)(vo), (void)fprintf(stderr, __VA_ARGS__))

struct osd_ahead_stats { unsigned stale, coalesced; };
struct osd_ahead {
    struct osd_prefetch prefetch;
    struct osd_spec spec;
    struct osd_result_queue results;
    struct osd_release releases[OSD_RELEASE_HISTORY];
    int release_next, present_slot;
    uint64_t release_seq, epoch;
    bool terminate, present_failed, requested, repeat_unchanged;
    struct osd_request request;
    uint64_t served_seq, served_epoch;
    bool served_waiter;
    uint64_t settled_id, settled_epoch;
    bool posted_content;
    struct osd_ahead_stats stats;
    struct osd_slot slots[OSD_SLOTS];
    int lock, wakeup;
    struct {
        void *ctx;
        void (*result_posted)(void *ctx);
    } cb;
};
#define MAX_OSD_PARTS 5
struct sub_bitmaps { int render_index, change_id; };
struct sub_bitmap_list {
    int64_t change_id;
    struct sub_bitmaps **items;
    int num_items;
};
struct osd_render_state {
    bool force_full, rendered;
    int64_t posted_change_id;
    int posted_slot;
    struct osd_request last;
    int posted_ids[MAX_OSD_PARTS];
    int64_t last_change_id;
};
struct priv {
    struct osd_ahead osd; // first: the render seam recovers priv from it
    double osd_pts;
    bool long_sign;
    bool no_canvas; // the render pass finds no canvas and renders nothing
    // Host-only state: one renderer survives all requests, like the worker.
    struct osd_render_state renderer;
    void (*after_render)(struct priv *p);
};

static void mp_mutex_lock(int *lock) { (void)lock; }
static void mp_mutex_unlock(int *lock) { (void)lock; }
static void mp_cond_broadcast(int *cond) { (void)cond; }
static int64_t mp_time_ns(void) { return 0; }

// Observable snapshots for an ended sign, a blank gap, and a later dialogue.
// The render seam is a cue timeline, not an echo of the request timestamp.
#define ITEMS(...) .items = (struct sub_bitmaps *[]){__VA_ARGS__}
static struct sub_bitmaps sign_item = {.render_index = 0, .change_id = 2};
static struct sub_bitmaps dialogue_item = {.render_index = 1, .change_id = 3};
static struct sub_bitmap_list blank = {.change_id = 1};
static struct sub_bitmap_list sign = {.change_id = 2, .num_items = 1, ITEMS(&sign_item)};
static struct sub_bitmap_list dialogue =
    {.change_id = 3, .num_items = 1, ITEMS(&dialogue_item)};
static struct sub_bitmap_list sign_and_dialogue =
    {.change_id = 4, .num_items = 2, ITEMS(&sign_item, &dialogue_item)};
static bool osd_render_pass(struct osd_ahead *s, struct osd_render_state *rs,
                            double pts, int slot)
{
    struct priv *p = (struct priv *)s;
    rs->rendered = !p->no_canvas;
    if (p->no_canvas)
        return false;
    struct sub_bitmap_list *image = &blank;
    double sign_end = p->long_sign ? 11.0 : 10.04;
    if (pts >= 10.0 && pts < sign_end)
        image = &sign;
    if (pts >= 10.08 && pts < 11.0)
        image = image == &sign ? &sign_and_dialogue : &dialogue;
    bool changed = rs->force_full || image->change_id != rs->posted_change_id;
    if (changed)
        p->osd.slots[slot].sbs = image;
    if (p->after_render) {
        void (*hook)(struct priv *) = p->after_render;
        p->after_render = NULL;
        hook(p);
    }
    return changed;
}

#include "mediacodec_osd_request.inc"

static void invalidate(struct priv *p)
{
    osd_ahead_invalidate(&p->osd, p->osd_pts);
}

static void check(bool condition, const char *message)
{
    if (!condition) {
        fprintf(stderr, "FAIL: %s\n", message);
        exit(1);
    }
}

static struct priv warmed(void)
{
    struct priv p = {
        .osd = {.epoch = 7, .present_slot = 0, .slots = {{.sbs = &blank}, {.sbs = &sign}}},
    };
    osd_prefetch_store(&p.osd.prefetch, 10.0, 1, 7, 1, 0.01);
    return p;
}

static void service_pending(struct priv *p)
{
    // This seam does not simulate worker backpressure: never invoke the
    // production service outside the worker's capacity precondition.
    check(p->osd.requested && p->osd.results.count < OSD_RESULT_CAPACITY,
          "service requires a pending request and reserved queue capacity");
    struct osd_request req = p->osd.request;
    p->osd.requested = false;
    osd_service_request(&p->osd, &p->renderer, req);
}

static void request(struct priv *p, double pts, uint64_t seq, bool full)
{
    osd_ahead_file_request(&p->osd, (struct osd_request){
        .pts = pts, .delta = 1001.0 / 24000.0, .seq = seq,
        .epoch = p->osd.epoch, .full = full,
    });
    service_pending(p);
}

// A request from a VO that knows the OSD cannot change between frames (no
// subtitle track, nothing new on the OSD): it carries that state's id.
static void static_request(struct priv *p, double pts, uint64_t seq, uint64_t id)
{
    osd_ahead_file_request(&p->osd, (struct osd_request){
        .pts = pts, .delta = 1001.0 / 24000.0, .seq = seq,
        .epoch = p->osd.epoch, .static_id = id,
    });
    service_pending(p);
}

static struct sub_bitmap_list *head_image(struct priv *p)
{
    struct osd_result *r = osd_result_head(&p->osd.results);
    check(r != NULL, "request produces an image, including blank clears");
    return p->osd.slots[r->slot].sbs;
}

// Host flip seam: supply timestamps, retain the bounded history, and invoke
// the production publication. No MediaCodec or presenter thread runs.
static struct osd_release publish(struct priv *p, uint64_t seq)
{
    struct osd_release release = {
        .seq = seq, .timestamp = 1000000000 + (int64_t)seq * 40000000,
        .vsync = 1010000000 + (int64_t)seq * 40000000, .period = 16666667,
    };
    osd_ahead_publish_release(&p->osd, release);
    return release;
}

static struct osd_result take(struct priv *p, struct sub_bitmap_list *image,
                               struct osd_release release)
{
    struct osd_result *head = osd_result_head(&p->osd.results);
    check(head && (!head->seq || head->release.seq == head->seq),
          "consume only a pose with its own published release");
    struct osd_result r = osd_result_pop(&p->osd.results);
    p->osd.present_slot = r.slot;
    check(p->osd.slots[r.slot].sbs == image,
          "consume the expected pixel state in FIFO order");
    check(r.seq == release.seq && r.release.seq == release.seq &&
          r.release.timestamp == release.timestamp &&
          r.release.vsync == release.vsync && r.release.period == release.period,
          "each consumed pose retains its exact video release");
    return r;
}

static void test_warmed_images_require_timestamp_validation(void)
{
    struct priv p = warmed();
    request(&p, 10.06, 42, false);
    check(head_image(&p) == &blank,
          "an expired prefetched sign must not replace the blank gap");

    p = warmed();
    request(&p, 10.125, 42, false);
    check(head_image(&p) == &dialogue,
          "a newer cue must not be replaced by the old prefetched sign");

    p = warmed();
    p.long_sign = true;
    request(&p, 10.125, 42, false);
    check(head_image(&p) == &sign_and_dialogue,
          "a static prefetched sign must not hide an overlapping dialogue cue");

    p = warmed();
    request(&p, 9.999, 42, false);
    check(head_image(&p) == &blank, "the sign must not appear before its start");
    check(p.osd.prefetch.valid, "the future image stays available for GPU warming");

    p = warmed();
    p.osd.slots[2].sbs = &dialogue;
    osd_spec_store(&p.osd.spec, 10.125, 7, 2);
    request(&p, 10.125, 42, false);
    check(head_image(&p) == &dialogue,
          "a matching next-frame image wins over an older event image");

    p = warmed();
    p.osd.slots[2].sbs = &sign;
    osd_spec_store(&p.osd.spec, 10.125, 7, 2);
    p.osd_pts = 10.125;
    invalidate(&p);
    service_pending(&p);
    check(head_image(&p) == &dialogue,
          "a seek invalidates both prepared images");

    p = warmed();
    p.osd.slots[2].sbs = &sign;
    osd_spec_store(&p.osd.spec, 10.125, 7, 2);
    request(&p, 10.125, 42, true);
    check(head_image(&p) == &dialogue,
          "a full repaint cannot reuse either prepared image");
}

static void test_three_pixel_states_survive_a_busy_presenter(void)
{
    struct priv p = warmed();
    struct osd_release a_release = publish(&p, 101); // flip before enqueue
    request(&p, 10.02, 101, false);
    struct osd_result a = take(&p, &sign, a_release);

    request(&p, 10.06, 102, false); // B: the sign must clear
    request(&p, 10.125, 103, false); // C: a different cue appears
    check(p.osd.slots[a.slot].sbs == &sign,
          "rendering B and C cannot overwrite the presenter's held A");
    check(head_image(&p) == &blank,
          "C must not replace B while the presenter is holding A");
    check(osd_result_head(&p.osd.results)->release.seq == 0,
          "an unflipped pose must not inherit an unrelated earlier release");
    struct osd_release b_release = publish(&p, 102); // flip after enqueue
    struct osd_release c_release = publish(&p, 103);

    // Both pending poses must retain their releases after flip history wraps.
    for (uint64_t seq = 104; seq <= 103 + OSD_RELEASE_HISTORY; seq++)
        publish(&p, seq);
    check(osd_find_release(&p.osd, 102).seq == 0 && osd_find_release(&p.osd, 103).seq == 0,
          "the scenario has evicted both pending releases from history");
    take(&p, &blank, b_release);
    take(&p, &dialogue, c_release);
    check(!osd_result_head(&p.osd.results), "all three changed states were consumed");

    request(&p, 10.125, 200, false);
    check(!osd_result_head(&p.osd.results),
          "an unchanged cue needs no duplicate presentation after the queue drains");
}

static void test_cancelled_clear_is_not_suppressed_by_render_history(void)
{
    struct priv p = warmed();
    struct osd_release release = publish(&p, 101);
    request(&p, 10.02, 101, false);
    take(&p, &sign, release);
    request(&p, 10.06, 102, false); // accepted blank, not yet visible
    check(head_image(&p) == &blank, "a clear is waiting behind the visible sign");

    // A forced same-PTS repaint must not inherit the pending pinned request.
    struct osd_request old = {
        .pts = 10.06, .seq = 103, .epoch = p.osd.epoch,
    };
    osd_ahead_file_request(&p.osd, old);
    osd_ahead_file_request(&p.osd, (struct osd_request){
        .pts = old.pts, .epoch = old.epoch,
    });
    check(p.osd.request.seq == old.seq && p.osd.epoch == old.epoch &&
          head_image(&p) == &blank,
          "an ordinary same-PTS redraw preserves the pending frame's timeline");
    p.osd_pts = 10.06;
    invalidate(&p);
    check(!osd_result_head(&p.osd.results), "invalidation discards accepted old poses");
    check(p.osd.request.seq == 0 && p.osd.request.epoch != old.epoch,
          "forced repaint cancels the old timeline even at the pending frame's PTS");

    // The renderer still remembers the accepted blank. The repaint must clear
    // the visible sign anyway, without another stale request forcing it first.
    service_pending(&p);
    take(&p, &blank, (struct osd_release){0});
}

static void test_render_finishing_after_cancellation_can_still_clear(void)
{
    struct priv p = warmed();
    struct osd_release release = publish(&p, 101);
    request(&p, 10.02, 101, false);
    take(&p, &sign, release);
    p.osd_pts = 10.06;
    p.after_render = invalidate;
    request(&p, 10.06, 102, false);
    check(!osd_result_head(&p.osd.results),
          "render completion after an epoch barrier must be rejected");
    service_pending(&p);
    take(&p, &blank, (struct osd_release){0});
}

static void test_expired_release_does_not_authorize_or_suppress_a_clear(void)
{
    struct priv p = warmed();
    struct osd_release release = publish(&p, 101);
    request(&p, 10.02, 101, false);
    take(&p, &sign, release);
    for (uint64_t seq = 102; seq <= 102 + OSD_RELEASE_HISTORY; seq++)
        publish(&p, seq);
    request(&p, 10.06, 102, false);
    check(!osd_result_head(&p.osd.results),
          "a late render without its retained release cannot be presented");
    request(&p, 10.06, 200, false);
    take(&p, &blank, publish(&p, 200));
}

// The helpers for a presenter on the video thread (vo_avfoundation): it
// learns when its frame's request is done even when the OSD did not change,
// and draws only the newest flipped result.
static void test_flip_thread_presenter_takes_the_newest_flipped_result(void)
{
    struct priv p = warmed();
    request(&p, 10.02, 101, false); // sign
    check(p.osd.served_seq == 101 && p.osd.served_epoch == 7,
          "a request that posts is served");
    request(&p, 10.06, 102, false); // blank
    request(&p, 10.07, 103, false); // still blank: nothing to post
    check(p.osd.served_seq == 103 && p.osd.results.count == 2,
          "an unchanged OSD posts nothing but its request is still served");
    request(&p, 10.125, 104, false); // dialogue, not flipped yet
    publish(&p, 101);
    publish(&p, 102);
    publish(&p, 103);

    int dropped = -1;
    struct osd_result r = osd_ahead_take_newest(&p.osd, &dropped);
    check(r.seq == 102 && dropped == 1 && p.osd.slots[r.slot].sbs == &blank,
          "the newest flipped result wins over an older ready one");
    check(p.osd.present_slot == r.slot, "the taken slot is the one on screen");
    check(osd_result_head(&p.osd.results) && osd_result_head(&p.osd.results)->seq == 104,
          "a result whose frame is not flipped yet stays queued");

    r = osd_ahead_take_newest(&p.osd, &dropped);
    check(r.slot == -1 && dropped == 0, "nothing more is ready before the flip");
    publish(&p, 104);
    r = osd_ahead_take_newest(&p.osd, &dropped);
    check(r.seq == 104 && p.osd.slots[r.slot].sbs == &dialogue,
          "the flipped dialogue is taken");
}

static int posted_notifications;
static void count_posted(void *ctx)
{
    (void)ctx;
    posted_notifications++;
}

// A presenter that runs only on frames (vo_avfoundation while paused) learns
// of every queued result and of nothing else: a render with nothing new, or
// one a repaint cancelled, must not wake it.
static void test_queued_results_notify_the_presenter(void)
{
    struct priv p = warmed();
    p.osd.cb.result_posted = count_posted;
    posted_notifications = 0;
    request(&p, 10.02, 101, false); // sign
    check(posted_notifications == 1, "a queued result notifies");
    request(&p, 10.03, 102, false); // the same sign
    check(posted_notifications == 1, "an unchanged OSD does not notify");
    p.osd_pts = 10.06;
    p.after_render = invalidate;
    request(&p, 10.06, 103, false); // cancelled while rendering
    check(posted_notifications == 1, "a result the epoch rejected does not notify");
    service_pending(&p); // the repaint
    check(posted_notifications == 2, "the repaint's result notifies");
    p.osd.slots[2].sbs = &dialogue;
    osd_spec_store(&p.osd.spec, 10.125, p.osd.epoch, 2);
    request(&p, 10.125, 104, false);
    check(p.osd.results.count == 2 && posted_notifications == 3,
          "a pre-rendered result served from its slot notifies");
}

// A plane delayed against its video is presented on every frame: a pinned
// request whose OSD did not change posts the pixels on screen again, from
// their own slot, with its own frame's release.
static void test_delayed_plane_repeats_the_slot_on_screen(void)
{
    struct priv p = warmed();
    p.osd.repeat_unchanged = true;
    request(&p, 10.02, 101, false); // sign
    request(&p, 10.03, 102, false); // the same sign, its result still queued
    struct osd_result *head = osd_result_head(&p.osd.results);
    check(p.osd.results.count == 2 &&
          p.osd.results.entries[(p.osd.results.first + 1) % OSD_RESULT_CAPACITY].slot == head->slot,
          "an unchanged frame repeats the queued slot");
    struct osd_result a = take(&p, &sign, publish(&p, 101));
    struct osd_result b = take(&p, &sign, publish(&p, 102));
    check(a.slot == b.slot, "each frame presents the same pixels from the same slot");

    osd_spec_store(&p.osd.spec, 10.035, p.osd.epoch, -1); // pre-render: unchanged
    request(&p, 10.035, 103, false);
    check(p.osd.results.count == 1 && osd_result_head(&p.osd.results)->slot == b.slot,
          "a pre-render that found nothing new repeats the slot on screen");
    take(&p, &sign, publish(&p, 103));

    request(&p, 10.06, 104, false); // blank, accepted but not yet shown
    p.osd_pts = 10.06;
    invalidate(&p); // discards it and files a full repaint
    p.no_canvas = true;
    service_pending(&p);
    request(&p, 10.07, 105, false);
    check(!osd_result_head(&p.osd.results),
          "a forced render that could not run repeats no discarded slot");
    p.no_canvas = false;
    request(&p, 10.08, 106, false);
    take(&p, &dialogue, publish(&p, 106));

    p.osd.repeat_unchanged = false;
    request(&p, 10.09, 107, false);
    check(!osd_result_head(&p.osd.results), "without the delay an unchanged OSD posts nothing");
}

// A static OSD is settled, and the VO stops filing requests for it, only
// once a render made for a request with its id is queued or on screen.
static void test_a_static_osd_settles_on_a_render_made_for_it(void)
{
    struct priv p = warmed();
    check(!osd_ahead_is_settled(&p.osd, 5), "nothing is settled before a render");
    static_request(&p, 9.0, 101, 5);
    check(head_image(&p) == &blank, "the first render of a static OSD is posted");
    check(osd_ahead_is_settled(&p.osd, 5), "a render made for the id settles it");
    check(!osd_ahead_is_settled(&p.osd, 6), "another id is another render");
    check(!osd_ahead_is_settled(&p.osd, 0), "an OSD that may change is never settled");
    take(&p, &blank, publish(&p, 101));

    static_request(&p, 9.04, 102, 5);
    check(!osd_result_head(&p.osd.results) && osd_ahead_is_settled(&p.osd, 5),
          "an unchanged render keeps it settled and posts nothing");

    osd_ahead_file_request(&p.osd, (struct osd_request){
        .pts = 9.08, .seq = 103, .epoch = p.osd.epoch, .static_id = 5,
    });
    check(!osd_ahead_is_settled(&p.osd, 5), "a pending request is not skipped past");
    service_pending(&p);
    check(osd_ahead_is_settled(&p.osd, 5), "served, it is settled again");

    // A request without the id (subtitles came on) ends it.
    request(&p, 9.12, 104, false);
    check(!osd_ahead_is_settled(&p.osd, 5), "a render that was not for the id unsettles it");

    // A pre-render may be older than the change the id stands for.
    osd_spec_store(&p.osd.spec, 9.16, p.osd.epoch, -1);
    static_request(&p, 9.16, 105, 6);
    check(!osd_ahead_is_settled(&p.osd, 6), "a pre-render does not settle a static OSD");
    static_request(&p, 9.2, 106, 6);
    check(osd_ahead_is_settled(&p.osd, 6), "the render on demand after it does");

    // A repaint replaces the timeline: what was settled belongs to the old one.
    p.osd_pts = 9.2;
    invalidate(&p);
    check(!osd_ahead_is_settled(&p.osd, 6), "an invalidation unsettles it");
    service_pending(&p);
    check(!osd_ahead_is_settled(&p.osd, 6), "the repaint carries no id");
    take(&p, &blank, (struct osd_release){0});
    static_request(&p, 9.24, 107, 6);
    check(osd_ahead_is_settled(&p.osd, 6), "the next frame's render settles the new timeline");

    // No canvas, no render: nothing is known about what the screen shows.
    p.no_canvas = true;
    static_request(&p, 9.28, 108, 7);
    check(!osd_ahead_is_settled(&p.osd, 7), "a render that could not run settles nothing");
    p.no_canvas = false;
    static_request(&p, 9.32, 109, 7);
    check(osd_ahead_is_settled(&p.osd, 7), "the first one that runs does");

    // A changed result that could not be queued leaves a repaint owed.
    for (uint64_t seq = 110; seq <= 110 + OSD_RELEASE_HISTORY; seq++)
        publish(&p, seq);
    static_request(&p, 10.02, 110, 8); // the sign, its release long gone
    check(!osd_result_head(&p.osd.results) && !osd_ahead_is_settled(&p.osd, 8),
          "a result that was not queued settles nothing");
    static_request(&p, 10.02, 200, 8);
    check(head_image(&p) == &sign && osd_ahead_is_settled(&p.osd, 8),
          "the render that is queued does");

    // A render the epoch moved under is rejected, and so is its settling.
    take(&p, &sign, publish(&p, 200));
    p.osd_pts = 10.03;
    p.after_render = invalidate;
    static_request(&p, 10.06, 201, 9);
    check(!osd_ahead_is_settled(&p.osd, 9), "a render cancelled in flight settles nothing");
}

// A delayed plane is presented on every frame because its isolated updates
// make the video judder: it settles only as long as it never showed anything.
static void test_a_delayed_plane_settles_only_while_it_was_always_empty(void)
{
    struct priv p = warmed();
    p.osd.repeat_unchanged = true;
    static_request(&p, 9.0, 101, 5);
    take(&p, &blank, publish(&p, 101));
    check(osd_ahead_is_settled(&p.osd, 5), "an empty delayed plane settles");

    static_request(&p, 10.02, 102, 6); // the sign
    take(&p, &sign, publish(&p, 102));
    check(!osd_ahead_is_settled(&p.osd, 6), "one that shows something does not");
    static_request(&p, 10.03, 103, 6);
    take(&p, &sign, publish(&p, 103));
    static_request(&p, 10.06, 104, 7); // cleared
    take(&p, &blank, publish(&p, 104));
    check(!osd_ahead_is_settled(&p.osd, 7), "nor does it once cleared");
    static_request(&p, 10.07, 105, 7);
    take(&p, &blank, publish(&p, 105)); // it stays presented on every frame

    p.osd.repeat_unchanged = false;
    static_request(&p, 10.075, 106, 7);
    check(osd_ahead_is_settled(&p.osd, 7), "without the delay it settles as any other");
}

// Two subtitle tracks whose ids move in opposite directions: the dedup gives
// one a kept image's older id while the other has a new image. Their sum is
// what it was, the frame is not.
static void test_a_list_repeats_the_last_result_only_item_by_item(void)
{
    struct priv p = {.osd = {.epoch = 7, .present_slot = -1}};
    struct osd_render_state *rs = &p.renderer;
    struct sub_bitmaps a = {.render_index = 0, .change_id = 9};
    struct sub_bitmaps b = {.render_index = 1, .change_id = 4};
    struct sub_bitmap_list shown = {.num_items = 2, ITEMS(&a, &b)};
    osd_number_list(rs, &shown);
    check(shown.change_id != 0, "a list always has an id");
    p.osd.slots[0].sbs = &shown;
    check(osd_post_result(&p.osd, rs, 0, &(struct osd_request){.epoch = 7}),
          "the result is queued");

    struct sub_bitmap_list again = {.num_items = 2, ITEMS(&a, &b)};
    osd_number_list(rs, &again);
    check(again.change_id == shown.change_id, "the same items repeat the result's id");

    struct sub_bitmaps a_back = {.render_index = 0, .change_id = 7};
    struct sub_bitmaps b_new = {.render_index = 1, .change_id = 6};
    struct sub_bitmap_list crossed = {.num_items = 2, ITEMS(&a_back, &b_new)};
    osd_number_list(rs, &crossed);
    check(crossed.change_id != shown.change_id,
          "ids that cross with the same sum are a changed frame");

    struct sub_bitmap_list one = {.num_items = 1, ITEMS(&a)};
    osd_number_list(rs, &one);
    check(one.change_id != shown.change_id && one.change_id != crossed.change_id,
          "an object that went away is a changed frame, with an id of its own");
}

int main(void)
{
    test_a_list_repeats_the_last_result_only_item_by_item();
    test_flip_thread_presenter_takes_the_newest_flipped_result();
    test_warmed_images_require_timestamp_validation();
    test_three_pixel_states_survive_a_busy_presenter();
    test_cancelled_clear_is_not_suppressed_by_render_history();
    test_render_finishing_after_cancellation_can_still_clear();
    test_expired_release_does_not_authorize_or_suppress_a_clear();
    test_queued_results_notify_the_presenter();
    test_delayed_plane_repeats_the_slot_on_screen();
    test_a_static_osd_settles_on_a_render_made_for_it();
    test_a_delayed_plane_settles_only_while_it_was_always_empty();
    printf("mediacodec osd requests: all content scenarios passed\n");
    return 0;
}
