# Queue, Steering & Turn Controls

Durable execution requires deterministic ordering and safe live intervention across stateless pods. OpenHusky enforces strict per-session FIFO queueing in `openhusky_durable_session_queues`, idempotent submission deduplication, and generation-bound two-phase live controls (`steerTurn`, `injectTurn`, `cancelTurn`) via `RunControlPlane`.

## Strict Per-Session FIFO & Reserved Queue Head

Every durable `sessionId` has one anchor row in `openhusky_durable_session_queues`:

- `active_turn_id`: Reserved logical head across **all** non-terminal states (`QUEUED`, `RUNNING`, `SUSPENDED_WAITING_APPROVAL`, `SUSPENDED_UNKNOWN_EFFECT`)—including turns requeued for retry backoff, approval resume, or cooperative yield.
- `next_seq_no`: Monotonically allocated per-session sequence number (`seq_no`) assigned inside the `submit` transaction under a row lock (`FOR UPDATE`), ensuring strict ordering regardless of commit timing across pods.

### Dual-Case Head Discovery (`claimNextRunnable`)

When a worker pod polls `TurnStore.claimNextRunnable(ownerInstanceId, leaseTtl, nowOverride)`, it executes a single-transaction head check and session lease acquisition:

| Queue State | Eligibility Rule | Why It Matters |
| --- | --- | --- |
| **Case 1: Reserved Head** (`active_turn_id != NULL` and `!quarantined`) | Claimable **only** if that exact `active_turn_id` turn has `status = 'QUEUED'` and `next_attempt_at <= dbNow`. | Newer turns (`T2`, `T3`) submitted while `T1` is `RUNNING`, `SUSPENDED_*`, or in retry backoff can **never** bypass `T1`. |
| **Case 2: Idle Session** (`active_turn_id == NULL` and `!quarantined`) | Selects the **absolute minimum `seq_no`** among `status = 'QUEUED'` turns (ignoring `next_attempt_at`), and claims **only** if that minimum-`seq_no` turn satisfies `next_attempt_at <= dbNow`. | A delayed head turn (`T1` scheduled for `runAt = now + 30s`) is **never overtaken** by an immediately due turn (`T2`) submitted behind it. |

The reserved `active_turn_id` is cleared to `NULL` **only** when:
1. The turn commits a `TERMINAL` status (`COMPLETED`, `FAILED`, or `CANCELLED`) **after** session consistency cleanup completes, or
2. A genuinely unstarted `QUEUED` turn (`executionGeneration == 0 && continuationPhase == PROCESS_INPUT_PENDING && lastCommittedEntryId == null`) is cancelled directly.

## Idempotent Submission (`TurnSubmission`)

Submit turns through `DurableTurnRuntime.submit(Principal, TurnSubmission)`:

```java
TurnSubmission submission = TurnSubmission.builder("sess-1001", "Summarize invoice INV-88.")
        .turnId("turn-inv-88")                 // Optional (defaults to UUID; max 96 chars)
        .idempotencyKey("client-req-88-v1")    // Optional (max 128 chars)
        .source("USER_PROMPT")                 // Default "USER_PROMPT"
        .modelId("gpt-4.1")                    // Optional model override
        .providerId("openai")                  // Optional provider override
        .profileId("billing-specialist")       // Optional AgentProfile override
        .metadata(Map.of("channel", "web"))    // Custom metadata (openhusky.* keys rejected)
        .maxAttempts(3)                        // Override runtime defaultMaxAttempts
        .maxYields(5)                          // Override runtime defaultMaxYields
        .nextAttemptAt(Instant.now().plusSeconds(10)) // Optional delayed start
        .build();

TurnRecord record = durableRuntime.submit(principal, submission);
```

### Deduplication & Admission Invariants

