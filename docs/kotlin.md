# Kotlin mpv engine

`kotlin/` is a Gradle build of three libraries that play media with this
repository's libmpv, and of the Android library they run on:

| Module | Coordinates | Targets | Holds |
| --- | --- | --- | --- |
| `mpv-engine-core` | `dev.edde746:mpv-engine-core` | JVM, Android, iOS and tvOS (arm64 and the simulators), macOS (arm64 and x86_64) | The engine contract (`PlayerEngine`, `PlayerEngineListener`, `EngineState`), mpv's state machine (`MpvState`, `MpvLifecycle`), the `loadfile` builder (`MpvLoad`), the options every platform sets (`MpvOptions`, `AudioOptions`, `PlaybackOptions`), subtitle style, video layout, skip segments, chapter markers and shader presets |
| `mpv-engine-desktop` | `dev.edde746:mpv-engine-desktop` | JVM (JDK 25) | The Windows and Linux engine: libmpv over the FFM API (jextract bindings), the Win32 child window and the Linux Wayland video plane under Compose |
| `mpv-engine-android` | `dev.edde746:mpv-engine-android` | Android (minSdk 25) | The Android engine on the `mpv-android` AAR (`vo=mediacodec` with an OSD surface, `vo=gpu` fallback) |
| `mpv-android` | `dev.edde746:mpv-android` | Android (minSdk 25) | The Android engine's native runtime: this repository's `mpv-android` AAR as `artifacts.json` pins it, republished unchanged (libmpv, FFmpeg and their JNI glue for every ABI, [docs/android.md](android.md)). No public API: apps use `mpv-engine-android`, and the AAR's classes (`com.edde746.mpv`) may change in any release |
| `mpv-subtitle-fonts` | `dev.edde746:mpv-subtitle-fonts` | Android (minSdk 25) | The Android engine's default subtitle fonts: Go Noto Current and its Hangul companion (about 16.7 MB) in the assets under `mpv-engine/subtitle-fonts/`, under the SIL Open Font License 1.1, whose `OFL.txt` lies beside them. No code |

The package is `dev.edde746.mpv.engine` (`.jvm`, `.android` for the platform
modules). Every module's version is `mpvEngine.version` in
`kotlin/gradle.properties`, except two that change far less often:
`mpv-android`'s is its pinned AAR's key in `artifacts.json` (the `<key>` of
`mpv-android-<key>.aar`) and `mpv-subtitle-fonts`' is `mpvSubtitleFonts.version`
in `kotlin/gradle.properties`. They are published to the Maven repository
https://maven.edde746.dev/ ([edde746/maven](https://github.com/edde746/maven)),
under the GPL-3.0 like the rest of this repository (the fonts under the SIL
Open Font License 1.1): an app that ships them is bound by its terms.

## Using it

Depend on `mpv-engine-desktop` or `mpv-engine-android`; both bring
`mpv-engine-core`, and `mpv-engine-android` brings `mpv-android` and
`mpv-subtitle-fonts`. A Kotlin Multiplatform app's shared code depends on
`mpv-engine-core` and an Apple
framework exports it (`export("dev.edde746:mpv-engine-core:<version>")`) so
Swift can drive `MpvState`, `MpvLifecycle` and `MpvLoad` around its own
libmpv handle.

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { maven("https://maven.edde746.dev/") }
            filter { includeGroup("dev.edde746") }
        }
        google()       // Android and Compose dependencies
        mavenCentral() // the rest
    }
}

