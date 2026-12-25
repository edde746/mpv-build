#!/usr/bin/env bash
# Shared CMake recipe, through the NDK's own toolchain file: uchardet, which has
# no other build system. The flags depinfo.sh holds are all a component adds.
#
# Usage: cmake.sh <build|clean> <component>   (run from deps/<component>)
set -euo pipefail

action=$1
component=${2:?usage: cmake.sh <build|clean> <component>}
. ../../include/depinfo.sh
. ../../include/path.sh

build=_build$ndk_suffix

case "$action" in
	clean)
		rm -rf "$build"
		exit 0
		;;
	build) ;;
	*) exit 255 ;;
esac

# loadarch's API level, as the compiler's name ends in it.
api=${CC%-clang}
api=${api##*[a-z]}

unset CC CXX # the toolchain file sets them

# -gline-tables-only after the toolchain's -g: source lines for crash frames, as
# loadarch.sh's crossfile has them for the meson components.
cmake -S . -B "$build" -G Ninja \
	-DCMAKE_TOOLCHAIN_FILE="$sdk_root/ndk/$v_ndk/build/cmake/android.toolchain.cmake" \
	-DANDROID_ABI="$prefix_name" -DANDROID_PLATFORM="android-$api" -DANDROID_STL=c++_shared \
	-DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=/usr -DCMAKE_INSTALL_LIBDIR=lib \
	-DCMAKE_C_FLAGS=-gline-tables-only -DCMAKE_CXX_FLAGS=-gline-tables-only \
	$(table "args_$component")
ninja -C "$build" -j$cores
DESTDIR="$prefix_dir" ninja -C "$build" install
