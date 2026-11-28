# HuskyRuntimeAgent

**A modern, zero-framework Java 21 Agent Runtime.**

Built natively on **Java 21 Virtual Threads**, **sealed event/content types**, **append-only tree sessions**, **Steering & Follow-up queues**, **typed waterfall interceptors**, and **pure JDK 21 MCP + AG-UI v1.0 adapters** — designed so any Java team can embed a production-grade Agent Runtime in minutes, or compose it into a full multi-channel agent platform without Spring, Project Reactor, Netty, or static state-graph boilerplate.

> Distilled from the sharpest ideas in **`pi` (`pi-ai` / `pi-agent-core`)**, **DeepSeek Harness (`dsh`)**, **LiteLLM**, **OpenAI / Anthropic Agent SDKs**, and **AG-UI / MCP** open protocols — engineered cleanly for modern Java 21 LTS.

---

## Architecture & Module Map

```text
                        ┌─────────────────────────────────────────────────────────────────────────┐
                        │                    husky-studio (Reference Web Workbench)               │
                        │   Pure JDK 21 Daemon + React 19/Vite/TS/Tailwind · AG-UI SSE + HITL    │
                        └──────┬───────────────────┬─────────────────────┬────────────────┬───────┘
                               │ (Control & I/O)   │                     │ (Execution)    │
                ┌──────────────▼───────┐  ┌────────▼──────────┐  ┌───────▼───────────┐ ┌──▼───────────────┐
                │      husky-mcp       │  │   husky-skills    │  │   husky-sandbox   │ │    husky-agui    │
                │ Pure JDK 21 MCP      │  │ agentskills.io +  │  │ L0–L3 Sandbox SPI │ │ Pure JDK 21 AG-UI│
                │ stdio+StreamableHTTP │  │ AGENTS.md + Export│  │ & 6 Tool Primitiv.│ │ SSE+Patch+HITL   │
                └──────────────┬───────┘  └────────┬──────────┘  └───────┬───────────┘ └──▲───────────────┘
                               │ AgentTool         │ AgentTool+Prompt    │ AgentTool      │ AgentEvent
                        ┌──────▼───────────────────▼─────────────────────▼────────────────┴───────┐
                        │                               husky-core                                │
                        │  Virtual-Thread Loop · @Tool(readOnly) · PermissionModes · Steer/Abort  │
                        │  Cut-Point Compactor · Offload & DoomLoop Guards · SubagentTool         │
                        └────────────────────────┬──────────────────────────────┬─────────────────┘
                                                 │ LlmClient                    │ SessionStore
                  ┌──────────────────────────────▼──────┐        ┌──────────────▼──────────────┐
                  │              husky-ai               │        │        husky-session        │
                  │  OpenAI · Responses · Anthropic ·   │        │  Append-only Tree Log ·     │
                  │  Google Gemini · LiteLLM · Retry ·  │        │  InMemory + JSONL · Fork ·  │
                  │  Fallback · Cost · AbortSignal      │        │  Rewind · Single-Pass Proj  │
                  └─────────────────────────────────────┘        └──────────────▲──────────────┘
                                                                                │
                                                                 ┌──────────────┴──────────────┐
                                                                 │    husky-session-sqlite     │
                                                                 │  Optional SQLite WAL + FTS5 │
                                                                 │  + External DataSource      │
                                                                 └─────────────────────────────┘
```

### Modules Overview