// build.gradle.kts of the app
dependencies {
    implementation("dev.edde746:mpv-engine-android:0.2.10") // or mpv-engine-desktop
}
```

### Requirements

- **Kotlin 2.4.** The libraries are compiled with Kotlin 2.4.21; a consumer's
  compiler must read their metadata, so it needs Kotlin 2.4 or newer.
- **Android.** minSdk 25, compileSdk 36 or newer (`mpv-android` asks for 36 in
  its AAR metadata). AGP 9 compiles Kotlin with the Kotlin Gradle plugin on the
  build's classpath, and the one it brings by itself is older than 2.4: put
  2.4.21 there (as `kotlin/consumer-check/android` does).

  ```kotlin
  // build.gradle.kts of the app (or of its build's root project)
  buildscript {
      dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21") }
  }
  ```
- **Desktop.** See [Desktop engine](#desktop-engine) below: JDK 25,
  Compose Multiplatform 1.13.0 exactly, and an mpv-build libmpv.
- **Without Gradle** (Maven, Bazel, a plain classpath): Gradle's module
  metadata is what leads a consumer of `dev.edde746:mpv-engine-core` to its JVM
  or Android artifact, and nothing else reads it. Name the platform artifact
  instead: `dev.edde746:mpv-engine-core-jvm` for the engine API on the JVM.
  `mpv-engine-desktop`'s POM already names it.

The app passes in what is its own:

- **Logging.** Each engine takes an `EngineLog` (`MpvEngineOptions.log` on the
  desktop, `AndroidEngineOptions.log` on Android). By default it writes to the
  platform's log (`System.Logger`, logcat, `NSLog`) and passes every line
  through `MpvRedactor`, which removes credentials: URLs beyond their host,
  home directories, key-shaped values and tokens, and the whole value of a
  credential header. This also covers mpv's own lines, the desktop's `logFile`
  and error messages. The credential headers are
  `MpvRedactor.CREDENTIAL_HEADERS`: `Authorization`, `Proxy-Authorization`,
  `Cookie`, `Set-Cookie`, and every `X-*Token`, `X-*Key` and
  `X-*Authorization` (`*` is any run of letters, digits and `-`). An app that
  sends a credential in a header of its own adds its name, for example
  `EngineLog(redact = MpvRedactor(MpvRedactor.CREDENTIAL_HEADERS + "X-Device-Secret")::redact)`;
  otherwise mpv's verbose levels log that header's value. Pass
  `EngineLog(logger, redact)` to route lines to your own logger; replace the
  redaction only with one of your own. A logger that throws falls back to the
  platform's log instead of stopping the engine. A redaction that throws fails
  closed: the text it was given, and the rest of that line's texts (an
  exception's message and its causes'), are logged as `…`, and the platform's
  log gets one line naming only the class of what it threw.
- **TLS roots.** Streams are verified on every platform. On desktop see
  [TLS](#tls) below. On Android, HTTPS verifies by default against the issuers
  the app's trust manager accepts (its network security config's base trust:
  system CAs, plus user CAs where the config trusts them), which the engine
  exports to a PEM in the app's cache and writes again if the cache is
  cleared. One PEM serves every host, so the engine trusts the union of those
  issuers for every host: certificate pinning and per-domain network security
  config rules don't apply to playback. `AndroidEngineOptions.tlsCaFile`
  (`MpvPlayerEngine(context, AndroidEngineOptions { … })`) only replaces that
  set with another PEM, which the engine trusts for every host just the same:
  no CA file expresses pinning or per-domain rules.
- **Playback options.** `PlaybackOptions.of(hardwareDecoding, cacheMegabytes,
  decoder)` maps the app's settings to mpv options.
- **Subtitle style.** `SubtitleStyle` is the style mpv draws with; an app maps
  its own settings to it. On Android the engine draws with the default
  subtitle fonts of `mpv-subtitle-fonts`, a runtime dependency (Go Noto Current
  and its Hangul companion, about 16.7 MB, under the SIL Open Font License 1.1,
  whose `OFL.txt` lies beside them in the assets under
  `mpv-engine/subtitle-fonts/`). An app that ships those assets itself
  excludes it (`exclude(group = "dev.edde746", module = "mpv-subtitle-fonts")`);
  without fonts there the engine doesn't start, and every `load` fails naming
  the missing assets.
- **Subtitle brightness over HDR.** Some TVs show subtitles far too bright over
  HDR video. `MpvPlayerEngine.setHdrSubtitleBrightness(percent)` on Android dims
  them there and nowhere else; an app that offers it as a setting sends it as
  playback starts and whenever it changes.

### Desktop engine

#### Requirements

- **JDK 25 or later** (the FFM API). The JVM must let the library call native
  code: start it with `--enable-native-access=ALL-UNNAMED` (or the module's
  name on the module path). Without it, `MpvPlayerEngine(...)` and
  `desktopAudioPlayer(...)` throw at construction, naming the flag.
- **A compose-dcomp window.** The engine plays into a
  [compose-dcomp](https://github.com/edde746/compose-dcomp) window
  (`dev.edde746:compose-dcomp-host` 0.5.0, which the module depends on, with
  the Compose Multiplatform it is built for, 1.13.0): no AWT. The app runs
  its UI with `runDirectCompositionWindow` and follows compose-dcomp's own
  requirements (its shims first on the runtime class path, its native library).
  Its `org.jetbrains.compose.runtime:runtime-desktop` and
  `runtime-saveable-desktop` are jars without classes named like
  `androidx.compose.runtime`'s: a distribution that lays every jar into one
  folder (`installDist`) excludes them.
- **Windows** 10 or 11, and **Linux** in a Wayland session; see
  [Video](#video) below. There is no X11 support: compose-dcomp needs Wayland.

#### Video

`MpvVideoSurface(engine, window, modifier)` is the video of `engine` in
`window`, the `DirectCompositionWindowScope` the app's content runs in. Place
it under the player controls; it clears what Compose drew under it, so the
video shows through it and under everything drawn after it; it is black until
the video can show (Windows: mpv's child window exists and fills the window;
Linux: mpv's first frame). The engine starts mpv once it has been composed, and
attaches nothing after `release()`. An engine plays into one window, the
first it is shown in, for its whole life: a later window gets no video from it,
so another window takes another engine. Another engine at the same place is
another video: nothing of the last one carries over.

Compose it only once the window's `onReady` has returned. A failure before
that ends the window without `onCloseRequest`, so there is no moment to release
the engine, and its video would outlive the window.

- **Windows:** mpv (`vo=gpu-next`, d3d11) renders into a disabled child window
  of the compose-dcomp window, covering its client area, under the window's
  DirectComposition visuals; all input goes to Compose. HDR passthrough as
  mpv decides it (`target-colorspace-hint`).
  On release mpv terminates first, with its window still there; the child
  then paints its own black and goes when the video element leaves
  composition, or at once when the element isn't composed. `RELEASED` comes
  once mpv has terminated, with the child still there while the element is
  composed; without the element, once the child is destroyed too. A release
  that comes while the child is being made waits for it, and one that comes
  first means no child is made. A release never waits on the UI thread.
- **Linux:** mpv renders through EGL into a Wayland subsurface below the
  window's surface, over the video element's bounds, on the window's own
  connection (zero-copy VAAPI decoding; HDR described to the compositor through
  color-management-v1). The window commits for the plane through
  `requestCommit()` and tells it of each commit through
  `addOnFramePresentedListener`. At a fractional scale the plane maps through
  the window's own rounded extents, so a full-window video meets both edges.
- **Close the window only once the engine let go** (`release()`, then
  `awaitReleased` answering `RELEASED`; see [Releasing](#releasing)): the
  video lives on the window's HWND or `wl_surface`.
- **Linux system:** a compositor with `wl_subcompositor` and `wp_viewporter`,
  and EGL with an OpenGL ES 3 context (`libwayland-client.so.0`,
  `libwayland-egl.so.1`, `libEGL.so.1`). HDR also needs `wp_color_manager_v1`
  (parametric descriptions, the perceptual intent, BT.2020, PQ or HLG) and a
  10-bit or fp16 EGL config. Without a hardware OpenGL renderer mpv draws in
  software, at a high CPU cost.

`WaylandSession.compositorDescribesHdr` says whether the compositor can show
an HDR video plane, asked once on a connection of its own (no window needed);
false off Linux. The engine exports no window for portal dialogs: kmp-kit's
file dialogs do their own (`DialogParent.Wayland(display, surface)`).

#### libmpv

`mpv-engine-desktop` doesn't bundle libmpv. It loads an extracted mpv-build
`libmpv-windows` or `libmpv-linux` artifact (`artifacts.json`; the Gradle
plugin below fetches one), chosen once per process: `MpvNatives.select(dir,
preload = null)` before the first engine, or the system property
`-Ddev.edde746.mpv.dir=<dir>`, else `mpv/` in a packaged Compose app's
resources (`compose.application.resources.dir`). Selecting another directory
later throws. On Linux, `preload` (or `-Ddev.edde746.mpv.preload=<dir>`) names
a directory of shared objects loaded first (the Ubuntu sonames libmpv links:
`liblua5.2.so.0`, `libmujs.so.3`, `libdisplay-info.so.1`).

**Process-wide effect:** on Linux, loading libmpv sets the C library's
`LC_NUMERIC` to `C` for the whole process, once (mpv refuses to start
otherwise). Java's own formatting is unaffected; native code in the process
formats numbers with `.`.

#### TLS

Streams are verified (`tls-verify=yes`). By default mpv trusts the JDK's roots
plus the system's (Windows' certificate store as the user sees it; on Linux the
distribution's CA bundle), written once per process to a temporary PEM only the
user can read, deleted at exit. Pass `MpvEngineOptions { tlsCaFile = <pem> }`
to use the roots your HTTP client trusts instead; a `tls-ca-file` line of the
user's mpv.conf (`userConfig`) wins over both.

#### mpv.conf

`MpvEngineOptions { userConfig = MpvUserConfig.of(text) }` is the user's
mpv.conf: mpv reads it after the engine's own options, and its lines win over
the engine's later writes. The video host keeps a few names for itself; the
engine skips their lines and logs a warning naming why:

- **Windows:** `wid`, the host's child window mpv renders into. A config's
  `vo`, `gpu-api` or `gpu-context` still reaches mpv and renders into it.
- **Linux (Wayland):** `vo`, `gpu-api` and `gpu-context` (the video plane
  renders through `vo=libmpv`; a windowed output would open a window of its
  own), and `target-trc`, `target-prim`, `target-peak` and `tone-mapping`,
  which the plane sets from the HDR output it describes to the compositor.

Since every desktop host keeps at least one name, the engine also skips the
config's `include` lines on the desktop, with the same warning: a file mpv
includes could set a kept name without the engine ever seeing the line. A user
who keeps options in another file puts those lines in mpv.conf itself. For the
same reason a `profile` line naming one of mpv's built-in profiles that sets a
kept name is skipped (`profile=encoding` sets `vo`); the config's own profiles
are checked line by line and still apply.

On Android a GL vo session on a GPU without 16-bit textures
(`GL_EXT_texture_norm16`) moves eight render options to a cheap tier
(`bilinear` for `scale`, `cscale` and `dscale`, `dither=no`,
`tone-mapping=mobius`, and `correct-downscaling`, `linear-downscaling` and
`sigmoid-upscaling` off) and puts them back when it ends. An option a config
line sets stays as the line has it, also where it names mpv's default
(`scale=lanczos`). Keeping a scaler other than `bilinear` (`scale=lanczos`),
or one of the three scaling options at `yes`, costs the one-pass drawing: mpv
draws through its offscreen texture again, which on a Sony TV's Mali-T860
showed no picture at all. `dither` and `tone-mapping` don't. Options a profile sets are replaced where they still hold mpv's
default.

An app that must set one of the output's names anyway passes it in
`MpvEngineOptions.extraOptions`, applied after the host's options. The Wayland
plane's colour names can't be overridden: it rewrites them as the output
changes.

#### Releasing

`engine.release()`, then `engine.awaitReleased(timeout)`, which says how the
release ended (`ReleaseOutcome`):

- `RELEASED`: mpv's core is destroyed and the video output let go of the
  window. The window may close now.
- `ABANDONED`: a native call (a video driver's, typically) never returned, so
  the video output, and maybe mpv's core, are left alive on the window. The
  window's native side must outlive them for the rest of the process; log it.
  Never close the window (`DirectCompositionWindowState.close()`): its
  teardown destroys the HWND or `wl_surface` the video output is attached to.
  Cover the video with the app's own UI, or minimize the window
  (`placementMode = WindowPlacementMode.Minimized`; on Wayland only the user
  can restore it), or end the process.
- `PENDING`: not finished within `timeout` (mpv's own teardown can wait on the
  network). Wait again, or treat the window as for `ABANDONED`.

#### Changes from the engine's earlier, app-internal form

- `PASSTHROUGH_CODECS` is `MPV_PASSTHROUGH_CODECS`.
- The system properties `mpv.dir` and `mpv.preload` are
  `dev.edde746.mpv.dir` and `dev.edde746.mpv.preload`; the library no longer
  reads the `MPV_DIR` environment variable (this build's own `libmpvTest` task
  still takes `-Pmpv.dir` or `MPV_DIR`).
- `awaitReleased` answers a `ReleaseOutcome` instead of a `Boolean`: `true`
  meant only that the release ended, not that the window could go.

### Android natives

`mpv-engine-android` depends on `dev.edde746:mpv-android:<key>`: the AAR
`artifacts.json` pins at the commit the `kotlin/v<version>` tag names, at its
key as the version, which the release checks against its sha256 and publishes
unchanged unless the Maven repository already holds that key. Nothing beyond
the repositories above is needed. It is the
engine's native runtime and has no public API: the engine depends on it as an
implementation detail (so an app doesn't compile against it), and its classes
in `com.edde746.mpv` may change in any release. Apps use `mpv-engine-android`.

An app that also pins `mpv-android` itself through the Ivy route of
[docs/android.md](android.md) (`edde746:mpv-android:<key>@aar`) gets two
modules with the same classes; it uses one of the two.

## Building and testing

```sh
cd kotlin
./gradlew build
```

`build` runs the common tests on the JVM and on the Apple simulators and macOS
(on a Mac), the desktop module's unit tests and the Android unit tests, checks
each module's public API against its dump (below) and the pinned `mpv-android`
AAR against `artifacts.json`'s sha256. Two suites need more than a build
machine:

- `./gradlew :mpv-engine-desktop:libmpvTest -Pmpv.dir=<dir>` (or `MPV_DIR`) runs the
  desktop engine windowless against an extracted libmpv, on Windows and Linux.
  On Linux set `MPV_PRELOAD` to the preload directory. The Libraries workflow
  runs it on Linux.
- `./gradlew :mpv-engine-android:connectedDebugAndroidTest
  -Pandroid.testInstrumentationRunnerArguments.mediaUrl=<url>` runs the Android
  engine on a device or emulator against an HTTP media server: the sample at
  `mediaUrl` (default `http://127.0.0.1:8765/sample.mkv`) and the `/matrix/`
  files and live stream `MpvPlayerEngineDeviceTest` names beside it. For the
  default URL, serve those files on port 8765 of the computer the device is
  plugged into and forward the device's port to it first:
  `adb reverse tcp:8765 tcp:8765` (with `adb -s <serial>` or `ANDROID_SERIAL`
  where several devices are connected; `adb reverse --remove tcp:8765` undoes
  it). An emulator reaches the computer at `http://10.0.2.2:8765/sample.mkv`
  instead.

