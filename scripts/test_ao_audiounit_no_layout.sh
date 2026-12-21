#!/usr/bin/env bash
# Behavioral test for ao_audiounit on a route without a channel layout
# (patches/mpv/pool/0060-audiounit-read-the-channel-layout-only-for-surround.patch):
# test_ao_audiounit_no_layout.m includes the patched audio/out/ao_audiounit.m
# and opens it on a real RemoteIO unit whose channel layout query fails, for
# a stereo and a surround grant of the session.
# macOS (built for Mac Catalyst, where RemoteIO and AVAudioSession exist).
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
# The driver reads no build switch; the test supplies the mpv functions it calls.
printf '#pragma once\n' > "$workdir/config.h"
xcrun --sdk macosx clang -target "$(uname -m)-apple-ios17.0-macabi" -x objective-c -std=c11 -fno-objc-arc \
    -Wall -Wno-unused-parameter -Wno-unused-function -Wno-unused-variable \
    -I"$workdir" -I"$source_dir" -I"$source_dir/include" \
    "$root/scripts/test_ao_audiounit_no_layout.m" \
    -framework AVFoundation -framework AudioToolbox -framework Foundation -lobjc \
    -o "$workdir/test"
"$workdir/test"
