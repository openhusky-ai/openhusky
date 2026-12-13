# Resumable SSE & Events

In a stateless multi-pod cluster, the pod serving an HTTP SSE connection to a browser or mobile client is often **not** the pod executing the durable turn. OpenHusky separates ingress streaming from worker execution using `EventStreamLog`, `DurableAgUiStreamBridge`, `AgUiRunStreamTailer`, and `AgUiJdkHttpHandler`.

## Cross-Pod Logical Streaming Architecture

```text
Browser / Mobile Client                 Pod A (Ingress)                Pod B (Durable Worker)
  │                                       │                                │
  ├─ POST /agui/turns (Accept: SSE) ─────►│ submit(principal)              │
  │                                       ├─► openhusky_turns (QUEUED)     │
  │                                       │                                │ claimNextRunnable()
  │                                       │                                ├─► DurableTurnRuntime
  │                                       │                                │     └─ DurableAgUiStreamBridge
  │                                       │◄── JdbcEventStreamPoller ◄─────┼───── appendFenced(seqId)
  │◄── SSE id: 1, 2, 3... ────────────────┤    (openhusky_run_events)      │       + open_spans_json
  │                                       │                                │
  │  (Network drop / Pod A restarts)      │                                │
  │                                       │                                │
  ├─ GET /agui/turns/{turnId}/events ────►│ (or Pod C)                     │
  │  Last-Event-ID: 3                     ├─► readAfter(seq > 3)           │
  │◄── SSE id: 4, 5 ... RUN_FINISHED ─────┤◄── tail live until terminal ───┘
```

1. **Pod A (Ingress)** accepts `POST /agui/turns` (or `GET /agui/turns/{turnId}/events`), authorizes the caller's `Principal`, and subscribes `AgUiRunStreamTailer` to `EventStreamLog` **before** replaying missed frames (`subscribe-before-replay`, zero lost events).
2. **Pod B (Worker)** executes `AgentLoop` inside `DurableTurnRuntime`. `DurableAgUiStreamBridge` (registered as a `DurableTurnObserver`) translates `AgentEvent`s via `AgUiEventMapper` and appends numbered `SequencedEvent` frames to `openhusky_run_events` (`JdbcEventStreamLog`).
3. **Pod A** streams ordered SSE frames (`id: <seqId>`) live to the client until the **logical** turn reaches `TurnStatus.isTerminal()`.

## Durable HTTP Endpoints (`AgUiJdkHttpHandler`)

When `AgUiRunner` is wired with `.durableTurnRuntime(durableRuntime)` and `.durableStreamBridge(streamBridge)`, `AgUiJdkHttpHandler` activates the `/turns` routes automatically:

| Endpoint | Behavior |
| --- | --- |
| `POST /agui/turns` | Submits a `TurnSubmission` (`USER_PROMPT`, `EXTERNAL`, `FOLLOW_UP`, `AG_UI`). Returns `202 Accepted` with sanitized `TurnView`, or starts live SSE (`200 text/event-stream`) if `Accept: text/event-stream` is present. |
| `GET /agui/turns/{turnId}` | Returns sanitized `TurnView` (`403` on cross-tenant/principal mismatch, `404` if missing). |
| `GET /agui/turns/{turnId}/events` (alias `/stream`) | Resumable AG-UI SSE stream honoring `Last-Event-ID` header (preferred) or `?afterSeq=` query parameter. |
| `POST /agui/turns/{turnId}/cancel` | Calls `cancelTurn` and returns updated `TurnView` (`200 OK`). |
| `POST /agui/turns/{turnId}/reconcile` | Operator-authorized (`TurnReconciliationPolicy`) reconciliation; returns `turn`, `turnResumed`, `journalStatus`, and `auditId`. |
| `POST /agui/approve` | Routes to `resumeDurableApproval` when `turnId` (or active durable turn for `threadId`) matches; returns `202` JSON or live SSE. |