The jextract bindings in `mpv-engine-desktop/src/main/java` (package
`dev.edde746.mpv.engine.jvm.internal.ffi`) are regenerated with
`mpv-engine-desktop/jextract/generate.sh` (`MPV_INCLUDE` names mpv's headers).

### Public API

Every module's public API is written down in its `api/` folder (Kotlin's ABI
validation; for the Android library the same format over its release classes).
`check` fails while the code's API differs from it. After a deliberate change:

```sh
./gradlew updateKotlinAbi   # rewrites every module's api/, then commit it
```

A released version's API only grows: removing or changing a declaration breaks
the apps built against it. Nothing in a package under `.internal` is API, even
where Java makes it public (`mpv-engine-desktop`'s libmpv bindings): it may
change in any release, and its `api/` dump leaves it out.

### Consumer check

```sh
./gradlew publishAllPublicationsToStagingRepository  # into build/staging-repo
consumer-check/run.sh
```

builds a JVM app (`installDist`, `run`), an Android app (an APK at compileSdk
36 that must hold `libmpv.so` for every ABI) and, on a Mac, Kotlin/Native
programs and a macOS framework exporting `mpv-engine-core`, which
`consumer-check/apple/swift/` is type-checked against (the API as Swift code
calls it), all against the staged publication, with only Maven Central and
Google besides (and compose-dcomp from `https://maven.edde746.dev/`, which the
desktop engine depends on), and fails when two modules' Gradle metadata name a file alike
(two jars of one name in an app's `lib/`).

### What CI covers

The Libraries workflow (`.github/workflows/libraries.yml`), which every
release's commit must have passed, exercises:

- the Kotlin modules' `build` on macOS: common tests on the JVM, the Apple
  simulators and macOS, the desktop and Android unit tests, the API dumps and
  the pinned `mpv-android` AAR's sha256;
- the desktop engine against the pinned `libmpv-linux` on Linux, headless
  (`vo=null`): `libmpvTest`;
- the staged publication and its consumer builds (above);
- the Gradle plugin's tests and its consumer check;
- `swift build` and `swift test` for `MpvEngine`.

It does not exercise video on any platform: the Win32 child window, the
Wayland plane, an Android device (playback, verified HTTPS, subtitle
rendering) or Apple display layers. `libmpvTest` on Windows and the Android
device tests run only by hand, as above.

## Publishing

A tag `kotlin/v<version>` publishes every module to the Cloudflare R2 Maven
repository served at https://maven.edde746.dev/ (via
[edde746/maven](https://github.com/edde746/maven)'s actions,
`.github/workflows/publish-kotlin.yml`), `mpv-android` and `mpv-subtitle-fonts`
only when it doesn't hold their version yet (`kotlin/published.sh`):

1. `verify` checks that the tag's version is `mpvEngine.version`, that `main`
   holds the tagged commit and that the Libraries workflow
   (`.github/workflows/libraries.yml`) passed on its push to `main`; then it
   checks the pinned Android libraries against the commit
   (`scripts/keys.py verify --platform-group android`) and the published
   `mpv-android` and `mpv-subtitle-fonts` of their versions, if any: each must
   be complete (listed in its `maven-metadata.xml`, every artifact with its
   checksums and signature) and hold the pinned AAR's sha256 or the module's
   fonts (`kotlin/published.sh`); then
   it builds and tests, stages the publication and runs the consumer check.
2. `publish` runs in the `release` environment once a maintainer approves it:
   it pulls existing `maven-metadata.xml` files from R2, runs
   `./gradlew publishAllPublicationsToMavenRepository` to sign every module
   (leaving out `mpv-android` and `mpv-subtitle-fonts` where the repository holds
   their version) and merge the version into `maven-metadata.xml`, and uploads
   the new files to R2 with `If-None-Match: *` so it fails rather than replace a
   file a published version holds. No javadoc jars are published: only Maven
   Central asks for them.

So: merge to `main`, wait for the Libraries workflow to pass, then push the tag
on that commit. A dispatch of the workflow runs `verify` alone.

New fonts in `mpv-subtitle-fonts` need a new `mpvSubtitleFonts.version`: the
release fails while the published version holds other fonts.

The modules' artifacts carry this repository's `LICENSE` and `kotlin/NOTICE`
under `META-INF/licenses/<module>/`, `mpv-subtitle-fonts` aside (its
`OFL.txt` lies beside the fonts). The multiplatform module's variants publish
as `mpv-engine-core-<target>`: `mpv-engine-core-jvm`, `mpv-engine-core-android`,
`mpv-engine-core-iosarm64` and so on.

### Repository settings

The workflows rely on these settings of the GitHub repository, as they are
today:

- **Environment `release`** (Settings, Environments): a required reviewer,
  deployment branches and tags limited to the tag patterns `kotlin/v*` and
  `gradle-plugin/v*`, and the secrets `R2_ENDPOINT`, `R2_ACCESS_KEY_ID`,
  `R2_SECRET_ACCESS_KEY` (bucket-scoped R2 API token for the `maven` bucket),
  `SIGNING_KEY` (the ASCII-armoured private key) and `SIGNING_KEY_PASSWORD`,
  which no other workflow can read. With a single maintainer, the reviewer
  approves their own deployment: the approval is a pause before the publish,
  not a second person's check.
- **Tag ruleset** on `kotlin/v*` and `gradle-plugin/v*`: only maintainers may
  create them, and nobody else may update or delete them. The repository
  admin's bypass of the ruleset also covers updating and deleting release
  tags.
- **Branch ruleset** on `main`: no deletion and no force push, nothing more.
  `main` can't require pull requests or status checks: `publish.yml` commits
  the binaries' manifest to `main` as the GitHub Actions bot, and a personal
  repository can't list that app as a bypass. The release gate is the `verify`
  job instead: it publishes only a `main` commit the Libraries workflow passed
  on.

Once a second maintainer joins, enable "Prevent self-review" on the `release`
environment, and narrow the tag ruleset's bypass so that no one can update or
delete a release tag.

## Gradle plugin

`gradle-plugin/` is `dev.edde746:mpv-artifacts-gradle-plugin`, the plugin
`dev.edde746.mpv-artifacts`: it fetches the libmpv tarballs of one desktop
group (`linux` or `windows`) that a consumer's lock file pins, verifies each
against its sha256 and extracts it into `build/mpv/<variant>/`, for
`MpvNatives.select` or `dev.edde746.mpv.dir`. It runs on Gradle 8.14 or newer
(checked on 8.14.3, 9.0.0 and 9.8.0) and JDK 17 or newer.

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        exclusiveContent {
            forRepository { maven("https://maven.edde746.dev/") }
            filter {
                includeGroup("dev.edde746")
                includeGroup("dev.edde746.mpv-artifacts")
            }
        }
        gradlePluginPortal()
    }
}

