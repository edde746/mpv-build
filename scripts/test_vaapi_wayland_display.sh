#!/usr/bin/env bash
# Compile what opens the Wayland VA display in video/out/hwdec/hwdec_vaapi.c (mpv
# patch 0268) against libva's headers and check which displays it goes on with.
# Needs libva-dev. Pass an already-patched mpv tree for offline use; otherwise
# fetch and patch the pinned source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv linux "$source_dir")
fi

{
    echo '#include <va/va_backend.h>'
    python3 "$root/scripts/extract.py" symbol "$source_dir/video/out/hwdec/hwdec_vaapi.c" \
        "$workdir/function.inc" --fn create_wayland_va_display
    cat "$workdir/function.inc"
} > "$workdir/wayland_display.inc"

# The libva this runs with plays no part: the test answers for it.
cc -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-missing-field-initializers \
    -fsanitize=address,undefined -I"$workdir" "$root/scripts/test_vaapi_wayland_display.c" \
    -o "$workdir/test"
"$workdir/test"
