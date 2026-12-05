# Sessions, State & Live Control

Every OpenHusky session is backed by an **append-only, event-sourced tree** rather than a mutable flat message list. Combined with a dual-queue virtual-thread `AgentLoop` and three interceptor chains, callers can fork branches, time-travel, compact context safely, steer active runs mid-flight, and hot-switch models without losing state.

---

## Event-Sourced Tree Sessions (`openhusky-session`)

`openhusky-session` models history as immutable `SessionEntry` records linked by `(id, parentId, timestamp)`:

| `SessionEntry` Sealed Type | Purpose |
|---|---|
| `MessageEntry` | Lossless `openhusky-ai` `Message` (`UserMessage`, `AssistantMessage`, `ToolMessage`) preserving `ThinkingBlock`, `ImageBlock`, `ToolCallBlock`, `ToolResultBlock`, `TokenUsage`, and `StopReason`. |
| `CompactionEntry` | Non-destructive summary anchor pointing to `firstKeptEntryId` and recording `messagesBefore`. |
| `StatePatchEntry` | Durable domain/UI state delta (`namespace`, `patch`); `null` map values delete keys. |
| `ModelChangeEntry` | Records `providerId`, `modelId`, and `ReasoningEffort` switches along the branch. |
| `SessionInfoEntry` | Append-only session title and metadata updates. |
| `CustomEntry` | Extension payload; when `modelVisible = true`, projects as a `UserMessage` into the LLM prompt. |
| `ApprovalGrantEntry` | Persists cluster-wide `APPROVE_SESSION` grants scoped by `policyFingerprint` (reset whenever `cleared = true`). |
| `PendingApprovalEntry` | Zero-secret durable checkpoint for `ApprovalMode.SUSPEND` HITL (`PENDING`, `RESOLVED`, `SUPERSEDED`, `CANCELLED`). |

`SessionProjector.project(branch)` folds the root-to-leaf entry list in a single pass into `SessionProjection` (`messages`, `state`, `title`, `activeModel`, `approvedToolsByPolicy`, and `activePendingApproval`). `SessionStore` also provides atomic fenced/CAS defaults (`appendToLeafIfMatch`, `appendToLeafFenced`, throwing `StaleSessionWriteException`) to protect multi-pod writers against stale writes.

### Built-In `SessionStore` Implementations & `SessionQuery`

| Store | Module | Persistence & Features |
|---|---|---|
| `InMemorySessionStore` | `openhusky-session` | Concurrent in-memory store with monotonic fencing epoch tracking for tests and ephemeral tasks. |
| `JsonlSessionStore` | `openhusky-session` | Zero-JDBC `<baseDir>/<sessionId>.jsonl` files with atomic `create`/`fork`, fencing epoch validation, and `lenientTrailingLine` crash recovery. |
| `SqliteSessionStore` | `openhusky-session-sqlite` | Single-node WAL-mode SQLite (`sessions`, `session_entries`, `session_entries_fts` with `tokenize='unicode61'`), `ReentrantLock` write serialization, and `SqliteSessionStore.fromDataSource(DataSource)`. |
| `JdbcSessionStore` | `openhusky-session-jdbc` | Multi-pod PostgreSQL / MySQL / H2 store with row-level `SELECT ... FOR UPDATE` CAS, monotonic `fencing_epoch`, and versioned `V1__openhusky_session.sql` migrations. See [Multi-Pod Cluster & JDBC](/integrations/cluster). |

Filter and paginate sessions with `SessionQuery` (default `limit = 50`, `offset = 0`, `includeForkedChildren = true`):

```java
try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("data/sessions.db"))) {
    List<SessionSummary> hits = store.list(
            SessionQuery.builder()
                    .tenantId("nimbus-cloud")
                    .textQuery("SAML rotation")
                    .includeForkedChildren(false)
                    .limit(20)
                    .build()
    );
}
```

### Tree Operations: `fork()`, `rewindTo()`, `history()`, `projectedState()`

Because entries are immutable and never overwritten, branching and time-travel are non-destructive:

```java
// Inspect ordered entries along the active branch from root to leaf
List<SessionEntry> entries = session.history();
String checkpointId = entries.get(2).id();

// Fork a new independent session sharing ancestry up to checkpointId
AgentSession branched = session.fork(checkpointId, "order-1042-alt");

// Move the active leaf pointer back to checkpointId without deleting later branches
session.rewindTo(checkpointId);

// Read the folded namespace state map along the active branch
Map<String, Map<String, Object>> state = session.projectedState();
```

---

## Cut-Point-Safe Context Compaction

Long-running agents accumulate tool outputs and reasoning steps that approach model context limits. OpenHusky protects context integrity through a three-stage `ContextPipeline`:

