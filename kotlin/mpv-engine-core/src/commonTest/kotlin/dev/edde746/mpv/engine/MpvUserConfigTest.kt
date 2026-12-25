package dev.edde746.mpv.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The user's mpv.conf for an engine: mpv reads the text itself, and the engine learns which names its default section
 * sets, so a line there wins over every kind of engine write.
 */
class MpvUserConfigTest {
    private val warnings = mutableListOf<String>()
    private val log = EngineLog({ level, _, message, _ -> if (level == EngineLogger.Level.WARN) warnings += message })

    private fun of(text: String, reserved: Map<String, String> = emptyMap()) = MpvUserConfig.of(text, reserved, log)

    /** The text mpv reads: the `include` an engine sets. */
    private fun MpvUserConfig.mpvText(): String? = options.toMap()["include"]?.removePrefix("memory://")

    private val hdrConfig = "hdr-enabled=no\ntarget-trc=pq\ntarget-prim=bt.2020\ntarget-peak=4000\ntone-mapping=bt.2390\nsub-scale=1.5\n"

    @Test
    fun aReservedNameIsLeftOutAsABlankLineAndLoggedWithItsReason() {
        val reserved = mapOf("hdr-enabled" to "the app's HDR setting", "vo" to "the host's", "target-trc" to "the host's")
        val config = of(hdrConfig + "vo=gpu-next\n[HDR]\nvo=gpu\n", reserved)
        assertEquals("\n\ntarget-prim=bt.2020\ntarget-peak=4000\ntone-mapping=bt.2390\nsub-scale=1.5\n\n[HDR]\n\n", config.mpvText(), "line numbers kept")
        assertEquals(setOf("target-prim", "target-peak", "tone-mapping", "sub-scale"), config.keys)
        assertEquals(4, warnings.size, "$warnings")
        assertTrue(warnings.first().endsWith("the app's HDR setting"), "$warnings")
    }

    @Test
    fun anEngineReservesItsOwnNamesInAConfigTheAppBuilt() {
        val app = of(hdrConfig + "vo=gpu-next\n[HDR]\nprofile-cond=p.hdr\nvo=gpu\n", mapOf("hdr-enabled" to "the app's HDR setting"))
        assertEquals(1, warnings.size, "$warnings")
        val engine = app.reserving(mapOf("vo" to "the host's", "target-trc" to "the host's"), log)
        assertEquals(
            listOf(
                "load-auto-profiles" to "yes",
                "include" to "memory://\n\ntarget-prim=bt.2020\ntarget-peak=4000\ntone-mapping=bt.2390\nsub-scale=1.5\n\n[HDR]\nprofile-cond=p.hdr\n\n",
            ),
            engine.options,
            "both sets of lines blank, line numbers kept",
        )
        assertEquals(setOf("target-prim", "target-peak", "tone-mapping", "sub-scale"), engine.keys)
        assertEquals(4, warnings.size, "the app's line warned once: $warnings")
        assertTrue(warnings.drop(1).all { it.endsWith("the host's") }, "$warnings")
        assertEquals("gpu-next", app["vo"], "the app's config unchanged")
    }

    @Test
    fun aLineUnderAnOlderSubtitleNameKeepsItsValue() {
        val config = of("sub-border-size=0.2\nsub-shadow-color='#20000000'\nsub-border-color=#FF0000\n")
        assertFalse(config.appWrites("sub-outline-size"))
        assertFalse(config.appWrites("sub-back-color"))
        assertFalse(config.appWrites("sub-outline-color"))
        assertEquals("0.2", config["sub-outline-size"])
        assertEquals("#20000000", config["sub-back-color"])
        assertEquals(emptyMap(), config.yielding(mapOf("sub-outline-size" to "3", "sub-back-color" to "#000000")))
    }

