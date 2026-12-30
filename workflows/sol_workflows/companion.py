"""
Turnkey Workflow #4: `companion-daemon`

Reactive SSE listener (`GET /v1/events`) with `Last-Event-ID` reconnect resilience:
- Tracks live human signals:
    * `focus_mode_changed` -> updates `focusMode` & sets `nudgesPaused=True` in `reading`/`writing`/`dnd`
    * `bubble_dismissed_by_human` -> records human veto + cooldown metadata
    * `bubble_expanded` / `bubble_collapsed` -> tracks currently expanded bubble IDs
    * `bubble_pinned` -> tracks human-promoted pin policies
- Persists an atomic JSON state file so external coding agents/scripts can inspect live
  human calm-state before nudging the Daylight DC-1.
- Optionally invokes a user hook command (`--on-event-cmd`) with event JSON on stdin and
  structured `SOLOS_*` environment variables.
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, TextIO

from .transport import WorkflowClient

DEFAULT_STATE_FILE = Path.home() / ".solos-bubbles" / "companion_state.json"
QUIET_FOCUS_MODES = frozenset({"reading", "writing", "dnd"})


@dataclass
class CompanionState:
    schema_version: int = 1
    focus_mode: str = "off"
    nudges_paused: bool = False
    last_event_id: str | None = None
    events_processed: int = 0
    reconnect_count: int = 0
    dismissed_bubbles: dict[str, dict[str, Any]] = field(default_factory=dict)
    expanded_bubbles: list[str] = field(default_factory=list)
    pinned_bubbles: dict[str, str] = field(default_factory=dict)
    recent_events: list[dict[str, Any]] = field(default_factory=list)
    updated_at_epoch_ms: int = 0

    def to_dict(self) -> dict[str, Any]:
        return {
            "schemaVersion": self.schema_version,
            "focusMode": self.focus_mode,
            "nudgesPaused": self.nudges_paused,
            "lastEventId": self.last_event_id,
            "eventsProcessed": self.events_processed,
            "reconnectCount": self.reconnect_count,
            "dismissedBubbles": self.dismissed_bubbles,
            "expandedBubbles": self.expanded_bubbles,
            "pinnedBubbles": self.pinned_bubbles,
            "recentEvents": self.recent_events,
            "updatedAtEpochMs": self.updated_at_epoch_ms,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "CompanionState":
        focus = str(data.get("focusMode") or "off")
        return cls(
            schema_version=int(data.get("schemaVersion", 1)),
            focus_mode=focus,
            nudges_paused=bool(data.get("nudgesPaused", focus in QUIET_FOCUS_MODES)),
            last_event_id=data.get("lastEventId"),
            events_processed=int(data.get("eventsProcessed", 0)),
            reconnect_count=int(data.get("reconnectCount", 0)),
            dismissed_bubbles=dict(data.get("dismissedBubbles") or {}),
            expanded_bubbles=list(data.get("expandedBubbles") or []),
            pinned_bubbles=dict(data.get("pinnedBubbles") or {}),
            recent_events=list(data.get("recentEvents") or [])[-20:],
            updated_at_epoch_ms=int(data.get("updatedAtEpochMs", 0)),
        )

    def apply_event(self, event: dict[str, Any]) -> None:
        event_id = event.get("eventId")
        if isinstance(event_id, str) and event_id:
            self.last_event_id = event_id
        event_type = str(event.get("type") or "")
        payload = event.get("payload") if isinstance(event.get("payload"), dict) else {}
        ts = int(event.get("timestampEpochMs") or int(time.time() * 1000))

        bubble_id = payload.get("bubbleId")
        if event_type == "focus_mode_changed":
            new_mode = str(payload.get("focusMode") or "off").lower()
            self.focus_mode = new_mode
            self.nudges_paused = new_mode in QUIET_FOCUS_MODES
        elif event_type == "bubble_dismissed_by_human" and isinstance(bubble_id, str) and bubble_id:
            self.dismissed_bubbles[bubble_id] = {
                "timestampEpochMs": ts,
                "cooldownUntilEpochMs": payload.get("cooldownUntilEpochMs"),
                "bubbleKind": payload.get("bubbleKind"),
                "packageName": payload.get("packageName"),
            }
            if bubble_id in self.expanded_bubbles:
                self.expanded_bubbles = [b for b in self.expanded_bubbles if b != bubble_id]
        elif event_type == "bubble_expanded" and isinstance(bubble_id, str) and bubble_id:
            if bubble_id not in self.expanded_bubbles:
                self.expanded_bubbles.append(bubble_id)
                self.expanded_bubbles.sort()
        elif event_type == "bubble_collapsed" and isinstance(bubble_id, str) and bubble_id:
            if bubble_id in self.expanded_bubbles:
                self.expanded_bubbles = [b for b in self.expanded_bubbles if b != bubble_id]
        elif event_type == "bubble_pinned" and isinstance(bubble_id, str) and bubble_id:
            policy = str(payload.get("pinPolicy") or "session_pinned")
            self.pinned_bubbles[bubble_id] = policy

        self.events_processed += 1
        self.updated_at_epoch_ms = ts
        self.recent_events.append(
            {
                "eventId": self.last_event_id,
                "type": event_type,
                "bubbleId": bubble_id,
                "focusMode": payload.get("focusMode"),
                "timestampEpochMs": ts,
            }
        )
        if len(self.recent_events) > 20:
            self.recent_events = self.recent_events[-20:]


def load_companion_state(path: Path) -> CompanionState:
    if not path.exists():
        return CompanionState(updated_at_epoch_ms=int(time.time() * 1000))
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
        if isinstance(raw, dict):
            return CompanionState.from_dict(raw)
    except (OSError, json.JSONDecodeError, ValueError):
        pass
    return CompanionState(updated_at_epoch_ms=int(time.time() * 1000))


def save_companion_state(path: Path, state: CompanionState) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    serialized = json.dumps(state.to_dict(), indent=2) + "\n"
    fd, tmp_name = tempfile.mkstemp(prefix=".companion_", suffix=".tmp", dir=str(path.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(serialized)
        os.replace(tmp_name, str(path))
    except OSError:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def invoke_event_hook(
    cmd: str,
    event: dict[str, Any],
    state: CompanionState,
    state_file: Path,
    *,
    timeout: float = 10.0,
) -> dict[str, Any]:
    """Invokes user `--on-event-cmd` with event JSON on stdin and `SOLOS_*` env vars."""
    payload = event.get("payload") if isinstance(event.get("payload"), dict) else {}
    env = os.environ.copy()
    env.update(
        {
            "SOLOS_EVENT_ID": str(event.get("eventId") or ""),
            "SOLOS_EVENT_TYPE": str(event.get("type") or ""),
            "SOLOS_BUBBLE_ID": str(payload.get("bubbleId") or ""),
            "SOLOS_FOCUS_MODE": state.focus_mode,
            "SOLOS_NUDGES_PAUSED": "1" if state.nudges_paused else "0",
            "SOLOS_STATE_FILE": str(state_file),
        }
    )
    try:
        proc = subprocess.run(
            cmd,
            shell=True,
            input=json.dumps(event) + "\n",
            capture_output=True,
            text=True,
            env=env,
            timeout=timeout,
            check=False,
        )
        return {
            "ok": proc.returncode == 0,
            "returncode": proc.returncode,
            "stderr": (proc.stderr or "").strip()[:240],
        }
    except (OSError, subprocess.TimeoutExpired) as exc:
        return {"ok": False, "returncode": -1, "stderr": str(exc)[:240]}


def run_companion_daemon(
    wf_client: WorkflowClient,
    *,
    state_file: str | Path = DEFAULT_STATE_FILE,
    on_event_cmd: str | None = None,
    max_events: int | None = None,
    last_event_id: str | None = None,
    reconnect_delay: float = 0.5,
    max_reconnects: int | None = None,
    read_timeout: float = 15.0,
    stop_event: threading.Event | None = None,
    out_stream: TextIO | None = None,
    emit_events: bool = False,
) -> dict[str, Any]:
    """Runs the reactive SSE companion daemon until `max_events`, `stop_event`, or SIGINT."""
    state_path = Path(state_file).expanduser()
    state = load_companion_state(state_path)
    if last_event_id is not None:
        state.last_event_id = last_event_id

    if wf_client.config.dry_run:
        return {
            "ok": True,
            "workflow": "companion-daemon",
            "dryRun": True,
            "eventsUrl": wf_client.events_url,
            "stateFile": str(state_path),
            "lastEventId": state.last_event_id,
            "onEventCmd": on_event_cmd,
            "maxEvents": max_events,
            "initialState": state.to_dict(),
        }

    save_companion_state(state_path, state)
    writer = out_stream if out_stream is not None else sys.stdout
    eff_stop = stop_event or threading.Event()

    received_this_run = 0
    hook_runs = 0
    hook_failures = 0
    fatal_error: dict[str, Any] | None = None
    reconnects_this_run = 0

    try:
        while not eff_stop.is_set():
            if max_events is not None and received_this_run >= max_events:
                break

            try:
                for evt in wf_client.iter_sse_events(
                    last_event_id=state.last_event_id,
                    stop_event=eff_stop,
                    read_timeout=read_timeout,
                ):
                    state.apply_event(evt)
                    save_companion_state(state_path, state)
                    received_this_run += 1

                    if emit_events:
                        writer.write(json.dumps(evt) + "\n")
                        writer.flush()

                    if on_event_cmd:
                        hook_runs += 1
                        res = invoke_event_hook(on_event_cmd, evt, state, state_path)
                        if not res["ok"]:
                            hook_failures += 1

                    if max_events is not None and received_this_run >= max_events:
                        eff_stop.set()
                        break

                if eff_stop.is_set() or (max_events is not None and received_this_run >= max_events):
                    break

                # Stream ended cleanly (EOF / server restart) — reconnect with Last-Event-ID.
                if max_reconnects is not None and reconnects_this_run >= max_reconnects:
                    break
                reconnects_this_run += 1
                state.reconnect_count += 1
                save_companion_state(state_path, state)
                eff_stop.wait(timeout=max(0.05, reconnect_delay))

            except urllib.error.HTTPError as exc:
                if exc.code in (401, 403):
                    fatal_error = {
                        "code": "PERMISSION_DENIED",
                        "httpStatus": exc.code,
                        "message": f"SSE authentication rejected (HTTP {exc.code}).",
                    }
                    break
                if max_reconnects is not None and reconnects_this_run >= max_reconnects:
                    fatal_error = {
                        "code": "INTERNAL_ERROR",
                        "httpStatus": exc.code,
                        "message": f"SSE stream failed after {reconnects_this_run} reconnects (HTTP {exc.code}).",
                    }
                    break
                reconnects_this_run += 1
                state.reconnect_count += 1
                save_companion_state(state_path, state)
                eff_stop.wait(timeout=min(5.0, max(0.05, reconnect_delay * reconnects_this_run)))

            except (urllib.error.URLError, TimeoutError, OSError) as exc:
                if max_reconnects is not None and reconnects_this_run >= max_reconnects:
                    fatal_error = {
                        "code": "INTERNAL_ERROR",
                        "message": f"SSE stream error after {reconnects_this_run} reconnects: {exc}",
                    }
                    break
                reconnects_this_run += 1
                state.reconnect_count += 1
                save_companion_state(state_path, state)
                eff_stop.wait(timeout=min(5.0, max(0.05, reconnect_delay * reconnects_this_run)))
    except KeyboardInterrupt:
        pass

    return {
        "ok": fatal_error is None,
        "workflow": "companion-daemon",
        "dryRun": False,
        "stateFile": str(state_path),
        "eventsReceived": received_this_run,
        "reconnects": reconnects_this_run,
        "hookRuns": hook_runs,
        "hookFailures": hook_failures,
        "state": state.to_dict(),
        "error": fatal_error,
    }
