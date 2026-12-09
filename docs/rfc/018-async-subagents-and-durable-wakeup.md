# RFC-018: Non-Destructive Step-Boundary `Inject`, Unified Async Subagents & Durable Scheduled Wakeup

- **Status**: Proposed → Implementing
- **Target Version**: `0.6.0` (developing on `0.5.2-SNAPSHOT`)
- **Affected Modules**: `core/openhusky-core`, `cluster/openhusky-cluster-jdbc`, `protocols/openhusky-agui`, `integrations/openhusky-spring-boot-starter`
- **Hard Invariants**: Zero Spring / Zero Reactor / Zero Netty / Zero JDBC in `core/openhusky-core` (JDK 17 compilation baseline, automatic JDK 21+ Virtual Threads via `HuskyExecutors`, `ReentrantLock` only, 100% ArchUnit clean).

---

## 1. Motivation & Industry Alignment

Production interactive and long-running agents require two capabilities that OpenHusky (`0.5.1`) currently lacks:

1. **Asynchronous Background Subagents** that outlive a single parent turn without blocking tool threads, while allowing the parent agent to perceive completions **immediately at the next LLM step** if still working, or **wake up automatically** if idle.
2. **Durable Scheduled Wakeup (Timers & Bounded Recurring Schedules)** that let long-running tasks sleep across minutes, hours, or pod restarts without holding virtual threads or wasting LLM polling turns.

Benchmarking across **Codex (`codex-rs`)**, **Claude Code**, **DeepSeek Harness (`dsh`)**, **`pi` (`pi-mono`)**, **AgentScope Java 2.x (`agentscope-harness` / `agentscope-durable`)**, **OpenClaw**, **Google ADK**, **Cloudflare Agents**, and **Temporal/Restate** yields four decisive architectural principles:

1. **Separate Non-Destructive Step-Boundary `Inject` from Destructive `Steer` and Turn-End `FollowUp`**:
   - OpenHusky's existing `Command.Steer` intentionally interrupts/skips remaining tools in the current batch (`ToolBatchExecutor.trySkipBatchOnEarlySteering` & `executeSequentialCalls`), which is right for human emergency redirection but **wrong** for background subagent completions or scheduled reminders.
   - OpenHusky's existing `Command.FollowUp` waits until the entire multi-step turn completes, which is too late when the parent is on step 3 of a 15-step workflow.
   - Adding **`Command.Inject`** to the existing `RunControlPlane` (zero new parallel transport channel, zero DDL changes to `openhusky_control_commands`) enables **non-destructive step-boundary delivery**: the current step's tools finish cleanly and commit `ToolMessage`, then `Command.Inject` is drained right before the next LLM step—matching Codex (`pending_input`), Claude Code (`<task-notification>`), `dsh` (`inject`), and AgentScope (`PreReasoningEvent`).
2. **Unify Sync + Async into ONE `SubagentTool` (AgentScope-Style `wait_seconds`)**:
   - Replacing synchronous `SubagentTool` with async-only (`spawn` + `wait`) regresses 5 core OpenHusky strengths: ToC single-turn latency, `EagerToolDispatcher` mid-stream fan-out, `promptStructured` / `A2aTaskRunner` single-turn semantics, `openhusky-otel` nested spans, and `openhusky-eval` deterministic offline replay.
   - Exposing two separate sync and async tools bloats tool schemas and confuses models.
   - Therefore we upgrade `SubagentTool` into **one unified tool**: pure synchronous by default (100% backward compatible); when a `BackgroundSubagentManager` is attached, it smoothly adds AgentScope-style `wait_seconds` (`0` = immediate background async; `> 0` = sync wait up to N seconds with **seamless transition to background on timeout** instead of failing), paired with lightweight control tools (`send_subagent`, `list_subagents`, `get_subagent_result`, `stop_subagent`).
