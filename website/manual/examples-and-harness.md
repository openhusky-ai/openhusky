# Showcase, Examples & Coding Harness

OpenHusky ships **six runnable reference examples** in `openhusky-examples` plus a standalone **Coding Agent Harness** workbench (`openhusky-harness`). Every example runs **100% offline with zero API keys** by default — and automatically switches to live LLMs when you export an API key.

## 1. All Six Reference Examples (`openhusky-examples`)

Build the reactor once from the repository root:

```bash
./mvnw -B -ntp test-compile
```

| Example Class | Key `0.7.0` Capabilities Demonstrated | Run Command |
| --- | --- | --- |
| **`EnterpriseAssistantExample`** | `ToolContextKey`, dynamic `ToolProvider`, `RegexPiiGuardrail`, `KeywordBlocklistGuardrail`, `InMemoryTenantQuotaPolicy`, `OutputOffloadToolInterceptor` + `ArtifactToolkit`, `MemoryToolkit`, `KnowledgeRetriever` + `Citation`, `PlanToolkit`. | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.enterprise.EnterpriseAssistantExample` |
| **`MultiAgentHandoffAndFlowExample`** | Same-session `AgentProfile` handoff (`triage` → `billing`, `ProfileChangeEntry`, 0 DDL) + `openhusky-flow` (`sequential`, `parallel` isolated child sessions, `route`, `loop`, `step`, `FlowObserver`). | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.multiagent.MultiAgentHandoffAndFlowExample` |
| **`DevUiAndEvalLoopExample`** | One-line `OpenHuskyDevUi.serve(runtime, 0)` → live run → inspect `/api/meta` & Trace Waterfall / State Diff → export `EvalSet` → `EvalSetRunner` with 3-vote `LlmJudgeGrader` → `EvalSetDiff` + offline `HtmlEvalReportRenderer`. | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.evaldevui.DevUiAndEvalLoopExample` |
| **`McpBidirectionalExample`** | Pure-JDK Stateless `McpServer` + `McpHttpServer` exposing `@Tool`, `agentTool(AgentRuntime)`, Resources, RFC 6570 Templates & Prompts ↔ `McpClient`, `McpToolkit.serverInstructions()`, `McpResourceToolkit`, `McpPromptMapper`, and live `ProgressNotification`s. | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.mcp.McpBidirectionalExample` |
| **`EcommerceGuideExample`** | Pure Java shopping copilot: parallel product search, AG-UI `StateDelta` cart updates, fail-closed HITL confirmation on `create_order`, and typed `ToolInterceptor` audit logging. | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.ecommerce.EcommerceGuideExample` |
| **`OpenHuskyShowcaseApp`** | Unified Interactive Web App hosting **HuskyGear Shop Copilot** (`/shop/agui`) and **Enterprise Support Desk** (`/support/agui`) on a pure-JDK Virtual-Thread HTTP server. | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.showcase.OpenHuskyShowcaseApp -Dexec.args="--port=8080 --mock"` |

### Running the Unified Interactive Showcase Web App

Launch `OpenHuskyShowcaseApp` locally (use `--mock` for deterministic offline simulation, or omit `--mock` and set `OPENAI_API_KEY` / `ANTHROPIC_API_KEY` / `GOOGLE_AI_STUDIO_API_KEY` for live LLMs):

```bash
./mvnw -pl openhusky-examples exec:java \
  -Dexec.mainClass=dev.openhusky.examples.showcase.OpenHuskyShowcaseApp \
  -Dexec.args="--port=8080 --mock --delay-ms=450"
```

Open **`http://127.0.0.1:8080`** to explore:
- **HuskyGear Shop Copilot**: Live AG-UI SSE streaming, `eagerToolExecution(true)`, 0-RTT product card rendering (`endsTurnOnSuccess = true`), real-time shopping cart `STATE_DELTA`, and mid-turn `steer` / `abort`.
- **Enterprise Support Desk**: Multi-tenant isolation, progressive `openhusky-skills` runbooks, `SUSPEND` HITL refund approvals, and live OTel GenAI trace inspection.

## 2. Standalone Coding Agent Harness (`openhusky-harness`)

`openhusky-harness` is OpenHusky's top-level reference Coding Agent Workbench — demonstrating how `openhusky-core`, `openhusky-session-sqlite`, `openhusky-agui`, `openhusky-mcp`, `openhusky-skills`, and `openhusky-sandbox` compose into a complete pure-JDK application with zero Node/Spring/Reactor backend dependencies.

### Key Architectural Highlights
- **Pure JDK HTTP + Virtual Threads**: Built on `com.sun.net.httpserver.HttpServer` + `HuskyExecutors`, serving prebuilt static assets (overridable via `--web-dir` during frontend dev).
- **Safe Workspace Jail**: File explorer and code editing delegate strictly to `AgentSandbox` (`toRealPath()` jail, rejecting path traversal, binary files, and invalid UTF-8).
- **Zero-Secret Exposure**: `HarnessModelRegistry` loads API keys strictly from environment variables and only exposes non-secret metadata over `/api/meta`.
- **Full Developer Workflow**: Multi-session SQLite tree persistence, `rewindTo`/`fork`, interactive HITL approval for write/shell actions, MCP tool integration, and progressive `SKILL.md` / `AGENTS.md` loading.

### Running Tests Across All Examples & Harness

Run the entire offline test suite across all 21 reactor modules (including ArchUnit boundary tests for every module):

```bash
./mvnw -B -ntp test
```

## Next Steps

- [Getting Started](/guide/getting-started) — Build your first agent and launch `OpenHuskyDevUi`.
- [Production Recipes](/manual/recipes) — Copy the patterns from these examples into your own service.
- [Module Matrix](/reference/modules) — Explore every module in the 21-module reactor.