- **Authorization before deduplication**: `TurnStore.submit` checks `SessionAccessPolicy` against the authoritative session owner (`SessionHeader` or `openhusky_durable_session_queues.owner_tenant_id` / `owner_principal_id`) **before** checking `(session_id, idempotency_key)` or quotas. Unauthorized callers always get `SessionAccessDeniedException` (`403`).
- **Exact payload digest check**: `TurnSubmission.computePayloadDigest()` hashes canonical JSON of `(sessionId, inputJson, source, modelId, providerId, profileId, metadata)`.
  - Matching `(session_id, idempotency_key)` + identical `payloadDigest` → returns the existing `TurnRecord` without charging a queue quota slot (for any active or retained terminal status).
  - Matching `(session_id, idempotency_key)` + different `payloadDigest` → throws `TurnIdempotencyConflictException` (HTTP `409`).
- **Admission hygiene**: Rejects `turnId.length() > 96`, `idempotencyKey.length() > 128`, reserved `openhusky.durable.*` metadata keys, `maxInputBytes` (default `1 MiB`), `maxMetadataBytes` (default `64 KiB`), and runs synchronous `AdmissionInputSanitizer` prior to persisting `input_json`.
- **Queue quotas (`TurnQuotas`)**: Enforces `maxQueuedPerSession` and `maxQueuedPerTenant` atomically (HTTP `429` when exceeded).
- **v1 scope**: `submitStructured(...)` throws `UnsupportedOperationException` (and `responseFormat`/`structuredOutput` metadata keys fail fast with `STRUCTURED_OUTPUT_NOT_SUPPORTED`).

## Cross-Pod Live Controls (`RunControlPlane`)

While a turn is queued, running, or suspended on any pod, callers can steer, inject context, enqueue follow-ups, or cancel cleanly using an explicit `Principal`:

```java
// 1. Mid-turn steering (interrupts remaining tools in current batch and redirects LLM)
durableRuntime.steerTurn(principal, turnId, "Wait—apply the VIP 15% discount before finalizing.");

// 2. Non-destructive context injection (delivered at next step boundary without dropping tools)
durableRuntime.injectTurn(
        principal, turnId,
        "[Webhook] Carrier confirmed express pickup.",
        "WEBHOOK", Map.of("carrier", "DHL"), false);

// 3. Follow-up turn (queued strictly in FIFO behind active_turn_id)
durableRuntime.submit(principal, TurnSubmission.builder(sessionId, "Also email the receipt.")
        .source("FOLLOW_UP")
        .build());

// 4. Authoritative cancellation (direct if unstarted, or cleanup + CANCELLED if started)
TurnRecord cancelled = durableRuntime.cancelTurn(principal, turnId, "Customer changed mind");
```

### Two-Phase `STEER` & `INJECT` Consumption

Legacy control-plane queues mark rows claimed *before* appending to `SessionStore`, risking silent message loss if the pod crashes mid-step. OpenHusky solves this with **generation-bound two-phase consumption** (`RunControlPlane.ClaimState`) scoped by `(sessionId, targetTurnId, targetIncarnation)`:

1. **`PENDING → IN_FLIGHT(executionGeneration)`**: The worker claims matching `Steer` or `Inject` commands bound to its current `executionGeneration`.
2. **Persist with provenance**: The resulting `Message.UserMessage` (or guardrail refusal/checkpoint `blockedCommandIds`) commits to `SessionStore` stamped with `openhusky.durable.consumedCommandIds`.
3. **`IN_FLIGHT → COMMITTED`**: `RunControlPlane.commitInFlightCommands(...)` finalizes the commands.
4. **Crash recovery (`releaseInFlightForStaleGeneration`)**: On takeover, `DurableTurnHost` collects all `consumedCommandIds` already present in committed session history + `checkpoint.blockedCommandIds()`. Already-landed commands are finalized to `COMMITTED`; unlanded stale `IN_FLIGHT` commands from `claimed_generation < currentGeneration` return to `PENDING` in their original `seq_no` order.

### Cancellation Semantics (`cancelTurn`)

