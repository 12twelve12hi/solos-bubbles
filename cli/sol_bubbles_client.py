#!/usr/bin/env python3
"""
Shared resilient transport & auth client for `cli/sol-bubble` and `mcp/sol_bubbles_mcp.py`.

Provides:
- Cryptographic bearer token auto-resolution (explicit arg -> env var -> ADB `run-as` private file)
  with strict separation between `controlplane_token` (AI) and `operator_token` (Human/System).
- Separate `--host-port` and `--device-port` ADB forwarding support.
- Resilient loopback HTTP/1.1 JSON-RPC & SSE client catching TimeoutError/URLError/OSError cleanly.
- Honest base64 ADB broadcast transport (`--es payload_b64`) polling app-private
  `files/rpc_responses/<id>.json` and returning `DELIVERY_UNCONFIRMED` on timeout (never fabricating ok=true).
- Named preset catalog aligned with `:core-state`'s `WorkspacePresetCatalog` (Research, Review, Focus).
"""

from __future__ import annotations

import base64
import json
import os
import re
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from typing import Any

DEFAULT_HOST = "127.0.0.1"
DEFAULT_HOST_PORT = 8765
DEFAULT_DEVICE_PORT = 8765
DEFAULT_PORT = DEFAULT_HOST_PORT

BROADCAST_ACTION = "com.daylight.solos.bubbles.ACTION_RPC"
APP_PACKAGE = "com.daylight.solos.bubbles"
PRIVATE_RESPONSES_SUBDIR = "files/rpc_responses"
AGENT_TOKEN_RELPATH = "files/controlplane_token"
OPERATOR_TOKEN_RELPATH = "files/operator_token"

BUILTIN_PRESET_NAMES: tuple[str, ...] = ("research", "review", "focus")

# Mirrors `:core-state` WorkspacePresetCatalog 1:1 (used when custom overrides like --keep-existing are passed).
BUILTIN_PRESETS: dict[str, dict[str, Any]] = {
    "research": {
        "presetName": "Research",
        "replaceExistingEphemeral": True,
        "autonomyTier": "silent_stage",
        "mode": "atomic",
        "bubbles": [
            {
                "kind": "link",
                "target": {
                    "packageName": APP_PACKAGE,
                    "link": {
                        "url": "https://daylightcomputer.com/product",
                        "readerMode": True,
                    },
                },
                "label": "LivePaper Spec",
                "presentation": "collapsed_dock",
                "pinPolicy": "ephemeral",
            },
            {
                "kind": "micro_tool",
                "target": {"packageName": APP_PACKAGE},
                "label": "Research Scratchpad",
                "presentation": "collapsed_dock",
                "pinPolicy": "session_pinned",
                "stableKey": "preset:research:scratchpad",
                "microToolSpec": {
                    "toolType": "scratchpad",
                    "title": "Research Scratchpad",
                    "body": "Capture key insights while reading.",
                },
            },
            {
                "kind": "app",
                "target": {"packageName": "md.obsidian"},
                "label": "Obsidian",
                "presentation": "collapsed_dock",
                "pinPolicy": "session_pinned",
            },
        ],
    },
    "review": {
        "presetName": "Review",
        "replaceExistingEphemeral": True,
        "autonomyTier": "silent_stage",
        "mode": "atomic",
        "bubbles": [
            {
                "kind": "micro_tool",
                "target": {"packageName": APP_PACKAGE},
                "label": "Agent Monitor",
                "presentation": "collapsed_dock",
                "pinPolicy": "ephemeral",
                "stableKey": "preset:review:agent_monitor",
                "microToolSpec": {
                    "toolType": "agent_progress",
                    "title": "PR Review Agent",
                    "body": "Awaiting human sign-off.",
                    "progressFraction": 0.85,
                },
            },
            {
                "kind": "micro_tool",
                "target": {"packageName": APP_PACKAGE},
                "label": "Sign-Off Checklist",
                "presentation": "collapsed_dock",
                "pinPolicy": "session_pinned",
                "stableKey": "preset:review:checklist",
                "microToolSpec": {
                    "toolType": "checklist",
                    "title": "Sign-Off Checklist",
                    "checklistItems": [
                        {"id": "r1", "text": "Check unit tests", "checked": True},
                        {"id": "r2", "text": "Inspect monochrome contrast", "checked": False},
                        {"id": "r3", "text": "Confirm zero idle overhead", "checked": False},
                    ],
                },
            },
        ],
    },
    "focus": {
        "presetName": "Focus",
        "replaceExistingEphemeral": True,
        "autonomyTier": "silent_stage",
        "mode": "atomic",
        "bubbles": [
            {
                "kind": "micro_tool",
                "target": {"packageName": APP_PACKAGE},
                "label": "Focus Timer",
                "presentation": "collapsed_dock",
                "pinPolicy": "session_pinned",
                "stableKey": "preset:focus:timer",
                "microToolSpec": {
                    "toolType": "timer",
                    "title": "Deep Work (25m)",
                    "body": "Calm LivePaper focus session",
                },
            },
        ],
    },
}


