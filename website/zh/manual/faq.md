# 常见问题（FAQ）

本页汇总了 OpenHusky `0.7.2` 在架构选型、JDK 17/21 虚拟线程、Direct 与 Durable 执行模式、崩溃恢复与未知副作用对账、存储后端、协议安全及生产运维中的高频实践问题。

---

## 1. 架构与 JDK 17/21 虚拟线程

### 为什么 OpenHusky 坚持零框架的 Java 17+ 微内核设计？
企业级 Java 服务运行环境各异——有的基于 Spring Boot 3.x 微服务，有的运行在纯 JDK CLI、桌面工作台或自研 RPC 容器中。将 `openhusky-ai`、`openhusky-session`、`openhusky-core`、`protocols/*`、`sandbox/*`、`extensions/*` 与 `cluster/*` 与 Spring、Reactor、Netty、Servlet API 和 JPA/Hibernate 彻底解耦，可以做到最小传递依赖、毫秒级冷启动以及零框架锁定。可选的 Spring Boot 3.x 自动装配全部隔离在 `openhusky-spring-boot-starter` 中，并由 15 套 ArchUnit 架构守卫测试在每次构建时自动校验。

### OpenHusky 如何同时兼容 JDK 17 与 JDK 21+ 原生虚拟线程？
编译基线统一锁定在 Java 17（`<maven.compiler.release>17</maven.compiler.release>`），所有线程与线程池创建全部收敛至 `dev.openhusky.ai.util.HuskyExecutors`（`newVirtualOrCachedExecutor`、`newThreadFactory`、`startThread`、`isVirtual`、`close`）。部署在 JDK 21+ 时无需更换任何依赖或开关，即自动以原生虚拟线程运行；在 JDK 17 下则自动平滑回退为命名守护平台线程池。同时，代码规范严禁跨越阻塞 I/O 持有 `synchronized` 锁，全面采用 `ReentrantLock` 避免虚拟线程 Pinning。

### 不使用 Spring Boot 也能完整使用 OpenHusky（含持久执行与 HTTP/SSE）吗？
完全可以。所有核心引擎、持久执行（`DurableTurnRuntime`）、协议服务端（`AgUiJdkHttpHandler`、`McpHttpServer`、`A2aJdkHttpHandler`）与 `JdbcCluster` 均只依赖纯 JDK 17+（HTTP 服务基于 JDK 内置 `com.sun.net.httpserver`）。只有在需要 `application.yml` 声明式装配、Spring MVC 路由、Micrometer 桥接或 `SmartLifecycle` 停机托管时，才需要引入 `openhusky-spring-boot-starter`。

---

## 2. Direct 模式 vs. Durable 模式与统一循环

### `AgentSession.prompt()`（Direct 模式）与 `DurableTurnRuntime`（Durable 模式）有什么区别？
- **Direct 模式（`AgentSession.prompt()`）**：在调用方当前 Pod 内即时抢占租约执行，零额外持久队列数据库往返，支持 `EagerToolDispatcher` 与 `promptStructured()`，适合低延迟交互对话与本地 CLI。
- **Durable 模式（`DurableTurnRuntime.submit()`）**：提供按会话严格 FIFO 排队（`openhusky_turns`）、数据库时钟 Fencing Lease、步级 `ContinuationCheckpoint` 落盘、预写式工具日志（`openhusky_turn_tool_executions`）、不确定副作用 Fail-Closed 对账以及跨 Pod `Last-Event-ID` 断点续传。

### 启用 Durable 模式需要重写 Agent、工具或护栏吗？
不需要。两种模式在内核中共享同一套 `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)` 推理驱动器（RFC-029），仅由 `DirectTurnHost` 与 `DurableTurnHost` 分别承载边界持久化策略。你编写的 `@Tool`、`ToolProvider`、`InputGuardrail`、`OutputStreamGuardrail`、`PermissionPolicy`、`QuotaPolicy`、`AgentProfile` 交接、`SessionCompactor` 与 `ScheduleDispatcher` 在两种模式下行为完全一致。

### 同一个 `sessionId` 可以混用 `AgentSession.prompt()` 和 `DurableTurnRuntime.submit()` 吗？
不可以。出于状态一致性保护，会话一旦接入持久模式（`durable_mode = TRUE`），该约束单向不可逆：后续任何直接通过 `AgentSession` 发起的内联写入都会被 Fail-Closed 拦截并抛出 `DurableSessionConflictException`（`HTTP 409`），防止绕过检查点破坏分支历史。如果希望在历史对话基础上开启非持久交互分支，请先调用 `fork()` 派生出一个新的 `sessionId`。

