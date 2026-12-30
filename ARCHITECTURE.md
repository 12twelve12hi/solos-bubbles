# Sol:OS Calm, Human + AI-Controllable Bubbles System — Architecture

> **Target Hardware:** Daylight Computer DC-1 (`vext_jagar`, MediaTek MT8781 octa-core, 8 GB RAM, Android 13 / API 33)
> **Build SDK Profile:** `minSdk = 33`, `targetSdk = 33`, `compileSdk = 36` (AndroidX / Compose compile compatibility while targeting Android 13 runtime APIs strictly).
> **Display:** 10.5" 4:3 Custom Reflective / Transflective **LivePaper LCD** — 1200×1600 physical, **1184×1584 active logical viewport** (+8px bezel-ink inset), native **60–120Hz** fluid refresh, **8-bit grayscale (256 levels)**. Never treated as E-Ink/EPD: zero waveforms, zero ghosting, zero `ACTION_REFRESH_SCREEN` workarounds, zero artificial pauses.
> **Schema Contract:** [`schema/bubbles-api.json`](./schema/bubbles-api.json)

---

## 1. Step 0 Discovery & Implementation Path Decision (Path A vs. Path B)

### 1.1 Environment & Device Recon Summary
Verified across local host discovery and DC-1 platform inspection:
- **Host Repositories:** No writable/buildable AOSP / Sol:OS source tree exists locally (full AOSP builds run on the remote Daylight build server).
- **DC-1 Platform Build:** Android 13 (`ro.build.version.release=13`, API 33, `Daylight/vext_jagar/jagar:13/TP1A.220624.014/...`), Kernel `Linux 5.10.198`, 7,922 MB RAM, `DisplayMetrics.density` varies across units (`270 dpi` / `1.6875x` on Sol:OS dev units, `200 dpi` / `1.25x` on stock consumer units — all layout geometry scales dynamically via `dp`).
- **Verification Target:** Static inspection of the pulled DC-1 `/system/system_ext/priv-app/MtkSystemUI/MtkSystemUI.apk` (API 33) paired with live end-to-end execution on the **`conjure-dc1` Android 13 (API 33) AVD configured to exact DC-1 viewport geometry (`1184×1584 @ 270dpi`)**.
- **MtkSystemUI WM Shell Findings (`MtkSystemUI.apk`):**
  - Ships stock AOSP 13 `com.android.wm.shell.freeform.FreeformTaskListener`, `SplitScreenController`, and `com.android.wm.shell.bubbles.BubbleController` (34 classes).
  - `com.android.wm.shell.TaskView` / `TaskOrganizer` require SystemUI platform signature (`MANAGE_ACTIVITY_TASKS`), making direct `TaskView` embedding unavailable to non-platform-signed APKs.

### 1.2 Path Verdict: **Path B — Privileged / ADB-Provisioned Android 13 Userspace System App**

| Dimension | Path A (AOSP SystemUI / WM Shell Fork) | **Path B (Privileged / Userspace App on Android 13) — SELECTED** |
|---|---|---|
| Local build & iteration | Blocked locally (requires remote AOSP build server + flashing) | Compiles in seconds via Gradle 8.14.6 / JDK 17 (`:core-state:test`, `:app:assembleDebug`) |
| Deployment on DC-1 fleet | Requires flashing `/system_ext` partition | Installs cleanly on stock and rooted (`su 0`) DC-1 tablets via `./scripts/setup_dc1_adb.sh` with `--restore` rollback |
| Freeform & Multi-Window | Direct WM Shell `TaskView` | Android 13 Freeform via privileged `su 0`/ADB shell bridge (`am start --windowingMode 5 --bounds` + `am task resize`) with truthful unprivileged `FULLSCREEN_LAUNCHED` fallback |
| Overlay Rail, Micro-Tools & Link Reader | Native SystemUI window | `TYPE_APPLICATION_OVERLAY` (`FLAG_NOT_FOCUSABLE \| FLAG_NOT_TOUCH_MODAL`) + hardware-accelerated Views/Compose at 60–120Hz |
| Conversation & Link Hooks | Internal `NotificationManager` | `NotificationListenerService` + `ShortcutInfo`/`LocusId` + deep-link URI resolvers + transparent `ACTION_VIEW` (`http`/`https`) Link Interceptor |
| Forward Compatibility | Locked to custom AOSP fork | `:core-state` + JSON-RPC schema decouples business logic so a future Path A WM Shell `TaskView` driver can swap into `bridge/` without changing UI, CLI, MCP, or Workflows |

