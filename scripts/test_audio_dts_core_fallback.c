// Behavioral regression for patch 0266, extracted by
// test_audio_dts_core_fallback.sh: fall_back_from_spdif() and
// reload_audio_output() from player/audio.c, select_spdif_codec() from
// audio/decode/ad_spdif.c and the notification of a new default device from
// audio/out/ao_wasapi_changenotify.c.
//
// What must hold: an output that refuses a track's DTS-HD bitstream is offered
// the DTS core before the track is decoded, each once. The refusal belongs to
// the output that was opened: every reload, also one the system's new default
// device caused, starts over with DTS-HD.
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <wchar.h>

#define MP_ERR(...) ((void)0)
#define MP_VERBOSE(...) ((void)0)

enum { PCM, AF_FORMAT_S_AC3, AF_FORMAT_S_DTS, AF_FORMAT_S_DTSHD };

struct mp_log;
struct mp_async_queue;
struct mp_pin;
struct mp_filter { int wakeups; };
struct mp_output_chain { int resets; };
struct ao { int resets; bool reload; const char *device; };

// --- fakes: misc/bstr.c, ta and common/codecs.c, as far as
// select_spdif_codec() reaches.

typedef struct bstr { const char *start; size_t len; } bstr;
static bstr bstr0(const char *s) { return (bstr){s, strlen(s)}; }
static bool bstr_equals0(bstr s, const char *z)
{
    return s.len == strlen(z) && !memcmp(s.start, z, s.len);
}
static bool bstr_split_tok(bstr str, const char *tok, bstr *left, bstr *right)
{
    size_t n = 0;
    while (n < str.len && str.start[n] != tok[0])
        n++;
    size_t skip = n < str.len ? n + 1 : n;
    *left = (bstr){str.start, n};
    *right = (bstr){str.start + skip, str.len - skip};
    return n < str.len;
}

struct mp_decoder_list { int num_entries; char name[80]; };
static struct mp_decoder_list the_list;
#define talloc_zero(ctx, type) (memset(&the_list, 0, sizeof(the_list)), &the_list)
static void mp_add_decoder(struct mp_decoder_list *l, const char *codec,
                           const char *decoder, const char *desc)
{
    l->num_entries++;
    snprintf(l->name, sizeof(l->name), "%s", decoder);
}
static bool find_codec(const char *name)
{
    return !strcmp(name, "dts") || !strcmp(name, "ac3");
}

#include "dts_core_select.inc"

// --- fakes: filters/f_decoder_wrapper.c

struct mp_decoder_wrapper {
    const char *codec, *pref;
    bool try_spdif, dts_core;
    int format; // what the decoder in use puts out
};
struct track { struct mp_decoder_wrapper *dec; };

static void mp_decoder_wrapper_set_spdif_flag(struct mp_decoder_wrapper *d, bool f) { d->try_spdif = f; }
static void mp_decoder_wrapper_set_dts_core_flag(struct mp_decoder_wrapper *d, bool f) { d->dts_core = f; }
static bool mp_decoder_wrapper_reinit(struct mp_decoder_wrapper *d)
{
    d->format = PCM;
    if (!d->try_spdif)
        return true;
    struct mp_decoder_list *l = select_spdif_codec(d->codec, d->pref, d->dts_core);
    if (l->num_entries) {
        d->format = !strcmp(l->name, "spdif_dts_hd") ? AF_FORMAT_S_DTSHD
                  : !strcmp(l->name, "spdif_dts") ? AF_FORMAT_S_DTS : AF_FORMAT_S_AC3;
    }
    return true;
}

#include "dts_core_types.inc"

struct MPContext {
    struct ao *ao;
    struct ao_chain *ao_chain;
    enum playback_status audio_status;
};

// --- fakes: player/audio.c and player/misc.c

