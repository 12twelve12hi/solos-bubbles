# Sol:OS Bubbles MCP Bridge (`mcp/`)

Lightweight, zero-dependency, crash-resilient Python 3 MCP stdio server exposing all 12 public AI `bubbles.*` Control Plane primitives conforming strictly to [`schema/bubbles-api.json`](../schema/bubbles-api.json):

- `bubbles.get_workspace`
- `bubbles.list_available_targets`
- `bubbles.open_app`
- `bubbles.open_conversation`
- `bubbles.open_link`
- `bubbles.open_micro_tool`
- `bubbles.set_presentation`
- `bubbles.update_status`
- `bubbles.dismiss`
- `bubbles.clear_ai_staged`
- `bubbles.apply_workspace_preset`
- `bubbles.get_audit_log`

Shares [`cli/sol_bubbles_client.py`](../cli/sol_bubbles_client.py) with `cli/sol-bubble`.

## Usage

Forward the DC-1 loopback control plane port over ADB:

```bash
adb forward tcp:8765 tcp:8765
python3 mcp/sol_bubbles_mcp.py
```

Authentication is **mandatory** on all `/v1/*` and `/rpc` endpoints. If `SOLOS_BUBBLES_TOKEN` is not set in the environment, the MCP bridge automatically reads the device's owner-only `files/controlplane_token` via `adb shell run-as com.daylight.solos.bubbles cat files/controlplane_token` (bound server-side to `actor=ai` — agents can never self-assert `human` or `system`).

## Environment Variables

- `SOLOS_BUBBLES_URL` — Control plane JSON-RPC endpoint (default `http://127.0.0.1:8765/v1/rpc`)
- `SOLOS_BUBBLES_AGENT_ID` — Agent identity sent in `X-Agent-Id` and `caller.agentId` (default `mcp-agent`)
- `SOLOS_BUBBLES_TOKEN` — Mandatory AI bearer token sent in `Authorization: Bearer <token>` (auto-loaded from device `files/controlplane_token` over ADB when unset)
- `SOLOS_BUBBLES_AUTO_ADB_FORWARD` — Set to `1` to automatically run `adb forward tcp:<host-port> tcp:<device-port>` if localhost HTTP is unreachable
- `SOLOS_BUBBLES_DEVICE_PORT` — Device-side control plane port on DC-1 (default `8765`)
- `ADB_SERIAL` / `ANDROID_SERIAL` — Optional DC-1 ADB serial (e.g., `JMBR00380` or `JMBR00405`)