def strip_none(value: Any) -> Any:
    if isinstance(value, dict):
        return {k: strip_none(v) for k, v in value.items() if v is not None}
    if isinstance(value, list):
        return [strip_none(v) for v in value]
    return value


def resolve_serial(explicit_serial: str | None = None) -> str | None:
    if explicit_serial:
        return explicit_serial
    return os.environ.get("ADB_SERIAL") or os.environ.get("ANDROID_SERIAL") or None


def adb_base_cmd(serial: str | None = None) -> list[str]:
    eff_serial = resolve_serial(serial)
    cmd = ["adb"]
    if eff_serial:
        cmd.extend(["-s", eff_serial])
    return cmd


def sanitize_request_id(req_id: str) -> str:
    cleaned = re.sub(r"[^a-zA-Z0-9._-]", "_", req_id)
    return cleaned or "rpc"


def read_device_private_file(
    rel_path: str,
    *,
    serial: str | None = None,
    timeout: float = 5.0,
) -> str | None:
    """Reads an app-private file via `adb shell run-as` (with `su 0` fallback for rooted DC-1)."""
    base = adb_base_cmd(serial)
    run_as_cmd = base + ["shell", "run-as", APP_PACKAGE, "cat", rel_path]
    try:
        proc = subprocess.run(
            run_as_cmd, capture_output=True, text=True, check=False, timeout=timeout
        )
        if proc.returncode == 0 and proc.stdout.strip():
            return proc.stdout.strip()
    except (OSError, subprocess.TimeoutExpired):
        return None

    su_cmd = base + ["shell", "su", "0", "cat", f"/data/data/{APP_PACKAGE}/{rel_path}"]
    try:
        proc = subprocess.run(
            su_cmd, capture_output=True, text=True, check=False, timeout=timeout
        )
        if proc.returncode == 0 and proc.stdout.strip():
            return proc.stdout.strip()
    except (OSError, subprocess.TimeoutExpired):
        return None
    return None


def resolve_auth_token(
    *,
    explicit_token: str | None = None,
    actor: str = "ai",
    serial: str | None = None,
    auto_read_device: bool = True,
) -> str | None:
    """
    Resolves bearer token cleanly:
    1. Explicit `--token` argument.
    2. Environment variable (`SOLOS_BUBBLES_OPERATOR_TOKEN` for human/system, else `SOLOS_BUBBLES_TOKEN`).
    3. Automatic read from device via `adb shell run-as com.daylight.solos.bubbles cat files/...`.
    """
    if explicit_token and explicit_token.strip():
        return explicit_token.strip()

    is_operator = actor.lower() in ("human", "system")
    if is_operator:
        env_op = os.environ.get("SOLOS_BUBBLES_OPERATOR_TOKEN", "").strip()
        if env_op:
            return env_op
        env_tok = os.environ.get("SOLOS_BUBBLES_TOKEN", "").strip()
        if env_tok:
            return env_tok
    else:
        env_tok = os.environ.get("SOLOS_BUBBLES_TOKEN", "").strip()
        if env_tok:
            return env_tok

    if not auto_read_device:
        return None

    token_relpath = OPERATOR_TOKEN_RELPATH if is_operator else AGENT_TOKEN_RELPATH
    return read_device_private_file(token_relpath, serial=serial)


def setup_adb_forward(
    host_port: int = DEFAULT_HOST_PORT,
    device_port: int = DEFAULT_DEVICE_PORT,
    serial: str | None = None,
) -> tuple[bool, str]:
    cmd = adb_base_cmd(serial) + ["forward", f"tcp:{host_port}", f"tcp:{device_port}"]
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, check=False, timeout=10)
    except (OSError, subprocess.TimeoutExpired) as exc:
        return False, str(exc)
    output = (proc.stdout or proc.stderr).strip()
    return proc.returncode == 0, output