// build.gradle.kts of the module that packages the natives
plugins {
    id("dev.edde746.mpv-artifacts") version "0.1.0"
}

mpvArtifacts {
    group.set("linux")                                       // or "windows"
    // lockFile.set(file("…"))                                // default: the root project's mpv-build.lock.json
    // applePinFile.set(layout.settingsDirectory.file("apple/project.yml"))
}
```

It registers `fetchMpv<Variant>` per variant of the group (`fetchMpvX8664`,
`fetchMpvAarch64`) and `fetchMpv` for all of them. Downloads are cached in the
Gradle user home's `caches/mpv-artifacts/<sha256>/`, so two builds that pin
different bytes under one file name never share a file. `.tar.zst` assets (the `linux`
group's) are extracted by the system `tar`, which must read zstd: macOS's
bsdtar does, GNU tar does with `zstd` installed. `.zip` assets (the
`windows` group's) need nothing.

The lock, `mpv-build.lock.json` (formatVersion 2), pins one mpv-build commit's
assets; `apple.commit` is needed only with `applePinFile`, which then must
name the same commit on its `revision: <sha> # mpv-build pin` line:

```json
{
  "formatVersion": 2,
  "artifacts": {
    "apple": { "commit": "<40-character mpv-build commit>" },
    "linux": {
      "assetBase": "https://github.com/edde746/mpv-build/releases/download/binaries-linux",
      "assets": {
        "x86_64": {
          "asset": "libmpv-linux-<key>-x86_64.tar.zst",
          "assetBase": "https://github.com/edde746/mpv-build/releases/download/binaries-<run>",
          "checksum": "<sha256>"
        }
      }
    }
  }
}
```

