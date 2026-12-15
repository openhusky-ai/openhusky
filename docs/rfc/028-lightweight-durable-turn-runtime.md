# RFC-028: Lightweight Durable Turn Runtime, Authoritative Crash Recovery & Tool Execution Journal

- **Status**: Implementation Ready (v5.1 — Clean-Slate Optimal Design; Verified Across 4 Adversarial Reviews)
- **Target Version**: `0.8.0` (developing on `0.7.2-SNAPSHOT`)
- **Depends On / Supersedes Parts Of**:
  - Upgrades [RFC-014](014-distributed-stateless-runtime.md) (`SessionLeaseManager` DB-clock & release fencing, unified `openhusky_approvals`, unified `EventStreamLog` attempt lifecycle, unified `RunOptionsResolver`)
  - Upgrades [RFC-018](018-async-subagents-and-durable-wakeup.md) & [RFC-019](019-durable-scheduled-wakeup.md) (two-phase crash-safe `RunControlPlane`, unified `RunOptionsResolver`, optional durable-turn backing for subagents & schedules)
- **Affected Modules**:
  - `core/openhusky-session`: `StatePatchEntry` optional execution provenance (`turnId`, `invocationId`, `executionIncarnation`) for unambiguous recovery & audit.
  - `core/openhusky-core`: `dev.openhusky.core.durable` (`DurableTurnRuntime`, `TurnStore`, `ToolExecutionJournal`, `TurnReconciliationPolicy`, `AdmissionInputSanitizer`), unified `RunOptionsResolver`, step-unique `ToolContext.idempotencyKey()`, `AgentTool.recoveryPolicy()` + `@Tool(recoveryPolicy = ...)`, `AbortCause`, two-phase `RunControlPlane`, and `DurableExecutionBridge` in `dev.openhusky.core.runtime`.
  - `cluster/openhusky-session-jdbc`: `JdbcSessionStore.appendToLeafFencedInTransaction(Connection, ...)` (zero dependency on `openhusky-core`).
  - `cluster/openhusky-cluster-jdbc`: `JdbcSessionLeaseManager` (DB-clock default, epoch-advancing `release()`, caller-managed TX seam), two-phase `JdbcRunControlPlane`, unified `openhusky_approvals`, `JdbcTurnStore`, `JdbcToolExecutionJournal`, writer-fenced `JdbcEventStreamLog`, clean `V5__openhusky_durable_turns.sql` (`postgresql`, `mysql`, `generic`), wired into `JdbcCluster`.
  - `protocols/openhusky-agui`: durable `/turns` endpoints, sanitized `TurnView`, and native logical-stream `DurableAgUiStreamBridge` / `AgUiEventMapper` span closure.
  - `protocols/openhusky-otel` & `integrations/openhusky-spring-boot-starter`: `openhusky.durable.*` auto-configuration + low-cardinality metrics.
- **Hard Invariants**:
  - Java 17 compilation baseline (`<maven.compiler.release>17</maven.compiler.release>`) with automatic JDK 21+ Virtual Threads via `HuskyExecutors`; `ReentrantLock` only across blocking I/O.
  - Zero Spring / Zero Reactor / Zero Netty / Zero Servlet / Zero JDBC / Zero Temporal / Zero MQ dependencies in `core/*` and `protocols/*`.
  - Explicit `Principal` propagation on every API (never `ThreadLocal` / `TransmittableThreadLocal`).
  - Zero overhead in L1/L2 Direct Mode: runtimes without `DurableTurnRuntime` / `TurnStore` run inline `AgentSession.prompt()` with zero extra DB round-trips.
  - Zero-secret persistence invariant: durable tables NEVER persist `LlmClient`, API keys, bearer tokens, or raw credentials.

---

## 1. Pre-1.0 Clean-Slate Upgrades (Eliminating Legacy Crutches)

Because OpenHusky is pre-1.0 and breaking upgrades are explicitly permitted, RFC-028 upgrades existing core/cluster contracts directly to their **first-principles optimal form** instead of bolting compatibility workarounds on top of older RFCs:

| Area | Legacy `< 0.8.0` Limitation | **Clean-Slate `0.8.0` Upgrade** |
|---|---|---|
| **Lease release fencing** | `JdbcSessionLeaseManager.release()` only expired `expires_at`, leaving equal-epoch `SessionStore` writes accepted until another owner acquired | `release()`, `releaseAllForOwner()`, `yield()`, and `reclaim()` ALL atomically advance `fencing_token = fencing_token + 1` immediately — fencing stale writers across the entire framework |
| **Lease time authority** | `JdbcSessionLeaseManager` used JVM `Clock` (and `JdbcCluster` defaulted to `Clock.systemUTC()`) while `JdbcScheduleStore` used DB `CURRENT_TIMESTAMP` | Unified **DB `CURRENT_TIMESTAMP` / `clock_timestamp()`** across `JdbcSessionLeaseManager`, `JdbcTurnStore`, and `JdbcScheduleStore`; remove default JVM `Clock` injection in `JdbcCluster` production wiring (explicit `Clock` strictly for tests) |
| **Downstream tool idempotency** | `ToolContext.idempotencyKey()` was `sessionId:runId:toolCallId`, colliding across steps when Gemini/OpenAI emit `call_0` per step | Fix `ToolContext` universally: pre-allocate `assistantMessageEntryId` before streaming (so inline `EagerToolDispatcher` uses the identical ID later persisted on `MessageEntry`) and compute bounded 69-char `"ohv1:" + lowerHex(SHA-256(utf8(sessionId + "\0" + logicalRunId + "\0" + assistantMessageEntryId + "\0" + toolCallId)))` on **all** runs |
| **HITL approvals** | `openhusky_approval_claims` was a bare PK insert with an unrecoverable claim-to-decision crash gap | Replace with ONE unified **`openhusky_approvals`** table persisting `decision_kind` (`APPROVED` \| `REJECTED` \| `CANCELLED`) + full `ApprovalDecision` + modified args + actor + policy fingerprint atomically (used by both inline and durable paths) |
| **Control plane commands** | `RunControlPlane.drain*` marked rows claimed before `SessionStore` append, losing `STEER`/`INJECT` on mid-step crashes | Upgrade `RunControlPlane` directly to **generation-bound two-phase consumption** (`PENDING → IN_FLIGHT(generation) → COMMITTED`) with optional `targetTurnId` |
| **Options resolvers** | Fragmented `WakeupRunOptionsResolver`, `AgUiRunOptionsResolver`, and `TurnRunOptionsResolver` | Consolidate core rehydration into ONE protocol-neutral **`RunOptionsResolver`** SPI in `core/openhusky-core` (keeping `HttpExchange`/`AgUiRunInput`/`HttpServletRequest` adapters strictly inside `openhusky-agui` / Spring!) |
| **AG-UI streaming** | `AgUiEventMapper` emitted duplicate `RUN_STARTED`, unclosed `TextMessage` spans, and cross-step `call_0` collision in `closedToolCalls`; `AgUiRunStreamTailer` exited on attempt-level `RunFinished` | Upgrade `AgUiEventMapper` (step-scoped `closedToolCalls`, persisted `open_spans_json` closure, idempotent `RUN_STARTED`, suppress attempt-level `RUN_FINISHED`/`RUN_ERROR` on suspension/yield/retry) and `openhusky_run_streams` (`writer_generation` fencing + logical terminalization + stale stream reaping) natively |
| **Clean-slate rollout** | Required 2-step `guard-aware` mixed-version dark launch for `< 0.8.0` pods | Dropped: stop old `< 0.8.0` writers cleanly before applying `V5` schema conversion and activating `0.8.0` durable mode |

---

## 2. Motivation, Guarantees & Honest Scope

### Three-Layer Progressive Architecture

```text
┌────────────────────────────────────────────────────────────────────────────┐
│  L3 — Durable & Distributed Runtime (Opt-in per Runtime / Agent)           │
│    openhusky-session-jdbc · openhusky-cluster-jdbc                         │
│    • DurableTurnRuntime (Session Queue + Active Recovery + ToolJournal)    │
│    • Authoritative DB-Clock SessionLeaseManager · Two-Phase ControlPlane   │
│    • Unified Approvals · Logical EventStreamLog · Schedules · Subagents    │
├────────────────────────────────────────────────────────────────────────────┤
│  L2 — Harness Capabilities (Composable Modules) & Workbench                │
│    openhusky-skills · openhusky-mcp · openhusky-sandbox · openhusky-agui   │
│    openhusky-a2a · openhusky-flow · openhusky-eval · openhusky-otel        │
│    openhusky-harness (Reference Coding Agent Workbench)                    │
├────────────────────────────────────────────────────────────────────────────┤
│  L1 — Core Agent Loop (Minimal Zero-Framework Embed)                       │
│    openhusky-ai · openhusky-session · openhusky-core                       │
└────────────────────────────────────────────────────────────────────────────┘
```

### Exact Reliability Guarantees (and Physical Limits)

RFC-028 guarantees:
- **Strict per-session FIFO ordering and at-most-one active turn per session**, enforced by `openhusky_durable_session_queues` (reserved logical head) and authoritative `openhusky_session_leases`.
- **Active crash & rolling-deploy recovery**: When a worker dies or cooperatively yields, a healthy worker reclaims the expired lease, advances `fencing_token + 1`, and resumes from the persisted `ContinuationCheckpoint` without duplicating committed work.
- **Zero duplicate execution of journal-committed tool calls**: Tool results committed atomically with their `StatePatchEntry` / `ProfileChangeEntry` are memoized directly on recovery.
- **Fail-closed protection for uncertain external mutations**: Dispatched mutating tools interrupted by a worker crash or timeout default to `SUSPEND_FOR_RECONCILIATION`, preventing the LLM from issuing a duplicate business mutation under a new tool-call ID.

