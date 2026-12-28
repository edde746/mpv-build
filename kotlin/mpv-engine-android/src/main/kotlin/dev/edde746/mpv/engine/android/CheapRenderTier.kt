package dev.edde746.mpv.engine.android

/**
 * The cheap render tier's options a GL vo session replaces as it starts, each with the value it had, which the session
 * puts back when it ends. [cheap] is the tier (`GpuVoPolicy.CHEAP_RENDER_OPTIONS`: an option to its value in the tier).
 *
 * An option a line of the user's mpv.conf sets ([appWrites] false) stays as the line has it, also where the line names
 * mpv's own default (`scale=lanczos`, `dither=fruit`, `linear-downscaling=yes`), and its value isn't read. Of the others,
 * only one still at mpv's default ([isDefault] of its value, [read] from mpv) is replaced, so a value set some other way
 * stays too. Options a profile sets aren't covered: the config names the profile, not them, so the tier replaces them
 * where they hold mpv's default. With one of `linear-downscaling`, `correct-downscaling` or `sigmoid-upscaling` kept at
 * `yes`, or a scaler (`scale`, `dscale`, a `cscale` that doesn't inherit) other than `bilinear`, the renderer no
 * longer draws each frame in one pass; a kept `dither` or `tone-mapping` doesn't change that.
 */
internal fun cheapRenderReplacements(
    cheap: Map<String, String>,
    appWrites: (String) -> Boolean,
    read: (String) -> String?,
    isDefault: (option: String, value: String?) -> Boolean,
): Map<String, String> = buildMap {
    for (option in cheap.keys) {
        if (!appWrites(option)) continue
        val current = read(option)
        if (current != null && isDefault(option, current)) put(option, current)
    }
}
