// Production MediaCodec cadence, VO admission and draw/flip regressions.
// The shell harness extracts the authoritative patch's implementations.
// Android/codec/OSD side effects use a deterministic host fixture.
#include <inttypes.h>
#include <limits.h>
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// The timing core holds Choreographer samples to their grid with the shared
// render-ahead pipeline's median (osd_median_ns).
#include "mediacodec_timing_cadence.inc"
#include "mediacodec_timing_core.inc"
#include "mediacodec_stats_core.inc"

#define MS INT64_C(1000000)
#define EPOCH INT64_C(604800000000000)

static void check_equal(int64_t actual, int64_t expected, const char *scenario,
                        int line)
{
    if (actual != expected) {
        fprintf(stderr, "FAIL: %s (line %d): got %" PRId64 ", expected %" PRId64
                        "\n", scenario, line, actual, expected);
        exit(1);
    }
}

#define CHECK_EQ(actual, expected, scenario) \
    check_equal((actual), (expected), (scenario), __LINE__)

static void test_raw_deadline_jitter(void)
{
    struct mediacodec_timing timing = {0};
    const int64_t period = 41708333; // 23.976Hz, matching the reported output.
    for (int i = 0; i < 240; i++) {
        int64_t raw = EPOCH + (100 + i) * period + period / 2 +
                      (i % 2 ? MS : -MS);
        int64_t target = mediacodec_timing_predict(&timing, raw, 1000 + i, period);
        CHECK_EQ(mediacodec_timing_snap(&timing, target, EPOCH, period),
                 EPOCH + (100 + i) * period, "half-vsync raw jitter cadence");
    }
    // Stateless nearest-vsync instead chooses 100, 102, 102, 104, ... here.
}

static void test_sample_phase_jitter(void)
{
    struct mediacodec_timing timing = {0};
    const int64_t period = 16666668;
    for (int i = 0; i < 60; i++) {
        int64_t raw = EPOCH + (100 + i) * period + period / 2;
        int64_t sample = EPOCH + (i % 2 ? -MS : MS);
        int64_t target = mediacodec_timing_predict(&timing, raw, i + 1, period);
        CHECK_EQ(mediacodec_timing_snap(&timing, target, sample, period),
                 sample + (100 + i) * period, "independent sampled-phase jitter");
    }
}

static void test_mixed_refresh_cadence(void)
{
    struct mediacodec_timing timing = {0};
    const int64_t period = 11111112; // 90Hz display, 60fps video.
    for (int i = 0; i < 24; i++) {
        // Alternate ambiguous matches with exact matches. The ambiguous phase
        // crosses the midpoint; clear matches must not erase its preference.
        int64_t jitter = i % 2 ? 0 : (i % 4 ? MS / 2 : -MS / 2);
        int64_t target = EPOCH + 100 * period + period / 2 +
                         i * (period * 3 / 2) + jitter;
        CHECK_EQ(mediacodec_timing_snap(&timing, target, EPOCH, period),
                 EPOCH + (100 + (3 * i + 1) / 2) * period,
                 "60fps/90Hz preserves ambiguity across clear matches");
    }
}

static void test_hysteresis_boundaries(void)
{
    struct mediacodec_timing timing = {0};
    const int64_t period = 16 * MS;
    const int64_t base = EPOCH + 100 * period;
    CHECK_EQ(mediacodec_timing_snap(&timing, base + 8 * MS, EPOCH, period),
             base, "fresh midpoint tie chooses earlier");
    // Difference of neighbor distances is exactly T/4: clear the preference.
    CHECK_EQ(mediacodec_timing_snap(&timing, base + period + 10 * MS,
                                   EPOCH, period),
             base + 2 * period, "quarter-period boundary clears hysteresis");
    CHECK_EQ(mediacodec_timing_snap(&timing, base + 2 * period + 9 * MS,
                                   EPOCH, period),
             base + 3 * period, "new ambiguity can prefer later");
    // Difference is exactly T/2: this clear match must retain the preference.
    CHECK_EQ(mediacodec_timing_snap(&timing, base + 3 * period + 4 * MS,
                                   EPOCH, period),
             base + 3 * period, "half-period boundary keeps preference");
    CHECK_EQ(mediacodec_timing_snap(&timing, base + 4 * period + 7 * MS,
                                   EPOCH, period),
             base + 5 * period, "later preference survives a clear match");
    int64_t raw = base + 5 * period + 7 * MS;
    CHECK_EQ(mediacodec_timing_snap(&timing, raw, EPOCH, 0),
             raw, "unknown display period leaves target unsnapped");
    CHECK_EQ(mediacodec_timing_snap(&timing, raw, EPOCH, period),
             base + 5 * period, "unknown display period discards preference");
}

static void test_raw_clock_drift(void)
{
    struct mediacodec_timing timing = {0};
    const int64_t duration = 40 * MS;
    const int64_t anchor = EPOCH + 100 * duration + duration / 2 - MS;
    for (int i = 0; i < 64; i++) {
        int64_t raw = anchor + i * duration + i * MS;
        // Hold cadence through exactly 20ms, then follow the raw clock at
        // 21ms. Repeat long enough to require three genuine re-anchors.
        CHECK_EQ(mediacodec_timing_predict(&timing, raw, i + 1, duration),
                 raw - (i % 21) * MS, "raw drift never escapes 20ms bound");
    }

    mediacodec_timing_reset(&timing);
    int64_t target = mediacodec_timing_predict(&timing, anchor, 1, duration);
    CHECK_EQ(mediacodec_timing_snap(&timing, target, EPOCH, duration),
             EPOCH + 100 * duration, "prime earlier preference before drift");
    int64_t raw = anchor + 2 * duration + 2 * MS;
    CHECK_EQ(mediacodec_timing_predict(&timing, raw, 2, duration),
             raw, "large clock discontinuity reanchors immediately");
    CHECK_EQ(mediacodec_timing_snap(&timing, raw, EPOCH, duration),
             EPOCH + 103 * duration, "clock reanchor discards hysteresis");
}

static void test_skipped_frame_ids(void)
{
    struct mediacodec_timing timing = {0};
    const int64_t duration = 41708333;
    const int64_t anchor = EPOCH + 100 * duration;
    const uint64_t ids[] = {7, 8, 12, 13, 18};
    for (size_t i = 0; i < sizeof(ids) / sizeof(ids[0]); i++) {
        int64_t ideal = anchor + (int64_t)(ids[i] - ids[0]) * duration;
        int64_t raw = ideal + (i == 0 ? 0 : (i % 2 ? MS : -MS));
        CHECK_EQ(mediacodec_timing_predict(&timing, raw, ids[i], duration),
                 ideal, "dropped frame IDs advance by the full interval");
    }
}

static void test_explicit_reset(void)
{
    struct mediacodec_timing timing = {0};
    const int64_t period = 40 * MS;
    const int64_t base = EPOCH + 100 * period;
    int64_t target = mediacodec_timing_predict(&timing, base + period / 2 - MS,
                                              10, period);
    CHECK_EQ(mediacodec_timing_snap(&timing, target, EPOCH, period),
             base, "prime cadence before seek or untimed reset");
    mediacodec_timing_reset(&timing);
    // A nearby post-reset deadline must be raw even though continuing the old
    // predictor would be within its 20ms allowance. Its snap preference flips.
    int64_t raw = base + period + period / 2 + MS;
    CHECK_EQ(mediacodec_timing_predict(&timing, raw, 11, period),
             raw, "seek or untimed reset discards prediction");
    CHECK_EQ(mediacodec_timing_snap(&timing, raw, EPOCH, period),
             base + 2 * period, "seek or untimed reset discards snap preference");
}

static void test_cadence_boundaries(void)
{
    const int64_t period = 40 * MS;
    const int64_t base = EPOCH + 100 * period;
    const struct {
        double duration;
        uint64_t id;
        bool invalid_duration;
        const char *name;
    } cases[] = {
        {38 * MS, 11, false, "duration change over 1ms reanchors"},
        {-1, 11, true, "unknown duration cannot predict"},
        {0, 11, true, "zero duration cannot predict"},
        {NAN, 11, true, "NaN duration cannot predict"},
        {INFINITY, 11, true, "infinite duration cannot predict"},
        {40 * MS, 10, false, "repeated frame ID cannot advance cadence"},
        {40 * MS, 9, false, "backwards frame ID cannot advance cadence"},
        {40 * MS, 0, false, "unknown frame ID cannot predict"},
    };
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++) {
        struct mediacodec_timing timing = {0};
        int64_t target = mediacodec_timing_predict(
            &timing, base + period / 2 - MS, 10, period);
        CHECK_EQ(mediacodec_timing_snap(&timing, target, EPOCH, period),
                 base, "prime preference before invalid cadence");
        int64_t raw = base + period + period / 2 + MS;
        CHECK_EQ(mediacodec_timing_predict(&timing, raw, cases[i].id,
                                          cases[i].duration),
                 raw, cases[i].name);
        CHECK_EQ(mediacodec_timing_snap(&timing, raw, EPOCH, period),
                 base + 2 * period, cases[i].name);
        if (cases[i].invalid_duration || cases[i].id == 0) {
            raw += period + 3 * MS;
            CHECK_EQ(mediacodec_timing_predict(&timing, raw, cases[i].id + 1,
                                              period),
                     raw, "valid cadence cannot inherit an invalid anchor");
        }
    }

    struct mediacodec_timing timing = {0};
    CHECK_EQ(mediacodec_timing_predict(&timing, base, 1, period), base,
             "first valid frame uses raw deadline");
    CHECK_EQ(mediacodec_timing_predict(&timing, base + period + 3 * MS, 2,
                                      period + MS),
             base + period + MS, "duration change at 1ms retains cadence");
}

#define MAX_AHEAD (500 * MS)

// The vsync a SurfaceView shows a buffer on: the first grid line at or after
// its timestamp (an untimed release has none) that is still after now.
static int64_t presented_vsync(int64_t release, int64_t now, int64_t sample,
                               int64_t period)
{
    int64_t earliest = release > now ? release : now + 1;
    int64_t count = (earliest - sample + period - 1) / period;
    return sample + count * period;
}

