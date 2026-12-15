# 执行模型与统一循环

OpenHusky 的持久执行层建立在五层持久化实体模型与同一套由 `TurnExecutionHost` 参数化的核心推理循环（`AgentLoop.runTurn`）之上——不存在两套互相漂移的推理引擎。

::: info 核心设计洞察（RFC-029）
Direct 模式（`AgentSession.prompt()`）与 Durable 模式（`DurableTurnRuntime`）运行的是**完全同一个** `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)`。两者的差异完全收敛在宿主实现（`DirectTurnHost` 与 `DurableTurnHost`）如何持久化边界、校验栅栏以及恢复现场。
:::

## 五层实体层级

```text
Session（openhusky_sessions + openhusky_session_entries）
  │  Append-Only 事件溯源树状会话，受 fencing_token 乐观并发控制保护
  ▼
Turn（openhusky_turns + openhusky_durable_session_queues）
  │  按会话严格 FIFO 排队的逻辑单元（seq_no），绑定 idempotency_key 与不可变 execution_incarnation UUID
  ▼
Attempt（ClaimedTurn + DurableOwnership）
  │  单次受租约栅栏保护的认领执行：(ownerInstanceId, executionGeneration, leaseFencingToken, executionIncarnation)
  ▼
Step（step_in_turn / total_steps）
  │  单次 LLM 模型调用，生成预分配的 active_assistant_entry_id 及其工具调用批次
  ▼
JournalEntry（openhusky_turn_tool_executions）
     以 ToolInvocationId(turnId, assistantMessageEntryId, toolCallId) 为主键的预写式工具日志
```

| 实体 | 存储表 / 核心类型 | 标识与不可变性 | 职责说明 |
| --- | --- | --- | --- |
| **Session** | `openhusky_sessions` / `SessionHeader` | `sessionId`（追加写树状结构） | 保存会话消息历史、状态补丁、Profile 交接与挂起审批记录。 |
| **Turn** | `openhusky_turns` / `TurnRecord` | `turnId` + 不可变 `executionIncarnation` UUID | 逻辑上的用户请求或定时唤醒任务，按会话 `seqNo` 严格 FIFO 排队。 |
| **Attempt** | `ClaimedTurn` / `DurableOwnership` | `(ownerInstanceId, executionGeneration, leaseFencingToken, executionIncarnation)` | Worker 单次持有租约的执行尝试；每次认领、恢复或让出都会递增 `executionGeneration`。 |
| **Step** | `ContinuationCheckpoint`（`stepInTurn`, `totalSteps`） | `stepInTurn` + `activeAssistantEntryId` | 单轮模型推理与工具批次；仅在助手消息成功落盘后才计入步数。 |
| **JournalEntry** | `openhusky_turn_tool_executions` / `JournalEntry` | `ToolInvocationId(turnId, assistantMessageEntryId, toolCallId)` | 预写式派发锁、69 字符 `ohv1:...` 幂等键、`ToolRecoveryPolicy` 快照与记忆化结果。 |

## 统一 `AgentLoop` 与 `TurnExecutionHost`

Direct 与 Durable 共用 RFC-029 定义的 `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)`。模型请求调用工具时，主循环进入 `EXECUTE_TOOLS`。工具执行完毕后，`ROUTE_AFTER_TOOLS` 决定直接结束本轮或再次调用模型。

```text
                          AgentRuntime（同一份 Agent 定义）
                   profiles · tools · guardrails · policies · quotas
                            /                                  \
           Direct 运行时                                  DurableTurnRuntime
           AgentSession                                   submit / claim / heartbeat
           ConcurrentRunAdmission                         resolver / observer / store exit
                 │                                                      │
           DirectTurnHost                                 DurableTurnHost.execute(request)
           进程内持租约运行                                分支校验 · 检查点发布 · 恢复与清理
                 │                                                      │
                 └──────────► AgentLoop.runTurn(frame, entry, host) ◄───┘
                                           │
            PROCESS_INPUT ─► CALL_MODEL ─► EXECUTE_TOOLS ─► ROUTE_AFTER_TOOLS
                                 ▲                                  │
                                 └──────────────────────────────────┘
```

