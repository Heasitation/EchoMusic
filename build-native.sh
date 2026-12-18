#!/usr/bin/env bash
set -euo pipefail
# NDK r27d, Oboe 1.9.3 AAR unpacked to <path>/prefab/modules/oboe
llvm="${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64"
oboe="${OBOE_ROOT:?}"
output="${1:?Pass the generated JNI library directory}"
for abi in arm64-v8a armeabi-v7a x86_64 x86; do
    case "$abi" in
        arm64-v8a) target=aarch64-linux-android ;;
        armeabi-v7a) target=armv7a-linux-androideabi ;;
        x86_64) target=x86_64-linux-android ;;
        x86) target=i686-linux-android ;;
    esac
    out="$output/$abi"
    mkdir -p "$out"
    "$llvm/bin/clang++" --target="${target}28" -O2 -shared -fPIC -std=c++17 \
        -Wl,-z,max-page-size=16384 -Wl,-z,defs -Wl,-soname,libechobay.so \
        -I"$oboe/include" app/src/main/cpp/NativeAudio.cpp \
        -L"$oboe/libs/android.$abi" -loboe -o "$out/libechobay.so"
    cp "$oboe/libs/android.$abi/liboboe.so" "$llvm/sysroot/usr/lib/${target/armv7a/arm}/libc++_shared.so" "$out/"
    "$llvm/bin/llvm-strip" --strip-unneeded "$out"/*.so
done
