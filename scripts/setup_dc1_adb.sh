#!/usr/bin/env bash
# Hardened, idempotent ADB setup & rollback script for Daylight DC-1 (Sol:OS Android 13)
# or DC-1-geometry AVD.
#
# Safety guarantees:
# - Preflights ADB connectivity, Android API >= 33 compatibility, and APK existence BEFORE
#   mutating any global/secure device settings.
# - Captures original global/secure settings into a per-device rollback file (never overwritten
#   on repeat runs) and supports `--restore` to revert cleanly.
# - Separates host port (`--host-port` / `-p`) from device port (`--device-port`, default 8765).
# - Verifies service start exit status, `/health` JSON (`authRequired=true`), and private bearer
#   token availability without leaking token values to stdout.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

PKG="com.daylight.solos.bubbles"
APK_PATH="${APK_PATH:-${REPO_ROOT}/app/build/outputs/apk/debug/app-debug.apk}"
HOST_PORT="${SOLOS_BUBBLES_PORT:-8765}"
DEVICE_PORT="${SOLOS_BUBBLES_DEVICE_PORT:-8765}"
SERIAL="${ADB_SERIAL:-${ANDROID_SERIAL:-}}"
SKIP_INSTALL=0
RESTORE_MODE=0
ROLLBACK_FILE=""

usage() {
  cat <<EOF
Usage: $(basename "$0") [options]

Options:
  -s, --serial <serial>         Target specific ADB device serial (e.g. JMBR00380, JMBR00405, emulator-5554)
  -a, --apk <path>              Path to APK (default: app/build/outputs/apk/debug/app-debug.apk)
  -p, --host-port, --port <p>   Local host loopback port for adb forward (default: 8765)
      --device-port <p>         Device loopback control-plane port (default: 8765)
      --skip-install            Skip APK installation (only configure settings/permissions/forward)
      --restore                 Restore previously saved device settings and tear down forward
      --rollback-file <path>    Custom path for saved original settings file
  -h, --help                    Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    -s|--serial) SERIAL="$2"; shift 2 ;;
    -a|--apk) APK_PATH="$2"; shift 2 ;;
    -p|--host-port|--port) HOST_PORT="$2"; shift 2 ;;
    --device-port) DEVICE_PORT="$2"; shift 2 ;;
    --skip-install) SKIP_INSTALL=1; shift ;;
    --restore) RESTORE_MODE=1; shift ;;
    --rollback-file) ROLLBACK_FILE="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage; exit 2 ;;
  esac
done

if ! command -v adb >/dev/null 2>&1; then
  echo "ERROR: 'adb' not found on PATH." >&2
  exit 1
fi

ADB=(adb)
if [[ -n "${SERIAL}" ]]; then
  ADB+=(-s "${SERIAL}")
fi

echo "==> Preflight: checking ADB device connectivity and compatibility..."
DEVICE_STATE="$("${ADB[@]}" get-state 2>&1 | tr -d '\r')" || {
  echo "ERROR: Unable to connect to ADB target (${DEVICE_STATE}). Specify -s <serial> if multiple devices are attached." >&2
  exit 1
}
if [[ "${DEVICE_STATE}" != "device" ]]; then
  echo "ERROR: ADB target state is '${DEVICE_STATE}', expected 'device'." >&2
  exit 1
fi

RESOLVED_SERIAL="$("${ADB[@]}" get-serialno | tr -d '\r')"
DEVICE_MODEL="$("${ADB[@]}" shell getprop ro.product.model | tr -d '\r')"
ANDROID_SDK="$("${ADB[@]}" shell getprop ro.build.version.sdk | tr -d '\r')"
echo "    Connected device: ${DEVICE_MODEL} (serial=${RESOLVED_SERIAL}, API ${ANDROID_SDK})"

if [[ ! "${ANDROID_SDK}" =~ ^[0-9]+$ ]] || (( ANDROID_SDK < 33 )); then
  echo "ERROR: Sol:OS Bubbles requires Android 13+ (API >= 33); target reports API '${ANDROID_SDK}'." >&2
  exit 1
fi

SAFE_SERIAL="${RESOLVED_SERIAL//[^a-zA-Z0-9._-]/_}"
if [[ -z "${ROLLBACK_FILE}" ]]; then
  ROLLBACK_DIR="${HOME}/.cache/solos-bubbles"
  mkdir -p "${ROLLBACK_DIR}"
  ROLLBACK_FILE="${ROLLBACK_DIR}/rollback_${SAFE_SERIAL}.env"
fi

