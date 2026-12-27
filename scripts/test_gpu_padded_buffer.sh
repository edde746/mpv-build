#!/usr/bin/env bash
# Compile how vo_gpu makes a plane of a hardware decoder's buffer and where
# dumb mode and the full path sample it (mpv patch 0162), without a GPU: a
# buffer larger than its picture must be sampled where one of the picture's
# size is. Pass an already-patched android mpv tree for offline use; otherwise
# fetch and patch the pinned source.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source_dir="${1:-}"
workdir="$(mktemp -d)"
trap 'rm -rf "$workdir"' EXIT

if [[ -z "$source_dir" ]]; then
    source_dir="$workdir/source"
    (cd "$root" && python3 scripts/patches.py fetch-pinned mpv android "$source_dir")
fi

E="$root/scripts/extract.py"
gpu="$source_dir/video/out/gpu"
python3 "$E" type "$gpu/utils.h" "$workdir/types.inc" --name gl_transform
python3 "$E" range "$gpu/utils.h" "$workdir/types.inc" --append \
    --first 'static const struct gl_transform identity_trans' --last 'void gl_transform_ortho('
python3 "$E" symbol "$gpu/utils.h" "$workdir/types.inc" --append --fn gl_transform_vec
python3 "$E" range "$gpu/utils.c" "$workdir/types.inc" --append \
    --first 'void gl_transform_trans(' --last 'void gl_transform_ortho_fbo('
python3 "$E" type "$gpu/video.c" "$workdir/types.inc" --append \
    --name texplane --name video_image --name plane_type --name image
python3 "$E" define "$gpu/video.c" "$workdir/functions.inc" --name EMULATED16_UNPACK
python3 "$E" symbol "$gpu/video.c" "$workdir/functions.inc" --append \
    --fn merge_plane_types --fn get_transform --fn pass_get_images --fn image_is_padded --fn copy_image \
    --fn compute_src_transform --fn chroma_realign --fn pass_render_frame_dumb
python3 "$E" range "$gpu/video.c" "$workdir/map.inc" \
    --first 'struct ra_tex **tex = p->hwdec_mapper->tex;' --last 'MP_FATAL(p, "Mapping hardware decoded surface failed.'

# mpv itself builds without -Wpointer-sign and -Wsign-compare.
cc -std=gnu11 -Wall -Wextra -Werror -Wno-unused-parameter -Wno-missing-field-initializers -Wno-unused-function -Wno-sign-compare -Wno-pointer-sign \
    -fsanitize=address,undefined -I"$workdir" "$root/scripts/test_gpu_padded_buffer.c" -o "$workdir/test" -lm
"$workdir/test"
