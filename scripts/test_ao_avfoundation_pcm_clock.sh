#!/usr/bin/env bash
# Behavioral test for the clock of ao_avfoundation's PCM sink
# (patches/mpv/pool/0058-avfoundation-start-the-pcm-clock-over-audio-it-holds.patch,
# 0059-avfoundation-log-the-pcm-clock-and-fence-its-observer.patch):
# test_ao_avfoundation_pcm_clock.m includes the patched audio/out/ao_avfoundation.m
# and drives its PCM sink against a real, muted AVSampleBufferAudioRenderer.
# macOS only.
# Pass an already-patched mpv tree for offline use; otherwise fetch and patch
# the pinned source.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT
if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv apple "$source_dir")
fi
# The build switches of a macOS build; the test supplies the mpv functions the
# driver calls.
printf '#pragma once\n#define HAVE_AVFOUNDATION 1\n#define HAVE_COREAUDIO 1\n#define HAVE_MACOS_11_3_FEATURES 1\n#define HAVE_MACOS_12_FEATURES 1\n' \
    > "$workdir/config.h"
xcrun --sdk macosx clang -x objective-c -std=c11 -fno-objc-arc -Wall -Wno-unused-parameter \
    -I"$workdir" -I"$source_dir" -I"$source_dir/include" \
    "$root/scripts/test_ao_avfoundation_pcm_clock.m" \
    -framework AVFoundation -framework CoreMedia -framework Foundation \
    -o "$workdir/test"
"$workdir/test"
