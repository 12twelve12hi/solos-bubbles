"""
Turnkey Workflow #1: `morning-reading`

Extracts links from CLI args, Markdown/text reading lists, or RSS/Atom XML feeds
(local file or HTTP/HTTPS URL), deduplicates canonical URLs, quietly stages each
link as a Flynx-style Link Bubble (`readerMode=true`, `presentation="collapsed_dock"`,
`autonomyTier="silent_stage"`), skips `DISMISSED_BY_USER` vetoes gracefully without
failing or nagging, and optionally stages a monochrome Morning Reading Checklist.
"""

from __future__ import annotations

import re
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .transport import (
    WorkflowClient,
    extract_bubble_id,
    extract_error_code,
    extract_error_message,
)

TRACKING_QUERY_PREFIXES = ("utm_",)
TRACKING_QUERY_KEYS = frozenset({"fbclid", "gclid", "mc_cid", "mc_eid", "ref", "ref_src"})

_MD_LINK_RE = re.compile(r"\[([^\]]{1,200})\]\((https?://[^\s)]+)\)")
_BARE_URL_RE = re.compile(r"(https?://[^\s<>()\"'`]+)")
_FENCE_RE = re.compile(r"^\s*(```|~~~)")
_TRAILING_PUNCT = ".,;:!?)]}'\""


@dataclass
class ReadingItem:
    url: str
    title: str | None = None
    source: str = "cli"


def _strip_trailing_punct(url: str) -> str:
    cleaned = url.strip()
    while cleaned and cleaned[-1] in _TRAILING_PUNCT:
        # Preserve balanced closing paren in Wikipedia-style URLs like `foo_(bar)`
        if cleaned[-1] == ")" and cleaned.count("(") >= cleaned.count(")"):
            break
        cleaned = cleaned[:-1]
    return cleaned


def is_http_url(value: str) -> bool:
    parsed = urllib.parse.urlparse(value.strip())
    return parsed.scheme.lower() in ("http", "https") and bool(parsed.netloc)


def canonicalize_url(url: str) -> str:
    """Produces a normalized canonical key for URL deduplication."""
    raw = _strip_trailing_punct(url)
    parsed = urllib.parse.urlparse(raw)
    scheme = parsed.scheme.lower()
    host = (parsed.hostname or "").lower()
    port = parsed.port
    if (scheme == "http" and port == 80) or (scheme == "https" and port == 443):
        port = None
    netloc = f"{host}:{port}" if port else host

    path = parsed.path or ""
    if path != "/" and path.endswith("/"):
        path = path.rstrip("/")

    query_pairs = urllib.parse.parse_qsl(parsed.query, keep_blank_values=False)
    filtered_pairs = [
        (k, v)
        for (k, v) in query_pairs
        if not any(k.lower().startswith(p) for p in TRACKING_QUERY_PREFIXES)
        and k.lower() not in TRACKING_QUERY_KEYS
    ]
    filtered_pairs.sort()
    query = urllib.parse.urlencode(filtered_pairs)
    return urllib.parse.urlunparse((scheme, netloc, path, "", query, ""))


def derive_label(url: str, title: str | None = None, max_len: int = 48) -> str:
    if title and title.strip():
        clean = " ".join(title.strip().split())
        if len(clean) <= max_len:
            return clean
        return clean[: max_len - 1].rstrip() + "…"
    parsed = urllib.parse.urlparse(url)
    host = (parsed.hostname or "Article").lower()
    if host.startswith("www."):
        host = host[4:]
    return host[:max_len]


def extract_from_markdown(text: str, source: str = "markdown") -> list[ReadingItem]:
    """Extracts Markdown links `[Title](url)` and bare `http(s)://` URLs in document order."""
    items: list[ReadingItem] = []
    in_fence = False
    for raw_line in text.splitlines():
        if _FENCE_RE.match(raw_line):
            in_fence = not in_fence
            continue
        if in_fence:
            continue

        # Collect Markdown links with their spans so we don't double-match their URLs as bare links.
        spans: list[tuple[int, int, ReadingItem]] = []
        occupied: list[tuple[int, int]] = []
        for match in _MD_LINK_RE.finditer(raw_line):
            title = " ".join(match.group(1).strip().split())
            url = _strip_trailing_punct(match.group(2))
            if is_http_url(url):
                spans.append((match.start(), match.end(), ReadingItem(url=url, title=title or None, source=source)))
                occupied.append((match.start(), match.end()))

        for match in _BARE_URL_RE.finditer(raw_line):
            start, end = match.start(), match.end()
            if any(occ_start <= start < occ_end for occ_start, occ_end in occupied):
                continue
            url = _strip_trailing_punct(match.group(1))
            if is_http_url(url):
                spans.append((start, end, ReadingItem(url=url, title=None, source=source)))

        spans.sort(key=lambda entry: entry[0])
        for _, _, item in spans:
            items.append(item)
    return items


