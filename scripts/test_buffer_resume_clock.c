// Compile the core's ao_set_paused (audio/out/buffer.c) for a pull AO with a
// hardware pause, and check when the resume restarts the core's audio clock:
// once the driver's set_pause(false) has returned, since ao_audiotrack holds
// it until a passthrough track's playhead moves again (Plezy #2302). What the
// worker reads while the driver holds it (ao_read_data) is added.
// test_audiotrack_timing.sh slices the function out of the patched tree.
#include <assert.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>

#define MP_TIME_MS_TO_NS(v) ((int64_t)((v) * 1000000LL))
#define MP_TIME_S_TO_NS(v) ((int64_t)((v) * 1000000000.0))
#define mp_assert assert

typedef pthread_mutex_t mp_mutex;
typedef pthread_cond_t mp_cond;
static void mp_cond_broadcast(mp_cond *c) { assert(!pthread_cond_broadcast(c)); }
static void mp_cond_wait(mp_cond *c, mp_mutex *m) { assert(!pthread_cond_wait(c, m)); }
static int mp_mutex_trylock(mp_mutex *m) { return pthread_mutex_trylock(m); }
static void mp_mutex_lock(mp_mutex *m) { assert(!pthread_mutex_lock(m)); }
static void mp_mutex_unlock(mp_mutex *m) { assert(!pthread_mutex_unlock(m)); }
static int64_t now_ns;
static int64_t mp_time_ns(void) { return now_ns; }

// The members ao_set_paused touches, with buffer.c's names.
struct mp_pcm_state { int unused; };
struct buffer_state {
    mp_mutex lock;
    mp_cond wakeup;
    bool playing, paused, streaming, hw_paused, recover_pause, resuming, reading;
    int64_t taken_samples, end_time_ns, queued_time_ns, drain_end_ns;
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
    int samplerate, num_planes, sstride, format;
    void (*wakeup_cb)(void *ctx);
    void *wakeup_ctx;
};

static void get_dev_state(struct ao *ao, struct mp_pcm_state *state)
{
    (void)ao; (void)state;
    assert(!"a pull AO has no device state to save");
}
static void ao_wakeup(struct ao *ao) { (void)ao; }

// The queue always has what a read asks for.
static void take_frames(struct ao *ao, int samples, bool *eof)
{
    (void)eof;
    ao->buffer_state->taken_samples += samples;
}
static int copy_taken(struct ao *ao, void **data, int samples)
{
    (void)ao; (void)data;
    return samples;
}
static void af_fill_silence(void *dst, size_t bytes, int format) { (void)dst; (void)bytes; (void)format; }
static void ao_post_process_data(struct ao *ao, void **data, int samples) { (void)ao; (void)data; (void)samples; }

#include "buffer_pause.inc"

// The device takes this long to play again after the resume is asked for.
#define RESTART_NS MP_TIME_MS_TO_NS(60)
static int64_t resumed_at;
static int pauses, resumes;
static int resume_reads; // samples the worker reads before the device plays

static bool set_pause(struct ao *ao, bool paused)
{
    (void)ao;
    if (paused) {
        pauses++;
    } else {
        if (resume_reads) {
            // The end the worker knows of leaves the restart out.
            struct buffer_state *p = ao->buffer_state;
            int64_t end = now_ns + p->queued_time_ns + MP_TIME_MS_TO_NS(32);
            assert(ao_read_data(ao, NULL, resume_reads, end, NULL, false, true) == resume_reads);
        }
        now_ns += RESTART_NS;
        resumed_at = now_ns;
        resumes++;
    }
    return true;
}
static void reset(struct ao *ao) { (void)ao; assert(!"a hardware pause does not reset"); }
static void start(struct ao *ao) { (void)ao; assert(!"a hardware resume does not start"); }

int main(void)
{
    const struct ao_driver driver = {.set_pause = set_pause, .reset = reset, .start = start};
    struct buffer_state state = {.playing = true, .streaming = true};
    assert(!pthread_mutex_init(&state.lock, NULL));
    assert(!pthread_cond_init(&state.wakeup, NULL));
    struct ao ao = {.driver = &driver, .buffer_state = &state, .samplerate = 48000};

    // 300 ms of audio are in the device when the pause comes.
    now_ns = MP_TIME_MS_TO_NS(1000);
    state.end_time_ns = now_ns + MP_TIME_MS_TO_NS(300);
    ao_set_paused(&ao, true);
    assert(pauses == 1 && state.hw_paused && state.paused);
    assert(state.queued_time_ns == MP_TIME_MS_TO_NS(300));

    now_ns += MP_TIME_MS_TO_NS(5000);
    ao_set_paused(&ao, false);
    assert(resumes == 1 && !state.hw_paused && !state.paused);
    // The 300 ms play out from when the device plays, not from the call.
    assert(state.end_time_ns == resumed_at + MP_TIME_MS_TO_NS(300));

    // A burst read before the device plays goes behind them.
    ao_set_paused(&ao, true);
    int64_t queued = state.queued_time_ns;
    resume_reads = 1536;
    ao_set_paused(&ao, false);
    assert(state.end_time_ns == resumed_at + queued + MP_TIME_MS_TO_NS(32));
    // One read after the resume stamps its own end.
    ao_read_data(&ao, NULL, 1536, 7, NULL, false, true);
    assert(state.end_time_ns == 7 && state.queued_time_ns == queued + MP_TIME_MS_TO_NS(32));

    assert(!pthread_cond_destroy(&state.wakeup));
    assert(!pthread_mutex_destroy(&state.lock));
    puts("PASS: a hardware resume restarts the core's audio clock when the driver returns");
    return 0;
}
