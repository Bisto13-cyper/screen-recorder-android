#!/usr/bin/env bash
# Build rust/recorder-core for all Android ABIs and copy the .so files into
# app/src/main/jniLibs/<abi>/librecorder_core.so (gitignored binaries).
#
# Requirements: cargo + Android targets (aarch64-linux-android,
# armv7-linux-androideabi, x86_64-linux-android) and an Android NDK.
# If ~/workspace/.toolchains/env.sh exists it is sourced automatically;
# otherwise set ANDROID_NDK_HOME (or NDK_HOME) and put cargo on PATH.
# Override the NDK API level with API_LEVEL (default 26).
set -euo pipefail

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
API_LEVEL="${API_LEVEL:-26}"

if [ -f "$HOME/workspace/.toolchains/env.sh" ]; then
  # shellcheck disable=SC1091
  . "$HOME/workspace/.toolchains/env.sh"
fi

NDK="${ANDROID_NDK_HOME:-${NDK_HOME:-}}"
if [ -z "$NDK" ] && [ -n "${ANDROID_HOME:-}" ]; then
  # Pick the newest installed NDK under $ANDROID_HOME/ndk/
  NDK="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -n1 || true)"
fi
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "error: Android NDK not found. Set ANDROID_NDK_HOME or run scripts/bootstrap.sh" >&2
  exit 1
fi
command -v cargo >/dev/null 2>&1 || { echo "error: cargo not on PATH (install Rust via rustup)" >&2; exit 1; }

HOST_TAG="linux-x86_64"
case "$(uname -s)" in
  Darwin) HOST_TAG="darwin-x86_64" ;;
  Linux)  HOST_TAG="linux-x86_64" ;;
  *) echo "error: unsupported host $(uname -s)" >&2; exit 1 ;;
esac
LLVM_BIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
[ -d "$LLVM_BIN" ] || { echo "error: NDK LLVM toolchain not found at $LLVM_BIN" >&2; exit 1; }

# Keep memory use modest on small machines.
export CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-2}"

build_abi() {
  local target="$1" abi="$2" clang_prefix="$3"
  local linker="$LLVM_BIN/${clang_prefix}${API_LEVEL}-clang"
  [ -x "$linker" ] || { echo "error: linker not found: $linker" >&2; exit 1; }
  local upper
  upper="$(echo "$target" | tr 'a-z-' 'A-Z_')"
  echo "==> $abi ($target) via $(basename "$linker")"
  env \
    "CARGO_TARGET_${upper}_LINKER=$linker" \
    "CC_${target}=$linker" \
    "AR_${target}=$LLVM_BIN/llvm-ar" \
    "RANLIB_${target}=$LLVM_BIN/llvm-ranlib" \
    cargo build --release --manifest-path "$REPO_DIR/rust/recorder-core/Cargo.toml" --target "$target"
  local src="$REPO_DIR/rust/recorder-core/target/$target/release/librecorder_core.so"
  local dest_dir="$REPO_DIR/app/src/main/jniLibs/$abi"
  mkdir -p "$dest_dir"
  cp "$src" "$dest_dir/librecorder_core.so"
  ls -lh "$dest_dir/librecorder_core.so"
}

build_abi aarch64-linux-android   arm64-v8a   aarch64-linux-android
build_abi armv7-linux-androideabi armeabi-v7a armv7a-linux-androideabi
build_abi x86_64-linux-android    x86_64      x86_64-linux-android

echo "Done. Native libraries:"
find "$REPO_DIR/app/src/main/jniLibs" -name 'librecorder_core.so' -exec ls -lh {} \;
