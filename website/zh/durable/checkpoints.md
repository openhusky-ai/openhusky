# 检查点、回放与分支

OpenHusky 无需依赖字节码级回放机制，而是将 Append-Only 事件溯源树状 `SessionStore`、显式 `ContinuationCheckpoint` 边界、携带溯源标记的 `SessionEntry` 以及严格的分支完整性校验结合起来，实现确定性崩溃恢复。

## 每个持久边界持久化的数据内容

### 1. `ContinuationCheckpoint` 核心字段（`openhusky_turns`）

| 字段分组 | 持久化字段 | 作用说明 |
| --- | --- | --- |
| **阶段与锚点** | `phase`（`ContinuationPhase`）、`lastCommittedEntryId`、`activeAssistantEntryId`、`activeApprovalId`、`unknownToolCallId` | 精确定位当前续跑阶段、最后确认的树叶节点、正在处理的助手工具批次以及阻塞审批/未知工具 ID。 |
| **步数与路由** | `turnIndex`、`totalSteps`、`stepInTurn`、`activeStepInProgress`、`handoffCount`、`activeProfileId`、`effectiveModelId`、`effectiveProviderId` | 保留步数预算与当前生效的 `AgentProfile` / 模型绑定，避免恢复后重跑已完成步骤。 |
| **累计预算** | `inputTokens`、`outputTokens`、`totalTokens`、`totalCostUsd`、`deadlineAt` | 跨崩溃累计 Token 与费用消耗；`deadlineAt` 在首次启动时依据 `maxRunDuration` 一次性冻结。 |
| **不可逆决策** | `guardrailDecision`、`pendingTerminationReason`、`pendingFinalOutputText`、`pendingErrorCode`、`pendingErrorMessage`、`activeHandoffTargetProfileId`、`cleanupAttempts`、`blockedCommandIds` | 确保护栏拦截结论、最终回复文本与清理重试计数在多次恢复之间绝不发生漂移或重复评估。 |

### 2. 保留元数据命名空间 `openhusky.durable.*`

持久轮次写入会话树的每条消息都会附带系统保留的溯源元数据（外部提交若包含同前缀键会被自动拒绝或剥离）：

- `openhusky.durable.turnId` 与 `openhusky.durable.executionIncarnation`：严格隔离所属轮次与当次接纳实例（即使客户端在过期清理后复用同一 `turnId` 也不会混淆）。
- `openhusky.durable.step`：轮次内从 1 开始的步骤编号（`stepInTurn + 1`）。
- `openhusky.durable.kind`：取值为 `INITIAL_USER`、`GUARDRAIL_REDACTED_USER`、`GUARDRAIL_REFUSAL`、`ASSISTANT`、`TOOL_BATCH` 或 `CLEANUP_TOOL_BATCH`。
- `openhusky.durable.consumedCommandIds`：记录已实际落地 `SessionStore` 的两阶段 `STEER` / `INJECT` 指令 ID，便于崩溃后对账过期 `IN_FLIGHT` 指令。

### 3. 原子工具结果、状态补丁与交接提交

`ToolExecutionJournal.recordFinishedAtomic(...)` 在**单次受栅栏保护的事务**中原子完成以下操作：
1. 更新 `openhusky_turn_tool_executions` 为终态（`COMPLETED` 或 `FAILED`，写入版本化多模态 `JournalResultPayload`）。
2. 若 `resultPayload.hasStateDelta()` 为真，向 `SessionStore` 同一连接追加携带 `(turnId, invocationId, executionIncarnation)` 溯源的 `StatePatchEntry`（保留 `null` 值语义用于删除状态键）。
3. 若工具触发了 `HandoffTool`，同步追加 `ProfileChangeEntry` 并将同批次剩余调用标记为 `SKIPPED`。
4. 仅在数据库事务**提交成功后**更新内存中的 `RunWindowState` 与 `BatchResultLedger`。

## 按阶段划分的确定性恢复语义

Worker 认领轮次后，`DurableTurnHost` 会扫描 `cp.lastCommittedEntryId()` 之后匹配 `(turnId, executionIncarnation)` 的会话条目，并按阶段执行幂等恢复：

### `PROCESS_INPUT_PENDING`
- 若锚点之后已存在带标记的 `INITIAL_USER` 条目（说明消息写入后、检查点更新前崩溃），直接复用该条目，不再重复触发 `InputGuardrail` 或重复发射人类输入事件。
- 若输入被 `InputGuardrail` 拦截，`DurableTurnHost` 会先提交包含 `GuardrailDecision`（`BLOCK_OMITTED`、`BLOCK_REDACTED` 或 `BLOCK_REFUSAL`）与 `GUARDRAIL_BLOCKED` 的 `FINALIZATION_PENDING` 检查点，然后再按策略写入历史。

### `CALL_MODEL_PENDING`
- **不重复扣减 `maxStepsPerTurn`**：`activeStepInProgress` 仅表示尝试进行中，`stepInTurn` 与 `totalSteps` 仅在 `AssistantMessage` 成功写入 `SessionStore` **之后**才递增。即使在最后一步允许的模型调用期间崩溃，恢复后仍从同一个预期步数索引安全重试。
- 若 `lastCommittedEntryId` 之后已存在带标记的 `ASSISTANT`（或 `GUARDRAIL_REFUSAL`），恢复逻辑直接对齐 `stepInTurn = max(stepInTurn, taggedStep)`、`totalSteps` 与 Token 用量而不重新请求大模型。含工具调用时进入 `EXECUTE_TOOLS_PENDING`。纯文本回复后若有新输入，继续至 `CALL_MODEL_PENDING`，否则进入 `FINALIZATION_PENDING`。