def extract_from_file(path: str | Path) -> list[ReadingItem]:
    file_path = Path(path)
    text = file_path.read_text(encoding="utf-8")
    return extract_from_markdown(text, source=str(file_path))


def _local_tag(tag: str) -> str:
    if "}" in tag:
        return tag.rsplit("}", 1)[1].lower()
    return tag.lower()


def _child_text(elem: ET.Element, target_tag: str) -> str | None:
    for child in elem:
        if _local_tag(child.tag) == target_tag:
            text = (child.text or "").strip()
            if text:
                return " ".join(text.split())
    return None


def parse_rss_or_atom_xml(xml_bytes: bytes, source: str = "rss") -> list[ReadingItem]:
    """Parses RSS 2.0, Atom, or RSS 1.0/RDF XML bytes into ReadingItem entries."""
    root = ET.fromstring(xml_bytes)
    items: list[ReadingItem] = []

    for elem in root.iter():
        tag = _local_tag(elem.tag)
        if tag == "item":
            title = _child_text(elem, "title")
            link = _child_text(elem, "link")
            if not link:
                # Fallback to Atom-style <link href="..."/> inside RSS item if present.
                for child in elem:
                    if _local_tag(child.tag) == "link" and child.attrib.get("href"):
                        link = child.attrib["href"].strip()
                        break
            if link and is_http_url(link):
                items.append(ReadingItem(url=_strip_trailing_punct(link), title=title, source=source))
        elif tag == "entry":
            title = _child_text(elem, "title")
            chosen_link: str | None = None
            fallback_link: str | None = None
            for child in elem:
                if _local_tag(child.tag) != "link":
                    continue
                href = (child.attrib.get("href") or child.text or "").strip()
                if not href or not is_http_url(href):
                    continue
                rel = (child.attrib.get("rel") or "alternate").strip().lower()
                if rel == "alternate" and chosen_link is None:
                    chosen_link = href
                elif fallback_link is None:
                    fallback_link = href
            link = chosen_link or fallback_link
            if link:
                items.append(ReadingItem(url=_strip_trailing_punct(link), title=title, source=source))
    return items


