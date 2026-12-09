# 19-Module Matrix (16 BOM Artifacts)

OpenHusky is organized into **19 Maven reactor modules** (including `openhusky-parent`) grouped by capability domain (`core/`, `protocols/`, `sandbox/`, `cluster/`, `extensions/`, `integrations/`, plus top-level BOM and reference apps) while keeping **flat Maven Central coordinates** under `groupId = dev.openhusky` (compatible with **JDK 17 LTS+**, automatically enabling native Virtual Threads on **JDK 21+** via `HuskyExecutors`). Thirteen ArchUnit test suites verify dependency direction so lower-level modules remain lightweight and framework-free.

::: info Published Coordinates (`0.6.0`)
All **16 BOM-managed published artifacts** (`openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`, `openhusky-session-jdbc`, `openhusky-cluster-jdbc`, `openhusky-core`, `openhusky-otel`, `openhusky-mcp`, `openhusky-agui`, `openhusky-a2a`, `openhusky-skills`, `openhusky-sandbox`, `openhusky-sandbox-instabox`, `openhusky-eval`, `openhusky-harness`, `openhusky-spring-boot-starter`) plus `openhusky-bom` and `openhusky-parent` are published on **Maven Central** at version **`0.6.0`**. `openhusky-examples` is a repository-only reference application module.
:::

## Complete Module Overview

