# 崩溃恢复矩阵

本运维参考手册系统梳理 OpenHusky `0.7.2` 在每个执行写入窗口、挂起/阻塞状态以及基础设施故障下的表现——明确列出系统自动完成哪些愈合动作，以及调用方或运维人员需要介入的精确条件。

## 1. 各执行边界崩溃恢复矩阵（W0–W5）

| 崩溃窗口 / 故障现象 | OpenHusky 自动执行的恢复动作 | 调用方 / 运维人员动作 |
| --- | --- | --- |
| **W0 — 初始输入边界**<br>Pod 在写入 `INITIAL_USER`（或输入护栏拦截）之后、保存 `CALL_MODEL_PENDING` / `FINALIZATION_PENDING` 检查点之前崩溃。 | 接管 Worker 扫描锚点之后带 `(turnId, executionIncarnation)` 标记的条目。若 `INITIAL_USER` 已落盘则直接复用（绝不重跑 `InputGuardrail` 或重复发射用户输入事件）；若为拦截则按检查点补齐历史后直接终结。 | **无需任何操作。** 使用同一 `idempotencyKey` 重试提交将幂等返回现有 `TurnRecord`。 |
| **W1 — 大模型流式输出中途**<br>模型输出流尚未提交 `AssistantMessage` 时 Pod 崩溃或上游断流（包括恰好位于 `maxStepsPerTurn` 最后一步）。 | `stepInTurn` 与 `totalSteps` 在 `AssistantMessage` 提交前**尚未**递增（`activeStepInProgress` 仅作进行中标记）。新 Worker 沿用同一预期步数索引干净重试，绝不误耗最后一步配额。 | **无需任何操作。** 前端携 `Last-Event-ID` 重连后，`DurableAgUiStreamBridge` 会依据 `open_spans_json` 自动闭合残缺流 Span。 |
| **W2 — 助手消息已提交、检查点未落盘**<br>Pod 在 `AssistantMessage(tool_calls)` 写入 `SessionStore` 之后、保存 `EXECUTE_TOOLS_PENDING` 之前崩溃。 | 接管 Worker 在 `lastCommittedEntryId` 之后发现已落地的 `ASSISTANT` 条目，合并一次 `step_in_turn = max(step_in_turn, taggedStep)` 与 Token 用量，锚定 `activeAssistantEntryId` 后直达 `EXECUTE_TOOLS_PENDING`，**不再**重复调用大模型。 | **无需任何操作。** |
| **W3a — 只读工具执行中途崩溃（`AUTO_RETRY`）**<br>可信 `readOnly` 工具执行途中发生 Pod 宕机或超时。 | 依据 `ToolRecoveryPolicy.AUTO_RETRY`，新 Worker 使用完全相同的 `ToolInvocationId` 与 69 字符 `ToolContext.idempotencyKey()` 自动重跑该工具。 | **无需任何操作。** |
| **W3b — 写工具执行中途崩溃（`SUSPEND_FOR_RECONCILIATION`）**<br>预写 `DISPATCHED` 落盘后，工具调用途中发生 `kill -9`、超时或抛出 `DurableInfrastructureException`。 | **默认 Fail-Closed：** 接管 Worker 识别 `DISPATCHED`（或标为 `UNKNOWN`），**绝不**自动重放写工具，也禁止交给模型重发新 `toolCallId`，而是将轮次挂起为 `SUSPENDED_UNKNOWN_EFFECT`（保留 `active_turn_id` 并释放租约）。 | 运维人员凭证 `unknownEffect.durableIdempotencyKey()` 在外部账本核查实际结果，随后以授权 `TurnReconciliationPolicy` 身份调用 `reconcileUnknownEffect(...)`（`SUPPLY_RESULT` / `ALLOW_RETRY` / `FAIL_TO_MODEL` / `CANCEL_TURN`）。 |
| **W3c — 低风险写工具崩溃（`FAIL_TO_MODEL`）**<br>显式配置为 `ToolRecoveryPolicy.FAIL_TO_MODEL` 的工具执行途中崩溃或超时。 | 将日志行标记为 `UNKNOWN`，并向大模型注入包含 `durableIdempotencyKey` 与不确定性标记的错误 `ToolResult`，交由模型决策后续补救。 | **无需人工介入**（除非模型转交人工）。 |
| **W3d — `APPROVAL_DECISION_READY` 内部崩溃**<br>人工批准某写工具后，Worker 刚完成写前派发（`DISPATCHED`）即崩溃，尚未写入结果。 | 恢复时 `APPROVAL_DECISION_READY` 会**先查 `ToolExecutionJournal` 再派发**。发现该已批准工具处于 `DISPATCHED` / `UNKNOWN` 且策略为 `SUSPEND_FOR_RECONCILIATION`，则幂等闭合 `PendingApprovalEntry(RESOLVED)` 并转入 `SUSPENDED_UNKNOWN_EFFECT`——**杜绝**审批后二次执行。 | 参照 W3b 流程调用 `reconcileUnknownEffect(...)` 核账恢复。 |
| **W3e — `recordFinishedAtomic` 已提交、`TOOL_BATCH` 未落盘**<br>日志终态（`COMPLETED`/`FAILED`）与 `StatePatchEntry` 已原子提交，在写入 `ToolMessage(TOOL_BATCH)` 前崩溃。 | 新 Worker 读取 `ToolExecutionJournal`，直接记忆化复用所有 `COMPLETED` / `FAILED` / `RECONCILED` / `SKIPPED` 结果（既不重跑工具也不重复写入 `StatePatchEntry`），随后补写完整的有序 `TOOL_BATCH`。 | **无需任何操作。** |
| **W4 — `TOOL_BATCH` 已提交、下步检查点未保存**<br>Pod 在写入 `ToolMessage`（含两阶段 `STEER`/`INJECT`）后、更新 `ROUTE_AFTER_TOOLS_PENDING` / `CALL_MODEL_PENDING` 前崩溃。 | 新 Worker 发现已提交的 `TOOL_BATCH`，通过比对会话历史里的 `openhusky.durable.consumedCommandIds` 执行 `releaseInFlightForStaleGeneration`（已落地指令标为 `COMMITTED`，未落地过期 `IN_FLIGHT` 退回 `PENDING`），随后无缝继续。 | **无需任何操作。** |
| **W5 — `FINALIZATION_PENDING` 或清理阶段崩溃**<br>在补写护栏历史、闭合悬空工具或提交终态期间发生崩溃。 | 重入 `FINALIZATION_PENDING`（或 `CANCEL_CLEANUP_PENDING` / `FAILURE_CLEANUP_PENDING`）时会跳过模型与 `RunOptionsResolver`，幂等补齐缺失条目或 `CLEANUP_TOOL_BATCH`，原子写入终态并清空 `active_turn_id = NULL`。 | 除非耗尽 `maxCleanupAttempts` 触发隔离，否则**无需任何操作**。 |

