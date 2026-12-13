# 会话、集群与协议 API 速查

本页汇总 OpenHusky `0.7.2` 中 `openhusky-session`、`openhusky-session-jdbc`、`openhusky-cluster-jdbc`、`openhusky-agui`、`openhusky-a2a`、`openhusky-mcp`、`openhusky-skills`、`openhusky-otel`、`openhusky-sandbox` 与 `openhusky-devui` 的核心接口与 HTTP 端点。

## 1. `openhusky-session`（事件溯源会话树）

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`SessionStore`** | `createSession(header)`, `loadHeader(id)`, `loadHead(id)`, `append(sessionId, expectedLeafId, entry)`, `getActiveBranch(id)`, `list(SessionQuery)`, `rewind(id, targetEntryId)`, `fork(sourceId, fromEntryId, newHeader)`, `delete(sessionId)` | 树状会话持久化 SPI（内置 `InMemorySessionStore`、`JsonlSessionStore`、`SqliteSessionStore`） |
| **`SessionEntry`** | `MessageEntry`, `CompactionEntry`, `StatePatchEntry`, `ModelChangeEntry`, `ProfileChangeEntry`, `SessionInfoEntry`, `CustomEntry`, `ApprovalGrantEntry`, `PendingApprovalEntry` | Append-Only 不可变节点（`sealed interface`） |
| **`SessionHead` & `BranchSnapshot`** | `messages()`, `state()`（`Map<String, Map<String, Object>>`） | 当前叶指针与投影状态快照 |

## 2. JDBC 存储与多 Pod 集群（`openhusky-session-jdbc` / `openhusky-cluster-jdbc`）

### `JdbcCluster` 统一门面（`dev.openhusky.cluster.jdbc.JdbcCluster`）

推荐通过单一 `DataSource` 构建 `JdbcCluster`，自动对齐 `SqlDialect`、表前缀、数据库权威时钟（`clock == null`）以及 `JdbcSessionLeaseManager.fencingGuard()`：

| 访问器 / 构建方法 | 返回类型 | 对应迁移脚本 |
| :--- | :--- | :--- |
| `sessionStore()` | `JdbcSessionStore`（自动挂载 `leaseManager().fencingGuard()`） | `V1` |
| `leaseManager()` | `JdbcSessionLeaseManager` | `V2` |
| `controlPlane()` | `JdbcRunControlPlane`（支持 `controlPollInterval`、`pgNotifyChannel`） | `V2` / `V5` |
| **`turnStore()`** | `JdbcTurnStore`（自动装配 `leaseManager`、`sessionStore`、`approvalStore`） | `V5` |
| **`toolExecutionJournal()`** | `JdbcToolExecutionJournal`（自动装配 `turnStore`、`sessionStore`） | `V5` |
| **`approvalStore()`** | `JdbcApprovalStore` | `V5` |
| `scheduleStore()` / `backgroundTaskStore()` | `JdbcScheduleStore` / `JdbcBackgroundTaskStore` | `V3` / `V5` |
| `artifactStore()` / `memoryStore()` | `JdbcArtifactStore` / `JdbcMemoryStore` | `V4` |

### 独立 JDBC 组件与方言 SPI

| 类型 | 所属包 | 说明 |
| :--- | :--- | :--- |
| **`JdbcSessionStore`** | `session.jdbc` | 生产级 JDBC 树状会话存储（手动装配时需传入 `.fencingGuard(leaseManager.fencingGuard())`） |
| **`SqlDialect` / `JdbcDialect`** | `session.jdbc` | 通过 `ServiceLoader` 扩展 Oracle/SQL Server/达梦/OceanBase；内置 `POSTGRESQL`、`MYSQL`、`H2` |
| **`JdbcEventStreamLog`** | `cluster.jdbc.agui` | 持久化有序 AG-UI 事件流（`Last-Event-ID`、`open_spans_json`、代际与 Incarnation 栅栏；`V2`/`V5`） |
| **`JdbcA2aTaskStore`** | `cluster.jdbc.a2a` | 事务行锁保护的多 Pod A2A 任务存储（`V2`） |

