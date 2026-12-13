# 持久执行总览

OpenHusky `0.7.2` 在与进程内执行完全相同的 `AgentLoop` 之上，提供了可选开启、抗崩溃的**持久执行（Durable Execution）**层（`DurableTurnRuntime`）——无需引入任何外部消息中间件或独立工作流引擎，即可获得按会话严格 FIFO 排队、基于数据库时钟的防脑裂租约（Fencing Lease）、WAL 工具执行日志、不确定副作用失败关闭对账、跨 Pod 人工审批与可断点续传的 `Last-Event-ID` AG-UI SSE 事件流。

::: tip 核心心智模型：同一套 Agent，按需启用持久性
你**无需**为了持久执行而重写 Agent、工具、安全护栏或权限策略。只需接入纯 JDBC 集群模块（`openhusky-cluster-jdbc`）或自定义 SPI 存储，OpenHusky 就会通过 `DurableTurnHost` 驱动同一条 `AgentLoop`，完整保留 L1/L2 的所有核心能力。
:::

## Direct 模式 vs. Durable 模式

根据业务对故障容忍度与延迟预算的要求选择合适的运行层级：

| 维度 | Direct 模式（`AgentSession.prompt()`） | Durable 模式（`DurableTurnRuntime.submit()`） |
| --- | --- | --- |
| **适用场景** | 低延迟交互对话、本地 CLI、短生命周期无状态请求 | 多步长耗时任务、支付/退款等关键写操作、抗崩溃后台任务、多租户 SaaS |
| **执行内核** | `AgentLoop.runTurn(..., DirectTurnHost)` | `AgentLoop.runTurn(..., DurableTurnHost)`——推理顺序与策略校验完全一致 |
| **单步额外开销** | 零额外持久状态库往返 | 同步持久化 `ContinuationCheckpoint` 与预写式 `ToolExecutionJournal` |
| **Pod 崩溃（`kill -9`）** | 当前运行终止；调用方需从最后落盘的 `SessionEntry` 重试 | 健康 Pod 接管过期租约、推进 `fencing_token`，从 `ContinuationCheckpoint` 自动续跑 |
| **写工具中途崩溃** | 外部调用成功与否未知 | **默认失败关闭（Fail-Closed）**，进入 `SUSPENDED_UNKNOWN_EFFECT`，禁止模型重复发起写操作 |
| **提交语义** | 在调用方当前 Pod 抢占租约同步执行 | 进入按会话严格 FIFO 队列，支持 `(session_id, idempotency_key)` 幂等去重 |
| **投机工具与结构化输出** | 支持 `EagerToolDispatcher` 与 `promptStructured()` | v1 版本显式禁用（拒绝 `EagerToolDispatcher` 与 `submitStructured`） |
| **会话隔离** | 未配置 `TurnStore` 时零开销 | 首次接入即标记 `durable_mode = TRUE`；后续 Direct 写入抛出 `DurableSessionConflictException` |

## 分层架构（在统一 `AgentLoop` 之上叠加 L3）

OpenHusky 从架构上杜绝了"异步持久化引擎"与"同步对话循环"两套实现逐渐分叉的问题。依据 RFC-029 设计，两种运行模式共用同一个 `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)` 驱动器：

```text
                       ┌─────────────────────────────────────────────┐
                       │   客户端 / API 接入 Pod（HTTP 或纯 Java）    │
                       │  POST /agui/turns · GET /agui/turns/{id}/events
                       └──────────┬──────────────────────┬───────────┘
                                  │ submit(principal)    │ 订阅 Last-Event-ID
                                  ▼                      ▼
┌────────────────────────────────────────────────────────────────────────────────┐
│                             共享持久存储与协调平面                             │
│  ┌──────────────────────┐  ┌─────────────────────────┐  ┌───────────────────┐  │
│  │ openhusky_turns &    │  │ openhusky_session_leases│  │ openhusky_run_    │  │
│  │ session_queues (FIFO)│  │ (DB 时钟 fencing_token) │  │ streams & events  │  │
│  └──────────┬───────────┘  └────────────┬────────────┘  └─────────▲─────────┘  │
│             │                           │                         │            │
│  ┌──────────┴───────────────────────────┴─────────────────────────┴─────────┐  │
│  │ openhusky_turn_tool_executions (WAL) · openhusky_approvals · sessions    │  │
│  └──────────────────────────────────────▲───────────────────────────────────┘  │
└─────────────────────────────────────────┼──────────────────────────────────────┘
                                          │ claimNextRunnable + 统一心跳续租
               ┌──────────────────────────┴──────────────────────────┐
               ▼                                                     ▼
┌──────────────────────────────┐                      ┌──────────────────────────────┐
│  Worker Pod A                │                      │  Worker Pod B                │
│  DurableTurnRuntime          │                      │  DurableTurnRuntime          │
│   └─ DurableExecutionBridge  │                      │   └─ DurableExecutionBridge  │
│       └─ DurableTurnHost     │                      │       └─ DurableTurnHost     │
│           └─ AgentLoop       │                      │           └─ AgentLoop       │
└──────────────────────────────┘                      └──────────────────────────────┘
```

