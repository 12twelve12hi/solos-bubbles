#!/usr/bin/env bash
# Reproducible Security & End-to-End Verification Script for Sol:OS Calm Human + AI Bubbles System.
#
# Verifies:
#   [Security Guardrails — live HTTP mode]:
#     (S1) GET /health is minimal and reports authRequired=true
#     (S2) Unauthenticated /v1/workspace returns HTTP 401
#     (S3) Spoofed browser Origin header returns HTTP 403
#     (S4) Spoofed non-loopback Host header returns HTTP 403
#     (S5) Agent bearer token CANNOT self-assert X-Actor: human / caller.actor="human" (HTTP 403)
#     (S6) Non-JSON Content-Type on POST returns HTTP 415
#   [Functional Scenarios A..E via `cli/sol-bubble`]:
#     (A) Human bubbling an arbitrary app (Obsidian) in floating mode
#     (B) AI quietly staging a targeted conversation thread (Tier 1 Silent Stage)
#     (C) Human + AI staging Flynx-style Link Bubbles with Monochrome Reader Mode
#     (D) Human dismissing an AI bubble & verifying AI respawn is blocked (DISMISSED_BY_USER)
#     (E) Atomic workspace preset switching (Research -> Focus), strict privacy check & Audit Log
#
# Usage:
#   ./scripts/demo_e2e.sh              # Run against live authenticated control plane on 127.0.0.1:8765
#   ./scripts/demo_e2e.sh --dry-run    # Print all JSON-RPC payloads without requiring a device

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
CLI="${REPO_ROOT}/cli/sol-bubble"
PKG="com.daylight.solos.bubbles"

HOST="${SOLOS_BUBBLES_HOST:-127.0.0.1}"
HOST_PORT="${SOLOS_BUBBLES_PORT:-8765}"
DEVICE_PORT="${SOLOS_BUBBLES_DEVICE_PORT:-8765}"
DRY_RUN=0
TRANSPORT="http"
SERIAL="${ADB_SERIAL:-${ANDROID_SERIAL:-}}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dry-run) DRY_RUN=1; shift ;;
    --transport) TRANSPORT="$2"; shift 2 ;;
    --host) HOST="$2"; shift 2 ;;
    --host-port|--port) HOST_PORT="$2"; shift 2 ;;
    --device-port) DEVICE_PORT="$2"; shift 2 ;;
    -s|--serial) SERIAL="$2"; shift 2 ;;
    -h|--help)
      echo "Usage: $(basename "$0") [--dry-run] [--transport http|adb] [--host 127.0.0.1] [--host-port 8765] [--device-port 8765] [-s <serial>]"
      exit 0
      ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

BASE_FLAGS=(--transport "${TRANSPORT}" --host "${HOST}" --host-port "${HOST_PORT}" --device-port "${DEVICE_PORT}")
if [[ -n "${SERIAL}" ]]; then
  BASE_FLAGS+=(--serial "${SERIAL}")
fi
if [[ "${DRY_RUN}" -eq 1 ]]; then
  BASE_FLAGS+=(--dry-run --no-auto-token)
fi

ADB=(adb)
if [[ -n "${SERIAL}" ]]; then
  ADB+=(-s "${SERIAL}")
fi

read_device_token() {
  local rel="$1"
  local tok=""
  tok="$("${ADB[@]}" shell run-as "${PKG}" cat "${rel}" 2>/dev/null | tr -d '\r\n' || true)"
  if [[ -z "${tok}" ]]; then
    tok="$("${ADB[@]}" shell su 0 cat "/data/data/${PKG}/${rel}" 2>/dev/null | tr -d '\r\n' || true)"
  fi
  printf '%s' "${tok}"
}

AGENT_TOKEN="${SOLOS_BUBBLES_TOKEN:-}"
OPERATOR_TOKEN="${SOLOS_BUBBLES_OPERATOR_TOKEN:-}"

if [[ "${DRY_RUN}" -eq 0 ]]; then
  if [[ -z "${AGENT_TOKEN}" ]]; then
    AGENT_TOKEN="$(read_device_token files/controlplane_token)"
  fi
  if [[ -z "${OPERATOR_TOKEN}" ]]; then
    OPERATOR_TOKEN="$(read_device_token files/operator_token)"
  fi
  if [[ -z "${AGENT_TOKEN}" || -z "${OPERATOR_TOKEN}" ]]; then
    echo "ERROR: Could not load controlplane_token / operator_token from device or environment." >&2
    echo "       Run ./scripts/setup_dc1_adb.sh first or export SOLOS_BUBBLES_TOKEN and SOLOS_BUBBLES_OPERATOR_TOKEN." >&2
    exit 1
  fi
