#!/usr/bin/env bash
# Compile what the player tries when an output refuses a passthrough stream
# (patch 0266): fall_back_from_spdif() and reload_audio_output() from
# player/audio.c, select_spdif_codec() from ad_spdif.c and WASAPI's notification
# of a new default device, and drive a DTS-HD track onto outputs that take
# DTS-HD, only the DTS core, or neither, also as Windows' default moves between
# them. Pass an already-patched mpv tree for offline use; otherwise fetch and
# patch the pinned source.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT
if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    # 0266 sits in series.linux and series.windows.
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv linux "$source_dir")
fi
E="$root/scripts/extract.py"
audio="$source_dir/player/audio.c"
python3 "$E" type "$source_dir/player/core.h" "$workdir/dts_core_types.inc" \
    --name playback_status --name ao_chain
python3 "$E" symbol "$source_dir/audio/decode/ad_spdif.c" "$workdir/dts_core_select.inc" \
    --fn select_spdif_codec --return "struct mp_decoder_list *"
python3 "$E" symbol "$audio" "$workdir/dts_core_fallback.inc" --fn fall_back_from_spdif --return bool
python3 "$E" symbol "$audio" "$workdir/dts_core_fallback.inc" --append --fn reload_audio_output --return void
python3 "$E" range "$source_dir/audio/out/ao_wasapi_changenotify.c" "$workdir/dts_core_default_device.inc" \
    --first "STDMETHODCALLTYPE sIMMNotificationClient_OnDefaultDeviceChanged(" \
    --last "STDMETHODCALLTYPE sIMMNotificationClient_OnPropertyValueChanged("
# mpv builds its own sources without -Wsign-compare.
cc -std=c11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare -Wno-unused-function \
    -I"$workdir" "$root/scripts/test_audio_dts_core_fallback.c" -o "$workdir/test"
"$workdir/test"