由于 `DirectTurnHost` 与 `DurableTurnHost` 共享完全一致的业务判定顺序，**所有核心能力在 Durable 模式下均可直接复用**：

- `InputGuardrail` 与 `OutputStreamGuardrail` 的顺序校验与拦截落盘策略
- `QuotaPolicy` 并发配额、限流退避与 Token/时长预算控制
- `AgentProfile` 同会话专家交接（`HandoffTool`）
- `BackgroundSubagentManager` 与 `ScheduleDispatcher` 唤醒自动路由至 `DurableTurnRuntime`
- `SessionCompactor` 上下文溢出压缩与 OpenTelemetry（`OtelDurableTurnObserver`）链路指标

## 六大核心保障

1. **权威 Fencing Lease 防脑裂**：每个运行中的 Turn 都绑定四元组 `DurableOwnership(ownerInstanceId, executionGeneration, leaseFencingToken, executionIncarnation)`。释放、让出或回收租约时均以数据库时钟（`CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)`）原子递增 `fencing_token = fencing_token + 1`，瞬间封锁旧 Pod 对 `SessionStore`、`TurnStore`、`ToolExecutionJournal` 与 `EventStreamLog` 的延迟写入。
2. **按会话严格 FIFO 排队**：`openhusky_durable_session_queues` 通过预留队头 `active_turn_id` 锁住所有非终态轮次（`QUEUED`、`RUNNING`、`SUSPENDED_WAITING_APPROVAL`、`SUSPENDED_UNKNOWN_EFFECT`）。处于退避或挂起中的队头 Turn 绝不会被同会话后续提交插队超越。
3. **预写式工具日志（WAL）与结果记忆化**：写工具调用前，`ToolInvocationRunner` 在最内层拦截器先落盘 `DISPATCHED` 记录，并注入全局唯一、步级隔离的 69 字符 `ToolContext.idempotencyKey()`（`ohv1:<sha256>`）。执行完成后的工具结果、`StatePatchEntry` 与 `ProfileChangeEntry` 在单一受栅栏保护的事务中原子提交，崩溃恢复时直接记忆化复用。
4. **不确定副作用默认失败关闭（Fail-Closed）**：非 `readOnly` 工具默认采用 `ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`。若执行途中发生进程 `kill -9` 或超时，Turn 会挂起至 `SUSPENDED_UNKNOWN_EFFECT`，避免盲目重放或让模型再次调用产生重复扣款。管理员可通过受 `TurnReconciliationPolicy`（默认 `denyAll()`）保护的 `reconcileUnknownEffect(...)` 完成核账与恢复。
5. **零密钥跨 Pod 挂起审批（HITL）**：配合 `ApprovalMode.SUSPEND`，需要人工确认时会立即释放租约、递增 `fencing_token`、释放虚拟线程并停留在 `SUSPENDED_WAITING_APPROVAL`。任意 Pod 收到 `resumeApproval(...)` 后原子写入 `openhusky_approvals` 并恢复排队，由接收 Worker 通过 `RunOptionsResolver` 动态水合租户密钥——持久化表中绝不保存任何 API Key 或 `LlmClient`。
6. **零中间件纯 JDBC + 可插拔 SPI**：开箱即可在 PostgreSQL、MySQL 或 H2 上完成分布式部署，无需额外引入 Redis、MQ 或外部调度器；同时 `TurnStore`、`ToolExecutionJournal`、`ApprovalStore`、`SessionLeaseManager`、`RunControlPlane`、`EventStreamLog` 与 `DurableExecutionBridge` 均为零 `java.sql.*` 依赖的纯 Java SPI，可自由接入自定义存储或外部编排引擎。

::: info 明确声明的物理边界
Fencing Lease 能够彻底拦截 OpenHusky 内部数据库的过期写入，但无法撤回已经离开 JVM 的外部 HTTP 请求或大模型推理请求。下游外部业务接口应当消费 OpenHusky 提供的稳定 `ToolContext.idempotencyKey()`，共同构成端到端的不重不漏幂等闭环。
:::

## 下一步

- [快速上手](/zh/durable/quickstart) — 在几分钟内装配 `JdbcCluster`、`DurableTurnRuntime` 或 Spring Boot 自动配置。
- [执行模型与统一循环](/zh/durable/execution-model) — 深入理解五层实体模型、`TurnStatus` 与 11 阶段续跑状态机。
- [崩溃恢复矩阵](/zh/durable/recovery) — 查阅覆盖 W0–W5 写入窗口与基础设施故障的完整恢复对照表。
