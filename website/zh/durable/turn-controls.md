# 队列、纠偏与轮次控制

在无状态多 Pod 集群中，持久执行需要可预测的执行顺序与安全的实时干预手段。OpenHusky 通过 `openhusky_durable_session_queues` 强制按会话严格 FIFO 排队，提供请求级提交幂等去重，并借助 `RunControlPlane` 实现绑定执行代际（Generation）的两阶段实时控制（`steerTurn`、`injectTurn`、`cancelTurn`）。

## 按会话严格 FIFO 与队头预留机制

每个持久会话在 `openhusky_durable_session_queues` 中拥有唯一一条锚点行：

- `active_turn_id`：在**所有非终态**期间锁定逻辑队头（包括 `QUEUED`、`RUNNING`、`SUSPENDED_WAITING_APPROVAL`、`SUSPENDED_UNKNOWN_EFFECT`）——无论是因故障退避重试、审批恢复还是优雅让出而重新入队，队头位置始终保留。
- `next_seq_no`：在 `submit` 事务内通过行锁（`FOR UPDATE`）单调分配会话内序号 `seq_no`，即使多个 Pod 并发提交并在不同时刻提交事务，也能确保绝对顺序不乱。

### 双分支队头发现（`claimNextRunnable`）

Worker 节点调用 `TurnStore.claimNextRunnable(ownerInstanceId, leaseTtl, nowOverride)` 时，会在**同一数据库事务**内完成队头筛选与会话租约抢占：

| 队列状态 | 认领资格条件 | 工程意义 |
| --- | --- | --- |
| **分支 1：已预留队头**（`active_turn_id != NULL` 且 `!quarantined`） | **仅当**该 `active_turn_id` 对应的轮次处于 `status = 'QUEUED'` 且 `next_attempt_at <= dbNow` 时才可认领。 | 当 `T1` 正在运行、挂起或等待退避时，同会话后续提交的 `T2`、`T3` **绝不可能**插队超车。 |
| **分支 2：空闲会话**（`active_turn_id == NULL` 且 `!quarantined`） | 在该会话所有 `status = 'QUEUED'` 轮次中取 **`seq_no` 绝对最小**的轮次（暂不忽略延迟任务），且**仅当**该最小序号轮次满足 `next_attempt_at <= dbNow` 时才允许认领。 | 处于延迟调度中的队头 `T1`（如 `nextAttemptAt = now + 30s`）**绝不会被**紧随其后且立即到期的 `T2` 抢跑超越。 |

`active_turn_id` 仅在以下两种情况清空为 `NULL`：
1. 活跃轮次在完成会话一致性清理后进入终态（`COMPLETED`、`FAILED` 或 `CANCELLED`）；
2. 对**真正尚未启动**的 `QUEUED` 轮次（`executionGeneration == 0 && continuationPhase == INITIAL_INPUT_PENDING && lastCommittedEntryId == null`）执行直接取消。

## 幂等提交契约（`TurnSubmission`）

通过 `DurableTurnRuntime.submit(Principal, TurnSubmission)` 提交持久轮次：

```java
TurnSubmission submission = TurnSubmission.builder("sess-1001", "请汇总发票 INV-88 的明细。")
        .turnId("turn-inv-88")                 // 可选（默认生成 UUID，最大 96 字符）
        .idempotencyKey("client-req-88-v1")    // 可选（最大 128 字符）
        .source("USER_PROMPT")                 // 默认 "USER_PROMPT"
        .modelId("gpt-4.1")                    // 可选：指定模型覆盖
        .providerId("openai")                  // 可选：指定 Provider 覆盖
        .profileId("billing-specialist")       // 可选：指定 AgentProfile
        .metadata(Map.of("channel", "web"))    // 自定义元数据（禁止使用 openhusky.* 前缀）
        .maxAttempts(3)                        // 覆盖默认恢复重试上限
        .maxYields(5)                          // 覆盖默认优雅让出上限
        .nextAttemptAt(Instant.now().plusSeconds(10)) // 可选：延迟触发时间
        .build();

TurnRecord record = durableRuntime.submit(principal, submission);
```

### 去重与准入校验规则

