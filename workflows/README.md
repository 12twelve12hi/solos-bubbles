# Turnkey Calm Agent Workflows (`workflows/`)

Zero-dependency (Python 3.9+ stdlib + [`cli/sol_bubbles_client.py`](../cli/sol_bubbles_client.py)) calm automation suite and drop-in AI agent integrations for **Daylight DC-1 Sol:OS Bubbles**.

Every workflow reuses the hardened bearer-token transport from `cli/sol_bubbles_client.py`:
- Automatic token resolution (`--token` → `SOLOS_BUBBLES_TOKEN` → `adb shell run-as com.daylight.solos.bubbles cat files/controlplane_token`).
- Strict principal separation between AI (`controlplane_token`) and Operator (`operator_token`).
- Full offline `--dry-run` support across all 4 workflows.
- Automatic `--auto-forward` support for USB/ADB loopback forwarding (`127.0.0.1:8765`).

---

## Architecture Flow

```mermaid
flowchart LR
    A["CLI / Cron / Coding Agent\n(Claude Code, Codex, Antigravity)"] --> B["workflows/sol-workflow\n(sol_workflows/*)"]
    A --> M["mcp/sol_bubbles_mcp.py\n(MCP stdio bridge)"]
    B --> C["cli/sol_bubbles_client.py\n(Bearer Auth + ADB Forward)"]
    M --> C
    C -->|"POST /v1/rpc\nAuthorization: Bearer <token>"| D["DC-1 LocalHttpControlServer\n127.0.0.1:8765"]
    D -->|"GET /v1/events (SSE)\nLast-Event-ID replay"| B
    B --> S["~/.solos-bubbles/companion_state.json\n(focusMode, nudgesPaused, vetoes)"]
```

---

## 1-Liner Recipes

### 1. `morning-reading` — Calm Flynx Reading Queue
Extract URLs from CLI args, Markdown/text lists, or RSS/Atom XML (local file or `https://` feed), deduplicate canonical URLs, quietly stage Flynx Link Bubbles (`readerMode=true`, `collapsed_dock`, `silent_stage`), skip `DISMISSED_BY_USER` vetoes gracefully, and optionally stage a monochrome Reading Checklist:

```bash
# Try immediately offline with the bundled sample list:
./workflows/sol-workflow morning-reading \
  --file workflows/presets/morning_reading_sample.md \
  --with-checklist --dry-run

# Live stage up to 5 links from a Markdown reading list + checklist on DC-1:
./workflows/sol-workflow morning-reading \
  --file workflows/presets/morning_reading_sample.md \
  --limit 5 --with-checklist --auto-forward

# Stage directly from an RSS/Atom feed (local XML or remote URL) or explicit URLs:
./workflows/sol-workflow morning-reading --rss https://hnrss.org/frontpage --limit 4
./workflows/sol-workflow morning-reading --urls https://daylightcomputer.com/product https://calmtech.com/
```

### 2. `agent-watch` — Veto-Aware Progress Bubble for Any Command or Agent
Wrap any build, test suite, script, or coding agent. Stages a quiet `agent_progress` bubble (`running`, `collapsed_dock`), throttles milestone updates, listens live on `GET /v1/events` so human dismissal (`bubble_dismissed_by_human`) stops further mutations immediately without killing your command, and finishes cleanly with `done` or `needs_human` (`subtle_nudge`):

```bash
# Dry-run smoke check:
./workflows/sol-workflow agent-watch --title "Smoke" --dry-run -- echo "step 1"

# Watch a Gradle build / test suite on DC-1:
./workflows/sol-workflow agent-watch \
  --title "Gradle Test" \
  --agent-id gradle-watcher \
  --auto-forward \
  -- ./gradlew :core-state:test

# Escalate to `needs_human` if stdout/stderr asks for approval or hits a blocker:
./workflows/sol-workflow agent-watch \
  --title "Codex Refactor" \
  --need-human-regex "approval required|confirm|manual review" \
  -- codex exec "refactor parser and run tests"
```

### 3. `session` — Calm Workspace Orchestrator
One-command calm workspaces tailored for Daylight LivePaper:

```bash
# Research: Flynx reference links + Research Scratchpad micro-tool
./workflows/sol-workflow session start research \
  --topic "LivePaper Optics" \
  --url https://daylightcomputer.com/product \
  --dry-run

# Deep-Read: switches Focus Mode -> `reading` (if operator token available) + Flynx links
./workflows/sol-workflow session start deep-read \
  --file workflows/presets/morning_reading_sample.md \
  --operator-token "$SOLOS_BUBBLES_OPERATOR_TOKEN"

# Review: stages PR/spec link + monochrome Review Checklist (Security, Edge Cases, Tests, Docs)
./workflows/sol-workflow session start review \
  --topic "PR #42 Control Plane" \
  --url https://github.com/example/solos-bubbles/pull/42

# Clear ephemeral AI-staged bubbles cleanly when finished
./workflows/sol-workflow session clear
```

