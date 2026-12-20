#!/usr/bin/env bash
# The modules whose version isn't mpvEngine.version, as a Maven repository holds them: mpv-android at its pinned AAR's
# key (artifacts.json) and mpv-subtitle-fonts at mpvSubtitleFonts.version (gradle.properties). Prints the publish task
# of each one <repo> already holds at that version, which a release leaves out (`-x <task>`), since a published version
# is never replaced. Fails when <repo> holds that version incompletely (its maven-metadata.xml doesn't list it, or a file
# the publication makes is missing: an artifact, its checksums or its signature), or with other content: mpv-android's
# AAR with another sha256 than artifacts.json pins, or mpv-subtitle-fonts' AAR with other fonts than the module's
# (change its version).
#
# Usage: kotlin/published.sh <repo>
#   <repo>: the repository's URL, https://edde746.github.io/maven or file://<a checkout of edde746/maven>.
set -euo pipefail
kotlin="$(cd "$(dirname "$0")" && pwd)"
repo="${1%/}"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# Downloads <url> to <file> (`-` for none, which only asks whether it exists); false when <repo> has no such file.
get() {
  local status=0 code
  if [[ "$2" == - ]]; then
    code="$(curl -sLI -o /dev/null -w '%{http_code}' "$1")" || status=$?
  else
    code="$(curl -sL -o "$2" -w '%{http_code}' "$1")" || status=$?
  fi
  case "$status $code" in
    "0 200" | "0 000") return 0 ;; # 000: a file:// URL
    "0 404" | "37 000") return 1 ;; # 37: no such file
    *) echo "$1: curl exit $status, HTTP $code" >&2; exit 1 ;;
  esac
}

# Whether <repo> holds <module> <version>, whose publication makes the files <module>-<version><suffix> for each
# <suffix> given, each with its checksums and signature: true when it holds all of them and its maven-metadata.xml lists
# the version, false when it holds none of that, else fails.
holds() {
  local module="$1" version="$2" listed=0 present=() missing=() suffix extra name
  shift 2
  get "$repo/dev/edde746/$module/maven-metadata.xml" "$tmp/metadata.xml" &&
    grep -q "<version>$version</version>" "$tmp/metadata.xml" && listed=1
  for suffix in "$@"; do
    for extra in "" .md5 .sha1 .sha256 .sha512 .asc; do
      name="$module-$version$suffix$extra"
      if get "$repo/dev/edde746/$module/$version/$name" -; then present+=("$name"); else missing+=("$name"); fi
    done
  done
  ((listed == 0 && ${#present[@]} == 0)) && return 1
  ((listed == 1)) || missing+=("$module/maven-metadata.xml's <version>$version</version>")
  ((${#missing[@]} == 0)) ||
    { echo "$repo holds $module $version incompletely; missing: ${missing[*]}" >&2; exit 1; }
}

pin="$(python3 -c '
import json, sys
aar = json.load(open(sys.argv[1]))["platforms"]["android"]["libraries"]["mpv-android"]
print(aar["key"], aar["checksum"])' "$kotlin/../artifacts.json")"
read -r key sha256 <<< "$pin"
if holds mpv-android "$key" .aar .pom -sources.jar; then
  aar="$tmp/mpv-android-$key.aar"
  get "$repo/dev/edde746/mpv-android/$key/mpv-android-$key.aar" "$aar"
  actual="$(shasum -a 256 "$aar" | cut -d' ' -f1)"
  [[ "$actual" == "$sha256" ]] ||
    { echo "$repo holds mpv-android $key with sha256 $actual, but artifacts.json pins $sha256" >&2; exit 1; }
  echo ":mpv-android:publishMavenPublicationToPagesRepository"
fi

fonts="$(sed -n 's/^mpvSubtitleFonts\.version=\(.*\)$/\1/p' "$kotlin/gradle.properties")"
if holds mpv-subtitle-fonts "$fonts" .aar .pom .module -sources.jar; then
  aar="$tmp/mpv-subtitle-fonts-$fonts.aar"
  get "$repo/dev/edde746/mpv-subtitle-fonts/$fonts/mpv-subtitle-fonts-$fonts.aar" "$aar"
  unzip -q -d "$tmp/fonts" "$aar" 'assets/*'
  diff -rq "$tmp/fonts/assets" "$kotlin/mpv-subtitle-fonts/src/main/assets" >&2 ||
    { echo "$repo holds mpv-subtitle-fonts $fonts with other fonts: change mpvSubtitleFonts.version" >&2; exit 1; }
  echo ":mpv-subtitle-fonts:publishMavenPublicationToPagesRepository"
fi
