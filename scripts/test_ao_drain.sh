#!/usr/bin/env bash
# Compile the core's drain, delay and pause functions (audio/out/buffer.c,
# patches 0247 and 0248) and check that the audio a pull output holds after its
# last read plays out, pauses and resumes. Pass an already-patched mpv tree for
# offline use; otherwise fetch and patch the pinned source.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT
if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv apple "$source_dir")
fi
python3 "$root/scripts/extract.py" symbol "$source_dir/audio/out/buffer.c" "$workdir/buffer_drain.inc" \
    --fn ao_get_delay --fn ao_stop_streaming --fn get_tail_ns --fn ao_get_drain_time \
    --fn ao_drain --fn ao_set_paused
# Android's buffer also counts what a read has taken and not copied yet (patch 0164).
if grep -q get_pending_samples "$source_dir/audio/out/buffer.c"; then
    mv "$workdir/buffer_drain.inc" "$workdir/rest.inc"
    python3 "$root/scripts/extract.py" symbol "$source_dir/audio/out/buffer.c" "$workdir/buffer_drain.inc" \
        --fn lock_idle --fn get_pending_samples
    cat "$workdir/rest.inc" >> "$workdir/buffer_drain.inc"
fi
cc -std=c11 -Wall -Wextra -Werror -I"$workdir" "$root/scripts/test_ao_drain.c" -o "$workdir/test"
"$workdir/test"