def build_rpc_request(
    method: str,
    params: dict[str, Any],
    actor: str = "ai",
    agent_id: str | None = None,
    auth_token: str | None = None,
    req_id: str | int | None = None,
) -> dict[str, Any]:
    caller: dict[str, Any] = {"actor": actor}
    if agent_id:
        caller["agentId"] = agent_id
    if auth_token:
        caller["authToken"] = auth_token
    return {
        "jsonrpc": "2.0",
        "id": req_id if req_id is not None else str(uuid.uuid4())[:8],
        "caller": caller,
        "method": method,
        "params": strip_none(params),
    }


def build_http_headers(
    actor: str | None,
    agent_id: str | None,
    auth_token: str | None,
    content_type: str | None = "application/json",
    extra_headers: dict[str, str] | None = None,
) -> dict[str, str]:
    headers: dict[str, str] = {}
    if content_type:
        headers["Content-Type"] = content_type
    if actor:
        headers["X-Actor"] = actor
    if agent_id:
        headers["X-Agent-Id"] = agent_id
    if auth_token:
        headers["Authorization"] = f"Bearer {auth_token}"
    if extra_headers:
        headers.update(extra_headers)
    return headers


def check_health(
    host: str = DEFAULT_HOST,
    port: int = DEFAULT_HOST_PORT,
    *,
    timeout: float = 3.0,
) -> tuple[bool, dict[str, Any]]:
    url = f"http://{host}:{port}/health"
    req = urllib.request.Request(url, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            ok = bool(data.get("ok")) and data.get("service") == "solos-bubbles"
            return ok, data
    except (urllib.error.URLError, TimeoutError, socket.timeout, OSError, json.JSONDecodeError) as exc:
        return False, {"ok": False, "error": str(exc)}


def send_http_url(
    url: str,
    payload: dict[str, Any],
    *,
    auth_token: str | None = None,
    auto_forward: bool = False,
    device_port: int = DEFAULT_DEVICE_PORT,
    serial: str | None = None,
    timeout: float = 10.0,
) -> dict[str, Any]:
    parsed = urllib.parse.urlparse(url)
    host = parsed.hostname or DEFAULT_HOST
    host_port = parsed.port or DEFAULT_HOST_PORT
    req_id = payload.get("id", "unknown")

    caller = payload.get("caller") or {}
    eff_token = auth_token or caller.get("authToken")
    headers = build_http_headers(
        actor=caller.get("actor"),
        agent_id=caller.get("agentId"),
        auth_token=eff_token,
    )
    body = json.dumps(payload).encode("utf-8")

    def _do_request() -> dict[str, Any]:
        req = urllib.request.Request(url, data=body, headers=headers, method="POST")
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw_text = resp.read().decode("utf-8")
            return json.loads(raw_text)

    try:
        return _do_request()
    except urllib.error.HTTPError as exc:
        raw = ""
        try:
            raw = exc.read().decode("utf-8", errors="replace")
        except OSError:
            pass
        try:
            decoded = json.loads(raw)
            if isinstance(decoded, dict):
                decoded.setdefault("httpStatus", exc.code)
                return decoded
        except json.JSONDecodeError:
            pass
        err_code = "PERMISSION_DENIED" if exc.code in (401, 403) else "INTERNAL_ERROR"
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "ok": False,
            "httpStatus": exc.code,
            "error": {
                "code": err_code,
                "message": f"HTTP {exc.code} from {url}: {raw or exc.reason}",
            },
        }
    except (urllib.error.URLError, TimeoutError, socket.timeout, OSError) as exc:
        if auto_forward and host in ("127.0.0.1", "localhost"):
            ok, msg = setup_adb_forward(
                host_port=host_port, device_port=device_port, serial=serial
            )
            if ok:
                try:
                    return _do_request()
                except (urllib.error.URLError, TimeoutError, socket.timeout, OSError) as retry_exc:
                    exc = retry_exc
                except urllib.error.HTTPError as http_exc:
                    raw = ""
                    try:
                        raw = http_exc.read().decode("utf-8", errors="replace")
                        decoded = json.loads(raw)
                        if isinstance(decoded, dict):
                            decoded.setdefault("httpStatus", http_exc.code)
                            return decoded
                    except (OSError, json.JSONDecodeError):
                        pass
                    return {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "ok": False,
                        "httpStatus": http_exc.code,
                        "error": {
                            "code": "PERMISSION_DENIED" if http_exc.code in (401, 403) else "INTERNAL_ERROR",
                            "message": f"HTTP {http_exc.code} from {url}: {raw or http_exc.reason}",
                        },
                    }
            else:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "ok": False,
                    "error": {
                        "code": "INTERNAL_ERROR",
                        "message": (
                            f"HTTP control plane unreachable at {url} ({exc}); "
                            f"auto adb forward failed: {msg}"
                        ),
                    },
                }

        hint = (
            f" Run `sol-bubble --host-port {host_port} --device-port {device_port} setup-adb` "
            f"or `adb forward tcp:{host_port} tcp:{device_port}`."
            if host in ("127.0.0.1", "localhost")
            else ""
        )
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "ok": False,
            "error": {
                "code": "INTERNAL_ERROR",
                "message": f"HTTP control plane unreachable at {url}: {exc}.{hint}",
            },
        }
    except json.JSONDecodeError as exc:
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "ok": False,
            "error": {
                "code": "INTERNAL_ERROR",
                "message": f"Invalid JSON response from {url}: {exc}",
            },
        }


