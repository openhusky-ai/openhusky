# Security & Multi-Tenant Isolation

OpenHusky enforces a **defense-in-depth, fail-closed security stack** inside the runtime kernel. Identity, session isolation, tool permissions, human approvals, real-time streaming guardrails, and cross-run tenant quotas are all first-class invariants — never afterthoughts.

## 1. Identity & Session Isolation (`Principal` + `SessionAccessPolicy`)

Every session and tool invocation carries an immutable `Principal` (`id`, `tenantId`, `roles`, `attributes`). By default, `AgentRuntime` uses **`SessionAccessPolicy.TENANT_ISOLATED`**:

| Policy | Rule |
| --- | --- |
| `TENANT_ISOLATED` (default) | Caller must belong to the same `tenantId` **and** match the session owner (`principalId`). Cross-tenant or cross-user access throws `SessionAccessDeniedException`. |
| `PRINCIPAL_ISOLATED` | Matches `principalId` strictly regardless of tenant grouping. |
| `SHARED_TENANT` | Any principal inside the same `tenantId` may access the session (useful for team shared support desks). |
| `OPEN` | Disables ownership checks (development/single-user CLI only). |

## 2. Fail-Closed Tool Permissions (`PermissionPolicy`)

`AgentRuntime` defaults to `PermissionPolicy.failClosed()` — every tool call is **DENIED** unless explicitly matched by an `allow(...)` or `requireApproval(...)` rule.

- **Deny always wins**: `DENY > REQUIRE_APPROVAL > ALLOW`.
- **Safe monotonic narrowing**: Combine runtime defaults, `AgentProfile` policies, and per-run `RunOptions` overrides with `PermissionPolicy.strictest(base, override)` so per-request overrides can **never escalate privileges**.

```java
PermissionPolicy basePolicy = PermissionPolicy.failClosed()
        .allowReadOnlyTools()
        .allow("search_*", "lookup_order")
        .requireApproval("issue_refund", "delete_*")
        .deny("drop_database")
        .build();

// Narrow further for a specific tenant or restricted role:
PermissionPolicy effective = PermissionPolicy.strictest(basePolicy, tenantOverridePolicy);
```

## 3. Human-in-the-Loop Approvals (`BLOCKING` & `SUSPEND`)

When a tool resolves to `REQUIRE_APPROVAL`, OpenHusky supports two execution modes (`ApprovalMode`):

| Mode | How It Works | Ideal For |
| --- | --- | --- |
| `ApprovalMode.BLOCKING` | Pauses the current virtual thread waiting on `ApprovalDecision.Handler` (or `AgUiApprovalBroker`). | Local CLI, single-node apps, short (<30s) interactive approvals. |
| `ApprovalMode.SUSPEND` | Persists a durable `PendingApprovalEntry` in `SessionStore`, releases the Pod thread and session lease, and returns `RunTerminationReason.SUSPENDED_WAITING_APPROVAL`. | Stateless multi-Pod Kubernetes, Slack/email approvals lasting minutes or hours. |

### Argument Editing & Session Grants

Approvers can inspect and **safely modify tool arguments** before resuming execution:

```java
// Approve once with redacted or capped arguments
ApprovalDecision edited = ApprovalDecision.approveOnceWithModifiedArgs(
        Map.of("orderId", "ORD-901", "refundUsd", 50.00) // lowered from $150
);

// Or approve for the remainder of the session / reject with reason:
// ApprovalDecision.approveForSession()
// ApprovalDecision.reject("Exceeds tier-1 refund limit")

RunResult resumed = session.resumeApproval(approvalId, edited);
```

## 4. Input & Streaming Output Guardrails

OpenHusky ships kernel-level guardrails that run without leaking a single blocked token to clients or persisting unsafe prompts when configured:

### `InputGuardrail` (`BLOCKING` & `PARALLEL_TRIPWIRE`)
- **`ExecutionMode.BLOCKING`** (default): Runs synchronously before the LLM call. Can return `Allow`, `Modify` (e.g., PII redaction before the prompt hits the LLM or session log), or `Block` (`RunTerminationReason.GUARDRAIL_BLOCKED`).
- **`ExecutionMode.PARALLEL_TRIPWIRE`**: Runs concurrently alongside the LLM call on a virtual thread (zero added TTFT for classifiers). When `bufferOutputUntilParallelGuardrailsPass(true)` is set (default), outbound deltas are buffered until the tripwire passes; if tripped, the LLM stream aborts immediately.

