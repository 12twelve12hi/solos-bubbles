# Sol:OS Calm, Human + AI-Controllable Bubbles System — Architecture

> **Target Hardware:** Daylight Computer DC-1 (`vext_jagar`, MediaTek MT8781 octa-core, 8 GB RAM, Android 13 / API 33)
> **Display:** 10.5" 4:3 Custom Reflective / Transflective **LivePaper LCD** — 1200×1600 physical, **1184×1584 active logical viewport** (+8px bezel-ink inset), native **60–120Hz** fluid refresh, **8-bit grayscale (256 levels)**. Never treated as E-Ink/EPD: zero waveforms, zero ghosting, zero `ACTION_REFRESH_SCREEN` workarounds, zero artificial pauses.
> **Schema Contract:** [`schema/bubbles-api.json`](./schema/bubbles-api.json)

---

## 1. Step 0 Discovery & Implementation Path Decision (Path A vs. Path B)

### 1.1 Environment & Device Recon Summary
Verified across local host discovery and `@device-scout`'s DC-1 platform audit:
- **Host Repositories:** No writable/buildable AOSP / Sol:OS source tree exists locally (only a read-only AOSP reference mirror is available locally; full AOSP builds run on the remote Daylight build server).
- **DC-1 Platform Build:** Android 13 (`ro.build.version.release=13`, API 33, `Daylight/vext_jagar/jagar:13/TP1A.220624.014/...`), Kernel `Linux 5.10.198`, 7,922 MB RAM, `DisplayMetrics.density` varies across units (`270 dpi` / `1.6875x` on Sol:OS dev units, `200 dpi` / `1.25x` on stock consumer units — all layout geometry must scale dynamically via `dp`).
- **Live Hardware Connectivity Note:** During Phase 1 recon, both `rooted 3` (`JMBR00380`) and `rooted 4` (`JMBR00405`) were offline/unplugged; static inspection of the pulled DC-1 `/system/system_ext/priv-app/MtkSystemUI/MtkSystemUI.apk` (API 33) + local DC-1-geometry Android 13 AVDs (`conjure-dc1`: `1184×1584 @ 270dpi`, API 33) + verified `solos-contextual-qs` / `sol-shim` manifests ground every API choice. Live `am start --windowingMode 5`, `dumpsys shortcut`, and `getevent -pl` checks are scheduled for Phase 2 on-device / AVD validation.
- **MtkSystemUI WM Shell Findings (`MtkSystemUI.apk`):**
  - Ships stock AOSP 13 `com.android.wm.shell.freeform.FreeformTaskListener`, `SplitScreenController`, and `com.android.wm.shell.bubbles.BubbleController` (34 classes).
  - `com.android.wm.shell.TaskView` / `TaskOrganizer` require SystemUI platform signature (`MANAGE_ACTIVITY_TASKS`), making direct `TaskView` embedding unavailable to non-platform-signed APKs.

### 1.2 Path Verdict: **Path B — Privileged / ADB-Provisioned Android 13 Userspace System App**

| Dimension | Path A (AOSP SystemUI / WM Shell Fork) | **Path B (Privileged / Userspace App on Android 13) — SELECTED** |
|---|---|---|
| Local build & iteration | Blocked locally (no local writable AOSP tree; requires remote build server + flashing) | Compiles in seconds via Gradle 8.14.6 / JDK 17 (`:core-state:test`, `:app:assembleDebug`) |
| Deployment on DC-1 fleet | Requires flashing `/system_ext` partition | Installs cleanly on stock and rooted (`su 0`) DC-1 tablets via `adb install` + zero-tap ADB permission grant script |
| Freeform & Multi-Window | Direct WM Shell `TaskView` | Android 13 Freeform (`WINDOWING_MODE_FREEFORM = 5` + `ActivityOptions.setLaunchBounds` + root/ADB helper `am start --windowingMode 5 --bounds` / `am task resize`) |
| Overlay Rail, Micro-Tools & Link Reader | Native SystemUI window | `TYPE_APPLICATION_OVERLAY` / `TYPE_ACCESSIBILITY_OVERLAY` (`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL`) + hardware-accelerated Compose/Views at 60–120Hz |
| Conversation & Link Hooks | Internal `NotificationManager` | `NotificationListenerService` + `ShortcutInfo`/`LocusId` + deep-link URI resolvers + transparent `ACTION_VIEW` (`http`/`https`) Link Interceptor |
| Forward Compatibility | Locked to custom AOSP fork | `:core-state` + JSON-RPC schema decouples business logic so a future Path A WM Shell `TaskView` driver can swap into `bridge/` without changing UI, CLI, or MCP |

