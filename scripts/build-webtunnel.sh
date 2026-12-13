#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2024-2026 Ubaid ur Rehman and OnionRoute Lite contributors

# ══════════════════════════════════════════════════════════════
# Build webtunnel-client for Android (multi-ABI)
# ══════════════════════════════════════════════════════════════
# Builds the WebTunnel pluggable transport CLIENT from the Tor
# Project's webtunnel repository:
#   https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/webtunnel
#
# WebTunnel is a pluggable transport that disguises Tor traffic as
# regular HTTPS traffic to evade deep packet inspection. Tor REQUIRES
# a ClientTransportPlugin binary for it — bridge lines alone do NOT
# work (bootstrap stalls at PT_MISSING).
set -euo pipefail

ABI="${1:-armeabi-v7a}"
NDK_PATH="${2:-${ANDROID_NDK_HOME:-/opt/android-ndk}}"
OUTPUT_DIR="${3:-./app/src/main/jniLibs/${ABI}}"

# Resolve OUTPUT_DIR and NDK_PATH to absolute paths BEFORE any `cd` below
# (same pattern as build-tun2socks.sh), so a relative OUTPUT_DIR cannot
# silently resolve against the per-ABI build directory after `cd`.
mkdir -p "${OUTPUT_DIR}"
OUTPUT_DIR="$(cd "${OUTPUT_DIR}" && pwd)"
if [ -d "${NDK_PATH}" ]; then
    NDK_PATH="$(cd "${NDK_PATH}" && pwd)"
fi
# v0.0.7 is the first release whose module tree exposes the client under
# main/client. Pinned explicitly for reproducible builds.
WEBTUNNEL_VERSION="v0.0.7"

API=23
TOOLCHAIN="${NDK_PATH}/toolchains/llvm/prebuilt/linux-x86_64"

case "${ABI}" in
    armeabi-v7a) GOARCH="arm"; GOARM="7"; NDK_CC="${TOOLCHAIN}/bin/armv7a-linux-androideabi${API}-clang"; ABI_CFLAGS="-Os -fPIE -march=armv7-a -mfloat-abi=softfp -mfpu=vfpv3-d16 -fstack-protector-strong -ffile-prefix-map=${NDK_PATH}=."; ABI_LDFLAGS="-Os -fPIE -march=armv7-a -Wl,-z,relro -Wl,-z,now -Wl,--build-id=none" ;;
    arm64-v8a)   GOARCH="arm64"; GOARM=""; NDK_CC="${TOOLCHAIN}/bin/aarch64-linux-android${API}-clang"; ABI_CFLAGS="-Os -fPIE -march=armv8-a -fstack-protector-strong -ffile-prefix-map=${NDK_PATH}=."; ABI_LDFLAGS="-Os -fPIE -march=armv8-a -Wl,-z,relro -Wl,-z,now -Wl,--build-id=none" ;;
    x86)         GOARCH="386";  GOARM=""; NDK_CC="${TOOLCHAIN}/bin/i686-linux-android${API}-clang"; ABI_CFLAGS="-Os -fPIE -march=i686 -fstack-protector-strong -ffile-prefix-map=${NDK_PATH}=."; ABI_LDFLAGS="-Os -fPIE -march=i686 -Wl,-z,relro -Wl,-z,now -Wl,--build-id=none" ;;
    x86_64)      GOARCH="amd64"; GOARM=""; NDK_CC="${TOOLCHAIN}/bin/x86_64-linux-android${API}-clang"; ABI_CFLAGS="-Os -fPIE -march=x86-64 -fstack-protector-strong -ffile-prefix-map=${NDK_PATH}=."; ABI_LDFLAGS="-Os -fPIE -march=x86-64 -Wl,-z,relro -Wl,-z,now -Wl,--build-id=none" ;;
    *) echo "ERROR: Unsupported ABI '${ABI}'"; exit 1 ;;
esac

echo "════════════════════════════════════════════"
echo " Building webtunnel-client ${WEBTUNNEL_VERSION} for Android ${ABI} "
echo "════════════════════════════════════════════"

[ ! -d "${TOOLCHAIN}" ] && echo "ERROR: NDK toolchain not found" && exit 1
[ ! -f "${NDK_CC}" ] && echo "ERROR: Compiler not found: ${NDK_CC}" && exit 1

export GOOS=android
export GOARCH="${GOARCH}"
[ -n "${GOARM}" ] && export GOARM="${GOARM}"
export CGO_ENABLED=1
export CC="${NDK_CC}"
export CGO_CFLAGS="${ABI_CFLAGS}"
export CGO_LDFLAGS="${ABI_LDFLAGS}"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="${SCRIPT_DIR}/../build-native/webtunnel/${ABI}"
mkdir -p "${BUILD_DIR}"
cd "${BUILD_DIR}"

# Same strategy as build-obfs4.sh:
#   go mod init → go get <package>@<version> (resolves transitive deps
#   into go.sum) → go build <package>.
#
# PACKAGE PATH: the client lives under main/client, NOT client/ or
# cmd/client/. Verified against the v0.0.7 module tree:
#   main/client/main.go     ← the webtunnel client (package main)
#   main/server/main.go     ← the relay-side server
#   webtunnel.go            ← root library package
# Pointing this at ".../webtunnel/client" fails with "does not contain
# package", which build-all.sh then swallows as a WARNING.
WEBTUNNEL_PKG="gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/webtunnel/main/client"

echo "Downloading webtunnel ${WEBTUNNEL_VERSION} for ${ABI}..."
if [ ! -f go.mod ]; then
    go mod init onionroute-build/webtunnel
fi

# Fail loudly instead of silently falling back to @latest. A floating
# @latest would break F-Droid's reproducible-build requirement, because
# two builds of the same commit could resolve to different sources.
if ! go get "${WEBTUNNEL_PKG}@${WEBTUNNEL_VERSION}"; then
    echo "ERROR: webtunnel ${WEBTUNNEL_VERSION} not resolvable at ${WEBTUNNEL_PKG}."
    echo "       Refusing to fall back to @latest: that would break reproducible builds."
    echo "       Bump WEBTUNNEL_VERSION in this script once the upstream tag exists."
    exit 1
fi

echo "Building webtunnel-client for ${ABI}..."
go build -trimpath -buildvcs=false -ldflags="-s -w -buildid= -extldflags '-pie'" \
    -o webtunnel-client "${WEBTUNNEL_PKG}"

mkdir -p "${OUTPUT_DIR}"
cp webtunnel-client "${OUTPUT_DIR}/libwebtunnel.so"

echo "Built: ${OUTPUT_DIR}/libwebtunnel.so"
ls -lh "${OUTPUT_DIR}/libwebtunnel.so"
echo "webtunnel-client build complete for ${ABI}!"
