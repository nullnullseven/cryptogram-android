#!/bin/bash
set -e

MESON=third_party/dav1d/include/meson.build

grep -q "'/nonexistent'" "$MESON" && exit

sed -i "s|join_paths(dav1d_src_root, '\.git')|'/nonexistent'|" "$MESON"

grep -q "'/nonexistent'" "$MESON" || { echo "dav1d: vcs_tag patch did not apply" >&2; exit 1; }

echo "dav1d: deterministic DAV1D_VERSION patch applied"
