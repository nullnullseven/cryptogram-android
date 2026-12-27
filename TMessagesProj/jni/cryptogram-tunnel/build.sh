#!/bin/bash
# Builds src/main/jniLibs/arm64-v8a/libcryptogramtunnel.so. Needs Go and the Android NDK (r27 or newer).
# The versions and checksums of everything used are in go.mod and go.sum.
set -e
cd "$(dirname "$0")"
NDK=${NDK:-$(ls -d ~/Android/Sdk/ndk/* | sort -V | tail -1)}
OUT=../../src/main/jniLibs/arm64-v8a
mkdir -p $OUT
CC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android23-clang \
CGO_ENABLED=1 GOOS=android GOARCH=arm64 GOFLAGS=-mod=readonly \
go build -buildmode=c-shared -trimpath -buildvcs=false -ldflags='-s -w -buildid= -extldflags=-Wl,-z,max-page-size=16384,-soname,libcryptogramtunnel.so' -o $OUT/libcryptogramtunnel.so .
rm -f $OUT/libcryptogramtunnel.h