### `EXECUTE_TOOLS_PENDING` 与 `ROUTE_AFTER_TOOLS_PENDING`
- 若对应的 `TOOL_BATCH` `ToolMessage` 已提交，直接推进至 `ROUTE_AFTER_TOOLS_PENDING`。
- 否则，`DurableTurnHost` 在租约保护下先刷入已 `RECONCILED` 的待应用状态补丁，用 `ToolExecutionJournal` 中已记忆化的 `COMPLETED` / `FAILED` / `RECONCILED` / `SKIPPED` 结果预填充 `BatchResultLedger`，按 `ToolRecoveryPolicy` 处理 `DISPATCHED` / `UNKNOWN` 行，并仅执行尚未触达的工具调用——全程不额外消耗模型步数。
- 在 `ROUTE_AFTER_TOOLS_PENDING` 阶段，确认已落地的 `STEER`/`INJECT` 指令，判定 `endsTurnOnSuccess()`（若所有工具均成功且声明结束轮次、且无交接与插话，则直接进入 `FINALIZATION_PENDING`），否则重置步级锚点并推进到下一轮 `CALL_MODEL_PENDING`。

### `FINALIZATION_PENDING` 与护栏历史幂等修复

若在护栏拦截输入或输出后发生崩溃，`FINALIZATION_PENDING` 无需重新解析模型，直接按保存的决策幂等补齐历史条目：

| 已保存的 `GuardrailDecision` | 幂等历史修复行为 |
| --- | --- |
| `BLOCK_OMITTED` | 不写入脱敏用户消息也不写入拒绝回复（检查点本身已证明指令已被消费）。 |
| `BLOCK_REDACTED` | 仅补写缺失的 `GUARDRAIL_REDACTED_USER` 条目，再补写缺失的非空 `GUARDRAIL_REFUSAL`。 |
| `BLOCK_REFUSAL` | 仅补写缺失的非空 `GUARDRAIL_REFUSAL`（替换文本为空时不写入助手条目）。 |

最后通过 `TurnStore.markTerminal(...)` 在单一事务中提交 `COMPLETED` / `TERMINAL`、`termination_reason`、`final_output_text`，置空 `active_turn_id` 并释放租约（`fencing_token + 1`）。

## 树状会话兼容性：接管门槛、混合模式隔离、`fork()` 与 `rewindTo()`

OpenHusky 的树状 `SessionStore` 原生支持 `fork()`、`rewindTo()` 与 `BranchSnapshot` 压缩。为保证持久状态与树叶指针严格一致，系统在接入和运行期间执行以下保护：

### 1. 安全接管门禁（Safe Durable Adoption Gate）
对已有 `sessionId` **首次**调用 `DurableTurnRuntime.submit(...)` 时，`TurnStore.submit` 会先锁定会话租约、同步推进租约与会话 Epoch，并在设置 `durable_mode = TRUE` **之前**在同一事务中检查活跃分支尾部：
- 若当前存在活跃的 Direct 运行租约 → 拒绝并抛出 `SessionBusyException`。
- 若分支尾部存在未解决的 Direct `PendingApprovalEntry` 或未闭合的 `AssistantMessage(tool_calls)` → **拒绝并抛出 `DurableSessionConflictException`**，要求先在 Direct 模式处理或取消该审批/批次。

### 2. 混合模式隔离与分支完整性校验
- 一旦会话进入 `durable_mode = TRUE`（或 `quarantined = TRUE`），所有在 `AgentSession` 上直接发起的变更方法（`prompt`、`promptStructured`、`resumeApproval`、`cancelPendingApproval`、`compactNow`、`rewindTo`、`setModel`、`setReasoningEffort`、`setActiveProfile`、`setPermissionPolicy` 以及非持久 `deliverInject`）都会**在会话租约锁内**触发校验并抛出 `DurableSessionConflictException`。
- 每次 Worker 认领持久轮次时，`DurableTurnHost` 都会校验 `cp.lastCommittedEntryId()` 是否仍在当前活跃分支上（若经历过压缩，则回退校验 `SessionStore.getBranch` 完整分支链）。若发现会话被外部删除或分支分叉，系统**立即 Fail-Closed**：将队列标记为 `quarantined = TRUE`，轮次终结为 `FAILED`（`SESSION_BRANCH_DIVERGED`）并保留 `active_turn_id` 供排查。

### 3. 安全使用 `fork()` 与上下文压缩
- **上下文压缩（Compaction）**：完全兼容持久轮次；压缩产生的新快照仍保留原始历史祖先链，分支完整性校验会自动沿完整分支追溯锚点。
- **会话分支（`fork()`）**：`AgentSession.fork(fromEntryId, newSessionId)` 仅对源会话执行只读读取，创建一个全新的独立子 `sessionId`。你可以随时基于持久会话的任意历史节点安全派生出分支，并在 Direct 模式或作为独立持久会话继续探索，完全不会破坏原会话的活跃分支指针。

## 下一步

- [崩溃恢复矩阵](/zh/durable/recovery) — 逐窗口查阅 W0–W5 与各类基础设施故障的精确恢复行为。
- [执行模型与统一循环](/zh/durable/execution-model) — 回顾 11 个 `ContinuationPhase` 如何映射到 `AgentLoop.runTurn`。
- [多节点部署与 SPI](/zh/durable/deployment) — 了解 `turnRetention` 清理策略与 PostgreSQL/MySQL 数据库部署实践。