    /** A line that edits an audio list keeps the list, but not a profile's line. */
    @Test
    fun anAudioListTheConfigEditsIsItsOwn() {
        for (action in listOf("add", "append", "pre")) assertFalse(of("af-$action=format=s16\n").appWrites("af"), action)
        assertFalse(of("af-clr\n").appWrites("af"))
        assertFalse(of("audio-swresample-o-append=matrix_encoding=dplii\n").appWrites("audio-swresample-o"))
        val profile = of("[night]\naf-add=format=s16\n")
        assertTrue(profile.appWrites("af"), "a profile's line")
        assertTrue(of("audio-channels=mono\n").appWrites("audio-swresample-o"))
    }

    /**
     * A profile's options apply only while mpv applies the profile, and a `profile-cond` needs mpv's conditional
     * profiles script, which the engines otherwise leave off: it comes on ahead of the config, and the whole text,
     * sections and all, reaches mpv.
     */
    @Test
    fun aProfileStaysAProfileAndItsConditionTurnsOnConditionalProfiles() {
        val text = "deband=no\ndeband-iterations=4\n\n[Deband]\nprofile-cond=p[\"video-params/pixelformat\"] == \"yuv420p\"\n" +
            "profile-restore=copy\ndeband=yes\n"
        val config = of(text)
        assertEquals(listOf("load-auto-profiles" to "yes", "include" to "memory://$text"), config.options)
        assertEquals("no", config["deband"])
        assertEquals(setOf("deband", "deband-iterations"), config.keys)
        assertTrue(config.appWrites("profile-restore"))
    }

    @Test
    fun aProfileWithoutAConditionLeavesConditionalProfilesOff() {
        val text = "[anime]\nsub-scale=1.2\n[default]\nsub-pos=90\n"
        val config = of(text)
        assertEquals(listOf("include" to "memory://$text"), config.options)
        assertEquals(setOf("sub-pos"), config.keys, "the default section again after [default]")
    }

    /** Flags, `--` names, inline comments and mpv's quoting, read as mpv's config parser reads them. */
    @Test
    fun flagsCommentsAndQuotesReadAsMpvReadsThem() {
        val config = of(
            "interpolation\nno-sub-visibility\n--hwdec=auto\ndeband-iterations=4 # strong\nsub-font='A # B'  # quoted\n" +
                "sub-color=\"#FFFF00\"\nscript-opts=%5%a=b#c\n  # indented comment\r\nvolume-max = 150\r\n",
        )
        assertEquals("yes", config["interpolation"])
        assertEquals("no", config["sub-visibility"])
        assertEquals("auto", config["hwdec"])
        assertEquals("4", config["deband-iterations"])
        assertEquals("A # B", config["sub-font"])
        assertEquals("#FFFF00", config["sub-color"])
        assertEquals("a=b#c", config["script-opts"])
        assertEquals("150", config["volume-max"])
    }

    /** A fixed length counts the value's UTF-8 bytes, as mpv's parser does: `é` is two, an emoji four. */
    @Test
    fun aFixedLengthCountsUtf8Bytes() {
        val exact = of("audio-device=%7%alsa/é\nosd-msg1=%6%a😀b  # a comment\n")
        assertEquals("alsa/é", exact["audio-device"])
        assertEquals("a😀b", exact["osd-msg1"])
        for (refused in listOf("audio-device=%6%alsa/é", "audio-device=%8%alsa/é", "osd-msg1=%5%a😀b")) {
            val config = of(refused)
            assertEquals(emptySet(), config.keys, refused)
            assertEquals(listOf("include" to "memory://$refused"), config.options, "mpv still reads the line, and reports it: $refused")
        }
    }

