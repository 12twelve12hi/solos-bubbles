#!/usr/bin/env python3
"""
Unit & Integration Test Suite for Turnkey Calm Agent Workflows (`workflows/`).

Runs cleanly under Python 3.9+ (`python3 -m unittest -v workflows/test_workflows.py`)
against a real local authenticated HTTP + SSE mock control plane server.
"""

from __future__ import annotations

import io
import json
import os
import queue
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

WORKFLOWS_DIR = Path(__file__).resolve().parent
REPO_ROOT = WORKFLOWS_DIR.parent
if str(WORKFLOWS_DIR) not in sys.path:
    sys.path.insert(0, str(WORKFLOWS_DIR))

from sol_workflows import agent_watch, companion, morning_reading, session  # noqa: E402
from sol_workflows.transport import WorkflowClient, WorkflowClientConfig  # noqa: E402

AGENT_TOKEN = "wf-test-agent-token-0123456789abcdef0123456789abcdef"
OPERATOR_TOKEN = "wf-test-operator-token-fedcba9876543210fedcba9876543210"
SOL_WORKFLOW_BIN = WORKFLOWS_DIR / "sol-workflow"


class _MockServerState:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.rpc_requests: list[dict[str, Any]] = []
        self.vetoed_urls: set[str] = set()
        self.vetoed_bubble_ids: set[str] = set()
        self.bubble_counter = 0
        self.staged_bubbles: dict[str, dict[str, Any]] = {}
        self.focus_mode = "off"

        # SSE control
        self.sse_requests: list[dict[str, Any]] = []
        self.sse_live_queues: list[queue.Queue[dict[str, Any] | None]] = []
        self.sse_replay_batches: list[list[dict[str, Any]]] = []
        self.sse_keep_open = False
        self.sse_connected_event = threading.Event()

        # Optional RSS feed body served at GET /feed.xml
        self.rss_xml_bytes: bytes = b""

    def push_live_event(self, event: dict[str, Any]) -> None:
        with self.lock:
            queues = list(self.sse_live_queues)
        for q in queues:
            q.put(event)

    def close_live_streams(self) -> None:
        with self.lock:
            queues = list(self.sse_live_queues)
        for q in queues:
            q.put(None)