---

## 2. Four First-Class Bubble Archetypes (Unified State Engine)

All four bubble types share one pure-Kotlin state schema (`BubbleState`), one Monochrome Bubble Rail (`computeRailLayout(snapshot, 5)`), one Wacom stylus hover-peek tooltip, one Human-AI Co-Agency gatekeeper (`AutonomyGatekeeper`), dismissal-veto memory, durable atomic state persistence (`files/workspace_state.json`), and a 256-entry audit ring buffer:

1. **App Bubble (`kind = "app"`):** Any Android app (e.g., Obsidian, Notes, Files, Calculator, Calendar, Reader) staged in the rail and expanded as a bounded Android 13 Freeform Floating Card or 4:3 Side Sheet (or honest full-screen hybrid docked quick-switch when running unprivileged or targeting non-resizable apps).
2. **Targeted Conversation Bubble (`kind = "conversation"`):** Jumps straight into a specific messaging thread via three real fallthrough tiers (`ConversationTargetResolver` never reports `ok=true, launched=false` when `launchImmediately=true`):
   - *Tier 1 (Active Notification):* `BubbleNotificationListenerService` extracts `Notification.EXTRA_CONVERSATION_TITLE`, `MessagingStyle`, `Notification.BubbleMetadata`, `shortcutId`, `LocusId`, unread count, and `contentIntent` (strictly privacy-filtered — message previews are scrubbed immediately when Strict Privacy is enabled and never exposed to AI snapshots).
   - *Tier 2 (On-Demand Cached Shortcuts / LocusId):* `LauncherApps.getShortcuts` (when host-permitted) or rooted `su 0` `dumpsys shortcut` bridge (Android 13 `intents=[Intent { ... }]` parser marking `launchabilityVerified=false` until confirmed).
   - *Tier 3 (Package-Scoped Deep-Link Fallback):* Standardized URI templates (`tg://`, `mailto:`, package-scoped HTTP deep links excluding self).
3. **Flynx-Style Link Bubble (`kind = "link"`):** Calm background web reading tailored for DC-1 LivePaper:
   - **Zero-Interruption Capture:** Transparent `LinkInterceptActivity` registers `ACTION_VIEW` (`http`/`https`) + `ACTION_SEND` (`text/plain` Share sheet with balanced-paren URL extraction), queues the URL into `collapsed_dock` via direct runtime callback (with explicit service intent fallback), and exits in `<16ms`.
   - **Crash-Isolated, Battery-Safe Background Preload Pool (`LinkPreloadPool`):** Capped at 2 concurrent background WebViews with a single generation-safe `(bubbleId, slotToken, navGen)` scheduler, `25s` load / `6s` extract deadlines, `onRenderProcessGone()` recovery on every WebView (never crashing the app process), 4 MB byte-bounded LRU `ExtractedArticle` cache with structured `ReaderBlock`s (`HEADING`, `SUBHEADING`, `PARAGRAPH`, `BLOCKQUOTE`, `CODE`, `LIST_ITEM`), and immediate `WebView.onPause()` hibernation (`queued -> loading -> ready -> hibernated`, or `error`).
   - **Calm Monochrome Reader Mode (Default):** Expanding a Link Bubble opens a keyed, non-destructive `LinkReaderOverlay` (`17sp`/`26sp` serif typography, `56dp` header with `≥48dp` targets and `⋯` overflow menu, preserving `ScrollView.scrollY` and mounted `WebView` across updates) with **Reader ↔ Full WebView**, **Side Sheet**, **Open in External Browser** (`MATCH_ALL` excluding self, keeping card open with inline notice + Copy Link if no external browser handles it), **Pin**, **Collapse**, and **Dismiss**.
4. **Ephemeral Micro-Tool / Agent Bubble (`kind = "micro_tool"`):** Lightweight native overlay cards (`timer`, `scratchpad`, `checklist`, `agent_progress`, `quick_capture`, `custom_card`) rendered directly by `:app` with zero external Activity startup cost. `MonochromeInkCanvasView` tracks strokes by `pointerId`, caches committed strokes into an O(1) backing `Bitmap`, and enforces a 350ms post-pen palm-grace timer; human Scratchpad/QuickCapture notes persist strictly in app-private `LocalScratchpadStore` (`files/scratchpad_store/` and `files/local_notes.json`), never exposed to `AgentWorkspaceView`.

