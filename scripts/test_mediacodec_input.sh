#!/usr/bin/env bash
# Compile the production MediaCodec input sizing and packet submission path.
# Pass an already-patched ffmpeg tree for offline use; otherwise fetch and patch
# the pinned source in a temporary directory. No Android device or JNI runtime
# is needed: the MediaCodec wrapper is stubbed by the test.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    # The pin contract lives in scripts/patches.py: it resolves the
    # override-aware pin, clones the ref, proves HEAD is the pinned commit
    # and applies the resolved ffmpeg/android series.
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg android "$source_dir")
fi

# The production input sizing and submission path, sliced out of the patched
# tree by the shared extractor. The return types are named so a rewritten
# function fails here rather than matching something else nearby.
E="$root/scripts/extract.py"
# What the recent access units are remembered by: the types the harness's
# decoder context holds them in.
python3 "$E" define "$source_dir/libavcodec/mediacodecdec_common.h" "$workdir/mediacodec_input_types.inc" \
    --name FF_MEDIACODEC_INPUT_TIMES
python3 "$E" type "$source_dir/libavcodec/mediacodecdec_common.h" "$workdir/mediacodec_input_types.inc" --append \
    --name MediaCodecTimestamps
python3 "$E" range "$source_dir/libavcodec/mediacodecdec_common.h" "$workdir/mediacodec_input_types.inc" \
    --append --last-inclusive --first "typedef struct MediaCodecInputTime {" --last "} MediaCodecInputTime;"
python3 "$E" symbol "$source_dir/libavcodec/mediacodecdec.c" \
    "$workdir/mediacodec_input.inc" --fn video_max_input_size --return int
python3 "$E" symbol "$source_dir/libavcodec/mediacodecdec_common.c" \
    "$workdir/mediacodec_input.inc" --append \
    --fn ff_mediacodec_dec_dequeue_input --return ssize_t
python3 "$E" symbol "$source_dir/libavcodec/mediacodecdec_common.c" \
    "$workdir/mediacodec_input.inc" --append --fn mediacodec_dec_pts_residue \
    --fn mediacodec_dec_tag_pts --return int64_t
common="$source_dir/libavcodec/mediacodecdec_common.c"
inc="$workdir/mediacodec_input.inc"
python3 "$E" define "$common" "$inc" --append \
    --name MEDIACODEC_INPUT_TIME_MAX_GAP_US --name MEDIACODEC_EOS_TIMEOUT_US
python3 "$E" symbol "$common" "$inc" --append --fn mediacodec_dec_input_record --return void
python3 "$E" symbol "$common" "$inc" --append --fn mediacodec_dec_input_find --return 'MediaCodecInputTime *'
python3 "$E" symbol "$common" "$inc" --append --fn mediacodec_dec_all_output --return bool
python3 "$E" symbol "$common" "$inc" --append --fn mediacodec_dec_await_eos --return void
python3 "$E" symbol "$common" "$inc" --append --fn mediacodec_dec_input_pts --return int64_t
python3 "$E" symbol "$source_dir/libavcodec/mediacodecdec_common.c" \
    "$workdir/mediacodec_input.inc" --append --fn ff_mediacodec_dec_send --return int

# FFmpeg builds its own sources without -Wsign-compare.
cc -O2 -std=c11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare \
    -I"$workdir" -o "$workdir/test" "$root/scripts/test_mediacodec_input.c"
"$workdir/test"
