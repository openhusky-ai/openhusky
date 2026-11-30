# 11 模块全景矩阵

OpenHusky 在 `groupId = dev.openhusky` 下划分为 11 个职责清晰的 Maven 模块（统一要求 **JDK 21+**），并由 ArchUnit 测试强制守护模块间依赖方向，确保底层基座轻量无侵入。

::: info Maven Central 已发布坐标（`0.1.0`）与 `v0.2 / main`
除 `openhusky-otel`（即将随 `0.2.0` 发布）与仓库样例模块 `openhusky-examples` 外，其余 9 个运行时模块及父 POM 均已发布至 **Maven Central**（版本 **`0.1.0`**）。标注 <VersionBadge /> 的模块与 API 现已在 `main` 分支就绪。
:::

## 模块总览表

| 架构层级 | ArtifactId | Maven Central | 核心职责 |
|---|---|---|---|
| **底层底座** | [`openhusky-ai`](#openhusky-ai) | `0.1.0` | 4 协议流式大模型网关、`MessageTransformer`、重试、`FallbackProvider` 与成本/缓存统计。 |
| **底层底座** | [`openhusky-session`](#openhusky-session) | `0.1.0` | 只追加可分叉会话树（`fork`、`rewind`、`StatePatchEntry`、压缩）、`InMemorySessionStore` 与 `JsonlSessionStore`。 |
| **存储插件** | [`openhusky-session-sqlite`](#openhusky-session-sqlite) | `0.1.0` | 基于 SQLite WAL 模式与 FTS5（`unicode61`）全文检索的 `SqliteSessionStore`，支持外部 `DataSource`。 |
| **大脑微内核** | [`openhusky-core`](#openhusky-core) | `0.1.0` | `AgentRuntime`、`AgentSession`、虚拟线程 `AgentLoop`、`@Tool`、`PermissionPolicy`、`SubagentTool`、`promptStructured` <VersionBadge />、`SessionAccessPolicy` <VersionBadge />、`eventListener` <VersionBadge />。 |
| **可观测性** | [`openhusky-otel`](#openhusky-otel) | `v0.2 / main` <VersionBadge /> | OpenTelemetry GenAI 规范追踪（`invoke_agent`、`chat`、`execute_tool`）与虚拟线程上下文传播。 |
| **手（执行面）** | [`openhusky-sandbox`](#openhusky-sandbox) | `0.1.0` | `AgentSandbox` L0–L4 隔离平面（内存、宿主机边界、bwrap/Seatbelt、Docker）与 6 个 `SandboxToolkit` 原语。 |
| **外部工具** | [`openhusky-mcp`](#openhusky-mcp) | `0.1.0` | MCP（`2025-11-25`）客户端（Stdio 与 Streamable HTTP、SSE、OAuth 2.1 PKCE）及 `McpToolkit`。 |
| **领域知识** | [`openhusky-skills`](#openhusky-skills) | `0.1.0` | 渐进式 `agentskills.io` `SKILL.md` 发现（`Directory`、`Classpath`、`InMemory`）与 `AGENTS.md` 加载。 |
| **协议适配** | [`openhusky-agui`](#openhusky-agui) | `0.1.0` | AG-UI v1.0 SSE 编解码、RFC 6902 `STATE_DELTA`、`AgUiRunner`、`AgUiApprovalBroker`、`AgUiJdkHttpHandler`、`AgUiHttpPrincipalResolver` <VersionBadge />。 |
| **参考应用** | [`openhusky-harness`](#openhusky-harness) | `0.1.0` | 编程智能体工作台（JDK 21 HTTP 守护进程 + React 19 UI + SQLite FTS5）。 |
| **参考应用** | [`openhusky-examples`](#openhusky-examples) | *仅源码仓库* | 统一交互式 Showcase（`demo.openhusky.dev`：HuskyGear 电商导购 + 多租户企业客服台）与 CLI 样例。 |

---

## 各模块核心类型速查

### `openhusky-ai`
- **Maven 坐标**：`dev.openhusky:openhusky-ai:0.1.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-ai](https://javadoc.io/doc/dev.openhusky/openhusky-ai)
- **核心类**：`LlmProvider`、`LlmClient`、`Providers`、`OpenAiChatCompletionsProvider`、`OpenAiResponsesProvider`、`AnthropicMessagesProvider`、`GoogleGeminiProvider`、`ModelCatalog`、`ModelSpec`、`RetryInterceptor`、`FallbackProvider`、`CostTrackerInterceptor`、`MessageTransformer`。

### `openhusky-session`
- **Maven 坐标**：`dev.openhusky:openhusky-session:0.1.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-session](https://javadoc.io/doc/dev.openhusky/openhusky-session)
- **核心类**：`SessionStore`、`SessionHeader`、`SessionEntry`（`MessageEntry`、`CompactionEntry`、`StatePatchEntry`、`ModelChangeEntry`、`SessionInfoEntry`、`CustomEntry`）、`SessionProjector`、`SessionQuery`、`InMemorySessionStore`、`JsonlSessionStore`。

### `openhusky-session-sqlite`
- **Maven 坐标**：`dev.openhusky:openhusky-session-sqlite:0.1.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-session-sqlite](https://javadoc.io/doc/dev.openhusky/openhusky-session-sqlite)
- **核心类**：`SqliteSessionStore`（`open(Path)` 与 `fromDataSource(DataSource)`）。

### `openhusky-core`
- **Maven 坐标**：`dev.openhusky:openhusky-core:0.1.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-core](https://javadoc.io/doc/dev.openhusky/openhusky-core)
- **核心类**：`AgentRuntime`、`AgentSession`、`AgentLoop`、`AgentEvent`、`RunResult`、`StructuredRunResult` <VersionBadge />、`@Tool`、`@ToolParam`、`ToolContext`、`ToolResult`、`PermissionPolicy`、`ApprovalDecision`、`Principal`、`SessionAccessPolicy` <VersionBadge />、`DoomLoopGuardInterceptor`、`OutputOffloadToolInterceptor`、`SubagentTool`。

### `openhusky-otel`
- **Maven 坐标**：`dev.openhusky:openhusky-otel` <VersionBadge />
- **核心类**：`OpenHuskyOtel`、`OpenHuskyOtelConfig`。

### `openhusky-sandbox`
- **Maven 坐标**：`dev.openhusky:openhusky-sandbox:0.1.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-sandbox](https://javadoc.io/doc/dev.openhusky/openhusky-sandbox)
- **核心类**：`AgentSandbox`、`InMemorySandbox`、`LocalHostSandbox`、`LocalOsSandbox`、`DockerSandbox`、`SandboxToolkit`。

### `openhusky-mcp`
- **Maven 坐标**：`dev.openhusky:openhusky-mcp:0.1.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-mcp](https://javadoc.io/doc/dev.openhusky/openhusky-mcp)
- **核心类**：`McpClient`、`McpToolkit`、`McpServerConfig`、`McpToolAdapter`、`StdioMcpTransport`、`StreamableHttpMcpTransport`。

### `openhusky-skills`
- **Maven 坐标**：`dev.openhusky:openhusky-skills:0.1.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-skills](https://javadoc.io/doc/dev.openhusky/openhusky-skills)
- **核心类**：`SkillRegistry`、`SkillToolkit`、`SkillContextComposer`、`InstructionLoader`、`DirectorySkillSource`、`ClasspathSkillSource`、`InMemorySkillSource`、`FrontmatterParser`。

### `openhusky-agui`
- **Maven 坐标**：`dev.openhusky:openhusky-agui:0.1.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-agui](https://javadoc.io/doc/dev.openhusky/openhusky-agui)
- **核心类**：`AgUiEvent`、`AgUiEventMapper`、`AgUiSseCodec`、`AgUiRunner`、`AgUiApprovalBroker`、`AgUiJdkHttpHandler`、`AgUiHttpPrincipalResolver` <VersionBadge />、`AgUiAuthException` <VersionBadge />。

### `openhusky-harness`
- **Maven 坐标**：`dev.openhusky:openhusky-harness:0.1.0`
- **核心类**：`HarnessMain` — 集成 React 19 工作台、SQLite FTS5 与隔离沙箱的完整编程智能体应用。

### `openhusky-examples`
- **仓库模块**：[`openhusky-examples`](https://github.com/openhusky-ai/openhusky/tree/main/openhusky-examples)
- **核心类**：`OpenHuskyShowcaseApp`、`ShopBackend`、`SupportBackend`、`EcommerceGuideExample`。