static void ao_reset(struct ao *ao) { ao->resets++; }
static void uninit_audio_out(struct MPContext *mpctx) { mpctx->ao_chain->ao = mpctx->ao = NULL; }
static int reinit_audio_filters(struct MPContext *mpctx) { return 1; }
static void reset_audio_state(struct MPContext *mpctx) { mpctx->audio_status = STATUS_SYNCING; }
static void mp_output_chain_reset_harder(struct mp_output_chain *c) { c->resets++; }
static void mp_filter_reset(struct mp_filter *f) { }
static void mp_filter_wakeup(struct mp_filter *f) { f->wakeups++; }
static void mp_wakeup_core(struct MPContext *mpctx) { }
static void error_on_track(struct MPContext *mpctx, struct track *t) { }

#include "dts_core_fallback.inc"

// --- fakes: Windows and the rest of audio/out/ao_wasapi_changenotify.c

#define STDMETHODCALLTYPE
#define S_OK 0
#define BSTR_P(s) (int)(s).len, (s).start
typedef long HRESULT;
typedef const wchar_t *LPCWSTR;
typedef enum { eRender, eCapture } EDataFlow;
typedef enum { eConsole, eMultimedia } ERole;
typedef struct { int unused; } IMMNotificationClient;
typedef struct change_notify {
    IMMNotificationClient client;
    struct ao *ao;
    LPCWSTR monitored;
    bool is_hotplug;
} change_notify;

static bstr wasapi_get_specified_device_string(struct ao *ao) { return bstr0(ao->device); }
static void ao_hotplug_event(struct ao *ao) { }
static void ao_request_reload(struct ao *ao) { ao->reload = true; }

#include "dts_core_default_device.inc"

// --- harness

static int failures;

struct rig {
    struct MPContext mpctx;
    struct ao ao;
    struct ao_chain ao_c;
    struct track track;
    struct mp_decoder_wrapper dec;
    struct mp_filter ao_filter;
    struct mp_output_chain chain;
};

static void rig_init(struct rig *r, const char *codec, const char *pref)
{
    memset(r, 0, sizeof(*r));
    r->dec = (struct mp_decoder_wrapper){.codec = codec, .pref = pref, .try_spdif = true};
    mp_decoder_wrapper_reinit(&r->dec);
    r->track.dec = &r->dec;
    r->ao_c.mpctx = &r->mpctx;
    r->ao_c.spdif_passthrough = true;
    r->ao_c.filter = &r->chain;
    r->ao_c.ao_filter = &r->ao_filter;
    r->ao_c.track = &r->track;
    r->mpctx.ao_chain = &r->ao_c;
}

// reinit_audio_filters_and_output() onto an output that takes PCM and every
// compressed format up to best: writes the formats tried, in order.
static void expect(struct rig *r, const char *what, int best, const char *want)
{
    static const char *const names[] = {"pcm", "ac3", "dts", "dts-hd"};
    char got[128] = "";
    for (int n = 0; n < 6; n++) {
        int format = r->dec.format;
        size_t len = strlen(got);
        snprintf(got + len, sizeof(got) - len, "%s%s", len ? " " : "", names[format]);
        if (format <= best) {
            r->mpctx.ao = r->ao_c.ao = &r->ao;
            break;
        }
        if (!r->ao_c.spdif_passthrough || !fall_back_from_spdif(&r->mpctx, &r->ao_c, format))
            break;
    }
    if (strcmp(got, want) || !r->mpctx.ao) {
        failures++;
        fprintf(stderr, "FAIL: %s: tried \"%s\", not \"%s\"\n", what, got, want);
    }
}

// Windows' default output becomes id, which takes every format up to best; the
// AO plays to *playing. No other event: the list of devices is the same.
static void default_moves(struct rig *r, const char *what, LPCWSTR *playing,
                          LPCWSTR id, int best, const char *want)
{
    change_notify change = {.ao = &r->ao, .monitored = *playing};
    sIMMNotificationClient_OnDefaultDeviceChanged(&change.client, eRender, eMultimedia, id);
    bool reload = r->ao.reload;
    r->ao.reload = false;
    if (reload != !!want) {
        failures++;
        fprintf(stderr, "FAIL: %s: the output was %sopened anew\n", what, reload ? "" : "not ");
    }
    if (reload) {
        reload_audio_output(&r->mpctx);
        *playing = id;
        expect(r, what, best, want ? want : "");
    }
}

