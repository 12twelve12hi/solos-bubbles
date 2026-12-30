#!/usr/bin/env bash
# Reproducible End-to-End Verification Script for Sol:OS Calm Human + AI Bubbles System.
# Demonstrates all 5 core scenarios via `cli/sol-bubble`:
#   (a) Human bubbling an arbitrary app
#   (b) AI quietly staging a targeted conversation thread (Tier 1 Silent Stage)
#   (c) AI + Human staging Flynx-style Link Bubbles with Monochrome Reader Mode
#   (d) Human dismissing an AI bubble & verifying AI respawn is blocked (DISMISSED_BY_USER)
#   (e) Atomic workspace preset switching (Research -> Focus) + Audit Log inspection
#
# Usage:
#   ./scripts/demo_e2e.sh              # Run against live control plane on 127.0.0.1:8765
#   ./scripts/demo_e2e.sh --dry-run    # Print all JSON-RPC payloads without requiring a device

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
CLI="${REPO_ROOT}/cli/sol-bubble"

HOST="${SOLOS_BUBBLES_HOST:-127.0.0.1}"
PORT="${SOLOS_BUBBLES_PORT:-8765}"
DRY_RUN=0
TRANSPORT="http"
SERIAL_ARGS=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dry-run) DRY_RUN=1; shift ;;
    --transport) TRANSPORT="$2"; shift 2 ;;
    --host) HOST="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    -s|--serial) SERIAL_ARGS=(--serial "$2"); shift 2 ;;
    -h|--help)
      echo "Usage: $(basename "$0") [--dry-run] [--transport http|adb] [--host 127.0.0.1] [--port 8765] [-s <serial>]"
      exit 0
      ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

BASE_FLAGS=(--transport "${TRANSPORT}" --host "${HOST}" --port "${PORT}")
if [[ "${#SERIAL_ARGS[@]}" -gt 0 ]]; then
  BASE_FLAGS+=("${SERIAL_ARGS[@]}")
fi
if [[ "${DRY_RUN}" -eq 1 ]]; then
  BASE_FLAGS+=(--dry-run)
fi

run_cli() {
  python3 "${CLI}" "${BASE_FLAGS[@]}" "$@"
}

extract_bubble_id() {
  python3 -c '
import json, sys
data = json.load(sys.stdin)
res = data.get("result") or {}
print(res.get("id", ""))
'
}

echo "========================================================================"
echo "Sol:OS Bubbles System — End-to-End Verification (transport=${TRANSPORT}, dry_run=${DRY_RUN})"
echo "========================================================================"

echo ""
echo ">>> [Scenario A] Human bubbling an arbitrary app (Obsidian) in floating card mode"
APP_RESP="$(run_cli --actor human --agent-id human-dc1 open-app md.obsidian \
  --label "Obsidian" \
  --presentation expanded_floating \
  --pin-policy session_pinned \
  --reason "Human pinned notes app")"
echo "${APP_RESP}"

echo ""
echo ">>> [Scenario B] AI quietly staging a targeted conversation thread (Tier 1 Silent Stage)"
CONV_RESP="$(run_cli --actor ai --agent-id inbox-assistant open-conversation org.telegram.messenger \
  --conversation-key "org.telegram.messenger:alice-42" \
  --contact-name "Alice (Design)" \
  --presentation collapsed_dock \
  --autonomy-tier silent_stage \
  --reason "Alice replied about LivePaper typography")"
echo "${CONV_RESP}"

echo ""
echo ">>> [Scenario C] Human + AI staging Flynx-style Link Bubbles with Monochrome Reader Mode"
HUMAN_LINK_RESP="$(run_cli --actor human --agent-id human-dc1 open-link \
  "https://daylightcomputer.com/blog/livepaper?utm_source=demo" \
  --title "LivePaper Display Architecture" \
  --presentation collapsed_dock \
  --reason "Queued from reader feed")"
echo "${HUMAN_LINK_RESP}"

AI_LINK_RESP="$(run_cli --actor ai --agent-id research-assistant open-link \
  "https://developer.android.com/guide/topics/large-screens/multi-window-support" \
  --title "Android 13 Freeform Reference" \
  --presentation collapsed_dock \
  --autonomy-tier silent_stage \
  --reason "Background reference for current doc")"
echo "${AI_LINK_RESP}"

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
run_cli --actor human --agent-id human-dc1 dismiss "${AI_LINK_ID}" \
  --record-user-veto \
  --reason "Not needed right now"

echo "--- D2: AI attempts to respawn the same URL (expected: DISMISSED_BY_USER)"
if [[ "${DRY_RUN}" -eq 1 ]]; then
  run_cli --actor ai --agent-id research-assistant open-link \
    "https://developer.android.com/guide/topics/large-screens/multi-window-support?utm_campaign=nag" \
    --autonomy-tier silent_stage \
    --reason "Attempting respawn after dismissal"
else
  set +e
  VETO_RESP="$(run_cli --actor ai --agent-id research-assistant open-link \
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
  echo "    VERIFIED: AI respawn blocked with DISMISSED_BY_USER."
fi

echo ""
echo ">>> [Scenario E] Atomic Workspace Preset switching (Research -> Focus) + Audit Log inspection"
echo "--- E1: Apply 'Research' preset"
run_cli --actor human --agent-id human-dc1 preset Research --reason "Switch to Research workspace"

echo "--- E2: Inspect workspace snapshot"
run_cli --actor ai --agent-id research-assistant workspace

echo "--- E3: Apply 'Focus' preset"
run_cli --actor human --agent-id human-dc1 preset Focus --reason "Switch to Deep Focus workspace"

echo "--- E4: Inspect Audit Log (last 20 entries)"
run_cli --actor human --agent-id human-dc1 audit --limit 20

echo ""
echo "========================================================================"
echo "All 5 End-to-End scenarios completed successfully."
echo "========================================================================"
