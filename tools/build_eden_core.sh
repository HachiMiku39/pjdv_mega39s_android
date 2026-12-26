#!/bin/sh
# Build the Android arm64 core and its native Android adapter from the pinned upstream source.
set -eu
if [ "$#" -lt 2 ] || [ "$#" -gt 3 ]; then
    echo "Usage: sh tools/build_eden_core.sh EDEN_SOURCE OUTPUT_DIRECTORY [JOBS]" >&2
    exit 2
fi
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
source_dir=$(cd "$1" && pwd -P)
mkdir -p "$2"
output_dir=$(cd "$2" && pwd -P)
jobs=${3:-6}
case "$jobs" in ''|*[!0-9]*|0) echo "JOBS must be a positive integer" >&2; exit 2;; esac
expected=58c1e20ee58efa3900ba616207d460886214480b
actual=$(git -C "$source_dir" rev-parse HEAD)
if [ "$actual" != "$expected" ]; then
    echo "Expected Eden v0.2.1 source revision $expected, found $actual" >&2
    exit 1
fi
android_ndk="$ANDROID_HOME/ndk/28.2.13676358"
cmake_dir="$ANDROID_HOME/cmake/3.22.1/bin"
script_dir=$(cd "$(dirname "$0")" && pwd -P)
python3 "$script_dir/eden/prepare_source.py" "$source_dir"
python3 "$script_dir/eden/prepare_autoplay.py" "$source_dir"
python3 "$script_dir/eden/prepare_display.py" "$source_dir"
python3 "$script_dir/eden/prepare_scores.py" "$source_dir" "$android_ndk"
shader_compiler=${GLSLANGVALIDATOR:-$(command -v glslangValidator || true)}
if [ ! -x "$shader_compiler" ]; then
    echo "Set GLSLANGVALIDATOR to a host glslangValidator executable" >&2
    exit 1
fi
"$cmake_dir/cmake" -S "$source_dir" -B "$output_dir" -G Ninja \
    "-DGLSLANGVALIDATOR=$shader_compiler" \
    "-DCMAKE_MAKE_PROGRAM=$cmake_dir/ninja" "-DCMAKE_TOOLCHAIN_FILE=$android_ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_ARM_NEON=ON \
    -DCMAKE_BUILD_TYPE=Release -DENABLE_QT=OFF -DENABLE_WEB_SERVICE=ON \
    -DYUZU_USE_CPM=ON -DCPMUTIL_FORCE_BUNDLED=ON -DYUZU_USE_BUNDLED_FFMPEG=ON \
    -DBUILD_TESTING=OFF -DYUZU_TESTS=OFF -DDYNARMIC_TESTS=OFF -DENABLE_UPDATE_CHECKER=OFF
"$cmake_dir/cmake" --build "$output_dir" --target yuzu-android --parallel "$jobs"
python3 "$script_dir/eden/stage_core.py" "$output_dir" "$android_ndk" \
    "$script_dir/../app/build/eden-core/jniLibs/arm64-v8a"
