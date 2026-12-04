# 13 模块全景矩阵

OpenHusky 在 `groupId = dev.openhusky` 下划分为 13 个职责清晰的 Maven 模块（自 `0.3.1+` 起统一兼容 **JDK 17+**，并在 **JDK 21+** 上自动启用原生虚拟线程），并由 ArchUnit 自动化测试守护模块间依赖方向，确保底层基座轻量无侵入。

::: info Maven Central 已发布坐标（`0.4.0`）
除仓库参考应用模块 `openhusky-examples` 外，其余全部 12 个运行时、BOM、Spring 集成与参考工作台模块（`openhusky-bom`、`openhusky-ai`、`openhusky-session`、`openhusky-session-sqlite`、`openhusky-core`、`openhusky-otel`、`openhusky-mcp`、`openhusky-agui`、`openhusky-skills`、`openhusky-sandbox`、`openhusky-spring-boot-starter`、`openhusky-harness`）以及父 POM 均已发布至 **Maven Central**（版本 **`0.4.0`**）。
:::

## 模块总览表

| 架构层级 | ArtifactId | Maven Central | 核心职责 |
|---|---|---|---|
| **依赖管理 BOM** | [`openhusky-bom`](#openhusky-bom) | `0.4.0` <VersionBadge /> | Maven BOM，统一锁定全部 11 个可发布 `dev.openhusky` 模块版本。 |
| **底层底座** | [`openhusky-ai`](#openhusky-ai) | `0.4.0` | 4 种原生流式大模型协议驱动、`MessageTransformer`、重试与故障转移网关、成本/缓存记账。 |
| **底层底座** | [`openhusky-session`](#openhusky-session) | `0.4.0` | 事件溯源只追加会话树（`fork`、`rewindTo`、`StatePatchEntry`、压缩锚点）、`InMemorySessionStore` 与 `JsonlSessionStore`。 |
| **存储插件** | [`openhusky-session-sqlite`](#openhusky-session-sqlite) | `0.4.0` | 基于 SQLite WAL 模式与 FTS5（`unicode61`）全文检索的 `SqliteSessionStore`，支持外部 `DataSource`。 |
| **微内核** | [`openhusky-core`](#openhusky-core) | `0.4.0` | **Agent 运行时微内核**：`AgentRuntime`、`AgentSession`、虚拟线程 `AgentLoop`、`@Tool`、`PermissionPolicy`、`SubagentTool`、`promptStructured`、`SessionAccessPolicy`、三轨拦截器。 |
| **可观测性** | [`openhusky-otel`](#openhusky-otel) | `0.4.0` | OpenTelemetry GenAI 规范追踪（`invoke_agent`、`chat`、`execute_tool`）与虚拟线程上下文穿透。 |
| **执行平面** | [`openhusky-sandbox`](#openhusky-sandbox) | `0.4.0` | **沙箱执行层**：`AgentSandbox` L0–L4 分级隔离（内存、宿主机路径约束、`bwrap`/Seatbelt、Docker）与 6 项 `SandboxToolkit` 原语。 |
| **外部工具** | [`openhusky-mcp`](#openhusky-mcp) | `0.4.0` | MCP（`2025-11-25`）客户端（Stdio 与 Streamable HTTP、SSE、OAuth 2.1 PKCE）及 `McpToolkit`。 |
| **领域知识** | [`openhusky-skills`](#openhusky-skills) | `0.4.0` | 渐进式 `agentskills.io` `SKILL.md` 发现（`Directory`、`Classpath`、`InMemory`）与层级化 `AGENTS.md` 加载。 |
| **协议适配** | [`openhusky-agui`](#openhusky-agui) | `0.4.0` | AG-UI v1.0 SSE 编解码、RFC 6902 `STATE_DELTA`、`AgUiRunner`、`AgUiApprovalBroker`、`AgUiJdkHttpHandler`、`AgUiHttpPrincipalResolver`。 |
| **Spring 集成** | [`openhusky-spring-boot-starter`](#openhusky-spring-boot-starter) | `0.4.0` <VersionBadge /> | 超薄 Spring Boot 3.4+ 自动装配：`@OpenHuskyTools`、`SpringAnnotatedToolScanner`（支持 AOP 代理）、`AgentRuntimeCustomizer`，以及可选 OTel / SQLite / AG-UI MVC SSE 桥接。 |
| **参考工作台** | [`openhusky-harness`](#openhusky-harness) | `0.4.0` | 独立编程智能体工作台（JDK 17+ HTTP 守护进程 + React 19 UI + SQLite FTS5 + 沙箱）。 |
| **参考应用** | [`openhusky-examples`](#openhusky-examples) | *仅源码仓库* | 统一交互式 Showcase（`demo.openhusky.dev`：HuskyGear 电商导购 + 多租户企业客服台）与 CLI 样例。 |

---

## 各模块坐标与核心类型速查

### `openhusky-bom`
- **Maven 坐标**：`dev.openhusky:openhusky-bom:0.4.0` <VersionBadge />
- **职责**：可通过 `<type>pom</type><scope>import</scope>`（或 Gradle `platform(...)`）导入的 Maven BOM，统一管理全部已发布 `dev.openhusky` 模块版本。

### `openhusky-ai`
- **Maven 坐标**：`dev.openhusky:openhusky-ai:0.4.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-ai](https://javadoc.io/doc/dev.openhusky/openhusky-ai)
- **核心类型**：`LlmProvider`、`LlmClient`、`Providers`、`OpenAiChatCompletionsProvider`、`OpenAiResponsesProvider`、`AnthropicMessagesProvider`、`GoogleGeminiProvider`、`OpenAiCompat`、`ModelCatalog`、`ModelSpec`、`RetryInterceptor`、`FallbackProvider`、`CostTrackerInterceptor`、`MessageTransformer`、`ContextOverflowDetector`、`HttpErrorClassifier`、`EnvProxySelector`。

### `openhusky-session`
- **Maven 坐标**：`dev.openhusky:openhusky-session:0.4.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-session](https://javadoc.io/doc/dev.openhusky/openhusky-session)
- **核心类型**：`SessionStore`、`SessionHeader`、`SessionEntry`（`MessageEntry`、`CompactionEntry`、`StatePatchEntry`、`ModelChangeEntry`、`SessionInfoEntry`、`CustomEntry`）、`SessionProjector`、`SessionQuery`、`InMemorySessionStore`、`JsonlSessionStore`。

### `openhusky-session-sqlite`
- **Maven 坐标**：`dev.openhusky:openhusky-session-sqlite:0.4.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-session-sqlite](https://javadoc.io/doc/dev.openhusky/openhusky-session-sqlite)
- **核心类型**：`SqliteSessionStore`（`open(Path)` 与 `fromDataSource(DataSource)`）。

### `openhusky-core`
- **Maven 坐标**：`dev.openhusky:openhusky-core:0.4.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-core](https://javadoc.io/doc/dev.openhusky/openhusky-core)
- **核心类型**：`AgentRuntime`、`AgentSession`、`AgentLoop`、`AgentEvent`、`RunResult`、`StructuredRunResult`、`StructuredOutputOptions`、`@Tool`、`@ToolParam`、`ToolContext`、`ToolResult`、`PermissionPolicy`、`ApprovalDecision`、`Principal`、`SessionAccessPolicy`、`CompactionCutPoint`、`StructuredCompactor`、`ToolPairSanitizer`、`DoomLoopGuardInterceptor`、`OutputOffloadToolInterceptor`、`SubagentTool`。

### `openhusky-otel`
- **Maven 坐标**：`dev.openhusky:openhusky-otel:0.4.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-otel](https://javadoc.io/doc/dev.openhusky/openhusky-otel)
- **核心类型**：`OpenHuskyOtel`、`OpenHuskyOtelConfig`、`OtelLlmInterceptor`。

### `openhusky-sandbox`
- **Maven 坐标**：`dev.openhusky:openhusky-sandbox:0.4.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-sandbox](https://javadoc.io/doc/dev.openhusky/openhusky-sandbox)
- **核心类型**：`AgentSandbox`、`InMemorySandbox`、`LocalHostSandbox`、`LocalOsSandbox`、`DockerSandbox`、`SandboxToolkit`。

### `openhusky-mcp`
- **Maven 坐标**：`dev.openhusky:openhusky-mcp:0.4.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-mcp](https://javadoc.io/doc/dev.openhusky/openhusky-mcp)
- **核心类型**：`McpClient`、`McpToolkit`、`McpServerConfig`、`McpToolAdapter`、`McpToolNaming`、`StdioMcpTransport`、`StreamableHttpMcpTransport`、`OAuthMcpAuthProvider`。

### `openhusky-skills`
- **Maven 坐标**：`dev.openhusky:openhusky-skills:0.4.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-skills](https://javadoc.io/doc/dev.openhusky/openhusky-skills)
- **核心类型**：`SkillRegistry`、`SkillToolkit`、`SkillContextComposer`、`InstructionLoader`、`DirectorySkillSource`、`ClasspathSkillSource`、`InMemorySkillSource`、`FrontmatterParser`。

### `openhusky-agui`
- **Maven 坐标**：`dev.openhusky:openhusky-agui:0.4.0`
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-agui](https://javadoc.io/doc/dev.openhusky/openhusky-agui)
- **核心类型**：`AgUiEvent`、`AgUiEventType`、`AgUiEventMapper`、`AgUiSseCodec`、`AgUiRunner`、`AgUiApprovalBroker`、`AgUiJdkHttpHandler`、`AgUiHttpPrincipalResolver`、`AgUiAuthException`。

### `openhusky-spring-boot-starter`
- **Maven 坐标**：`dev.openhusky:openhusky-spring-boot-starter:0.4.0` <VersionBadge />
- **Javadoc**：[javadoc.io/doc/dev.openhusky/openhusky-spring-boot-starter](https://javadoc.io/doc/dev.openhusky/openhusky-spring-boot-starter)
- **核心类型**：`@OpenHuskyTools`、`AgentRuntimeCustomizer`、`SpringAgUiPrincipalResolver`、`SpringAnnotatedToolScanner`、`OpenHuskyProperties`、`OpenHuskyAutoConfiguration`、`OpenHuskySqliteAutoConfiguration`、`OpenHuskyOtelAutoConfiguration`、`OpenHuskyAgUiAutoConfiguration`、`OpenHuskyAgUiMvcAutoConfiguration`、`OpenHuskyAgUiMvcController`。

### `openhusky-harness`
- **Maven 坐标**：`dev.openhusky:openhusky-harness:0.4.0`
- **核心类型**：`HarnessMain`、`HarnessConfig`、`HarnessServer` — 集成 React 19 工作台、SQLite FTS5 与隔离沙箱的完整编程智能体应用。

### `openhusky-examples`
- **仓库模块**：[`openhusky-examples`](https://github.com/openhusky-ai/openhusky/tree/main/openhusky-examples)
- **核心类型**：`OpenHuskyShowcaseApp`、`ShopBackend`、`SupportBackend`、`EcommerceGuideExample`。
