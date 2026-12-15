# Execution Model & Unified Loop

OpenHusky's durable execution layer is built on a five-level persisted entity hierarchy and a single shared reasoning loop (`AgentLoop.runTurn`) parameterized by `TurnExecutionHost`. There is no separate "durable agent engine" to drift out of sync with your interactive runtime.

::: info Core Design Insight (RFC-029)
Both Direct Mode (`AgentSession.prompt()`) and Durable Mode (`DurableTurnRuntime`) run the **exact same** `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)`. Only the host (`DirectTurnHost` vs. `DurableTurnHost`) changes how boundaries are persisted, guarded, and recovered.
:::

## Five-Level Entity Hierarchy

```text
Session (openhusky_sessions + openhusky_session_entries)
  │  Append-only event-sourced entry tree with fencing_token OCC
  ▼
Turn (openhusky_turns + openhusky_durable_session_queues)
  │  Logical FIFO unit (seq_no), idempotency_key, immutable execution_incarnation UUID
  ▼
Attempt (ClaimedTurn + DurableOwnership)
  │  Single lease-fenced worker claim: (ownerInstanceId, executionGeneration, leaseFencingToken, executionIncarnation)
  ▼
Step (step_in_turn / total_steps)
  │  One LLM call producing pre-allocated active_assistant_entry_id + optional tool batch
  ▼
JournalEntry (openhusky_turn_tool_executions)
     Write-ahead tool record keyed by ToolInvocationId(turnId, assistantMessageEntryId, toolCallId)
```

| Entity | Storage Table / Record | Identity & Mutability | Responsibility |
| --- | --- | --- | --- |
| **Session** | `openhusky_sessions` / `SessionHeader` | `sessionId` (append-only entry tree) | Holds durable conversation history, state patches, profile changes, and active approvals. |
| **Turn** | `openhusky_turns` / `TurnRecord` | `turnId` + immutable `executionIncarnation` UUID | Logical user request or wakeup queued in strict per-session FIFO (`seqNo`). |
| **Attempt** | `ClaimedTurn` / `DurableOwnership` | `(ownerInstanceId, executionGeneration, leaseFencingToken, executionIncarnation)` | One worker lease claim; `executionGeneration` increments on every claim, resume, or yield. |
| **Step** | `ContinuationCheckpoint` (`stepInTurn`, `totalSteps`) | `stepInTurn` + `activeAssistantEntryId` | Single model round-trip + its resulting tool batch; counters increment only after assistant commit. |
| **JournalEntry** | `openhusky_turn_tool_executions` / `JournalEntry` | `ToolInvocationId(turnId, assistantMessageEntryId, toolCallId)` | Write-ahead dispatch lock, 69-char `ohv1:...` key, `ToolRecoveryPolicy` snapshot, and memoized `JournalResultPayload`. |

## Unified `AgentLoop` & `TurnExecutionHost`

Direct and Durable share the `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)` loop defined in RFC-029. When the model requests tools, the loop enters `EXECUTE_TOOLS`. Once results are available, `ROUTE_AFTER_TOOLS` decides whether to end the turn or call the model again.

```text
                       AgentRuntime (One Agent Definition)
                 profiles · tools · guardrails · policies · quotas
                         /                                  \
         Direct Runtime                               DurableTurnRuntime
         AgentSession                                 submit / claim / heartbeat
         ConcurrentRunAdmission                       resolver / observer / store exit
               │                                                    │
         DirectTurnHost                               DurableTurnHost.execute(request)
         inline leased run                            branch check · checkpoint · recovery
               │                                                    │
               └──────────► AgentLoop.runTurn(frame, entry, host) ◄─┘
                                         │
          PROCESS_INPUT ─► CALL_MODEL ─► EXECUTE_TOOLS ─► ROUTE_AFTER_TOOLS
                               ▲                                  │
                               └──────────────────────────────────┘
```

The phase names are internal to the loop. Stored checkpoints keep their existing names. For example, a worker reading `POST_BATCH_PENDING` enters `ROUTE_AFTER_TOOLS` with the saved tool results.

### `DirectTurnHost` vs. `DurableTurnHost`

