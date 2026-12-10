# Kotlin mpv engine

`kotlin/` is a Gradle build of three libraries that play media with this
repository's libmpv:

| Module | Coordinates | Targets | Holds |
| --- | --- | --- | --- |
| `mpv-engine` | `dev.edde746:mpv-engine` | JVM, Android, iOS, tvOS, macOS (arm64 and the simulators) | The engine contract (`PlayerEngine`, `PlayerEngineListener`, `EngineState`), mpv's state machine (`MpvState`, `MpvLifecycle`), the `loadfile` builder (`MpvLoad`), the options every platform sets (`MpvOptions`, `AudioOptions`, `PlaybackOptions`), subtitle style, video layout, skip segments, chapter markers and shader presets |
| `mpv-engine-jvm` | `dev.edde746:mpv-engine-jvm` | JVM (JDK 25) | The Windows and Linux engine: libmpv over the FFM API (jextract bindings), the Win32 child window and the X11/OpenGL render path under Compose |
| `mpv-engine-android` | `dev.edde746:mpv-engine-android` | Android (minSdk 26) | The Android engine on the `mpv-android` AAR (`vo=mediacodec` with an OSD surface, `vo=gpu` fallback) |

The package is `com.edde746.mpv.engine` (`.jvm`, `.android` for the platform
modules). Every module's version is `mpvEngine.version` in
`kotlin/gradle.properties`. They are published on Maven Central.

## Using it

Depend on `mpv-engine-jvm` or `mpv-engine-android`; both bring `mpv-engine`. A
Kotlin Multiplatform app's shared code depends on `mpv-engine` and an Apple
framework exports it (`export("dev.edde746:mpv-engine:<version>")`) so Swift can
drive `MpvState`, `MpvLifecycle` and `MpvLoad` around its own libmpv handle.

The app passes in what is its own:

- **Logging.** Set `EngineLog.logger` to an `EngineLogger` once at start-up. It
  receives every engine log line and redacts text (URLs, tokens) before the
  engine puts it into an error. The default prints to standard output and
  redacts nothing.
- **TLS roots.** `MpvEngineOptions(tlsCaFile = …)` on desktop and
  `MpvPlayerEngine(context, …, tlsCaFile = …)` on Android take a function that
  returns a PEM file for mpv's `tls-ca-file`; it runs when the engine creates
  its mpv handle. Without one, mpv's TLS verification uses its own roots.
- **Playback options.** `PlaybackOptions.of(hardwareDecoding, cacheMegabytes,
  decoder)` maps the app's settings to mpv options.
- **Subtitle style.** `SubtitleStyle` is the style mpv draws with; an app maps
  its own settings to it.

### Desktop natives

`mpv-engine-jvm` doesn't bundle libmpv. `MpvNatives` loads it from the
directory the `mpv.dir` system property names, else the `MPV_DIR` environment
variable, else `mpv/` in a packaged Compose app's resources: an extracted
`libmpv-windows` or `libmpv-linux` artifact (`artifacts.json`). On Linux the
`mpv.preload` property names a directory of shared objects loaded first
(`liblua5.2.so.0`, `libmujs.so.3`, `libdisplay-info.so.1` under their Ubuntu
sonames). The JVM needs `--enable-native-access=ALL-UNNAMED`.

### Android natives

`mpv-engine-android` depends on `edde746:mpv-android:<key>@aar`, the key
`artifacts.json` pins at the commit its `kotlin/v<version>` tag names. Its POM
names the AAR, which is not on Maven Central: it is an asset of one of this
repository's GitHub releases. A consumer adds an Ivy repository on that
release's URL beside Maven Central, as `kotlin/settings.gradle.kts` does:

```kotlin
// settings.gradle.kts. <assetBase>: platforms.android.libraries.mpv-android.assetBase
// in that commit's artifacts.json, else platforms.android.assetBase, e.g.
// https://github.com/edde746/mpv-build/releases/download/binaries-<commit>
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository {
                ivy {
                    name = "mpv-build"
                    url = uri("<assetBase>")
                    patternLayout { artifact("[artifact]-[revision].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("edde746", "mpv-android") }
        }
    }
}
```

Gradle then resolves `mpv-android-<key>.aar` from that release. Put its sha256
from `artifacts.json` in the app's dependency verification
([docs/android.md](android.md)).

## Building and testing

```sh
cd kotlin
./gradlew build
```

`build` runs the common tests on the JVM and on the Apple simulators and macOS
(on a Mac), the desktop module's unit tests and the Android unit tests. Two
suites need more than a build machine:

- `./gradlew :mpv-engine-jvm:libmpvTest -Pmpv.dir=<dir>` (or `MPV_DIR`) runs the
  desktop engine windowless against an extracted libmpv, on Windows and Linux.
  On Linux set `MPV_PRELOAD` as above.
- `./gradlew :mpv-engine-android:connectedDebugAndroidTest
  -Pandroid.testInstrumentationRunnerArguments.mediaUrl=<url>` runs the Android
  engine on a device or emulator against an HTTP media server: the sample at
  `mediaUrl` (default `http://127.0.0.1:8765/sample.mkv`) and the `/matrix/`
  files and live stream `MpvPlayerEngineDeviceTest` names beside it.

The jextract bindings in `mpv-engine-jvm/src/main/java` are regenerated with
`mpv-engine-jvm/jextract/generate.sh` (`MPV_INCLUDE` names mpv's headers).

## Publishing

A tag `kotlin/v<version>` publishes every module to Maven Central
(`.github/workflows/publish-kotlin.yml`): the tag's version must be
`mpvEngine.version`, the build and its tests pass, then
`./gradlew publishToMavenCentral` uploads, signs and releases, and the workflow
waits until Central has published it. A version on Central can't be replaced
or removed. `./gradlew publishToMavenLocal` builds the same publications
unsigned into `~/.m2`.

The multiplatform module's JVM and Android variants publish as
`mpv-engine-common-jvm` and `mpv-engine-common-android`, so they don't clash
with the platform engines.

## Gradle plugin

`gradle-plugin/` is `dev.edde746:mpv-artifacts-gradle-plugin`, the plugin
`dev.edde746.mpv-artifacts`: it fetches the libmpv tarballs of one desktop
group that a consumer's `mpv-build.lock.json` pins, verified against their
sha256 (`MpvArtifactsPlugin`'s documentation has the setup). A tag
`gradle-plugin/v<version>` publishes it to Maven Central
(`.github/workflows/publish-gradle-plugin.yml`), its version being
`gradle-plugin/build.gradle.kts`'s. `cd gradle-plugin && ./gradlew build` runs
its tests.