与主循环对应的四个检查点都在动作名后加 `_PENDING`，表示下一步要执行的动作。例如，Worker 读取 `ROUTE_AFTER_TOOLS_PENDING` 后进入 `ROUTE_AFTER_TOOLS`，根据已保存的工具结果继续决策。

### `DirectTurnHost` vs. `DurableTurnHost`

| 职责维度 | `DirectTurnHost` | `DurableTurnHost` |
| --- | --- | --- |
| **入口与水合** | 直接复用内存中的 `AgentSession` 窗口与 `ModelBinding` | 校验分支祖先完整性（异常则隔离为 `SESSION_BRANCH_DIVERGED`），并通过 `RunOptionsResolver` 水合配置 |
| **输入与护栏** | 支持 `ParallelGuardrailGate`（允许与并行护栏同时流式输出） | 同步执行全部 `InputGuardrail`，将 `GuardrailDecision` 与 `INITIAL_USER` 持久化后再继续 |
| **模型调用** | 支持 `EagerToolDispatcher` 与 `StructuredOutputTask<T>` | 显式禁用 `EagerToolDispatcher`（`disableEagerExecution = true`）；预占步数索引且不重复扣减预算 |
| **工具执行** | 直接调度 `ToolBatchExecutor` | 从 `ToolExecutionJournal` 预填充 `BatchResultLedger`，强制 Write-Ahead `DISPATCHED`，原子提交结果与 `StatePatchEntry` |
| **状态流转持久化** | 仅保留运行内局部变量（零额外库写入） | 在 `commitNext` 边界同步调用 `TurnStore.updateCheckpoint(...)` 落盘下一阶段检查点 |
| **退出契约** | 直接返回泛型 `RunResult` | 返回 `DurableExecutionBridge.ExecutionOutcome`（`OutcomeKind`）交由 `DurableTurnRuntime` 原子收尾 |

恢复专属阶段（`APPROVAL_PENDING`、`APPROVAL_DECISION_READY`、`UNKNOWN_EFFECT_PENDING`、`FINALIZATION_PENDING`、`CANCEL_CLEANUP_PENDING`、`FAILURE_CLEANUP_PENDING`、`TERMINAL`）完全由 `DurableTurnHost` 在进入或绕开内核循环前处理，`AgentLoop` 本身不感知租约、检查点序列化或 SQL 事务。

## `TurnStatus` 生命周期状态机

持久轮次共有七种权威 `TurnStatus` 状态：

```text
                submit(principal, submission)
                             │
                             ▼
                       ┌───────────┐
        直接取消        │  QUEUED   │◄──────────────────────────────────────┐
   （仅限未启动轮次）    │(队头/排队) │                                       │
         ┌─────────────┤           │                                       │
         │             └─────┬─────┘                                       │
         │                   │ claimNextRunnable（Case 1 / Case 2 + 租约）   │
         │                   ▼                                             │
         │             ┌───────────┐                                       │
         │             │  RUNNING  │───► 优雅让出 / 过期租约接管 /            │
         │             └──┬──┬──┬──┘     瞬时退避重试 /                      │
         │                │  │  │        已启动取消清理 / 未完成失败清理 ───────┤
         │   HITL 挂起    │  │  │ 工具状态                                   │
         │                │  │  │ UNKNOWN                                   │
         │                │  │  ▼                                          │
         │                │  │ ┌──────────────────────────┐                │
         │                │  │ │ SUSPENDED_UNKNOWN_EFFECT │                │
         │                │  │ └──────┬──────────┬────────┘                │
         │                │  │        │全部对账   │取消                     │
         │                │  │        │完成      │(CANCEL_CLEANUP_PENDING) │
         │                │  │        └──────────┼────────► QUEUED ────────┤
         │                │  ▼                   │   （保留 active_turn_id!）│
         │    ┌───────────┴────────────────┐     │                         │
         │    │ SUSPENDED_WAITING_APPROVAL │     │                         │
         │    └──────┬────────────┬────────┘     │                         │
         │           │resumeAppr  │cancel        │                         │
         │           └────────────┴──────────────┴─────────────────────────┘
         ▼
  ┌──────────────┐  ┌───────────┐  ┌────────┐
  │  CANCELLED   │  │ COMPLETED │  │ FAILED │ （终态：仅在确认会话一致性清理后
  └──────────────┘  └───────────┘  └────────┘  才将 active_turn_id 置空释放队头）
```

