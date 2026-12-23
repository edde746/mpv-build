#!/usr/bin/env bash
# Compile the packet cache of sub/dec_sub.c (mpv patch 0261) and redecode it
# while subtitle lines overlap: the ones still shown come back, the ones that
# ended and replaced images do not. Pass an already-patched mpv tree for offline
# use; otherwise fetch and patch the pinned source.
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

E="$root/scripts/extract.py"
inc="$workdir/sub_redecode.inc"
python3 "$E" symbol "$source_dir/sub/dec_sub.c" "$inc" --fn destroy_cached_pkts --fn destroy_shown_pkts
python3 "$E" range "$source_dir/sub/dec_sub.c" "$inc" --append \
    --first 'static bool is_packet_visible(' --last '// Read packets from the demuxer stream passed'
python3 "$E" symbol "$source_dir/sub/dec_sub.c" "$inc" --append \
    --fn sub_preload --fn sub_read_packets --fn sub_redecode_cached_packets --fn sub_reset

cc -std=gnu11 -Wall -Wextra -Werror -Wno-unused-function -Wno-unused-parameter -Wno-missing-field-initializers -fsanitize=address,undefined -I"$workdir" \
    "$root/scripts/test_sub_redecode.c" -o "$workdir/test"
"$workdir/test"
