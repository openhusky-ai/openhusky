# Testing, Error Taxonomy & Troubleshooting Manual

OpenHusky `0.7.2` is engineered so **100% of your agent logic, durable crash recovery, guardrails, flows, protocols, and JDBC persistence can be tested deterministically offline** with zero API keys and zero external network calls.

## 1. 100% Offline Test Patterns

### Pattern A: Scripted `LlmProvider` Stubs (Zero Network)
Implement `LlmProvider` directly in JUnit 5 tests to verify multi-step tool calls, state patches, handoffs, guardrails, and streaming chunk boundaries deterministically:

```java
LlmProvider stubProvider = new LlmProvider() {
    @Override public String id() { return "test-stub"; }
    @Override public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) {
        onEvent.accept(new StreamEvent.TextDelta("Order ORD-901 is SHIPPED."));
        return new ChatResponse(
                Message.AssistantMessage.text("Order ORD-901 is SHIPPED."),
                StopReason.END_TURN,
                new TokenUsage(120, 12, 0, 0),
                req.model().id()
        );
    }
};
```

### Pattern B: Durable Fault-Injection & Deterministic Stepping
Use `DurableTurnRuntime.builder(runtime).autoStart(false)` with an injected `Clock`, `processNextTurnOnce()`, `reclaimStaleOnce()`, and `purgeExpiredOnce()` — alongside either in-memory durable stores or `JdbcCluster` backed by H2 in PostgreSQL/MySQL mode — to test crash recovery and unknown-effect reconciliation without flaky `Thread.sleep` loops:

```java
// 1. Test real V1-V5 SQL transactions offline with H2 in PostgreSQL or MySQL compatibility mode
JdbcDataSource ds = new JdbcDataSource();
ds.setURL("jdbc:h2:mem:durable_pg;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
// For MySQL mode: "jdbc:h2:mem:durable_mysql;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"

try (JdbcCluster cluster = JdbcCluster.builder(ds).schemaAutoInit(true).build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(stubProvider))
             .model(testModel)
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .turnStore(cluster.turnStore())
             .toolExecutionJournal(cluster.toolExecutionJournal())
             .approvalStore(cluster.approvalStore())
             .tool(failingWriteTool) // Throws DurableInfrastructureException after DISPATCHED
             .permissionPolicy(PermissionPolicy.failClosed().allow("charge_card").build())
             .build();
     DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
             .autoStart(false)
             .reconciliationPolicy((op, t, u, r) -> "ops-admin".equals(op.id()))
             .build()) {

    TurnRecord submitted = durable.submit(caller, TurnSubmission.text("s-1", "Charge ORD-1"));
    assertTrue(durable.processNextTurnOnce());

    TurnRecord suspended = durable.getTurn(caller, submitted.turnId()).orElseThrow();
    assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, suspended.status());

    // Verify unauthorized operator is rejected (403)
    List<UnknownEffectInfo> effects = durable.listUnknownEffects(caller, submitted.turnId());
    assertThrows(ReconciliationDeniedException.class, () ->
            durable.reconcileUnknownEffect(caller, submitted.turnId(),
                    effects.get(0).invocationId(), ReconciliationResolution.allowRetry("try")));

    // Authorized ops-admin supplies verified result -> turn completes with zero re-execution
    durable.reconcileUnknownEffect(Principal.of("ops-admin", caller.tenantId()),
            submitted.turnId(), effects.get(0).invocationId(),
            ReconciliationResolution.supplyResult(
                    JournalResultPayload.fromToolResult(ToolResult.ok("{\"receipt\":\"RCP-1\"}"), null),
                    "Verified in ledger"));
    assertTrue(durable.processNextTurnOnce());
    assertEquals(TurnStatus.COMPLETED, durable.getTurn(caller, submitted.turnId()).orElseThrow().status());
}
```

### Pattern C: Zero-Side-Effect Cassette Replay & Chaos (`openhusky-eval`)
Export a real session from `OpenHuskyDevUi` (or record with `TrajectoryRecorder`) and replay it offline with `ReplayLlmProvider`, `ReplayToolProvider`, `ReplayToolInterceptor` (`ReplayMissPolicy.FAIL`), and `FaultInjector`:
- Verify that a tool timeout or `503` triggers graceful recovery rather than crashing the run.
- Run declarative `EvalSet` suites in CI with `EvalSetRunner` + `EvalSetDiff` and publish `HtmlEvalReportRenderer.writeDiff(...)` as a CI artifact.

