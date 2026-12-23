// Behavioral test for the clock of ao_avfoundation's PCM sink
// (patches/mpv/pool/0058-avfoundation-start-the-pcm-clock-over-audio-it-holds.patch,
// 0059-avfoundation-log-the-pcm-clock-and-fence-its-observer.patch):
// start() puts the first audio in the renderer before the synchronizer runs,
// an automatic flush gives the renderer the audio it had not played again, each
// sample once and at its old time, playing, paused or at the end of the stream,
// without touching the synchronizer's rate, a clock stopped from outside is left to
// the player, a reset after EOF still stops the clock, and a notification
// that reaches the observer after uninit() finds no AO. It drives the driver the way mpv does,
// against a real, muted AVSampleBufferAudioRenderer. The renderer takes audio
// whether or not an output device plays it, so nothing here waits for the
// clock to move. Run scripts/test_ao_avfoundation_pcm_clock.sh, which builds it
// against the patched mpv source.

#include <dispatch/dispatch.h>
#include <math.h>
#include <objc/runtime.h>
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

// As much as asked for, unless the core is dry: every sample is its own number
// in the stream, so audio that is lost, repeated or moved shows.
static int32_t next_sample;
int ao_read_data(struct ao *ao, void **data, int samples, int64_t out_time_ns,
                 bool *eof, bool pad_silence, bool blocking)
{
    struct priv *p = ao->priv;
    for (int i = 0; !dry && i < samples; i++) {
        int32_t *frame = (int32_t *)data[0] + 2 * i;
        frame[0] = frame[1] = next_sample++;
    }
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

// What the renderer holds: the buffers it was given since its last flush.
static struct held {
    double pts;
    int32_t first, samples;
} held[4096];
static int num_held, flushes;
static IMP real_enqueue, real_flush;

static void record_enqueue(id self, SEL cmd, CMSampleBufferRef buffer)
{
    struct held *h = &held[num_held < MP_ARRAY_SIZE(held) ? num_held++ : 0];
    h->pts = CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(buffer));
    h->samples = CMSampleBufferGetNumSamples(buffer);
    CMBlockBufferCopyDataBytes(CMSampleBufferGetDataBuffer(buffer), 0, sizeof(h->first), &h->first);
    ((void (*)(id, SEL, CMSampleBufferRef))real_enqueue)(self, cmd, buffer);
}

static void record_flush(id self, SEL cmd)
{
    num_held = 0;
    flushes++;
    ((void (*)(id, SEL))real_flush)(self, cmd);
}

static int failures;
#define CHECK(cond, ...) do { \
    if (!(cond)) { failures++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } \
} while (0)

