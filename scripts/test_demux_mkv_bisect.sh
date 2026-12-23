#!/usr/bin/env bash
# Compile how demux_mkv seeks in a file without Cues (create_index_until() and
# what it calls, and seek_with_cues(), patch 0260) VERBATIM from a patched tree against
# generated files and a stream that counts what is read: a seek lands exactly
# where it does with an index of the whole file, whatever the keyframe
# interval, the cluster headers or the damage, and reads a few MiB for it.
# Pass an already-patched mpv tree for offline use; otherwise fetch and patch
# the pinned source.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT
if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    # 0260 sits in series.common, so any group carries it.
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv android "$source_dir")
fi
E="${EXTRACT:-$root/scripts/extract.py}"
mkv="$source_dir/demux/demux_mkv.c"
ebml="$source_dir/demux/ebml.c"
python3 "$E" range "$mkv" "$workdir/mkv_types.inc" \
    --first 'typedef struct mkv_index {' --last '} mkv_demuxer_t;' --last-inclusive
inc="$workdir/mkv_seek.inc"
# The readers of IDs, lengths and integers, through ebml_resync_cluster().
awk '/^bool ebml_is_mkv_level1_id\(/ { on = 1 } on { print }
     /^int ebml_resync_cluster\(/ { last = 1 } last && /^}/ { exit }' "$ebml" >"$inc"
python3 "$E" symbol "$mkv" "$inc" --append --fn cue_index_add --return void
python3 "$E" symbol "$mkv" "$inc" --append --fn add_block_position --return void
python3 "$E" symbol "$mkv" "$inc" --append --fn index_block --return void
python3 "$E" symbol "$mkv" "$inc" --append --fn read_next_block_into_queue --return int
python3 "$E" symbol "$mkv" "$inc" --append --fn read_next_block --return int
python3 "$E" range "$mkv" "$inc" --append --first 'static mkv_index_t *get_highest_index_entry(' \
    --last 'static void demux_mkv_seek(demuxer_t *demuxer, double seek_pts, int flags)'
python3 "$E" symbol "$mkv" "$inc" --append --fn demux_mkv_seek --return void
# mpv builds its own sources without -Wsign-compare.
cc -std=gnu11 -O2 -g -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare -Wno-unused-function \
    -I"$workdir" "$root/scripts/test_demux_mkv_bisect.c" -o "$workdir/test" -lm
"$workdir/test"