## 3. `openhusky-agui`（AG-UI v1.0 协议与持久流桥接）

### Java API

| 类型 | 关键方法 / 职责 |
| :--- | :--- |
| **`AgUiRunner`** | `builder(runtime)`（支持 `.approvalBroker(...)`、`.eventStreamLog(...)`、`.durableTurnRuntime(...)`、`.durableStreamBridge(...)`）；Direct API：`run`、`runSequenced`、`resumeApproval`、`steer`、`followUp`、`abort`、`approve`、`getThreadStatus`、`streamRun`；Durable API：`submitTurn`、`getTurn`、`listTurns`、`cancelTurn`、`reconcileTurn`、`resumeDurableApproval`、`streamTurn`、`findDurableTurnIdForApproval` |
| **`DurableAgUiStreamBridge`** | 实现 `DurableTurnObserver`，将多轮尝试收敛为单一逻辑 AG-UI 流：`attach(durableRuntime, eventStreamLog, [emitInitialStateSnapshot])`、`create(eventStreamLog, [turnStore], emitInitialStateSnapshot)`、`ownsRunId(runId)`、`purgeStaleUnterminated(maxIdleAge)`。挂起/让出/重试时不提前发 `RUN_FINISHED`，接管崩溃流时依据 `open_spans_json` 自动补齐闭合帧 |
| **`EventStreamLog`** | `StreamIdentity(sessionId, incarnation)`、`SequencedEvent`、`OpenSpansSnapshot`、`StreamMetadata`、`WriterClaimResult`；方法：`claimWriterGeneration`、`appendFenced`、`markTerminalFenced`、`revokeWriter`、`purgeIfIncarnationMatches`、`purgeStaleUnterminated`、`readAfter`、`subscribe`、`onTerminal`（过期写入抛出 `StaleStreamWriteException`） |
| **`AgUiJdkHttpHandler`** | 纯 JDK HTTP + SSE 处理器，自动暴露 Direct 与 `/turns` 持久端点，支持 `.principalResolver(...)`、`.runOptionsResolver(...)`、`.disconnectPolicy(...)` |

### HTTP 端点速查（纯 JDK 与 Spring MVC 一致）

| 方法与路径 | 请求 / 请求头 | 响应与状态码 |
| :--- | :--- | :--- |
| `POST {basePath}/run` | `AgUiRunInput` JSON | `200` SSE（或 `202` 排队 / `401` / `403` / `409` / `429` / `503`） |
| `GET {basePath}/runs/{runId}/stream` | `Last-Event-ID` 或 `?afterSeq=` | `200` SSE（跨 Pod 断点续传/追尾）/ `404` |
| `GET {basePath}/threads/{threadId}/status` | 认证头 | `200` JSON（`ThreadStatus` 与挂起审批信息）/ `403` / `404` |
| `POST {basePath}/steer` / `follow-up` / `abort` | `threadId` + `instruction` / `message` / `reason` | `200`（或 `follow-up` 返回 `202`）JSON |
| `POST {basePath}/approve` | `{"approvalId","decision":"APPROVE_ONCE\|APPROVE_SESSION\|REJECT","turnId?","threadId?","modifiedArguments?","reason?"}` | 若匹配持久轮次则路由至 `resumeDurableApproval`（返回 `202` JSON 或 `Accept: text/event-stream` 实时 SSE）；否则走 Direct `BLOCKING` / `SUSPEND` 恢复 |
| **`POST {basePath}/turns`** *(持久执行)* | `TurnSubmission` JSON（`sessionId`/`threadId`、`prompt`/`messages`、`idempotencyKey?`、`source?`、`metadata?`） | `202 Accepted`（脱敏 `TurnView` JSON）或携带 `Accept: text/event-stream` 返回 `200` 实时 SSE（`403` / `409` / `429` / `503`） |
| **`GET {basePath}/turns/{turnId}`** *(持久执行)* | 认证头 | `200` 脱敏 `TurnView` JSON（跨租户返回 `403`，不存在返回 `404`） |
| **`GET {basePath}/turns/{turnId}/events`** *（别名 `/stream`）* | `Last-Event-ID`（优先）或 `?afterSeq=` | `200` `text/event-stream`（跨崩溃与跨挂起逻辑轮次续传 SSE） |
| **`POST {basePath}/turns/{turnId}/cancel`** *(持久执行)* | 可选 `{"reason":"..."}` | `200 OK` 更新后的 `TurnView` JSON |
| **`POST {basePath}/turns/{turnId}/reconcile`** *(持久执行)* | `{"assistantMessageEntryId","toolCallId","resolutionType","auditReason","resultText?","isError?","stateNamespace?","stateDelta?"}` | `200 OK`（`turn`、`turnResumed`、`journalStatus`、`auditId`）或 `403 Forbidden`（`ReconciliationDeniedException`） |

