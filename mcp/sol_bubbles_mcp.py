#!/usr/bin/env python3
"""
Zero-dependency, crash-resilient MCP (Model Context Protocol) stdio JSON-RPC 2.0 server exposing
all 12 public AI Sol:OS Bubbles Control Plane primitives (`bubbles.*`) conforming strictly
to `schema/bubbles-api.json`.

Shares `cli/sol_bubbles_client.py` for authenticated loopback HTTP forwarding, automatic device
bearer token loading (`files/controlplane_token`), separate host/device ports, and per-request
error isolation (malformed parameters, timeouts, or transport errors NEVER crash the stdio loop).
"""

from __future__ import annotations

import json
import os
import sys
from pathlib import Path
from typing import Any

_REPO_ROOT = Path(__file__).resolve().parent.parent
_CLI_DIR = str(_REPO_ROOT / "cli")
if _CLI_DIR not in sys.path:
    sys.path.insert(0, _CLI_DIR)

import sol_bubbles_client as client  # noqa: E402

DEFAULT_CONTROL_PLANE_URL = "http://127.0.0.1:8765/v1/rpc"
CONTROL_PLANE_URL = os.environ.get("SOLOS_BUBBLES_URL", DEFAULT_CONTROL_PLANE_URL)
AGENT_ID = os.environ.get("SOLOS_BUBBLES_AGENT_ID", "mcp-agent")
AUTH_TOKEN = os.environ.get("SOLOS_BUBBLES_TOKEN")
AUTO_ADB_FORWARD = os.environ.get("SOLOS_BUBBLES_AUTO_ADB_FORWARD", "0").lower() in ("1", "true", "yes")
DEVICE_PORT = int(os.environ.get("SOLOS_BUBBLES_DEVICE_PORT", str(client.DEFAULT_DEVICE_PORT)))
ADB_SERIAL = client.resolve_serial()

GEOMETRY_SCHEMA: dict[str, Any] = {
    "type": "object",
    "additionalProperties": False,
    "required": ["anchorEdge", "widthDp", "heightDp", "offsetY"],
    "properties": {
        "anchorEdge": {"type": "string", "enum": ["left", "right"]},
        "widthDp": {"type": "integer", "minimum": 240, "maximum": 1200},
        "heightDp": {"type": "integer", "minimum": 160, "maximum": 1200},
        "offsetY": {"type": "integer", "minimum": 0},
    },
}

MONOCHROME_ICON_SCHEMA: dict[str, Any] = {
    "type": "object",
    "additionalProperties": False,
    "required": ["kind", "value"],
    "properties": {
        "kind": {"type": "string", "enum": ["app_monochrome", "glyph_name", "initials", "base64_1bit"]},
        "value": {"type": "string", "minLength": 1},
    },
}

CHECKLIST_ITEM_SCHEMA: dict[str, Any] = {
    "type": "object",
    "additionalProperties": False,
    "required": ["id", "text", "checked"],
    "properties": {
        "id": {"type": "string"},
        "text": {"type": "string", "maxLength": 120},
        "checked": {"type": "boolean"},
    },
}

MICRO_TOOL_ACTION_SCHEMA: dict[str, Any] = {
    "type": "object",
    "additionalProperties": False,
    "required": ["id", "label"],
    "properties": {
        "id": {"type": "string"},
        "label": {"type": "string", "maxLength": 24},
        "primary": {"type": "boolean", "default": False},
    },
}

MICRO_TOOL_SPEC_SCHEMA: dict[str, Any] = {
    "type": "object",
    "additionalProperties": False,
    "required": ["toolType", "title"],
    "properties": {
        "toolType": {
            "type": "string",
            "enum": ["timer", "scratchpad", "checklist", "agent_progress", "quick_capture", "custom_card"],
        },
        "title": {"type": "string", "maxLength": 64},
        "body": {"type": ["string", "null"], "maxLength": 1024},
        "progressFraction": {"type": ["number", "null"], "minimum": 0.0, "maximum": 1.0},
        "checklistItems": {
            "type": "array",
            "maxItems": 12,
            "items": CHECKLIST_ITEM_SCHEMA,
        },
        "actions": {
            "type": "array",
            "maxItems": 4,
            "items": MICRO_TOOL_ACTION_SCHEMA,
        },
    },
}

