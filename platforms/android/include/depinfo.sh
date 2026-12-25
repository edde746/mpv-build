# Per-component build table for the android build, sourced by build.sh
# (dep_/recipe_), download.sh (components) and the scripts/*.sh drivers
# (args_/pc_libs_).
#
# Versions live in the repo-root versions.json (override-aware for the android
# group); this file says what depends on what, which driver builds a component
# and with what flags. Component names are the canonical versions.json names,
# which are also the deps/<name> directories.
#
#   components     every component, in the order download.sh fetches them
#   dep_<name>     components that have to be built before this one
#   recipe_<name>  the scripts/<recipe>.sh that builds it, called as
#                  <recipe>.sh <build|clean> <name>
#   args_<name>    the extra flags that driver takes, unsplit
#   pc_libs_<name> what meson.sh appends to the component's pkg-config Libs: line
#
# A <name> with a dash is spelled with an underscore (bash variable names), so
# only the libmpv-android pseudo-target differs; it is the published artifact,
# not a component, and is neither fetched nor built by a driver.

# Print a table entry; empty when the component has none. The readers go
# through this because a name built at run time cannot be expanded otherwise
# (the macOS /bin/bash is 3.2, whose indirect expansion does not see a local).
table () {
	eval "printf '%s' \"\${${1//-/_}-}\""
}

components="openssl dav1d libdovi libxml2 ffmpeg freetype fribidi harfbuzz libunibreak libass lua libplacebo libiconv uchardet mpv"

dep_ffmpeg="openssl dav1d libdovi libxml2"
dep_libass="freetype fribidi harfbuzz libunibreak"
dep_mpv="ffmpeg libass lua libplacebo libiconv uchardet"
dep_libmpv_android="mpv"

recipe_openssl=openssl
recipe_dav1d=meson
recipe_libdovi=libdovi
recipe_libxml2=meson
recipe_ffmpeg=ffmpeg
recipe_freetype=meson
recipe_fribidi=meson
recipe_harfbuzz=meson
recipe_libunibreak=configure
recipe_libass=configure
recipe_lua=lua
recipe_libplacebo=meson
recipe_libiconv=configure
recipe_uchardet=cmake
recipe_mpv=meson

args_dav1d="-Denable_tests=false -Db_lto=true -Dstack_alignment=16"
# The parser and the tree, which is all FFmpeg's DASH demuxer uses. Threads:
# several players read manifests at once.
args_libxml2="-Dminimum=true -Dthreads=enabled"
# HarfBuzz is built after FreeType; auto would have the autohinter dlopen it.
args_freetype="-Dharfbuzz=disabled"
args_fribidi="-Dtests=false -Ddocs=false"
args_harfbuzz="-Dtests=disabled -Ddocs=disabled"
args_libplacebo="-Dvulkan=disabled -Ddemos=false"
# The DOS code pages (IBM852, IBM855, CP737), which uchardet detects, are extra.
args_libiconv="--disable-nls --enable-extra-encodings"
args_uchardet="-DBUILD_BINARY=OFF -DBUILD_SHARED_LIBS=OFF"
# No build date: mpv would stamp __DATE__/__TIME__ into libmpv.so, and a
# rebuild of a published content key has to reproduce its bytes (keys.py
# publish-assets checks). The linux driver passes the same flag. HTTP goes
# through FFmpeg on every platform, never mpv's libcurl backend. b_lundef: mpv
# turns it off, and libmpv.so then links with a symbol nothing defines, which
# only dlopen on a device refuses. iconv and uchardet: without them a text
# subtitle that isn't UTF-8 (Windows-1251, Windows-1256) shows as Latin-1.
args_mpv="--default-library shared -Db_lundef=true -Diconv=enabled -Duchardet=enabled -Dlua=enabled -Dlibmpv=true -Dcplayer=false -Dmanpage-build=disabled -Dbuild-date=false -Dlibcurl=disabled -Dsubrandr=disabled"

# --enable-pthreads: configure fails when it finds no threads, instead of
# building a libass that renders on one.
args_libass="--enable-libunibreak --disable-require-system-font-provider --enable-pthreads"

# What to append to the component's pkg-config Libs: line after install.
pc_libs_libplacebo="-lc++"