def extract_from_rss(source: str, *, timeout: float = 10.0) -> list[ReadingItem]:
    """Loads RSS/Atom XML from either a local file path or an http(s) feed URL."""
    stripped = source.strip()
    if is_http_url(stripped):
        req = urllib.request.Request(
            stripped,
            headers={"User-Agent": "SolOS-Bubbles-Workflow/1.0 (+https://daylightcomputer.com)"},
            method="GET",
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
        return parse_rss_or_atom_xml(raw, source=stripped)

    raw = Path(stripped).read_bytes()
    return parse_rss_or_atom_xml(raw, source=stripped)


def dedupe_reading_items(
    items: list[ReadingItem],
    *,
    limit: int | None = 5,
) -> tuple[list[ReadingItem], int]:
    """Deduplicates items by canonical URL while preserving order and applying `limit`."""
    seen: dict[str, ReadingItem] = {}
    ordered: list[ReadingItem] = []
    duplicates = 0

    for item in items:
        if not is_http_url(item.url):
            continue
        key = canonicalize_url(item.url)
        if key in seen:
            # Prefer filling in a missing title if a later duplicate carries one.
            if not seen[key].title and item.title:
                seen[key].title = item.title
            duplicates += 1
            continue
        copy = ReadingItem(url=_strip_trailing_punct(item.url), title=item.title, source=item.source)
        seen[key] = copy
        ordered.append(copy)

    if limit is not None and limit >= 0:
        ordered = ordered[:limit]
    return ordered, duplicates


def collect_reading_items(
    *,
    urls: list[str] | None = None,
    file_path: str | None = None,
    rss_source: str | None = None,
    limit: int = 5,
    fetch_timeout: float = 10.0,
) -> tuple[list[ReadingItem], int]:
    raw_items: list[ReadingItem] = []
    for raw_url in urls or []:
        cleaned = _strip_trailing_punct(raw_url)
        if is_http_url(cleaned):
            raw_items.append(ReadingItem(url=cleaned, title=None, source="cli"))
    if file_path:
        raw_items.extend(extract_from_file(file_path))
    if rss_source:
        raw_items.extend(extract_from_rss(rss_source, timeout=fetch_timeout))
    return dedupe_reading_items(raw_items, limit=limit)


def run_morning_reading(
    wf_client: WorkflowClient,
    *,
    urls: list[str] | None = None,
    file_path: str | None = None,
    rss_source: str | None = None,
    limit: int = 5,
    with_checklist: bool = False,
    anchor_edge: str | None = None,
) -> dict[str, Any]:
    """Executes the calm Morning Reading staging workflow."""
    selected, duplicates_skipped = collect_reading_items(
        urls=urls,
        file_path=file_path,
        rss_source=rss_source,
        limit=limit,
        fetch_timeout=wf_client.config.timeout,
    )

    staged: list[dict[str, Any]] = []
    skipped_vetoed: list[dict[str, Any]] = []
    errors: list[dict[str, Any]] = []

    for item in selected:
        label = derive_label(item.url, item.title)
        title = item.title[:160] if item.title else None
        params: dict[str, Any] = {
            "url": item.url,
            "readerMode": True,
            "label": label,
            "title": title,
            "presentation": "collapsed_dock",
            "autonomyTier": "silent_stage",
            "pinPolicy": "ephemeral",
            "anchorEdge": anchor_edge,
            "reason": "Morning Reading calm Flynx preload",
        }
        resp = wf_client.call_rpc("bubbles.open_link", params)
        if resp.get("ok"):
            staged.append(
                {
                    "bubbleId": extract_bubble_id(resp),
                    "url": item.url,
                    "title": item.title,
                    "label": label,
                    "source": item.source,
                }
            )
            continue

        code = extract_error_code(resp)
        msg = extract_error_message(resp)
        if code == "DISMISSED_BY_USER":
            skipped_vetoed.append(
                {
                    "url": item.url,
                    "title": item.title,
                    "code": code,
                    "message": msg,
                }
            )
        else:
            errors.append(
                {
                    "url": item.url,
                    "code": code or "INTERNAL_ERROR",
                    "message": msg,
                }
            )

    checklist_summary: dict[str, Any] | None = None
    if with_checklist and staged:
        checklist_items = [
            {
                "id": f"mr-{idx}",
                "text": derive_label(entry["url"], entry.get("title"), max_len=120),
                "checked": False,
            }
            for idx, entry in enumerate(staged[:12], start=1)
        ]
        cl_params: dict[str, Any] = {
            "id": "workflow:morning-reading:checklist",
            "label": "Morning Reading",
            "statusGlyph": "idle",
            "shortCaption": f"{len(checklist_items)} queued to read",
            "presentation": "collapsed_dock",
            "autonomyTier": "silent_stage",
            "pinPolicy": "ephemeral",
            "microToolSpec": {
                "toolType": "checklist",
                "title": "Morning Reading Checklist",
                "checklistItems": checklist_items,
            },
            "reason": "Morning Reading calm checklist",
        }
        cl_resp = wf_client.call_rpc("bubbles.open_micro_tool", cl_params)
        if cl_resp.get("ok"):
            checklist_summary = {
                "staged": True,
                "bubbleId": extract_bubble_id(cl_resp, fallback=cl_params["id"]),
                "itemCount": len(checklist_items),
            }
        elif extract_error_code(cl_resp) == "DISMISSED_BY_USER":
            checklist_summary = {
                "staged": False,
                "skippedVetoed": True,
                "code": "DISMISSED_BY_USER",
                "message": extract_error_message(cl_resp),
            }
        else:
            err_code = extract_error_code(cl_resp) or "INTERNAL_ERROR"
            err_msg = extract_error_message(cl_resp)
            checklist_summary = {
                "staged": False,
                "code": err_code,
                "message": err_msg,
            }
            errors.append({"target": "morning-reading-checklist", "code": err_code, "message": err_msg})

    result: dict[str, Any] = {
        "ok": len(errors) == 0,
        "workflow": "morning-reading",
        "dryRun": wf_client.config.dry_run,
        "candidateCount": len(selected),
        "duplicatesSkipped": duplicates_skipped,
        "staged": staged,
        "skippedVetoed": skipped_vetoed,
        "checklist": checklist_summary,
        "errors": errors,
    }
    if wf_client.config.dry_run:
        result["dryRunCalls"] = wf_client.dry_run_calls
    return result
