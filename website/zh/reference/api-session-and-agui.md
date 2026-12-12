# 会话、集群与协议 API 速查

本页汇总 `openhusky-session`、JDBC/SQLite 存储与集群、AG-UI、MCP、A2A、Agent Skills、OTel、Sandbox 与 DevUI 的核心接口与 HTTP 端点，便于快速索引。

## `openhusky-session`（事件溯源会话树）

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`SessionStore`** | `createSession(...)`, `append(...)`, `loadHead(id)`, `getActiveBranch(id)`, `query(SessionQuery)`, `deleteSession(id)` | 树状会话持久化 SPI（内置 `InMemorySessionStore`、`JsonlSessionStore`） |
| **`SessionEntry`** | `MessageEntry`, `StatePatchEntry`, `CompactionEntry`, `ModelChangeEntry`, `ProfileChangeEntry`, `PermissionPolicyChangeEntry`, `PendingApprovalEntry`, `ApprovalResolutionEntry` | Append-Only 不可变节点（`sealed interface`） |
| **`BranchSnapshot`** | `state()`, `activeProfileId()`, `modelBinding()`, `pendingApproval()` | 当前分支最新投影快照 |
| **`ActiveSessionWindow`** | `messages()`, `compactionSummary()` | 截断后的模型上下文窗口 |

## JDBC 存储与多 Pod 集群（`openhusky-session-jdbc` / `openhusky-cluster-jdbc` / `openhusky-session-sqlite`）

| 类型 | 入口方法 | 说明 |
| :--- | :--- | :--- |
| **`SqliteSessionStore`** | `SqliteSessionStore.open(path)` | 单机嵌入式 SQLite 会话存储 |
| **`JdbcSessionStore`** | `JdbcSessionStore.builder(dataSource).dialect(...).tablePrefix(...).fencingGuard(leaseManager.fencingGuard()).build()` | 生产级 JDBC 树状会话存储（多 Pod 集群需绑定 Lease `fencingGuard`） |
| **`SqlDialect`** | `name()`, `matches(product, url)`, `priority()`, DDL/分页/锁钩子 | 可通过 `ServiceLoader` 扩展 Oracle/SQL Server/达梦/OceanBase |
| **`JdbcSessionLeaseManager`** | `JdbcSessionLeaseManager.builder(dataSource).build()` | 独占会话 Fencing Lease 管理（先于 `JdbcSessionStore` 构建以提供 `fencingGuard()`） |
| **`JdbcRunControlPlane`** | `JdbcRunControlPlane.builder(dataSource).build()` | 跨 Pod 控制指令与 Exactly-Once 审批认领 |
| **`JdbcEventStreamLog`** | `JdbcEventStreamLog.builder(dataSource).build()` | 持久化有序 AG-UI 事件流（支撑 `Last-Event-ID` 断点续传） |
| **`JdbcArtifactStore` / `JdbcMemoryStore`** | `builder(dataSource).build()` | 多 Pod 共享产物与长期记忆表存储（`V4` 迁移） |
| **`JdbcScheduleStore` / `JdbcBackgroundTaskStore` / `JdbcA2aTaskStore`** | `builder(dataSource).build()` | 分布式定时唤醒、后台子代理与 A2A 任务表存储 |

## `openhusky-agui`（AG-UI v1.0 协议）

### Java API

- **`AgUiRunner.builder(runtime)`**：支持 `.eventStreamLog(...)`、`.approvalBroker(...)`，提供 `run(...)`、`runSequenced(...)`、`resumeApproval(...)`、`steer(...)`、`followUp(...)`、`abort(...)`、`approve(...)`、`getThreadStatus(...)`。
- **`AgUiJdkHttpHandler.builder(runner)`**：纯 JDK HTTP + SSE 处理器，支持 `.principalResolver(...)`、`.runOptionsResolver(...)`。

### HTTP 端点速查