**Decision:** Lock **Path B** with a clean `bridge/` abstraction seam so future Sol:OS AOSP builds can optionally swap `FreeformTaskLauncher` for a platform-signed `TaskView` backend with zero changes to `:core-state`, `schema/bubbles-api.json`, `cli/`, or `mcp/`.

---

## 2. Four First-Class Bubble Archetypes (Unified State Engine)

All four bubble types share a single state schema (`BubbleState`), the same Monochrome Bubble Rail, the same Wacom stylus hover-peek tooltip, the same Human-AI Co-Agency gatekeeper, dismissal-veto memory, and bounded audit log:

1. **App Bubble (`kind = "app"`):** Any Android app (e.g., Obsidian, Notes, Calculator, Calendar, Reader) staged in the rail and expanded as a bounded Android 13 Freeform Floating Card or 4:3 Side Sheet.
2. **Targeted Conversation Bubble (`kind = "conversation"`):** Jumps straight into a specific messaging thread (e.g., Telegram, Signal, Gmail, Messages) via three resolution tiers:
   - *Tier 1 (Active Notification):* `NotificationListenerService` extracts `Notification.EXTRA_CONVERSATION_TITLE`, `MessagingStyle`, `shortcutId`, `LocusId`, unread count, and `contentIntent` (strictly privacy-filtered — message bodies are never leaked to AI workspace snapshots).
   - *Tier 2 (On-Demand Cached Shortcuts / LocusId):* `LauncherApps.getShortcuts` (when host-permitted) or rooted `su 0` `dumpsys shortcut` bridge for non-notified recent threads.
   - *Tier 3 (Deep-Link Fallback):* Standardized URI templates (`tg://openmessage?user_id=...`, `mailto:...`, app-specific intent URIs).
3. **Flynx-Style Link Bubble (`kind = "link"`):** Calm background web reading tailored for DC-1 LivePaper:
   - **Zero-Interruption Capture:** Transparent `LinkInterceptActivity` registers `ACTION_VIEW` (`http`/`https`) — usable as default browser or via "Open as Link Bubble" — plus `ACTION_SEND` (`text/plain` Share sheet). Tapping a link inside Feedly, Reader, Telegram, or Obsidian queues the URL into `collapsed_dock` and exits in `<16ms` without pulling focus from the reading app.
   - **Battery-Safe Background Preload Pool (`LinkPreloadPool`):** Capped at max 2 concurrent background WebViews on MT8781. Once `onPageFinished` fires, an injected Readability-style extractor pulls `{title, finalUrl, domain, cleanHtml, readingTimeMin}` and immediately calls `WebView.onPause()` + JS freeze (`loadState: queued -> loading -> ready -> hibernated`, or `error`).
   - **Rail Status Progression:** `loading` renders a crisp monochrome progress ring / diagonal hatch on the pill; `ready` switches to a high-contrast domain monogram or monochrome favicon with a subtle unread dot; `error` shows a clean `!` outline glyph.
   - **Calm Monochrome Reader Mode (Default):** Expanding a Link Bubble opens a crisp Sol:OS native card (`--os-0` paper ground, `--os-900` typography, zero ads/color clutter) with one-tap header controls: **Reader ↔ Full WebView**, **Side Sheet** (ideal for 4:3 reading + note-taking side-by-side), **Open in External Browser**, and **Dismiss**.
   - **Multi-Link Queue & Hover Peek:** Humans (or AI via `bubbles.open_link`) can queue multiple links quietly. Hovering the Wacom EMR stylus over a Link Bubble pill shows `{title, domain, loadState, readingTimeEstimate?, origin}` without interrupting the active app.
