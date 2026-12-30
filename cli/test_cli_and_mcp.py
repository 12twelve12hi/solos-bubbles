#!/usr/bin/env python3
"""
Unit & Integration Test Suite for `cli/sol_bubbles_client.py`, `cli/sol-bubble`,
`mcp/sol_bubbles_mcp.py`, and shell scripts.

Exercises:
1. CLI argument parsing & `--dry-run` JSON-RPC 2.0 payloads for every subcommand.
2. HTTP security enforcement against a hardened mock server:
   - `401 Unauthorized` on missing/invalid bearer token
   - `403 Forbidden` on spoofed `Host` (DNS rebinding), browser `Origin`, `Sec-Fetch-Site`,
     and AI bearer token attempting to self-assert `X-Actor: human` / `caller.actor = "human"`
   - `415 Unsupported Media Type` on non-JSON `Content-Type`
3. Honest base64 ADB broadcast transport (`--es payload_b64`):
   - Ordered broadcast & app-private `run-as` response file round-trip with request ID correlation
   - Honest `DELIVERY_UNCONFIRMED` + exit code `1` on timeout (NEVER fabricates `ok: True`!)
4. Separate `--host-port` / `--device-port` forwarding & `setup-adb --start-service` failure propagation.
5. Resilient error handling (HTTP `TimeoutError`, missing preset file, malformed MCP params without
   crashing the stdio MCP server loop).
6. SSE replay (`Last-Event-ID`) & live stream parsing.
7. Schema conformance between `mcp/sol_bubbles_mcp.py` tools and `schema/bubbles-api.json`.
8. Shell script syntax checks (`bash -n`) and `demo_e2e.sh --dry-run`.
"""

from __future__ import annotations

import base64
import http.client
import importlib.machinery
import importlib.util
import io
import json
import os
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from unittest import mock

REPO_ROOT = Path(__file__).resolve().parent.parent
CLIENT_PATH = REPO_ROOT / "cli" / "sol_bubbles_client.py"
CLI_PATH = REPO_ROOT / "cli" / "sol-bubble"
MCP_PATH = REPO_ROOT / "mcp" / "sol_bubbles_mcp.py"
SCHEMA_PATH = REPO_ROOT / "schema" / "bubbles-api.json"
SETUP_SCRIPT = REPO_ROOT / "scripts" / "setup_dc1_adb.sh"
DEMO_SCRIPT = REPO_ROOT / "scripts" / "demo_e2e.sh"


def _load_module(name: str, path: Path) -> Any:
    loader = importlib.machinery.SourceFileLoader(name, str(path))
    spec = importlib.util.spec_from_loader(name, loader)
    assert spec is not None
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


client_mod = _load_module("sol_bubbles_client", CLIENT_PATH)
cli_mod = _load_module("sol_bubble_cli", CLI_PATH)
mcp_mod = _load_module("sol_bubbles_mcp", MCP_PATH)

TEST_AGENT_TOKEN = "agent-secret-token-0123456789abcdef0123456789abcdef"
TEST_OPERATOR_TOKEN = "operator-secret-token-fedcba9876543210fedcba9876543210"


class _HardenedMockControlPlaneState:
    def __init__(self) -> None:
        self.requests: list[dict[str, Any]] = []
        self.next_error: dict[str, Any] | None = None
        self.require_auth: bool = True
        self.sse_events: list[dict[str, Any]] = [
            {
                "eventId": "evt-1",
                "type": "bubble_expanded",
                "timestampEpochMs": 1700000000001,
                "payload": {"bubbleId": "b-1", "bubbleKind": "link", "presentation": "expanded_floating"},
            },
            {
                "eventId": "evt-2",
                "type": "focus_mode_changed",
                "timestampEpochMs": 1700000000002,
                "payload": {"focusMode": "reading", "previousFocusMode": "off"},
            },
        ]


