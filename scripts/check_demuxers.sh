#!/usr/bin/env bash
# Fail unless the libraries, together, hold FFmpeg's demuxers of streams in
# segments, HLS and MPEG-DASH, by the names they carry. configure leaves a
# demuxer out without a word when a library it needs is missing (libxml2 for
# DASH), and such a build plays everything else.
#
# Usage: check_demuxers.sh <library>...
set -euo pipefail

if [ "$#" -eq 0 ]; then
  echo "usage: $0 <library>..." >&2
  exit 2
fi

status=0
for name in "Apple HTTP Live Streaming" "Dynamic Adaptive Streaming over HTTP"; do
  if ! LC_ALL=C grep -aqF -- "$name" "$@"; then
    echo "no \"$name\" demuxer in $*" >&2
    status=1
  fi
done
exit "$status"