// 23.976 fps content on a fixed 2-period queue: a frame is presented on the
// vsync cadence chose no matter how late the VO thread runs, as long as that
// vsync is still ahead, and on the next vsync once it is not. A release that
// has already passed is still that vsync minus 80% of a period, never the
// unsnapped target, which would round a still-reachable vsync up to the next.
static void test_release_survives_late_submission(void)
{
    const int64_t duration = 41708333;
    const struct { int64_t period; int gap_min, gap_max; const char *name; }
    displays[] = {
        {16666667, 2, 3, "23.976 on 60 Hz"},
        {20833333, 2, 2, "23.976 on 48 Hz"},
    };
    enum { frames = 48 };
    for (size_t d = 0; d < sizeof(displays) / sizeof(displays[0]); d++) {
        const int64_t period = displays[d].period;
        int64_t reference[frames];
        for (int64_t late = 0; late < 2 * period; late += MS) {
            struct mediacodec_timing timing = {0};
            for (int i = 0; i < frames; i++) {
                int64_t raw = EPOCH + 100 * period + i * duration + 5 * MS +
                              (i % 2 ? MS : -MS);
                int64_t now = raw - 2 * period + late;
                int64_t release = mediacodec_timing_release(
                    &timing, raw, now, 1000 + i, duration, EPOCH, period,
                    MAX_AHEAD);
                int64_t shown = presented_vsync(release, now, EPOCH, period);
                if (late == 0) {
                    reference[i] = shown;
                    if (i) {
                        int64_t gap = (shown - reference[i - 1]) / period;
                        if (gap < displays[d].gap_min || gap > displays[d].gap_max) {
                            fprintf(stderr, "FAIL: %s cadence gap %" PRId64
                                    " at frame %d\n", displays[d].name, gap, i);
                            exit(1);
                        }
                    }
                } else {
                    int64_t expected = reference[i] > now
                        ? reference[i] : presented_vsync(0, now, EPOCH, period);
                    if (shown != expected) {
                        fprintf(stderr, "FAIL: %s: frame %d submitted %" PRId64
                                "ms late presents %" PRId64 " periods after the "
                                "reachable vsync\n", displays[d].name, i,
                                late / MS, (shown - expected) / period);
                        exit(1);
                    }
                }
            }
        }
    }
}

// A frame whose raw deadline already passed releases untimed, but the next
// frame still predicts from cadence and keeps its snap preference; the same
// holds when only the cadence-corrected target is behind the clock.
static void test_late_frames_keep_cadence(void)
{
    const int64_t period = 40 * MS;
    const int64_t base = EPOCH + 100 * period;
    const int64_t on_time = 2 * period;
    const struct { int64_t now_offset; const char *name; } cases[] = {
        {MS, "raw deadline behind the clock"},
        {0, "raw deadline on the clock"},
        {-MS, "predicted target behind the clock, raw ahead"},
    };
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++) {
        struct mediacodec_timing timing = {0};
        int64_t raw = base + period / 2 - MS;
        CHECK_EQ(mediacodec_timing_release(&timing, raw, raw - on_time, 10,
                                           period, EPOCH, period, MAX_AHEAD),
                 base - period * 8 / 10, "prime cadence and snap preference");

        raw = base + period + period / 2 + MS;
        int64_t now = raw + cases[i].now_offset;
        int64_t release = mediacodec_timing_release(
            &timing, raw, now, 11, period, EPOCH, period, MAX_AHEAD);
        CHECK_EQ(release, cases[i].now_offset >= 0 ? 0 : base + period / 5,
                 cases[i].name);
        CHECK_EQ(presented_vsync(release, now, EPOCH, period), base + 2 * period,
                 cases[i].name);

        // Raw is 1ms past the midpoint: a reset would snap it to base + 3p.
        raw = base + 2 * period + period / 2 + MS;
        CHECK_EQ(mediacodec_timing_release(&timing, raw, raw - on_time, 12,
                                           period, EPOCH, period, MAX_AHEAD),
                 base + 2 * period - period * 8 / 10, cases[i].name);
    }
}

static void test_release_discontinuities(void)
{
    const int64_t period = 40 * MS;
    const int64_t base = EPOCH + 100 * period;
    struct mediacodec_timing timing = {0};
    int64_t raw = base + period / 2 - MS;
    CHECK_EQ(mediacodec_timing_release(&timing, raw, raw - 2 * period, 10,
                                       period, EPOCH, period, MAX_AHEAD),
             base - period * 8 / 10, "prime before discontinuities");

    raw = base + period + period / 2 + MS;
    CHECK_EQ(mediacodec_timing_release(&timing, raw, raw - MAX_AHEAD - MS, 11,
                                       period, EPOCH, period, MAX_AHEAD),
             0, "deadline beyond the surface window releases untimed");
    CHECK_EQ(mediacodec_timing_snap(&timing, raw, EPOCH, period),
             base + 2 * period, "deadline beyond the surface window resets");

    timing = (struct mediacodec_timing){0};
    raw = base + period / 2 - MS;
    mediacodec_timing_release(&timing, raw, raw - 2 * period, 10, period,
                              EPOCH, period, MAX_AHEAD);
    raw = base + period + period / 2 + MS;
    CHECK_EQ(mediacodec_timing_release(&timing, raw, 0, 11, period, EPOCH,
                                       period, MAX_AHEAD),
             0, "unknown clock releases untimed");
    CHECK_EQ(mediacodec_timing_snap(&timing, raw, EPOCH, period),
             base + 2 * period, "unknown clock resets");

    timing = (struct mediacodec_timing){0};
    raw = base + period / 2 - MS;
    CHECK_EQ(mediacodec_timing_release(&timing, raw, raw - 2 * period, 10,
                                       period, EPOCH, 0, MAX_AHEAD),
             raw, "unknown display period releases at the target");
    raw = base + period + period / 2 + MS;
    CHECK_EQ(mediacodec_timing_release(&timing, raw, raw - 2 * period, 11,
                                       period, 0, period, MAX_AHEAD),
             raw - 2 * MS, "stale vsync sample releases at the cadence target");
}

static void test_stats_log_on_failure_or_heartbeat(void)
{
    struct stats_cadence c = {0};
    const char *why = stats_due(&c, 0);
    CHECK_EQ(why && !strcmp(why, "periodic"), 1, "the first tick always logs");
    for (int tick = 2; tick < STATS_HEARTBEAT_TICKS + 1; tick++)
        CHECK_EQ(stats_due(&c, 0) == NULL, 1, "a clean tick inside the heartbeat stays silent");
    why = stats_due(&c, 0);
    CHECK_EQ(why && !strcmp(why, "periodic"), 1, "the heartbeat logs after STATS_HEARTBEAT_TICKS");
    CHECK_EQ(stats_due(&c, 0) == NULL, 1, "the heartbeat restarts its interval");
    why = stats_due(&c, 3);
    CHECK_EQ(why && !strcmp(why, "event"), 1, "a moved failure counter logs at once");
    CHECK_EQ(stats_due(&c, 3) == NULL, 1, "an unchanged failure sum does not log again");
    why = stats_due(&c, 4);
    CHECK_EQ(why && !strcmp(why, "event"), 1, "every further move logs");
    for (int tick = 0; tick < STATS_HEARTBEAT_TICKS - 1; tick++)
        CHECK_EQ(stats_due(&c, 4) == NULL, 1, "an event restarts the heartbeat interval");
    why = stats_due(&c, 4);
    CHECK_EQ(why && !strcmp(why, "periodic"), 1, "the heartbeat resumes after a quiet interval");

    struct stats_cadence reset = {0};
    why = stats_due(&reset, 7);
    CHECK_EQ(why && !strcmp(why, "periodic"), 1,
             "a rebuilt pipeline's first tick is a baseline, not an event");
}

