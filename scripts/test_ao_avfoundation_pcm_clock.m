// Behavioral test for the clock of ao_avfoundation's PCM sink
// (patches/mpv/pool/0058-avfoundation-start-the-pcm-clock-over-audio-it-holds.patch,
// 0059-avfoundation-log-the-pcm-clock-and-fence-its-observer.patch):
// start() puts the first audio in the renderer before the synchronizer runs,
// an automatic flush of a playing sink feeds the renderer again without
// touching the synchronizer's rate, a clock stopped from outside is left to
// the player, a reset after EOF still stops the clock, and a notification
// that reaches the observer after uninit() finds no AO. It drives the driver the way mpv does,
// against a real, muted AVSampleBufferAudioRenderer. The renderer takes audio
// whether or not an output device plays it, so nothing here waits for the
// clock to move. Run scripts/test_ao_avfoundation_pcm_clock.sh, which builds it
// against the patched mpv source.

#include <dispatch/dispatch.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "audio/out/ao_avfoundation.m"

// The parts of mpv the driver calls.
static _Atomic int reads;
// Per read: the synchronizer's rate, and how far ahead of now the driver told
// mpv the audio ends.
static float read_rate[4096];
static int64_t read_lead_ns[4096];
static dispatch_semaphore_t read_signal;
static _Atomic int rate_changes;
// The core has no more audio: for now, or (at_eof) for good.
static _Atomic bool dry, at_eof;
static _Atomic int streaming_stops;
int64_t mp_time_ns(void) { return clock_gettime_nsec_np(CLOCK_UPTIME_RAW); }
void ao_request_reload(struct ao *ao) { abort(); }
void ao_request_pcm_fallback(struct ao *ao) { abort(); }
bool ao_stop_streaming(struct ao *ao) { streaming_stops++; return true; }
void ao_set_end_time_ns(struct ao *ao, int64_t out_time_ns) { abort(); }
bool af_fmt_is_spdif(int format) { return false; }
int af_fmt_to_bytes(int format) { return 4; }
int af_fmt_from_planar(int format) { return format; }
bool af_fmt_is_planar(int format) { return false; }
void *(ta_alloc_size)(void *ta_parent, size_t size) { return calloc(1, size); }
void *ta_dbg_set_loc(void *ptr, const char *name) { return ptr; }
void ta_free(void *ptr) { free(ptr); }
const m_option_type_t m_option_type_bool = {0}, m_option_type_double = {0};
void ca_get_device_list(struct ao *ao, struct ao_device_list *list) { abort(); }
CFStringRef cfstr_from_cstr(const char *str) { abort(); }
char *cfstr_get_cstr(const CFStringRef cfstr) { return strdup("notification"); }
void mp_msg(struct mp_log *log, int lev, const char *format, ...) {}

// 32-bit stereo at 48 kHz, interleaved.
void ca_fill_asbd(struct ao *ao, AudioStreamBasicDescription *asbd)
{
    *asbd = (AudioStreamBasicDescription){
        .mSampleRate = ao->samplerate,
        .mFormatID = kAudioFormatLinearPCM,
        .mFormatFlags = kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked,
        .mBytesPerPacket = 4 * ao->channels.num,
        .mFramesPerPacket = 1,
        .mBytesPerFrame = 4 * ao->channels.num,
        .mChannelsPerFrame = ao->channels.num,
        .mBitsPerChannel = 32,
    };
}

AudioChannelLayout *ca_get_acl(struct ao *ao, size_t *out_layout_size)
{
    AudioChannelLayout *layout = calloc(1, sizeof(*layout));
    layout->mChannelLayoutTag = kAudioChannelLayoutTag_Stereo;
    *out_layout_size = sizeof(*layout);
    return layout;
}

// Silence, as much as asked for, unless the core is dry.
int ao_read_data(struct ao *ao, void **data, int samples, int64_t out_time_ns,
                 bool *eof, bool pad_silence, bool blocking)
{
    struct priv *p = ao->priv;
    memset(data[0], 0, samples * ao->sstride);
    int n = reads;
    if (n < MP_ARRAY_SIZE(read_rate)) {
        read_rate[n] = p->synchronizer.rate;
        read_lead_ns[n] = out_time_ns - mp_time_ns();
    }
    reads = n + 1;
    dispatch_semaphore_signal(read_signal);
    *eof = dry && at_eof;
    return dry ? 0 : samples;
}