| Module | Role & Highlights | Docs |
|---|---|---|
| **`husky-ai`** | Pure JDK 21 wire drivers (`OpenAiChatCompletionsProvider`, `OpenAiResponsesProvider`, `AnthropicMessagesProvider`, `GoogleGeminiProvider`, `OpenAiCompat` for DeepSeek/Qwen/Zhipu/Mistral/Ollama/LiteLLM), cross-provider `MessageTransformer`, `ModelCatalog`, `RetryInterceptor`, `FallbackProvider`, `CostTrackerInterceptor`, `AbortSignal.createLinked`, `SseReader`, `PartialJsonParser`, `UnicodeSanitizer`. | [README](husky-ai/README.md) · [AGENTS](husky-ai/AGENTS.md) |
| **`husky-session`** | Zero-JDBC append-only tree session store (`SessionHeader`, 6 orthogonal `SessionEntry` variants, lossless Jackson MixIn `SessionJsonCodec`, single-pass `SessionProjector`, `InMemorySessionStore`, atomic single-file `JsonlSessionStore`). Supports `fork`, `setLeaf` (rewind), non-destructive `CompactionEntry`, and `StatePatchEntry` (`null` deletes key). | [README](husky-session/README.md) · [AGENTS](husky-session/AGENTS.md) |
| **`husky-session-sqlite`** | Optional SQLite `SessionStore` with WAL journal mode, `unicode61` FTS5 Chinese/English full-text search, `PRAGMA user_version` fail-closed validation, and external `DataSource` integration. | [README](husky-session-sqlite/README.md) |
| **`husky-core`** | Pure Java 21 Virtual-Thread `AgentRuntime`, `AgentSession`, and `AgentLoop`: dual-queue `steer`/`followUp`, live `setModel`/`setReasoningEffort`/`setPermissionPolicy`, multimodal `UserMessage`, per-tool timeouts + linked `AbortSignal`, tool-aware Fail-Closed `PermissionPolicy` (`readOnly()`, `requireApprovalForWrites()`, `allowAll()`) + HITL `ApprovalDecision`, `@Tool(readOnly)`/`@ToolParam` pure-Java scanner, cut-point-safe `StructuredCompactor`, `OutputOffloadToolInterceptor`, `DoomLoopGuardInterceptor`, and `SubagentTool` delegation. | [README](husky-core/README.md) · [AGENTS](husky-core/AGENTS.md) |
| **`husky-mcp`** | Pure JDK 21 MCP Client (`2025-11-25`, zero Reactor/Spring/Netty): `StdioMcpTransport` + `StreamableHttpMcpTransport` (JSON + SSE + `Mcp-Session-Id` + HTTP 404 auto-reinit + `DELETE`), cursor pagination, `progressToken` → `AgentEvent.ToolCallProgress`, `AbortSignal` → `notifications/cancelled`, `mcp__<server>__<tool>` 64-char provider-safe naming, `mcp.json` loader (`${VAR:-default}`, fail-closed `trustReadOnlyHint`), and `McpToolkit`. | [README](husky-mcp/README.md) · [AGENTS](husky-mcp/AGENTS.md) |
| **`husky-agui`** | Pure JDK 21 AG-UI v1.0 protocol adapter (zero Spring/Servlet/Netty/Reactor): 21 sealed `AgUiEvent` records, stateful `AgUiEventMapper` (valid open/close bracketing for reasoning, text, tool calls, steps, RFC 6902 `STATE_DELTA`), `AgUiSseCodec`, `AgUiApprovalBroker`, container-agnostic `AgUiRunner`, and standalone `AgUiJdkHttpHandler`. | [README](husky-agui/README.md) · [AGENTS](husky-agui/AGENTS.md) |
| **`husky-skills`** | Pure JDK 21 `agentskills.io` Progressive Disclosure & `AGENTS.md` instruction module (zero SnakeYAML/Spring/shell): `FrontmatterParser`, `DirectorySkillSource`/`InMemorySkillSource`/`ClasspathSkillSource` (Last-Wins precedence + `toRealPath()` symlink-escape defense), `SkillRegistry` (`reload()`, `exportFiles()` sandbox mount seam), `SkillToolkit` (`load_skill` + `read_skill_resource`, `readOnly=true`), `InstructionLoader`, and prompt-cache-friendly `SkillContextComposer`. | [README](husky-skills/README.md) · [AGENTS](husky-skills/AGENTS.md) |
| **`husky-sandbox`** | Pure JDK 21 unified Execution Plane (zero `docker-java`/Netty/Spring): `AgentSandbox` SPI (`mountBundles` seam for `husky-skills`), L0 `InMemorySandbox`, L1 `LocalHostSandbox` (`toRealPath()` jail + `AbortSignal` process-tree kill), L2 `LocalOsSandbox` (Linux `bwrap` / macOS Seatbelt SBPL, Fail-Closed default), L3 `DockerSandbox` (pure `docker` CLI), and `SandboxToolkit` (6 core primitives: `read_file`, `glob_files`, `grep_files`, `write_file`, `edit_file`, `shell_exec`). | [README](husky-sandbox/README.md) · [AGENTS](husky-sandbox/AGENTS.md) |
| **`husky-studio`** | DeepSeek-Harness-aligned reference Web Workbench: pure JDK 21 HTTP daemon (`StudioServer` + `StudioMain`, zero Spring/Servlet/Netty) + React 19 / Vite / TypeScript / Tailwind UI (`husky-studio/web/`) showcasing dual Agent Profiles (`coding-ops` & `business-support`), live AG-UI SSE streaming, Thinking traces, colored Diff Viewer, interactive HITL approvals, mid-run Steer/Abort, SQLite FTS5 session tree with Fork/Rewind/Compact, live model/permission switching, Workspace browser, Skills/MCP inspector, and RFC 6902 `StateDelta` inspector. | [README](husky-studio/README.md) · [AGENTS](husky-studio/AGENTS.md) |
| **`husky-examples`** | Runnable reference agents (e.g., E-Commerce Shopping Guide Agent demonstrating parallel tools, `StateDelta`, Fail-Closed HITL approval, and mid-run `steer`). | [README](husky-examples/README.md) |

