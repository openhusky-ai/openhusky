# RFC-029: Unified Agent Loop and Turn Execution Host

- **Status** — Proposed for implementation
- **Baseline** — OpenHusky `77efbe57`, Java 17, existing RFC-028 V5 stores
- **Scope** — Package-private orchestration in `core/openhusky-core`, with regression coverage across the reactor
- **Depends on** — [RFC-028](028-lightweight-durable-turn-runtime.md) §§3–8. This RFC implements the direction in §3.1 and retains its table layout and ownership protocol. The [four renamed checkpoint values](../../CHANGELOG.md#breaking-changes) are a pre-1.0 breaking change.

## 1. Executive summary and design principles

**Yes. The two runtimes can share the reasoning loop now.** A single `AgentLoop` should decide whether to ask the model, run tools, consume another input or finish a turn. Only the runtime that owns an attempt can decide what already happened, which effects may run, and how to make the result visible to the next owner.

Use the same agent definition (`AgentRuntime`, profiles, tools, policies and interceptors) in both paths. Inject one package-private `TurnExecutionHost` per execution. Direct retains its leased run, speculative work, typed result and follow-up queue. Durable retains its worker, authoritative lease, recovery entry, journal and exit transactions. The kernel handles **one logical turn from an explicit entry point**. It never claims a lease, deserializes a checkpoint, inspects a journal row or schedules a retry.

The decisive boundary is **when a fact becomes safe to use**. For example, a model response can select a tool batch only after the assistant append succeeds. Durable also saves the assistant anchor before scheduling the batch. Inside that batch the final interceptor delegate must still write ahead of each applicable external call. A checkpoint taken only after returning from a loop iteration cannot protect either interval.

Design rules apply throughout the migration.

1. Share the order of business decisions and their predicates. Keep the source, lifetime and commit order of their inputs explicit.
2. Reuse the current model, tool, control, approval and projection machinery. Do not introduce another agent API, execution service hierarchy, workflow engine or public extension point.
3. Preserve existing observable differences until separately specified. A successful parity test covers a defined common case. Each difference also needs its own assertion.
4. Require zero additional Direct store operations and zero checkpoint or journal encoding, including on errors and approval resume. Preserve every Durable recovery boundary. Neither runtime may invoke the other as a fallback.
5. Keep `AgentRuntime`, `AgentSession`, `DurableTurnRuntime`, `DurableExecutionBridge` (including its nested types), `TurnStore`, `ToolExecutionJournal` and `ApprovalStore` source and binary compatible. Preserve configuration, event names, metadata keys, V5 schema and downstream invocation keys. The phase values in stored rows and public payloads follow §5.1.

## 2. Ground-truth audit

The audited files under [runtime](../../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/) contain **4,428 lines** across [AgentLoop.java](../../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/AgentLoop.java) (1,505) and [DurableTurnExecutor.java](../../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/DurableTurnExecutor.java) (2,923). Line references below identify the baseline, before extraction.

[AgentSession](../../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/AgentSession.java) constructs a session-scoped loop at line 138. Prompt admission goes through `ConcurrentRunAdmission` and `SessionLeaseRunner`. Structured calls use the leased `runStructured` path. Approval resume loads the active window and enters the leased tail-handoff path. [DurableExecutionBridge.executeTurn](../../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/DurableExecutionBridge.java) currently creates a fresh `DurableTurnExecutor` per request. That executor constructs a second set of collaborators and dispatches its own phase loop at lines 119–400.

### 2.1 Already shared

| Existing code | Responsibility to retain |
|---|---|
| [ModelStepExecutor](../../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/ModelStepExecutor.java), lines 95–300, 358–978 | `ModelStepResult`, effective binding and policy, projection snapshot, visible tools, context preparation, exact tool pairing, compaction and one emergency overflow retry, step chain, streaming, `OutputGuardrailPipeline`, usage reporting and preallocated assistant ID. The last overload already accepts `disableEagerExecution`. |
| [ToolBatchExecutor](../../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/ToolBatchExecutor.java), lines 75–258, 432–598, 725–877 | `executeToolBatch`, `executeDurableToolBatch` and `continueRemainingBatch` converge on shared scheduling. Preserve parallel preflight, sequential boundaries, eager reconciliation, handoff barriers, pending-approval append and ordered results. |
| [ToolInvocationRunner](../../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/ToolInvocationRunner.java) and `BatchResultLedger` | Strict arguments, final permission check, linked timeout, interceptor chain, per-invocation dispatch state, durable commit, ordered result and event projection. The ledger distinguishes local patch persistence from externally committed patches. |
| [ApprovalCheckpointRecovery](../../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/ApprovalCheckpointRecovery.java), lines 106–267, 361–515 | Reconstruct original calls, seed prior results, resolve current tools and permission, validate modified arguments, apply rejection/grant/resolution and invoke the approved call. Durable supplies `DurableToolContext` and the request's approval store. |
| `RunWindowState`, `EffectiveRunConfig`, `ProfileResolver`, `ResolvedToolCatalog`, `StepProjectionSnapshot` | Branch/projection consistency, fenced append, model and tool resolution. Direct observes external mutation versions. Durable rebuilds from the leased branch. |
| `ControlPlaneBridge`, `AgentLoop.emit`, `AgentLoop.effectivePolicyState` | Shared injection merging, preview, event delivery and policy utilities. Durable uses the incarnation-aware `RunControlPlane` operations directly for claims. The session-scoped drain methods cannot replace them. |

### 2.2 Duplicated decisions and hidden differences

| Decision | Direct lines | Durable lines | Extraction rule |
|---|---:|---:|---|
| Acquire and release run quota | 302–470 | 175–220, 2513–2553 | Share request validation, policy calls and release handling. Preserve inherited lineage, trigger, lifetime and summary per envelope. |
| Input guardrails and profile reset | 471–559, 870–1015 | 468–587, 1667–1734, 2408–2474 | Share ordered evaluation and block policy. Preserve execution mode, trusted metadata, reset eligibility and write order. |
| Budget, step limit and quota throttle | 560–610, 740–869, 1016–1040, 1376–1389 | 588–765, 2193–2292, 2885–2910 | Check committed evidence first on recovery. Share comparison order, estimation and the 16-wait cap. Preserve the clocks, staged input and denial handling. |
| Response, no-tool branch and guardrail termination | 610–739, 1041–1161 | 606–901 | Share classification, including doom-loop and model truncation. Preserve refusal ordering and distinguish a recovered reply from a fresh stream. |
| Steering, injection and post-batch continuation | 1069–1135, 1162–1267, 1315–1340 | 902–1264, 1589–1666, 2274–2512 | Share eligibility and precedence. Keep command scope, simultaneous-command behavior, skips and catalog timing explicit. |

### 2.3 Direct-only responsibilities

- `runInternal`, `resumeApproval` and `executeRunEnvelope` (144–418) own run UUID, active-run reference, pre-start abort and approval claim, quota lifetime, `CancelTiming`, run events and typed errors. Inline prompt startup heals dangling approvals and unclosed calls. Applying that repair to a Durable claim would destroy recovery evidence.
- `drainFollowUpTurns` manages turns within one run. `ConcurrentRunAdmission.runWithTailFollowUpHandoff` covers a nudge between the last poll and lease release by reacquiring after a normal exit. Preserve both paths and their separate run IDs.
- Staged user input, `ParallelGuardrailGate` buffering and retraction, `EagerToolDispatcher`, live session binding updates and `StructuredOutputTask<T>` belong to Direct. Validation retries disable tools and bypass input guardrails for the internal correction message.

### 2.4 Durable-only responsibilities

- `DurableTurnExecutor` owns branch validation and rehydration (1992–2145), checkpoint publication and abort classification (2146–2192), provenance lookup (2554–2797), approval and unknown-effect recovery (1265–1588), blocked-history repair, finalization and cleanup (402–467, 1667–1991). These remain Durable code.
- [DurableTurnRuntime.executeClaimedTurn](../../core/openhusky-core/src/main/java/dev/openhusky/core/durable/DurableTurnRuntime.java) (774–1089) owns the unified heartbeat, resolver, attempt observers and final store operation. The bridge returns an `ExecutionOutcome`. Returning `COMPLETED` alone cannot release the reserved head.
- The journal protocol already runs **inside** the tool stack. Preserve `DurableToolContext`, `DurableDispatchState`, parallel outcome mapping and the approved-tool path. A second journal layer in the loop would create competing writers.

**Step-accounting clarification.** At this revision `executeModelStepPending` computes prospective indices before the LLM. The two writes of `activeStepInProgress(true)` (632 and 842) follow discovery or append of an assistant with tools. There is no separate pre-LLM store write. The executable contract in `crashDuringFinalAllowedModelStepDoesNotDoubleChargeMaxStepsPerTurn` requires a failed first attempt to leave `stepInTurn == 0`. Section 5.2 separates the in-flight attempt from committed progress.

## 3. Target unified architecture

```text
                    AgentRuntime / one agent definition
                    profiles, tools, policies, interceptors
                         /                            \
 Direct runtime                                        DurableTurnRuntime
 AgentSession                                          submit / claim / heartbeat
 ConcurrentRunAdmission + SessionLeaseRunner           resolver / observer / store exit
 leased run envelope and follow-up drain               DurableExecutionBridge.executeTurn
           |                                                      |
 DirectTurnHost                                      DurableTurnHost.execute(request)
 per admitted run                                     validate / recover / clean up
           |                                                      |
           +----------> AgentLoop.runTurn(frame, entry, host) <----+
                                      |
       PROCESS_INPUT ─► CALL_MODEL ─► EXECUTE_TOOLS ─► ROUTE_AFTER_TOOLS
                            ▲                                  │
                            └──────────────────────────────────┘
                                      |  Exit
                                      v
                         caller's own run/attempt envelope

    AgentLoop -- TurnExecutionHost --> DirectTurnHost | DurableTurnHost
                    |                         |                 |
                    +-------------------------+-----------------+
                                              |
                 ModelStepExecutor / ToolBatchExecutor / ApprovalCheckpointRecovery
                 ToolInvocationRunner / BatchResultLedger / RunWindowState
                                              |
                   SessionStore            DurableToolContext -> journal (Durable only)
```

Keep the current `AgentLoop` construction lifetime for Direct, including the session approval cache and `clearSessionApprovedTools()`. Construct one loop for each Durable attempt with the request principal, session ID and existing constant mutation-version supplier. Share that loop's collaborator instances with its host. Never open an `AgentSession` for a claim or acquire a second session lease.

Keep the Direct envelope on `AgentLoop` initially. A nested final `DirectTurnHost<T>` can reuse private run state, gate and structured helpers without widening visibility. Put `DurableTurnHost` beside it in the runtime package. Supply the existing executors to the hosts through package-private construction or final fields. The bridge delegates to `new DurableTurnHost(runtime).execute(request)`. Neither host is a singleton.

Keep the session-mode guard in the admission and lease code. An unwired Direct runtime must never look up a turn store. A configured runtime still rejects inline mutations under the lease for adopted or quarantined sessions. Durable adoption must still fence prior writers and reject an active inline lease, pending approval or unclosed inline batch. Preserve authorization before deduplication, queue quotas and the reserved FIFO head. The kernel cannot bypass these checks.

Keep the existing layer direction. Core uses only core/session/AI types and existing SPIs. No JDBC, Spring, Reactor, Netty, Servlet, protocol or harness dependency enters core. The host has no knowledge of JDBC transactions or AG-UI frames.

The Durable entry wrapper resolves recovery-only phases until it reaches a reasoning entry or an outcome. It may normalize a chain such as approval pending → decision ready → batch. Once in the kernel, normal model → batch → model transitions stay there. Recovery code must never contain a second “while more model steps” loop. A new termination rule has one decision site.

## 4. Internal contracts and state

### 4.1 Package-private Java 17 surface

The following are proposed declarations in `dev.openhusky.core.runtime`. Use the existing nested executor result types. Each `Phase` names the next action in the loop. The four corresponding `ContinuationPhase` constants append `_PENDING` to the action name (see §5.1).

```java
sealed interface Route permits Phase, Exit {}
enum Phase implements Route { PROCESS_INPUT, CALL_MODEL, EXECUTE_TOOLS, ROUTE_AFTER_TOOLS }
enum ModelDisposition { INPUT_BLOCK, OUTPUT_BLOCK, ANSWER }
non-sealed interface Exit extends Route {}

record End(RunTerminationReason reason, StopReason stop) implements Exit {}
record Waiting(PendingApprovalInfo approval, String entryId) implements Exit {}
record Denied(String type, String reason, Duration retryAfter) implements Exit {}

record TurnInput(Message.UserMessage message, InputGuardrail.Source source,
                 List<String> commandIds, int skippedCount) {}

record Reply(String entryId, Message.AssistantMessage message,
             StopReason stop, boolean doomLoopBroken) {}

record BatchFacts(List<ContentBlock.ToolCallBlock> calls,
                  Message.ToolMessage message, int skippedCount,
                  boolean steered, String handoffTargetProfileId) {}

interface TurnExecutionHost {
    Exit enter(Phase phase, TurnFrame frame);
    Exit afterThrottle(TurnFrame frame);
    TurnInput claim(InputGuardrail.Source source, TurnFrame frame);
    Exit accept(TurnInput input, TurnFrame frame);
    ModelStepExecutor.ModelStepResult invoke(TurnFrame frame,
                                             AgentSession.ModelBinding binding);
    Exit recordModel(TurnFrame frame, ModelStepExecutor.ModelStepResult result,
                     ModelDisposition disposition);
    Route onText(TurnFrame frame);
    Exit executeBatch(TurnFrame frame);
    ResolvedToolCatalog endTurnCatalog(TurnFrame frame);
    void commitNext(TurnFrame frame, Phase next);
}
```

An `Exit` return is nullable only for **continue**. `claim` returns null for no eligible input. `onText` returns null for ordinary text. All other values above are required unless explicitly optional below. Keep `Exit` package-private so the Durable host can define its own `record AttemptExit(DurableExecutionBridge.ExecutionOutcome outcome) implements Exit {}`. A Durable pause, lost lease or quarantine can leave immediately without a fake `RunTerminationReason` or a side channel. Each envelope handles its known exits explicitly and fails fast on an unexpected type. The kernel only distinguishes `Phase` and `Exit`.

`TurnFrame` is a final, single-writer object scoped to a logical turn within an attempt. Reuse or reshape the existing loop locals and `RunLoopState` to provide these fields. This is the field contract, with construction omitted.

```java
final class TurnFrame {
    String runId;
    RunWindowState window;
    EffectiveRunConfig config;
    AbortSignal.Controller controller;
    Consumer<AgentEvent> emitter;
    long fencingToken;
    QuotaPolicy.QuotaLease quotaLease;
    int turnIndex, stepInTurn, totalSteps, handoffCount;
    long totalTokens;
    TokenUsage usage, turnUsage;
    double totalCostUsd;
    Instant deadlineAt;
    Supplier<Instant> now;
    String activeProfileId;

    TurnInput initial, steering;
    Message.UserMessage stagedInput;
    ParallelGuardrailGate gate;
    EagerToolDispatcher eager;
    ModelStepExecutor.ModelStepResult fresh;
    Reply reply;
    BatchFacts batch;
    boolean structured, forceNoTools, lateInputCommitted;
}
```

- Initialize identity, window, config, controller, emitter and fence once from the envelope. Supply `Instant::now` for Direct and `() -> effectiveInstant(request)` for Durable budget checks. Keep the nullable backend clock override separate for store calls. Keep `AgentRuntime`, session ID and explicit `Principal` on the existing loop and pass them to its hosts. Keep the Direct run reference, nudge, drain, inherited attributes, typed task/value, validation errors, last assistant and quota summary on the Direct envelope. Use the original task's generic type throughout. No unchecked result casts.
- `stepInTurn` counts completed steps for limit checks. Direct keeps its existing run-wide attempted-step count on model entry, including aborts. Durable projects counters from its current checkpoint and charges on evidence (§5.2). Use the persisted long token total for Durable comparisons. Reconstructing a `TokenUsage` from capped input/output columns loses cache counts. Direct retains the full `TokenUsage` including cache fields. Optional quota lease, deadline and profile may be null.
- `initial` is absent on recovered input or non-input entry. `fresh` carries the current live executor result, including the exact snapshot, catalog, binding and eager dispatcher. `reply` may instead come from an existing message. Never fabricate a live executor result on recovery. `batch` contains the ordered committed tool message and original calls. `steering` holds an already claimed batch interruption. `lateInputCommitted` suppresses replay of a committed late no-tool input. Reset step-local references on return to `CALL_MODEL`, after publishing the next boundary. Preserve any newly staged input, gate, structured retry flag and cumulative state.
- The Durable host alone owns `ExecutionRequest`, `DurableOwnership`, current `ContinuationCheckpoint`, latest acknowledged checkpoint, session evidence and outstanding claim IDs. It builds the next checkpoint from `cp.toBuilder()`, preserving fields outside the transition. Never reconstruct the whole checkpoint from the frame. No checkpoint, approval decision payload, journal or durable codec is required to construct a Direct frame.
- Keep state out of thread locals. Worker tasks receive the existing typed tool contexts, signals and ledger. They never mutate the frame. No lock spans provider or tool execution. Use `HuskyExecutors` for concurrency and `ReentrantLock` where blocking I/O requires locking.

### 4.2 One driver

This is the full iteration contract. The four handlers below are methods on `AgentLoop`. The caller maps the exit once, under its existing exception and resource envelope.

```java
Exit runTurn(TurnFrame f, Phase entry, TurnExecutionHost host) {
    Phase phase = entry;
    try {
        while (true) {
            Exit early = host.enter(phase, f);
            if (early != null) return early;
            Route route = switch (phase) {
                case PROCESS_INPUT -> processInput(f, host);
                case CALL_MODEL -> callModel(f, host);
                case EXECUTE_TOOLS -> executeTools(f, host);
                case ROUTE_AFTER_TOOLS -> routeAfterTools(f, host);
            };
            if (route instanceof Exit exit) return exit;
            if (route instanceof Phase next) {
                host.commitNext(f, next);
                phase = next;
                continue;
            }
            throw new IllegalStateException("Missing turn transition");
        }
    } finally {
        if (f.eager != null) f.eager.cancelAndDiscard();
        if (f.gate != null) f.gate.close();
    }
}
```

1. **PROCESS_INPUT** — If the host found an existing initial message, go to `CALL_MODEL`. Otherwise call `accept(initial, f)`. An accepted turn goes to `CALL_MODEL`. A block ends the run. An input blocked before admission to the turn must not gain a synthetic `TurnStarted` or `TurnFinished`.
2. **CALL_MODEL** — A recovered `reply` bypasses all fresh-step checks. Otherwise check token budget, duration, then `stepInTurn >= maxStepsPerTurn`. Resolve the active binding via `ProfileResolver`, enforce quota, invoke once and retain the result's dispatcher in `f.eager`. Choose `INPUT_BLOCK` before `OUTPUT_BLOCK`, otherwise `ANSWER`, and pass that disposition to `recordModel`. A block returns an exit. Only an answer sets `f.reply`. Cancel unclaimed eager work on exit, block, error or no calls. Calls go to `EXECUTE_TOOLS`. For text, a previously committed late input goes straight to `CALL_MODEL`. Otherwise try steering, then `onText`, then eligible injection. A consumed input continues at `CALL_MODEL` unless blocked. With no continuation, return `NO_PROGRESS` for a broken doom loop, else `MODEL_MAX_TOKENS` for model truncation, else `COMPLETED`.
3. **EXECUTE_TOOLS** — Call `executeBatch`. Propagate suspension or any other exit before writing a combined result. On success the tool message exists and the host has populated `f.batch`. Apply any already claimed steering through `accept` before advancing to `ROUTE_AFTER_TOOLS`. A block overrides continuation. Never increment model counters here.
4. **ROUTE_AFTER_TOOLS** — Use committed facts, including on resume. Exclude structured output, handoff, steering and skips from early completion. Require nonempty original calls, equal result count, no missing/error result and **every** resolved tool to declare `endsTurnOnSuccess()`. Resolve the catalog only after the inexpensive checks. Success returns `End(COMPLETED, END_TURN)`. Otherwise allow injection only if another step fits the token, time and step budgets and the run is unstructured. Apply the host's drain and simultaneous-input rules, then return `CALL_MODEL`.

A Direct approval resume may enter `EXECUTE_TOOLS` with a resumed ledger and remaining calls. A Durable resume may enter `EXECUTE_TOOLS` with only a committed assistant or `ROUTE_AFTER_TOOLS` with only persisted facts. A pending approval discovered during `EXECUTE_TOOLS` uses the same Durable approval routine as recovery entry. If a decision has landed, save the ready phase, apply it once and resume the batch from the refreshed projection. A different pending ID with no decision exits immediately. Both use the same `routeAfterTools` handler. Clear the in-flight model reference after batch processing even on suspension. Use the original nested `finally` scopes for gate and eager cleanup, including when a transition write throws. A gate passed to `invoke` is detached from the frame and closed in that invocation's `finally`. On a successful batch call clear `f.eager` because `ToolBatchExecutor` has already discarded unclaimed tasks. On a no-tool reply or block, cancel and clear it before processing more input. Preserve the Direct abort polls after an ordinary reply and after tool-message append.

### 4.3 Hook-by-hook implementation

| Hook | `DirectTurnHost` | `DurableTurnHost` |
|---|---|---|
| `enter` | Preserve existing abort polls, linked signal and drain checks at turn/step entry. Resume from the envelope's supplied input or resumed ledger. Never reload the branch merely to change phase. | Check loss, shutdown, yield and cancellation at the original boundaries. Apply §5 evidence rules before any budget check. Populate initial/reply/batch facts or return an attempt exit for recovery-only work. |
| `afterThrottle` | Poll abort, check signal and drain, then recheck run budgets. | Preserve `checkNonCancelAbortOrYield` and the linked abort path. Use the request clock and original absolute deadline. |
| `claim` | Drain merged steering with its claimed IDs or merged inject via `ControlPlaneBridge`. Do not drain injection when draining the runtime, doing structured work or immediately after batch steering. | Claim by session, turn, incarnation and generation. Merge with the existing rules. Preserve the post-batch injection check even after steering. A recovered tool message can require a steering claim before post-batch processing. |
| `accept` | Run the shared evaluator on blocking guards. Apply inline block history and command handling. For allowed input, launch the existing parallel gate when needed. Otherwise defer initial append until quota passes and append mid-turn input inline. Preserve injection/steering events at their current commit points. | Evaluate all configured guards synchronously. Preserve trusted tags on modification. Fenced append before acknowledgment. For a block save the irreversible checkpoint and command IDs **before** acknowledgment or history. Initial acceptance records the tagged user entry. |
| `invoke` | Append any ungated staged input after quota. Increment attempted count, emit `StepStarted`, pass response format, sticky no-tools retry, actual steering supplier, inherited attributes, gate and usage recorder to `executeModelStep`. | Reserve prospective indices as in §5.2. Pass turn ID, source attributes, linked signal, no gate/format, no speculation, `() -> false` steering probe and `disableEagerExecution=true`. Keep the per-step cost recorder. |
| `recordModel` | Poll abort, preserve Direct usage, `StepFinished`, last assistant and refusal behavior. Append with the preallocated ID on the ordinary path. Keep the live snapshot and catalog for tools. | Check the linked signal. Persist a blocked output decision before refusal history. Otherwise append the tagged assistant with the same ID, emit `StepFinished` and stage counters, routing and anchor for the selected continuation. |
| `onText` | For a structured task, prefetch a follow-up before decoding. On validation failure preserve the error. Retry within the limit unless truncated, append the internal correction and force no tools. Return the next phase or end. Ordinary text returns null. | Return null. `submitStructured` still rejects before execution. |
| `executeBatch` | Use `executeToolBatch` with the live snapshot and eager dispatcher, or `continueRemainingBatch` after resume. Preserve approval suspension, resumed handoff skips, tool-message append, profile changes and post-append abort poll. | Recover the batch, seed the ledger and pass `DurableToolContext` to `executeDurableToolBatch` (§5.3). Return immediately on pause. Append a tagged tool message only when complete. Preserve a previously committed batch without another append. |
| `endTurnCatalog` | Return the step or resumed catalog already in hand. | Resolve against the current projection, active profile, binding, principal and trigger attributes when entering `ROUTE_AFTER_TOOLS`. Dynamic providers can observe committed state changes. |
| `commitNext` | No persistence. Retain run-local usage, profile, last assistant and pending gate for the next phase. | Synchronously publish the corresponding continuing checkpoint using §5.1. Set or clear the active assistant, step and handoff fields as required. Do not write over an existing block, suspension or terminal outcome. |

The two `accept` implementations call the same ordered guardrail evaluator. Parameterize the guard selection and metadata merge at that boundary. Direct keeps command IDs through `Modify`. Durable restores the trusted `openhusky.durable.*` fields and steering marker from the claimed input. Keep `Allow`, sequential `Modify`, first `Block`, null-result failure and `GuardrailTriggered` order. For an accepted initial input, share the reset and `TurnStarted` sequence with explicit source eligibility (§6). The host owns persistence and parallel launch. Use the executor's guardrail flags only in the shared classifier. Host implementations receive the disposition and preserve event and append ordering.

### 4.4 Shared decisions and envelope exits

Use package-private static methods on the loop or a single final `TurnDecisions` class while both old callers still exist. Useful pure signatures are `RunTerminationReason budgetStop(long tokens, long limit, Instant deadline, Instant now)` (null when open), `RunTerminationReason textReason(boolean doomBroken, StopReason stop)` and `boolean allEndTurn(List<ContentBlock.ToolCallBlock> calls, ResolvedToolCatalog catalog)`. Use the existing `QuotaPolicy` records, estimator and abortable delay directly.

- Compute a Direct deadline once per run from its start and positive duration. Durable stores its deadline once before reasoning. Disabled limits stay disabled. Estimate the current projection plus any staged message exactly once. Apply the configured max-output override before model defaults. Skip all quota-specific work when disabled.
- Acquire once per Direct run or eligible Durable attempt, after any pre-start abort check and before the inline approval claim. Preserve Direct parent/subagent fields and Durable source. Reject null leases and decisions. Reuse the bounded throttle loop, cap each delay by remaining duration, remove the abort listener and preserve interrupt status. After 16 waits a further throttle emits `THROTTLE_EXHAUSTED`. Preserve `retryAfter`. Release each acquired lease once in `finally`, including pre-start failure. Preserve each caller's current usage summary and release-failure isolation. Keep quota report timing at the existing `StepUsageRecorder`.
- Direct maps `Waiting` to `SUSPENDED_WAITING_APPROVAL`, `Denied` to `QUOTA_EXCEEDED`, and `End` to the existing result and events. `MAX_STEPS` ends the current turn. Run budgets, guardrail block, suspension, abort and quota denial stop the outer drain. Maintain the existing distinction between pre-start acquisition exceptions and step denial.
- Durable maps `Waiting` to a suspension checkpoint with the actual pending entry ID, `Denied` to retry or cleanup, and ordinary `End` to a saved `FINALIZATION_PENDING` followed by finalization. An already checkpointed block uses that checkpoint verbatim. `AttemptExit` passes through unchanged. Never infer terminal success from an empty batch, a missing result or an aborted signal.

## 5. Durable recovery, write ordering and failure paths

### 5.1 Ownership and exhaustive entry mapping

Use [ContinuationPhase](../../core/openhusky-core/src/main/java/dev/openhusky/core/durable/ContinuationPhase.java) and [ContinuationCheckpoint](../../core/openhusky-core/src/main/java/dev/openhusky/core/durable/ContinuationCheckpoint.java) for recovery. JDBC persists the enum name in `continuation_phase`. All workers sharing a queue must use the same names. Use an exhaustive Java 17 enum switch with no default for recovery dispatch. The four kernel phases are a projection of runnable work. Several persisted phases require **zero** reasoning.

1. The runtime claims the reserved FIFO head and lease together. Bind the request to `turnId`, session, `executionIncarnation`, `ownerInstanceId`, `executionGeneration` and `leaseFencingToken`. Store and journal running writes require that ownership and `RUNNING`. Fenced session appends use the session token. Never substitute generation for the token. Reuse the existing backend clock, lock order, epoch advancement and reclaim checks.
2. Verify access and branch integrity. If there is no anchor, create a missing header using the persisted owner. Otherwise require the anchor in the active window or the full branch of its leaf after compaction. A missing session or divergent branch returns `SESSION_QUARANTINED` with `SESSION_BRANCH_DIVERGED`. Never repair by resetting to an empty session.
3. Preserve the runtime's resolver skip for cleanup, finalization and terminal entries. Rehydrate model/client/policy from options, model changes, effective IDs and profiles only on eligible paths. Keep the attempt emitter, `RunStarted`, `TurnRecovered` on generation > 1, stale-command recovery and linked controller. Persist the initial positive deadline once. Do not acquire a reasoning quota lease for cleanup, finalization or terminal entry.
4. At the original phase boundaries check ownership loss and forced shutdown, cooperative yield eligibility and cancellation. Redirect saved guardrail blocks in model, tool or post-batch phases to finalization. Store-side cancellation precedence still applies if the request races the attempted transition.

| Persisted phase | Evidence and owner | Action and next boundary |
|---|---|---|
| `PROCESS_INPUT_PENDING` | Host checks saved decision and matching tagged `INITIAL_USER` after the anchor. | Block → finalization. Reuse committed input without guard evaluation or another human-turn event. Otherwise decode sanitized input and enter `PROCESS_INPUT`. Append allowed input once, then save `CALL_MODEL_PENDING`. |
| `CALL_MODEL_PENDING` | `enter(CALL_MODEL)` inspects the matching suffix for assistant, refusal, block and late commands before fresh work. | Apply §5.2. Committed calls → `EXECUTE_TOOLS_PENDING`. Late input → `CALL_MODEL_PENDING`. Final text, limits or block → `FINALIZATION_PENDING`. |
| `EXECUTE_TOOLS_PENDING` | `enter(EXECUTE_TOOLS)` and `executeBatch` locate the assistant, subsequent block/tool message, matching pending approval and per-assistant journal. | Block → finalization. Reuse completed batch, including outstanding steering. A pending decision routes to approval handling. Otherwise apply §5.3. Save `ROUTE_AFTER_TOOLS_PENDING` or return approval/unknown suspension. No additional model charge. |
| `APPROVAL_PENDING` | Durable wrapper reads the decision by session and approval ID. A suspended head normally remains unclaimable. | Missing → re-park with `SUSPENDED_WAITING_APPROVAL`. Cancelled → cancel cleanup. Decided → `APPROVAL_DECISION_READY`. |
| `APPROVAL_DECISION_READY` | Wrapper finds the current pending entry or original pending record by ID, then checks decision and journal before execution. | Apply §5.4. A second pending approval can re-park. A blocking call → `UNKNOWN_EFFECT_PENDING`. Clear resolved approval and save `EXECUTE_TOOLS_PENDING` for the same assistant. |
| `UNKNOWN_EFFECT_PENDING` | Wrapper scans **all** journal rows for the active assistant using the saved recovery policy. | Any blocking `DISPATCHED` or `UNKNOWN` → re-park `SUSPENDED_UNKNOWN_EFFECT`. Otherwise clear the unknown ID and save `EXECUTE_TOOLS_PENDING`. No model or tool while blocked. |
| `ROUTE_AFTER_TOOLS_PENDING` | Host acknowledges landed commands and reconstructs assistant, tool message, steering, handoff and any block. | Block → finalization. Otherwise enter `ROUTE_AFTER_TOOLS`. Eligible early completion → finalization. Else process eligible injection, clear active step/assistant/handoff target, keep active profile/count and save `CALL_MODEL_PENDING`. |
| `FINALIZATION_PENDING` | Wrapper uses the saved reason, final text, history policy, blocked IDs and tagged history. | Repair missing history only, cancel targeted commands, preserve event rules and return a terminal checkpoint. Runtime atomically commits completion and releases the head, subject to cancellation. |
| `CANCEL_CLEANUP_PENDING` | Wrapper inspects matching approval, branch and journal under lease. | Run §5.5. Return cancelled only after closure. Requeue failed cleanup or quarantine on exhaustion. |
| `FAILURE_CLEANUP_PENDING` | Same evidence plus sanitized pending error and cleanup count. | Run §5.5. Preserve cause and return permanent failure only after closure. Cancellation can supersede failure. |
| `TERMINAL` | Store normally excludes this phase from claims. | Preserve bridge pass-through of saved reason/text. No model, tools, quota, new history or second logical terminal event. |

**Checkpoint publication.** Retain the synchronous `persistCheckpoint` contract for continuing phases, deadline, irreversible block, cleanup entry and ordinary finalization. Call `request.turnStore().updateCheckpoint(turnId, ownership, next, request.nowSupplier().get())`, take the **returned** checkpoint, update the local latest reference and call `onCheckpointUpdated` with the returned record when present. The heartbeat depends on this notification. On an ambiguous failure reload the authoritative checkpoint for the same incarnation before classifying/requeueing. Never rewind to the original claim or adopt a replacement turn.

**Outcome publication.** Suspension checkpoints travel in `ExecutionOutcome` to the runtime's single `TurnStore.suspend` operation. Yield, retry, quarantine and terminalization likewise use their existing store operations. Avoid an intermediate save of `TERMINAL` while the turn is still running. Emit committed-outcome notifications using the store's actual result, including a competing cancellation. Preserve the attempt-ended callback, heartbeat shutdown, nudge unsubscribe, controller close and lease handoff rules in the worker's `finally`.

### 5.2 Input, model and guardrail boundaries

**W0, initial input.** On acceptance, append a fenced `INITIAL_USER` with turn and incarnation, then save its entry ID, active profile, `ALLOW` and next phase. If the append succeeds and the save fails, recover the entry by provenance. Never append the raw blocked prompt. Keep the existing non-sticky profile reset before the allowed user entry.

**Before the LLM.** Treat `activeStepInProgress=true` as an in-flight indication, never as an instruction to increment counters. In `invoke`, set it on the Durable host's working checkpoint builder before the call, leaving both counters unchanged. Keep the acknowledged checkpoint unchanged. Both `stepInTurn + 1` and `totalSteps + 1` are prospective. A `CALL_MODEL_PENDING` checkpoint with either flag value and no committed response retries the same prospective index after normal limits and quota checks. No new pre-call write or speculative charge is required. The persisted tool-phase marker stays true until the step's batch is resolved. This preserves the V5 write sequence and handles a pre-marked entry without spending the last allowed step twice.

**W1, assistant committed before its checkpoint.** Tag the assistant with `openhusky.durable.turnId`, `executionIncarnation`, `step`, `kind=ASSISTANT` and the doom-loop marker when applicable. Use the executor's preallocated entry ID. After append, fold reported usage, recorded cost and effective model/provider IDs into the working checkpoint. With calls, synchronously save `EXECUTE_TOOLS_PENDING`, assistant ID, counters and `activeStepInProgress=true` **before** invoking any tool. Without calls, handle late steer/inject or finalization before the next checkpoint.

Recovery scans after `lastCommittedEntryId` using **both** turn and incarnation. For a committed response compute `newStep = max(cp.stepInTurn(), taggedStep)` and `delta = newStep - cp.stepInTurn()`. Retain the existing missing-step fallback of the next index. Add `delta` to total steps and apply stored message usage once only if positive. Do not replay `StepStarted`, provider, usage recorder or eager tasks. Preserve the last saved cost and routing when a message lacks that evidence. V5 does not guarantee reconstruction of uncheckpointed provider charges. Detect an already landed late `STEER` or `INJECT`, acknowledge its IDs, advance the anchor and continue. Use saved doom-loop metadata and stop reason for recovered final text.

**Irreversible blocks.** Input blocks, including steering and injection, save `FINALIZATION_PENDING`, `GUARDRAIL_BLOCKED`, exact replacement or null, code/reason, history decision and `blockedCommandIds` before command acknowledgment or history. Clear active step, assistant and handoff target. An output block additionally commits the step, usage and cost exactly once before appending a nonempty tagged refusal. Preserve existing recovery of an already committed refusal or redacted entry. Never issue tools from blocked output.

| Saved decision | Idempotent history repair |
|---|---|
| `BLOCK_OMITTED` | No redacted user or refusal entry, even if a fallback was displayed. The checkpoint still proves consumption. |
| `BLOCK_REDACTED` | Append only a missing redacted user and then a missing nonempty refusal. |
| `BLOCK_REFUSAL` | Append only a missing nonempty refusal. Empty output replacement produces no assistant entry. |

Finalization must never substitute a previous assistant's text for an empty blocked answer. Preserve the existing `TurnFinished` suppression for a block before any step, reason-to-stop mapping and attempt-level `RunFinished`. Re-enter finalization without resolving a model.

### 5.3 Tool journal, timeouts and batch closure

The host hook for a batch **injects the existing per-call protocol**. The synchronous ordering below also applies to parallel tasks and approved invocations. No host callback may recompute arguments from the original model JSON after an interceptor has transformed them.

```text
DurableTurnHost.executeBatch
  flushPendingReconciledStatePatches under ownership -> sync window -> refresh snapshot
  inspect journal -> seed ledger -> stop on any blocking unknown
  executeDurableToolBatch(original calls, remaining calls, seeded ledger, ..., durableCtx)
    ToolInvocationRunner / parallel mapper / approved-tool delegate
      interceptors -> final policy -> capture effective arguments and digest
      W2 recordDispatched or casRetryApprovedToDispatched -> external invocation
      W3 recordFinishedAtomic(result, patch, handoff + skips) -> sync window and ledger
  complete ordered results -> W4 append TOOL_BATCH -> apply claimed steering
  commitNext(ROUTE_AFTER_TOOLS) -> save ROUTE_AFTER_TOOLS_PENDING
```

1. Build `ToolInvocationId(turnId, assistantMessageEntryId, toolCallId)`. Keep `ToolInvocationId.computeIdempotencyKey` with session, logical run, assistant entry and call ID. A Durable logical run is the turn ID. Repeated `call_0` in different steps stays distinct. Retain incarnation in ownership, message and patch provenance, never substitute the attempt generation into the downstream key.
2. Seed `COMPLETED`, `FAILED`, `RECONCILED` and `SKIPPED` payloads with `BatchResultLedger.seedMemoizedResult`. Preserve handoff target/count from committed evidence. Execute only untouched or explicitly retryable calls. If all are memoized, build the ordered result directly. If a matching tool message already exists, skip scheduling entirely. A suspension must never append a partial tool message.
3. **W2** occurs at the innermost `ToolInterceptor.Chain` terminal after final policy validation. Save effective JSON, digest, tool name, approval ID, step, policy snapshot and ownership before external execution. Only a trusted read-only `AUTO_RETRY` call without approval, modified arguments or authorized retry can omit this write. It still commits its result. A `RETRY_APPROVED` call must win `casRetryApprovedToDispatched` with the same tool name and effective digest. A failed CAS prevents invocation.
4. Preserve `DurableDispatchState.tryBeginDispatch`, `completeDispatch` and timeout arbitration. Timeout before dispatch prevents execution. During or after write-ahead, a non-auto-retry timeout uses fenced `recordOrMarkUnknown` even when the dispatch row is delayed. A late writer cannot overwrite unknown or finalized evidence. Only durable uncertainty may park an attempt. Never turn an ambiguous mutation into an ordinary failed result.
5. **W3** stays in `ToolInvocationRunner.persistDurableToolFinished` and the existing parallel/approval paths. One fenced `recordFinishedAtomic` operation persists the versioned result, including multimodal content, error, details, modifications and null-valued deletions, optional `StatePatchEntry` and its provenance, and any `HandoffCommitSpec` with `ProfileChangeEntry` and remaining `SKIPPED` rows. Preserve result-before-abort ordering. Only after commit call `recordExternallyCommittedEntry` and `commitExternallyPersistedAndEmit`. A rollback changes neither projection nor success events. Keep pre-dispatch errors and resumed rejections on their existing journal paths.
6. **W4** appends one tagged `TOOL_BATCH` in original call order. Preserve skipped error blocks for every unexecuted call on steering. Process claimed steering, save the latest anchor, handoff count/profile and post-batch phase. Recovery reuses the message, honors landed guardrail or steering evidence and never replays committed tools. Specifically, the baseline existing-message shortcut at lines 930–945 can bypass the journal's handoff reconstruction. If W4 lost the profile checkpoint, use the profile change in the assistant's committed suffix and the handoff result's `toProfile` and `handoffCount` to restore the working routing fields. Reuse the already loaded branch and tool details. Never append a second profile change or increment an already recorded count. Test this window separately from the existing W3 handoff test.
7. Keep `DurableInfrastructureException`, `DurableSessionConflictException`, stale ownership/session writes and unknown-effect signals distinct throughout `ToolInvocationRunner`, the parallel outcome mapper, `ToolBatchExecutor` and `ApprovalCheckpointRecovery`. Close the Durable ledger without persisting an inline aborted batch. Propagate infrastructure failures to the attempt classifier. Direct retains normal aborted-batch closure where currently applicable.

| Journal evidence on recovery | Required action, including approval resume |
|---|---|
| `DISPATCHED` or `UNKNOWN`, snapshot `AUTO_RETRY` | Re-enter through the same invocation identity and downstream key. |
| Same, snapshot `FAIL_TO_MODEL` | Mark dispatched as unknown, preserve the row and seed an uncertain-effect error with `openhusky.uncertainEffect` and `durableIdempotencyKey`. |
| Same, snapshot `SUSPEND_FOR_RECONCILIATION` | Mark dispatched as unknown, emit `TurnSuspendedUnknownEffect`, park with assistant and unknown call ID. Block the entire continuation, including new model calls. |
| Operator decision | Require the existing default-deny reconciliation policy, same authorized incarnation and immutable audit. Resolve as reconciled result, failed, authorized retry or cancellation. Never append session state from the unleased operator request. |

Partial resolution retains the head and the original suspension age until **all** blocking rows clear. On the next lease, atomically flush each unapplied reconciled delta with its patch ID and applied flag. Sync the window after commit and emit `StateDelta`. Cancellation and failure cleanup perform the same flush before closure.

### 5.4 Approvals and two-phase commands

**Approval suspension.** `ToolBatchExecutor.persistSuspendedApproval` appends `PendingApprovalEntry(PENDING)` with the original assistant, call, model/provider, policy fingerprint, remaining calls, ordered completed results, details, modifications and handoff count. Durable includes turn/incarnation. Close the ledger without a partial tool message. A crash before `suspend` is recoverable from that entry.

**Approval resume.** Direct keeps its pre-start decision claim, identical-decision replay, conflict detection, optional control-plane claim and deferred cancellation. It uses `executeResumedPendingTool`, then continues the remaining ledger or skips the suffix after handoff. Durable keeps `recordApprovalAndResume` under the same turn lock as cancellation, with authorization, incarnation, decision kind, modified arguments, grant scope, actor and policy fingerprint. Rejection and cancellation remain distinct.

For `APPROVAL_DECISION_READY`, preserve this order.

1. Match the projected approval to turn and incarnation. If it has advanced to a second ID, use that ID's decision or suspend on it. Never apply the first decision to the next call. If already resolved, recover the original pending evidence from history. If no pending evidence remains, clear the stale approval anchor and return to batch recovery.
2. Read the exact approved invocation's journal **before dispatch**. Memoized rows require only idempotent resolution. For `DISPATCHED` or `UNKNOWN`, ensure resolution and apply the policy table in §5.3. An approved mutation may still need operator reconciliation. Approval alone never authorizes replay.
3. For a genuinely unexecuted call, use `ApprovalCheckpointRecovery.executeResumedPendingTool` with the request approval store and a context carrying the approval ID. Preserve current-policy revalidation, modified-argument validation, `RESOLVED`, `markApplied`, eligible session grant and rejection recording. Recover the persisted decision across a crash between resolution and dispatch or rejection commit. Apply the same CAS to any authorized retry. Respect a journal-committed handoff without appending a second profile change.
4. Save the updated leaf, profile/count and assistant anchor, clear the approval ID and enter batch recovery. The seeded ledger prevents repetition. A `ToolUnknownEffectException` exits immediately through the unknown-effect path.

**Commands.** Keep `PENDING -> IN_FLIGHT(generation) -> COMMITTED`. Direct binds session claims to the lease epoch. Durable binds targeted commands and abort polling to the session, turn and incarnation, and commits claimed IDs with the owner generation. On claim, collect matching landed `consumedCommandIds` and checkpointed `blockedCommandIds` before releasing stale claims. Carry the IDs across guardrail modification. Acknowledge nonempty accepted commands after fenced append, blocked commands after the irreversible decision, and empty claims through the existing empty-input handling. Preserve cancellation of abortable injections and release of retained injections. Terminal cleanup must target only the departing incarnation.

### 5.5 Cancellation, failure cleanup and quarantine

These are repair operations under an authoritative lease. They need access to uncheckpointed history, pending approvals and uncertain external effects. They have no valid next model decision. Keep them in the Durable wrapper, callable both on entry and from the attempt's failure path.

- Only `TurnRecord.isGenuinelyUnstarted()` permits direct queued cancellation (generation zero, initial phase, null anchor). Otherwise save the appropriate cleanup phase before repair. Preserve the pending sanitized error for failure. A cancellation recorded under the turn lock supersedes completion, suspension, yield, retry or reclaim.
- Mark an undecided matching approval cancelled with `markCancelledIfNotDecided`. Append a cancelled pending transition only while it remains active. Refresh the branch. Scan for the current incarnation's last unclosed assistant with calls **even when the checkpoint has no assistant ID**. A subsequent closing tool message prevents another append.
- Flush unapplied reconciled patches for the discovered assistant. Rebuild one ordered result per original call. Preserve memoized content, details and approval modifications. Mark dispatched rows unknown, retain unknowns, and change `RETRY_APPROVED` to `UNKNOWN` with `retrySuperseded` evidence. Include the uncertainty flag and stable key. Untouched calls get a cancelled/failed-before-execution error. Never execute a tool during cleanup.
- Append a fenced `CLEANUP_TOOL_BATCH` only for a dangling batch. Update the latest local anchor after each committed repair, cancel targeted commands and return a terminal checkpoint. The runtime commits `CANCELLED` or `FAILED` and clears the head in the terminal transaction. An interruption before that transaction repeats inspection and skips committed work.
- Increment `cleanupAttempts` on failed cleanup and preserve the phase on retry. Keep the existing limit from the request (default 3), including worker-level failures and stale cleanup reclaim. Below the limit retain the reserved head and back off. At exhaustion call `quarantineSessionAndFailTurn` with `CLEANUP_FAILED_QUARANTINED`, retain the failed head, notify observers and block successors. Never convert a stale fence into a cleanup failure.
- Keep heartbeat renewal during active cancellation/failure cleanup even when the parent signal is aborted. Stop renewal for a cancelled, stuck resolver outside cleanup so the reaper can take over. The synchronous checkpoint callback makes that distinction observable.

### 5.6 Abort and failure routing

| Cause or exit | Required owner action |
|---|---|
| Normal text, successful early end, model truncation, no progress, step/token/duration limit, guardrail block | Preserve the exact reason in the finalization checkpoint. Runtime `markTerminal(COMPLETED)` uses saved text and the terminal checkpoint. |
| `USER_CANCEL` or an ordinary cancellation signal | Enter cancel cleanup. An abort observed during the model/tool stack unwinds to the same owner. Respect a later store-side cancellation even if an outcome was already computed. |
| `COOPERATIVE_YIELD` or requested yield | At a safe continuing boundary return `YIELDED` with the current checkpoint. Finish cleanup/finalization instead of yielding those phases. Runtime `yieldForShutdown` advances the epoch, keeps the FIFO head and applies the existing yield cap, then recovery budget/backoff. |
| `LEASE_LOST`, rejected heartbeat, stale ownership or stale session write | Halt immediately, report stale writer, no further checkpoint, cleanup, yield or terminal write by that owner. Preserve the runtime's stale-outcome catch. |
| `FORCED_SHUTDOWN` | Stop work and heartbeat without an execution outcome write. Retain existing release, stream revocation and expired-head reclaim semantics, including an advanced session epoch while the turn still says `RUNNING`. |
| Step/run quota denial | With retry delay return transient failure. Otherwise save failure cleanup. Throttle exhaustion preserves its delay. Keep queue admission quotas separate from run quota. |
| Transient LLM, rate limit, retryable provider status, infrastructure failure or interrupted block finalization | Preserve existing cause-chain classification and `retryAfter`. Requeue the latest authoritative checkpoint through `requeueForRetry`. The store enforces exhaustion and schedules failure cleanup. |
| Permanent failure, exhausted resolver or retry budget | Preserve `DurableErrorSanitizer`, save failure cleanup and process without needing another model resolution. Preserve the outer worker catch for errors before or after the bridge. |
| Branch divergence or exhausted cleanup | Quarantine and fail under ownership. Preserve failed-head visibility for inspection. |

Keep logical-stream registration, incarnation and generation fencing, writer revocation, span repair and terminal replay in the existing observers. An attempt ending on pause, retry or yield must not close a logical AG-UI run. Keep stale callbacks, retention and replacement-incarnation checks outside the loop.

## 6. Direct versus Durable semantic parity

### 6.1 Common behavior to prove

Add `core/openhusky-core/src/test/java/dev/openhusky/core/runtime/DirectVsDurableParityTest.java`. Give each case two independent sessions and fresh scripted providers/tools with the same agent configuration and principal. Run Direct through public `AgentSession.prompt`. Run Durable through in-memory stores, `autoStart(false)`, `submit` and a bounded number of `processNextTurnOnce()` calls. Use deterministic script boundaries, latches and the existing clock facilities. Resume approvals through the public APIs. No external endpoints or sleeps for ordering.

Compare each path against explicit expectations **and** against the other path. Record provider input, tool names/arguments and counts, ordered message content, exact call/result pairing, projected state and profile, visible final text, termination reason and relevant event order. Normalize run/session UUIDs, timestamps, timing fields and persistence-only provenance in the cross-mode view. Assert the original provenance and idempotency keys separately. Do not normalize away a second invocation, missing result, lost patch, changed answer or reordered user input.

| Common fixture | Required assertions |
|---|---|
| Plain response, `MAX_TOKENS`, doom-loop break | Same final text and reason, number of provider calls, committed steps and reported usage with matching usage fixtures. |
| Sequential and parallel-safe calls, repeated `call_0` across steps | Same ordered results and next model context. One invocation per eligible call. Distinct keys across steps. Do not require a total event order across parallel completions. |
| Unknown/denied tool, malformed arguments, tool failure, state add/delete | No execution for rejected calls. Same error classification, null deletion and projected state. Denied tools remain absent from visible specs. |
| All-success presentation tools, mixed opt-in, error, skip, handoff | Only all eligible successes stop early. Assert provider count, skipped IDs, profile transition and next binding. Use a stable catalog for equivalence. |
| Blocking input modify/block, all history policies, output refusal and empty replacement | Same sanitized model input, persisted visible content, reason and absence of blocked tool dispatch. Verify no previous answer leaks as blocked output. |
| Step limit, exact token boundary, duration reached before a fresh step | No extra provider call. Token precedes duration, duration precedes step limit. Compare one uninterrupted turn under equivalent clocks. |
| Allowed quota and throttle then allow | Same step request indices, staged input counted once, successful report and one release per acquired lease on an uninterrupted run. |
| Late steer, mid-batch steer, eligible inject, blocked command | Same visible order for a single command, correct skipped results, no duplicate consumption. Include a command arriving after model text and before terminal selection. |
| Suspended approval, modified approval, rejection, second approval | Same model-visible results and tool counts across the complete interaction. Compare logical history across Direct runs, independent of envelope counters. |
| Compaction, overflow retry, profile routing and explicit principal | Same protected tool pairs, effective request and access checks. One emergency retry at most per model step. |

### 6.2 Mode-specific behavior to freeze

| Area | Direct | Durable |
|---|---|---|
| Lifetime | One run can contain multiple turns. A resumed approval starts a new run, preserving pending turn/step coordinates. | One logical ID per admitted turn across multiple generations. Follow-ups are FIFO submissions. |
| Eager and parallel input | Eligible eager work can start during streaming. Parallel tripwires retain staging, buffering, retract and abort behavior. | Eager execution disabled. All input guards evaluated synchronously before persistence. |
| Structured output | Codec, schema, validation retries, follow-up prefetch and no-tools finalization preserved. | `submitStructured` throws `UnsupportedOperationException`. |
| Input and quota timing | Initial message staged through the first step quota check. Step denial stops the run. Acquisition failure propagates. | Initial allowed message committed before first step quota. Retry or fail under store policy. Cumulative checkpoint usage and absolute deadline survive claims. |
| Commands and termination | Batch steering continues immediately. Eligible tail follow-up precedes tail injection. Drain, cancellation timing and tail lease reacquisition stay inline. | Post-batch injection may still follow steering when budget permits. Targeted commands survive ownership changes. No inline tail drain. |
| Dynamic configuration | Use live session suppliers, inherited lineage and the step catalog. Non-sticky reset applies to prompt and follow-up. | Rehydrate each eligible attempt and resolve the post-batch catalog against current projection. Reset on resolved `USER_PROMPT` input. Preserve source-specific human-turn accounting. |
| Failure and events | Inline abort closure, public exceptions, `RunResult` and per-run events. | Journal recovery, suspension, bounded cleanup, fencing and logical-stream repair. Attempt events can repeat. Terminal publication is store-authoritative. |

These are compatibility constraints, including differences discovered during the audit. Do not silently align catalog timing, make Durable tripwires speculative or change simultaneous command behavior as part of extraction.

## 7. Incremental migration, verification and rollback

Each phase is independently releasable from the preceding green revision. The core maintainer owns orchestration and removal of transitional code. The cluster maintainer verifies persistence and checkpoint recovery. The release maintainer owns deployment, monitoring and rollback. These are responsibilities for the implementation changes. This design introduces no runtime flag, schema migration, new dependency or deployment prerequisite.

### Phase 1 — Characterize behavior and share decisions

**Entry** — Record the baseline revision, public API signatures, existing test results, Direct store-call traces and Durable checkpoint/journal order. Build the parity matrix and mode-specific tests first. Confirm each new assertion detects its target regression on an isolated failing fixture or a temporary mutation. Keep the original suites intact.

1. Extract budget ordering, text termination, injection eligibility, all-success/end-turn predicates, shared quota operations and abortable delay. Preserve the two envelopes' admission, summary, throttle wake-up and denial behavior.
2. Extract ordered input evaluation and block-policy selection. Keep mode-specific metadata and history commits at their current sites. Leave both drivers in place for this phase.
3. Prepare committed-checkpoint fixtures for all eleven phases, tagged messages, approval decisions, mixed journal rows, blocked commands and null state deletions. Save public backend-visible results, never live clients or credentials.

**Exit** — Parity and differences pass, existing failure suites pass, Direct store counts and Durable write order match baseline. Both callers use the shared decisions. **Rollback** — Revert the extraction. Keep characterization tests and fixtures. No persisted format changed.

### Phase 2 — Run Direct through the explicit kernel

**Entry** — Phase 1 gates are green. Add tests for a nudge during lease release, approval resume with another suspension, quota denial before initial append, a gate blocked during streaming, eager cancellation and structured retries before moving the driver.

1. Replace `executeStepsForTurn` and duplicate resumed post-batch branching with `runTurn` plus `DirectTurnHost`. Keep the existing package-private session entry methods and nested structured result types. Preserve the outer follow-up drain, session approval cache and run envelope.
2. Move Direct resource ownership explicitly. Prove a throwing model, tool, quota policy or listener cannot leak the gate, eager work, signal registration, active reference or lease. Keep the existing external-mutation refresh and compaction behavior.
3. Remove superseded Direct decision records and branches. Durable still uses the original executor and the Phase 1 decisions.

**Exit** — Direct-only suites and parity pass on both JDKs. Compare counts for plain, tool, structured, blocked, resumed and aborted calls to the baseline. Zero incremental session-store reads/writes, zero Durable SPI calls on an unwired runtime, zero checkpoint encoding and no additional tasks. With a durable guard configured, retain exactly the baseline session-mode checks. **Rollback** — Restore the Phase 1 Direct driver. No Durable worker change is involved.

### Phase 3 — Re-root the bridge and retire the duplicated executor

**Entry** — Phase 2 is green. Add recovery tests for each row of §5, including the combined W4 handoff window, recovery with a pre-marked model checkpoint, quota exhaustion, stale approval/command identity and missing checkpoint acknowledgment.

1. Move the metadata literals unchanged to a package-private `TurnMessageMetadata` holder. Update `ControlPlaneBridge.META_CONSUMED_COMMAND_IDS` and the two pending-approval tags in `ToolBatchExecutor`. Preserve existing wire strings, including `openhusky.durable.doomLoopBroken`, `STEER` and `INJECT`.
2. Move branch verification, evidence lookup, checkpoint publication, resolver binding, approval/unknown recovery, cleanup and exception classification into the Durable host and wrapper. Keep `DurableTurnRuntime` as sole worker lifecycle owner. Wire the existing journal context into the unchanged invocation stack.
3. Change only the implementation of `DurableExecutionBridge.executeTurn` to enter the host. Exercise recovery from each saved phase with a new worker using the same checkpoint names. Use isolated store snapshots and scripted effects. Never shadow-run a live turn.
4. Delete `DurableTurnExecutor`, its `PhaseStepResult`, old phase driver and duplicate helpers in the same change. Remove any test-only routing switches, temporary tracing and stale references. Update runtime package documentation, the module README's execution path and RFC-028 cross-reference with the implementation.

**Exit** — All gates below pass, the only continuing model/batch driver is `AgentLoop`, and no obsolete executor reference remains in production or tests. **Rollback** — Stop workers and roll back to a binary that recognizes the stored phase names. For a development rollback across the rename, switch back to the previous binary and its original store. Preserve the original database, journal, queue heads, approvals and stream rows. Never reset ownership, replay a mutation manually or clear a quarantine to roll back code.

### Verification gates for each phase

Run from the repository root on JDK 17 and 21, using the existing offline fixtures. The focused build is for diagnosis. Require the full reactor before release.

```bash
./mvnw -B -ntp -pl core/openhusky-core,cluster/openhusky-cluster-jdbc -am \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=DirectVsDurableParityTest,DurableTurnEngineFaultInjectionTest,DurableTurnHardeningStage1Test,DurableIncarnationIsolationTest,JdbcDurableTurnHardeningTest test
./mvnw -B -ntp test
```

Verify the named suites actually ran in their respective Surefire reports. The upstream modules have no matching focused tests. Do not suppress failures or reduce existing assertions.

| Gate | Required evidence |
|---|---|
| Direct and architecture | `AgentRuntimeCoreTest`, `EagerToolExecutionTest`, `StructuredOutputTest`, `InputGuardrailTest`, `OutputStreamGuardrailTest`, `ApprovalResumeAndBudgetTest`, `ApprovalResumeDynamicToolTest`, `QuotaPolicyTest`, `EndsTurnOnSuccessToolTest`, `AgentProfileHandoffTest`, `CommandInjectAndWakeupTest`, `RunWindowStateTest`, `CompactionTest`, `DistributedStatelessRuntimeTest` and reactor ArchUnit checks. |
| [DurableTurnEngineFaultInjectionTest](../../core/openhusky-core/src/test/java/dev/openhusky/core/durable/DurableTurnEngineFaultInjectionTest.java) | W0–W4, distinct repeated call IDs, transformed arguments, approved dispatch crash, final allowed step, unknown reconciliation, handoff, cancellation after uncheckpointed assistant, deadline/compaction and cooperative takeover. |
| [DurableTurnHardeningStage1Test](../../core/openhusky-core/src/test/java/dev/openhusky/core/durable/DurableTurnHardeningStage1Test.java) | Delayed WAL and pre-dispatch timeout in sequential/parallel paths, lost acknowledgments, resolver failure, modified/rejected approval recovery, command and refusal repair, cleanup heartbeat, stuck resolver, quarantine and sanitization. |
| [DurableIncarnationIsolationTest](../../cluster/openhusky-cluster-jdbc/src/test/java/dev/openhusky/cluster/jdbc/DurableIncarnationIsolationTest.java) | Reused IDs across sessions and principals, stale claims, operator decisions, cancellation, stream attachment, retention and terminal repair on both stores. |
| [JdbcDurableTurnHardeningTest](../../cluster/openhusky-cluster-jdbc/src/test/java/dev/openhusky/cluster/jdbc/JdbcDurableTurnHardeningTest.java) | H2 transaction rollback, queue and epoch fencing, adoption, cancellation precedence, cleanup crash budget, forced shutdown and reclaim, stream revocation, clock and checkpoint round trips. |
| Integration and compatibility | `InMemoryDurableStoresParityTest`, `InMemoryTurnStoreHardeningTest`, `JdbcDurableTurnRuntimeIntegrationTest`, `DurableAgUiHardeningTest`, `DurableAgUiLogicalStreamAndHttpTest`, `OtelDurableTurnObserverTest`, `OpenHuskyDurableAutoConfigurationTest`. Compare exported signatures with baseline using JDK `javap -public`, including bridge records, constructors and enum constants. |

For every injected fault, assert persisted phase, counts, anchor, actual invocation count, journal status, history cardinality, ownership and head availability after recovery. Test failures immediately before commit and lost acknowledgment after commit where the two outcomes differ. Use the existing intercepting stores and journal wrappers. The public bridge must also work with a caller-supplied request and no `AgentSession`.

### Release and observation

Canary a compatible V5 worker using normal assignment. Compare existing completed, failed, retried/yielded and stale-writer observations, approval and unknown-effect suspensions, cleanup backlog, oldest suspension age and logical stream closure against the prior revision. Check Direct provider/tool counts and latency under the same workload. Investigate changes against the recorded baseline. Stop promotion on duplicate dispatch, additional Direct I/O, lost command, early head release, stale write, incompatible payload or unexplained sustained regression. Use existing low-cardinality telemetry. Never add prompt, credentials, tool argument, session or turn labels.

Before each merge, check the API diff, `git diff --check`, source references, obsolete helpers, temporary switches, diagnostics, unfinished work markers. Phase 3 ends only when the old driver and migration scaffolding are gone and recovery passes for all eleven phases. No data backfill, V6 conversion, dual writes or scheduled cleanup remain.

## 8. Complexity budget and tradeoffs

- **Code size.** Of the 4,428 baseline lines, much of the Durable executor implements evidence recovery and repair. Keep that code. A planning estimate is 500–800 lines of duplicated orchestration and helpers removed, offset by 250–450 lines of frame, host and adapter code. Report the actual production diff across all moved files separately from tests. A smaller line count cannot justify deleting a persistence boundary.
- **Direct cost.** One run-scoped host and turn-local frame replace existing context and decision objects. Enum transitions require no per-transition checkpoint or event envelope. Reuse live results and lists. Measure store operations with counting delegates and compare allocation samples and elapsed time for repeated scripted runs on the same JDK after warm-up. No new serialization, branch scan, task, thread, network call or store operation on the Direct path. Do not claim zero CPU cost from interface calls without measurement.
- **Readability.** Keep one driver, four phase handlers and one host interface. The host methods correspond to observable differences. Avoid a hook per setter, per event or per journal operation. If the Durable host becomes unwieldy, move the existing cohesive recovery/cleanup routines into a package-private final class. Keep one owner of checkpoint publication.
- **Scope.** Reflection, planning, dynamic switching policies and new termination rules are future consumers of this boundary. This RFC adds none of those features. Durable structured output, speculative durable tools, bytecode replay, a new scheduler, transaction coordinator and storage format remain out of scope.
- **Limits.** Fencing protects OpenHusky writes. An upstream LLM may bill an interrupted request, and a dispatched external operation may already have happened. Keep stable downstream keys and explicit reconciliation. Do not promise exactly-once external delivery or add speculative coordination to simulate it.

The acceptance criterion is one place to change reasoning policy, with the existing Direct fast path and the existing Durable recovery evidence independently verifiable.
