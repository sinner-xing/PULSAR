#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
headers="${ANDROID_NDK:?NDK directory}/toolchains/llvm/prebuilt/darwin-x86_64/sysroot/usr/include"
mkdir -p build/host_tests
clang++ -std=c++17 -Wall -Wextra -Werror -O1 -fsanitize=address,undefined \
    -DPULSAR_HOST_TEST=1 -DXR_USE_PLATFORM_ANDROID -DXR_USE_GRAPHICS_API_OPENGL_ES \
    -DXR_USE_GRAPHICS_API_VULKAN -DVK_USE_PLATFORM_ANDROID_KHR \
    -Ithird_party/openxr/include -Ijni -idirafter "$headers" \
    tests/test_vulkan.cpp -o build/host_tests/test_vulkan
build/host_tests/test_vulkan
