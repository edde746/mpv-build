// Drive the production clock/query/publication code with a deterministic JNI
// clock. A slow query must not move the audible deadline of an already-known
// block. In particular PCM timestamps describe the pre-query extrapolation,
// whereas the playback head and passthrough smoothing describe a later instant.
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>

#define MP_TIME_MS_TO_NS(v) ((int64_t)((v) * 1000000LL))
#define MP_TIME_S_TO_NS(v) ((int64_t)((v) * 1000000000.0))
#define MP_TIME_NS_TO_S(v) ((v) / 1000000000.0)
#define MP_ARRAY_SIZE(v) ((int)(sizeof(v) / sizeof((v)[0])))
#define MPMIN(a, b) ((a) < (b) ? (a) : (b))
#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define MPCLAMP(v, lo, hi) ((v) < (lo) ? (lo) : (v) > (hi) ? (hi) : (v))
// Verbose lines are evaluated and discarded, so their arguments count as used.
static void sink_log(const char *fmt, ...) { (void)fmt; }
#define MP_VERBOSE(ao, ...) sink_log(__VA_ARGS__)
#define MP_WARN(...) ((void)0)

typedef void *jobject, *jbyteArray, *jshortArray, *jfloatArray;
typedef int jint, JNIEnv, mp_thread, mp_mutex, mp_cond;
struct ao {
    void *priv;
    int samplerate, sstride, format;
    struct { int num; } channels;
    bool stream_silence;
};
enum { AF_FORMAT_U8 = 1, AF_FORMAT_S16, AF_FORMAT_S32, AF_FORMAT_FLOAT, AF_FORMAT_FLOATP };
static bool af_fmt_is_float(int format) { return format >= AF_FORMAT_FLOAT; }

static int64_t now_ns, state_delay_ns, head_delay_ns, latency_delay_ns;
// Deliberately different epochs: mixing Android nanoTime with mp_time_ns must
// fail even when both clocks advance at precisely the same rate. nanoTime is
// CLOCK_MONOTONIC, 10 ms off mp_raw_time_ns's CLOCK_MONOTONIC_RAW as NTP
// slewing leaves it: inside the timestamp's distrust slack, so mixing those
// two moves the deadline instead of falling back to the head.
static const int64_t raw_epoch = 987654321000LL;
static const int64_t mono_epoch = 987664321000LL;
static int hardware_rate, hidden_latency_ms;
static uint32_t frame_bias;
static bool zero_head;
static uint32_t dry_head; // a track that ran dry stands here
static int underruns;
static int64_t published_deadline;
static JNIEnv environment;

static int64_t mp_raw_time_ns(void) { return now_ns + raw_epoch; }
static int64_t mp_time_ns_from_raw_time(int64_t raw) { return raw - raw_epoch; }
static int64_t mp_time_ns(void) { return mp_time_ns_from_raw_time(mp_raw_time_ns()); }
static int64_t monotonic_now_ns(void) { return now_ns + mono_epoch; }

static struct { // not const: the production code asks which methods exist
    int getPlayState, getPlaybackHeadPosition, getLatency, getTimestamp, getUnderrunCount;
    int PLAYSTATE_PLAYING;
} AudioTrack = {1, 2, 3, 4, 5, 3};
static const struct {
    int ENCODING_IEC61937, ENCODING_PCM_8BIT, ENCODING_PCM_16BIT, ENCODING_PCM_FLOAT;
} AudioFormat = {13, 3, 2, 4};
static const struct { int framePosition, nanoTime; } AudioTimestamp = {1, 2};

static uint32_t hardware_head(void)
{
    if (dry_head)
        return dry_head;
    return zero_head ? 0 : frame_bias + (uint32_t)(now_ns * hardware_rate / 1000000000LL);
}

static int64_t jni_int(JNIEnv *env, int method)
{
    (void)env;
    switch (method) {
    case 1:
        now_ns += state_delay_ns;
        return AudioTrack.PLAYSTATE_PLAYING;
    case 2:
        now_ns += head_delay_ns;
        return hardware_head();
    case 3:
        now_ns += latency_delay_ns;
        return hidden_latency_ms;
    case 5:
        return underruns;
    default:
        abort();
    }
}

static int64_t jni_long(JNIEnv *env, int field)
{
    (void)env;
    return field == AudioTimestamp.framePosition ? frame_bias + hardware_rate / 2 : mono_epoch + 500000000;
}

#define MP_JNI_GET_ENV(ao) (&environment)
#define MP_JNI_CALL_INT(track, method) jni_int(env, method)
#define MP_JNI_CALL_BOOL(track, method, stamp) ((void)env, false)
#define MP_JNI_GET_LONG(stamp, field) jni_long(env, field)

#include "audiotrack_clock.inc"

static int ao_read_data(struct ao *ao, void **data, int samples, int64_t end,
                        void *pts, bool pad, bool block)
{
    (void)ao; (void)data; (void)pts; (void)pad; (void)block;
    published_deadline = end;
    return samples;
}

static void publish_block(struct ao *ao)
{
    struct priv *p = ao->priv;
    do { // the worker's loop, which the slice may leave
#include "audiotrack_read.inc"
    } while (false);
}

static void expect_deadline(const char *name, int64_t expected)
{
    if (llabs(published_deadline - expected) > 1000) {
        fprintf(stderr, "%s: audible block deadline moved by %.3f ms\n", name,
                (published_deadline - expected) / 1000000.0);
        exit(1);
    }
    printf("PASS: %s\n", name);
}

