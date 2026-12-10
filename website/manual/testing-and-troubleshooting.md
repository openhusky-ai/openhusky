# Testing, Error Taxonomy & Troubleshooting Manual

OpenHusky is engineered so **100% of your agent logic, guardrails, flows, protocols, and JDBC persistence can be tested deterministically offline** with zero API keys and zero external network calls. This manual covers offline test patterns, the complete exception/HTTP status taxonomy, and production troubleshooting runbooks.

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

### Pattern B: Zero-Side-Effect Cassette Replay & Chaos (`openhusky-eval`)
Export a real session from `OpenHuskyDevUi` (or record with `TrajectoryRecorder`) and replay it offline with `ReplayLlmProvider`, `ReplayToolProvider`, `ReplayToolInterceptor` (`ReplayMissPolicy.FAIL`), and `FaultInjector`:
- Verify that a tool timeout or `503` triggers graceful recovery rather than crashing the run.
- Run declarative `EvalSet` suites in CI with `EvalSetRunner` + `EvalSetDiff` and publish `HtmlEvalReportRenderer.writeDiff(...)` as a CI artifact.

### Pattern C: Testing JDBC Sessions & Cluster Offline with H2
Test `JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcArtifactStore`, and `JdbcMemoryStore` in JUnit 5 using H2 in PostgreSQL or MySQL compatibility mode (zero Docker required):

```java
JdbcDataSource ds = new JdbcDataSource();
ds.setURL("jdbc:h2:mem:husky_pg;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
JdbcSessionStore store = JdbcSessionStore.builder(ds).schemaAutoInit(true).build();
```

### Pattern D: Testing HTTP / SSE Transports Offline
Use the JDK's built-in `com.sun.net.httpserver.HttpServer` bound to `127.0.0.1:0` (ephemeral port) for AG-UI, A2A, MCP Streamable HTTP, and `OpenHuskyDevUi.serve(runtime, 0)` tests. Tag any test that calls real cloud APIs with `@Tag("live")` and guard it with `Assumptions.assumeTrue(...)`.

## 2. Complete Error Taxonomy & HTTP Mapping

| Exception / Termination | HTTP Status (AG-UI / MVC) | Retryable? | Root Cause & Recommended Action |
| --- | --- | --- | --- |
| `RateLimitException` (`openhusky-ai`) | — (handled by `RetryInterceptor`) | **Yes** | Upstream LLM `429`. Handled automatically by `RetryInterceptor` (honors `Retry-After`) and `FallbackProvider` cooldown failover. |
| `TransientLlmException` (`openhusky-ai`) | — (handled by `RetryInterceptor`) | **Yes** | Upstream `5xx`, network reset, or stream idle timeout. Retried by `RetryInterceptor`; tune `streamIdleTimeout` / `streamTotalTimeout` for slow reasoning models. |
| `AuthException` (`openhusky-ai`) | `502` / `RUN_ERROR` | No | Invalid API key or expired `RequestAuth` OAuth token. Verify env vars or token refresh logic. |
| `ContextOverflowException` (`openhusky-ai`) | — (auto-compacted) | Auto | Prompt exceeded `ModelSpec.contextWindow()`. Runtime automatically triggers `StructuredCompactor` and retries the step. |
| `InvalidRequestException` (`openhusky-ai`) | `RUN_ERROR` | No | Malformed schema, unsupported `DocumentBlock` MIME type, or incompatible model parameter. Inspect tool schema & `ModelSpec`. |
| `QuotaExceededException` (`openhusky-core`) | **`429 Too Many Requests`** (`Retry-After`) | After backoff | Tenant exceeded concurrency, RPM, TPM, or daily USD limit (`RunTerminationReason.QUOTA_EXCEEDED`). Respect `Retry-After` header. |
| `SessionAccessDeniedException` (`openhusky-core`) | **`403 Forbidden`** | No | Caller `Principal` violated `SessionAccessPolicy.TENANT_ISOLATED`. Verify JWT `tenant_id` / `sub` extraction. |
| `AgUiAuthException` / `A2aAuthException` / `McpHttpAuthException` | **`401` / `403`** | No | Missing/invalid auth token or unauthorized principal resolver failure. |
| `SessionBusyException` / `ConcurrentRunException` | **`409 Conflict`** | After active run | Another Pod/thread holds the fencing lease and `ConcurrentRunPolicy.REJECT` is active. Switch to `STEER`, `FOLLOW_UP`, or `INTERRUPT` if desired. |
| `PendingApprovalConflictException` / `ApprovalConflictException` | **`409 Conflict`** | No | Approval already resolved/superseded or new prompt arrived under `PendingApprovalPolicy.REJECT`. Check `GET /threads/{id}/status`. |
| `ApprovalNotFoundException` | **`404 Not Found`** | No | Unknown or expired `approvalId`. |
| `StaleSessionWriteException` (`openhusky-session`) | Internal OCC conflict | Internal | Optimistic concurrency write race on session head; usually indicates missing `SessionLeaseManager` in multi-Pod mode. |
| `RuntimeShuttingDownException` | **`503 Service Unavailable`** | Yes (other Pod) | Pod received `SIGTERM` and is draining; load balancer should retry on a healthy Pod. |
| `StructuredOutputException` | `RUN_ERROR` | No | Model failed schema validation after `maxValidationRetries`. Simplify schema, add `@ToolParam` descriptions, or increase retries. |
| `RunTerminationReason.GUARDRAIL_BLOCKED` | `200` SSE (`openhusky:guardrail_triggered`) | No | Blocked by `InputGuardrail` or `OutputStreamGuardrail`. Inspect guardrail `code` and `reason`. |
| `ReplayMissException` (`openhusky-eval`) | Test failure | No | Fail-closed replay detected an unrecorded tool call or mismatched args. Add `ignoreArgPaths(...)` for volatile fields or re-record cassette. |