1. **L0 Sliding Turn Window (`maxRecentTurns`)**: Optional in-memory cap (`ContextPipeline.builder().maxRecentTurns(n)` or `RunOptions.builder().maxRecentTurns(n)`) that keeps only the last `n` real user turns (`UserMessage` excluding internal `steering`, `structuredOutputRetry`, and `compactionEntryId` entries) when sending prompts to the model, without ever mutating `SessionStore`.
2. **L1 `ToolPairSanitizer`**: Ensures every `ToolCallBlock` in an `AssistantMessage` is paired with its corresponding `ToolResultBlock`, preventing malformed protocol payloads.
3. **L2 Micro-Pruning**: Trims oversized older tool outputs beyond `maxOldToolResultChars` while preserving recent messages and never stripping `ToolCallBlock`s.
4. **L3 Cut-Point-Safe Compaction (`CompactionCutPoint` + `StructuredCompactor`)**:
   - `CompactionCutPoint.findCutPoint(...)` walks backward from the active leaf until `protectedTailMessages` and `keepRecentTokens` (default `8_000`) are satisfied, then **never splits** a `ToolMessage` from its preceding `AssistantMessage`.
   - `StructuredCompactor` summarizes the older prefix (incrementally merging any `previousSummary`) into five structured Markdown sections: **Goal**, **Constraints & Preferences**, **Progress**, **Key Findings & Artifacts**, and **Next Steps** (with `DEFAULT_MAX_SUMMARY_TOKENS = 1500` and deterministic fallback if the summarization call fails for non-abort reasons).
   - **Manual & Automatic Recovery**: Invoke `session.compactNow()` explicitly, or rely on `AgentLoop` to run `PROACTIVE` compaction before each model step and `EMERGENCY` compaction (relaxing tail protection down to 1 message + 1 retry) if a provider throws `ContextOverflowException`.

---

## Live Mid-Run Control, Multi-Pod Leases & 3-Stage Cancellation

`AgentSession` acquires an exclusive, time-bounded lease via `SessionLeaseManager` (`InMemorySessionLeaseManager` by default, or `JdbcSessionLeaseManager` for stateless multi-pod clusters) and routes live signals through `RunControlPlane` (`InMemoryRunControlPlane` or `JdbcRunControlPlane`). While `session.prompt(...)` runs, another thread or another pod in the cluster can safely control execution:

```java
// 1. Mid-run steering: drained at the next tool boundary (synthesizing skipped ToolResultBlocks)
session.steer("Skip heavyweight fleece jackets and show only ultralight trail shells.");

// 2. Follow-up queue: durably queued and drained before lease release (zero evaporation across pods)
session.followUp("Summarize the top pick in 2 bullet points.");

// 3. Cooperative cancellation via linked AbortSignal (captures 3-stage CancelTiming on RunFinished/RunResult)
session.abort("User cancelled run");

// 4. Mid-session model & reasoning effort hot-switching (atomically snapshotted per step)
session.setModel(ModelCatalog.defaults().require("claude-sonnet-4-5-20250929"));
session.setReasoningEffort(ReasoningEffort.HIGH);

// 5. Cold-reload binding restoration (updates in-memory binding WITHOUT writing a phantom ModelChangeEntry)
//    Or configure ModelBindingResolver on AgentRuntime.Builder for automatic cross-pod rehydration
session.restoreModelBinding(rehydratedModel, llmClient, ReasoningEffort.MEDIUM);

// 6. Dynamic permission policy switch (appends cleared ApprovalGrantEntry & clears prior grants)
session.setPermissionPolicy(PermissionPolicy.readOnly(), "read-only");
```

### Concurrent Run Policies, 3-Stage `CancelTiming` & Graceful Shutdown

- **`ConcurrentRunPolicy`** (`REJECT`, `STEER`, `FOLLOW_UP`, `INTERRUPT`): Configures how `AgentSession.prompt(...)` reacts when another thread or pod holds an active lease on the same `sessionId` (default `REJECT`, overridable per request via `RunOptions`).
- **3-Stage `CancelTiming` (RFC-016)**: Whenever a run terminates with `RunTerminationReason.ABORTED`, `RunResult.cancelTimingOptional()` and `AgentEvent.RunFinished.cancelTiming()` report monotonically ordered timestamps `cancelAcceptedAt <= outputStoppedAt <= cleanupCompletedAt` along with `stopLatencyMs()` and `cleanupLatencyMs()`.
- **Graceful Shutdown (`AgentRuntime.shutdownGracefully(Duration)`)**: Rejects new runs with `RuntimeShuttingDownException` (`HTTP 503`), drains active runs at step boundaries up to the grace window, aborts remaining stragglers, and releases all leases held by the exiting node.

---

## Extension Track: Interceptors & Runtime Listeners

OpenHusky exposes three synchronous waterfall interceptor SPIs plus runtime-wide event listeners:

- **`LlmInterceptor`** (`openhusky-ai`): `RetryInterceptor`, `CostTrackerInterceptor`, `OtelLlmInterceptor`, or custom request/response hooks.
- **`StepInterceptor`** (`openhusky-core`): Wraps each LLM step. Built-in `DoomLoopGuardInterceptor` detects both single-tool repeats (`A, A, A`) and periodic cycles (`A, B, A, B` up to `maxCyclePeriod = 4`), injecting a corrective nudge at `nudgeThreshold = 3` and halting cleanly at `breakThreshold = 5` with **`RunTerminationReason.NO_PROGRESS`** while emitting `AgentEvent.DoomLoopDetected`.
- **`ToolInterceptor`** (`openhusky-core`): Wraps each tool invocation. Built-in `OutputOffloadToolInterceptor` truncates oversized text outputs in-memory or spills them to disk (`spillingTo(Path, int)`), and `ReplayToolInterceptor` (`openhusky-eval`) enables fail-closed offline replay.
- **Runtime `eventListener(...)`**: Subscribes to `(EventContext, AgentEvent)` across all sessions in the runtime—used by `openhusky-otel` and sidecar memory/audit sinks:

```java
AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .stepInterceptor(DoomLoopGuardInterceptor.defaults())
        .toolInterceptor(OutputOffloadToolInterceptor.inMemory(32_768))
        .eventListener((ctx, event) -> auditSink.record(ctx.principal(), event))
        .build();
```