Each group is `artifacts.json`'s at that commit: `assetBase` is
`platforms.<group>.assetBase` and `assets` is
`platforms.<group>.libraries.libmpv-<group>.prebuilt`, whose entries may carry
an `assetBase` of their own. This writes the lock for a commit:

```sh
commit=<40-character mpv-build commit>
curl -fsSL "https://raw.githubusercontent.com/edde746/mpv-build/$commit/artifacts.json" |
  jq --arg commit "$commit" '{formatVersion: 2, artifacts: ({apple: {commit: $commit}} + (.platforms
    | with_entries(select(.key == "linux" or .key == "windows")
    | .value = {assetBase: .value.assetBase, assets: .value.libraries["libmpv-" + .key].prebuilt})))}' \
  > mpv-build.lock.json
```

The build fails while it configures when the lock lacks the group, holds no
assets, or an entry lacks a file name, an archive type the plugin extracts, a
sha256 or an http(s) `assetBase`; every message names the lock's path. There is
no unpinned fallback.

`cd gradle-plugin && ./gradlew build` runs its tests and checks its public API
against `gradle-plugin/api/` (`./gradlew updateKotlinAbi` after a deliberate
change). `./gradlew publishAllPublicationsToStagingRepository` then
`consumer-check/run.sh` applies the staged plugin in a build with a lock from
this commit's `artifacts.json` and fetches `windows/x86_64` through it. A tag
`gradle-plugin/v<version>` publishes it as the Kotlin engine is published
(`.github/workflows/publish-gradle-plugin.yml`, the same `verify` and `release`
environment, committing `dev.edde746 mpv-build gradle-plugin <version>`), its
version being
`gradle-plugin/build.gradle.kts`'s.
