#!/usr/bin/env python3
"""Checks the Kotlin engine's copy of mpv's built-in profiles against the pinned mpv.

`MpvUserConfig`'s BUILTIN_PROFILES lists the options each of mpv's built-in profiles
(`etc/builtin.conf`) sets, so that a `profile=` line naming one that sets a reserved
option is left out of the user's mpv.conf. This script rebuilds that table from every
platform group's mpv as versions.json pins it, with the group's patch series applied
to `etc/builtin.conf`, takes the union over the groups, and fails when the Kotlin
table differs or its comment doesn't name each pinned commit. Run it from the
repository root after moving the mpv pin or its series; the Libraries workflow runs it.

    scripts/builtin_profiles.py

Only `etc/builtin.conf` is fetched, one small file per pin, and only the patches that
touch it are applied (`git apply --include`).
"""

import json
import re
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import patches  # noqa: E402

COMPONENT = "mpv"
BUILTIN = "etc/builtin.conf"
KOTLIN = Path("kotlin/mpv-engine-core/src/commonMain/kotlin/dev/edde746/mpv/engine/MpvUserConfig.kt")
# A profile's own settings, not options it sets.
PROFILE_KEYS = {"profile", "profile-desc", "profile-cond", "profile-restore"}


def fetch(url, commit):
    match = re.fullmatch(r"https://github\.com/([^/]+)/([^/]+?)(?:\.git)?/?", url)
    if not match:
        patches.fail(f"{url}: not a GitHub repository; can't fetch {BUILTIN} alone")
    raw = f"https://raw.githubusercontent.com/{match[1]}/{match[2]}/{commit}/{BUILTIN}"
    for attempt in range(1, 4):
        try:
            with urllib.request.urlopen(raw, timeout=30) as response:
                return response.read()
        except OSError as error:
            if attempt == 3:
                patches.fail(f"{raw}: {error}")
            time.sleep(attempt)


def builtin_conf(platform, cache):
    """The group's etc/builtin.conf text: its pin's, with its series' hunks to it applied."""
    pins = patches.component_pins(COMPONENT, platform)
    if pins.get("kind") != "git" or not pins.get("commit"):
        patches.fail(f"{patches.VERSIONS_PATH}: {COMPONENT} on {platform} pins no git commit")
    commit = pins["commit"]
    if commit not in cache:
        cache[commit] = fetch(pins["url"], commit)
    with tempfile.TemporaryDirectory() as work:
        target = Path(work) / BUILTIN
        target.parent.mkdir(parents=True)
        target.write_bytes(cache[commit])
        for name in patches.resolve(COMPONENT, platform):
            patch = (patches.PATCHES_DIR / COMPONENT / "pool" / name).resolve()
            if BUILTIN not in patch.read_text(encoding="utf-8", errors="replace"):
                continue
            result = subprocess.run(
                ["git", "apply", f"--include={BUILTIN}", str(patch)], cwd=work, capture_output=True, text=True
            )
            if result.returncode != 0:
                patches.fail(f"{name} doesn't apply to {platform}'s {BUILTIN}: {result.stderr.strip()}")
        return commit, target.read_text(encoding="utf-8")


def profiles(text):
    """Each profile's options as mpv applies it: its own, then those of the profiles it names."""
    own, refs, section = {}, {}, None
    for raw in text.splitlines():
        line = raw.split("#", 1)[0].strip()
        if not line:
            continue
        if line.startswith("["):
            section = line[1:line.index("]")]
            own.setdefault(section, [])
            refs.setdefault(section, [])
            continue
        name = re.match(r"(?:--)?([A-Za-z0-9_-]+)", line)[1]
        if section is None:
            patches.fail(f"{BUILTIN}: {name} outside a profile")
        if name == "profile":
            refs[section] += [p.strip() for p in line.split("=", 1)[1].split(",")]
        elif name not in PROFILE_KEYS and name not in own[section]:
            own[section].append(name)

    def resolved(profile, seen=()):
        if profile in seen:
            patches.fail(f"{BUILTIN}: profile {profile} applies itself")
        names = set(own[profile])
        for ref in refs[profile]:
            names |= resolved(ref, seen + (profile,))
        return names

    return {profile: resolved(profile) for profile in own}


def kotlin_table(source):
    body = re.search(r"BUILTIN_PROFILES: Map<String, List<String>> = mapOf\((.*?)\n        \)\n", source, re.S)
    if not body:
        patches.fail(f"{KOTLIN}: no BUILTIN_PROFILES = mapOf(…) to read")
    table = {}
    for profile, names in re.findall(r'"([^"]+)" to listOf\(([^)]*)\)', body[1]):
        table[profile] = set(re.findall(r'"([^"]+)"', names))
    return table


def main():
    if not patches.VERSIONS_PATH.is_file():
        patches.fail("run from the repository root")

    platforms = json.loads(patches.VERSIONS_PATH.read_text(encoding="utf-8"))["components"][COMPONENT]["platforms"]
    cache, expected, commits = {}, {}, set()
    for platform in platforms:
        commit, text = builtin_conf(platform, cache)
        commits.add(commit)
        for profile, names in profiles(text).items():
            expected.setdefault(profile, set()).update(names)
        print(f"{platform}: {BUILTIN} at {commit}")

    source = KOTLIN.read_text(encoding="utf-8")
    actual = kotlin_table(source)
    problems = [f"its comment doesn't name the pinned commit {c}" for c in sorted(commits) if c not in source]
    for profile in sorted(expected.keys() | actual.keys()):
        want, have = expected.get(profile), actual.get(profile)
        if want is None:
            problems.append(f"{profile}: no built-in profile of that name")
        elif have is None:
            problems.append(f"{profile}: missing; mpv's sets {sorted(want)}")
        elif want != have:
            missing, extra = sorted(want - have), sorted(have - want)
            problems.append(f"{profile}: missing {missing}, not in mpv's {extra}")
    if problems:
        for problem in problems:
            print(f"error: {KOTLIN} BUILTIN_PROFILES: {problem}", file=sys.stderr)
        return 1
    print(f"{KOTLIN} BUILTIN_PROFILES matches the pinned mpv's {len(expected)} built-in profiles")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