| Domain | ArtifactId | Directory | Maven Central | Key Responsibilities |
|---|---|---|---|---|
| **BOM** | [`openhusky-bom`](#openhusky-bom) | `openhusky-bom` | `0.6.0` | Maven Bill of Materials managing all 16 published `dev.openhusky` artifacts at version `0.5.0`. |
| **Core (`core/`)** | [`openhusky-ai`](#openhusky-ai) | `core/openhusky-ai` | `0.6.0` | 4-protocol streaming LLM gateway, mid-stream `ToolCallEnd`, `MessageTransformer`, `RetryInterceptor`, `FallbackProvider`, `LlmClient.ping`, cost/cache tracking. |
| **Core (`core/`)** | [`openhusky-session`](#openhusky-session) | `core/openhusky-session` | `0.6.0` | Append-only tree session model (`fork`, `rewindTo`, fenced CAS, `StatePatchEntry`, `ApprovalGrantEntry`, `PendingApprovalEntry`, compaction), `InMemorySessionStore`, `JsonlSessionStore`. |
| **Core (`core/`)** | [`openhusky-core`](#openhusky-core) | `core/openhusky-core` | `0.6.0` | `AgentRuntime`, `AgentSession`, virtual-thread `AgentLoop`, opt-in streaming `eagerToolExecution`, `RunOptions`, cluster SPIs (`SessionLeaseManager`, `RunControlPlane`), `ApprovalMode.SUSPEND`, 3-stage `CancelTiming`, `NO_PROGRESS`, `@Tool`, `PermissionPolicy`, `SubagentTool`, `promptStructured`. |
| **Cluster (`cluster/`)** | [`openhusky-session-sqlite`](#openhusky-session-sqlite) | `cluster/openhusky-session-sqlite` | `0.6.0` | Single-node `SqliteSessionStore` with SQLite WAL mode, external `DataSource` support, and FTS5 (`unicode61`) search. |
| **Cluster (`cluster/`)** | [`openhusky-session-jdbc`](#openhusky-session-jdbc) | `cluster/openhusky-session-jdbc` | `0.6.0` <VersionBadge /> | Pure-JDBC `JdbcSessionStore` for PostgreSQL / MySQL / H2 with row-level `FOR UPDATE` CAS, monotonic `fencing_epoch`, and `V1__openhusky_session.sql`. |
| **Cluster (`cluster/`)** | [`openhusky-cluster-jdbc`](#openhusky-cluster-jdbc) | `cluster/openhusky-cluster-jdbc` | `0.6.0` <VersionBadge /> | Pure-JDBC `JdbcSessionLeaseManager`, `JdbcRunControlPlane` (optional PG `LISTEN/NOTIFY`), `JdbcEventStreamLog`, `JdbcA2aTaskStore`, and `V1__openhusky_cluster.sql`. |
| **Protocols (`protocols/`)** | [`openhusky-agui`](#openhusky-agui) | `protocols/openhusky-agui` | `0.6.0` | AG-UI v1.0 resumable SSE (`EventStreamLog` + `Last-Event-ID`), RFC 6902 `STATE_DELTA`, `AgUiSessionProjector`, `AgUiRunner`, `AgUiApprovalBroker`, `AgUiJdkHttpHandler`. |
| **Protocols (`protocols/`)** | [`openhusky-a2a`](#openhusky-a2a) | `protocols/openhusky-a2a` | `0.6.0` <VersionBadge /> | Agent2Agent (A2A) Client (`A2aClient`, `A2aToolkit`, `A2aAgentTool`) & Server (`A2aTaskRunner`, `A2aTaskStore`, `A2aJdkHttpHandler`, `/.well-known/agent-card.json`, `input-required` ↔ HITL). |
| **Protocols (`protocols/`)** | [`openhusky-mcp`](#openhusky-mcp) | `protocols/openhusky-mcp` | `0.6.0` | MCP (`2025-11-25`) client over Stdio & Streamable HTTP (SSE, OAuth 2.1 PKCE) + `McpToolkit`. |
| **Protocols (`protocols/`)** | [`openhusky-skills`](#openhusky-skills) | `protocols/openhusky-skills` | `0.6.0` | Progressive `agentskills.io` `SKILL.md` discovery (`Directory`, `Classpath`, `InMemory`) + hierarchical `AGENTS.md` loader. |
| **Protocols (`protocols/`)** | [`openhusky-otel`](#openhusky-otel) | `protocols/openhusky-otel` | `0.6.0` | OpenTelemetry GenAI 2025–2026 tracing (`ContentCaptureMode`, `parts[]`, `gen_ai.truncated`, RFC-016 timing/cancel metrics, trajectory `_ref`) across virtual threads. |
| **Sandbox (`sandbox/`)** | [`openhusky-sandbox`](#openhusky-sandbox) | `sandbox/openhusky-sandbox` | `0.6.0` | 100% vendor-neutral `AgentSandbox` L0–L3 (`InMemory`, `LocalHost`, `LocalOs` `bwrap`/Seatbelt, `Docker`), L4 Remote SPI (`SandboxHandle`, `RemoteSandboxProvider`), and 6 `SandboxToolkit` primitives. |
| **Sandbox (`sandbox/`)** | [`openhusky-sandbox-instabox`](#openhusky-sandbox-instabox) | `sandbox/openhusky-sandbox-instabox` | `0.6.0` <VersionBadge /> | Pure-JDK Tier L4 Firecracker remote sandbox reference adapter (`InstaBoxSandboxProvider`, `InstaBoxSandbox`, SSE `exec`, `409` auto-wake, credential-free cross-pod reattach). |
| **Extensions (`extensions/`)** | [`openhusky-eval`](#openhusky-eval) | `extensions/openhusky-eval` | `0.6.0` <VersionBadge /> | Lossless JSONL `TrajectoryRecorder` (default redaction + tail sampling), fail-closed `ReplayToolInterceptor`, chaos `FaultInjector`, `ReplayLlmProvider`, ATIF v1.2 & OpenAI RL JSONL exporters, `EvalRunner` (`pass@k`, `pass^k`). |
| **Integrations (`integrations/`)** | [`openhusky-spring-boot-starter`](#openhusky-spring-boot-starter) | `integrations/openhusky-spring-boot-starter` | `0.6.0` | Thin Spring Boot 3.4+ auto-configuration, AOP-safe `@OpenHuskyTools`, `AgentRuntimeCustomizer`, `SmartLifecycle` graceful shutdown, optional SQLite / JDBC Cluster / OTel / AG-UI / A2A MVC SSE bridges. |
| **Apps (top-level)** | [`openhusky-harness`](#openhusky-harness) | `openhusky-harness` | `0.6.0` | Coding Agent Harness workbench (JDK 17+ HTTP daemon + React 19 UI + SQLite FTS5 + sandbox). |
| **Apps (top-level)** | [`openhusky-examples`](#openhusky-examples) | `openhusky-examples` | *Repo only* | Unified Interactive Showcase (`demo.openhusky.dev`: HuskyGear Shop Copilot + Enterprise Support Desk) & CLI examples. |

*(Plus root reactor parent POM `dev.openhusky:openhusky-parent:0.6.0` = 19 reactor modules total.)*

---

## Module Details

### `openhusky-bom`
- **Coordinates**: `dev.openhusky:openhusky-bom:0.6.0`
- **Role**: Importable Maven `<type>pom</type><scope>import</scope>` (or Gradle `platform(...)`) BOM managing all 16 published `dev.openhusky` library and application artifacts.

### `openhusky-ai`
- **Coordinates**: `dev.openhusky:openhusky-ai:0.6.0` · **Directory**: `core/openhusky-ai`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-ai](https://javadoc.io/doc/dev.openhusky/openhusky-ai)
- **Key Types**: `LlmProvider`, `LlmClient` (`ping`), `Providers`, `ProviderConfig`, `OpenAiCompat`, `OpenAiChatCompletionsProvider`, `OpenAiResponsesProvider`, `AnthropicMessagesProvider`, `GoogleGeminiProvider`, `ModelCatalog`, `ModelSpec`, `RetryInterceptor`, `FallbackProvider`, `CostTrackerInterceptor`, `MessageTransformer`, `ContextOverflowDetector`, `HttpErrorClassifier`, `AbortSignal` (`abortedAt`), `HuskyExecutors`.

### `openhusky-session`
- **Coordinates**: `dev.openhusky:openhusky-session:0.6.0` · **Directory**: `core/openhusky-session`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-session](https://javadoc.io/doc/dev.openhusky/openhusky-session)
- **Key Types**: `SessionStore` (`appendToLeafIfMatch`, `appendToLeafFenced`), `StaleSessionWriteException`, `SessionHeader`, `SessionEntry` (`MessageEntry`, `CompactionEntry`, `StatePatchEntry`, `ModelChangeEntry`, `SessionInfoEntry`, `CustomEntry`, `ApprovalGrantEntry`, `PendingApprovalEntry`), `SessionProjector`, `SessionQuery`, `InMemorySessionStore`, `JsonlSessionStore`.

### `openhusky-core`
- **Coordinates**: `dev.openhusky:openhusky-core:0.6.0` · **Directory**: `core/openhusky-core`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-core](https://javadoc.io/doc/dev.openhusky/openhusky-core)
- **Key Types**: `AgentRuntime` (`shutdownGracefully`), `AgentSession` (`resumeApproval`), `RunOptions`, `AgentLoop`, `AgentEvent`, `RunResult`, `CancelTiming`, `RunTerminationReason` (`SUSPENDED_WAITING_APPROVAL`, `NO_PROGRESS`), `ApprovalMode`, `ConcurrentRunPolicy`, `PendingApprovalPolicy`, `ModelBindingResolver`, `SessionLeaseManager`, `RunControlPlane`, `StructuredRunResult`, `StructuredOutputOptions`, `@Tool`, `@ToolParam`, `ToolContext` (`idempotencyKey`), `ToolResult`, `PermissionPolicy`, `ApprovalDecision`, `Principal`, `SessionAccessPolicy`, `DoomLoopGuardInterceptor`, `OutputOffloadToolInterceptor`, `CompactionCutPoint`, `StructuredCompactor`, `SubagentTool`.

### `openhusky-session-sqlite`
- **Coordinates**: `dev.openhusky:openhusky-session-sqlite:0.6.0` · **Directory**: `cluster/openhusky-session-sqlite`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-session-sqlite](https://javadoc.io/doc/dev.openhusky/openhusky-session-sqlite)
- **Key Types**: `SqliteSessionStore` (`open(Path)` and `fromDataSource(DataSource)`).

### `openhusky-session-jdbc`
- **Coordinates**: `dev.openhusky:openhusky-session-jdbc:0.6.0` <VersionBadge /> · **Directory**: `cluster/openhusky-session-jdbc`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-session-jdbc](https://javadoc.io/doc/dev.openhusky/openhusky-session-jdbc)
- **Key Types**: `JdbcSessionStore`, `JdbcDialect` (`POSTGRESQL`, `MYSQL`, `H2`), `V1__openhusky_session.sql`.

### `openhusky-cluster-jdbc`
- **Coordinates**: `dev.openhusky:openhusky-cluster-jdbc:0.6.0` <VersionBadge /> · **Directory**: `cluster/openhusky-cluster-jdbc`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-cluster-jdbc](https://javadoc.io/doc/dev.openhusky/openhusky-cluster-jdbc)
- **Key Types**: `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcEventStreamLog`, `JdbcA2aTaskStore`, `JdbcClusterSchema`, `V1__openhusky_cluster.sql`.

### `openhusky-agui`
- **Coordinates**: `dev.openhusky:openhusky-agui:0.6.0` · **Directory**: `protocols/openhusky-agui`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-agui](https://javadoc.io/doc/dev.openhusky/openhusky-agui)
- **Key Types**: `AgUiEvent`, `AgUiEventType`, `AgUiEventMapper`, `AgUiSseCodec`, `EventStreamLog`, `InMemoryEventStreamLog`, `AgUiSessionProjector`, `AgUiContextKeys`, `AgUiRunner`, `AgUiApprovalBroker`, `AgUiJdkHttpHandler`, `AgUiHttpPrincipalResolver`, `AgUiRunOptionsResolver`, `AgUiInputTransformer`, `AgUiAuthException`.

### `openhusky-a2a`
- **Coordinates**: `dev.openhusky:openhusky-a2a:0.6.0` <VersionBadge /> · **Directory**: `protocols/openhusky-a2a`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-a2a](https://javadoc.io/doc/dev.openhusky/openhusky-a2a)
- **Key Types**: `AgentCard`, `AgentCapabilities`, `AgentSkill`, `A2aTask`, `A2aTaskState`, `A2aMessage`, `A2aPart` (`TextPart`, `DataPart`, `FilePart`), `A2aArtifact`, `A2aStreamEvent`, `A2aJsonRpcCodec`, `A2aClient`, `A2aToolkit`, `A2aAgentTool`, `A2aTaskRunner`, `A2aTaskStore`, `InMemoryA2aTaskStore`, `A2aJdkHttpHandler`, `A2aHttpPrincipalResolver`, `A2aRunOptionsResolver`, `A2aAuthException`.

### `openhusky-mcp`
- **Coordinates**: `dev.openhusky:openhusky-mcp:0.6.0` · **Directory**: `protocols/openhusky-mcp`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-mcp](https://javadoc.io/doc/dev.openhusky/openhusky-mcp)
- **Key Types**: `McpClient`, `McpToolkit`, `McpServerConfig`, `McpToolAdapter`, `McpToolNaming`, `StdioMcpTransport`, `StreamableHttpMcpTransport`, `OAuthMcpAuthProvider`.

### `openhusky-skills`
- **Coordinates**: `dev.openhusky:openhusky-skills:0.6.0` · **Directory**: `protocols/openhusky-skills`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-skills](https://javadoc.io/doc/dev.openhusky/openhusky-skills)
- **Key Types**: `SkillRegistry`, `SkillToolkit`, `SkillContextComposer`, `InstructionLoader`, `DirectorySkillSource`, `ClasspathSkillSource`, `InMemorySkillSource`, `FrontmatterParser`.

### `openhusky-otel`
- **Coordinates**: `dev.openhusky:openhusky-otel:0.6.0` · **Directory**: `protocols/openhusky-otel`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-otel](https://javadoc.io/doc/dev.openhusky/openhusky-otel)
- **Key Types**: `OpenHuskyOtel`, `OpenHuskyOtelConfig` (`ContentCaptureMode`, `maxCapturedChars`, `trajectoryUriResolver`), `OtelGenAiContentMapper`, `OtelLlmInterceptor`.

### `openhusky-sandbox`
- **Coordinates**: `dev.openhusky:openhusky-sandbox:0.6.0` · **Directory**: `sandbox/openhusky-sandbox`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-sandbox](https://javadoc.io/doc/dev.openhusky/openhusky-sandbox)
- **Key Types**: `AgentSandbox`, `InMemorySandbox`, `LocalHostSandbox`, `LocalOsSandbox`, `DockerSandbox`, `SandboxToolkit`, `SandboxPaths`, `SandboxHandle`, `RemoteSandboxSpec`, `RemoteAgentSandbox`, `RemoteSandboxProvider`.

### `openhusky-sandbox-instabox`
- **Coordinates**: `dev.openhusky:openhusky-sandbox-instabox:0.6.0` <VersionBadge /> · **Directory**: `sandbox/openhusky-sandbox-instabox`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-sandbox-instabox](https://javadoc.io/doc/dev.openhusky/openhusky-sandbox-instabox)
- **Key Types**: `InstaBoxSandboxProvider`, `InstaBoxSandbox`.

### `openhusky-eval`
- **Coordinates**: `dev.openhusky:openhusky-eval:0.6.0` <VersionBadge /> · **Directory**: `extensions/openhusky-eval`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-eval](https://javadoc.io/doc/dev.openhusky/openhusky-eval)
- **Key Types**: `OpenHuskyEval`, `TrajectoryCassette`, `TrajectoryCodec`, `TrajectoryRecorder`, `TrajectoryRecorderConfig`, `TrajectoryFilter`, `TrajectoryRedactor`, `DefaultSensitiveKeyRedactor`, `TraceContextSupplier`, `JsonlFileTrajectorySink`, `InMemoryTrajectorySink`, `SessionTrajectoryImporter`, `ReplayToolInterceptor`, `ReplayMissPolicy`, `ReplayLlmProvider`, `FaultInjector`, `AtifTrajectoryExporter`, `OpenAiJsonlTrajectoryExporter`, `TrajectoryAssertions`, `TrajectoryGrader`, `EvalRunner`.

### `openhusky-spring-boot-starter`
- **Coordinates**: `dev.openhusky:openhusky-spring-boot-starter:0.6.0` · **Directory**: `integrations/openhusky-spring-boot-starter`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-spring-boot-starter](https://javadoc.io/doc/dev.openhusky/openhusky-spring-boot-starter)
- **Key Types**: `@OpenHuskyTools`, `AgentRuntimeCustomizer`, `SpringAgUiPrincipalResolver`, `SpringAgUiRunOptionsResolver`, `SpringA2aPrincipalResolver`, `SpringA2aRunOptionsResolver`, `SpringAnnotatedToolScanner`, `OpenHuskyProperties`, `OpenHuskyAutoConfiguration`, `OpenHuskyClusterAutoConfiguration`, `OpenHuskySqliteAutoConfiguration`, `OpenHuskyOtelAutoConfiguration`, `OpenHuskyAgUiAutoConfiguration`, `OpenHuskyAgUiMvcAutoConfiguration`, `OpenHuskyAgUiMvcController`, `OpenHuskyA2aAutoConfiguration`, `OpenHuskyA2aMvcAutoConfiguration`, `OpenHuskyA2aMvcController`.

### `openhusky-harness`
- **Coordinates**: `dev.openhusky:openhusky-harness:0.6.0` · **Directory**: `openhusky-harness`
- **Key Types**: `HarnessMain`, `HarnessServer`, `HarnessConfig` — coding agent workbench with React 19 UI, SQLite FTS5, and sandbox integration.

### `openhusky-examples`
- **Repository Module**: [`openhusky-examples`](https://github.com/openhusky-ai/openhusky/tree/main/openhusky-examples)
- **Key Types**: `OpenHuskyShowcaseApp`, `ShopBackend`, `SupportBackend`, `EcommerceGuideExample`.
