#!/usr/bin/env python3
"""Fail when a shipped library imports a symbol a device would not find.

Links each lib*.so of a directory into a throwaway program together with the
libraries it needs, directly or through them (DT_NEEDED): the ones beside it,
or the NDK's stubs of the platform's at minSdk. lld refuses a symbol none of
them defines, which on a device is a failed dlopen. A library that defines the
symbol but is not needed does not help there either, so it is left out.

Usage: check_elf_imports.py <lib dir> <NDK toolchain dir> <abi> [--api <level>]

Adapted from snapetech-org/mpv-build 4f394a24.
"""
import argparse
import re
import subprocess
import tempfile
from pathlib import Path

# abi -> (clang's target prefix, the sysroot's triple)
TARGETS = {
    'armeabi-v7a': ('armv7a-linux-androideabi', 'arm-linux-androideabi'),
    'arm64-v8a': ('aarch64-linux-android', 'aarch64-linux-android'),
    'x86': ('i686-linux-android', 'i686-linux-android'),
    'x86_64': ('x86_64-linux-android', 'x86_64-linux-android'),
}


def check(directory, toolchain, abi, api):
    compiler, triple = TARGETS[abi]
    system = toolchain / 'sysroot/usr/lib' / triple / str(api)
    libraries = {path.name: path for path in sorted(directory.glob('*.so'))}
    if not libraries:
        raise SystemExit(f'{directory}: no libraries')
    if not system.is_dir():
        raise SystemExit(f'{system}: no Android {api} stubs')
    needed = {}
    for name, path in libraries.items():
        dynamic = subprocess.run([toolchain / 'bin/llvm-readelf', '-dW', path],
                                 stdout=subprocess.PIPE, text=True, check=True).stdout
        needed[name] = re.findall(r'\(NEEDED\).*\[([^\]]+)\]', dynamic)

    failed = []
    with tempfile.TemporaryDirectory() as work:
        for name in libraries:
            linked = {}
            pending = [name]
            while pending:
                library = pending.pop()
                if library in linked:
                    continue
                path = libraries.get(library, system / library)
                if not path.is_file():
                    raise SystemExit(f'{abi}/{name} needs {library}, which is neither '
                                     f'shipped nor in Android {api}')
                linked[library] = path
                pending += needed.get(library, [])
            link = subprocess.run(
                [toolchain / 'bin' / f'{compiler}{api}-clang',
                 '-Wl,--no-as-needed,--no-allow-shlib-undefined',
                 '-x', 'c', '-', '-x', 'none', *linked.values(), '-o', Path(work) / 'program'],
                input='int main(void) { return 0; }\n', text=True)
            if link.returncode:
                failed.append(name)
    if failed:
        raise SystemExit(f'{abi}: unresolved imports in {", ".join(failed)}')
    print(f'{abi}: every import of {len(libraries)} libraries resolves at Android {api}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('directory', type=Path)
    parser.add_argument('toolchain', type=Path)
    parser.add_argument('abi', choices=TARGETS)
    # The minSdk include/loadarch.sh and lib/build.gradle.kts build for.
    parser.add_argument('--api', type=int, default=25)
    args = parser.parse_args()
    check(args.directory, args.toolchain, args.abi, args.api)