## 2. 阻塞与等待中的轮次

| 轮次状态 / 异常现象 | OpenHusky 自动执行的恢复动作 | 调用方 / 运维人员动作 |
| --- | --- | --- |
| **`SUSPENDED_WAITING_APPROVAL`**<br>等待人工审批，同会话后续提交保持 `QUEUED`。 | 租约已立即释放（`fencing_token + 1`）且虚拟线程归还；`active_turn_id` 锁定 FIFO 队头防止插队。`TurnStore.queryMetrics` 实时暴露 `approvals.suspended` 与 `oldest_suspension_age_ms`。 | 在任意 Pod 调用 `resumeApproval(principal, turnId, approvalId, decision)`（或 `POST /agui/approve`），或调用 `cancelTurn(...)` 取消。 |
| **`SUSPENDED_UNKNOWN_EFFECT`**<br>等待管理员对一个或多个不确定副作用工具完成对账。 | 租约释放、队头保留。若同一批次存在多个 `UNKNOWN` 工具，单次局部对账后 `outcome.turnResumed()` 为 `false`，直至**全部**阻塞行结清才自动转回 `QUEUED`。 | 调用 `listUnknownEffects(...)` 查看阻塞项，并以具授权的运维 `Principal` 调用 `reconcileUnknownEffect(...)`。 |
| **审批与取消并发竞态**<br>客户端调用 `cancelTurn` 的同时审批人提交 `resumeApproval`。 | `TurnStore` 在 `openhusky_turns` 行锁内严格串行化两类操作：严格**只有一个**胜出，后到方收到 `DurableSessionConflictException`（`409`）或由取消清理流程接管。 | 捕获 `409` 并查询 `getTurnView` 确认最终胜出状态。 |
| **会话被隔离（`FAILED` / `SESSION_BRANCH_DIVERGED` 或 `CLEANUP_FAILED_QUARANTINED`）** | 当检测到外部篡改/分支分叉，或清理阶段连续失败达到 `maxCleanupAttempts`（默认 `3` 次）时，系统**Fail-Closed 隔离会话**：置 `quarantined = TRUE`，保留 `active_turn_id` 供审计，并拒绝一切新提交（`SessionQuarantinedException`）。 | 通过 `getQuarantineReason(sessionId)` 排查根因；确认底层会话树完整或利用 `fork()` 派生健康新会话后再处理隔离状态。 |
| **耗尽崩溃重试预算（`recoveryAttempts >= maxAttempts`）** | 过期回收器或 Worker 将轮次转入 `FAILURE_CLEANUP_PENDING`，使用 `CLEANUP_TOOL_BATCH` 闭合悬空调用后提交 `FAILED` 并释放队头。 | 通过 `TurnView` 查看 `errorCode` / `errorMessage`，修正问题后使用新 `idempotencyKey` 发起新轮次。 |

