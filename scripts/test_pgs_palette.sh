#!/usr/bin/env bash
# The colours of PGS subtitles. pgssubdec's palette cache -- find_palette,
# flush_cache and the palette segment parser -- driven across an epoch boundary
# and with each matrix, and what mpv's sub/sd_lavc.c makes of the palette on a
# subtitle plane that is shown as sRGB (patch 0258), against stand-ins for
# libplacebo. Pass already patched FFmpeg and mpv trees for offline use,
# otherwise fetch the pinned Android sources.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
mpv="${2:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    # The pin contract lives in scripts/patches.py: it resolves the
    # override-aware pin, clones the ref, proves HEAD is the pinned commit
    # and applies the resolved ffmpeg/android series (series.common first,
    # which is where the palette patch lives).
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg android "$source_dir")
fi
if [[ -z "$mpv" ]]; then
    mpv="$workdir/mpv"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv android "$mpv")
fi

inc="$workdir/pgs_palette.inc"
E="$root/scripts/extract.py"

# The epoch caches the parser writes into, then its own RGBA packing and the
# colour conversion it packs, so the test measures production values and not a
# restatement of them.
python3 "$E" define "$source_dir/libavcodec/pgssubdec.c" "$inc" --name MAX_EPOCH_OBJECTS
python3 "$E" define "$source_dir/libavcodec/pgssubdec.c" "$inc" --append --name MAX_EPOCH_PALETTES
python3 "$E" define "$source_dir/libavcodec/pgssubdec.c" "$inc" --append --name MAX_OBJECT_REFS
python3 "$E" define "$source_dir/libavcodec/pgssubdec.c" "$inc" --append --name RGBA
python3 "$E" define "$source_dir/libavutil/colorspace.h" "$inc" --append --name SCALEBITS
python3 "$E" define "$source_dir/libavutil/colorspace.h" "$inc" --append --name ONE_HALF
python3 "$E" define "$source_dir/libavutil/colorspace.h" "$inc" --append --name FIX
python3 "$E" define "$source_dir/libavutil/colorspace.h" "$inc" --append --name YUV_TO_RGB1_CCIR_BT709
python3 "$E" define "$source_dir/libavutil/colorspace.h" "$inc" --append --name YUV_TO_RGB1_CCIR_BT2020_NCL
python3 "$E" define "$source_dir/libavutil/colorspace.h" "$inc" --append --name YUV_TO_RGB1_CCIR
python3 "$E" define "$source_dir/libavutil/colorspace.h" "$inc" --append --name YUV_TO_RGB2_CCIR
# The epoch caches themselves: one range, because every PGS type closes with
# `} Name;` rather than the bare `};` the type extractor anchors on.
python3 "$E" range "$source_dir/libavcodec/pgssubdec.c" "$inc" --append \
    --first 'typedef struct PGSSubObjectRef {' --last '} PGSSubContext;' --last-inclusive
python3 "$E" symbol "$source_dir/libavcodec/pgssubdec.c" "$inc" --append \
    --fn find_palette --return 'PGSSubPalette *'
python3 "$E" symbol "$source_dir/libavcodec/pgssubdec.c" "$inc" --append \
    --fn flush_cache --return void
python3 "$E" symbol "$source_dir/libavcodec/pgssubdec.c" "$inc" --append \
    --fn parse_palette_segment --return int

cc -O2 -std=c11 -Wall -Wextra -Werror -Wno-unused-parameter \
    -I"$workdir" -o "$workdir/test" "$root/scripts/test_pgs_palette.c"
"$workdir/test"

srgb="$workdir/pgs_srgb.inc"
python3 "$E" symbol "$mpv/sub/sd_lavc.c" "$srgb" --fn convert_pal_to_srgb --return void
python3 "$E" symbol "$mpv/sub/sd_lavc.c" "$srgb" --append \
    --fn get_pgs_matrix --return 'enum AVColorSpace'
python3 "$E" symbol "$mpv/sub/sd_lavc.c" "$srgb" --append \
    --fn get_conversion --return 'enum pl_color_transfer'
cc -O2 -std=c11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare \
    -I"$workdir" -o "$workdir/test_srgb" "$root/scripts/test_pgs_srgb.c" -lm
"$workdir/test_srgb"
