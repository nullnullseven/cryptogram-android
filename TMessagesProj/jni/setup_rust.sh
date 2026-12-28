#!/usr/bin/env bash
set -Eeuo pipefail

TOOLCHAIN="${1:?usage: setup_rust.sh <toolchain-version>}"

export RUSTUP_HOME="${RUSTUP_HOME:-/var/tmp/cryptogram-rustup}"
export CARGO_HOME="${CARGO_HOME:-/var/tmp/cryptogram-cargo}"
export PATH="$CARGO_HOME/bin:$PATH"

TARGETS="aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android"

RUSTUP="$(command -v rustup || echo "$CARGO_HOME/bin/rustup")"
if [ ! -x "$RUSTUP" ]; then
    curl -sSf https://sh.rustup.rs \
        | sh -s -- -y --no-modify-path --profile minimal \
                   --default-toolchain "$TOOLCHAIN"
fi

"$RUSTUP" toolchain list | grep -q "^${TOOLCHAIN}-" \
    || "$RUSTUP" toolchain install "$TOOLCHAIN" --profile minimal

installed="$("$RUSTUP" target list --toolchain "$TOOLCHAIN" --installed)"
missing=""
for t in $TARGETS; do
    printf '%s\n' "$installed" | grep -qx "$t" || missing="$missing $t"
done
[ -z "$missing" ] || "$RUSTUP" target add --toolchain "$TOOLCHAIN" $missing

echo "rust $TOOLCHAIN ready in $RUSTUP_HOME (targets:$TARGETS)"
