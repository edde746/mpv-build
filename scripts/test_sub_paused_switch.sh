#!/usr/bin/env bash
# Compile the player's subtitle track switch (reinit_sub() and
# update_subtitle() of player/sub.c, handle_update_subtitles() of
# player/playloop.c) and the demuxer's select_track(), with the seek it queues,
# and dequeue_packet() from the patched mpv
# (patch 0267), and switch a track on while paused, with its packets coming early
# and late. Pass an already-patched mpv tree for offline use; otherwise fetch and
# patch the pinned source.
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
inc="$workdir/sub_paused_switch.inc"
demux="$source_dir/demux/demux.c"
python3 "$E" type "$demux" "$workdir/sub_paused_switch_types.inc" --name demux_queue --name demux_stream
python3 "$E" symbol "$demux" "$inc" \
    --fn ds_clear_reader_queue_state --fn ds_clear_reader_state --fn update_stream_selection_state \
    --fn initiate_refresh_seek --fn refresh_track --fn select_track --fn lazy_stream_needs_wait --fn dequeue_packet
python3 "$E" symbol "$source_dir/player/sub.c" "$inc" --append --fn update_subtitle
python3 "$E" range "$source_dir/player/sub.c" "$inc" --append \
    --first 'bool update_subtitles(struct MPContext *mpctx, double video_pts)' \
    --last 'static struct attachment_list *get_all_attachments('
python3 "$E" range "$source_dir/player/sub.c" "$inc" --append \
    --first 'void reinit_sub(struct MPContext *mpctx, struct track *track)' \
    --last 'void reinit_sub_all(struct MPContext *mpctx)'
python3 "$E" symbol "$source_dir/player/playloop.c" "$inc" --append --fn handle_update_subtitles

cc -std=gnu11 -Wall -Wextra -Werror -Wno-unused-function -Wno-unused-parameter -fsanitize=address,undefined -I"$workdir" -I"$source_dir" \
    "$root/scripts/test_sub_paused_switch.c" -o "$workdir/test"
"$workdir/test"
