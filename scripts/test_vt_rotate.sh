#!/usr/bin/env bash
# Compile the VideoToolbox rotate filter (vf_vtrotate.c, patch 0062) VERBATIM
# from the final Apple series and turn real CoreVideo buffers with it, so this
# needs macOS. mpv's filter core and FFmpeg's buffers are stubbed; the filter's
# pixel buffer pool is CoreVideo's. Pass an
# already-patched mpv tree for offline use; otherwise fetch and patch the
# pinned source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"

workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv apple "$source_dir")
fi

# Every header the filter includes is the harness's stub.
for header in libavutil/buffer.h libavutil/frame.h libavutil/hwcontext.h \
              common/common.h \
              filters/filter.h filters/filter_internal.h video/mp_image.h; do
    mkdir -p "$workdir/$(dirname "$header")"
    echo '#include "vt_rotate_stubs.h"' > "$workdir/$header"
done
sed -n '/^\/\/ --- stubs/,/^\/\/ --- end stubs/p' "$root/scripts/test_vt_rotate.c" \
    > "$workdir/stubs.body"
{ echo '#pragma once'; cat "$workdir/stubs.body"; } > "$workdir/vt_rotate_stubs.h"
cp "$source_dir/video/filter/vf_vtrotate.c" "$source_dir/video/filter/vf_vtrotate.h" "$workdir/"

cc -O2 -std=c11 -Wall -Wextra -Wno-unused-parameter -Werror \
    -mmacosx-version-min=13.0 -I"$workdir" -DHARNESS \
    -framework CoreFoundation -framework CoreVideo -framework CoreMedia \
    -framework VideoToolbox -framework IOSurface \
    -o "$workdir/test" "$root/scripts/test_vt_rotate.c"
"$workdir/test"
