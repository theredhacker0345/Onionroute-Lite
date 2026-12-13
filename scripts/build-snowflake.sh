#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2024-2026 Ubaid ur Rehman and OnionRoute Lite contributors

# ══════════════════════════════════════════════════════════════
# Build Snowflake Client & Proxy for Android (multi-ABI)
# ══════════════════════════════════════════════════════════════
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
SNOWFLAKE_VERSION="2.10.1"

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
echo " Building Snowflake ${SNOWFLAKE_VERSION} for Android ${ABI} "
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
BUILD_DIR="${SCRIPT_DIR}/../build-native/snowflake/${ABI}"
mkdir -p "${BUILD_DIR}"
cd "${BUILD_DIR}"

# ── Build strategy ───────────────────────────────────────────
# Same approach as obfs4: go mod init → go get <package> (which
# resolves all transitive deps into go.sum) → go build <package>
# WITHOUT go mod tidy (which would prune unused deps).
#
# IMPORTANT: Module path does NOT have .git suffix:
#   gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/snowflake/v2

SF_MODULE="gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/snowflake/v2"

echo "Downloading Snowflake v${SNOWFLAKE_VERSION} for ${ABI}..."
# `go mod init` FAILS if go.mod already exists, and the build aborts on
# a non-zero status. That makes the script non-idempotent: any re-run
# over a dirty tree (an interrupted build, a partial clone, or simply
# building a second ABI into the same per-ABI dir) fails here and the
# component is reported MISSING even though nothing is actually wrong.
# Guard it so re-running is always safe.
if [ ! -f go.mod ]; then
    go mod init onionroute-build/snowflake
fi

# go get the specific packages so all transitive deps are resolved.
go get "${SF_MODULE}/client@v${SNOWFLAKE_VERSION}"
go get "${SF_MODULE}/proxy@v${SNOWFLAKE_VERSION}"

# ── Build 1: Snowflake Client ────────────────────────────────
echo "Building Snowflake client for ${ABI}..."
go build -trimpath -buildvcs=false -ldflags="-s -w -buildid= -extldflags '-pie'" \
    -o snowflake-client \
    "${SF_MODULE}/client"

# ── Build 2: Snowflake Proxy (Kindness Mode) ────────────────
echo "Building Snowflake proxy for ${ABI}..."
go build -trimpath -buildvcs=false -ldflags="-s -w -buildid= -extldflags '-pie'" \
    -o snowflake-proxy \
    "${SF_MODULE}/proxy"

# ── Copy ─────────────────────────────────────────────────────
mkdir -p "${OUTPUT_DIR}"
cp snowflake-client "${OUTPUT_DIR}/libsnowflake.so"
cp snowflake-proxy "${OUTPUT_DIR}/libsnowflake-proxy.so"

echo "Built: ${OUTPUT_DIR}/libsnowflake.so"
ls -lh "${OUTPUT_DIR}/libsnowflake.so"
echo "Built: ${OUTPUT_DIR}/libsnowflake-proxy.so"
ls -lh "${OUTPUT_DIR}/libsnowflake-proxy.so"
echo "Snowflake client + proxy build complete for ${ABI}!"
