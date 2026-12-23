// A MediaCodec decoder and its output Surface, built by
// test_mediacodec_surface.sh. Swapping the Surface under a running decoder
// leaves the video black or crashes on some devices; there the caller must be
// told to recreate the decoder, before the codec is touched. And a decoder
// closed while the player still holds its frames must be off the Surface once
// the last of them is gone: on Android 11 and 12 only stop() waits for that.
#define _POSIX_C_SOURCE 200809L // strdup() under -std=c11 with glibc
#include <errno.h>
#include <inttypes.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define AVERROR(e) (-(e))
#define FF_ARRAY_ELEMS(a) (sizeof(a) / sizeof((a)[0]))
#define av_log(...) ((void)0)

typedef struct FFAMediaCodec FFAMediaCodec;
typedef struct FFAMediaFormat FFAMediaFormat;
typedef struct FFANativeWindow FFANativeWindow;
typedef struct AVCodecContext AVCodecContext;
typedef struct AVBufferRef { uint8_t *data; } AVBufferRef;
enum { AV_HWDEVICE_TYPE_NONE, AV_HWDEVICE_TYPE_MEDIACODEC };
typedef struct AVHWDeviceContext { int type; void *hwctx; } AVHWDeviceContext;
typedef struct AVMediaCodecDeviceContext { void *surface; } AVMediaCodecDeviceContext;

typedef pthread_mutex_t AVMutex;
typedef pthread_cond_t AVCond;
#define ff_mutex_lock(m)    pthread_mutex_lock(m)
#define ff_mutex_unlock(m)  pthread_mutex_unlock(m)
#define ff_mutex_destroy(m) pthread_mutex_destroy(m)
#define ff_cond_destroy(c)  pthread_cond_destroy(c)

typedef struct MediaCodecDecContext {
    atomic_int refcount;
    atomic_int hw_buffer_count;
    char *codec_name;
    FFAMediaCodec *codec;
    FFAMediaFormat *format;
    bool stopped;
    void *surface;
    AVMutex async_lock;
    AVCond async_cond;
    void (*wakeup)(void *opaque);
    void *wakeup_opaque;
    AVBufferRef *device_ref;
    struct { uint64_t recovered, dropped, readmitted; } reorder;
} MediaCodecDecContext;

static AVMutex registry_lock = PTHREAD_MUTEX_INITIALIZER;
static MediaCodecDecContext *registry[4];
static int registry_count;
static void ff_mediacodec_dec_unregister(MediaCodecDecContext *s) { registry_count = 0; }
static void mediacodec_dec_uninit_async(MediaCodecDecContext *s) {}
static void av_buffer_unref(AVBufferRef **ref) { *ref = NULL; }
static void av_free(void *p) { free(p); }

static void av_freep(void *arg)
{
    void *ptr;
    memcpy(&ptr, arg, sizeof(ptr));
    free(ptr);
    ptr = NULL;
    memcpy(arg, &ptr, sizeof(ptr));
}

// --- the device and its codec: what the codec was told, in order.
static struct {
    const char *device, *model;
    int sdk;
    char calls[8];   // w: output surface set, s: stopped, d: deleted
    int refuse;      // setOutputSurface's answer
    void *surface;
} box;

static void called(char c)
{
    size_t n = strlen(box.calls);
    if (n + 1 < sizeof(box.calls))
        box.calls[n] = c;
}

static int ff_Build_SDK_INT(AVCodecContext *avctx) { return box.sdk; }
static char *ff_Build_get_string(const char *field, void *log_ctx)
{
    const char *value = !strcmp(field, "DEVICE") ? box.device :
                        !strcmp(field, "MODEL") ? box.model : NULL;
    return value ? strdup(value) : NULL;
}

static int ff_AMediaCodec_stop(FFAMediaCodec *c) { called('s'); return 0; }
static int ff_AMediaCodec_delete(FFAMediaCodec *c) { called('d'); return 0; }
static int ff_AMediaFormat_delete(FFAMediaFormat *f) { return 0; }
static FFANativeWindow *ff_mediacodec_surface_ref(void *surface, void *window, void *log) { return surface; }
static int ff_mediacodec_surface_unref(FFANativeWindow *window, void *log) { return 0; }
static int ff_AMediaCodec_setOutputSurface(FFAMediaCodec *c, FFANativeWindow *window)
{
    called('w');
    if (!box.refuse)
        box.surface = window;
    return box.refuse;
}

#include "mediacodec_surface.inc"

static int failures;
#define CHECK(cond, ...) do { \
    if (!(cond)) { \
        fprintf(stderr, "FAIL %s:%d: ", __func__, __LINE__); \
        fprintf(stderr, __VA_ARGS__); \
        fputc('\n', stderr); \
        failures++; \
    } \
} while (0)