*（Spring Boot 多 Agent 部署会自动挂载 `{basePath}/{agent}/...` 命名路由。）*

## 4. `openhusky-mcp`（MCP 2025-11-25 双向协议）

| 方向 | 核心类 | 关键方法 |
| :--- | :--- | :--- |
| **客户端** | `StreamableHttpMcpTransport`、`StdioMcpTransport`、`McpClient`、`McpToolkit`、`McpResourceToolkit`、`McpPromptMapper`、`McpAuthProvider`、`McpOAuthClient` | `SessionMode.{TENANT_SCOPED_STATEFUL, STATELESS, SHARED_STATEFUL}`、`toolkit.asToolProvider()`、`toolkit.resourceToolkit()`、`toolkit.serverInstructions()`、`McpPromptMapper.toMessages(...)`、`McpAuthProvider.perRequest(...)` |
| **服务端** | `McpServer`、`McpHttpServer`、`StdioMcpServerTransport`、`McpServerResource`、`McpServerResourceTemplate`、`McpServerPrompt` | `McpServer.builder().toolsFrom(...).agentTool(...).resource(...).resourceTemplate(...).prompt(...).permissionPolicy(...).stateless(true)` |

## 5. `openhusky-a2a`、`openhusky-skills`、`openhusky-otel`、`openhusky-sandbox` & `openhusky-devui`

| 模块 | 核心 API |
| :--- | :--- |
| **`openhusky-a2a`** | 服务端：`A2aTaskRunner.builder(runtime).agentCard(...).build()`、`A2aJdkHttpHandler`；客户端：`A2aToolkit.builder().addAgent(...)` |
| **`openhusky-skills`** | `SkillRegistry.builder().source(new DirectorySkillSource(dir)).build()`、`SkillToolkit.tools(registry)`、`SkillContextComposer`、`InstructionLoader`（`AGENTS.md`） |
| **`openhusky-otel`** | `OpenHuskyOtel.install(runtimeBuilder, openTelemetry, config)`、`OpenHuskyOtel.durableTurnObserver(openTelemetry, config, turnStore)`（`OtelDurableTurnObserver`）、`OpenHuskyOtel.install(durableBuilder, ...)`、`OpenHuskyOtelConfig`、`OpenHuskyOtel.llmInterceptor(...)` |
| **`openhusky-sandbox`** | `InMemorySandbox`（L0）、`LocalHostSandbox`（L1）、`LocalOsSandbox`（L2）、`DockerSandbox`（L3）、`RemoteSandboxProvider` / `InstaBoxSandboxProvider`（L4）、`SandboxToolkit.tools(sandbox)` / `readOnlyTools(sandbox)` |
| **`openhusky-devui`** | `OpenHuskyDevUi.serve(runtime, 8089)`、`OpenHuskyDevUi.builder().agent(...).readOnly(...).allowRemote(...).principalResolver(...).start()` |

## 下一步

- [Spring Boot 配置参考](/zh/reference/configuration) — 通过 `application.yml` 声明式装配上述所有模块
- [核心、模型与持久执行 API 速查](/zh/reference/api-core) — 查阅 `DurableTurnRuntime`、`DurableExecutionBridge` 与内核 API
- [端到端场景配方](/zh/manual/recipes) — 直接复制可落地的生产架构代码模板