LINK_TARGET_SCHEMA: dict[str, Any] = {
    "type": "object",
    "additionalProperties": False,
    "required": ["url"],
    "properties": {
        "url": {"type": "string", "format": "uri"},
        "finalUrl": {"type": ["string", "null"], "format": "uri"},
        "title": {"type": ["string", "null"], "maxLength": 160},
        "domain": {"type": ["string", "null"], "maxLength": 128},
        "readerMode": {"type": "boolean", "default": True},
        "loadState": {
            "type": "string",
            "enum": ["queued", "loading", "ready", "hibernated", "error"],
            "default": "queued",
        },
        "loadProgress": {"type": ["integer", "null"], "minimum": 0, "maximum": 100},
        "readingTimeMin": {"type": ["integer", "null"], "minimum": 1},
    },
}

BUBBLE_TARGET_SCHEMA: dict[str, Any] = {
    "type": "object",
    "additionalProperties": False,
    "properties": {
        "packageName": {"type": ["string", "null"]},
        "component": {"type": ["string", "null"]},
        "intentUri": {"type": ["string", "null"]},
        "shortcutId": {"type": ["string", "null"]},
        "locusId": {"type": ["string", "null"]},
        "conversationKey": {"type": ["string", "null"]},
        "link": {"oneOf": [LINK_TARGET_SCHEMA, {"type": "null"}]},
    },
}

WORKSPACE_PRESET_ENTRY_SCHEMA: dict[str, Any] = {
    "type": "object",
    "additionalProperties": False,
    "required": ["kind", "target"],
    "properties": {
        "kind": {"type": "string", "enum": ["app", "conversation", "link", "micro_tool"]},
        "target": BUBBLE_TARGET_SCHEMA,
        "label": {"type": ["string", "null"]},
        "presentation": {
            "type": "string",
            "enum": ["collapsed_dock", "expanded_floating", "expanded_side_sheet", "overflow"],
        },
        "geometry": GEOMETRY_SCHEMA,
        "pinPolicy": {"type": "string", "enum": ["ephemeral", "session_pinned", "persistent"]},
        "stableKey": {"type": ["string", "null"]},
        "id": {"type": ["string", "null"]},
        "microToolSpec": {"oneOf": [MICRO_TOOL_SPEC_SCHEMA, {"type": "null"}]},
        "linkUpdate": {"oneOf": [LINK_TARGET_SCHEMA, {"type": "null"}]},
    },
}

