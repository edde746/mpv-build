#!/usr/bin/env bash
# Compile the real FFmpeg MediaCodec Dolby Vision policy/override/query
# functions (dovi_convert.{h,c}, mediacodecdec.c) together with mpv's real
# vd_lavc fallback, packet-replay, init/reinit, and control machinery
# (vd_lavc.c) verbatim from the patched Android trees, and verify:
#   - P8 init failure retries mediacodec zero-copy on plain HEVC before
#     mediacodec-copy or software, preserving base layer & leaving vd-lavc-o
#     untouched.
#   - P7 init failure with dv_p7_mode=convert/auto/native retries mediacodec
#     with dolby_vision=0 and guarantees DV_FILTER_STRIP.
#   - P5 init failure / async error / silent stall NEVER retries plain HEVC.
#   - Async error during probing (Sony Bravia error_1100 scenario) retries
#     mediacodec on plain HEVC, replays buffered sent_packets, and exposes
#     "base-layer" via VDCTRL_GET_DV_ROUTE.
#   - Plain HEVC failure after DV fallback advances cleanly to mediacodec-copy
#     and software without looping.
#   - Silent stall at open (VDCTRL_FALLBACK_DV_BASE_LAYER) replays sent_packets
#     with need_seek=false; mid-stream stall sets need_seek=true; second call
#     returns CONTROL_FALSE.
#   - Mid-stream async error switches to plain HEVC and updates VDCTRL_GET_DV_ROUTE.
#   - Track switch / VDCTRL_REINIT resets per-decoder fallback state so a
#     subsequent P5 track opens the DV decoder cleanly.
#   - VDCTRL_FORCE_HWDEC_FALLBACK (output format rejection) skips plain-HEVC
#     retry and advances directly to mediacodec-copy / software.
#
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

# FFmpeg: shared base-layer policy + MediaCodec DV override & live route/eligibility
ff_inc="$workdir/ffmpeg_mediacodec_dv.inc"
python3 "$E" range "$ffmpeg_dir/libavcodec/dovi_convert.h" "$ff_inc" \
    --first "typedef enum FFDoviBaseLayerFallback" \
    --last "} FFDoviBaseLayerFallback;" --last-inclusive
python3 "$E" region "$ffmpeg_dir/libavcodec/dovi_convert.c" "$ff_inc" --append \
    --start "dovi base-layer policy" --require "ff_dovi_base_layer_fallback"
mc="$ffmpeg_dir/libavcodec/mediacodecdec.c"
python3 "$E" define "$mc" "$ff_inc" --append \
    --name DV_FILTER_NONE --name DV_FILTER_CONVERT --name DV_FILTER_STRIP \
    --name DV_P7_AUTO --name DV_P7_NATIVE --name DV_P7_CONVERT --name DV_P7_STRIP
for fn in dv_probe_profile dolby_vision_override \
          ff_mediacodec_dec_dv_route ff_mediacodec_dec_dv_base_layer_fallback_eligible; do
    python3 "$E" symbol "$mc" "$ff_inc" --append --fn "$fn"
done

# mpv: vd_lavc fallback, init, packet replay, and control
mpv_inc="$workdir/mpv_vd_lavc_dv.inc"
vd="$mpv_dir/video/decode/vd_lavc.c"
python3 "$E" type "$mpv_dir/filters/f_decoder_wrapper.h" "$mpv_inc" --name dec_ctrl
for fn in force_fallback reinit init_avctx flush_all uninit_avctx \
          handle_err send_packet send_queued_packet decode_frame \
          receive_frame control; do
    python3 "$E" symbol "$vd" "$mpv_inc" --append --fn "$fn"
done

cc -O2 -std=c11 -D_GNU_SOURCE -Wall -Wextra -Werror -Wno-unused-parameter \
    -Wno-sign-compare -Wno-unused-function -I"$workdir" \
    -o "$workdir/test" "$root/scripts/test_mediacodec_dv_fallback.c"
"$workdir/test"