### Durable 模式是否支持 `EagerToolDispatcher` 和 `promptStructured()`？
RFC-028 v1 显式禁用了这两项特性。`DurableTurnHost` 会关闭 `EagerToolDispatcher`（`disableEagerExecution = true`），确保工具批次按确定性顺序提交；`DurableTurnRuntime.submitStructured(...)` 会抛出 `UnsupportedOperationException`（`TurnSubmission.metadata()` 中也不允许传入 `responseFormat` 或 `structuredOutput`）。需要强类型结构化抽取时，请在 Direct 模式下调用 `AgentSession.promptStructured(...)`，或让工具返回结构化 JSON。

---

## 3. 崩溃恢复、`kill -9` 与未知副作用对账

### Worker Pod 在执行中途发生 `kill -9` 或 OOM 崩溃后会怎样？
崩溃节点的心跳停止后，一旦 `openhusky_session_leases.expires_at <= dbNow`，其他健康 Pod 的巡检器（`reclaimStaleOnce()`）会原子推进 `fencing_token = fencing_token + 1`（瞬间通过 `StaleTurnOwnershipException` 封锁任何假死旧节点的延迟写入）、递增 `recovery_attempts`、撤销旧流写入权并将轮次重新放回 `QUEUED`。新接管节点会从 `ContinuationCheckpoint` 精准续跑，绝不重复调用已提交的大模型步骤，也不重跑已完成并记忆化的工具。

### OpenHusky 如何保证非只读工具（如扣款/退款）在崩溃后绝对不会重复执行？
通过三层协同防线实现：
1. **预写式 `DISPATCHED` 日志**：调用任何非只读写工具前，`ToolInvocationRunner` 会先在 `openhusky_turn_tool_executions` 写入一条受租约保护的 `DISPATCHED` 记录。
2. **步级唯一 69 字符 `ToolContext.idempotencyKey()`**：每次调用都会生成基于 `(sessionId, turnId, assistantMessageEntryId, toolCallId)` 的规范幂等键 `ohv1:<sha256>`，跨崩溃重跑保持不变，下游业务网关可直接据此实现端到端防重。
3. **Fail-Closed 默认策略 `ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`**：非 `readOnly` 工具默认启用该策略。一旦执行途中崩溃或超时，轮次直接挂起为 `SUSPENDED_UNKNOWN_EFFECT`，既不自动重跑，也不允许把不确定异常喂给模型诱导其重复调用。

### 谁有权限解决 `SUSPENDED_UNKNOWN_EFFECT`？有哪些处理选项？
必须同时满足 `SessionAccessPolicy` 与 `TurnReconciliationPolicy`（默认 `TurnReconciliationPolicy.denyAll()`）双层校验的授权操作员。运维人员先通过 `listUnknownEffects(operator, turnId)` 获取 `durableIdempotencyKey()` 去外部支付/业务账本核查真实状态，再调用 `reconcileUnknownEffect(...)`（或 `POST /agui/turns/{turnId}/reconcile`）下发四种 `ReconciliationResolution` 之一：
- `SUPPLY_RESULT`：直接录入已核实的外部结果（`JournalResultPayload`），不重跑工具即续跑后续步骤。
- `ALLOW_RETRY`：确认外部确实未执行，放行一次受保护的重试。
- `FAIL_TO_MODEL`：将结构化错误回传给模型，由模型自主决策下一步。
- `CANCEL_TURN`：安全中止轮次并清理会话状态。

### 多 Pod 集群中 `ApprovalMode.SUSPEND` 与 `ApprovalMode.BLOCKING` 有何差异？
`BLOCKING` 模式会阻塞当前 Worker 线程等待内存中的 `AgUiApprovalBroker`，要求审批回调必须命中同一台机器；而 `ApprovalMode.SUSPEND` 在请求人工审批时会立即释放租约、`fencing_token + 1` 并释放虚拟线程，将轮次停留在 `SUSPENDED_WAITING_APPROVAL`（持久模式下决策原子写入 `openhusky_approvals`）。集群内任意一台 Pod 都能处理 `resumeApproval(...)` / `POST /agui/approve`，恢复执行时再由 `RunOptionsResolver` 动态水合租户密钥与策略——数据库中绝不保存任何 API Key。

---

## 4. 存储选型、SQLite / PG / MySQL 与自定义 SPI

### SQLite（`openhusky-session-sqlite`）支持运行 `DurableTurnRuntime` 吗？
`openhusky-session-sqlite` 提供单机直接会话使用的 `SqliteSessionStore`（`openhusky.session.store=sqlite`），适合 `openhusky-harness` 和桌面/CLI 应用。开箱即用的 JDBC 持久轮次队列（`JdbcTurnStore`、`JdbcToolExecutionJournal`、`JdbcApprovalStore`）位于 `openhusky-cluster-jdbc`，面向 PostgreSQL 13+、MySQL 8.0/8.4+ 与 H2（本地测试亦可使用 `openhusky-core` 内置的 `InMemoryTurnStore`）。

