// Compile the core's pull output functions (audio/out/buffer.c, patches/mpv/
// pool/0164-ao-copy-a-pull-outputs-samples-without-the-lock.patch) and read
// while the samples, a taken frame or the output's buffer have to be read back
// into memory: those pages are protected here, and the fault waits before it
// opens them. The core must get its delay meanwhile, with all of the audio in
// it, and a pause or a reset must wait for the read. test_ao_read_lock.sh
// slices the functions out of the patched tree.
#include <assert.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define MPMIN(a, b) ((a) > (b) ? (b) : (a))
#define MP_TIME_MS_TO_NS(v) ((int64_t)((v) * 1000000LL))
#define MP_TIME_S_TO_NS(v) ((int64_t)((v) * 1000000000.0))
#define MP_TIME_NS_TO_S(v) ((v) / 1e9)
#define mp_assert assert
#define TA_FREEP(p) do { talloc_free(*(p)); *(p) = NULL; } while (0)
#define MP_TARRAY_APPEND(ctx, a, n, v) do { \
    (void)(ctx); (a) = realloc((a), ((n) + 1) * sizeof((a)[0])); (a)[(n)++] = (v); } while (0)

typedef pthread_mutex_t mp_mutex;
typedef pthread_cond_t mp_cond;
#define mp_mutex_lock pthread_mutex_lock
#define mp_mutex_unlock pthread_mutex_unlock
#define mp_mutex_trylock pthread_mutex_trylock
#define mp_cond_wait pthread_cond_wait
#define MP_VERBOSE(ao, ...) ((void)(ao))
#define MP_WARN(ao, ...) ((void)(ao))
#define mp_cond_broadcast pthread_cond_broadcast

static int64_t mp_time_ns(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000000LL + t.tv_nsec;
}

static int mp_cond_timedwait(mp_cond *c, mp_mutex *m, int64_t timeout)
{
    struct timespec t;
    clock_gettime(CLOCK_REALTIME, &t);
    int64_t end = t.tv_sec * 1000000000LL + t.tv_nsec + timeout;
    t = (struct timespec){end / 1000000000, end % 1000000000};
    return pthread_cond_timedwait(c, m, &t);
}

enum { PAGE_MAX = 65536, FRAME = 40, FRAMES = 8, FAULT_MS = 300 };
struct mp_aframe { int size; int16_t *samples; };
enum mp_frame_type { MP_FRAME_NONE, MP_FRAME_AUDIO, MP_FRAME_EOF };
struct mp_frame { enum mp_frame_type type; void *data; };

static void talloc_free(void *p) { if (p) ((struct mp_aframe *)p)->size = -1; }
static void mp_frame_unref(struct mp_frame *f) { f->type = MP_FRAME_NONE; }
static int mp_aframe_get_size(struct mp_aframe *f) { return f->size; }
static uint8_t **mp_aframe_get_data_ro(struct mp_aframe *f)
{
    static _Thread_local uint8_t *plane;
    plane = (uint8_t *)f->samples;
    return &plane;
}

// The queue: f_async_queue.c keeps the sizes itself and doesn't read the frames.
struct mp_async_queue { struct mp_frame f[FRAMES + 1]; int num, next; int64_t samples, taken; };
struct mp_pin { struct mp_async_queue *q; };
struct mp_filter { struct mp_pin *pins[1]; };
static struct mp_frame mp_pin_out_read(struct mp_pin *pin)
{
    struct mp_async_queue *q = pin->q;
    if (q->next == q->num)
        return (struct mp_frame){0};
    struct mp_frame f = q->f[q->next++];
    if (f.type == MP_FRAME_AUDIO) {
        q->samples -= FRAME;
        q->taken += FRAME;
    }
    return f;
}
static int64_t mp_async_queue_get_samples(struct mp_async_queue *q) { return q->samples; }
static int64_t mp_async_queue_get_samples_taken(struct mp_async_queue *q) { return q->taken; }
static void mp_async_queue_reset(struct mp_async_queue *q) { q->num = q->next = 0; q->samples = 0; }
static void mp_async_queue_resume_reading(struct mp_async_queue *q) { (void)q; }
static void mp_filter_reset(struct mp_filter *f) { (void)f; }

