# OpenHusky

[![CI](https://github.com/openhusky-ai/openhusky/actions/workflows/ci.yml/badge.svg)](https://github.com/openhusky-ai/openhusky/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/dev.openhusky/openhusky-core.svg?label=Maven%20Central)](https://central.sonatype.com/search?q=g:dev.openhusky)
[![Java 21](https://img.shields.io/badge/Java-21%20LTS-ED8B00?logo=openjdk&logoColor=white)](https://openjdk.org/projects/jdk/21/)
[![License: MIT](https://img.shields.io/badge/License-MIT-10b981.svg)](LICENSE)
[![Website](https://img.shields.io/badge/Website-openhusky.dev-4176e6.svg)](https://openhusky.dev)

**OpenHusky — the durable, zero-framework agent runtime for Java 21.**

**面向 Java 21 的零框架、持久化 Agent 运行时基座**：原生基于虚拟线程、只追加可分叉会话树、双队列实时介入（Steer / Follow-up）与纯 JDK 21 MCP / AG-UI / Sandbox 协议栈。

> Built natively on **Java 21 Virtual Threads**, **sealed event/content types**, **append-only tree sessions**, **Steering & Follow-up queues**, **typed waterfall interceptors**, and **pure JDK 21 MCP + AG-UI v1.0 adapters** — designed so any Java team can embed a production-grade Agent Runtime in minutes without Spring, Project Reactor, Netty, or static state-graph boilerplate.

---

## Quickstart

### 1. Add Maven Dependencies (`dev.openhusky`)

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-core</artifactId>
    <version>0.1.0</version>
</dependency>
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-session-sqlite</artifactId>
    <version>0.1.0</version>
</dependency>
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-agui</artifactId>
    <version>0.1.0</version>
</dependency>
```

### 2. Embed an Agent Runtime in Pure Java 21

```java
// Declarative @Tool + MCP + SQLite persistence + AG-UI HTTP SSE — zero Spring/Reactor/Netty
try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
     McpToolkit mcp = McpToolkit.fromJsonFile(Path.of("mcp.json"));
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(Providers.gemini(System.getenv("GOOGLE_AI_STUDIO_API_KEY"))))
             .model(ModelSpec.custom("gemini-2.5-pro", 1_048_576, 65_536))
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
             .build()) {

    // Serve over standard AG-UI v1.0 SSE using JDK 21's built-in HttpServer
    AgUiRunner runner = AgUiRunner.builder(runtime).build();
    HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/ag-ui", AgUiJdkHttpHandler.of(runner));
    server.start();
}
```

### 3. Run Tests or Launch OpenHusky Studio Locally (Requires JDK 21 LTS)

```bash
# Full offline test suite across all 11 reactor modules (deterministic, zero Node required)
./mvnw -B -ntp verify

# Launch OpenHusky Studio Web Workbench (auto-discovers API keys, or runs offline demo-mock)
./mvnw -B -ntp -pl openhusky-studio -am compile dependency:build-classpath -Dmdep.outputFile=/tmp/studio.cp
java -cp "openhusky-studio/target/classes:$(cat /tmp/studio.cp)" dev.openhusky.studio.StudioMain --port 3080 --workspace ./workspace
```

---

## Why OpenHusky

1. **Zero-Framework Everywhere (Enforced by ArchUnit)**
   - Zero Spring, zero Project Reactor, zero Netty, zero Servlet API, zero SnakeYAML, zero `docker-java`, zero LangGraph4j, zero `TransmittableThreadLocal` across the entire stack (`openhusky-ai`, `openhusky-session`, `openhusky-core`, `openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, `openhusky-sandbox`, `openhusky-studio`), and zero JDBC in core/adapter/sandbox modules.
2. **Three-Track Runtime Separation**
   - **Control Track (`AgentSession`)**: Imperative commands (`prompt`, `steer`, `followUp`, `abort`, `fork`, `rewindTo`, `setModel`, `setReasoningEffort`, `setPermissionPolicy`, `compactNow`).
   - **Extension Track (`LlmInterceptor`, `StepInterceptor`, `ToolInterceptor`)**: Strongly-typed synchronous waterfall chains on Java 21 Virtual Threads.
   - **Event & Persistence Track (`AgentEvent` + `SessionStore`)**: Immutable `sealed interface` event stream aligned with AG-UI v1.0 + append-only tree session log.
3. **Production Concurrency & Protocol Portability**
   - Cross-provider wire drivers (**OpenAI Chat Completions**, **OpenAI Responses**, **Anthropic Messages**, **Google Gemini**, **DeepSeek / Qwen / Mistral / Ollama / LiteLLM**) with mid-session switching, thinking signature preservation, multimodal inputs, prompt cache accounting, cut-point-safe compaction, and fail-closed HITL approvals.

---

## Architecture & Module Map

```mermaid
flowchart TD
    Studio["openhusky-studio<br/>Reference Web Workbench (JDK 21 + React 19)"]
    MCP["openhusky-mcp<br/>Pure JDK 21 MCP Client"]
    Skills["openhusky-skills<br/>agentskills.io + AGENTS.md"]
    Sandbox["openhusky-sandbox<br/>L0–L3 Sandbox SPI & 6 Tools"]
    AGUI["openhusky-agui<br/>AG-UI v1.0 SSE + Patch + HITL"]
    Core["openhusky-core<br/>Virtual-Thread Loop · Permissions · Compaction · Subagents"]
    AI["openhusky-ai<br/>OpenAI · Responses · Anthropic · Gemini · LiteLLM"]
    Session["openhusky-session<br/>Append-Only Tree Log (InMemory + JSONL)"]
    SQLite["openhusky-session-sqlite<br/>Optional SQLite WAL + FTS5"]

    Studio --> MCP
    Studio --> Skills
    Studio --> Sandbox
    Studio --> AGUI
    MCP --> Core
    Skills --> Core
    Sandbox --> Core
    Core --> AGUI
    Core --> AI
    Core --> Session
    SQLite --> Session
```

### Modules Overview

| Module | Role & Highlights | Docs |
|---|---|---|
| **`openhusky-ai`** | Pure JDK 21 wire drivers (`OpenAiChatCompletionsProvider`, `OpenAiResponsesProvider`, `AnthropicMessagesProvider`, `GoogleGeminiProvider`, `OpenAiCompat` for DeepSeek/Qwen/Zhipu/Mistral/Ollama/LiteLLM), cross-provider `MessageTransformer`, `ModelCatalog`, `RetryInterceptor`, `FallbackProvider`, `CostTrackerInterceptor`, `AbortSignal.createLinked`, `SseReader`, `PartialJsonParser`, `UnicodeSanitizer`. | [README](openhusky-ai/README.md) · [AGENTS](openhusky-ai/AGENTS.md) |
| **`openhusky-session`** | Zero-JDBC append-only tree session store (`SessionHeader`, 6 orthogonal `SessionEntry` variants, lossless Jackson MixIn `SessionJsonCodec`, single-pass `SessionProjector`, `InMemorySessionStore`, atomic single-file `JsonlSessionStore`). Supports `fork`, `setLeaf` (rewind), non-destructive `CompactionEntry`, and `StatePatchEntry` (`null` deletes key). | [README](openhusky-session/README.md) · [AGENTS](openhusky-session/AGENTS.md) |
| **`openhusky-session-sqlite`** | Optional SQLite `SessionStore` with WAL journal mode, `unicode61` FTS5 Chinese/English full-text search, `PRAGMA user_version` fail-closed validation, and external `DataSource` integration. | [README](openhusky-session-sqlite/README.md) |
| **`openhusky-core`** | Pure Java 21 Virtual-Thread `AgentRuntime`, `AgentSession`, and `AgentLoop`: dual-queue `steer`/`followUp`, live `setModel`/`setReasoningEffort`/`setPermissionPolicy`, multimodal `UserMessage`, per-tool dispatch-deadline timeouts + linked `AbortSignal`, tool-aware Fail-Closed `PermissionPolicy` + HITL `ApprovalDecision`, `@Tool(readOnly)`/`@ToolParam` scanner, cut-point-safe `StructuredCompactor`, `OutputOffloadToolInterceptor`, `DoomLoopGuardInterceptor`, and `SubagentTool` delegation. | [README](openhusky-core/README.md) · [AGENTS](openhusky-core/AGENTS.md) |
| **`openhusky-mcp`** | Pure JDK 21 MCP Client (`2025-11-25`, zero Reactor/Spring/Netty): `StdioMcpTransport` + `StreamableHttpMcpTransport` (JSON + SSE + `Mcp-Session-Id` + HTTP 404 auto-reinit + `DELETE`), OAuth 2.1 PKCE, cursor pagination, `progressToken` → `AgentEvent.ToolCallProgress`, `AbortSignal` → `notifications/cancelled`, `mcp__<server>__<tool>` 64-char provider-safe naming, `mcp.json` loader, and `McpToolkit`. | [README](openhusky-mcp/README.md) · [AGENTS](openhusky-mcp/AGENTS.md) |
| **`openhusky-agui`** | Pure JDK 21 AG-UI v1.0 protocol adapter (zero Spring/Servlet/Netty/Reactor): 21 sealed `AgUiEvent` records, stateful `AgUiEventMapper` (valid open/close bracketing for reasoning, text, tool calls, steps, RFC 6902 `STATE_DELTA`), `AgUiSseCodec`, `AgUiApprovalBroker`, container-agnostic `AgUiRunner`, and standalone `AgUiJdkHttpHandler` with configurable SSE heartbeats and `DisconnectPolicy`. | [README](openhusky-agui/README.md) · [AGENTS](openhusky-agui/AGENTS.md) |
| **`openhusky-skills`** | Pure JDK 21 `agentskills.io` Progressive Disclosure & `AGENTS.md` instruction module (zero SnakeYAML/Spring/shell): `FrontmatterParser`, `DirectorySkillSource`/`InMemorySkillSource`/`ClasspathSkillSource` (Last-Wins precedence + `toRealPath()` symlink-escape defense), `SkillRegistry` (`reload()`, `exportFiles()`), `SkillToolkit`, `InstructionLoader`, and prompt-cache-friendly `SkillContextComposer`. | [README](openhusky-skills/README.md) · [AGENTS](openhusky-skills/AGENTS.md) |
| **`openhusky-sandbox`** | Pure JDK 21 unified Execution Plane (zero `docker-java`/Netty/Spring): `AgentSandbox` SPI (`mountBundles` seam for `openhusky-skills`), L0 `InMemorySandbox`, L1 `LocalHostSandbox` (`toRealPath()` jail + `AbortSignal` process-tree kill), L2 `LocalOsSandbox` (Linux `bwrap` / macOS Seatbelt SBPL, Fail-Closed default), L3 `DockerSandbox` (pure `docker` CLI), and `SandboxToolkit` (6 core primitives: `read_file`, `glob_files`, `grep_files`, `write_file`, `edit_file`, `shell_exec`). | [README](openhusky-sandbox/README.md) · [AGENTS](openhusky-sandbox/AGENTS.md) |
| **`openhusky-studio`** | Reference Web Workbench: pure JDK 21 HTTP daemon (`StudioServer` + `StudioMain`, zero Spring/Servlet/Netty) + React 19 / Vite / TypeScript / Tailwind UI (`openhusky-studio/web/`) showcasing dual Agent Profiles (`coding-ops` & `business-support`), live AG-UI SSE streaming, concurrent multi-session tabs, Thinking traces, colored Diff Viewer, interactive HITL approvals, mid-run Steer/Abort, SQLite FTS5 session tree with Fork/Rewind/Compact, live model/permission switching, Workspace browser, Skills/MCP inspector, and RFC 6902 `StateDelta` inspector. | [README](openhusky-studio/README.md) · [AGENTS](openhusky-studio/AGENTS.md) |
| **`openhusky-examples`** | Runnable reference agents (e.g., E-Commerce Shopping Guide Agent demonstrating parallel tools, `StateDelta`, Fail-Closed HITL approval, and mid-run `steer`). | [README](openhusky-examples/README.md) |

---

## Architecture RFCs

- [RFC-001: Architecture & Developer Experience](docs/rfc/001-architecture-and-dx.md)
- [RFC-002: Internal Protocols, Events & Interceptors](docs/rfc/002-protocol-and-events.md)
- [RFC-003: `openhusky-ai` v0.1 (`pi-ai` Parity + LiteLLM Gateway)](docs/rfc/003-openhusky-ai-spec.md)
- [RFC-004: `openhusky-ai` v0.1.5 Parity Polish (`OpenAiCompat`, `GoogleGeminiProvider`, Utilities)](docs/rfc/004-openhusky-ai-parity-polish.md)
- [RFC-005: `openhusky-session` & `openhusky-session-sqlite`](docs/rfc/005-openhusky-session-spec.md)
- [RFC-006: `openhusky-core` v1.0 Production Runtime](docs/rfc/006-openhusky-core-spec.md)
- [RFC-007: `openhusky-mcp` Pure JDK 21 MCP Client & Tool Bridge](docs/rfc/007-openhusky-mcp-spec.md)
- [RFC-008: `openhusky-agui` Pure JDK 21 AG-UI v1.0 Protocol Adapter](docs/rfc/008-openhusky-agui-spec.md)
- [RFC-009: Universal Permission Modes & `openhusky-skills` (`agentskills.io` + `AGENTS.md`)](docs/rfc/009-openhusky-skills-spec.md)
- [RFC-010: `openhusky-sandbox` Pure JDK 21 Unified Execution Plane](docs/rfc/010-openhusky-sandbox-spec.md)
- [RFC-010.1: 1:1 `pi-coding-agent` Tool Parity Hardening & `SubagentTool` Upgrade](docs/rfc/010.1-pi-tools-parity-hardening.md)
- [RFC-011: `openhusky-studio` Pure JDK 21 + React/Vite Web Workbench](docs/rfc/011-openhusky-studio-spec.md)

---

## License

Licensed under the [MIT License](LICENSE).