4. **Ephemeral Micro-Tool / Agent Bubble (`kind = "micro_tool"`):** Lightweight native Compose overlay cards (`timer`, `scratchpad`, `checklist`, `agent_progress`, `quick_capture`, `custom_card`) rendered directly by `:app` with zero external Activity startup cost — ideal for AI progress trackers, quick capture notes, or checklists.

---

## 3. Android 13 APIs, Privileges & Hybrid Compatibility Rules

### 3.1 Exact Android 13 (API 33) APIs & Zero-Tap Provisioning
- **Freeform Windowing:**
  - `ActivityOptions.setLaunchBounds(Rect)` + reflective `setLaunchWindowingMode(WINDOWING_MODE_FREEFORM = 5)` + `Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT`.
  - Root/ADB helper fallback (`su 0` or shell bridge): `settings put global enable_freeform_support 1`, `settings put global force_resizable_activities 1`, `settings put global enable_non_resizable_multi_window 1`, `am start --windowingMode 5 --bounds L,T,R,B ...`, `am task resize <taskId> L T R B`.
- **Overlay Surface (`WindowManager`):**
  - `TYPE_APPLICATION_OVERLAY` (granted via `adb shell appops set com.daylight.solos.bubbles SYSTEM_ALERT_WINDOW allow`).
  - Collapsed Rail & Hover Peek use `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_LAYOUT_IN_SCREEN | FLAG_HARDWARE_ACCELERATED`.
  - Interactive Micro-Tool / Link Reader text inputs temporarily drop `FLAG_NOT_FOCUSABLE` only while an input field holds focus, restoring it immediately on blur/dismiss.
- **Notification & Conversation Bridge:** `NotificationListenerService` (`adb shell cmd notification allow_listener com.daylight.solos.bubbles/.bridge.BubbleNotificationListenerService`).
- **Workspace Context Observer:** `AccessibilityService` listening **only** to `TYPE_WINDOW_STATE_CHANGED` (`canRetrieveWindowContent="false"`), merged non-destructively into `enabled_accessibility_services`.
  - **Hard DC-1 Latency Invariant:** NEVER set `FLAG_REQUEST_TOUCH_EXPLORATION_MODE` or `FLAG_REQUEST_FILTER_KEY_EVENTS` (preserves `<16ms` Bluetooth keyboard latency).
  - Fallback if A11y disabled: `UsageStatsManager` (`appops set ... GET_USAGE_STATS allow`).

### 3.2 Hybrid Compatibility Rule for Non-Resizable Apps
Some Android apps declare `android:resizeableActivity="false"`, lock orientation (`screenOrientation="portrait"`), or use `documentLaunchMode="never"` / `singleTask`:
1. **Detection:** `FreeformTaskLauncher` inspects resolved `ActivityInfo` metadata before launching and queries whether `enable_non_resizable_multi_window` / `force_resizable_activities` is enabled.
2. **Tiered Behavior:**
   - **Resizable apps (or force-resizable enabled on DC-1):** Launch directly into bounded `WINDOWING_MODE_FREEFORM` (Floating Card `420×540dp` or 4:3 Side Sheet `48%` width).
   - **Non-resizable apps when forced freeform fails or clips:** Automatically switch to **Hybrid Docked Fallback** — keep the app represented as a calm pill on the Bubble Rail, expand via full-screen quick-switch with a persistent 1-tap **"Return to `<previous app>`"** edge chip on the rail, and emit warning `TARGET_NOT_RESIZABLE_FALLBACK` in the RPC response & audit log so AI callers know why geometry wasn't strictly bounded.
   - **Multi-instance / `documentLaunchMode`:** For apps with `singleTask` / `singleInstance`, reuse the existing `taskId` rather than spawning conflicting stacks; for `multiple` / `intoExisting`, track `(canonicalKey -> taskId)` in `BubbleState.taskId`.