static void test_present_reports_match_intents(void)
{
    struct present_stats s = {0};
    const int64_t period = 16666667;
    present_record(&s, 1000, EPOCH, period);
    present_record(&s, 2000, EPOCH + 3 * period, period);
    present_record(&s, 3000, 0, period);
    present_observe(&s, 2000, EPOCH + 3 * period + MS, period);
    CHECK_EQ(s.measured, 1, "a report matches its intent by media time, in any order");
    CHECK_EQ(s.hist[2], 1, "a present within half a period is on time");
    CHECK_EQ(s.err_last_ns, MS, "the error is the report against the intended vsync");
    present_observe(&s, 1000, EPOCH + period + 2 * MS, period);
    CHECK_EQ(s.hist[3], 1, "one period late lands in the +1 bucket");
    CHECK_EQ(s.err_worst_ns, period + 2 * MS, "the worst error is kept by magnitude");
    present_observe(&s, 3000, EPOCH + 9 * period, period);
    CHECK_EQ(s.untimed, 1, "a report for an untimed release is untimed, not measured");
    CHECK_EQ(s.measured, 2, "untimed releases never enter the histogram");
    present_observe(&s, 2000, EPOCH, period);
    CHECK_EQ(s.unmatched, 1, "a second report for a retired intent is unmatched");
    present_observe(&s, 4000, EPOCH, period);
    CHECK_EQ(s.unmatched, 2, "a report nobody intended is unmatched");
    CHECK_EQ(present_failures(&s), 1, "an untimed present is a failure, unmatched reports are not");
    CHECK_EQ(s.missed, 0, "reports out of release order are never read as a hold");

    // A platform that answers the listener with no clock at all (Tegra on
    // Android 9 reports system_nano 0 for every frame) measures nothing:
    // each report is unclocked, never a miss and never a failure, and the
    // hold chain restarts on the first pair of real times.
    struct present_stats z = {0};
    for (int n = 0; n < 4; n++) {
        present_record(&z, n, EPOCH + n * period, period);
        CHECK_EQ(present_observe(&z, n, 0, period), false,
                 "a report a second or more off its vsync is not a hold");
    }
    CHECK_EQ(z.unclocked, 4, "reports off the vsync clock are unclocked");
    CHECK_EQ(z.measured + z.missed + z.untimed, 0, "and neither measured, missed nor untimed");
    CHECK_EQ(present_failures(&z), 0, "an unmeasurable platform is not a failure");
    present_record(&z, 4, EPOCH + 4 * period, period);
    present_observe(&z, 4, EPOCH + 4 * period, period);
    present_record(&z, 5, EPOCH + 5 * period, period);
    CHECK_EQ(present_observe(&z, 5, EPOCH + 7 * period, period), true,
             "the first pair of real times reads as a hold again");
    present_record(&z, 6, EPOCH + 6 * period, period);
    present_observe(&z, 6, EPOCH + 6 * period + PRESENT_REPORT_SANE_NS, period);
    CHECK_EQ(z.unclocked, 4, "exactly a second off is still a measurement");
    CHECK_EQ(z.measured, 3, "and enters the histogram");

    // A device whose reports sit a constant distance from the intended vsync
    // (Tensor reports the release timestamp, 0.8 of a period early) misses
    // nothing; a frame it holds a vsync too long is a miss, and the short
    // hold that catches up afterwards is the same event.
    struct present_stats t = {0};
    const int64_t offset = -period * 8 / 10;
    for (int n = 0; n < 6; n++) {
        present_record(&t, n, EPOCH + n * period, period);
        CHECK_EQ(present_observe(&t, n, EPOCH + n * period + offset + (n % 2) * MS, period),
                 false, "a steady early report is not a miss");
    }
    CHECK_EQ(t.hist[1], 6, "the histogram still shows where the reports land");
    CHECK_EQ(t.missed, 0, "nothing missed at a steady offset");
    present_record(&t, 6, EPOCH + 6 * period, period);
    CHECK_EQ(present_observe(&t, 6, EPOCH + 7 * period + offset, period), true,
             "a frame held two vsyncs where one was due is a miss");
    CHECK_EQ(t.missed, 1, "the miss is counted");
    present_record(&t, 7, EPOCH + 7 * period, period);
    CHECK_EQ(present_observe(&t, 7, EPOCH + 7 * period + offset, period), false,
             "the zero-length hold that catches up is not a second miss");
    present_record(&t, 8, EPOCH + 8 * period, period);
    CHECK_EQ(present_observe(&t, 8, EPOCH + 8 * period + offset, period), false,
             "the next frame back on its vsync is not a miss");
    CHECK_EQ(present_failures(&t), 1, "misses are failures");

    // A compositor that shows 24p on 60 Hz one or two vsyncs early,
    // alternating (Amlogic), keeps a clean 3:2 whichever phase it picks: the
    // intended holds are 3,2,3,2 and the shown ones 2,3,2,3. A 4:1 pair is
    // one lost slot, counted once; a 1-vsync hold on its own is a miss too.
    struct present_stats a = {0};
    const int64_t frame = 41708333, period60 = 16683333;
    const int64_t intended[] = {0, 3, 5, 8, 10, 13, 15, 18, 20, 23, 25, 28, 30, 33};
    const int64_t shown[] = {-1, 1, 4, 6, 9, 11, 14, 16, 20, 21, 24, 26, 29, 30};
    for (size_t n = 0; n < sizeof(intended) / sizeof(intended[0]); n++) {
        present_record(&a, n, EPOCH + intended[n] * period60, frame);
        bool missed = present_observe(&a, n, EPOCH + shown[n] * period60 - 5 * MS,
                                      period60);
        CHECK_EQ(missed, n == 8 || n == 13, "3:2 in either phase is clean; "
                 "the 4-vsync hold and the lone 1-vsync hold are misses");
    }
    CHECK_EQ(a.missed, 2, "two lost slots in the run");
    CHECK_EQ(a.hist[0] + a.hist[1], 13, "every report but the slipped one landed early");

    // Only neighbouring releases on one grid read as a hold: a refresh-rate
    // switch, a seek and a report lost in between each start over.
    struct present_stats g = {0};
    present_record(&g, 1, EPOCH, period);
    present_observe(&g, 1, EPOCH, period);
    present_record(&g, 2, EPOCH + period, period);
    present_observe(&g, 2, EPOCH + 3 * period, period / 2);
    CHECK_EQ(g.missed, 0, "a hold across a period switch is not judged");
    present_record(&g, 3, EPOCH + 4 * period, period);
    present_observe(&g, 3, EPOCH + 5 * period, period / 2);
    CHECK_EQ(g.missed, 1, "the next hold on the new grid is");
    present_reset(&g);
    present_record(&g, 4, EPOCH + 9 * period, period);
    present_observe(&g, 4, EPOCH + 9 * period, period / 2);
    CHECK_EQ(g.missed, 1, "a seek starts over");
    present_record(&g, 5, EPOCH + 10 * period, period);
    present_record(&g, 6, EPOCH + 11 * period, period);
    present_observe(&g, 6, EPOCH + 12 * period, period / 2);
    CHECK_EQ(g.missed, 1, "a report missing in between starts over");
    present_record(&g, 7, EPOCH + 12 * period, period + 1);
    present_observe(&g, 7, EPOCH + 13 * period, period / 2);
    CHECK_EQ(g.missed, 1, "two half-periods for a period-long frame is its cadence");
    present_record(&g, 8, EPOCH + 14 * period, period);
    present_observe(&g, 8, EPOCH + 13 * period + 3 * (period / 2), period / 2);
    CHECK_EQ(g.missed, 2, "a ratio a rounding away from a whole number is that number");

    struct present_stats b = {0};
    const int64_t edges[] = {-2 * period, -period, -period / 2 + 1, 0,
                             period / 2 - 1, period, 2 * period};
    const int buckets[] = {0, 1, 2, 2, 2, 3, 4};
    const int counts[] = {1, 1, 1, 2, 3, 1, 1}; // the bucket's count after each edge
    for (size_t n = 0; n < sizeof(edges) / sizeof(edges[0]); n++) {
        present_record(&b, n, EPOCH, period);
        present_observe(&b, n, EPOCH + edges[n], period);
        CHECK_EQ(b.hist[buckets[n]], counts[n],
                 "bucket edges sit at odd half periods like the OSD probes");
    }
    present_record(&b, 100, EPOCH, period);
    present_observe(&b, 100, EPOCH + period, 0);
    CHECK_EQ(b.untimed, 1, "an unknown period cannot bucket and reads as untimed");

    struct present_stats o = {0};
    for (int n = 0; n < PRESENT_INTENTS + 2; n++)
        present_record(&o, n, EPOCH, period);
    CHECK_EQ(o.overrun, 2, "intents that never got a report are counted when overwritten");
    present_reset(&o);
    present_observe(&o, PRESENT_INTENTS + 1, EPOCH, period);
    CHECK_EQ(o.unmatched, 1, "a reset forgets every intent");
    CHECK_EQ(o.overrun, 2, "a reset keeps the counters");
}

// Platform fixture for the extracted production admission/draw/flip path.
#define MP_TIME_MS_TO_NS(v) ((v) * MS)
#define MP_TIME_S_TO_NS(v) ((v) * INT64_C(1000000000))
#define MP_NOPTS_VALUE (-1e20)
#define VO_TRUE true
#define OSD_STATS_INTERVAL_FRAMES 120
// The last verbose line.
static char logged[512];
#define MP_VERBOSE(vo, ...) ((void)snprintf(logged, sizeof(logged), __VA_ARGS__))
static char *tprintf_buf(char *buf, size_t size, const char *format, int value)
{
    snprintf(buf, size, format, value);
    return buf;
}
#define mp_tprintf(size, ...) tprintf_buf((char[size]){0}, (size), __VA_ARGS__)
#define MP_WARN(...) ((void)0)

typedef struct {
    int releases;
    int64_t timestamp;
    int64_t pts; // microseconds, what the codec echoes in its reports
} AVMediaCodecBuffer;

typedef struct AVMediaCodecRendered {
    int64_t media_time_us;
    int64_t system_nano;
} AVMediaCodecRendered;
#define MP_ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))

struct mp_image {
    double pts;
    void *planes[4];
    int refs;
};

struct vo_frame {
    bool redraw, repeat, still, display_synced;
    int64_t pts;
    double duration;
    uint64_t frame_id;
    int64_t slot_free_ns, queued_ns, woke_ns;
    int num_vsyncs;
    struct mp_image *current;
};

struct osd_request {
    double pts, delta;
    uint64_t seq, epoch, static_id;
};

struct osd_release {
    uint64_t seq;
    int64_t timestamp, vsync, period;
};

struct osd_ahead_stats {
    unsigned frames;
};

struct osd_ahead {
    uint64_t epoch;
    struct osd_ahead_stats stats;
    int lock, wakeup;
};

struct priv {
    struct mp_image *cur_image;
    int64_t cur_pts;
    uint64_t cur_frame_id, cur_seq, submitted_frame_id;
    uint64_t prepared_frame_id, prepared_seq, prepared_epoch;
    double cur_duration, osd_pts;
    bool cur_synthetic, osd_threads_created, osd_missing_logged;
    bool prepared_filed, cur_filed;
    bool vsync_attached;
    int64_t vsync_sample, queue_period, queue_mode, queue_period_changed, queue_offset;
    struct mediacodec_phase vsync_phase;
    struct mediacodec_timing timing;
    struct osd_cadence cadence;
    struct osd_ahead osd;
    uint64_t frame_seq;
    unsigned stats_frames;
    struct present_stats present;
    const char *present_source;
    int64_t prepared_seen_ns, cur_seen_ns;
    int64_t cur_slot_free_ns, cur_queued_ns, cur_woke_ns;
};

// Stands in for the production process-lifetime sampler: its lock, the vsync
// period the Choreographer reported (0 until it has), the spacing of its
// frame timelines (0 until known), and the vo it samples for.
static struct {
    int lock;
    int64_t vsync_period, vsync_spacing;
    struct vo *client;
} vsync_sampler;
// The sampler's post, reserved under its lock and issued after it
// (test_mediacodec_vsync.sh drives the real ones); every issued post counts.
#include "mediacodec_timing_sampler.inc"
static unsigned resamples;
static enum vsync_post reserve_vsync_post(bool delayed)
{
    return delayed ? VSYNC_POST_RESAMPLE : VSYNC_POST_NOW;
}
static void issue_vsync_post(enum vsync_post post)
{
    if (post != VSYNC_POST_NONE)
        resamples++;
}

struct vo;
#define VO_CAP_COUNTS_LOST_FRAMES 1
struct vo_driver {
    int caps;
    int64_t (*prepare_frame)(struct vo *, struct vo_frame *);
};

struct vo_internal {
    struct vo_frame *frame_queued, *current_frame;
    bool paused, send_reset, hasframe, rendering, wakeup_on_done;
    int64_t base_vsync, vsync_interval;
    int lock;
    int64_t wakeup_pts;
    int64_t drop_count;
    bool drop_count_known, hasframe_rendered;
};

struct vo {
    struct priv *priv;
    struct vo_internal *in;
    const struct vo_driver *driver;
    double period;
    int64_t admission_offset;
};

static int64_t clock_ns;
// CLOCK_MONOTONIC minus mp_time. Zero for every test that does not care;
// a non-zero, moving value is the only way to see that admission and the
// presentation timestamp are computed in different domains.
static int64_t clock_offset_ns;
static struct osd_request requested;
static struct osd_release published;
static unsigned requests, releases_published;
// The OSD's static id (0: it may change with every frame) and whether the
// pipeline has settled on it; test_mediacodec_osd.sh drives the real answer.
static uint64_t osd_static;
static bool osd_settled;

static int64_t monotonic_now_ns(void) { return clock_ns + clock_offset_ns; }
static int64_t mp_time_ns(void) { return clock_ns; }
static int64_t mp_time_to_monotonic_ns(int64_t pts) { return pts + clock_offset_ns; }
static int64_t monotonic_to_mp_time_ns(int64_t mono) { return mono - clock_offset_ns; }
static void mp_mutex_lock(int *lock) { (*lock)++; }
// Armed by the resize regression: the present thread's repaint starts a new
// epoch as soon as preparation lets go of the OSD lock after filing.
static uint64_t *repaint_epoch;
static bool repaint_due;
static void mp_mutex_unlock(int *lock)
{
    (*lock)--;
    if (repaint_due) {
        repaint_due = false;
        (*repaint_epoch)++;
    }
}
static unsigned core_wakeups;
static void wakeup_core(struct vo *vo) { (void)vo; core_wakeups++; }
static unsigned vo_wakeups;
static void wakeup_locked(struct vo *vo) { (void)vo; vo_wakeups++; }
#define MPMIN(a, b) ((a) < (b) ? (a) : (b))
#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define mp_assert(cond) CHECK_EQ(!(cond), 0, #cond)
static double vo_get_vsync_interval(struct vo *vo) { return vo->period; }
#include "mediacodec_timing_drops.inc"
static void vo_set_queue_params(struct vo *vo, int64_t offset, int count,
                                int refs)
{
    (void)count;
    (void)refs;
    vo->admission_offset = offset;
}

static struct mp_image *mp_image_new_ref(struct mp_image *image)
{
    image->refs++;
    return image;
}

