#!/usr/bin/env bash
# Checks the plugin as a consumer gets it, before a release: a build that resolves dev.edde746.mpv-artifacts from
# <repo> alone, with the lock docs/kotlin.md's command writes from this commit's artifacts.json, and fetches the
# windows x86_64 libmpv through it (download, sha256, extraction).
#
# Usage: gradle-plugin/consumer-check/run.sh [<repo>]
#   <repo>: a Maven repository holding the publication, by default gradle-plugin/build/staging-repo
#   (`./gradlew publishAllPublicationsToStagingRepository`). Needs jq and the network.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
plugin="$(dirname "$here")"
root="$(dirname "$plugin")"
repo="$(cd "${1:-$plugin/build/staging-repo}" && pwd)"
version="$(sed -n 's/^version = "\(.*\)"$/\1/p' "$plugin/build.gradle.kts")"

mkdir -p "$here/build"
commit="$(git -C "$root" rev-parse HEAD)"
jq --arg commit "$commit" '{formatVersion: 2, artifacts: ({apple: {commit: $commit}} + (.platforms
  | with_entries(select(.key == "linux" or .key == "windows")
  | .value = {assetBase: .value.assetBase, assets: .value.libraries["libmpv-" + .key].prebuilt})))}' \
  "$root/artifacts.json" > "$here/build/mpv-build.lock.json"

"$plugin/gradlew" -p "$here" -PstagingRepo="$repo" -PpluginVersion="$version" fetchMpvX8664
[[ -f "$here/build/mpv/x86_64/libmpv-2.dll" ]] || { echo "no libmpv-2.dll in $here/build/mpv/x86_64" >&2; exit 1; }
echo "the plugin from $repo fetched windows/x86_64"
