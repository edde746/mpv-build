#!/usr/bin/env bash
# Compile parse_m3u() of demux/demux_playlist.c (mpv patch 0265) and check what a
# playlist adds. Pass an already-patched mpv tree for offline use; otherwise
# fetch and patch the pinned source.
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

python3 "$root/scripts/extract.py" symbol "$source_dir/demux/demux_playlist.c" "$workdir/parse_m3u.inc" --fn parse_m3u

touch "$workdir/config.h"
cc -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare -Wno-pointer-sign \
    -fsanitize=address,undefined -I"$workdir" -I"$source_dir" "$root/scripts/test_demux_hls_master.c" \
    "$source_dir"/misc/bstr.c "$source_dir"/ta/ta.c "$source_dir"/ta/ta_talloc.c "$source_dir"/ta/ta_utils.c \
    -o "$workdir/test"
"$workdir/test"
