package dev.edde746.mpv.engine

/**
 * The user's mpv.conf for one video engine. mpv reads it itself, as it reads a config file: the engine sets [options]
 * after its own startup options and before `mpv_initialize`, so profiles, `profile-cond`, flags, inline comments,
 * quoting and repeated list options all work as in mpv. Every write the engine makes after that (a file's values,
 * decoding, subtitle styling, `volume-max`, the HDR output) asks [appWrites] first, so an option the config sets keeps
 * its value over the app's.
 *
 * Some names stay with the engine or the app ([of]'s `reserved`, [reserving]): their lines are left out of what mpv
 * reads, each with a warning naming why (a video host that renders through `vo=libmpv` keeps `vo`, `gpu-context` and
 * `gpu-api`: a windowed vo would open a window of its own).
 */
public class MpvUserConfig private constructor(
    /**
     * The options an engine sets after its own, before `mpv_initialize`: the config as an `include` mpv reads from
     * memory, and ahead of it the conditional profiles' script (`load-auto-profiles`) when a profile has a
     * `profile-cond`. None for an empty config.
     */
    public val options: List<Pair<String, String>>,
    /** The values the config's default section gives, as mpv reads them, a later line's over an earlier one's. */
    private val values: Map<String, String>,
    /** The config's text as mpv reads it: the reserved names' lines blank. */
    private val text: String,
) {
    /** The names the config's default section sets; a profile's own options apply only while mpv applies it. */
    public val keys: Set<String> get() = values.keys

    /** The value the config's default section gives [name]; null when it sets none. */
    public operator fun get(name: String): String? = values[name]

    /** Whether the engine's own write of [name] goes: the config doesn't set it, or it is the file's own ([FILE_OWNED]). */
    public fun appWrites(name: String): Boolean = name !in values || name in FILE_OWNED

    /** [writes] without the names the config keeps ([appWrites]). */
    public fun yielding(writes: Map<String, String>): Map<String, String> = if (values.isEmpty()) writes else writes.filterKeys(::appWrites)

    /**
     * mpv's `vd-lavc-o` ([DECODER_OPTIONS]) from the engine's own decoder options [app] and the config's: the config's
     * text after the app's, so FFmpeg, which keeps a key's last value, takes the config's for a key it names and keeps
     * every app key it doesn't. An engine that writes its own decoder options writes this instead, after [options].
     */
    public fun decoderOptions(app: String): String =
        listOf(app, this[DECODER_OPTIONS].orEmpty().trim()).filter { it.isNotEmpty() }.joinToString(",")

    /**
     * This config with [reserved]'s names left out too, each line skipped logged to [log] with why, as [of] skips
     * them: an engine adds the names it keeps for itself (the desktop's video host's `vo`, `wid`, …) to a config an
     * app built with the names it keeps.
     */
    public fun reserving(reserved: Map<String, String>, log: EngineLog = EngineLog()): MpvUserConfig = of(text, reserved, log)

    public companion object {
        /** No config. */
        public val EMPTY: MpvUserConfig = MpvUserConfig(emptyList(), emptyMap(), "")

        /** The decoder's AVOptions, one list an engine's own keys and the config's share ([decoderOptions]). */
        public const val DECODER_OPTIONS: String = "vd-lavc-o"

        /** Each file's own values: where it starts, its title, its headers; the config doesn't hold them. */
        public val FILE_OWNED: Set<String> = setOf("start", "force-media-title", "http-header-fields")

        /**
         * The config [text] for an engine. [reserved] names the options whose lines are skipped, each with why (logged
         * to [log] with the line): the names the app keeps for itself. An engine adds its own ([reserving]).
         */
        public fun of(text: String, reserved: Map<String, String> = emptyMap(), log: EngineLog = EngineLog()): MpvUserConfig {
            val values = linkedMapOf<String, String>()
            var conditional = false
            var defaultSection = true
            var anyLine = false
            val read = text.removePrefix(BOM).split('\n').map { raw ->
                when (val line = readLine(raw)) {
                    null -> raw
                    is ConfigLine.Section -> {
                        defaultSection = line.name == DEFAULT_PROFILE
                        anyLine = true
                        raw
                    }
                    is ConfigLine.Option -> {
                        val reason = reserved[line.name]
                        if (reason != null) {
                            log.w(TAG) { "mpv.conf line ${raw.trim()} skipped: $reason" }
                            // Blank, so mpv's messages keep naming the config's own line numbers.
                            return@map ""
                        }
                        anyLine = true
                        if (!defaultSection && line.name == "profile-cond") conditional = true
                        if (defaultSection) values[ALIASES[line.name] ?: line.name] = line.value
                        raw
                    }
                }
            }
            val mpvText = read.joinToString("\n")
            val options = if (!anyLine) {
                emptyList()
            } else {
                listOfNotNull(
                    if (conditional) "load-auto-profiles" to "yes" else null,
                    "include" to "memory://$mpvText",
                )
            }
            return MpvUserConfig(options, values, mpvText)
        }

        /** One line of the config as mpv's parser reads it (its `m_config_parse`). */
        private sealed interface ConfigLine {
            /** `[name]`: the lines after it are the profile [name]'s, or the default section's again for `default`. */
            data class Section(val name: String) : ConfigLine

            /** An option and its value; a flag without `=` is `yes`, its `no-` form `no`. */
            data class Option(val name: String, val value: String) : ConfigLine
        }

        /** [raw] as mpv reads it; null for a blank or comment line, and for one mpv refuses. */
        private fun readLine(raw: String): ConfigLine? {
            val line = raw.trimEnd('\r').trimStart()
            if (line.isEmpty() || line.startsWith('#')) return null
            if (line.startsWith('[')) {
                val end = line.indexOf(']')
                if (end < 0 || !isBlankOrComment(line.substring(end + 1))) return null
                return ConfigLine.Section(line.substring(1, end))
            }
            val option = line.removePrefix("--")
            val nameEnd = option.indexOfFirst { !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-') }
                .let { if (it < 0) option.length else it }
            val name = option.substring(0, nameEnd)
            if (name.isEmpty()) return null
            val rest = option.substring(nameEnd).trimStart()
            if (isBlankOrComment(rest)) {
                return if (name.startsWith("no-")) ConfigLine.Option(name.removePrefix("no-"), "no") else ConfigLine.Option(name, "yes")
            }
            if (!rest.startsWith('=')) return null
            val value = rest.substring(1).trimStart()
            return when {
                value.startsWith('"') || value.startsWith('\'') -> {
                    val end = value.indexOf(value[0], startIndex = 1)
                    if (end < 0 || !isBlankOrComment(value.substring(end + 1))) return null
                    ConfigLine.Option(name, value.substring(1, end))
                }
                // Fixed-length quoting: `%5%value`.
                value.startsWith('%') -> {
                    val lengthEnd = value.indexOf('%', startIndex = 1)
                    val length = if (lengthEnd < 0) null else value.substring(1, lengthEnd).toIntOrNull()
                    if (length == null || length > value.length - lengthEnd - 1) return null
                    val end = lengthEnd + 1 + length
                    if (!isBlankOrComment(value.substring(end))) return null
                    ConfigLine.Option(name, value.substring(lengthEnd + 1, end))
                }
                // Unquoted: up to an inline comment.
                else -> ConfigLine.Option(name, value.substringBefore('#').trim())
            }
        }

        private fun isBlankOrComment(text: String): Boolean = text.trimStart().let { it.isEmpty() || it.startsWith('#') }

        /** mpv's older names for subtitle options the engines write, each kept under the name they write. */
        private val ALIASES: Map<String, String> = mapOf(
            "sub-border-size" to "sub-outline-size",
            "sub-border-color" to "sub-outline-color",
            "sub-shadow-color" to "sub-back-color",
        )

        private const val DEFAULT_PROFILE = "default"
        private const val BOM = "\uFEFF"
        private const val TAG = "mpv"
    }
}
