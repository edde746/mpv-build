// Compile the core's drain, delay and pause functions (audio/out/buffer.c,
// patches/mpv/pool/0247-audio-play-out-what-a-pull-output-has-taken.patch and
// 0248-ao-pause-and-resume-a-pull-output-that-has-taken-its-last-data.patch)
// and check what happens to the audio a pull AO holds after its last read:
// draining plays it out, blocking or not; a pause stops it and a resume plays
// it on; a seek drops it without a wait. The clock is the test's, and a wait
// moves it. test_ao_drain.sh slices the functions out of the patched tree.
#include <assert.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>

#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define MPMIN(a, b) ((a) > (b) ? (b) : (a))
#define MP_TIME_MS_TO_NS(v) ((int64_t)((v) * 1000000LL))
#define MP_TIME_S_TO_NS(v) ((int64_t)((v) * 1000000000.0))
#define MP_TIME_NS_TO_S(v) ((v) / 1e9)
#define MP_VERBOSE(ao, ...) ((void)(ao))
#define MP_WARN(ao, ...) ((void)(ao))
#define MS MP_TIME_MS_TO_NS

typedef struct { int unused; } mp_mutex;
typedef mp_mutex mp_cond;
static int locked;
static void mp_mutex_lock(mp_mutex *m) { (void)m; assert(!locked++); }
static void mp_mutex_unlock(mp_mutex *m) { (void)m; assert(!--locked); }
static int64_t now_ns;
static int64_t mp_time_ns(void) { return now_ns; }

struct mp_pcm_state { double delay; };
struct mp_aframe { int size; };
struct mp_async_queue { int samples; };
static int mp_aframe_get_size(struct mp_aframe *f) { return f->size; }
static int64_t mp_async_queue_get_samples(struct mp_async_queue *q) { return q->samples; }

struct buffer_state {
    mp_mutex lock;
    mp_cond wakeup;
    struct mp_async_queue *queue;
    struct mp_aframe *pending;
    bool playing, paused, streaming, hw_paused, recover_pause, resuming, reading;
    int64_t taken_samples;
    int64_t end_time_ns, queued_time_ns, drain_end_ns;
    struct mp_pcm_state prepause_state;
};
struct ao;
struct ao_driver {
    bool (*write)(struct ao *ao, void **data, int samples); // NULL: a pull AO
    bool (*set_pause)(struct ao *ao, bool paused);
    void (*reset)(struct ao *ao);
    void (*start)(struct ao *ao);
};
struct ao {
    const struct ao_driver *driver;
    struct buffer_state *buffer_state;
    bool stream_silence, untimed;
    int samplerate;
};
static struct mp_async_queue queue;
static struct buffer_state p;
static int resets, pauses, resumes;
static int64_t read_end_ns; // when the AO reads the end of the stream

static void read_end(void)
{
    if (p.playing && !p.paused && now_ns >= read_end_ns) {
        queue.samples = 0;
        p.playing = false;
    }
}
#define mp_cond_wait(c, m) assert(!"a read in progress")
static int mp_cond_timedwait(mp_cond *c, mp_mutex *m, int64_t timeout)
{
    (void)c; (void)m;
    assert(locked && timeout > 0);
    bool signaled = p.playing && read_end_ns <= now_ns + timeout;
    now_ns = signaled ? MPMAX(now_ns, read_end_ns) : now_ns + timeout;
    read_end();
    return !signaled;
}
static void get_dev_state(struct ao *ao, struct mp_pcm_state *state)
{
    (void)ao;
    state->delay = 0;
}
static void ao_wakeup(struct ao *ao) { (void)ao; }
static void ao_start(struct ao *ao) { ao->buffer_state->playing = true; }
static void ao_reset(struct ao *ao)
{
    (void)ao;
    resets++;
    queue.samples = 0;
    p.playing = p.streaming = p.hw_paused = false;
    p.end_time_ns = p.drain_end_ns = 0;
}

#include "buffer_drain.inc"

static bool set_pause(struct ao *ao, bool paused)
{
    (void)ao;
    *(paused ? &pauses : &resumes) += 1;
    return true;
}
static bool write_push(struct ao *ao, void **data, int samples)
{
    (void)ao; (void)data; (void)samples;
    return true;
}
static void reset(struct ao *ao) { (void)ao; }
static void start(struct ao *ao) { (void)ao; assert(!"a paused tail resumes, it does not start"); }

// 1 s into playback: 200 ms wait in the queue, and the device has taken what
// lasts until 8 s after they are gone.
static void setup(void)
{
    now_ns = MS(1000);
    queue.samples = 9600;
    read_end_ns = now_ns + MS(200);
    p = (struct buffer_state){.queue = &queue, .playing = true, .streaming = true,
                              .end_time_ns = now_ns + MS(8200)};
    resets = pauses = resumes = 0;
}

int main(void)
{
    const struct ao_driver pull = {.set_pause = set_pause, .reset = reset, .start = start};
    const struct ao_driver push = {.write = write_push, .set_pause = set_pause, .reset = reset, .start = start};
    struct ao ao = {.driver = &pull, .buffer_state = &p, .samplerate = 48000};

    // ao_drain() returns when the device has played everything.
    setup();
    ao_drain(&ao);
    assert(now_ns == MS(9200) && resets == 1);

    // So does waiting without blocking.
    setup();
    double left;
    while ((left = ao_get_drain_time(&ao)) > 0) {
        assert(now_ns < MS(9200));
        now_ns += MP_TIME_S_TO_NS(MPMIN(left, 0.1));
        read_end();
    }
    assert(now_ns >= MS(9200) && now_ns < MS(9400) && !resets);

    // An AO that never reads the end is not waited for forever.
    setup();
    read_end_ns = INT64_MAX;
    while ((left = ao_get_drain_time(&ao)) > 0)
        now_ns += MP_TIME_S_TO_NS(left);
    assert(now_ns < MS(11000));

    // After a seek or a stop (ao_reset()) there is nothing to wait for.
    setup();
    ao_reset(&ao);
    assert(ao_get_drain_time(&ao) == 0);
    ao_drain(&ao);
    assert(now_ns == MS(1000));

    // A push AO says itself when it has played everything.
    setup();
    ao.driver = &push;
    ao_drain(&ao);
    assert(now_ns == MS(1200));
    assert(ao_get_drain_time(&ao) == 0);
    ao.driver = &pull;

    // A pause after the last read stops the device, and what it holds is still
    // to play for as long as the pause lasts. The resume plays it.
    setup();
    now_ns += MS(1200);
    read_end();
    assert(!p.playing);
    ao_set_paused(&ao, true);
    assert(pauses == 1);
    now_ns += MS(60000);
    left = ao_get_delay(&ao);
    assert(left > 6.999 && left < 7.001);
    ao_set_paused(&ao, false);
    assert(resumes == 1 && p.streaming && p.end_time_ns == now_ns + MS(7000));
    ao_drain(&ao);
    assert(now_ns == MS(2200 + 60000 + 7000));

    // Nothing to resume once it has played.
    setup();
    now_ns += MS(9000);
    read_end();
    ao_set_paused(&ao, true);
    ao_set_paused(&ao, false);
    assert(pauses == 1 && resumes == 0);

    // The AO stops asking for data only while the core has none.
    setup();
    assert(!ao_stop_streaming(&ao) && p.streaming);
    p.playing = false;
    assert(ao_stop_streaming(&ao) && !p.streaming);

    puts("PASS: a pull AO's last audio plays out, pauses and resumes");
    return 0;
}
