"""
Shared authenticated HTTP RPC + SSE transport wrapper for Sol:OS Bubbles workflows.

Reuses `cli/sol_bubbles_client.py` directly so all workflows inherit:
- Bearer token resolution (explicit -> env var -> ADB `run-as` private file)
- Strict AI (`controlplane_token`) vs Operator (`operator_token`) separation
- Loopback HTTP/1.1 JSON-RPC 2.0 transport with optional `--auto-forward`
- Resilient SSE streaming (`GET /v1/events`) with `Last-Event-ID` support
- Offline `--dry-run` recording that returns realistic synthetic responses
"""

from __future__ import annotations

import json
import os
import socket
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Iterator

_WORKFLOWS_DIR = Path(__file__).resolve().parent.parent
_REPO_ROOT = _WORKFLOWS_DIR.parent
_CLI_DIR = str(_REPO_ROOT / "cli")
if _CLI_DIR not in sys.path:
    sys.path.insert(0, _CLI_DIR)

import sol_bubbles_client as client  # noqa: E402

DEFAULT_RPC_URL = f"http://{client.DEFAULT_HOST}:{client.DEFAULT_HOST_PORT}/v1/rpc"
DEFAULT_AGENT_ID = "sol-workflow"


def normalize_rpc_url(url: str | None) -> str:
    """Normalizes a base URL or full RPC URL into `<scheme>://<host>:<port>/v1/rpc`."""
    raw = (url or os.environ.get("SOLOS_BUBBLES_URL") or DEFAULT_RPC_URL).strip()
    if not raw:
        return DEFAULT_RPC_URL
    if "://" not in raw:
        raw = f"http://{raw}"
    parsed = urllib.parse.urlparse(raw)
    path = parsed.path or ""
    if not path or path == "/":
        path = "/v1/rpc"
    return urllib.parse.urlunparse(
        (parsed.scheme or "http", parsed.netloc, path, "", "", "")
    )


def derive_events_url(rpc_url: str) -> str:
    """Derives the SSE `/v1/events` URL from any control-plane RPC or base URL."""
    parsed = urllib.parse.urlparse(normalize_rpc_url(rpc_url))
    return urllib.parse.urlunparse((parsed.scheme or "http", parsed.netloc, "/v1/events", "", "", ""))


def derive_health_url(rpc_url: str) -> str:
    """Derives the `/health` URL from any control-plane RPC or base URL."""
    parsed = urllib.parse.urlparse(normalize_rpc_url(rpc_url))
    return urllib.parse.urlunparse((parsed.scheme or "http", parsed.netloc, "/health", "", "", ""))


def extract_error_code(resp: dict[str, Any] | None) -> str | None:
    if not isinstance(resp, dict):
        return None
    err = resp.get("error")
    if isinstance(err, dict):
        code = err.get("code")
        return str(code) if code is not None else None
    return None


def extract_error_message(resp: dict[str, Any] | None) -> str:
    if not isinstance(resp, dict):
        return "Unknown error"
    err = resp.get("error")
    if isinstance(err, dict) and err.get("message"):
        return str(err["message"])
    return "Request failed"


def extract_bubble_id(resp: dict[str, Any] | None, fallback: str | None = None) -> str | None:
    """Extracts bubble ID from an `RpcResponse` (`result.id` or `result.bubble.id`)."""
    if not isinstance(resp, dict):
        return fallback
    result = resp.get("result")
    if isinstance(result, dict):
        if isinstance(result.get("id"), str) and result["id"]:
            return result["id"]
        nested = result.get("bubble")
        if isinstance(nested, dict) and isinstance(nested.get("id"), str) and nested["id"]:
            return nested["id"]
    return fallback


@dataclass
class WorkflowClientConfig:
    url: str = DEFAULT_RPC_URL
    token: str | None = None
    operator_token: str | None = None
    agent_id: str = DEFAULT_AGENT_ID
    auto_forward: bool = False
    serial: str | None = None
    device_port: int = client.DEFAULT_DEVICE_PORT
    timeout: float = 10.0
    dry_run: bool = False
    auto_read_device_token: bool = True

    def __post_init__(self) -> None:
        self.url = normalize_rpc_url(self.url)
        if not self.agent_id:
            self.agent_id = os.environ.get("SOLOS_BUBBLES_AGENT_ID", DEFAULT_AGENT_ID)
        if self.serial is None:
            self.serial = client.resolve_serial()


