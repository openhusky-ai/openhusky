# 可续传 SSE 与事件流

在无状态多 Pod 集群中，维持客户端 SSE 长连接的接入 Pod 往往与实际执行持久轮次的 Worker Pod **不是同一台节点**。OpenHusky 通过 `EventStreamLog`、`DurableAgUiStreamBridge`、`AgUiRunStreamTailer` 与 `AgUiJdkHttpHandler` 将连接接入层与任务执行层彻底解耦。

## 跨 Pod 逻辑单流架构

```text
浏览器 / 移动端客户端                 Pod A（入口接入）                Pod B（持久 Worker）
  │                                       │                                │
  ├─ POST /agui/turns (Accept: SSE) ─────►│ submit(principal)              │
  │                                       ├─► openhusky_turns (QUEUED)     │
  │                                       │                                │ claimNextRunnable()
  │                                       │                                ├─► DurableTurnRuntime
  │                                       │                                │     └─ DurableAgUiStreamBridge
  │                                       │◄── JdbcEventStreamPoller ◄─────┼───── appendFenced(seqId)
  │◄── SSE id: 1, 2, 3... ────────────────┤    (openhusky_run_events)      │       + open_spans_json
  │                                       │                                │
  │  （断网重连 / Pod A 重启）             │                                │
  │                                       │                                │
  ├─ GET /agui/turns/{turnId}/events ────►│（或路由到 Pod C）                │
  │  Last-Event-ID: 3                     ├─► readAfter(seq > 3)           │
  │◄── SSE id: 4, 5 ... RUN_FINISHED ─────┤◄── 实时追尾直至终态 ─────────────┘
```

1. **Pod A（接入节点）** 接收 `POST /agui/turns` 或 `GET /agui/turns/{turnId}/events`，鉴权后由 `AgUiRunStreamTailer` 执行**先订阅再回放（Subscribe-Before-Replay）**，确保回放与实时推送衔接之间零丢帧。
2. **Pod B（执行节点）** 在 `DurableTurnRuntime` 中运行 `AgentLoop`。挂载的观察者 `DurableAgUiStreamBridge` 经由 `AgUiEventMapper` 将 `AgentEvent` 映射为单调递增序号的 `SequencedEvent`，受栅栏保护地写入 `openhusky_run_events`（`JdbcEventStreamLog`）。
3. **Pod A** 持续按序向客户端推送 `id: <seqId>` 的 SSE 帧，直到逻辑 Turn 真正进入终态（`TurnStatus.isTerminal()`）。

## 持久轮次 HTTP 端点（`AgUiJdkHttpHandler`）

当 `AgUiRunner` 装配了 `.durableTurnRuntime(durableRuntime)` 与 `.durableStreamBridge(streamBridge)` 时，`AgUiJdkHttpHandler` 会自动激活 `/turns` 系列路由：

| 端点 | 行为说明 |
| --- | --- |
| `POST /agui/turns` | 提交 `TurnSubmission`（支持 `USER_PROMPT`、`EXTERNAL`、`FOLLOW_UP`、`AG_UI`）。默认返回 `202 Accepted`（脱敏后的 `TurnView`）；若请求头包含 `Accept: text/event-stream` 则直接转为实时 SSE 流。 |
| `GET /agui/turns/{turnId}` | 返回脱敏后的 `TurnView`（跨租户或越权返回 `403`，不存在返回 `404`）。 |
| `GET /agui/turns/{turnId}/events`（别名 `/stream`） | 可断点续传的 AG-UI SSE 流，优先读取请求头 `Last-Event-ID`，其次回退查询参数 `?afterSeq=`。 |
| `POST /agui/turns/{turnId}/cancel` | 调用 `cancelTurn` 并返回最新 `TurnView`（`200 OK`）。 |
| `POST /agui/turns/{turnId}/reconcile` | 受 `TurnReconciliationPolicy` 鉴权的对账端点；返回 `turn`、`turnResumed`、`journalStatus` 与 `auditId`。 |
| `POST /agui/approve` | 当请求指定 `turnId` 或匹配活跃持久轮次时，自动路由至 `resumeDurableApproval`，返回 `202` JSON 或实时 SSE 流。 |

```java
// 纯 JDK 装配跨 Pod 可续传的 Durable AG-UI 流服务
DurableAgUiStreamBridge streamBridge =
        DurableAgUiStreamBridge.attach(durableRuntime, eventStreamLog);

AgUiRunner agUiRunner = AgUiRunner.builder(agentRuntime)
        .eventStreamLog(eventStreamLog)
        .durableTurnRuntime(durableRuntime)
        .durableStreamBridge(streamBridge)
        .build();

AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(agUiRunner)
        .principalResolver(MyAuth::resolvePrincipal)
        .build();
```

## 跨崩溃与跨挂起的逻辑单流保障

