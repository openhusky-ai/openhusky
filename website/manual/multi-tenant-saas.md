# Multi-Tenant SaaS Architecture Manual

Building a B2B or consumer SaaS agent requires strict boundaries between tenants across every layer: HTTP auth, session history, durable turn queues, operator reconciliation RBAC, dynamic tools, MCP sessions, LLM API keys (BYOK), guardrails, quotas, artifacts, memories, RAG retrieval, and GDPR erasure. This manual walks through the complete OpenHusky `0.7.2` multi-tenant architecture.

## Architecture Overview

```text
Incoming HTTPS Request (JWT / OAuth2 / API Key)
        │
        ▼
PrincipalResolver  ──► Principal(id="user-42", tenantId="acme-corp", roles={"analyst"})
RunOptionsResolver ──► RunOptions(BYOK LlmClient?, PermissionPolicy override?, ToolContextKey attrs)
        │
        ▼
┌─────────────────────────────── AgentRuntime Kernel & Durable Layer ──────────────────────────────┐
│ 1. QuotaPolicy / TurnQuotas (concurrency / RPM / TPM / queue caps -> HTTP 429 + Retry-After)     │
│ 2. SessionAccessPolicy.TENANT_ISOLATED (authoritative check BEFORE dedup/queueing -> HTTP 403)   │
│ 3. TurnReconciliationPolicy (operator-only RBAC for SUSPENDED_UNKNOWN_EFFECT -> HTTP 403)        │
│ 4. InputGuardrail (BLOCKING PII redaction + PARALLEL_TRIPWIRE classifier)                        │
│ 5. ResolvedToolCatalog (ToolProvider scoped to Principal & ToolContextKey)                       │
│ 6. PermissionPolicy.strictest(runtimePolicy, profilePolicy, runOptionsPolicy)                    │
│ 7. OutputStreamGuardrail (real-time chunk redaction/masking/abort)                               │
└──────────────────────────────────────────────────────────────────────────────────────────────────┘
        │                    │                    │                    │
        ▼                    ▼                    ▼                    ▼
  JdbcSessionStore    ArtifactScope /       KnowledgeRequest      MCP Transport
  & JdbcTurnStore     MemoryScope (JDBC)    (tenant filter)    (TENANT_SCOPED_STATEFUL)
```

## Step 1: Authenticate & Propagate `Principal` Across Every Protocol

Never trust a `tenantId` or `userId` sent in a JSON request body. Always derive `Principal` from verified authentication credentials (Spring Security `Authentication`, JWT claims, or mTLS) via protocol-specific resolvers:

```java
@Configuration
public class MultiTenantAuthConfig {

    @Bean
    SpringAgUiPrincipalResolver agUiPrincipalResolver() {
        return request -> extractPrincipal(request);
    }

    @Bean
    SpringA2aPrincipalResolver a2aPrincipalResolver() {
        return (HttpServletRequest request, String method) -> extractPrincipal(request);
    }

    @Bean
    SpringDevUiPrincipalResolver devUiPrincipalResolver() {
        return request -> {
            Principal p = extractPrincipal(request);
            if (!p.roles().contains("PLATFORM_SRE")) {
                throw new SecurityException("DevUI access requires PLATFORM_SRE role");
            }
            return p;
        };
    }

    private Principal extractPrincipal(HttpServletRequest request) {
        JwtAuthenticationToken jwt = (JwtAuthenticationToken) SecurityContextHolder
                .getContext().getAuthentication();
        if (jwt == null || !jwt.isAuthenticated()) {
            throw AgUiAuthException.unauthorized("Missing or invalid bearer token");
        }
        String userId = jwt.getToken().getSubject();
        String tenantId = jwt.getToken().getClaimAsString("tenant_id");
        if (userId == null || tenantId == null || tenantId.isBlank()) {
            throw AgUiAuthException.forbidden("Token missing required tenant_id claim");
        }
        Set<String> roles = Set.copyOf(jwt.getToken().getClaimAsStringList("roles"));
        return new Principal(userId, tenantId, roles, Map.of());
    }
}
```

For pure-JDK servers, pass equivalent lambdas to `AgUiJdkHttpHandler.Builder#principalResolver`, `A2aJdkHttpHandler.Builder#principalResolver`, and `McpHttpServer.Builder#principalResolver`.

## Step 2: Enforce Session Isolation & Per-Tenant BYOK `RunOptions`

Keep `SessionAccessPolicy.TENANT_ISOLATED` (or stricter `PRINCIPAL_ISOLATED`) enabled on every `AgentRuntime`. Attempting to open, steer, abort, or approve another tenant's session immediately throws `SessionAccessDeniedException` (**HTTP `403 Forbidden`**).

### Zero-Secret Cross-Pod BYOK (`RunOptionsResolver`)