| `TurnStatus` | `isTerminal()` | `isSuspended()` | 是否持有 `SessionLease` | 说明 |
| --- | --- | --- | --- | --- |
| `QUEUED` | `false` | `false` | 否 | 等待首次认领、退避重试、让出后重调度或审批/对账后继续运行。 |
| `RUNNING` | `false` | `false` | **是** | 由某个 Worker 节点独占执行（绑定 `owner_instance_id`、`execution_generation`、`lease_fencing_token`）。 |
| `SUSPENDED_WAITING_APPROVAL` | `false` | `true` | 否（释放并递增 epoch `+1`） | 等待人工审批决策；队头 `active_turn_id` 保持锁定。 |
| `SUSPENDED_UNKNOWN_EFFECT` | `false` | `true` | 否（释放并递增 epoch `+1`） | 因写工具存在 `UNKNOWN`/`DISPATCHED` 副作用而 Fail-Closed 挂起，等待管理员对账。 |
| `COMPLETED` | `true` | `false` | 否（释放并递增 epoch `+1`） | 正常或策略性终态完成（`COMPLETED`、`MAX_STEPS`、`GUARDRAIL_BLOCKED` 等）。 |
| `FAILED` | `true` | `false` | 否（释放并递增 epoch `+1`） | 不可恢复错误或耗尽重试/清理预算，经会话一致性清理后进入失败终态。 |
| `CANCELLED` | `true` | `false` | 否（释放并递增 epoch `+1`） | 未启动时直接取消，或经幂等清理悬空工具调用后标记取消。 |

## 11 阶段续跑状态机（`ContinuationPhase`）

在单个 Turn 内部，`ContinuationCheckpoint.phase()` 精确锚定每次崩溃与交接后的恢复起点：

