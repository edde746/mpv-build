#!/usr/bin/env bash
# Compile the real FFmpeg MediaCodec Dolby Vision side-data lookup, policy,
# override, mediacodec_decode_init() retry, and query functions together with
# mpv's real vd_lavc fallback/replay/control, player/command.c's
# cmd_hwdec_dv_fallback, and player/video.c's check_for_refresh_seek verbatim
# from the patched Android trees, and verify:
#   - Real ff_dovi_get_conf side-data lookup (NULL, absent, truncated, valid).
#   - mediacodec_decode_init(): P8 DV init failure retries plain HEVC once
#     (DV_FILTER_NONE, "base-layer"); P7 DV init failure retries plain HEVC
#     once (DV_FILTER_STRIP, "base-layer"); P5 never retries plain HEVC; a
#     device with no DV decoder whose plain HEVC fails does NOT retry plain
#     HEVC a second time.
#   - Async error during probing (Sony Bravia error_1100 scenario) retries
#     mediacodec zero-copy on plain HEVC before mediacodec-copy/software,
#     replays sent_packets without seeking, and reports "base-layer".
#   - Cascaded failure during replay preserves the unsent requeue_packets
#     tail in exact order across mediacodec -> plain HEVC -> mediacodec-copy.
#   - Silent stall at open through cmd_hwdec_dv_fallback: does NOT call
#     mp_output_chain_reset_harder (preserving requeue_packets intact),
#     wakes core, replays buffered packets, and decodes frame 1 cleanly.
#   - Silent stall mid-stream through cmd_hwdec_dv_fallback: resets output
#     chain and queues an exact absolute seek at video_pts.
#   - Silent stall when plain HEVC falls through to mediacodec-copy/software:
#     cmd_hwdec_dv_fallback reports failure (cmd.success=false) so the
#     watchdog moves cleanly to software on the GL vo.
#   - Mid-stream automatic async error and sent_packets_overflow (>32 pkts):
#     vd_lavc requests a refresh seek via check_for_refresh_seek, which
#     notifies MPV_EVENT_VIDEO_RECONFIG and queues an exact seek so playback
#     resumes cleanly from a keyframe.
#   - VDCTRL_GET_DV_ROUTE reports "none" once settled on non-DV or software
#     tracks (fixing DV -> non-DV track switch propagation) and CONTROL_FALSE
#     before first frame.
#   - Track switch / VDCTRL_REINIT resets per-decoder fallback state without
#     mutating vd-lavc-o, so a subsequent P5 track opens DV cleanly.
#   - VDCTRL_FORCE_HWDEC_FALLBACK (VO output format rejection) skips plain
#     HEVC retry and advances directly to mediacodec-copy.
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

# FFmpeg: shared side-data lookup + base-layer policy + MediaCodec DV init/override/queries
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

# mpv: vd_lavc fallback/replay/control + player command & refresh-seek paths
mpv_ctrl_inc="$workdir/mpv_dec_ctrl.inc"
mpv_inc="$workdir/mpv_vd_lavc_dv.inc"
vd="$mpv_dir/video/decode/vd_lavc.c"
python3 "$E" type "$mpv_dir/filters/f_decoder_wrapper.h" "$mpv_ctrl_inc" --name dec_ctrl
: > "$mpv_inc"
for fn in force_fallback reinit init_avctx flush_all uninit_avctx \
          handle_err send_packet send_queued_packet decode_frame \
          fallback_with_replay receive_frame control; do
    python3 "$E" symbol "$vd" "$mpv_inc" --append --fn "$fn"
done
python3 "$E" symbol "$mpv_dir/player/command.c" "$mpv_inc" --append \
    --fn cmd_hwdec_dv_fallback --return void
python3 "$E" symbol "$mpv_dir/player/video.c" "$mpv_inc" --append \
    --fn check_for_refresh_seek --return bool

cc -O2 -std=c11 -D_GNU_SOURCE -Wall -Wextra -Werror -Wno-unused-parameter \
    -Wno-sign-compare -Wno-unused-function -I"$workdir" \
    -o "$workdir/test" "$root/scripts/test_mediacodec_dv_fallback.c"
"$workdir/test"