fi

run_human_cli() {
  if [[ "${DRY_RUN}" -eq 1 ]]; then
    python3 "${CLI}" "${BASE_FLAGS[@]}" --actor human --agent-id human-dc1 "$@"
  else
    python3 "${CLI}" "${BASE_FLAGS[@]}" --actor human --agent-id human-dc1 --token "${OPERATOR_TOKEN}" "$@"
  fi
}

run_ai_cli() {
  local agent_id="$1"
  shift
  if [[ "${DRY_RUN}" -eq 1 ]]; then
    python3 "${CLI}" "${BASE_FLAGS[@]}" --actor ai --agent-id "${agent_id}" "$@"
  else
    python3 "${CLI}" "${BASE_FLAGS[@]}" --actor ai --agent-id "${agent_id}" --token "${AGENT_TOKEN}" "$@"
  fi
}

extract_bubble_id() {
  python3 -c '
import json, sys
data = json.load(sys.stdin)
res = data.get("result") or {}
print(res.get("id", ""))
'
}

assert_ok_json() {
  local label="$1"
  local payload="$2"
  python3 -c '
import json, sys
label, raw = sys.argv[1], sys.argv[2]
data = json.loads(raw)
if not data.get("ok"):
    sys.stderr.write(f"FAIL [{label}]: expected ok=true, got: {raw}\n")
    sys.exit(1)
' "${label}" "${payload}"
}

echo "========================================================================"
echo "Sol:OS Bubbles — Security & E2E Verification (transport=${TRANSPORT}, dry_run=${DRY_RUN})"
echo "========================================================================"

if [[ "${DRY_RUN}" -eq 0 && "${TRANSPORT}" == "http" ]]; then
  echo ""
  echo ">>> [Scenario S] Verifying live HTTP security guardrails on http://${HOST}:${HOST_PORT}"
  python3 - "${HOST}" "${HOST_PORT}" "${AGENT_TOKEN}" <<'PYEOF'
import http.client
import json
import sys

host = sys.argv[1]
port = int(sys.argv[2])
agent_token = sys.argv[3]

def raw_req(method, path, headers=None, body=b""):
    conn = http.client.HTTPConnection(host, port, timeout=5)
    try:
        conn.putrequest(method, path, skip_host=bool(headers and "Host" in headers))
        for k, v in (headers or {}).items():
            conn.putheader(k, v)
        if body:
            conn.putheader("Content-Length", str(len(body)))
        conn.endheaders()
        if body:
            conn.send(body)
        resp = conn.getresponse()
        return resp.status, resp.read().decode("utf-8", errors="replace")
    finally:
        conn.close()

# S1: /health is unauthenticated and minimal
status, body = raw_req("GET", "/health")
health = json.loads(body)
assert status == 200 and health.get("ok") is True and health.get("authRequired") is True, (status, body)
assert "dockedBubbles" not in health and "sseClients" not in health, health
print("  [PASS] S1: GET /health -> 200 minimal (authRequired=true)")

# S2: Missing bearer token -> 401
status, body = raw_req("GET", "/v1/workspace")
assert status == 401, (status, body)
print("  [PASS] S2: GET /v1/workspace without token -> 401 Unauthorized")

# S3: Spoofed browser Origin header -> 403
rpc_body = json.dumps({
    "jsonrpc": "2.0",
    "id": "sec-origin",
    "caller": {"actor": "ai", "agentId": "research-assistant"},
    "method": "bubbles.get_workspace",
    "params": {},
}).encode("utf-8")
status, body = raw_req(
    "POST",
    "/v1/rpc",
    headers={
        "Authorization": f"Bearer {agent_token}",
        "Content-Type": "application/json",
        "X-Agent-Id": "research-assistant",
        "Origin": "https://evil.example",
    },
    body=rpc_body,
)
assert status == 403, (status, body)
print("  [PASS] S3: POST /v1/rpc with browser Origin -> 403 Forbidden")

# S4: DNS rebinding spoofed Host header -> 403
status, body = raw_req(
    "GET",
    "/health",
    headers={"Host": f"rebind.evil.example:{port}"},
)
assert status == 403, (status, body)
print("  [PASS] S4: GET /health with non-loopback Host -> 403 Forbidden")