| # | `ContinuationPhase` | 进入时机 | Worker 认领后的恢复动作 |
| --- | --- | --- | --- |
| 1 | `PROCESS_INPUT_PENDING` | 首次提交（`executionGeneration == 0`） | 检查已提交的 `INITIAL_USER` / `guardrailDecision`；同步执行 `InputGuardrail` 并幂等写入 `INITIAL_USER`。 |
| 2 | `CALL_MODEL_PENDING` | 初始输入接收或批处理推进后 | 先扫描是否已有 `ASSISTANT` 或 `GUARDRAIL_REFUSAL`；否则校验配额/预算并调用模型。 |
| 3 | `EXECUTE_TOOLS_PENDING` | `AssistantMessage(tool_calls)` 提交后 | 记忆化复用已落盘的 `ToolExecutionJournal`，处理挂起审批与未知副作用，执行未触及工具并提交 `TOOL_BATCH`。 |
| 4 | `APPROVAL_PENDING` | 敏感工具触发挂起审批 | 读取 `openhusky_approvals`；未决策则重新停靠 `SUSPENDED_WAITING_APPROVAL`，已决策则推进至 `APPROVAL_DECISION_READY`。 |
| 5 | `APPROVAL_DECISION_READY` | `resumeApproval` 写入审批决策 | **先查 `ToolExecutionJournal` 再派发**（防止批准后刚调外部接口崩溃引发重复执行），随后执行或拒绝工具。 |
| 6 | `UNKNOWN_EFFECT_PENDING` | 非 `AUTO_RETRY` 工具中断（`DISPATCHED`/`UNKNOWN`） | 扫描当前助手消息关联的所有日志行；仍有阻塞项则重新停靠 `SUSPENDED_UNKNOWN_EFFECT`，全部结清则转 `EXECUTE_TOOLS_PENDING`。 |
| 7 | `ROUTE_AFTER_TOOLS_PENDING` | `TOOL_BATCH` 写入 `SessionStore` | 确认已落地的 `IN_FLIGHT` `STEER`/`INJECT` 指令，判定 `endsTurnOnSuccess()` 或交接，转 `CALL_MODEL_PENDING` 或 `FINALIZATION_PENDING`。 |
| 8 | `FINALIZATION_PENDING` | 模型返回最终文本、到达预算上限或护栏拦截 | 幂等补齐缺失的脱敏/拒绝历史条目，提交 `COMPLETED`/`TERMINAL` 并释放 `active_turn_id`。 |
| 9 | `CANCEL_CLEANUP_PENDING` | 对已启动或挂起 Turn 调用 `cancelTurn` | 取消待审批项，使用 `CLEANUP_TOOL_BATCH` 闭合悬空工具调用，提交 `CANCELLED`。 |
| 10 | `FAILURE_CLEANUP_PENDING` | 永久性错误或重试预算耗尽 | 执行同一套幂等会话清理协议，随后提交 `FAILED`/`TERMINAL` 并释放 `active_turn_id`。 |
| 11 | `TERMINAL` | 到达 `COMPLETED`、`FAILED` 或 `CANCELLED` | 空操作直通；不再被 `claimNextRunnable` 认领。 |

## 独立单调计数器与 `AbortCause`

OpenHusky 将三类计数器严格拆开，确保正常的人工审批、对账或滚动升级不会误耗崩溃重试预算：

- **`executionGeneration`**（`long`）：**每次**获取所有权（首次认领、崩溃接管、审批恢复、对账恢复、清理、让出后重认领）均递增 `+1`。
- **`recoveryAttempts`**（`int`）：**仅**在崩溃恢复或瞬态错误重试时递增（受 `maxAttempts` 限制，默认 `3`）。
- **`yieldCount`**（`int`）：**仅**在滚动发布优雅让出时递增（受 `maxYields` 限制，默认 `5`；超限后转计入 `recoveryAttempts` 并退避）。

执行中途发生中断时，`AbortCause` 精确区分四种语义：

- `USER_CANCEL` — 用户或运维主动取消；进入 `CANCEL_CLEANUP_PENDING` 并终结为 `CANCELLED`。
- `COOPERATIVE_YIELD` — 优雅停机（`shutdownGracefully`）让出；通过 `yieldForShutdown` 退回 `QUEUED`。
- `LEASE_LOST` — 心跳续租被拒绝或抛出 `StaleTurnOwnershipException` / `StaleSessionWriteException`；Worker 立即静默退出，**绝不**写入终态。
- `FORCED_SHUTDOWN` — 超过停机排空超时；立即中止当前尝试并释放租约，等待其他健康 Pod 接管。

## 下一步

- [队列、纠偏与轮次控制](/zh/durable/turn-controls) — 了解严格 FIFO 队头预留、提交幂等、实时 `steer`/`inject`/`cancel` 与定时轮次。
- [检查点、回放与分支](/zh/durable/checkpoints) — 查看 `ContinuationCheckpoint` 持久化字段与树状会话 `fork`/`rewindTo` 兼容边界。
- [人工审批与副作用对账](/zh/durable/interactions) — 深入理解 `APPROVAL_DECISION_READY` 与 `SUSPENDED_UNKNOWN_EFFECT` 防重入机制。
