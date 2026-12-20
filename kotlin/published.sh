#!/usr/bin/env bash
# The modules whose version isn't mpvEngine.version, as a Maven repository holds them: mpv-android at its pinned AAR's
# key (artifacts.json) and mpv-subtitle-fonts at mpvSubtitleFonts.version (gradle.properties). Prints the publish task
# of each one <repo> already holds at that version, which a release leaves out (`-x <task>`), since a published version
# is never replaced. Fails when <repo> holds that version with other content: mpv-android's AAR with another sha256 than
# artifacts.json pins, or mpv-subtitle-fonts' AAR with other fonts than the module's (change its version).
#
# Usage: kotlin/published.sh <repo>
#   <repo>: the repository's URL, https://edde746.github.io/maven or file://<a checkout of edde746/maven>.
set -euo pipefail
kotlin="$(cd "$(dirname "$0")" && pwd)"
repo="${1%/}"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# Downloads <module>-<version>.aar into $tmp; false when <repo> has no such file.
fetch() {
  local status=0 code
  code="$(curl -sL -o "$tmp/$1-$2.aar" -w '%{http_code}' "$repo/dev/edde746/$1/$2/$1-$2.aar")" || status=$?
  case "$status $code" in
    "0 200" | "0 000") return 0 ;; # 000: a file:// URL
    "0 404" | "37 000") return 1 ;; # 37: no such file
    *) echo "$repo: $1-$2.aar: curl exit $status, HTTP $code" >&2; exit 1 ;;
  esac
}

pin="$(python3 -c '
import json, sys
aar = json.load(open(sys.argv[1]))["platforms"]["android"]["libraries"]["mpv-android"]
print(aar["key"], aar["checksum"])' "$kotlin/../artifacts.json")"
read -r key sha256 <<< "$pin"
if fetch mpv-android "$key"; then
  actual="$(shasum -a 256 "$tmp/mpv-android-$key.aar" | cut -d' ' -f1)"
  [[ "$actual" == "$sha256" ]] ||
    { echo "$repo holds mpv-android $key with sha256 $actual, but artifacts.json pins $sha256" >&2; exit 1; }
  echo ":mpv-android:publishMavenPublicationToPagesRepository"
fi

fonts="$(sed -n 's/^mpvSubtitleFonts\.version=\(.*\)$/\1/p' "$kotlin/gradle.properties")"
if fetch mpv-subtitle-fonts "$fonts"; then
  unzip -q -d "$tmp/fonts" "$tmp/mpv-subtitle-fonts-$fonts.aar" 'assets/*'
  diff -rq "$tmp/fonts/assets" "$kotlin/mpv-subtitle-fonts/src/main/assets" >&2 ||
    { echo "$repo holds mpv-subtitle-fonts $fonts with other fonts: change mpvSubtitleFonts.version" >&2; exit 1; }
  echo ":mpv-subtitle-fonts:publishMavenPublicationToPagesRepository"
fi
