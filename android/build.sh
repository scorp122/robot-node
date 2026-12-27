#!/usr/bin/env bash
# Builds RobotNode.apk without Gradle or Android Studio:  aapt2 -> javac -> dx -> zipalign -> apksigner
#
# Tools (Ubuntu/Debian):
#   sudo apt install openjdk-17-jdk-headless aapt dalvik-exchange zipalign apksigner python3 curl unzip
# Inputs, downloaded into .deps/ on the first run:
#   android.jar for API 34 (compile) and API 29 (minimum-API check), from github.com/Sable/android-platforms
#   OpenCV 4.14.0 Android SDK (github.com/opencv/opencv releases)
#   libc++_shared.so for arm64 (see below)
# Model: assets/yolov8n_320.onnx is in the repository (on a PC you can re-export it with
#   yolo export model=yolov8n.pt format=onnx imgsz=320 opset=12 simplify=True).
#
# libopencv_java4.so links against the NDK's shared C++ runtime (built with NDK r27c; the runtime from any
# NDK >= r27c works), so the APK ships libc++_shared.so next to it. It comes from your NDK if ANDROID_NDK_HOME
# is set (or LIBCXX_SO=/path/to/libc++_shared.so); otherwise from Termux's bootstrap archive on GitHub, which
# carries the NDK r28 copy, checked against the SHA-256 below.
#
# The APK is signed with robotnode-debug.jks (created here if missing; keep it to install updates over an
# existing install; an APK signed with another key needs the old app uninstalled first).
set -euo pipefail
cd "$(dirname "$0")"

OPENCV_VERSION=4.14.0
DEPS=.deps
ANDROID_JAR=${ANDROID_JAR:-$DEPS/android-34/android.jar}
MIN_JAR=${MIN_JAR:-$DEPS/android-29/android.jar}
OPENCV_SDK=${OPENCV_SDK:-$DEPS/OpenCV-android-sdk}
MODEL=assets/yolov8n_320.onnx
OUT=build
APK=RobotNode.apk
KEYSTORE=${KEYSTORE:-robotnode-debug.jks}
KEYPASS=${KEYPASS:-robotnode}
MIN_SDK=29

for api in 34 29; do
  jar=$DEPS/android-$api/android.jar
  if [ ! -f "$jar" ]; then
    mkdir -p "$(dirname "$jar")"
    curl -fL -o "$jar" "https://raw.githubusercontent.com/Sable/android-platforms/master/android-$api/android.jar"
  fi
done
if [ ! -d "$OPENCV_SDK" ]; then
  mkdir -p "$DEPS"
  curl -fL -o "$DEPS/opencv-android-sdk.zip" \
    "https://github.com/opencv/opencv/releases/download/$OPENCV_VERSION/opencv-$OPENCV_VERSION-android-sdk.zip"
  unzip -q "$DEPS/opencv-android-sdk.zip" -d "$DEPS"
  rm -f "$DEPS/opencv-android-sdk.zip"