static void mp_image_unrefp(struct mp_image **image)
{
    if (*image)
        (*image)->refs--;
    *image = NULL;
}

static struct vo_frame *vo_frame_ref(struct vo_frame *frame)
{
    struct vo_frame *copy = malloc(sizeof(*copy));
    if (!copy)
        abort();
    *copy = *frame;
    if (copy->current)
        mp_image_new_ref(copy->current);
    return copy;
}

static void talloc_free(struct vo_frame *frame)
{
    mp_image_unrefp(&frame->current);
    free(frame);
}

static int av_mediacodec_render_buffer_at_time(AVMediaCodecBuffer *buffer,
                                               int64_t timestamp)
{
    buffer->releases++;
    buffer->timestamp = timestamp;
    return 0;
}

static int av_mediacodec_release_buffer(AVMediaCodecBuffer *buffer, int render)
{
    CHECK_EQ(render, 1, "buffer is rendered, not discarded");
    return av_mediacodec_render_buffer_at_time(buffer, 0);
}

// Rendered-frame reports the fake codec hands the next drain, in order.
static AVMediaCodecRendered rendered_script[8];
static int rendered_scripted, rendered_drains;
static const char *rendered_source = "ndk";

static int64_t av_mediacodec_buffer_get_pts(const AVMediaCodecBuffer *buffer)
{
    return buffer->pts;
}

static const char *av_mediacodec_rendered_source(const AVMediaCodecBuffer *buffer)
{
    (void)buffer;
    return rendered_source;
}

static int av_mediacodec_drain_rendered(AVMediaCodecBuffer *buffer,
                                        AVMediaCodecRendered *out, int max)
{
    (void)buffer;
    rendered_drains++;
    if (strcmp(rendered_source, "ndk"))
        return -38; // AVERROR(ENOSYS)
    int n = rendered_scripted < max ? rendered_scripted : max;
    for (int i = 0; i < n; i++)
        out[i] = rendered_script[i];
    for (int i = n; i < rendered_scripted; i++)
        rendered_script[i - n] = rendered_script[i];
    rendered_scripted -= n;
    return n;
}

// Armed by the seek regression: the core discards the queued frame while
// preparation runs with the VO lock released.
static struct vo_internal *seek_victim;

static void osd_ahead_file_request(struct osd_ahead *s, struct osd_request request)
{
    requested = request;
    requests++;
    if (repaint_epoch == &s->epoch)
        repaint_due = true;
    if (seek_victim) {
        seek_victim->frame_queued = NULL;
        seek_victim = NULL;
    }
}

static void osd_ahead_publish_release(struct osd_ahead *s, struct osd_release release)
{
    (void)s;
    published = release;
    releases_published++;
}

static uint64_t osd_static_id(struct vo *vo)
{
    (void)vo;
    return osd_static;
}

static bool osd_ahead_is_settled(const struct osd_ahead *s, uint64_t static_id)
{
    (void)s;
    return static_id && osd_settled;
}

static void osd_ahead_invalidate(struct osd_ahead *s, double pts)
{
    (void)pts;
    s->epoch++;
}
static void stats_tick(struct vo *vo) { (void)vo; }
// Diagnostic logging only; what it reads is set by the functions under test.
#define log_frame_timing(vo, buffer, target) ((void)0)

#include "mediacodec_timing_driver.inc"
#include "mediacodec_timing_admission.inc"

static const struct vo_driver driver = {.caps = VO_CAP_COUNTS_LOST_FRAMES,
                                        .prepare_frame = prepare_frame};

// Run the actual core admission decision and production draw/flip. A false
// result returns to the VO event loop without releasing a codec buffer.
static bool present_queued(struct vo *vo)
{
    mp_mutex_lock(&vo->in->lock);
    bool ready = prepare_queued_frame(vo);
    mp_mutex_unlock(&vo->in->lock);
    CHECK_EQ(vo->in->lock, 0, "admission returns with balanced locking");
    if (!ready)
        return false;
    struct vo_frame *frame = vo->in->frame_queued;
    vo->in->frame_queued = NULL;
    vo->in->hasframe_rendered = true;
    draw_frame(vo, frame);
    flip_page(vo);
    return true;
}

static void test_preparation_does_not_submit_early(void)
{
    struct priv p = {.osd_threads_created = true, .vsync_attached = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, 40 * MS, 0};
    AVMediaCodecBuffer buffer = {0};
    struct mp_image image = {.pts = 12.5, .planes[3] = &buffer, .refs = 1};
    struct vo_frame frame = {.current = &image, .frame_id = 1,
                              .pts = EPOCH + 1000 * MS, .duration = 40 * MS};
    in.frame_queued = &frame;
    clock_ns = frame.pts - 120 * MS;
    // A Choreographer grid whose lines fall on the frame's own deadline.
    p.vsync_sample = frame.pts - 2 * 40 * MS;
    CHECK_EQ(present_queued(&vo), false, "120ms preparation cannot submit");
    CHECK_EQ(buffer.releases, 0, "no immediate release at the old budget");
    CHECK_EQ(vo.admission_offset, 120 * MS,
             "OSD horizon still reaches past the codec window");
    CHECK_EQ(requested.pts * 1000, 12500, "OSD is prepared before admission");
    // The codec lead before the timestamp the codec is actually given (the
    // chosen vsync minus 80% of a period), not before the raw deadline.
    CHECK_EQ(in.wakeup_pts, frame.pts - 32 * MS - 50 * MS,
             "admission counts back from the presentation timestamp");
    unsigned prepared = requests;
    in.paused = true;
    CHECK_EQ(present_queued(&vo), false, "pause wakeup cannot release too early");
    CHECK_EQ(buffer.releases, 0, "paused queued video still respects codec lead");
    in.paused = false;
    clock_ns = in.wakeup_pts - 1;
    CHECK_EQ(present_queued(&vo), false, "one ns before admission stays queued");
    CHECK_EQ(requests, prepared, "unrelated wakeups do not restart OSD work");
    clock_ns++;
    CHECK_EQ(present_queued(&vo), true, "admit at the codec boundary");
    CHECK_EQ(buffer.releases, 1, "submit once");
    CHECK_EQ(buffer.timestamp, frame.pts - 32 * MS, "preserve minus 0.8P snap");
    CHECK_EQ(monotonic_to_mp_time_ns(buffer.timestamp) - clock_ns, 50 * MS,
             "the codec gets media3's 50 ms of notice, not two display periods");
    CHECK_EQ(published.seq, requested.seq, "OSD gets its matching video release");
    CHECK_EQ(image.refs, 1, "balanced image ownership");
}

// With no subtitle track and nothing new on the OSD, a frame files no render
// request and publishes no release: the OSD threads stay asleep. The video
// itself is prepared, admitted and released as always.
static void test_a_settled_osd_is_left_asleep(void)
{
    struct priv p = {.osd_threads_created = true, .vsync_attached = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, 40 * MS, 0};
    AVMediaCodecBuffer buffers[3] = {0};
    struct mp_image images[3];
    struct vo_frame frames[3];
    for (int n = 0; n < 3; n++) {
        images[n] = (struct mp_image){.pts = 12.5 + n * 0.04, .planes[3] = &buffers[n], .refs = 1};
        frames[n] = (struct vo_frame){.current = &images[n], .frame_id = n + 1,
                                      .pts = EPOCH + (1000 + n * 40) * MS, .duration = 40 * MS};
    }
    p.vsync_sample = frames[0].pts - 2 * 40 * MS;

    // The first frame of a static OSD still asks for its render.
    osd_static = 7;
    osd_settled = false;
    unsigned filed = requests, released = releases_published;
    in.frame_queued = &frames[0];
    clock_ns = frames[0].pts - 120 * MS;
    CHECK_EQ(present_queued(&vo), false, "preparation waits for the codec window");
    CHECK_EQ(requests, filed + 1, "an unsettled static OSD files its request");
    CHECK_EQ(requested.static_id, 7, "the request carries the static id");
    clock_ns = in.wakeup_pts;
    CHECK_EQ(present_queued(&vo), true, "the first frame is released");
    CHECK_EQ(releases_published, released + 1, "a frame that filed publishes its release");
    CHECK_EQ(published.seq, requested.seq, "under its own sequence");

    // Settled: nothing is filed, nothing is published, the buffer goes out.
    osd_settled = true;
    filed = requests;
    released = releases_published;
    in.frame_queued = &frames[1];
    clock_ns = frames[1].pts - 120 * MS;
    CHECK_EQ(present_queued(&vo), false, "the second frame is prepared early all the same");
    uint64_t prepared_seq = p.prepared_seq;
    CHECK_EQ(prepared_seq != 0, true, "a settled frame still has its sequence");
    CHECK_EQ(present_queued(&vo), false, "a second wake before admission");
    CHECK_EQ(p.prepared_seq, prepared_seq, "does not prepare the frame again");
    clock_ns = in.wakeup_pts;
    CHECK_EQ(present_queued(&vo), true, "the second frame is released");
    CHECK_EQ(buffers[1].releases, 1, "to the codec, once");
    CHECK_EQ(buffers[1].timestamp != 0, true, "with its timestamp");
    CHECK_EQ(requests, filed, "a settled OSD files no request");
    CHECK_EQ(releases_published, released, "and waits for no release");

    // The OSD changed (another id, not settled): the next frame files again.
    osd_static = 8;
    osd_settled = false;
    in.frame_queued = &frames[2];
    clock_ns = frames[2].pts - 120 * MS;
    CHECK_EQ(present_queued(&vo), false, "the third frame waits for its window");
    CHECK_EQ(requests, filed + 1, "a changed OSD files a request with the next frame");
    CHECK_EQ(requested.static_id, 8, "for its new id");
    clock_ns = in.wakeup_pts;
    CHECK_EQ(present_queued(&vo), true, "the third frame is released");
    CHECK_EQ(releases_published, released + 1, "and publishes its release");
    CHECK_EQ(published.seq, requested.seq, "under its own sequence");

    // A frame that reaches draw_frame unprepared decides there.
    osd_settled = true;
    filed = requests;
    released = releases_published;
    AVMediaCodecBuffer late = {0};
    struct mp_image late_image = {.pts = 12.62, .planes[3] = &late, .refs = 1};
    struct vo_frame late_frame = {.current = &late_image, .frame_id = 4,
                                  .pts = frames[2].pts + 40 * MS, .duration = 40 * MS};
    draw_frame(&vo, &late_frame);
    flip_page(&vo);
    CHECK_EQ(late.releases, 1, "an unprepared frame is released");
    CHECK_EQ(requests, filed, "without a request while the OSD is settled");
    CHECK_EQ(releases_published, released, "and without a release");
    osd_static = 0;
    osd_settled = false;
}

