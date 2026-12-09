#!/usr/bin/env bash
set -euo pipefail

repo_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd "$repo_root"

ndk=${ANDROID_NDK_HOME:-}
if [[ -z "$ndk" ]]; then
  echo "Set ANDROID_NDK_HOME to an Android NDK r26d installation." >&2
  exit 1
fi

toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
compiler="$toolchain/x86_64-linux-android28-clang"
strip_tool="$toolchain/llvm-strip"
output=build_tmp/aidroid-tools/aidroid-broker
temporary="${output}.tmp"

if [[ ! -x "$strip_tool" ]]; then
  strip_tool=$(command -v llvm-strip || true)
fi

for tool in "$compiler" "$strip_tool"; do
  [[ -n "$tool" && -x "$tool" ]] || {
    echo "Required build tool is missing: ${tool:-llvm-strip}" >&2
    exit 1
  }
done

mkdir -p "$(dirname -- "$output")"
[[ ! -e "$temporary" ]] || {
  echo "Temporary broker binary already exists: $temporary" >&2
  exit 1
}
trap 'rm -f -- "$temporary"' EXIT

"$compiler" \
  -std=c11 -O2 -Wall -Wextra -Werror \
  -fPIE -pie -Wl,-z,relro -Wl,-z,now -Wl,--no-undefined \
  broker/aidroid-broker.c -o "$temporary"
"$strip_tool" --strip-debug "$temporary"
mv -- "$temporary" "$output"
trap - EXIT

file "$output"
readelf -l "$output" | grep 'Requesting program interpreter'
