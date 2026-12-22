# Apple

The apple group publishes one XCFramework zip per library, and the per-platform
thin zips `make build use-prebuilt` restores, to the release of the publish run
that built them (`binaries-<first 12 hex of the commit>`; those published
before per-run releases stay in
[`binaries-apple`](https://github.com/edde746/mpv-build/releases/tag/binaries-apple)).
`Package.swift` is rendered from the `platforms.apple` section of
`artifacts.json` and exposes them as the `MPVKit` product. The build driver is
the SwiftPM package in `Sources/BuildScripts/` (`make build`); the publish job
merges the per-platform legs with `scripts/merge_xcframeworks.py`.

Libraries this repository does not compile come from the prebuilt releases
`versions.json` pins (mostly `mpvkit/*-build`). Their licence texts, and those
of everything built here, ship as the `_MPVKit` target's resources
(`Sources/_MPVKit/licenses/`), which Xcode embeds in every app as
`MPVKit__MPVKit.bundle/licenses/`; see
[Licence texts](../README.md#licence-texts).

## The MpvEngine product

`MpvEngine` (`Sources/MpvEngine/`) is a Swift engine over the package's
libmpv, for iOS, tvOS and macOS. It holds no player logic: a player decides
what to set, observe and show, and builds on these pieces.

- **Requirements.** Swift 6.2 (Xcode 26) or later: the product builds against
  the iOS, tvOS and macOS 26 SDKs, and an older compiler stops at an `#error`
  saying so. The manifest stays at tools version 5.8, MPVKit's own floor;
  an app that depends only on `MPVKit` never builds `MpvEngine`.
- **Versions.** `MpvEngine` has no version of its own. A consumer pins a
  commit of this repository, as it does for MPVKit's binaries; a commit that
  changes `MpvEngine`'s API marks its subject as a breaking change
  (`feat(apple)!:`).
- `MpvCore`: one libmpv core. `start(_:layer:onEvent:)` creates its handle
  from an `MpvConfiguration` (TLS, the options in order, a config directory,
  the observed properties) with `layer` as mpv's `wid`; the first libmpv call
  that fails ends the handle and is thrown as an `MpvError`. Commands,
  property writes and reads use libmpv's async API. Events (`MpvEvent`:
  property changes as `MpvValue`, file start, load, restart and end, log
  lines, a failed request without a completion, `drained` after each batch,
  and `shutdown`) go to `onEvent` until the handle ends; `setLogLevel(_:)`
  changes the log level the start set. `MpvEvent` gains cases as the core
  reports more of libmpv's events: a switch over it keeps a `default`.
- **Playlist entries.** `loadfile(_:completion:)` runs mpv's `loadfile` and
  answers with the playlist entry it made, before that file's `startFile`.
  `startFile(playlistEntryId:)` and `MpvEndFile.playlistEntryId` name the
  entry each file event is about, so a player tells a replaced file's late
  events from the next load's (the Kotlin core's `MpvLoadEntries.loadOf`
  maps an entry to its load). `fileLoaded` and `playbackRestart` carry no
  entry: they belong to the file of the last `startFile`.
- **Threading.** The core is confined to its own serial `queue`: every call
  is made there, which every build checks (a call from elsewhere traps), and
  every event and completion runs there. vo_avfoundation `dispatch_sync`s
  layer work to the main thread, so the main thread never waits for `queue`.
  `queue` waits for the player only in `start` and `destroy`
  (`mpv_initialize`, `mpv_terminate_destroy`).
- **The end.** `destroy()`, mpv's own shutdown (a `quit`: the core ends the
  handle, then reports `shutdown`), or letting go of a running core, which
  then ends on its queue. The core keeps `layer` until its handle is gone.
  Every request completes exactly once, to its own completion: with mpv's
  answer, or with `MPV_ERROR_UNINITIALIZED` when the core isn't running or
  ends first. A start's requests in flight at its end complete after the end
  (at a shutdown, after the `shutdown` event), even when a callback before
  them (the `shutdown` handler, an earlier completion) has started the core
  again: an app that restarts from those callbacks tags its requests with a
  generation of its own. A callback may destroy or start the core again: the
  batch it came from ends there, and no event of an ended start follows.