| Responsibility | `DirectTurnHost` | `DurableTurnHost` |
| --- | --- | --- |
| **Entry & rehydration** | Uses in-memory `AgentSession` window and live `ModelBinding` | Validates branch ancestry (`SESSION_BRANCH_DIVERGED` quarantines session), rehydrates `RunOptions` via `RunOptionsResolver` |
| **Input & guardrails** | Runs `ParallelGuardrailGate` (allows optimistic streaming before parallel guards finish) | Evaluates all `InputGuardrail`s synchronously and records `GuardrailDecision` + `INITIAL_USER` before proceeding |
| **Model invocation** | Supports `EagerToolDispatcher` and `StructuredOutputTask<T>` | Disables `EagerToolDispatcher` (`disableEagerExecution = true`); reserves prospective step indices without double-charging |
| **Tool execution** | Runs `ToolBatchExecutor` directly | Seeds `BatchResultLedger` from `ToolExecutionJournal`, enforces write-ahead `DISPATCHED`, commits `JournalResultPayload` + `StatePatchEntry` atomically |
| **Transition persistence** | In-memory frame updates only (zero extra DB writes) | Synchronously calls `TurnStore.updateCheckpoint(...)` at every boundary via `commitNext` |
| **Exit mapping** | Returns typed `RunResult` directly to caller | Returns `DurableExecutionBridge.ExecutionOutcome` (`OutcomeKind`) to `DurableTurnRuntime` for atomic store finalization |

Because `DurableTurnHost` handles recovery-only phases (`APPROVAL_PENDING`, `APPROVAL_DECISION_READY`, `UNKNOWN_EFFECT_PENDING`, `FINALIZATION_PENDING`, `CANCEL_CLEANUP_PENDING`, `FAILURE_CLEANUP_PENDING`, `TERMINAL`) before or outside the kernel loop, `AgentLoop` never sees lease claims, checkpoint deserialization, or SQL transactions.

## `TurnStatus` State Machine

A durable turn moves through seven authoritative `TurnStatus` values:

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
         │             │  RUNNING  │───► cooperative yield / stale reclaim │
         │             └──┬──┬──┬──┘     transient retry /                 │
         │                │  │  │        started-cancel cleanup /          │
         │   HITL SUSPEND │  │  │ Tool   unfinished-failure cleanup ───────┤
         │                │  │  │ UNKNOWN                                  │
         │                │  │  ▼                                          │
         │                │  │ ┌──────────────────────────┐                │
         │                │  │ │ SUSPENDED_UNKNOWN_EFFECT │                │
         │                │  │ └──────┬──────────┬────────┘                │
         │                │  │        │all       │cancel                   │
         │                │  │        │reconciled│(CANCEL_CLEANUP_PENDING) │
         │                │  │        └──────────┼────────► QUEUED ────────┤
         │                │  ▼                   │  (active_turn_id kept!) │
         │    ┌───────────┴────────────────┐     │                         │
         │    │ SUSPENDED_WAITING_APPROVAL │     │                         │
         │    └──────┬────────────┬────────┘     │                         │
         │           │resumeAppr  │cancel        │                         │
         │           └────────────┴──────────────┴─────────────────────────┘
         ▼
  ┌──────────────┐  ┌───────────┐  ┌────────┐
  │  CANCELLED   │  │ COMPLETED │  │ FAILED │  (Terminal: clears active_turn_id
  └──────────────┘  └───────────┘  └────────┘   ONLY after session consistency)