### Pattern D: Testing HTTP / SSE Transports Offline
Use the JDK's built-in `com.sun.net.httpserver.HttpServer` bound to `127.0.0.1:0` (ephemeral port) for AG-UI, A2A, MCP Streamable HTTP, and `OpenHuskyDevUi.serve(runtime, 0)` tests. Tag any test that calls real cloud APIs with `@Tag("live")` and guard it with `Assumptions.assumeTrue(...)`.

## 2. Complete Error Taxonomy & HTTP Mapping

| Exception / Termination | HTTP Status (AG-UI / MVC) | Retryable? | Root Cause & Recommended Action |
| --- | --- | --- | --- |
| `RateLimitException` (`openhusky-ai`) | — (handled by `RetryInterceptor`) | **Yes** | Upstream LLM `429`. Handled automatically by `RetryInterceptor` (`Retry-After`) and `FallbackProvider` cooldown failover. |
| `TransientLlmException` (`openhusky-ai`) | — (handled by `RetryInterceptor`) | **Yes** | Upstream `5xx`, network reset, or stream idle timeout. Retried by `RetryInterceptor` and durable `requeueForRetry`. |
| `AuthException` (`openhusky-ai`) | `502` / `RUN_ERROR` | No | Invalid API key or expired `RequestAuth` OAuth token. Verify env vars or token refresh logic. |
| `ContextOverflowException` (`openhusky-ai`) | — (auto-compacted) | Auto | Prompt exceeded `ModelSpec.contextWindow()`. Runtime automatically triggers `StructuredCompactor` and retries the step. |
| `InvalidRequestException` (`openhusky-ai`) | `RUN_ERROR` | No | Malformed schema, unsupported `DocumentBlock` MIME type, or incompatible model parameter. Inspect tool schema & `ModelSpec`. |
| `QuotaExceededException` / `TURN_QUOTA_EXCEEDED` | **`429 Too Many Requests`** (`Retry-After`) | After backoff | Tenant exceeded concurrency, RPM, TPM, daily USD, or durable queue quota (`TurnQuotas`). Respect `Retry-After`. |
| `SessionAccessDeniedException` (`openhusky-core`) | **`403 Forbidden`** | No | Caller `Principal` violated `SessionAccessPolicy`. Verify JWT `tenant_id` / `sub` extraction. |
| `ReconciliationDeniedException` (`openhusky-core`) | **`403 Forbidden`** | No | Caller failed `TurnReconciliationPolicy` (defaults to `denyAll()`) when calling `reconcileUnknownEffect`. |
| `AgUiAuthException` / `A2aAuthException` / `McpHttpAuthException` | **`401` / `403`** | No | Missing/invalid auth token or unauthorized principal resolver failure. |
| `StaleTurnOwnershipException` (`openhusky-core`) | **`409 Conflict`** | Internal / Reclaim | Worker's `(ownerInstanceId, executionGeneration, leaseFencingToken, executionIncarnation)` was superseded by another pod or reaper. Exiting worker aborts cleanly (`LEASE_LOST`). |
| `DurableSessionConflictException` (`openhusky-core`) | **`409 Conflict`** | No | Inline `AgentSession` mutation attempted on a durable-mode session, or conflicting HITL approval/cancellation race. Route mutations through `DurableTurnRuntime`. |
| `SessionQuarantinedException` (`openhusky-core`) | **`409 Conflict`** | No | Session failed closed (`SESSION_BRANCH_DIVERGED` or `CLEANUP_FAILED_QUARANTINED` after `maxCleanupAttempts`). Inspect `getQuarantineReason(sessionId)` and fork/repair before clearing. |
| `TurnIdempotencyConflictException` (`openhusky-core`) | **`409 Conflict`** | No | Same `(sessionId, idempotencyKey)` reused with a different `payloadDigest`. Use a fresh `idempotencyKey` for a new request. |
| `SessionBusyException` / `ConcurrentRunException` | **`409 Conflict`** | After active run | Another Pod/thread holds the fencing lease and `ConcurrentRunPolicy.REJECT` is active. |
| `PendingApprovalConflictException` / `ApprovalConflictException` | **`409 Conflict`** | No | Approval already resolved/superseded or new prompt arrived under `PendingApprovalPolicy.REJECT`. |
| `ApprovalNotFoundException` / `TURN_NOT_FOUND` | **`404 Not Found`** | No | Unknown or expired `approvalId`, `turnId`, or `JournalEntry`. |
| `StaleSessionWriteException` (`openhusky-session`) | Internal OCC conflict | Internal | Optimistic concurrency write race or stale fencing token on session head. |
| `RuntimeShuttingDownException` / `DurableInfrastructureException` | **`503 Service Unavailable`** | Yes (other Pod) | Pod draining on `SIGTERM` or transient infrastructure outage; retry on a healthy Pod. |
| `StructuredOutputException` | `RUN_ERROR` | No | Model failed schema validation after `maxValidationRetries`. |
| `RunTerminationReason.GUARDRAIL_BLOCKED` | `200` SSE (`openhusky:guardrail_triggered`) | No | Blocked by `InputGuardrail` or `OutputStreamGuardrail`. |
| `ReplayMissException` (`openhusky-eval`) | Test failure | No | Fail-closed replay detected an unrecorded tool call or mismatched args. |