## 3. Production Troubleshooting Runbooks

### Symptom: Tool Call Denied Unexpectedly
- **Cause**: `AgentRuntime` defaults to `PermissionPolicy.failClosed()`. Also, remote MCP tools default to `trustReadOnlyHint = false`, and `RunOptions` / `AgentProfile` policies are combined via `PermissionPolicy.strictest(...)`.
- **Fix**: Check explicit `allow(...)` patterns (including `mcp__<server>__<tool>` and `transfer_to_<profile>`). Remember `DENY > REQUIRE_APPROVAL > ALLOW`.

### Symptom: Spring Boot Fails Startup with AG-UI / A2A / DevUI Auth Error
- **Cause**: Fail-closed safety gate triggered because `allow-anonymous` is `false` and no `SpringAgUiPrincipalResolver` / `SpringA2aPrincipalResolver` (or `SpringDevUiPrincipalResolver` when `devui.allow-remote=true`) bean is registered.
- **Fix**: Register the appropriate `PrincipalResolver` bean for production, or explicitly set `allow-anonymous: true` **only** in local development profiles.

### Symptom: Cross-Pod `SUSPEND` Approval Fails to Resume with `SessionBusyException`
- **Cause**: Either `lease-ttl` hasn't expired after a crashed Pod, or `ApprovalMode.BLOCKING` was left enabled instead of `ApprovalMode.SUSPEND`.
- **Fix**: Verify `openhusky.cluster.approval-mode=suspend` and `openhusky.cluster.mode=jdbc`, and confirm `JdbcSessionLeaseManager` is active on all Pods.

### Symptom: Streaming Output Appears Delayed (High TTFT)
- **Cause**: Either a slow `BLOCKING` `InputGuardrail` (e.g., an external moderation API) is running before the LLM call, or `bufferOutputUntilParallelGuardrailsPass` is waiting on a slow `PARALLEL_TRIPWIRE`.
- **Fix**: Move classifier guardrails to `ExecutionMode.PARALLEL_TRIPWIRE`, keep regex/keyword guardrails fast (`<1ms`), and monitor `gen_ai.client.operation.time_to_first_chunk` vs. `openhusky.guardrail.triggered.count`.

### Symptom: `Prompt Cache` Hit Rate Drops Suddenly
- **Cause**: Dynamic text (timestamps, retrieved memories, or randomized tool ordering) is being injected into the system prompt on every turn.
- **Fix**: Move dynamic timestamps to user/tool messages (`TimeContextInterceptor` handles this safely), use on-demand `MemoryToolkit` + `SkillToolkit`, and keep `systemPrompt` immutable across turns.

## Next Steps

- [Trajectory Replay & Eval](/integrations/eval) — Turn production bugs into permanent offline regression tests.
- [Embedded DevUI](/integrations/devui) — Visually inspect trace waterfalls, state diffs, and branch trees locally.
- [Production Handbook](/manual/production-handbook) — Review Kubernetes drain and Prometheus alert rules.