### `OutputStreamGuardrail` (Real-Time Sliding-Window Redaction / Abort)
Evaluates streaming `TextDelta` (and optionally `ThinkingDelta`) chunks in real time using `ChunkAction` (`Emit`, `Hold`, `Block`) and `FinalAction` (`Pass`, `Rewrite`, `Block`):

- **`RegexPiiGuardrail`** (implements both `InputGuardrail` and `OutputStreamGuardrail`): Detects & redacts emails, phone numbers, Chinese ID cards (checksum-validated), bank cards (Luhn-validated), SSNs, and custom regexes — even when split across SSE chunk boundaries via configurable holdback windows.
- **`KeywordBlocklistGuardrail`** (implements both): Aho-Corasick streaming matcher that masks or blocks forbidden keywords/secrets split across arbitrary chunk boundaries.
- **`SlidingWindowBatchOutputGuardrail`**: Buffers configurable overlapping character windows and calls an external moderation API/LLM asynchronously (`ModerationEvaluator`).

```java
RegexPiiGuardrail pii = RegexPiiGuardrail.builder()
        .mode(RegexPiiGuardrail.Mode.REDACT)
        .build();

KeywordBlocklistGuardrail secrets = KeywordBlocklistGuardrail.builder()
        .keywords("INTERNAL_SECRET_99", "PROD_MASTER_KEY")
        .mode(KeywordBlocklistGuardrail.Mode.MASK)
        .maskText("[REDACTED]")
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .inputGuardrail(pii)
        .outputStreamGuardrail(secrets)
        .build();
```

## 5. Cross-Run Tenant Quotas (`QuotaPolicy` → HTTP `429`)

`QuotaPolicy` (with built-in `InMemoryTenantQuotaPolicy` and SPI for Redis/JDBC implementations) governs concurrency, RPM, TPM, and daily USD spend across runs, background subagents, and scheduled wakeups:

```java
InMemoryTenantQuotaPolicy quota = InMemoryTenantQuotaPolicy.builder()
        .maxConcurrentRuns(4)
        .maxConcurrentSubagentRuns(2)
        .requestsPerMinute(60)
        .tokensPerMinute(100_000)
        .maxDailyCostUsd(25.0)
        .build();
```

When a tenant exceeds any limit, `QuotaPolicy` throws `QuotaExceededException(quotaType, reason, retryAfter)`:
- The runtime emits `AgentEvent.QuotaExceeded` and terminates with `RunTerminationReason.QUOTA_EXCEEDED`.
- AG-UI HTTP/Spring MVC endpoints map it automatically to **HTTP `429 Too Many Requests`** with a standard `Retry-After` header.
- OTel increments `openhusky.quota.exceeded.count{openhusky.quota.type=...}`.

## 6. Fail-Closed Boundaries Across the Ecosystem

Every extension honors the same zero-trust posture:

- **Artifacts (`ArtifactScope`)**: Strict `(tenantId, principalId, sessionId)` check; `allowTenantScope` defaults to `false`.
- **Memory (`MemoryScope`)**: Scoped per `(tenantId, principalId, agentId, namespace)` with one-call GDPR erasure `deleteByPrincipal(tenantId, principalId)`.
- **Knowledge (`KnowledgeToolkit`)**: Always passes caller `Principal` in `KnowledgeRequest`; `allowedFilterKeys` allowlists LLM-supplied filter keys.
- **MCP (`StreamableHttpMcpTransport`)**: Defaults to `SessionMode.TENANT_SCOPED_STATEFUL` (per-principal LRU sessions) and `trustReadOnlyHint = false`.
- **AG-UI / A2A / DevUI**: Spring MVC controllers refuse to start anonymously unless `allow-anonymous: true` is explicitly configured; `OpenHuskyDevUi` binds strictly to `127.0.0.1` and rejects non-loopback or proxy-forwarded traffic (`HTTP 403`) unless `allowRemote(true)` + principal resolver are configured.

## Next Steps

- [Multi-Tenant SaaS Manual](/manual/multi-tenant-saas) — Full end-to-end architecture for authenticating, isolating, metering, and erasing tenant data.
- [AG-UI v1.0 Streaming](/integrations/ag-ui) — Learn how `Principal`, `RunOptions`, HTTP `429`, and HITL approvals flow over HTTP/SSE.
- [Production Handbook](/manual/production-handbook) — Alert on guardrail triggers and quota denials with PromQL.
