# Sol:OS Bubbles — Calm, Human + AI-Controllable Multitasking for Daylight DC-1

[![Platform: Android 13 (API 33)](https://img.shields.io/badge/Platform-Android%2013%20(API%2033)-1A1A1A?style=flat-square)](./ARCHITECTURE.md)
[![Hardware: Daylight DC-1 LivePaper](https://img.shields.io/badge/Display-LivePaper%2060--120Hz%208--bit%20Grayscale-535353?style=flat-square)](./ARCHITECTURE.md)
[![Stack: Kotlin + Python 3](https://img.shields.io/badge/Stack-Kotlin%20%7C%20Compose%20%7C%20Python%203-1A1A1A?style=flat-square)](./core-state)
[![Control Plane: JSON-RPC 2.0 + MCP](https://img.shields.io/badge/AI%20Control-JSON--RPC%202.0%20%7C%20SSE%20%7C%20MCP-343434?style=flat-square)](./schema/bubbles-api.json)
[![Tests: 23 Passing](https://img.shields.io/badge/Tests-13%20JVM%20%2B%2010%20CLI%2FMCP%20Passing-1A1A1A?style=flat-square)](#4-ai-control-plane-cli--mcp-usage--reproducible-setup)

A unified, calm multitasking and Human-AI co-agency overlay for **Sol:OS on the Daylight Computer DC-1** — combining **Android 13 Freeform App Bubbles**, **Targeted Conversation Bubbles**, **Flynx-Style Link Bubbles** with background preloading and Monochrome Reader Mode, and **Wacom EMR Micro-Tools** under one pure-Kotlin state engine, one bezel-docked Monochrome Bubble Rail, and one strict Human-Supremacy policy layer.

> **Built Natively for DC-1 LivePaper (Zero E-Ink / EPD Workarounds)**
> The Daylight DC-1 uses a custom **10.5" 4:3 Reflective / Transflective LivePaper LCD** (`1200×1600` physical, **`1184×1584` active logical viewport** with `+8px` bezel-ink inset), native **60–120Hz** fluid refresh, and **8-bit grayscale (256 discrete levels)** with a pure amber frontlight. This system runs on Android's standard GPU/Choreographer/VSYNC pipeline with silky `140–240ms` transitions and `<16ms` keyboard response — strictly **no** EPD waveforms, **no** `ACTION_REFRESH_SCREEN` flash hooks, and **no** artificial dismissal pauses.

---

## Table of Contents

1. [Live Video & GIF Demos (Inline Playback + MP4 Downloads)](#1-live-video--gif-demos-inline-playback--mp4-downloads)
2. [Complete 8-Photo Visual Walkthrough (`1184×1584`)](#2-complete-8-photo-visual-walkthrough-11841584)
3. [Architecture & Design Deep Dive](#3-architecture--design-deep-dive)
4. [AI Control Plane, CLI & MCP Usage + Reproducible Setup](#4-ai-control-plane-cli--mcp-usage--reproducible-setup)

---

## 1. Live Video & GIF Demos (Inline Playback + MP4 Downloads)

All three walkthroughs below were recorded live on Android 13 (API 33) at exact Daylight DC-1 viewport geometry (`1184×1584 @ 270dpi`). Inline GIFs loop automatically directly in this README; click any matching MP4 link for crisp `592×792` 24fps H.264 playback or download (also attached to the [`v0.1.0` GitHub Release](../../releases/tag/v0.1.0)).

### Quick Index

| Demo | Inline GIF | High-Clarity Video | Duration | Focus |
| --- | --- | --- | --- | --- |
| **Demo 1** | [`01_human_and_freeform_bubbles.gif`](docs/media/01_human_and_freeform_bubbles.gif) | [Watch / Download MP4 (592×792 H.264)](docs/media/01_human_and_freeform_bubbles.mp4) | `18.7s` | Human ergonomics, Monochrome Bubble Rail, Research/Focus Presets & live Android 13 Freeform App Bubbles (`WINDOWING_MODE_FREEFORM = 5`) |
| **Demo 2** | [`02_flynx_link_and_microtool_flow.gif`](docs/media/02_flynx_link_and_microtool_flow.gif) | [Watch / Download MP4 (592×792 H.264)](docs/media/02_flynx_link_and_microtool_flow.mp4) | `17.2s` | Transparent Flynx link capture (`LinkInterceptActivity`), Reader Mode Floating → 4:3 Side Sheet, Wacom EMR Scratchpad ink & Agent Monitor |
| **Demo 3** | [`03_ai_coagency_and_veto_guardrails.gif`](docs/media/03_ai_coagency_and_veto_guardrails.gif) | [Watch / Download MP4 (592×792 H.264)](docs/media/03_ai_coagency_and_veto_guardrails.mp4) | `14.3s` | AI Control Plane (`cli/sol-bubble`), Tier-1 Silent Stage, Focus Mode Human-Supremacy Downgrade, Dismissal Veto Lock & Audit Log |

---

### Demo 1 — Human Ergonomics, Monochrome Bubble Rail & Live Android 13 Freeform App Bubbles

| Live Inline Preview (GIF) | Step-by-Step Walkthrough |
| --- | --- |
| ![Demo 1: Human Ergonomics, Monochrome Bubble Rail and Android 13 Freeform App Bubbles](docs/media/01_human_and_freeform_bubbles.gif)<br>[**Watch / Download MP4 (592×792 H.264, 328 KB)**](docs/media/01_human_and_freeform_bubbles.mp4) | **1. Start Monochrome Bubble Rail:** The right-bezel overlay rail activates with zero focus theft, displaying crisp monochrome bubble pills (`≥48dp` targets), overflow indicator (`+1`), and a one-tap `CLR AI` button.<br><br>**2. Launch Tab & Atomic Research Preset:** Switching to **Launch** and triggering the **Research Preset** atomically stages curated reading, app, and micro-tool bubbles on the rail.<br><br>**3. Live Android 13 Freeform App Bubble (`Files`):** Launching an arbitrary Android app spawns a real bounded `WINDOWING_MODE_FREEFORM = 5` floating window (`ActivityOptions.setLaunchBounds`) directly over the workspace while the rail highlights `FI APP` as active.<br><br>**4. Focus Preset & Bezel Auto-Tuck:** Switching to **Focus Preset** clears distractions and smoothly tucks the rail into a minimal `5dp` edge handle for uninterrupted reading or writing. |

---

### Demo 2 — Flynx-Style Link Bubbles (`LinkInterceptActivity` → Reader Mode → 4:3 Side Sheet) & Wacom Micro-Tools

| Live Inline Preview (GIF) | Step-by-Step Walkthrough |
| --- | --- |
| ![Demo 2: Flynx-Style Link Bubbles and Wacom EMR Micro-Tools](docs/media/02_flynx_link_and_microtool_flow.gif)<br>[**Watch / Download MP4 (592×792 H.264, 556 KB)**](docs/media/02_flynx_link_and_microtool_flow.mp4) | **1. Zero-Interruption Flynx Link Capture:** Sending an `http`/`https` link to the transparent `LinkInterceptActivity` quietly queues the URL into `collapsed_dock` and exits in `<16ms`, while `LinkPreloadPool` preloads and extracts clean paragraphs in the background before hibernating the WebView.<br><br>**2. Monochrome Reader Mode (Floating Card → 4:3 Side Sheet):** Tapping the docked `EN WEB` pill expands a crisp `--os-0` paper Reader Card with `✦` AI attribution and one-tap **Web / Side / External / Pin / Collapse / Dismiss** controls, then transitions smoothly into a 4:3 **Side Sheet** for parallel reading.<br><br>**3. Wacom EMR Scratchpad & Live Ink:** Opening the native `scratchpad` Micro-Tool renders a zero-Activity-cost dot-grid canvas supporting fluid 60–120Hz ink strokes, Undo/Clear, and Ink/Text mode switching.<br><br>**4. Agent Progress Card & Auto-Tuck:** Opens the ephemeral `agent_progress` Micro-Tool card and tucks the rail cleanly back to the bezel. |

---

### Demo 3 — AI Control Plane (`cli/sol-bubble`), Human-Supremacy Focus Downgrade & Dismissal Veto Guardrails

| Live Inline Preview (GIF) | Step-by-Step Walkthrough |
| --- | --- |
| ![Demo 3: AI Co-Agency, Focus Mode Downgrade and Dismissal Veto Guardrails](docs/media/03_ai_coagency_and_veto_guardrails.gif)<br>[**Watch / Download MP4 (592×792 H.264, 156 KB)**](docs/media/03_ai_coagency_and_veto_guardrails.mp4) | **1. AI Tier-1 Silent Stage:** Host-side `cli/sol-bubble` quietly stages a targeted **Conversation Bubble** (`Alice`) and **Link Bubble** via loopback JSON-RPC (`127.0.0.1:8765`). Both dock with `✦` origin indicators without stealing focus.<br><br>**2. Focus Mode Human-Supremacy Downgrade:** With Focus Mode set to `reading`, an AI agent with `full_control` requests `active_present` to expand a card over the screen. `:core-state`'s `AutonomyGatekeeper` intercepts and downgrades it to `silent_stage` + `collapsed_dock`, recording `DOWNGRADED_TO_SILENT_STAGE`.<br><br>**3. Human Dismissal Veto Lock (`DISMISSED_BY_USER`):** After the human dismisses an AI-staged Link Bubble, a follow-up AI call attempting to respawn the same URL (even with modified `?utm_campaign=...` tracking parameters) is rejected outright with `DISMISSED_BY_USER` and a 30-minute cooldown.<br><br>**4. Co-Agency & Guarded Audit Log Inspection:** Opening the **Co-Agency** and **Audit Log (`Guarded`)** tabs reveals exact timestamps, actor/agent IDs, target canonical keys, and `DOWNGRADED` / `DENIED` badges. |

---

## 2. Complete 8-Photo Visual Walkthrough (`1184×1584`)

Every screenshot below is an uncropped `1184×1584` (`270dpi`, DC-1 active viewport) capture showcasing the calibrated Sol:OS monochrome hierarchy — zero reliance on color, zero Gaussian blurs, crisp `1–2dp` borders, and unambiguous state encoding.

### 2.1 Companion Console, Docked Rail & Flynx Monochrome Reader

| 1. Companion Console & Right-Bezel Monochrome Rail | 2. Floating Flynx Link Reader Card (AI Attribution) |
| --- | --- |
| ![01 Companion Console and Monochrome Bubble Rail](docs/screenshots/01_console_workspace.png) | ![02 Floating Flynx Link Reader Card](docs/screenshots/02_link_reader_floating.png) |
| **Workspace Summary & Calm Controls:** Shows live active/docked/overflow/AI-staged counters (`0/2`, `5/5`, `1`, `4`), Focus Mode switches (`Off`, `Reading`, `Writing`, `Dnd`), rail edge placement (`Left`/`Right`), and the docked **Monochrome Bubble Rail** (`EN WEB`, `FI APP`, `AC MSG`, Scratchpad icon, dashed `+1` overflow pill, and inverted `CLR AI` button). Every AI-staged pill displays a `✦` origin mark. | **Monochrome Reader Mode (Default):** Expanding a Flynx-style Link Bubble (`Transflective liquid-crystal display - Wikipedia`) renders clean `--os-900` typography on `--os-0` paper with reading-time estimate (`2 min read · Reader`), a subtle `--os-50` attribution banner (`✦ Staged by research-assistant`) paired with a one-tap **`Undo`** chip, and instant **Web / Side / External / Pin / Minimize / Close** actions. |

---

### 2.2 Wacom EMR Micro-Tools & Guarded Co-Agency Audit Log

| 3. Wacom EMR Scratchpad Micro-Tool (4:3 Side Sheet) | 4. Guarded Co-Agency Audit Log (Auto-Tucked Rail) |
| --- | --- |
| ![03 Wacom EMR Scratchpad Micro-Tool Side Sheet](docs/screenshots/03_micro_tool_side_sheet.png) | ![04 Co-Agency Audit Log showing Guarded outcomes](docs/screenshots/04_coagency_audit_log.png) |
| **Native Zero-Activity-Cost Micro-Tool:** Displays the `scratchpad` Micro-Tool docked as a 4:3 Side Sheet over the workspace with a subtle dot-grid paper surface, live fluid ink strokes, `Ink`/`Text` toggle, `Undo`/`Clear`, and `Pinned` state. Because it renders directly in `:app`'s hardware-accelerated overlay, expansion is instantaneous at 60–120Hz with zero Activity launch overhead. | **Verifiable Human Supremacy:** The **Audit Log** filtered to **`Guarded`** displays the bounded 256-entry ring buffer's policy interventions: `#4` (`claude-agent` → `DOWNGRADED` with `DOWNGRADED_TO_SILENT_STAGE` during `READING` focus mode) and `#3` (`research-assistant` → `DENIED` with `DISMISSED_BY_USER` enforcing human veto memory). Notice the right bezel: the rail is auto-tucked into a sleek `5dp` edge tab so nothing obscures log text. |

---

### 2.3 Live Android 13 Freeform App Bubble & Atomic Preset Launcher

| 5. Live Android 13 Freeform App Bubble (`Files`) | 6. Launch Tab: Flynx Queue, Micro-Tools & Presets |
| --- | --- |
| ![05 Live Android 13 Freeform App Bubble](docs/screenshots/05_freeform_app_bubble.png) | ![06 Launch Tab and Workspace Presets](docs/screenshots/06_launch_and_presets.png) |
| **Real Bounded Freeform Window (`WINDOWING_MODE_FREEFORM = 5`):** Demonstrates a live third-party Android app (`Files` showing local research notes) launched inside explicit screen bounds over the Console while the right-bezel Bubble Rail highlights `FI APP` in inverted `--os-900` ink. Non-resizable apps automatically fall back to hybrid docked quick-switch with `TARGET_NOT_RESIZABLE_FALLBACK`. | **Unified Creation Surface:** The **Launch** tab lets humans queue any URL as a Flynx Link Bubble (with `Reader Mode: ON` default and calm sample articles), summon monochrome Micro-Tools (`Scratchpad (Wacom Ink)`, `Agent Monitor`, `Review Checklist`, `Focus Timer (25m)`), trigger atomic Workspace Presets (`Research`, `Review`, `Focus`), or bubble any installed Android app. |

---

### 2.4 Co-Agency Governance Controls & 4:3 Side-Sheet Reading

| 7. Co-Agency Guardrails & Per-Agent Permissions | 8. Flynx Link Reader in 4:3 Side Sheet Mode |
| --- | --- |
| ![07 Co-Agency Controls and Agent Permissions](docs/screenshots/07_coagency_controls.png) | ![08 Flynx Link Reader Card in 4:3 Side Sheet Mode](docs/screenshots/08_link_side_sheet.png) |
| **Transparent Agent Governance:** Lets the human configure the global default autonomy tier (`silent stage` / `subtle nudge` / `active present`), verify the **Metadata-Only Privacy Filter (`STRICT ON`)** — ensuring raw screen text, keystrokes, and message bodies are never exposed to AI workspace snapshots — and manage per-agent scopes (`read only`, `stage only`, `full control`, `Active Present: ON`, and `max` staged bubble quotas). | **4:3 Side-by-Side Research Geometry:** Tapping **`Side`** on any Floating Reader Card snaps the article to a crisp 4:3 Side Sheet (`~48%` width) alongside the active foreground app and docked Monochrome Rail — tuned specifically for Daylight DC-1's 4:3 aspect ratio so reading references and taking notes coexist without horizontal cramping. |

---

## 3. Architecture & Design Deep Dive

Full architectural rationale, Android 13 API bindings, and DC-1 failure-mode mitigations live in [`ARCHITECTURE.md`](./ARCHITECTURE.md). The formal Draft 2020-12 contract (48 `$defs`) lives in [`schema/bubbles-api.json`](./schema/bubbles-api.json).

### 3.1 System Architecture Diagram

```mermaid
flowchart LR
    subgraph External["AI Agents & Host Tooling"]
        MCP["MCP Server\n(mcp/sol_bubbles_mcp.py)"]
        CLI["Python CLI\n(cli/sol-bubble)"]
        ADB["ADB Broadcast\n(ACTION_RPC)"]
    end

    subgraph ControlPlane["DC-1 Loopback Control Plane (:app)"]
        HTTP["LocalHttpControlServer\n(127.0.0.1:8765 /v1/rpc)"]
        SSE["WorkspaceEventBus\n(GET /v1/events SSE)"]
        BR["AdbBroadcastReceiver"]
    end

    subgraph Core["Pure-Kotlin State Engine (:core-state)"]
        RPC["RpcDispatcher\n(15 bubbles.* methods)"]
        GATE["AutonomyGatekeeper\n(3-Tier + Focus + Veto)"]
        ENG["BubbleStateEngine\n(5 Docked + Overflow + 2 Active)"]
        AUD["AuditRingBuffer\n(256 Entries)"]
    end

    subgraph Bridge["Android 13 Bridge & LivePaper UI (:app)"]
        RAIL["Monochrome Bubble Rail\n(Wacom Hover Peek + Auto-Tuck)"]
        FF["FreeformTaskLauncher\n(WINDOWING_MODE_FREEFORM = 5)"]
        CONV["NotificationListener &\nConversationTargetResolver"]
        FLYNX["LinkInterceptActivity +\nLinkPreloadPool (LRU Hibernate)"]
        MICRO["Native MicroToolOverlay\n(Wacom EMR Scratchpad / Agent)"]
    end

    MCP -->|HTTP JSON-RPC| HTTP
    CLI -->|HTTP / SSE| HTTP
    CLI -->|SSE Stream| SSE
    CLI -.->|ADB Fallback| ADB
    ADB --> BR

    HTTP --> RPC
    BR --> RPC
    RPC --> GATE
    GATE --> ENG
    GATE --> AUD
    ENG --> SSE

    ENG --> RAIL
    ENG --> FF
    ENG --> CONV
    ENG --> FLYNX
    ENG --> MICRO
```

### 3.2 Four Unified Bubble Archetypes

A single pure-Kotlin state machine (`:core-state`), a single Monochrome Bubble Rail, and a single Human-AI Co-Agency gatekeeper manage four first-class bubble kinds:

| Kind | Role | Android 13 / Path B Backing |
| --- | --- | --- |
| **`app`** | Any installed Android app (Obsidian, Notes, Files, Calendar, Reader, Calculator) staged on the rail and expanded as a Floating Card or 4:3 Side Sheet. | `WINDOWING_MODE_FREEFORM = 5` via `ActivityOptions.setLaunchBounds` + `su 0`/ADB fallback + automatic hybrid docked fallback (`TARGET_NOT_RESIZABLE_FALLBACK`) for non-resizable apps. |
| **`conversation`** | Targeted messaging thread (Telegram, Signal, Gmail, SMS) pinned from live notifications or summoned on demand. | 3-tier resolution: `BubbleNotificationListenerService` (metadata-only, zero message body leaks) → cached `ShortcutInfo` / `LocusId` / `dumpsys shortcut` → deep-link URI templates. |
| **`link`** | **Flynx-style Link Bubble** for zero-interruption web reading with background preloading and default Monochrome Reader Mode. | Transparent `LinkInterceptActivity` (`ACTION_VIEW` `http`/`https` + `ACTION_SEND` Share sheet) exiting in `<16ms` + bounded `LinkPreloadPool` (max 2–3 concurrent WebViews, Readability-style extractor, immediate `WebView.onPause()` LRU hibernation) + `LinkReaderCard`. |
| **`micro_tool`** | Instant monochrome utilities and AI agent monitors (`scratchpad`, `agent_progress`, `checklist`, `timer`, `quick_capture`, `custom_card`). | Hardware-accelerated native overlay (`MicroToolCard`) with 60–120Hz pressure-sensitive Wacom EMR ink canvas and zero Activity launch latency. |

### 3.3 Why Path B on Android 13?

We selected **Path B (Privileged / ADB-Provisioned Android 13 Userspace App)** over forking AOSP SystemUI/WM Shell (Path A):
- Compiles locally in seconds with standard Gradle / JDK 17 and installs cleanly on stock or rooted (`su 0`) DC-1 tablets via `./scripts/setup_dc1_adb.sh` without flashing `/system_ext`.
- Preserves a clean `bridge/` abstraction seam so any future Sol:OS AOSP build can swap `FreeformTaskLauncher` for a platform-signed `TaskView` backend with zero changes to `:core-state`, `schema/bubbles-api.json`, `cli/`, or `mcp/`.

### 3.4 LivePaper Monochrome Calibration, Wacom EMR & Keyboard Ergonomics

- **Official Sol:OS Neutral Scale:** Strictly calibrated to `--os-0` (`#FFFFFF`), `--os-50` (`#F7F7F7`), `--os-100` (`#DCD5C9`), `--os-150` (`#F5F5F5`), `--os-200` (`#CCCCCC`), `--os-300` (`#858585`), `--os-400` (`#535353`), `--os-800` (`#343434`), `--os-900` (`#1A1A1A`), `--os-1000` (`#000000`) plus calibrated brand grays (`#CECECE`, `#9D9D9E`, `#6C6C6D`). Zero Gaussian blurs, zero muddy shadows — state is encoded with `1–2dp` solid/dashed borders, geometric glyphs, and diagonal hatch fills.
- **Wacom EMR Stylus Hover Peek & Palm Rejection:** Hovering the Wacom EMR pen (`TOOL_TYPE_STYLUS`, `ACTION_HOVER_ENTER/MOVE/EXIT`) over any docked pill opens a non-focusable `HoverPeekTooltip` (title, kind, domain/load state/read time, origin attribution) without stealing ink focus. Resting palms (`TOOL_TYPE_PALM`, `MotionEvent.FLAG_CANCELED`, large touch major, or finger edges during pen proximity) are rejected, and active inking auto-tucks the rail and sets `stylusActive = true`.
- **Android 13 Gesture Coexistence & `<16ms` Keyboard Shortcuts:** Calls `View.setSystemGestureExclusionRects()` strictly around the compact rail handle to prevent edge-back collisions. Supports `Meta+B` (toggle rail), `Meta+1..5` (summon docked slots 1–5), and `Esc` (collapse active card/sheet). `WorkspaceAccessibilityService` strictly omits `FLAG_REQUEST_TOUCH_EXPLORATION_MODE` and `FLAG_REQUEST_FILTER_KEY_EVENTS` to guarantee sub-frame physical keyboard latency.

### 3.5 Human-AI Co-Agency Invariants (Enforced in `:core-state`)

1. **Three-Tier Autonomy:** `silent_stage` (default — quietly docks into `collapsed_dock` with zero focus theft), `subtle_nudge` (updates rail status glyph/caption), and `active_present` (expands floating/side-sheet card; requires explicit `full_control` + `allowActivePresent = true`).
2. **Human Supremacy Downgrades:** Whenever `focusMode != off` (`reading`, `writing`, `dnd`), `stylusActive == true`, or `typingActive == true`, any AI `active_present` request is automatically downgraded to `silent_stage` + `collapsed_dock` with warning `DOWNGRADED_TO_SILENT_STAGE`.
3. **Dismissal Veto Memory (`DISMISSED_BY_USER`):** Dismissing an AI-staged app, conversation, or canonicalized URL (tracking parameters like `utm_*`/`fbclid` and `#fragments` stripped) blocks AI respawn for the remainder of the session + 30-minute cooldown (`retryAfterMs`), unless the human manually reopens it.
4. **Per-Agent Scopes, Privacy Filter & Audit Ring Buffer:** Agents are constrained by `read_only` / `stage_only` / `full_control`, `allowedPackages`, and `maxStagedBubbles`. `WorkspaceSnapshot` emits metadata-only foreground app context (`isPrivacyFiltered: true`, never raw text or message bodies), and the last 256 actions are logged in a bounded `AuditRingBuffer`.

### 3.6 Repository Structure

```text
solos-bubbles/
├── ARCHITECTURE.md                  # Path B decision, Android 13 APIs, failure modes, wireframes, state machine
├── schema/
│   └── bubbles-api.json             # Formal JSON Schema Draft 2020-12 (48 $defs: State, RPC, Events, Audit)
├── core-state/                      # Pure Kotlin/JVM engine (fast host tests, zero Android dependencies)
│   └── src/main/kotlin/com/daylight/solos/bubbles/core/
│       ├── model/BubbleModels.kt    # BubbleState (app|conversation|link|micro_tool), LinkTarget, Presets
│       ├── engine/BubbleStateEngine.kt
│       ├── policy/AutonomyGatekeeper.kt
│       ├── audit/AuditRingBuffer.kt
│       └── rpc/RpcDispatcher.kt     # Unified JSON-RPC 2.0 dispatcher for all 15 bubbles.* methods
├── app/                             # Android 13 (API 33) DC-1 APK module
│   └── src/main/kotlin/com/daylight/solos/bubbles/
│       ├── ui/                      # SolPalette, BubbleRailOverlay, HoverPeekTooltip, LinkReaderCard, MicroToolCard, BubblesSettingsActivity
│       ├── bridge/                  # FreeformTaskLauncher, BubbleNotificationListenerService, ConversationTargetResolver, WorkspaceAccessibilityService, LinkInterceptActivity, LinkPreloadPool, BubblesQuickSettingsTileService
│       └── controlplane/            # BubblesRuntime, BubblesControlPlaneService, LocalHttpControlServer (127.0.0.1:8765), WorkspaceEventBus (SSE), AdbBroadcastReceiver
├── cli/
│   ├── sol-bubble                   # Zero-dependency Python 3 CLI (HTTP/SSE + ADB broadcast)
│   └── test_cli_and_mcp.py          # Automated CLI, HTTP/SSE mock, ADB, and MCP unit tests
├── mcp/
│   ├── sol_bubbles_mcp.py           # Zero-dependency Python 3 MCP stdio JSON-RPC 2.0 server (12 tools)
│   └── README.md                    # MCP bridge setup & environment variable reference
├── scripts/
│   ├── setup_dc1_adb.sh             # Idempotent DC-1 / Android 13 ADB provisioning & service startup
│   └── demo_e2e.sh                  # Reproducible 5-scenario live end-to-end verification script
└── docs/
    ├── screenshots/                 # 8 full-resolution 1184×1584 DC-1 walkthrough PNGs
    └── media/                       # 3 H.264 MP4 walkthrough videos + 3 inline GitHub GIFs
```

---

## 4. AI Control Plane, CLI & MCP Usage + Reproducible Setup

The control plane binds strictly to loopback (`127.0.0.1:8765`, never `0.0.0.0`) with optional per-agent Bearer token authentication, Server-Sent Events (`GET /v1/events`), and an offline ADB broadcast fallback (`com.daylight.solos.bubbles.ACTION_RPC`).

### 4.1 `cli/sol-bubble` Examples

```bash
# 1. Inspect privacy-filtered workspace snapshot and available targets
./cli/sol-bubble workspace
./cli/sol-bubble targets --query Obsidian

# 2. Human opens an arbitrary Android App Bubble in floating freeform mode
./cli/sol-bubble --actor human open-app md.obsidian \
  --label "Obsidian" --presentation expanded_floating --pin-policy session_pinned

# 3. AI quietly stages a targeted Conversation Bubble (Tier 1 Silent Stage)
./cli/sol-bubble --actor ai --agent-id inbox-assistant open-conversation org.telegram.messenger \
  --contact-name "Alice (Design)" --conversation-key "org.telegram.messenger:alice-42" \
  --autonomy-tier silent_stage --reason "Alice replied about LivePaper typography"

# 4. Stage a Flynx-style Link Bubble (Monochrome Reader Mode by default)
./cli/sol-bubble --actor ai --agent-id research-assistant open-link \
  "https://en.wikipedia.org/wiki/Transflective_liquid-crystal_display" \
  --anchor-edge right --autonomy-tier silent_stage --reason "Background DC-1 reference"

# 5. Stage an ephemeral Micro-Tool / Agent Progress Bubble and update status
./cli/sol-bubble --actor ai --agent-id claude-agent open-micro-tool agent_progress \
  --label "Build" --title "Gradle Verification" --body "Running :core-state:test" --progress 0.65
./cli/sol-bubble update-status <bubbleId> running --caption "13/13 tests"

# 6. Transition presentation, dismiss (recording user veto), clear AI bubbles, or apply preset
./cli/sol-bubble set-presentation <bubbleId> expanded_side_sheet
./cli/sol-bubble --actor human dismiss <bubbleId> --record-user-veto
./cli/sol-bubble --actor human clear-ai
./cli/sol-bubble --actor human preset Research

# 7. Inspect Audit Log, toggle Focus Mode, update Agent Permissions, or stream live SSE events
./cli/sol-bubble audit --limit 25
./cli/sol-bubble --actor human set-focus reading
./cli/sol-bubble --actor human set-permission research-assistant stage_only
./cli/sol-bubble events
```

### 4.2 MCP Server Configuration (`mcp/sol_bubbles_mcp.py`)

Exposes 12 standard MCP tools (`bubbles.get_workspace`, `bubbles.list_available_targets`, `bubbles.open_app`, `bubbles.open_conversation`, `bubbles.open_link`, `bubbles.open_micro_tool`, `bubbles.set_presentation`, `bubbles.update_status`, `bubbles.dismiss`, `bubbles.clear_ai_staged`, `bubbles.apply_workspace_preset`, `bubbles.get_audit_log`). See [`mcp/README.md`](./mcp/README.md) for all environment variables.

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

### 4.3 Reproducible Build, Tests & ADB Provisioning

Requires **JDK 17**, **Android SDK (API 33)**, **Python 3**, and `adb`:

```bash
# 1. Run pure-JVM state-engine & co-agency unit tests (13/13) and build the Android 13 debug APK
./gradlew :core-state:test :app:assembleDebug --no-daemon

# 2. Run Python CLI, HTTP/SSE mock, ADB broadcast, and MCP stdio unit tests (10/10)
python3 -m unittest -v cli/test_cli_and_mcp.py

# 3. Provision a Daylight DC-1 (or Android 13 DC-1-geometry AVD) via ADB:
#    enables freeform flags, installs APK, grants overlay/usage/notification/a11y permissions
#    non-destructively, forwards tcp:8765, and starts BubblesControlPlaneService
./scripts/setup_dc1_adb.sh
# (Optional: target a specific device with `-s <adb-serial>`)

# 4. Run the full 5-scenario live End-to-End verification (or preview payloads with --dry-run)
./scripts/demo_e2e.sh
./scripts/demo_e2e.sh --dry-run
```

### 4.4 Verification Scope & Hardware Note

- **Automated Host Verification:** `:core-state:test` (13/13 JVM unit tests covering state lifecycle, URL canonicalization, Focus Mode downgrades, Dismissal Veto memory, per-agent quotas, and JSON-RPC dispatch) and `cli/test_cli_and_mcp.py` (10/10 CLI, HTTP/SSE, ADB, and MCP tests) pass cleanly.
- **Live Android 13 DC-1 Geometry Verification:** All 8 full-resolution screenshots, 3 H.264 MP4 walkthrough videos, 3 inline GIFs, and the 5-scenario live end-to-end suite (`./scripts/demo_e2e.sh`) were executed and visually verified on the **`conjure-dc1` Android 13 (API 33) AVD configured to exact Daylight DC-1 viewport geometry (`1184×1584 @ 270dpi`)**.
- **Physical DC-1 Hardware Readiness:** Physical DC-1 units (`vext_jagar`) were unplugged during capture; every Android 13 API binding was audited against the pulled DC-1 `MtkSystemUI.apk` (API 33), and `./scripts/setup_dc1_adb.sh` + the prebuilt `solos-bubbles-v0.1.0-debug.apk` (attached to Release [`v0.1.0`](../../releases/tag/v0.1.0)) provide a ready-to-run one-command deployment flow onto stock or rooted (`su 0`) Daylight DC-1 tablets.
