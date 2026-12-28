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

lib_dir=lib/arm64-v8a
lib="$tmp/$lib_dir"
native_libs=("$lib_dir"/{libMNN.so,libMNN_CL.so,libpulsar_home.so,libpulsar_mpv.so})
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
unzip -qj "$depth/$mnn.zip" "$mnn/arm64-v8a/"{libMNN.so,libMNN_CL.so} -d "$lib"
echo "cd6398da5147fbddf411c357fd681c93562809c8633d5646ea0bba1a0c410445  $depth/depth_cpu.mnn" | shasum -a 256 -c -
cp "$depth"/{depth_compat.mnn,depth_cpu.mnn,zipdepth.txt,model-adaptations.txt} "$tmp/assets/"

# The optional mpv bundle supplies the C++ runtime for both mpv and MNN.
mpv_dir=build/mpv/arm64-v8a
if [[ -d "$mpv_dir" ]]; then
    while read -r sha256 name; do
        cp "$mpv_dir/$name" "$lib/$name"
        echo "$sha256  $lib/$name" | shasum -a 256 -c -
        native_libs+=("$lib_dir/$name")
    done <<'MPV_LIBS'
49cfa1a3725eb71d5de80a60d6049af6bb0041d2fb3fce4f61db6d07ea484ba7  libmpv.so
04d39d1c055262f2aa5859419b46873d1e306be39c21311db73df038fec59211  libavcodec.so
97679cfa285a8c7edb302da038bd6d0e2c7b6084b6c1268829c27143be91a948  libavdevice.so
95134b1c19ed905f2d70149dd3004b13ee9cea6ff33da0214f023c3d7ec5bb35  libavfilter.so
676117a5811da9263070605b9551e2b9b887bb0b5ffcbd3ea7209603b288200d  libavformat.so
cf2c00d45d8071d91c3328d2cd1d7dc629a8abc6bd8c2dbc0b1251ed61f7fc7a  libavutil.so
c04246063903701a664dae21c31c112197c17837de5c9ab323a798eb817b8bd7  libswresample.so
161beb1d92b7ae17d92f47fdb1af008f8c91deb9ca0f58d2ba9ebca046043547  libswscale.so
c4c2fe5cbcb1fba0003a31fc7ab29a9bb12df6cc187ec45a806462540e83d93b  libc++_shared.so
MPV_LIBS
else
    unzip -qj "$depth/$mnn.zip" "$mnn/arm64-v8a/libc++_shared.so" -d "$lib"
    native_libs+=("$lib_dir/libc++_shared.so")
fi

# Local FSRCNNX 8-0-4-1 (LGPL-3.0, igv) FP16 2-VSync 1080p 3D/2D Cinema AI SR shader (optional local asset)
sr3d_glsl=build/sr3d/FSRCNNX_x2_8-0-4-1.glsl
sr3d_inc="$tmp/sr3d_inc"
mkdir -p "$sr3d_inc"
if [[ -f "$sr3d_glsl" ]]; then
    echo "e800dbc5c1c95185cc82216c597724533ff5f2880179f256eef600f03e8dc2ae  $sr3d_glsl" | shasum -a 256 -c -
    python3 tools/pack_fsrcnnx.py "$sr3d_glsl" "$sr3d_inc/fsrcnnx_passes.h"
    head -n 14 "$sr3d_glsl" > "$tmp/assets/FSRCNNX-LICENSE.txt"
fi

# 1. Link the OpenCL registration library even though the session API lives in libMNN.
"$cxx" -std=c++17 -Wall -Werror -O2 -fPIC -shared -I"$depth/include" -I"$sr3d_inc" \
    -Wl,-z,max-page-size=16384,-z,defs,-soname,libpulsar_home.so \
    jni/vr_engine.cpp \
    -L"$lib" -Wl,--no-as-needed -lMNN_CL -lMNN -Wl,--as-needed \
    -landroid -lEGL -lGLESv3 -lm -ldl -llog \
    -o "$lib/libpulsar_home.so"

# 1b. Build lightweight libmpv JNI bridge (dynamic dlopen; zero build-time mpv headers required)
"$cxx" -std=c++17 -Wall -Werror -O2 -fPIC -shared \
    -Wl,-z,max-page-size=16384,-z,defs,-soname,libpulsar_mpv.so \
    jni/mpv_jni.cpp \
    -ldl -llog \
    -o "$lib/libpulsar_mpv.so"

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
    src/dev/pulsar/home/*.java ../PULSAR/src/Control.java \
    "$tmp"/gen/dev/pulsar/home/*.java

"$bt/d8" --lib "$jar" --min-api 28 --output "$tmp" \
    "$tmp"/classes/dev/pulsar/home/*.class "$tmp"/classes/dev/pulsar/link/*.class

# 4. Compress ARM64 libraries for extraction at install time (extractNativeLibs=true).
(cd "$tmp" && zip -q -r base.apk classes.dex assets && zip -9 -q base.apk "${native_libs[@]}")

# 5. Align uncompressed entries, verify alignment and sign.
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