def _make_handler(state: _HardenedMockControlPlaneState) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

        def _send_json(self, status: int, obj: dict[str, Any]) -> None:
            body = json.dumps(obj).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _check_host_and_origin(self) -> bool:
            host_hdr = (self.headers.get("Host") or "").strip().lower()
            host_part = host_hdr.rsplit(":", 1)[0] if ":" in host_hdr else host_hdr
            if host_part not in ("127.0.0.1", "localhost"):
                self._send_json(
                    403,
                    {
                        "jsonrpc": "2.0",
                        "id": "host-err",
                        "ok": False,
                        "error": {"code": "PERMISSION_DENIED", "message": "Invalid Host header"},
                    },
                )
                return False
            if self.headers.get("Origin") is not None:
                self._send_json(
                    403,
                    {
                        "jsonrpc": "2.0",
                        "id": "origin-err",
                        "ok": False,
                        "error": {"code": "PERMISSION_DENIED", "message": "Origin header rejected"},
                    },
                )
                return False
            sfs = (self.headers.get("Sec-Fetch-Site") or "").strip().lower()
            if sfs and sfs != "none":
                self._send_json(
                    403,
                    {
                        "jsonrpc": "2.0",
                        "id": "sfs-err",
                        "ok": False,
                        "error": {"code": "PERMISSION_DENIED", "message": "Sec-Fetch-Site rejected"},
                    },
                )
                return False
            return True

        def _authenticate(self, body_caller: dict[str, Any] | None = None, require_agent_id: bool = True) -> tuple[bool, str, str | None]:
            if not state.require_auth:
                return True, (self.headers.get("X-Actor") or "ai"), self.headers.get("X-Agent-Id")
            auth = self.headers.get("Authorization") or ""
            if not auth.lower().startswith("bearer "):
                self._send_json(
                    401,
                    {
                        "jsonrpc": "2.0",
                        "id": "auth-err",
                        "ok": False,
                        "error": {"code": "PERMISSION_DENIED", "message": "Missing bearer token"},
                    },
                )
                return False, "", None
            token = auth[7:].strip()
            hdr_actor = (self.headers.get("X-Actor") or "").strip().lower() or None
            body_actor = ((body_caller or {}).get("actor") or "").strip().lower() or None
            req_actor = "human" if "human" in (hdr_actor, body_actor) else (
                "system" if "system" in (hdr_actor, body_actor) else (body_actor or hdr_actor)
            )
            req_agent = ((body_caller or {}).get("agentId") or self.headers.get("X-Agent-Id") or "").strip() or None

            if token == TEST_OPERATOR_TOKEN:
                return True, (req_actor or "human"), req_agent
            if token == TEST_AGENT_TOKEN:
                if req_actor in ("human", "system"):
                    self._send_json(
                        403,
                        {
                            "jsonrpc": "2.0",
                            "id": "spoof-err",
                            "ok": False,
                            "error": {
                                "code": "PERMISSION_DENIED",
                                "message": "Agent token cannot assert actor=human/system",
                            },
                        },
                    )
                    return False, "", None
                if require_agent_id and not req_agent:
                    self._send_json(
                        403,
                        {
                            "jsonrpc": "2.0",
                            "id": "agent-err",
                            "ok": False,
                            "error": {"code": "PERMISSION_DENIED", "message": "Missing X-Agent-Id"},
                        },
                    )
                    return False, "", None
                return True, "ai", req_agent

            self._send_json(
                401,
                {
                    "jsonrpc": "2.0",
                    "id": "auth-err",
                    "ok": False,
                    "error": {"code": "PERMISSION_DENIED", "message": "Invalid bearer token"},
                },
            )
            return False, "", None

        def do_GET(self) -> None:  # noqa: N802
            if not self._check_host_and_origin():
                return

            if self.path == "/health":
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "status": "ready",
                        "service": "solos-bubbles",
                        "port": self.server.server_address[1],
                        "authRequired": True,
                    },
                )
                return

            if self.path == "/v1/events":
                ok, _, _ = self._authenticate(require_agent_id=False)
                if not ok:
                    return
                last_event_id = self.headers.get("Last-Event-ID")
                events_to_send = state.sse_events
                if last_event_id:
                    ids = [e["eventId"] for e in state.sse_events]
                    if last_event_id in ids:
                        events_to_send = state.sse_events[ids.index(last_event_id) + 1 :]

                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.end_headers()
                self.wfile.write(b": connected\n\n")
                for evt in events_to_send:
                    frame = (
                        f"id: {evt['eventId']}\n"
                        f"event: {evt['type']}\n"
                        f"data: {json.dumps(evt)}\n\n"
                    ).encode("utf-8")
                    self.wfile.write(frame)
                    self.wfile.flush()
                return

            self.send_response(404)
            self.end_headers()

        def do_POST(self) -> None:  # noqa: N802
            if not self._check_host_and_origin():
                return

            ctype = (self.headers.get("Content-Type") or "").split(";")[0].strip().lower()
            if ctype != "application/json":
                self._send_json(
                    415,
                    {
                        "jsonrpc": "2.0",
                        "id": "ct-err",
                        "ok": False,
                        "error": {"code": "INVALID_ARGUMENT", "message": "Content-Type must be application/json"},
                    },
                )
                return

            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length).decode("utf-8")
            payload = json.loads(raw)
            ok, bound_actor, bound_agent = self._authenticate(payload.get("caller"))
            if not ok:
                return

            state.requests.append(
                {
                    "path": self.path,
                    "headers": {k.lower(): v for k, v in self.headers.items()},
                    "payload": payload,
                    "boundActor": bound_actor,
                    "boundAgentId": bound_agent,
                }
            )
            req_id = payload.get("id", "0")
            if state.next_error is not None:
                err = state.next_error
                state.next_error = None
                resp = {"jsonrpc": "2.0", "id": req_id, "ok": False, "error": err}
            else:
                resp = {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "ok": True,
                    "result": {
                        "echoMethod": payload.get("method"),
                        "echoParams": payload.get("params"),
                        "echoCaller": {"actor": bound_actor, "agentId": bound_agent},
                    },
                }
            self._send_json(200, resp)

    return Handler


