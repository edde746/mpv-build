#!/usr/bin/env bash
set -euo pipefail

# Fails when a shared library calls into the C++ runtime without depending on
# it. A call the link bound to libstdc++ is undefined in the library with the
# symbol's GLIBCXX_ or CXXABI_ version, and the link recorded libstdc++.so.6
# as needed. One it never bound (a C link of C++ objects, with undefined
# symbols allowed, as mpv's meson allows them) stays undefined with no version
# and nothing that would load libstdc++. Such a library links and loads, and
# the dynamic linker fails at its first call with "symbol lookup error", which
# ends any process that has not loaded libstdc++ for its own reasons, a JVM
# for one. libmpv.so shipped that way once: libplacebo's std::from_chars and
# std::to_chars, reached through glsl-shaders.
#
# The names checked are the ones only the C++ runtime defines: the std
# namespace and its abbreviations (std::allocator, std::string and the
# streams), their typeinfo and vtables, the __cxxabiv1 classes, operator
# new/delete, and the __cxa_ and __gxx_ entry points. glibc's own
# __cxa_atexit and __cxa_finalize are versioned, so they pass.
#
# Usage: check-cxx-runtime.sh <shared library>...
# Needs nm from binutils (2.35 or later, which prints the version of an
# undefined dynamic symbol).

if [ "$#" -eq 0 ]; then
  echo "usage: $0 <shared library>..." >&2
  exit 2
fi

status=0
for library in "$@"; do
  # nm --undefined-only prints "U name" (or "w name" for a weak reference,
  # which resolves to null instead of failing); a bound one is name@VERSION.
  unbound="$(LC_ALL=C nm -D --undefined-only "$library" | awk '
    $1 == "U" && $2 !~ /@/ &&
      $2 ~ /^(_ZN?K?S[tabsiod]|_ZT[ISV]N?K?S[tabsiod]|_ZT[ISV]N10__cxxabiv1|_Z(nw|na|dl|da)|__cxa_|__gxx_)/ {
      print $2
    }')"
  if [ -n "$unbound" ]; then
    echo "$library calls into the C++ runtime with no libstdc++.so.6 to" \
      "resolve the calls; these were never bound at link time:" >&2
    sed 's/^/  /' <<<"$unbound" >&2
    status=1
  fi
done
exit "$status"