@dataclass
class WorkflowClient:
    """Stateful RPC + SSE client wrapper with offline `--dry-run` support."""

    config: WorkflowClientConfig
    dry_run_calls: list[dict[str, Any]] = field(default_factory=list)
    _dry_counter: int = 0
    _resolved_agent_token: str | None = None
    _agent_token_checked: bool = False
    _resolved_operator_token: str | None = None
    _operator_token_checked: bool = False

    @property
    def rpc_url(self) -> str:
        return self.config.url

    @property
    def events_url(self) -> str:
        return derive_events_url(self.config.url)

    def resolve_token(self, actor: str = "ai") -> str | None:
        is_op = actor.lower() in ("human", "system")
        if is_op:
            if not self._operator_token_checked:
                self._operator_token_checked = True
                self._resolved_operator_token = client.resolve_auth_token(
                    explicit_token=self.config.operator_token,
                    actor="human",
                    serial=self.config.serial,
                    auto_read_device=(
                        not self.config.dry_run and self.config.auto_read_device_token
                    ),
                )
            return self._resolved_operator_token

        if not self._agent_token_checked:
            self._agent_token_checked = True
            self._resolved_agent_token = client.resolve_auth_token(
                explicit_token=self.config.token,
                actor="ai",
                serial=self.config.serial,
                auto_read_device=(
                    not self.config.dry_run and self.config.auto_read_device_token
                ),
            )
        return self._resolved_agent_token

    def call_rpc(
        self,
        method: str,
        params: dict[str, Any] | None = None,
        *,
        actor: str = "ai",
        agent_id: str | None = None,
        token_override: str | None = None,
        timeout: float | None = None,
    ) -> dict[str, Any]:
        eff_agent = agent_id if agent_id is not None else (self.config.agent_id if actor == "ai" else None)
        eff_token = token_override if token_override is not None else self.resolve_token(actor=actor)
        payload = client.build_rpc_request(
            method=method,
            params=params or {},
            actor=actor,
            agent_id=eff_agent,
            auth_token=eff_token,
        )

        if self.config.dry_run:
            # Redact authToken if any in recorded dry-run output while keeping schema intact.
            recorded = json.loads(json.dumps(payload))
            if isinstance(recorded.get("caller"), dict) and recorded["caller"].get("authToken"):
                recorded["caller"]["authToken"] = "<redacted>"
            self.dry_run_calls.append(recorded)
            return self._synthetic_dry_run_response(payload)

        return client.send_http_url(
            self.rpc_url,
            payload,
            auth_token=eff_token,
            auto_forward=self.config.auto_forward,
            device_port=self.config.device_port,
            serial=self.config.serial,
            timeout=timeout if timeout is not None else self.config.timeout,
        )

    def _synthetic_dry_run_response(self, payload: dict[str, Any]) -> dict[str, Any]:
        self._dry_counter += 1
        method = payload["method"]
        params = payload.get("params") or {}
        req_id = payload.get("id", f"dry-{self._dry_counter}")

        if method == "bubbles.get_workspace":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "ok": True,
                "dryRun": True,
                "result": {
                    "dockedBubbles": [],
                    "activeBubbles": [],
                    "overflowBubbles": [],
                    "focusMode": "off",
                    "stylusActive": False,
                    "typingActive": False,
                    "orientation": "landscape",
                    "railState": "expanded_pill",
                    "timestampEpochMs": int(time.time() * 1000),
                },
            }
        if method == "bubbles.open_link":
            bid = f"dry-link-{self._dry_counter}"
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "ok": True,
                "dryRun": True,
                "result": {
                    "id": bid,
                    "kind": "link",
                    "label": params.get("label") or params.get("title") or "Link",
                    "presentation": params.get("presentation", "collapsed_dock"),
                    "autonomyTier": params.get("autonomyTier", "silent_stage"),
                    "target": {
                        "packageName": client.APP_PACKAGE,
                        "link": {
                            "url": params.get("url"),
                            "readerMode": params.get("readerMode", True),
                        },
                    },
                },
            }
        if method == "bubbles.open_micro_tool":
            bid = params.get("id") or f"dry-tool-{self._dry_counter}"
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "ok": True,
                "dryRun": True,
                "result": {
                    "id": bid,
                    "kind": "micro_tool",
                    "label": params.get("label", "Micro Tool"),
                    "statusGlyph": params.get("statusGlyph", "idle"),
                    "shortCaption": params.get("shortCaption"),
                    "presentation": params.get("presentation", "collapsed_dock"),
                    "autonomyTier": params.get("autonomyTier", "silent_stage"),
                    "microToolSpec": params.get("microToolSpec"),
                },
            }
        if method == "bubbles.update_status":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "ok": True,
                "dryRun": True,
                "result": {
                    "id": params.get("bubbleId"),
                    "statusGlyph": params.get("statusGlyph"),
                    "shortCaption": params.get("shortCaption"),
                },
            }
        if method == "bubbles.clear_ai_staged":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "ok": True,
                "dryRun": True,
                "result": {"clearedCount": 0},
            }
        if method == "bubbles.set_focus_mode":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "ok": True,
                "dryRun": True,
                "result": {"focusMode": params.get("focusMode", "off")},
            }
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "ok": True,
            "dryRun": True,
            "result": {},
        }

    def iter_sse_events(
        self,
        *,
        last_event_id: str | None = None,
        stop_event: threading.Event | None = None,
        read_timeout: float = 15.0,
        actor: str = "ai",
        on_connect: Callable[[], None] | None = None,
    ) -> Iterator[dict[str, Any]]:
        """
        Opens a single HTTP SSE connection to `/v1/events` and yields parsed ReactiveEvent dicts.

        Raises `urllib.error.HTTPError`, `urllib.error.URLError`, `OSError`, or `TimeoutError`
        when the connection fails or drops so callers (like `companion-daemon`) can implement
        reconnect-with-`Last-Event-ID` policies cleanly.
        """
        url = self.events_url
        parsed = urllib.parse.urlparse(url)
        host = parsed.hostname or client.DEFAULT_HOST
        host_port = parsed.port or client.DEFAULT_HOST_PORT
        eff_token = self.resolve_token(actor=actor)
        extra: dict[str, str] = {"Accept": "text/event-stream"}
        if last_event_id:
            extra["Last-Event-ID"] = last_event_id
        headers = client.build_http_headers(
            actor=actor,
            agent_id=self.config.agent_id if actor == "ai" else None,
            auth_token=eff_token,
            content_type=None,
            extra_headers=extra,
        )

        def _open() -> Any:
            req = urllib.request.Request(url, headers=headers, method="GET")
            return urllib.request.urlopen(req, timeout=read_timeout)

        try:
            resp_ctx = _open()
        except urllib.error.URLError:
            if self.config.auto_forward and host in ("127.0.0.1", "localhost"):
                ok, _ = client.setup_adb_forward(
                    host_port=host_port,
                    device_port=self.config.device_port,
                    serial=self.config.serial,
                )
                if ok:
                    resp_ctx = _open()
                else:
                    raise
            else:
                raise

        event_type: str | None = None
        event_id: str | None = None
        data_lines: list[str] = []

        with resp_ctx as resp:
            if on_connect is not None:
                on_connect()
            while True:
                if stop_event is not None and stop_event.is_set():
                    return
                try:
                    raw_line = resp.readline()
                except (TimeoutError, socket.timeout):
                    # Socket idle read timeout — check stop_event and continue listening.
                    if stop_event is not None and stop_event.is_set():
                        return
                    continue
                if not raw_line:
                    # Flush any trailing buffered frame before EOF.
                    if data_lines:
                        yield _parse_sse_frame(event_id, event_type, data_lines)
                    return

                line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
                if not line:
                    if data_lines:
                        frame = _parse_sse_frame(event_id, event_type, data_lines)
                        event_type = None
                        event_id = None
                        data_lines = []
                        yield frame
                    continue
                if line.startswith(":"):
                    continue
                if line.startswith("event:"):
                    event_type = line[len("event:") :].strip()
                elif line.startswith("id:"):
                    event_id = line[len("id:") :].strip()
                elif line.startswith("data:"):
                    data_lines.append(line[len("data:") :].strip())


def _parse_sse_frame(
    event_id: str | None,
    event_type: str | None,
    data_lines: list[str],
) -> dict[str, Any]:
    data_str = "\n".join(data_lines)
    try:
        parsed = json.loads(data_str)
        if isinstance(parsed, dict):
            if event_id and not parsed.get("eventId"):
                parsed["eventId"] = event_id
            if event_type and not parsed.get("type"):
                parsed["type"] = event_type
            return parsed
    except json.JSONDecodeError:
        pass
    return {
        "eventId": event_id or "",
        "type": event_type or "message",
        "timestampEpochMs": int(time.time() * 1000),
        "payload": {"raw": data_str},
    }
