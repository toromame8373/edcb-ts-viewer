#!/bin/bash
set -euo pipefail
NDK=~/workspace/toolchains/android-ndk-r27c
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
SRC=~/workspace/edcb-ts-viewer/native-build/ffmpeg-7.1.1
if [ ! -d "$SRC" ]; then
  cd ~/workspace/edcb-ts-viewer/native-build
  curl -sL -o ff.tar.xz https://ffmpeg.org/releases/ffmpeg-7.1.1.tar.xz
  tar xf ff.tar.xz && rm ff.tar.xz
fi
OUTROOT=~/workspace/edcb-ts-viewer/native-build/ffmpeg-out
API=26
build() {
  local abi=$1 arch=$2 cpu=$3 triple=$4
  local out=$OUTROOT/$abi
  if [ -f "$out/lib/libavcodec.a" ]; then echo "skip $abi"; return; fi
  local bd=~/workspace/edcb-ts-viewer/native-build/ffbuild-$abi
  rm -rf "$bd"; mkdir -p "$bd"; cd "$bd"
  "$SRC/configure" \
    --prefix="$out" \
    --target-os=android --arch=$arch --cpu=$cpu \
    --enable-cross-compile \
    --cc="$TC/bin/${triple}${API}-clang" \
    --cxx="$TC/bin/${triple}${API}-clang++" \
    --ar="$TC/bin/llvm-ar" --ranlib="$TC/bin/llvm-ranlib" \
    --strip="$TC/bin/llvm-strip" --nm="$TC/bin/llvm-nm" \
    --sysroot="$TC/sysroot" \
    --enable-static --disable-shared --enable-pic \
    --disable-programs --disable-doc --disable-debug \
    --disable-avdevice --disable-avformat --disable-avfilter \
    --disable-swresample --disable-swscale --disable-postproc \
    --disable-network --disable-autodetect \
    --disable-everything \
    --enable-decoder=mpeg2video,mpeg1video \
    --enable-parser=mpegvideo \
    --disable-iconv --disable-zlib --disable-bzlib --disable-lzma \
    --extra-cflags="-O3" $EXTRA \
    > configure.log 2>&1 || { tail -30 configure.log; exit 1; }
  make -j4 > make.log 2>&1 || { tail -30 make.log; exit 1; }
  make install > /dev/null
  echo "built $abi: $(du -h $out/lib/libavcodec.a | cut -f1)"
}
EXTRA= build arm64-v8a aarch64 armv8-a aarch64-linux-android
EXTRA= build armeabi-v7a arm armv7-a armv7a-linux-androideabi
EXTRA=--disable-x86asm build x86_64 x86_64 x86-64 x86_64-linux-android