Physical limits stated explicitly:
- **External in-flight network calls cannot be revoked**: Fencing blocks stale DB writes in OpenHusky, but an HTTP call or LLM request that already left the JVM may still execute or be billed upstream. Downstream side-effect deduplication relies on honoring OpenHusky's stable `ToolContext.idempotencyKey()`.
- **No deterministic Java bytecode replay**: `AgentLoop` stays imperative Java on virtual threads; durability is achieved via explicit `ContinuationCheckpoint` + append-only `SessionStore` + `ToolExecutionJournal`.

### Explicit Non-Goals (v1)

- **No durable `promptStructured` (`StructuredOutputTask`) in v1**: Deferred until a registered, versioned schema-codec registry exists; submitting structured-output turns to `DurableTurnRuntime` is rejected explicitly.
- **No `EagerToolDispatcher` during durable turns in v1**: Speculative mid-stream execution runs before `AssistantMessage` commits (`assistant_message_entry_id` does not yet exist). Disabled inside durable turns in v1.
- **No SQLite inside `openhusky-session-sqlite` or `openhusky-cluster-jdbc`**: Preserves ArchUnit (`openhusky-session-sqlite` never depends on `openhusky-core`). Single-node local durable SQLite belongs in a future `cluster/openhusky-cluster-sqlite` module.
- **No mandatory Brain/Hands MQ split in core**: Pure-JDBC multi-pod workers (with optional API-only ingress pods via `workerEnabled=false`) are the default topology; external MQ/Temporal adapters remain thin outer bridges.

---

## 3. Module Boundaries & Session-Mode Isolation

### 3.1 Package Layout & ArchUnit Compliance

1. **`core/openhusky-session`**:
   - `SessionEntry.StatePatchEntry` adds optional nullable provenance (`String turnId`, `String invocationId`, `String executionIncarnation`), preserving null-valued key-deletion semantics (`Collections.unmodifiableMap(new LinkedHashMap<>(...))`, never `Map.copyOf`) and round-trip verified in `SessionJsonCodec`.
