#!/bin/bash
# Manual Android build (no Gradle, no external libraries):
# aapt2 + javac + d8 + zipalign + apksigner.
#
# Toolchain lookup:
#   JDK:  $JAVA_HOME, else ~/workspace/tools/jdk-21.0.13.1+2, else javac on PATH
#   SDK:  $ANDROID_HOME, else $ANDROID_SDK_ROOT,
#         else ~/workspace/tools/android-sdk, else ~/Android/Sdk
#
# Signing:
#   Set KUMA_KEYSTORE and KUMA_KEYSTORE_PASS (and optionally
#   KUMA_KEY_ALIAS, default "kumaremote") to sign with your own key.
#   Without them, a local debug keystore is generated at
#   local-debug.keystore with a random password stored next to it in
#   local-debug.keystore.pass (chmod 600). Both files are local only:
#   never commit or share them.
#
# Output: build/kuma-remote.apk
set -euo pipefail
cd "$(dirname "$0")"

# ----- JDK -----
if [ -z "${JAVA_HOME:-}" ] && [ -x "$HOME/workspace/tools/jdk-21.0.13.1+2/bin/javac" ]; then
  JAVA_HOME="$HOME/workspace/tools/jdk-21.0.13.1+2"
fi
if [ -z "${JAVA_HOME:-}" ] && command -v javac >/dev/null 2>&1; then
  JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; then
  echo "error: no JDK found. Install JDK 17+ and set JAVA_HOME." >&2
  exit 1
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

# ----- Android SDK -----
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ] && [ -d "$HOME/workspace/tools/android-sdk" ]; then
  SDK="$HOME/workspace/tools/android-sdk"
fi
if [ -z "$SDK" ] && [ -d "$HOME/Android/Sdk" ]; then
  SDK="$HOME/Android/Sdk"
fi
if [ -z "$SDK" ] || [ ! -d "$SDK/build-tools" ] || [ ! -d "$SDK/platforms" ]; then
  echo "error: no Android SDK found. Install the SDK command-line tools," >&2
  echo "       a platform (android-34 or newer) and build-tools, then set" >&2
  echo "       ANDROID_HOME or ANDROID_SDK_ROOT." >&2
  exit 1
fi
# Newest build-tools and platform installed. d8 from build-tools 34 can
# fail on classes produced by JDK 21, so prefer the newest available.
BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -n 1)"
BT="${BT%/}"
ANDROID_JAR="$(ls "$SDK"/platforms/*/android.jar 2>/dev/null | sort -V | tail -n 1)"
if [ -z "$ANDROID_JAR" ]; then
  echo "error: no platform android.jar under $SDK/platforms" >&2
  exit 1
fi
for tool in aapt2 d8 zipalign apksigner; do
  if [ ! -x "$BT/$tool" ]; then
    echo "error: $BT/$tool not found" >&2
    exit 1
  fi
done

APP=app/src/main
OUT=build
rm -rf "$OUT"
mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes" "$OUT/dex"

# Resources + manifest -> base APK + R.java
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$ANDROID_JAR" \
  --manifest "$APP/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 30 --target-sdk-version 34 \
  --version-code 4 --version-name 0.2.0 \
  "$OUT/res/res.zip"

# Java sources
find "$APP/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -source 11 -target 11 -cp "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt"

# Dex
jar cf "$OUT/classes.jar" -C "$OUT/classes" .
"$BT/d8" --lib "$ANDROID_JAR" --min-api 30 --output "$OUT/dex" "$OUT/classes.jar"

# Package
cp "$OUT/base.apk" "$OUT/unsigned.apk"
if command -v zip >/dev/null 2>&1; then
  (cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex)
else
  python3 - "$OUT/unsigned.apk" "$OUT/dex/classes.dex" <<'PYEOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "a", zipfile.ZIP_DEFLATED) as apk:
    apk.write(sys.argv[2], "classes.dex")
PYEOF
fi
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

# ----- Signing -----
if [ -n "${KUMA_KEYSTORE:-}" ]; then
  if [ -z "${KUMA_KEYSTORE_PASS:-}" ]; then
    echo "error: KUMA_KEYSTORE is set but KUMA_KEYSTORE_PASS is not." >&2
    exit 1
  fi
  KEYSTORE="$KUMA_KEYSTORE"
  KEYSTORE_PASS="$KUMA_KEYSTORE_PASS"
  KEY_ALIAS="${KUMA_KEY_ALIAS:-kumaremote}"
else
  KEYSTORE="local-debug.keystore"
  KEY_ALIAS="kumaremote-debug"
  PASS_FILE="local-debug.keystore.pass"
  if [ -f "$KEYSTORE" ] && [ ! -f "$PASS_FILE" ]; then
    echo "error: $KEYSTORE exists but $PASS_FILE is missing." >&2
    echo "       Delete both files to generate a fresh debug key, or set" >&2
    echo "       KUMA_KEYSTORE / KUMA_KEYSTORE_PASS / KUMA_KEY_ALIAS." >&2
    exit 1
  fi
  if [ ! -f "$PASS_FILE" ]; then
    ( umask 077
      head -c 32 /dev/urandom | base64 | tr -d '\n' > "$PASS_FILE" )
    chmod 600 "$PASS_FILE"
  fi
  KEYSTORE_PASS="$(cat "$PASS_FILE")"
  if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" -alias "$KEY_ALIAS" \
      -keyalg RSA -keysize 2048 -validity 10000 \
      -storepass "$KEYSTORE_PASS" -keypass "$KEYSTORE_PASS" \
      -dname "CN=Kuma Remote Debug" >/dev/null 2>&1
    chmod 600 "$KEYSTORE"
    echo "generated local debug keystore: $KEYSTORE (do not commit it)"
  fi
fi

"$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KEYSTORE_PASS" --key-pass "pass:$KEYSTORE_PASS" \
  --out "$OUT/kuma-remote.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify "$OUT/kuma-remote.apk"

echo "built: $OUT/kuma-remote.apk"
ls -la "$OUT/kuma-remote.apk"
if command -v sha256sum >/dev/null 2>&1; then
  sha256sum "$OUT/kuma-remote.apk"
fi
