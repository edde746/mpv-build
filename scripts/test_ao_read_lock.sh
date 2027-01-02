#!/usr/bin/env bash
# Compile the core's pull output functions (audio/out/buffer.c, patch 0164) and
# check that the core gets its delay while the output's thread waits for memory.
# Pass an already-patched Android mpv tree for offline use; otherwise fetch and
# patch the pinned source.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT
if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv android "$source_dir")
fi
python3 "$root/scripts/extract.py" symbol "$source_dir/audio/out/buffer.c" "$workdir/buffer_read.inc" \
    --fn lock_idle --fn get_pending_samples --fn free_taken --fn take_frames --fn copy_taken \
    --fn ao_read_data --fn ao_get_delay --fn ao_is_playing --fn ao_reset \
    --fn ao_start --fn ao_set_paused --fn get_tail_ns --fn ao_get_drain_time --fn ao_drain
cc -std=gnu11 -Wall -Wextra -Werror -pthread -I"$workdir" "$root/scripts/test_ao_read_lock.c" -o "$workdir/test"
"$workdir/test"