In **Durable Mode**, OpenHusky tables (`openhusky_turns`, `openhusky_approvals`, `openhusky_session_entries`) **never persist API keys or `LlmClient` secrets**. Instead, when any worker pod claims a queued turn or resumes a `SUSPENDED_WAITING_APPROVAL` turn via `ApprovalMode.SUSPEND`, `DurableTurnRuntime` invokes `RunOptionsResolver.resolve(ResolveContext)` to rehydrate per-tenant BYOK credentials and policies fresh from your secret vault:

```java
public static final ToolContextKey<String> TENANT_REGION =
        ToolContextKey.of("tenantRegion", String.class, "us-east-1");

@Bean
RunOptionsResolver durableAndWakeupRunOptionsResolver(TenantVaultService vault) {
    return ctx -> {
        TenantConfig cfg = vault.loadConfig(ctx.principal().tenantId());

        RunOptions.Builder opts = RunOptions.builder()
                .toolAttribute(TENANT_REGION, cfg.deployRegion())
                .permissionPolicy(cfg.restrictedToolPolicy()); // Monotonically narrowed via strictest()

        if (cfg.hasByokKey()) {
            LlmClient tenantClient = LlmClient.of(Providers.openai(cfg.byokApiKey()));
            opts.llmClient(tenantClient)
                .model(ModelCatalog.defaults().require(cfg.preferredModel()));
        }
        return opts.build();
    };
}
```

For direct HTTP `POST /agui/run` requests, also register `SpringAgUiRunOptionsResolver` (or `AgUiRunOptionsResolver` in pure JDK) delegating to the same tenant configuration loader.

::: warning Security Guarantee on `RunOptions.permissionPolicy`
OpenHusky always combines runtime, profile, and per-run policies via `PermissionPolicy.strictest(...)`. A `RunOptions` override can **restrict** tools for a tenant or role, never grant a tool that the runtime denied.
:::

## Step 3: Durable Multi-Tenant Isolation & Operator Reconciliation RBAC

When `DurableTurnRuntime` is enabled (`openhusky.durable.enabled=true`), every public method requires an explicit `Principal` and enforces multi-tenant invariants at the storage boundary:

1. **Authoritative Owner Check Before Deduplication (`403 Forbidden`)**: On first durable admission, `TurnStore.submit(...)` records `(owner_tenant_id, owner_principal_id)` on `openhusky_durable_session_queues` (and validates any existing `SessionHeader`). Every subsequent `submit`, `getTurnView`, `cancelTurn`, `resumeApproval`, and SSE `GET /agui/turns/{turnId}/events` verifies `SessionAccessPolicy` **before** checking `(sessionId, idempotencyKey)` or queue quotas — cross-tenant callers receive `SessionAccessDeniedException` (**HTTP `403`**) and cannot probe another tenant's idempotency keys or turn status.
2. **Queue Quotas & Conflict Guards (`429` / `409`)**:
   - `TurnQuotas(maxQueuedPerSession, maxQueuedPerTenant)` enforces atomic per-session and per-tenant queue caps inside `TurnStore.submit(...)`, failing with `TURN_QUOTA_EXCEEDED` / `SESSION_QUEUE_QUOTA_EXCEEDED` / `TENANT_QUEUE_QUOTA_EXCEEDED` (**HTTP `429 Too Many Requests`**).
   - Reusing an `idempotencyKey` with a different payload digest throws `TurnIdempotencyConflictException` (**HTTP `409 Conflict`**).
   - Mixing inline `AgentSession.prompt()` with a durable-adopted session throws `DurableSessionConflictException` (**HTTP `409`**), and corrupted/unrecoverable sessions fail closed with `SessionQuarantinedException` (**HTTP `409`**).
3. **Separate Operator RBAC for `SUSPENDED_UNKNOWN_EFFECT` (`TurnReconciliationPolicy`)**:
   - Reconciling uncertain tool side effects (`reconcileUnknownEffect(...)` / `POST /agui/turns/{turnId}/reconcile`) is a privileged operational action.
   - `TurnReconciliationPolicy` defaults to **`TurnReconciliationPolicy.denyAll()`** (fail-closed) and is evaluated **in addition to** `SessionAccessPolicy`. Regular tenant end users fail with `ReconciliationDeniedException` (**HTTP `403 Forbidden`**).

```java
@Bean
TurnReconciliationPolicy strictOperatorReconciliationPolicy() {
    return (operator, turn, unknownEffect, resolution) -> {
        boolean isOpsAdmin = operator.roles().contains("OPS_ADMIN");
        boolean sameTenant = operator.tenantId().equals(turn.tenantId());
        // Optionally restrict SUPPLY_RESULT vs ALLOW_RETRY to senior SRE roles
        return isOpsAdmin && sameTenant;
    };
}
```

## Step 4: Per-Tenant Dynamic Tools & `TENANT_SCOPED_STATEFUL` MCP