TOOLS: list[dict[str, Any]] = [
    {
        "name": "bubbles.get_workspace",
        "description": (
            "Read privacy-filtered Sol:OS workspace snapshot (foreground app metadata, "
            "docked/active/overflow bubbles, focusMode, stylusActive, typingActive, orientation)."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "properties": {
                "includeOverflow": {"type": "boolean", "default": True},
            },
        },
    },
    {
        "name": "bubbles.list_available_targets",
        "description": (
            "List installed apps (with resizability), active conversations, cached "
            "shortcuts/LocusIds, and built-in micro-tools eligible for bubbling."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "properties": {
                "kinds": {
                    "type": "array",
                    "items": {
                        "type": "string",
                        "enum": ["app", "conversation", "link", "micro_tool"],
                    },
                },
                "packageFilter": {"type": ["string", "null"]},
                "query": {"type": ["string", "null"]},
                "limit": {"type": "integer", "minimum": 1, "maximum": 100, "default": 40},
            },
        },
    },
    {
        "name": "bubbles.open_app",
        "description": (
            "Stage or open an Android app bubble on the Sol:OS Monochrome Bubble Rail "
            "(defaults to silent_stage / collapsed_dock)."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "required": ["packageName"],
            "properties": {
                "id": {"type": ["string", "null"]},
                "packageName": {"type": "string", "minLength": 1},
                "component": {"type": ["string", "null"]},
                "intentUri": {"type": ["string", "null"]},
                "label": {"type": ["string", "null"], "maxLength": 48},
                "presentation": {
                    "type": "string",
                    "enum": ["collapsed_dock", "expanded_floating", "expanded_side_sheet", "overflow"],
                    "default": "collapsed_dock",
                },
                "autonomyTier": {
                    "type": "string",
                    "enum": ["silent_stage", "subtle_nudge", "active_present"],
                    "default": "silent_stage",
                },
                "pinPolicy": {
                    "type": "string",
                    "enum": ["ephemeral", "session_pinned", "persistent"],
                    "default": "ephemeral",
                },
                "geometry": GEOMETRY_SCHEMA,
                "reason": {"type": ["string", "null"], "maxLength": 160},
            },
        },
    },
    {
        "name": "bubbles.open_conversation",
        "description": (
            "Stage or open a targeted messaging conversation bubble via active notification "
            "key, shortcutId, locusId, or deep-link URI."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "required": ["packageName"],
            "properties": {
                "packageName": {"type": "string", "minLength": 1},
                "shortcutId": {"type": ["string", "null"]},
                "locusId": {"type": ["string", "null"]},
                "conversationKey": {"type": ["string", "null"]},
                "intentUri": {"type": ["string", "null"]},
                "contactName": {"type": ["string", "null"], "maxLength": 48},
                "label": {"type": ["string", "null"], "maxLength": 48},
                "presentation": {
                    "type": "string",
                    "enum": ["collapsed_dock", "expanded_floating", "expanded_side_sheet", "overflow"],
                    "default": "collapsed_dock",
                },
                "autonomyTier": {
                    "type": "string",
                    "enum": ["silent_stage", "subtle_nudge", "active_present"],
                    "default": "silent_stage",
                },
                "pinPolicy": {
                    "type": "string",
                    "enum": ["ephemeral", "session_pinned", "persistent"],
                    "default": "ephemeral",
                },
                "geometry": GEOMETRY_SCHEMA,
                "reason": {"type": ["string", "null"], "maxLength": 160},
            },
        },
    },
    {
        "name": "bubbles.open_link",
        "description": (
            "Stage a Flynx-style Link Bubble for calm background WebView preload and "
            "Sol:OS Monochrome Reader Mode on DC-1 LivePaper."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "required": ["url"],
            "properties": {
                "url": {"type": "string", "format": "uri"},
                "readerMode": {"type": "boolean", "default": True},
                "label": {"type": ["string", "null"], "maxLength": 48},
                "title": {"type": ["string", "null"], "maxLength": 160},
                "domain": {"type": ["string", "null"], "maxLength": 128},
                "presentation": {
                    "type": "string",
                    "enum": ["collapsed_dock", "expanded_floating", "expanded_side_sheet", "overflow"],
                    "default": "collapsed_dock",
                },
                "anchorEdge": {"type": "string", "enum": ["left", "right"]},
                "autonomyTier": {
                    "type": "string",
                    "enum": ["silent_stage", "subtle_nudge", "active_present"],
                    "default": "silent_stage",
                },
                "pinPolicy": {
                    "type": "string",
                    "enum": ["ephemeral", "session_pinned", "persistent"],
                    "default": "ephemeral",
                },
                "geometry": GEOMETRY_SCHEMA,
                "reason": {"type": ["string", "null"], "maxLength": 160},
            },
        },
    },
    {
        "name": "bubbles.open_micro_tool",
        "description": (
            "Stage or present an ephemeral native monochrome micro-tool or agent progress bubble "
            "(timer, scratchpad, checklist, agent_progress, quick_capture, custom_card)."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "required": ["label", "microToolSpec"],
            "properties": {
                "id": {"type": ["string", "null"]},
                "label": {"type": "string", "minLength": 1, "maxLength": 48},
                "monochromeIcon": MONOCHROME_ICON_SCHEMA,
                "microToolSpec": MICRO_TOOL_SPEC_SCHEMA,
                "statusGlyph": {
                    "type": "string",
                    "enum": ["idle", "loading", "running", "needs_human", "unread_count", "done", "error"],
                    "default": "idle",
                },
                "shortCaption": {"type": ["string", "null"], "maxLength": 96},
                "presentation": {
                    "type": "string",
                    "enum": ["collapsed_dock", "expanded_floating", "expanded_side_sheet", "overflow"],
                    "default": "collapsed_dock",
                },
                "autonomyTier": {
                    "type": "string",
                    "enum": ["silent_stage", "subtle_nudge", "active_present"],
                    "default": "silent_stage",
                },
                "pinPolicy": {
                    "type": "string",
                    "enum": ["ephemeral", "session_pinned", "persistent"],
                    "default": "ephemeral",
                },
                "geometry": GEOMETRY_SCHEMA,
                "reason": {"type": ["string", "null"], "maxLength": 160},
            },
        },
    },
    {
        "name": "bubbles.set_presentation",
        "description": (
            "Transition a bubble between collapsed_dock, expanded_floating, expanded_side_sheet, "
            "overflow, or dismissed (gated by focusMode, stylusActive, typingActive, permissions)."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "required": ["bubbleId", "presentation"],
            "properties": {
                "bubbleId": {"type": "string", "minLength": 1},
                "presentation": {
                    "type": "string",
                    "enum": ["collapsed_dock", "expanded_floating", "expanded_side_sheet", "overflow", "dismissed"],
                },
                "geometry": GEOMETRY_SCHEMA,
                "autonomyTier": {
                    "type": "string",
                    "enum": ["silent_stage", "subtle_nudge", "active_present"],
                    "default": "active_present",
                },
                "reason": {"type": ["string", "null"], "maxLength": 160},
            },
        },
    },
    {
        "name": "bubbles.update_status",
        "description": (
            "Update a bubble's monochrome status glyph, unread count, short caption, "
            "or link/micro-tool metadata."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "required": ["bubbleId", "statusGlyph"],
            "properties": {
                "bubbleId": {"type": "string", "minLength": 1},
                "statusGlyph": {
                    "type": "string",
                    "enum": ["idle", "loading", "running", "needs_human", "unread_count", "done", "error"],
                },
                "unreadCount": {"type": ["integer", "null"], "minimum": 0},
                "shortCaption": {"type": ["string", "null"], "maxLength": 96},
                "clearCaption": {"type": "boolean", "default": False},
                "reason": {"type": ["string", "null"], "maxLength": 160},
                "microToolSpec": {"oneOf": [MICRO_TOOL_SPEC_SCHEMA, {"type": "null"}]},
                "linkUpdate": {"oneOf": [LINK_TARGET_SCHEMA, {"type": "null"}]},
            },
        },
    },
    {
        "name": "bubbles.dismiss",
        "description": "Dismiss a bubble by ID.",
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "required": ["bubbleId"],
            "properties": {
                "bubbleId": {"type": "string", "minLength": 1},
                "recordUserVeto": {"type": "boolean", "default": False},
                "reason": {"type": ["string", "null"], "maxLength": 160},
            },
        },
    },
    {
        "name": "bubbles.clear_ai_staged",
        "description": "Remove ephemeral AI-staged bubbles from the workspace.",
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "properties": {
                "agentId": {"type": ["string", "null"]},
                "includePinned": {"type": "boolean", "default": False},
            },
        },
    },
    {
        "name": "bubbles.apply_workspace_preset",
        "description": (
            "Atomically stage a coordinated set of app, conversation, link, and micro-tool "
            "bubbles as a calm workspace preset (or invoke built-in Research/Review/Focus presets)."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "required": ["presetName"],
            "properties": {
                "presetName": {"type": "string", "minLength": 1, "maxLength": 48},
                "replaceExistingEphemeral": {"type": "boolean", "default": True},
                "autonomyTier": {
                    "type": "string",
                    "enum": ["silent_stage", "subtle_nudge", "active_present"],
                    "default": "silent_stage",
                },
                "mode": {
                    "type": "string",
                    "enum": ["atomic", "best_effort"],
                    "default": "atomic",
                },
                "bubbles": {
                    "type": "array",
                    "maxItems": 8,
                    "items": WORKSPACE_PRESET_ENTRY_SCHEMA,
                },
                "reason": {"type": ["string", "null"], "maxLength": 160},
            },
        },
    },
    {
        "name": "bubbles.get_audit_log",
        "description": (
            "Inspect the bounded ring-buffer audit log of recent human and AI bubble actions, "
            "autonomy downgrades, and veto rejections."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "properties": {
                "sinceSeq": {"type": "integer", "minimum": 0, "default": 0},
                "afterSeq": {"type": "integer", "minimum": 0, "default": 0},
                "limit": {"type": "integer", "minimum": 1, "maximum": 256, "default": 50},
                "paginated": {"type": "boolean", "default": False},
            },
        },
    },
]

