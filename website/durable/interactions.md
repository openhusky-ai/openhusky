# HITL & Unknown-Effect Reconciliation

Durable agents frequently invoke sensitive external mutations—refunds, card charges, ticket escalations, or infrastructure changes. OpenHusky protects these mutations with two complementary mechanisms: **Zero-Secret Cross-Pod Suspended HITL** before dispatch, and **Fail-Closed Unknown-Effect Reconciliation** when a crash or timeout leaves an external call's outcome uncertain.

## Zero-Secret Cross-Pod Suspended HITL (`ApprovalMode.SUSPEND`)

With `ApprovalMode.SUSPEND`, waiting hours or days for a human decision consumes **zero worker threads, zero JVM memory, and zero session leases**:

```text
Pod A (Worker)                        Shared DB                         Pod B (Approver Ingress)
  │                                       │                                       │
  ├─ Tool requires approval               │                                       │
  ├─ Append PendingApprovalEntry          │                                       │
  ├─ TurnStore.suspend(                   │                                       │
  │   SUSPENDED_WAITING_APPROVAL) ───────►│                                       │
  │  (lease released, fencing_token + 1,  │                                       │
  │   active_turn_id retained)            │                                       │
  └─ Virtual thread freed                 │    POST /approve or resumeApproval()  │
                                          │◄──────────────────────────────────────┤
                                          │  Atomic TX:                           │
                                          │   1. Verify SessionAccessPolicy       │
                                          │   2. Insert openhusky_approvals       │
                                          │   3. Status → QUEUED                  │
                                          │      (APPROVAL_DECISION_READY)        │
Pod C (Any Healthy Worker)                │                                       │
  ├─ claimNextRunnable() ────────────────►│                                       │
  ├─ RunOptionsResolver rehydrates        │                                       │
  │  BYOK LlmClient & tools dynamically   │                                       │
  ├─ Verify journal BEFORE dispatch       │                                       │
  └─ Execute tool & resume batch          ▼                                       ▼
```

### Resuming Approvals From Any Pod

Call `DurableTurnRuntime.resumeApproval(Principal, turnId, approvalId, ApprovalDecision)` (or `POST /agui/approve` over HTTP):

```java
// 1. Approve once (exact original arguments)
durableRuntime.resumeApproval(approver, turnId, approvalId, ApprovalDecision.approveOnce());

// 2. Approve once with edited arguments (e.g., capping refund amount)
durableRuntime.resumeApproval(
        approver, turnId, approvalId,
        ApprovalDecision.approveOnceWithModifiedArgs("{\"order_id\":\"ORD-555\",\"amount_usd\":50}"));

// 3. Approve for the rest of the session (persists ApprovalGrantEntry)
durableRuntime.resumeApproval(approver, turnId, approvalId, ApprovalDecision.approveForSession());

// 4. Reject with reason fed back to the LLM
durableRuntime.resumeApproval(approver, turnId, approvalId,
        ApprovalDecision.reject("Refund window expired; offer store credit instead."));
```

### Unified `openhusky_approvals` & Crash Safety

- **Atomic single-table persistence**: `ApprovalStore` (`JdbcApprovalStore` → `openhusky_approvals`) stores `decision_kind` (`APPROVED`, `REJECTED`, `CANCELLED`), `grant_scope` (`ONCE`, `SESSION`), `modified_arguments_json`, `actor_principal_id`, and `policy_fingerprint` in the same transaction that transitions the turn to `QUEUED` (`APPROVAL_DECISION_READY`).
- **Idempotency & conflict guard**: Submitting the exact same decision twice returns the existing `TurnRecord`. Submitting a conflicting decision—or attempting to approve an already `CANCELLED` turn—throws `DurableSessionConflictException` (`409`).
- **Zero-secret rehydration**: Durable tables never persist `LlmClient` credentials or bearer tokens. When any pod claims the resumed turn, `RunOptionsResolver` rehydrates per-tenant clients and policies fresh.
- **Crash-safe `APPROVAL_DECISION_READY`**: Before executing an approved call, `DurableTurnHost` checks `ToolExecutionJournal` for `ToolInvocationId`:
  - If the worker previously crashed *after* the approved tool was dispatched (`DISPATCHED` or `UNKNOWN`), OpenHusky applies `recoveryPolicySnapshot`—transitioning `SUSPEND_FOR_RECONCILIATION` tools to `SUSPENDED_UNKNOWN_EFFECT` instead of blindly re-executing the approved mutation!

## Fail-Closed Unknown Effects (`SUSPENDED_UNKNOWN_EFFECT`)

If a worker crashes (`kill -9`) or hits a network timeout *while* invoking a write tool like `charge_card`, **nobody knows whether the remote gateway processed the request**. Re-running the tool automatically—or passing an error to the LLM so it invents a new tool call—risks charging the customer twice.

OpenHusky prevents duplicate mutations through three layers of defense:

### 1. Step-Unique 69-Char `ToolContext.idempotencyKey()`

Before LLM streaming begins, OpenHusky pre-allocates `assistantMessageEntryId`. Every `ToolContext` computes a canonical, bounded 69-character key via `ToolInvocationId.computeIdempotencyKey(...)`:

```text
"ohv1:" + lowerHex(SHA-256(utf8(sessionId + "\0" + logicalRunId + "\0" + assistantMessageEntryId + "\0" + toolCallId)))
```

In durable mode, `logicalRunId == turnId`, and `assistantMessageEntryId` stays constant across all recovery attempts. Even if an LLM reuses `call_0` on step 1, step 2, and step 3, every tool invocation receives a distinct, collision-free key that downstream payment/order APIs can enforce directly.