---

## 4. Failure Modes & Mitigations (DC-1 Specific)

| Failure Mode | Root Cause on Android 13 / DC-1 | Architectural Mitigation |
|---|---|---|
| **IME Occlusion** | Soft keyboard (`com.daylightcomputer.virtualkeyboard` or Gboard) covers bottom-anchored floating cards or pushes the Bubble Rail off-screen. | Observe `WindowInsets.Type.ime()` via `OnApplyWindowInsetsListener`. Automatically translate expanded floating cards upward above the IME inset, clamp `offsetY`, and set `typingActive = true` (which suppresses AI `active_present` interruptions). |
| **Back-Gesture Conflicts** | Android 13 system edge-back gesture overlaps left/right edge Bubble Rail and auto-tuck 4–6dp handle. | Call `View.setSystemGestureExclusionRects()` strictly around the compact rail handle bounds (capped well below Android's 200dp vertical exclusion limit), and default the rail handle to the upper-middle vertical band (`y = 25%..55%`) away from thumb edge-back zones. |
| **Wacom EMR Stylus Hover & Palm Rejection** | Resting palm while writing with the Wacom EMR pen (`/dev/input/event4`) could accidentally trigger the edge rail; hovering pen needs instant peek without stealing ink focus. | 1) Detect `TOOL_TYPE_STYLUS` / `ACTION_HOVER_ENTER/MOVE/EXIT` on the rail to show a non-focusable `HoverPeekTooltip`. 2) While Wacom proximity is active (`BTN_TOOL_PEN` / stylus down on canvas), set `stylusActive = true`, auto-tuck the rail to a 4dp passive strip, and reject `TOOL_TYPE_PALM` or `MotionEvent.FLAG_CANCELED` touch events on the rail. |
| **Multi-Instance Task Stacking** | Launching multiple freeform apps or repeated AI `open_app` calls spawns zombie duplicate tasks and drains MT8781 RAM. | Deduplicate by `BubbleTarget.canonicalKey()` (including canonicalized URLs stripping `utm_*`/fragments for Link Bubbles). Enforce **max 5 docked bubbles** (overflow drawer beyond 5) and **max 2 simultaneously expanded surfaces**. Collapse automatically hibernates WebViews (`onPause()`) and moves background freeform tasks out of foreground focus (`isHibernated = true`). |
| **Bluetooth Keyboard Shortcuts** | Keyboard users expect instant `<16ms` muscle-memory navigation (`Meta+B`, `Meta+1..5`, `Esc`). | Handle shortcut dispatch inside focused overlay views and optional Sol:OS keybinding hook (`Meta+B` toggles rail expand/tuck, `Meta+1..5` toggles bubble slots 1–5, `Esc` collapses active floating card/sheet back to rail) without ever enabling `FLAG_REQUEST_FILTER_KEY_EVENTS`. |

---

## 5. Monochrome UI Wireframes & State Transitions

### 5.1 Official Sol:OS LivePaper Visual Language
- **Ground & Surfaces:** `--os-0` (`#FFFFFF`) paper card ground, `--os-50` (`#F7F7F7`) rail pill surface, `--os-150` (`#F5F5F5`) recessed tracks.
- **Borders & Ink (Zero Blur, Zero Heavy Shadows):** `1dp` `--os-100` (`#DCD5C9`) hairlines for docked surfaces; `1.5–2dp` `--os-900` (`#1A1A1A`) or `--os-1000` (`#000000`) solid borders for active floating cards and focus rings.
- **Status Encoding without Color:** Pure geometry + pattern fills (`idle`: thin outline; `loading`: monochrome arc/progress ring; `running`: diagonal hatch fill; `needs_human`: inverted `--os-900` pill with `--os-0` glyph; `unread_count`: crisp numeral badge; `done`: solid check tick; `error`: outlined `!`).
- **Fluid 60–120Hz Motion:** `140ms` ease-out (`cubic-bezier(0.22, 0.61, 0.36, 1)`) for tuck/expand/peek; zero flash clears.

