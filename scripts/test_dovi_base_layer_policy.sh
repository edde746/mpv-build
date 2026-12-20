#!/usr/bin/env bash
# Compile the shared Dolby Vision side-data lookup and base-layer fallback
# policy from libavcodec/dovi_convert.{h,c} and VideoToolbox's Dolby Vision
# routing, session-retry loop, slice filter, and RPU appender verbatim from
# the patched ffmpeg/apple tree. Drives both the shared policy/lookup and
# Apple VideoToolbox's fallback behavior without Apple frameworks. Pass an
# already-patched ffmpeg/apple tree for offline use; otherwise fetch and
# patch the pinned source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg apple "$source_dir")
fi

E="$root/scripts/extract.py"
policy_inc="$workdir/dovi_policy.inc"
vt_inc="$workdir/videotoolbox_dovi.inc"
vt_retry_inc="$workdir/videotoolbox_retry.inc"

python3 "$E" range "$source_dir/libavcodec/dovi_convert.h" "$policy_inc" \
    --first "typedef enum FFDoviBaseLayerFallback" \
    --last "} FFDoviBaseLayerFallback;" --last-inclusive
python3 "$E" symbol "$source_dir/libavcodec/dovi_convert.c" "$policy_inc" --append \
    --fn ff_dovi_get_conf
python3 "$E" region "$source_dir/libavcodec/dovi_convert.c" "$policy_inc" --append \
    --start "dovi base-layer policy" --require "ff_dovi_base_layer_fallback"
python3 "$E" symbol "$source_dir/libavcodec/dovi_convert.h" "$policy_inc" --append \
    --fn ff_dovi_has_compatible_base_layer --return "inline int"

vt="$source_dir/libavcodec/videotoolbox.c"
python3 "$E" type "$vt" "$vt_inc" --name PlezyDoviConversionMode
for fn in videotoolbox_dovi_get_conf \
          videotoolbox_dovi_conversion_mode \
          videotoolbox_dovi_needs_p81_conversion \
          videotoolbox_dovi_needs_hevc_strip \
          videotoolbox_dovi_is_apple_hevc \
          videotoolbox_session_is_dovi \
          videotoolbox_dovi_has_hdr_compatible_base \
          videotoolbox_hevc_decode_dovi_slice \
          videotoolbox_hevc_decode_slice \
          videotoolbox_hevc_append_dovi_rpus; do
    python3 "$E" symbol "$vt" "$vt_inc" --append --fn "$fn"
done

python3 "$E" range "$vt" "$vt_retry_inc" \
    --first "/* Session creation, with the single retry" \
    --last "// Per-frame HDR display metadata is what turns"

cc -O2 -std=c11 -D_GNU_SOURCE -Wall -Wextra -Werror -Wno-unused-parameter \
    -I"$workdir" -o "$workdir/test" "$root/scripts/test_dovi_base_layer_policy.c"
"$workdir/test"
