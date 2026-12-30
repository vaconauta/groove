#!/usr/bin/env bash
# Build sem Gradle: NDK (clang) + aapt2 + javac + d8 + apksigner. Uso: ./build.sh [install]
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$LOCALAPPDATA/Android/Sdk}"
BT="$SDK/build-tools/36.1.0"
JAR="$SDK/platforms/android-36/android.jar"
NDK="${NDK:-/d/Android/ndk/android-ndk-r27c}"
LLVM="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"
: "${JAVA_HOME:?defina JAVA_HOME (JDK 17+)}"
export PATH="$JAVA_HOME/bin:$PATH"

# ── nativo (só arm64; o S24 é arm64 v9) ──
TGT="--target=aarch64-linux-android26"
ORT="${ORT:-/d/Android/ort}"   # onnxruntime-android-qnn + qnn-runtime extraídos (Lab de IA)
INC="-I$ORT/ort/headers -Icpp -Ithird_party -Ithird_party/ss -Ithird_party/oboe/include -Ithird_party/oboe/src -Ithird_party/eigen -Ithird_party/demucs.cpp-main/src"
CXXFLAGS="$TGT -std=c++17 -O3 -fPIC -DNDEBUG -DEIGEN_NO_DEBUG -march=armv8.2-a+fp16+dotprod -ffunction-sections -fdata-sections $INC"
NB=native-build
mkdir -p "$NB/oboe" "$NB/demucs" "$NB/obj"
cache_lib() { # $1 = nome, $2 = pasta de fontes, $3 = flags extras
  if [ ! -f "$NB/lib$1.a" ]; then
    echo "compilando $1 (só na 1ª vez)..."
    local objs=()
    while IFS= read -r f; do
      o="$NB/$1/$(echo "$f" | sed 's#[/.]#_#g').o"
      "$LLVM/clang++.exe" $CXXFLAGS $3 -w -c "$f" -o "$o" &
      objs+=("$o")
    done < <(find "$2" -name '*.cpp')
    wait
    "$LLVM/llvm-ar.exe" rcs "$NB/lib$1.a" "${objs[@]}"
  fi
}
cache_lib oboe third_party/oboe/src ""
cache_lib demucs third_party/demucs.cpp-main/src "-ffast-math"
pids=()
for f in cpp/*.cpp; do
  o="$NB/obj/$(basename "$f" .cpp).o"
  extra="-Wall -Wno-unused-function -Wno-unused-variable"
  [ "$(basename "$f")" = stems.cpp ] && extra="-w -ffast-math"
  "$LLVM/clang++.exe" $CXXFLAGS $extra -c "$f" -o "$o" &
  pids+=($!)
done
fail=0; for p in "${pids[@]}"; do wait "$p" || fail=1; done
[ $fail = 0 ] || { echo "ERRO compilando C++"; exit 1; }
mkdir -p "$NB/lib/arm64-v8a"
"$LLVM/clang++.exe" $TGT -shared -o "$NB/lib/arm64-v8a/libgroove.so" "$NB"/obj/*.o "$NB/libdemucs.a" "$NB/liboboe.a"   -static-libstdc++ -llog -lOpenSLES -landroid -lmediandk -Wl,--gc-sections -Wl,-soname,libgroove.so -Wl,-z,max-page-size=16384
"$LLVM/llvm-strip.exe" --strip-unneeded "$NB/lib/arm64-v8a/libgroove.so"
# IA: ONNX Runtime + Qualcomm QNN (NPU Hexagon V75 = Snapdragon 8 Gen 3; GPU Adreno)
AILIBS=""
if [ -d "$ORT/qnn/jni/arm64-v8a" ]; then
  cp -u "$ORT/ort/jni/arm64-v8a/libonnxruntime.so" "$NB/lib/arm64-v8a/"
  for f in libQnnHtp.so libQnnHtpPrepare.so libQnnHtpV75Stub.so libQnnHtpV75Skel.so libQnnSystem.so libQnnGpu.so; do
    cp -u "$ORT/qnn/jni/arm64-v8a/$f" "$NB/lib/arm64-v8a/"
  done
  AILIBS="lib/arm64-v8a/libonnxruntime.so lib/arm64-v8a/libQnnHtp.so lib/arm64-v8a/libQnnHtpPrepare.so lib/arm64-v8a/libQnnHtpV75Stub.so lib/arm64-v8a/libQnnHtpV75Skel.so lib/arm64-v8a/libQnnSystem.so lib/arm64-v8a/libQnnGpu.so"
fi

# Mãos: MediaPipe Hand Landmarker (jars + .so preparados em D:/Android/mediapipe/lib; telemetria removida)
MP="${MP:-/d/Android/mediapipe/lib}"
MPJARS=""; MPCP=""
if [ -d "$MP/jars" ]; then
  cp -u "$MP/jni/libmediapipe_tasks_vision_jni.so" "$NB/lib/arm64-v8a/"
  AILIBS="$AILIBS lib/arm64-v8a/libmediapipe_tasks_vision_jni.so"
  MPJARS=$(ls "$MP"/jars/*.jar)
  MPCP=$(for j in $MPJARS; do printf ';%s' "$(cygpath -w "$j")"; done)
  [ -f assets/hand_landmarker.task ] || cp "$MP/hand_landmarker.task" assets/
fi

# ── java + apk ──
rm -rf out && mkdir -p out/classes out/dex
"$BT/aapt2" compile --dir res -o out/res.zip
"$BT/aapt2" link -o out/base.apk --manifest AndroidManifest.xml -I "$JAR" -A assets -0 sf2 -R out/res.zip --auto-add-overlay \
  --min-sdk-version 26 --target-sdk-version 34
javac --release 11 -encoding UTF-8 -nowarn -cp "$(cygpath -w "$JAR")$MPCP" -d out/classes $(find src -name '*.java')
"$BT/d8.bat" --release --min-api 26 --lib "$JAR" --output out/dex $(find out/classes -name '*.class') $MPJARS
cp out/base.apk out/unsigned.apk
(cd out/dex && jar uf ../unsigned.apk classes*.dex)
(cd "$NB" && jar uf ../out/unsigned.apk lib/arm64-v8a/libgroove.so $AILIBS)
"$BT/zipalign" -f -p 4 out/unsigned.apk out/aligned.apk
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
  -alias groove -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Groove" >/dev/null
"$BT/apksigner.bat" sign --ks debug.keystore --ks-pass pass:android --out Groove.apk out/aligned.apk
echo "OK -> $(pwd)/Groove.apk"
if [ "${1:-}" = install ]; then "$SDK/platform-tools/adb.exe" install -r Groove.apk; fi