// The system notification handlers run on the driver's queue, after the
// call that posted them.
static void drain(struct priv *p)
{
    dispatch_sync(p->queue, ^{});
}

static _Atomic int late_calls;
static void late_handler(struct ao *ao, NSNotification *notification)
{
    late_calls++;
}

static int failures;
#define CHECK(cond, ...) do { \
    if (!(cond)) { failures++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } \
} while (0)

// A muted stereo output, as ao_init() opens one.
static struct ao *open_ao(void)
{
    struct ao *ao = calloc(1, sizeof(*ao));
    struct priv *p = calloc(1, sizeof(*p));
    *p = *(const struct priv *)audio_out_avfoundation.priv_defaults;
    ao->priv = p;
    ao->format = AF_FORMAT_S32;
    ao->samplerate = 48000;
    ao->channels.num = 2;
    ao->sstride = 8;
    atomic_store(&ao->gain, 1.0f);
    if (audio_out_avfoundation.init(ao) < 0)
        return NULL;
    bool mute = true;
    audio_out_avfoundation.control(ao, AOCONTROL_SET_MUTE, &mute);
    return ao;
}

// Waits for a read after the first `after` that tells mpv its audio ends at
// most `lead_ns` from now (INT64_MAX: any read). Five seconds without one fail.
static bool read_after(int after, int64_t lead_ns)
{
    for (int n = after;; n++) {
        while (reads <= n) {
            if (dispatch_semaphore_wait(read_signal, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC)))
                return false;
        }
        if (n >= MP_ARRAY_SIZE(read_lead_ns))
            return false;
        if (read_lead_ns[n] <= lead_ns)
            return true;
    }
}

