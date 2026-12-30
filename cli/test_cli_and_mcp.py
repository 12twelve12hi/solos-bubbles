#!/usr/bin/env python3
"""
Unit & Integration Test Suite for `cli/sol-bubble` and `mcp/sol_bubbles_mcp.py`.

Exercises:
1. CLI argument parsing & `--dry-run` JSON-RPC 2.0 payloads for every subcommand.
2. CLI HTTP transport against a live local ThreadingHTTPServer mock (headers,
   `/v1/rpc` request/response, error propagation, and `/v1/events` SSE streaming).
3. CLI `--transport adb` command invocation & logcat/ordered-broadcast response parsing.
4. MCP stdio server (`initialize`, `notifications/initialized`, `ping`, `tools/list`,
   `tools/call` success/error/unknown-tool, and full stdio subprocess round-trip).
"""

from __future__ import annotations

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
CLI_PATH = REPO_ROOT / "cli" / "sol-bubble"
MCP_PATH = REPO_ROOT / "mcp" / "sol_bubbles_mcp.py"
SCHEMA_PATH = REPO_ROOT / "schema" / "bubbles-api.json"


def _load_module(name: str, path: Path) -> Any:
    loader = importlib.machinery.SourceFileLoader(name, str(path))
    spec = importlib.util.spec_from_loader(name, loader)
    assert spec is not None
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


cli_mod = _load_module("sol_bubble_cli", CLI_PATH)
mcp_mod = _load_module("sol_bubbles_mcp", MCP_PATH)


class _MockControlPlaneState:
    def __init__(self) -> None:
        self.requests: list[dict[str, Any]] = []
        self.next_error: dict[str, Any] | None = None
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


def _make_handler(state: _MockControlPlaneState) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

        def do_GET(self) -> None:  # noqa: N802
            if self.path == "/health":
                body = json.dumps({"ok": True, "service": "solos-bubbles"}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return

            if self.path == "/v1/events":
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.end_headers()
                self.wfile.write(b": connected\n\n")
                for evt in state.sse_events:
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
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length).decode("utf-8")
            payload = json.loads(raw)
            state.requests.append(
                {
                    "path": self.path,
                    "headers": {k.lower(): v for k, v in self.headers.items()},
                    "payload": payload,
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
                        "echoCaller": payload.get("caller"),
                    },
                }
            body = json.dumps(resp).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    return Handler


class SolBubbleCliAndMcpTest(unittest.TestCase):
    server: ThreadingHTTPServer
    thread: threading.Thread
    state: _MockControlPlaneState
    port: int

    @classmethod
    def setUpClass(cls) -> None:
        cls.state = _MockControlPlaneState()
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
                {"presetName": "Research"},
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

    def test_cli_preset_from_json_file(self) -> None:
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

    def test_cli_http_transport_headers_and_response(self) -> None:
        code, out = self._run_cli_capture(
            [
                "--host",
                "127.0.0.1",
                "--port",
                str(self.port),
                "--actor",
                "ai",
                "--agent-id",
                "agent-alpha",
                "--token",
                "secret-token-123",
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
        self.assertEqual(recorded["headers"]["authorization"], "Bearer secret-token-123")

    def test_cli_http_error_returns_nonzero_exit(self) -> None:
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
                "open-app",
                "com.example.nag",
            ]
        )
        self.assertEqual(code, 1)
        resp = json.loads(out)
        self.assertFalse(resp["ok"])
        self.assertEqual(resp["error"]["code"], "DISMISSED_BY_USER")

    def test_cli_events_sse_stream_tailer(self) -> None:
        buf = io.StringIO()
        code = cli_mod.stream_events(
            "127.0.0.1",
            self.port,
            agent_id="sse-watcher",
            max_events=2,
            timeout=5.0,
            out_stream=buf,
        )
        self.assertEqual(code, 0)
        lines = [json.loads(line) for line in buf.getvalue().strip().splitlines()]
        self.assertEqual(len(lines), 2)
        self.assertEqual(lines[0]["type"], "bubble_expanded")
        self.assertEqual(lines[1]["type"], "focus_mode_changed")

    def test_cli_adb_transport_parses_ordered_broadcast_response(self) -> None:
        rpc_resp = {"jsonrpc": "2.0", "id": "req-adb1", "ok": True, "result": {"dockedBubbles": []}}
        escaped = json.dumps(rpc_resp).replace('"', '\\"')
        fake_stdout = f'Broadcasting: Intent {{ act=com.daylight.solos.bubbles.ACTION_RPC }}\nBroadcast completed: result=0, data="{escaped}"\n'
        fake_proc = subprocess.CompletedProcess(args=["adb"], returncode=0, stdout=fake_stdout, stderr="")
        payload = cli_mod.build_rpc_request(
            "bubbles.get_workspace", {"includeOverflow": True}, "ai", "cli", None, req_id="req-adb1"
        )
        with mock.patch.object(subprocess, "run", return_value=fake_proc) as m_run:
            resp = cli_mod.send_adb("JMBR00380", payload)
            self.assertTrue(resp["ok"])
            self.assertEqual(resp["id"], "req-adb1")
            called_cmd = m_run.call_args[0][0]
            self.assertEqual(called_cmd[:4], ["adb", "-s", "JMBR00380", "shell"])
            self.assertIn("com.daylight.solos.bubbles.ACTION_RPC", called_cmd)

    def test_mcp_initialize_and_tools_list_match_schema(self) -> None:
        schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
        schema_methods = set(schema["$defs"]["RpcRequest"]["properties"]["method"]["enum"])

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
        self.assertEqual(tool_names, schema_methods)
        self.assertEqual(len(tools), 12)

    def test_mcp_tools_call_forwards_to_http_control_plane(self) -> None:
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
            auth_token="mcp-tok-42",
        )
        assert resp is not None
        self.assertFalse(resp["result"]["isError"])
        inner = json.loads(resp["result"]["content"][0]["text"])
        self.assertTrue(inner["ok"])
        self.assertEqual(inner["result"]["echoMethod"], "bubbles.open_link")
        self.assertEqual(self.state.requests[-1]["headers"]["x-agent-id"], "claude-desktop")
        self.assertEqual(self.state.requests[-1]["headers"]["authorization"], "Bearer mcp-tok-42")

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
        )
        assert err_resp is not None
        self.assertTrue(err_resp["result"]["isError"])
        inner = json.loads(err_resp["result"]["content"][0]["text"])
        self.assertEqual(inner["error"]["code"], "PERMISSION_DENIED")

    def test_mcp_stdio_subprocess_roundtrip(self) -> None:
        env = os.environ.copy()
        env["SOLOS_BUBBLES_URL"] = f"http://127.0.0.1:{self.port}/v1/rpc"
        env["SOLOS_BUBBLES_AGENT_ID"] = "stdio-e2e-agent"
        stdin_lines = "\n".join(
            [
                json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}}),
                json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}),
                json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}),
                json.dumps(
                    {
                        "jsonrpc": "2.0",
                        "id": 3,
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
        self.assertEqual(len(responses), 3)
        self.assertEqual(responses[0]["id"], 1)
        self.assertEqual(len(responses[1]["result"]["tools"]), 12)
        self.assertEqual(responses[2]["id"], 3)
        self.assertFalse(responses[2]["result"]["isError"])


if __name__ == "__main__":
    unittest.main()
