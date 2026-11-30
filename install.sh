#!/usr/bin/env bash
set -euo pipefail

if [ $# -lt 1 ]; then
  echo "Usage: $0 <projector-ip[:port]> [apk-path]" >&2
  echo "Example: $0 192.168.1.100" >&2
  exit 1
fi

TARGET="$1"
if [[ "$TARGET" != *:* ]]; then
  TARGET="${TARGET}:5555"
fi

DIR="$(cd "$(dirname "$0")" && pwd)"
APK="${2:-$DIR/vidda-cec-fix.apk}"

if [ ! -f "$APK" ]; then
  echo "APK not found at $APK — building first..."
  bash "$DIR/build.sh"
fi

echo "Connecting to $TARGET..."
adb connect "$TARGET"

ADB="adb -s $TARGET"

echo "Installing $APK..."
$ADB install -r "$APK"

echo "Adding dev.vidda.cecfix to Doze whitelist..."
$ADB shell dumpsys deviceidle whitelist +dev.vidda.cecfix

echo "Enabling CecFixAccessibilityService (preserving existing services)..."
SVC="dev.vidda.cecfix/dev.vidda.cecfix.CecFixAccessibilityService"
CUR="$($ADB shell settings get secure enabled_accessibility_services | tr -d '\r\n')"
if [ -z "$CUR" ] || [ "$CUR" = "null" ]; then
  $ADB shell settings put secure enabled_accessibility_services "$SVC"
elif [[ "$CUR" != *"$SVC"* ]]; then
  $ADB shell settings put secure enabled_accessibility_services "${CUR}:${SVC}"
fi
$ADB shell settings put secure accessibility_enabled 1

sleep 2
echo "Verifying daemon status..."
$ADB shell "ps -ef | grep '[c]ecfix'"
$ADB shell dumpsys activity service dev.vidda.cecfix/.CecFixService | head -n 12
echo "Done!"
