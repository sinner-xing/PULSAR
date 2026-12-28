#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

xr01_only=0
if [[ "${1:-}" == "--xr01-only" ]]; then
    xr01_only=1
fi

bt="${BUILD_TOOLS:-/private/tmp/pulsar-build/android-15}"
jar="${ANDROID_JAR:-/private/tmp/pulsar-build/android-35/android.jar}"
ndk="${ANDROID_NDK:-/private/tmp/pulsar-build/android-ndk-r27c}"
out_name="PULSAR-OpenXR.apk"
extra_cflags=()
if [[ "$xr01_only" -eq 1 ]]; then
    out_name="PULSAR-OpenXR-xr01.apk"
    extra_cflags+=(-DPULSAR_XR01_ONLY=1)
fi

echo "=== PULSAR-OpenXR build (mode=$([[ "$xr01_only" -eq 1 ]] && echo XR01_ONLY || echo XR01_XR02)) ==="
echo "BUILD_TOOLS=$bt"
echo "ANDROID_JAR=$jar"
echo "ANDROID_NDK=$ndk"

mkdir -p build
tmp=$(mktemp -d "$PWD/build/run.XXXXXX")
trap 'rm -rf "$tmp"' EXIT

lib="$tmp/lib/arm64-v8a"
mkdir -p "$lib" "$tmp/classes" "$tmp/gen"

ANDROID_NDK="$ndk" bash build-runtime.sh "$lib" dev.pulsar.openxr ${extra_cflags[@]+"${extra_cflags[@]}"}

# 3. Compile & link Android resources
"$bt/aapt2" compile --dir res -o "$tmp/res.zip"
"$bt/aapt2" link -I "$jar" \
    --manifest AndroidManifest.xml \
    --auto-add-overlay \
    -R "$tmp/res.zip" \
    --java "$tmp/gen" \
    -o "$tmp/base.apk"

# 4. Compile Java sources + generated R.java -> classes.dex
javac -encoding UTF-8 -source 8 -target 8 \
    -bootclasspath "$jar:$bt/core-lambda-stubs.jar" \
    -d "$tmp/classes" \
    src/dev/pulsar/openxr/*.java ../PULSAR/src/Control.java \
    "$tmp"/gen/dev/pulsar/openxr/*.java

"$bt/d8" --lib "$jar" --min-api 28 --output "$tmp" \
    "$tmp"/classes/dev/pulsar/openxr/*.class "$tmp"/classes/dev/pulsar/link/*.class

# 5. Package APK (classes.dex compressed; ARM64 native .so STORED uncompressed for 16 KB alignment)
(cd "$tmp" && zip -q -r base.apk classes.dex && zip -0 -q base.apk lib/arm64-v8a/libopenxr_pulsar.so)

# 6. Zipalign (16 KB page-aligned) & verify + sign
"$bt/zipalign" -P 16 4 "$tmp/base.apk" "$tmp/aligned.apk"
"$bt/zipalign" -c -P 16 4 "$tmp/aligned.apk"

key=build/debug.p12
if [[ ! -e "$key" ]]; then
    umask 077
    keytool -genkeypair -keystore "$key" -alias pulsaropenxr \
        -storepass android -keypass android \
        -keyalg RSA -keysize 2048 -validity 3650 \
        -dname "CN=PULSAR OpenXR Debug"
fi

"$bt/apksigner" sign --ks "$key" --ks-pass pass:android \
    --v4-signing-enabled false \
    --out "$tmp/$out_name" "$tmp/aligned.apk"
"$bt/apksigner" verify --verbose "$tmp/$out_name"

# 7. Automated manifest assertions (Khronos OpenXR Loader protocol)
echo "--- aapt2 manifest verification ---"
manifest_xml=$("$bt/aapt2" dump xmltree --file AndroidManifest.xml "$tmp/$out_name")
echo "$manifest_xml"
echo "$manifest_xml" | grep -q 'extractNativeLibs.*=true' || { echo "ERROR: extractNativeLibs must be true" >&2; exit 1; }
echo "$manifest_xml" | grep -q 'org.khronos.openxr.OpenXRRuntimeService' || { echo "ERROR: Missing OpenXRRuntimeService intent" >&2; exit 1; }
echo "$manifest_xml" | grep -q 'org.khronos.openxr.OpenXRRuntime.SoFilename' || { echo "ERROR: Missing SoFilename meta-data" >&2; exit 1; }
echo "$manifest_xml" | grep -q '"libopenxr_pulsar.so"' || { echo "ERROR: Missing libopenxr_pulsar.so value" >&2; exit 1; }
echo "$manifest_xml" | grep -q 'org.khronos.openxr.OpenXRRuntime.MajorVersion' || { echo "ERROR: Missing MajorVersion meta-data" >&2; exit 1; }

mv "$tmp/$out_name" "build/$out_name"
sha=$(shasum -a 256 "build/$out_name" | cut -d' ' -f1)
bytes=$(wc -c < "build/$out_name" | tr -d ' ')
echo "Built: $PWD/build/$out_name ($bytes bytes)"
echo "SHA-256: $sha"