def _make_mock_handler(state: _MockServerState) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

        def _send_json(self, status: int, obj: dict[str, Any]) -> None:
            body = json.dumps(obj).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)

        def _authenticate(self, caller: dict[str, Any] | None = None) -> tuple[bool, str, str | None]:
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
            hdr_actor = (self.headers.get("X-Actor") or "").strip().lower()
            body_actor = str((caller or {}).get("actor") or "").strip().lower()
            req_actor = (
                "human"
                if "human" in (hdr_actor, body_actor)
                else ("system" if "system" in (hdr_actor, body_actor) else (body_actor or hdr_actor or "ai"))
            )
            agent_id = (caller or {}).get("agentId") or self.headers.get("X-Agent-Id")

            if token == OPERATOR_TOKEN:
                return True, req_actor, agent_id
            if token == AGENT_TOKEN:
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
                return True, "ai", agent_id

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
            if self.path == "/health":
                self._send_json(200, {"ok": True, "service": "solos-bubbles", "authRequired": True})
                return

            if self.path == "/feed.xml":
                body = state.rss_xml_bytes
                self.send_response(200)
                self.send_header("Content-Type", "application/xml; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(body)
                return

            if self.path.startswith("/v1/events"):
                ok, actor, agent_id = self._authenticate(None)
                if not ok:
                    return
                last_event_id = self.headers.get("Last-Event-ID")
                with state.lock:
                    batch_idx = len(state.sse_requests)
                    state.sse_requests.append(
                        {
                            "actor": actor,
                            "agentId": agent_id,
                            "lastEventId": last_event_id,
                        }
                    )
                    batch = (
                        list(state.sse_replay_batches[batch_idx])
                        if batch_idx < len(state.sse_replay_batches)
                        else []
                    )
                    live_q: queue.Queue[dict[str, Any] | None] = queue.Queue()
                    if state.sse_keep_open:
                        state.sse_live_queues.append(live_q)

                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "close")
                self.end_headers()

                def _write_sse(evt: dict[str, Any]) -> bool:
                    frame = (
                        f"id: {evt['eventId']}\n"
                        f"event: {evt['type']}\n"
                        f"data: {json.dumps(evt)}\n\n"
                    ).encode("utf-8")
                    try:
                        self.wfile.write(frame)
                        self.wfile.flush()
                        return True
                    except OSError:
                        return False

                try:
                    self.wfile.write(b": connected\n\n")
                    self.wfile.flush()
                except OSError:
                    return
                state.sse_connected_event.set()

                for evt in batch:
                    if not _write_sse(evt):
                        return

                if state.sse_keep_open:
                    try:
                        while True:
                            try:
                                next_evt = live_q.get(timeout=5.0)
                            except queue.Empty:
                                break
                            if next_evt is None:
                                break
                            if not _write_sse(next_evt):
                                break
                    finally:
                        with state.lock:
                            if live_q in state.sse_live_queues:
                                state.sse_live_queues.remove(live_q)
                return

            self._send_json(
                404,
                {
                    "jsonrpc": "2.0",
                    "id": "not-found",
                    "ok": False,
                    "error": {"code": "INVALID_ARGUMENT", "message": f"Unknown path {self.path}"},
                },
            )

        def do_POST(self) -> None:  # noqa: N802
            if self.path != "/v1/rpc":
                self._send_json(
                    404,
                    {
                        "jsonrpc": "2.0",
                        "id": "not-found",
                        "ok": False,
                        "error": {"code": "INVALID_ARGUMENT", "message": f"Unknown path {self.path}"},
                    },
                )
                return
            length = int(self.headers.get("Content-Length") or "0")
            raw = self.rfile.read(length).decode("utf-8")
            req = json.loads(raw)
            ok, actor, agent_id = self._authenticate(req.get("caller"))
            if not ok:
                return

            req_id = req.get("id", "rpc-1")
            method = req.get("method")
            params = req.get("params") or {}

            with state.lock:
                state.rpc_requests.append(
                    {
                        "method": method,
                        "params": params,
                        "actor": actor,
                        "agentId": agent_id,
                    }
                )

                if method == "bubbles.open_link":
                    url = params.get("url")
                    if url in state.vetoed_urls:
                        self._send_json(
                            200,
                            {
                                "jsonrpc": "2.0",
                                "id": req_id,
                                "ok": False,
                                "error": {
                                    "code": "DISMISSED_BY_USER",
                                    "message": f"User dismissed link {url}",
                                },
                            },
                        )
                        return
                    state.bubble_counter += 1
                    bid = f"link-{state.bubble_counter}"
                    bubble = {
                        "id": bid,
                        "kind": "link",
                        "label": params.get("label") or "Link",
                        "presentation": params.get("presentation", "collapsed_dock"),
                        "autonomyTier": params.get("autonomyTier", "silent_stage"),
                        "target": {"link": {"url": url, "readerMode": params.get("readerMode", True)}},
                    }
                    state.staged_bubbles[bid] = bubble
                    self._send_json(200, {"jsonrpc": "2.0", "id": req_id, "ok": True, "result": bubble})
                    return

                if method == "bubbles.open_micro_tool":
                    bid = params.get("id")
                    if not bid:
                        state.bubble_counter += 1
                        bid = f"tool-{state.bubble_counter}"
                    if bid in state.vetoed_bubble_ids:
                        self._send_json(
                            200,
                            {
                                "jsonrpc": "2.0",
                                "id": req_id,
                                "ok": False,
                                "error": {
                                    "code": "DISMISSED_BY_USER",
                                    "message": f"Bubble '{bid}' dismissed by human",
                                },
                            },
                        )
                        return
                    bubble = {
                        "id": bid,
                        "kind": "micro_tool",
                        "label": params.get("label"),
                        "statusGlyph": params.get("statusGlyph", "idle"),
                        "shortCaption": params.get("shortCaption"),
                        "presentation": params.get("presentation", "collapsed_dock"),
                        "autonomyTier": params.get("autonomyTier", "silent_stage"),
                        "microToolSpec": params.get("microToolSpec"),
                    }
                    state.staged_bubbles[bid] = bubble
                    self._send_json(200, {"jsonrpc": "2.0", "id": req_id, "ok": True, "result": bubble})
                    return

                if method == "bubbles.update_status":
                    bid = params.get("bubbleId")
                    if bid in state.vetoed_bubble_ids or bid not in state.staged_bubbles:
                        self._send_json(
                            200,
                            {
                                "jsonrpc": "2.0",
                                "id": req_id,
                                "ok": False,
                                "error": {"code": "BUBBLE_NOT_FOUND", "message": f"Bubble '{bid}' not found"},
                            },
                        )
                        return
                    b = state.staged_bubbles[bid]
                    b["statusGlyph"] = params.get("statusGlyph")
                    if "shortCaption" in params:
                        b["shortCaption"] = params["shortCaption"]
                    if "microToolSpec" in params:
                        b["microToolSpec"] = params["microToolSpec"]
                    self._send_json(200, {"jsonrpc": "2.0", "id": req_id, "ok": True, "result": b})
                    return

                if method == "bubbles.set_focus_mode":
                    if actor not in ("human", "system"):
                        self._send_json(
                            403,
                            {
                                "jsonrpc": "2.0",
                                "id": req_id,
                                "ok": False,
                                "error": {
                                    "code": "PERMISSION_DENIED",
                                    "message": "Only operator/human may set focus mode",
                                },
                            },
                        )
                        return
                    state.focus_mode = params.get("focusMode", "off")
                    self._send_json(
                        200,
                        {"jsonrpc": "2.0", "id": req_id, "ok": True, "result": {"focusMode": state.focus_mode}},
                    )
                    return

                if method == "bubbles.clear_ai_staged":
                    cleared = len(state.staged_bubbles)
                    state.staged_bubbles.clear()
                    self._send_json(
                        200,
                        {"jsonrpc": "2.0", "id": req_id, "ok": True, "result": {"clearedCount": cleared}},
                    )
                    return

                self._send_json(
                    200,
                    {"jsonrpc": "2.0", "id": req_id, "ok": True, "result": {}},
                )

    return Handler


