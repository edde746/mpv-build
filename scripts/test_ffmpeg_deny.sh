#!/usr/bin/env bash
# platforms/ffmpeg-deny.txt against the pinned FFmpeg's configure: every name in
# it is a component there (configure only warns about one it does not know, so a
# typo or an upstream rename would build the format back in), each is off with
# the list applied, and nothing the list does not name goes with it (a kept
# component that selects a denied one is switched off silently). Configures
# twice, compiles nothing. Pass an already patched FFmpeg tree for offline use.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned ffmpeg apple "$source_dir")
fi
source_dir="$(cd "$source_dir" && pwd)"

deny="$(sed -n 's/^[a-z]/--disable-&/p' "$root/platforms/ffmpeg-deny.txt")"
pids=()
for build in all denied; do
    mkdir "$workdir/$build"
    options=
    [[ "$build" == denied ]] && options="$deny"
    # shellcheck disable=SC2086 # one option per line
    (cd "$workdir/$build" && "$source_dir/configure" --disable-programs --disable-doc \
        --disable-autodetect --disable-asm $options >configure.log 2>&1) &
    pids+=($!)
done
for pid in "${pids[@]}"; do
    wait "$pid" || { cat "$workdir"/*/configure.log; exit 1; }
done

python3 - "$root/platforms/ffmpeg-deny.txt" "$source_dir" "$workdir" <<'PY'
import re
import subprocess
import sys
from pathlib import Path

deny, source, work = map(Path, sys.argv[1:])
lines = [line for line in deny.read_text(encoding="utf-8").splitlines()
         if line and not line.startswith("#")]
denied = [f"{name}_{kind}".upper()
          for kind, names in (line.split("=") for line in lines if "=" in line)
          for name in names.split(",")]


def enabled(build):
    text = (work / build / "config_components.h").read_text(encoding="utf-8")
    return set(re.findall(r"^#define CONFIG_(\w+) 1$", text, re.M))


def known(kind):
    listing = subprocess.run([source / "configure", f"--list-{kind}s"], cwd=work,
                             capture_output=True, text=True, check=True).stdout
    return {f"{name}_{kind}".upper() for name in listing.split()}


everything = set().union(*map(known, ("decoder", "demuxer", "parser", "protocol")))
before, after = enabled("all"), enabled("denied")
lost = {name for name in before - after - set(denied) if not name.endswith(("_INDEV", "_OUTDEV"))}
problems = [
    ("named twice", {name for name in denied if denied.count(name) > 1}),
    ("unknown to this FFmpeg", set(denied) - everything),
    ("still built", set(denied) & after),
    ("taken along without being named", lost),
]
for problem, names in problems:
    if names:
        print(f"FAIL: {problem}: {' '.join(sorted(names))}")
if any(names for _, names in problems):
    raise SystemExit(1)
print(f"ffmpeg-deny.txt: {len(denied)} components left out, nothing else lost")
PY
