#!/usr/bin/env bash
set -euo pipefail
root=$PWD
ndk=$1
work=$root/app/build/native119
mkdir -p "$work"
cd "$work"
fetch(){
  local dir=$1 repo=$2 rev=$3
  if [[ ! -e "$dir/.oime-$rev" ]]; then
    mkdir -p "$dir"
    curl -fsSL --retry 4 "https://codeload.github.com/$repo/tar.gz/$rev" | tar xz --strip-components=1 -C "$dir"
    touch "$dir/.oime-$rev"
  fi
}
src=$work/xime/app/src/main/jni
fetch xime ximeiorg/Xime b282fdd1f6ffb201e382caf8ed2dd140f5dd01c9
cd "$src"
fetch librime rime/librime 4e056fe1ee3bf55b92c53835f661919c499e98c2
fetch librime/plugins/js WhiredPlanck/librime-js-plugin b62c8252af5bd59c3345ca1f62436cc26cbad468
fetch librime/plugins/js/deps/quickjs-ng quickjs-ng/quickjs 1be9d97be830a174ac53ff64fa3d819d264c62df
fetch librime/deps/leveldb google/leveldb bb74ef739973a70ca9f0d90788a1da89b788c0ad
fetch librime/deps/marisa-trie s-yata/marisa-trie 3e87d53b78e15f2f43783d5e376561a8c9722051
fetch librime/deps/opencc BYVoid/OpenCC 025f371dc76b598d77384fbdab90c937471844d8
fetch librime/deps/yaml-cpp jbeder/yaml-cpp 56e3bb550c91fd7005566f19c079cb7a503223cf
fetch librime-lua hchunhui/librime-lua ec52e48ea18f11af37717a01c337f853215cf70b
fetch librime-lua-deps hchunhui/librime-lua fa40fadd8af1e5b1fbd55703ccbd54476956d74c
fetch librime-octagram lotem/librime-octagram dfcc15115788c828d9dd7b4bff68067d3ce2ffb8
fetch librime-predict rime/librime-predict 920bd41ebf6f9bf6855d14fbe80212e54e749791
fetch snappy google/snappy 6281a07b7e08629884ec93a89fea6e05c62e599c
if [[ ! -e boost/CMakeLists.txt ]]; then
 curl -fsSL --retry 4 -o "$work/boost.tar.xz" https://github.com/boostorg/boost/releases/download/boost-1.89.0/boost-1.89.0-cmake.tar.xz
 echo "67acec02d0d118b5de9eb441f5fb707b3a1cdd884be00ca24b9a73c995511f74  $work/boost.tar.xz" | sha256sum -c -
 mkdir -p boost; tar xf "$work/boost.tar.xz" --strip-components=1 -C boost
fi
sed -i '/^add_subdirectory(librime_jni)$/q' CMakeLists.txt
sed -i '/^option(WITH_GFLAGS/,/^set(Glog_STATIC/d' CMakeLists.txt
python3 "$root/tools/rime/prepare.py"
for abi in arm64-v8a armeabi-v7a; do
  out=$work/$abi
  cmake -S . -B "$out" -G Ninja -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_PLATFORM=android-23 -DANDROID_ABI="$abi" -DANDROID_STL=c++_static -DRIME_JS_USE_SYSTEM_QUICKJS=OFF -DQJS_BUILD_LIBC=ON -DCMAKE_BUILD_TYPE=Release -DCMAKE_POLICY_VERSION_MINIMUM=3.5 -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  cmake --build "$out" --target rime_jni -j4 -- -k 12
  dest=$work/libs/$abi; mkdir -p "$dest"
  so=$(find "$out" -name librime_jni.so -print -quit)
  "$ndk"/toolchains/llvm/prebuilt/*/bin/llvm-strip --strip-unneeded "$so" -o "$dest/librime_jni.so"
  python3 "$root/tools/rime/check.py" "$root/app/src/main/java/com/kingzcheung/xime/rime/RimeEngine.kt" "$dest/librime_jni.so"
  grep -aq '1.19.2' "$dest/librime_jni.so"
  for marker in js_translator js_filter js_processor js_segmentor lua_translator; do grep -aq "$marker" "$dest/librime_jni.so"; done
done