- **先鉴权，再去重**：`TurnStore.submit` 会先依据权威会话归属者（`SessionHeader` 或 `openhusky_durable_session_queues` 的租户/主体字段）校验 `SessionAccessPolicy`，**之后**才检查 `(session_id, idempotency_key)` 去重与排队配额。越权请求一律抛出 `SessionAccessDeniedException`（HTTP `403`）。
- **规范化载荷摘要比对**：`TurnSubmission.computePayloadDigest()` 对 `(sessionId, inputJson, source, modelId, providerId, profileId, metadata)` 计算规范 JSON 的 SHA-256 摘要：
  - `(session_id, idempotency_key)` 命中且 `payloadDigest` 一致 → 直接返回已有 `TurnRecord`（不重复扣减排队配额，适用于所有活跃态与保留期内的终态）。
  - `(session_id, idempotency_key)` 命中但 `payloadDigest` 不一致 → 抛出 `TurnIdempotencyConflictException`（HTTP `409`）。
- **准入输入卫生**：强制校验 `turnId <= 96` 字符、`idempotencyKey <= 128` 字符、拦截保留键名 `openhusky.durable.*`、校验 `maxInputBytes`（默认 `1 MiB`）与 `maxMetadataBytes`（默认 `64 KiB`），并在落盘 `input_json` 前同步执行 `AdmissionInputSanitizer`。
- **排队配额（`TurnQuotas`）**：原子校验 `maxQueuedPerSession` 与 `maxQueuedPerTenant`（超限返回 HTTP `429`）。
- **v1 明确边界**：`submitStructured(...)` 显式抛出 `UnsupportedOperationException`（且元数据包含 `responseFormat`/`structuredOutput` 时立即拒绝 `STRUCTURED_OUTPUT_NOT_SUPPORTED`）。

## 跨 Pod 实时控制面（`RunControlPlane`）

当轮次正在任意 Pod 排队、运行或挂起时，调用方均可通过显式 `Principal` 发起纠偏、注入上下文、追加追问或取消：

```java
// 1. 运行中实时纠偏（打断当前批次剩余工具并引导模型调整方向）
durableRuntime.steerTurn(principal, turnId, "先等等——结账前请应用 VIP 八五折优惠。");

// 2. 非破坏性上下文注入（在下一个步骤边界送达，不中断任何在途工具）
durableRuntime.injectTurn(
        principal, turnId,
        "[Webhook] 物流承运商已确认上门取件。",
        "WEBHOOK", Map.of("carrier", "DHL"), false);

// 3. 追加跟进轮次（作为独立 Turn 在 active_turn_id 之后按 FIFO 排队）
durableRuntime.submit(principal, TurnSubmission.builder(sessionId, "顺便把电子回执发到我邮箱。")
        .source("FOLLOW_UP")
        .build());

// 4. 权威取消（未启动直接取消；已启动则进入清理阶段关闭悬空工具调用）
TurnRecord cancelled = durableRuntime.cancelTurn(principal, turnId, "客户取消订单");
```

### 两阶段 `STEER` 与 `INJECT` 消费协议

传统控制队列在写入 `SessionStore` *之前*就将指令标为已消费，一旦 Worker 在步中崩溃就会丢失指令。OpenHusky 采用**绑定执行代际的两阶段消费协议**（`RunControlPlane.ClaimState`），并严格限定 `(sessionId, targetTurnId, targetIncarnation)`：

1. **`PENDING → IN_FLIGHT(executionGeneration)`**：Worker 认领与当前 `executionGeneration` 匹配的 `Steer` 或 `Inject` 指令。
2. **携带溯源信息落盘**：生成的 `Message.UserMessage`（或护栏拦截检查点 `blockedCommandIds`）写入 `SessionStore` 时附带 `openhusky.durable.consumedCommandIds`。
3. **`IN_FLIGHT → COMMITTED`**：调用 `RunControlPlane.commitInFlightCommands(...)` 完成指令提交确认。
4. **崩溃恢复释放（`releaseInFlightForStaleGeneration`）**：新 Worker 接管时，收集已写入会话历史及 `checkpoint.blockedCommandIds()` 中的指令 ID；已落地的指令推进为 `COMMITTED`，旧代际（`claimed_generation < currentGeneration`）未落地的 `IN_FLIGHT` 指令则按原 `seq_no` 顺序回滚为 `PENDING`。

