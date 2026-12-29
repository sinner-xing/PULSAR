#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
ndk=${ANDROID_NDK:?NDK directory}
out="$PWD/build/vktest"
mkdir -p "$out"
for stage in vert frag; do
    "$ndk/shader-tools/darwin-x86_64/glslc" --target-env=vulkan1.1 -O -mfmt=c "jni/vulkan.$stage" -o "$out/$stage.inc"
done
"$ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android28-clang++" \
    -std=c++17 -Wall -Wextra -Werror -O2 -static-libstdc++ \
    -DXR_USE_GRAPHICS_API_OPENGL_ES -DXR_USE_GRAPHICS_API_VULKAN -DXR_USE_PLATFORM_ANDROID -DVK_USE_PLATFORM_ANDROID_KHR \
    -Ithird_party/openxr/include -Ijni -I"$out" tests/test_vulkan_device.cpp \
    -landroid -lvulkan -llog -lmediandk -o "$out/test_vulkan_device"