TOOL_NAMES: set[str] = {tool["name"] for tool in TOOLS}


def ensure_adb_forward(
    url: str,
    serial: str | None = None,
    device_port: int = DEVICE_PORT,
) -> tuple[bool, str]:
    parsed = client.urllib.parse.urlparse(url)
    host_port = parsed.port or client.DEFAULT_HOST_PORT
    return client.setup_adb_forward(host_port=host_port, device_port=device_port, serial=serial)


def forward_to_device(
    method: str,
    arguments: dict[str, Any],
    *,
    url: str | None = None,
    agent_id: str | None = None,
    auth_token: str | None = None,
    auto_adb_forward: bool | None = None,
    serial: str | None = None,
    device_port: int = DEVICE_PORT,
    timeout: float = 10.0,
) -> dict[str, Any]:
    target_url = url or CONTROL_PLANE_URL
    eff_agent_id = agent_id or AGENT_ID
    eff_auto_fwd = AUTO_ADB_FORWARD if auto_adb_forward is None else auto_adb_forward
    eff_serial = serial if serial is not None else ADB_SERIAL
    eff_token = client.resolve_auth_token(
        explicit_token=auth_token if auth_token is not None else AUTH_TOKEN,
        actor="ai",
        serial=eff_serial,
        auto_read_device=(auth_token is None and AUTH_TOKEN is None),
    )

    rpc_payload = client.build_rpc_request(
        method=method,
        params=arguments,
        actor="ai",
        agent_id=eff_agent_id,
        auth_token=eff_token,
    )
    return client.send_http_url(
        target_url,
        rpc_payload,
        auth_token=eff_token,
        auto_forward=eff_auto_fwd,
        device_port=device_port,
        serial=eff_serial,
        timeout=timeout,
    )