def send_http(
    host: str,
    port: int,
    payload: dict[str, Any],
    *,
    auth_token: str | None = None,
    auto_forward: bool = False,
    device_port: int = DEFAULT_DEVICE_PORT,
    serial: str | None = None,
    timeout: float = 10.0,
) -> dict[str, Any]:
    url = f"http://{host}:{port}/v1/rpc"
    return send_http_url(
        url,
        payload,
        auth_token=auth_token,
        auto_forward=auto_forward,
        device_port=device_port,
        serial=serial,
        timeout=timeout,
    )


def parse_ordered_broadcast_response(text: str, expected_req_id: str) -> dict[str, Any] | None:
    """Extracts and correlates a JSON RpcResponse from ordered `am broadcast` stdout."""
    m = re.search(r'data="(\{.*\})"', text)
    if not m:
        return None
    unescaped = m.group(1).replace('\\"', '"')
    try:
        parsed = json.loads(unescaped)
    except json.JSONDecodeError:
        return None
    if not isinstance(parsed, dict):
        return None
    if str(parsed.get("id", "")) != str(expected_req_id):
        return None
    return parsed


def send_adb(
    serial: str | None,
    payload: dict[str, Any],
    *,
    auth_token: str | None = None,
    poll_timeout_s: float = 3.0,
) -> dict[str, Any]:
    """
    Sends a JSON-RPC request over ADB broadcast using base64 (`--es payload_b64`), then
    correlates the response via ordered broadcast resultData OR app-private
    `files/rpc_responses/<id>.json` (via `run-as`).

    Honesty guarantee: NEVER fabricates `ok: True` on timeout; fails with `DELIVERY_UNCONFIRMED`.
    """
    req_id = str(payload["id"])
    safe_id = sanitize_request_id(req_id)

    caller = dict(payload.get("caller") or {})
    eff_token = auth_token or caller.get("authToken")
    if eff_token:
        caller["authToken"] = eff_token
    wire_payload = dict(payload)
    wire_payload["caller"] = caller

    compact = json.dumps(wire_payload, separators=(",", ":")).encode("utf-8")
    payload_b64 = base64.b64encode(compact).decode("ascii")

    base = adb_base_cmd(serial)
    cmd = base + [
        "shell",
        "am",
        "broadcast",
        "-a",
        BROADCAST_ACTION,
        "-p",
        APP_PACKAGE,
        "--es",
        "payload_b64",
        payload_b64,
        "--es",
        "id",
        req_id,
    ]
    if eff_token:
        cmd.extend(["--es", "token", eff_token])

    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, check=False, timeout=15)
    except (OSError, subprocess.TimeoutExpired) as exc:
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "ok": False,
            "error": {"code": "INTERNAL_ERROR", "message": f"ADB broadcast failed: {exc}"},
        }

    if proc.returncode != 0:
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "ok": False,
            "error": {
                "code": "INTERNAL_ERROR",
                "message": (proc.stderr or proc.stdout).strip() or "ADB broadcast returned non-zero",
            },
        }

    # 1) Check if ordered broadcast result already carried the correlated JSON response.
    parsed = parse_ordered_broadcast_response(proc.stdout, req_id)
    if parsed is not None:
        return parsed

    # 2) Poll app-private `files/rpc_responses/<safe_id>.json` under a single bounded deadline.
    rel_response_path = f"{PRIVATE_RESPONSES_SUBDIR}/{safe_id}.json"
    deadline = time.monotonic() + max(0.05, poll_timeout_s)
    while time.monotonic() < deadline:
        remaining = max(0.2, deadline - time.monotonic())
        raw = read_device_private_file(rel_response_path, serial=serial, timeout=min(3.0, remaining))
        if raw and raw.startswith("{"):
            try:
                candidate = json.loads(raw)
                if isinstance(candidate, dict) and str(candidate.get("id", "")) == req_id:
                    return candidate
            except json.JSONDecodeError:
                pass
        sleep_s = min(0.15, max(0.0, deadline - time.monotonic()))
        if sleep_s > 0:
            time.sleep(sleep_s)

    return {
        "jsonrpc": "2.0",
        "id": req_id,
        "ok": False,
        "deliveryStatus": "outcome_unknown",
        "error": {
            "code": "DELIVERY_UNCONFIRMED",
            "message": (
                f"ADB broadcast was submitted for request '{req_id}', but no correlated response "
                f"was confirmed within {poll_timeout_s:.1f}s."
            ),
        },
    }