- **TLS.** `MpvConfiguration.tls` has no default. `.verify(caFile:)` sets
  `tls-verify=yes` with a PEM of the roots to trust: mpv-build's FFmpeg uses
  OpenSSL, which reads neither the system's trust store nor the app's, so
  the app ships or writes that file (Mozilla's roots, as curl publishes them
  in `cacert.pem`, with any it trusts besides). `start` fails, naming why,
  when the file can't be read, holds no PEM certificate, or holds one that
  doesn't parse. `.insecure` (`tls-verify=no`) is the explicit opt-out.
  An option or a config file that changes either value fails the start.
- **Redaction.** Every log line (`MpvEvent.logMessage`) and every error the
  core reports passes through `MpvCore(redact:)` first, `MpvRedactor`'s rules
  by default: mpv's lines name the URLs it opens and echo the
  `http-header-fields` it sends. The values of credential headers
  (`Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie`,
  `X-*Token`, `X-*Key`, `X-*Authorization`) and of credential pairs become
  `…`, a URL keeps only its origin, and a home directory becomes `~`.
  `MpvRedactor(credentialHeaders:)` extends the header set; an app with a
  redactor of its own passes it instead. A failed property write names the
  property, never its value. The Kotlin engines apply the same rules.
- **Locale.** libmpv runs only in the C numeric locale, which Apple processes
  start in. The core never changes it: in another, `start` fails with an
  error naming it, and an app that calls `setlocale(LC_ALL, "")` sets
  `LC_NUMERIC` back to `"C"` itself before starting a core.
- **Options.** `MpvCore` sets no mpv defaults: a configuration's options are
  all it sets, besides TLS and the config directory. Without `ytdl=no`, mpv's
  ytdl hook (macOS, whose libmpv has Lua) can hand a URL to the first of
  `yt-dlp`, `yt-dlp_x86` and `youtube-dl` it finds on the PATH: a `ytdl://`
  URL, and an HTTP(S) URL on YouTube or Twitch (its `include` list), before
  mpv opens it; any other HTTP(S) URL once mpv has failed to open it. A
  client that doesn't want mpv to run `yt-dlp` passes
  `MpvOption("ytdl", "no", ifAvailable: true)` (iOS's and tvOS's libmpv has
  no Lua, and no such option), or the Kotlin core's `COMMON_MPV_OPTIONS`, as
  the Kotlin engines and the apps' Swift engines apply them.
- `MpvAppleOutput`: vo_avfoundation's and the audio outputs' options for each
  platform, the `ao` list, and the formats passthrough names in `audio-spdif`.
- `MpvConfiguration.fallbackFontDirectory(font:in:)`: a config directory whose
  `subfont.ttf` links to a font, libass's last resort where FreeType can't read
  the system's CJK fallback.
- `MpvDisplayLayer`, on the main thread, where vo_avfoundation reads its
  layer: `place(_:in:scale:)`, `show(_:gravity:zoom:stretchX:stretchY:logger:clip:)`
  (fit, stretch and zoom by the layer's transform, which keeps HDR and Dolby
  Vision), `showExtendedDynamicRange(_:_:logger:)` (iOS 17 and macOS 14 on)
  and `capture(_:)`: the frame on screen with vo_avfoundation's subtitles over
  it, which mpv's `screenshot` can't take of a hardware-decoded frame (iOS and
  tvOS 17.4, macOS 14.4 on).
- `MpvDisplayFormat`: what the display should be set up for while a video
  plays, with the Dolby Vision profile the decoder outputs (profile 7 becomes
  8.1), the video's peak and colour tags (`extendsDynamicRange`: EDR only for
  a video brighter than SDR white), and `formatDescription(range:)` for
  tvOS's `AVDisplayCriteria`.

`swift test` covers what runs without a video: value conversion, option
building, the font directory, the display format and its Dolby Vision record,
and a real core with `vo=null` and `ao=null` (start, a failing option, TLS as
mpv took it, the locale, property writes, reads and observation, command
failures, and every way it ends). What needs a picture (the display layer,
EDR, frame capture, the display mode switch, playback through
vo_avfoundation) runs only in an app, on a device or a simulator.

## Testing a local build in the Demo apps

The Demo projects (`Demo/Demo.xcworkspace`) reference this package by local
path. To run them against a local `make build`, point the binary targets in
`Package.swift` at the zips it wrote, one per framework:

```swift
.binaryTarget(name: "Libmpv", path: "dist/release/Libmpv.xcframework.zip"),
.binaryTarget(name: "Libavcodec", path: "dist/release/Libavcodec.xcframework.zip"),
// ... Libavdevice, Libavformat, Libavfilter, Libavutil, Libswresample, Libswscale
```

Do not commit that edit: `keys.py verify` requires `Package.swift` to match
`artifacts.json`.

## Static pkg-config consumers

Configure the install paths in `pkgconfig-example` and select an Xcode
compatible with the compiler that built the binaries. `mpv.pc` adds the Swift
runtime and compatibility-library flags, but its `swift_toolchain` value is a
placeholder. Set it in the installed file or on the command line:

```bash
swift_compiler="$(xcrun --find swiftc)"
swift_toolchain="$(dirname "$(dirname "$(dirname "$swift_compiler")")")"
pkg-config --define-variable="swift_toolchain=$swift_toolchain" --static --libs mpv
```

Use the metadata of the target slice: device and simulator Swift libraries
live in different toolchain directories. The SwiftPM wrapper contains Swift
source for the same reason, so C and Objective-C consumers also get the Swift
runtime and back-deployment libraries.

## Starting a file quickly on iOS and tvOS

Measured on an iPhone Air, a local file plays 45-55 ms after `loadfile`
(80 ms for 4K HEVC); `mpv_create` and `mpv_initialize` take under 8 ms
together. Three things outside libmpv decide whether it stays there:

- **Activate the audio session before `loadfile`**, off the main thread
  (`AVAudioSession.setCategory`, then `setActive(true)`). An audio output
  that finds the session inactive activates it itself, on mpv's core thread:
  42 ms the first time in a process and about 26 ms after the last output
  deactivated it, during which nothing else of the file starts. The first
  video frame no longer waits for that (patch 0046), the start of playback
  does, unless the frame itself waits for the network: then the output
  opens meanwhile.
- **Do not hold the main thread.** `vo=avfoundation` reads and changes the
  display layer on the main thread and waits for it: once when the VO is
  created (patch 0047; seven times before it) and once for each change of the
  layer's size, scale or gravity. A main thread that works in pieces with
  gaps costs nothing; one that is busy for 100 ms delays the first frame by
  up to that long. Never call libmpv from the main thread in a way that
  waits for the VO.
- **Network files pay per connection.** FFmpeg's http protocol opens a new
  connection for every seek, and a Matroska file muxed by mkvmerge has its
  Cues and Tags at the end: three connections before the first frame against
  one for a file with only the Cues there, 220 ms against 90 ms with 50 ms
  per response. An MP4 with its `moov` at the end pays the same.

## The display layer's clock

vo_avfoundation sets the display layer's `controlTimebase` and stamps samples
on it. Its time is not the playback position:

- With `avfoundation-presentation=media` (the default on iOS and macOS) it
  runs at the playback speed, but stamps never go back (patch 0050): after a
  seek back, or in the next file, the clock runs on from the latest stamp
  before it. It drops to 0 while a seek or a new file waits for its first
  frame.
- With `host` (tvOS always, macOS through `MpvAppleOutput`) it is mpv's
  monotonic time.

A host that hands AVKit a time range on this clock
(`pictureInPictureControllerTimeRangeForPlayback`) starts it at the clock's
time less mpv's `time-pos`, never at zero, and calls
`invalidatePlaybackState()` when the two drift apart: after a seek, at a
speed other than 1 or after a stall.

## AVPlayer passthrough output

`ao_avfoundation`'s compressed (AVPlayer) sink needs a host that services the
main dispatch queue: AVPlayer attaches its item on the main thread. A host
whose main thread never does (a command-line client blocked in
`mpv_wait_event()`) gets no resource-loader call; the output seeks to the start
after about 2 s and falls back to PCM after about 4.4 s, and both log lines say
AVPlayer made no resource requests. Run the main loop on the main thread
(`NSApplication`, `RunLoop.main.run()` or `dispatchMain()`) and drive libmpv
from another thread.