2. **`core/openhusky-core`**:
   - New package `dev.openhusky.core.durable`: `DurableTurnRuntime`, `TurnStore`, `ToolExecutionJournal`, `TurnReconciliationPolicy`, `AdmissionInputSanitizer`, `TurnStatus`, `ContinuationPhase`, `ContinuationCheckpoint`, `ToolRecoveryPolicy`, `JournalEntryStatus`, `ToolInvocationId`, `TurnSubmission`, `TurnRecord`, `TurnView`, `UnknownEffectInfo`, `DurableApprovalDecision`, `ReconciliationResolution`, and in-memory implementations.
   - `dev.openhusky.core.runtime`:
     - Unified protocol-neutral `RunOptionsResolver` SPI (`RunOptions resolve(ResolveContext ctx)` where `ResolveContext(sessionId, principal, source, modelId, providerId, profileId, metadata)` has ZERO HTTP/Servlet/AG-UI types — protocol-specific `HttpExchange`/`AgUiRunInput`/`HttpServletRequest` adapters live strictly inside `openhusky-agui` and `openhusky-spring-boot-starter`!).
     - `DurableExecutionBridge.executeTurn` delegates each claim to a package-private `DurableTurnHost`. The host owns checkpoint publication, recovery and cleanup. It shares one `AgentLoop.runTurn` reasoning loop with Direct. The caller owns the lease, heartbeat and outcome transaction. [RFC-029 §§3–5](029-unified-agent-loop-and-execution-host.md#3-target-unified-architecture) maps all eleven persisted phases to this execution path. The four loop checkpoints use the action name plus `_PENDING`. The [renamed values](../../CHANGELOG.md#breaking-changes) affect persisted data and recovery events while retaining the V5 table layout.
     - Explicit `AbortCause` enum (`USER_CANCEL`, `COOPERATIVE_YIELD`, `LEASE_LOST`, `FORCED_SHUTDOWN`).
   - `dev.openhusky.core.tool`:
     - `AgentTool.recoveryPolicy()` + `@Tool(recoveryPolicy = ...)` (fail-closed default: `readOnly() ? AUTO_RETRY : SUSPEND_FOR_RECONCILIATION`).
     - `ToolContext` gains `assistantMessageEntryId` (pre-allocated as a UUID *before* model streaming begins so inline `EagerToolDispatcher` and the persisted `MessageEntry(AssistantMessage)` share the exact same ID!) and computes canonical UTF-8 bounded 69-char `idempotencyKey()`: `"ohv1:" + lowerHex(SHA-256(utf8(sessionId + "\0" + logicalRunId + "\0" + assistantMessageEntryId + "\0" + toolCallId)))` (where `logicalRunId == turnId` in durable mode, staying stable across all recovery attempts).
3. **`cluster/openhusky-session-jdbc`**:
   - `JdbcSessionStore.appendToLeafFencedInTransaction(Connection conn, String sessionId, long expectedEpoch, Function<String, SessionEntry> factory)` — uses ONLY `java.sql.Connection` and `dev.openhusky.session.*` types (100% ArchUnit clean).
4. **`cluster/openhusky-cluster-jdbc`**:
   - `JdbcSessionLeaseManager`: DB-clock default (`clock == null` in production `JdbcCluster`, removing `Clock.systemUTC()` default injection; explicit `Clock` strictly for tests), epoch-advancing `release()` AND `releaseAllForOwner()`, and caller-managed `tryAcquireInTransaction` / `advanceFencingEpochInTransaction` preserving `max(leaseEpoch, sessionEpoch) + 1`.
   - `JdbcTurnStore`, `JdbcToolExecutionJournal`, unified `JdbcApprovalStore`, two-phase `JdbcRunControlPlane`, writer-fenced `JdbcEventStreamLog` (in `dev.openhusky.cluster.jdbc.agui`), `V5__openhusky_durable_turns.sql` (`postgresql`, `mysql`, `generic`), wired into `JdbcCluster`.

### 3.2 Clean Session-Mode Isolation (Direct Mode vs Durable Mode)

- **Direct Mode (no `TurnStore` wired)**: Zero extra DB reads; inline `AgentSession.prompt()` runs at full speed.
- **Durable Mode (`TurnStore` wired on `AgentRuntime`)**:
  - **Safe Durable Adoption Gate (Solving P0-2)**: On first `DurableTurnRuntime.submit(...)` for an existing session, `submit` acquires the lease row lock, advances the lease and any existing session epoch together, and inspects the active window with `JdbcSessionStore.loadActiveWindowInTransaction` on that same connection **before** creating `openhusky_durable_session_queues(durable_mode = TRUE)`:
    - If an inline run currently holds the lease → reject with `SessionBusyException`.
    - If `projection.activePendingApproval().isPresent()` OR an unclosed inline `AssistantMessage(tool_calls)` exists at the active branch tail → **reject durable adoption with `DurableSessionConflictException`** until the inline approval or unfinished inline batch is resolved/cancelled first! *(Prevents stranding an inline `SUSPENDED_WAITING_APPROVAL` session whose lease was already released.)*
    - Once adopted, durable approvals map cleanly to `PendingApprovalEntry.runId() == turnId` (since `logicalRunId == turnId` throughout durable execution).
  - Once `durable_mode = TRUE` (or `quarantined = TRUE`), **all** direct inline mutating calls (`prompt`, `promptStructured`, `resumeApproval`, `cancelPendingApproval`, `compactNow`, `rewindTo`, `setModel`, `setReasoningEffort`, `setActiveProfile`, `setPermissionPolicy`, and non-durable `deliverInject` idle wakeups) check the durable guard **under the session lease lock** (`openhusky_session_leases` → `openhusky_durable_session_queues`) and reject with **`DurableSessionConflictException`**, eliminating any check-to-use race!
  - `ScheduleDispatcher` and `BackgroundSubagentManager` on a durable-enabled runtime route wakeups cleanly into `DurableTurnRuntime` (submitting a durable turn or a two-phase durable `Command.Inject`).
  - **Clean-slate activation requirement**: Because breaking pre-1.0 upgrades are permitted, stop all `< 0.8.0` writers cleanly before applying `V5` schema conversion and activating `0.8.0` durable mode.

### 3.3 Backend-Agnostic SPI & Pluggable Backends (Zero JDBC Coupling in Core)

Durable Execution in OpenHusky is **strictly SPI-driven and NOT coupled to JDBC**. `cluster/openhusky-cluster-jdbc` is simply the official default zero-extra-middleware implementation (for PostgreSQL / MySQL 8+ / H2). Because ArchUnit forbids any `java.sql.*` / `javax.sql.*` import in `core/openhusky-core`, all cross-entity atomic operations are expressed as backend-agnostic SPI contracts:

| Core SPI (`core/openhusky-core` & `core/openhusky-session`) | Backend-Agnostic Atomic Contract | JDBC Default (`openhusky-cluster-jdbc`) | Custom / Future Extensions |
|---|---|---|---|
| `TurnStore` | `submit`, `claimNextRunnable` (returns `ClaimedTurn(TurnRecord, SessionLease)`), `reclaimStaleRunning`, `yieldForShutdown`, `markTerminal`, `purgeTerminalBefore`; `nowOverride == null` delegates to backend server time | Single JDBC TX (`FOR UPDATE SKIP LOCKED` + DB `CURRENT_TIMESTAMP`) | Redis (Lua scripts + `TIME`), SQLite (`cluster-sqlite`), MongoDB (multi-doc TX), DynamoDB (`TransactWriteItems`), TiDB |
| `ToolExecutionJournal` | `recordDispatched`, `recordOrMarkUnknown`, `recordFinishedAtomic(...)` (commits tool result + optional `StatePatchEntry` + optional `ProfileChangeEntry` & handoff skips atomically), `casRetryApprovedToDispatched`, `reconcile` | Single JDBC TX calling `JdbcSessionStore.appendToLeafFencedInTransaction(Connection, ...)` | Redis Lua / MongoDB TX / DynamoDB `TransactWriteItems` / `InMemoryToolExecutionJournal` (`ReentrantLock`) |
| `ApprovalStore` | Idempotent `recordDecision(approvalId, decisionKind, ...)`, `getDecision(approvalId)` | `JdbcApprovalStore` (`openhusky_approvals`) | Redis / MongoDB / Custom Enterprise Approval Service / `InMemoryApprovalStore` |
| `SessionLeaseManager` / `RunControlPlane` / `SessionStore` / `EventStreamLog` | Already pure-Java SPIs with zero JDBC imports | `JdbcCluster` facade | `openhusky-cluster-redis` (Lua + PubSub + Streams), Kafka/RocketMQ control plane, S3/OSS event archive |

In addition, teams already operating **external durable execution engines** (Temporal, Restate, DBOS, RocketMQ, XXL-Job) can integrate at a second extension seam: invoking `DurableExecutionBridge` directly from a Temporal Activity or MQ worker while keeping OpenHusky's `AgentLoop`, `ToolRecoveryPolicy`, and `ContinuationCheckpoint` intact.

---

## 4. Authoritative Ownership, Reserved Queue Head & State Machine

### 4.1 Single Authoritative Ownership Protocol

1. **Separated Monotonic Counters**:
   - `execution_generation` (`BIGINT`): Incremented on **every** ownership acquisition (initial claim, crash recovery, approval resume, reconciliation resume, cleanup, or post-yield reclaim).
   - `recovery_attempts` (`INT`): Incremented ONLY on crash recovery or transient error retry (bounded by `max_attempts`). Healthy approvals, reconciliations, and cleanups never consume crash budget.
   - `yield_count` (`INT`): Incremented ONLY on cooperative graceful-shutdown yields (bounded by `max_yields`; overflow falls back to charging `recovery_attempts` with backoff).
2. **Canonical Lock Order & Bounded Deadlock Retry**:
   `openhusky_tenant_quotas` → `openhusky_session_leases` → `openhusky_durable_session_queues` → `openhusky_turns` → `openhusky_sessions` → `openhusky_turn_tool_executions` → `openhusky_approvals` → `openhusky_run_streams`. Transactions may skip unused rows. The tenant lock is required only for limited admissions. Claim and reclaim lock the lease row before selecting the queue head and advance the session epoch only after validating the turn.
   Transient serialization/deadlock errors (`40001`, `40P01`, MySQL `1213`/`1205`) retry up to 3 times with short jittered backoff.
3. **Atomic Lease + Turn Claim**:
   `JdbcTurnStore.claimNextRunnable(...)` acquires `openhusky_session_leases` (via `tryAcquireInTransaction` with DB clock) **in the same JDBC transaction** that claims the turn on `openhusky_durable_session_queues` + `openhusky_turns`. Unexpired active leases cause the candidate session to be skipped cleanly — zero `NULL`-heartbeat window.
4. **Immediate Fencing Epoch Advancement**:
   `release()`, `releaseAllForOwner()`, `reclaimStaleRunning()`, and `yieldForShutdown()` all transactionally increment `openhusky_session_leases.fencing_token = fencing_token + 1` (verifying `expires_at <= dbNow` for stale reclaim!). Late writes from dead/yielded/shutting-down pods fail instantaneously across `SessionStore`, `TurnStore`, `ToolExecutionJournal`, and `EventStreamLog`.
5. **Single Heartbeat Loop & Universal Ownership Predicate**:
   One heartbeat loop renews `openhusky_session_leases.expires_at` (DB time) and `openhusky_turns.lease_heartbeat_at` together. Every running-state write enforces:
   `WHERE turn_id = ? AND owner_instance_id = ? AND execution_generation = ? AND lease_fencing_token = ? AND status = 'RUNNING' AND execution_incarnation = ?`.
   Lease tokens are session-scoped. Both `ClaimedTurn.ownership()` and `TurnRecord.ownership()` carry the persisted incarnation. Reject missing or mismatched incarnations with `StaleTurnOwnershipException` under the turn lock before renewing a lease, writing a checkpoint, committing a journal entry or changing state.
   Forced close and owner-wide release can advance the epoch while the turn still says `RUNNING`. Reclaim requires an expired lease with epoch at least the recorded token and rechecks the reserved head, turn token and execution generation before advancing the epoch again. Forced release and reclaim also revoke the matching stream writer in the same transaction.
   Any rejection immediately trips `AbortCause.LEASE_LOST` and halts the worker without writing terminal state.

### 4.2 Reserved Logical Head & Strict Per-Session FIFO

`openhusky_durable_session_queues` holds one anchor row per durable `session_id`:
- `session_id PK`, `active_turn_id` (reserved logical head across ALL non-terminal states — including `RUNNING`, `SUSPENDED_*`, AND requeued `QUEUED` continuations!), `next_seq_no`, `durable_mode`, `quarantined`, `quarantine_reason`, `updated_at`.

- **Serialized Submission (`submit`)**:
  1. Authorize `Principal`, validate `turnId.length() <= 96`, payload size limits, and run optional `AdmissionInputSanitizer`.
  2. Unconditionally lock the session's `openhusky_durable_session_queues` row `FOR UPDATE` (creating it race-safely on first use after verifying/fencing `openhusky_session_leases`) — **even when quotas are unlimited!**
  3. Bind `owner_tenant_id` and `owner_principal_id` from the existing header or first submitter. Enforce the access policy against that owner on every admission, including retries. Reject if `quarantined == TRUE` (`SessionQuarantinedException`).
  4. Check `(session_id, idempotency_key)` deduplication **before** charging a queue quota slot (§4.4).
  5. Enforce per-session and per-tenant queue quotas.
  6. Allocate `seq_no = next_seq_no`, increment `next_seq_no += 1`, and insert the `QUEUED` turn (`PROCESS_INPUT_PENDING`, `execution_generation = 0`) in one transaction. Each fresh admission gets an immutable UUID in `execution_incarnation`. History and tool state patches are identified by both turn ID and incarnation even after retention and reuse of a client ID.
- **Dual-Case Head Discovery & Claim (`claimNextRunnable`)**:
  - **Case 1 (Reserved Head: `q.active_turn_id IS NOT NULL` & `!q.quarantined`)**: Eligible iff that exact `active_turn_id` turn has `status = 'QUEUED' AND next_attempt_at <= dbNow`. No successor turn may ever be claimed while `active_turn_id` is set.
  - **Case 2 (Idle Session: `q.active_turn_id IS NULL` & `!q.quarantined`)**: Select the **absolute minimum `seq_no`** among `status = 'QUEUED'` turns for `session_id` (ignoring `next_attempt_at`), and claim **ONLY if that minimum-`seq_no` turn satisfies `next_attempt_at <= dbNow`**! Delayed T1 can never be overtaken by immediately due T2.
  - Revalidate Case 1 / Case 2 under lock (`openhusky_session_leases` → `openhusky_durable_session_queues` → `openhusky_turns`), set `q.active_turn_id = turn_id`, advance `execution_generation + 1`, stamp `lease_fencing_token` & `lease_heartbeat_at = dbNow`, and commit.
- **Advancing the Head**: `q.active_turn_id` is cleared to `NULL` **ONLY** when:
  1. The active turn reaches `TERMINAL` **after** session consistency cleanup is verified, OR
  2. Direct cancellation of a **genuinely unstarted** `QUEUED` turn (`execution_generation == 0 && continuation_phase == PROCESS_INPUT_PENDING && last_committed_entry_id == null`).

Cancellation, approval resume and operator reconciliation bind the authorized turn’s immutable execution incarnation to the update under the turn lock. A mismatch returns `TURN_NOT_FOUND` and leaves the replacement untouched. A cancellation already recorded under the turn lock wins over suspension, yield, normal completion, retry and stale recovery. It schedules immediate `CANCEL_CLEANUP_PENDING`. Failed cleanup retains the reserved head. Exhaustion quarantines the session and preserves the failed head for inspection.

`awaitCompletion` binds each poll to the session and execution incarnation of the initially authorized turn. Unknown-effect reads recheck the same identity after reading journal rows and before exposing them to a caller or policy. Missing or replaced turns produce `TURN_NOT_FOUND`, including reuse in the same session.

### 4.3 Turn Lifecycle State Machine & Exhaustive `RunTerminationReason` Mapping

```text
                submit(principal, submission)
                             │
                             ▼
                       ┌───────────┐
      direct cancel    │  QUEUED   │◄──────────────────────────────────────┐
   (ONLY if unstarted) │(head/wait)│                                       │
         ┌─────────────┤           │                                       │
         │             └─────┬─────┘                                       │
         │                   │ claimNextRunnable (Case 1 / Case 2 + Lease) │
         │                   ▼                                             │
         │             ┌───────────┐                                       │
         │             │  RUNNING  │───► yield / stale reclaim /           │
         │             └──┬──┬──┬──┘     transient retry /                 │
         │                │  │  │        started-cancel cleanup /          │
         │   HITL SUSPEND │  │  │ Tool   unfinished-failure cleanup ───────┤
         │                │  │  │ UNKNOWN                                  │
         │                │  │  ▼                                          │
         │                │  │ ┌──────────────────────────┐                │
         │                │  │ │ SUSPENDED_UNKNOWN_EFFECT │                │
         │                │  │ └──────┬──────────┬────────┘                │
         │                │  │        │all       │cancel                   │
         │                │  │        │reconciled│(CANCEL_CLEANUP)         │
         │                │  │        └──────────┼────────► QUEUED ────────┤
         │                │  ▼                   │  (active_turn_id kept!) │
         │    ┌───────────┴────────────────┐     │                         │
         │    │ SUSPENDED_WAITING_APPROVAL │     │                         │
         │    └──────┬────────────┬────────┘     │                         │
         │           │resumeAppr  │cancel        │                         │
         │           └────────────┴──────────────┴─────────────────────────┘
         ▼
  ┌──────────────┐  ┌───────────┐  ┌────────┐
  │  CANCELLED   │  │ COMPLETED │  │ FAILED │  (TERMINAL: clears active_turn_id
  └──────────────┘  └───────────┘  └────────┘   ONLY after session consistency)
```

| `RunTerminationReason` | Resulting `TurnStatus` / Phase | Retryable? | Notes |
|---|---|---|---|
| `COMPLETED` / `MODEL_MAX_TOKENS` / `MAX_STEPS` / `TOKEN_BUDGET_EXHAUSTED` / `DURATION_BUDGET_EXHAUSTED` / `NO_PROGRESS` / `GUARDRAIL_BLOCKED` | `COMPLETED` / `TERMINAL` | No | Clean non-error termination; `termination_reason` preserved |
| `QUOTA_EXCEEDED` | If `retryAfter != null` & `recoveryAttempts < maxAttempts` → `QUEUED` (backoff); else cleanup → `FAILED` | Conditional | `errorCode = "QUOTA_EXCEEDED"` |
| `SUSPENDED_WAITING_APPROVAL` | `SUSPENDED_WAITING_APPROVAL` / `APPROVAL_PENDING` | N/A | Releases lease (epoch + 1); retains `active_turn_id` |
| `ABORTED` | `USER_CANCEL` → cleanup → `CANCELLED`; `COOPERATIVE_YIELD` → `QUEUED`; `LEASE_LOST` / `FORCED_SHUTDOWN` → worker exits cleanly | Conditional | Four explicit `AbortCause` values |
| `QUEUED` | N/A (follow-ups are separate durable turns) | N/A | Ordered behind `active_turn_id` |
| `ERROR` | Transient & `recoveryAttempts < maxAttempts` → `QUEUED` (backoff); Permanent or exhausted → cleanup → `FAILED` | Conditional | Classified by exception type (§7.2) |

### 4.4 Submission Idempotency Contract

`UNIQUE (session_id, idempotency_key)` (binary exact match across PostgreSQL, MySQL `VARBINARY(128)` / `utf8mb4_bin`, H2; multiple `NULL`s allowed):
- Any status (`QUEUED`, `RUNNING`, `SUSPENDED_*`, `COMPLETED`, `FAILED`, `CANCELLED`) + same canonical SHA-256 `payload_digest` → return existing `TurnRecord` (authorized first; no extra quota charged).
- Same `idempotency_key` + different `payload_digest` → throw `TurnIdempotencyConflictException` (`409`).
- Retrying after `FAILED`/`CANCELLED` requires a new `idempotency_key`; deduplication holds for `turnRetention`.

---

## 5. Exhaustive `ContinuationCheckpoint` & Recovery Protocol

### 5.1 Persisted Checkpoint State & Reserved Metadata

`openhusky_turns` persists:
- **Phase & Anchors**: `continuation_phase`, `last_committed_entry_id`, `active_assistant_entry_id`, `active_approval_id`, `unknown_tool_call_id`.
- **Step & Routing State**: `turn_index`, `total_steps`, `step_in_turn`, `active_step_in_progress`, `handoff_count`, `active_profile_id`, `effective_model_id`, `effective_provider_id`.
- **Cumulative Budgets**: `input_tokens`, `output_tokens`, `total_tokens`, `total_cost_usd`, `deadline_at` (set once on first start from `maxRunDuration`).
- **Irreversible Decisions (`checkpoint_json`)**: `guardrailDecision` (`NONE` | `ALLOW` | `BLOCK_OMITTED` | `BLOCK_REDACTED` | `BLOCK_REFUSAL`), `pendingTerminationReason`, `pendingFinalOutputText`, `pendingErrorCode`, `pendingErrorMessage`, `activeHandoffTargetProfileId` and `blockedCommandIds` (empty when absent).

Reserved `Message` metadata namespace **`openhusky.durable.*`** (rejected/stripped from caller input): `turnId`, `executionIncarnation`, `step`, `kind` (`INITIAL_USER` | `GUARDRAIL_REDACTED_USER` | `GUARDRAIL_REFUSAL` | `ASSISTANT` | `TOOL_BATCH` | `CLEANUP_TOOL_BATCH`), and `consumedCommandIds` (for two-phase `STEER`/`INJECT` idempotency).

### 5.2 Complete 11-Phase Recovery Transition Table

On every worker claim under the acquired authoritative lease:
1. **Branch Integrity Check**: Load active branch (falling back to `SessionStore.getBranch` if compacted). If `last_committed_entry_id != null` and session was deleted or branch diverged (no ancestry/compaction link): **fail closed**, set `openhusky_durable_session_queues.quarantined = TRUE`, mark turn `FAILED` (`SESSION_BRANCH_DIVERGED`).
2. **Cancel Precedence**: If `cancel_requested == true` and `continuation_phase != CANCEL_CLEANUP_PENDING`, transition directly to `CANCEL_CLEANUP_PENDING` (§5.3).
3. Otherwise dispatch on `continuation_phase`:

| `ContinuationPhase` | Authoritative Evidence Checked | Idempotent Recovery / Execution Action | Next Phase |
|---|---|---|---|
| **`PROCESS_INPUT_PENDING`** | `guardrailDecision` and entries tagged with this turn and incarnation | Reuse an existing initial user entry. On a block, commit `FINALIZATION_PENDING` with the policy, exact refusal and `GUARDRAIL_BLOCKED` before any history writes. Otherwise append the allowed input once. | `CALL_MODEL_PENDING` or `FINALIZATION_PENDING` |
| **`CALL_MODEL_PENDING`** | Entries after `last_committed_entry_id` tagged `turnId` + `active_step_in_progress` | For ordinary model steps, increment `total_steps` and `step_in_turn` only after the assistant message commits. For an output block, count the step once in the irreversible finalization checkpoint.<br>1. Recover an already committed `GUARDRAIL_REFUSAL` for this turn and incarnation as `GUARDRAIL_BLOCKED` without another model call. If tagged `ASSISTANT` entry already exists after `last_committed_entry_id`: reconcile `step_in_turn = max(step_in_turn, msgStep)`, `total_steps`, cumulative usage, and `active_step_in_progress = true` without re-calling LLM: non-empty `toolCalls` → `EXECUTE_TOOLS_PENDING` (`active_assistant_entry_id = entry.id`); empty `toolCalls` → `ROUTE_AFTER_TOOLS_PENDING` / `FINALIZATION_PENDING`.<br>2. Otherwise **re-enter enclosing step loop**: verify `step_in_turn < maxStepsPerTurn`, `maxTotalTokensPerRun`, `deadline_at`, and `QuotaPolicy.checkBeforeStep`, invoke LLM. For an output block, save `FINALIZATION_PENDING` with `BLOCK_REFUSAL`, `GUARDRAIL_BLOCKED`, usage and exact replacement text before appending the refusal. Otherwise append `AssistantMessage` (`openhusky.durable.step = step_in_turn + 1`), THEN persist `total_steps + 1`, `step_in_turn + 1`, `active_step_in_progress = true`, and next checkpoint. *(Zero double-charging on crashes during the final allowed step!)* | `EXECUTE_TOOLS_PENDING` or `FINALIZATION_PENDING` |
| **`EXECUTE_TOOLS_PENDING`** | `active_assistant_entry_id`, subsequent session entries, `projection.activePendingApproval()`, `ToolExecutionJournal` | 1. A matching committed guardrail block goes directly to `FINALIZATION_PENDING` with `GUARDRAIL_BLOCKED`. Otherwise an existing tagged `TOOL_BATCH` goes to `ROUTE_AFTER_TOOLS_PENDING`.<br>2. `activePendingApproval()` matches `turnId` (`PENDING`) → `SUSPENDED_WAITING_APPROVAL` (`APPROVAL_PENDING`), release lease.<br>3. Otherwise run **Tool Journal Batch Recovery (§6)**: flush `RECONCILED` pending state patches under lease, memoize `COMPLETED`/`FAILED`/`RECONCILED`/`SKIPPED`, handle `DISPATCHED`/`UNKNOWN` per `recovery_policy_snapshot`, execute untouched tools, commit `ToolMessage`. Do NOT charge an extra step! | `ROUTE_AFTER_TOOLS_PENDING`, `APPROVAL_PENDING`, or `UNKNOWN_EFFECT_PENDING` |
| **`APPROVAL_PENDING`** | `openhusky_approvals` + `cancel_requested` | Only claimable if cancelled (`CANCEL_CLEANUP_PENDING`) or decision persisted (`APPROVAL_DECISION_READY`); else re-park in `SUSPENDED_WAITING_APPROVAL` and release lease. | `SUSPENDED_WAITING_APPROVAL` / `APPROVAL_DECISION_READY` / `CANCEL_CLEANUP_PENDING` |
| **`APPROVAL_DECISION_READY`** | `openhusky_approvals` + `projection.activePendingApproval()` + `ToolExecutionJournal` for approved `ToolInvocationId` | 1. If `projection.activePendingApproval()` moved to a **new** `approvalId_2` (2nd tool in same batch suspended after 1st finished!) → update `active_approval_id = approvalId_2`, `SUSPENDED_WAITING_APPROVAL` (`APPROVAL_PENDING`), release lease.<br>2. **Inspect `ToolExecutionJournal` for the approved `ToolInvocationId` BEFORE any dispatch (Solving P0-3)**:<br>&nbsp;&nbsp;• `COMPLETED` / `FAILED` / `RECONCILED` → ensure `PendingApprovalEntry(RESOLVED)` (+ `ApprovalGrantEntry` if `SESSION`) idempotently, clear `active_approval_id`, transition to `EXECUTE_TOOLS_PENDING`.<br>&nbsp;&nbsp;• `DISPATCHED` or `UNKNOWN` (crashed AFTER approved tool was dispatched externally!) → apply the exact `recovery_policy_snapshot` rule from §6 (for `SUSPEND_FOR_RECONCILIATION`, mark `UNKNOWN`, ensure `RESOLVED` recorded, transition to `SUSPENDED_UNKNOWN_EFFECT` — **NEVER blindly re-dispatch an approved non-idempotent mutation!**; for `AUTO_RETRY`, re-execute with identical `ToolInvocationId`; for `FAIL_TO_MODEL`, mark `UNKNOWN` and seed error `ToolResult`).<br>&nbsp;&nbsp;• `RETRY_APPROVED` → atomically CAS `RETRY_APPROVED → DISPATCHED` (verifying `tool_name` & `effective_args_digest`), then execute through `ToolExecutionJournal`.<br>&nbsp;&nbsp;• Absent (never dispatched) → re-validate `PermissionPolicy` against persisted `DurableApprovalDecision`, append `RESOLVED` (+ grant if `SESSION`) idempotently, execute/reject tool through `ToolExecutionJournal`, then transition to `EXECUTE_TOOLS_PENDING` for remaining calls. | `EXECUTE_TOOLS_PENDING`, `APPROVAL_PENDING`, or `UNKNOWN_EFFECT_PENDING` |
| **`UNKNOWN_EFFECT_PENDING`** | `ToolExecutionJournal` rows for `(turnId, active_assistant_entry_id)` | Verify zero blocking `UNKNOWN` rows remain; if any remain, re-park in `SUSPENDED_UNKNOWN_EFFECT`; else transition to `EXECUTE_TOOLS_PENDING`. | `EXECUTE_TOOLS_PENDING` or `SUSPENDED_UNKNOWN_EFFECT` |
| **`ROUTE_AFTER_TOOLS_PENDING`** | Committed `ToolMessage` + `ToolExecutionJournal` + `endsTurnOnSuccess()` + handoff + two-phase `STEER`/`INJECT` | Commit any `IN_FLIGHT` two-phase control commands whose messages landed. Finalize a committed guardrail refusal before any further model call. Otherwise evaluate `endsTurnOnSuccess()` (all tools succeeded & no handoff → `FINALIZATION_PENDING` with `COMPLETED`); else reset `active_step_in_progress = false`, `active_assistant_entry_id = null`, advance to `CALL_MODEL_PENDING`. | `CALL_MODEL_PENDING` or `FINALIZATION_PENDING` |
| **`FINALIZATION_PENDING`** | `pendingTerminationReason`, `pendingFinalOutputText`, final `AssistantMessage` | For input and output blocks, append only missing redacted and refusal entries according to policy. An empty output replacement produces no assistant entry. `OMIT` writes neither. Skip option resolution and model calls. Commit terminal `TurnStatus`, `termination_reason`, `final_output_text`, `TERMINAL`, and clear `openhusky_durable_session_queues.active_turn_id = NULL` in ONE transaction. | `TERMINAL` |
| **`CANCEL_CLEANUP_PENDING`** | `SessionStore` active branch + `projection.activePendingApproval()` + `ToolExecutionJournal` | Execute **Idempotent Session Cleanup (§5.3)** under lease, then commit `CANCELLED` + `TERMINAL` + clear `active_turn_id = NULL`. | `TERMINAL` |
| **`FAILURE_CLEANUP_PENDING`** | Same + `pendingErrorCode`/`pendingErrorMessage` | Execute **Idempotent Session Cleanup (§5.3)** under lease, then commit `FAILED` + `TERMINAL` + clear `active_turn_id = NULL`. | `TERMINAL` |
| **`TERMINAL`** | None | No-op. | `TERMINAL` |

### 5.3 Idempotent Session Cleanup Protocol (`CANCEL_CLEANUP_PENDING` & `FAILURE_CLEANUP_PENDING`)

- **Direct unstarted cancellation**: ONLY a `QUEUED` turn with `execution_generation == 0 && continuation_phase == PROCESS_INPUT_PENDING && last_committed_entry_id == null` may transition directly to `CANCELLED` without worker cleanup.
- **All started cancellations & unfinished terminal failures** run under the authoritative lease:
  - **Step A (Close pending approval)**: If `projection.activePendingApproval()` matches `turnId` (`PENDING`), append `PendingApprovalEntry(status = CANCELLED)` (idempotent on retry).
  - **Step B (Discover & close dangling tool batch + flush pending reconciled patches)**:
    1. **Always inspect `SessionStore` active branch first** (all entries after `last_committed_entry_id` tagged `turnId`, plus `active_assistant_entry_id` if set) to discover ANY committed `AssistantMessage` with non-empty `toolCalls` lacking a subsequent tagged `TOOL_BATCH`/`CLEANUP_TOOL_BATCH` `ToolMessage`! *(Prevents dangling tool calls if a worker crashed between `AssistantMessage` commit and `active_assistant_entry_id` checkpoint.)*
    2. If an unclosed `AssistantMessage(tool_calls)` (`discoveredAssistantEntryId`) exists:
       - **Flush pending `RECONCILED` state patches atomically under lease**: For every `RECONCILED` journal row with `state_patch_applied == FALSE` and non-empty `stateDelta`, atomically commit `StatePatchEntry` + mark `state_patch_applied = TRUE` + `state_patch_entry_id` in ONE JDBC transaction (idempotent on retry).
       - **Build ordered closing `ToolMessage`**:
         - `COMPLETED` / `FAILED` / `RECONCILED` / `SKIPPED`: preserve exact results.
         - `DISPATCHED` / `UNKNOWN`: mark `UNKNOWN` if still `DISPATCHED`; emit structured error `ToolResult` with `openhusky.uncertainEffect = true` and `durableIdempotencyKey` (preserving uncertainty & audit trail; never claiming an external mutation was undone).
         - `RETRY_APPROVED`: do **NOT** execute; transition to `UNKNOWN` (preserving reconciliation audit history) and emit structured error `ToolResult` with `openhusky.uncertainEffect = true`, `durableIdempotencyKey`, noting that authorized retry was superseded by cancellation/failure.
         - Untouched calls: emit structured `ToolResult.error("Turn cancelled/failed before execution")`.
       - Append `ToolMessage` tagged `openhusky.durable.kind = "CLEANUP_TOOL_BATCH"` (idempotent on retry).
  - **Step C (Commit terminal & release head)**: Atomically commit `CANCELLED`/`FAILED`, `TERMINAL`, `completed_at = dbNow`, and clear `active_turn_id = NULL`.

---

## 6. Tool Invocation Identity, Write-Ahead Journal, Approvals & Control Plane

### 6.1 Universal `ToolInvocationId` & Fail-Closed `ToolRecoveryPolicy`

- **`ToolInvocationId(turnId, assistantMessageEntryId, toolCallId)`** → `PRIMARY KEY (turn_id, assistant_message_entry_id, tool_call_id)` and universal bounded 69-char `ToolContext.idempotencyKey()` (`"ohv1:" + sha256Hex(...)`).
- **`ToolRecoveryPolicy`** on `AgentTool` and `@Tool`:
  - `AUTO_RETRY`: default ONLY for trusted `readOnly() == true` tools (respecting `McpToolAdapter` trust flags); explicit opt-in for idempotent mutations.
  - `SUSPEND_FOR_RECONCILIATION`: **fail-closed default for ALL non-`readOnly` tools**.
  - `FAIL_TO_MODEL`: explicit opt-in for low-risk mutations authorizing model-driven inspection/recovery.
- **Write-ahead granularity**: Trusted `readOnly && AUTO_RETRY` tools skip the pre-execution `DISPATCHED` write (retaining completed-result memoization). All mutating/approval-modified tools persist `DISPATCHED` (with `recovery_policy_snapshot`, `effective_arguments_json`, `effective_args_digest`, `approval_id`) **at the innermost terminal delegate of `ToolInvocationRunner`'s `ToolInterceptor` chain** — strictly after `withArguments(...)` transforms and final permission checks.

### 6.2 Timeouts, Atomic Retries, Atomic Commits & Privileged Reconciliation

1. A timeout before dispatch blocks execution. Once write-ahead dispatch begins, a non-`AUTO_RETRY` timeout calls `ToolExecutionJournal.recordOrMarkUnknown` under the turn ownership lock. The journal inserts a missing `UNKNOWN` row with the effective arguments, digest, approval ID and recovery policy, or transitions `DISPATCHED` or `RETRY_APPROVED` to `UNKNOWN`. It preserves finalized rows. A delayed writer cannot dispatch over `UNKNOWN`. Only a persisted unknown effect can suspend the turn for operator reconciliation. `FAIL_TO_MODEL` retains the same evidence while returning an uncertain-effect error.
2. **Atomic `RETRY_APPROVED → DISPATCHED`**: Before re-running an operator-approved retry, atomically CAS `RETRY_APPROVED → DISPATCHED` (bound to current `execution_generation` + `lease_fencing_token`) and verify `tool_name` + `effective_args_digest` match.
3. **Atomic Result + `StatePatchEntry` (+ Handoff) Commit & `RunWindowState` Sync**:
   - `JdbcToolExecutionJournal.recordFinishedAtomic(...)` commits inside ONE fenced JDBC transaction: finalized journal row (`COMPLETED`/`FAILED`, versioned multimodal `result_payload_json` preserving `List<ContentBlock>`, `isError`, `stateNamespace`, null-preserving `stateDelta`, `details`, `approvalModification`, `skippedReason`) + `JdbcSessionStore.appendToLeafFencedInTransaction(...)` for `StatePatchEntry` (with `turnId`/`invocationId` provenance) + for successful `HandoffTool`, `ProfileChangeEntry` + `SKIPPED` journal rows for all remaining calls in the batch.
   - `windowState.recordExternallyCommittedEntry(entry)` and `BatchResultLedger` are updated **strictly post-commit** (rolled-back transactions leave in-memory projections untouched).
4. **Infrastructure Exception Escape**: `DurableInfrastructureException` escapes `ToolInvocationRunner`, `ToolBatchExecutor` (parallel outcome mapper + catch), and `ApprovalCheckpointRecovery` without conversion to `ToolResult.error(...)` or aborted-batch persistence.
5. **Privileged Reconciliation (`reconcileUnknownEffect`)**:
   - Enforces `TurnReconciliationPolicy` (default **deny-all**; distinct from tenant-wide `SessionAccessPolicy`).
   - Under `openhusky_durable_session_queues` → `openhusky_turns` → `openhusky_turn_tool_executions` locks (never touching `SessionStore` while unleased): appends an immutable row to `openhusky_turn_reconciliation_audit`, updates the target row (`RECONCILED` with `state_patch_applied = FALSE`, `RETRY_APPROVED`, or `FAILED`, or routes to `CANCEL_CLEANUP_PENDING`), and only transitions `SUSPENDED_UNKNOWN_EFFECT → QUEUED` (`EXECUTE_TOOLS_PENDING`) once **all** blocking `UNKNOWN`/`DISPATCHED` rows for `(turnId, active_assistant_entry_id)` are resolved. Pending `RECONCILED` state patches are applied atomically under the next worker's lease.

### 6.3 Unified Durable HITL Approvals & Two-Phase Control Plane

- **Unified `openhusky_approvals` (Shared by Inline & Durable Paths)**:
  - Explicit `decision_kind` (`APPROVED` | `REJECTED` | `CANCELLED`) strictly separates `markApprovalCancelled` from `ApprovalDecision.REJECT`.
  - **Durable `resumeApproval(Principal, turnId, approvalId, ApprovalDecision)`**: Single transaction under session queue + turn locks verifies authorization, checks idempotency on `approvalId` (identical decision → return existing `TurnRecord`; conflicting decision or `CANCELLED` → `409`), inserts full decision + modified args + actor + policy fingerprint, and transitions `SUSPENDED_WAITING_APPROVAL → QUEUED` (`APPROVAL_DECISION_READY`, retaining `active_turn_id`). `cancelTurn` locks the same `openhusky_turns` row — strictly one serialized winner.
  - **Inline recovery**: Inline `resumeApproval` / `cancelPendingApproval` persist to the same `openhusky_approvals` row (`turn_id = NULL`, `decision_kind = APPROVED|REJECTED|CANCELLED`); if an inline worker crashes after persisting `openhusky_approvals` and before appending `PendingApprovalEntry(RESOLVED|CANCELLED)`, retry/recovery reads `openhusky_approvals` for `approvalId` and applies the persisted decision idempotently instead of failing with a duplicate-claim conflict!
- **Two-Phase `RunControlPlane` (`STEER` & `INJECT`)**:
  - Follow-ups submit as new FIFO `QUEUED` turns. Cancellation is authoritative via `cancel_requested = true`. A cancellation that immediately reaches a terminal state publishes no abort.
  - Targeted `ABORT`, `STEER` and `INJECT` commands carry `target_turn_id` and `target_incarnation`. Poll, claim, stale-generation release and terminal cleanup require the exact session, turn and incarnation. Retention deletes matching commands. A late command for a purged incarnation cannot affect a replacement.
  - Durable workers claim eligible steering and injection commands as `IN_FLIGHT(execution_generation)` and mark them `COMMITTED` after persisting the resulting message with `openhusky.durable.consumedCommandIds`. Recovery checks committed history before releasing stale claims. Persist a guardrail block and the affected command IDs in `FINALIZATION_PENDING` before acknowledging commands or appending history. On ambiguous failure, reload the persisted checkpoint for this incarnation before requeueing. Recovery treats checkpointed IDs as consumed even when the policy omits history.
  - Inline drains and stale claim release consider only session-scoped commands. Inline claims use the lease fencing token. Cancellation closes in-flight abortable session injections and returns retained injections to pending.
  - Durable scheduled wakeups reserve one quota unit and persist `occurrence_at` together for the current schedule and fire count. Retry backoff only changes `next_run_at`. For `SKIP_IF_BUSY`, recover an existing reservation before checking session activity. Both lost submission acknowledgements and expired claims reuse the original prompt timestamp, idempotency key and quota reservation. Completing a fire clears the reservation for the next occurrence.

---

## 7. Multi-Pod JDBC Schema (`V5__openhusky_durable_turns.sql`) & Protocol Integration

### 7.1 SQL Schema (PostgreSQL 13+ Reference; Equivalent MySQL 8+ & Generic/H2 Scripts)

```sql
-- V5__openhusky_durable_turns.sql (PostgreSQL 13+ variant)
-- MySQL 8+: BIGINT AUTO_INCREMENT, TIMESTAMP(6), LONGTEXT, VARBINARY(128)/utf8mb4_bin for idempotency_key, non-partial indexes.
-- Generic/H2 2.3+: BIGINT GENERATED BY DEFAULT AS IDENTITY, TIMESTAMP, CLOB/TEXT, non-partial indexes.

CREATE TABLE IF NOT EXISTS openhusky_tenant_quotas (
    tenant_id         VARCHAR(255) PRIMARY KEY,
    updated_at        TIMESTAMP NOT NULL
);

-- 1. Per-Session Durable Queue Anchor (reserved logical head, FIFO seq_no, session mode, quarantine)
CREATE TABLE IF NOT EXISTS openhusky_durable_session_queues (
    session_id        VARCHAR(128) PRIMARY KEY,
    owner_tenant_id   VARCHAR(255),
    owner_principal_id VARCHAR(255),
    active_turn_id    VARCHAR(96),
    next_seq_no       BIGINT       NOT NULL DEFAULT 1,
    durable_mode      BOOLEAN      NOT NULL DEFAULT TRUE,
    quarantined       BOOLEAN      NOT NULL DEFAULT FALSE,
    quarantine_reason TEXT,
    updated_at        TIMESTAMP    NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_openhusky_durable_queues_active
    ON openhusky_durable_session_queues (quarantined, active_turn_id);

-- 2. Durable Turn Queue, Ownership & Continuation Checkpoints
CREATE TABLE IF NOT EXISTS openhusky_turns (
    turn_id                   VARCHAR(96)  PRIMARY KEY,
    execution_incarnation     VARCHAR(64)      NOT NULL,
    session_id                VARCHAR(128) NOT NULL,
    seq_no                    BIGINT       NOT NULL,
    tenant_id                 VARCHAR(128),
    principal_id              VARCHAR(128),
    idempotency_key           VARCHAR(128),
    payload_digest            VARCHAR(64)  NOT NULL,
    status                    VARCHAR(32)  NOT NULL,
    continuation_phase        VARCHAR(32)  NOT NULL,
    input_json                TEXT         NOT NULL,
    source                    VARCHAR(64)  NOT NULL DEFAULT 'USER_PROMPT',
    model_id                  VARCHAR(128),
    provider_id               VARCHAR(128),
    profile_id                VARCHAR(128),
    metadata_json             TEXT,
    checkpoint_json           TEXT,
    execution_generation      BIGINT       NOT NULL DEFAULT 0,
    recovery_attempts         INT          NOT NULL DEFAULT 0,
    max_attempts              INT          NOT NULL DEFAULT 3,
    yield_count               INT          NOT NULL DEFAULT 0,
    max_yields                INT          NOT NULL DEFAULT 5,
    turn_index                INT          NOT NULL DEFAULT 1,
    total_steps               INT          NOT NULL DEFAULT 0,
    step_in_turn              INT          NOT NULL DEFAULT 0,
    active_step_in_progress   BOOLEAN      NOT NULL DEFAULT FALSE,
    handoff_count             INT          NOT NULL DEFAULT 0,
    active_profile_id         VARCHAR(128),
    last_committed_entry_id   VARCHAR(128),
    active_assistant_entry_id VARCHAR(128),
    active_approval_id        VARCHAR(128),
    unknown_tool_call_id      VARCHAR(128),
    input_tokens              BIGINT       NOT NULL DEFAULT 0,
    output_tokens             BIGINT       NOT NULL DEFAULT 0,
    total_tokens              BIGINT       NOT NULL DEFAULT 0,
    total_cost_usd            DOUBLE PRECISION NOT NULL DEFAULT 0,
    deadline_at               TIMESTAMP,
    owner_instance_id         VARCHAR(128),
    lease_fencing_token       BIGINT       NOT NULL DEFAULT 0,
    lease_heartbeat_at        TIMESTAMP,
    next_attempt_at           TIMESTAMP    NOT NULL,
    cancel_requested          BOOLEAN      NOT NULL DEFAULT FALSE,
    cancel_reason             TEXT,
    termination_reason        VARCHAR(64),
    final_output_text         TEXT,
    error_code                VARCHAR(64),
    error_message             TEXT,
    created_at                TIMESTAMP    NOT NULL,
    updated_at                TIMESTAMP    NOT NULL,
    started_at                TIMESTAMP,
    completed_at              TIMESTAMP,
    CONSTRAINT uq_openhusky_turns_session_seq UNIQUE (session_id, seq_no),
    CONSTRAINT uq_openhusky_turns_idem UNIQUE (session_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_openhusky_turns_queued_due
    ON openhusky_turns (next_attempt_at, session_id, seq_no)
    WHERE status = 'QUEUED';

CREATE INDEX IF NOT EXISTS idx_openhusky_turns_session_status_seq
    ON openhusky_turns (session_id, status, seq_no);

CREATE INDEX IF NOT EXISTS idx_openhusky_turns_running_hb
    ON openhusky_turns (lease_heartbeat_at)
    WHERE status = 'RUNNING';

CREATE INDEX IF NOT EXISTS idx_openhusky_turns_tenant_status
    ON openhusky_turns (tenant_id, status);

CREATE INDEX IF NOT EXISTS idx_openhusky_turns_terminal_cleanup
    ON openhusky_turns (completed_at)
    WHERE status IN ('COMPLETED', 'FAILED', 'CANCELLED');

-- 3. Per-Tool Write-Ahead Execution Journal
CREATE TABLE IF NOT EXISTS openhusky_turn_tool_executions (
    turn_id                    VARCHAR(96)  NOT NULL,
    assistant_message_entry_id VARCHAR(128) NOT NULL,
    tool_call_id               VARCHAR(128) NOT NULL,
    step_index                 INT          NOT NULL,
    tool_name                  VARCHAR(128) NOT NULL,
    approval_id                VARCHAR(128),
    effective_arguments_json   TEXT,
    effective_args_digest      VARCHAR(64)  NOT NULL,
    durable_idempotency_key    VARCHAR(128) NOT NULL,
    recovery_policy_snapshot   VARCHAR(32)  NOT NULL,
    status                     VARCHAR(32)  NOT NULL,
    execution_generation       BIGINT       NOT NULL,
    lease_fencing_token        BIGINT       NOT NULL,
    state_patch_entry_id       VARCHAR(128),
    state_patch_applied        BOOLEAN      NOT NULL DEFAULT FALSE,
    result_payload_json        TEXT,
    created_at                 TIMESTAMP    NOT NULL,
    updated_at                 TIMESTAMP    NOT NULL,
    PRIMARY KEY (turn_id, assistant_message_entry_id, tool_call_id)
);

-- 4. Unified Durable HITL Approval Decisions (supersedes bare openhusky_approval_claims)
CREATE TABLE IF NOT EXISTS openhusky_approvals (
    approval_id             VARCHAR(128) PRIMARY KEY,
    session_id              VARCHAR(128) NOT NULL,
    turn_id                 VARCHAR(96),
    decision_kind           VARCHAR(16)  NOT NULL, -- 'APPROVED' | 'REJECTED' | 'CANCELLED'
    reason                  TEXT,
    modified_arguments_json TEXT,
    grant_scope             VARCHAR(32)  NOT NULL DEFAULT 'ONCE',
    actor_principal_id      VARCHAR(128) NOT NULL,
    policy_fingerprint      VARCHAR(128),
    applied_entry_id        VARCHAR(128),
    decided_at              TIMESTAMP    NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_openhusky_approvals_turn
    ON openhusky_approvals (turn_id, approval_id);

-- 5. Immutable Reconciliation Audit Log
CREATE TABLE IF NOT EXISTS openhusky_turn_reconciliation_audit (
    audit_id                   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    turn_id                    VARCHAR(96)  NOT NULL,
    assistant_message_entry_id VARCHAR(128) NOT NULL,
    tool_call_id               VARCHAR(128) NOT NULL,
    resolution_type            VARCHAR(32)  NOT NULL,
    operator_principal_id      VARCHAR(128) NOT NULL,
    audit_reason               TEXT         NOT NULL,
    created_at                 TIMESTAMP    NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_openhusky_turn_recon_audit_turn
    ON openhusky_turn_reconciliation_audit (turn_id, created_at);

-- 6. Single-Sequence V5 Upgrades to V2 Tables (V2__openhusky_cluster.sql remains untouched so fresh V1->V5 runs never add duplicate columns;
--    JdbcClusterSchema.initAll() creates the full V1-V5 target schema idempotently for schemaAutoInit=true dev/test setups)
DROP TABLE IF EXISTS openhusky_approval_claims;

ALTER TABLE openhusky_schedules ADD COLUMN occurrence_at TIMESTAMP;

ALTER TABLE openhusky_control_commands ADD COLUMN target_turn_id     VARCHAR(96);
ALTER TABLE openhusky_control_commands ADD COLUMN target_incarnation VARCHAR(64);
ALTER TABLE openhusky_control_commands ADD COLUMN claim_state        VARCHAR(16) NOT NULL DEFAULT 'PENDING';
ALTER TABLE openhusky_control_commands ADD COLUMN claimed_generation BIGINT;
UPDATE openhusky_control_commands SET claim_state = 'COMMITTED' WHERE claimed_at IS NOT NULL;

ALTER TABLE openhusky_run_streams      ADD COLUMN incarnation        VARCHAR(64);
ALTER TABLE openhusky_run_streams      ADD COLUMN writer_generation  BIGINT      NOT NULL DEFAULT 0;
ALTER TABLE openhusky_run_streams      ADD COLUMN open_spans_json    TEXT;

CREATE INDEX IF NOT EXISTS idx_openhusky_ctrl_turn_state
    ON openhusky_control_commands (session_id, target_turn_id, claim_state, seq_no);

CREATE INDEX IF NOT EXISTS idx_oh_run_streams_stale
    ON openhusky_run_streams (is_terminal, updated_at);
```

### 7.2 Failure Classification, Retention, AG-UI Logical Streams & Spring Boot

- **Transient vs Permanent**: Transient errors (`TransientLlmException`, `RateLimitException`, transient `SQLException`, crash/lease expiry) requeue with jittered exponential backoff up to `max_attempts` (retaining `active_turn_id`). Permanent errors route through `FAILURE_CLEANUP_PENDING` (or direct `FAILED` if unstarted; `quarantined = TRUE` on branch divergence). `QuotaPolicy` combined with durable turns MUST use a TTL-expiring / crash-aware quota backend.
- **Safe Retention**: `purgeTerminalBefore(cutoff)` deletes ONLY `COMPLETED`/`FAILED`/`CANCELLED` turns older than `cutoff` (cascading journal, approvals, audit rows) and never touches queued, active, suspended, or quarantined sessions.
- **Native Logical AG-UI Streams (`protocols/openhusky-agui`)**:
  - `POST /turns` → `202 Accepted` with sanitized `TurnView` (or `Accept: text/event-stream` to submit + tail immediately).
  - Public submissions accept `USER_PROMPT` (default), `EXTERNAL`, `FOLLOW_UP` and `AG_UI`. Internal producers submit through the core API. Other sources and caller metadata keys starting with `openhusky.` return HTTP 400. Turn, per-session and per-tenant queue quotas all return HTTP 429.
  - `GET /turns/{turnId}` returns a sanitized `TurnView`. Both `GET /turns/{turnId}/events` and `GET /turns/{turnId}/stream` support resumable SSE with `Last-Event-ID`.
  - These routes and `GET /runs/{runId}/stream` resolve ownership from persisted turn and stream bindings before streaming. A supplied `threadId` must agree. Restricted policies require a matching persisted principal or session header, including before the first worker starts. Missing runs without a thread hint return 404. Conflicting bindings and unowned streams return 403. Custom logs must provide `streamMetadata` for restricted inline replay.
  - `/steer`, `/follow-up`, `/abort` and `/threads/{threadId}/status` check the local run, durable session owner, active turn and session header under the configured policy. Any conflicting owner denies access. Missing callers are anonymous.
  - `DurableErrorSanitizer` redacts tool exceptions and nested error details in maps, collections and arrays up to depth 16, replacing deeper values with `[REDACTED]` before journal, session and event persistence. HTTP responses, `TurnView` and `RUN_ERROR` also sanitize execution errors. `DurableInfrastructureException` returns HTTP 503 with the public message `Durable persistence infrastructure error`.
  - `POST /turns/{turnId}/cancel` & `POST /turns/{turnId}/reconcile` (operator-authorized).
  - `DurableAgUiStreamBridge` + upgraded `AgUiEventMapper` / `JdbcEventStreamLog` (`openhusky_run_streams`):
    - Single logical `RUN_STARTED` (suppressed on subsequent recovery attempts);
    - **Suppress attempt-level `RUN_FINISHED` / `RUN_ERROR` on suspension, yield, and retry** (so `AgUiRunStreamTailer` does NOT exit prematurely on `RunFinished`!), emitting `RUN_FINISHED` / `RUN_ERROR` and calling `markTerminal` ONLY on `TurnStatus.isTerminal()`;
    - `EventStreamLog.streamMetadata(runId)` exposes session, incarnation, writer generation, terminal flag, last sequence and update time. Registration and writer claims reject a different durable incarnation. When registration or a claim encounters a different durable incarnation, read the conflicting binding and verify the incoming incarnation against the authoritative turn store. Retire only the observed obsolete incarnation, even across sessions. If concurrent cleanup removed the conflicting stream before the metadata read, retry the binding after confirming the incoming incarnation is still current. Registration and writer claims allow four attempts in total. The new stream starts at sequence 1. Terminal repair checks authority before registration and again on every exit, including interrupted repairs. If retention won, `purgeIfIncarnationMatches` atomically deletes only the retired stream and its frames. Fenced writes cannot recreate missing streams.
    - JDBC retention locks the matching stream rows before deleting frames, then deletes only those locked rows. A missing row is left alone. Cleanup accepts legacy rows with a null incarnation and preserves rows with a different non-null incarnation. Before inserting new stream metadata, clear any orphan frames for that ID in the same transaction. Replay joins frames to their stream and enforces `trimmed_through_seq < seq_id <= last_seq`.
    - Capture the authorized session and incarnation once for each subscription. Replay, live delivery, overflow recovery and final catch-up use that identity even when the same turn ID is reused. Close the subscription when the binding disappears or changes. Writer generation may advance during the subscription.
    - Inline registration rejects any retained stream with a durable incarnation or positive writer generation under the stream lock before agent execution, even for the same session. Every append and terminal write validates the expected session under the stream lock, including frames with no thread ID.
    - `revokeWriter(runId, generation, incarnation)` fences the claimed writer without erasing open spans. Each `appendFenced(runId, generation, incarnation, event, spans)` commits one frame with the span state immediately after that frame. Stale-stream purge excludes every non-terminal durable turn.
    - The stream row stores `openTextMessageId`, `openReasoningId`, `openToolCallIds`, `openStepIndex` and `reasoningEnvelopeOnly` in `open_spans_json`. The last flag distinguishes an outer reasoning span from an open nested message. Older snapshots default it to false. No additional schema migration is required.
    - On exit, suspension, yield, retry, forced shutdown and lease loss, revoke only the departing incarnation and generation. A new attempt closes abandoned spans before continuing. Recovery emits `openhusky:turn_recovered`.
    - Terminal callbacks, stream attachment and idle liveness checks repair a committed terminal turn whose stream is still open. Fence the old writer, restore the exact span snapshot, close remaining spans, append any missing `RUN_ERROR` (failure) and `RUN_FINISHED`, then mark terminal. The last persisted frame determines where to resume after interruption.
    - Scope `AgUiEventMapper.closedToolCalls` deduplication by `(stepIndex, toolCallId)` so repeated `call_0` across steps never collides;
    - Turn-aware `AgUiRunStreamTailer` liveness across `QUEUED`/backoff/suspension gaps + stale abandoned-stream reaping via `(is_terminal, updated_at)`.
- **Spring Boot (`openhusky.durable.*`) & OTel**:
  - `openhusky.durable.enabled=false` (opt-in), `worker-enabled` (set `false` on API-only ingress pods), `max-concurrent-turns`, `poll-interval`, `heartbeat-interval`, `default-max-attempts`, `default-max-yields` (takes precedence over the existing `max-yields` alias), `base-retry-backoff`, `max-retry-backoff`, `max-queued-per-session`, `max-queued-per-tenant`, `turn-retention`, `reaper-interval`, `cleanup-interval`.
  - `TurnStore.queryMetrics(now)` returns counts of turns suspended for unknown effects and approval, active cleanup backlog, and age in milliseconds of the oldest suspension of either kind. While suspended, `next_attempt_at` records the suspension start so partial reconciliation cannot reset its age. Resume replaces it with the next due time. Pass null for backend time.
  - Spring creates the stream observer with `DurableAgUiStreamBridge.create(eventStreamLog, turnStore, emitInitialStateSnapshot)`. The runtime-attached bridge uses the same authoritative store. Ignore callbacks for missing or superseded admissions before registering streams or writing frames.
  - Spring supplies the shared store to `OpenHuskyOtel.durableTurnObserver(openTelemetry, config, turnStore)`. Each collection calls `queryMetrics(null)` once for four asynchronous gauges under `openhusky.durable.turns.` — `unknown_effects.active`, `approvals.suspended`, `cleanup_backlog` and `oldest_suspension_age_ms`. These values cover the same shared store on each pod. Avoid summing them across replicas. Close the observer to unregister the callback. The previous factory without a store retains only its local unknown-effect count.
  - Submitted, completed, failed, cancelled, recovered, yielded, stale writer, queue age, claim contention and cleanup metrics also exclude turn and session IDs.

---

Durable subagent creation stores `details.durableTurnId` before submission. Each follow-up atomically replaces the binding with a new UUID when the task resumes. The same UUID scopes submission idempotency across pods. Observers ignore unbound or mismatched turns, including matching task metadata from another turn in the same child session. Cancellation and orphan recovery use the persisted ID.

### 7.3 Installation and rollback

Custom `TurnStore` implementations must satisfy these requirements before enabling workers.

- Implement the five-argument `submit(principal, accessPolicy, submission, quotas, nowOverride)`. Authorize against the persisted session owner before deduplication, admission or quota checks. The four-argument overload defaults to `PRINCIPAL_ISOLATED`. Callers needing shared admission must explicitly pass `SessionAccessPolicy.UNRESTRICTED`.
- Implement `findActiveTurn` over the reserved head and queued turns, including delayed and suspended work. `hasActiveTurn` may delegate to it. Implement `getSessionOwner` from persisted admission data even before header creation.
- Persist a fresh `executionIncarnation` on each new admission. Return it unchanged across deduplication, retries, yields and recovery. Include it in message provenance, journal recovery, control targets and stream writes. Implement the incarnation-bound `requestCancel` and `recordApprovalAndResume` overloads and return deleted identities from `purgeTerminalTurns`. The count-only `purgeTerminalBefore` delegates to it. JDBC deletes matching events and stream rows even if the stream never received its terminal callback. Runtime retention sends `onTurnPurged` after commit so decoupled logs can call `purgeIfIncarnationMatches` for the exact deleted instance. Its default delegates to the existing atomic `purgeIncarnation` operation.
- Implement `queryMetrics(now)` using the shared backend and its clock when `now` is null. Report suspended approval and unknown-effect counts, cleanup backlog and oldest suspension age. The empty default provides no operational visibility.

Custom `EventStreamLog` implementations must populate `SequencedEvent.identity()` from the same snapshot as each live or replayed frame. The two-argument constructor remains available for direct and synthetic events. Bound subscribers reject unstamped frames. No schema or SSE payload changes are required. Custom logs must atomically validate the session for inline writes and the exact incarnation and claimed generation for durable append, terminalization and revocation. Only claims advance writer ownership. Custom `RunControlPlane` implementations must implement the incarnation-aware claim, abort poll, stale release and cancellation overloads. Custom schedule stores must expose `reservedDurableWakeup` for the claimed occurrence and implement `reserveDurableWakeup` atomically with quota accounting.

Custom journals must implement `recordOrMarkUnknown` and the incarnation-bound `reconcile` overload. Rebuild custom adapters with the updated SPIs. This change reuses the V5 columns and needs no additional migration. Custom background task stores must persist replacement details atomically with `markResumedRunning` and check the expected durable turn under the same lock as `markTerminalIfRunningAndBound` and `markSuspendedIfRunningAndBound`. Drain existing durable child tasks before switching versions because old running records may lack the binding.

Use one fresh V1–V5 sequence for the selected dialect or idempotent schema initialization for development. V5 includes the ownership, incarnation and tenant-lock columns and tables. Stop writers and back up the database before upgrading from V4. An earlier development V5 is incompatible with this clean schema. Restore its pre-V5 snapshot before applying this revision. For rollback, stop workers, restore the matching database backup and redeploy the corresponding binaries together.

The JDBC turn store derives a fenced session store if omitted. The journal defaults to the turn store's session store. Explicit lease managers must share the turn store's data source, cluster prefix and dialect. Explicit session stores must share the data source, session table prefix and dialect. Lease release and reclaim tolerate absent optional AG-UI tables through a transaction savepoint. A nonempty tool delta and its patch ID commit together. A failed append rolls back the journal update.

## 8. Security, Authorization & Data Hygiene

1. **Explicit `Principal` Everywhere**: `submit`, `getTurn`, `listTurns`, `cancelTurn`, `steerTurn`, `injectTurn`, `resumeApproval`, `reconcileUnknownEffect` all take an explicit `Principal` and enforce `SessionAccessPolicy`.
2. **Privileged `TurnReconciliationPolicy`**: Default **deny-all**; requires explicit operator role/principal authorization and writes an immutable `openhusky_turn_reconciliation_audit` row.
3. **Admission Hygiene**: Validate `maxInputBytes`, `maxMetadataBytes`, `turnId.length() <= 96`; reject/strip reserved `openhusky.durable.*` keys; invoke optional synchronous `AdmissionInputSanitizer` before persisting `input_json`; sanitize exception messages before persisting `error_message`; expose only sanitized `TurnView` over HTTP.
4. **Zero-Secret Rehydration**: Worker pods dynamically resolve BYOK `LlmClient`, dynamic `ToolProvider`s, and `PermissionPolicy` via unified `RunOptionsResolver`.

---

## 9. Incremental Implementation & Verification Plan

### Step 1 — Clean Core/JDBC Foundation & Ownership Invariants (Zero `AgentLoop` Coupling Yet)
- `core/openhusky-session`: add optional `turnId`/`invocationId` provenance to `StatePatchEntry`.
- `cluster/openhusky-session-jdbc`: `JdbcSessionStore.appendToLeafFencedInTransaction(Connection, ...)`.
- `cluster/openhusky-cluster-jdbc`: upgrade `JdbcSessionLeaseManager` (DB-clock default, epoch-advancing `release()`, caller-managed TX seam), two-phase `JdbcRunControlPlane`, unified `openhusky_approvals`, `V5__openhusky_durable_turns.sql` (`postgresql`, `mysql`, `generic`), `JdbcTurnStore`, `JdbcToolExecutionJournal`, `JdbcCluster` wiring, and retention cleanup.
- **Concurrent H2 Verification**: reversed-commit-order FIFO, dual-case `claimNextRunnable` (requeued head + delayed T1 not overtaken by T2), immediate epoch advance on release/yield/reclaim, lease-serialized mixed-mode guard, and two-phase `STEER`/`INJECT` recovery.

### Step 2 — Continuation Engine & Tool Journal Inside `openhusky-core`
- `dev.openhusky.core.durable` + unified `RunOptionsResolver` + universal bounded `ToolContext.idempotencyKey()` + `AgentTool.recoveryPolicy()` / `@Tool` + `AbortCause` + `DurableExecutionBridge`.
- 11-phase `ContinuationCheckpoint` recovery, innermost `ToolInterceptor` write-ahead dispatch hook, atomic journal + `StatePatchEntry` + `HandoffTool` commit + post-commit `RunWindowState` sync, `DurableInfrastructureException` escape across all 3 paths, and idempotent `CANCEL_CLEANUP_PENDING` / `FAILURE_CLEANUP_PENDING`.
- **Fault-Injection Verification at Every Write Boundary**: W0–W4, multi-step `call_0` collision (including inline pre-allocated `assistantMessageEntryId` with `EagerToolDispatcher`), inline suspended-approval durable adoption rejection, guardrail redacted/omitted history, `endsTurnOnSuccess()`, handoff mid-batch, chained second approval, approval-vs-cancel race, **crash after approved mutating tool reaches `DISPATCHED` inside `APPROVAL_DECISION_READY`**, tool timeout on mutating tool, crash after `AssistantMessage(tool_calls)` before `active_assistant_entry_id` checkpoint followed by cancel, crash on final allowed model step without double-charging `maxStepsPerTurn`, partial multi-unknown reconciliation (`stateDelta` + `RETRY_APPROVED`) followed by cancel, mid-turn compaction, and budget/deadline preservation.

### Step 3 — AG-UI Logical Streams, Spring Boot Starter, OTel & Ecosystem Synergy
- Native logical-stream `DurableAgUiStreamBridge` + `AgUiEventMapper` span closure + generation-fenced `JdbcEventStreamLog` + `/turns` endpoints.
- `OpenHuskyDurableAutoConfiguration` (`openhusky.durable.*`) + `openhusky-otel` spans & low-cardinality metrics.
- Optional `DurableTurnRuntime` backing for `BackgroundSubagentManager` and `ScheduleDispatcher`.