def stream_events(
    host: str,
    port: int,
    *,
    actor: str | None = None,
    agent_id: str | None = None,
    auth_token: str | None = None,
    last_event_id: str | None = None,
    auto_forward: bool = False,
    device_port: int = DEFAULT_DEVICE_PORT,
    serial: str | None = None,
    max_events: int | None = None,
    timeout: float | None = None,
    raw: bool = False,
    out_stream: Any = None,
) -> int:
    """Subscribe to GET /v1/events SSE stream and print parsed ReactiveEvent frames."""
    writer = out_stream or sys.stdout
    url = f"http://{host}:{port}/v1/events"
    extra = {"Accept": "text/event-stream"}
    if last_event_id:
        extra["Last-Event-ID"] = last_event_id
    headers = build_http_headers(actor, agent_id, auth_token, content_type=None, extra_headers=extra)

    def _open_stream() -> Any:
        req = urllib.request.Request(url, headers=headers, method="GET")
        return urllib.request.urlopen(req, timeout=timeout)

    count = 0
    event_type: str | None = None
    event_id: str | None = None
    data_lines: list[str] = []

    try:
        try:
            resp_ctx = _open_stream()
        except urllib.error.URLError:
            if auto_forward and host in ("127.0.0.1", "localhost"):
                ok, _ = setup_adb_forward(host_port=port, device_port=device_port, serial=serial)
                if ok:
                    resp_ctx = _open_stream()
                else:
                    raise
            else:
                raise

        with resp_ctx as resp:
            for raw_line in resp:
                line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
                if raw:
                    writer.write(line + "\n")
                    writer.flush()
                if not line:
                    if data_lines:
                        data_str = "\n".join(data_lines)
                        if not raw:
                            try:
                                parsed = json.loads(data_str)
                                writer.write(json.dumps(parsed) + "\n")
                            except json.JSONDecodeError:
                                writer.write(
                                    json.dumps(
                                        {"id": event_id, "event": event_type, "data": data_str}
                                    )
                                    + "\n"
                                )
                            writer.flush()
                        count += 1
                        event_type = None
                        event_id = None
                        data_lines = []
                        if max_events is not None and count >= max_events:
                            return 0
                    continue
                if line.startswith(":"):
                    continue
                if line.startswith("event:"):
                    event_type = line[len("event:") :].strip()
                elif line.startswith("id:"):
                    event_id = line[len("id:") :].strip()
                elif line.startswith("data:"):
                    data_lines.append(line[len("data:") :].strip())
    except KeyboardInterrupt:
        return 0
    except urllib.error.HTTPError as exc:
        body = ""
        try:
            body = exc.read().decode("utf-8", errors="replace")
        except OSError:
            pass
        err = {
            "ok": False,
            "httpStatus": exc.code,
            "error": {
                "code": "PERMISSION_DENIED" if exc.code in (401, 403) else "INTERNAL_ERROR",
                "message": f"SSE stream HTTP {exc.code} at {url}: {body or exc.reason}",
            },
        }
        writer.write(json.dumps(err, indent=2) + "\n")
        writer.flush()
        return 1
    except (urllib.error.URLError, TimeoutError, socket.timeout, OSError) as exc:
        err = {
            "ok": False,
            "error": {"code": "INTERNAL_ERROR", "message": f"SSE stream error at {url}: {exc}"},
        }
        writer.write(json.dumps(err, indent=2) + "\n")
        writer.flush()
        return 1
    return 0