---

## Core Design Principles

1. **Zero-Framework Everywhere (Enforced by ArchUnit)**
   - Zero Spring, zero Project Reactor, zero Netty, zero Servlet API, zero SnakeYAML, zero `docker-java`, zero LangGraph4j, zero `TransmittableThreadLocal` across the entire stack (`husky-ai`, `husky-session`, `husky-core`, `husky-mcp`, `husky-agui`, `husky-skills`, `husky-sandbox`, `husky-studio`), and zero JDBC in core/adapter/sandbox modules.
2. **Three-Track Runtime Separation**
   - **Control Track (`AgentSession`)**: Imperative commands (`prompt`, `steer`, `followUp`, `abort`, `fork`, `rewindTo`, `setModel`, `setReasoningEffort`, `setPermissionPolicy`, `compactNow`).
   - **Extension Track (`LlmInterceptor`, `StepInterceptor`, `ToolInterceptor`)**: Strongly-typed synchronous waterfall chains on Virtual Threads.
   - **Event & Persistence Track (`AgentEvent` + `SessionStore`)**: Immutable `sealed interface` event stream aligned with AG-UI v1.0 + append-only tree session log.
3. **Cross-Provider Portability Tested Live**
   - Verified end-to-end across **OpenAI Chat Completions**, **Anthropic Messages**, and **Google Gemini** (`gemini-4-hydrogen`, `gemini-3.8-flash`, `gemini-4-argon`, DeepSeek, GLM, Mistral) including mid-session protocol switching, thinking signature preservation/stripping, multimodal images, tool calling, failover, MCP stdio tools, and AG-UI SSE streaming.

---

## Quick Taste

