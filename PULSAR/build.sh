#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
sourceApk='../../docs/原版APK/华为vr sdk sever 3.5.0.82.apk.1'
test "$(shasum -a 256 "$sourceApk" | cut -d' ' -f1)" = e0af366239d1c9c8ad384651a3173dfdfccac9ba221768f4db6c5349101d1444 || { echo 'Unexpected SDK Server APK' >&2; exit 1; }
bt="${BUILD_TOOLS:?Android build-tools 35.0.0 directory}"
jar="${ANDROID_JAR:?Android 35 android.jar path}"
cc="${ANDROID_NDK:?NDK r27c directory}/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android28-clang"
mkdir -p build
[[ $# == 0 ]] || { echo "Usage: bash build.sh" >&2; exit 1; }
apk=build/PULSAR.apk
tmp=$(mktemp -d "$PWD/build/run.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
lib="$tmp/lib/arm64-v8a"
mkdir -p "$lib" "$tmp/classes" "$tmp/assets"
aar=${ORT_AAR:?Path to onnxruntime-android-1.23.2.aar}
test "$(shasum -a 256 "$aar" | cut -d' ' -f1)" = 82048d1f462218adae4ba76477089ab0ba76093d84f733540066db1a8ba6b827 || { echo 'Unexpected ONNX Runtime AAR' >&2; exit 1; }
unzip -q "$aar" 'headers/*' -d "$tmp"
unzip -p "$aar" jni/arm64-v8a/libonnxruntime.so > "$lib/libonnxruntime.so"
"${cc}++" -std=c++17 -Wall -Wextra -Werror -O2 -ffp-contract=off -fPIC -shared -static-libstdc++ \
    -fvisibility=hidden -Wl,--exclude-libs,ALL,-z,max-page-size=16384,-z,defs \
    -I"$tmp/headers" src/BareHands.cpp -L"$lib" -lonnxruntime -o "$lib/libbare.so"
cp tests/sample-mode2.bin "$tmp/assets/"
# Only the two factory LED models are common. Camera and IMU data come from USB.
python3 - "$sourceApk" "$tmp/assets/controller-led.bin" <<'PYTHON'
import math,struct,sys,zipfile
import xml.etree.ElementTree as ET
with zipfile.ZipFile(sys.argv[1]) as apk:
    models=ET.fromstring(apk.read('assets/vrglass.xml')).find('Handler-Default')
points=[]
for model in models:
    rows=model.findall('handlerLedParam/data')
    if [int(r.findtext('index')) for r in rows]!=list(range(16)): raise ValueError('LED order')
    for row in rows:
        xyz=[float(x) for x in row.findtext('position').strip()[1:-1].split(';')]
        if len(xyz)!=3 or not all(map(math.isfinite,xyz)): raise ValueError('LED position')
        points.extend(xyz)
with open(sys.argv[2],'wb') as out:
    out.write(struct.pack('<96d',*points))
PYTHON
unzip -p "$sourceApk" assets/SDmmm1_fp16_480_640.om > "$tmp/assets/SDmmm1_fp16_480_640.om"
for name in arvr_slam ctrl3dof VR6Dof hcl hiai hiai_ir hiai_hcl_model_runtime c++_shared; do
    unzip -p "$sourceApk" "assets/arm64-v8a/lib$name.so" > "$lib/lib$name.so"
done
# The PnP chain uses the original .82 HCTracker and its original measurement weights.
"$cc" -std=c++17 -Wall -Werror -O3 -fno-exceptions -fno-rtti -fPIC -c src/HandFit.cpp -o "$tmp/fit.o"
"$cc" -std=c11 -Wall -Werror -O2 -fPIC -shared -Wl,-z,max-page-size=16384,-z,defs,-soname,libpulsar.so src/Probe.c "$tmp/fit.o" -Wl,--exclude-libs,libc++_static.a:libc++abi.a -lc++_static -lc++abi -lm -ldl -llog -o "$lib/libpulsar.so"
bash ../PULSAR-OpenXR/build-runtime.sh "$lib" dev.pulsar.vr
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$jar:$bt/core-lambda-stubs.jar" -d "$tmp/classes" src/*.java ../PULSAR-OpenXR/src/dev/pulsar/openxr/Cv10DisplayHost.java
"$bt/d8" --lib "$jar" --min-api 28 --output "$tmp" "$tmp"/classes/dev/pulsar/vr/*.class "$tmp"/classes/dev/pulsar/link/*.class "$tmp"/classes/dev/pulsar/openxr/*.class
"$bt/aapt2" compile --dir res -o "$tmp/res.zip"
"$bt/aapt2" link -I "$jar" --manifest AndroidManifest.xml -R "$tmp/res.zip" -o "$tmp/app.apk"
(cd "$tmp" && zip -q app.apk classes.dex assets/*.om assets/sample-mode2.bin assets/controller-led.bin lib/arm64-v8a/*.so -x lib/arm64-v8a/libopenxr_pulsar.so &&
    zip -q -0 app.apk lib/arm64-v8a/libopenxr_pulsar.so)
"$bt/zipalign" -P 16 4 "$tmp/app.apk" "$tmp/aligned.apk"
"$bt/zipalign" -c -P 16 4 "$tmp/aligned.apk"
manifest=$("$bt/aapt2" dump xmltree --file AndroidManifest.xml "$tmp/aligned.apk")
grep -q 'extractNativeLibs.*=true' <<< "$manifest"
grep -q 'org.khronos.openxr.OpenXRRuntimeService' <<< "$manifest"
grep -q 'org.khronos.openxr.OpenXRRuntime.SoFilename' <<< "$manifest"
grep -q 'org.khronos.openxr.OpenXRRuntime.MajorVersion' <<< "$manifest"
grep -q '"libopenxr_pulsar.so"' <<< "$manifest"
key=build/debug.p12
if [[ ! -e "$key" ]]; then
    umask 077
    keytool -genkeypair -keystore "$key" -alias pulsar -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=PULSAR Debug"
fi
"$bt/apksigner" sign --ks "$key" --ks-pass pass:android --v4-signing-enabled false --out "$tmp/PULSAR.apk" "$tmp/aligned.apk"
"$bt/apksigner" verify --verbose "$tmp/PULSAR.apk"
mv "$tmp/PULSAR.apk" "$apk"