static void *run(void *unused)
{
    @autoreleasepool {
        read_signal = dispatch_semaphore_create(0);
        struct ao *ao = open_ao();
        CHECK(ao, "a PCM output opens");
        if (!ao)
            return NULL;
        struct priv *p = ao->priv;
        // Posted inside setRate: on macOS, on the thread that sets the rate, so every
        // change the driver makes during a call is counted when it returns.
        id observer = [[NSNotificationCenter defaultCenter]
            addObserverForName:AVSampleBufferRenderSynchronizerRateDidChangeNotification
                        object:p->synchronizer queue:nil usingBlock:^(NSNotification *n) {
                            rate_changes++;
                        }];
        const int64_t chunk_ns = MP_TIME_MS_TO_NS(100);

        // start(): the first audio goes in while the clock stands, mpv is
        // told it plays from now, and then the clock runs.
        audio_out_avfoundation.start(ao);
        CHECK(reads >= 1, "start() hands the renderer audio before it returns (%d reads)", (int)reads);
        CHECK(read_rate[0] == 0, "while the clock stands (rate %.1f at the read)", read_rate[0]);
        CHECK(read_lead_ns[0] <= chunk_ns,
              "and tells mpv that audio plays from now (%.3f s ahead)", read_lead_ns[0] / 1e9);
        CHECK(p->synchronizer.rate == 1, "then the clock runs");
        CHECK(read_after(1, INT64_MAX), "and the renderer asks for more");

        // An automatic flush of the playing sink: it is fed again from the
        // clock's current time, and the clock keeps running.
        int changes = rate_changes;
        int before = reads;
        [[NSNotificationCenter defaultCenter]
            postNotificationName:AVSampleBufferAudioRendererWasFlushedAutomaticallyNotification
                          object:p->renderer];
        drain(p);
        CHECK(rate_changes == changes, "an automatic flush leaves the clock's rate alone (%d changes)",
              rate_changes - changes);
        CHECK(p->synchronizer.rate == 1 && p->pcm_started, "the sink still runs");
        CHECK(read_after(before, chunk_ns),
              "and is fed again from now: mpv's clock no longer counts the audio the renderer dropped");

        // A paused sink stops at an automatic flush and starts afresh on
        // resume, its first audio again in before the clock runs.
        audio_out_avfoundation.set_pause(ao, true);
        [[NSNotificationCenter defaultCenter]
            postNotificationName:AVSampleBufferAudioRendererWasFlushedAutomaticallyNotification
                          object:p->renderer];
        drain(p);
        CHECK(!p->pcm_started && p->synchronizer.rate == 0, "a paused sink stops at an automatic flush");
        before = reads;
        audio_out_avfoundation.set_pause(ao, false);
        CHECK(reads > before && read_rate[before] == 0,
              "resuming it reads audio while the clock stands (rate %.1f)", read_rate[before]);
        CHECK(p->pcm_started && p->synchronizer.rate == 1, "then runs the clock");

        // A seek: reset stops the clock, and the next start fills the
        // renderer before the clock runs again.
        audio_out_avfoundation.reset(ao);
        CHECK(!p->pcm_started && p->synchronizer.rate == 0, "a reset stops the clock");
        before = reads;
        audio_out_avfoundation.start(ao);
        CHECK(reads > before && read_rate[before] == 0 && p->synchronizer.rate == 1,
              "a start after a reset fills the renderer before the clock runs");

        // The clock stops without the driver asking (an interruption the
        // player has not paused for yet): the output leaves it to the player,
        // whose pause and resume run it again.
        [p->synchronizer setRate:0];
        drain(p);
        CHECK(p->synchronizer.rate == 0 && p->pcm_started, "a clock stopped from outside stays stopped");
        audio_out_avfoundation.set_pause(ao, true);
        audio_out_avfoundation.set_pause(ao, false);
        CHECK(p->synchronizer.rate == 1, "until the player resumes it");

        // A renderer that is ready for audio the core does not have asks again
        // on a timer instead of at once, over and over, and not at all while
        // paused. (A flush leaves it ready.)
        audio_out_avfoundation.reset(ao);
        dry = true;
        audio_out_avfoundation.start(ao);
        before = reads;
        usleep(500000);
        CHECK(reads > before && reads - before <= 12,
              "a dry core is asked every 50 ms (%d reads in 500 ms)", reads - before);
        audio_out_avfoundation.set_pause(ao, true);
        before = reads;
        usleep(200000);
        CHECK(reads == before, "and not while paused (%d reads)", reads - before);
        audio_out_avfoundation.set_pause(ao, false);
        CHECK(read_after(before, INT64_MAX), "but again on resume");
        dry = false;
        before = reads;
        CHECK(read_after(before + 1, INT64_MAX), "and gives the renderer its audio when it has some");

        // A sink at EOF still plays what the renderer holds, and the core can
        // pause it: it stays started until that audio has played.
        at_eof = true;
        dry = true;
        before = reads;
        CHECK(read_after(before, INT64_MAX), "the core reaches EOF");
        dispatch_sync(p->queue, ^{
            p->end_time_av = CMTimeGetNanoseconds([p->synchronizer currentTime]) + MP_TIME_MS_TO_NS(300);
        });
        before = reads;
        CHECK(read_after(before, INT64_MAX) && p->pcm_started && p->synchronizer.rate == 1 && streaming_stops == 0,
              "a sink that reaches EOF plays out its audio");
        dispatch_sync(p->queue, ^{
            p->end_time_av = 0;
            feed(ao);
        });
        CHECK(!p->pcm_started && streaming_stops == 1, "and ends once it has");
        audio_out_avfoundation.reset(ao);
        CHECK(p->synchronizer.rate == 0, "and a reset after EOF stops the clock");

        [[NSNotificationCenter defaultCenter] removeObserver:observer];
        AVObserver *late = [p->observer retain];
        audio_out_avfoundation.uninit(ao);
        // ao_uninit() frees the AO as soon as uninit() returns. Work that
        // reaches the observer's queue after that finds no AO.
        ao->priv = NULL;
        [late observe:@"test_ao_avfoundation_pcm_clock late" object:nil handler:late_handler];
        [[NSNotificationCenter defaultCenter] postNotificationName:@"test_ao_avfoundation_pcm_clock late"
                                                            object:nil];
        [late invalidate];
        CHECK(late_calls == 0, "a notification after uninit() finds no AO (%d handled)", (int)late_calls);
        [late release];
    }
    return NULL;
}

int main(void)
{
    pthread_t thread;
    pthread_create(&thread, NULL, run, NULL);
    pthread_join(thread, NULL);
    printf(failures ? "%d FAILED\n" : "all passed\n", failures);
    return failures ? 1 : 0;
}