static void test_flip_records_intents_and_drains_reports(void)
{
    struct priv p = {.osd_threads_created = true, .vsync_attached = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, 40 * MS, 0};
    AVMediaCodecBuffer buffer = {.pts = 12500000};
    struct mp_image image = {.pts = 12.5, .planes[3] = &buffer, .refs = 1};
    struct vo_frame frame = {.current = &image, .frame_id = 1,
                              .pts = EPOCH + 1000 * MS, .duration = 40 * MS};
    rendered_source = "ndk";
    rendered_scripted = rendered_drains = 0;
    in.frame_queued = &frame;
    clock_ns = frame.pts - 120 * MS;
    p.vsync_sample = frame.pts - 2 * 40 * MS;
    CHECK_EQ(present_queued(&vo), false, "preparation waits for the codec window");
    CHECK_EQ(vo_get_drop_count(&vo) < 0, 1, "before the first frame no codec has said it reports");
    clock_ns = in.wakeup_pts;
    CHECK_EQ(present_queued(&vo), true, "the frame is released");
    CHECK_EQ(p.present.ring[0].live, 1, "the release records an intent");
    CHECK_EQ(p.present.ring[0].media_us, 12500000, "keyed by the codec's presentation time");
    CHECK_EQ(p.present.ring[0].vsync, published.vsync, "aimed at the vsync the OSD was pinned to");
    CHECK_EQ(published.vsync != 0, 1, "a snapped release publishes its vsync");
    CHECK_EQ(rendered_drains, 1, "the flip drains the codec once");
    CHECK_EQ(strcmp(p.present_source, "ndk"), 0, "the feedback source is learned at the first flip");

    // The report arrives with the next frame's flip, one period late.
    rendered_script[0] = (AVMediaCodecRendered){12500000, published.vsync + 40 * MS};
    rendered_scripted = 1;
    AVMediaCodecBuffer next = {.pts = 12540000};
    struct mp_image image2 = {.pts = 12.54, .planes[3] = &next, .refs = 1};
    struct vo_frame frame2 = {.current = &image2, .frame_id = 2,
                               .pts = frame.pts + 40 * MS, .duration = 40 * MS};
    in.frame_queued = &frame2;
    in.drop_count = 0;
    CHECK_EQ(present_queued(&vo), false, "the next frame waits for its window");
    clock_ns = in.wakeup_pts;
    CHECK_EQ(present_queued(&vo), true, "the next frame is released");
    CHECK_EQ(p.present.measured, 1, "the report is matched to the earlier intent");
    CHECK_EQ(p.present.hist[3], 1, "and read as one vsync late");
    CHECK_EQ(vo_get_drop_count(&vo), 0, "one report is no reference yet to call it a miss against");
    CHECK_EQ(p.present.ring[0].live, 0, "the matched intent is retired");
    CHECK_EQ(p.present.ring[1].live, 1, "the new release is pending");
    CHECK_EQ(rendered_scripted, 0, "every scripted report was consumed");

    reset_video(&vo);
    CHECK_EQ(p.present.ring[1].live, 0, "a seek forgets pending intents");
    CHECK_EQ(p.present.measured, 1, "a seek keeps the session counters");

    // A codec without feedback (Android 11 and below: a synchronous one): the
    // flip learns the source, records no intent -- nothing could ever
    // match it -- and does not drain. The submission-side counters are the
    // live half of the line there, so they alone must move its failure sum.
    CHECK_EQ(vo_get_drop_count(&vo), 0, "with reports, no loss seen is no loss");
    present_log_stats(&vo, "test");
    CHECK_EQ(strstr(logged, "missed=0 ") != NULL, 1, "and the log says so");
    rendered_source = "off:sync";
    p.present_source = NULL;
    rendered_drains = 0;
    frame.frame_id = 3;
    frame.pts = EPOCH + 2000 * MS;
    in.frame_queued = &frame;
    clock_ns = frame.pts - 120 * MS;
    p.vsync_sample = frame.pts - 2 * 40 * MS;
    CHECK_EQ(present_queued(&vo), false, "preparation waits again");
    clock_ns = in.wakeup_pts;
    CHECK_EQ(present_queued(&vo), true, "released without feedback");
    CHECK_EQ(strcmp(p.present_source, "off:sync"), 0, "the source names why feedback is off");
    CHECK_EQ(present_reports_on(&p), 0, "an off source has no reports to record against");
    CHECK_EQ(rendered_drains, 0, "no drain is attempted without a report source");
    CHECK_EQ(p.present.ring[0].live, 0, "no intent is recorded without a report source");
    CHECK_EQ(p.present.measured, 1, "nothing is measured without feedback");
    CHECK_EQ(image.refs, 1, "balanced image ownership");

    uint64_t failures = present_failures(&p.present);
    for (int n = 0; n < PRESENT_INTENTS + 4; n++)
        present_feedback(&vo, &buffer, (struct release_target){.timestamp = EPOCH + n * MS});
    CHECK_EQ(p.present.overrun, 0, "a stream of releases on an off source overruns nothing");
    CHECK_EQ(p.present.unsnapped, PRESENT_INTENTS + 4, "unsnapped releases are still counted");
    CHECK_EQ(present_failures(&p.present) - failures, PRESENT_INTENTS + 4,
             "each unsnapped release is a failure the line reports as an event");
    CHECK_EQ(vo_get_drop_count(&vo) < 0, 1, "without reports, no loss seen is unknown");
    present_log_stats(&vo, "test");
    CHECK_EQ(strstr(logged, "missed=unknown") != NULL, 1, "the log says unknown");
    CHECK_EQ(strstr(logged, "measured=") == NULL && strstr(logged, "hist=") == NULL, 1,
             "and shows no display counters");
    present_feedback(&vo, &buffer, (struct release_target){.late = true});
    CHECK_EQ(p.present.late, 1, "a late release is counted on an off source");
    CHECK_EQ(vo_get_drop_count(&vo), 1, "and still costs the viewer a slot");
    CHECK_EQ(present_failures(&p.present) - failures, PRESENT_INTENTS + 5,
             "a late release moves the failure sum too");
    CHECK_EQ(p.present.measured + p.present.untimed + p.present.unmatched, 1,
             "the display-side counters stay where the ndk session left them");

    rendered_source = "ndk";
    in.drop_count = 0;
    present_feedback(&vo, &buffer, (struct release_target){0});
    CHECK_EQ(vo_get_drop_count(&vo), 0, "a codec that reports makes the count known");
    in.drop_count_known = false; // the frames were forgotten, the source is as before
    present_feedback(&vo, &buffer, (struct release_target){0});
    CHECK_EQ(vo_get_drop_count(&vo), 0, "a codec that reports again makes the count known again");
}

static void test_driver_refresh_and_cadence(void)
{
    const struct { double fps, hz; } rates[] = {
        {23.976, 23.976}, {24, 24}, {25, 25}, {50, 50}, {60, 60},
        {90, 90}, {120, 120}, {24, 60}, {60, 90}, {25, 120}, {48, 60},
    };
    for (size_t r = 0; r < sizeof(rates) / sizeof(rates[0]); r++) {
        int64_t period = llround(1e9 / rates[r].hz);
        int64_t duration = llround(1e9 / rates[r].fps);
        struct priv p = {.vsync_attached = true};
        struct vo_internal in = {0};
        struct vo vo = {&p, &in, &driver, period, 0};
        struct mediacodec_timing reference = {0};
        int64_t previous_vsync = 0;
        for (int i = 0; i < 30; i++) {
            AVMediaCodecBuffer buffer = {0};
            struct mp_image image = {.pts = i / rates[r].fps,
                                     .planes[3] = &buffer, .refs = 1};
            struct vo_frame frame = {.current = &image, .frame_id = 100 + i,
                .pts = EPOCH + 1000 * period + i * duration, .duration = duration};
            in.frame_queued = &frame;
            if (!i)
                clock_ns = frame.pts - 500 * MS;
            CHECK_EQ(present_queued(&vo), false, "early matched/mixed frame waits");
            clock_ns = in.wakeup_pts;
            p.vsync_sample = EPOCH + ((clock_ns - EPOCH) / period) * period;
            CHECK_EQ(present_queued(&vo), true, "matched/mixed frame admitted");
            CHECK_EQ(buffer.releases, 1, "matched/mixed submits once");
            if (!buffer.timestamp) {
                fprintf(stderr, "FAIL: %.3f fps / %.3f Hz rendered untimed\n",
                        rates[r].fps, rates[r].hz);
                exit(1);
            }
            int64_t expected = mediacodec_timing_release(&reference, frame.pts,
                clock_ns, frame.frame_id, duration, p.vsync_sample, period,
                mediacodec_release_horizon(period));
            CHECK_EQ(buffer.timestamp, expected, "admission preserves cadence/snap");
            // The whole point of admitting against the corrected timestamp:
            // MediaCodec must still get its full lead of notice. The first
            // frame after a period change has no grid yet, so its deadline
            // is set from the raw pts and the 80% pull-back eats into the
            // window until a Choreographer sample is trusted.
            int64_t window = monotonic_to_mp_time_ns(buffer.timestamp) - clock_ns;
            if (i && window < MEDIACODEC_CODEC_LEAD_NS) {
                fprintf(stderr, "FAIL: %.3f fps / %.3f Hz submitted %" PRId64
                        "us before its timestamp, needs %" PRId64 "us\n",
                        rates[r].fps, rates[r].hz, window / 1000,
                        MEDIACODEC_CODEC_LEAD_NS / 1000);
                exit(1);
            }
            int64_t shown = presented_vsync(buffer.timestamp, clock_ns, EPOCH, period);
            if (i && rates[r].fps <= rates[r].hz) {
                int64_t gap = (shown - previous_vsync) / period;
                if (gap < (int64_t)floor(rates[r].hz / rates[r].fps) ||
                    gap > (int64_t)ceil(rates[r].hz / rates[r].fps))
                    abort();
            }
            previous_vsync = shown;
        }
    }
}

