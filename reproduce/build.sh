#!/bin/sh
set -e
cd "$(dirname "$0")/.."
engine=$(command -v podman || command -v docker)
for dir in TMessagesProj/build TMessagesProj/.cxx TMessagesProj_App/build buildSrc/build; do
    if [ -e "$dir" ]; then
        echo "$dir already exists: use a fresh clone" >&2
        exit 1
    fi
done
"$engine" build -t cryptogram-build reproduce
"$engine" run --rm --security-opt label=disable -v "$PWD:/build/cryptogram" cryptogram-build \
    ./gradlew :TMessagesProj_App:assembleAfatRelease -Parm64 --no-build-cache --no-daemon -q "$@"
sha256sum TMessagesProj_App/build/outputs/apk/afat/release/app.apk