### 5.2 Wireframes (DC-1 4:3 Portrait `1184×1584` & Landscape `1584×1184`)

```text
  AUTO-TUCKED (Reading/Inking)             DOCKED RAIL + STYLUS HOVER PEEK
+------------------------------+         +--------------------------------------+
|  Foreground App (Reader)     |         |  Foreground App (Reader)             |
|                              |         |                                      |
|  The transflective LivePaper |         |                      +-------------+ |
|  panel reflects ambient      |         |  +-----------------+ | [N] Notes   | |
|  light without blue...     [||         |  | LivePaper Arch  | | [A] Alice 2 | |
|                             4dp        |  | example.com     | | [L] ◐ 45%   |<-- Stylus Hover
|                             tab        |  | loading · 4m    | | [T] Timer   | |
|                              |         |  | by: research-ai | | [+] ···     | |
|                              |         |  +-----------------+ +-------------+ |
+------------------------------+         +--------------------------------------+

  EXPANDED LINK BUBBLE (SIDE SHEET — 4:3 SPLIT)
+-------------------------------------------------------------------------------+
|  Foreground App (Obsidian Notes)     |  [Reader | Web | Float | Ext | X]      |
|                                      |  -----------------------------------   |
|  # LivePaper Research Notes          |  LivePaper Architecture Deep Dive      |
|  - Zero EPD waveforms                |  example.com · 4 min read · Reader     |
|  - 256 grayscale levels              |                                        |
|  - Stylus hover peek on rail         |  Reflective LCD pixels switch at       |
|                                      |  60-120Hz without electrophoretic      |
|                                      |  particles, enabling fluid motion...   |
+-------------------------------------------------------------------------------+
```

### 5.3 Bubble & Rail Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> Queued: Human tap (Link/App) or AI open_* RPC
    Queued --> CollapsedDock: Gatekeeper ALLOW / DOWNGRADE\n(Link preloads in background -> hibernated)
    Queued --> Overflow: Docked count == 5
    Queued --> RejectedVeto: DismissalMemory active\n(DISMISSED_BY_USER)

    CollapsedDock --> HoverPeek: Wacom Stylus ACTION_HOVER_ENTER\n(Non-focusable tooltip only)
    HoverPeek --> CollapsedDock: ACTION_HOVER_EXIT

    CollapsedDock --> ExpandedFloating: Tap pill / Meta+1..5 / AI active_present (allowed)
    CollapsedDock --> ExpandedSideSheet: Side-sheet toggle / 4:3 split gesture
    ExpandedFloating --> ExpandedSideSheet: Dock to edge (4:3 split)
    ExpandedSideSheet --> ExpandedFloating: Undock to floating card
    ExpandedFloating --> FullScreen: Expand full / External browser
    ExpandedSideSheet --> FullScreen: Expand full / External browser

    ExpandedFloating --> CollapsedDock: Esc / Tap rail / Minimize\n(Hibernate WebView/task)
    ExpandedSideSheet --> CollapsedDock: Esc / Tap rail / Minimize\n(Hibernate WebView/task)

    CollapsedDock --> Dismissed: Swipe away / X button
    ExpandedFloating --> Dismissed: Close button
    ExpandedSideSheet --> Dismissed: Close button
    Dismissed --> [*]: Record DismissalMemory\n(30m cooldown + session veto)