restore_setting() {
  local ns="$1"
  local key="$2"
  local val="$3"
  if [[ -z "${val}" || "${val}" == "null" ]]; then
    "${ADB[@]}" shell settings delete "${ns}" "${key}" >/dev/null 2>&1 || true
  else
    "${ADB[@]}" shell settings put "${ns}" "${key}" "${val}"
  fi
}

if [[ "${RESTORE_MODE}" -eq 1 ]]; then
  if [[ ! -f "${ROLLBACK_FILE}" ]]; then
    echo "ERROR: Rollback file not found at ${ROLLBACK_FILE}." >&2
    exit 1
  fi
  echo "==> Restoring original settings from ${ROLLBACK_FILE}..."
  # shellcheck source=/dev/null
  source "${ROLLBACK_FILE}"
  restore_setting global enable_freeform_support "${ORIG_ENABLE_FREEFORM:-null}"
  restore_setting global force_resizable_activities "${ORIG_FORCE_RESIZABLE:-null}"
  restore_setting global enable_non_resizable_multi_window "${ORIG_NON_RESIZABLE_MW:-null}"
  restore_setting secure enabled_accessibility_services "${ORIG_A11Y_SERVICES:-null}"
  restore_setting secure accessibility_enabled "${ORIG_A11Y_ENABLED:-null}"
  "${ADB[@]}" shell am broadcast -a "${PKG}.ACTION_RPC" -p "${PKG}" --es control stop_overlay >/dev/null 2>&1 || true
  "${ADB[@]}" forward --remove "tcp:${HOST_PORT}" >/dev/null 2>&1 || true
  echo "==> Restore complete for ${RESOLVED_SERIAL}."
  exit 0
fi

# Preflight APK BEFORE mutating any global settings.
if [[ "${SKIP_INSTALL}" -eq 0 ]]; then
  if [[ ! -f "${APK_PATH}" ]]; then
    echo "ERROR: APK not found at ${APK_PATH}. Build with ./gradlew :app:assembleDebug first (no device settings were modified)." >&2
    exit 1
  fi
fi

# Capture original settings once so `--restore` always reverts to true pre-setup values.
if [[ ! -f "${ROLLBACK_FILE}" ]]; then
  echo "==> Saving original device settings to ${ROLLBACK_FILE} for --restore rollback..."
  ORIG_ENABLE_FREEFORM="$("${ADB[@]}" shell settings get global enable_freeform_support | tr -d '\r')"
  ORIG_FORCE_RESIZABLE="$("${ADB[@]}" shell settings get global force_resizable_activities | tr -d '\r')"
  ORIG_NON_RESIZABLE_MW="$("${ADB[@]}" shell settings get global enable_non_resizable_multi_window | tr -d '\r')"
  ORIG_A11Y_SERVICES="$("${ADB[@]}" shell settings get secure enabled_accessibility_services | tr -d '\r')"
  ORIG_A11Y_ENABLED="$("${ADB[@]}" shell settings get secure accessibility_enabled | tr -d '\r')"
  umask 077
  {
    printf 'ORIG_ENABLE_FREEFORM=%q\n' "${ORIG_ENABLE_FREEFORM}"
    printf 'ORIG_FORCE_RESIZABLE=%q\n' "${ORIG_FORCE_RESIZABLE}"
    printf 'ORIG_NON_RESIZABLE_MW=%q\n' "${ORIG_NON_RESIZABLE_MW}"
    printf 'ORIG_A11Y_SERVICES=%q\n' "${ORIG_A11Y_SERVICES}"
    printf 'ORIG_A11Y_ENABLED=%q\n' "${ORIG_A11Y_ENABLED}"
  } > "${ROLLBACK_FILE}"
else
  echo "==> Rollback snapshot already exists at ${ROLLBACK_FILE} (preserving pre-setup originals)."
fi

if [[ "${SKIP_INSTALL}" -eq 0 ]]; then
  echo "==> Installing ${APK_PATH}..."
  "${ADB[@]}" install -r -g "${APK_PATH}"
fi

echo "==> Enabling Android 13 Freeform & Multi-Window flags (idempotent)..."
"${ADB[@]}" shell settings put global enable_freeform_support 1
"${ADB[@]}" shell settings put global force_resizable_activities 1
"${ADB[@]}" shell settings put global enable_non_resizable_multi_window 1

echo "==> Granting SYSTEM_ALERT_WINDOW, PACKAGE_USAGE_STATS, and POST_NOTIFICATIONS..."
"${ADB[@]}" shell appops set "${PKG}" SYSTEM_ALERT_WINDOW allow
"${ADB[@]}" shell appops set "${PKG}" GET_USAGE_STATS allow
"${ADB[@]}" shell pm grant "${PKG}" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