    /** mpv's quotes end at the next same quote, with no escapes; a line mpv refuses sets nothing but still reaches it. */
    @Test
    fun quotesEndAtTheNextSameQuoteWithoutEscapes() {
        val text = "sub-font=\"Noto Sans CJK 日本\"\nosd-font='say \"hi\"' # quoted\ntitle=\"a\\\"b\"\nsub-color=\"#FF0000\nvo gpu\n[broken\n"
        val config = of(text)
        assertEquals("Noto Sans CJK 日本", config["sub-font"])
        assertEquals("say \"hi\"", config["osd-font"])
        assertEquals(setOf("sub-font", "osd-font"), config.keys, "an escaped quote, an unterminated one and extra characters: mpv refuses each")
        assertEquals(text, config.mpvText())
    }

    /**
     * Reservation goes by the option's name whatever its value: a fixed-length Unicode value, and a length mpv's
     * `strtoll` reads but this reading leaves to mpv (leading blanks), whose line, unreserved, still reaches mpv.
     */
    @Test
    fun aReservedNameIsSkippedWhateverItsValue() {
        val unread = "audio-device=% 7%alsa/é"
        assertEquals(listOf("include" to "memory://$unread"), of(unread).options)
        val reserved = mapOf("audio-device" to "the app's output", "vo" to "the host's")
        val config = of("audio-device=%7%alsa/é\n$unread\nno-vo\nvolume=50", reserved)
        assertEquals("\n\n\nvolume=50", config.mpvText())
        assertEquals(setOf("volume"), config.keys)
        assertEquals(3, warnings.size, "$warnings")
    }

    /**
     * A reserved name goes in every form mpv takes it: its `no-` flag and each list action, in a profile's section as
     * in the default one. An option of its own whose name starts with it (`vo-mmcss-profile`) isn't it.
     */
    @Test
    fun aReservedNameGoesInEveryFormMpvTakesIt() {
        val forms = listOf(
            "vo=gpu", "no-vo", "--vo-add=gpu", "vo-append=gpu", "vo-pre=gpu", "vo-set=gpu", "vo-clr", "vo-del=0",
            "vo-remove=gpu", "vo-toggle=gpu", "vo-help",
        )
        val text = (forms + listOf("vo-mmcss-profile=Playback", "[big-screen]", "vo=gpu-next")).joinToString("\n")
        val config = of(text, mapOf("vo" to "the host's"))
        assertEquals(List(forms.size) { "" }.joinToString("\n") + "\nvo-mmcss-profile=Playback\n[big-screen]\n", config.mpvText())
        assertEquals(forms.size + 1, warnings.size, "$warnings")
        assertEquals(setOf("vo-mmcss-profile"), config.keys)
    }

    /**
     * While a name is reserved, nothing sets it past its lines: an `include` of another file is left out, and so is a
     * `profile` line (any of its list forms) naming one of mpv's built-in profiles that sets it, in any section. A
     * profile that doesn't set it, or the config's own, still applies.
     */
    @Test
    fun anIncludeOrABuiltInProfileThatSetsAReservedNameIsLeftOut() {
        val text = "include=~~/extra.conf\nprofile=encoding\nprofile-add=fast\nprofile=high-quality\n[mine]\nprofile-append=box,encoding\n" +
            "[default]\nprofile=mine"
        val config = of(text, mapOf("vo" to "the host's"))
        assertEquals("\n\nprofile-add=fast\nprofile=high-quality\n[mine]\n\n[default]\nprofile=mine", config.mpvText())
        assertEquals(3, warnings.size, "$warnings")
        assertTrue(warnings[1].endsWith("mpv's built-in profile encoding sets vo: the host's"), "$warnings")
        assertEquals(text, of(text).mpvText(), "with nothing reserved, every line reaches mpv")
    }

    /** Every repeated list line reaches mpv, which appends each: `glsl-shader`, mpv's command-line form, among them. */
    @Test
    fun repeatedShaderLinesAllReachMpv() {
        val text = "glsl-shader=\"C:\\mpv\\shaders\\nnedi3-nns32-win8x4.hook\"\nglsl-shader=~~/shaders/FSRCNNX.glsl\n"
        assertEquals(text, of(text).mpvText())
    }

