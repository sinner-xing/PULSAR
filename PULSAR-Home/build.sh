#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

sdk="${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}"
bt="${BUILD_TOOLS:-$sdk/build-tools/35.0.0}"
jar="${ANDROID_JAR:-$sdk/platforms/android-35/android.jar}"
ndk="${ANDROID_NDK:-$sdk/ndk/27.2.12479018}"
cxx="$ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android28-clang++"

mkdir -p build
tmp=$(mktemp -d "$PWD/build/run.XXXXXX")
trap 'rm -rf "$tmp"' EXIT

lib="$tmp/lib/arm64-v8a"
mkdir -p "$lib" "$tmp/classes" "$tmp/res_compiled" "$tmp/gen" "$tmp/assets/models"

# Copy Mode-2 fallback calibration template (no proprietary .so bundled!)
cp ../PULSAR/tests/sample-mode2.bin "$tmp/assets/sample-mode2.bin"
cp jni/FSR-LICENSE.txt "$tmp/assets/"

# Export original 6DoF FBX controller & separated virtual-hand meshes + textures into assets/models/
model_src="../../docs/SDK等/Model6DOF"
python3 tools/export_controller_fbx.py "$model_src" build/models
cp build/models/left_handle.pvm build/models/left_hand.pvm \
   build/models/right_handle.pvm build/models/right_hand.pvm \
   "$model_src/left_handle.jpg" "$model_src/right_handle.jpg" \
   "$tmp/assets/models/"

# Local ZipDepth validation assets. See README.md for the pinned inputs.
depth=build/depth
mnn=mnn_3.6.2_android_armv7_armv8_cpu_opencl_vulkan
echo "0b4cc255964de1e3ac8dce75dce316699a0a28b914ecacb7bea8465666858ece  $depth/$mnn.zip" | shasum -a 256 -c -
echo "fe012ae0a47e471922194b6eb03d86660d84d1f3ac3f030543d2ec7333274fb2  $depth/depth_compat.mnn" | shasum -a 256 -c -
unzip -qj "$depth/$mnn.zip" "$mnn/arm64-v8a/"{libMNN.so,libMNN_CL.so,libc++_shared.so} -d "$lib"
cp "$depth/depth_compat.mnn" "$tmp/assets/"

# 1. Link the OpenCL registration library even though the session API lives in libMNN.
"$cxx" -std=c++17 -Wall -Werror -O2 -fPIC -shared -I"$depth/include" \
    -Wl,-z,max-page-size=16384,-z,defs,-soname,libpulsar_home.so \
    jni/vr_engine.cpp \
    -L"$lib" -Wl,--no-as-needed -lMNN_CL -lMNN -Wl,--as-needed \
    -landroid -lEGL -lGLESv3 -lm -ldl -llog \
    -o "$lib/libpulsar_home.so"

# 2. Compile & link Android resources (accessibility & USB filter XML)
"$bt/aapt2" compile --dir res -o "$tmp/res.zip"
"$bt/aapt2" link -I "$jar" \
    --manifest AndroidManifest.xml \
    -R "$tmp/res.zip" \
    --java "$tmp/gen" \
    -o "$tmp/base.apk"

# 3. Compile Java sources + generated R.java -> classes.dex
javac -encoding UTF-8 -source 8 -target 8 \
    -bootclasspath "$jar:$bt/core-lambda-stubs.jar" \
    -d "$tmp/classes" \
    src/dev/pulsar/home/*.java \
    "$tmp"/gen/dev/pulsar/home/*.java

"$bt/d8" --lib "$jar" --min-api 28 --output "$tmp" \
    "$tmp"/classes/dev/pulsar/home/*.class

# 4. Package APK (classes.dex + assets compressed; ARM64 native .so STORED uncompressed for 16 KB page mmap)
(cd "$tmp" && zip -q -r base.apk classes.dex assets && zip -0 -q base.apk lib/arm64-v8a/*.so)

# 5. Zipalign (16 KB page-aligned uncompressed .so for Android 15/16) & verify + sign
"$bt/zipalign" -P 16 4 "$tmp/base.apk" "$tmp/aligned.apk"
"$bt/zipalign" -c -P 16 4 "$tmp/aligned.apk"
key=build/debug.p12
if [[ ! -e "$key" ]]; then
    umask 077
    keytool -genkeypair -keystore "$key" -alias pulsarhome \
        -storepass android -keypass android \
        -keyalg RSA -keysize 2048 -validity 3650 \
        -dname "CN=PULSAR Home ARM64"
fi
"$bt/apksigner" sign --ks "$key" --ks-pass pass:android \
    --v4-signing-enabled false \
    --out "$tmp/PULSAR-Home.apk" "$tmp/aligned.apk"
"$bt/apksigner" verify --verbose "$tmp/PULSAR-Home.apk"
mv "$tmp/PULSAR-Home.apk" build/PULSAR-Home.apk
echo "Built: $PWD/build/PULSAR-Home.apk ($(wc -c < build/PULSAR-Home.apk) bytes)"