## 3. Production Troubleshooting Runbooks

| Symptom / Error | Likely Root Cause | Concrete Fix |
| --- | --- | --- |
| **`StaleTurnOwnershipException` / `StaleStreamWriteException` spikes** | Long JVM GC pauses exceeding `lease-ttl`, or pod clock mismatch on MySQL. | Tune GC / increase `openhusky.cluster.lease-ttl` (`30s`–`60s`) with `heartbeat-interval <= lease-ttl / 3`, and verify MySQL Connector/J UTC timezone params. |
| **Turn stuck in `SUSPENDED_UNKNOWN_EFFECT`** | A non-`readOnly` tool (`SUSPEND_FOR_RECONCILIATION`) crashed or timed out after `DISPATCHED`, or partial reconciliation left another `UNKNOWN` row in the same batch. | Call `listUnknownEffects(opsPrincipal, turnId)`, check external ledger via `durableIdempotencyKey()`, and resolve **every** blocking row with `reconcileUnknownEffect(...)` using an authorized `TurnReconciliationPolicy` operator. |
| **`DurableSessionConflictException` on `AgentSession.prompt()`** | Once a session receives a durable turn, `openhusky_durable_session_queues.durable_mode` becomes `TRUE` permanently. | Continue interacting with that session via `DurableTurnRuntime` / `/agui/turns`, or `fork()` a new session ID for direct runs. |
| **`SessionQuarantinedException`** | `SESSION_BRANCH_DIVERGED` (parent ancestry mismatch) or `CLEANUP_FAILED_QUARANTINED` (cleanup crashed `maxCleanupAttempts` times). | Inspect `turnStore.getQuarantineReason(sessionId)` and repair/fork the session branch before resuming traffic on a clean session ID. |
| **MySQL lease reclaimed prematurely after deploy** | Mixed-version pods running with mismatched Connector/J `connectionTimeZone` vs. MySQL session timezone, or `SET SESSION` not aligned. | Configure `connectionTimeZone=SERVER&forceConnectionTimeZoneToSession=true` (and UTC `--default-time-zone=+00:00` on MySQL); perform a coordinated cutover rather than rolling mixed timezone versions. |
| **Tool call denied unexpectedly** | `AgentRuntime` defaults to `PermissionPolicy.failClosed()`, and MCP tools default to `trustReadOnlyHint = false`. | Check explicit `allow(...)` patterns (`mcp__<server>__<tool>`, `transfer_to_<profile>`); remember `DENY > REQUIRE_APPROVAL > ALLOW`. |
| **Spring Boot fails startup on AG-UI / A2A / DevUI** | Fail-closed auth gate triggered because `allow-anonymous` is `false` without a `PrincipalResolver` bean. | Register `SpringAgUiPrincipalResolver` / `SpringA2aPrincipalResolver` (or `SpringDevUiPrincipalResolver` for remote DevUI). |
| **Cross-Pod `SUSPEND` approval fails to resume** | `ApprovalMode.BLOCKING` was used instead of `ApprovalMode.SUSPEND`, or `openhusky.cluster.mode=jdbc` was not set. | Set `openhusky.cluster.mode=jdbc` and `openhusky.cluster.approval-mode=suspend`. |
| **Streaming TTFT delayed or Prompt Cache hit rate drops** | Slow `BLOCKING` input guardrail on critical path, or dynamic text mutated into `systemPrompt` every turn. | Move classifier guardrails to `PARALLEL_TRIPWIRE`; keep `systemPrompt` immutable and inject dynamic timestamps via `TimeContextInterceptor`. |

## Next Steps

- [Crash Recovery Matrix](/durable/recovery) — Full W0–W5 crash boundary matrix.
- [Trajectory Replay & Eval](/integrations/eval) — Turn production bugs into permanent offline regression tests.
- [Production Handbook](/manual/production-handbook) — Review MySQL timezone cutover, Kubernetes drain, and Prometheus alerts.