    @Test
    fun aConfigOfCommentsAloneSetsNothing() {
        val config = of("# deband=yes\n\n   \n")
        assertEquals(emptyList(), config.options)
        assertNull(config["deband"])
        assertEquals(emptyList(), of("").options)
    }

    /**
     * An engine's writes in their order: its startup options, then the config's default section as mpv applies it,
     * then each later write through its helper ([MpvUserConfig.appWrites]): a file's values, its decoding, the HDR
     * surface, `volume-max`. Each name the config sets ends with its value; the file's own title and start still change.
     */
    @Test
    fun theUsersLineWinsOverEveryKindOfAppWrite() {
        val config = of("msg-level=all=v\ncache-pause-wait=5\nnetwork-timeout=7\ntarget-trc=hlg\nvolume-max=150\nstart=10\n")
        val mpv = linkedMapOf<String, String>()
        fun appSet(name: String, value: String) {
            if (config.appWrites(name)) mpv[name] = value
        }
        for ((name, value) in COMMON_MPV_OPTIONS + ("msg-level" to "all=warn")) mpv[name] = value
        for (name in config.keys) mpv[name] = config[name]!!
        val request = LoadRequest(url = "http://srv/video.mkv", options = PlaybackOptions.of(true, null, HardwareDecoder.LINUX), title = "Film", startSeconds = 30.0)
        for ((name, value) in MpvLoad.fileProperties(request)) appSet(name, value)
        for ((name, value) in MpvLoad.hdrSurfaceOptions("smpte2084", displayTakesHdr = true, hdrOutput = true)) appSet(name, value)
        appSet("volume-max", "130")

        assertEquals("all=v", mpv["msg-level"], "startup")
        assertEquals("5", mpv["cache-pause-wait"], "per file")
        assertEquals("7", mpv["network-timeout"], "per file, network")
        assertEquals("hlg", mpv["target-trc"], "HDR surface")
        assertEquals("bt2020-pq", mpv["android-surface-colorspace"], "the HDR surface's other values still go")
        assertEquals("150", mpv["volume-max"], "volume-max")
        assertEquals("30.000", mpv["start"], "the file's start is its own")
        assertEquals("Film", mpv["force-media-title"])
        assertEquals(mapOf("demuxer-lavf-format" to ""), config.yielding(mapOf("cache-pause-wait" to "1", "demuxer-lavf-format" to "")))
    }

    /** The per-file decoder operating rate and frame-drop policy are app writes: a mpv.conf line pins each. */
    @Test
    fun aUserLinePinsTheDecoderOperatingRateAndFramedrop() {
        val pinned = of("hwdec-mediacodec-operating-rate=120\nframedrop=no\n")
        assertFalse(pinned.appWrites("hwdec-mediacodec-operating-rate"))
        assertFalse(pinned.appWrites("framedrop"))
        assertEquals("120", pinned["hwdec-mediacodec-operating-rate"])

        val unset = of("")
        assertTrue(unset.appWrites("hwdec-mediacodec-operating-rate"))
        assertTrue(unset.appWrites("framedrop"))
    }

    @Test
    fun aDecoderOptionsLineWinsPerKeyAndTheAppKeysItDoesNotNameStay() {
        fun effective(options: String) = options.split(',').associate { it.substringBefore('=') to it.substringAfter('=') }
        val config = of("vd-lavc-o=threads=2,async=0\n")
        assertEquals(
            mapOf("ndk_codec" to "0", "async" to "0", "priority" to "0", "dolby_vision" to "0", "threads" to "2"),
            effective(config.decoderOptions("ndk_codec=0,async=1,priority=0,dolby_vision=0")),
        )
        assertEquals("ndk_codec=0", of("vd-lavc-o=  \n").decoderOptions("ndk_codec=0"))
        assertEquals("threads=2", of("vd-lavc-o=threads=2").decoderOptions(""))
    }
}