class _MockServerTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self.state = _MockServerState()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), _make_mock_handler(self.state))
        self.port = self.server.server_address[1]
        self.rpc_url = f"http://127.0.0.1:{self.port}/v1/rpc"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.state.close_live_streams()
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2.0)

    def make_client(
        self,
        *,
        token: str | None = AGENT_TOKEN,
        operator_token: str | None = None,
        agent_id: str = "test-workflow-agent",
        dry_run: bool = False,
    ) -> WorkflowClient:
        return WorkflowClient(
            WorkflowClientConfig(
                url=self.rpc_url,
                token=token,
                operator_token=operator_token,
                agent_id=agent_id,
                dry_run=dry_run,
                auto_read_device_token=False,
                timeout=5.0,
            )
        )


class MorningReadingTests(_MockServerTestCase):
    def test_markdown_extraction_dedupe_veto_and_checklist(self) -> None:
        sample_md = """
# Today's Reading
- [Daylight LivePaper](https://daylightcomputer.com/product)
- [Calm Tech](https://calmtech.com/)
- Duplicate with tracking: https://daylightcomputer.com/product/?utm_source=rss#hero
- Vetoed article: [Skip Me](https://example.com/vetoed)
```
https://ignored-in-code-fence.example.com/
```
- Bare link: https://numinous.productions/ttft/.
"""
        self.state.vetoed_urls.add("https://example.com/vetoed")

        with tempfile.TemporaryDirectory() as tmp:
            md_path = Path(tmp) / "reading.md"
            md_path.write_text(sample_md, encoding="utf-8")

            wf_client = self.make_client()
            res = morning_reading.run_morning_reading(
                wf_client,
                file_path=str(md_path),
                limit=5,
                with_checklist=True,
            )

        self.assertTrue(res["ok"])
        self.assertEqual(res["duplicatesSkipped"], 1)
        self.assertEqual(len(res["staged"]), 3)
        self.assertEqual(len(res["skippedVetoed"]), 1)
        self.assertEqual(res["skippedVetoed"][0]["code"], "DISMISSED_BY_USER")
        self.assertEqual(res["skippedVetoed"][0]["url"], "https://example.com/vetoed")

        staged_urls = [s["url"] for s in res["staged"]]
        self.assertEqual(
            staged_urls,
            [
                "https://daylightcomputer.com/product",
                "https://calmtech.com/",
                "https://numinous.productions/ttft/",
            ],
        )

        # Verify calm Flynx link RPC parameters and checklist micro-tool.
        link_calls = [r for r in self.state.rpc_requests if r["method"] == "bubbles.open_link"]
        self.assertEqual(len(link_calls), 4)
        for call in link_calls:
            self.assertTrue(call["params"]["readerMode"])
            self.assertEqual(call["params"]["presentation"], "collapsed_dock")
            self.assertEqual(call["params"]["autonomyTier"], "silent_stage")

        self.assertIsNotNone(res["checklist"])
        self.assertTrue(res["checklist"]["staged"])
        self.assertEqual(res["checklist"]["itemCount"], 3)

        mt_calls = [r for r in self.state.rpc_requests if r["method"] == "bubbles.open_micro_tool"]
        self.assertEqual(len(mt_calls), 1)
        self.assertEqual(mt_calls[0]["params"]["microToolSpec"]["toolType"], "checklist")
        self.assertEqual(mt_calls[0]["params"]["autonomyTier"], "silent_stage")

    def test_rss_and_atom_xml_local_and_http(self) -> None:
        rss_xml = b"""<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0">
  <channel>
    <title>Calm Feed</title>
    <item>
      <title>Reflective Displays</title>
      <link>https://example.org/reflective</link>
    </item>
    <item>
      <title>Duplicate Reflective</title>
      <link>https://example.org/reflective/?utm_medium=email</link>
    </item>
  </channel>
</rss>
"""
        atom_xml = b"""<?xml version="1.0" encoding="UTF-8"?>
<feed xmlns="http://www.w3.org/2005/Atom">
  <title>Atom Feed</title>
  <entry>
    <title>Atom Entry One</title>
    <link rel="self" href="https://example.org/atom/self"/>
    <link rel="alternate" href="https://example.org/atom/one"/>
  </entry>
</feed>
"""
        with tempfile.TemporaryDirectory() as tmp:
            rss_file = Path(tmp) / "feed.xml"
            rss_file.write_bytes(rss_xml)
            local_res = morning_reading.run_morning_reading(
                self.make_client(),
                rss_source=str(rss_file),
                limit=5,
            )
            self.assertTrue(local_res["ok"])
            self.assertEqual(local_res["duplicatesSkipped"], 1)
            self.assertEqual([s["url"] for s in local_res["staged"]], ["https://example.org/reflective"])
            self.assertEqual(local_res["staged"][0]["title"], "Reflective Displays")

        self.state.rss_xml_bytes = atom_xml
        http_res = morning_reading.run_morning_reading(
            self.make_client(),
            rss_source=f"http://127.0.0.1:{self.port}/feed.xml",
            limit=5,
        )
        self.assertTrue(http_res["ok"])
        self.assertEqual([s["url"] for s in http_res["staged"]], ["https://example.org/atom/one"])
        self.assertEqual(http_res["staged"][0]["title"], "Atom Entry One")

    def test_sample_preset_cli_dry_run(self) -> None:
        proc = subprocess.run(
            [
                str(SOL_WORKFLOW_BIN),
                "morning-reading",
                "--file",
                str(WORKFLOWS_DIR / "presets" / "morning_reading_sample.md"),
                "--with-checklist",
                "--dry-run",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr + proc.stdout)
        data = json.loads(proc.stdout)
        self.assertTrue(data["ok"])
        self.assertTrue(data["dryRun"])
        self.assertEqual(data["duplicatesSkipped"], 1)
        self.assertEqual(len(data["staged"]), 5)
        self.assertTrue(data["checklist"]["staged"])


class AgentWatchTests(_MockServerTestCase):
    def test_subprocess_exit_zero_running_to_done_subtle_nudge(self) -> None:
        wf_client = self.make_client(agent_id="codex-watcher")
        script = "print('step 1/2 building'); print('step 2/2 100% done')"
        out_buf = io.StringIO()
        err_buf = io.StringIO()

        res = agent_watch.run_agent_watch(
            wf_client,
            command=[sys.executable, "-u", "-c", script],
            title="Build & Test",
            bubble_id="watch-build-ok",
            min_update_interval=0.0,
            enable_sse=False,
            passthrough=True,
            stdout_stream=out_buf,
            stderr_stream=err_buf,
        )

        self.assertEqual(res["returncode"], 0)
        self.assertEqual(res["finalStatus"], "done")
        self.assertFalse(res["vetoed"])
        self.assertIn("step 1/2 building", out_buf.getvalue())

        methods = [r["method"] for r in self.state.rpc_requests]
        self.assertEqual(methods[0], "bubbles.open_micro_tool")
        self.assertIn("bubbles.update_status", methods)
        self.assertEqual(methods[-1], "bubbles.open_micro_tool")

        first = self.state.rpc_requests[0]["params"]
        self.assertEqual(first["statusGlyph"], "running")
        self.assertEqual(first["presentation"], "collapsed_dock")
        self.assertEqual(first["autonomyTier"], "silent_stage")
        self.assertEqual(first["microToolSpec"]["toolType"], "agent_progress")

        last = self.state.rpc_requests[-1]["params"]
        self.assertEqual(last["id"], "watch-build-ok")
        self.assertEqual(last["statusGlyph"], "done")
        self.assertEqual(last["autonomyTier"], "subtle_nudge")
        self.assertEqual(last["microToolSpec"]["progressFraction"], 1.0)

    def test_subprocess_nonzero_exit_transitions_to_needs_human(self) -> None:
        wf_client = self.make_client(agent_id="codex-watcher")
        script = "import sys; print('testing 1/3'); sys.exit(3)"
        res = agent_watch.run_agent_watch(
            wf_client,
            command=[sys.executable, "-u", "-c", script],
            title="Failing Tests",
            bubble_id="watch-fail",
            min_update_interval=0.0,
            enable_sse=False,
            passthrough=False,
        )

        self.assertEqual(res["returncode"], 3)
        self.assertEqual(res["finalStatus"], "needs_human")
        last = self.state.rpc_requests[-1]["params"]
        self.assertEqual(last["statusGlyph"], "needs_human")
        self.assertEqual(last["autonomyTier"], "subtle_nudge")

    def test_need_human_regex_triggers_subtle_nudge(self) -> None:
        wf_client = self.make_client()
        script = "print('building...'); print('APPROVAL REQUIRED: confirm schema migration')"
        res = agent_watch.run_agent_watch(
            wf_client,
            command=[sys.executable, "-u", "-c", script],
            title="Migration",
            bubble_id="watch-need-human",
            need_human_regex=r"APPROVAL REQUIRED",
            min_update_interval=0.0,
            enable_sse=False,
            passthrough=False,
        )
        self.assertEqual(res["returncode"], 0)
        self.assertTrue(res["needHumanMatched"])
        self.assertEqual(res["finalStatus"], "needs_human")
        last = self.state.rpc_requests[-1]["params"]
        self.assertEqual(last["statusGlyph"], "needs_human")
        self.assertEqual(last["autonomyTier"], "subtle_nudge")

    def test_live_sse_human_dismissal_respectful_backoff(self) -> None:
        self.state.sse_keep_open = True
        bubble_id = "watch-sse-veto"

        def _dismiss_soon() -> None:
            # Wait for SSE listener connection, then push human dismissal event.
            self.state.sse_connected_event.wait(timeout=3.0)
            time.sleep(0.08)
            self.state.push_live_event(
                {
                    "eventId": "evt-dismiss-1",
                    "type": "bubble_dismissed_by_human",
                    "timestampEpochMs": int(time.time() * 1000),
                    "payload": {
                        "bubbleId": bubble_id,
                        "bubbleKind": "micro_tool",
                    },
                }
            )

        dismiss_thread = threading.Thread(target=_dismiss_soon, daemon=True)
        dismiss_thread.start()

        script = (
            "import time; "
            "print('step 1/4 starting'); "
            "time.sleep(0.45); "
            "print('step 4/4 finished cleanly')"
        )
        out_buf = io.StringIO()
        res = agent_watch.run_agent_watch(
            self.make_client(agent_id="sse-watcher"),
            command=[sys.executable, "-u", "-c", script],
            title="Vetoed Watch",
            bubble_id=bubble_id,
            min_update_interval=0.0,
            enable_sse=True,
            passthrough=True,
            stdout_stream=out_buf,
            sse_read_timeout=0.5,
        )
        dismiss_thread.join(timeout=2.0)

        # Wrapped command still finishes cleanly with exit 0!
        self.assertEqual(res["returncode"], 0)
        self.assertIn("step 4/4 finished cleanly", out_buf.getvalue())
        self.assertTrue(res["vetoed"])
        self.assertEqual(res["vetoSource"], "sse")
        self.assertEqual(res["finalStatus"], "vetoed")
        self.assertFalse(res["finalTransitionSent"])

        # Verify NO final done/needs_human mutation was sent after dismissal.
        final_open_calls = [
            r
            for r in self.state.rpc_requests
            if r["method"] == "bubbles.open_micro_tool"
            and r["params"].get("statusGlyph") in ("done", "needs_human")
        ]
        self.assertEqual(final_open_calls, [])

    def test_agent_watch_cli_dry_run_smoke(self) -> None:
        proc = subprocess.run(
            [
                str(SOL_WORKFLOW_BIN),
                "agent-watch",
                "--title",
                "Smoke",
                "--dry-run",
                "--",
                "echo",
                "step 1",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr + proc.stdout)
        # First line is echoed command output, followed by JSON dry-run summary.
        self.assertIn("step 1", proc.stdout)
        json_start = proc.stdout.index("{")
        summary = json.loads(proc.stdout[json_start:])
        self.assertTrue(summary["dryRun"])
        self.assertEqual(summary["returncode"], 0)
        self.assertEqual(summary["finalStatus"], "done")
        self.assertGreaterEqual(len(summary["dryRunCalls"]), 2)
        self.assertEqual(summary["dryRunCalls"][0]["params"]["statusGlyph"], "running")
        self.assertEqual(summary["dryRunCalls"][-1]["params"]["statusGlyph"], "done")
        self.assertEqual(summary["dryRunCalls"][-1]["params"]["autonomyTier"], "subtle_nudge")


class SessionWorkflowTests(_MockServerTestCase):
    def test_research_review_deep_read_and_clear(self) -> None:
        # 1. Research
        res_research = session.start_session(
            self.make_client(),
            "research",
            topic="LivePaper Optics",
            urls=["https://daylightcomputer.com/product"],
        )
        self.assertTrue(res_research["ok"])
        self.assertEqual(len(res_research["stagedLinks"]), 1)
        self.assertEqual(res_research["microTool"]["toolType"], "scratchpad")
        self.assertTrue(res_research["microTool"]["staged"])

        # 2. Review
        res_review = session.start_session(
            self.make_client(),
            "review",
            topic="PR #42",
            urls=["https://github.com/example/solos-bubbles/pull/42"],
        )
        self.assertTrue(res_review["ok"])
        self.assertEqual(len(res_review["stagedLinks"]), 1)
        self.assertEqual(res_review["microTool"]["toolType"], "checklist")
        self.assertEqual(res_review["microTool"]["items"], ["Security", "Edge Cases", "Tests", "Docs"])

        # 3. Deep-read WITH operator token -> switches focusMode to reading + stages links
        res_deep_op = session.start_session(
            self.make_client(operator_token=OPERATOR_TOKEN),
            "deep-read",
            topic="Calm Paper",
            urls=["https://calmtech.com/"],
        )
        self.assertTrue(res_deep_op["ok"])
        self.assertTrue(res_deep_op["focusMode"]["applied"])
        self.assertEqual(self.state.focus_mode, "reading")
        self.assertEqual(len(res_deep_op["stagedLinks"]), 1)

        # 4. Deep-read WITHOUT operator token -> degrades gracefully without failing
        res_deep_no_op = session.start_session(
            self.make_client(operator_token=None),
            "deep-read",
            urls=["https://numinous.productions/ttft/"],
        )
        self.assertTrue(res_deep_no_op["ok"])
        self.assertFalse(res_deep_no_op["focusMode"]["applied"])
        self.assertTrue(len(res_deep_no_op["warnings"]) >= 1)
        self.assertEqual(len(res_deep_no_op["stagedLinks"]), 1)

        # 5. Clear
        res_clear = session.clear_session(self.make_client())
        self.assertTrue(res_clear["ok"])
        self.assertGreaterEqual(res_clear["clearedCount"], 4)

    def test_session_cli_dual_url_flags_and_dry_run(self) -> None:
        proc = subprocess.run(
            [
                str(SOL_WORKFLOW_BIN),
                "--url",
                self.rpc_url,
                "--token",
                AGENT_TOKEN,
                "--no-auto-token",
                "session",
                "start",
                "review",
                "--topic",
                "Dual URL Test",
                "--url",
                "https://github.com/example/repo/pull/99",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr + proc.stdout)
        data = json.loads(proc.stdout)
        self.assertTrue(data["ok"])
        self.assertEqual(data["stagedLinks"][0]["url"], "https://github.com/example/repo/pull/99")

        dry = subprocess.run(
            [
                str(SOL_WORKFLOW_BIN),
                "session",
                "start",
                "deep-read",
                "--url",
                "https://calmtech.com/",
                "--dry-run",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(dry.returncode, 0, msg=dry.stderr + dry.stdout)
        dry_data = json.loads(dry.stdout)
        self.assertTrue(dry_data["dryRun"])
        self.assertTrue(dry_data["focusMode"]["applied"])
        self.assertEqual(dry_data["dryRunCalls"][0]["method"], "bubbles.set_focus_mode")


class CompanionDaemonTests(_MockServerTestCase):
    def test_sse_consumption_last_event_id_reconnect_state_and_hook(self) -> None:
        batch_1 = [
            {
                "eventId": "evt-1",
                "type": "focus_mode_changed",
                "timestampEpochMs": 1700000000001,
                "payload": {"focusMode": "reading", "previousFocusMode": "off"},
            },
            {
                "eventId": "evt-2",
                "type": "bubble_expanded",
                "timestampEpochMs": 1700000000002,
                "payload": {"bubbleId": "b-10", "bubbleKind": "link", "presentation": "expanded_floating"},
            },
        ]
        batch_2 = [
            {
                "eventId": "evt-3",
                "type": "bubble_pinned",
                "timestampEpochMs": 1700000000003,
                "payload": {"bubbleId": "b-10", "pinPolicy": "session_pinned"},
            },
            {
                "eventId": "evt-4",
                "type": "bubble_dismissed_by_human",
                "timestampEpochMs": 1700000000004,
                "payload": {
                    "bubbleId": "b-10",
                    "bubbleKind": "link",
                    "cooldownUntilEpochMs": 1700000900004,
                },
            },
            {
                "eventId": "evt-5",
                "type": "focus_mode_changed",
                "timestampEpochMs": 1700000000005,
                "payload": {"focusMode": "off", "previousFocusMode": "reading"},
            },
        ]
        self.state.sse_replay_batches = [batch_1, batch_2]
        self.state.sse_keep_open = False

        with tempfile.TemporaryDirectory() as tmp:
            state_path = Path(tmp) / "companion_state.json"
            hook_log = Path(tmp) / "hook.log"
            hook_cmd = (
                f'{sys.executable} -c '
                f'"import os, pathlib; '
                f"pathlib.Path({str(hook_log)!r}).open('a').write("
                f"os.environ['SOLOS_EVENT_ID'] + ':' + os.environ['SOLOS_EVENT_TYPE'] + ':' + os.environ['SOLOS_NUDGES_PAUSED'] + '\\n')\""
            )

            res = companion.run_companion_daemon(
                self.make_client(agent_id="companion-test"),
                state_file=state_path,
                on_event_cmd=hook_cmd,
                max_events=5,
                reconnect_delay=0.05,
                max_reconnects=3,
                read_timeout=2.0,
            )

            self.assertTrue(res["ok"])
            self.assertEqual(res["eventsReceived"], 5)
            self.assertEqual(res["reconnects"], 1)
            self.assertEqual(res["hookRuns"], 5)
            self.assertEqual(res["hookFailures"], 0)

            # Verify Last-Event-ID was sent on reconnect!
            self.assertEqual(len(self.state.sse_requests), 2)
            self.assertIsNone(self.state.sse_requests[0]["lastEventId"])
            self.assertEqual(self.state.sse_requests[1]["lastEventId"], "evt-2")

            # Verify persisted JSON state file.
            saved = json.loads(state_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["lastEventId"], "evt-5")
            self.assertEqual(saved["focusMode"], "off")
            self.assertFalse(saved["nudgesPaused"])
            self.assertEqual(saved["eventsProcessed"], 5)
            self.assertEqual(saved["expandedBubbles"], [])
            self.assertIn("b-10", saved["dismissedBubbles"])
            self.assertEqual(saved["pinnedBubbles"]["b-10"], "session_pinned")

            # Verify hook saw nudgesPaused=1 during `reading` and 0 once back to `off`.
            hook_lines = hook_log.read_text(encoding="utf-8").strip().splitlines()
            self.assertEqual(
                hook_lines,
                [
                    "evt-1:focus_mode_changed:1",
                    "evt-2:bubble_expanded:1",
                    "evt-3:bubble_pinned:1",
                    "evt-4:bubble_dismissed_by_human:1",
                    "evt-5:focus_mode_changed:0",
                ],
            )

    def test_companion_fails_fast_on_401(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_path = Path(tmp) / "state.json"
            res = companion.run_companion_daemon(
                self.make_client(token="bad-token"),
                state_file=state_path,
                max_events=1,
                reconnect_delay=0.05,
                max_reconnects=3,
            )
            self.assertFalse(res["ok"])
            self.assertEqual(res["error"]["code"], "PERMISSION_DENIED")
            self.assertEqual(res["reconnects"], 0)


class IntegrationsAndAssetsTests(unittest.TestCase):
    def test_mcp_configs_json_is_valid_and_complete(self) -> None:
        cfg_path = WORKFLOWS_DIR / "integrations" / "mcp_configs.json"
        data = json.loads(cfg_path.read_text(encoding="utf-8"))
        self.assertEqual(data.get("schemaVersion"), 1)

        for key in ("claude_code", "claude_desktop", "codex_cli", "antigravity"):
            self.assertIn(key, data)
            block = data[key]["config"]
            servers = block.get("mcpServers") or block.get("mcp_servers")
            self.assertIsInstance(servers, dict)
            self.assertIn("solos-bubbles", servers)
            entry = servers["solos-bubbles"]
            self.assertEqual(entry["command"], "python3")
            self.assertTrue(any("mcp/sol_bubbles_mcp.py" in arg for arg in entry["args"]))

    def test_skill_prompt_and_readme_present(self) -> None:
        skill_text = (WORKFLOWS_DIR / "integrations" / "SOLOS_BUBBLES_SKILL.md").read_text(encoding="utf-8")
        for needle in (
            "silent_stage",
            "bubbles.get_workspace",
            "DISMISSED_BY_USER",
            "bubbles.open_link",
            "agent_progress",
            "LivePaper",
        ):
            self.assertIn(needle, skill_text)

        readme_text = (WORKFLOWS_DIR / "README.md").read_text(encoding="utf-8")
        for needle in ("morning-reading", "agent-watch", "session", "companion-daemon", "config.toml"):
            self.assertIn(needle, readme_text)


if __name__ == "__main__":
    unittest.main()
