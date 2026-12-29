#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
ndk=${ANDROID_NDK:?NDK directory}
lib=${1:?Absolute ARM64 output directory}
package=${2:?Runtime package}
shift 2
host_os="darwin-x86_64"
if [[ ! -d "$ndk/toolchains/llvm/prebuilt/$host_os" ]]; then
    host_os="darwin-arm64"
fi
cxx="$ndk/toolchains/llvm/prebuilt/$host_os/bin/aarch64-linux-android28-clang++"
readelf="$ndk/toolchains/llvm/prebuilt/$host_os/bin/llvm-readelf"
nm_tool="$ndk/toolchains/llvm/prebuilt/$host_os/bin/llvm-nm"

shaders="$ndk/shader-tools/$host_os"
generated=$(mktemp -d "$lib/shaders.XXXXXX")
trap 'rm -rf "$generated"' EXIT
for stage in vert frag; do
    "$shaders/glslc" --target-env=vulkan1.1 -O "jni/vulkan.$stage" -o "$generated/$stage.spv"
    "$shaders/spirv-val" --target-env vulkan1.1 "$generated/$stage.spv"
    "$shaders/glslc" --target-env=vulkan1.1 -O -mfmt=c "jni/vulkan.$stage" -o "$generated/$stage.inc"
done

# 1. Compile ARM64 native OpenXR Runtime (16 KB page aligned, static C++ runtime, minimal exports)
"$cxx" -std=c++17 -Wall -Wextra -Werror -O2 -fPIC -fvisibility=hidden -shared \
    -static-libstdc++ \
    -DXR_USE_PLATFORM_ANDROID=1 -DXR_USE_GRAPHICS_API_VULKAN=1 -DVK_USE_PLATFORM_ANDROID_KHR=1 -I"$generated" \
    -DXR_USE_GRAPHICS_API_OPENGL_ES=1 \
    -DPULSAR_RUNTIME_PACKAGE=\"$package\" "$@" \
    -Ithird_party/openxr/include \
    -Ijni \
    -Wl,-z,max-page-size=16384,-z,defs,-soname,libopenxr_pulsar.so,--exclude-libs,ALL \
    jni/plsr_tracker.cpp jni/runtime_core.cpp \
    jni/android_display_bridge.cpp \
    jni/gles_compositor.cpp jni/vulkan_backend.cpp \
    -landroid -lvulkan -lEGL -lGLESv3 -lm -ldl -llog \
    -o "$lib/libopenxr_pulsar.so"

# 2. Verify ELF dynamic dependencies & exported symbol table
echo "--- llvm-readelf -d libopenxr_pulsar.so ---"
needed_out=$("$readelf" -d "$lib/libopenxr_pulsar.so" | grep NEEDED || true)
echo "$needed_out"
allowed_re='\[(libandroid\.so|libvulkan\.so|libEGL\.so|libGLESv3\.so|libm\.so|libdl\.so|liblog\.so|libc\.so)\]'
while IFS= read -r line; do
    [[ -z "$line" ]] && continue
    if ! echo "$line" | grep -Eq "$allowed_re"; then
        echo "ERROR: Unexpected DT_NEEDED dependency: $line" >&2
        exit 1
    fi
done <<< "$needed_out"

echo "--- llvm-nm -D --defined-only libopenxr_pulsar.so ---"
exports_out=$("$nm_tool" -D --defined-only "$lib/libopenxr_pulsar.so")
echo "$exports_out"
if ! echo "$exports_out" | grep -q ' T xrNegotiateLoaderRuntimeInterface$'; then
    echo "ERROR: Missing required exported symbol xrNegotiateLoaderRuntimeInterface" >&2
    exit 1
fi
export_count=$(echo "$exports_out" | grep -c ' T ' || true)
if [[ "$export_count" -ne 1 ]]; then
    echo "ERROR: Expected exactly 1 exported text symbol, found $export_count" >&2
    exit 1
fi