```

---

## 6. Human-AI Co-Agency & Control Plane Architecture

### 6.1 Three-Tier Autonomy Gatekeeper (`:core-state`)
1. **`silent_stage` (Default for all AI calls):** Docks a bubble quietly into `collapsed_dock` (or `overflow` if 5 slots are full) with `isHibernated = true`. Zero focus theft.
2. **`subtle_nudge`:** Stages the bubble and updates its monochrome `statusGlyph` + `shortCaption` briefly on the rail without expanding a card.
3. **`active_present`:** Requests expansion to `expanded_floating` or `expanded_side_sheet`. Strictly gated by **all** of:
   - Agent holds `full_control` permission AND `allowActivePresent = true`.
   - `focusMode == off` (any `reading`, `writing`, or `dnd` mode automatically downgrades to `silent_stage` with warning `DOWNGRADED_TO_SILENT_STAGE`).
   - `stylusActive == false` and `typingActive == false` (active inking or typing downgrades to `silent_stage`).
   - Target has no active `DismissalMemory` veto (otherwise rejected outright with `DISMISSED_BY_USER` + `retryAfterMs`).

### 6.2 Human Supremacy, Privacy & Auditability
- **Human Veto Memory:** Dismissing an AI-staged bubble suppresses re-staging of that canonical target (`packageName`, `conversationKey`, or tracking-stripped canonical URL) for the remainder of the session + a 30-minute cooldown. Re-opening manually as a human clears the veto.
- **Privacy Filter:** `WorkspaceSnapshot.foregroundApp` exposes only `{packageName, appLabel, activityClass, category, isPrivacyFiltered: true}` — never raw screen text, keystrokes, or message bodies.
- **Per-Agent Permission Levels:** `read_only`, `stage_only`, `full_control`, optionally scoped to `allowedPackages` and `maxStagedBubbles`.
- **Bounded Audit Ring Buffer:** Last 256 actions (actor, agentId, method, requested vs. effective autonomy tier, outcome, errorCode, reason) inspectable in `BubblesSettingsActivity` and via `bubbles.get_audit_log`.

### 6.3 Control Plane Transports
1. **Loopback HTTP JSON-RPC + Event Stream (`127.0.0.1:8765`):** Strictly localhost-only (`adb forward tcp:8765 tcp:8765` for host agents).
2. **ADB Broadcast Bridge (`com.daylight.solos.bubbles.ACTION_RPC`):** Zero-network fallback over USB/Wireless ADB.
3. **CLI (`cli/sol-bubble`) & MCP Server (`mcp/sol_bubbles_mcp.py`):** Thin zero-dependency Python 3 adapters exposing all 11 `bubbles.*` primitives (`get_workspace`, `list_available_targets`, `open_app`, `open_conversation`, `open_link`, `open_micro_tool`, `set_presentation`, `update_status`, `dismiss`, `clear_ai_staged`, `apply_workspace_preset`, plus `get_audit_log`).

---

## 7. Multi-Module Project Layout

```text
solos-bubbles/
├── ARCHITECTURE.md                  # This document
├── schema/
│   └── bubbles-api.json             # Formal JSON Schema (Draft 2020-12)
├── core-state/                      # Pure Kotlin/JVM module (fast host unit tests)
│   └── src/main/kotlin/com/daylight/solos/bubbles/core/
│       ├── model/BubbleModels.kt    # BubbleState (app|conversation|link|micro_tool), WorkspaceSnapshot
│       ├── engine/BubbleStateEngine.kt
│       ├── policy/AutonomyGatekeeper.kt
│       ├── audit/AuditRingBuffer.kt
│       └── rpc/ControlPlaneProtocol.kt
├── app/                             # Android 13 (API 33) DC-1 APK module
│   └── src/main/kotlin/com/daylight/solos/bubbles/
│       ├── ui/                      # SolPalette, BubbleRailOverlay, HoverPeekTooltip, LinkReaderCard, MicroToolCard, BubblesSettingsActivity
│       ├── bridge/                  # FreeformTaskLauncher, BubbleNotificationListenerService, WorkspaceAccessibilityService, ConversationTargetResolver, LinkInterceptActivity, LinkPreloadPool
│       └── controlplane/            # BubblesControlPlaneService, LocalHttpControlServer, AdbBroadcastReceiver, WorkspaceEventBus
├── cli/
│   └── sol-bubble                   # Executable Python 3 CLI over HTTP or ADB
└── mcp/
    ├── sol_bubbles_mcp.py           # Zero-dependency Python 3 MCP stdio server
    └── README.md
```