static int old_surface, new_surface;
static AVMediaCodecDeviceContext hwctx;
static AVHWDeviceContext hwdevice = { AV_HWDEVICE_TYPE_MEDIACODEC, &hwctx };
static AVBufferRef device_ref = { (uint8_t *)&hwdevice };

static MediaCodecDecContext *open_decoder(const char *device, const char *model, int sdk)
{
    MediaCodecDecContext *s = calloc(1, sizeof(*s));
    memset(&box, 0, sizeof(box));
    box.device = device;
    box.model = model;
    box.sdk = sdk;
    hwctx.surface = &old_surface;
    pthread_mutex_init(&s->async_lock, NULL);
    pthread_cond_init(&s->async_cond, NULL);
    atomic_init(&s->refcount, 1);
    s->codec = (FFAMediaCodec *)&box;
    s->surface = &old_surface;
    s->device_ref = &device_ref;
    registry[0] = s;
    registry_count = 1;
    return s;
}

static void test_swap(void)
{
    static const struct {
        const char *device, *model;
        int sdk;
        bool broken;
    } cases[] = {
        { "mantis",       "AFTMM",       25, false },
        { "karat",        "AFTKM",       30, true  },  // on every API level
        { "raven",        "AFTR",        36, true  },
        { "AFTR",         "something",   28, false },  // a model, not a device
        { "once",         "MIBOX4",      28, true  },  // up to API 28
        { "once",         "MIBOX4",      29, false },
        { "HWEML",        "EML-L29",     27, true  },  // up to 27
        { "HWEML",        "EML-L29",     28, false },
        { "BRAVIA_ATV2",  "BRAVIA 4K 2", 26, true  },  // up to 26
        { "BRAVIA_ATV2",  "BRAVIA 4K 2", 28, false },
        { "HWJSN-H",      "JSN-L21",     26, true  },
        { "YYJ",          "Box R 4K Plus", 34, true },  // our own entry
        { "YYJ",          "RT-G2",       34, true  },  // the same device, resold
        { "ohm_wv4",      "Box R 4K Plus", 34, false },  // by device, not by model
        { "panther",      "Pixel 7",     36, false },
        { NULL,           NULL,          25, false },  // nothing readable
    };
    for (int i = 0; i < FF_ARRAY_ELEMS(cases); i++) {
        MediaCodecDecContext *s = open_decoder(cases[i].device, cases[i].model, cases[i].sdk);
        int ret = av_mediacodec_hwdevice_set_surface(&device_ref, &new_surface);
        const char *name = cases[i].model ? cases[i].model : "unknown";
        if (cases[i].broken) {
            CHECK(ret == AVERROR(ENOSYS), "%s, API %d: the caller recreates the decoder (%d)",
                  name, cases[i].sdk, ret);
            CHECK(!box.calls[0], "%s: the codec was called: %s", name, box.calls);
            CHECK(s->surface == &old_surface && hwctx.surface == &old_surface,
                  "%s: a refused swap changes nothing", name);
        } else {
            CHECK(!ret && !strcmp(box.calls, "w") && box.surface == &new_surface &&
                  s->surface == &new_surface && hwctx.surface == &new_surface,
                  "%s, API %d: swapped in place (%d, %s)", name, cases[i].sdk, ret, box.calls);
        }
        registry_count = 0;

        // No decoder is running: the next one just starts on the new Surface.
        memset(box.calls, 0, sizeof(box.calls));
        CHECK(!av_mediacodec_hwdevice_set_surface(&device_ref, &new_surface) &&
              hwctx.surface == &new_surface && !box.calls[0],
              "%s: without a decoder any device takes the Surface", name);
        ff_mediacodec_dec_close(NULL, s);
    }
}

static void test_close(void)
{
    for (int sdk = 25; sdk <= 36; sdk++) {
        // Nothing held: stopped on close, once.
        MediaCodecDecContext *s = open_decoder("panther", "Pixel 7", sdk);
        ff_mediacodec_dec_close(NULL, s);
        CHECK(!strcmp(box.calls, "sd"), "API %d, no frames held: %s", sdk, box.calls);

        // Two frames held: the codec stays whole until the last one is gone.
        s = open_decoder("panther", "Pixel 7", sdk);
        atomic_store(&s->hw_buffer_count, 2);
        atomic_store(&s->refcount, 3);
        ff_mediacodec_dec_close(NULL, s);
        ff_mediacodec_dec_unref(s);
        CHECK(!box.calls[0], "API %d: a held frame keeps the codec: %s", sdk, box.calls);
        ff_mediacodec_dec_unref(s);
        CHECK(!strcmp(box.calls, sdk >= 30 && sdk <= 32 ? "sd" : "d"),
              "API %d, the last frame gone after the close: %s", sdk, box.calls);
    }
}

int main(void)
{
    test_swap();
    test_close();
    if (failures)
        return 1;
    puts("PASS: a decoder's Surface is swapped in place except on the devices that get it wrong, "
         "and on Android 11 and 12 a codec is stopped before every release");
    return 0;
}
