#!/usr/bin/env bash
# Compile build_editions() of demux/demux_lavf.c (mpv patch 0262) and check which
# program of a file it selects. Pass an already-patched mpv tree for offline use;
# otherwise fetch and patch the pinned source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

# The patch sits in series.common, so any group carries it.
if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv android "$source_dir")
fi

python3 "$root/scripts/extract.py" symbol "$source_dir/demux/demux_lavf.c" "$workdir/programs.inc" \
    --fn cmp_avprogram --fn build_editions

cc -std=gnu11 -Wall -Wextra -Werror -Wno-sign-compare -I"$workdir" \
    "$root/scripts/test_demux_programs.c" -o "$workdir/test"
"$workdir/test"
