#!/usr/bin/env bash
# Run from Oime checkout with Linux x86_64 Android NDK, CMake >=3.25, Ninja and Python3.
set -euo pipefail
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to NDK 29.0.14206865}"
toolchain=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake
[[ -f $toolchain ]] || exit 2
root=$PWD
work=$(mktemp -d)
echo "Independent build: $work"
git clone --no-checkout --filter=blob:none https://github.com/ximeiorg/Xime.git "$work/xime"
cd "$work/xime"
git checkout --detach b282fdd1f6ffb201e382caf8ed2dd140f5dd01c9
git submodule update --init --recursive -- app/src/main/jni
src=$PWD/app/src/main/jni
[[ $(git -C "$src/librime" rev-parse HEAD) == de4700e9f6b75b109910613df907965e3cbe0567 ]]
# Isolate rime_jni; skip Xime speech/ONNX targets.
sed -i '/^add_subdirectory(librime_jni)$/q' "$src/CMakeLists.txt"
for abi in arm64-v8a armeabi-v7a; do
 out=$work/$abi
 cmake -S "$src" -B "$out" -G Ninja -DCMAKE_TOOLCHAIN_FILE="$toolchain" -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-23 -DCMAKE_BUILD_TYPE=Release
 cmake --build "$out" --target rime_jni -j2
 so=$(find "$out" -name librime_jni.so -print -quit)
 python3 "$root/tools/rime/check.py" "$root/app/src/main/java/com/kingzcheung/xime/rime/RimeEngine.kt" "$so"
done
