#!/usr/bin/env bash
# Compile the auto deinterlacer (filters/f_auto_filters.c, patch 0207) and drive
# deinterlace=ivtc through seeks and timestamp jumps, then run the libavfilter
# graph it builds in the host's ffmpeg over the cadences a DVD mixes: the output
# must end where the input does. decimate alone counts frames, so soft-telecined
# film ran 25% fast against the audio and a lost frame moved it for good. Pass
# a patched mpv tree for offline use.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT
command -v ffmpeg >/dev/null || { echo "ffmpeg is required" >&2; exit 1; }
if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv apple "$source_dir")
fi
E="$root/scripts/extract.py"
filters="$source_dir/filters/f_auto_filters.c"
python3 "$E" type "$filters" "$workdir/ivtc_types.inc" --name deint_priv
python3 "$E" symbol "$filters" "$workdir/ivtc.inc" --fn is_telecine_carrier_rate --return bool
python3 "$E" symbol "$filters" "$workdir/ivtc.inc" --append --fn create_ivtc --return "struct mp_filter *"
python3 "$E" symbol "$filters" "$workdir/ivtc.inc" --append --fn ivtc_pts_jump --return bool
python3 "$E" symbol "$filters" "$workdir/ivtc.inc" --append --fn deint_process --return void
python3 "$E" symbol "$filters" "$workdir/ivtc.inc" --append --fn deint_reset --return void
python3 "$E" symbol "$filters" "$workdir/ivtc.inc" --append --fn mp_deint_ivtc_active --return bool
cc -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare \
    -Wno-missing-field-initializers -Wno-unused-function -I"$workdir" \
    "$root/scripts/test_ivtc_timing.c" -o "$workdir/test" -lm
"$workdir/test"

# Every input is 40 s of slots at 30000/1001 from pts 10 s, as Matroska stores
# it: whole milliseconds. $1 names it, $2 is the slot of input frame N, $3 the
# frame count.
slot=0.0333666667
check() {
    local graph last
    graph="$("$workdir/test" graph 10)"
    last="$(ffmpeg -hide_banner -nostdin -f lavfi \
        -i "testsrc2=r=30000/1001:s=64x64,trim=end_frame=$3" \
        -vf "settb=1/1000000,setpts='round((10+($2)*$slot)*1000)*1000',format=yuv420p,$graph,showinfo" \
        -f null - 2>&1 | sed -n 's/.*pts_time:\([0-9.]*\).*/\1/p' | tail -1)"
    # The last frame out may be the last but one in.
    awk -v name="$1" -v last="${last:-0}" 'BEGIN {
        ok = last > 49.85 && last < 50.1
        printf "%s: last frame at %.3f s%s\n", name, last, ok ? "" : ", expected 50"
        exit !ok }'
}

check "constant 29.97 fps" "N" 1199
check "soft telecine, field repeats" "N*1.25+mod(N\,2)*0.25" 960
check "soft telecine, even spacing" "N*1.25" 960
check "20 lost frames" "N+if(gte(N\,300)\,20\,0)" 1179
