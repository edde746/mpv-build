# Android

The android group publishes two things, each to the release of the publish run
that built it (`binaries-<first 12 hex of the commit>`; assets published before
per-run releases stay in
[`binaries-android`](https://github.com/edde746/mpv-build/releases/tag/binaries-android)):

- `libmpv-android-<key>-<abi>.tar.gz`, one per ABI (`arm64-v8a`,
  `armeabi-v7a`, `x86`, `x86_64`): libmpv, FFmpeg and their dependencies,
  built for API 25 with the NDK pinned in `toolchain/android.txt`.
- `mpv-android-<key>.aar`: the Android library both apps play through. It packs
  the four tarballs' native libraries with the JNI glue and its Kotlin API.

Both are defined in `platforms/android/group.json` and recorded under
`platforms.android` in `artifacts.json`, each asset with its release download
URL as `assetBase` beside its name; an asset recorded without one is served
from the section's `platforms.android.assetBase` (`binaries-android`).

## Native tarballs

### Building

Needs [rustup](https://rustup.rs) (libdovi is built from source) and the host
tools and NDK that `download-sdk.sh` installs. From the repository root:

```bash
bash platforms/android/include/download-sdk.sh
bash platforms/android/download.sh
bash platforms/android/build.sh --arch arm64     # armv7l, arm64, x86, x86_64; default all four
bash platforms/android/package.sh --arch arm64   # -> dist/release/libmpv-android-arm64-v8a.tar.gz
```

- libdovi comes from the pinned dovi_tool source, built with `cargo --locked`
  and the Rust version in `toolchain/android.txt`;
  `platforms/android/scripts/libdovi.sh` installs that toolchain and the ABI's
  target. It then makes every symbol of the staticlib that compiler-rt or libc
  also defines (Rust's `compiler_builtins`: `__aeabi_memcpy` & co., 64-bit
  division, float conversions) local to the archive, so FFmpeg, which links
  `-ldovi` into each of its libraries, takes memcpy and friends from bionic
  and not from Rust's generic loops; `scripts/ffmpeg.sh` fails the build when
  an FFmpeg library still carries `compiler_builtins`.
- `download.sh` fetches and patches each source with
  `scripts/patches.py fetch-pinned` (see [Patches](../README.md#patches)), so
  an unreachable host is retried and then replaced by the pin's `mirror`. It
  leaves an existing `platforms/android/deps/<name>` alone, so after changing
  patches or pins, move `platforms/android/deps` and
  `platforms/android/prefix` aside and fetch and build again. It refuses a
  `deps/libdovi` that holds prebuilts instead of source.
- No library may record when it was built, because a rebuilt key has to
  reproduce its published bytes: mpv is configured with `-Dbuild-date=false`
  and OpenSSL builds with `SOURCE_DATE_EPOCH` fixed at 2020-01-01.
  `scripts/test_build_date.sh` checks every asset before upload.

## mpv-android AAR

`platforms/android/lib/` holds the JNI glue `libplayer.so` (C++,
`src/main/cpp`) and its Kotlin API in package `com.edde746.mpv`
(`src/main/kotlin`). It lives here because it depends on this repository's
patches: mpv's `vo-mediacodec-osd-surface`, `vo-mediacodec-video-rect` and
`vo-format-rejected`, and FFmpeg's `av_jni_set_mediacodec_callback_class`.

The AAR is self-contained. Per ABI it carries `libplayer.so`, `libmpv.so`, the
seven FFmpeg libraries and `libc++_shared.so`, plus `classes.jar` and consumer
R8 rules that keep every member the JNI code reaches. At run time it needs only
the Kotlin standard library. minSdk is 25. The glue derives in part from
libmpv-android (MIT) and the playback helpers from Plezy (GPL-3.0);
`platforms/android/lib/NOTICE` carries both notices. `assets/licenses/` holds
the licence texts of everything linked in
([Licence texts](../README.md#licence-texts)); the tarballs carry the same
tree as `licenses/`.

### API

One `MpvPlayer` per native session:

```kotlin
val player = MpvPlayer.create(context, listener, hookTimeoutMillis = 3_000) {
    setOption("vo", "gpu")            // pre-init options; create() sets none of its own
}
player.observeProperty("pause", PropertyFormat.Flag)
player.command("loadfile", url)       // the playlist entry id, or null
player.attachSurfaces(videoSurface, osdSurface, videoGeneration, osdGeneration)
player.close()
```

- Every call blocks. Run them off the main thread; `create`,
  `attachSurfaces`, `observeProperty`, `setLogLevel` and `close` refuse it.
- `MpvPlayer.Listener` receives `onPropertyChange`, `onEvent` and `onHook` on
  one library-owned thread per session, in mpv's order. Log lines arrive as
  `MpvEvent.LogMessage` in the same stream, so a line explaining a failed open
  comes before its end-file. mpv's event thread only enqueues: it never blocks
  and nothing is dropped.
- mpv holds playback at a hook (`on_preloaded`) until `continueHook(id)`. With
  `hookTimeoutMillis > 0` the library continues it itself that long after
  `onHook` was called; a throwing `onHook` is continued at once.
- `close()` waits for the native teardown. Once it starts no listener call
  starts, and every unanswered hook is continued.
- Replacing the OSD surface while playing needs the glue's surface-generation
  handoff, so the glue and libmpv must come from the same commit. A retirement
  that times out quarantines the old producer instead of releasing resources it
  may still use.
- `frame-drop-count` with `vo=mediacodec` counts the frames shown late and the
  frames the display held too long, since the last start or seek. The second
  kind comes from the decoder's reports. A synchronous Java decoder
  (`ndk_codec=0` without `async=1`, or where the codec refused it; the engine's
  default on Android 11 and below) gives none, because they would stop it
  whenever ART's collector processes references. There the count holds the late
  frames alone, so it is a lower bound, and the verbose log's `video-present`
  line says `source=off:sync` and `missed=unknown`. While no late frame is
  known the property is unavailable instead of 0; so it is with any decoder
  until its first frame.
- mpv loads its builtin Lua scripts unless `create`'s block sets
  `load-stats-overlay`, `load-console`, `load-auto-profiles`, `load-select`,
  `load-positioning`, `load-commands` and `load-context-menu` to `no`, as the
  playback engine does. Each loaded script is a Lua state on its own thread,
  and the first `loadfile` waits for all of them.

Playback helpers both apps share, also in `com.edde746.mpv`:

| Class | What it does |
| --- | --- |
| `GpuVoPolicy` | Pure policy, from mpv's properties and the device's answers: when a session leaves the video plane (`vo=mediacodec`) for `gpu` or `gpu-next` (`targetFor`), and how a file's decode is routed before its decoder opens (Dolby Vision options and route, software decode, tone mapping, the decode-stall watch, the BigOcean AV1 rebuild). |
| `MediaCodecQuery` | Hardware decoder lookup and classification: H.264 High 10, HEVC Main 10, AV1, BigOcean, the Dolby Vision decoders FFmpeg would open, a decoder's highest frame rate at a size. `warmUp()` reads the platform's codec list (17 ms on a Pixel 7, 40-80 ms on TV boxes, once per process) on its own thread; `MpvPlayer` calls it as its class loads, so the first file's `on_preloaded` routing does not wait for it. |
| `GlCapabilities` | `textureNorm16`, probed once per process on a throwaway EGL context. |
| `MpvPlaceholderSurface` | The Surface mpv holds while the app has none: a consumer that latches and drops every frame on its own GL thread. From API 26 `create()` returns once the Surface exists and the thread builds its EGL context behind it. |
| `VideoRectPolicy` | The video Surface's size for fit, cover, zoom and stretch on the plane, and the `vo-mediacodec-video-rect` value. |

### Key and manifest entry

The AAR's key covers the libmpv-android key, every git-tracked file under
`platforms/android/lib` and `scripts/symbols.py`. Editing the glue moves the
AAR's key alone; anything that moves the tarballs' key moves it too. It is
recorded beside the tarballs, with one debug-symbols zip per ABI (see
[Debug symbols](../README.md#debug-symbols)):

```json
"mpv-android": {
  "key": "<key>", "asset": "mpv-android-<key>.aar", "checksum": "<sha256>",
  "assetBase": "https://github.com/edde746/mpv-build/releases/download/binaries-<commit>",
  "symbols": {
    "arm64-v8a": {"asset": "mpv-android-<key>-arm64-v8a-symbols.zip", "checksum": "<sha256>",
                  "assetBase": "<the same release>"},
    "...": "one per ABI"
  }
}
```

### Consuming it

Gradle resolves it through an Ivy repository on the AAR's release URL, with the
key as the version and no authentication. That URL is the entry's `assetBase`
in the pinned commit's `artifacts.json`, or `platforms.android.assetBase` when
the entry has none (an AAR published before per-run releases):

```kotlin
// settings.gradle.kts
// The AAR's release, e.g. .../releases/download/binaries-<commit>: read it from
// the pinned commit's artifacts.json (or a lock file written from it).
val mpvAndroidBase = "<platforms.android.libraries.mpv-android.assetBase>"
dependencyResolutionManagement {
    repositories {
        ivy {
            url = uri(mpvAndroidBase)
            patternLayout { artifact("[artifact]-[revision].[ext]") }
            metadataSources { artifact() }
            content { includeModule("edde746", "mpv-android") }
        }
    }
}
// build.gradle.kts
dependencies { implementation("edde746:mpv-android:<key>@aar") }
```

A fixed `binaries-android/[artifact]-[revision].[ext]` pattern on
`.../releases/download` finds only the AARs published before per-run releases:
a newer key's release is named after the commit that built it, which the key
does not determine. Put the sha256 from `artifacts.json` in the app's pin and in
Gradle's dependency verification; verification checks the file's sha256 for
`edde746:mpv-android:<key>`, wherever the repository URL points.

To try an unpublished AAR, copy it to a directory as
`mpv-android-<name>.aar` and point the Ivy repository there
(`url = uri("file:///that/dir")`, pattern `[artifact]-[revision].[ext]`) with
`<name>` as the version.

### Building it

`.github/workflows/android.yml` builds the four tarballs when their key is
stale, then the AAR from that run's tarballs or the published ones
`artifacts.json` pins. `publish.yml` calls it on main and records the AAR with
`keys.py record-packages`; `ci.yml` calls it on pull requests and also builds
the device-test APK. The `.so` files compile against the tarballs' `include/`,
which carries mpv's and the patched FFmpeg's headers; no header is vendored.

Locally it needs JDK 17+, `python3`, `zip`, `unzip` and an Android SDK
(`ANDROID_HOME`); Gradle installs the NDK `toolchain/android.txt` pins.

```bash
bash platforms/android/lib/build-aar.sh                              # the tarballs artifacts.json pins
bash platforms/android/lib/build-aar.sh --key <libmpv-android key>   # any published tarball key
bash platforms/android/lib/build-aar.sh --tarballs dist/release      # tarballs built here
```

It writes `dist/release/mpv-android.aar` and one
`dist/release/mpv-android-<abi>-symbols.zip` per ABI. Every `.so` it ships
needs a GNU build-id and a debug file, so tarballs published before the
libraries were linked with `--build-id=sha1` (`f16b821414ff` among them)
cannot be packed.

### Tests

```bash
bash scripts/test_android_glue.sh   # the glue's host C++ tests (src/test/cpp) against fakes
cd platforms/android/lib
./gradlew testDebugUnitTest         # JVM tests: listener delivery, hooks, the helpers
# device test: creates a player, plays mediaUrl, attaches and replaces surfaces
./gradlew -Pmpv.tarballs=<dir> assembleDebugAndroidTest
adb install -r -t build/outputs/apk/androidTest/debug/mpv-android-debug-androidTest.apk
adb shell am instrument -w -e mediaUrl <url> com.edde746.mpv.test/androidx.test.runner.AndroidJUnitRunner
```

AGP 9 runs a library's unit tests against its debug build type only, hence
`testDebugUnitTest`.
