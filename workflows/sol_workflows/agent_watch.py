"""
Turnkey Workflow #2: `agent-watch`

Wraps any shell command, build/test runner, or coding agent:
1. Quietly stages an `AGENT_PROGRESS` Micro-Tool Bubble (`statusGlyph="running"`,
   `presentation="collapsed_dock"`, `autonomyTier="silent_stage"`).
2. Streams stdout/stderr live while parsing milestone & progress lines (rate-limited
   to avoid UI spam on the DC-1 LivePaper rail).
3. Subscribes concurrently to `GET /v1/events` SSE: if the human dismisses the bubble
   (`bubble_dismissed_by_human`), `agent-watch` immediately stops mutating it while
   allowing the wrapped command to finish cleanly and preserving its exit code.
4. On completion (unless vetoed), transitions cleanly to `done` (exit 0) or
   `needs_human` (non-zero exit or `--need-human-regex` match) with
   `autonomyTier="subtle_nudge"`.
"""

from __future__ import annotations

import queue
import re
import subprocess
import sys
import threading
import time
import urllib.error
import uuid
from collections import deque
from dataclasses import dataclass
from typing import Any, TextIO

from .transport import (
    WorkflowClient,
    extract_bubble_id,
    extract_error_code,
)

_ANSI_ESCAPE_RE = re.compile(r"\x1b\[[0-9;]*[a-zA-Z]")
_PERCENT_RE = re.compile(r"(?<!\d)(\d{1,3})\s*%")
_FRACTION_RE = re.compile(
    r"(?:step|stage|phase|task|test|item|\[)?\s*(\d{1,4})\s*(?:/|\bof\b)\s*(\d{1,4})",
    re.IGNORECASE,
)
DEFAULT_MILESTONE_REGEX = (
    r"(?:^|\b)(?:step\s+\d+|stage\s+\d+|phase\s+\d+|building|compiling|linking|"
    r"testing|running|installing|downloading|fetching|linting|analyzing|"
    r"passed|failed|error:|warning:|complete[d]?|finished|ready|deployed)(?:\b|$)"
)


@dataclass
class ParsedProgress:
    is_milestone: bool = False
    need_human: bool = False
    progress_fraction: float | None = None
    caption: str = ""


def strip_ansi(text: str) -> str:
    return _ANSI_ESCAPE_RE.sub("", text)


def make_watch_bubble_id(title: str) -> str:
    slug = re.sub(r"[^a-zA-Z0-9._-]+", "-", title.strip().lower()).strip("-")
    if not slug:
        slug = "task"
    suffix = uuid.uuid4().hex[:6]
    return f"watch-{slug[:40]}-{suffix}"


def parse_progress_line(
    raw_line: str,
    *,
    milestone_re: re.Pattern[str],
    need_human_re: re.Pattern[str] | None = None,
) -> ParsedProgress:
    cleaned = " ".join(strip_ansi(raw_line).strip().split())
    if not cleaned:
        return ParsedProgress()

    caption = cleaned[:96]
    if need_human_re is not None and need_human_re.search(cleaned):
        return ParsedProgress(
            is_milestone=True,
            need_human=True,
            progress_fraction=None,
            caption=caption,
        )

    fraction: float | None = None
    pct_match = _PERCENT_RE.search(cleaned)
    if pct_match:
        pct = int(pct_match.group(1))
        if 0 <= pct <= 100:
            fraction = round(pct / 100.0, 3)

    if fraction is None:
        frac_match = _FRACTION_RE.search(cleaned)
        if frac_match:
            num = int(frac_match.group(1))
            den = int(frac_match.group(2))
            if den > 0 and 0 <= num <= den:
                fraction = round(num / float(den), 3)

    is_milestone = (fraction is not None) or bool(milestone_re.search(cleaned))
    return ParsedProgress(
        is_milestone=is_milestone,
        need_human=False,
        progress_fraction=fraction,
        caption=caption,
    )


def _format_body(command: list[str], tail_lines: deque[str], note: str | None = None) -> str:
    cmd_preview = " ".join(command)
    if len(cmd_preview) > 160:
        cmd_preview = cmd_preview[:157] + "..."
    parts = [f"$ {cmd_preview}"]
    if note:
        parts.append(note)
    if tail_lines:
        parts.append("\n".join(tail_lines))
    body = "\n".join(parts)
    if len(body) > 1024:
        return body[:1021] + "..."
    return body


