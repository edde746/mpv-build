#!/usr/bin/env bash
# Compile the production MediaCodec decoder's dealings with its output Surface:
# av_mediacodec_hwdevice_set_surface() with the table of devices whose
# MediaCodec.setOutputSurface() is broken, and the close and the last release
# of a decoder, which let go of the Surface. Pass an already-patched ffmpeg
# tree for offline use; otherwise fetch and patch the pinned source in a
# temporary directory. No Android device or JNI runtime is needed: the
# MediaCodec wrapper is stubbed by the test.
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
inc="$workdir/mediacodec_surface.inc"
python3 "$E" symbol "$common" "$inc" --return void --fn ff_mediacodec_dec_unref
python3 "$E" symbol "$common" "$inc" --append --return int \
    --fn ff_mediacodec_dec_set_surface --fn ff_mediacodec_dec_close
# The table, the device check and the public call after it.
python3 "$E" range "$source_dir/libavcodec/mediacodec.c" "$inc" --append \
    --first "static const char *const swap_broken_devices_28[] = {" \
    --last "static bool device_surface_swap_broken("
python3 "$E" symbol "$source_dir/libavcodec/mediacodec.c" "$inc" --append --return bool \
    --fn device_surface_swap_broken
# The public call is defined twice, the second answering ENOSYS where there is
# no MediaCodec at all: take the first.
sed -n '1,/^#else$/p' "$source_dir/libavcodec/mediacodec.c" >"$workdir/mediacodec.c"
python3 "$E" symbol "$workdir/mediacodec.c" "$inc" --append --return int \
    --fn av_mediacodec_hwdevice_set_surface

# FFmpeg builds its own sources without -Wsign-compare.
cc -O2 -std=c11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare \
    -pthread -I"$workdir" -o "$workdir/test" "$root/scripts/test_mediacodec_surface.c"
"$workdir/test"
