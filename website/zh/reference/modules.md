# 19 模块矩阵（16 BOM 发布制品）

OpenHusky 在 `groupId = dev.openhusky` 下包含 **19 个 Maven Reactor 模块**（含父 POM `openhusky-parent`），仓库源码按 6 个能力域目录分组（`core/`、`protocols/`、`sandbox/`、`cluster/`、`extensions/`、`integrations/`，加顶层 BOM 与参考应用），对外发布的 Maven Central 坐标始终保持平级简洁（统一兼容 **JDK 17 LTS+**，并在 **JDK 21+** 上经由 `HuskyExecutors` 自动启用原生虚拟线程）。全部 13 套 ArchUnit 架构测试守卫模块间依赖边界。

::: info Maven Central 已发布坐标（`0.5.0`）
全部 **16 个由 BOM 统一管理的公共制品**（`openhusky-ai`、`openhusky-session`、`openhusky-session-sqlite`、`openhusky-session-jdbc`、`openhusky-cluster-jdbc`、`openhusky-core`、`openhusky-otel`、`openhusky-mcp`、`openhusky-agui`、`openhusky-a2a`、`openhusky-skills`、`openhusky-sandbox`、`openhusky-sandbox-instabox`、`openhusky-eval`、`openhusky-harness`、`openhusky-spring-boot-starter`）及 `openhusky-bom`、`openhusky-parent` 均发布至 **Maven Central**（版本 **`0.5.0`**）。`openhusky-examples` 为仅源码仓库的演示应用模块。
:::

## 模块总览表

