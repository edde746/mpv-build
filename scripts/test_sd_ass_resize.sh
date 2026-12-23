#!/usr/bin/env bash
# Compile get_bitmaps() of sub/sd_ass.c (mpv patches 0263 and 0013) against a
# libass that remembers its canvas, and change the canvas in a render that has
# nothing to render: the next one must be on the new canvas. Pass an
# already-patched mpv tree (android or apple) for offline use; otherwise fetch
# and patch the pinned source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv android "$source_dir")
fi

E="$root/scripts/extract.py"
python3 "$E" type "$source_dir/sub/sd_ass.c" "$workdir/types.inc" --name ass_render_state
python3 "$E" symbol "$source_dir/sub/sd_ass.c" "$workdir/get_bitmaps.inc" --fn get_bitmaps

cc -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-missing-field-initializers -fsanitize=address,undefined -I"$workdir" \
    "$root/scripts/test_sd_ass_resize.c" -o "$workdir/test" -lm
"$workdir/test"
