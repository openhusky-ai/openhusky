# Sessions, Tree & Control

Every OpenHusky `0.7.2` conversation is backed by an **event-sourced, append-only tree** persisted in a `SessionStore`. This unlocks time-travel debugging (`rewindTo`, `fork`), lossless state projection (`BranchSnapshot`), cut-point-safe compaction, live mid-turn steering (`steer`, `followUp`, `abort`, `Command.Inject`) with 3-stage `CancelTiming` telemetry, unified subagents, and durable scheduled wakeups.

## Event-Sourced Tree Sessions

Rather than overwriting a mutable `List<Message>`, OpenHusky appends typed `SessionEntry` records linked by `parentId`:

| Entry Type | Purpose |
| --- | --- |
| `MessageEntry` | Persisted `UserMessage`, `AssistantMessage`, or `ToolMessage`. |
| `StatePatchEntry` | Namespaced JSON merge patch (`null` values delete keys) emitted by tools (`ToolResult.okWithState`). |
| `CompactionEntry` | Structured summary checkpoint replacing older messages without deleting history. |
| `ModelChangeEntry` | Records mid-session model or reasoning-effort switches. |
| `ProfileChangeEntry` | Records same-session `AgentProfile` handoffs with zero extra DDL. |
| `PendingApprovalEntry` | Durable HITL approval checkpoint (`PENDING` / `RESOLVED` / `SUPERSEDED` / `CANCELLED`). |
| `ApprovalGrantEntry` | Session-scoped approval grant (`approveForSession()`). |
| `SessionInfoEntry` / `CustomEntry` | Metadata, labels, or custom application markers. |

### `BranchSnapshot`, `ActiveSessionWindow` & Cut-Point-Safe Compaction

When a run starts, `SessionStore` projects the active branch into a `BranchSnapshot` (carrying materialized `Map<String, Map<String, Object>>` state, active `AgentProfile`, and pending approvals) and an `ActiveSessionWindow` sliced from the latest `CompactionEntry`.

Before each LLM call, `ContextPipeline` invokes your `ContextStrategy` (defaulting to token-budgeted `StructuredCompactor` + `ToolPairSanitizer`) to guarantee:

1. Tool-call / tool-result pairs are never orphaned across compaction cuts (`CompactionCutPoint`).
2. Active context stays cleanly inside `ModelSpec.contextWindow()`—and even if a model throws `ContextOverflowException`, OpenHusky triggers emergency compaction and retries transparently.

### Branching & Time-Travel (`rewindTo`, `fork`, `compactNow`)

```java
AgentSession session = runtime.openSession("support-101", caller);
session.prompt("Inspect order ORD-901");

// Inspect entries and rewind the active leaf to an earlier checkpoint
List<SessionEntry> branch = session.history();
session.rewindTo(branch.get(1).id());

// Or fork an independent experiment from any historical entry
AgentSession forked = session.fork(branch.get(1).id(), "support-101-experiment");

// Trigger manual compaction whenever desired
session.compactNow();
```

## Live Control: `steer`, `followUp`, `abort`, and `Command.Inject`

OpenHusky lets callers interact with an **in-flight** run safely across single-JVM and multi-Pod JDBC deployments via `RunControlPlane`:

| Operation | API | Behavior |
| --- | --- | --- |
| **Steer** | `session.steer(instruction)` | Interrupts after the current tool/step, skips queued unstarted tools, injects the steering instruction, and redirects the agent immediately. |
| **Follow-Up** | `session.followUp(nextPrompt)` | Queues a subsequent user prompt that executes automatically after the current turn finishes. |
| **Inject** | `session.inject(text)` (`Command.Inject`) | **Non-destructive** context delivery: appends a notification (such as a completed background subagent or scheduled check) **without** cancelling running tools; wakes an idle session if needed. |
| **Abort** | `session.abort(reason)` | Cancels active `AbortSignal` (propagated to outbound HTTP streams and running tools) and terminates with `RunTerminationReason.ABORTED`. |

### 3-Stage `CancelTiming` Telemetry

Every aborted or interrupted run records exact three-stage cancellation latencies on `RunResult.cancelTimingOptional()` and `AgentEvent.RunFinished`:

- `cancelAcceptedAt()` → `outputStoppedAt()` (`stopLatencyMs()`) — how quickly outbound token streaming stopped after abort acceptance.
- `outputStoppedAt()` → `cleanupCompletedAt()` (`cleanupLatencyMs()`) — how quickly in-flight tools and lease/session cleanup completed.

## HITL Approval Modes (`BLOCKING` vs. `SUSPEND`)

