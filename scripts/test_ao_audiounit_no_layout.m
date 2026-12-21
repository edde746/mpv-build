// Behavioral test for ao_audiounit on a route without a channel layout
// (patches/mpv/pool/0060-audiounit-play-stereo-on-a-route-without-a-layout.patch):
// an Apple TV's HDMI route to a TV and on over ARC to a sound bar answers
// RemoteIO's kAudioUnitProperty_AudioChannelLayout with
// kAudioUnitErr_InvalidProperty (plezy#3384). The output still opens there, in
// stereo, rather than failing over to another driver. It opens a real RemoteIO
// unit (Mac Catalyst) and makes only that one property query fail. Run
// scripts/test_ao_audiounit_no_layout.sh, which builds it against the patched
// mpv source.

#include <AudioToolbox/AudioToolbox.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// The route under test: no layout for the output scope.
static bool route_has_layout;
static OSStatus test_get_property_info(AudioUnit unit, AudioUnitPropertyID id, AudioUnitScope scope,
                                       AudioUnitElement element, UInt32 *size, Boolean *writable)
{
    if (id == kAudioUnitProperty_AudioChannelLayout && !route_has_layout)
        return kAudioUnitErr_InvalidProperty;
    return AudioUnitGetPropertyInfo(unit, id, scope, element, size, writable);
}
static OSStatus test_get_property(AudioUnit unit, AudioUnitPropertyID id, AudioUnitScope scope,
                                  AudioUnitElement element, void *data, UInt32 *size)
{
    if (id == kAudioUnitProperty_AudioChannelLayout && route_has_layout) {
        // A 5.1 route, as a receiver reports one.
        AudioChannelLayout *layout = data;
        memset(layout, 0, *size);
        layout->mChannelLayoutTag = kAudioChannelLayoutTag_MPEG_5_1_A;
        return noErr;
    }
    return AudioUnitGetProperty(unit, id, scope, element, data, size);
}

#define AudioUnitGetPropertyInfo test_get_property_info
#define AudioUnitGetProperty test_get_property
#include "audio/out/ao_audiounit.m"
#undef AudioUnitGetPropertyInfo
#undef AudioUnitGetProperty

// The parts of mpv the driver calls.
static struct mp_chmap filled;
int64_t mp_time_ns(void) { return 0; }
bool af_fmt_is_spdif(int format) { return false; }
int ao_read_data(struct ao *ao, void **data, int samples, int64_t out_time_ns,
                 bool *eof, bool pad_silence, bool blocking) { abort(); }
void *(ta_alloc_size)(void *ta_parent, size_t size) { return calloc(1, size); }
void *(ta_zalloc_size)(void *ta_parent, size_t size) { return calloc(1, size); }
void *ta_dbg_set_loc(void *ptr, const char *name) { return ptr; }
void ta_free(void *ptr) { free(ptr); }
void mp_msg(struct mp_log *log, int lev, const char *format, ...) {}
bool check_ca_st(struct ao *ao, int level, OSStatus code, const char *message)
{
    return code == noErr;
}
int64_t ca_get_latency(const AudioTimeStamp *ts) { return 0; }
int64_t ca_frames_to_ns(struct ao *ao, uint32_t frames) { return 0; }
int ca_label_to_mp_speaker_id(AudioChannelLabel label) { return label - 1; }
void ca_fill_asbd(struct ao *ao, AudioStreamBasicDescription *asbd)
{
    filled = ao->channels;
    *asbd = (AudioStreamBasicDescription) {
        .mSampleRate = ao->samplerate,
        .mFormatID = kAudioFormatLinearPCM,
        .mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked,
        .mChannelsPerFrame = ao->channels.num,
        .mBitsPerChannel = 32,
        .mFramesPerPacket = 1,
        .mBytesPerFrame = 4 * ao->channels.num,
        .mBytesPerPacket = 4 * ao->channels.num,
    };
}

static int failures;
#define CHECK(cond, ...) do { \
    if (!(cond)) { failures++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } \
} while (0)

// 5.1 float at 48 kHz, as the decoder hands it over.
static int open_51(struct ao *ao)
{
    memset(ao, 0, sizeof(*ao));
    ao->priv = calloc(1, sizeof(struct priv));
    ao->format = AF_FORMAT_FLOAT;
    ao->samplerate = 48000;
    ao->channels = (struct mp_chmap)MP_CHMAP_INIT_STEREO;
    ao->channels.num = 6;
    return audio_out_audiounit.init(ao);
}

int main(void)
{
    struct ao ao;

    route_has_layout = false;
    int ret = open_51(&ao);
    CHECK(ret >= 0, "the output opens on a route without a channel layout");
    if (ret >= 0) {
        CHECK(ao.channels.num == 2 && filled.num == 2,
              "in stereo (%d channels)", ao.channels.num);
        audio_out_audiounit.uninit(&ao);
    }
    free(ao.priv);

    route_has_layout = true;
    ret = open_51(&ao);
    CHECK(ret >= 0, "the output opens on a route with a layout");
    if (ret >= 0)
        audio_out_audiounit.uninit(&ao);
    free(ao.priv);

    printf(failures ? "%d FAILED\n" : "all passed\n", failures);
    return failures ? 1 : 0;
}
