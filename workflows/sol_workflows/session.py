"""
Turnkey Workflow #3: `session`

Calm workspace orchestrator for Daylight DC-1 Sol:OS Bubbles:
- `session start research [--topic ...] [--url ...] [--file ...]`:
    Stages reference links + Research Scratchpad micro-tool silently in the rail.
- `session start deep-read [--topic ...] [--url ...] [--file ...]`:
    Switches Focus Mode to `reading` (via operator token if available, otherwise
    documents cleanly without failing), stages Flynx links silently, leaves screen calm.
- `session start review [--topic ...] [--url ...] [--file ...]`:
    Stages PR/spec URL(s) as Flynx Link Bubbles + monochrome Review Checklist
    micro-tool (`Security`, `Edge Cases`, `Tests`, `Docs`).
- `session clear [--all-agents] [--include-pinned]`:
    Clears ephemeral AI-staged bubbles cleanly.
"""

from __future__ import annotations

from typing import Any

from .morning_reading import (
    ReadingItem,
    collect_reading_items,
    derive_label,
)
from .transport import (
    WorkflowClient,
    extract_bubble_id,
    extract_error_code,
    extract_error_message,
)

DEFAULT_RESEARCH_URL = "https://daylightcomputer.com/product"
DEFAULT_RESEARCH_TITLE = "Daylight DC-1 LivePaper"
REVIEW_CHECKLIST_ITEMS: tuple[str, ...] = (
    "Security",
    "Edge Cases",
    "Tests",
    "Docs",
)


def _stage_links(
    wf_client: WorkflowClient,
    items: list[ReadingItem],
    *,
    reason: str,
) -> tuple[list[dict[str, Any]], list[dict[str, Any]], list[dict[str, Any]]]:
    staged: list[dict[str, Any]] = []
    skipped_vetoed: list[dict[str, Any]] = []
    errors: list[dict[str, Any]] = []

    for item in items:
        label = derive_label(item.url, item.title)
        resp = wf_client.call_rpc(
            "bubbles.open_link",
            {
                "url": item.url,
                "readerMode": True,
                "label": label,
                "title": item.title[:160] if item.title else None,
                "presentation": "collapsed_dock",
                "autonomyTier": "silent_stage",
                "pinPolicy": "ephemeral",
                "reason": reason,
            },
        )
        if resp.get("ok"):
            staged.append(
                {
                    "bubbleId": extract_bubble_id(resp),
                    "url": item.url,
                    "title": item.title,
                    "label": label,
                }
            )
            continue

        code = extract_error_code(resp)
        msg = extract_error_message(resp)
        if code == "DISMISSED_BY_USER":
            skipped_vetoed.append({"url": item.url, "code": code, "message": msg})
        else:
            errors.append({"url": item.url, "code": code or "INTERNAL_ERROR", "message": msg})

    return staged, skipped_vetoed, errors


