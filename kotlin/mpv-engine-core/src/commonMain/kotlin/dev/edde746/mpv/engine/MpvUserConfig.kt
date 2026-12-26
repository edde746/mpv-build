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
 * `gpu-api`: a windowed vo would open a window of its own). A reserved name goes in every form mpv takes it: its `no-`
 * flag, its list actions (`vo-add`, `vo-pre`, `vo-clr`, …), and in a profile's section as in the default one. While a
 * name is reserved, so is what would set it past these lines, unseen: an `include` of another file (whose lines the
 * user puts in the config itself instead), and a `profile` line naming one of mpv's built-in profiles that sets it
 * (`profile=encoding` sets `vo`).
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

    /**
     * Whether the engine's own write of [name] goes: the config doesn't set it, nor edits it where it is a list of the
     * audio's (`af-add`, [AUDIO_LISTS]), or it is the file's own ([FILE_OWNED]).
     */
    public fun appWrites(name: String): Boolean =
        name in FILE_OWNED || name !in values && (name !in AUDIO_LISTS || ACTIONS.none { "$name-$it" in values })

    /** [writes] without the names the config keeps ([appWrites]). */
    public fun yielding(writes: Map<String, String>): Map<String, String> = if (values.isEmpty()) writes else writes.filterKeys(::appWrites)

    /**
     * mpv's `vd-lavc-o` ([DECODER_OPTIONS]) from the engine's own decoder options [app] and the config's: the config's
     * text after the app's, so FFmpeg, which keeps a key's last value, takes the config's for a key it names and keeps
     * every app key it doesn't. An engine that writes its own decoder options writes this instead, after [options], and
     * its own alone where mpv refuses this: a malformed line of the config, which mpv refused and logged as it read it.
     */
    public fun decoderOptions(app: String): String =
        listOf(app, this[DECODER_OPTIONS].orEmpty().trim()).filter { it.isNotEmpty() }.joinToString(",")

    /**
     * This config with [reserved]'s names left out too, each line skipped logged to [log] with why, as [of] skips
     * them: an engine adds the names it keeps for itself (the desktop's video host's `vo`, `wid`, …) to a config an
     * app built with the names it keeps. With any name reserved, the config's `include` lines are left out as well
     * (an included file could set a reserved name unseen; its lines belong in the config itself).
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
                    ConfigLine.Refused -> {
                        // mpv reports it with its line number.
                        anyLine = true
                        raw
                    }
                    is ConfigLine.Section -> {
                        defaultSection = line.name == DEFAULT_PROFILE
                        anyLine = true
                        raw
                    }
                    is ConfigLine.Option -> {
                        val reason = if (reserved.isEmpty()) null else reservation(line, reserved)
                        if (reason != null) {
                            log.w(TAG) { "mpv.conf line ${raw.trim()} skipped: $reason" }
                            // Blank, so mpv's messages keep naming the config's own line numbers.
                            return@map ""
                        }
                        anyLine = true
                        if (!defaultSection && line.name == "profile-cond") conditional = true
                        if (defaultSection && line.value != null) values[ALIASES[line.name] ?: line.name] = line.value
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

        /** Why [line] is left out of what mpv reads under [reserved]; null when it isn't. */
        private fun reservation(line: ConfigLine.Option, reserved: Map<String, String>): String? {
            reservedForm(line.name, reserved)?.let { return it }
            return when (actionBase(line.name)) {
                "include" -> "an included file could set the reserved options ${reserved.keys}"
                "profile" -> {
                    val profiles = line.value?.split(',')?.map { it.trim() }
                        ?: return "mpv applies profiles this reading can't tell, which could set the reserved options ${reserved.keys}"
                    profiles.firstNotNullOfOrNull { profile ->
                        BUILTIN_PROFILES[profile]?.firstNotNullOfOrNull { option ->
                            reservedForm(option, reserved)?.let { "mpv's built-in profile $profile sets $option: $it" }
                        }
                    }
                }
                else -> null
            }
        }

        /** The reason [reserved] gives for [name], its `no-` flag form or one of its list actions (`vo-add`). */
        private fun reservedForm(name: String, reserved: Map<String, String>): String? =
            reserved[name] ?: reserved[name.removePrefix(NO)] ?: reserved[actionBase(name)]

        /**
         * The option [name] acts on: without its list action (`vo-add` acts on `vo`), as mpv's
         * `m_config_mogrify_cli_opt` reads a name no option has. A name that is an option of its own and ends like an
         * action (none of the names engines reserve) would be taken for the action too, which only reserves more.
         */
        private fun actionBase(name: String): String =
            ACTIONS.firstOrNull { name.endsWith("-$it") && name.length > it.length + 1 }?.let { name.dropLast(it.length + 1) } ?: name

        /** The audio options an engine writes that take mpv's list actions ([ACTIONS]). */
        private val AUDIO_LISTS = setOf("af", "audio-swresample-o")

        /** The list actions mpv takes as an option name's suffix (`m_option.c`'s option types' `actions`). */
        private val ACTIONS = listOf("add", "append", "clr", "del", "pre", "set", "toggle", "remove", "help")

        /**
         * The options mpv's built-in profiles set, a profile they apply followed: what `profile=<name>` sets. It is
         * `etc/builtin.conf` of the mpv versions.json pins (`37d7b139af0a00027b46b2435fa7d108014c820f`), with each
         * platform's patch series applied. A profile's options are the union over the platforms.
         * `scripts/builtin_profiles.py` checks this table against them (the Libraries workflow runs it): keep each entry
         * a plain list of names, which the script reads.
         */
        private val BUILTIN_PROFILES: Map<String, List<String>> = mapOf(
            "pseudo-gui" to listOf("player-operation-mode"),
            "builtin-pseudo-gui" to listOf("terminal", "force-window", "idle", "screenshot-dir"),
            "libmpv" to listOf(
                "config", "idle", "terminal", "input-terminal", "osc", "input-default-bindings", "input-vo-keyboard",
                "input-media-keys", "media-controls", "script-opt",
            ),
            "encoding" to listOf(
                "vo", "ao", "keep-open", "force-window", "gapless-audio", "resume-playback", "load-scripts", "osc", "framedrop",
            ),
            "fast" to listOf(
                "scale", "dscale", "dither", "correct-downscaling", "linear-downscaling", "sigmoid-upscaling",
                "hdr-compute-peak", "allow-delayed-peak-detect",
            ),
            "high-quality" to listOf("scale", "scale-antiring", "hdr-peak-percentile", "hdr-contrast-recovery"),
            "gpu-hq" to listOf("scale", "scale-antiring", "hdr-peak-percentile", "hdr-contrast-recovery"),
            "low-latency" to listOf(
                "audio-buffer", "vd-lavc-threads", "cache-pause", "demuxer-lavf-o-add", "demuxer-lavf-probe-info",
                "demuxer-lavf-analyzeduration", "video-sync", "interpolation", "video-latency-hacks", "stream-buffer-size",
            ),
            "sw-fast" to listOf("sws-scaler", "sws-fast", "zimg-scaler", "zimg-dither"),
            "osd-box" to listOf("osd-border-style", "osd-outline-size", "osd-shadow-offset", "script-opt"),
            "sub-box" to listOf("sub-border-style", "sub-outline-size", "sub-shadow-offset"),
            "box" to listOf(
                "osd-border-style", "osd-outline-size", "osd-shadow-offset", "script-opt", "sub-border-style",
                "sub-outline-size", "sub-shadow-offset",
            ),
        )

        /** One line of the config as mpv's parser reads it (its `m_config_parse`). */
        private sealed interface ConfigLine {
            /** `[name]`: the lines after it are the profile [name]'s, or the default section's again for `default`. */
            data class Section(val name: String) : ConfigLine

            /**
             * An option line; a flag without `=` is `yes`, its `no-` form `no`. [value] is null where mpv refuses the
             * line (an unterminated quote, characters after the value, a fixed length longer than the line) or where
             * this reading can't tell what mpv reads (a fixed length written with a sign or blanks, which mpv's
             * `strtoll` takes). Either way the line reaches mpv as written and is reserved by its name.
             */
            data class Option(val name: String, val value: String?) : ConfigLine

            /** A line mpv refuses before it names an option: a section without its `]`, a line without a name. */
            data object Refused : ConfigLine
        }

        /**
         * [raw] as the pinned mpv's `m_config_parse` (`options/parse_configfile.c`) reads it, over the line's UTF-8
         * bytes as mpv does: blanks are ASCII's, `"…"` and `'…'` end at the next same quote (no escapes), and a fixed
         * length (`%7%alsa/é`) counts bytes. Null for a blank or comment line.
         */
        private fun readLine(raw: String): ConfigLine? {
            // mpv's line ends at `\n`, and a `\r` before it goes with it.
            val b = raw.removeSuffix("\r").encodeToByteArray()
            var at = skipBlanks(b, 0) ?: return null
            if (b[at] == '['.code.toByte()) {
                val end = b.find(']', at + 1)
                if (end < 0 || skipBlanks(b, end + 1) != null) return ConfigLine.Refused
                return ConfigLine.Section(b.decodeToString(at + 1, end))
            }
            if (b.size >= at + 2 && b[at] == '-'.code.toByte() && b[at + 1] == '-'.code.toByte()) at += 2
            val nameStart = at
            while (at < b.size && isNameByte(b[at])) at++
            val name = b.decodeToString(nameStart, at)
            if (name.isEmpty()) return ConfigLine.Refused
            val afterName = skipBlanks(b, at)
                ?: return if (name.startsWith(NO)) ConfigLine.Option(name.removePrefix(NO), "no") else ConfigLine.Option(name, "yes")
            if (b[afterName] != '='.code.toByte()) return ConfigLine.Option(name, null)
            val start = skipBlanks(b, afterName + 1) ?: return ConfigLine.Option(name, "")
            val value = when (val first = (b[start].toInt() and 0xFF).toChar()) {
                '"', '\'' -> {
                    val end = b.find(first, start + 1)
                    if (end < 0 || skipBlanks(b, end + 1) != null) null else b.decodeToString(start + 1, end)
                }
                '%' -> fixedLength(b, start + 1)
                // Unquoted: up to an inline comment, without the blanks around it.
                else -> b.decodeToString(start, b.find('#', start).let { if (it < 0) b.size else it }).trimEnd { it in BLANKS }
            }
            return ConfigLine.Option(name, value)
        }

        /**
         * The value of `%<length>%value` whose length starts at [from]: <length> UTF-8 bytes, then only blanks or a
         * comment. Null where mpv refuses it, and for a length that isn't plain digits (mpv's `strtoll` also takes a
         * sign and leading blanks).
         */
        private fun fixedLength(b: ByteArray, from: Int): String? {
            var at = from
            while (at < b.size && b[at] in DIGITS) at++
            if (at == from || at - from > MAX_LENGTH_DIGITS || at == b.size || b[at] != '%'.code.toByte()) return null
            val start = at + 1
            val length = b.decodeToString(from, at).toLong()
            if (length > b.size - start) return null
            val end = start + length.toInt()
            if (skipBlanks(b, end) != null) return null
            return b.decodeToString(start, end)
        }

        /** The first byte at or after [from] that isn't an ASCII blank; null when only blanks or a comment follow. */
        private fun skipBlanks(b: ByteArray, from: Int): Int? {
            var at = from
            while (at < b.size && (b[at].toInt() and 0xFF).toChar() in BLANKS) at++
            return at.takeIf { it < b.size && b[it] != '#'.code.toByte() }
        }

        private fun ByteArray.find(char: Char, from: Int): Int {
            for (i in from until size) if (this[i] == char.code.toByte()) return i
            return -1
        }

        /** mpv's option name characters: ASCII letters and digits, `_` and `-`. */
        private fun isNameByte(byte: Byte): Boolean {
            val c = (byte.toInt() and 0xFF).toChar()
            return c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'
        }

        /** mpv's blanks (`mp_isspace`). */
        private const val BLANKS = " \t\n\r\u000B\u000C"
        private val DIGITS = '0'.code.toByte()..'9'.code.toByte()

        /** More digits than any line's length needs; a longer run is left to mpv. */
        private const val MAX_LENGTH_DIGITS = 18
        private const val NO = "no-"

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
