#!/usr/bin/env bash
# Compile vd_lavc's packet submission and error handling (video/decode/
# vd_lavc.c, patch 0025) and run decode-error bursts through them: a hardware
# decoder that worked gets a whole keyframe interval to recover, and the next
# decoding method starts with a keyframe. Pass a patched mpv tree (not
# android's, whose series leaves 0025 out) for offline use.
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
vd="$source_dir/video/decode/vd_lavc.c"
python3 "$E" define "$vd" "$workdir/fallback_defines.inc" \
    --name HWDEC_ERR_RECOVER_KEYFRAMES --name HWDEC_ERR_MAX_RUN
python3 "$E" symbol "$vd" "$workdir/fallback.inc" --fn flush_all --return void
python3 "$E" symbol "$vd" "$workdir/fallback.inc" --append --fn handle_err --return void
python3 "$E" symbol "$vd" "$workdir/fallback.inc" --append --fn send_packet --return int
cc -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter \
    -I"$workdir" "$root/scripts/test_vd_hwdec_fallback.c" -o "$workdir/test" -lm
"$workdir/test"
