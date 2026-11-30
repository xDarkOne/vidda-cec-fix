#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"

# Auto-detect Android SDK
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  for candidate in \
    "$HOME/.local/opt/android-sdk" \
    "$HOME/Android/Sdk" \
    "$HOME/Library/Android/sdk" \
    "/opt/android-sdk" \
    "/usr/local/lib/android/sdk"; do
    if [ -d "$candidate/build-tools" ]; then
      SDK="$candidate"
      break
    fi
  done
fi

if [ -z "$SDK" ] || [ ! -d "$SDK/build-tools" ]; then
  echo "Error: Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT." >&2
  exit 1
fi

# Auto-detect JDK
if [ -z "${JAVA_HOME:-}" ]; then
  if [ -d "$HOME/.local/opt/jdk/bin" ]; then
    export JAVA_HOME="$HOME/.local/opt/jdk"
  elif command -v javac >/dev/null 2>&1; then
    export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
  fi
fi
if [ -n "${JAVA_HOME:-}" ] && [ -d "$JAVA_HOME/bin" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi

# Pick build-tools and platform (prefer android-30, fallback to newest installed)
BT="${ANDROID_BUILD_TOOLS:-$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -n 1)}"
if [ -f "$SDK/platforms/android-30/android.jar" ]; then
  PLATFORM="$SDK/platforms/android-30/android.jar"
else
  PLATFORM="$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1)"
fi

if [ -z "$BT" ] || [ -z "$PLATFORM" ]; then
  echo "Error: Android build-tools or platform android.jar not found in $SDK" >&2
  exit 1
fi

echo "Using SDK: $SDK"
echo "Using build-tools: $(basename "$BT")"
echo "Using platform: $(basename "$(dirname "$PLATFORM")")"

BUILD="$DIR/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/dex" "$BUILD/apk" "$BUILD/res" "$BUILD/jni/lib/arm64-v8a"

echo "1. Compiling resources..."
"$BT/aapt2" compile --dir "$DIR/res" -o "$BUILD/res/compiled.zip"

echo "2. Compiling Java sources..."
javac -Xlint:-options --release 8 -cp "$PLATFORM" -d "$BUILD/classes" \
  "$DIR"/src/dev/vidda/cecfix/*.java

echo "3. Converting to DEX..."
"$BT/d8" --min-api 28 --lib "$PLATFORM" --output "$BUILD/dex" \
  "$BUILD"/classes/dev/vidda/cecfix/*.class

echo "4. Compiling native JNI bridge (libmikcec.so, arm64-v8a)..."
if ! command -v clang >/dev/null 2>&1; then
  echo "Error: clang is required to compile jni/mikcec.c" >&2
  exit 1
fi
clang --target=aarch64-linux-android30 -shared -fPIC -O2 \
  -fno-builtin -fno-stack-protector -nostdlib -fuse-ld=lld \
  -Wl,-soname,libmikcec.so \
  "$DIR/jni/mikcec.c" -o "$BUILD/jni/lib/arm64-v8a/libmikcec.so"

echo "5. Linking manifest & resources with aapt2..."
"$BT/aapt2" link \
  -I "$PLATFORM" \
  --manifest "$DIR/AndroidManifest.xml" \
  "$BUILD/res/compiled.zip" \
  -o "$BUILD/apk/unsigned.apk"

echo "6. Packaging classes.dex & libmikcec.so into APK..."
(cd "$BUILD/dex" && zip -q "$BUILD/apk/unsigned.apk" classes.dex)
(cd "$BUILD/jni" && zip -0 -q "$BUILD/apk/unsigned.apk" lib/arm64-v8a/libmikcec.so)

echo "7. Zipaligning..."
"$BT/zipalign" -p -f 4 "$BUILD/apk/unsigned.apk" "$BUILD/apk/aligned.apk"

KEYSTORE="${KEYSTORE_PATH:-$DIR/debug.keystore}"
if [ ! -f "$KEYSTORE" ]; then
  echo "7. Creating local signing keystore..."
  keytool -genkeypair -noprompt \
    -keystore "$KEYSTORE" -storepass android -keypass android \
    -alias ceckey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=ViddaCecFix,O=Local,C=US"
fi

echo "8. Signing APK..."
"$BT/apksigner" sign \
  --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$DIR/vidda-cec-fix.apk" \
  "$BUILD/apk/aligned.apk"

"$BT/apksigner" verify "$DIR/vidda-cec-fix.apk"
ls -lh "$DIR/vidda-cec-fix.apk"