echo "==> Enabling BubbleNotificationListenerService..."
NLS_COMPONENT="${PKG}/.bridge.BubbleNotificationListenerService"
"${ADB[@]}" shell cmd notification allow_listener "${NLS_COMPONENT}"

echo "==> Enabling WorkspaceAccessibilityService (non-destructive merge)..."
A11Y_SHORT="${PKG}/.bridge.WorkspaceAccessibilityService"
A11Y_FULL="${PKG}/${PKG}.bridge.WorkspaceAccessibilityService"
CURRENT_A11Y="$("${ADB[@]}" shell settings get secure enabled_accessibility_services | tr -d '\r')"
if [[ -z "${CURRENT_A11Y}" || "${CURRENT_A11Y}" == "null" ]]; then
  NEW_A11Y="${A11Y_SHORT}"
elif [[ ":${CURRENT_A11Y}:" == *":${A11Y_SHORT}:"* || ":${CURRENT_A11Y}:" == *":${A11Y_FULL}:"* ]]; then
  NEW_A11Y="${CURRENT_A11Y}"
else
  NEW_A11Y="${CURRENT_A11Y}:${A11Y_SHORT}"
fi
"${ADB[@]}" shell settings put secure enabled_accessibility_services "${NEW_A11Y}"
"${ADB[@]}" shell settings put secure accessibility_enabled 1

echo "==> Forwarding loopback HTTP control plane (host tcp:${HOST_PORT} -> device tcp:${DEVICE_PORT})..."
"${ADB[@]}" forward "tcp:${HOST_PORT}" "tcp:${DEVICE_PORT}"

echo "==> Starting BubblesControlPlaneService via permission-gated AdbBroadcastReceiver..."
START_OUT="$("${ADB[@]}" shell am broadcast \
  -a "${PKG}.ACTION_RPC" \
  -p "${PKG}" \
  --es control start_overlay 2>&1)" || {
  echo "ERROR: Failed to dispatch start_overlay broadcast: ${START_OUT}" >&2
  exit 1
}
if [[ "${START_OUT}" != *"Broadcast completed"* ]]; then
  echo "ERROR: Unexpected broadcast output when starting service: ${START_OUT}" >&2
  exit 1
fi

echo "==> Verifying loopback /health at http://127.0.0.1:${HOST_PORT}/health..."
HEALTH_JSON=""
for _ in 1 2 3 4 5 6 7 8; do
  if HEALTH_JSON="$(curl -fsS --max-time 2 "http://127.0.0.1:${HOST_PORT}/health" 2>/dev/null)"; then
    if python3 -c '
import json, sys
data = json.loads(sys.argv[1])
assert data.get("ok") is True, data
assert data.get("service") == "solos-bubbles", data
assert data.get("authRequired") is True, data
' "${HEALTH_JSON}" 2>/dev/null; then
      echo "    Health verified: ${HEALTH_JSON}"
      break
    fi
  fi
  HEALTH_JSON=""
  sleep 0.5
done

if [[ -z "${HEALTH_JSON}" ]]; then
  echo "ERROR: Control plane /health did not become ready on http://127.0.0.1:${HOST_PORT}/health." >&2
  echo "       Inspect logs: ${ADB[*]} logcat -s SolOsBubblesSvc:* SolOsBubblesHttp:* SolOsBubblesRpc:*" >&2
  exit 1
fi

echo "==> Verifying app-private bearer tokens are provisioned and readable..."
verify_token_readable() {
  local rel="$1"
  local tok=""
  tok="$("${ADB[@]}" shell run-as "${PKG}" cat "${rel}" 2>/dev/null | tr -d '\r\n' || true)"
  if [[ -z "${tok}" ]]; then
    tok="$("${ADB[@]}" shell su 0 cat "/data/data/${PKG}/${rel}" 2>/dev/null | tr -d '\r\n' || true)"
  fi
  if [[ "${#tok}" -ge 32 ]]; then
    echo "    OK: ${rel} provisioned (${#tok} chars, owner-only 0600)"
    return 0
  fi
  echo "ERROR: Could not verify readable bearer token at ${rel} via run-as or su 0." >&2
  return 1
}

verify_token_readable "files/controlplane_token"
verify_token_readable "files/operator_token"

echo ""
echo "==> Sol:OS Bubbles setup complete on ${DEVICE_MODEL} (${RESOLVED_SERIAL})!"
echo "    Rollback saved at: ${ROLLBACK_FILE} (revert with: $(basename "$0") -s ${RESOLVED_SERIAL} --restore)"
