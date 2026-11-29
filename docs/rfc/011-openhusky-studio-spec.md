# RFC-011: `openhusky-studio` — DeepSeek-Harness-Aligned Web Workbench (Pure JDK 21 Daemon + React/Vite/TS Frontend)

- **Status**: Approved for Implementation
- **Target Modules**:
  - `openhusky-agui` (tiny backward-compatible `AgUiRunner.Builder#sessionResolver` extension so stateful multi-profile/session hosts supply live `AgentSession` handles)
  - `openhusky-studio` (**NEW** reference application module: Pure JDK 21 HTTP/AG-UI Daemon + `openhusky-studio/web/` React 19 + Vite + TypeScript + Tailwind CSS frontend compiled into `openhusky-studio/src/main/resources/static/`)
- **Architectural Constraints**:
  - Backend: Pure Java 21 LTS (`com.sun.net.httpserver.HttpServer` + Virtual Threads + `ReentrantLock` + `openhusky-ai`, `openhusky-session-sqlite`, `openhusky-core`, `openhusky-mcp`, `openhusky-skills`, `openhusky-sandbox`, `openhusky-agui`). **ZERO Spring Boot, Tomcat, Jetty, Servlet API, Netty, or Project Reactor** (enforced via `StudioArchitectureGuardrailTest`).
  - Frontend: Standard Node/pnpm React + Vite + TypeScript + Tailwind workspace in `openhusky-studio/web/`, building static assets into `openhusky-studio/src/main/resources/static/`. Default `./mvnw test` MUST stay 100% pure JDK 21 offline (zero Node execution during Maven test).

---

## 1. Small Core Seam (`openhusky-agui`)

### `AgUiRunner.Builder#sessionResolver`
Add an optional resolver on `AgUiRunner.Builder`:
```java
public Builder sessionResolver(BiFunction<AgUiRunInput, Principal, AgentSession> sessionResolver)
```
- Default behavior when omitted: `(input, principal) -> runtime.openSession(input.effectiveThreadId(), principal)` (100% backward compatible).
- When supplied (e.g., by `openhusky-studio`), `AgUiRunner.run(...)` calls `sessionResolver.apply(input, principal)` so each thread retains its active Profile (`coding-ops` vs `business-support`), live hot-switched `ModelSpec` / `ReasoningEffort`, and live hot-switched `PermissionPolicy` across turns and even mid-run!
- Also expose `public boolean isRunning(String threadId)` on `AgUiRunner` for live UI status indicators.

---

## 2. Backend Design (`openhusky-studio`, package `dev.openhusky.studio`)

