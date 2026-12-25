#!/usr/bin/env bash
# Compile what tells the order of right-to-left subtitles in sub/sd_ass.c (mpv
# patch 0264) with mpv's own UTF-8 code, and read tracks of both orders. Pass an
# already-patched mpv tree for offline use; otherwise fetch and patch the pinned
# source.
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

python3 "$root/scripts/extract.py" symbol "$source_dir/sub/sd_ass.c" "$workdir/rtl_order.inc" \
    --fn is_rtl_letter --fn is_neutral_stop --fn count_rtl_line --fn set_base_direction --fn update_rtl_order

touch "$workdir/config.h"
cc -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare -Wno-pointer-sign -Wno-missing-field-initializers \
    -fsanitize=address,undefined -I"$workdir" -I"$source_dir" "$root/scripts/test_sub_rtl_order.c" \
    "$source_dir"/misc/bstr.c "$source_dir"/ta/ta.c "$source_dir"/ta/ta_talloc.c "$source_dir"/ta/ta_utils.c \
    -o "$workdir/test"
"$workdir/test"