### 可以不用 JDBC，而是对接 Redis、MongoDB、Temporal 或自研 MQ 吗？
可以。`openhusky-core` 零 `java.sql.*` 依赖，提供两条清晰接入路径：
1. 实现纯 Java 存储 SPI（`TurnStore`、`ToolExecutionJournal`、`ApprovalStore`、`SessionLeaseManager`、`RunControlPlane`、`SessionStore`）对接自有存储引擎。
2. 通过公共执行桥接入口 `DurableExecutionBridge.forRuntime(runtime).executeTurn(request)`，直接由外部调度系统（如 Temporal 或消息队列消费者）驱动 OpenHusky 的 11 阶段状态机。

### 如何在 Oracle、SQL Server、达梦（DM8）或 OceanBase 上部署？
实现 `dev.openhusky.session.jdbc.SqlDialect` 接口，通过标准 `META-INF/services/dev.openhusky.session.jdbc.SqlDialect` 注册后即可自动被 `JdbcCluster` 与 `JdbcSessionStore` 识别，再配合对应数据库方言的 `V1–V5` DDL 脚本即可上线。

---

## 5. 工具、护栏、开放协议与沙箱

### 为什么我注册的工具或 MCP 工具被运行时拒绝执行？
`AgentRuntime` 默认采用 `PermissionPolicy.failClosed()`（未显式放行的工具一律拒绝），且远程 MCP 工具默认 `trustReadOnlyHint = false`。请检查是否在权限策略中显式 `allow(...)` 了工具名或前缀通配符（注意 MCP 默认带 `mcp__<server>__<tool>` 前缀，同会话切换带 `transfer_to_<profile>` 前缀），且优先级始终为 `DENY > REQUIRE_APPROVAL > ALLOW`。

### AG-UI SSE 事件流如何做到跨越 Pod 重启与移动网络断线续传？
`DurableAgUiStreamBridge` 会将每个带单调递增序号的事件帧（`id: <seqId>`）与当前未闭合标签快照 `OpenSpansSnapshot`（`open_spans_json`）同步持久化到 `EventStreamLog`（`JdbcEventStreamLog`）。客户端携带 `Last-Event-ID` 重连任意入口 Pod 的 `GET /agui/turns/{turnId}/events` 时，`AgUiRunStreamTailer` 会先订阅再补发缺失帧（若历史帧已被保留策略裁剪，则自动从 `SessionStore` 重建 `STATE_SNAPSHOT` / `MESSAGES_SNAPSHOT`），并在发生 Worker 切换时自动补齐未闭合的 `TEXT_MESSAGE_END` / `TOOL_CALL_END` / `STEP_FINISHED` 帧。

---

## 6. Spring Boot 与生产运维

### 为什么 Spring Boot 启动失败或在访问 AG-UI / A2A / DevUI 时返回 `403`？
所有对外 HTTP 入口均采用 **Fail-Closed 安全默认**：
- `openhusky.agui.mvc.allow-anonymous` 与 `openhusky.a2a.allow-anonymous` 默认均为 `false`；生产必须注册 `SpringAgUiPrincipalResolver` / `SpringA2aPrincipalResolver`（仅本地开发可显式开启 `allow-anonymous: true`）。
- `openhusky.devui.enabled` 默认为 `false`，且 `openhusky.devui.allow-remote` 默认为 `false`（自动拦截非本机回环地址及携带 `X-Forwarded-*` 代理头的请求并返回 `403`）。

### K8s 滚动发布收到 `SIGTERM` 时，正在执行的持久轮次会丢失或白白消耗重试次数吗？
不会。`OpenHuskyDurableLifecycle`（`SmartLifecycle`）会在收到 `SIGTERM` 时调用 `DurableTurnRuntime.shutdownGracefully(gracefulShutdownTimeout)`（默认 `15s`）：停止认领新任务，并向在途 Worker 发送 `AbortCause.COOPERATIVE_YIELD`。运行中轮次在最近步骤边界持久化检查点后让出租约，仅递增 `yield_count` 而**不消耗 `recoveryAttempts` 预算**，随后由健康 Pod 无缝续跑。请确保 K8s `terminationGracePeriodSeconds` 大于 `graceful-shutdown-timeout`。

## 下一步

- [持久执行总览](/zh/durable/) — 深入对比 Direct 与 Durable 两种模式及六大核心保障
- [生产部署与运维手册](/zh/manual/production-handbook) — 查阅 `V1–V5` 迁移、MySQL 时钟与 PromQL 告警
- [测试、异常体系与故障排查手册](/zh/manual/testing-and-troubleshooting) — 离线故障注入测试与排错速查表