### 取消语义（`cancelTurn`）

`TurnStore.requestCancel(turnId, expectedIncarnation, actorPrincipalId, reason, nowOverride)` 在行锁保护下与挂起、让出、审批恢复和终态提交严格串行化：

- **真正未启动的 `QUEUED` 轮次**（`isGenuinelyUnstarted()`）：直接转为 `CANCELLED / TERMINAL` 并清空 `active_turn_id = NULL`，无需唤醒 Worker。
- **已启动的 `RUNNING` 轮次**：设置 `cancel_requested = true`，触发本地 `AbortCause.USER_CANCEL` 与跨 Pod `Command.Abort` 通知，并路由至 `CANCEL_CLEANUP_PENDING`。
- **处于 `SUSPENDED_WAITING_APPROVAL` 或 `SUSPENDED_UNKNOWN_EFFECT`**：原子将未决的 `openhusky_approvals` 标记为 `ApprovalDecisionKind.CANCELLED`，状态转回 `QUEUED`（`ContinuationPhase.CANCEL_CLEANUP_PENDING`，保留 `active_turn_id`），由 Worker 执行**幂等会话清理协议**：
  - 在 `SessionStore` 中闭合挂起的 `PendingApprovalEntry`（`CANCELLED`）。
  - 扫描 `lastCommittedEntryId` 之后任何缺少闭合 `TOOL_BATCH` 的悬空 `AssistantMessage(tool_calls)`，刷新已对账的 `RECONCILED` 状态补丁，将 `DISPATCHED`/`RETRY_APPROVED` 转为 `UNKNOWN`，并追加有序 `CLEANUP_TOOL_BATCH` `ToolMessage`，确保会话历史结构永远完整有效。

## 定时与延迟轮次

OpenHusky 同时支持单次延迟执行与周期性 Cron 唤醒接入 `DurableTurnRuntime`：

- **延迟执行**：设置 `TurnSubmission.Builder.nextAttemptAt(Instant)`。轮次立即按 FIFO 顺序入队占座，直至 `next_attempt_at <= dbNow` 才允许被 Worker 认领。
- **持久定时调度（`ScheduleDispatcher` + `ScheduleDeliveryMode.WAKEUP`）**：通过 `.durableTurnRuntime(durableTurnRuntime)` 装配后，`ScheduleDispatcher` 会在 `ScheduleStore`（集群模式下为 `JdbcScheduleStore`）中原子预留配额与 `occurrence_at`，再提交具有确定性幂等键的持久轮次；即使提交响应丢失或认领过期，也能复用原始调度时间戳与配额预留，杜绝重复触发。

## 重试与退避预算

| 配置项（`DurableTurnRuntime.Builder`） | 默认值 | 说明 |
| --- | --- | --- |
| `defaultMaxAttempts` | `3` | 崩溃恢复与瞬态错误（`TransientLlmException`、`RateLimitException`、HTTP `408`/`429`/`5xx`、`DurableInfrastructureException`、含 `retryAfter` 的 `QuotaExceededException`）的最大 `recoveryAttempts`。 |
| `defaultMaxYields` | `5` | 优雅停机让出（`shutdownGracefully`）的最大次数，超限后转扣 `recoveryAttempts` 并附加 `baseRetryBackoff`。 |
| `maxCleanupAttempts` | `3` | `CANCEL_CLEANUP_PENDING` / `FAILURE_CLEANUP_PENDING` 清理阶段最大重试次数；耗尽后隔离会话（`CLEANUP_FAILED_QUARANTINED`）。 |
| `baseRetryBackoff` | `1s` | 指数退避基础延迟（`base * 2^attempt + jitter`，若上游返回 `Retry-After` 则优先遵循）。 |
| `maxRetryBackoff` | `60s` | 指数退避上限。 |

## 下一步

- [人工审批与副作用对账](/zh/durable/interactions) — 掌握跨 Pod 挂起审批与 Fail-Closed 副作用对账流程。
- [可续传 SSE 与事件流](/zh/durable/events) — 了解多 Pod 环境下的 `Last-Event-ID` 断点续传架构。
- [崩溃恢复矩阵](/zh/durable/recovery) — 查阅取消、纠偏与崩溃并发交织时的完整恢复边界。
