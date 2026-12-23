#!/usr/bin/env bash
# Compile vo_avfoundation's subtitle composite for picture in picture
# (composite_frame() and what it calls, patch 0004) VERBATIM from the final
# Apple series and draw into real CoreVideo buffers of every format it takes,
# so this needs macOS. Pass an already-patched mpv tree for offline use;
# otherwise fetch and patch the pinned source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"

workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv apple "$source_dir")
fi

E="$root/scripts/extract.py"
vo="$source_dir/video/out/vo_avfoundation.m"
inc="$workdir/avf_pip_composite.inc"
: > "$inc"
for core in "avf frame-space osd core" "avf hdr osd core"; do
    python3 "$E" region "$vo" "$workdir/region.inc" --start "$core"
    cat "$workdir/region.inc" >> "$inc"
done
symbol() {
    python3 "$E" symbol "$vo" "$inc" --append --fn "$1" --return "$2"
}
symbol biplanar_yuv_bits int
symbol is_biplanar_yuv_format bool
symbol set_colorspace_from_attachments void
symbol copy_pixel_buffer_attachment void
symbol copy_pixel_buffer_metadata void
symbol get_yuv_coefficients void
symbol hdr_osd_for_frame "const struct avf_hdr_osd *"
symbol copy_pixel_buffer_planes bool
symbol clip_u8 int
symbol clip_u10 int
symbol composite_frame CVPixelBufferRef

# The VO's deployment target: CVBufferGetAttachment is deprecated from 12.
cc -O2 -std=gnu11 -Wall -Wextra -Werror -mmacosx-version-min=11.0 -I"$workdir" \
    -framework CoreFoundation -framework CoreGraphics -framework CoreVideo \
    -o "$workdir/test" "$root/scripts/test_avf_pip_composite.c"
"$workdir/test"