### 2. Write-Ahead Journal & `ToolRecoveryPolicy`

`AgentTool.recoveryPolicy()` (or `@Tool(recoveryPolicy = ...)`) declares how a crash or timeout during tool execution is handled:

| `ToolRecoveryPolicy` | Default For | Write-Ahead `DISPATCHED` Row? | Behavior on Crash / Timeout Mid-Execution |
| --- | --- | --- | --- |
| `AUTO_RETRY` | Trusted `readOnly() == true` tools | Skipped (result still memoized on completion) | Automatically re-executed on recovery with the same `ToolInvocationId`. |
| `SUSPEND_FOR_RECONCILIATION` | **All non-`readOnly` tools (fail-closed default)** | **Yes**, persisted at innermost `ToolInvocationRunner` delegate (after `withArguments` transforms & permission checks) | Transitions journal row to `UNKNOWN` and parks turn in `SUSPENDED_UNKNOWN_EFFECT` (`active_turn_id` retained; lease released). |
| `FAIL_TO_MODEL` | Explicit opt-in for low-risk mutations | **Yes** | Marks journal row `UNKNOWN` and feeds a structured error `ToolResult` back to the LLM for model-driven recovery. |

```java
@Tool(
    name = "send_notification_email",
    description = "Send a non-critical notification email.",
    readOnly = false,
    recoveryPolicy = { ToolRecoveryPolicy.FAIL_TO_MODEL } // Explicit opt-in; default is SUSPEND_FOR_RECONCILIATION
)
public ToolResult sendNotification(ToolContext ctx, @ToolParam(name = "to") String to) {
    // ...
    return ToolResult.ok("sent");
}
```

::: tip Clean Infrastructure Failure Escape
When a tool throws `DurableInfrastructureException` (such as a simulated gateway/network crash before a clear response), OpenHusky lets it escape `ToolInvocationRunner`, `ToolBatchExecutor`, and `ApprovalCheckpointRecovery` cleanly without turning it into a `ToolResult.error(...)`, triggering the configured `ToolRecoveryPolicy` or transient retry path.
:::

## Privileged Operator Reconciliation

Inspecting and resolving uncertain effects is gated by **`TurnReconciliationPolicy`**, which is separate from tenant-wide `SessionAccessPolicy` and defaults to **`TurnReconciliationPolicy.denyAll()`** (fail-closed).

```java
// Configure privileged operator policy on DurableTurnRuntime
DurableTurnRuntime durable = DurableTurnRuntime.builder(agentRuntime)
        .reconciliationPolicy((operator, turn, unknownEffect, resolution) ->
                "ops-admin".equals(operator.id()))
        .build();
```

### Four Reconciliation Resolutions (`ReconciliationResolutionType`)

First list blocking unknown effects with `durable.listUnknownEffects(operator, turnId)`, inspect your external payment/system ledger using `unknownEffect.durableIdempotencyKey()`, and apply one of four `ReconciliationResolution` actions:

| `ReconciliationResolutionType` | Factory Method | Journal Transition | Turn Effect |
| --- | --- | --- | --- |
| `SUPPLY_RESULT` | `ReconciliationResolution.supplyResult(JournalResultPayload, auditReason)` | `UNKNOWN → RECONCILED` | Commits the externally verified tool result (and optional `stateDelta`, flushed atomically under the next worker's lease). |
| `ALLOW_RETRY` | `ReconciliationResolution.allowRetry(auditReason)` | `UNKNOWN → RETRY_APPROVED` | Authorizes the worker to CAS `RETRY_APPROVED → DISPATCHED` (verifying `toolName` & `effectiveArgsDigest`) and invoke the tool again. |
| `FAIL_TO_MODEL` | `ReconciliationResolution.failToModel(failureMessage, auditReason)` | `UNKNOWN → FAILED` | Feeds the operator-verified failure message to the LLM as a `ToolResult.error(...)`. |
| `CANCEL_TURN` | `ReconciliationResolution.cancelTurn(auditReason)` | `UNKNOWN` preserved | Immediately transitions the turn to `QUEUED` (`CANCEL_CLEANUP_PENDING`) to close history cleanly as `CANCELLED`. |

```java
List<UnknownEffectInfo> unknowns = durable.listUnknownEffects(opsPrincipal, turnId);
UnknownEffectInfo effect = unknowns.get(0);

// Example: verified in Stripe/ledger via effect.durableIdempotencyKey() that the charge succeeded
ReconciliationOutcome outcome = durable.reconcileUnknownEffect(
        opsPrincipal,
        turnId,
        effect.invocationId(),
        ReconciliationResolution.supplyResult(
                JournalResultPayload.fromToolResult(
                        ToolResult.ok("{\"charged\":true,\"receipt\":\"RCP-9910\"}"), null),
                "Verified receipt RCP-9910 in payment ledger"));
```

Every call appends an immutable audit row (`ReconciliationAuditEntry`) to `openhusky_turn_reconciliation_audit`. If a batch had multiple blocking `UNKNOWN` / `DISPATCHED` tool calls, `outcome.turnResumed()` stays `false` until the final blocking row is reconciled—at which point the turn atomically transitions from `SUSPENDED_UNKNOWN_EFFECT` back to `QUEUED` (`EXECUTE_TOOLS_PENDING`).

## Next Steps

- [Resumable SSE & Events](/durable/events) — Stream approval prompts, recovery notifications, and `Last-Event-ID` replays across pods.
- [Crash Recovery Matrix](/durable/recovery) — See exact failure handling for crashes mid-approval and mid-tool dispatch.
- [End-to-End Demo](/durable/demo) — Test both suspended HITL and `charge_card` reconciliation live against `DurableOrderRefundDemoServer`.