---

## 3. Honest Android 13 (API 33) Path B Capability Matrix

| Capability | Stock / Unprivileged App (`u0_a*`) | ADB-Provisioned (`setup_dc1_adb.sh`) | Rooted DC-1 (`su 0` available to app) | Truthful App Reporting |
|---|---|---|---|---|
| **Monochrome Bubble Rail, Hover Peek, Reader, Wacom Micro-Tools** | Requires manual overlay grant | **Full native 60–120Hz** (`SYSTEM_ALERT_WINDOW`) | **Full native 60–120Hz** | `RailState`, `railOccupiedWidthDp` |
| **Bounded Freeform App Windows (`WINDOWING_MODE_FREEFORM = 5`)** | Blocked by Android 13 ATMS (`ActivityOptions.setLaunchWindowingMode(5)` ignored for third-party callers) | App launches full-screen hybrid fallback; host/ADB shell can launch bounded freeform via `am start --windowingMode 5` | **Confirmed bounded Freeform** via `su 0` `am start --windowingMode 5 --bounds` + `am task resize` + pre/post `dumpsys activity containers` diff | Truthful `LaunchStatus`: `FREEFORM_CONFIRMED`, `FREEFORM_REQUESTED_UNVERIFIED`, `NON_RESIZABLE_FALLBACK_FULLSCREEN`, `FULLSCREEN_LAUNCHED`, `FAILED` |
| **Active Conversation Notifications** | Requires manual Notification Access | **Full Tier 1** (`cmd notification allow_listener`) | **Full Tier 1 + Tier 2 `dumpsys shortcut`** | `ConversationLaunchOutcome` + real tier fallthrough |
| **Foreground App Context** | Optional Usage Stats | **Full metadata-only** (`WorkspaceAccessibilityService` listening strictly to `typeWindowStateChanged`, `canRetrieveWindowContent="false"`, plus `UsageStatsManager` fallback) | **Full metadata-only** | `ForegroundAppMetadata(isPrivacyFiltered = true)` |
| **Physical Keyboard Shortcuts (`Meta+B`, `Meta+1..5`, `Esc`)** | Focused overlay views only | **Focused overlay views only** (`<16ms` latency; `FLAG_REQUEST_FILTER_KEY_EVENTS` is strictly omitted so global typing latency is never impacted) | Same (zero global key-filter hook) | `AccessibilityCapabilityStatus` |
| **Flynx Link Preloading & Monochrome Reader** | **Full** | **Full** | **Full** | `LinkLoadState` (`queued`/`loading`/`ready`/`hibernated`/`error`) |

### 3.1 Zero-Tap Provisioning & Rollback (`scripts/setup_dc1_adb.sh`)
- Runs preflight checks (ADB connectivity, API ≥ 33, APK presence) **before** mutating any device setting.
- Captures pre-existing `global` / `secure` settings into a rollback snapshot (`--restore` cleanly reverts them).
- Non-destructively merges `WorkspaceAccessibilityService` into `enabled_accessibility_services` and `BubbleNotificationListenerService` into notification listeners.
- Forwards loopback HTTP (`--host-port` / `--device-port`, default `8765`), starts `BubblesControlPlaneService` via `DUMP`-protected broadcast, and verifies both `GET /health` (`authRequired: true`) and app-private `0600` bearer tokens (`files/controlplane_token`, `files/operator_token`).

---

## 4. Failure Modes & Mitigations (DC-1 Specific)