struct mp_pcm_state { double delay; };
struct buffer_state {
    mp_mutex lock;
    mp_cond wakeup;
    struct mp_async_queue *queue;
    struct mp_filter *filter_root, *input;
    struct mp_aframe *pending;
    bool streaming, playing, paused, hw_paused;
    int64_t end_time_ns, drain_end_ns, queued_time_ns;
    bool resuming, reading;
    struct mp_aframe **taken;
    int num_taken, taken_offset;
    int64_t taken_samples, seen_samples;
    bool recover_pause;
    struct mp_pcm_state prepause_state;
};
struct ao;
struct ao_driver {
    bool (*write)(struct ao *ao, void **data, int samples);
    bool (*set_pause)(struct ao *ao, bool paused);
    void (*reset)(struct ao *ao);
    void (*start)(struct ao *ao);
};
struct ao {
    const struct ao_driver *driver;
    struct buffer_state *buffer_state;
    bool stream_silence, untimed;
    int samplerate, sstride, num_planes, format;
    void (*wakeup_cb)(void *ctx);
    void *wakeup_ctx;
};
static void get_dev_state(struct ao *ao, struct mp_pcm_state *s) { (void)ao; s->delay = 0; }
static void ao_wakeup(struct ao *ao) { (void)ao; }
static void af_fill_silence(void *dst, size_t bytes, int format) { (void)format; memset(dst, 0, bytes); }
static void ao_post_process_data(struct ao *ao, void **data, int n) { (void)ao; (void)data; (void)n; }

#include "buffer_read.inc"

// A page that is out of memory: the first access waits, then goes on.
static char *cold;
static atomic_bool faulting;
static int fault_ms = FAULT_MS;
static void on_fault(int sig, siginfo_t *info, void *ctx)
{
    (void)sig; (void)ctx;
    char *at = info->si_addr;
    if (!cold || at < cold || at >= cold + PAGE_MAX)
        _exit(99);
    atomic_store(&faulting, true);
    usleep(fault_ms * 1000);
    mprotect(cold, PAGE_MAX, PROT_READ | PROT_WRITE);
}

static int stopped;
static void drv_reset(struct ao *ao) { (void)ao; stopped++; }
static void drv_start(struct ao *ao) { (void)ao; }
static bool drv_pause(struct ao *ao, bool paused) { (void)ao; (void)paused; stopped++; return true; }
static void wakeup(void *ctx) { ++*(int *)ctx; }
static const struct ao_driver driver = {NULL, drv_pause, drv_reset, drv_start};
static struct mp_async_queue queue;
static struct mp_pin pin = {&queue};
static struct mp_filter filter = {{&pin}};
static struct buffer_state p;
static int wakeups;
static struct ao ao = {&driver, &p, false, false, 1000, 2, 1, 0, wakeup, &wakeups};
static struct mp_aframe frames[FRAMES];
static int16_t pcm[FRAME * FRAMES], *out;
static int got;
static int64_t plays_ns; // how long what is read takes to play

static void setup(void)
{
    free(p.taken);
    p = (struct buffer_state){.queue = &queue, .filter_root = &filter, .input = &filter,
                              .playing = true, .streaming = true};
    pthread_mutex_init(&p.lock, NULL);
    pthread_cond_init(&p.wakeup, NULL);
    queue = (struct mp_async_queue){.num = FRAMES, .samples = FRAME * FRAMES};
    for (int n = 0; n < FRAME * FRAMES; n++)
        pcm[n] = n + 1;
    for (int n = 0; n < FRAMES; n++) {
        frames[n] = (struct mp_aframe){FRAME, pcm + n * FRAME};
        queue.f[n] = (struct mp_frame){MP_FRAME_AUDIO, &frames[n]};
    }
    memset(out, 0, PAGE_MAX);
    atomic_store(&faulting, false);
    cold = NULL;
    stopped = got = wakeups = 0;
}

static void *reader(void *arg)
{
    void *data = out;
    got = ao_read_data(&ao, &data, *(int *)arg, mp_time_ns() + plays_ns, NULL, true, true);
    return NULL;
}

// Read 100 samples into or from the cold page, and call fn() during the fault.
static int64_t during(char *page, void (*fn)(void))
{
    cold = page;
    assert(!mprotect(cold, PAGE_MAX, PROT_NONE));
    pthread_t t;
    int samples = 100;
    pthread_create(&t, NULL, reader, &samples);
    while (!atomic_load(&faulting))
        usleep(1000);
    int64_t start = mp_time_ns();
    fn();
    int64_t took = mp_time_ns() - start;
    pthread_join(t, NULL);
    assert(got > 0);
    return took;
}

static double delay;
static bool playing;
static void ask(void) { delay = ao_get_delay(&ao); playing = ao_is_playing(&ao); }
static void pause_it(void) { ao_set_paused(&ao, true); }
static void reset_it(void) { ao_reset(&ao); }