A passthrough output that cannot play its stream after opening (this sink, or
`ao_spatial`'s renderer) calls `ao_request_pcm_fallback()`. The player decodes
that track to PCM and seeks back to the playback position. The fallback
belongs to the track: the next track or file, or a later output reload, tries
passthrough again. Patches 0040-0042 carry the details.

## Spatial audio (`ao=spatial`)

`ao_spatial` (patch 0039) plays TrueHD Atmos and DTS:X by handing mpv's IEC
61937 bursts to SpatialAudioBridge's `SpatialAudioPassthroughSink`, which
unpacks, converts and queues APAC on the output's synchronizer.

- **Where it exists.** OS 26 on arm64 tvOS and its simulator, and on iOS and
  its simulators. macOS, Mac Catalyst, arm64e and Intel tvOS keep their other
  audio outputs: macOS links LuaJIT, and LuaJIT, C++, Objective-C and the
  core's Rust would need four unwind personality routines, one more than the
  compact-unwind format allows.
- **Fallback.** TrueHD/DTS-HD and conversion failures fall back to PCM. With
  `ao=spatial,` on a slice without the driver, the trailing comma enables
  ordinary output probing; no other Apple output takes TrueHD/DTS-HD
  passthrough, so mpv disables SPDIF and decodes to PCM. That path was checked
  by reading the source, not run. On macOS, CoreAudio hands non-PCM to
  `coreaudio_exclusive`, which accepts SPDIF, so a macOS host must not request
  TrueHD/DTS-HD passthrough itself.
- **Clock.** The driver owns the synchronizer's rate. The clock starts once the
  sink is ready, stops with 250 ms of converted audio left, and resumes with
  500 ms queued, or 250 ms when the sink takes no more. A slow conversion
  holds playback instead of letting the renderer drop late audio. These are
  scheduling policies, not timing guarantees.
- **Buffering.** About half a second the sink cannot take yet waits in the
  output and counts against `free_samples`; the sink buffers a second ahead of
  the renderer. Silence converts to nothing, so the output opts out of
  `audio-stream-silence`. An IEC 61937 pause burst or format change starts a
  new timeline; any other sink failure requests the PCM fallback.
- **Audio session.** Like mpv's other Apple outputs, it sets the session's
  category, mode and multichannel support and activates it when it opens, then
  leaves it to the host.

### How it is built

`scripts/build_spatial.py` compiles the SpatialAudioBridge commit pinned in
`versions.json` with `cargo --locked` and the Rust version in
`toolchain/apple.txt`. The Rust core and Swift sink are folded into `Libmpv`;
that pin and `build_spatial.py` are part of libmpv's content key only. There is
no separate SpatialAudioBridge package or application callback. The binary
includes the silent Atmos clip and its licence notices.

The Rust core is built as a fat-LTO staticlib and prelinked into one object in
which only `sab_*` and a weak `rust_eh_personality` stay global, so it does not
collide with libdovi's Rust runtime. The Swift sink is compiled as one
whole-module object and prelinked the same way, with only its `mp_spatial_*`
entry points global. Its weak copies of standard library specializations
(`Clock.sleep`, `Task`'s thunks, collection lookups) are local, so an app's
link never coalesces them with the app's own copies, which another compiler or
deployment target lays out differently: an app that kept its own
`Clock.sleep` with the sink's async function pointer (a smaller context size)
aborted in `swift_task_dealloc` on its first `Task.sleep(for:)`. The build
checks both objects' exports for every slice.

### Its tests

| Script | What it checks | Runs in |
| --- | --- | --- |
| `scripts/test_ao_spatial.sh` | The driver against a real synchronizer and a fake sink: admission, clock start/hold/resume, pause, silence, gaps, EOF, the PCM fallback. | `ci.yml`, `publish.yml` |
| `scripts/test_spatial_feed.sh` | The production Swift bridge with the pinned sink and IEC unpacker against a fake renderer. | `ci.yml`, `publish.yml` |
| `scripts/test_spatial_archives.sh <patched-mpv> <platform>` | The installed slices: exports, a link with force-loaded libdovi, an Objective-C consumer through `mpv.pc`. | `publish.yml`, after each platform build |
| `scripts/test_spatial_swiftpm.sh <release-dir>` | An Objective-C-only app on iOS and tvOS linked through the packaged SwiftPM product (needs XcodeGen). | `publish.yml`, after packaging |
| `scripts/test_spatial_renderer.sh <patched-mpv> <built-spatial-dir> <iec-file> <1=truehd\|2=dtshd> <expect-failure:0\|1> [libdovi-archive]` | A real, muted renderer on macOS. Make the IEC file with FFmpeg's `spdif` muxer (`-dtshd_rate 768000` for DTS-HD). | manual |

None of these opens an audio device or establishes receiver behaviour.