## 3. 基础设施故障

| 故障场景 | OpenHusky 自动执行的恢复动作 | 调用方 / 运维人员动作 |
| --- | --- | --- |
| **Worker Pod `kill -9` / OOM** | 失去心跳后一旦 `openhusky_session_leases.expires_at <= dbNow`，其他健康节点的 `reclaimStaleOnce()` 会原子推进 `fencing_token + 1`、递增 `recovery_attempts`（耗尽则转 `FAILURE_CLEANUP_PENDING`）、吊销旧流写入者并将轮次退回 `QUEUED`。 | 多节点集群下**无需人工干预**（按业务 RTO 合理设置 `leaseTtl` 与 `reaperInterval`，如 `30s` / `5s`）。 |
| **Full GC / 网络分区导致的僵尸 Pod** | 心跳续租失败或数据库条件写校验 `(owner_instance_id, execution_generation, lease_fencing_token, execution_incarnation)` 失败，立即抛出 `StaleTurnOwnershipException` / `StaleSessionWriteException` 并触发 `AbortCause.LEASE_LOST`，旧 Pod 静默退出且**不写入**终态。 | **无需人工干预。** 若 `onStaleWriterRejected` 或 `stale_writer` 指标偏高，应排查 JVM GC 停顿或适当调大 `leaseTtl`。 |
| **Kubernetes 滚动发布（`SIGTERM`）** | `DurableTurnRuntime.shutdownGracefully(drainTimeout)` 停止认领新任务，向在跑 Worker 发送 `AbortCause.COOPERATIVE_YIELD`，调用 `yieldForShutdown(...)`（递增 `yield_count` 而**不消耗** `recovery_attempts`，同时递增 `fencing_token + 1`），最后调用 `releaseAllForOwner(instanceId)`。 | 确保 Kubernetes `terminationGracePeriodSeconds` 大于 `graceful-shutdown-timeout`（默认 `15s`）。 |
| **数据库死锁 / 序列化冲突** | `JdbcTurnStore` 与 `JdbcToolExecutionJournal` 针对瞬态 SQL 状态码（`40001`、`40P01`、MySQL `1213`/`1205`）内置最多 3 次带抖动的自动重试。 | 常规瞬态冲突**无需介入**；若持续告警需检查数据库连接池与锁竞争。 |
| **瞬时数据库或大模型网关故障** | `TransientLlmException`、`RateLimitException`、HTTP `408`/`429`/`5xx` 与 `DurableInfrastructureException` 会触发带抖动的指数退避重排（`baseRetryBackoff` → `maxRetryBackoff`，若含 `Retry-After` 则优先遵循）。 | 确认 `defaultMaxAttempts` 与 `maxRetryBackoff` 能够覆盖上游网关常规抖动恢复窗口。 |
| **客户端 SSE 断线 / 入口 Pod 重启** | Worker Pod 上的执行完全不受影响；`JdbcEventStreamLog` 在数据库中持续记录递增帧与 `open_spans_json`。 | 客户端携 `Last-Event-ID: <lastSeqId>` 重连任意入口 Pod 的 `GET /agui/turns/{turnId}/events`（若帧已超出保留期则自动退化为快照重建）。 |

## 下一步

- [多节点部署与 SPI](/zh/durable/deployment) — 了解数据库 UTC 时钟校准、PostgreSQL/MySQL 迁移与优雅下线调优。
- [检查点、回放与分支](/zh/durable/checkpoints) — 深入查看上述矩阵涉及的各检查点持久化字段。
- [端到端示例](/zh/durable/demo) — 在本地实操复现 W3b（`charge_card` 崩溃）与 W3d 对账恢复流程。
