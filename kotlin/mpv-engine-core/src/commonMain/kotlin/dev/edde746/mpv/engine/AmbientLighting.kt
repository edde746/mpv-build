package dev.edde746.mpv.engine

/**
 * Ambient lighting's mpv user shader: the bars beside a picture that doesn't fill the output show a blurred, dimmed
 * glow of the picture instead of black. Its passes all run on MAIN: keep the picture (ORIGINAL); shrink its centre 60%
 * to an eighth; blur it three times (Kawase, offsets 2, 6 and 12 texels); shrink that to an eighth again; blur twice
 * more (3 and 6); then draw the picture at its own aspect inside the output (mpv's `input_size` and `target_size`, so
 * a resize or another file needs no new shader) and the glow at half brightness around it. That last pass is at least
 * as large as the output: at the picture's own size the picture would get only a part of its own pixels, an upright one
 * on a TV a third of them across. An engine runs it through [PlayerEngine.setAmbientLighting] with the file
 * [ShaderFiles.ambientLighting] writes.
 */
public object AmbientLightingShader {
    /** How bright the glow is against the picture. */
    private const val BRIGHTNESS = "0.50"

    public val source: String = buildString {
        pass("ORIGINAL", "Save", bind = "HOOKED", body = "    return HOOKED_tex(HOOKED_pos);")
        pass(
            "SMALL", "Downscale", bind = "ORIGINAL", size = "ORIGINAL" to "8 /",
            body = "    vec2 uv = ORIGINAL_pos * 0.6 + 0.2;\n    return ORIGINAL_tex(uv);",
        )
        kawase("SMALL", "BLUR8A", "2.0", "Blur1")
        kawase("BLUR8A", "BLUR8B", "6.0", "Blur2")
        kawase("BLUR8B", "BLUR8C", "12.0", "Blur3")
        pass("TINY", "Downscale2", bind = "BLUR8C", size = "BLUR8C" to "8 /", body = "    return BLUR8C_tex(BLUR8C_pos);")
        kawase("TINY", "GLOW1", "3.0", "Blur4")
        kawase("GLOW1", "GLOW", "6.0", "Blur5")
        append(
            """
            //!HOOK MAIN
            //!BIND ORIGINAL
            //!BIND GLOW
            //!WIDTH OUTPUT.w ORIGINAL.w > OUTPUT.w * OUTPUT.w ORIGINAL.w > ! ORIGINAL.w * +
            //!HEIGHT OUTPUT.h ORIGINAL.h > OUTPUT.h * OUTPUT.h ORIGINAL.h > ! ORIGINAL.h * +
            //!DESC Ambient Lighting Composite
            vec4 hook() {
                float vid_aspect = input_size.x / input_size.y;
                // libplacebo gives a turned film's target one negative side.
                float out_aspect = abs(target_size.x / target_size.y);

                vec2 scale, off;
                if (vid_aspect > out_aspect) {
                    float s = out_aspect / vid_aspect;
                    scale = vec2(1.0, s);
                    off = vec2(0.0, (1.0 - s) * 0.5);
                } else {
                    float s = vid_aspect / out_aspect;
                    scale = vec2(s, 1.0);
                    off = vec2((1.0 - s) * 0.5, 0.0);
                }

                vec2 vid_pos = (ORIGINAL_pos - off) / scale;

                if (all(greaterThanEqual(vid_pos, vec2(0.0))) &&
                    all(lessThanEqual(vid_pos, vec2(1.0)))) {
                    return ORIGINAL_tex(vid_pos);
                }

                return GLOW_tex(ORIGINAL_pos) * $BRIGHTNESS;
            }

            """.trimIndent(),
        )
    }

    /** One pass saving [save] from [bind], at [size]'s texture divided as given (its own size without). */
    private fun StringBuilder.pass(save: String, desc: String, bind: String, size: Pair<String, String>? = null, body: String) {
        appendLine("//!HOOK MAIN")
        appendLine("//!BIND $bind")
        appendLine("//!SAVE $save")
        size?.let { (texture, divide) ->
            appendLine("//!WIDTH $texture.w $divide")
            appendLine("//!HEIGHT $texture.h $divide")
        }
        appendLine("//!DESC Ambient Lighting $desc")
        appendLine("vec4 hook() {")
        appendLine(body)
        appendLine("}")
        appendLine()
    }

    /** A Kawase blur pass: four samples [offset] texels away on the diagonals, averaged. */
    private fun StringBuilder.kawase(input: String, output: String, offset: String, desc: String) {
        appendLine("//!HOOK MAIN")
        appendLine("//!BIND $input")
        appendLine("//!SAVE $output")
        appendLine("//!WIDTH $input.w")
        appendLine("//!HEIGHT $input.h")
        appendLine("//!DESC Ambient Lighting $desc")
        appendLine("vec4 hook() {")
        appendLine("    vec2 ps = ${input}_pt;")
        appendLine("    vec4 s = ${input}_tex(${input}_pos + vec2( $offset,  $offset) * ps)")
        appendLine("           + ${input}_tex(${input}_pos + vec2( $offset, -$offset) * ps)")
        appendLine("           + ${input}_tex(${input}_pos + vec2(-$offset,  $offset) * ps)")
        appendLine("           + ${input}_tex(${input}_pos + vec2(-$offset, -$offset) * ps);")
        appendLine("    return s * 0.25;")
        appendLine("}")
        appendLine()
    }
}