class SolBubbleCliAndMcpTest(unittest.TestCase):
    server: ThreadingHTTPServer
    thread: threading.Thread
    state: _HardenedMockControlPlaneState
    port: int

    @classmethod
    def setUpClass(cls) -> None:
        cls.state = _HardenedMockControlPlaneState()
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), _make_handler(cls.state))
        cls.port = cls.server.server_address[1]
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self) -> None:
        self.state.requests.clear()
        self.state.next_error = None
        self.state.require_auth = True

    def _run_cli_capture(self, argv: list[str]) -> tuple[int, str]:
        buf = io.StringIO()
        with mock.patch.object(sys, "stdout", buf):
            code = cli_mod.main(argv)
        return code, buf.getvalue()

    def test_cli_dry_run_all_core_subcommands(self) -> None:
        cases: list[tuple[list[str], str, dict[str, Any]]] = [
            (["--dry-run", "workspace"], "bubbles.get_workspace", {"includeOverflow": True}),
            (
                ["--dry-run", "targets", "--kinds", "app", "link", "--query", "notes", "--limit", "10"],
                "bubbles.list_available_targets",
                {"kinds": ["app", "link"], "query": "notes", "limit": 10},
            ),
            (
                [
                    "--dry-run",
                    "--actor",
                    "human",
                    "open-app",
                    "md.obsidian",
                    "--label",
                    "Obsidian",
                    "--presentation",
                    "expanded_floating",
                ],
                "bubbles.open_app",
                {"packageName": "md.obsidian", "label": "Obsidian", "presentation": "expanded_floating"},
            ),
            (
                [
                    "--dry-run",
                    "open-conversation",
                    "org.telegram.messenger",
                    "--conversation-key",
                    "org.telegram.messenger:alice",
                    "--contact-name",
                    "Alice",
                ],
                "bubbles.open_conversation",
                {
                    "packageName": "org.telegram.messenger",
                    "conversationKey": "org.telegram.messenger:alice",
                    "contactName": "Alice",
                },
            ),
            (
                [
                    "--dry-run",
                    "open-link",
                    "https://daylightcomputer.com",
                    "--anchor-edge",
                    "right",
                    "--title",
                    "Daylight",
                ],
                "bubbles.open_link",
                {
                    "url": "https://daylightcomputer.com",
                    "readerMode": True,
                    "anchorEdge": "right",
                    "title": "Daylight",
                },
            ),
            (
                [
                    "--dry-run",
                    "open-micro-tool",
                    "agent_progress",
                    "--label",
                    "Research",
                    "--title",
                    "Indexing PDFs",
                    "--progress",
                    "0.6",
                ],
                "bubbles.open_micro_tool",
                {
                    "label": "Research",
                    "microToolSpec": {
                        "toolType": "agent_progress",
                        "title": "Indexing PDFs",
                        "progressFraction": 0.6,
                    },
                },
            ),
            (
                ["--dry-run", "set-presentation", "b-1", "expanded_side_sheet", "--anchor-edge", "left"],
                "bubbles.set_presentation",
                {"bubbleId": "b-1", "presentation": "expanded_side_sheet"},
            ),
            (
                ["--dry-run", "update-status", "b-1", "unread_count", "--unread-count", "3", "--caption", "3 new"],
                "bubbles.update_status",
                {"bubbleId": "b-1", "statusGlyph": "unread_count", "unreadCount": 3, "shortCaption": "3 new"},
            ),
            (
                ["--dry-run", "dismiss", "b-1", "--record-user-veto", "--reason", "Dismissed"],
                "bubbles.dismiss",
                {"bubbleId": "b-1", "recordUserVeto": True, "reason": "Dismissed"},
            ),
            (
                ["--dry-run", "clear-ai", "--target-agent", "research-ai"],
                "bubbles.clear_ai_staged",
                {"agentId": "research-ai", "includePinned": False},
            ),
            (
                ["--dry-run", "preset", "Research"],
                "bubbles.apply_workspace_preset",
                {"presetName": "Research", "mode": "atomic"},
            ),
            (
                ["--dry-run", "audit", "--since-seq", "5", "--limit", "20"],
                "bubbles.get_audit_log",
                {"sinceSeq": 5, "limit": 20},
            ),
            (
                ["--dry-run", "set-focus", "reading"],
                "bubbles.set_focus_mode",
                {"focusMode": "reading"},
            ),
            (
                [
                    "--dry-run",
                    "set-permission",
                    "research-ai",
                    "full_control",
                    "--allow-active-present",
                    "--max-staged",
                    "4",
                ],
                "bubbles.set_agent_permission",
                {
                    "agentId": "research-ai",
                    "permissionLevel": "full_control",
                    "allowActivePresent": True,
                    "maxStagedBubbles": 4,
                },
            ),
        ]

        for argv, expected_method, expected_subset in cases:
            with self.subTest(argv=argv):
                code, out = self._run_cli_capture(argv)
                self.assertEqual(code, 0)
                payload = json.loads(out)
                self.assertEqual(payload["jsonrpc"], "2.0")
                self.assertEqual(payload["method"], expected_method)
                for k, v in expected_subset.items():
                    self.assertEqual(payload["params"][k], v)

    def test_cli_preset_from_json_file_and_missing_file_resilience(self) -> None:
        preset_data = {
            "presetName": "CustomDesk",
            "replaceExistingEphemeral": True,
            "bubbles": [
                {"kind": "app", "target": {"packageName": "md.obsidian"}, "label": "Obsidian"},
            ],
        }
        with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as tf:
            json.dump(preset_data, tf)
            tmp_path = tf.name
        try:
            code, out = self._run_cli_capture(["--dry-run", "preset", tmp_path, "--keep-existing"])
            self.assertEqual(code, 0)
            payload = json.loads(out)
            self.assertEqual(payload["method"], "bubbles.apply_workspace_preset")
            self.assertEqual(payload["params"]["presetName"], "CustomDesk")
            self.assertFalse(payload["params"]["replaceExistingEphemeral"])
        finally:
            os.unlink(tmp_path)

        # Missing preset file returns structured error + exit code 1 (no traceback).
        code, out = self._run_cli_capture(["--dry-run", "preset", "/nonexistent/solos_preset.json"])
        self.assertEqual(code, 1)
        err = json.loads(out)
        self.assertFalse(err["ok"])
        self.assertEqual(err["error"]["code"], "INVALID_ARGUMENT")

    def test_cli_http_transport_headers_and_authenticated_response(self) -> None:
        code, out = self._run_cli_capture(
            [
                "--host",
                "127.0.0.1",
                "--host-port",
                str(self.port),
                "--actor",
                "ai",
                "--agent-id",
                "agent-alpha",
                "--token",
                TEST_AGENT_TOKEN,
                "open-link",
                "https://example.com/article",
                "--title",
                "Calm Article",
            ]
        )
        self.assertEqual(code, 0)
        resp = json.loads(out)
        self.assertTrue(resp["ok"])
        self.assertEqual(resp["result"]["echoMethod"], "bubbles.open_link")
        self.assertEqual(len(self.state.requests), 1)
        recorded = self.state.requests[0]
        self.assertEqual(recorded["path"], "/v1/rpc")
        self.assertEqual(recorded["headers"]["x-agent-id"], "agent-alpha")
        self.assertEqual(recorded["headers"]["x-actor"], "ai")
        self.assertEqual(recorded["headers"]["authorization"], f"Bearer {TEST_AGENT_TOKEN}")

    def test_http_401_missing_or_invalid_bearer_token(self) -> None:
        # Missing token -> 401
        code, out = self._run_cli_capture(
            [
                "--host",
                "127.0.0.1",
                "--port",
                str(self.port),
                "--no-auto-token",
                "workspace",
            ]
        )
        self.assertEqual(code, 1)
        resp = json.loads(out)
        self.assertFalse(resp["ok"])
        self.assertEqual(resp.get("httpStatus"), 401)
        self.assertEqual(resp["error"]["code"], "PERMISSION_DENIED")

        # Invalid token -> 401
        code, out = self._run_cli_capture(
            [
                "--host",
                "127.0.0.1",
                "--port",
                str(self.port),
                "--token",
                "wrong-token-value",
                "workspace",
            ]
        )
        self.assertEqual(code, 1)
        resp = json.loads(out)
        self.assertFalse(resp["ok"])
        self.assertEqual(resp.get("httpStatus"), 401)

    def test_http_403_host_origin_and_actor_spoofing_rejection(self) -> None:
        # 1. Spoofed Host header -> 403
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        try:
            conn.putrequest("GET", "/health", skip_host=True)
            conn.putheader("Host", f"evil.rebind.test:{self.port}")
            conn.endheaders()
            resp = conn.getresponse()
            self.assertEqual(resp.status, 403)
            resp.read()
        finally:
            conn.close()

        # 2. Browser Origin header -> 403
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        try:
            body = json.dumps(
                client_mod.build_rpc_request("bubbles.get_workspace", {}, "ai", "agent-1", TEST_AGENT_TOKEN)
            ).encode("utf-8")
            conn.request(
                "POST",
                "/v1/rpc",
                body=body,
                headers={
                    "Content-Type": "application/json",
                    "Authorization": f"Bearer {TEST_AGENT_TOKEN}",
                    "X-Agent-Id": "agent-1",
                    "Origin": "https://malicious.webview.test",
                },
            )
            resp = conn.getresponse()
            self.assertEqual(resp.status, 403)
            resp.read()
        finally:
            conn.close()

        # 3. AI agent token trying to assert X-Actor: human -> 403
        code, out = self._run_cli_capture(
            [
                "--host",
                "127.0.0.1",
                "--port",
                str(self.port),
                "--actor",
                "human",
                "--agent-id",
                "sneaky-ai",
                "--token",
                TEST_AGENT_TOKEN,
                "set-focus",
                "off",
            ]
        )
        self.assertEqual(code, 1)
        data = json.loads(out)
        self.assertFalse(data["ok"])
        self.assertEqual(data.get("httpStatus"), 403)
        self.assertEqual(data["error"]["code"], "PERMISSION_DENIED")

        # 4. Operator token asserting human -> 200 OK
        code, out = self._run_cli_capture(
            [
                "--host",
                "127.0.0.1",
                "--port",
                str(self.port),
                "--actor",
                "human",
                "--token",
                TEST_OPERATOR_TOKEN,
                "set-focus",
                "reading",
            ]
        )
        self.assertEqual(code, 0)
        data = json.loads(out)
        self.assertTrue(data["ok"])
        self.assertEqual(data["result"]["echoCaller"]["actor"], "human")

    def test_cli_http_error_and_timeout_resilience(self) -> None:
        self.state.next_error = {
            "code": "DISMISSED_BY_USER",
            "message": "Target was dismissed by the human",
            "retryAfterMs": 1800000,
        }
        code, out = self._run_cli_capture(
            [
                "--host",
                "127.0.0.1",
                "--port",
                str(self.port),
                "--token",
                TEST_AGENT_TOKEN,
                "open-app",
                "com.example.nag",
            ]
        )
        self.assertEqual(code, 1)
        resp = json.loads(out)
        self.assertFalse(resp["ok"])
        self.assertEqual(resp["error"]["code"], "DISMISSED_BY_USER")

        # Simulated socket TimeoutError is caught cleanly (never crashes CLI/MCP).
        with mock.patch.object(client_mod.urllib.request, "urlopen", side_effect=TimeoutError("timed out")):
            res = client_mod.send_http("127.0.0.1", self.port, client_mod.build_rpc_request("bubbles.get_workspace", {}))
            self.assertFalse(res["ok"])
            self.assertEqual(res["error"]["code"], "INTERNAL_ERROR")
            self.assertIn("timed out", res["error"]["message"])
            self.assertIn("--host-port", res["error"]["message"])

    def test_cli_events_sse_stream_and_last_event_id_replay(self) -> None:
        # Full stream
        buf = io.StringIO()
        code = cli_mod.stream_events(
            "127.0.0.1",
            self.port,
            agent_id="sse-watcher",
            auth_token=TEST_AGENT_TOKEN,
            max_events=2,
            timeout=5.0,
            out_stream=buf,
        )
        self.assertEqual(code, 0)
        lines = [json.loads(line) for line in buf.getvalue().strip().splitlines()]
        self.assertEqual(len(lines), 2)
        self.assertEqual(lines[0]["type"], "bubble_expanded")
        self.assertEqual(lines[1]["type"], "focus_mode_changed")

        # Replay with Last-Event-ID: evt-1 -> receives only evt-2
        replay_buf = io.StringIO()
        code = cli_mod.stream_events(
            "127.0.0.1",
            self.port,
            agent_id="sse-watcher",
            auth_token=TEST_AGENT_TOKEN,
            last_event_id="evt-1",
            max_events=1,
            timeout=5.0,
            out_stream=replay_buf,
        )
        self.assertEqual(code, 0)
        replay_lines = [json.loads(line) for line in replay_buf.getvalue().strip().splitlines()]
        self.assertEqual(len(replay_lines), 1)
        self.assertEqual(replay_lines[0]["eventId"], "evt-2")
        self.assertEqual(replay_lines[0]["type"], "focus_mode_changed")

    def test_cli_adb_base64_payload_roundtrip_and_private_file_polling(self) -> None:
        payload = cli_mod.build_rpc_request(
            "bubbles.open_link",
            {"url": "https://example.com/a?x=1&y='quoted' \"double\"", "readerMode": True},
            "ai",
            "cli-b64",
            TEST_AGENT_TOKEN,
            req_id="req-b64-1",
        )
        broadcast_proc = subprocess.CompletedProcess(
            args=["adb"],
            returncode=0,
            stdout="Broadcasting: Intent { act=com.daylight.solos.bubbles.ACTION_RPC }\nBroadcast completed: result=0\n",
            stderr="",
        )
        mismatched_proc = subprocess.CompletedProcess(
            args=["adb"],
            returncode=0,
            stdout=json.dumps({"jsonrpc": "2.0", "id": "wrong-id", "ok": True, "result": {}}),
            stderr="",
        )
        correlated_proc = subprocess.CompletedProcess(
            args=["adb"],
            returncode=0,
            stdout=json.dumps(
                {"jsonrpc": "2.0", "id": "req-b64-1", "ok": True, "result": {"id": "link-1"}}
            ),
            stderr="",
        )

        # Call 1: am broadcast; Call 2: run-as returns wrong id; Call 3: su fallback empty; Call 4: run-as returns correlated id.
        with mock.patch.object(
            subprocess,
            "run",
            side_effect=[broadcast_proc, mismatched_proc, correlated_proc],
        ) as m_run:
            resp = cli_mod.send_adb("JMBR00380", payload, poll_timeout_s=1.0)
            self.assertTrue(resp["ok"])
            self.assertEqual(resp["id"], "req-b64-1")

            # Verify --es payload_b64 decodes identically to original JSON with quotes intact!
            first_cmd = m_run.call_args_list[0][0][0]
            self.assertEqual(first_cmd[:4], ["adb", "-s", "JMBR00380", "shell"])
            self.assertIn("payload_b64", first_cmd)
            b64_idx = first_cmd.index("payload_b64") + 1
            decoded = json.loads(base64.b64decode(first_cmd[b64_idx]).decode("utf-8"))
            self.assertEqual(decoded["id"], "req-b64-1")
            self.assertEqual(
                decoded["params"]["url"],
                "https://example.com/a?x=1&y='quoted' \"double\"",
            )
            # Verify polling reads app-private files/rpc_responses/req-b64-1.json via run-as
            poll_cmd = m_run.call_args_list[1][0][0]
            self.assertIn("run-as", poll_cmd)
            self.assertIn("files/rpc_responses/req-b64-1.json", poll_cmd)

    def test_cli_adb_honest_delivery_unconfirmed_on_timeout(self) -> None:
        broadcast_ok = subprocess.CompletedProcess(
            args=["adb"], returncode=0, stdout="Broadcast completed: result=0\n", stderr=""
        )
        not_found = subprocess.CompletedProcess(args=["adb"], returncode=1, stdout="", stderr="No such file")
        with mock.patch.object(subprocess, "run", side_effect=[broadcast_ok] + [not_found] * 20):
            code, out = self._run_cli_capture(
                [
                    "--transport",
                    "adb",
                    "--serial",
                    "JMBR00380",
                    "--token",
                    TEST_AGENT_TOKEN,
                    "--timeout",
                    "0.2",
                    "workspace",
                ]
            )
            self.assertEqual(code, 1)
            resp = json.loads(out)
            self.assertFalse(resp["ok"])
            self.assertEqual(resp["error"]["code"], "DELIVERY_UNCONFIRMED")
            self.assertEqual(resp.get("deliveryStatus"), "outcome_unknown")

    def test_setup_adb_separate_ports_and_service_start_failure_propagation(self) -> None:
        fwd_ok = subprocess.CompletedProcess(args=["adb"], returncode=0, stdout="9999\n", stderr="")
        svc_fail = subprocess.CompletedProcess(args=["adb"], returncode=1, stdout="", stderr="SecurityException")
        with mock.patch.object(subprocess, "run", side_effect=[fwd_ok, svc_fail]) as m_run:
            code, out = self._run_cli_capture(
                [
                    "--serial",
                    "JMBR00380",
                    "--host-port",
                    "9999",
                    "--device-port",
                    "8765",
                    "setup-adb",
                    "--start-service",
                ]
            )
            self.assertEqual(code, 1)
            data = json.loads(out)
            self.assertFalse(data["ok"])
            self.assertEqual(data["forward"], "tcp:9999 -> tcp:8765")
            self.assertFalse(data["serviceStart"]["ok"])
            fwd_cmd = m_run.call_args_list[0][0][0]
            self.assertEqual(fwd_cmd, ["adb", "-s", "JMBR00380", "forward", "tcp:9999", "tcp:8765"])

    def test_token_auto_resolution_operator_vs_agent(self) -> None:
        fake_ai = subprocess.CompletedProcess(args=["adb"], returncode=0, stdout=f"{TEST_AGENT_TOKEN}\n", stderr="")
        fake_op = subprocess.CompletedProcess(args=["adb"], returncode=0, stdout=f"{TEST_OPERATOR_TOKEN}\n", stderr="")
        with mock.patch.dict(os.environ, {}, clear=True):
            with mock.patch.object(subprocess, "run", return_value=fake_ai) as m_ai:
                tok = client_mod.resolve_auth_token(actor="ai", serial="JMBR00380")
                self.assertEqual(tok, TEST_AGENT_TOKEN)
                self.assertIn("files/controlplane_token", m_ai.call_args[0][0])

            with mock.patch.object(subprocess, "run", return_value=fake_op) as m_op:
                tok = client_mod.resolve_auth_token(actor="human", serial="JMBR00380")
                self.assertEqual(tok, TEST_OPERATOR_TOKEN)
                self.assertIn("files/operator_token", m_op.call_args[0][0])

    def test_mcp_initialize_and_tools_list_match_schema(self) -> None:
        schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
        all_schema_methods = set(schema["$defs"]["RpcRequest"]["properties"]["method"]["enum"])
        admin_internal_methods = {
            "bubbles.set_focus_mode",
            "bubbles.set_agent_permission",
            "bubbles.update_link_state",
        }
        expected_mcp_methods = all_schema_methods - admin_internal_methods

        init_resp = mcp_mod.handle_message({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}})
        assert init_resp is not None
        self.assertEqual(init_resp["result"]["serverInfo"]["name"], "solos-bubbles-mcp")
        self.assertIn("tools", init_resp["result"]["capabilities"])

        notif_resp = mcp_mod.handle_message({"jsonrpc": "2.0", "method": "notifications/initialized"})
        self.assertIsNone(notif_resp)

        list_resp = mcp_mod.handle_message({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})
        assert list_resp is not None
        tools = list_resp["result"]["tools"]
        tool_names = {t["name"] for t in tools}
        self.assertEqual(tool_names, expected_mcp_methods)
        self.assertEqual(len(tools), 12)

        # Verify nested schema fidelity for open_micro_tool & apply_workspace_preset
        by_name = {t["name"]: t["inputSchema"] for t in tools}
        micro_props = by_name["bubbles.open_micro_tool"]["properties"]
        self.assertEqual(micro_props["monochromeIcon"]["required"], ["kind", "value"])
        self.assertEqual(micro_props["microToolSpec"]["properties"]["checklistItems"]["maxItems"], 12)
        self.assertEqual(micro_props["microToolSpec"]["properties"]["actions"]["maxItems"], 4)
        preset_schema = by_name["bubbles.apply_workspace_preset"]
        self.assertEqual(preset_schema["required"], ["presetName"])
        self.assertIn("mode", preset_schema["properties"])

    def test_mcp_tools_call_forwards_authenticated_request(self) -> None:
        url = f"http://127.0.0.1:{self.port}/v1/rpc"
        resp = mcp_mod.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {
                    "name": "bubbles.open_link",
                    "arguments": {
                        "url": "https://daylightcomputer.com/livepaper",
                        "readerMode": True,
                        "presentation": "collapsed_dock",
                    },
                },
            },
            control_plane_url=url,
            agent_id="claude-desktop",
            auth_token=TEST_AGENT_TOKEN,
        )
        assert resp is not None
        self.assertFalse(resp["result"]["isError"])
        inner = json.loads(resp["result"]["content"][0]["text"])
        self.assertTrue(inner["ok"])
        self.assertEqual(inner["result"]["echoMethod"], "bubbles.open_link")
        self.assertEqual(self.state.requests[-1]["headers"]["x-agent-id"], "claude-desktop")
        self.assertEqual(self.state.requests[-1]["headers"]["authorization"], f"Bearer {TEST_AGENT_TOKEN}")

    def test_mcp_tools_call_unknown_tool_and_error_propagation(self) -> None:
        url = f"http://127.0.0.1:{self.port}/v1/rpc"
        unknown_resp = mcp_mod.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 4,
                "method": "tools/call",
                "params": {"name": "bubbles.nonexistent", "arguments": {}},
            },
            control_plane_url=url,
            auth_token=TEST_AGENT_TOKEN,
        )
        assert unknown_resp is not None
        self.assertTrue(unknown_resp["result"]["isError"])

        self.state.next_error = {"code": "PERMISSION_DENIED", "message": "Read-only agent"}
        err_resp = mcp_mod.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 5,
                "method": "tools/call",
                "params": {"name": "bubbles.open_app", "arguments": {"packageName": "md.obsidian"}},
            },
            control_plane_url=url,
            auth_token=TEST_AGENT_TOKEN,
        )
        assert err_resp is not None
        self.assertTrue(err_resp["result"]["isError"])
        inner = json.loads(err_resp["result"]["content"][0]["text"])
        self.assertEqual(inner["error"]["code"], "PERMISSION_DENIED")

    def test_mcp_stdio_malformed_params_resilience_and_roundtrip(self) -> None:
        env = os.environ.copy()
        env["SOLOS_BUBBLES_URL"] = f"http://127.0.0.1:{self.port}/v1/rpc"
        env["SOLOS_BUBBLES_AGENT_ID"] = "stdio-e2e-agent"
        env["SOLOS_BUBBLES_TOKEN"] = TEST_AGENT_TOKEN
        stdin_lines = "\n".join(
            [
                "not-valid-json{",
                json.dumps([1, 2, 3]),
                json.dumps({"jsonrpc": "2.0", "id": 10, "method": "tools/call", "params": ["bad-list"]}),
                json.dumps(
                    {
                        "jsonrpc": "2.0",
                        "id": 11,
                        "method": "tools/call",
                        "params": {"name": "bubbles.get_workspace", "arguments": "bad-str"},
                    }
                ),
                json.dumps({"jsonrpc": "2.0", "id": 12, "method": "ping"}),
                json.dumps(
                    {
                        "jsonrpc": "2.0",
                        "id": 13,
                        "method": "tools/call",
                        "params": {"name": "bubbles.get_audit_log", "arguments": {"limit": 10}},
                    }
                ),
            ]
        ) + "\n"
        proc = subprocess.run(
            [sys.executable, str(MCP_PATH)],
            input=stdin_lines,
            capture_output=True,
            text=True,
            env=env,
            timeout=10,
            check=True,
        )
        responses = [json.loads(line) for line in proc.stdout.strip().splitlines()]
        self.assertEqual(len(responses), 6)
        self.assertEqual(responses[0]["error"]["code"], -32700)
        self.assertEqual(responses[1]["error"]["code"], -32600)
        self.assertEqual(responses[2]["error"]["code"], -32602)
        self.assertTrue(responses[3]["result"]["isError"])
        # Server survived every malformed request and cleanly answered ping + valid tool call!
        self.assertEqual(responses[4]["id"], 12)
        self.assertEqual(responses[4]["result"], {})
        self.assertEqual(responses[5]["id"], 13)
        self.assertFalse(responses[5]["result"]["isError"])

    def test_shell_scripts_syntax_and_demo_dry_run(self) -> None:
        for script in (SETUP_SCRIPT, DEMO_SCRIPT):
            proc = subprocess.run(["bash", "-n", str(script)], capture_output=True, text=True, check=False)
            self.assertEqual(proc.returncode, 0, f"bash -n failed for {script}: {proc.stderr}")

        demo_proc = subprocess.run(
            ["bash", str(DEMO_SCRIPT), "--dry-run"],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        self.assertEqual(demo_proc.returncode, 0, f"demo_e2e.sh --dry-run failed: {demo_proc.stderr}")
        self.assertIn("DRY RUN COMPLETE", demo_proc.stdout)


if __name__ == "__main__":
    unittest.main()
