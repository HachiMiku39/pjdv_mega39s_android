#!/bin/sh
set -eu
# Arguments: Android SDK, NDK root, upstream LZ4 1.10.0 lib directory, output.
if [ "$#" -ne 4 ]; then
    echo 'Usage: build-probe.sh SDK NDK LZ4_LIB_DIRECTORY OUTPUT_DIRECTORY' >&2
    exit 2
fi
sdk=$1
ndk=$2
lz4_dir=$3
out=$4
src=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo 'Unsupported NDK host' >&2; exit 2 ;;
esac
python3 - "$lz4_dir" <<'PY'
import hashlib, pathlib, sys
folder = pathlib.Path(sys.argv[1])
for name, expected in {
    "lz4.h": "26b82efc53d1570f3b54eef02e9c4764c1ad374ff03cac04e2ced5ea4d4c552f",
    "lz4.c": "9396f7de527bc8435de9c7569fb7998e56545a84b4f3c2d808c0235c01774539",
    "LICENSE": "8b58c446121a109ccf32edc094bba3010a3d85e4ee3702950db55e4d3e87736c",
}.items():
    if hashlib.sha256((folder/name).read_bytes()).hexdigest() != expected:
        sys.exit(f"Expected upstream LZ4 v1.10.0 lib/{name}")
PY
mkdir -p "$out/classes"
cc="$ndk/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android28-clang"
"$cc" -O2 -Wall -Wextra -Werror -fPIC -shared -fvisibility=hidden -Wl,-z,max-page-size=16384 -I"$lz4_dir" \
    "$src/decode-lz4.c" "$lz4_dir/lz4.c" -o "$out/libexefsprobe.so"
javac --release 8 -d "$out/classes" "$src/ExeFsProbe.java"
"$sdk/build-tools/35.0.0/d8" --min-api 28 --lib "$sdk/platforms/android-35/android.jar" \
    --output "$out/exefsprobe.jar" "$out/classes/org/pjdv/qa/"*.class
cp "$lz4_dir/LICENSE" "$out/LZ4-LICENSE.txt"