static void test_refresh_transition_and_late_frame(void)
{
    struct priv p = {.vsync_attached = true, .osd_threads_created = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, 40 * MS, 0};
    AVMediaCodecBuffer buffer = {0};
    struct mp_image image = {.pts = 1, .planes[3] = &buffer, .refs = 1};
    struct vo_frame frame = {.current = &image, .frame_id = 1,
        .pts = EPOCH + 1000 * MS, .duration = 40 * MS};
    in.frame_queued = &frame;
    clock_ns = frame.pts - 120 * MS;
    CHECK_EQ(present_queued(&vo), false, "prepare before refresh transition");
    unsigned old_requests = requests;
    vo.period = 1e9 / 120;
    clock_ns = frame.pts - 60 * MS;
    CHECK_EQ(present_queued(&vo), false, "a refresh transition does not submit early");
    CHECK_EQ(buffer.releases, 0, "refresh transition never releases untimed");
    CHECK_EQ(requests, old_requests, "refresh keeps prepared OSD");
    CHECK_EQ(in.wakeup_pts, frame.pts - 50 * MS,
             "the codec lead does not follow the display period");
    // An OSD invalidation while the video waits must reprepare its pose.
    p.osd.epoch++;
    CHECK_EQ(present_queued(&vo), false, "OSD invalidation does not submit video");
    CHECK_EQ(requests, old_requests + 1, "invalidated preparation is replaced");
    // So must one the present thread's resize repaint voided right after it
    // was filed: it was filed in the epoch before the repaint's.
    p.osd.epoch++;
    repaint_epoch = &p.osd.epoch;
    CHECK_EQ(present_queued(&vo), false, "a repaint does not submit video");
    repaint_epoch = NULL;
    CHECK_EQ(p.prepared_epoch, requested.epoch, "the pose keeps the epoch it was filed in");
    CHECK_EQ(present_queued(&vo), false, "nor does the next wake");
    CHECK_EQ(requests, old_requests + 3, "a voided preparation is replaced");
    CHECK_EQ(requested.epoch, p.osd.epoch, "in the repaint's epoch");
    clock_ns = in.wakeup_pts;
    p.vsync_sample = clock_ns;
    CHECK_EQ(present_queued(&vo), true, "transition submits at new lead");
    CHECK_EQ(buffer.timestamp != 0, true, "transition remains timed");

    buffer = (AVMediaCodecBuffer){0};
    frame.frame_id++;
    frame.pts += 40 * MS;
    image.pts += 0.04;
    in.frame_queued = &frame;
    clock_ns = frame.pts + MS;
    in.drop_count = 0;
    CHECK_EQ(present_queued(&vo), true, "late execution submits without waiting");
    CHECK_EQ(buffer.timestamp, 0, "late deadline renders untimed");
    CHECK_EQ(p.timing.frame_id, frame.frame_id, "late frame advances cadence");
    CHECK_EQ(vo_get_drop_count(&vo), 1, "a frame due before it reached the codec counts as dropped");

    buffer = (AVMediaCodecBuffer){0};
    frame.frame_id++;
    frame.pts += 40 * MS;
    in.frame_queued = &frame;
    vo.period = NAN;
    clock_ns = frame.pts - 100 * MS;
    CHECK_EQ(present_queued(&vo), false, "unknown period still waits");
    CHECK_EQ(in.wakeup_pts, frame.pts - 50 * MS, "unknown period 50ms fallback");
    clock_ns = in.wakeup_pts;
    CHECK_EQ(present_queued(&vo), true, "unknown period admits at fallback");
    CHECK_EQ(buffer.timestamp, frame.pts, "unknown period keeps raw timestamp");
}

static void test_choreographer_period_and_cadence_across_a_switch(void)
{
    // The Choreographer's own period wins over what the core assumes, and a
    // frame that lands on its vsync is not a drop.
    struct priv p = {.vsync_attached = true, .osd_threads_created = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, 40 * MS, 0};
    const int64_t period120 = llround(1e9 / 120);
    vsync_sampler.vsync_period = period120;
    rendered_source = "ndk";
    rendered_scripted = rendered_drains = 0;
    in.drop_count = 0;
    AVMediaCodecBuffer buffer = {.pts = 1000000};
    struct mp_image image = {.pts = 1, .planes[3] = &buffer, .refs = 1};
    struct vo_frame frame = {.current = &image, .frame_id = 1,
        .pts = EPOCH + 1000 * MS, .duration = llround(1e9 / 24)};
    in.frame_queued = &frame;
    clock_ns = frame.pts - 200 * MS;
    CHECK_EQ(present_queued(&vo), false, "the frame waits for its window");
    CHECK_EQ(p.queue_period, period120, "the reported vsync period is the grid");
    clock_ns = in.wakeup_pts;
    p.vsync_sample = EPOCH + ((clock_ns - EPOCH) / period120) * period120;
    CHECK_EQ(present_queued(&vo), true, "the frame is released on the 120 Hz grid");
    CHECK_EQ((published.vsync - p.vsync_sample) % period120, 0,
             "the release targets a line of the reported grid");
    uint64_t anchor = p.timing.frame_id;
    int64_t target = p.timing.target_ns;
    CHECK_EQ(anchor, 1, "the release anchors the media cadence");

    // The panel drops to 60 Hz. The next frame is timed against the new grid
    // from the cadence anchor the previous release established, not from a
    // reset; the report for the first frame, on its vsync, is not a drop.
    const int64_t period60 = llround(1e9 / 60);
    vsync_sampler.vsync_period = period60;
    rendered_script[0] = (AVMediaCodecRendered){1000000, published.vsync};
    rendered_scripted = 1;
    AVMediaCodecBuffer next = {.pts = 1041666};
    struct mp_image image2 = {.pts = 1.041666, .planes[3] = &next, .refs = 1};
    struct vo_frame frame2 = {.current = &image2, .frame_id = 2,
        .pts = frame.pts + frame.duration, .duration = frame.duration};
    in.frame_queued = &frame2;
    CHECK_EQ(present_queued(&vo), false, "the next frame waits for its window");
    CHECK_EQ(p.queue_period, period60, "the grid follows the reported period");
    CHECK_EQ(p.timing.frame_id, anchor, "a period change keeps the cadence anchor");
    CHECK_EQ(p.timing.target_ns, target, "and its target");
    clock_ns = in.wakeup_pts;
    p.vsync_sample = EPOCH + ((clock_ns - EPOCH) / period60) * period60;
    CHECK_EQ(present_queued(&vo), true, "the next frame is released on the 60 Hz grid");
    CHECK_EQ(next.timestamp != 0, true, "the release after a switch is timed");
    CHECK_EQ((published.vsync - p.vsync_sample) % period60, 0,
             "the release targets a line of the new grid");
    CHECK_EQ(p.present.hist[2], 1, "the first frame landed on its vsync");
    CHECK_EQ(vo_get_drop_count(&vo), 0, "a frame shown on its vsync is not a drop");

    vsync_sampler.vsync_period = 0;
    CHECK_EQ(image.refs, 1, "balanced image ownership");
}

static void test_choreographer_grid_rules(void)
{
    const int64_t mode = 16683350; // 59.94 Hz
    CHECK_EQ(mediacodec_grid_period(0, mode), mode, "an unmeasured grid is the mode's");
    CHECK_EQ(mediacodec_grid_period(mode - 60000, mode), mode,
             "within 2% of the mode, the mode's period stands");
    CHECK_EQ(mediacodec_grid_period(15708000, mode), 15708000,
             "a Choreographer off the mode keeps its own spacing");
    CHECK_EQ(mediacodec_grid_period(2 * 15708000, mode), 15708000,
             "timelines two vsyncs apart still measure one vsync");
    CHECK_EQ(mediacodec_grid_period(4 * mode, mode), mode,
             "a gap of four vsyncs is too late to measure");
    CHECK_EQ(mediacodec_grid_period(mode * 13 / 10, mode), mode,
             "a gap between whole vsyncs is not a vsync gap");
}

// One Choreographer resample as the sampler takes it: the first vsync of
// `grid` at least 500 ms after *t, then the API 33 timeline callback's a
// vsync later. Returns the first; *t ends on the second.
static int64_t next_resample(int64_t *t, int64_t grid)
{
    int64_t vsync = EPOCH + ((*t + 500 * MS - EPOCH) / grid + 1) * grid;
    *t = vsync + grid;
    return vsync;
}

static void test_choreographer_excursions_never_reach_a_release(void)
{
    // Plezy #2654: a MediaTek projector's Choreographer stepped 0.4 to 0.5 of
    // a vsync off its grid for one resample every few seconds, both
    // callbacks agreeing, sometimes after a smaller step the resample
    // before. Offsets from the grid in hundredths of a vsync, one per
    // resample, and the grid releases snap to: an excursion keeps the grid
    // the resample before left, and a quarter vsync or less still moves it.
    const int offsets[] = {0, 0, 0, 0, 0, 0, 42, 0, 0, 0, 0, 15, 42, 1, 0, 0,
                           0, 0, 46, 0, 0, 0, 0, 16, -32, 2, 0};
    const int snapped[] = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 15, 15, 1, 0, 0,
                           0, 0, 0, 0, 0, 0, 0, 16, 16, 2, 0};
    const int64_t period = 16666667;
    struct mediacodec_phase phase = {0};
    int64_t t = EPOCH;
    for (size_t i = 0; i < MP_ARRAY_SIZE(offsets); i++) {
        int64_t vsync = next_resample(&t, period);
        for (int callback = 0; callback < 2; callback++) {
            int64_t line = vsync + callback * period;
            CHECK_EQ(mediacodec_phase_filter(&phase, line + offsets[i] * period / 100,
                                             period),
                     line + snapped[i] * period / 100,
                     "a resample off the grid never moves it");
        }
    }
}

static void test_choreographer_step_is_followed_a_resample_late(void)
{
    // A grid that really moved: the first resample on the new grid is held,
    // and the next one, still off the old grid, settles it.
    const int64_t period = 16666667, step = period / 2;
    struct mediacodec_phase phase = {0};
    int64_t t = EPOCH;
    for (int i = 0; i < 10; i++) {
        int64_t vsync = next_resample(&t, period);
        int64_t shift = i >= 5 ? step : 0;
        for (int callback = 0; callback < 2; callback++) {
            int64_t line = vsync + callback * period;
            CHECK_EQ(mediacodec_phase_filter(&phase, line + shift, period),
                     i == 5 ? line : line + shift,
                     "a step holds for one resample, then the grid follows it");
        }
    }
}

static void test_choreographer_drift_is_not_an_excursion(void)
{
    // A Pixel 7's panel runs at 11.057 ms under its 11.111 ms 90 Hz mode,
    // and releases snap with the mode's period, so its Choreographer moves
    // about a quarter vsync off that grid every resample, plus a millisecond
    // of jitter either way. Once the drift is learned, every sample is the
    // grid.
    const int64_t mode = 11111111, panel = 11057000;
    struct mediacodec_phase phase = {0};
    int64_t t = EPOCH;
    unsigned held = 0;
    for (int i = 0; i < 40; i++) {
        int64_t vsync = next_resample(&t, panel);
        int64_t jitter = i % 2 ? MS : -MS;
        for (int callback = 0; callback < 2; callback++) {
            int64_t sample = vsync + callback * panel + jitter;
            int64_t snap = mediacodec_phase_filter(&phase, sample, mode);
            if (i <= MEDIACODEC_PHASE_MIN_MOVES)
                held += snap != sample;
            else
                CHECK_EQ(snap, sample, "learned drift moves the grid every resample");
        }
    }
    CHECK_EQ(held > 0, true, "before the drift is learned, its larger moves are held");
}

