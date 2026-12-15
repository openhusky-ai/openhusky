# Checkpoints, Replay & Branching

OpenHusky achieves deterministic crash recovery without Java bytecode replay by pairing an append-only `SessionStore` tree with explicit `ContinuationCheckpoint` boundaries, provenance-tagged `SessionEntry` records, and strict branch-integrity guards.

## What OpenHusky Persists at Each Durable Boundary

### 1. `ContinuationCheckpoint` Fields (`openhusky_turns`)

| Field Group | Persisted Fields | Purpose |
| --- | --- | --- |
| **Phase & Anchors** | `phase` (`ContinuationPhase`), `lastCommittedEntryId`, `activeAssistantEntryId`, `activeApprovalId`, `unknownToolCallId` | Identifies exact phase, last known branch leaf, in-flight assistant batch, and blocking approval/tool ID. |
| **Step & Routing** | `turnIndex`, `totalSteps`, `stepInTurn`, `activeStepInProgress`, `handoffCount`, `activeProfileId`, `effectiveModelId`, `effectiveProviderId` | Tracks exact loop counters and active `AgentProfile` / model binding without re-running completed steps. |
| **Cumulative Budgets** | `inputTokens`, `outputTokens`, `totalTokens`, `totalCostUsd`, `deadlineAt` | Preserves cross-crash token/cost totals and the absolute `maxRunDuration` deadline set once on initial start. |
| **Irreversible Decisions** | `guardrailDecision`, `pendingTerminationReason`, `pendingFinalOutputText`, `pendingErrorCode`, `pendingErrorMessage`, `activeHandoffTargetProfileId`, `cleanupAttempts`, `blockedCommandIds` | Ensures guardrail blocks, final outputs, and cleanup retry budgets never re-evaluate or flip across retries. |

### 2. Reserved `openhusky.durable.*` Entry Metadata

Every session entry written during a durable turn carries reserved provenance tags (rejected/stripped if supplied by external callers):

- `openhusky.durable.turnId` and `openhusky.durable.executionIncarnation` — isolates entries belonging to the exact turn and admission incarnation (even if a client reuses a `turnId` after retention).
- `openhusky.durable.step` — 1-based step index inside the turn (`stepInTurn + 1`).
- `openhusky.durable.kind` — one of `INITIAL_USER`, `GUARDRAIL_REDACTED_USER`, `GUARDRAIL_REFUSAL`, `ASSISTANT`, `TOOL_BATCH`, or `CLEANUP_TOOL_BATCH`.
- `openhusky.durable.consumedCommandIds` — records which two-phase `STEER` / `INJECT` commands landed in `SessionStore` so stale `IN_FLIGHT` claims can be reconciled cleanly.

### 3. Atomic Tool, State & Handoff Commits

`ToolExecutionJournal.recordFinishedAtomic(...)` executes **inside one fenced transaction**:
1. Updates `openhusky_turn_tool_executions` (`COMPLETED` or `FAILED` with versioned multimodal `JournalResultPayload`).
2. If `resultPayload.hasStateDelta()`, appends `SessionEntry.StatePatchEntry` tagged with `(turnId, invocationId, executionIncarnation)` while preserving `null` values as key deletions.
3. If the tool triggered a `HandoffTool`, appends `SessionEntry.ProfileChangeEntry` and marks remaining calls in the same batch as `SKIPPED`.
4. Updates `RunWindowState` and `BatchResultLedger` strictly **post-commit**.

## Phase-by-Phase Resumption Semantics

When a worker claims a turn, `DurableTurnHost` scans `SessionStore` after `cp.lastCommittedEntryId()` for entries matching `(turnId, executionIncarnation)` and resumes deterministically:

### `PROCESS_INPUT_PENDING`
- If a tagged `INITIAL_USER` entry already exists after the anchor (crash after append, before checkpoint save), it is reused without re-running `InputGuardrail`s or emitting a duplicate human-turn event.
- If an `InputGuardrail` blocks the prompt, `DurableTurnHost` writes `FINALIZATION_PENDING` with `GuardrailDecision` (`BLOCK_OMITTED`, `BLOCK_REDACTED`, or `BLOCK_REFUSAL`) and `GUARDRAIL_BLOCKED` **before** appending any history entry.

### `CALL_MODEL_PENDING`
- **No double-charging `maxStepsPerTurn`**: `activeStepInProgress` is only an in-flight hint; `stepInTurn` and `totalSteps` increment strictly *after* `AssistantMessage` commits to `SessionStore`. A crash during the final allowed LLM call retries the same prospective index cleanly.
- If a tagged `ASSISTANT` (or `GUARDRAIL_REFUSAL`) already landed after `lastCommittedEntryId`, recovery reconciles `stepInTurn = max(stepInTurn, taggedStep)`, `totalSteps`, and token usage without re-calling the LLM. A saved response with tool calls resumes at `EXECUTE_TOOLS_PENDING`. A text response continues at `CALL_MODEL_PENDING` if new input arrived, or proceeds to `FINALIZATION_PENDING`.