def start_session(
    wf_client: WorkflowClient,
    mode: str,
    *,
    topic: str | None = None,
    urls: list[str] | None = None,
    file_path: str | None = None,
    limit: int = 5,
    replace_existing: bool = False,
) -> dict[str, Any]:
    """Starts a calm `research`, `deep-read`, or `review` workspace session."""
    normalized_mode = mode.strip().lower()
    if normalized_mode not in ("research", "deep-read", "review"):
        raise ValueError(f"Unsupported session mode: {mode}")

    cleared_count: int | None = None
    errors: list[dict[str, Any]] = []
    warnings: list[str] = []

    if replace_existing:
        clr = wf_client.call_rpc(
            "bubbles.clear_ai_staged",
            {"agentId": wf_client.config.agent_id, "includePinned": False},
        )
        if clr.get("ok") and isinstance(clr.get("result"), dict):
            cleared_count = clr["result"].get("clearedCount", 0)
        elif not clr.get("ok"):
            warnings.append(f"clear_ai_staged skipped: {extract_error_message(clr)}")

    items, duplicates_skipped = collect_reading_items(
        urls=urls,
        file_path=file_path,
        limit=limit,
        fetch_timeout=wf_client.config.timeout,
    )

    if normalized_mode == "research" and not items:
        items = [ReadingItem(url=DEFAULT_RESEARCH_URL, title=DEFAULT_RESEARCH_TITLE, source="default")]

    focus_mode_result: dict[str, Any] | None = None
    if normalized_mode == "deep-read":
        op_token = wf_client.resolve_token(actor="human")
        if wf_client.config.dry_run or op_token:
            fm_resp = wf_client.call_rpc(
                "bubbles.set_focus_mode",
                {
                    "focusMode": "reading",
                    "reason": f"Deep-read session{f': {topic}' if topic else ''}",
                },
                actor="human",
                token_override=op_token,
            )
            if fm_resp.get("ok"):
                focus_mode_result = {
                    "applied": True,
                    "focusMode": "reading",
                }
            else:
                code = extract_error_code(fm_resp) or "PERMISSION_DENIED"
                msg = extract_error_message(fm_resp)
                focus_mode_result = {
                    "applied": False,
                    "focusMode": "reading",
                    "code": code,
                    "note": (
                        f"Could not switch Focus Mode via RPC ({code}: {msg}). "
                        "Provide an operator token (--operator-token or SOLOS_BUBBLES_OPERATOR_TOKEN) "
                        "or toggle Reading Focus in DC-1 Quick Settings."
                    ),
                }
                warnings.append(focus_mode_result["note"])
        else:
            note = (
                "Operator token unavailable; Focus Mode was not modified automatically. "
                "Set SOLOS_BUBBLES_OPERATOR_TOKEN (or pass --operator-token) or enable "
                "Reading Focus on DC-1 Quick Settings."
            )
            focus_mode_result = {
                "applied": False,
                "focusMode": "reading",
                "code": "OPERATOR_TOKEN_REQUIRED",
                "note": note,
            }
            warnings.append(note)

    reason_prefix = f"Session ({normalized_mode})"
    if topic:
        reason_prefix = f"{reason_prefix}: {topic}"

    staged_links, skipped_vetoed, link_errors = _stage_links(
        wf_client,
        items,
        reason=reason_prefix[:160],
    )
    errors.extend(link_errors)

    micro_tool_result: dict[str, Any] | None = None
    if normalized_mode == "research":
        tool_title = (f"Research: {topic}" if topic else "Research Scratchpad")[:64]
        tool_label = (f"Notes: {topic}" if topic else "Research Scratchpad")[:48]
        tool_body = (
            f"Topic: {topic}\nCapture key findings while reading."
            if topic
            else "Capture key findings while reading."
        )
        mt_params: dict[str, Any] = {
            "id": "session:research:scratchpad",
            "label": tool_label,
            "statusGlyph": "idle",
            "shortCaption": (topic[:96] if topic else "Research notes ready"),
            "presentation": "collapsed_dock",
            "autonomyTier": "silent_stage",
            "pinPolicy": "session_pinned",
            "microToolSpec": {
                "toolType": "scratchpad",
                "title": tool_title,
                "body": tool_body[:1024],
            },
            "reason": reason_prefix[:160],
        }
        mt_resp = wf_client.call_rpc("bubbles.open_micro_tool", mt_params)
        if mt_resp.get("ok"):
            micro_tool_result = {
                "staged": True,
                "toolType": "scratchpad",
                "bubbleId": extract_bubble_id(mt_resp, fallback=mt_params["id"]),
                "title": tool_title,
            }
        elif extract_error_code(mt_resp) == "DISMISSED_BY_USER":
            micro_tool_result = {"staged": False, "skippedVetoed": True, "toolType": "scratchpad"}
        else:
            err_code = extract_error_code(mt_resp) or "INTERNAL_ERROR"
            err_msg = extract_error_message(mt_resp)
            micro_tool_result = {"staged": False, "code": err_code, "message": err_msg}
            errors.append({"target": "research-scratchpad", "code": err_code, "message": err_msg})

    elif normalized_mode == "review":
        tool_title = (f"Review: {topic}" if topic else "Review Checklist")[:64]
        checklist_items = [
            {"id": f"rev-{idx}", "text": item_text, "checked": False}
            for idx, item_text in enumerate(REVIEW_CHECKLIST_ITEMS, start=1)
        ]
        mt_params = {
            "id": "session:review:checklist",
            "label": "Review Checklist",
            "statusGlyph": "idle",
            "shortCaption": f"{len(checklist_items)} checks pending",
            "presentation": "collapsed_dock",
            "autonomyTier": "silent_stage",
            "pinPolicy": "session_pinned",
            "microToolSpec": {
                "toolType": "checklist",
                "title": tool_title,
                "checklistItems": checklist_items,
            },
            "reason": reason_prefix[:160],
        }
        mt_resp = wf_client.call_rpc("bubbles.open_micro_tool", mt_params)
        if mt_resp.get("ok"):
            micro_tool_result = {
                "staged": True,
                "toolType": "checklist",
                "bubbleId": extract_bubble_id(mt_resp, fallback=mt_params["id"]),
                "title": tool_title,
                "items": list(REVIEW_CHECKLIST_ITEMS),
            }
        elif extract_error_code(mt_resp) == "DISMISSED_BY_USER":
            micro_tool_result = {"staged": False, "skippedVetoed": True, "toolType": "checklist"}
        else:
            err_code = extract_error_code(mt_resp) or "INTERNAL_ERROR"
            err_msg = extract_error_message(mt_resp)
            micro_tool_result = {"staged": False, "code": err_code, "message": err_msg}
            errors.append({"target": "review-checklist", "code": err_code, "message": err_msg})

    result: dict[str, Any] = {
        "ok": len(errors) == 0,
        "workflow": "session",
        "action": "start",
        "mode": normalized_mode,
        "topic": topic,
        "dryRun": wf_client.config.dry_run,
        "clearedCount": cleared_count,
        "focusMode": focus_mode_result,
        "duplicatesSkipped": duplicates_skipped,
        "stagedLinks": staged_links,
        "skippedVetoed": skipped_vetoed,
        "microTool": micro_tool_result,
        "warnings": warnings,
        "errors": errors,
    }
    if wf_client.config.dry_run:
        result["dryRunCalls"] = wf_client.dry_run_calls
    return result


def clear_session(
    wf_client: WorkflowClient,
    *,
    all_agents: bool = False,
    include_pinned: bool = False,
) -> dict[str, Any]:
    """Clears ephemeral AI-staged bubbles from the Sol:OS Bubble Rail."""
    params: dict[str, Any] = {
        "agentId": None if all_agents else wf_client.config.agent_id,
        "includePinned": include_pinned,
    }
    resp = wf_client.call_rpc("bubbles.clear_ai_staged", params)
    cleared_count = 0
    if isinstance(resp.get("result"), dict):
        cleared_count = int(resp["result"].get("clearedCount", 0))

    result: dict[str, Any] = {
        "ok": bool(resp.get("ok")),
        "workflow": "session",
        "action": "clear",
        "dryRun": wf_client.config.dry_run,
        "scope": "all_agents" if all_agents else wf_client.config.agent_id,
        "includePinned": include_pinned,
        "clearedCount": cleared_count,
        "error": resp.get("error") if not resp.get("ok") else None,
    }
    if wf_client.config.dry_run:
        result["dryRunCalls"] = wf_client.dry_run_calls
    return result