def _tool_error_result(msg_id: Any, code: str, message: str) -> dict[str, Any]:
    return {
        "jsonrpc": "2.0",
        "id": msg_id,
        "result": {
            "content": [
                {
                    "type": "text",
                    "text": json.dumps({"ok": False, "error": {"code": code, "message": message}}),
                }
            ],
            "isError": True,
        },
    }


def handle_message(
    msg: Any,
    *,
    control_plane_url: str | None = None,
    agent_id: str | None = None,
    auth_token: str | None = None,
    auto_adb_forward: bool | None = None,
) -> dict[str, Any] | None:
    if not isinstance(msg, dict):
        return {
            "jsonrpc": "2.0",
            "id": None,
            "error": {"code": -32600, "message": "Invalid Request: JSON-RPC message must be an object."},
        }

    msg_id = msg.get("id")
    method = msg.get("method")
    if not isinstance(method, str) or not method:
        return {
            "jsonrpc": "2.0",
            "id": msg_id,
            "error": {"code": -32600, "message": "Invalid Request: 'method' must be a non-empty string."},
        }

    raw_params = msg.get("params")
    if raw_params is None:
        params: dict[str, Any] = {}
    elif isinstance(raw_params, dict):
        params = raw_params
    else:
        return {
            "jsonrpc": "2.0",
            "id": msg_id,
            "error": {"code": -32602, "message": "Invalid params: 'params' must be a JSON object."},
        }

    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": msg_id,
            "result": {
                "protocolVersion": "2024-11-05",
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "solos-bubbles-mcp", "version": "0.2.0"},
            },
        }
    if method == "notifications/initialized":
        return None
    if method == "ping":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {"tools": TOOLS}}
    if method == "tools/call":
        tool_name = params.get("name")
        if not isinstance(tool_name, str) or not tool_name:
            return _tool_error_result(msg_id, "INVALID_ARGUMENT", "Tool call missing string 'name'.")
        raw_arguments = params.get("arguments")
        if raw_arguments is None:
            arguments: dict[str, Any] = {}
        elif isinstance(raw_arguments, dict):
            arguments = raw_arguments
        else:
            return _tool_error_result(
                msg_id,
                "INVALID_ARGUMENT",
                "Tool call 'arguments' must be a JSON object.",
            )
        if tool_name not in TOOL_NAMES:
            return _tool_error_result(msg_id, "INVALID_ARGUMENT", f"Unknown tool: '{tool_name}'")

        device_resp = forward_to_device(
            tool_name,
            arguments,
            url=control_plane_url,
            agent_id=agent_id,
            auth_token=auth_token,
            auto_adb_forward=auto_adb_forward,
        )
        return {
            "jsonrpc": "2.0",
            "id": msg_id,
            "result": {
                "content": [{"type": "text", "text": json.dumps(device_resp, indent=2)}],
                "isError": not bool(device_resp.get("ok", False)),
            },
        }
    return {
        "jsonrpc": "2.0",
        "id": msg_id,
        "error": {"code": -32601, "message": f"Method not found: {method}"},
    }


def main() -> int:
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError as exc:
            err = {
                "jsonrpc": "2.0",
                "id": None,
                "error": {"code": -32700, "message": f"Parse error: {exc}"},
            }
            sys.stdout.write(json.dumps(err) + "\n")
            sys.stdout.flush()
            continue

        try:
            resp = handle_message(msg)
        except Exception as exc:  # noqa: BLE001 — isolate per-request errors so server stays alive
            req_id = msg.get("id") if isinstance(msg, dict) else None
            resp = {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32603, "message": f"Internal MCP server error: {exc}"},
            }

        if resp is not None:
            sys.stdout.write(json.dumps(resp) + "\n")
            sys.stdout.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