# S5: AI agent token CANNOT self-assert X-Actor: human or caller.actor = "human" -> 403
spoof_body = json.dumps({
    "jsonrpc": "2.0",
    "id": "sec-spoof",
    "caller": {"actor": "human", "agentId": "research-assistant"},
    "method": "bubbles.set_focus_mode",
    "params": {"focusMode": "off"},
}).encode("utf-8")
status, body = raw_req(
    "POST",
    "/v1/rpc",
    headers={
        "Authorization": f"Bearer {agent_token}",
        "Content-Type": "application/json",
        "X-Actor": "human",
        "X-Agent-Id": "research-assistant",
    },
    body=spoof_body,
)
assert status == 403 and "PERMISSION_DENIED" in body, (status, body)
print("  [PASS] S5: AI bearer token asserting X-Actor: human -> 403 PERMISSION_DENIED")

# S6: Non-JSON Content-Type on POST -> 415
status, body = raw_req(
    "POST",
    "/v1/rpc",
    headers={
        "Authorization": f"Bearer {agent_token}",
        "Content-Type": "text/plain",
        "X-Agent-Id": "research-assistant",
    },
    body=rpc_body,
)
assert status == 415, (status, body)
print("  [PASS] S6: POST /v1/rpc with Content-Type: text/plain -> 415 Unsupported Media Type")
PYEOF
fi

echo ""
echo ">>> [Scenario A] Human bubbling an arbitrary app (Obsidian) in floating card mode"
APP_RESP="$(run_human_cli open-app md.obsidian \
  --label "Obsidian" \
  --presentation expanded_floating \
  --pin-policy session_pinned \
  --reason "Human pinned notes app")"
echo "${APP_RESP}"
if [[ "${DRY_RUN}" -eq 0 ]]; then assert_ok_json "Scenario A" "${APP_RESP}"; fi

echo ""
echo ">>> [Scenario B] AI quietly staging a targeted conversation thread (Tier 1 Silent Stage)"
CONV_RESP="$(run_ai_cli inbox-triage open-conversation org.telegram.messenger \
  --conversation-key "org.telegram.messenger:alice-42" \
  --contact-name "Alice (Design)" \
  --presentation collapsed_dock \
  --autonomy-tier silent_stage \
  --reason "Alice replied about LivePaper typography")"
echo "${CONV_RESP}"
if [[ "${DRY_RUN}" -eq 0 ]]; then assert_ok_json "Scenario B" "${CONV_RESP}"; fi

echo ""
echo ">>> [Scenario C] Human + AI staging Flynx-style Link Bubbles with Monochrome Reader Mode"
HUMAN_LINK_RESP="$(run_human_cli open-link \
  "https://daylightcomputer.com/blog/livepaper?utm_source=demo" \
  --title "LivePaper Display Architecture" \
  --presentation collapsed_dock \
  --reason "Queued from reader feed")"
echo "${HUMAN_LINK_RESP}"
if [[ "${DRY_RUN}" -eq 0 ]]; then assert_ok_json "Scenario C1" "${HUMAN_LINK_RESP}"; fi

AI_LINK_RESP="$(run_ai_cli research-assistant open-link \
  "https://developer.android.com/guide/topics/large-screens/multi-window-support" \
  --title "Android 13 Freeform Reference" \
  --presentation collapsed_dock \
  --autonomy-tier silent_stage \
  --reason "Background reference for current doc")"
echo "${AI_LINK_RESP}"
if [[ "${DRY_RUN}" -eq 0 ]]; then assert_ok_json "Scenario C2" "${AI_LINK_RESP}"; fi

echo ""
echo ">>> [Scenario D] Human dismisses AI-staged Link Bubble -> verify AI respawn blocked with DISMISSED_BY_USER"
if [[ "${DRY_RUN}" -eq 1 ]]; then
  AI_LINK_ID="link-demo-id"
else
  AI_LINK_ID="$(echo "${AI_LINK_RESP}" | extract_bubble_id)"
  if [[ -z "${AI_LINK_ID}" ]]; then
    echo "ERROR: Could not extract bubble ID from AI open-link response." >&2
    exit 1
  fi
fi

echo "--- D1: Human dismisses AI bubble '${AI_LINK_ID}' (records user veto)"
DISMISS_RESP="$(run_human_cli dismiss "${AI_LINK_ID}" \
  --record-user-veto \
  --reason "Not needed right now")"
