#!/usr/bin/env bash
# Compile what vo_avfoundation cuts a frame's crop out with
# (copy_cropped_buffer() and what it calls, patch 0004) VERBATIM from the final
# Apple series and cut real CoreVideo buffers with it, so this needs macOS.
# Pass an already-patched mpv tree for offline use; otherwise fetch and patch
# the pinned source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"

workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv apple "$source_dir")
fi

vo="$source_dir/video/out/vo_avfoundation.m"
inc="$workdir/avf_crop.inc"
: > "$inc"
symbol() {
    python3 "$root/scripts/extract.py" symbol "$vo" "$inc" --append --fn "$1" --return "$2"
}
symbol create_pixel_buffer_pool bool
symbol biplanar_yuv_bits int
symbol is_biplanar_yuv_format bool
symbol clean_aperture_value double
symbol tag_pixel_buffer_crop void
symbol set_colorspace_from_attachments void
symbol copy_pixel_buffer_attachment void
symbol copy_pixel_buffer_metadata void
symbol create_crop_session OSStatus
symbol copy_cropped_buffer CVPixelBufferRef

# The VO's deployment target: CVBufferGetAttachment is deprecated from 12.
clang -x objective-c -O2 -std=gnu11 -Wall -Wextra -Werror -mmacosx-version-min=11.0 -I"$workdir" \
    -framework Foundation -framework CoreGraphics -framework CoreVideo -framework VideoToolbox \
    -o "$workdir/test" "$root/scripts/test_avf_crop.m"
"$workdir/test"