### 2.1 Maven Wiring
- Register `<module>openhusky-studio</module>` in root `pom.xml` after `openhusky-sandbox` and before `openhusky-examples`, and add `dev.openhusky:openhusky-studio` to `<dependencyManagement>`.
- `openhusky-studio/pom.xml` compile dependencies:
  - `openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`, `openhusky-core`, `openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, `openhusky-sandbox`, `jackson-databind`, `slf4j-api`, `logback-classic` (runtime/compile for standalone CLI daemon).
- Test dependencies: `junit-jupiter`, `archunit-junit5`.

### 2.2 Built-in Demo & Real LLM Provider Registry (`StudioModelRegistry`)
Auto-discovers available providers from environment variables (or explicit `StudioConfig`) WITHOUT ever logging or exposing API keys:
- **Google Gemini** (`GOOGLE_AI_STUDIO_API_KEY`): registers `gemini-4-hydrogen`, `gemini-3.8-flash`, `gemini-4-argon`.
- **LiteLLM / OpenAI-Compatible** (`LITELLM_BASE_URL` + `LITELLM_API_KEY`, or `OPENAI_API_KEY`): registers configured models (defaulting to `gpt-4o-mini` for OpenAI, or `LITELLM_MODELS` comma-separated / `deepseek-v4-1-flash-1017`, `zai-glm-5-3-flash` for LiteLLM).
- **Anthropic** (`ANTHROPIC_API_KEY`): registers `claude-sonnet-4-5`.
- **Built-in Deterministic Demo Provider (`demo-mock`)**: ALWAYS registered as fallback (and selectable in UI or tests!) so `openhusky-studio` can be launched, clicked through, and tested offline with ZERO API keys — streams realistic thinking deltas, invokes real tools (`load_skill`, `write_file`, `edit_file`, `shell_exec`, or `add_to_cart`) to demonstrate HITL approvals, colored diffs, workspace file updates, and `STATE_DELTA`!
- Default model selection: prefers real provider (`gemini-4-hydrogen` -> LiteLLM -> OpenAI -> Anthropic) when env keys are present, otherwise `demo-mock`.

### 2.3 Two Orthogonal Profiles (`StudioProfile`)
Demonstrates that Business Agents and Coding Agents run on the exact same runtime:

1. **`coding-ops` ("Coding & Ops Workbench")**:
   - Execution Plane: `LocalHostSandbox` (or `LocalOsSandbox` when configured) bound to `config.workspaceDir()` (defaults to a safe temporary or user-specified workspace directory).
   - Control Plane:
     - `SkillRegistry` loading user-configured skill directories + built-in sample skills (`quote-calculator` with `scripts/calc_quote.sh`, `code-review` SOP), mounted into sandbox `.skills/` via `sandbox.mountBundles(".skills", skills.exportAllFiles())`.
     - `InstructionLoader.load(workspaceDir, workspaceDir)` (`AGENTS.md`).
     - `SkillToolkit.builder(skills).workspacePathResolver(m -> ".skills/" + m.name()).build()`.
     - `SandboxToolkit.tools(sandbox)` (all 6 `pi-coding-agent` tools: `read_file`, `glob_files`, `grep_files`, `write_file`, `edit_file`, `shell_exec`).
     - Read-only `SubagentTool` (`research_subagent`, `PermissionPolicy.readOnly()` with `read_file`/`glob_files`/`grep_files`/`load_skill`/`read_skill_resource`, supporting `session_id` resume!).
     - Optional `McpToolkit` if `mcp.json` is configured.
     - `OutputOffloadToolInterceptor` + `DoomLoopGuardInterceptor`.
   - Default permission mode: `approval-required` (`PermissionPolicy.requireApprovalForWrites()`).

2. **`business-support` ("E-Commerce Support Agent")**:
   - **Zero Shell / Zero Filesystem Tools** (proving strict capability isolation!).
   - Built-in `SkillRegistry` with `return-policy` SOP + `references/refund-matrix.md`.
   - Pure Java `@Tool` business services:
     - `lookup_product` (`readOnly = true`, `PARALLEL_SAFE`)
     - `lookup_order` (`readOnly = true`, `PARALLEL_SAFE`)
     - `add_to_cart` (`readOnly = false`, returns `ToolResult.okWithState(..., "cart", ...)` emitting live RFC 6902 `STATE_DELTA`!)
     - `issue_refund` (`readOnly = false`, updates `"refunds"` state namespace!)
   - Default permission mode: `approval-required` (`PermissionPolicy.requireApprovalForWrites()`).

### 2.4 Permission Modes (`StudioPermissionMode`)
4 standard modes switchable live per session:
- `read-only` -> `PermissionPolicy.readOnly()`
- `approval-required` -> `PermissionPolicy.requireApprovalForWrites()`
- `auto-accept-edits` -> `PermissionPolicy.failClosed().allowReadOnlyTools().allow("write_file", "edit_file").requireApproval("shell_exec", "add_to_cart", "issue_refund").build()` (or `defaultWriteDecision(REQUIRE_APPROVAL)` with `allow("write_file", "edit_file")`)
- `full-access` -> `PermissionPolicy.allowAll()`

### 2.5 HTTP & AG-UI Server (`StudioServer` + `StudioMain`)
Pure JDK 21 `HttpServer` with `Executors.newVirtualThreadPerTaskExecutor()`, default `127.0.0.1:3080`:

- **AG-UI v1.0 Protocol Endpoints** (served by `AgUiJdkHttpHandler` backed by `AgUiRunner` + `AgUiApprovalBroker`):
  - `POST /ag-ui` (and `/ag-ui/run`): SSE event stream (also tracks live `RUNNING` / `WAITING_APPROVAL` status & session token totals).
  - `POST /ag-ui/steer`: mid-run steering `{threadId, instruction}`.
  - `POST /ag-ui/abort`: cooperative 0ms abort `{threadId, reason}`.
  - `POST /ag-ui/approve`: HITL approval resolution `{approvalId, decision, reason}`.
- **Studio Management REST API (`/api/*`, JSON, CORS enabled)**:
  - `GET /api/meta`: server version, `osSandboxCapability`, available `models`, `profiles`, `permissionModes`, active `skills` metadata, and `mcpTools` metadata.
  - `GET /api/sessions?q=<ftsQuery>&limit=50`: lists sessions from `SqliteSessionStore` (using FTS5 search when `q` is non-blank), enriched with `profileId`, `modelId`, `reasoningEffort`, `permissionMode`, `status` (`IDLE`/`RUNNING`/`WAITING_APPROVAL`), `pendingApprovals`, `messageCount`, `updatedAt`.
  - `POST /api/sessions`: creates a new session `{title?, profileId?, modelId?, reasoningEffort?, permissionMode?}`.
  - `GET /api/sessions/{id}`: returns session metadata, active branch entries (messages, tool calls, tool results, compactions, model changes), `projectedState`, `pendingApprovals`, and token summary.
  - `POST /api/sessions/{id}/fork`: `{fromEntryId?, title?}` -> calls `SessionStore.fork(...)`, copies profile/model/permission metadata, returns new session summary.
  - `POST /api/sessions/{id}/rewind`: `{entryId}` -> calls `session.rewindTo(entryId)`, returns updated session detail.
  - `POST /api/sessions/{id}/model`: `{modelId, reasoningEffort?}` -> live `session.setModel(...)` & `setReasoningEffort(...)`.
  - `POST /api/sessions/{id}/permission`: `{mode}` -> live `session.setPermissionPolicy(...)`.
  - `POST /api/sessions/{id}/compact`: triggers `session.compactNow()`.
  - `DELETE /api/sessions/{id}`: deletes session and aborts if running.
  - `GET /api/workspace/files?path=.`: lists files in `coding-ops` `AgentSandbox` (`sandbox.list(path, true, 500)`).
  - `GET /api/workspace/file?path=<rel>`: reads UTF-8 file preview (bounded 64 KiB, rejects binary/traversal cleanly).
  - `GET /api/skills/{profileId}/{name}`: loads full `SkillDefinition` (body + resource list) for inspector preview.
  - `POST /api/skills/reload`: reloads `SkillRegistry` and re-mounts bundles into `coding-ops` sandbox!
- **Static Frontend Hosting (`GET /*`)**:
  - Serves static assets from optional `--web-dir` (filesystem) or `classpath:/static/` (packaged Vite build) with proper MIME types (`text/html`, `application/javascript`, `text/css`, `image/svg+xml`, `application/json`, `image/png`) and SPA fallback to `index.html`.
- **`StudioMain` CLI Entrypoint**:
  - Flags / env vars: `--port` (default `3080`), `--host` (default `127.0.0.1`), `--workspace` (default temp workspace or cwd), `--db` (SQLite path, default `<workspace>/.openhusky/studio.db`), `--skills-dir`, `--mcp-config`, `--web-dir`.

---

## 3. Frontend Design (`openhusky-studio/web/`, React 19 + Vite + TypeScript + Tailwind CSS)

Aesthetic & UX benchmarked directly against **DeepSeek Harness (`dsh`)** & modern IDE workbenches (Linear / Vercel / T3 Code):

- **Visual Polish**:
  - Crisp dark mode default (`#0b0d12` canvas, `#12151e` elevated panels, `#1f2433` 1px subtle borders, emerald/amber/rose semantic status tones) + 1-click Light/Dark theme toggle.
  - Inter / system UI sans + JetBrains Mono / monospace for diffs, tool args, file code viewer, and token counters.
  - Clean 3-column responsive layout (Left Sidebar `272px` | Center Chat & Trajectory `flex-1` | Right Collapsible Inspector `340px`).
- **Standard AG-UI v1.0 SSE Client (`src/lib/agui.ts`)**:
  - Consumes standard `POST /ag-ui` SSE stream via `fetch` + `ReadableStream` decoder.
  - Handles all AG-UI event types (`RUN_STARTED`, `STEP_STARTED/FINISHED`, `REASONING_START/MESSAGE_*`, `TEXT_MESSAGE_*`, `TOOL_CALL_START/ARGS/END/RESULT`, `STATE_SNAPSHOT`, `STATE_DELTA` applying RFC 6902 patches live, `CUSTOM` for `openhusky:approval_requested`, `openhusky:approval_resolved`, `openhusky:tool_progress`, `openhusky:steering_applied`, `openhusky:compaction_applied`, `openhusky:model_changed`, `openhusky:permission_policy_changed`, `openhusky:doom_loop_detected`, `RUN_FINISHED`, `RUN_ERROR`).
- **Key Interactive Components**:
  1. **Left Sidebar**: Profile badge & switcher (`Coding & Ops` / `Business Support`), New Session button, live FTS5 search input, Session Tree list with real-time status dots (`Running` pulse / `Approval Needed` amber badge / `Idle`), parent branch indicator for forked sessions, and delete button.
  2. **Top Control Bar**: Session title, live **Model selector**, **ReasoningEffort selector** (`NONE`/`LOW`/`MEDIUM`/`HIGH`), **Permission Mode segmented pill** (`Read-Only` / `Approval` / `Auto-Edits` / `Full Access`), **Compact Now** button, Light/Dark toggle, and Inspector toggle.
  3. **Trajectory Stream**:
     - User messages + Assistant turns with collapsible **Thinking / Reasoning** accordion (streaming live!), clean formatted Markdown text (code blocks with copy button, tables, lists), and collapsible **Tool Call Cards**:
       - Streaming arguments preview
       - Live `openhusky:tool_progress` status line
       - Color-coded **Line-Number Diff Viewer** whenever `details.diff` is present (`+` emerald lines, `-` rose lines, muted context lines!)
       - Duration badge (`142ms`) & error badge
     - Prominent **HITL Approval Card** inline when `openhusky:approval_requested` arrives: shows tool name, formatted JSON args, reason, and 3 crisp buttons (**Approve Once**, **Approve Session**, **Reject**).
     - Subtle **Fork / Rewind** action buttons on message turns so tree-branching & time-travel work in 1 click!
  4. **Composer Bar**:
     - Idle: Multiline textarea (`Enter` sends, `Shift+Enter` newline), quick starter prompt chips for empty sessions (tailored to active Profile!).
     - Running: Automatically morphs into **Steer mid-run** input (`Send Steer`) + prominent red **Abort** button!
  5. **Right Inspector (3 Tabs)**:
     - **Workspace**: Live hierarchical file tree + syntax-clean file viewer with line numbers & refresh button (auto-refreshes after `write_file`/`edit_file`/`shell_exec`!).
     - **Skills & MCP**: Lists loaded `agentskills.io` skills (click to view full `SKILL.md` + resources) + **Reload Skills** button + MCP tools list + OS Sandbox capability badge.
     - **State & Usage**: Live JSON viewer of RFC 6902 projected state (e.g., `cart` / `refunds` in `business-support` mode!) + session input/output/cache token counters.

---

## 4. Verification Criteria

1. **Backend Offline Tests (`openhusky-studio`)**:
   - `StudioServerIntegrationTest`: spins up `StudioServer` on ephemeral port `0` with temporary SQLite DB + workspace, verifies `/api/meta`, session CRUD + FTS5 search, `coding-ops` & `business-support` AG-UI SSE runs with HITL approval (`POST /ag-ui/approve`), live permission mode switching (`POST /api/sessions/{id}/permission`), model switching, `fork` & `rewind`, `/api/workspace/files` + traversal rejection, `/api/skills/reload`, and static index serving.
   - `StudioArchitectureGuardrailTest`: ArchUnit forbidding Spring, Reactor, Netty, Servlet API, LangGraph4j, TTL in `dev.openhusky.studio`.
2. **Full Offline Maven Suite**: `./mvnw -B -ntp test` passes 100% across all 11 reactor projects.
3. **Frontend Build**: `cd openhusky-studio/web && pnpm install && pnpm run typecheck && pnpm run build` passes cleanly and emits static bundle into `openhusky-studio/src/main/resources/static/`.
4. **Live Browser Verification**: Start real `StudioServer` with real Gemini 4 Hydrogen, open via preview browser, execute full user journey (send task -> observe streaming Thinking & tool calls -> click Approve on HITL card -> verify red/green Diff & Workspace file tree -> switch permission mode -> inspect screenshot).
