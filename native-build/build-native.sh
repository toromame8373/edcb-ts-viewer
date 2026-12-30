#!/bin/bash
# libmpeg2sw.so を各ABI向けにビルドして app/src/main/jniLibs へ置く
set -euo pipefail
cd "$(dirname "$0")/.."
NDK=~/workspace/toolchains/android-ndk-r27c
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
API=26
if [ ! -f native-build/ffmpeg-out/arm64-v8a/lib/libavcodec.a ]; then
  bash native-build/build-ffmpeg.sh
fi
build() {
  local abi=$1 triple=$2
  local ff=native-build/ffmpeg-out/$abi
  mkdir -p "app/src/main/jniLibs/$abi"
  "$TC/bin/${triple}${API}-clang" -O3 -fPIC -shared \
    -I"$ff/include" \
    app/src/main/cpp/mpeg2sw.c \
    -o "app/src/main/jniLibs/$abi/libmpeg2sw.so" \
    "$ff/lib/libavcodec.a" "$ff/lib/libavutil.a" \
    -landroid -llog -lm -Wl,--no-undefined -Wl,-z,max-page-size=16384
  "$TC/bin/llvm-strip" "app/src/main/jniLibs/$abi/libmpeg2sw.so"
  echo "$abi: $(du -h app/src/main/jniLibs/$abi/libmpeg2sw.so | cut -f1)"
}
build arm64-v8a aarch64-linux-android
build armeabi-v7a armv7a-linux-androideabi
build x86_64 x86_64-linux-android