static void test_choreographer_grid_restarts(void)
{
    const int64_t period = 16666667, shift = period * 45 / 100;
    struct mediacodec_phase phase = {0};
    int64_t t = EPOCH;
    int64_t last = 0;
    for (int i = 0; i < 6; i++) {
        int64_t vsync = next_resample(&t, period);
        mediacodec_phase_filter(&phase, vsync, period);
        last = vsync + period;
        mediacodec_phase_filter(&phase, last, period);
    }
    // SurfaceFlinger refits its model by microseconds; the grid stands, now
    // extrapolated with the refit period.
    const int64_t refit = period + 6000;
    int64_t vsync = next_resample(&t, period);
    CHECK_EQ(mediacodec_phase_offset(
                 mediacodec_phase_filter(&phase, vsync + shift, refit) - last, refit),
             0, "a refit still holds an excursion");
    // A switch between the mode's period and the timelines' spacing is a
    // new grid, and its first sample is adopted whatever its phase.
    const int64_t spacing = period * 94 / 100;
    vsync = next_resample(&t, spacing);
    CHECK_EQ(mediacodec_phase_filter(&phase, vsync + shift, spacing), vsync + shift,
             "a new grid adopts its first sample");
    for (int i = 0; i < 6; i++) {
        vsync = next_resample(&t, spacing) + shift;
        CHECK_EQ(mediacodec_phase_filter(&phase, vsync, spacing), vsync,
                 "and follows the samples on it");
    }
    // A grid not sampled for longer than extrapolates (the VO paused) does
    // not judge the next sample.
    t += 2000 * MS;
    vsync = next_resample(&t, spacing);
    CHECK_EQ(mediacodec_phase_filter(&phase, vsync, spacing), vsync,
             "after a gap the first sample is adopted");
}

static void test_releases_follow_an_off_mode_choreographer(void)
{
    // An Amlogic box's SurfaceFlinger fits 15.71 ms to a 59.94 Hz mode for
    // whole sessions; its Choreographer ticks on that grid, and it latches
    // against it. Every release across resamples stays on that grid.
    const int64_t mode = 16683350, grid = 15708000;
    struct priv p = {.vsync_attached = true, .osd_threads_created = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, 1e9 / 59.94, 0};
    vsync_sampler.vsync_period = mode;
    vsync_sampler.vsync_spacing = grid;
    vsync_sampler.client = &vo;
    unsigned resampled = resamples;
    rendered_source = "ndk";
    rendered_scripted = rendered_drains = 0;
    const int64_t duration = llround(1e9 / 23.976);
    for (int i = 0; i < 48; i++) { // two seconds: four 500 ms resamples
        AVMediaCodecBuffer buffer = {.pts = llround(i * duration / 1e3)};
        struct mp_image image = {.pts = i * duration / 1e9, .planes[3] = &buffer,
                                 .refs = 1};
        struct vo_frame frame = {.current = &image, .frame_id = 1 + i,
            .pts = EPOCH + 1000 * MS + i * duration, .duration = duration};
        in.frame_queued = &frame;
        if (!i)
            clock_ns = frame.pts - 200 * MS;
        CHECK_EQ(present_queued(&vo), false, "the frame waits for its window");
        CHECK_EQ(p.queue_period, grid, "the Choreographer's spacing is the grid");
        clock_ns = in.wakeup_pts;
        if (i % 12 == 0)
            p.vsync_sample = EPOCH + ((clock_ns - EPOCH) / grid) * grid;
        CHECK_EQ(present_queued(&vo), true, "the frame is released");
        CHECK_EQ(buffer.timestamp != 0, true, "the release is timed");
        CHECK_EQ((published.vsync - EPOCH) % grid, 0,
                 "every release targets a line of the Choreographer's grid");
        // The first frame has no grid yet (see test_driver_refresh_and_cadence).
        CHECK_EQ(!i || buffer.timestamp - clock_ns >= MEDIACODEC_CODEC_LEAD_NS, true,
                 "the codec still gets its lead");
    }
    CHECK_EQ(resamples > resampled, true, "a first display mode asks for a fresh sample");

    // SurfaceFlinger refits its model by microseconds, and a Pixel's
    // timelines fall back to the mode's spacing from one sample to the next.
    // The sample the sampler took with the new spacing stays good: every
    // release stays snapped, without asking for another.
    const int64_t spacings[] = {grid + 6000, mode, grid};
    for (int i = 0; i < 3; i++) {
        resampled = resamples;
        vsync_sampler.vsync_spacing = spacings[i];
        AVMediaCodecBuffer next = {.pts = llround((48 + i) * duration / 1e3)};
        struct mp_image image = {.pts = (48 + i) * duration / 1e9,
                                 .planes[3] = &next, .refs = 1};
        struct vo_frame frame = {.current = &image, .frame_id = 49 + i,
            .pts = EPOCH + 1000 * MS + (48 + i) * duration, .duration = duration};
        in.frame_queued = &frame;
        if (!present_queued(&vo)) {
            clock_ns = in.wakeup_pts;
            CHECK_EQ(present_queued(&vo), true, "the frame after a new spacing is released");
        }
        CHECK_EQ(p.queue_period, spacings[i] == mode ? mode : spacings[i],
                 "the grid follows the timelines");
        CHECK_EQ(resamples, resampled, "a new spacing is not a new display mode");
        CHECK_EQ(published.vsync != 0, true, "the release after a new spacing stays snapped");
    }
    vsync_sampler.vsync_period = vsync_sampler.vsync_spacing = 0;
    vsync_sampler.client = NULL;
}

static void test_releases_keep_their_grid_through_an_excursion(void)
{
    // Plezy #2654 at the release: 24 fps on a 60 Hz projector, resampled
    // every 13 frames, and one resample 0.42 of a vsync off the grid.
    // Preparation and release both read the excursion; neither aims a frame
    // off the grid.
    const int64_t period = 16666667;
    struct priv p = {.vsync_attached = true, .osd_threads_created = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, period, 0};
    rendered_source = "ndk";
    rendered_scripted = rendered_drains = 0;
    const int64_t duration = llround(1e9 / 24);
    for (int i = 0; i < 52; i++) {
        AVMediaCodecBuffer buffer = {.pts = llround(i * duration / 1e3)};
        struct mp_image image = {.pts = i * duration / 1e9, .planes[3] = &buffer,
                                 .refs = 1};
        struct vo_frame frame = {.current = &image, .frame_id = 1 + i,
            .pts = EPOCH + 1000 * MS + i * duration, .duration = duration};
        in.frame_queued = &frame;
        if (!i)
            clock_ns = frame.pts - 200 * MS;
        CHECK_EQ(present_queued(&vo), false, "the frame waits for its window");
        clock_ns = in.wakeup_pts;
        if (i % 13 == 0) {
            p.vsync_sample = EPOCH + ((clock_ns - EPOCH) / period) * period;
            if (i == 26)
                p.vsync_sample += period * 42 / 100;
        }
        CHECK_EQ(present_queued(&vo), true, "the frame is released");
        CHECK_EQ(buffer.timestamp != 0, true, "the release is timed");
        CHECK_EQ((published.vsync - EPOCH) % period, 0,
                 "every release targets a vsync of the grid");
        // The first frame has no grid yet (see test_driver_refresh_and_cadence).
        if (i && buffer.timestamp - clock_ns < MEDIACODEC_CODEC_LEAD_NS) {
            fprintf(stderr, "FAIL: frame %d submitted %" PRId64 "us before its "
                    "timestamp\n", i, (buffer.timestamp - clock_ns) / 1000);
            exit(1);
        }
    }
}

static void test_drop_pause_redraw_resume(void)
{
    const int64_t period = 40 * MS, base = EPOCH + 1000 * MS;
    struct priv p = {.vsync_attached = true, .osd_threads_created = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, period, 0};
    AVMediaCodecBuffer a = {0}, b = {0}, c = {0};
    struct mp_image images[] = {
        {.pts = 20, .planes[3] = &a, .refs = 1},
        {.pts = 20.04, .planes[3] = &b, .refs = 1},
        {.pts = 20.08, .planes[3] = &c, .refs = 1},
    };
    struct vo_frame frame = {.current = &images[0], .frame_id = 10,
        .pts = base + period / 2 - MS, .duration = period};
    for (uint64_t i = 1; i < 10; i++)
        osd_cadence_observe(&p.cadence, i, 20 - (10 - i) * 0.04);
    in.frame_queued = &frame;
    clock_ns = frame.pts - 120 * MS;
    CHECK_EQ(present_queued(&vo), false, "prepare A");
    clock_ns = in.wakeup_pts;
    p.vsync_sample = base - 2 * period;
    CHECK_EQ(present_queued(&vo), true, "present A");

    frame = (struct vo_frame){.current = &images[1], .frame_id = 11,
        .pts = base + period + period / 2 + MS, .duration = period};
    in.frame_queued = &frame;
    // At 25 Hz the codec window is wider than one frame, so B's window is
    // already open when A is submitted. Preparation on its own must still
    // never touch the codec: the core can drop this frame before draw/flip.
    CHECK_EQ(prepare_frame(&vo, &frame) > 0, 1, "prepare B without submitting it");
    // Exercise the production cancellation notification used by the core drop
    // branch. There must be no codec release until the later full redraw.
    in.frame_queued = NULL;
    prepare_frame(&vo, NULL);
    CHECK_EQ(b.releases, 0, "dropping preparation does not render the buffer");
    double media_delta = osd_cadence_delta(&p.cadence);
    int64_t preparation_lead = p.queue_offset;

    // Core dropped B without draw/flip, then do_redraw gives its exact sentinel
    // shape: full redraw has redraw=false, repeat=false and still=true.
    frame = (struct vo_frame){.current = &images[1], .frame_id = 11,
                              .still = true, .pts = 0, .duration = -1};
    draw_frame(&vo, &frame);
    flip_page(&vo);
    CHECK_EQ(b.releases, 1, "previously dropped still buffer becomes visible");
    CHECK_EQ(b.timestamp, 0, "synthetic still presents immediately");
    CHECK_EQ(requested.pts * 1000, 20040, "still subtitle pose uses image pts");
    CHECK_EQ(published.seq, requested.seq, "still pose matches submitted buffer");
    CHECK_EQ(llround(osd_cadence_delta(&p.cadence) * 1e9),
             llround(media_delta * 1e9),
             "synthetic still preserves OSD pre-render cadence");
    CHECK_EQ(p.queue_offset, preparation_lead, "synthetic duration cannot shrink queue");
    draw_frame(&vo, &frame);
    flip_page(&vo);
    CHECK_EQ(b.releases, 1, "repeated full redraw does not resubmit still buffer");
    frame.redraw = true;
    draw_frame(&vo, &frame);
    flip_page(&vo);
    CHECK_EQ(b.releases, 1, "ordinary OSD redraw does not resubmit codec buffer");

    frame = (struct vo_frame){.current = &images[2], .frame_id = 12,
        .pts = base + 2 * period + period / 2 + MS, .duration = period};
    in.frame_queued = &frame;
    clock_ns = frame.pts - 160 * MS;
    CHECK_EQ(present_queued(&vo), false, "resume prepares C");
    clock_ns = in.wakeup_pts;
    p.vsync_sample = base;
    CHECK_EQ(present_queued(&vo), true, "resume presents C");
    CHECK_EQ(c.timestamp, base + 2 * period - period * 8 / 10,
             "resume keeps pre-drop cadence and midpoint preference");
    for (size_t i = 0; i < 3; i++)
        CHECK_EQ(images[i].refs, 1, "redraw/resume balances image ownership");
    reset_video(&vo);
    CHECK_EQ(p.timing.frame_id, 0, "real seek/reconfig still resets timing");
    CHECK_EQ(p.cadence.have_last, false, "real seek/reconfig resets OSD cadence");
}