### 4. `companion-daemon` — Reactive SSE Listener & Human Signal Tracker
Subscribes to `GET /v1/events` with automatic `Last-Event-ID` reconnect resilience, maintains an atomic JSON state file tracking `focusMode`, `nudgesPaused` (`true` in `reading`/`writing`/`dnd`), `dismissedBubbles`, `expandedBubbles`, and `pinnedBubbles`, and optionally triggers a shell hook on every event:

```bash
# Dry-run config preview:
./workflows/sol-workflow companion-daemon --dry-run

# Live companion writing state to ~/.solos-bubbles/companion_state.json + custom hook:
./workflows/sol-workflow companion-daemon \
  --auto-forward \
  --on-event-cmd 'echo "[DC-1] $SOLOS_EVENT_TYPE focus=$SOLOS_FOCUS_MODE paused=$SOLOS_NUDGES_PAUSED"'

# Bounded run (e.g. for scripts/testing):
./workflows/sol-workflow companion-daemon --max-events 10 --emit-events
```

Hook commands receive the full event JSON on `stdin` and environment variables:
`SOLOS_EVENT_ID`, `SOLOS_EVENT_TYPE`, `SOLOS_BUBBLE_ID`, `SOLOS_FOCUS_MODE`, `SOLOS_NUDGES_PAUSED`, `SOLOS_STATE_FILE`.

---

## Shared Global Flags

All flags below work **before or after** the subcommand:

| Flag | Env Var / Default | Purpose |
|---|---|---|
| `--url` / `--control-plane-url` | `SOLOS_BUBBLES_URL` (`http://127.0.0.1:8765/v1/rpc`) | Control-plane RPC endpoint (SSE `/v1/events` derived automatically) |
| `--token` | `SOLOS_BUBBLES_TOKEN` or ADB `run-as` | AI bearer token |
| `--operator-token` | `SOLOS_BUBBLES_OPERATOR_TOKEN` or ADB `run-as` | Operator bearer token (`session start deep-read` focus switch) |
| `--agent-id` | `SOLOS_BUBBLES_AGENT_ID` (`sol-workflow`) | Agent identity in `X-Agent-Id` & `caller.agentId` |
| `--auto-forward` | `false` | Auto-runs `adb forward` if loopback HTTP is refused |
| `--serial` | `ADB_SERIAL` / `ANDROID_SERIAL` | Target DC-1 serial (e.g. `JMBR00380` or `JMBR00405`) |
| `--dry-run` | `false` | Prints planned JSON-RPC payloads without contacting DC-1 |

---

## Drop-In AI Agent Setup

Ready-to-paste JSON blocks live in [`integrations/mcp_configs.json`](integrations/mcp_configs.json) and the portable calm co-agency skill prompt lives in [`integrations/SOLOS_BUBBLES_SKILL.md`](integrations/SOLOS_BUBBLES_SKILL.md).

### Claude Code
Copy the `claude_code.config` block from [`integrations/mcp_configs.json`](integrations/mcp_configs.json) into `.mcp.json` (or run):

```bash
claude mcp add-json solos-bubbles '{
  "command": "python3",
  "args": ["/ABS/PATH/TO/solos-bubbles/mcp/sol_bubbles_mcp.py"],
  "env": {
    "SOLOS_BUBBLES_URL": "http://127.0.0.1:8765/v1/rpc",
    "SOLOS_BUBBLES_AGENT_ID": "claude-code",
    "SOLOS_BUBBLES_AUTO_ADB_FORWARD": "1"
  }
}'
```

Optional: copy `workflows/integrations/SOLOS_BUBBLES_SKILL.md` into `.claude/skills/solos-bubbles/SKILL.md` (or reference it from `CLAUDE.md`).

### Claude Desktop
Paste `claude_desktop.config.mcpServers["solos-bubbles"]` from [`integrations/mcp_configs.json`](integrations/mcp_configs.json) into `~/Library/Application Support/Claude/claude_desktop_config.json`.

### Codex CLI (`~/.codex/config.toml`)
Add this TOML block to `~/.codex/config.toml`:

```toml
[mcp_servers.solos-bubbles]
command = "python3"
args = ["/ABS/PATH/TO/solos-bubbles/mcp/sol_bubbles_mcp.py"]

[mcp_servers.solos-bubbles.env]
SOLOS_BUBBLES_URL = "http://127.0.0.1:8765/v1/rpc"
SOLOS_BUBBLES_AGENT_ID = "codex-cli"
SOLOS_BUBBLES_AUTO_ADB_FORWARD = "1"
```

### Antigravity
1. Paste `antigravity.config.mcpServers["solos-bubbles"]` from [`integrations/mcp_configs.json`](integrations/mcp_configs.json) into your Antigravity MCP server config.
2. Copy [`integrations/SOLOS_BUBBLES_SKILL.md`](integrations/SOLOS_BUBBLES_SKILL.md) to `~/.agents/skills/solos-bubbles/SKILL.md` so Antigravity automatically follows calm LivePaper co-agency rules.

---

## Testing

```bash
python3 -m unittest -v workflows/test_workflows.py
```
