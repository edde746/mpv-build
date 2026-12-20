#!/usr/bin/env bash
# Checks the Kotlin engine as a consumer gets it, before a release: a JVM app and an Android app that depend on the
# published modules from <repo> alone (dev.edde746 resolves only there, but the desktop engine's window host,
# compose-dcomp, from https://maven.edde746.dev/) besides Maven Central and Google.
#
#   - no two modules' Gradle metadata name a file alike: Gradle hands a consumer each file under that name, so two
#     modules' jars of one name collide in any flat folder (an app's lib/, say);
#   - jvm/: compiles against the desktop engine, `installDist` lays every runtime jar into one lib/ folder (two jars of
#     one name fail it) and `run` loads the engine's classes from it;
#   - android/: compiles against the Android engine and packages an APK (AGP's AAR metadata and duplicate class checks),
#     which must hold mpv-android's libmpv.so and mpv-subtitle-fonts' fonts;
#   - apple/ (on a Mac): links macOS (arm64 and x86_64) and iOS simulator programs against the engine API's klibs, and
#     a macOS framework exporting it, which swift/ is type-checked against (the names Swift code calls).
#
# Usage: kotlin/consumer-check/run.sh [<repo>]
#   <repo>: a Maven repository holding the publication, by default kotlin/build/staging-repo
#   (`./gradlew publishAllPublicationsToStagingRepository`). Needs JDK 25 (or a toolchain Gradle can provision) and the
#   Android SDK (ANDROID_HOME).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
kotlin="$(dirname "$here")"
repo="$(cd "${1:-$kotlin/build/staging-repo}" && pwd)"
version="$(sed -n 's/^mpvEngine\.version=\(.*\)$/\1/p' "$kotlin/gradle.properties")"
[[ -d "$repo/dev/edde746/mpv-engine-android/$version" ]] || { echo "no mpv-engine-android $version in $repo" >&2; exit 1; }

python3 - "$repo/dev/edde746" <<'PY'
import json, sys
from pathlib import Path

# A file's name in a module's metadata, by every module that names a file so.
owners = {}
for module in sorted(Path(sys.argv[1]).glob('*/*/*.module')):
    for variant in json.loads(module.read_text())['variants']:
        for f in variant.get('files', []):
            owners.setdefault(f['name'], set()).add(module.name)
clashes = {name: sorted(modules) for name, modules in owners.items() if len(modules) > 1}
if clashes:
    sys.exit('modules naming a file alike:\n' + '\n'.join(f'  {name}: {", ".join(m)}' for name, m in sorted(clashes.items())))
print('no two modules name a file alike')
PY

args=(-PstagingRepo="$repo" -PmpvVersion="$version" --no-configuration-cache)
"$kotlin/gradlew" -p "$here/jvm" "${args[@]}" installDist run
"$kotlin/gradlew" -p "$here/android" "${args[@]}" assembleDebug
apk="$here/android/build/outputs/apk/debug/android-debug.apk"
entries="$(unzip -Z1 "$apk")"
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
  grep -qx "lib/$abi/libmpv.so" <<< "$entries" || { echo "$apk has no lib/$abi/libmpv.so" >&2; exit 1; }
done
for font in go-noto-current-regular.ttf go-noto-kurrent-hangul.ttf OFL.txt; do
  grep -qx "assets/mpv-engine/subtitle-fonts/$font" <<< "$entries" ||
    { echo "$apk has no assets/mpv-engine/subtitle-fonts/$font" >&2; exit 1; }
done
if [[ "$(uname -s)" == Darwin ]]; then
  "$kotlin/gradlew" -p "$here/apple" "${args[@]}" linkDebugExecutableMacosArm64 linkDebugExecutableMacosX64 \
    linkDebugExecutableIosSimulatorArm64 linkDebugFrameworkMacosArm64
  xcrun swiftc -typecheck -F "$here/apple/build/bin/macosArm64/debugFramework" "$here/apple/swift/"*.swift
fi
echo "the consumers build against $repo"