1. **Dynamic `ToolProvider`**: Expose plan-tier or feature-flagged tools per tenant without mutating runtime state:

```java
ToolProvider tenantEntitlementTools = ctx -> {
    if (!entitlements.hasFeature(ctx.principal().tenantId(), "sql_analytics")) {
        return List.of();
    }
    return List.of(sqlAnalyticsTool);
};
```

2. **Multi-tenant MCP**: Always use `StreamableHttpMcpTransport.SessionMode.TENANT_SCOPED_STATEFUL` (or `STATELESS`) with a per-request `McpAuthProvider` that maps `McpRequestContext.principal()` to that tenant's downstream OAuth2/API token. Never use `SHARED_STATEFUL` in a multi-tenant service.

## Step 5: Guardrails & Per-Tenant Quotas (`QuotaPolicy`)

Protect both your downstream LLM budget and tenant data with kernel guardrails and per-tenant tiered limits:

```java
@Bean
QuotaPolicy tenantQuotaPolicy(TenantTierService tiers) {
    return InMemoryTenantQuotaPolicy.builder()
            .limitsResolver(tenantId -> switch (tiers.tierOf(tenantId)) {
                case ENTERPRISE -> new InMemoryTenantQuotaPolicy.TenantLimits(20, 10, 300, 1_000_000, 200.0);
                case PRO        -> new InMemoryTenantQuotaPolicy.TenantLimits(6,  3,  60,  200_000,   25.0);
                default         -> new InMemoryTenantQuotaPolicy.TenantLimits(2,  1,  20,  50_000,    5.0);
            })
            .build();
}
```

For multi-Pod global quota enforcement, implement the `QuotaPolicy` SPI (`acquireRun`, `checkBeforeStep`, `recordStepUsage`, `releaseRun`) backed by Redis Lua scripts or PostgreSQL counters. Exceeding limits returns `QuotaExceededException` (**HTTP `429 Too Many Requests`** with `Retry-After`).

Pair quotas with:
- `RegexPiiGuardrail` (`Mode.REDACT`) on input (and optionally `AdmissionInputSanitizer` before persisting `openhusky_turns.input_json`) to scrub PII before it reaches external LLM providers or database tables.
- `KeywordBlocklistGuardrail` / `SlidingWindowBatchOutputGuardrail` on output streams to prevent secret leakage or policy violations.

## Step 6: Fail-Closed Artifacts, Memory & RAG

- **Artifacts**: Use `JdbcArtifactStore` with `ArtifactToolkit.builder(store).allowTenantScope(false)` (default) so users can only inspect artifacts within their own session or user scope.
- **Memory**: Use `JdbcMemoryStore` scoped to `(tenantId, principalId, agentId, namespace)` so tenant A's preferences never surface in tenant B's recall results.
- **RAG (`KnowledgeRetriever`)**: Always bind `request.principal().tenantId()` as a mandatory hard filter in your vector database / Elasticsearch query, and lock down `KnowledgeToolkit.Builder#allowedFilterKeys(...)` so prompt-injected LLM arguments cannot override tenant filter fields.

## Step 7: GDPR / Right-to-Erasure Workflow

When a customer requests data deletion for `(tenantId, principalId)`, execute a clean deterministic erasure job across all stores:

```java
public ErasureReport eraseUserData(String tenantId, String principalId) {
    Principal target = Principal.of(principalId, tenantId);

    // 1. Delete all cross-session long-term memories across all namespaces & agents
    int deletedMemories = memoryStore.deleteByPrincipal(tenantId, principalId);

    // 2. Delete user-scoped and session-scoped artifacts
    int deletedArtifacts = artifactStore.deleteByScope(ArtifactScope.forUser(target));

    // 3. Cancel active durable turns & schedules, then delete owned sessions
    List<SessionSummary> sessions = sessionStore.list(
            SessionQuery.builder().tenantId(tenantId).principalId(principalId).build());
    int deletedSessions = 0;
    for (SessionSummary s : sessions) {
        durableTurnRuntime.findActiveTurn(s.id()).ifPresent(turn ->
                durableTurnRuntime.cancelTurn(target, turn.turnId(), "GDPR erasure"));
        scheduleDispatcher.cancelAllForSession(s.id());
        deletedArtifacts += artifactStore.deleteByScope(ArtifactScope.forSession(target, s.id()));
        if (sessionStore.delete(s.id())) {
            deletedSessions++;
        }
    }

    return new ErasureReport(deletedSessions, deletedMemories, deletedArtifacts);
}
```

## Next Steps

- [Production Recipes](/manual/recipes) — Copy the complete Crash-Resilient Order Refund and Governed Enterprise SaaS Copilot recipes.
- [Security & Multi-Tenant Isolation](/guide/security-and-multi-tenant) — Review every kernel security primitive in detail.
- [Production Handbook](/manual/production-handbook) — Operate multi-tenant clusters safely in Kubernetes.
