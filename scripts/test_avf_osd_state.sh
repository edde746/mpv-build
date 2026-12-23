#!/usr/bin/env bash
# Compile what vo_avfoundation remembers of the subtitle on its OSD layer
# (present_osd_list() and the functions that forget it, patch 0004) VERBATIM
# from the final Apple series, against fakes, so this needs macOS. Pass an already-patched
# mpv tree for offline use; otherwise fetch and patch the pinned source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"

workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv apple "$source_dir")
fi

vo="$source_dir/video/out/vo_avfoundation.m"
inc="$workdir/avf_osd_state.inc"
: > "$inc"
for fn in clear_subtitle_cache drop_displayed_subtitle present_osd_list \
          update_avfoundation_options recover_display_layer; do
    python3 "$root/scripts/extract.py" symbol "$vo" "$inc" --append \
        --fn "$fn" --return void
done

cc -O2 -std=gnu11 -fblocks -Wall -Wextra -Werror -I"$workdir" -framework Foundation \
    -o "$workdir/test" "$root/scripts/test_avf_osd_state.m"
"$workdir/test"
