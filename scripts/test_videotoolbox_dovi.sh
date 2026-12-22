#!/usr/bin/env bash
# Compile the VideoToolbox hwaccel's HEVC access-unit assembly and its Dolby
# Vision session policy against a VideoToolbox stand-in: which NALs each
# access unit is given, what stands in for a missing RPU, the plain HEVC retry
# of a session that decodes nothing, and when the conversion mode is read.
# Accept an already patched FFmpeg tree for offline use, otherwise fetch the
# pinned Apple source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    # The pin contract lives in scripts/patches.py: it resolves the
    # override-aware pin, clones the ref, proves HEAD is the pinned commit
    # and applies the resolved ffmpeg/apple series.
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg apple "$source_dir")
fi

E="$root/scripts/extract.py"
vt="$source_dir/libavcodec/videotoolbox.c"
inc="$workdir/videotoolbox_dovi.inc"
python3 "$E" type "$source_dir/libavcodec/vt_internal.h" "$workdir/vt_context.inc" --name VTContext 2>/dev/null ||
    python3 "$E" range "$source_dir/libavcodec/vt_internal.h" "$workdir/vt_context.inc" \
        --first 'typedef struct VTContext {' --last '} VTContext;' --last-inclusive
python3 "$E" type "$vt" "$inc" --name PlezyDoviConversionMode
for fn in videotoolbox_common_decode_slice videotoolbox_session_is_dovi \
          videotoolbox_dovi_conversion_mode videotoolbox_dovi_latch_conf \
          videotoolbox_dovi_get_conf videotoolbox_dovi_needs_p81_conversion \
          videotoolbox_dovi_is_apple_hevc videotoolbox_dovi_has_hdr_compatible_base \
          videotoolbox_hevc_append_prefix_seis videotoolbox_hevc_start_frame \
          videotoolbox_hevc_decode_dovi_p81_rpu videotoolbox_hevc_decode_slice \
          videotoolbox_dovi_save_rpu videotoolbox_hevc_append_dovi_rpus \
          videotoolbox_hevc_decode_params videotoolbox_hevc_retry_without_dovi \
          videotoolbox_hevc_end_frame; do
    python3 "$E" symbol "$vt" "$inc" --append --fn "$fn"
done

cc -g -O1 -std=c11 -D_DEFAULT_SOURCE -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare \
    -fsanitize=address,undefined -fno-sanitize-recover=all \
    -I"$workdir" -o "$workdir/test" "$root/scripts/test_videotoolbox_dovi.c"
"$workdir/test"
