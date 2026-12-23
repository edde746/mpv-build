#!/usr/bin/env bash
# Seek while a read of an HTTP(S) stream is blocked (mpv patch 0259, FFmpeg
# patch 0049): mpv's stream buffer (stream/stream.c), its libavformat stream
# (stream/stream_lavf.c) and the demuxer's test for a queued seek
# (demux/demux.c), extracted from a patched tree, over a minimal host build of
# the patched FFmpeg (http, https on OpenSSL, tcp), reading from a server on
# loopback that stalls, goes away and comes back; and FFmpeg's demuxer of
# fragmented MP4 over a read that is interrupted. Needs the openssl command and
# OpenSSL's headers and pkg-config file (libssl-dev; Homebrew's openssl@3 is
# found by itself).
# Pass already patched mpv and FFmpeg trees for offline use, otherwise fetch the
# pinned Android sources.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
mpv="${1:-}"
ffmpeg="${2:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

# Both patches sit in series.common, so any group carries them.
if [[ -z "$mpv" ]]; then
    mpv="$workdir/mpv"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv android "$mpv")
fi
if [[ -z "$ffmpeg" ]]; then
    ffmpeg="$workdir/ffmpeg"
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg android "$ffmpeg")
fi
ffmpeg="$(cd "$ffmpeg" && pwd)"

E="$root/scripts/extract.py"
python3 "$E" range "$mpv/stream/stream.h" "$workdir/stream_types.inc" \
    --first 'typedef struct stream {' --last '} stream_t;' --last-inclusive
python3 "$E" range "$mpv/stream/stream.h" "$workdir/stream_types.inc" --append \
    --first 'inline static int64_t stream_tell(' --last 'bool stream_seek_skip('
inc="$workdir/stream.inc"
python3 "$E" symbol "$mpv/stream/stream.c" "$inc" --fn ring_copy --fn stream_resize_buffer
# Read, skip and seek, in one piece.
python3 "$E" range "$mpv/stream/stream.c" "$inc" --append \
    --first '// Read function bypassing the local stream buffer.' \
    --last '// Like stream_seek(), but strictly prefer skipping'
python3 "$E" range "$mpv/stream/stream.c" "$inc" --append \
    --first '// Whether a blocking read or seek should be given up.' --last 'int stream_control('
python3 "$E" symbol "$mpv/stream/stream_lavf.c" "$workdir/stream_lavf.inc" \
    --fn clear_interruption --fn fill_buffer --fn seek --fn get_size --fn interrupt_cb
demux="$workdir/demux.inc"
python3 "$E" define "$mpv/demux/demux.c" "$demux" --name MIN_SEEK_TIME_NS
python3 "$E" range "$mpv/demux/demux.c" "$demux" --append \
    --first 'bool demux_cancel_test(' --last '// Over a network a low level seek'
python3 "$E" range "$mpv/demux/demux.c" "$demux" --append \
    --first 'bool demux_read_interrupted(' --last 'struct demux_chapter *demux_copy_chapter_data('
python3 "$E" symbol "$mpv/demux/demux.c" "$demux" --append --fn stream_read_interrupted

# Homebrew's OpenSSL is keg-only: its pkg-config file is not on the default path.
if ! pkg-config --exists openssl && command -v brew >/dev/null; then
    export PKG_CONFIG_PATH="$(brew --prefix openssl@3)/lib/pkgconfig${PKG_CONFIG_PATH:+:$PKG_CONFIG_PATH}"
fi
pkg-config --exists openssl || { echo "OpenSSL's pkg-config file is missing (libssl-dev)" >&2; exit 1; }
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout "$workdir/key.pem" \
    -out "$workdir/cert.pem" -days 2 -subj "/CN=mpv-build test" 2>/dev/null

build="$workdir/build"
mkdir -p "$build"
# udp: see test_tls_numeric_host.sh.
(cd "$build" && "$ffmpeg/configure" --disable-everything --disable-programs --disable-doc \
    --disable-autodetect --disable-asm --disable-avdevice --disable-avfilter \
    --disable-swscale --disable-swresample --enable-openssl \
    --enable-protocol=https --enable-protocol=http --enable-protocol=tls \
    --enable-protocol=tcp --enable-protocol=udp --enable-protocol=file \
    --enable-muxer=mp4 --enable-demuxer=mov >"$workdir/configure.log" 2>&1) \
    || { cat "$workdir/configure.log"; exit 1; }
make -C "$build" -j"$(getconf _NPROCESSORS_ONLN)" libavformat/libavformat.a libavcodec/libavcodec.a \
    libavutil/libavutil.a >"$workdir/make.log" 2>&1 || { tail -50 "$workdir/make.log"; exit 1; }

# mpv builds its own sources without -Wsign-compare.
# shellcheck disable=SC2046 # pkg-config's flags are word lists
cc -O1 -g -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare -Wno-unused-function -pthread \
    -I"$workdir" -I"$build" -I"$ffmpeg" $(pkg-config --cflags openssl) -o "$workdir/test" \
    "$root/scripts/test_seek_interrupt.c" \
    "$build/libavformat/libavformat.a" "$build/libavcodec/libavcodec.a" "$build/libavutil/libavutil.a" \
    $(pkg-config --libs openssl) -lm -lpthread
"$workdir/test" "$workdir/cert.pem" "$workdir/key.pem" "$workdir/fragments.mp4"