static void check_query_stall(const char *name, bool raw, bool iec, bool timestamp,
                              int multiplier, uint32_t bias, bool starting)
{
    now_ns = MP_TIME_S_TO_NS(1);
    hardware_rate = 48000;
    frame_bias = bias;
    zero_head = starting;
    hidden_latency_ms = raw || iec || timestamp ? 0 : 120;
    state_delay_ns = MP_TIME_MS_TO_NS(23);
    head_delay_ns = MP_TIME_MS_TO_NS(7);
    // A second blocking query must not replace the head sample's time.
    latency_delay_ns = MP_TIME_MS_TO_NS(70);
    published_deadline = 0;

    const int rate = hardware_rate * multiplier;
    struct priv p = {
        .audiotrack = &environment,
        .format = iec ? AudioFormat.ENCODING_IEC61937 : 1,
        .raw_passthrough = raw,
        .raw_rate_mult = multiplier,
        .timestamp_set = timestamp,
        .timestamp_stable = 20,
        .timestamp_fetched = mp_raw_time_ns(),
        .written_frames = hardware_head() * (uint32_t)multiplier + rate * 3 / 10,
        .chunksize = rate / 50 * 4,
    };
    struct ao ao = {.priv = &p, .samplerate = rate, .sstride = 4};
    // 300 ms already queued, followed by the next 20 ms block. The simulated
    // hardware continues playing while JNI stalls, so this deadline is fixed.
    int64_t expected = now_ns + MP_TIME_MS_TO_NS(320 + hidden_latency_ms);
    if (starting) // head still zero: playback has not begun during the query
        expected += state_delay_ns + head_delay_ns;
    publish_block(&ao);
    expect_deadline(name, expected);
}

// The timestamp was carried on past the last frame written: the track ran dry,
// and its next frame plays a pipeline after it is written. A clock that only
// clamped the timestamp would publish the block as audible at once. Or the
// writer refilled the track meanwhile, and only the track's underrun count
// tells that the timestamp counts a gap as played.
static void check_track_ran_dry(const char *name, uint32_t refilled, int count)
{
    now_ns = MP_TIME_S_TO_NS(1);
    hardware_rate = 48000;
    frame_bias = 0;
    zero_head = false;
    dry_head = 36000;
    underruns = count;
    hidden_latency_ms = 40;
    state_delay_ns = head_delay_ns = latency_delay_ns = 0;
    struct priv p = {
        .audiotrack = &environment,
        .format = AudioFormat.ENCODING_PCM_FLOAT,
        .raw_rate_mult = 1,
        .timestamp_set = true, // 24000 frames at 0.5 s: 48000 by now
        .timestamp_stable = 20,
        .timestamp_fetched = mp_raw_time_ns(),
        .written_frames = dry_head + refilled,
        .chunksize = 960 * 4,
        .size = 24000 * 4,
    };
    struct ao ao = {.priv = &p, .samplerate = 48000, .sstride = 4};
    publish_block(&ao);
    expect_deadline(name, now_ns + MP_TIME_MS_TO_NS(20 + 40) +
                          MP_TIME_S_TO_NS(refilled / 48000.0));
    dry_head = 0;
    underruns = 0;
}

static void check_pcm_format(int format, int channels, bool pcm_float,
                             int expected, int encoding)
{
    struct priv priv = {.cfg_pcm_float = pcm_float}, *p = &priv;
    struct ao instance = {.format = format, .channels = {channels}}, *ao = &instance;
    if (false) {
#include "audiotrack_pcm_format.inc"
    if (ao->format != expected || p->format != encoding) {
        fprintf(stderr, "format %d with %d channels opens as %d (encoding %d)\n",
                format, channels, ao->format, p->format);
        exit(1);
    }
}

int main(void)
{
    for (int channels = 1; channels <= 2; channels++) {
        check_pcm_format(AF_FORMAT_FLOATP, channels, true,
                         AF_FORMAT_FLOAT, AudioFormat.ENCODING_PCM_FLOAT);
        check_pcm_format(AF_FORMAT_FLOAT, channels, false,
                         AF_FORMAT_S16, AudioFormat.ENCODING_PCM_16BIT);
        check_pcm_format(AF_FORMAT_S16, channels, true,
                         AF_FORMAT_S16, AudioFormat.ENCODING_PCM_16BIT);
    }
    for (int channels = 3; channels <= 8; channels++) {
        check_pcm_format(AF_FORMAT_FLOATP, channels, true,
                         AF_FORMAT_S16, AudioFormat.ENCODING_PCM_16BIT);
        check_pcm_format(AF_FORMAT_S32, channels, true,
                         AF_FORMAT_S16, AudioFormat.ENCODING_PCM_16BIT);
    }
    puts("PASS: float opens as float for mono and stereo and as 16 bits above");
    check_query_stall("raw AC3 stays on the media timeline across a slow query",
                      true, false, false, 1, 0, false);
    check_query_stall("IEC 61937 uses the smoothed sample instant",
                      false, true, false, 1, 0, false);
    check_query_stall("E-AC3 carrier scaling survives the 32-bit head wrap",
                      true, false, false, 4, UINT32_MAX - 48000, false);
    check_query_stall("PCM timestamp retains its extrapolation time and mpv epoch",
                      false, false, true, 1, 0, false);
    // The timestamp sits just below the wrap and its extrapolation crosses it.
    check_query_stall("PCM timestamp extrapolates across the 32-bit wrap",
                      false, false, true, 1, UINT32_MAX - 30000, false);
    check_query_stall("PCM fallback retains head time across hidden-latency query",
                      false, false, false, 1, 0, false);
    check_query_stall("zero startup head still supplies a deadline reference",
                      true, false, false, 1, 0, true);
    check_track_ran_dry("PCM timestamp past the frames written gives way to the head",
                        0, 0);
    check_track_ran_dry("PCM timestamp from before an underrun gives way to the head",
                        24000, 1);
    return 0;
}