// The system flushes the renderer without the driver, which then queues more
// audio (more) before it hears of it. Afterwards the renderer must hold every
// sample from the clock's time to the end of what was queued, once, at the time
// it had, and the driver may only have read audio past that end.
static void check_automatic_flush(struct ao *ao, const char *what, bool more)
{
    struct priv *p = ao->priv;
    __block double was_pts, was_end, before;
    __block int32_t was_first, was_next;
    __block int was_flushes;
    dispatch_sync(p->queue, ^{
        struct held *last = &held[num_held - 1];
        was_pts = held[0].pts;
        was_first = held[0].first;
        ((void (*)(id, SEL))real_flush)(p->renderer, @selector(flush));
        if (more) {
            p->end_time_av = llrint((last->pts + last->samples / 48000.0) * 1e9);
#if TARGET_OS_OSX
            int64_t lookahead = p->pcm_lookahead_ns;
            p->pcm_lookahead_ns = INT64_MAX;
            feed(ao);
            p->pcm_lookahead_ns = lookahead;
#else
            feed(ao);
#endif
            last = &held[num_held - 1];
        }
        was_end = last->pts + last->samples / 48000.0;
        was_next = last->first + last->samples;
        was_flushes = flushes;
        before = CMTimeGetSeconds([p->synchronizer currentTime]);
        NSValue *from = [NSValue valueWithCMTime:[p->synchronizer currentTime]];
        [[NSNotificationCenter defaultCenter]
            postNotificationName:AVSampleBufferAudioRendererWasFlushedAutomaticallyNotification
                          object:p->renderer
                        userInfo:@{AVSampleBufferAudioRendererFlushTimeKey: from}];
    });
    drain(p);
    dispatch_sync(p->queue, ^{
        double after = CMTimeGetSeconds([p->synchronizer currentTime]);
        CHECK(flushes == was_flushes + 1, "%s: the renderer is emptied once (%d times)",
              what, flushes - was_flushes);
        CHECK(num_held > 0, "%s: the renderer gets its audio again", what);
        if (!num_held)
            return;
        // Whole if the clock had not reached it, else cut at the clock.
        CHECK(held[0].pts >= MPMAX(before, was_pts) - 1e-4 && held[0].pts <= MPMAX(after, was_pts) + 1e-4,
              "%s: from the clock's time on (%.4f s, the clock went %.4f to %.4f s)",
              what, held[0].pts, before, after);
        int32_t next = held[0].first;
        for (int i = 0; i < num_held; i++) {
            double pts = was_pts + (held[i].first - was_first) / 48000.0;
            CHECK(held[i].first == next, "%s: buffer %d goes on at sample %d (at %d)",
                  what, i, next, held[i].first);
            CHECK(fabs(held[i].pts - pts) < 1e-4, "%s: buffer %d has its old time %.4f s (%.4f s)",
                  what, i, pts, held[i].pts);
            next = held[i].first + held[i].samples;
        }
        CHECK(next >= was_next, "%s: to the end of what was queued (%d of %d samples)", what, next, was_next);
        CHECK(p->end_time_av >= llrint(was_end * 1e9) - 100000,
              "%s: and mpv is told of no gap (%.4f s, had %.4f s)", what, p->end_time_av / 1e9, was_end);
    });
}

// A muted stereo output, as ao_init() opens one.
static struct ao *open_ao(void)
{
    struct ao *ao = calloc(1, sizeof(*ao));
    struct priv *p = calloc(1, sizeof(*p));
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
        real_enqueue = method_setImplementation(
            class_getInstanceMethod(AVSampleBufferAudioRenderer.class, @selector(enqueueSampleBuffer:)),
            (IMP)record_enqueue);
        real_flush = method_setImplementation(
            class_getInstanceMethod(AVSampleBufferAudioRenderer.class, @selector(flush)), (IMP)record_flush);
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

        // An automatic flush of the playing sink, with and without audio
        // queued since: the clock runs on over the same audio.
        int changes = rate_changes;
        check_automatic_flush(ao, "playing", false);
        check_automatic_flush(ao, "playing, audio queued since", true);
        CHECK(rate_changes == changes, "an automatic flush leaves the clock's rate alone (%d changes)",
              rate_changes - changes);
        CHECK(p->synchronizer.rate == 1 && p->pcm_started, "the sink still runs");

        // Audio that has played is let go: with the clock moved to the end of
        // what is queued, only what was read since is kept.
        int before = reads;
        dispatch_sync(p->queue, ^{
            [p->synchronizer setRate:1 time:CMTimeFromNanoseconds(p->end_time_av)];
        });
        CHECK(read_after(before + 1, INT64_MAX), "a renderer that ran out asks for more");
        dispatch_sync(p->queue, ^{
            double left = p->end_time_av / 1e9 - CMTimeGetSeconds([p->synchronizer currentTime]);
            CHECK(p->pcm_queued.count <= left / 0.1 + 2, "%d buffers kept for %.1f s of audio",
                  (int)p->pcm_queued.count, left);
        });

        // A paused sink gets its audio back too, reads none, and plays on from
        // where it stood.
        audio_out_avfoundation.set_pause(ao, true);
        before = reads;
        check_automatic_flush(ao, "paused", false);
        usleep(100000);
        CHECK(reads == before && p->synchronizer.rate == 0,
              "a paused sink stays paused at an automatic flush (%d reads, rate %.1f)",
              reads - before, p->synchronizer.rate);
        int empties = flushes;
        audio_out_avfoundation.set_pause(ao, false);
        CHECK(p->pcm_started && p->synchronizer.rate == 1 && flushes == empties,
              "resuming it runs the clock over the audio it holds");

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
        [p->synchronizer setRate:0];
        check_automatic_flush(ao, "past the last read", false);
        [p->synchronizer setRate:1];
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