int main(void)
{
    struct rig r;
    const char *all = "ac3,eac3,dts,dts-hd,truehd";

    rig_init(&r, "dts", all);
    expect(&r, "a receiver over HDMI", AF_FORMAT_S_DTSHD, "dts-hd");
    reload_audio_output(&r.mpctx);
    expect(&r, "its reload", AF_FORMAT_S_DTSHD, "dts-hd");

    // The same device name may stand for another output after any reload.
    rig_init(&r, "dts", all);
    expect(&r, "an optical connection", AF_FORMAT_S_DTS, "dts-hd dts");
    reload_audio_output(&r.mpctx);
    expect(&r, "its reload", AF_FORMAT_S_DTS, "dts-hd dts");
    reload_audio_output(&r.mpctx);
    expect(&r, "a receiver after it", AF_FORMAT_S_DTSHD, "dts-hd");

    rig_init(&r, "dts", all);
    expect(&r, "speakers", PCM, "dts-hd dts pcm");
    reload_audio_output(&r.mpctx);
    expect(&r, "an optical connection after them", AF_FORMAT_S_DTS, "dts-hd dts");
    reload_audio_output(&r.mpctx);
    expect(&r, "speakers again", PCM, "dts-hd dts pcm");
    reload_audio_output(&r.mpctx);
    expect(&r, "a receiver after them", AF_FORMAT_S_DTSHD, "dts-hd");

    // The core only where dts is listed: decoded, and DTS-HD again later.
    rig_init(&r, "dts", "dts-hd");
    expect(&r, "dts not listed", AF_FORMAT_S_DTS, "dts-hd pcm");
    reload_audio_output(&r.mpctx);
    expect(&r, "dts not listed, a receiver", AF_FORMAT_S_DTSHD, "dts-hd");

    // audio-device=auto on Windows. The receiver was listed long before it
    // becomes the default, and both stay listed as the default moves to and fro.
    LPCWSTR playing = L"speakers";
    rig_init(&r, "dts", all);
    r.ao.device = "";
    expect(&r, "the default speakers", PCM, "dts-hd dts pcm");
    default_moves(&r, "the receiver becomes the default late", &playing, L"hdmi", AF_FORMAT_S_DTSHD, "dts-hd");
    default_moves(&r, "back to the speakers", &playing, L"speakers", PCM, "dts-hd dts pcm");
    default_moves(&r, "to the receiver, same devices", &playing, L"hdmi", AF_FORMAT_S_DTSHD, "dts-hd");
    default_moves(&r, "to an optical output, same devices", &playing, L"optical", AF_FORMAT_S_DTS, "dts-hd dts");
    default_moves(&r, "from its core to the receiver", &playing, L"hdmi", AF_FORMAT_S_DTSHD, "dts-hd");
    // Nothing interrupts a bitstream whose output stays.
    default_moves(&r, "the default it plays to", &playing, L"hdmi", AF_FORMAT_S_DTSHD, NULL);
    r.ao.device = "{hdmi}";
    default_moves(&r, "a chosen output", &playing, L"speakers", PCM, NULL);

    rig_init(&r, "dts", "dts");
    expect(&r, "dts alone on speakers", PCM, "dts pcm");
    rig_init(&r, "ac3", all);
    expect(&r, "AC-3 on speakers", PCM, "ac3 pcm");

    if (failures) {
        fprintf(stderr, "%d failure(s)\n", failures);
        return 1;
    }
    printf("DTS core fallback harness: ok\n");
    return 0;
}