3. **Unify Idle Wakeup with Strict HITL / Tail-Handoff Safety**:
   - Both background subagent completions and fired schedules deliver through **one** path: `Command.Inject` + `wakeIfIdle`.
   - Crucially, `wakeIfIdle` MUST inspect `SessionStore.loadHead(sessionId)` and **never wake a session suspended on `ApprovalMode.SUSPEND`** (preventing `PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE` from silently cancelling a user's pending HITL approval). Instead, `Command.Inject` remains durably queued and is automatically drained once `resumeApproval(...)` commits the approved tool batch.
4. **Pure-JDK Durable Scheduling with Anti-Runaway Guardrails**:
   - Zero third-party scheduler dependencies (no Quartz, no Spring `CronExpression` in core).
   - Pure-JDK `CronExpression` (5-field cron + IANA `ZoneId`), `TimerCondition` early cancellation (cancel a waiting timer automatically when a target background subagent or any notification arrives first), random jitter on recurring jobs, missed-tick coalescing (single-flight: never catch-up storm after an outage), hard `maxFires` + `expiresAt` TTL caps, and Cloudflare-style crash-loop exponential backoff → `DEAD_LETTER`.

---

## 2. Detailed Architecture

```text
  ┌─────────────────────────────────┐     ┌──────────────────────────────────┐
  │ Unified SubagentTool            │     │ ScheduleToolkit                  │
  │  - default: sync (100% compat)  │     │  - schedule_wakeup (delay / at)  │
  │  - wait_seconds=0: async        │     │  - schedule_recurring (bounded)  │
  │  - wait_seconds>0: sync→async   │     │  - manage_schedules (list/cancel)│
  │ + SubagentControlToolkit        │     │ + TimeContextInterceptor (opt-in)│
  └────────────────┬────────────────┘     └────────────────┬─────────────────┘
                   │                                       │
                   ▼                                       ▼
  ┌─────────────────────────────┐         ┌──────────────────────────────────┐
  │ BackgroundSubagentManager   │         │ ScheduleDispatcher               │
  │  - BackgroundTaskStore SPI  │         │  - ScheduleStore SPI             │
  │  - concurrency/depth caps   │         │  - Pure-JDK CronExpression       │
  │  - orphan lease reaper      │         │  - SKIP LOCKED multi-pod claim   │
  │  - collect debounce window  │         │  - TimerCondition early-cancel   │
  └────────────────┬────────────┘         └────────────────┬─────────────────┘
                   │                                       │
                   └───────────────┬───────────────────────┘
                                   ▼
  ┌──────────────────────────────────────────────────────────────────────────┐
  │  RunControlPlane.Command.Inject  +  AgentRuntime.injectAndWakeIfIdle()   │
  │  (Same openhusky_control_commands table, command_type='INJECT', 0 DDL!)  │
  │                                                                          │
  │  Parent BUSY      ──► AgentLoop step boundary (after ToolMessage commit) │
  │  Parent IDLE      ──► Lease acquire + WakeupRunOptionsResolver + new Turn│
  │  Parent SUSPENDED ──► Stay durably queued until resumeApproval() drains  │
  │  Parent ABORTED   ──► Respect discardOnAbort flag                        │
  └──────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Component Specifications

### 3.1 `RunControlPlane.Command.Inject` & `AgentLoop` Step-Boundary Convergence

#### `RunControlPlane` SPI (`core/openhusky-core/dev.openhusky.core.cluster`)
- Extend `sealed interface Command` to permit `Command.Inject`:
  ```java
  record Inject(
          String commandId,
          String sessionId,
          String text,
          String source,
          Map<String, Object> metadata,
          boolean discardOnAbort,
          String actorId,
          Instant createdAt
  ) implements Command
  ```
- Add methods to `RunControlPlane` (with safe defaults where helpful, implemented fully in `InMemoryRunControlPlane` and `JdbcRunControlPlane`):
  - `List<Command.Inject> drainInject(String sessionId)` — atomically claims and returns all pending `Command.Inject` items for `sessionId` in FIFO order.
  - `void discardAbortableInjects(String sessionId)` — atomically claims/discards only `Command.Inject` items where `discardOnAbort == true`, preserving durable notifications (e.g., completed background subagent reports with `discardOnAbort == false`).
- `JdbcRunControlPlane`:
  - Uses existing `openhusky_control_commands` table with `command_type = 'INJECT'`.
  - Encodes `{text, source, metadata, discardOnAbort}` into `payload_json`. Zero schema migration needed for `openhusky_control_commands`!

#### `AgentLoop` & `ConcurrentRunAdmission` Safety Rules
1. **Zero interference with `ToolBatchExecutor` / `EagerToolDispatcher`**:
   - Neither `EagerToolDispatcher` nor `ToolBatchExecutor` ever calls `drainInject`. In-flight and queued tool calls in the current step execute completely undisturbed.
2. **Tool-batch step boundary (`AgentLoop.commitToolBatchOutcome`)**:
   - Order of checks after `appendMessage(ToolMessage)` + `pollAbort`:
     1. `batchOutcome.steeringText() != null` → handle destructive `SteeringApplied` (unchanged).
     2. `shouldEndTurnAfterBatch(...)` → if `endsTurnOnSuccess()` triggers `END_TURN`, close the turn cleanly first (any queued `Inject` is then picked up as the next turn in `drainFollowUpTurns`).
     3. Guard against impending stop (`!drainRequested`, `!budgetExhausted`, `stepInTurn < maxStepsPerTurn`, and `state.structuredTask == null`). If safe to continue, drain `Command.Inject` via `ControlPlaneBridge.drainInjectMerged()`:
        - Emit `AgentEvent.ContextInjected(sessionId, runId, source, preview, count, now)`.
        - Append `Message.UserMessage.of(mergedText, mergedMetadata)` (with `openhusky.injected = true`, `openhusky.injectSource = ...`, `openhusky.injectCount = ...`).
        - Return `BatchCommitDecision.CONTINUE` so the next LLM step immediately sees the injected context.
3. **No-tool-calls branch (`AgentLoop.handleNoToolCallsBranch`)**:
   - After `lateSteering` check, if `state.structuredTask == null` and `!drainRequested`, check `drainInjectMerged()`. If non-null, emit `ContextInjected`, append `UserMessage` with metadata, and return `NoToolCallsDecision.CONTINUE` (staying in the same turn without releasing the lease).
4. **Tail handoff evaporation prevention (`ConcurrentRunAdmission.runWithTailFollowUpHandoff` & `AgentLoop.drainFollowUpTurns`)**:
   - When `pollNextFollowUp` returns empty, also poll `drainInjectMerged()` as a fallback turn message so an `Inject` published right before `lease.close()` never strands an IDLE session.
5. **Abort cleanup (`ControlPlaneBridge.clearQueuedCommandsOnAbort`)**:
   - Calls `controlPlane.discardAbortableInjects(sessionId)` instead of blindly deleting durable `SUBAGENT` results.

#### Unified `WakeupRunOptionsResolver` & `AgentRuntime.deliverInject(...)`
- New functional SPI in `dev.openhusky.core.runtime`:
  ```java
  @FunctionalInterface
  public interface WakeupRunOptionsResolver {
      RunOptions resolve(WakeupContext context);
      record WakeupContext(String sessionId, Principal principal, String source, Map<String, Object> metadata) {}
  }
  ```
- **Zero-secret guarantee**: Neither `BackgroundTaskStore` nor `ScheduleStore` ever persists API keys or `LlmClient` instances. When an IDLE session wakes on any pod, `AgentRuntime` resolves `RunOptions` via `WakeupRunOptionsResolver` (or falls back to runtime defaults / `ModelBindingResolver`), mirroring RFC-014's zero-secret HITL resume.
- **`AgentRuntime.deliverInject(String sessionId, Principal principal, Command.Inject inject, boolean wakeOnIdle)`**:
  1. `controlPlane.publish(inject)` (durable write + fast nudge to any active pod holding the lease).
  2. If `!wakeOnIdle || isShuttingDown()` → return.
  3. If `leaseManager.isLeased(sessionId)` → return (active pod will drain at next step boundary or tail handoff).
  4. **HITL Suspend Guard**: inspect `sessionStore.loadHead(sessionId)`; if `activePendingApproval().isPresent()` → return without waking (queued durably until `resumeApproval`).
  5. Submit virtual-thread task to `toolExecutor`: acquire lease → drain pending `Inject` (if empty because another pod beat us, release lease and exit cleanly) → open `AgentSession` → execute turn with resolved `RunOptions` (and optional runtime wakeup listener / `EventStreamLog` hook).

---

### 3.2 Unified AgentScope-Style `SubagentTool` & `BackgroundSubagentManager`

#### Package: `dev.openhusky.core.subagent`

1. **`ParentClosePolicy`**: `CANCEL_ON_PARENT_ABORT` (default), `DETACH`.
2. **`SubagentDeliveryMode`**: `WAKEUP` (default: `Command.Inject` + `wakeOnIdle=true`), `QUIET` (store result in `BackgroundTaskStore` only, no injection/wakeup).
3. **`BackgroundTaskStatus`**: `RUNNING`, `COMPLETED`, `FAILED`, `CANCELLED`, `SUSPENDED_WAITING_APPROVAL`, `ORPHANED`.
4. **`BackgroundTaskRecord`**: Immutable record tracking `taskId`, `parentSessionId`, `childSessionId`, `subagentName`, `tenantId`, `principalId`, `prompt`, `status`, `deliveryMode`, `parentClosePolicy`, `resultText`, `errorMessage`, `details`, `ownerInstanceId`, `heartbeatAt`, `createdAt`, `updatedAt`, `completedAt`, `delegationDepth`.
5. **`BackgroundTaskStore` SPI**:
   - `create(BackgroundTaskRecord)`
   - `get(String taskId)`
   - `listByParentSession(String parentSessionId)`
   - `countRunningByParentSession(String parentSessionId)`
   - `countTotalByParentSession(String parentSessionId)`
   - `countRunningGlobal()`
   - `updateHeartbeat(String taskId, String ownerInstanceId, Instant heartbeatAt)`
   - `markTerminalIfRunning(String taskId, BackgroundTaskStatus status, String resultText, String errorMessage, Map<String, Object> details, Instant completedAt)` (atomic CAS transition preventing double-delivery)
   - `markSuspendedIfRunning(String taskId, String approvalId, String toolName, Instant updatedAt)`
   - `markResumedRunning(String taskId, String ownerInstanceId, Instant heartbeatAt)`
   - `findStaleRunning(Instant heartbeatBefore, int limit)` (multi-pod orphan reaper)
   - Built-in `InMemoryBackgroundTaskStore` in `core/openhusky-core`; `JdbcBackgroundTaskStore` in `cluster/openhusky-cluster-jdbc`.
6. **`BackgroundSubagentManager` (`AutoCloseable`)**:
   - Owns child runtime registry (by `subagentName`), `BackgroundTaskStore`, `parentRuntime`, optional `ScheduleStore` hook (for `TimerCondition` early-cancel on child completion!), concurrency/depth caps (`maxConcurrentPerSession=5`, `maxChildrenPerSession=20`, `globalMaxConcurrent=32`, `maxDelegationDepth=3`, `childTimeout=15m`, `allowCompletionWakeups=true`), optional `collectWindow` (default `200ms` coalescing sibling completions into 1 `Command.Inject`), and background orphan reaper + heartbeat loop.
   - **Unified `launchOrWait(...)` (AgentScope style)**:
     - Spawns child execution on `parentRuntime.toolExecutor()` with a **detached** `AbortSignal.Controller` (not linked to parent's single-turn controller!).
     - If `waitSeconds == 0`: returns immediately with `{status: "RUNNING", taskId, childSessionId}`.
     - If `waitSeconds > 0`: waits on the child's `CompletableFuture` up to `waitSeconds` (respecting parent `AbortSignal`):
       - If finished within `waitSeconds`: suppresses redundant completion `Inject` and returns the direct synchronous `ToolResult` immediately (1 LLM round-trip!).
       - If `waitSeconds` expires while still running: seamlessly leaves the child running in background and returns `{status: "RUNNING", taskId, childSessionId, transitionedToBackground: true}` — completion will later push via `Command.Inject`!
   - **Parent abort cascade**: Registers a runtime event listener on `parentRuntime` (or hook on `AgentSession.abort`) so when a parent session aborts, all `RUNNING` children with `CANCEL_ON_PARENT_ABORT` are cancelled via `stopTask(...)`.
   - **Background permission safety**: If a background child terminates with `RunTerminationReason.SUSPENDED_WAITING_APPROVAL`, marks task `SUSPENDED_WAITING_APPROVAL` and injects a structured `<subagent-approval-required>` notification into the parent session.
7. **Unified `SubagentTool` upgrade**:
   - Without `.backgroundManager(...)`: **100% unchanged** (`PARALLEL_SAFE`, schema `{task, session_id}`, pure sync).
   - With `.backgroundManager(manager)`:
     - Registers `childRuntime` under `spec.name()` in `manager`.
     - `executionMode()` becomes `ToolExecutionMode.SEQUENTIAL` (prevents mid-stream eager dispatch from spawning orphaned duplicate children on stream retry).
     - Schema extends with optional `wait_seconds` (default configurable via `.defaultWaitSeconds(int)`, default `30`), `report_delivery` (`"wakeup"` | `"quiet"`), and `parent_close_policy` (`"cancel_on_parent_abort"` | `"detach"`).
8. **`SubagentControlToolkit`** (4 compact companion tools registered when background subagents are enabled):
   - `send_subagent(task_id, message, wait_seconds?)` — continuable child conversation (sync-or-async via `wait_seconds`).
   - `list_subagents()` — tenant/principal/parent-scoped listing.
   - `get_subagent_result(task_id)` — full result retrieval (for `quiet` mode or re-reading).
   - `stop_subagent(task_id, reason?)` — cancels local controller + publishes child `Command.Abort` for cross-pod stop.

---

### 3.3 Long-Running Durable Scheduled Wakeup

#### Package: `dev.openhusky.core.schedule`

1. **`CronExpression` (pure JDK, zero external deps)**:
   - Parses standard 5-field cron (`minute hour dayOfMonth month dayOfWeek`), supporting `*`, `*/step`, `a-b`, `a-b/step`, comma lists, and `JAN–DEC` / `SUN–SAT` aliases.
   - Computes `Optional<ZonedDateTime> nextAfter(ZonedDateTime after)` with bounded search horizon (4 years, safe against impossible dates like Feb 30).
2. **`ScheduleKind`**: `ONCE_DELAY`, `ONCE_AT`, `INTERVAL`, `CRON`.
3. **`ScheduleStatus`**: `ACTIVE`, `COMPLETED`, `CANCELLED`, `EXPIRED`, `DEAD_LETTER`.
4. **`TimerCondition`**:
   - `NONE`
   - `ON_ANY_INJECT` — cancel early if any background notification arrives for `sessionId`
   - `ON_TASK_COMPLETED(String taskId)` — cancel early when `taskId` finishes
5. **`ScheduleRecord`**:
   - Immutable record with `scheduleId`, `sessionId`, `tenantId`, `principalId`, `kind`, `cronExpression`, `intervalSeconds`, `timezone`, `prompt`, `deliveryMode` (`WAKEUP` | `QUIET`), `cancelConditionType`, `cancelConditionTarget`, `status`, `nextRunAt`, `lastRunAt`, `fireCount`, `maxFires`, `expiresAt`, `jitterMaxMs`, `consecutiveFailures`, `maxFailures`, `claimedBy`, `claimExpiresAt`, `dedupKey`, `metadata`, `createdAt`, `updatedAt`.
6. **`ScheduleStore` SPI**:
   - `create(ScheduleRecord)` (idempotent on `dedupKey` if non-null)
   - `get(String scheduleId)`
   - `listBySession(String sessionId, boolean activeOnly)`
   - `cancel(String scheduleId, String sessionId, Instant now)`
   - `cancelMatchingCondition(String sessionId, String completedTaskId, Instant now)` — returns count cancelled
   - `claimDue(Instant now, String ownerInstanceId, Duration claimLease, int limit)` — atomic multi-pod claim (`FOR UPDATE SKIP LOCKED` in JDBC)
   - `completeFire(String scheduleId, String ownerInstanceId, ScheduleStatus nextStatus, Instant lastRunAt, Instant nextRunAt, int newFireCount, Instant updatedAt)`
   - `recordFailure(String scheduleId, String ownerInstanceId, ScheduleStatus nextStatus, int consecutiveFailures, Instant nextRunAt, String lastError, Instant updatedAt)`
   - Built-in `InMemoryScheduleStore` in `core/openhusky-core`; `JdbcScheduleStore` in `cluster/openhusky-cluster-jdbc`.
7. **`ScheduleDispatcher` (`AutoCloseable`)**:
   - Lightweight daemon scanner (default poll `500ms` for JDBC, `100ms` / event-nudged for `InMemoryScheduleStore`), dispatching each claimed due schedule onto `runtime.toolExecutor()` (virtual threads).
   - **Anti-runaway guardrails**:
     - Enforces minimum interval floor (default `10s`, configurable; e.g. `60s` in production), hard `maxFires` (default `100` for recurring, `1` for one-shot), and hard `expiresAt` TTL (default `7 days`).
     - **Missed-tick coalescing**: recurring `nextRunAt` is always advanced strictly past `now` (+ bounded random jitter `0..jitterMaxMs`), never emitting catch-up storms after downtime.
     - **Crash-loop circuit breaker**: consecutive delivery exceptions back off exponentially (`min(5m, 2^attempts * 5s)`) and transition to `DEAD_LETTER` after `maxFailures` (default `5`).
   - **Delivery**: builds structured `<scheduled-wakeup schedule_id="..." kind="..." fire_count="...">` and calls `runtime.deliverInject(...)`, inheriting the exact BUSY step-boundary / IDLE wakeup / HITL-suspend-safe convergence.
8. **`ScheduleToolkit`** (3 compact tools):
   - `schedule_wakeup(delay_seconds? | run_at?, prompt, cancel_on_task_id?, cancel_on_any_notification?, delivery_mode?)`
   - `schedule_recurring(interval_seconds? | cron?, timezone?, prompt, max_fires?, ttl_hours?, delivery_mode?)`
   - `manage_schedules(action: "list" | "cancel", schedule_id?)`
9. **`TimeContextInterceptor`** (`StepInterceptor`, opt-in):
   - Injects a compact dynamic time anchor (`Current time: <ISO-8601> (<ZoneId>), elapsed since previous message: <duration>`) when a turn is woken by a schedule/subagent or elapsed time exceeds a configurable threshold, without mutating the static cached system prompt prefix.

---

### 3.4 Events, AG-UI, JDBC Schema & Spring Boot Starter

1. **`AgentEvent` additions** (`core/openhusky-core`):
   - `ContextInjected(String sessionId, String runId, String source, String textPreview, int injectedCount, Instant timestamp)`
   - `BackgroundTaskUpdated(String sessionId, String taskId, String childSessionId, String subagentName, String status, String summary, Instant timestamp)`
   - `ScheduleUpdated(String sessionId, String scheduleId, String kind, String status, Instant nextRunAt, Instant timestamp)`
2. **`protocols/openhusky-agui`**:
   - Map `ContextInjected`, `BackgroundTaskUpdated`, `ScheduleUpdated` in `AgUiEventMapper` to `AgUiEvent.Custom` (`openhusky:context_injected`, `openhusky:background_task_updated`, `openhusky:schedule_updated`).
3. **`cluster/openhusky-cluster-jdbc`**:
   - `V2__openhusky_wakeup.sql` + `JdbcClusterSchema.initWakeupTables(...)`:
     - `openhusky_background_tasks` (indexed on `(parent_session_id, created_at)` and `(status, heartbeat_at)`)
     - `openhusky_schedules` (indexed on `(status, next_run_at)` and `(session_id, status)`, unique `(session_id, dedup_key)` when `dedup_key` is set)
   - `JdbcRunControlPlane`: adds `TYPE_INJECT = "INJECT"`, `drainInject`, `discardAbortableInjects`.
   - `JdbcBackgroundTaskStore` & `JdbcScheduleStore` (PostgreSQL / MySQL / H2 `SKIP LOCKED`-safe queries).
4. **`integrations/openhusky-spring-boot-starter`**:
   - `OpenHuskyProperties.Wakeup` (`openhusky.wakeup.*`, default `enabled=false` for explicit opt-in).
   - `OpenHuskyClusterAutoConfiguration` optionally exposes `JdbcBackgroundTaskStore` and `JdbcScheduleStore` when `openhusky.cluster.mode=jdbc`.
   - `OpenHuskyAutoConfiguration` wires `BackgroundSubagentManager` / `ScheduleDispatcher` (when enabled) and stops them cleanly during `SmartLifecycle` graceful shutdown before `AgentRuntime.shutdownGracefully(...)`.

---

## 4. Phased Implementation Plan

- **Phase 1 (`core/openhusky-core`)**:
  - `RunControlPlane.Command.Inject` + `InMemoryRunControlPlane` + `ControlPlaneBridge` + `AgentLoop` step-boundary drain + `ConcurrentRunAdmission` tail handoff + `AgentRuntime.deliverInject` (with HITL suspend guard & `WakeupRunOptionsResolver`).
  - `dev.openhusky.core.subagent`: `BackgroundTaskStore`, `InMemoryBackgroundTaskStore`, `BackgroundSubagentManager`, unified AgentScope-style `SubagentTool` (`wait_seconds`), `SubagentControlToolkit`.
  - `dev.openhusky.core.schedule`: pure-JDK `CronExpression`, `ScheduleStore`, `InMemoryScheduleStore`, `ScheduleDispatcher`, `ScheduleToolkit`, `TimeContextInterceptor`.
  - Unit & concurrency tests covering every edge case (mid-turn non-destructive inject, IDLE wakeup, HITL suspend safety, sync→async timeout transition, collect coalescing, `TimerCondition` early-cancel, missed-tick coalescing, cron edge cases, parent abort cascade).
- **Phase 2 (`cluster/openhusky-cluster-jdbc`)**:
  - `JdbcRunControlPlane` `INJECT` support, `V2__openhusky_wakeup.sql`, `JdbcClusterSchema.initWakeupTables`, `JdbcBackgroundTaskStore`, `JdbcScheduleStore`, plus H2 PostgreSQL/MySQL compatibility tests & ArchUnit verification.
- **Phase 3 (`protocols/openhusky-agui` & `integrations/openhusky-spring-boot-starter`)**:
  - `AgUiEventMapper` custom event mappings, `OpenHuskyProperties.Wakeup`, Spring Boot auto-configuration & `SmartLifecycle` shutdown tests, plus full `./mvnw -B -ntp verify` across all 19 modules!
