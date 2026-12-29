// Which MediaCodec decoder FFmpeg opens for H.264 High 10, built by
// test_mediacodec_high10.sh. A decoder that lists the profile gets the stream.
// Of those that don't, only MediaTek's on a TV with Android 11 or later may have it, and
// only for a Surface: others refuse it or put out wrong colours without an
// error (Amlogic, plezy#2065), and MediaTek's own buffers are scrambled.
#include <errno.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

#define AVERROR(e) (-(e))
#define AVERROR_EXTERNAL (-0x20545845)
#define av_log(...) ((void)0)
#define av_free(p) free(p)
#define av_strdup(s) strdup(s)

enum { HIGH = 0x8, HIGH10 = 0x10, HIGH422 = 0x20, HIGH444 = 0x40 };
enum AVPixelFormat { AV_PIX_FMT_NONE = -1, AV_PIX_FMT_YUV420P, AV_PIX_FMT_MEDIACODEC };
enum { AV_HWDEVICE_TYPE_MEDIACODEC = 1 };

typedef struct AVBufferRef { uint8_t *data; } AVBufferRef;
typedef struct AVHWDeviceContext { int type; void *hwctx; } AVHWDeviceContext;
typedef struct AVMediaCodecDeviceContext { void *surface, *native_window; } AVMediaCodecDeviceContext;
typedef struct AVMediaCodecContext { void *surface; } AVMediaCodecContext;
typedef struct FFAMediaFormat FFAMediaFormat;
typedef struct FFAMediaCodec { const char *name; } FFAMediaCodec;

typedef struct AVCodecContext {
    int media_profile;
    void *hwaccel_context;
    AVBufferRef *hw_device_ctx;
} AVCodecContext;

typedef struct MediaCodecDecContext {
    void *surface;
    AVBufferRef *device_ref;
    char *codec_name;
    FFAMediaCodec *codec;
    int use_ndk_codec, profile_override;
} MediaCodecDecContext;

static AVBufferRef *av_buffer_ref(AVBufferRef *ref) { return ref; }
static void *ff_mediacodec_surface_ref(void *surface, void *window, void *log) { return surface; }
static enum AVPixelFormat ff_get_format(AVCodecContext *avctx, const enum AVPixelFormat *fmt)
{
    return avctx->hwaccel_context ? AV_PIX_FMT_MEDIACODEC : AV_PIX_FMT_YUV420P;
}
static int ff_AMediaCodecProfile_getProfileFromAVCodecContext(AVCodecContext *avctx) { return avctx->media_profile; }

static FFAMediaCodec opened;
static FFAMediaCodec *ff_AMediaCodec_createCodecByName(const char *name, int ndk)
{
    opened.name = name;
    return &opened;
}
static FFAMediaCodec *ff_AMediaCodec_createDecoderByType(const char *mime, int ndk)
{
    opened.name = "by type";
    return &opened;
}
static char *ff_AMediaCodec_getName(FFAMediaCodec *codec) { return strdup(codec->name); }

// The device: its Android version and its H.264 decoders, in the platform's
// order, with the profiles they list.
typedef struct Decoder { const char *name; int profiles[3]; } Decoder;
typedef struct Device { int sdk; Decoder decoders[3]; bool phone; } Device;
static const Device *device;

// The platform's MediaCodecList and UiModeManager over JNI. An object is a
// decoder, one of its strings or listed profiles, or the UI mode service.
typedef const void *jobject;
typedef jobject jclass, jobjectArray, jstring;
typedef int jmethodID, jfieldID;
enum { GET_COUNT = 1, GET_INFO, GET_NAME, GET_CAPABILITIES, GET_TYPES, IS_ENCODER, IS_SOFTWARE_ONLY, PROFILE_LEVELS,
       PROFILE, GET_SERVICE, GET_MODE };

#include "mediacodec_high10_fields.inc"
struct JNIAMediaFormatFields { int unused; };
static const int jni_amediacodeclist_mapping[1], jni_amediaformat_mapping[1];

typedef const struct JNINativeInterface *JNIEnv;
struct JNINativeInterface {
    int (*CallStaticIntMethod)(JNIEnv *, jclass, jmethodID);
    jobject (*CallStaticObjectMethod)(JNIEnv *, jclass, jmethodID, int);
    jobject (*CallObjectMethod)(JNIEnv *, jobject, jmethodID, ...);
    int (*CallBooleanMethod)(JNIEnv *, jobject, jmethodID);
    int (*GetArrayLength)(JNIEnv *, jobjectArray);
    jobject (*GetObjectArrayElement)(JNIEnv *, jobjectArray, int);
    jobject (*GetObjectField)(JNIEnv *, jobject, jfieldID);
    int (*GetIntField)(JNIEnv *, jobject, jfieldID);
    void (*DeleteLocalRef)(JNIEnv *, jobject);
    jclass (*GetObjectClass)(JNIEnv *, jobject);
    jmethodID (*GetMethodID)(JNIEnv *, jclass, const char *, const char *);
    jstring (*NewStringUTF)(JNIEnv *, const char *);
    int (*CallIntMethod)(JNIEnv *, jobject, jmethodID);
};