一个持久 Turn 可能跨越崩溃接管、优雅让出、瞬态重试与 HITL 审批挂起，经历多个 `executionGeneration`（`1, 2, 3...`）。`DurableAgUiStreamBridge` 确保客户端感知到的始终是**一条连续不中断的逻辑 AG-UI 流**：

- **单一 `RUN_STARTED` 与恢复标记**：`RUN_STARTED` 仅在逻辑 Turn 首次启动时发射一次；后续恢复尝试不再重复发送 `RUN_STARTED`，而是发送自定义事件 `openhusky:turn_recovered`。
- **绝不提前发送 `RUN_FINISHED` / `RUN_ERROR`**：遇到 `SUSPENDED_WAITING_APPROVAL`、`SUSPENDED_UNKNOWN_EFFECT`、`YIELDED`、`FAILED_TRANSIENT` 或 `LEASE_LOST` 时，桥接层会抑制单次尝试级别的结束帧，使 `AgUiRunStreamTailer` 保持挂载等待；**仅当** `TurnStatus.isTerminal()` 原子提交后，才发射权威 `RUN_FINISHED`（失败时先发射脱敏后的 `RUN_ERROR`）并调用 `EventStreamLog.markTerminalFenced(...)`。
- **持久化开放 Span 自动闭合（`open_spans_json`）**：每次 `appendFenced` 都会在 `openhusky_run_streams` 同步保存 `EventStreamLog.OpenSpansSnapshot`（记录 `openTextMessageId`、`openReasoningId`、`openToolCallIds`、`openStepIndex`、`reasoningEnvelopeOnly`）。若 Pod B 在流式输出中途崩溃，Pod C 通过 `claimWriterGeneration(...)` 接管后，会先自动补发精确的闭合帧（`TEXT_MESSAGE_END`、`REASONING_END`、`TOOL_CALL_END`、`STEP_FINISHED`）再输出新帧，防止前端解析器因 Span 未闭合报错。
- **步级隔离工具去重**：`AgUiEventMapper` 按 `(stepIndex, toolCallId)` 维度跟踪 `closedToolCalls`，避免多步之间重复的 `call_0` 相互冲突。

## `Last-Event-ID` 断点续传与快照回退

当客户端携带 `Last-Event-ID: 42`（或 `?afterSeq=42`）重连时：

1. **归属鉴权**：`AgUiHttpProtocol.verifyStreamAccess` 从 `TurnStore` 与 `EventStreamLog.streamMetadata(runId)` 读取绑定的 `(sessionId, executionIncarnation)` 并校验 `SessionAccessPolicy`。
2. **游标在保留窗口内（`trimmed_through_seq < afterSeq`）**：`AgUiRunStreamTailer` 分批回放 `trimmed_through_seq < seq_id <= last_seq` 范围内的事件（`readAfter(..., 500)`），与订阅缓冲区按序号去重后无缝衔接实时追尾。
3. **游标已被清理或尚未产出（`!hasCursor`）**：
   - 若持久轮次仍在排队尚未发出序号 `1`（`durableLive && afterSeq == 0`），Tailer 会安静等待而不会伪造空快照。
   - 若旧事件帧已被保留策略裁剪（`afterSeq < trimmed_through_seq`）或流记录已过期，Tailer 会直接从 `SessionStore` 重建 `STATE_SNAPSHOT` 与 `MESSAGES_SNAPSHOT`（`sequenceId == 0`）发送给前端，若轮次仍在运行则继续追尾实时增量。

## 写入栅栏、代际隔离与清理

- **写入代际栅栏**：`claimWriterGeneration(runId, sessionId, generation, incarnation)` 保证仅最高 `writer_generation` 允许调用 `appendFenced` 与 `markTerminalFenced`，过期节点会立即收到 `StaleStreamWriteException`；在退出、挂起、让出、重试或丢失租约时，调用 `revokeWriter(runId, generation, incarnation)` 仅吊销当前写入者而保留 `open_spans_json`。
- **Incarnation 强隔离**：每次新提交都绑定不可变的 `executionIncarnation` UUID。`EventStreamLog.StreamIdentity(sessionId, incarnation)` 与 `JdbcEventStreamLog` 均按精确 `incarnation` 校验订阅与清理操作，即使客户端复用同一 `turnId` 也不会串流。
- **过期流回收**：`DurableAgUiStreamBridge.purgeStaleUnterminated(maxIdleAge)` 会清理孤立遗留的非终态流（自动排除所有活跃持久 Turn）；终态轮次过期清理时会触发 `onTurnPurged(turnId, incarnation)` 调用 `purgeIfIncarnationMatches`。

## 下一步

- [检查点、回放与分支](/zh/durable/checkpoints) — 了解 `SessionStore` 条目与 `ContinuationCheckpoint` 如何锚定事件流恢复。
- [人工审批与副作用对账](/zh/durable/interactions) — 了解挂起期间事件流如何保持悬停并在审批后无缝续传。
- [端到端示例](/zh/durable/demo) — 在 `DurableOrderRefundDemoServer` 中实际体验 `Last-Event-ID` 断点续传。