fi
TERMUX_BOOTSTRAP=bootstrap-2026.10.11-r1+apt.android-7
LIBCXX_SHA256=05bef9d3901910c3ff8ab450b03bc8b28383d363a2290f2f7b9aed7331ea6ff7   # NDK r28 (28.0.13004108), arm64
LIBCXX_SO=${LIBCXX_SO:-}
if [ -z "$LIBCXX_SO" ]; then
  NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
  if [ -n "$NDK" ]; then
    LIBCXX_SO=$(ls "$NDK"/toolchains/llvm/prebuilt/*/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so 2>/dev/null | head -n 1 || true)
  else
    LIBCXX_SO=$DEPS/libcxx/arm64-v8a/libc++_shared.so
    if [ ! -f "$LIBCXX_SO" ]; then
      mkdir -p "$(dirname "$LIBCXX_SO")"
      curl -fL -o "$DEPS/termux-bootstrap-aarch64.zip" \
        "https://github.com/termux/termux-packages/releases/download/${TERMUX_BOOTSTRAP//+/%2B}/bootstrap-aarch64.zip"
      python3 - "$DEPS/termux-bootstrap-aarch64.zip" "$LIBCXX_SO" "$LIBCXX_SHA256" <<'PY'
import hashlib, sys, zipfile
data = zipfile.ZipFile(sys.argv[1]).read("lib/libc++_shared.so")
if hashlib.sha256(data).hexdigest() != sys.argv[3]:
    sys.exit("libc++_shared.so from the Termux archive has an unexpected checksum; "
             "set ANDROID_NDK_HOME (or LIBCXX_SO) to use an NDK copy instead")
with open(sys.argv[2], "wb") as f:
    f.write(data)
PY
      rm -f "$DEPS/termux-bootstrap-aarch64.zip"
    fi
  fi
fi
[ -n "$LIBCXX_SO" ] && [ -f "$LIBCXX_SO" ] || { echo "libc++_shared.so for arm64 not found (LIBCXX_SO='$LIBCXX_SO')"; exit 1; }
[ -f "$MODEL" ] || { echo "Missing $MODEL (see the header of this script)"; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/gen"

echo "== resources and manifest (aapt2)"
aapt2 compile --dir res -o "$OUT/res.zip"
aapt2 link -o "$OUT/base.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml --java "$OUT/gen" \
  --min-sdk-version $MIN_SDK --target-sdk-version 34 -A assets "$OUT/res.zip"

echo "== Java -> class files"
# Java 8 bytecode: Debian/Ubuntu's dx can't desugar lambdas, so the code uses anonymous classes instead.
OCV_JAVA="$OPENCV_SDK/sdk/java/src/org/opencv"
{
  find src vendor/usb-serial-for-android/src "$OUT/gen" -name '*.java'
  for m in core imgproc imgcodecs dnn utils; do find "$OCV_JAVA/$m" -name '*.java'; done
  echo "$OCV_JAVA/android/Utils.java"
} > "$OUT/sources.txt"
javac -source 8 -target 8 -bootclasspath "$ANDROID_JAR" -encoding UTF-8 -nowarn -Xlint:-options \
  -d "$OUT/classes" @"$OUT/sources.txt"

echo "== Android $MIN_SDK API check"
python3 tools/api_check.py "$OUT/classes" "$MIN_JAR" tools/api_allowlist.txt

echo "== class files -> classes.dex"
dalvik-exchange --dex --min-sdk-version=26 --output="$OUT/classes.dex" "$OUT/classes"

echo "== assemble APK"
python3 - "$OUT" "$OPENCV_SDK" "$LIBCXX_SO" <<'PY'
import sys, zipfile
out, sdk, libcxx = sys.argv[1], sys.argv[2], sys.argv[3]
src = zipfile.ZipFile(out + "/base.apk")
dst = zipfile.ZipFile(out + "/unaligned.apk", "w")
for info in src.infolist():
    data = src.read(info)   # read with the entry's own compression before choosing ours
    out_info = zipfile.ZipInfo(info.filename, date_time=info.date_time)
    out_info.external_attr = info.external_attr
    # resources.arsc must be uncompressed for targetSdk >= 30; fonts are already compressed
    stored = info.filename == "resources.arsc" or info.filename.endswith(".woff2")
    out_info.compress_type = zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED
    dst.writestr(out_info, data)
dst.write(out + "/classes.dex", "classes.dex", compress_type=zipfile.ZIP_DEFLATED)
# extractNativeLibs=true, so compressed libraries are fine
dst.write(sdk + "/sdk/native/libs/arm64-v8a/libopencv_java4.so", "lib/arm64-v8a/libopencv_java4.so",
          compress_type=zipfile.ZIP_DEFLATED)
dst.write(libcxx, "lib/arm64-v8a/libc++_shared.so", compress_type=zipfile.ZIP_DEFLATED)
dst.close()
PY

echo "== native library checks"
python3 tools/check_native.py "$OUT/unaligned.apk" "$OUT/classes"

echo "== align and sign"
zipalign -p -f 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -alias robotnode -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KEYPASS" -keypass "$KEYPASS" -dname "CN=Robot Node"
fi
apksigner sign --ks "$KEYSTORE" --ks-pass "pass:$KEYPASS" --key-pass "pass:$KEYPASS" --min-sdk-version $MIN_SDK \
  --v2-signing-enabled true --v3-signing-enabled true --out "$APK" "$OUT/aligned.apk"
apksigner verify --min-sdk-version $MIN_SDK "$APK"
ls -l "$APK"
