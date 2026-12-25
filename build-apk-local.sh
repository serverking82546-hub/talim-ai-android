#!/usr/bin/env bash
set -euo pipefail

# Direct Android SDK build script (zero Maven/network required!)
# Produces a zipaligned, v2+v3 signed APK at dist/talim-ai.apk
# Supports optional persistent signing via:
#   KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD (defaults to KEYSTORE_PASSWORD)
# Falls back safely to an ephemeral debug keystore when KEYSTORE_PATH is unset.

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
BUILD_TOOLS="${SDK}/build-tools/35.0.0"
PLATFORM_JAR="${SDK}/platforms/android-35/android.jar"

VERSION_CODE="8"
VERSION_NAME="1.5.0"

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
  # Strip CR and leading/trailing whitespace, then escape for Java string literal
  val="$(printf '%s' "$val" | tr -d '\r' | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')"
  printf '%s' "$val" | sed 's/\\/\\\\/g; s/"/\\"/g'
}

G_CLIENT_ID="$(get_prop GOOGLE_OAUTH_CLIENT_ID)"
GM_KEY="$(get_prop GEMINI_API_KEY)"
S_URL="$(get_prop SUPABASE_URL)"
S_ANON_KEY="$(get_prop SUPABASE_ANON_KEY)"

USING_RELEASE_KS=false
if [ -n "${KEYSTORE_PATH:-}" ]; then
  if [ ! -s "$KEYSTORE_PATH" ]; then
    echo "ERROR: KEYSTORE_PATH='$KEYSTORE_PATH' does not exist or is empty." >&2
    exit 1
  fi
  if [ -z "${KEYSTORE_PASSWORD:-}" ] || [ -z "${KEY_ALIAS:-}" ]; then
    echo "ERROR: KEYSTORE_PASSWORD and KEY_ALIAS are required when KEYSTORE_PATH is set." >&2
    exit 1
  fi
  USING_RELEASE_KS=true
fi

if [ "$USING_RELEASE_KS" = true ] || [ "${BUILD_TYPE:-}" = "release" ]; then
  BC_DEBUG="false"
  BC_TYPE="release"
else
  BC_DEBUG="true"
  BC_TYPE="debug"
fi

mkdir -p "$OUT/gen/com/talim/ai"
cat > "$OUT/gen/com/talim/ai/BuildConfig.java" <<EOF
package com.talim.ai;
public final class BuildConfig {
    public static final boolean DEBUG = ${BC_DEBUG};
    public static final String APPLICATION_ID = "com.talim.ai";
    public static final String BUILD_TYPE = "${BC_TYPE}";
    public static final int VERSION_CODE = ${VERSION_CODE};
    public static final String VERSION_NAME = "${VERSION_NAME}";
    public static final String DEFAULT_GOOGLE_OAUTH_CLIENT_ID = "${G_CLIENT_ID}";
    public static final String DEFAULT_GEMINI_API_KEY = "${GM_KEY}";
    public static final String DEFAULT_SUPABASE_URL = "${S_URL}";
    public static final String DEFAULT_SUPABASE_ANON_KEY = "${S_ANON_KEY}";
}
EOF

echo "[1/6] Compiling Android resources with aapt2..."
"$BUILD_TOOLS/aapt2" compile \
  --dir "$PROJECT_DIR/app/src/main/res" \
  -o "$OUT/compiled_res/resources.zip"

echo "[2/6] Linking resources, manifest, and assets (v${VERSION_NAME}, code ${VERSION_CODE})..."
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
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME"

echo "[3/6] Compiling Java sources (JDK release 11, buildType=${BC_TYPE})..."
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
if [ "$USING_RELEASE_KS" = true ]; then
  KS="$KEYSTORE_PATH"
  KS_PASS="$KEYSTORE_PASSWORD"
  ALIAS="$KEY_ALIAS"
  KEY_PASS="${KEY_PASSWORD:-$KEYSTORE_PASSWORD}"
  echo "Signing mode: Persistent release keystore (alias=${ALIAS})"
else
  KS="$OUT/debug.keystore"
  KS_PASS="android"
  ALIAS="androiddebugkey"
  KEY_PASS="android"
  echo "Signing mode: Ephemeral debug keystore (set KEYSTORE_PATH/PASSWORD/ALIAS for persistent SHA-1)"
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

CERT_OUT="$("$BUILD_TOOLS/apksigner" verify --verbose --print-certs "$DIST/talim-ai.apk")"
echo "$CERT_OUT"

format_fp() {
  printf '%s' "$1" | tr '[:lower:]' '[:upper:]' | sed 's/../&:/g; s/:$//'
}
SHA1_RAW="$(printf '%s\n' "$CERT_OUT" | awk '/certificate SHA-1 digest:/{print $NF; exit}')"
SHA256_RAW="$(printf '%s\n' "$CERT_OUT" | awk '/certificate SHA-256 digest:/{print $NF; exit}')"
SHA1_FMT="$(format_fp "$SHA1_RAW")"
SHA256_FMT="$(format_fp "$SHA256_RAW")"

echo "------------------------------------------------------------"
echo "Package:    com.talim.ai (v${VERSION_NAME}, versionCode ${VERSION_CODE})"
echo "OAuth ID:   $([ -n "$G_CLIENT_ID" ] && echo 'Pre-filled from GOOGLE_OAUTH_CLIENT_ID' || echo 'Not set (override in-app under Profile -> Backup)')"
echo "APK SHA-1:   ${SHA1_FMT}"
echo "APK SHA-256: ${SHA256_FMT}"
echo "------------------------------------------------------------"

ls -lh "$DIST/talim-ai.apk"
echo "SUCCESS: Built $DIST/talim-ai.apk"