def run_agent_watch(
    wf_client: WorkflowClient,
    *,
    command: list[str],
    title: str = "Agent Task",
    bubble_id: str | None = None,
    need_human_regex: str | None = None,
    milestone_regex: str | None = None,
    min_update_interval: float = 1.0,
    enable_sse: bool = True,
    passthrough: bool = True,
    stdout_stream: TextIO | None = None,
    stderr_stream: TextIO | None = None,
    sse_read_timeout: float = 1.0,
) -> dict[str, Any]:
    """Runs `command` while maintaining a calm, veto-aware AGENT_PROGRESS bubble."""
    if not command:
        raise ValueError("agent-watch requires a command after `--`.")

    out_writer = stdout_stream if stdout_stream is not None else sys.stdout
    err_writer = stderr_stream if stderr_stream is not None else sys.stderr

    eff_bubble_id = bubble_id or make_watch_bubble_id(title)
    safe_label = title.strip()[:48] or "Agent Task"
    safe_title = title.strip()[:64] or "Agent Task"
    milestone_re = re.compile(milestone_regex or DEFAULT_MILESTONE_REGEX, re.IGNORECASE)
    need_human_re = re.compile(need_human_regex, re.IGNORECASE) if need_human_regex else None

    vetoed_event = threading.Event()
    veto_source_holder: list[str | None] = [None]
    stop_sse = threading.Event()
    sse_connected = threading.Event()
    tail_lines: deque[str] = deque(maxlen=8)
    milestones: list[str] = []
    last_progress: float | None = 0.0
    updates_sent = 0
    need_human_matched = False
    need_human_line: str | None = None
    last_update_ts = 0.0

    # 1. Quietly stage initial AGENT_PROGRESS bubble (collapsed_dock + silent_stage).
    init_params: dict[str, Any] = {
        "id": eff_bubble_id,
        "label": safe_label,
        "statusGlyph": "running",
        "shortCaption": "Running...",
        "presentation": "collapsed_dock",
        "autonomyTier": "silent_stage",
        "pinPolicy": "ephemeral",
        "microToolSpec": {
            "toolType": "agent_progress",
            "title": safe_title,
            "body": _format_body(command, tail_lines, note="Status: running"),
            "progressFraction": 0.0,
        },
        "reason": f"Watching command: {safe_title}",
    }
    init_resp = wf_client.call_rpc("bubbles.open_micro_tool", init_params)
    if init_resp.get("ok"):
        eff_bubble_id = extract_bubble_id(init_resp, fallback=eff_bubble_id) or eff_bubble_id
        last_update_ts = time.monotonic()
    elif extract_error_code(init_resp) == "DISMISSED_BY_USER":
        vetoed_event.set()
        veto_source_holder[0] = "rpc_initial"

    # 2. Start concurrent SSE listener to honor `bubble_dismissed_by_human` immediately.
    sse_thread: threading.Thread | None = None
    if enable_sse and not wf_client.config.dry_run and not vetoed_event.is_set():

        def _sse_worker() -> None:
            while not stop_sse.is_set() and not vetoed_event.is_set():
                try:
                    for evt in wf_client.iter_sse_events(
                        stop_event=stop_sse,
                        read_timeout=sse_read_timeout,
                        on_connect=sse_connected.set,
                    ):
                        if stop_sse.is_set():
                            return
                        if evt.get("type") == "bubble_dismissed_by_human":
                            payload = evt.get("payload") or {}
                            if payload.get("bubbleId") == eff_bubble_id:
                                veto_source_holder[0] = "sse"
                                vetoed_event.set()
                                stop_sse.set()
                                return
                except urllib.error.HTTPError as exc:
                    if exc.code in (401, 403):
                        return
                    stop_sse.wait(0.25)
                except (urllib.error.URLError, TimeoutError, OSError):
                    stop_sse.wait(0.25)

        sse_thread = threading.Thread(target=_sse_worker, name="solos-watch-sse", daemon=True)
        sse_thread.start()
        # Give the loopback SSE subscription a brief head start so fast tests observe live dismissals.
        sse_connected.wait(timeout=0.2)

    # 3. Execute the wrapped command and stream stdout + stderr concurrently.
    started_at = time.monotonic()
    line_queue: queue.Queue[tuple[str, str | None]] = queue.Queue()

    proc = subprocess.Popen(
        command,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        bufsize=1,
    )

    def _pump(stream_name: str, pipe: Any) -> None:
        try:
            if pipe is not None:
                for raw_line in pipe:
                    line_queue.put((stream_name, raw_line))
        finally:
            if pipe is not None:
                try:
                    pipe.close()
                except OSError:
                    pass
            line_queue.put((stream_name, None))

    t_out = threading.Thread(target=_pump, args=("stdout", proc.stdout), daemon=True)
    t_err = threading.Thread(target=_pump, args=("stderr", proc.stderr), daemon=True)
    t_out.start()
    t_err.start()

    open_streams = 2
    while open_streams > 0:
        stream_name, raw_line = line_queue.get()
        if raw_line is None:
            open_streams -= 1
            continue

        if passthrough:
            target_writer = out_writer if stream_name == "stdout" else err_writer
            target_writer.write(raw_line)
            target_writer.flush()

        cleaned = " ".join(strip_ansi(raw_line).strip().split())
        if cleaned:
            tail_lines.append(cleaned)

        parsed = parse_progress_line(
            raw_line,
            milestone_re=milestone_re,
            need_human_re=need_human_re,
        )
        if parsed.progress_fraction is not None:
            last_progress = parsed.progress_fraction
        if parsed.is_milestone:
            milestones.append(parsed.caption)

        if vetoed_event.is_set():
            continue

        if parsed.need_human and not need_human_matched:
            need_human_matched = True
            need_human_line = parsed.caption
            nh_resp = wf_client.call_rpc(
                "bubbles.open_micro_tool",
                {
                    "id": eff_bubble_id,
                    "label": safe_label,
                    "statusGlyph": "needs_human",
                    "shortCaption": parsed.caption[:96],
                    "presentation": "collapsed_dock",
                    "autonomyTier": "subtle_nudge",
                    "pinPolicy": "ephemeral",
                    "microToolSpec": {
                        "toolType": "agent_progress",
                        "title": safe_title,
                        "body": _format_body(command, tail_lines, note="Needs human attention"),
                        "progressFraction": last_progress,
                    },
                    "reason": "Watched command requested human input",
                },
            )
            if nh_resp.get("ok"):
                updates_sent += 1
                last_update_ts = time.monotonic()
            elif extract_error_code(nh_resp) in ("DISMISSED_BY_USER", "BUBBLE_NOT_FOUND"):
                veto_source_holder[0] = "rpc_update"
                vetoed_event.set()
            continue

        if parsed.is_milestone and not need_human_matched:
            now = time.monotonic()
            if (now - last_update_ts) >= max(0.0, min_update_interval):
                upd_resp = wf_client.call_rpc(
                    "bubbles.update_status",
                    {
                        "bubbleId": eff_bubble_id,
                        "statusGlyph": "running",
                        "shortCaption": parsed.caption[:96],
                        "microToolSpec": {
                            "toolType": "agent_progress",
                            "title": safe_title,
                            "body": _format_body(command, tail_lines, note="Status: running"),
                            "progressFraction": last_progress,
                        },
                        "reason": "Milestone progress update",
                    },
                )
                if upd_resp.get("ok"):
                    updates_sent += 1
                    last_update_ts = now
                elif extract_error_code(upd_resp) in ("DISMISSED_BY_USER", "BUBBLE_NOT_FOUND"):
                    veto_source_holder[0] = "rpc_update"
                    vetoed_event.set()

    t_out.join(timeout=2.0)
    t_err.join(timeout=2.0)
    returncode = proc.wait()
    elapsed = round(time.monotonic() - started_at, 3)

    stop_sse.set()
    if sse_thread is not None:
        sse_thread.join(timeout=1.5)

    final_glyph = "done" if (returncode == 0 and not need_human_matched) else "needs_human"
    final_transition_sent = False

    if not vetoed_event.is_set():
        if final_glyph == "done":
            final_caption = f"Done ({elapsed:.1f}s)"
            final_progress: float | None = 1.0
            final_note = f"Completed cleanly (exit 0 in {elapsed:.1f}s)"
        else:
            if need_human_matched and need_human_line:
                final_caption = f"Needs human: {need_human_line}"[:96]
            else:
                final_caption = f"Needs human (exit {returncode})"[:96]
            final_progress = last_progress
            final_note = f"Needs human review (exit {returncode} in {elapsed:.1f}s)"

        final_resp = wf_client.call_rpc(
            "bubbles.open_micro_tool",
            {
                "id": eff_bubble_id,
                "label": safe_label,
                "statusGlyph": final_glyph,
                "shortCaption": final_caption,
                "presentation": "collapsed_dock",
                "autonomyTier": "subtle_nudge",
                "pinPolicy": "ephemeral",
                "microToolSpec": {
                    "toolType": "agent_progress",
                    "title": safe_title,
                    "body": _format_body(command, tail_lines, note=final_note),
                    "progressFraction": final_progress,
                },
                "reason": f"Command finished (exit {returncode})",
            },
        )
        if final_resp.get("ok"):
            final_transition_sent = True
        elif extract_error_code(final_resp) in ("DISMISSED_BY_USER", "BUBBLE_NOT_FOUND"):
            veto_source_holder[0] = "rpc_final"
            vetoed_event.set()

    summary: dict[str, Any] = {
        "ok": True,
        "workflow": "agent-watch",
        "dryRun": wf_client.config.dry_run,
        "title": safe_title,
        "bubbleId": eff_bubble_id,
        "command": command,
        "returncode": returncode,
        "elapsedSeconds": elapsed,
        "finalStatus": "vetoed" if vetoed_event.is_set() else final_glyph,
        "finalTransitionSent": final_transition_sent,
        "vetoed": vetoed_event.is_set(),
        "vetoSource": veto_source_holder[0],
        "needHumanMatched": need_human_matched,
        "updatesSent": updates_sent,
        "milestones": milestones[-20:],
    }
    if wf_client.config.dry_run:
        summary["dryRunCalls"] = wf_client.dry_run_calls
    return summary
