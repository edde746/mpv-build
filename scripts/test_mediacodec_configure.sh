#!/usr/bin/env bash
# Compile what the MediaCodec wrapper tells a video decoder of the container's
# colour at configure -- mediacodec_decode_init's colour block with the map to
# MediaFormat's constants it goes through, and the static HDR descriptor -- and
# read the descriptor back with the production parser. Pass an already-patched
# ffmpeg tree for offline use; otherwise fetch and patch the pinned source in a
# temporary directory. libavutil's headers are the tree's own.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg android "$source_dir")
fi

E="$root/scripts/extract.py"
common="$source_dir/libavcodec/mediacodecdec_common.c"
dec="$source_dir/libavcodec/mediacodecdec.c"
inc="$workdir/mediacodec_configure.inc"
python3 "$E" type "$source_dir/libavcodec/mediacodec_wrapper.h" "$inc" \
    --name FFAMediaFormatColorRange --name FFAMediaFormatColorStandard \
    --name FFAMediaFormatColorTransfer
# The maps, whose first opens with a line of no name.
echo 'static struct {' >>"$inc"
python3 "$E" range "$source_dir/libavcodec/mediacodec_wrapper.c" "$inc" --append \
    --first "enum FFAMediaFormatColorRange mf_range;" \
    --last "enum AVColorRange ff_AMediaFormatColorRange_to_AVColorRange(int color_range)"
for fn in ff_AMediaFormatColorRange_from_AVColorRange ff_AMediaFormatColorStandard_from_AVColorSpace \
          ff_AMediaFormatColorStandard_from_AVColorPrimaries ff_AMediaFormatColorTransfer_from_AVColorTransfer; do
    python3 "$E" symbol "$source_dir/libavcodec/mediacodec_wrapper.c" "$inc" --append --return int --fn "$fn"
done
python3 "$E" symbol "$dec" "$inc" --append --return int --fn mediacodec_color_standard_hint
python3 "$E" define "$common" "$inc" --append --name MEDIACODEC_HDR_STATIC_INFO_SIZE
python3 "$E" symbol "$common" "$inc" --append --return int --fn mediacodec_dec_hdr_static_info
python3 "$E" symbol "$common" "$inc" --append --return void --fn hdr_static_info_put \
    --fn ff_mediacodec_dec_set_hdr_static_info
python3 "$E" range "$dec" "$workdir/mediacodec_configure_init.inc" --last-inclusive \
    --first "ret = ff_AMediaFormatColorRange_from_AVColorRange(avctx->color_range);" \
    --last "ff_mediacodec_dec_set_hdr_static_info(avctx, format);"

mkdir -p "$workdir/include/libavutil"
printf '#define AV_HAVE_BIGENDIAN 0\n#define AV_HAVE_FAST_UNALIGNED 1\n' \
    >"$workdir/include/libavutil/avconfig.h"

cc -O2 -std=c11 -D_GNU_SOURCE -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare \
    -I"$workdir" -I"$workdir/include" -I"$source_dir" \
    -o "$workdir/test" "$root/scripts/test_mediacodec_configure.c" -lm
"$workdir/test"