```

| `TurnStatus` | `isTerminal()` | `isSuspended()` | Holds `SessionLease`? | Description |
| --- | --- | --- | --- | --- |
| `QUEUED` | `false` | `false` | No | Waiting for initial claim, retry backoff, post-yield reclaim, or post-resume execution. |
| `RUNNING` | `false` | `false` | **Yes** | Actively owned by a worker pod (`owner_instance_id`, `execution_generation`, `lease_fencing_token`). |
| `SUSPENDED_WAITING_APPROVAL` | `false` | `true` | No (released, epoch `+1`) | Waiting for human approval decision; `active_turn_id` remains reserved. |
| `SUSPENDED_UNKNOWN_EFFECT` | `false` | `true` | No (released, epoch `+1`) | Fail-closed pause awaiting operator reconciliation on one or more `UNKNOWN`/`DISPATCHED` mutating tools. |
| `COMPLETED` | `true` | `false` | No (released, epoch `+1`) | Clean terminal completion (`COMPLETED`, `MAX_STEPS`, `GUARDRAIL_BLOCKED`, etc.). |
| `FAILED` | `true` | `false` | No (released, epoch `+1`) | Permanent failure or exhausted retry/cleanup budget after session consistency cleanup. |
| `CANCELLED` | `true` | `false` | No (released, epoch `+1`) | Cancelled directly while unstarted, or cancelled after idempotent session cleanup. |

## Exhaustive 11 `ContinuationPhase`s

Inside a turn, `ContinuationCheckpoint.phase()` tracks deterministic progress across crashes and handoffs:

| # | `ContinuationPhase` | Entered When | Resumed Action on Worker Claim |
| --- | --- | --- | --- |
| 1 | `INITIAL_INPUT_PENDING` | Turn first submitted (`executionGeneration == 0`) | Checks existing tagged `INITIAL_USER` / `guardrailDecision`; evaluates `InputGuardrail`s and appends `INITIAL_USER` once. |
| 2 | `MODEL_STEP_PENDING` | Initial input accepted or post-batch advancing | Checks for already committed `ASSISTANT` or `GUARDRAIL_REFUSAL`; otherwise checks budgets/quotas and calls LLM. |
| 3 | `TOOL_BATCH_PENDING` | `AssistantMessage(tool_calls)` committed | Recovers/memoizes `ToolExecutionJournal` rows, runs untouched tools, handles pending approvals, commits `TOOL_BATCH`. |
| 4 | `APPROVAL_PENDING` | Sensitive tool requires HITL approval | Reads `openhusky_approvals`; re-parks in `SUSPENDED_WAITING_APPROVAL` if undecided, or advances to `APPROVAL_DECISION_READY`. |
| 5 | `APPROVAL_DECISION_READY` | `resumeApproval` persisted a decision | Inspects `ToolExecutionJournal` BEFORE dispatch (prevents duplicate call if crash happened right after dispatch), executes/rejects tool. |
| 6 | `UNKNOWN_EFFECT_PENDING` | Mutating tool interrupted (`DISPATCHED`/`UNKNOWN`) | Scans all journal rows for active assistant; re-parks in `SUSPENDED_UNKNOWN_EFFECT` if any blocking rows remain, else `TOOL_BATCH_PENDING`. |
| 7 | `POST_BATCH_PENDING` | `TOOL_BATCH` committed to `SessionStore` | Commits `IN_FLIGHT` `STEER`/`INJECT` commands, checks `endsTurnOnSuccess()` / handoffs, and advances to `MODEL_STEP_PENDING` or `FINALIZATION_PENDING`. |
| 8 | `FINALIZATION_PENDING` | Model returned final text, budget hit, or guardrail blocked | Repairs any missing redacted/refusal history idempotently and commits `COMPLETED` / `TERMINAL` + releases `active_turn_id`. |
| 9 | `CANCEL_CLEANUP_PENDING` | `cancelTurn` invoked on started or suspended turn | Cancels pending approval, closes any dangling `AssistantMessage(tool_calls)` with `CLEANUP_TOOL_BATCH`, commits `CANCELLED`. |
| 10 | `FAILURE_CLEANUP_PENDING` | Permanent error or exhausted retries | Runs the exact same idempotent session cleanup protocol, then commits `FAILED` / `TERMINAL` + releases `active_turn_id`. |
| 11 | `TERMINAL` | Turn reached `COMPLETED`, `FAILED`, or `CANCELLED` | No-op pass-through; excluded from `claimNextRunnable`. |

## Separated Monotonic Counters & `AbortCause`

OpenHusky separates three distinct monotonic counters on `TurnRecord` so healthy operations never burn crash budgets:

- **`executionGeneration`** (`long`): Incremented on **every** ownership acquisition (initial claim, crash recovery, approval resume, reconciliation resume, cleanup, or post-yield reclaim).
- **`recoveryAttempts`** (`int`): Incremented **only** on crash recovery or transient error retry (bounded by `maxAttempts`, default `3`). Healthy approvals, reconciliations, and cleanups never consume crash budget.
- **`yieldCount`** (`int`): Incremented **only** on cooperative rolling-deploy shutdown yields (bounded by `maxYields`, default `5`; overflow charges `recoveryAttempts` with backoff).

When an active attempt is interrupted, `AbortCause` classifies the exact reason:

- `USER_CANCEL` — Explicit cancellation; triggers `CANCEL_CLEANUP_PENDING` and ends as `CANCELLED`.
- `COOPERATIVE_YIELD` — Graceful shutdown (`shutdownGracefully`); yields back to `QUEUED` via `yieldForShutdown`.
- `LEASE_LOST` — Heartbeat rejected or `StaleTurnOwnershipException` / `StaleSessionWriteException`; worker exits immediately **without** writing terminal state.
- `FORCED_SHUTDOWN` — Drain timeout elapsed; worker exits immediately and releases lease so another pod can reclaim cleanly.

## Next Steps

- [Queue, Steering & Turn Controls](/durable/turn-controls) — Deep dive into strict FIFO head reservation, idempotency, live `steer`/`inject`/`cancel`, and scheduled turns.
- [Checkpoints, Replay & Branching](/durable/checkpoints) — Inspect exact persisted fields in `ContinuationCheckpoint` and session tree interactions.
- [HITL & Unknown-Effect Reconciliation](/durable/interactions) — Learn how `APPROVAL_DECISION_READY` and `SUSPENDED_UNKNOWN_EFFECT` protect side effects.