```java
// 1. Declarative @Tool + MCP + SQLite persistence + AG-UI HTTP SSE — zero Spring/Reactor
try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
     McpToolkit mcp = McpToolkit.fromJsonFile(Path.of("mcp.json"))) {

    AgentRuntime runtime = AgentRuntime.builder()
            .llmClient(LlmClient.of(Providers.gemini(System.getenv("GOOGLE_AI_STUDIO_API_KEY"))))
            .model(ModelSpec.custom("gemini-4-hydrogen", 1_048_576, 65_536))
            .reasoningEffort(ReasoningEffort.LOW)
            .sessionStore(store)
            .toolsFrom(new OrderTools())
            .tools(mcp.tools())
            .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(Path.of("offload"), 32_768))
            .stepInterceptor(DoomLoopGuardInterceptor.defaults())
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allow("lookup_order", "mcp__docs__*")
                    .requireApproval("create_order")
                    .build())
            .build();

    // Serve over standard AG-UI v1.0 SSE using JDK 21's built-in HttpServer
    AgUiRunner runner = AgUiRunner.builder(runtime).build();
    HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/ag-ui", AgUiJdkHttpHandler.of(runner));
    server.start();
}
```

---

## Build & Test (Requires JDK 21 LTS)

```bash
# Default offline test suite across all 11 reactor projects (181 tests, 100% deterministic, zero Node required)
./mvnw -B -ntp test

# Launch Husky Studio Web Workbench (auto-discovers GOOGLE_AI_STUDIO_API_KEY / LITELLM_* / OPENAI_API_KEY / ANTHROPIC_API_KEY, or runs offline demo-mock)
./mvnw -B -ntp -pl husky-studio -am compile dependency:build-classpath -Dmdep.outputFile=/tmp/studio.cp
java -cp "husky-studio/target/classes:$(cat /tmp/studio.cp)" io.github.huskyruntime.studio.StudioMain --port 3080 --workspace ./workspace

# Optional live integration suites (requires LITELLM_BASE_URL / LITELLM_API_KEY / GOOGLE_AI_STUDIO_API_KEY)
./mvnw -B -ntp -Plive-tests -Dtest="GoogleGeminiAndCrossProtocolLiveTest,MultiProviderSessionLiveTest,McpLiveIntegrationTest,AgUiLiveIntegrationTest,SkillsLiveIntegrationTest,SandboxLiveIntegrationTest" test
```

---

## Architecture RFCs

- [RFC-001: Architecture & Developer Experience](docs/rfc/001-architecture-and-dx.md)
- [RFC-002: Internal Protocols, Events & Interceptors](docs/rfc/002-protocol-and-events.md)
- [RFC-003: `husky-ai` v0.1 (`pi-ai` Parity + LiteLLM Gateway)](docs/rfc/003-husky-ai-spec.md)
- [RFC-004: `husky-ai` v0.1.5 Parity Polish (`OpenAiCompat`, `GoogleGeminiProvider`, Utilities)](docs/rfc/004-husky-ai-parity-polish.md)
- [RFC-005: `husky-session` & `husky-session-sqlite`](docs/rfc/005-husky-session-spec.md)
- [RFC-006: `husky-core` v1.0 Production Runtime](docs/rfc/006-husky-core-spec.md)
- [RFC-007: `husky-mcp` Pure JDK 21 MCP Client & Tool Bridge](docs/rfc/007-husky-mcp-spec.md)
- [RFC-008: `husky-agui` Pure JDK 21 AG-UI v1.0 Protocol Adapter](docs/rfc/008-husky-agui-spec.md)
- [RFC-009: Universal Permission Modes & `husky-skills` (`agentskills.io` + `AGENTS.md`)](docs/rfc/009-husky-skills-spec.md)
- [RFC-010: `husky-sandbox` Pure JDK 21 Unified Execution Plane](docs/rfc/010-husky-sandbox-spec.md)
- [RFC-010.1: 1:1 `pi-coding-agent` Tool Parity Hardening & `SubagentTool` Upgrade](docs/rfc/010.1-pi-tools-parity-hardening.md)
- [RFC-011: `husky-studio` Pure JDK 21 + React/Vite Web Workbench](docs/rfc/011-husky-studio-spec.md)