// Until the output is done, as the core asks at the end of a file.
static double drained;
static void drain_time(void)
{
    int64_t start = mp_time_ns();
    while (ao_get_drain_time(&ao) > 0)
        usleep(10000);
    drained = MP_TIME_NS_TO_S(mp_time_ns() - start);
}
static void drain_it(void) { ao_drain(&ao); }

static void check_samples(int from, int n)
{
    for (int i = 0; i < n; i++)
        assert(out[i] == from + i + 1);
}

int main(void)
{
    struct sigaction sa = {.sa_sigaction = on_fault, .sa_flags = SA_SIGINFO};
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGBUS, &sa, NULL);
    const int flags = MAP_PRIVATE | MAP_ANONYMOUS, rw = PROT_READ | PROT_WRITE;
    out = mmap(NULL, PAGE_MAX, rw, flags, -1, 0);
    char *page = mmap(NULL, PAGE_MAX, rw, flags, -1, 0);
    assert(out != MAP_FAILED && page != MAP_FAILED);
    const int64_t quick = MP_TIME_MS_TO_NS(FAULT_MS / 3), slow = MP_TIME_MS_TO_NS(FAULT_MS / 2);

    // The output's buffer, a frame's samples, a frame itself.
    for (int what = 0; what < 3; what++) {
        setup();
        char *where = what ? page : (char *)out;
        if (what == 1) {
            memcpy(page, frames[1].samples, FRAME * 2);
            frames[1].samples = (int16_t *)page;
        } else if (what == 2) {
            struct mp_aframe *f = (struct mp_aframe *)page;
            *f = frames[1];
            queue.f[1].data = f;
        }
        int64_t took = during(where, ask);
        printf("cold %s: the core waited %.0f ms\n",
               (const char *[]){"output buffer", "samples", "frame"}[what], took / 1e6);
        assert(took < quick && got == 100);
        assert(playing && delay > 0.3195 && delay < 0.3205); // all of it, none twice
        check_samples(0, 100);
        assert(p.taken_samples == 20 && queue.samples == 200);
        // The rest of the third frame comes first.
        void *data = out;
        assert(ao_read_data(&ao, &data, 50, 0, NULL, true, true) == 50);
        check_samples(100, 50);
        assert(p.taken_samples == 10);
    }

    // A pause and a reset wait for the read: what it took counts as the device's.
    setup();
    assert(during((char *)out, pause_it) > slow);
    assert(stopped == 1 && p.queued_time_ns && p.taken_samples == 20);
    setup();
    assert(during((char *)out, reset_it) > slow);
    assert(stopped == 1 && !p.playing && !p.num_taken && !p.taken_samples);
    assert(ao_get_delay(&ao) == 0);
    cold = NULL;

    // The last read takes longer than a drain waits for an output that doesn't ask.
    fault_ms = 900;
    setup();
    queue.num = 2, queue.samples = 2 * FRAME;
    during((char *)out, drain_time);
    assert(got == 80 && drained > 0.85 && !p.playing);
    check_samples(0, 80);
    setup();
    queue.num = 2, queue.samples = 2 * FRAME;
    plays_ns = MP_TIME_MS_TO_NS(1200);
    assert(during((char *)out, drain_it) > MP_TIME_MS_TO_NS(1150)); // and what it read plays out
    plays_ns = 0;
    assert(got == 80);
    check_samples(0, 80);
    cold = NULL;
    // That one is still given up on.
    setup();
    int64_t start = mp_time_ns();
    ao_drain(&ao);
    assert(mp_time_ns() - start < MP_TIME_MS_TO_NS(800));
    fault_ms = FAULT_MS;

    // Less than asked for ends the playback, and the rest is silence.
    setup();
    out[330] = 7;
    void *data = out;
    assert(ao_read_data(&ao, &data, 340, 0, NULL, true, true) == 320);
    check_samples(0, 320);
    assert(!out[330] && !p.playing && wakeups == 1 && !p.taken_samples);

    // The end of the file is told once the audio before it is read.
    setup();
    queue.f[queue.num++] = (struct mp_frame){MP_FRAME_EOF, NULL};
    bool eof = true;
    assert(ao_read_data(&ao, &data, 320, 0, &eof, false, true) == 320 && !eof);
    assert(ao_read_data(&ao, &data, 10, 0, &eof, false, true) == 0 && eof);

    // An empty queue, before anything was taken.
    setup();
    queue.num = queue.samples = 0;
    assert(ao_read_data(&ao, &data, 100, 0, NULL, true, true) == 0 && !p.playing);

    // Paused: nothing is taken.
    setup();
    p.paused = true;
    assert(ao_read_data(&ao, &data, 100, 0, NULL, true, true) == 0);
    assert(queue.samples == 320 && p.playing);
    printf("ok\n");
    return 0;
}
