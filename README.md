# Sol:OS Bubbles — Calm, Human + AI-Controllable Multitasking for Daylight DC-1

[![Release: v0.2.0](https://img.shields.io/badge/Release-v0.2.0-000000?style=flat-square)](../../releases/tag/v0.2.0)
[![Platform: Android 13 (API 33)](https://img.shields.io/badge/Platform-Android%2013%20(min%2Ftarget%2033%2C%20compile%2036)-1A1A1A?style=flat-square)](./ARCHITECTURE.md)
[![Hardware: Daylight DC-1 LivePaper](https://img.shields.io/badge/Display-LivePaper%2060--120Hz%208--bit%20Grayscale-535353?style=flat-square)](./ARCHITECTURE.md)
[![Control Plane: Auth JSON-RPC 2.0 + SSE + MCP](https://img.shields.io/badge/AI%20Control-Bearer%20JSON--RPC%202.0%20%7C%20SSE%20%7C%20MCP-343434?style=flat-square)](./schema/bubbles-api.json)
[![Tests: 52 Passing](https://img.shields.io/badge/Tests-22%20JVM%20%2B%2016%20CLI%2FMCP%20%2B%2014%20Workflows-1A1A1A?style=flat-square)](#5-ai-control-plane-cli--mcp-usage--reproducible-setup)

A unified, calm multitasking, turnkey agent workflow, and Human-AI co-agency overlay for **Sol:OS on the Daylight Computer DC-1** — combining **Android 13 Freeform App Bubbles**, **Targeted Conversation Bubbles**, **Flynx-Style Link Bubbles** with background preloading and Monochrome Reader Mode, and **Wacom EMR Micro-Tools** under one pure-Kotlin state engine, one bezel-docked Monochrome Bubble Rail, and one authenticated, strict Human-Supremacy policy layer.

> **Built Natively for DC-1 LivePaper (Zero E-Ink / EPD Workarounds)**
> The Daylight DC-1 uses a custom **10.5" 4:3 Reflective / Transflective LivePaper LCD** (`1200×1600` physical, **`1184×1584` active logical viewport** with `+8px` bezel-ink inset), native **60–120Hz** fluid refresh, and **8-bit grayscale (256 discrete levels)** with a pure amber frontlight. This system runs on Android's standard GPU/Choreographer/VSYNC pipeline with silky `140–240ms` transitions and `<16ms` keyboard response — strictly **no** EPD waveforms, **no** `ACTION_REFRESH_SCREEN` flash hooks, and **no** artificial dismissal pauses.

---

## Table of Contents

1. [Live Video & GIF Demos (Inline Playback + MP4 Downloads)](#1-live-video--gif-demos-inline-playback--mp4-downloads)
2. [Complete 8-Photo Visual Walkthrough (`1184×1584`)](#2-complete-8-photo-visual-walkthrough-11841584)
3. [Turnkey Calm Agent Workflows (`workflows/`)](#3-turnkey-calm-agent-workflows-workflows)
4. [v0.2.0 — 4-Archetype Astra 6.3 High Audit & Hardening](#4-v020--4-archetype-astra-63-high-audit--hardening)
5. [AI Control Plane, CLI & MCP Usage + Reproducible Setup](#5-ai-control-plane-cli--mcp-usage--reproducible-setup)
6. [Architecture & Design Deep Dive](#6-architecture--design-deep-dive)

---

## 1. Live Video & GIF Demos (Inline Playback + MP4 Downloads)

All three `v0.2.0` walkthroughs below were recorded live on Android 13 (API 33) at exact Daylight DC-1 viewport geometry (`1184×1584 @ 270dpi`). Inline 32-color Bayer GIFs loop automatically directly in this README; click any matching MP4 link for crisp `592×792` 24fps H.264 playback or download (also attached to the [`v0.2.0` GitHub Release](../../releases/tag/v0.2.0)).

### Quick Index

| Demo | Inline GIF | High-Clarity Video | Duration | Focus |
| --- | --- | --- | --- | --- |
| **Demo 1** | [`01_human_and_freeform_bubbles.gif`](docs/media/01_human_and_freeform_bubbles.gif) | [Watch / Download MP4 (592×792 H.264, 229 KB)](docs/media/01_human_and_freeform_bubbles.mp4) | `14.7s` | Refactored Live-Bubbles-First Workspace, `76dp` rail clearance, `+1` overflow & `CLR AI`, live Android 13 Freeform App Bubble (`Files`), and Focus Preset auto-tuck into the `12×64dp` bezel tab |
| **Demo 2** | [`02_flynx_link_and_microtool_flow.gif`](docs/media/02_flynx_link_and_microtool_flow.gif) | [Watch / Download MP4 (592×792 H.264, 358 KB)](docs/media/02_flynx_link_and_microtool_flow.mp4) | `22.8s` | Transparent Flynx capture (`LinkInterceptActivity` `<16ms`), `17sp`/`26sp` Monochrome Reader Floating → 4:3 Side Sheet, Wacom EMR Scratchpad ink & `v0.2.0` Agent Monitor |
| **Demo 3** | [`03_ai_coagency_and_veto_guardrails.gif`](docs/media/03_ai_coagency_and_veto_guardrails.gif) | [Watch / Download MP4 (592×792 H.264, 184 KB)](docs/media/03_ai_coagency_and_veto_guardrails.mp4) | `19.8s` | Bearer-authenticated `cli/sol-bubble`, Tier-1 Silent Stage, Focus Mode Human-Supremacy Downgrade, Dismissal Veto Lock (`DISMISSED_BY_USER`), Co-Agency & `Activity → Guarded` Log |

---

### Demo 1 — Human Ergonomics, Monochrome Bubble Rail & Live Android 13 Freeform App Bubbles

| Live Inline Preview (GIF) | Step-by-Step Walkthrough |
| --- | --- |
| ![Demo 1: Human Ergonomics, Monochrome Bubble Rail and Android 13 Freeform App Bubbles](docs/media/01_human_and_freeform_bubbles.gif)<br>[**Watch / Download MP4 (592×792 H.264, 229 KB)**](docs/media/01_human_and_freeform_bubbles.mp4) | **1. Live Bubbles First & `76dp` Rail Clearance:** The Console opens straight to live bubbles with animated `76dp` clearance along the active bezel edge so cards and buttons never collide with the Monochrome Bubble Rail (`EN`, `FI`, `A`, Scratchpad, `DA`, `+1` overflow, `CLR AI 4`).<br><br>**2. Clean `Add` Tab & Shared Presets:** Switching to **Add** displays the URL reader queue, shared `WorkspacePresetCatalog` presets (`Research`, `Review`, `Focus`), and native monochrome Micro-Tools with zero overlap.<br><br>**3. Live Android 13 Freeform App Bubble (`Files`):** Expanding `Files` highlights `FI` in inverted `--os-900` ink on the rail while launching a real bounded `WINDOWING_MODE_FREEFORM = 5` window.<br><br>**4. Focus Preset & `12×64dp` Bezel Auto-Tuck:** Applying **Focus** enables Reading Focus, clears ephemeral AI bubbles, and tucks the rail into a crisp `12×64dp` resting bezel tab with an inward `<` chevron and count badge. |

---

### Demo 2 — Flynx-Style Link Bubbles (`LinkInterceptActivity` → Reader Mode → 4:3 Side Sheet) & Wacom Micro-Tools

| Live Inline Preview (GIF) | Step-by-Step Walkthrough |
| --- | --- |
| ![Demo 2: Flynx-Style Link Bubbles and Wacom EMR Micro-Tools](docs/media/02_flynx_link_and_microtool_flow.gif)<br>[**Watch / Download MP4 (592×792 H.264, 358 KB)**](docs/media/02_flynx_link_and_microtool_flow.mp4) | **1. Zero-Interruption Flynx Link Capture:** Firing `ACTION_VIEW` into the transparent `LinkInterceptActivity` queues the URL into `collapsed_dock` and exits in `<16ms`, while `LinkPreloadPool` preloads, extracts structured `ReaderBlock`s (`HEADING`/`PARAGRAPH`/`QUOTE`/`CODE`/`LIST_ITEM`), and hibernates the WebView.<br><br>**2. Book-Quality Monochrome Reader (`17sp`/`26sp`):** Expanding `EN` opens the refactored `56dp`-header Floating Card (`-` / `⋯` / `×` with `≥48dp` touch targets, zero clipped titles) and transitions smoothly into a 4:3 **Side Sheet**.<br><br>**3. Wacom EMR Scratchpad & Live Ink:** Opening `scratchpad` renders an O(1) bitmap-backed dot-grid canvas with `pointerId`-isolated strokes, palm-grace rejection, Ink/Text switching, reversible Clear Undo, and app-private `"Saved on device"` local persistence.<br><br>**4. Agent Progress Monitor:** Opens the monochrome `v0.2.0 Verification` Agent Monitor (`Approve` / `Pause` / `Dismiss`) cleanly over the workspace. |

---

### Demo 3 — Authenticated AI Control Plane, Human-Supremacy Focus Downgrade & Dismissal Veto Guardrails

| Live Inline Preview (GIF) | Step-by-Step Walkthrough |
| --- | --- |
| ![Demo 3: AI Co-Agency, Focus Mode Downgrade and Dismissal Veto Guardrails](docs/media/03_ai_coagency_and_veto_guardrails.gif)<br>[**Watch / Download MP4 (592×792 H.264, 184 KB)**](docs/media/03_ai_coagency_and_veto_guardrails.mp4) | **1. Authenticated AI Tier-1 Silent Stage:** Host-side `cli/sol-bubble` (automatically authenticating with `files/controlplane_token` over loopback `127.0.0.1:8765`) quietly stages `Alice (Design)` and a Link Bubble with `✦` AI badges and zero focus theft.<br><br>**2. Focus Mode Human-Supremacy Downgrade:** With Focus Mode set to `Reading`, `claude-agent` (`full_control`) requests `active_present` to expand a floating card. `AutonomyGatekeeper` intercepts and downgrades it to `silent_stage` + `collapsed_dock` (`DOWNGRADED_TO_SILENT_STAGE`).<br><br>**3. Human Dismissal Veto Lock (`DISMISSED_BY_USER`):** After the human dismisses the AI-staged Link Bubble, a follow-up AI call with `?utm_campaign=nag` is rejected outright with `DISMISSED_BY_USER` and a 30-minute cooldown.<br><br>**4. Co-Agency & `Activity → Guarded` Inspection:** Switching to **Co-Agency** and **Activity (`✓ Guarded (2)`)** reveals crisp human-first explanations alongside `× DENIED` and `↓ DOWNGRADED` badges. |

---

## 2. Complete 8-Photo Visual Walkthrough (`1184×1584`)

Every screenshot below is an uncropped `1184×1584` (`270dpi`, DC-1 active viewport) `v0.2.0` capture calibrated to the official Sol:OS grayscale hierarchy — WCAG AA+ ink contrast (`--os-400` `#535353` ≥7:1 for secondary text), zero reliance on color, zero Gaussian blurs, crisp `1–2dp` borders, and zero rail overlap.

### 2.1 Live-Bubbles-First Workspace & Book-Quality Monochrome Reader

| 1. Companion Console & Right-Bezel Monochrome Rail | 2. Floating Flynx Link Reader Card (`17sp`/`26sp`) |
| --- | --- |
| ![01 Companion Console and Monochrome Bubble Rail](docs/screenshots/01_console_workspace.png) | ![02 Floating Flynx Link Reader Card](docs/screenshots/02_link_reader_floating.png) |
| **Live Bubbles First + `76dp` Clearance:** Opens straight to active & saved bubbles (`Saved for later (6)`) with Focus Mode toggles (`Off`, `Reading`, `Writing`, `Do not disturb`) and collapsible Diagnostics. The expanded right-bezel rail displays geometric kind glyphs (`EN`, `FI`, `A`, Scratchpad, `DA`), dashed `+1` overflow pill, `✦` AI badges, and `CLR AI 4` without overlapping any card or button. | **Structured Monochrome Reader Mode:** Expanding `Transflective liquid-crystal display` renders `17sp`/`26sp` serif typography with clear heading hierarchy (`Contents`, `Technology`), a `56dp` header (`-`, `⋯` overflow menu, `×` — zero clipped titles), a `✦ Suggested by research-assistant` banner with one-tap **`Undo`**, and collision-disambiguated rail monograms (`E1`, `E2`). |

---

### 2.2 Wacom EMR Scratchpad & Guarded Activity Log (Auto-Tucked `12×64dp` Bezel Tab)

| 3. Wacom EMR Scratchpad Micro-Tool (4:3 Side Sheet) | 4. Guarded Activity Log + Auto-Tucked `12×64dp` Tab |
| --- | --- |
| ![03 Wacom EMR Scratchpad Micro-Tool Side Sheet](docs/screenshots/03_micro_tool_side_sheet.png) | ![04 Co-Agency Audit Log showing Guarded outcomes](docs/screenshots/04_coagency_audit_log.png) |
| **Zero-Activity-Cost Wacom EMR Canvas:** Renders `Research Scratchpad` docked as a 4:3 Side Sheet with crisp dot-grid paper, live O(1)-cached monochrome ink strokes, `Ink`/`Text` switcher, `Undo`/`Clear`, and an honest **`Saved on device`** local privacy footer (stored strictly in app-private `LocalScratchpadStore`, completely hidden from `AgentWorkspaceView`). | **Verifiable Human Supremacy & Resting Bezel Tab:** `Activity` filtered to **`✓ Guarded (2)`** scans all 256 retained ring-buffer entries and surfaces `Kept in the background` (`↓ DOWNGRADED`, `claude-agent` during Reading focus) and `Blocked by your settings` (`× DENIED`, `research-assistant` human veto). On the right bezel, the auto-tucked **`12×64dp` resting tab** (`<`, `6`, `•`) frees the entire Console width. |

---

### 2.3 Live Android 13 Freeform App Bubble & Unified `Add` Surface

| 5. Live Android 13 Freeform App Bubble (`Files`) | 6. `Add` Tab: Link Queue, Shared Presets & Tools |
| --- | --- |
| ![05 Live Android 13 Freeform App Bubble](docs/screenshots/05_freeform_app_bubble.png) | ![06 Add Tab and Workspace Presets](docs/screenshots/06_launch_and_presets.png) |
| **Bounded Freeform Window (`WINDOWING_MODE_FREEFORM = 5`):** Shows `Files` (`com.google.android.documentsui`) launched in explicit screen bounds over the Console via the privileged Android 13 bridge while `FI` highlights in inverted `--os-900` ink on the rail. Without root/shell privilege, `FreeformTaskLauncher` honestly reports `FULLSCREEN_LAUNCHED` rather than overclaiming freeform bounds. | **Unified Creation Surface (`76dp` Clearance):** Lets humans queue any URL as a Flynx Link Bubble (`✓ Reader mode: On` + `Save link bubble`), apply transactional presets from `WorkspacePresetCatalog` (`Research`, `Review`, `Focus`), or open native Monochrome Micro-Tools (`Scratchpad`, `Quick Capture`, `Review Checklist`, `Focus Timer`, `Agent Monitor`). |

---

### 2.4 Co-Agency Governance Controls & 4:3 Side-Sheet Reading

| 7. Co-Agency Guardrails & Per-Agent Permissions | 8. Flynx Link Reader in 4:3 Side Sheet Mode |
| --- | --- |
| ![07 Co-Agency Controls and Agent Permissions](docs/screenshots/07_coagency_controls.png) | ![08 Flynx Link Reader Card in 4:3 Side Sheet Mode](docs/screenshots/08_link_side_sheet.png) |
| **Calm Human-First Governance:** Persists the global default AI behavior (`✓ Save for later`, `Show indicator`, `Open on screen`), **Strict Privacy (Metadata Only)** (`✓ Strict On` — immediately scrubs private notes & message previews from AI snapshots), and per-agent scopes (`View only`, `Can add items`, `Full control`, plus `max` quotas). | **4:3 Side-by-Side Research Geometry:** Snaps any Reader Card to a crisp 4:3 Side Sheet (`~48%` width) alongside the foreground workspace and docked rail — preserving scroll position and mounted `WebView` across live state updates. |

---

## 3. Turnkey Calm Agent Workflows (`workflows/`)

Ready-to-run, zero-dependency (Python 3.9+ stdlib + [`cli/sol_bubbles_client.py`](cli/sol_bubbles_client.py)) automation workflows and drop-in integrations for **Claude Code**, **Claude Desktop**, **Codex CLI**, and **Antigravity**. See [`workflows/README.md`](workflows/README.md) for full documentation.

### 3.1 Four Turnkey Workflows (`workflows/sol-workflow`)

```bash
# 1. morning-reading — Extract URLs from CLI, Markdown, or RSS/Atom XML, deduplicate,
#    stage quietly as Flynx Link Bubbles (skipping DISMISSED_BY_USER vetoes), + optional checklist
./workflows/sol-workflow morning-reading \
  --file workflows/presets/morning_reading_sample.md --limit 5 --with-checklist --auto-forward

# 2. agent-watch — Wrap ANY build, test runner, or coding agent in a veto-aware Agent Progress bubble
#    (streams throttled milestones; backs off immediately if human dismisses over SSE; nudges on done/needs_human)
./workflows/sol-workflow agent-watch --title "Gradle Test" --auto-forward -- ./gradlew :core-state:test

# 3. session — One-command calm workspace orchestrator (research | deep-read | review | clear)
./workflows/sol-workflow session start research --topic "LivePaper Optics" --url https://daylightcomputer.com/product
./workflows/sol-workflow session start review --topic "PR #42" --url https://github.com/12twelve12hi/solos-bubbles/pull/42
./workflows/sol-workflow session start deep-read --file workflows/presets/morning_reading_sample.md
./workflows/sol-workflow session clear

# 4. companion-daemon — Reactive SSE listener with Last-Event-ID reconnect resilience tracking
#    live focusMode / nudgesPaused / vetoes in ~/.solos-bubbles/companion_state.json + optional shell hook
./workflows/sol-workflow companion-daemon --auto-forward \
  --on-event-cmd 'echo "[DC-1] $SOLOS_EVENT_TYPE focus=$SOLOS_FOCUS_MODE paused=$SOLOS_NUDGES_PAUSED"'
```

All four workflows support `--dry-run` for offline payload previews, automatic ADB bearer-token resolution, and `--auto-forward`.

### 3.2 Drop-In AI Assistant Integrations

- **MCP Server Configs ([`workflows/integrations/mcp_configs.json`](workflows/integrations/mcp_configs.json)):** Ready-to-paste JSON configs for **Claude Code** (`.mcp.json`), **Claude Desktop**, **Codex CLI** (`~/.codex/config.toml` TOML block in [`workflows/README.md`](workflows/README.md)), and **Antigravity**.
- **Portable Calm Co-Agency Skill ([`workflows/integrations/SOLOS_BUBBLES_SKILL.md`](workflows/integrations/SOLOS_BUBBLES_SKILL.md)):** Drop-in skill prompt teaching any coding/research agent to check `get_workspace` first, default to `silent_stage`, respect `DISMISSED_BY_USER`, use Flynx `open_link` for references, and keep DC-1 LivePaper calm.

---

## 4. v0.2.0 — 4-Archetype Astra 6.3 High Audit & Hardening

Following a full 4-archetype security, architecture, Android 13 platform, and DC-1 LivePaper UX audit, `v0.2.0` hardens every layer of the stack:

- **Control Plane Security & Principal Binding (`ControlPlaneAuthManager`, `LocalHttpControlServer`, `AdbBroadcastReceiver`):**
  - Cryptographically random 32-byte hex tokens provisioned in app-private `0600` storage (`files/controlplane_token` for AI agents, `files/operator_token` for human/operator control, plus optional per-agent tokens) verified in constant time (`MessageDigest.isEqual`).
  - Mandatory `Authorization: Bearer` on all `/v1/...` and `/rpc` endpoints (`401`), minimal unauthenticated `GET /health` (`{ok, status, service, port, authRequired: true}`), strict `Host` validation (`403`), browser `Origin`/`Sec-Fetch-Site`/`OPTIONS` rejection (`403`), AI-to-human `X-Actor`/`caller.actor` spoofing block (`403`), `Content-Type: application/json` enforcement (`415`), 256 KB body cap (`413`), and bounded HTTP executor.
  - `AdbBroadcastReceiver` protected with `android:permission="android.permission.DUMP"`, runs non-blocking via `goAsync()`, accepts base64 JSON payloads (`--es payload_b64`), and writes responses exclusively to app-private `files/rpc_responses/<id>.json` (`0600`, zero external storage).
- **Durable Single-Engine State, Strict Privacy & Atomic Presets (`:core-state`, `WorkspaceRepository`):**
  - Single application-scoped `BubbleStateEngine` in `WorkspaceRepository` backed by atomic `files/workspace_state.json` (`.tmp` + `fsync` + rename, `0600`) with `START_STICKY` rehydration and zero Console/Service engine split.
  - Atomic `@Synchronized` `EnvironmentState`, centralized `AutonomyGatekeeper.evaluateOperation(...)` across every mutation, transactional `PresetApplyMode.ATOMIC` presets from shared `WorkspacePresetCatalog`, unified `computeRailLayout(snapshot, 5)`, and schema-conformance tests (`22/22` JVM tests).
  - Strict `AgentWorkspaceView` strips Scratchpad/QuickCapture bodies and Conversation captions for AI callers; toggling Strict Privacy immediately scrubs cached notification previews; human scratchpad notes live exclusively in app-private `LocalScratchpadStore`.
- **Android 13 Platform & WebView Resilience (`bridge/`):**
  - `LinkPreloadPool` handles `onRenderProcessGone()` on every pooled WebView (no process crash on renderer death), uses a single generation-safe scheduler with `25s`/`6s` load/extract deadlines, 4 MB LRU `ExtractedArticle` cache with structured `ReaderBlock`s, and safe `MATCH_ALL` `openInExternalBrowser()` excluding self.
  - `FreeformTaskLauncher` reports truthful `LaunchStatus` (`FREEFORM_CONFIRMED`, `FREEFORM_REQUESTED_UNVERIFIED`, `NON_RESIZABLE_FALLBACK_FULLSCREEN`, `FULLSCREEN_LAUNCHED`, `FAILED`) via pre/post `dumpsys activity containers` diffing; `ConversationTargetResolver` performs genuine 3-tier fallthrough; `BridgeShellExecutor` bounds output and guarantees FD/process cleanup.
- **Sol:OS Monochrome UI & Wacom EMR Ergonomics (`ui/`):**
  - Animated `76dp` rail clearance on active edge (zero Console overlap), Live Bubbles First Workspace, persisted High Contrast & Default Autonomy, WCAG AA+ `--os-400` `#535353` contrast, keyed non-destructive updates preserving `ScrollView.scrollY`/`WebView`/`EditText`/ink canvas, `12×64dp` resting bezel tab with chevron, `+N` overflow badge + collision-disambiguated monograms, `17sp`/`26sp` Reader typography + `56dp` header with `⋯` overflow menu, and Wacom `pointerId` + O(1) bitmap-backed ink canvas with 350ms palm-grace timer.
- **Shared Python Client & Turnkey Workflows (`cli/sol_bubbles_client.py`, `workflows/`):**
  - Unified authenticated HTTP/SSE + ADB base64 client shared across `cli/sol-bubble`, `mcp/sol_bubbles_mcp.py`, and `workflows/sol-workflow`, with honest `DELIVERY_UNCONFIRMED` ADB timeout reporting, `Last-Event-ID` SSE replay, and `setup_dc1_adb.sh` preflight + `--restore` rollback snapshots.

---

## 5. AI Control Plane, CLI & MCP Usage + Reproducible Setup

The control plane binds strictly to loopback (`127.0.0.1:8765`, never `0.0.0.0`) with **mandatory Bearer authentication** (`files/controlplane_token` for AI agents, `files/operator_token` for human/operator actions), Server-Sent Events (`GET /v1/events` with atomic `Last-Event-ID` replay), and a `DUMP`-gated offline ADB broadcast fallback (`com.daylight.solos.bubbles.ACTION_RPC`).

`cli/sol_bubbles_client.py` automatically resolves the appropriate token from `--token` / `SOLOS_BUBBLES_TOKEN` / `SOLOS_BUBBLES_OPERATOR_TOKEN` or via `adb shell run-as com.daylight.solos.bubbles cat files/{controlplane_token,operator_token}`.

### 5.1 `cli/sol-bubble` Examples

```bash
# 1. Inspect privacy-filtered workspace snapshot and available targets
./cli/sol-bubble workspace
./cli/sol-bubble targets --query Files

# 2. Human opens an Android App Bubble in floating freeform mode (auto-uses operator_token)
./cli/sol-bubble --actor human open-app com.google.android.documentsui \
  --label "Files" --presentation expanded_floating --pin-policy session_pinned

# 3. AI quietly stages a targeted Conversation Bubble (Tier 1 Silent Stage; auto-uses controlplane_token)
./cli/sol-bubble --actor ai --agent-id inbox-triage open-conversation org.telegram.messenger \
  --contact-name "Alice (Design)" --conversation-key "org.telegram.messenger:alice-42" \
  --autonomy-tier silent_stage --reason "Alice replied about LivePaper typography"

# 4. Stage a Flynx-style Link Bubble (Monochrome Reader Mode by default)
./cli/sol-bubble --actor ai --agent-id research-assistant open-link \
  "https://en.wikipedia.org/wiki/Transflective_liquid-crystal_display" \
  --anchor-edge right --autonomy-tier silent_stage --reason "Background DC-1 reference"

# 5. Stage an ephemeral Micro-Tool / Agent Progress Bubble and update status
./cli/sol-bubble --actor ai --agent-id claude-agent open-micro-tool agent_progress \
  --label "Build" --title "Gradle Verification" --body "Running :core-state:test" --progress 0.65
./cli/sol-bubble update-status <bubbleId> running --caption "22/22 tests"

# 6. Transition presentation, dismiss (recording user veto), clear AI bubbles, or apply preset
./cli/sol-bubble --actor human set-presentation <bubbleId> expanded_side_sheet
./cli/sol-bubble --actor human dismiss <bubbleId> --record-user-veto
./cli/sol-bubble --actor human clear-ai
./cli/sol-bubble --actor human preset Research

# 7. Inspect Audit Log, toggle Focus Mode, update Agent Permissions, or stream live SSE events
./cli/sol-bubble --actor human audit --limit 25
./cli/sol-bubble --actor human set-focus reading
./cli/sol-bubble --actor human set-permission research-assistant stage_only
./cli/sol-bubble events
```

### 5.2 MCP Server Configuration (`mcp/sol_bubbles_mcp.py`)

Exposes 12 standard MCP tools (`bubbles.get_workspace`, `bubbles.list_available_targets`, `bubbles.open_app`, `bubbles.open_conversation`, `bubbles.open_link`, `bubbles.open_micro_tool`, `bubbles.set_presentation`, `bubbles.update_status`, `bubbles.dismiss`, `bubbles.clear_ai_staged`, `bubbles.apply_workspace_preset`, `bubbles.get_audit_log`). See [`mcp/README.md`](./mcp/README.md) and [`workflows/integrations/mcp_configs.json`](./workflows/integrations/mcp_configs.json) for Claude Code, Claude Desktop, Codex CLI, and Antigravity configs.

```json
{
  "mcpServers": {
    "solos-bubbles": {
      "command": "python3",
      "args": ["mcp/sol_bubbles_mcp.py"],
      "env": {
        "SOLOS_BUBBLES_URL": "http://127.0.0.1:8765/v1/rpc",
        "SOLOS_BUBBLES_AGENT_ID": "claude-agent",
        "SOLOS_BUBBLES_AUTO_ADB_FORWARD": "1"
      }
    }
  }
}
```

### 5.3 Reproducible Build, Tests & ADB Provisioning

Requires **JDK 17**, **Android SDK (`compileSdk = 36`, `minSdk = 33`, `targetSdk = 33`)**, **Python 3.9+**, and `adb`:

```bash
# 1. Run pure-JVM state-engine, co-agency & schema conformance tests (22/22) and build debug APK
./gradlew :core-state:test :app:assembleDebug --no-daemon

# 2. Run Python CLI, HTTP/SSE security, ADB broadcast, and MCP stdio tests (16/16)
python3 -m unittest -v cli/test_cli_and_mcp.py

# 3. Run Turnkey Agent Workflows tests (14/14)
python3 -m unittest -v workflows/test_workflows.py

# 4. Provision a Daylight DC-1 (or Android 13 DC-1-geometry AVD) via ADB:
#    runs preflight checks, saves rollback snapshot (--restore supported), installs APK,
#    enables freeform flags, grants permissions non-destructively, forwards tcp:8765,
#    starts BubblesControlPlaneService, and verifies /health + bearer token files
./scripts/setup_dc1_adb.sh
# (Optional: target a specific device with `-s <adb-serial>` or revert via `--restore`)

# 5. Run live HTTP security guardrails (S1-S6) + 5-scenario E2E verification (or preview with --dry-run)
./scripts/demo_e2e.sh
./scripts/demo_e2e.sh --dry-run
```

### 5.4 Verification Scope & Hardware Note

- **Automated Host Verification (`52/52` Passing):** `:core-state:test` (**22/22** JVM tests across 6 suites including `HardenedCoreInvariantsTest` and `SchemaContractConformanceTest`), `cli/test_cli_and_mcp.py` (**16/16** HTTP security, auth, SSE replay, ADB base64, and MCP resilience tests), and `workflows/test_workflows.py` (**14/14** workflow & SSE daemon tests) all pass cleanly under Python 3.9.6 and JDK 17.
- **Live Android 13 DC-1 Geometry Verification:** `./scripts/setup_dc1_adb.sh`, `./scripts/demo_e2e.sh` (all 6 HTTP security guardrails `S1–S6` + all 5 E2E scenarios), app-private `files/workspace_state.json` persistence, zero-crash `adb logcat` verification, all 8 refreshed `1184×1584` screenshots, and all 3 H.264 MP4 + 3 inline GIF walkthroughs were executed and visually verified live on **`conjure-dc1` (Android 13 / API 33, `1184×1584 @ 270dpi`)**.
- **Physical DC-1 Hardware Readiness:** Physical DC-1 units (`vext_jagar`) were unplugged during capture; every Android 13 API binding was audited against the pulled DC-1 `MtkSystemUI.apk` (API 33) with honest unprivileged vs. privileged (`su 0`/ADB) capability detection documented in [`ARCHITECTURE.md`](./ARCHITECTURE.md). `./scripts/setup_dc1_adb.sh` + the prebuilt `solos-bubbles-v0.2.0-debug.apk` (attached to Release [`v0.2.0`](../../releases/tag/v0.2.0)) provide a one-command deployment and rollback flow onto stock or rooted (`su 0`) Daylight DC-1 tablets.

---

## 6. Architecture & Design Deep Dive

Full architectural rationale, Android 13 capability matrix, and DC-1 failure-mode mitigations live in [`ARCHITECTURE.md`](./ARCHITECTURE.md). The formal Draft 2020-12 contract lives in [`schema/bubbles-api.json`](./schema/bubbles-api.json).

### 6.1 System Architecture Diagram

```mermaid
flowchart LR
    subgraph External["AI Agents, Workflows & Host Tooling"]
        WF["Turnkey Workflows\n(workflows/sol-workflow)"]
        MCP["MCP Server\n(mcp/sol_bubbles_mcp.py)"]
        CLI["Python CLI\n(cli/sol-bubble)"]
        CLIENT["Shared Auth Client\n(cli/sol_bubbles_client.py)"]
        ADB["ADB Broadcast\n(DUMP-gated ACTION_RPC)"]
    end

    subgraph ControlPlane["DC-1 Loopback Control Plane (:app)"]
        AUTH["ControlPlaneAuthManager\n(Bearer + Operator Tokens)"]
        HTTP["LocalHttpControlServer\n(127.0.0.1:8765 /v1/rpc)"]
        SSE["WorkspaceEventBus\n(GET /v1/events Last-Event-ID)"]
        BR["AdbBroadcastReceiver\n(Async + Base64 + 0600 Resp)"]
        REPO["WorkspaceRepository\n(Single Engine + workspace_state.json)"]
    end

    subgraph Core["Pure-Kotlin State Engine (:core-state)"]
        RPC["RpcDispatcher\n(15 bubbles.* methods)"]
        GATE["AutonomyGatekeeper\n(3-Tier + Focus + Veto + Principal)"]
        ENG["BubbleStateEngine\n(5 Docked + Overflow + 2 Active)"]
        AUD["AuditRingBuffer\n(256 Entries)"]
    end

    subgraph Bridge["Android 13 Bridge & LivePaper UI (:app)"]
        RAIL["Monochrome Bubble Rail\n(Wacom Hover Peek + 12x64dp Tab)"]
        FF["FreeformTaskLauncher\n(Truthful LaunchStatus + WM=5)"]
        CONV["NotificationListener &\nConversationTargetResolver"]
        FLYNX["LinkInterceptActivity +\nLinkPreloadPool (RenderGone-Safe)"]
        MICRO["Native MicroToolOverlay\n(Wacom EMR Bitmap Ink + LocalStore)"]
    end

    WF --> CLIENT
    MCP --> CLIENT
    CLI --> CLIENT
    CLIENT -->|Bearer HTTP JSON-RPC| HTTP
    CLIENT -->|Bearer SSE Stream| SSE
    CLIENT -.->|Base64 ADB Fallback| ADB
    ADB --> BR

    HTTP --> AUTH --> RPC
    BR --> AUTH
    RPC --> REPO --> GATE --> ENG
    GATE --> AUD
    ENG --> SSE

    ENG --> RAIL
    ENG --> FF
    ENG --> CONV
    ENG --> FLYNX
    ENG --> MICRO
```

### 6.2 Repository Structure

```text
solos-bubbles/
├── ARCHITECTURE.md                  # Path B decision, Android 13 capability matrix, failure modes, state machine
├── schema/
│   └── bubbles-api.json             # Formal JSON Schema Draft 2020-12 (State, 15 RPCs, Events, Audit, Presets)
├── core-state/                      # Pure Kotlin/JVM engine (22/22 host tests, zero Android dependencies)
│   └── src/main/kotlin/com/daylight/solos/bubbles/core/
│       ├── model/                   # BubbleModels, PersistedWorkspaceState, RailLayout, WorkspacePresetCatalog
│       ├── engine/BubbleStateEngine.kt
│       ├── policy/AutonomyGatekeeper.kt
│       ├── audit/AuditRingBuffer.kt
│       └── rpc/                     # ControlPlaneProtocol, RpcDispatcher
├── app/                             # Android 13 DC-1 APK module (min/target 33, compile 36)
│   └── src/main/kotlin/com/daylight/solos/bubbles/
│       ├── ui/                      # SolPalette, BubbleRailOverlay, HoverPeekTooltip, LinkReaderCard, MicroToolCard, BubblesSettingsActivity
│       ├── bridge/                  # BridgeShellExecutor, FreeformTaskLauncher, BubbleNotificationListenerService, ConversationTargetResolver, WorkspaceAccessibilityService, LinkInterceptActivity, LinkPreloadPool, BubblesQuickSettingsTileService
│       └── controlplane/            # ControlPlaneAuthManager, WorkspaceRepository, BubblesRuntime, BubblesControlPlaneService, LocalHttpControlServer, WorkspaceEventBus, AdbBroadcastReceiver
├── cli/
│   ├── sol_bubbles_client.py        # Shared authenticated HTTP/SSE + ADB base64 Python 3 client
│   ├── sol-bubble                   # Zero-dependency Python 3 CLI
│   └── test_cli_and_mcp.py          # 16/16 automated CLI, security, HTTP/SSE, ADB, and MCP tests
├── mcp/
│   ├── sol_bubbles_mcp.py           # Zero-dependency Python 3 MCP stdio JSON-RPC 2.0 server (12 tools)
│   └── README.md                    # MCP bridge setup & environment variable reference
├── workflows/
│   ├── sol-workflow                 # Turnkey calm workflows CLI (morning-reading, agent-watch, session, companion-daemon)
│   ├── sol_workflows/               # Modular Python 3.9+ workflow library
│   ├── presets/                     # Sample reading list (morning_reading_sample.md)
│   ├── integrations/                # mcp_configs.json (Claude/Codex/Antigravity) & SOLOS_BUBBLES_SKILL.md
│   ├── test_workflows.py            # 14/14 automated workflow & SSE daemon tests
│   └── README.md                    # 1-liner recipes & drop-in assistant setup
├── scripts/
│   ├── setup_dc1_adb.sh             # Preflight, rollback snapshot (--restore), APK install, permissions & health/token check
│   └── demo_e2e.sh                  # Live 6-guardrail HTTP security (S1-S6) + 5-scenario E2E verification script
└── docs/
    ├── screenshots/                 # 8 full-resolution 1184×1584 DC-1 walkthrough PNGs
    └── media/                       # 3 H.264 MP4 walkthrough videos + 3 inline GitHub GIFs
```
