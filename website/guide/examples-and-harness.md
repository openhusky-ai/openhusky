# Showcase & Coding Harness

OpenHusky includes two first-party reference applications—`openhusky-examples` and `openhusky-harness`—demonstrating end-to-end runtime behavior across e-commerce copilots, multi-tenant B2B support portals, and coding agent workbenches.

---

## 1. Unified Interactive Showcase (`openhusky-examples`)

`OpenHuskyShowcaseApp` hosts two full-stack interactive agents on a single pure JDK 17+ `HttpServer` (`HuskyExecutors.newVirtualOrCachedExecutor()`, auto-enabling JDK 21+ Virtual Threads) with zero external web frameworks:

- **Offline Deterministic Mode (Default)**: Starts with scripted `LlmProvider` implementations (`ScriptedShopLlmProvider`, `ScriptedSupportLlmProvider`) so every tool call, state patch, HITL approval, and OpenTelemetry trace runs deterministically with zero API keys.
- **Live LLM & In-Browser BYOK**: Automatically switches to live execution when environment variables are present, or accepts per-request BYOK headers (`X-OpenHusky-Provider`, `X-OpenHusky-Base-Url`, `X-OpenHusky-Model`, `X-OpenHusky-Api-Key`) without persisting credentials to disk.

### Application 1: HuskyGear Shop Copilot (`/shop/agui/*`, `/shop/api/*`)

- **Parallel Virtual-Thread Tools**: `search_catalog`, `get_product_reviews`, and `check_inventory` run concurrently (`PARALLEL_SAFE`), emitting `openhusky:tool_progress` updates.
- **Live `STATE_DELTA` Storefront Sync**: `highlight_products` and `add_to_cart` emit `ToolResult.okWithState(...)` deltas mapped to RFC 6902 JSON Patches under `/storefront/*`.
- **Mid-Run Steering & Abort**: Dispatches `POST /shop/agui/steer` and `POST /shop/agui/abort`.
- **Fail-Closed HITL Checkout**: `place_order` pauses for user confirmation via `AgUiApprovalBroker` (`POST /shop/agui/approve`).
- **Typed Comparison Matrix**: `POST /shop/api/compare` invokes `session.promptStructured(..., ProductComparison.class)`.

### Application 2: Multi-Tenant Enterprise Support Desk (`/support/agui/*`, `/support/api/*`)

- **Live Tenant Switching**: Switches between **NimbusCloud B2B SaaS** (`Bearer nimbus-cloud:alice`) and **TrailPeak Outdoor Retail** (`Bearer trail-peak:bob`) sharing one `InMemorySessionStore`.
- **Pre-Stream `401` / `403` Enforcement**: `AgUiHttpPrincipalResolver` and `SessionAccessPolicy.TENANT_ISOLATED` reject unauthenticated calls (`401`) and cross-tenant session requests (`403`).
- **Per-Tenant Progressive Skills**: `SupportSkillsFactory` provisions tenant-isolated `SkillRegistry` (`InMemorySkillSource`) playbooks loaded via `load_skill` and `read_skill_resource`.
- **Cross-Session Memory Sidecar**: `CustomerMemorySidecar` pairs `eventListener`, `systemPromptSupplier`, and `@Tool` (`remember_customer_fact`).
- **Typed Ticket Triage**: `POST /support/api/triage` invokes `session.promptStructured(..., TicketTriage.class)`.
- **Live OTel Trace Waterfall**: `InMemoryOtelCollector` captures `invoke_agent`, `chat`, and `execute_tool` spans filtered by tenant.

### Running the Showcase Locally

```bash
# Default offline demo mode (http://127.0.0.1:8080, simulatedToolDelay=550ms)
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java

# Custom port, forced mock mode, and zero simulated tool delay
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java \
  -Dexec.args="--port=9090 --mock --delay-ms=0"
```

**Supported CLI flags (`OpenHuskyShowcaseApp.main`)**:
- `--port=<port>` / `--port <port>` (default `8080`)
- `--delay-ms=<ms>` / `--delay-ms <ms>` (default `550`)
- `--mock` (forces deterministic scripted mode even if API keys are set in the environment)

