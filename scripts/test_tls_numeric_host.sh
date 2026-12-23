#!/usr/bin/env bash
# Build the patched FFmpeg's https, http, tls and tcp protocols for the host
# with the OpenSSL backend (a minimal configure: no codecs, no formats, no asm,
# no programs) and read https:// URLs through them, verification on, from TLS
# servers on 127.0.0.1 and ::1 whose certificates a test CA signs: a numeric
# host matches only an IP address in the certificate, a name only a DNS name,
# and nothing changes with verification off. Upstream does this since n8.0.4;
# patch 0035 changes the same connection setup. Then a connection that is
# dropped in the middle of a body. Needs the openssl
# command and OpenSSL's headers and pkg-config file (libssl-dev; Homebrew's
# openssl@3 is found by itself).
# Pass an already patched FFmpeg tree for offline use, otherwise fetch the
# pinned Android source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    # 0035 sits in series.common, so any group carries it.
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg android "$source_dir")
fi
source_dir="$(cd "$source_dir" && pwd)"

# Homebrew's OpenSSL is keg-only: its pkg-config file is not on the default path.
if ! pkg-config --exists openssl && command -v brew >/dev/null; then
    export PKG_CONFIG_PATH="$(brew --prefix openssl@3)/lib/pkgconfig${PKG_CONFIG_PATH:+:$PKG_CONFIG_PATH}"
fi
pkg-config --exists openssl || { echo "OpenSSL's pkg-config file is missing (libssl-dev)" >&2; exit 1; }

# The test CA, and three leaf certificates it signs: one for the name
# localhost only, one for the addresses 127.0.0.1 and ::1 only, and one for
# 127.0.0.2 and ::2, which nothing connects to.
certs="$workdir/certs"
mkdir -p "$certs"
(
    cd "$certs"
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout ca.key -out ca.pem \
        -days 2 -subj "/CN=mpv-build test CA" \
        -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign"
    leaf() {
        printf 'basicConstraints=CA:FALSE\nkeyUsage=digitalSignature\nextendedKeyUsage=serverAuth\nsubjectAltName=%s\n' \
            "$2" >"$1.ext"
        openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout "$1.key" -out "$1.csr" \
            -subj "/CN=mpv-build test $1"
        openssl x509 -req -in "$1.csr" -CA ca.pem -CAkey ca.key -CAcreateserial -days 2 \
            -extfile "$1.ext" -out "$1.pem"
    }
    leaf dns "DNS:localhost"
    leaf ip "IP:127.0.0.1,IP:::1"
    leaf other "IP:127.0.0.2,IP:::2"
) >"$workdir/certs.log" 2>&1 || { cat "$workdir/certs.log"; exit 1; }

build="$workdir/build"
mkdir -p "$build"
# n8.0.4's tls_openssl.c calls the udp protocol's helpers for DTLS whether or
# not udp is built (upstream gates them on CONFIG_UDP_PROTOCOL later).
(cd "$build" && "$source_dir/configure" --disable-everything --disable-programs --disable-doc \
    --disable-autodetect --disable-asm --disable-avdevice --disable-avfilter \
    --disable-swscale --disable-swresample --enable-openssl \
    --enable-protocol=https --enable-protocol=http --enable-protocol=tls \
    --enable-protocol=tcp --enable-protocol=udp >"$workdir/configure.log" 2>&1) \
    || { cat "$workdir/configure.log"; exit 1; }
make -C "$build" -j"$(getconf _NPROCESSORS_ONLN)" libavformat/libavformat.a libavcodec/libavcodec.a \
    libavutil/libavutil.a >"$workdir/make.log" 2>&1 || { tail -50 "$workdir/make.log"; exit 1; }

# shellcheck disable=SC2046 # pkg-config's flags are word lists
cc -O1 -g -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter -pthread \
    -I"$build" -I"$source_dir" $(pkg-config --cflags openssl) -o "$workdir/test" \
    "$root/scripts/test_tls_numeric_host.c" \
    "$build/libavformat/libavformat.a" "$build/libavcodec/libavcodec.a" "$build/libavutil/libavutil.a" \
    $(pkg-config --libs openssl) -lm -lpthread
"$workdir/test" "$certs"
