#!/usr/bin/env bash
# Compile the real FFmpeg MediaCodec DV lookup/policy/override/init-retry
# functions (dovi_convert.{h,c}, mediacodecdec.c) together with mpv's real
# vd_lavc fallback/replay/control and player/command.c cmd_hwdec_dv_fallback
# verbatim from the patched Android trees.
# Pass already-patched mpv/android and ffmpeg/android trees for offline use;
# otherwise fetch and patch the pinned Android sources.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
mpv_dir="${1:-}"
ffmpeg_dir="${2:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$mpv_dir" ]]; then
    mpv_dir="$workdir/mpv"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv android "$mpv_dir")
fi
if [[ -z "$ffmpeg_dir" ]]; then
    ffmpeg_dir="$workdir/ffmpeg"
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg android "$ffmpeg_dir")
fi

E="$root/scripts/extract.py"

ff_inc="$workdir/ffmpeg_mediacodec_dv.inc"
python3 "$E" range "$ffmpeg_dir/libavcodec/dovi_convert.h" "$ff_inc" \
    --first "typedef enum FFDoviBaseLayerFallback" \
    --last "} FFDoviBaseLayerFallback;" --last-inclusive
python3 "$E" symbol "$ffmpeg_dir/libavcodec/dovi_convert.c" "$ff_inc" --append \
    --fn ff_dovi_get_conf
python3 "$E" region "$ffmpeg_dir/libavcodec/dovi_convert.c" "$ff_inc" --append \
    --start "dovi base-layer policy" --require "ff_dovi_base_layer_fallback"
python3 "$E" symbol "$ffmpeg_dir/libavcodec/dovi_convert.h" "$ff_inc" --append \
    --fn ff_dovi_has_compatible_base_layer --return "inline int"
mc="$ffmpeg_dir/libavcodec/mediacodecdec.c"
python3 "$E" define "$mc" "$ff_inc" --append \
    --name DV_FILTER_NONE --name DV_FILTER_CONVERT --name DV_FILTER_STRIP \
    --name DV_P7_AUTO --name DV_P7_NATIVE --name DV_P7_CONVERT --name DV_P7_STRIP
for fn in dv_probe_profile dolby_vision_override mediacodec_decode_init \
          ff_mediacodec_dec_dv_route ff_mediacodec_dec_dv_base_layer_fallback_eligible; do
    python3 "$E" symbol "$mc" "$ff_inc" --append --fn "$fn"
done

mpv_ctrl_inc="$workdir/mpv_dec_ctrl.inc"
mpv_inc="$workdir/mpv_vd_lavc_dv.inc"
vd="$mpv_dir/video/decode/vd_lavc.c"
python3 "$E" type "$mpv_dir/filters/f_decoder_wrapper.h" "$mpv_ctrl_inc" --name dec_ctrl
: > "$mpv_inc"
for fn in can_retry_mediacodec_dv_base_layer force_fallback reinit init_avctx \
          flush_all uninit_avctx handle_err send_packet send_queued_packet \
          decode_frame run_fallback_preserving_replay receive_frame control; do
    python3 "$E" symbol "$vd" "$mpv_inc" --append --fn "$fn"
done
python3 "$E" symbol "$mpv_dir/player/command.c" "$mpv_inc" --append \
    --fn cmd_hwdec_dv_fallback --return void

cc -O2 -std=c11 -D_GNU_SOURCE -Wall -Wextra -Werror -Wno-unused-parameter \
    -Wno-sign-compare -Wno-unused-function -I"$workdir" \
    -o "$workdir/test" "$root/scripts/test_mediacodec_dv_fallback.c"
"$workdir/test"
