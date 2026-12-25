#!/usr/bin/env bash
# Build the patched FFmpeg's hls and dash demuxers and its http protocol for the
# host (a minimal configure: no asm, no programs) and count the connections an
# HLS stream takes when the caller reads the playlist through a stream of its
# own, as mpv does, and when it opens the segments itself, too (patch 0086);
# then let segments fail, break off and stall (patches 0087 to 0089, 0049 and
# 0085). Needs pkg-config and libxml2's headers (libxml2-dev; macOS has them).
# Pass an already patched FFmpeg tree for offline use, otherwise fetch the
# pinned Android source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    # They sit in series.common, so any group carries it.
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg android "$source_dir")
fi
source_dir="$(cd "$source_dir" && pwd)"

build="$workdir/build"
mkdir -p "$build"
(cd "$build" && "$source_dir/configure" --disable-everything --disable-programs --disable-doc \
    --disable-autodetect --disable-asm --disable-avdevice --disable-avfilter \
    --disable-swscale --disable-swresample \
    --enable-protocol=http --enable-protocol=tcp \
    --enable-demuxer=hls,aac,mpegts,webvtt --enable-muxer=mpegts --enable-libxml2 --enable-demuxer=dash >"$workdir/configure.log" 2>&1) \
    || { cat "$workdir/configure.log"; exit 1; }
make -C "$build" -j"$(getconf _NPROCESSORS_ONLN)" libavformat/libavformat.a libavcodec/libavcodec.a \
    libavutil/libavutil.a >"$workdir/make.log" 2>&1 || { tail -50 "$workdir/make.log"; exit 1; }

# shellcheck disable=SC2046 # pkg-config's flags are word lists
cc -O1 -g -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter -pthread \
    -I"$build" -I"$source_dir" -o "$workdir/test" "$root/scripts/test_hls_persistent.c" \
    "$build/libavformat/libavformat.a" "$build/libavcodec/libavcodec.a" "$build/libavutil/libavutil.a" \
    $(pkg-config --libs libxml-2.0) -lm -lpthread
"$workdir/test"