**Supported Environment Variables (`DemoProviderFactory`)**:
- Unified override: `OPENHUSKY_API_KEY` + optional `OPENHUSKY_PROVIDER` (`openai`, `anthropic`, `deepseek`, `google`/`gemini`), `OPENHUSKY_MODEL`, `OPENHUSKY_BASE_URL`
- Provider-specific fallback order: `OPENAI_API_KEY` (`OPENAI_MODEL`, `OPENAI_BASE_URL`), `ANTHROPIC_API_KEY` (`ANTHROPIC_MODEL`, `ANTHROPIC_BASE_URL`), `DEEPSEEK_API_KEY` (`DEEPSEEK_MODEL`, `DEEPSEEK_BASE_URL`), `GEMINI_API_KEY` (`GEMINI_MODEL`, `GEMINI_BASE_URL`)

---

## 2. Coding Agent Harness (`openhusky-harness`)

`openhusky-harness` is a published (`dev.openhusky:openhusky-harness:0.5.0`) coding agent workbench combining a standard JDK 17+ HTTP daemon (auto-enabling JDK 21+ Virtual Threads) (`HarnessMain` / `HarnessServer`, SQLite WAL + FTS5, AG-UI v1.0) with a React 19 + TypeScript + Tailwind CSS web UI:

- **Sandboxed Workspace Tools**: `LocalHostSandbox` or `LocalOsSandbox` (`--os-sandbox`) paired with `SandboxToolkit` (`read_file`, `glob_files`, `grep_files`, `write_file`, `edit_file`, `shell_exec`).
- **Skills & `AGENTS.md` Mounting**: Discovers `.skills/` and `AGENTS.md` files via `openhusky-skills` and mounts bundled skill resources into the execution plane.
- **Read-Only Delegation**: Exposes a bounded `SubagentTool` (`research_subagent`) using `PermissionPolicy.readOnly()`.
- **Optional MCP & OAuth 2.1 Bridge**: Loads external tools from `mcp.json` (`--mcp-config`) with interactive OAuth 2.1 PKCE support (`HarnessMcpOAuthHandler`).
- **4-Mode `PermissionPolicy` Switcher**: Switches live between `read-only`, `approval-required`, `auto-accept-edits`, and `full-access` (`HarnessPermissionMode`).
- **Session Tree Operations**: Supports `fork()`, `rewindTo()`, FTS5 full-text session search, and mid-session model / `ReasoningEffort` switching.

### Running the Coding Harness

```bash
./mvnw -B -ntp -pl openhusky-harness -am test-compile exec:java \
  -Dexec.mainClass="dev.openhusky.harness.HarnessMain" \
  -Dexec.args="--port 3080 --workspace /tmp/openhusky-harness-ws --os-sandbox"
```

### `HarnessConfig` CLI Flags & Environment Variables

| CLI Flag | Environment Variable | Default | Description |
|---|---|---|---|
| `--host <host>` | `OPENHUSKY_HARNESS_HOST` | `127.0.0.1` | Bind address for `HttpServer`. |
| `--port <port>` | `OPENHUSKY_HARNESS_PORT` | `3080` | HTTP port (`0`–`65535`). |
| `--workspace <dir>` | `OPENHUSKY_HARNESS_WORKSPACE` | Temporary directory | Target workspace root directory. |
| `--db <path>` | `OPENHUSKY_HARNESS_DB` | `<workspace>/.openhusky/studio.db` | SQLite database path. |
| `--skills-dir <dir>` | `OPENHUSKY_HARNESS_SKILLS_DIR` | *(none)* | Additional skill directory (env supports comma-separated paths). |
| `--mcp-config <file>` | `OPENHUSKY_HARNESS_MCP_CONFIG` | *(none)* | Path to `mcp.json` configuration file. |
| `--web-dir <dir>` | `OPENHUSKY_HARNESS_WEB_DIR` | Bundled static assets | Override directory for frontend assets. |
| `--os-sandbox` | `OPENHUSKY_HARNESS_OS_SANDBOX` | `false` | Enables `LocalOsSandbox` (`bwrap` / `sandbox-exec`). |
| `--config-mode <mode>` / `--readonly-config` | `OPENHUSKY_HARNESS_CONFIG_MODE` | `EDITABLE` | `EDITABLE` or `READONLY` UI settings mode. |
| `--settings-file <path>` | `OPENHUSKY_HARNESS_SETTINGS_FILE` | `<workspace>/.openhusky/studio-settings.json` | Persisted provider/model settings file path. |
