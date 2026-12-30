"""
Command-line entrypoint for `workflows/sol-workflow`.

Supports shared connection/auth flags both before AND after subcommands:
`--url`, `--token`, `--operator-token`, `--agent-id`, `--auto-forward`,
`--serial`, `--device-port`, `--timeout`, `--dry-run`, `--no-auto-token`.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from typing import Any

from . import agent_watch, companion, morning_reading, session
from .transport import (
    DEFAULT_AGENT_ID,
    DEFAULT_RPC_URL,
    WorkflowClient,
    WorkflowClientConfig,
    client as raw_client,
)


def _add_common_flags(
    parser: argparse.ArgumentParser,
    *,
    is_root: bool,
    include_url_flag: bool = True,
) -> None:
    def _d(val: Any) -> Any:
        return val if is_root else argparse.SUPPRESS

    if include_url_flag:
        parser.add_argument(
            "--url",
            "--control-plane-url",
            dest="control_plane_url",
            default=_d(os.environ.get("SOLOS_BUBBLES_URL", DEFAULT_RPC_URL)),
            help="Control-plane RPC URL (default: http://127.0.0.1:8765/v1/rpc)",
        )
    else:
        parser.add_argument(
            "--control-plane-url",
            dest="control_plane_url",
            default=_d(os.environ.get("SOLOS_BUBBLES_URL", DEFAULT_RPC_URL)),
            help="Control-plane RPC URL (default: http://127.0.0.1:8765/v1/rpc)",
        )

    parser.add_argument(
        "--token",
        dest="token",
        default=_d(None),
        help="Explicit AI bearer token (else SOLOS_BUBBLES_TOKEN or ADB run-as)",
    )
    parser.add_argument(
        "--operator-token",
        dest="operator_token",
        default=_d(None),
        help="Explicit operator bearer token for human/system operations like set_focus_mode",
    )
    parser.add_argument(
        "--agent-id",
        dest="agent_id",
        default=_d(os.environ.get("SOLOS_BUBBLES_AGENT_ID", DEFAULT_AGENT_ID)),
        help="Agent identity sent in X-Agent-Id and caller.agentId",
    )
    parser.add_argument(
        "--auto-forward",
        dest="auto_forward",
        action="store_true",
        default=_d(False),
        help="Automatically run `adb forward` if localhost HTTP control plane is refused",
    )
    parser.add_argument(
        "--serial",
        dest="serial",
        default=_d(raw_client.resolve_serial()),
        help="ADB device serial (e.g. JMBR00380 or JMBR00405)",
    )
    parser.add_argument(
        "--device-port",
        dest="device_port",
        type=int,
        default=_d(int(os.environ.get("SOLOS_BUBBLES_DEVICE_PORT", str(raw_client.DEFAULT_DEVICE_PORT)))),
        help="Device-side loopback port on DC-1 (default: 8765)",
    )
    parser.add_argument(
        "--timeout",
        dest="timeout",
        type=float,
        default=_d(10.0),
        help="HTTP transport timeout in seconds (default: 10.0)",
    )
    parser.add_argument(
        "--no-auto-token",
        dest="no_auto_token",
        action="store_true",
        default=_d(False),
        help="Disable automatic ADB token discovery from app-private filesDir",
    )
    parser.add_argument(
        "--dry-run",
        dest="dry_run",
        action="store_true",
        default=_d(False),
        help="Plan and emit JSON-RPC payloads without sending network requests to DC-1",
    )


def make_parser() -> argparse.ArgumentParser:
    root = argparse.ArgumentParser(
        prog="sol-workflow",
        description="Turnkey Calm Agent Workflows for Daylight DC-1 Sol:OS Bubbles",
    )
    _add_common_flags(root, is_root=True, include_url_flag=True)

    sub = root.add_subparsers(dest="workflow", required=True)

    # 1. morning-reading
    p_mr = sub.add_parser(
        "morning-reading",
        help="Extract links from URLs/Markdown/RSS and quietly stage Flynx Link Bubbles",
    )
    _add_common_flags(p_mr, is_root=False, include_url_flag=True)
    p_mr.add_argument("--urls", nargs="+", default=[], help="Explicit article URLs to stage")
    p_mr.add_argument("--file", dest="file_path", default=None, help="Markdown or text reading list file")
    p_mr.add_argument("--rss", dest="rss_source", default=None, help="RSS/Atom XML file path or HTTP(S) feed URL")
    p_mr.add_argument("--limit", type=int, default=5, help="Maximum unique links to stage (default: 5)")
    p_mr.add_argument(
        "--with-checklist",
        action="store_true",
        help="Also stage a monochrome Morning Reading Checklist micro-tool",
    )
    p_mr.add_argument("--anchor-edge", choices=["left", "right"], default=None)

    # 2. agent-watch
    p_aw = sub.add_parser(
        "agent-watch",
        help="Wrap any command/build/agent with a calm veto-aware AGENT_PROGRESS bubble",
    )
    _add_common_flags(p_aw, is_root=False, include_url_flag=True)
    p_aw.add_argument("--title", default="Agent Task", help="Bubble label & micro-tool title")
    p_aw.add_argument("--bubble-id", default=None, help="Optional explicit bubble ID")
    p_aw.add_argument(
        "--need-human-regex",
        default=None,
        help="Regex matching stdout/stderr lines that require human attention (needs_human)",
    )
    p_aw.add_argument(
        "--milestone-regex",
        default=None,
        help="Custom regex for progress milestone lines",
    )
    p_aw.add_argument(
        "--min-update-interval",
        type=float,
        default=1.0,
        help="Minimum seconds between intermediate status updates (default: 1.0)",
    )
    p_aw.add_argument(
        "--no-sse",
        action="store_true",
        help="Disable background SSE listener for human dismissal veto detection",
    )
    p_aw.add_argument(
        "--quiet-command",
        action="store_true",
        help="Do not echo wrapped command stdout/stderr to terminal",
    )
    p_aw.add_argument(
        "--json",
        dest="json_output",
        action="store_true",
        help="Print structured JSON summary to stderr (or stdout in --dry-run)",
    )
    p_aw.add_argument(
        "command",
        nargs=argparse.REMAINDER,
        help="Command to wrap (precede with `--`, e.g. `-- pytest -q`)",
    )

    # 3. session
    p_sess = sub.add_parser(
        "session",
        help="Turnkey calm workspace sessions (research, deep-read, review, clear)",
    )
    _add_common_flags(p_sess, is_root=False, include_url_flag=True)
    sess_sub = p_sess.add_subparsers(dest="session_action", required=True)

    p_sess_start = sess_sub.add_parser("start", help="Start a calm workspace session")
    _add_common_flags(p_sess_start, is_root=False, include_url_flag=False)
    p_sess_start.add_argument("mode", choices=["research", "deep-read", "review"])
    p_sess_start.add_argument("--topic", default=None, help="Optional session topic or PR title")
    p_sess_start.add_argument(
        "--url",
        dest="ref_urls",
        action="append",
        default=[],
        help="Reference/PR/article URL to stage as a Flynx Link Bubble (repeatable)",
    )
    p_sess_start.add_argument(
        "--urls",
        dest="ref_urls_multi",
        nargs="+",
        default=[],
        help="Multiple reference/article URLs to stage",
    )
    p_sess_start.add_argument("--file", dest="file_path", default=None, help="Markdown/text file of reference URLs")
    p_sess_start.add_argument("--limit", type=int, default=5, help="Max links to stage (default: 5)")
    p_sess_start.add_argument(
        "--replace",
        action="store_true",
        help="Clear this agent's previous ephemeral bubbles before staging",
    )

    p_sess_clear = sess_sub.add_parser("clear", help="Clear ephemeral AI-staged bubbles")
    _add_common_flags(p_sess_clear, is_root=False, include_url_flag=True)
    p_sess_clear.add_argument(
        "--all-agents",
        action="store_true",
        help="Clear ephemeral bubbles across all agents instead of only --agent-id",
    )
    p_sess_clear.add_argument(
        "--include-pinned",
        action="store_true",
        help="Also clear session-pinned AI bubbles",
    )

    # 4. companion-daemon
    p_comp = sub.add_parser(
        "companion-daemon",
        help="Reactive SSE listener tracking focus mode & vetoes with Last-Event-ID reconnects",
    )
    _add_common_flags(p_comp, is_root=False, include_url_flag=True)
    p_comp.add_argument(
        "--state-file",
        default=str(companion.DEFAULT_STATE_FILE),
        help="Path to JSON state file (default: ~/.solos-bubbles/companion_state.json)",
    )
    p_comp.add_argument(
        "--on-event-cmd",
        default=None,
        help="Optional shell command invoked on each event (event JSON on stdin, SOLOS_* env vars)",
    )
    p_comp.add_argument(
        "--max-events",
        type=int,
        default=None,
        help="Stop cleanly after receiving N events",
    )
    p_comp.add_argument(
        "--last-event-id",
        default=None,
        help="Override starting Last-Event-ID cursor",
    )
    p_comp.add_argument(
        "--reconnect-delay",
        type=float,
        default=0.5,
        help="Base reconnect delay in seconds after stream drop (default: 0.5)",
    )
    p_comp.add_argument(
        "--max-reconnects",
        type=int,
        default=None,
        help="Optional cap on consecutive reconnect attempts",
    )
    p_comp.add_argument(
        "--emit-events",
        action="store_true",
        help="Print each received event as NDJSON while running",
    )

    return root


def _build_client(args: argparse.Namespace) -> WorkflowClient:
    cfg = WorkflowClientConfig(
        url=args.control_plane_url,
        token=args.token,
        operator_token=args.operator_token,
        agent_id=args.agent_id,
        auto_forward=args.auto_forward,
        serial=args.serial,
        device_port=args.device_port,
        timeout=args.timeout,
        dry_run=args.dry_run,
        auto_read_device_token=not args.no_auto_token,
    )
    return WorkflowClient(cfg)


def main(argv: list[str] | None = None) -> int:
    parser = make_parser()
    args = parser.parse_args(argv)
    wf_client = _build_client(args)

    try:
        if args.workflow == "morning-reading":
            if not args.urls and not args.file_path and not args.rss_source:
                err = {
                    "ok": False,
                    "workflow": "morning-reading",
                    "error": {
                        "code": "INVALID_ARGUMENT",
                        "message": "Provide at least one of --urls, --file, or --rss.",
                    },
                }
                print(json.dumps(err, indent=2))
                return 2
            res = morning_reading.run_morning_reading(
                wf_client,
                urls=args.urls,
                file_path=args.file_path,
                rss_source=args.rss_source,
                limit=args.limit,
                with_checklist=args.with_checklist,
                anchor_edge=args.anchor_edge,
            )
            print(json.dumps(res, indent=2))
            return 0 if res.get("ok") else 1

        if args.workflow == "agent-watch":
            cmd = list(args.command or [])
            if cmd and cmd[0] == "--":
                cmd = cmd[1:]
            if not cmd:
                err = {
                    "ok": False,
                    "workflow": "agent-watch",
                    "error": {
                        "code": "INVALID_ARGUMENT",
                        "message": "Provide a command to wrap after `--` (e.g. `agent-watch --title Build -- pytest`).",
                    },
                }
                print(json.dumps(err, indent=2))
                return 2
            res = agent_watch.run_agent_watch(
                wf_client,
                command=cmd,
                title=args.title,
                bubble_id=args.bubble_id,
                need_human_regex=args.need_human_regex,
                milestone_regex=args.milestone_regex,
                min_update_interval=args.min_update_interval,
                enable_sse=not args.no_sse,
                passthrough=not args.quiet_command,
            )
            if args.dry_run or args.json_output:
                target = sys.stdout if (args.dry_run or args.quiet_command) else sys.stderr
                target.write(json.dumps(res, indent=2) + "\n")
                target.flush()
            return int(res.get("returncode", 1))

        if args.workflow == "session":
            if args.session_action == "start":
                combined_urls = list(args.ref_urls or []) + list(args.ref_urls_multi or [])
                res = session.start_session(
                    wf_client,
                    args.mode,
                    topic=args.topic,
                    urls=combined_urls,
                    file_path=args.file_path,
                    limit=args.limit,
                    replace_existing=args.replace,
                )
                print(json.dumps(res, indent=2))
                return 0 if res.get("ok") else 1
            if args.session_action == "clear":
                res = session.clear_session(
                    wf_client,
                    all_agents=args.all_agents,
                    include_pinned=args.include_pinned,
                )
                print(json.dumps(res, indent=2))
                return 0 if res.get("ok") else 1

        if args.workflow == "companion-daemon":
            res = companion.run_companion_daemon(
                wf_client,
                state_file=args.state_file,
                on_event_cmd=args.on_event_cmd,
                max_events=args.max_events,
                last_event_id=args.last_event_id,
                reconnect_delay=args.reconnect_delay,
                max_reconnects=args.max_reconnects,
                read_timeout=args.timeout,
                emit_events=args.emit_events,
            )
            print(json.dumps(res, indent=2))
            return 0 if res.get("ok") else 1

    except (FileNotFoundError, OSError, ValueError) as exc:
        err = {
            "ok": False,
            "workflow": args.workflow,
            "error": {"code": "INVALID_ARGUMENT", "message": str(exc)},
        }
        print(json.dumps(err, indent=2))
        return 1

    return 1


if __name__ == "__main__":
    raise SystemExit(main())