When `PermissionPolicy` returns `REQUIRE_APPROVAL`, choose `ApprovalMode.BLOCKING` (pauses the virtual thread on `ApprovalDecision.Handler` for short interactive prompts) or `ApprovalMode.SUSPEND` (persists `PendingApprovalEntry`, releases the thread and session lease, returns `SUSPENDED_WAITING_APPROVAL`, and resumes on any Pod via `resumeApproval(...)`). See [Security & Multi-Tenant Isolation](/guide/security-and-multi-tenant) and [HITL & Unknown-Effect Reconciliation](/durable/interactions).

## Unified `SubagentTool` (Sync & Background via `wait_seconds`)

Delegate specialized work to an isolated child `AgentRuntime` with a single unified `SubagentTool`:

- **Synchronous fast path (`wait_seconds > 0`)**: Parent waits up to `wait_seconds` for the child to finish and returns its final result inline.
- **Automatic background promotion**: If the child exceeds `wait_seconds` (or `wait_seconds == 0`), it continues running under `BackgroundSubagentManager`, returning a `task_id` immediately. When finished, completions are coalesced (`subagentCollectWindow`) and delivered back to the parent session via non-destructive `Command.Inject`—or routed through `DurableTurnRuntime` when `.durableTurnRuntime(durable)` is wired on `BackgroundSubagentManager`.

```java
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.SubagentControlToolkit;
import dev.openhusky.core.subagent.SubagentTool;

SubagentTool researchSubagent = SubagentTool.builder(
        "delegate_research",
        "Delegate deep documentation or codebase research to an isolated specialist.",
        researchRuntime
)
        .backgroundManager(backgroundManager)
        .defaultWaitSeconds(15)
        .maxDelegationDepth(3)
        .readOnly(true)
        .build();

AgentRuntime parentRuntime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .tool(researchSubagent)
        .tools(SubagentControlToolkit.tools(backgroundManager)) // status / cancel tools
        .build();
```

## Durable Scheduled Wakeups (`ScheduleDispatcher` & `CronExpression`)

Give agents durable one-shot timers, fixed-interval monitors, or 5-field cron jobs backed by `InMemoryScheduleStore` (single-node) or `JdbcScheduleStore` (multi-Pod cluster with claim leases):

```java
import dev.openhusky.core.schedule.CronExpression;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleToolkit;

ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(runtime)
        .scheduleStore(scheduleStore)           // InMemoryScheduleStore or JdbcScheduleStore
        .durableTurnRuntime(durableRuntime)   // Optional: route WAKEUP turns into DurableTurnRuntime
        .minInterval(Duration.ofSeconds(60))    // Guard against runaway tight loops
        .defaultMaxFires(100)
        .maxAutonomousWakeupsWithoutHumanInput(50)
        .build();

// Register LLM-callable tools (schedule_once, schedule_recurring, list_schedules, cancel_schedule)
// via ScheduleToolkit.tools(dispatcher), or schedule programmatically:
CronExpression weekdayMorning = CronExpression.parse("0 9 * * 1-5");
dispatcher.start();
```

::: warning Autonomous Wakeup Circuit Breaker
`maxAutonomousWakeupsWithoutHumanInput` (default `50`) and `minInterval` (default `60s`) protect against infinite autonomous LLM loops. Any human turn automatically resets the counter via `runtime.recordHumanUserTurn(sessionId)`.
:::

## Scaling Controls & Checkpoints to Multi-Pod Durable Mode

When you enable `DurableTurnRuntime` (`openhusky-cluster-jdbc`), every session control primitive gains crash-resilient persistence and strict multi-Pod ordering:

- **Strict per-session FIFO queueing**: `durable.submit(...)`, `steerTurn(...)`, `injectTurn(...)`, and `cancelTurn(...)` enqueue and coordinate safely across pods via `openhusky_durable_session_queues` and two-phase `RunControlPlane` commands—see [Queue, Steering & Turn Controls](/durable/turn-controls).
- **Phase checkpoints & branch-divergence quarantine**: `ContinuationCheckpoint` persists phase progress atomically under DB-clock fencing leases, and `rewindTo` / `fork` remain fenced against stale writers—see [Checkpoints, Replay & Branching](/durable/checkpoints).

## Next Steps

- [Queue, Steering & Turn Controls](/durable/turn-controls) — Deep dive into durable per-session FIFO, `steerTurn`, `injectTurn`, and `cancelTurn`.
- [Checkpoints, Replay & Branching](/durable/checkpoints) — Inspect phase checkpoints, branch lineage checks, and time-travel in Durable Mode.
- [Memory, Artifacts & Knowledge](/guide/memory-and-knowledge) — Persist large tool outputs, cross-session user memory, and tenant-scoped RAG citations.
- [Multi-Agent & Flow Orchestration](/guide/multi-agent-and-flow) — Decide when to use `SubagentTool`, Same-Session `Handoff`, `openhusky-flow`, or A2A.
