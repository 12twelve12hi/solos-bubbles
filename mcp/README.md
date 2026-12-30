# Sol:OS Bubbles MCP Bridge (`mcp/`)

Lightweight, zero-dependency Python 3 MCP stdio server exposing all 12 `bubbles.*` AI Control Plane primitives conforming strictly to [`schema/bubbles-api.json`](../schema/bubbles-api.json):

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

## Usage

Forward the DC-1 loopback control plane port over ADB:

```bash
adb forward tcp:8765 tcp:8765
python3 mcp/sol_bubbles_mcp.py
```

## Environment Variables

- `SOLOS_BUBBLES_URL` — Control plane JSON-RPC endpoint (default `http://127.0.0.1:8765/v1/rpc`)
- `SOLOS_BUBBLES_AGENT_ID` — Agent identity sent in `X-Agent-Id` and `caller.agentId` (default `mcp-agent`)
- `SOLOS_BUBBLES_TOKEN` — Optional per-agent bearer token sent in `Authorization: Bearer <token>`
- `SOLOS_BUBBLES_AUTO_ADB_FORWARD` — Set to `1` to automatically run `adb forward tcp:8765 tcp:8765` if localhost HTTP is unreachable
- `ADB_SERIAL` — Optional DC-1 ADB serial (e.g., `JMBR00380` or `JMBR00405`)
