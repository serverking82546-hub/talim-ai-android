#!/usr/bin/env bash
set -euo pipefail

# Direct Android SDK build script (zero Maven/network required!)
# Produces a zipaligned, v1+v2+v3 signed APK at dist/talim-ai.apk

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
BUILD_TOOLS="${SDK}/build-tools/35.0.0"
PLATFORM_JAR="${SDK}/platforms/android-35/android.jar"

if [ ! -f "$PLATFORM_JAR" ]; then
  echo "Missing $PLATFORM_JAR"
  exit 1
fi
if [ ! -x "$BUILD_TOOLS/aapt2" ]; then
  echo "Missing $BUILD_TOOLS/aapt2"
  exit 1
fi

OUT="$PROJECT_DIR/build-local"
DIST="$PROJECT_DIR/dist"
rm -rf "$OUT" "$DIST"
mkdir -p "$OUT/compiled_res" "$OUT/gen" "$OUT/classes" "$OUT/dex" "$DIST"

# Read optional defaults from env or local.properties (never commit real secrets!)
get_prop() {
  local key="$1"
  local val="${!key:-}"
  if [ -z "$val" ] && [ -f "$PROJECT_DIR/local.properties" ]; then
    val="$(grep -E "^${key}=" "$PROJECT_DIR/local.properties" | head -n1 | cut -d'=' -f2- || true)"
  fi
  printf '%s' "$val" | sed 's/\\/\\\\/g; s/"/\\"/g'
}

SB_URL="$(get_prop SUPABASE_URL)"
SB_KEY="$(get_prop SUPABASE_ANON_KEY)"
GM_KEY="$(get_prop GEMINI_API_KEY)"

mkdir -p "$OUT/gen/com/talim/ai"
cat > "$OUT/gen/com/talim/ai/BuildConfig.java" <<EOF
package com.talim.ai;
public final class BuildConfig {
    public static final boolean DEBUG = true;
    public static final String APPLICATION_ID = "com.talim.ai";
    public static final String BUILD_TYPE = "debug";
    public static final int VERSION_CODE = 2;
    public static final String VERSION_NAME = "1.1.0";
    public static final String DEFAULT_SUPABASE_URL = "${SB_URL}";
    public static final String DEFAULT_SUPABASE_ANON_KEY = "${SB_KEY}";
    public static final String DEFAULT_GEMINI_API_KEY = "${GM_KEY}";
}
EOF

echo "[1/6] Compiling Android resources with aapt2..."
"$BUILD_TOOLS/aapt2" compile \
  --dir "$PROJECT_DIR/app/src/main/res" \
  -o "$OUT/compiled_res/resources.zip"

echo "[2/6] Linking resources, manifest, and assets..."
"$BUILD_TOOLS/aapt2" link \
  -o "$OUT/unsigned-unaligned.apk" \
  -I "$PLATFORM_JAR" \
  --manifest "$PROJECT_DIR/app/src/main/AndroidManifest.xml" \
  --java "$OUT/gen" \
  -A "$PROJECT_DIR/app/src/main/assets" \
  "$OUT/compiled_res/resources.zip" \
  --auto-add-overlay \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code 2 \
  --version-name 1.1.0

echo "[3/6] Compiling Java sources (JDK release 11)..."
mapfile -t JAVA_FILES < <(find "$PROJECT_DIR/app/src/main/java" "$OUT/gen" -name "*.java" | sort)
javac --release 11 \
  -Xlint:-deprecation \
  -classpath "$PLATFORM_JAR" \
  -d "$OUT/classes" \
  "${JAVA_FILES[@]}"

echo "[4/6] Converting bytecode to DEX with d8..."
mapfile -t CLASS_FILES < <(find "$OUT/classes" -name "*.class" | sort)
"$BUILD_TOOLS/d8" \
  --min-api 26 \
  --lib "$PLATFORM_JAR" \
  --output "$OUT/dex" \
  "${CLASS_FILES[@]}"

echo "[5/6] Packaging classes.dex & aligning APK..."
cp "$OUT/unsigned-unaligned.apk" "$OUT/with-dex.apk"
(cd "$OUT/dex" && zip -q -u "$OUT/with-dex.apk" classes*.dex)
"$BUILD_TOOLS/zipalign" -f -p 4 "$OUT/with-dex.apk" "$OUT/aligned.apk"

echo "[6/6] Signing APK with apksigner..."
KS="${KEYSTORE_PATH:-$OUT/debug.keystore}"
KS_PASS="${KEYSTORE_PASSWORD:-android}"
ALIAS="${KEY_ALIAS:-androiddebugkey}"
KEY_PASS="${KEY_PASSWORD:-android}"

if [ ! -f "$KS" ]; then
  keytool -genkeypair -v \
    -keystore "$KS" \
    -storepass "$KS_PASS" \
    -alias "$ALIAS" \
    -keypass "$KEY_PASS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Talim AI,O=Talim,C=IN" >/dev/null 2>&1
fi

"$BUILD_TOOLS/apksigner" sign \
  --ks "$KS" \
  --ks-pass "pass:$KS_PASS" \
  --ks-key-alias "$ALIAS" \
  --key-pass "pass:$KEY_PASS" \
  --out "$DIST/talim-ai.apk" \
  "$OUT/aligned.apk"

"$BUILD_TOOLS/apksigner" verify --verbose "$DIST/talim-ai.apk"
ls -lh "$DIST/talim-ai.apk"
echo "SUCCESS: Built $DIST/talim-ai.apk"