| 能力域 | ArtifactId | 目录路径 | Maven Central | 核心职责 |
|---|---|---|---|---|
| **依赖 BOM** | [`openhusky-bom`](#openhusky-bom) | `openhusky-bom` | `0.5.0` | Maven BOM，统一锁定全部 16 个可发布 `dev.openhusky` 制品版本。 |
| **微内核 (`core/`)** | [`openhusky-ai`](#openhusky-ai) | `core/openhusky-ai` | `0.5.0` | 4 种原生流式大模型协议驱动、流式中途 `ToolCallEnd`、`MessageTransformer`、`RetryInterceptor`、`FallbackProvider`、`LlmClient.ping`、成本/缓存记账。 |
| **微内核 (`core/`)** | [`openhusky-session`](#openhusky-session) | `core/openhusky-session` | `0.5.0` | 事件溯源只追加会话树（`fork`、`rewindTo`、Fencing CAS、`StatePatchEntry`、`ApprovalGrantEntry`、`PendingApprovalEntry`、压缩锚点）、`InMemorySessionStore` 与 `JsonlSessionStore`。 |
| **微内核 (`core/`)** | [`openhusky-core`](#openhusky-core) | `core/openhusky-core` | `0.5.0` | **Agent 运行时微内核**：`AgentRuntime`、`AgentSession`、虚拟线程 `AgentLoop`、可选流式 `eagerToolExecution`、`RunOptions`、集群 SPI（`SessionLeaseManager` / `RunControlPlane`）、`ApprovalMode.SUSPEND`、三阶段 `CancelTiming`、`NO_PROGRESS`、`@Tool`、`PermissionPolicy`、`SubagentTool`、`promptStructured`。 |
| **持久化与集群 (`cluster/`)** | [`openhusky-session-sqlite`](#openhusky-session-sqlite) | `cluster/openhusky-session-sqlite` | `0.5.0` | 单机 SQLite WAL 模式与 FTS5（`unicode61`）全文检索 `SqliteSessionStore`，支持外部 `DataSource`。 |
| **持久化与集群 (`cluster/`)** | [`openhusky-session-jdbc`](#openhusky-session-jdbc) | `cluster/openhusky-session-jdbc` | `0.5.0` <VersionBadge /> | 纯 JDBC `JdbcSessionStore`（PostgreSQL / MySQL / H2），提供行锁 `FOR UPDATE` CAS、单调 `fencing_epoch` 与 `V1__openhusky_session.sql`。 |
| **持久化与集群 (`cluster/`)** | [`openhusky-cluster-jdbc`](#openhusky-cluster-jdbc) | `cluster/openhusky-cluster-jdbc` | `0.5.0` <VersionBadge /> | 纯 JDBC `JdbcSessionLeaseManager`、`JdbcRunControlPlane`（可选 PG `LISTEN/NOTIFY`）、`JdbcEventStreamLog`、`JdbcA2aTaskStore` 与 `V1__openhusky_cluster.sql`。 |
| **协议与观测 (`protocols/`)** | [`openhusky-agui`](#openhusky-agui) | `protocols/openhusky-agui` | `0.5.0` | AG-UI v1.0 可续传 SSE（`EventStreamLog` + `Last-Event-ID`）、RFC 6902 `STATE_DELTA`、`AgUiSessionProjector`、`AgUiRunner`、`AgUiApprovalBroker`、`AgUiJdkHttpHandler`。 |
| **协议与观测 (`protocols/`)** | [`openhusky-a2a`](#openhusky-a2a) | `protocols/openhusky-a2a` | `0.5.0` <VersionBadge /> | Agent2Agent（A2A）客户端（`A2aClient`、`A2aToolkit`、`A2aAgentTool`）与服务端（`A2aTaskRunner`、`A2aTaskStore`、`A2aJdkHttpHandler`、`/.well-known/agent-card.json`、`input-required` ↔ HITL）。 |
| **协议与观测 (`protocols/`)** | [`openhusky-mcp`](#openhusky-mcp) | `protocols/openhusky-mcp` | `0.5.0` | MCP（`2025-11-25`）客户端（Stdio 与 Streamable HTTP、SSE、OAuth 2.1 PKCE）及 `McpToolkit`。 |
| **协议与观测 (`protocols/`)** | [`openhusky-skills`](#openhusky-skills) | `protocols/openhusky-skills` | `0.5.0` | 渐进式 `agentskills.io` `SKILL.md` 发现（`Directory`、`Classpath`、`InMemory`）与层级化 `AGENTS.md` 加载。 |
| **协议与观测 (`protocols/`)** | [`openhusky-otel`](#openhusky-otel) | `protocols/openhusky-otel` | `0.5.0` | OpenTelemetry GenAI 2025–2026 规范追踪（`ContentCaptureMode`、`parts[]`、`gen_ai.truncated`、RFC-016 耗时/取消指标、轨迹 `_ref`）与虚拟线程上下文穿透。 |
| **沙箱执行 (`sandbox/`)** | [`openhusky-sandbox`](#openhusky-sandbox) | `sandbox/openhusky-sandbox` | `0.5.0` | 100% 厂商中立的 `AgentSandbox` L0–L3（内存、宿主机路径约束、`bwrap`/Seatbelt、Docker）、L4 远端 SPI（`SandboxHandle`、`RemoteSandboxProvider`）及 6 项 `SandboxToolkit` 原语。 |
| **沙箱执行 (`sandbox/`)** | [`openhusky-sandbox-instabox`](#openhusky-sandbox-instabox) | `sandbox/openhusky-sandbox-instabox` | `0.5.0` <VersionBadge /> | Tier L4 Firecracker 远端沙箱官方参考扩展（`InstaBoxSandboxProvider`、`InstaBoxSandbox`、SSE 流式 `exec`、`409` 自动唤醒、无凭证跨 Pod 接管）。 |
| **评测与扩展 (`extensions/`)** | [`openhusky-eval`](#openhusky-eval) | `extensions/openhusky-eval` | `0.5.0` <VersionBadge /> | 无损 JSONL `TrajectoryRecorder`（默认脱敏 + 尾采样）、Fail-Closed `ReplayToolInterceptor`、混沌 `FaultInjector`、`ReplayLlmProvider`、ATIF v1.2 / OpenAI RL JSONL 导出及 `EvalRunner`（`pass@k`/`pass^k`）。 |
| **框架集成 (`integrations/`)** | [`openhusky-spring-boot-starter`](#openhusky-spring-boot-starter) | `integrations/openhusky-spring-boot-starter` | `0.5.0` | 超薄 Spring Boot 3.4+ 自动装配：`@OpenHuskyTools`（支持 AOP 代理）、`AgentRuntimeCustomizer`、`SmartLifecycle` 优雅停机，及可选 SQLite / JDBC 集群 / OTel / AG-UI / A2A MVC SSE 桥接。 |
| **参考应用（顶层）** | [`openhusky-harness`](#openhusky-harness) | `openhusky-harness` | `0.5.0` | 独立编程智能体工作台（JDK 17+ HTTP 守护进程 + React 19 UI + SQLite FTS5 + 沙箱）。 |
| **参考应用（顶层）** | [`openhusky-examples`](#openhusky-examples) | `openhusky-examples` | *仅源码仓库* | 统一交互式 Showcase（`demo.openhusky.dev`：HuskyGear 电商导购 + 多租户企业客服台）与 CLI 样例。 |

*（加顶层父 POM `dev.openhusky:openhusky-parent:0.5.0`，Reactor 共 19 个模块。）*

---

## 各模块坐标与核心类型速查

### `openhusky-bom`
- **Maven 坐标**：`dev.openhusky:openhusky-bom:0.5.0`
- **职责**：可通过 `<type>pom</type><scope>import</scope>`（或 Gradle `platform(...)`）导入的 Maven BOM，统一管理全部 16 个已发布 `dev.openhusky` 制品版本。

### `openhusky-ai`
- **Maven 坐标**：`dev.openhusky:openhusky-ai:0.5.0` · **目录**：`core/openhusky-ai`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-ai](https://javadoc.io/doc/dev.openhusky/openhusky-ai)
- **核心类型**：`LlmProvider`、`LlmClient`（`ping`）、`Providers`、`ProviderConfig`、`OpenAiChatCompletionsProvider`、`OpenAiResponsesProvider`、`AnthropicMessagesProvider`、`GoogleGeminiProvider`、`OpenAiCompat`、`ModelCatalog`、`ModelSpec`、`RetryInterceptor`、`FallbackProvider`、`CostTrackerInterceptor`、`MessageTransformer`、`ContextOverflowDetector`、`HttpErrorClassifier`、`AbortSignal`（`abortedAt`）、`HuskyExecutors`。

### `openhusky-session`
- **Maven 坐标**：`dev.openhusky:openhusky-session:0.5.0` · **目录**：`core/openhusky-session`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-session](https://javadoc.io/doc/dev.openhusky/openhusky-session)
- **核心类型**：`SessionStore`（`appendToLeafIfMatch`、`appendToLeafFenced`）、`StaleSessionWriteException`、`SessionHeader`、`SessionEntry`（`MessageEntry`、`CompactionEntry`、`StatePatchEntry`、`ModelChangeEntry`、`SessionInfoEntry`、`CustomEntry`、`ApprovalGrantEntry`、`PendingApprovalEntry`）、`SessionProjector`、`SessionQuery`、`InMemorySessionStore`、`JsonlSessionStore`。

### `openhusky-core`
- **Maven 坐标**：`dev.openhusky:openhusky-core:0.5.0` · **目录**：`core/openhusky-core`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-core](https://javadoc.io/doc/dev.openhusky/openhusky-core)
- **核心类型**：`AgentRuntime`（`shutdownGracefully`）、`AgentSession`（`resumeApproval`）、`RunOptions`、`AgentLoop`、`AgentEvent`、`RunResult`、`CancelTiming`、`RunTerminationReason`（`SUSPENDED_WAITING_APPROVAL`、`NO_PROGRESS`）、`ApprovalMode`、`ConcurrentRunPolicy`、`PendingApprovalPolicy`、`ModelBindingResolver`、`SessionLeaseManager`、`RunControlPlane`、`StructuredRunResult`、`StructuredOutputOptions`、`@Tool`、`@ToolParam`、`ToolContext`（`idempotencyKey`）、`ToolResult`、`PermissionPolicy`、`ApprovalDecision`、`Principal`、`SessionAccessPolicy`、`CompactionCutPoint`、`StructuredCompactor`、`DoomLoopGuardInterceptor`、`OutputOffloadToolInterceptor`、`SubagentTool`。

### `openhusky-session-sqlite`
- **Maven 坐标**：`dev.openhusky:openhusky-session-sqlite:0.5.0` · **目录**：`cluster/openhusky-session-sqlite`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-session-sqlite](https://javadoc.io/doc/dev.openhusky/openhusky-session-sqlite)
- **核心类型**：`SqliteSessionStore`（`open(Path)` 与 `fromDataSource(DataSource)`）。

### `openhusky-session-jdbc`
- **Maven 坐标**：`dev.openhusky:openhusky-session-jdbc:0.5.0` <VersionBadge /> · **目录**：`cluster/openhusky-session-jdbc`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-session-jdbc](https://javadoc.io/doc/dev.openhusky/openhusky-session-jdbc)
- **核心类型**：`JdbcSessionStore`、`JdbcDialect`（`POSTGRESQL`、`MYSQL`、`H2`）、`V1__openhusky_session.sql`。

### `openhusky-cluster-jdbc`
- **Maven 坐标**：`dev.openhusky:openhusky-cluster-jdbc:0.5.0` <VersionBadge /> · **目录**：`cluster/openhusky-cluster-jdbc`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-cluster-jdbc](https://javadoc.io/doc/dev.openhusky/openhusky-cluster-jdbc)
- **核心类型**：`JdbcSessionLeaseManager`、`JdbcRunControlPlane`、`JdbcEventStreamLog`、`JdbcA2aTaskStore`、`JdbcClusterSchema`、`V1__openhusky_cluster.sql`。

### `openhusky-agui`
- **Maven 坐标**：`dev.openhusky:openhusky-agui:0.5.0` · **目录**：`protocols/openhusky-agui`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-agui](https://javadoc.io/doc/dev.openhusky/openhusky-agui)
- **核心类型**：`AgUiEvent`、`AgUiEventType`、`AgUiEventMapper`、`AgUiSseCodec`、`EventStreamLog`、`InMemoryEventStreamLog`、`AgUiSessionProjector`、`AgUiContextKeys`、`AgUiRunner`、`AgUiApprovalBroker`、`AgUiJdkHttpHandler`、`AgUiHttpPrincipalResolver`、`AgUiRunOptionsResolver`、`AgUiInputTransformer`、`AgUiAuthException`。

### `openhusky-a2a`
- **Maven 坐标**：`dev.openhusky:openhusky-a2a:0.5.0` <VersionBadge /> · **目录**：`protocols/openhusky-a2a`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-a2a](https://javadoc.io/doc/dev.openhusky/openhusky-a2a)
- **核心类型**：`AgentCard`、`AgentCapabilities`、`AgentSkill`、`A2aTask`、`A2aTaskState`、`A2aMessage`、`A2aPart`（`TextPart`、`DataPart`、`FilePart`）、`A2aArtifact`、`A2aStreamEvent`、`A2aJsonRpcCodec`、`A2aClient`、`A2aToolkit`、`A2aAgentTool`、`A2aTaskRunner`、`A2aTaskStore`、`InMemoryA2aTaskStore`、`A2aJdkHttpHandler`、`A2aHttpPrincipalResolver`、`A2aRunOptionsResolver`、`A2aAuthException`。

### `openhusky-mcp`
- **Maven 坐标**：`dev.openhusky:openhusky-mcp:0.5.0` · **目录**：`protocols/openhusky-mcp`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-mcp](https://javadoc.io/doc/dev.openhusky/openhusky-mcp)
- **核心类型**：`McpClient`、`McpToolkit`、`McpServerConfig`、`McpToolAdapter`、`McpToolNaming`、`StdioMcpTransport`、`StreamableHttpMcpTransport`、`OAuthMcpAuthProvider`。

### `openhusky-skills`
- **Maven 坐标**：`dev.openhusky:openhusky-skills:0.5.0` · **目录**：`protocols/openhusky-skills`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-skills](https://javadoc.io/doc/dev.openhusky/openhusky-skills)
- **核心类型**：`SkillRegistry`、`SkillToolkit`、`SkillContextComposer`、`InstructionLoader`、`DirectorySkillSource`、`ClasspathSkillSource`、`InMemorySkillSource`、`FrontmatterParser`。

### `openhusky-otel`
- **Maven 坐标**：`dev.openhusky:openhusky-otel:0.5.0` · **目录**：`protocols/openhusky-otel`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-otel](https://javadoc.io/doc/dev.openhusky/openhusky-otel)
- **核心类型**：`OpenHuskyOtel`、`OpenHuskyOtelConfig`（`ContentCaptureMode`、`maxCapturedChars`、`trajectoryUriResolver`）、`OtelGenAiContentMapper`、`OtelLlmInterceptor`。

### `openhusky-sandbox`
- **Maven 坐标**：`dev.openhusky:openhusky-sandbox:0.5.0` · **目录**：`sandbox/openhusky-sandbox`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-sandbox](https://javadoc.io/doc/dev.openhusky/openhusky-sandbox)
- **核心类型**：`AgentSandbox`、`InMemorySandbox`、`LocalHostSandbox`、`LocalOsSandbox`、`DockerSandbox`、`SandboxToolkit`、`SandboxPaths`、`SandboxHandle`、`RemoteSandboxSpec`、`RemoteAgentSandbox`、`RemoteSandboxProvider`。

### `openhusky-sandbox-instabox`
- **Maven 坐标**：`dev.openhusky:openhusky-sandbox-instabox:0.5.0` <VersionBadge /> · **目录**：`sandbox/openhusky-sandbox-instabox`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-sandbox-instabox](https://javadoc.io/doc/dev.openhusky/openhusky-sandbox-instabox)
- **核心类型**：`InstaBoxSandboxProvider`、`InstaBoxSandbox`。

### `openhusky-eval`
- **Maven 坐标**：`dev.openhusky:openhusky-eval:0.5.0` <VersionBadge /> · **目录**：`extensions/openhusky-eval`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-eval](https://javadoc.io/doc/dev.openhusky/openhusky-eval)
- **核心类型**：`OpenHuskyEval`、`TrajectoryCassette`、`TrajectoryCodec`、`TrajectoryRecorder`、`TrajectoryRecorderConfig`、`TrajectoryFilter`、`TrajectoryRedactor`、`DefaultSensitiveKeyRedactor`、`TraceContextSupplier`、`JsonlFileTrajectorySink`、`InMemoryTrajectorySink`、`SessionTrajectoryImporter`、`ReplayToolInterceptor`、`ReplayMissPolicy`、`ReplayLlmProvider`、`FaultInjector`、`AtifTrajectoryExporter`、`OpenAiJsonlTrajectoryExporter`、`TrajectoryAssertions`、`TrajectoryGrader`、`EvalRunner`。

### `openhusky-spring-boot-starter`
- **Maven 坐标**：`dev.openhusky:openhusky-spring-boot-starter:0.5.0` · **目录**：`integrations/openhusky-spring-boot-starter`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-spring-boot-starter](https://javadoc.io/doc/dev.openhusky/openhusky-spring-boot-starter)
- **核心类型**：`@OpenHuskyTools`、`AgentRuntimeCustomizer`、`SpringAgUiPrincipalResolver`、`SpringAgUiRunOptionsResolver`、`SpringA2aPrincipalResolver`、`SpringA2aRunOptionsResolver`、`SpringAnnotatedToolScanner`、`OpenHuskyProperties`、`OpenHuskyAutoConfiguration`、`OpenHuskyClusterAutoConfiguration`、`OpenHuskySqliteAutoConfiguration`、`OpenHuskyOtelAutoConfiguration`、`OpenHuskyAgUiAutoConfiguration`、`OpenHuskyAgUiMvcAutoConfiguration`、`OpenHuskyAgUiMvcController`、`OpenHuskyA2aAutoConfiguration`、`OpenHuskyA2aMvcAutoConfiguration`、`OpenHuskyA2aMvcController`。

### `openhusky-harness`
- **Maven 坐标**：`dev.openhusky:openhusky-harness:0.5.0` · **目录**：`openhusky-harness`
- **核心类型**：`HarnessMain`、`HarnessConfig`、`HarnessServer` — 集成 React 19 工作台、SQLite FTS5 与隔离沙箱的完整编程智能体应用。

### `openhusky-examples`
- **仓库模块**：[`openhusky-examples`](https://github.com/openhusky-ai/openhusky/tree/main/openhusky-examples)
- **核心类型**：`OpenHuskyShowcaseApp`、`ShopBackend`、`SupportBackend`、`EcommerceGuideExample`。