// Admission is decided in mp_time, the presentation timestamp in
// CLOCK_MONOTONIC. mpv reads CLOCK_MONOTONIC_RAW where it can, so the two
// are neither equal nor rate-locked; the codec window has to survive the
// conversion with the offset moving in either direction.
static void test_clock_domain_drift(void)
{
    const int64_t period = 16666667, duration = 41708333;
    const int64_t drifts[] = {37 * MS, -37 * MS};
    for (size_t d = 0; d < sizeof(drifts) / sizeof(drifts[0]); d++) {
        struct priv p = {.vsync_attached = true};
        struct vo_internal in = {0};
        struct vo vo = {&p, &in, &driver, period, 0};
        for (int i = 0; i < 24; i++) {
            AVMediaCodecBuffer buffer = {0};
            struct mp_image image = {.pts = i * 0.0417,
                                     .planes[3] = &buffer, .refs = 1};
            struct vo_frame frame = {.current = &image, .frame_id = 500 + i,
                .pts = EPOCH + 1000 * period + i * duration, .duration = duration};
            in.frame_queued = &frame;
            clock_offset_ns = drifts[d] + (d ? -i : i) * INT64_C(1000);
            if (!i)
                clock_ns = frame.pts - 500 * MS;
            CHECK_EQ(present_queued(&vo), false, "drifting clocks still wait");
            clock_ns = in.wakeup_pts;
            int64_t mono = monotonic_now_ns();
            p.vsync_sample = EPOCH + ((mono - EPOCH) / period) * period;
            CHECK_EQ(present_queued(&vo), true, "drifting clocks admit");
            CHECK_EQ(buffer.releases, 1, "one submission per frame");
            int64_t window = monotonic_to_mp_time_ns(buffer.timestamp) - clock_ns;
            if (!buffer.timestamp || (i && window < 2 * period)) {
                fprintf(stderr, "FAIL: drift %+" PRId64 "ms frame %d submitted %"
                        PRId64 "us before its timestamp\n",
                        drifts[d] / MS, i, window / 1000);
                exit(1);
            }
        }
    }
    clock_offset_ns = 0;
}

// Playback speed reaches the VO only as vo_frame.duration. A change past the
// cadence tolerance re-anchors the prediction mid-stream; admission must
// re-evaluate with it and keep the codec window on both sides.
static void test_speed_change_admission(void)
{
    const int64_t period = 16666667;
    const int64_t durations[] = {41708333, 41708333, 41708333, 41708333,
                                 20854166, 20854166, 20854166, 20854166};
    struct priv p = {.vsync_attached = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, period, 0};
    int64_t pts = EPOCH + 1000 * period;
    clock_ns = pts - 500 * MS;
    for (size_t i = 0; i < sizeof(durations) / sizeof(durations[0]); i++) {
        AVMediaCodecBuffer buffer = {0};
        struct mp_image image = {.pts = 30 + 0.04 * (double)i,
                                 .planes[3] = &buffer, .refs = 1};
        struct vo_frame frame = {.current = &image, .frame_id = 700 + i,
            .pts = pts, .duration = (double)durations[i]};
        in.frame_queued = &frame;
        CHECK_EQ(present_queued(&vo), false, "speed change still waits");
        clock_ns = in.wakeup_pts;
        p.vsync_sample = EPOCH + ((clock_ns - EPOCH) / period) * period;
        CHECK_EQ(present_queued(&vo), true, "speed change admits");
        int64_t window = monotonic_to_mp_time_ns(buffer.timestamp) - clock_ns;
        if (!buffer.timestamp || (i && window < 2 * period)) {
            fprintf(stderr, "FAIL: %" PRId64 "us frame submitted %" PRId64
                    "us before its timestamp\n", durations[i] / 1000,
                    window / 1000);
            exit(1);
        }
        pts += durations[i];
    }
}

// Preparation runs with the VO lock released, so a seek can discard the
// queued frame inside that window. The core must not arm a wakeup for a
// frame that no longer exists, and nothing may reach the codec.
static void test_seek_during_preparation(void)
{
    struct priv p = {.osd_threads_created = true, .vsync_attached = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, 40 * MS, 0};
    AVMediaCodecBuffer buffer = {0};
    struct mp_image image = {.pts = 5, .planes[3] = &buffer, .refs = 1};
    struct vo_frame frame = {.current = &image, .frame_id = 1,
                             .pts = EPOCH + 1000 * MS, .duration = 40 * MS};
    in.frame_queued = &frame;
    clock_ns = frame.pts - 300 * MS;
    seek_victim = &in;
    mp_mutex_lock(&in.lock);
    CHECK_EQ(prepare_queued_frame(&vo), 1, "a discarded frame cannot hold the core");
    mp_mutex_unlock(&in.lock);
    CHECK_EQ(in.wakeup_pts, 0, "no wakeup is armed for a frame that was dropped");
    CHECK_EQ(buffer.releases, 0, "nothing is submitted for a discarded frame");
    CHECK_EQ(in.lock, 0, "balanced locking across the discard");
    CHECK_EQ(image.refs, 1, "balanced image ownership across the discard");
}

// The deadline preparation asks for can expire between prepare_queued_frame's
// own check and the VO loop's clock sample, which is taken after render_frame
// returns. Retiring it into an idle sleep while the frame is still queued is
// how the VO stops presenting for minutes: only render_frame can admit that
// frame, wakeup_core wakes the playback core rather than this thread, and the
// core cannot hand over another frame while frame_queued is occupied.
static void test_expired_deadline_does_not_idle_the_vo(void)
{
    struct priv p = {.osd_threads_created = true, .vsync_attached = true};
    struct vo_internal in = {0};
    struct vo vo = {&p, &in, &driver, 40 * MS, 0};
    AVMediaCodecBuffer buffer = {0};
    struct mp_image image = {.pts = 9, .planes[3] = &buffer, .refs = 1};
    struct vo_frame frame = {.current = &image, .frame_id = 1,
                             .pts = EPOCH + 1000 * MS, .duration = 40 * MS};
    in.frame_queued = &frame;
    clock_ns = frame.pts - 300 * MS;
    p.vsync_sample = frame.pts - 2 * 40 * MS;
    CHECK_EQ(present_queued(&vo), false, "the frame is deferred, not submitted");
    CHECK_EQ(in.wakeup_pts != 0, 1, "preparation armed a deadline");

    // The VO thread is preempted between prepare_queued_frame's check and the
    // loop's own mp_time_ns(), so the deadline is already in the past here.
    clock_ns = in.wakeup_pts + MS;
    int64_t now = mp_time_ns();
    const int64_t idle = now + 1000 * 1000 * MS; // render_frame returned false
    unsigned wakeups = core_wakeups;
    CHECK_EQ(vo_wakeup_deadline(&vo, now, idle), now,
             "an expired deadline with a frame still queued re-runs at once");
    CHECK_EQ(in.wakeup_pts, 0, "the expired deadline is retired");
    CHECK_EQ(core_wakeups, wakeups + 1, "the playback core is still woken");
    CHECK_EQ(buffer.releases, 0, "nothing was submitted by the deadline itself");
    CHECK_EQ(present_queued(&vo), true, "the immediate re-run admits the frame");
    CHECK_EQ(buffer.releases, 1, "and submits it exactly once");

    // With nothing queued the same expiry must still fall through to the idle
    // sleep; turning that into a busy loop would burn the VO thread.
    in.wakeup_pts = now - MS;
    CHECK_EQ(vo_wakeup_deadline(&vo, now, idle), idle,
             "an expired deadline with no queued frame keeps the idle sleep");
    CHECK_EQ(in.wakeup_pts, 0, "and is retired too");

    // An unexpired deadline is the ordinary case and must simply shorten it.
    in.wakeup_pts = now + 5 * MS;
    CHECK_EQ(vo_wakeup_deadline(&vo, now, idle), now + 5 * MS,
             "a live deadline shortens the wait");
    CHECK_EQ(in.wakeup_pts, now + 5 * MS, "and is kept");
    CHECK_EQ(image.refs, 1, "balanced image ownership");
}

// A frame of a new size waits until the VO is done with the one before it. By
// then the VO thread sleeps with no deadline left, as preparation replaced the
// frame end vo_queue_frame() had armed: asking for the wakeup must rouse it,
// or a file without audio stands still at a resolution change.
static void test_wakeup_on_done_reaches_a_sleeping_vo(void)
{
    struct priv p = {0};
    struct vo_frame frame = {.pts = EPOCH, .duration = 40 * MS};
    struct vo_internal in = {.current_frame = &frame, .hasframe = true};
    struct vo vo = {&p, &in, &driver, 40 * MS, 0};
    unsigned core = core_wakeups, thread = vo_wakeups;

    clock_ns = frame.pts + 10 * MS;
    vo_request_wakeup_on_done(&vo);
    CHECK_EQ(in.wakeup_on_done, true, "the frame is still up, the core waits");
    CHECK_EQ(vo_wakeups, thread + 1, "and the VO thread wakes to time its end");
    CHECK_EQ(core_wakeups, core, "the core is not woken early");

    in.wakeup_on_done = false;
    clock_ns = frame.pts + frame.duration;
    vo_request_wakeup_on_done(&vo);
    CHECK_EQ(in.wakeup_on_done, false, "the frame is over, nothing to wait for");
    CHECK_EQ(core_wakeups, core + 1, "and the core goes on at once");
    CHECK_EQ(in.lock, 0, "balanced locking");
}

int main(void)
{
    test_raw_deadline_jitter();
    test_sample_phase_jitter();
    test_mixed_refresh_cadence();
    test_hysteresis_boundaries();
    test_raw_clock_drift();
    test_skipped_frame_ids();
    test_explicit_reset();
    test_cadence_boundaries();
    test_release_survives_late_submission();
    test_late_frames_keep_cadence();
    test_release_discontinuities();
    test_preparation_does_not_submit_early();
    test_a_settled_osd_is_left_asleep();
    test_driver_refresh_and_cadence();
    test_refresh_transition_and_late_frame();
    test_choreographer_period_and_cadence_across_a_switch();
    test_choreographer_grid_rules();
    test_choreographer_excursions_never_reach_a_release();
    test_choreographer_step_is_followed_a_resample_late();
    test_choreographer_drift_is_not_an_excursion();
    test_choreographer_grid_restarts();
    test_releases_follow_an_off_mode_choreographer();
    test_releases_keep_their_grid_through_an_excursion();
    test_drop_pause_redraw_resume();
    test_clock_domain_drift();
    test_speed_change_admission();
    test_seek_during_preparation();
    test_expired_deadline_does_not_idle_the_vo();
    test_wakeup_on_done_reaches_a_sleeping_vo();
    test_stats_log_on_failure_or_heartbeat();
    test_present_reports_match_intents();
    test_flip_records_intents_and_drains_reports();
    puts("PASS: MediaCodec cadence, production admission/draw/flip, the codec "
         "window across clock drift and speed changes, refresh transitions, "
         "dropped still redraw/resume, Choreographer grid excursions, sparse "
         "statistics and video-plane presentation feedback");
    return 0;
}
