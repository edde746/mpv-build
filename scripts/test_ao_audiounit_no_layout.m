// Behavioral test for ao_audiounit on a route without a channel layout
// (patches/mpv/pool/0060-audiounit-read-the-channel-layout-only-for-surround.patch):
// an Apple TV's HDMI route to a TV and on over ARC to a sound bar answers
// RemoteIO's kAudioUnitProperty_AudioChannelLayout with
// kAudioUnitErr_InvalidProperty (plezy#3384). Where the session grants stereo
// the output opens there, as stereo needs no layout; where it grants more it
// still fails, so surround goes to a driver that labels its channels rather
// than to guessed ones. It opens a real RemoteIO unit (Mac Catalyst or a
// simulator), fails only that property query and sets the channel count the
// session grants. Run scripts/test_ao_audiounit_no_layout.sh, which builds it
// against the patched mpv source.

#include <AudioToolbox/AudioToolbox.h>
#include <objc/runtime.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// The route under test: a 5.1 layout, none (what the Apple TV's ARC route
// answers), or one whose size reads but whose contents fail.
static enum { LAYOUT, NO_LAYOUT, UNREADABLE_LAYOUT } route;
static OSStatus test_get_property_info(AudioUnit unit, AudioUnitPropertyID id, AudioUnitScope scope,
                                       AudioUnitElement element, UInt32 *size, Boolean *writable)
{
    if (id != kAudioUnitProperty_AudioChannelLayout)
        return AudioUnitGetPropertyInfo(unit, id, scope, element, size, writable);
    if (route == NO_LAYOUT)
        return kAudioUnitErr_InvalidProperty;
    *size = sizeof(AudioChannelLayout);
    return noErr;
}
static OSStatus test_get_property(AudioUnit unit, AudioUnitPropertyID id, AudioUnitScope scope,
                                  AudioUnitElement element, void *data, UInt32 *size)
{
    if (id != kAudioUnitProperty_AudioChannelLayout)
        return AudioUnitGetProperty(unit, id, scope, element, data, size);
    if (route == UNREADABLE_LAYOUT)
        return kAudioUnitErr_InvalidPropertyValue;
    // A 5.1 route, as a receiver reports one.
    AudioChannelLayout *layout = data;
    memset(layout, 0, *size);
    layout->mChannelLayoutTag = kAudioChannelLayoutTag_MPEG_5_1_A;
    return noErr;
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

// The channel count the session grants.
static NSInteger granted;
static NSInteger granted_channels(id self, SEL cmd) { return granted; }

// 5.1 float at 48 kHz, as the decoder hands it over, on a route that grants
// `channels` and has a layout or none.
static int open_51(struct ao *ao, NSInteger channels, int layout)
{
    granted = channels;
    route = layout;
    memset(ao, 0, sizeof(*ao));
    ao->priv = calloc(1, sizeof(struct priv));
    ao->format = AF_FORMAT_FLOAT;
    ao->samplerate = 48000;
    ao->channels = (struct mp_chmap)MP_CHMAP_INIT_STEREO;
    ao->channels.num = 6;
    int ret = audio_out_audiounit.init(ao);
    if (ret >= 0)
        audio_out_audiounit.uninit(ao);
    free(ao->priv);
    return ret;
}

int main(void)
{
    struct ao ao;
    class_replaceMethod([AVAudioSession class], @selector(outputNumberOfChannels),
                        (IMP)granted_channels, "q@:");

    int ret = open_51(&ao, 2, NO_LAYOUT);
    CHECK(ret >= 0, "a stereo grant opens on a route without a channel layout");
    CHECK(ret < 0 || (ao.channels.num == 2 && filled.num == 2), "in stereo (%d channels)", ao.channels.num);

    ret = open_51(&ao, 6, NO_LAYOUT);
    CHECK(ret < 0, "a surround grant without a layout does not open on guessed channels");

    ret = open_51(&ao, 6, LAYOUT);
    CHECK(ret >= 0 && ao.channels.num == 6, "a surround grant with a layout opens in surround (%d channels)",
          ao.channels.num);

    // ta_free() is free() here, so freeing it twice aborts.
    ret = open_51(&ao, 6, UNREADABLE_LAYOUT);
    CHECK(ret < 0, "a layout that fails to read fails the open, freed once");

    ret = open_51(&ao, 0, NO_LAYOUT);
    CHECK(ret < 0, "a grant of no channels (the session's error) still needs a layout");

    printf(failures ? "%d FAILED\n" : "all passed\n", failures);
    return failures ? 1 : 0;
}
