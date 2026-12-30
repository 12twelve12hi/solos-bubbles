#!/usr/bin/env python3
"""
Zero-dependency MCP (Model Context Protocol) stdio JSON-RPC 2.0 server exposing
all 12 Sol:OS Bubbles AI Control Plane primitives (`bubbles.*`) conforming strictly
to `schema/bubbles-api.json`.

Forwards tool calls to the DC-1 local loopback HTTP control plane
(`http://127.0.0.1:8765/v1/rpc`, reachable over USB/Wireless ADB via
`adb forward tcp:8765 tcp:8765`).
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from typing import Any

DEFAULT_CONTROL_PLANE_URL = "http://127.0.0.1:8765/v1/rpc"
CONTROL_PLANE_URL = os.environ.get("SOLOS_BUBBLES_URL", DEFAULT_CONTROL_PLANE_URL)
AGENT_ID = os.environ.get("SOLOS_BUBBLES_AGENT_ID", "mcp-agent")
AUTH_TOKEN = os.environ.get("SOLOS_BUBBLES_TOKEN")
AUTO_ADB_FORWARD = os.environ.get("SOLOS_BUBBLES_AUTO_ADB_FORWARD", "0") in ("1", "true", "yes")
ADB_SERIAL = os.environ.get("ADB_SERIAL")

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
                "packageFilter": {"type": "string"},
                "query": {"type": "string"},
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
                "packageName": {"type": "string", "minLength": 1},
                "component": {"type": "string"},
                "intentUri": {"type": "string"},
                "label": {"type": "string", "maxLength": 48},
                "presentation": {
                    "type": "string",
                    "enum": [
                        "collapsed_dock",
                        "expanded_floating",
                        "expanded_side_sheet",
                        "overflow",
                    ],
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
                "reason": {"type": "string", "maxLength": 160},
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
                "shortcutId": {"type": "string"},
                "locusId": {"type": "string"},
                "conversationKey": {"type": "string"},
                "intentUri": {"type": "string"},
                "contactName": {"type": "string", "maxLength": 48},
                "presentation": {
                    "type": "string",
                    "enum": [
                        "collapsed_dock",
                        "expanded_floating",
                        "expanded_side_sheet",
                        "overflow",
                    ],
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
                "reason": {"type": "string", "maxLength": 160},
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
                "title": {"type": "string", "maxLength": 160},
                "presentation": {
                    "type": "string",
                    "enum": [
                        "collapsed_dock",
                        "expanded_floating",
                        "expanded_side_sheet",
                        "overflow",
                    ],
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
                "reason": {"type": "string", "maxLength": 160},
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
                "id": {"type": "string"},
                "label": {"type": "string", "minLength": 1, "maxLength": 48},
                "monochromeIcon": {"type": "object"},
                "microToolSpec": {
                    "type": "object",
                    "required": ["toolType", "title"],
                    "properties": {
                        "toolType": {
                            "type": "string",
                            "enum": [
                                "timer",
                                "scratchpad",
                                "checklist",
                                "agent_progress",
                                "quick_capture",
                                "custom_card",
                            ],
                        },
                        "title": {"type": "string", "maxLength": 64},
                        "body": {"type": "string", "maxLength": 1024},
                        "progressFraction": {"type": "number", "minimum": 0.0, "maximum": 1.0},
                        "checklistItems": {"type": "array", "items": {"type": "object"}},
                        "actions": {"type": "array", "items": {"type": "object"}},
                    },
                },
                "statusGlyph": {
                    "type": "string",
                    "enum": [
                        "idle",
                        "loading",
                        "running",
                        "needs_human",
                        "unread_count",
                        "done",
                        "error",
                    ],
                    "default": "idle",
                },
                "shortCaption": {"type": "string", "maxLength": 96},
                "presentation": {
                    "type": "string",
                    "enum": [
                        "collapsed_dock",
                        "expanded_floating",
                        "expanded_side_sheet",
                        "overflow",
                    ],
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
                "reason": {"type": "string", "maxLength": 160},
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
                    "enum": [
                        "collapsed_dock",
                        "expanded_floating",
                        "expanded_side_sheet",
                        "overflow",
                        "dismissed",
                    ],
                },
                "geometry": GEOMETRY_SCHEMA,
                "autonomyTier": {
                    "type": "string",
                    "enum": ["silent_stage", "subtle_nudge", "active_present"],
                    "default": "active_present",
                },
                "reason": {"type": "string", "maxLength": 160},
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
                    "enum": [
                        "idle",
                        "loading",
                        "running",
                        "needs_human",
                        "unread_count",
                        "done",
                        "error",
                    ],
                },
                "unreadCount": {"type": "integer", "minimum": 0},
                "shortCaption": {"type": "string", "maxLength": 96},
                "microToolSpec": {"type": "object"},
                "linkUpdate": {"type": "object"},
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
                "reason": {"type": "string", "maxLength": 160},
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
                "agentId": {"type": "string"},
                "includePinned": {"type": "boolean", "default": False},
            },
        },
    },
    {
        "name": "bubbles.apply_workspace_preset",
        "description": (
            "Atomically stage a coordinated set of app, conversation, link, and micro-tool "
            "bubbles as a calm workspace preset."
        ),
        "inputSchema": {
            "type": "object",
            "additionalProperties": False,
            "required": ["presetName", "bubbles"],
            "properties": {
                "presetName": {"type": "string", "minLength": 1, "maxLength": 48},
                "replaceExistingEphemeral": {"type": "boolean", "default": True},
                "autonomyTier": {
                    "type": "string",
                    "enum": ["silent_stage", "subtle_nudge", "active_present"],
                    "default": "silent_stage",
                },
                "bubbles": {
                    "type": "array",
                    "maxItems": 8,
                    "items": {"type": "object"},
                },
                "reason": {"type": "string", "maxLength": 160},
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
                "limit": {"type": "integer", "minimum": 1, "maximum": 256, "default": 50},
            },
        },
    },
]

TOOL_NAMES: set[str] = {tool["name"] for tool in TOOLS}


def ensure_adb_forward(url: str, serial: str | None = None) -> tuple[bool, str]:
    parsed = urllib.parse.urlparse(url)
    port = parsed.port or 8765
    cmd = ["adb"]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(["forward", f"tcp:{port}", f"tcp:{port}"])
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, check=False, timeout=10)
    except (OSError, subprocess.TimeoutExpired) as exc:
        return False, str(exc)
    return proc.returncode == 0, (proc.stdout or proc.stderr).strip()


def forward_to_device(
    method: str,
    arguments: dict[str, Any],
    *,
    url: str | None = None,
    agent_id: str | None = None,
    auth_token: str | None = None,
    auto_adb_forward: bool | None = None,
    serial: str | None = None,
    timeout: float = 10.0,
) -> dict[str, Any]:
    target_url = url or CONTROL_PLANE_URL
    eff_agent_id = agent_id or AGENT_ID
    eff_token = auth_token if auth_token is not None else AUTH_TOKEN
    eff_auto_fwd = AUTO_ADB_FORWARD if auto_adb_forward is None else auto_adb_forward
    eff_serial = serial if serial is not None else ADB_SERIAL

    caller: dict[str, Any] = {"actor": "ai", "agentId": eff_agent_id}
    if eff_token:
        caller["authToken"] = eff_token

    rpc_payload = {
        "jsonrpc": "2.0",
        "id": str(uuid.uuid4())[:8],
        "caller": caller,
        "method": method,
        "params": arguments,
    }
    headers: dict[str, str] = {
        "Content-Type": "application/json",
        "X-Actor": "ai",
        "X-Agent-Id": eff_agent_id,
    }
    if eff_token:
        headers["Authorization"] = f"Bearer {eff_token}"

    body = json.dumps(rpc_payload).encode("utf-8")

    def _call() -> dict[str, Any]:
        req = urllib.request.Request(target_url, data=body, headers=headers, method="POST")
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))

    try:
        return _call()
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        try:
            return json.loads(raw)
        except json.JSONDecodeError:
            return {
                "ok": False,
                "error": {
                    "code": "INTERNAL_ERROR",
                    "message": f"HTTP {exc.code} from {target_url}: {raw}",
                },
            }
    except urllib.error.URLError as exc:
        if eff_auto_fwd:
            ok, msg = ensure_adb_forward(target_url, serial=eff_serial)
            if ok:
                try:
                    return _call()
                except urllib.error.URLError as retry_exc:
                    exc = retry_exc
            else:
                return {
                    "ok": False,
                    "error": {
                        "code": "INTERNAL_ERROR",
                        "message": (
                            f"Unable to reach Sol:OS Bubbles control plane at {target_url} ({exc}); "
                            f"adb forward failed: {msg}"
                        ),
                    },
                }
        return {
            "ok": False,
            "error": {
                "code": "INTERNAL_ERROR",
                "message": f"Unable to reach Sol:OS Bubbles control plane at {target_url}: {exc}",
            },
        }


def handle_message(
    msg: dict[str, Any],
    *,
    control_plane_url: str | None = None,
    agent_id: str | None = None,
    auth_token: str | None = None,
    auto_adb_forward: bool | None = None,
) -> dict[str, Any] | None:
    msg_id = msg.get("id")
    method = msg.get("method")
    params = msg.get("params") or {}

    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": msg_id,
            "result": {
                "protocolVersion": "2024-11-05",
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "solos-bubbles-mcp", "version": "0.1.0"},
            },
        }
    if method == "notifications/initialized":
        return None
    if method == "ping":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {"tools": TOOLS}}
    if method == "tools/call":
        tool_name = params.get("name", "")
        arguments = params.get("arguments") or {}
        if tool_name not in TOOL_NAMES:
            return {
                "jsonrpc": "2.0",
                "id": msg_id,
                "result": {
                    "content": [
                        {
                            "type": "text",
                            "text": json.dumps(
                                {
                                    "ok": False,
                                    "error": {
                                        "code": "INVALID_ARGUMENT",
                                        "message": f"Unknown tool: '{tool_name}'",
                                    },
                                }
                            ),
                        }
                    ],
                    "isError": True,
                },
            }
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
        resp = handle_message(msg)
        if resp is not None:
            sys.stdout.write(json.dumps(resp) + "\n")
            sys.stdout.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
