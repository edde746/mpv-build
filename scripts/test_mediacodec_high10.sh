#!/usr/bin/env bash
# Compile the MediaCodec wrapper's choice of a decoder for H.264 High 10: which
# decoder may take the stream without listing the profile, and that such a
# decoder is refused where its pictures would be read back into memory. Pass an
# already-patched ffmpeg tree for offline use; otherwise fetch and patch the
# pinned source in a temporary directory. The test stands in for the platform's
# codec list.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg android "$source_dir")
fi

E="$root/scripts/extract.py"
common="$source_dir/libavcodec/mediacodecdec_common.c"
wrapper="$source_dir/libavcodec/mediacodec_wrapper.c"
python3 "$E" type "$wrapper" "$workdir/mediacodec_high10_fields.inc" --name JNIAMediaCodecListFields
python3 "$E" symbol "$wrapper" "$workdir/mediacodec_high10.inc" --return int \
    --fn is_television --fn decodes_unlisted_high10 --fn ff_AMediaCodecProfile_needsListing
python3 "$E" symbol "$wrapper" "$workdir/mediacodec_high10.inc" --append --return "char *" \
    --fn ff_AMediaCodecList_getCodecNameByType
python3 "$E" symbol "$common" "$workdir/mediacodec_high10.inc" --append --return "char *" --fn ff_mediacodec_dec_codec_name
python3 "$E" symbol "$common" "$workdir/mediacodec_high10.inc" --append --return int \
    --fn mediacodec_dec_profile_listed --fn mediacodec_dec_get_video_codec

cc -O2 -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare -Wno-missing-field-initializers -Wno-missing-braces \
    -I"$workdir" -o "$workdir/test" "$root/scripts/test_mediacodec_high10.c"
"$workdir/test"