`TurnStore.requestCancel(turnId, expectedIncarnation, actorPrincipalId, reason, nowOverride)` serializes cancellation against suspension, yield, approval resume, and terminalization under the turn row lock:

- **Genuinely unstarted `QUEUED` turn** (`isGenuinelyUnstarted()`): Transitions directly to `CANCELLED / TERMINAL`, clears `active_turn_id = NULL`, and avoids waking any worker.
- **Started `RUNNING` turn**: Sets `cancel_requested = true`, triggers local `AbortCause.USER_CANCEL` and cross-pod `Command.Abort` nudge, and routes to `CANCEL_CLEANUP_PENDING`.
- **`SUSPENDED_WAITING_APPROVAL` or `SUSPENDED_UNKNOWN_EFFECT`**: Atomically marks any undecided `openhusky_approvals` row as `ApprovalDecisionKind.CANCELLED`, transitions to `QUEUED` with `ContinuationPhase.CANCEL_CLEANUP_PENDING` (keeping `active_turn_id`), and lets a worker execute **Idempotent Session Cleanup**:
  - Closes any pending approval entry in `SessionStore` (`CANCELLED`).
  - Scans `SessionStore` after `lastCommittedEntryId` for any dangling `AssistantMessage(tool_calls)` lacking a closing `TOOL_BATCH`, flushes any `RECONCILED` state patches, marks `DISPATCHED`/`RETRY_APPROVED` rows as `UNKNOWN`, and appends an ordered `CLEANUP_TOOL_BATCH` `ToolMessage` so session history always remains valid for future turns.

## Scheduled & Delayed Turns

OpenHusky supports both one-shot delayed turns and cron/interval schedules routed directly into `DurableTurnRuntime`:

- **Delayed turn**: Set `.nextAttemptAt(Instant)` on `TurnSubmission`. The turn enters `QUEUED` immediately (respecting strict FIFO head order) and becomes claimable once `next_attempt_at <= dbNow`.
- **Durable `ScheduleDispatcher` (`ScheduleDeliveryMode.WAKEUP`)**: When configured with `.durableTurnRuntime(durableTurnRuntime)`, `ScheduleDispatcher` reserves one quota unit + `occurrence_at` atomically in `ScheduleStore` (`JdbcScheduleStore` in cluster mode) and submits a deterministic idempotent turn to `DurableTurnRuntime`. Lost submission acknowledgements and expired claims reuse the exact prompt timestamp, idempotency key, and quota reservation without double-firing.

## Retry & Backoff Budgets

| Setting (`DurableTurnRuntime.Builder`) | Default | Behavior |
| --- | --- | --- |
| `defaultMaxAttempts` | `3` | Maximum `recoveryAttempts` for crash reclamation and transient errors (`TransientLlmException`, `RateLimitException`, HTTP `408`/`429`/`5xx`, `DurableInfrastructureException`, `QuotaExceededException` with `retryAfter != null`). |
| `defaultMaxYields` | `5` | Maximum cooperative `shutdownGracefully` yields before overflowing onto `recoveryAttempts` with `baseRetryBackoff`. |
| `maxCleanupAttempts` | `3` | Maximum retries inside `CANCEL_CLEANUP_PENDING` / `FAILURE_CLEANUP_PENDING`; exhaustion quarantines the session (`CLEANUP_FAILED_QUARANTINED`). |
| `baseRetryBackoff` | `1s` | Initial delay for jittered exponential backoff (`base * 2^attempt + jitter`, overridden by explicit `Retry-After` when present). |
| `maxRetryBackoff` | `60s` | Maximum exponential backoff ceiling. |

## Next Steps

- [HITL & Unknown-Effect Reconciliation](/durable/interactions) — Handle human approvals and fail-closed side-effect recovery across pods.
- [Resumable SSE & Events](/durable/events) — Stream durable turn progress across pods with `Last-Event-ID`.
- [Crash Recovery Matrix](/durable/recovery) — Verify exact behavior when cancellations, steers, or crashes race.