```java
// Pure-JDK wiring for cross-pod resumable durable AG-UI streaming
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

## Single Logical Stream Across Crashes & Suspensions

A durable turn may span multiple worker attempts (`executionGeneration = 1, 2, 3...`) across crashes, cooperative yields, retries, and HITL suspensions. `DurableAgUiStreamBridge` guarantees the client sees **one unbroken logical AG-UI stream**:

- **Single `RUN_STARTED` & recovery marker**: `RUN_STARTED` is emitted once for the logical turn and suppressed on subsequent recovery attempts, which instead emit a custom `openhusky:turn_recovered` event.
- **No premature `RUN_FINISHED` / `RUN_ERROR`**: Attempt-level `RUN_FINISHED` and `RUN_ERROR` frames are suppressed on `SUSPENDED_WAITING_APPROVAL`, `SUSPENDED_UNKNOWN_EFFECT`, `YIELDED`, `FAILED_TRANSIENT`, and `LEASE_LOST`, keeping `AgUiRunStreamTailer` connected across suspensions and failovers. Authoritative `RUN_FINISHED` (and `RUN_ERROR` on failure) plus `EventStreamLog.markTerminalFenced(...)` execute **only** when `TurnStatus.isTerminal()` commits.
- **Persisted open-span recovery (`open_spans_json`)**: Every `appendFenced` atomically saves `EventStreamLog.OpenSpansSnapshot` (`openTextMessageId`, `openReasoningId`, `openToolCallIds`, `openStepIndex`, `reasoningEnvelopeOnly`) on `openhusky_run_streams`. If Pod B dies mid-stream, Pod C reads `open_spans_json` upon `claimWriterGeneration(...)` and synthesizes exact closing frames (`TEXT_MESSAGE_END`, `REASONING_END`, `TOOL_CALL_END`, `STEP_FINISHED`) before emitting new events—ensuring frontend UI parsers never see malformed nested spans.
- **Step-scoped tool deduplication**: `AgUiEventMapper` keys `closedToolCalls` by `(stepIndex, toolCallId)` so repeated provider tool IDs like `call_0` across steps never collide.

## `Last-Event-ID` Replay & Snapshot Fallback

When a client reconnects with `Last-Event-ID: 42` (or `?afterSeq=42`):

1. **Ownership verification**: `AgUiHttpProtocol.verifyStreamAccess` binds the stream's `(sessionId, executionIncarnation)` from `TurnStore` / `EventStreamLog.streamMetadata(runId)` and verifies `SessionAccessPolicy`.
2. **Cursor valid (`trimmed_through_seq < afterSeq`)**: `AgUiRunStreamTailer` replays persisted frames in batches (`readAfter(runId, expectedIdentity, afterSeq, 500)`) where `trimmed_through_seq < seq_id <= last_seq`, deduplicates against the live subscription buffer, and switches seamlessly to live tailing.
3. **Cursor expired or purged (`!hasCursor`)**:
   - If the durable turn is queued and has not emitted sequence `1` yet (`durableLive && afterSeq == 0`), the tailer waits cleanly without fabricating a premature snapshot.
   - If retention already trimmed older frames (`afterSeq < trimmed_through_seq`) or the run log expired, `AgUiRunStreamTailer` reconstructs `STATE_SNAPSHOT` and `MESSAGES_SNAPSHOT` (`sequenceId == 0`) directly from `SessionStore` and continues live tailing if the turn is still running.

## Writer Fencing & Incarnation Isolation

Every stream write is protected against split-brain and client-ID reuse:

- **Generation fencing**: `claimWriterGeneration(runId, sessionId, generation, incarnation)` ensures only the highest `writer_generation` may call `appendFenced` or `markTerminalFenced`; stale pods fail with `StaleStreamWriteException`. On exit, suspension, yield, retry, or lease loss, `revokeWriter(runId, generation, incarnation)` immediately revokes the departing writer without closing spans.
- **Incarnation isolation**: Each fresh turn admission carries an immutable `executionIncarnation` UUID. Both `EventStreamLog.StreamIdentity(sessionId, incarnation)` and `JdbcEventStreamLog` bind subscriptions and cleanups to the exact incarnation, preventing stale retention or reused client `turnId`s from cross-contaminating streams.
- **Stale stream reaping**: `DurableAgUiStreamBridge.purgeStaleUnterminated(maxIdleAge)` reaps orphaned non-terminal streams while excluding active durable turns, and `onTurnPurged(turnId, incarnation)` calls `purgeIfIncarnationMatches` when turn retention deletes expired terminal turns.

## Next Steps

- [Checkpoints, Replay & Branching](/durable/checkpoints) — Inspect how `SessionStore` entries and `ContinuationCheckpoint` anchor stream recovery.
- [HITL & Unknown-Effect Reconciliation](/durable/interactions) — Learn how suspended turns pause streams cleanly and resume on approval.
- [End-to-End Demo](/durable/demo) — Watch live SSE + `Last-Event-ID` streaming in `DurableOrderRefundDemoServer`.