echo "${DISMISS_RESP}"
if [[ "${DRY_RUN}" -eq 0 ]]; then assert_ok_json "Scenario D1" "${DISMISS_RESP}"; fi

echo "--- D2: AI attempts to respawn the same URL (expected: DISMISSED_BY_USER)"
if [[ "${DRY_RUN}" -eq 1 ]]; then
  run_ai_cli research-assistant open-link \
    "https://developer.android.com/guide/topics/large-screens/multi-window-support?utm_campaign=nag" \
    --autonomy-tier silent_stage \
    --reason "Attempting respawn after dismissal"
else
  set +e
  VETO_RESP="$(run_ai_cli research-assistant open-link \
    "https://developer.android.com/guide/topics/large-screens/multi-window-support?utm_campaign=nag" \
    --autonomy-tier silent_stage \
    --reason "Attempting respawn after dismissal")"
  VETO_EXIT=$?
  set -e
  echo "${VETO_RESP}"
  if [[ "${VETO_EXIT}" -eq 0 ]] || [[ "${VETO_RESP}" != *"DISMISSED_BY_USER"* ]]; then
    echo "ERROR: Expected AI respawn to fail with DISMISSED_BY_USER!" >&2
    exit 1
  fi
  echo "  [PASS] D2: AI respawn blocked with DISMISSED_BY_USER."
fi

echo ""
echo ">>> [Scenario E] Atomic Workspace Preset switching (Research -> Focus) + Strict Privacy + Audit Log"
echo "--- E1: Apply 'Research' preset (WorkspacePresetCatalog)"
PRESET_RES_RESP="$(run_human_cli preset Research --reason "Switch to Research workspace")"
echo "${PRESET_RES_RESP}"
if [[ "${DRY_RUN}" -eq 0 ]]; then assert_ok_json "Scenario E1" "${PRESET_RES_RESP}"; fi

echo "--- E2: AI inspects workspace snapshot (strict privacy projection)"
WS_AI_RESP="$(run_ai_cli research-assistant workspace)"
echo "${WS_AI_RESP}"
if [[ "${DRY_RUN}" -eq 0 ]]; then
  assert_ok_json "Scenario E2" "${WS_AI_RESP}"
  python3 -c '
import json, sys
snap = json.loads(sys.argv[1])["result"]
for bucket in ("dockedBubbles", "activeBubbles", "overflowBubbles"):
    for b in snap.get(bucket, []):
        spec = b.get("microToolSpec") or {}
        if spec.get("toolType") in ("scratchpad", "quick_capture"):
            assert spec.get("body") is None, f"Strict privacy leaked scratchpad body: {spec}"
' "${WS_AI_RESP}"
  echo "  [PASS] E2: AI workspace snapshot stripped private scratchpad body."
fi

echo "--- E3: Apply 'Focus' preset (WorkspacePresetCatalog -> enables focusMode=reading)"
PRESET_FOC_RESP="$(run_human_cli preset Focus --reason "Switch to Deep Focus workspace")"
echo "${PRESET_FOC_RESP}"
if [[ "${DRY_RUN}" -eq 0 ]]; then
  assert_ok_json "Scenario E3" "${PRESET_FOC_RESP}"
  WS_AFTER_FOCUS="$(run_human_cli workspace)"
  python3 -c '
import json, sys
snap = json.loads(sys.argv[1])["result"]
fm = snap.get("focusMode")
assert fm == "reading", f"Expected focusMode=reading after Focus preset, got {fm}"
' "${WS_AFTER_FOCUS}"
  echo "  [PASS] E3: Focus preset enabled focusMode=reading."
fi

echo "--- E4: Inspect Audit Log (last 20 entries)"
AUDIT_RESP="$(run_human_cli audit --limit 20)"
echo "${AUDIT_RESP}"
if [[ "${DRY_RUN}" -eq 0 ]]; then assert_ok_json "Scenario E4" "${AUDIT_RESP}"; fi

echo ""
echo "========================================================================"
if [[ "${DRY_RUN}" -eq 1 ]]; then
  echo "DRY RUN COMPLETE — JSON-RPC payloads printed (no live device assertions executed)."
else
  echo "ALL SECURITY GUARDRAILS & 5 E2E SCENARIOS PASSED."
fi
echo "========================================================================"
