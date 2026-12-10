package com.edde746.mpv.engine

/** mpv's `volume-max`: 100 is unity gain, the rest up to this amplifies ([PlayerEngine.setVolume]'s range). */
const val VOLUME_MAX = 130.0

/**
 * The mpv options every engine sets, on every platform, before its own and before `mpv_initialize`.
 * libmpv's own `[libmpv]` profile (mpv's `etc/builtin.conf`) already turns off config files, the terminal, mpv's input
 * bindings and the OSC everywhere; platform options (`vo`, `ao`, `hwdec-*`, `gpu-*`, HDR, subtitle fonts) stay in each
 * engine.
 *
 * mpv's other builtin scripts are all off: the engine uses none, and each is a Lua state and thread of its own in every
 * player.
 * ytdl_hook hooks every load, with nothing to resolve in a resolved stream URL; auto_profiles, at its default `auto`,
 * hooks the load and exits for want of a conditional profile, so a file opening meanwhile logs "client removed during
 * hook handling". Their options exist only in a libmpv with Lua (Android's, Windows', Linux's and macOS's, not iOS' or
 * tvOS'), `load-scripts` only in one with some scripting: the Apple engine skips the options its libmpv doesn't know.
 */
val COMMON_MPV_OPTIONS: Map<String, String> = linkedMapOf(
    // Pause on the last frame at the end instead of unloading, so the end is a state and a seek after it works.
    "keep-open" to "yes",
    "volume-max" to VOLUME_MAX.toString(),
    // The app keeps the display awake by its own rule, not mpv's.
    "stop-screensaver" to "no",
    // Text subtitles (SRT and the like) take a left-to-right base direction, as VSFilter and ExoPlayer draw them:
    // right-to-left subtitles are written for that, their punctuation at the line's logical start (Hebrew, Arabic).
    // Only a startup option: mpv doesn't restyle a loaded track when it changes.
    "sub-vsfilter-bidi-compat" to "yes",
    "ytdl" to "no",
    "load-stats-overlay" to "no",
    "load-console" to "no",
    "load-auto-profiles" to "no",
    "load-select" to "no",
    "load-positioning" to "no",
    "load-commands" to "no",
    "load-context-menu" to "no",
    // Nor scripts from a config directory (the Apple engine has one, for its subtitle font).
    "load-scripts" to "no",
    // An HTTPS stream checks the server's certificate and name, which mpv has FFmpeg skip unless this is set; the
    // stream's redirects and HLS segments carry the load's headers and the stream's tokens. FFmpeg's TLS (OpenSSL;
    // GnuTLS on Linux) doesn't read the trust the app's HTTP client has, so each engine also sets `tls-ca-file` to the
    // roots the app passes it.
    "tls-verify" to "yes",
)