static const char *const types[] = { "video/avc" };

static const char ui_mode[] = "uimode";

static int static_int(JNIEnv *env, jclass c, jmethodID id)
{
    int n = 0;
    while (n < 3 && device->decoders[n].name)
        n++;
    return n;
}
static jobject static_object(JNIEnv *env, jclass c, jmethodID id, int i) { return &device->decoders[i]; }
static jobject object_method(JNIEnv *env, jobject o, jmethodID id, ...)
{
    if (id == GET_SERVICE) {
        va_list args;
        va_start(args, id);
        const char *service = va_arg(args, jobject);
        va_end(args);
        return !strcmp(service, ui_mode) ? ui_mode : NULL;
    }
    return id == GET_NAME ? ((const Decoder *)o)->name : id == GET_TYPES ? (jobject)types : o;
}
static int boolean_method(JNIEnv *env, jobject o, jmethodID id) { return 0; }
static int array_length(JNIEnv *env, jobjectArray a)
{
    if (a == types)
        return 1;
    const int *profiles = a;
    int n = 0;
    while (n < 3 && profiles[n])
        n++;
    return n;
}
static jobject array_element(JNIEnv *env, jobjectArray a, int i)
{
    return a == types ? (jobject)types[i] : (const int *)a + i;
}
static jobject object_field(JNIEnv *env, jobject o, jfieldID id) { return ((const Decoder *)o)->profiles; }
static int int_field(JNIEnv *env, jobject o, jfieldID id) { return *(const int *)o; }
static void delete_ref(JNIEnv *env, jobject o) {}

static jclass object_class(JNIEnv *env, jobject o) { return o; }
static jmethodID method_id(JNIEnv *env, jclass c, const char *name, const char *signature)
{
    return !strcmp(name, "getSystemService") ? GET_SERVICE : !strcmp(name, "getCurrentModeType") ? GET_MODE : 0;
}
static jstring new_string(JNIEnv *env, const char *s) { return s; }
// Configuration.UI_MODE_TYPE_TELEVISION or _NORMAL.
static int int_method(JNIEnv *env, jobject o, jmethodID id)
{
    return o == ui_mode && id == GET_MODE ? (device->phone ? 1 : 4) : -1;
}
static void *av_jni_get_android_app_ctx(void) { return (void *)device; }

static const struct JNINativeInterface jni = { static_int, static_object, object_method, boolean_method, array_length,
                                               array_element, object_field, int_field, delete_ref, object_class, method_id,
                                               new_string, int_method };
static JNIEnv jni_env = &jni;
static bool has_jvm = true;

#define JNI_GET_ENV_OR_RETURN(env, log_ctx, ret) do { (env) = has_jvm ? &jni_env : NULL; if (!(env)) return ret; } while (0)
#define ff_jni_exception_check(env, log, log_ctx) 0
#define ff_jni_reset_jfields(...) ((void)0)
#define av_strcasecmp strcasecmp
#define av_freep(p) do { free(*(p)); *(p) = NULL; } while (0)
static char *ff_jni_jstring_to_utf_chars(JNIEnv *env, jstring s, void *log) { return strdup(s); }
static int ff_Build_SDK_INT(void *log) { return device->sdk; }
static int ff_jni_init_jfields(JNIEnv *env, void *fields, const void *mapping, int global, void *log)
{
    if (mapping == jni_amediacodeclist_mapping)
        *(struct JNIAMediaCodecListFields *)fields = (struct JNIAMediaCodecListFields){
            .get_codec_count_id = GET_COUNT, .get_codec_info_at_id = GET_INFO, .get_name_id = GET_NAME,
            .get_codec_capabilities_id = GET_CAPABILITIES, .get_supported_types_id = GET_TYPES,
            .is_encoder_id = IS_ENCODER, .is_software_only_id = IS_SOFTWARE_ONLY,
            .profile_levels_id = PROFILE_LEVELS, .profile_id = PROFILE,
        };
    return 0;
}

#include "mediacodec_high10.inc"

static int failures;
static bool ndk;

