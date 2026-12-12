#!/usr/bin/env bash
set -euo pipefail

src="$(cd "$(dirname "$0")" && pwd)"
out="$src/../../build/odin2-htp-probe"
sdk="${ANDROID_HOME:-$HOME/Android/Sdk}"
bt="$sdk/build-tools/36.0.0"
android="$sdk/platforms/android-36/android.jar"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 17 or newer}"
export PATH="$JAVA_HOME/bin:$PATH"
mkdir -p "$out/deps"
exec 9>"$out/build.lock"
flock 9
cd "$out"

artifact() {
    local file="$1" sha="$2" url="$3"
    if [[ ! -f "deps/$file" ]]; then
        curl --fail --location --retry 2 --output "deps/$file.part" "$url"
        mv "deps/$file.part" "deps/$file"
    fi
    echo "$sha  deps/$file" | sha256sum --check
}
maven=https://repo.maven.apache.org/maven2
artifact ort-1.22.0.aar 8be5cc2e5a56bf44673582661ca0e3731c12a9d57fae789c92f367e67755275f "$maven/com/microsoft/onnxruntime/onnxruntime-android-qnn/1.22.0/onnxruntime-android-qnn-1.22.0.aar"
artifact qnn-2.33.0.aar d41cd9bad577734c1ee165ec5977ef239e4aaf72dda25cacb137e70d37737bfc "$maven/com/qualcomm/qti/qnn-runtime/2.33.0/qnn-runtime-2.33.0.aar"
artifact protoc d69b0a9ac8264bb3d464ae22742430943aa0a6cdf3734180af5a607c0bf8adaa "$maven/com/google/protobuf/protoc/3.25.5/protoc-3.25.5-linux-x86_64.exe"
artifact onnx.proto 2881fcc940635b6a34b7c95e5089b2faa89c3d6e382c1da1706e88c7f32452bc https://raw.githubusercontent.com/onnx/onnx/v1.17.0/onnx/onnx.proto

chmod u+x deps/protoc
mkdir -p assets classes dex lib/arm64-v8a
deps/protoc -I deps --encode=onnx.ModelProto onnx.proto < "$src/add.pbtxt" > assets/add.onnx
unzip -p deps/ort-1.22.0.aar classes.jar > deps/ort-classes.jar
for name in onnxruntime onnxruntime4j_jni; do
    unzip -p deps/ort-1.22.0.aar "jni/arm64-v8a/lib$name.so" > "lib/arm64-v8a/lib$name.so"
done
for name in QnnHtp QnnHtpPrepare QnnHtpV73Skel QnnHtpV73Stub QnnSystem; do
    unzip -p deps/qnn-2.33.0.aar "jni/arm64-v8a/lib$name.so" > "lib/arm64-v8a/lib$name.so"
done
javac --release 11 -classpath "$android:deps/ort-classes.jar" -d classes "$src/ProbeActivity.java"
jar cf probe.jar -C classes .
"$bt/d8" --min-api 33 --lib "$android" --output dex probe.jar deps/ort-classes.jar
"$bt/aapt2" link --manifest "$src/AndroidManifest.xml" -I "$android" -A assets -o unsigned.apk
cp dex/classes.dex classes.dex
zip -q unsigned.apk classes.dex lib/arm64-v8a/*.so
"$bt/zipalign" -f 4 unsigned.apk aligned.apk
"$bt/apksigner" sign --ks "${DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --out odin2-htp-probe.apk aligned.apk
"$bt/apksigner" verify odin2-htp-probe.apk
sha256sum odin2-htp-probe.apk
