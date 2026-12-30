#!/usr/bin/env bash
# Idempotent ADB setup script for Daylight DC-1 (Sol:OS Android 13) or DC-1-geometry AVD.
# Enables Android 13 Freeform windowing, installs the APK, grants overlay/usage/notification/
# accessibility permissions non-destructively, sets up loopback forwarding, and starts the
# BubblesControlPlaneService.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

PKG="com.daylight.solos.bubbles"
APK_PATH="${APK_PATH:-${REPO_ROOT}/app/build/outputs/apk/debug/app-debug.apk}"
PORT="${SOLOS_BUBBLES_PORT:-8765}"
SERIAL="${ADB_SERIAL:-}"
SKIP_INSTALL=0

usage() {
  cat <<EOF
Usage: $(basename "$0") [-s <adb-serial>] [-a <apk-path>] [-p <port>] [--skip-install]

Options:
  -s, --serial <serial>   Target specific ADB device serial (e.g. JMBR00380, JMBR00405, emulator-5554)
  -a, --apk <path>        Path to APK (default: app/build/outputs/apk/debug/app-debug.apk)
  -p, --port <port>       Loopback control plane port (default: 8765)
      --skip-install      Skip APK installation (only configure settings/permissions/forward)
  -h, --help              Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    -s|--serial) SERIAL="$2"; shift 2 ;;
    -a|--apk) APK_PATH="$2"; shift 2 ;;
    -p|--port) PORT="$2"; shift 2 ;;
    --skip-install) SKIP_INSTALL=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage; exit 2 ;;
  esac
done

ADB=(adb)
if [[ -n "${SERIAL}" ]]; then
  ADB+=(-s "${SERIAL}")
fi

echo "==> Checking ADB connectivity..."
"${ADB[@]}" get-state >/dev/null
DEVICE_MODEL="$("${ADB[@]}" shell getprop ro.product.model | tr -d '\r')"
ANDROID_SDK="$("${ADB[@]}" shell getprop ro.build.version.sdk | tr -d '\r')"
echo "    Connected device: ${DEVICE_MODEL} (API ${ANDROID_SDK})"

echo "==> Enabling Android 13 Freeform & Multi-Window flags (idempotent)..."
"${ADB[@]}" shell settings put global enable_freeform_support 1
"${ADB[@]}" shell settings put global force_resizable_activities 1
"${ADB[@]}" shell settings put global enable_non_resizable_multi_window 1

if [[ "${SKIP_INSTALL}" -eq 0 ]]; then
  if [[ ! -f "${APK_PATH}" ]]; then
    echo "ERROR: APK not found at ${APK_PATH}. Build with ./gradlew :app:assembleDebug first." >&2
    exit 1
  fi
  echo "==> Installing ${APK_PATH}..."
  "${ADB[@]}" install -r -g "${APK_PATH}"
fi

echo "==> Granting SYSTEM_ALERT_WINDOW, PACKAGE_USAGE_STATS, and POST_NOTIFICATIONS..."
"${ADB[@]}" shell appops set "${PKG}" SYSTEM_ALERT_WINDOW allow
"${ADB[@]}" shell appops set "${PKG}" GET_USAGE_STATS allow
"${ADB[@]}" shell pm grant "${PKG}" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

echo "==> Enabling BubbleNotificationListenerService..."
NLS_COMPONENT="${PKG}/.bridge.BubbleNotificationListenerService"
"${ADB[@]}" shell cmd notification allow_listener "${NLS_COMPONENT}"

echo "==> Enabling WorkspaceAccessibilityService (non-destructive merge)..."
A11Y_COMPONENT="${PKG}/.bridge.WorkspaceAccessibilityService"
CURRENT_A11Y="$("${ADB[@]}" shell settings get secure enabled_accessibility_services | tr -d '\r')"
if [[ -z "${CURRENT_A11Y}" || "${CURRENT_A11Y}" == "null" ]]; then
  NEW_A11Y="${A11Y_COMPONENT}"
elif [[ ":${CURRENT_A11Y}:" == *":${A11Y_COMPONENT}:"* ]]; then
  NEW_A11Y="${CURRENT_A11Y}"
else
  NEW_A11Y="${CURRENT_A11Y}:${A11Y_COMPONENT}"
fi
"${ADB[@]}" shell settings put secure enabled_accessibility_services "${NEW_A11Y}"
"${ADB[@]}" shell settings put secure accessibility_enabled 1

echo "==> Forwarding loopback HTTP control plane (tcp:${PORT} -> tcp:${PORT})..."
"${ADB[@]}" forward "tcp:${PORT}" "tcp:${PORT}"

echo "==> Starting BubblesControlPlaneService via exported AdbBroadcastReceiver..."
"${ADB[@]}" shell am broadcast \
  -a "${PKG}.ACTION_RPC" \
  -p "${PKG}" \
  --es control start_overlay >/dev/null

echo "==> Verifying loopback health check at http://127.0.0.1:${PORT}/health..."
for i in 1 2 3 4 5; do
  if curl -fsS "http://127.0.0.1:${PORT}/health" 2>/dev/null; then
    echo ""
    echo "==> Sol:OS Bubbles setup complete!"
    exit 0
  fi
  sleep 0.5
done

echo "WARNING: Service started, but http://127.0.0.1:${PORT}/health did not respond yet." >&2
echo "         Inspect logs with: ${ADB[*]} logcat -s SolOsBubbles:* SolOsBubblesEvent:* SolOsBubblesRpc:*" >&2
exit 1