### `EXECUTE_TOOLS_PENDING` & `ROUTE_AFTER_TOOLS_PENDING`
- If a tagged `TOOL_BATCH` already exists, recovery advances straight to `ROUTE_AFTER_TOOLS_PENDING`.
- Otherwise, `DurableTurnHost` flushes any `RECONCILED` pending state patches under lease, seeds `BatchResultLedger` with memoized `COMPLETED` / `FAILED` / `RECONCILED` / `SKIPPED` entries, handles `DISPATCHED` / `UNKNOWN` per `ToolRecoveryPolicy`, and executes only untouched calls—never charging another LLM step.
- In `ROUTE_AFTER_TOOLS_PENDING`, landed `STEER`/`INJECT` commands commit to `RunControlPlane`, `endsTurnOnSuccess()` is checked (short-circuiting to `FINALIZATION_PENDING` if every tool succeeded and declared it without handoffs/steering), or the loop advances to the next `CALL_MODEL_PENDING`.

### `FINALIZATION_PENDING` & Guardrail History Repair

If a crash occurs after a guardrail blocks input or output, `FINALIZATION_PENDING` repairs only missing entries idempotently without re-invoking models or resolvers:

| Saved `GuardrailDecision` | Idempotent History Repair |
| --- | --- |
| `BLOCK_OMITTED` | Appends neither redacted user message nor refusal entry (the checkpoint proves command consumption). |
| `BLOCK_REDACTED` | Appends only a missing `GUARDRAIL_REDACTED_USER` entry, followed by a missing non-empty `GUARDRAIL_REFUSAL`. |
| `BLOCK_REFUSAL` | Appends only a missing non-empty `GUARDRAIL_REFUSAL` (empty replacement produces no assistant entry). |

Finally, `TurnStore.markTerminal(...)` atomically writes `COMPLETED` (`TERMINAL`), `termination_reason`, `final_output_text`, clears `active_turn_id = NULL`, and releases the lease (`fencing_token + 1`).

## Tree Session Compatibility: Adoption, Isolation, `fork()`, and `rewindTo()`

OpenHusky's tree `SessionStore` supports `fork()`, `rewindTo()`, and `BranchSnapshot` compaction. To keep durable state and branch pointers consistent, OpenHusky enforces strict rules at adoption and runtime:

### 1. Safe Durable Adoption Gate
On the **first** `DurableTurnRuntime.submit(...)` for an existing `sessionId`, `TurnStore.submit` acquires the session lease lock, advances the lease and session epochs together, and inspects the active branch tail in the same transaction **before** setting `durable_mode = TRUE`:
- If an inline run holds an active lease → rejects with `SessionBusyException`.
- If an active inline `PendingApprovalEntry` or an unclosed inline `AssistantMessage(tool_calls)` exists at the leaf → **rejects with `DurableSessionConflictException`** until the inline approval or batch is resolved/cancelled first.

### 2. Mixed-Mode Guard & Branch Integrity
- Once `durable_mode = TRUE` (or `quarantined = TRUE`), all direct inline mutating calls on `AgentSession` (`prompt`, `promptStructured`, `resumeApproval`, `cancelPendingApproval`, `compactNow`, `rewindTo`, `setModel`, `setReasoningEffort`, `setActiveProfile`, `setPermissionPolicy`, and non-durable `deliverInject`) check the durable guard **under the session lease lock** and reject with `DurableSessionConflictException`.
- On every durable worker claim, `DurableTurnHost` verifies that `cp.lastCommittedEntryId()` still lies on the active branch (or full compacted lineage via `SessionStore.getBranch`). If the session was deleted or its branch diverged externally, OpenHusky **fails closed**: marks `quarantined = TRUE`, fails the turn with `SESSION_BRANCH_DIVERGED`, and preserves `active_turn_id` for inspection.

### 3. Branching Safely With `fork()` & Compaction
- **Compaction**: Mid-turn compaction is compatible—when the active window is compacted, branch integrity falls back to `SessionStore.getBranch` to verify ancestry of `lastCommittedEntryId`.
- **`fork()`**: `AgentSession.fork(fromEntryId, newSessionId)` creates an **independent** child `sessionId` without mutating the source session's leaf or queue row. You can safely fork any historical `SessionEntry` from a durable session and run the new branch in Direct Mode or adopt it as a separate durable session.

## Next Steps

- [Crash Recovery Matrix](/durable/recovery) — Review the exact outcome for every crash window W0–W5 and infrastructure failure.
- [Execution Model & Unified Loop](/durable/execution-model) — See how `ContinuationPhase` maps onto `AgentLoop.runTurn`.
- [Deployment & Custom SPI](/durable/deployment) — Configure `turnRetention` and PostgreSQL/MySQL migrations cleanly.