static void expect(const char *what, const Device *on, int profile, bool to_surface,
                   const char *want)
{
    int window;
    AVMediaCodecContext surface = { .surface = &window };
    AVCodecContext avctx = {
        .media_profile = profile,
        .hwaccel_context = to_surface ? &surface : NULL,
    };
    MediaCodecDecContext s = { .use_ndk_codec = ndk };

    device = on;
    opened.name = NULL;
    int ret = mediacodec_dec_get_video_codec(&avctx, &s, "video/avc", NULL);
    const char *got = ret < 0 ? NULL : opened.name;
    if ((ret < 0) != !want || (want && strcmp(got, want))) {
        fprintf(stderr, "FAIL: %s: opened %s (%d), not %s\n", what, got ? got : "none", ret, want ? want : "none");
        failures++;
    }
    free(s.codec_name);
}

#define MTK "OMX.MTK.VIDEO.DECODER.AVC"
#define C2_MTK "c2.mtk.avc.decoder"
#define AMLOGIC "c2.amlogic.avc.decoder"

int main(void)
{
    static const Device
        // A Fire TV (MT8696) and a Philips OLED807 (MT5895).
        mtk_11     = { 30, { { MTK, { HIGH } } } },
        mtk_secure = { 30, { { "OMX.MTK.VIDEO.DECODER.AVC.secure", { HIGH } }, { MTK, { HIGH } } } },
        // A phone or tablet: the same decoder name, on chips nobody checked.
        mtk_phone  = { 30, { { MTK, { HIGH } } }, .phone = true },
        // A Sony XE9005 (MT5891) refuses the stream; so may others this old.
        mtk_9      = { 28, { { MTK, { HIGH } } } },
        // A Google TV Streamer lists the profile.
        mtk_listed = { 34, { { C2_MTK, { HIGH, HIGH10 } }, { MTK, { HIGH, HIGH10 } } } },
        late_match = { 34, { { MTK, { HIGH } }, { C2_MTK, { HIGH, HIGH10 } } } },
        // A decoder that lists no profile at all, before and after the others.
        silent     = { 34, { { AMLOGIC }, { MTK, { HIGH } } } },
        silent_mtk = { 34, { { MTK }, { C2_MTK, { HIGH, HIGH10 } } } },
        amlogic    = { 34, { { AMLOGIC, { HIGH } } } },
        nvidia     = { 30, { { "OMX.Nvidia.h264.decode", { HIGH } } } };

    expect("MediaTek, Android 11, Surface", &mtk_11, HIGH10, true, MTK);
    expect("MediaTek, Android 11, memory", &mtk_11, HIGH10, false, NULL);
    expect("MediaTek's secure decoder is passed over", &mtk_secure, HIGH10, true, MTK);
    expect("MediaTek, Android 9", &mtk_9, HIGH10, true, NULL);
    expect("MediaTek phone, Android 11", &mtk_phone, HIGH10, true, NULL);
    expect("MediaTek phone, 8-bit", &mtk_phone, HIGH, true, MTK);
    expect("Amlogic", &amlogic, HIGH10, true, NULL);
    expect("NVIDIA", &nvidia, HIGH10, true, NULL);

    expect("listed, Surface", &mtk_listed, HIGH10, true, C2_MTK);
    expect("listed, memory", &mtk_listed, HIGH10, false, C2_MTK);
    expect("a decoder that lists it wins over an earlier one", &late_match, HIGH10, true, C2_MTK);

    expect("4:2:2 stays refused", &mtk_11, HIGH422, true, NULL);
    expect("4:4:4 stays refused", &mtk_11, HIGH444, true, NULL);
    expect("8-bit, memory", &mtk_11, HIGH, false, MTK);

    // A decoder that lists nothing says nothing about High 10.
    expect("a silent decoder before MediaTek's", &silent, HIGH10, true, MTK);
    expect("a silent decoder, memory", &silent, HIGH10, false, NULL);
    expect("a silent decoder, 8-bit", &silent, HIGH, true, AMLOGIC);
    expect("a silent MediaTek decoder before one that lists it", &silent_mtk, HIGH10, true, C2_MTK);

    // The NDK opens a decoder by type where no name is known: any decoder.
    ndk = true;
    expect("NDK, Amlogic", &amlogic, HIGH10, true, NULL);
    has_jvm = false;
    expect("NDK without a JVM, High 10", &mtk_11, HIGH10, true, NULL);
    expect("NDK without a JVM, 8-bit", &mtk_11, HIGH, true, "by type");

    if (failures)
        return 1;
    printf("mediacodec high 10: the decoder each device opens is right\n");
    return 0;
}
