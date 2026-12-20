#!/usr/bin/env bash
# Prepare the instabox Android emulator for a Kuma Remote test round.
# Run this INSIDE the box (instabox exec / ssh), not on the dev machine.
#
# Usage:
#   run-emulator-test.sh [options] <path-to-apk>
#   run-emulator-test.sh --check-only
#
# Options:
#   --check-only        Only verify emulator, tools, and network facts.
#   --no-install        Skip adb install (APK already installed).
#   --no-accessibility  Skip enabling the accessibility service.
#   --no-launch         Do not launch the app at the end.
#   --record SECONDS    After setup, screenrecord for SECONDS to /tmp/demo.mp4
#                       (drive the UI from another shell while it records).
#   --screenshot PATH   Save one screenshot to PATH (box path) at the end.
#   --port PORT         Relay/controller port to report in pairing hints
#                       (default 8787).
#
# Environment:
#   PACKAGE             App package (default id.kumadigital.kumaremote).
#   SERVICE             Accessibility service component
#                       (default $PACKAGE/$PACKAGE.ControlAccessibilityService).
set -euo pipefail

PACKAGE="${PACKAGE:-id.kumadigital.kumaremote}"
SERVICE="${SERVICE:-$PACKAGE/$PACKAGE.ControlAccessibilityService}"
PORT=8787
CHECK_ONLY=0
DO_INSTALL=1
DO_ACCESSIBILITY=1
DO_LAUNCH=1
RECORD_SECONDS=""
SCREENSHOT=""
APK=""

while [ $# -gt 0 ]; do
  case "$1" in
    --check-only) CHECK_ONLY=1 ;;
    --no-install) DO_INSTALL=0 ;;
    --no-accessibility) DO_ACCESSIBILITY=0 ;;
    --no-launch) DO_LAUNCH=0 ;;
    --record) RECORD_SECONDS="${2:?--record needs seconds}"; shift ;;
    --screenshot) SCREENSHOT="${2:?--screenshot needs a path}"; shift ;;
    --port) PORT="${2:?--port needs a port}"; shift ;;
    -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
    --) shift; APK="${1:-}"; break ;;
    -*) echo "unknown option: $1" >&2; exit 2 ;;
    *) APK="$1" ;;
  esac
  shift
done

log() { printf '== %s\n' "$*"; }

command -v adb >/dev/null || { echo "adb not found; run this inside the instabox android box" >&2; exit 1; }

log "waiting for emulator"
adb wait-for-device
for _ in $(seq 1 60); do
  [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ] && break
  sleep 2
done
adb devices -l
echo "android: $(adb shell getprop ro.build.version.release | tr -d '\r') (sdk $(adb shell getprop ro.build.version.sdk | tr -d '\r'))"
echo "abi:     $(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
echo "screen:  $(adb shell wm size | tr -d '\r')"

# The emulator is redroid on the Docker bridge: the box host is docker0.
HOST_IP="$(ip -4 -o addr show docker0 2>/dev/null | awk '{split($4,a,"/"); print a[1]}')"
ANDROID_IP="$(adb shell ip -4 -o addr show eth0 2>/dev/null | awk '{split($4,a,"/"); print a[1]}' | tr -d '\r')"
echo "host ip (docker0): ${HOST_IP:-unknown}"
echo "android ip (eth0): ${ANDROID_IP:-unknown}"
if [ -n "$HOST_IP" ]; then
  echo "pairing target for the app: ws://$HOST_IP:$PORT"
  echo "note: 10.0.2.2 does not exist on redroid, and adb reverse was"
  echo "      unreliable in testing; use the docker0 address above."
fi

log "box tools"
for tool in node python3 curl ffmpeg; do
  if command -v "$tool" >/dev/null; then
    echo "$tool: $($tool --version 2>&1 | head -1)"
  else
    echo "$tool: NOT INSTALLED"
  fi
done
python3 -c 'import cryptography' 2>/dev/null \
  && echo "python cryptography: present" \
  || echo "python cryptography: missing (use a venv if the controller needs it)"

if [ "$CHECK_ONLY" = "1" ]; then
  log "check-only done"
  exit 0
fi

if [ "$DO_INSTALL" = "1" ]; then
  [ -n "$APK" ] || { echo "usage: $0 [options] <path-to-apk>   (or --check-only)" >&2; exit 2; }
  [ -f "$APK" ] || { echo "APK not found: $APK" >&2; exit 1; }
  log "installing $APK"
  adb install -r "$APK"
fi

adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true

if [ "$DO_ACCESSIBILITY" = "1" ]; then
  log "enabling accessibility service $SERVICE"
  # Writing the secure setting over adb bypasses the restricted-settings
  # UI block for sideloaded apps. Keep other enabled services intact.
  CURRENT="$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
  case ":$CURRENT:" in
    *":$SERVICE:"*) echo "already enabled" ;;
    *)
      if [ -z "$CURRENT" ] || [ "$CURRENT" = "null" ]; then
        adb shell settings put secure enabled_accessibility_services "$SERVICE"
      else
        adb shell settings put secure enabled_accessibility_services "$CURRENT:$SERVICE"
      fi
      ;;
  esac
  adb shell settings put secure accessibility_enabled 1
  echo "enabled_accessibility_services=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
  echo "accessibility_enabled=$(adb shell settings get secure accessibility_enabled | tr -d '\r')"
fi

if [ "$DO_LAUNCH" = "1" ]; then
  log "launching $PACKAGE"
  adb shell monkey -p "$PACKAGE" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 \
    || echo "launch failed; start the app manually"
fi

if [ -n "$SCREENSHOT" ]; then
  log "screenshot -> $SCREENSHOT"
  adb exec-out screencap -p > "$SCREENSHOT"
  ls -l "$SCREENSHOT"
fi

if [ -n "$RECORD_SECONDS" ]; then
  log "screenrecording ${RECORD_SECONDS}s -> /tmp/demo.mp4 (drive the UI now)"
  adb shell rm -f /sdcard/demo.mp4
  adb shell screenrecord --time-limit "$RECORD_SECONDS" /sdcard/demo.mp4
  adb pull /sdcard/demo.mp4 /tmp/demo.mp4
  ls -l /tmp/demo.mp4
  echo "pull it out with: instabox pull <box> /tmp/demo.mp4 ./demo.mp4"
fi

log "ready"
echo "relay/controller on this host should bind 0.0.0.0:$PORT;"
echo "the app pairs to ws://${HOST_IP:-<docker0-ip>}:$PORT"