| 方法与路径 | 说明 | 关键响应码 |
| :--- | :--- | :--- |
| `POST /agui/run`（或多 Agent `/agui/{agent}/run`） | 启动会话并输出 SSE 流 | `200` SSE / `401` / `403` / `409` / `413` / **`429`** (Quota) |
| `GET /agui/runs/{runId}/events` | 携带 `Last-Event-ID` 断点续传/跨 Pod 追尾 | `200` SSE / `404` |
| `GET /agui/threads/{threadId}/status` | 查询运行态、挂起审批与当前状态快照 | `200` JSON / `403` / `404` |
| `POST /agui/steer` / `follow-up` / `abort` | 实时纠偏、追加追问与优雅中止 | `200` JSON / `403` / `404` |
| `POST /agui/approve` | 提交审批（含参数改写）；`SUSPEND` 模式直接返回续跑 SSE | `200` SSE 或 JSON / `404` / `409` |

## `openhusky-mcp`（MCP 双向协议）

| 方向 | 核心类 | 关键方法 |
| :--- | :--- | :--- |
| **客户端** | `StreamableHttpMcpTransport`、`StdioMcpTransport`、`McpClient`、`McpToolkit`、`McpResourceToolkit`、`McpPromptMapper`、`McpAuthProvider` | `SessionMode.{TENANT_SCOPED_STATEFUL, STATELESS, SHARED_STATEFUL}`、`toolkit.asToolProvider()`、`toolkit.resourceToolkit()`、`toolkit.serverInstructions()`、`McpPromptMapper.toMessages(...)`、`McpAuthProvider.perRequest(...)` |
| **服务端** | `McpServer`、`McpHttpServer`、`StdioMcpServerTransport`、`McpServerResource`、`McpServerResourceTemplate`、`McpServerPrompt` | `McpServer.builder().toolsFrom(...).agentTool(...).resource(...).resourceTemplate(...).prompt(...).permissionPolicy(...).stateless(true)` |

## `openhusky-a2a` & `openhusky-skills`

- **A2A 服务端**：`A2aTaskRunner.builder(runtime).agentCard(...).build()`、`A2aJdkHttpHandler.builder(taskRunner).principalResolver(...).build()`（暴露 `/.well-known/agent-card.json` 与 `/a2a` JSON-RPC 2.0 + SSE）。
- **A2A 客户端**：`A2aToolkit.builder().addAgent(A2aRemoteConfig.builder(alias, url).bearerToken(...).build()).build()`。
- **Agent Skills**：`SkillRegistry.builder().source(new DirectorySkillSource(dir)).build()`、`SkillToolkit.tools(registry)`（`load_skill`、`read_skill_resource`）、`SkillContextComposer.builder().skillRegistry(registry).instructions(InstructionLoader.load(root, cwd)).build()`。

## `openhusky-otel`、`openhusky-sandbox` & `openhusky-devui`

| 模块 | 核心 API |
| :--- | :--- |
| **`openhusky-otel`** | `OpenHuskyOtel.install(runtimeBuilder, openTelemetry, config)`、`OpenHuskyOtelConfig.builder().agentName(...).contentCaptureMode(...).metricsEnabled(true)`、`OpenHuskyOtel.llmInterceptor(...)` |
| **`openhusky-sandbox`** | `InMemorySandbox`（L0）、`LocalHostSandbox.of(dir)`（L1）、`LocalOsSandbox.of(dir)`（L2）、`DockerSandbox.builder(image)`（L3）、`RemoteSandboxProvider` / `InstaBoxSandboxProvider.builder()`（L4）、`SandboxToolkit.tools(sandbox)` / `readOnlyTools(sandbox)` |
| **`openhusky-devui`** | `OpenHuskyDevUi.serve(runtime, 8089)`、`OpenHuskyDevUi.builder().agent(name, runtime).defaultAgent(...).host(...).port(...).readOnly(...).allowRemote(...).principalResolver(...).start()` |

## 下一步

- [Spring Boot 配置参考](/zh/reference/configuration) — 通过 `application.yml` 声明式装配上述所有模块
- [快速开始](/zh/guide/getting-started) — 回到快速入门或浏览 [端到端场景配方](/zh/manual/recipes)