| Failure Mode | Root Cause on Android 13 / DC-1 | Architectural Mitigation |
|---|---|---|
| **IME Occlusion** | Soft keyboard covers bottom-anchored floating cards or pushes the Bubble Rail off-screen. | Observe `WindowInsets.Type.ime()`. Translate expanded cards upward above the IME inset, clamp `offsetY`, and set `typingActive = true` (which suppresses AI `active_present` interruptions). |
| **Back-Gesture Conflicts** | Android 13 system edge-back gesture overlaps edge Bubble Rail and tucked bezel handle. | Call `View.setSystemGestureExclusionRects()` strictly around the compact `12×64dp` rail handle bounds (capped well below Android's 200dp vertical exclusion limit) in the upper-middle vertical band. |
| **Wacom EMR Stylus Hover vs. Inking & Palm Rejection** | Hovering pen must peek without auto-tucking; resting palm while writing must never trigger the rail or corrupt strokes. | Separate `hoveringRail` from `inkingActive` (`setInkingActive(Boolean)`): pen hover (`ACTION_HOVER_ENTER/MOVE/EXIT`) opens non-focusable `HoverPeekTooltip` (100ms dwell / 120ms exit grace) without tucking; active canvas inking sets `stylusActive = true`, tracks strokes by `pointerId`, rolls back `FLAG_CANCELED`/palm pointers cleanly, and holds a 350ms post-pen palm-grace timer. |
| **WebView Renderer Crash / RAM Bloat** | Heavy pages crash Android's Chromium renderer or exhaust MT8781 memory. | Every pooled WebView implements `onRenderProcessGone()` (detaches/destroys dead view, transitions to `LinkLoadState.ERROR`, releases slot, returns `true`). Pool caps concurrent WebViews, protects active `EXTRACTING` slots from LRU eviction, enforces `25s`/`6s` deadlines, caps `ExtractedArticle` cache at 4 MB, and suspends preloads when the rail stops. |
| **Multi-Instance Task Stacking & Console Rail Overlap** | Repeated launches spawn duplicate tasks; fixed overlays obscure right-edge Console controls. | Deduplicate by `BubbleTarget.canonicalKey()` (case-preserving canonicalized URLs + redirect alias keys). Enforce **max 5 docked bubbles** (`+N` overflow drawer via shared `computeRailLayout(snapshot, 5)`) and **max 2 expanded surfaces**. Console animates `76dp` clearance along the active rail edge (`railOccupiedWidthDp`). |

---

## 5. Monochrome UI Wireframes & State Transitions

### 5.1 Official Sol:OS LivePaper Visual Language
- **Ground & Surfaces:** `--os-0` (`#FFFFFF`) paper ground, `--os-50` (`#F7F7F7`) surface cards, `--os-150` (`#F5F5F5`) recessed tracks.
- **WCAG AA+ Contrast & Borders:** `--os-900` (`#1A1A1A`) / `--os-1000` (`#000000`) primary ink & `2dp` keyboard focus rings (`2dp` white gap); `--os-400` (`#535353`, >7:1 contrast) for readable secondary/tertiary text; `--os-100` (`#DCD5C9`) hairlines. Zero Gaussian blurs, zero muddy shadows.
- **Fluid 60–120Hz Motion:** `140–240ms` ease-out transitions on standard SurfaceFlinger/Choreographer VSYNC; zero flash clears.

### 5.2 Wireframes (DC-1 4:3 Portrait `1184×1584` & Landscape `1584×1184`)

```text
  AUTO-TUCKED (Reading/Inking)             DOCKED RAIL + STYLUS HOVER PEEK
+------------------------------+         +--------------------------------------+
|  Foreground App (Reader)     |         |  Foreground App (Reader)             |
|                              |         |                                      |
|  The transflective LivePaper |         |                      +-------------+ |
|  panel reflects ambient    +-+         |  +-----------------+ | [EN] Link   | |
|  light without blue...     |<| 12x64dp |  | Transflective   | | [FI] Files  | |
|                            |5| tab     |  | en.wikipedia... | | [A] Alice   |<-- Stylus Hover
|                            +-+         |  | ready · 3 min   | | [≡] Pad     | |
|                              |         |  | by: research-ai | | [+1] [CLR]  | |
+------------------------------+         +--------------------------------------+

  EXPANDED LINK BUBBLE (SIDE SHEET — 4:3 SPLIT, 17sp/26sp READER)
+-------------------------------------------------------------------------------+
|  Foreground App / Console            |  Transflective LCD...   [-] [...] [X]  |
|                                      |  ✦ Suggested by research-ai    [Undo]  |
|  Live Bubbles First                  |  -----------------------------------   |
|  - Zero EPD waveforms                |  Transflective liquid-crystal display  |
|  - 256 grayscale levels              |  en.wikipedia.org · 3 min read         |
|  - 76dp rail clearance               |                                        |
|                                      |  A transflective liquid-crystal        |
|                                      |  display is an LCD with an optical...  |
+-------------------------------------------------------------------------------+
```

### 5.3 Bubble & Rail Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> Queued: Human tap (Link/App) or Auth AI open_* RPC
    Queued --> CollapsedDock: Gatekeeper ALLOW / DOWNGRADE\n(Link preloads in background -> hibernated)
    Queued --> Overflow: Docked count == 5 (+N badge)
    Queued --> RejectedVeto: DismissalMemory active\n(DISMISSED_BY_USER)

    CollapsedDock --> HoverPeek: Wacom Stylus ACTION_HOVER_ENTER\n(100ms dwell, non-focusable tooltip)
    HoverPeek --> CollapsedDock: ACTION_HOVER_EXIT (120ms grace)

    CollapsedDock --> ExpandedFloating: Tap pill / Meta+1..5 / AI active_present (allowed)
    CollapsedDock --> ExpandedSideSheet: Side-sheet toggle / 4:3 split
    ExpandedFloating --> ExpandedSideSheet: Dock to edge (4:3 split)
    ExpandedSideSheet --> ExpandedFloating: Undock to floating card
    ExpandedFloating --> FullScreen: Open in External Browser / Full-Screen fallback
    ExpandedSideSheet --> FullScreen: Open in External Browser / Full-Screen fallback

    ExpandedFloating --> CollapsedDock: Esc / Tap rail / Minimize\n(Hibernate WebView/task)
    ExpandedSideSheet --> CollapsedDock: Esc / Tap rail / Minimize\n(Hibernate WebView/task)

    CollapsedDock --> Dismissed: Inward swipe/flick (5s Undo) / Close
    ExpandedFloating --> Dismissed: Close button
    ExpandedSideSheet --> Dismissed: Close button
    Dismissed --> [*]: Record DismissalMemory\n(30m cooldown + session veto)
```

---

## 6. Human-AI Co-Agency, Security & Control Plane Architecture

### 6.1 Three-Tier Autonomy Gatekeeper & Principal Binding (`:core-state`)
Every state mutation passes through `AutonomyGatekeeper.evaluateOperation(operation, CallerPrincipal(actor, agentId), ...)`:
1. **`silent_stage` (Default for all AI calls):** Docks a bubble quietly into `collapsed_dock` (or `overflow` if 5 slots are full) with `isHibernated = true`. Zero focus theft.
2. **`subtle_nudge`:** Stages the bubble and updates its monochrome `statusGlyph` + `shortCaption` briefly on the rail without expanding a card.
3. **`active_present`:** Requests expansion to `expanded_floating` or `expanded_side_sheet`. Strictly gated by **all** of:
   - Agent holds `full_control` permission AND `allowActivePresent = true`.
   - `focusMode == off` (`reading`, `writing`, or `dnd` downgrades to `silent_stage` with `DOWNGRADED_TO_SILENT_STAGE`).
   - `stylusActive == false` and `typingActive == false`.
   - Target has no active `DismissalMemory` veto (otherwise rejected with `DISMISSED_BY_USER` + `retryAfterMs`).

### 6.2 Authentication, Transport Hardening & Durable Persistence (`controlplane/`)
- **`ControlPlaneAuthManager`:** Provisions random 32-byte hex tokens in `0600` app-private files (`files/controlplane_token` for AI principals, `files/operator_token` for human/system operator actions, optional per-agent `agent_tokens.json`), compared via `MessageDigest.isEqual`. Server-side principal binding strictly rejects AI tokens claiming `X-Actor: human` or `caller.actor = "human"` (`403 PERMISSION_DENIED`).
- **`LocalHttpControlServer` (`127.0.0.1:8765`):** Enforces `Authorization: Bearer` on all `/v1/...` and `/rpc` endpoints (`401`), keeps `GET /health` minimal (`{ok, status, service, port, authRequired: true}`), rejects non-loopback `Host` (`403`), rejects browser `Origin` / `Sec-Fetch-Site` / `OPTIONS` (`403`), requires `Content-Type: application/json` on `POST`/`PATCH` (`415`), caps payloads at 256 KB (`413`), and runs on a bounded `ThreadPoolExecutor`.
- **`WorkspaceEventBus` (SSE `GET /v1/events`):** Atomic `subscribeSse(subId, lastEventId)` replay+subscribe under `busLock` with explicit `resync_required` frames when a cursor expires, plus bounded per-client queues to evict slow consumers cleanly.
- **`AdbBroadcastReceiver`:** Gated by `android:permission="android.permission.DUMP"`, executes off-Main via `goAsync()`, supports `--es payload_b64` base64 JSON, enforces `ControlPlaneAuthManager`, and writes responses exclusively to `files/rpc_responses/<id>.json` (`0600`).
- **`WorkspaceRepository`:** Owns the single application-scoped `BubbleStateEngine`, persists `PersistedWorkspaceState` (`schemaVersion = 1`) atomically to `files/workspace_state.json` (`.tmp` + `fsync` + rename, `0600`) for `START_STICKY` restarts, isolates private human Scratchpad/QuickCapture notes in `files/local_notes.json` / `LocalScratchpadStore`, and provides `AgentWorkspaceView` strict-privacy projection for AI callers.

### 6.3 Host Tooling & Turnkey Agent Workflows (`cli/`, `mcp/`, `workflows/`)
- **`cli/sol_bubbles_client.py`:** Shared zero-dependency Python 3.9+ transport client handling bearer/operator token auto-resolution, separate `--host-port`/`--device-port`, base64 ADB broadcast round-trips with honest `DELIVERY_UNCONFIRMED` timeouts, and `Last-Event-ID` SSE streams.
- **`cli/sol-bubble` & `mcp/sol_bubbles_mcp.py`:** Thin CLI and 12-tool MCP stdio JSON-RPC 2.0 server backed by `sol_bubbles_client.py`.
- **`workflows/sol-workflow` (`workflows/sol_workflows/`):** Turnkey calm workflows (`morning-reading`, `agent-watch`, `session`, `companion-daemon`) + ready-to-paste integrations (`workflows/integrations/mcp_configs.json`, `workflows/integrations/SOLOS_BUBBLES_SKILL.md`).

---

## 7. Multi-Module Project Layout

```text
solos-bubbles/
├── ARCHITECTURE.md                  # This document
├── schema/
│   └── bubbles-api.json             # Formal JSON Schema (Draft 2020-12; verified by SchemaContractConformanceTest)
├── core-state/                      # Pure Kotlin/JVM module (22/22 unit tests, zero Android deps)
│   └── src/main/kotlin/com/daylight/solos/bubbles/core/
│       ├── model/
│       │   ├── BubbleModels.kt
│       │   ├── PersistedWorkspaceState.kt
│       │   ├── RailLayout.kt
│       │   └── WorkspacePresetCatalog.kt
│       ├── engine/BubbleStateEngine.kt
│       ├── policy/AutonomyGatekeeper.kt
│       ├── audit/AuditRingBuffer.kt
│       └── rpc/
│           ├── ControlPlaneProtocol.kt
│           └── RpcDispatcher.kt
├── app/                             # Android 13 DC-1 APK module (min/target 33, compile 36)
│   └── src/main/kotlin/com/daylight/solos/bubbles/
│       ├── ui/                      # SolPalette, BubbleRailOverlay, HoverPeekTooltip, LinkReaderCard, MicroToolCard, BubblesSettingsActivity
│       ├── bridge/                  # BridgeShellExecutor, FreeformTaskLauncher, BubbleNotificationListenerService, WorkspaceAccessibilityService, ConversationTargetResolver, LinkInterceptActivity, LinkPreloadPool, BubblesQuickSettingsTileService
│       └── controlplane/            # ControlPlaneAuthManager, WorkspaceRepository, BubblesRuntime, BubblesControlPlaneService, LocalHttpControlServer, AdbBroadcastReceiver, WorkspaceEventBus
├── cli/
│   ├── sol_bubbles_client.py        # Shared authenticated HTTP/SSE + ADB base64 client
│   ├── sol-bubble                   # Executable Python 3 CLI
│   └── test_cli_and_mcp.py          # 16/16 automated CLI, security & MCP tests
├── mcp/
│   ├── sol_bubbles_mcp.py           # Zero-dependency Python 3 MCP stdio server (12 tools)
│   └── README.md
├── workflows/
│   ├── sol-workflow                 # Turnkey calm workflows CLI
│   ├── sol_workflows/               # morning_reading, agent_watch, session, companion, transport, cli
│   ├── presets/                     # morning_reading_sample.md
│   ├── integrations/                # mcp_configs.json, SOLOS_BUBBLES_SKILL.md
│   ├── test_workflows.py            # 14/14 automated workflow & SSE tests
│   └── README.md
└── scripts/
    ├── setup_dc1_adb.sh             # Preflight + rollback snapshot + permissions + health/token verification
    └── demo_e2e.sh                  # Live S1-S6 HTTP security guardrails + 5-scenario E2E verification
```
