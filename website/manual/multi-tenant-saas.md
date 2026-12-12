# Multi-Tenant SaaS Architecture Manual

Building a B2B or consumer SaaS agent requires strict boundaries between tenants across every layer: HTTP auth, session history, dynamic tools, MCP sessions, LLM API keys (BYOK), guardrails, quotas, artifacts, memories, RAG retrieval, and GDPR erasure. This manual walks through the complete OpenHusky `0.7.1` multi-tenant architecture.

## Architecture Overview

```text
Incoming HTTPS Request (JWT / OAuth2 / API Key)
        │
        ▼
PrincipalResolver  ──► Principal(id="user-42", tenantId="acme-corp", roles={"analyst"})
RunOptionsResolver ──► RunOptions(BYOK LlmClient?, PermissionPolicy override?, ToolContextKey attrs)
        │
        ▼
┌─────────────────────────────── AgentRuntime Kernel ───────────────────────────────┐
│ 1. QuotaPolicy (concurrency / RPM / TPM / daily USD -> HTTP 429 + Retry-After)    │
│ 2. SessionAccessPolicy.TENANT_ISOLATED (validates tenantId + principalId)         │
│ 3. InputGuardrail (BLOCKING PII redaction + PARALLEL_TRIPWIRE classifier)         │
│ 4. ResolvedToolCatalog (ToolProvider scoped to Principal & ToolContextKey)        │
│ 5. PermissionPolicy.strictest(runtimePolicy, profilePolicy, runOptionsPolicy)     │
│ 6. OutputStreamGuardrail (real-time chunk redaction/masking/abort)                │
└───────────────────────────────────────────────────────────────────────────────────┘
        │                    │                    │                    │
        ▼                    ▼                    ▼                    ▼
  JdbcSessionStore    ArtifactScope /       KnowledgeRequest      MCP Transport
  (tenant-isolated)   MemoryScope (JDBC)    (tenant filter)    (TENANT_SCOPED_STATEFUL)
```

## Step 1: Authenticate & Propagate `Principal` Across Every Protocol

Never trust a `tenantId` or `userId` sent in a JSON request body. Always derive `Principal` from verified authentication credentials (Spring Security `Authentication`, JWT claims, or mTLS) via protocol-specific resolvers:

```java
@Configuration
public class MultiTenantAuthConfig {

    @Bean
    SpringAgUiPrincipalResolver agUiPrincipalResolver() {
        return (HttpServletRequest request, AgUiRunInput input) -> extractPrincipal(request);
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
            throw new AgUiAuthException(401, "Missing or invalid bearer token");
        }
        String userId = jwt.getToken().getSubject();
        String tenantId = jwt.getToken().getClaimAsString("tenant_id");
        Set<String> roles = Set.copyOf(jwt.getToken().getClaimAsStringList("roles"));
        return new Principal(userId, tenantId, roles, Map.of());
    }
}
```

For pure-JDK servers, pass equivalent lambdas to `AgUiJdkHttpHandler.Builder#principalResolver`, `A2aJdkHttpHandler.Builder#principalResolver`, and `McpHttpServer.Builder#principalResolver`.

## Step 2: Enforce Session Isolation & Per-Tenant BYOK `RunOptions`

Keep `SessionAccessPolicy.TENANT_ISOLATED` (the default) enabled on every `AgentRuntime`. Attempting to open, steer, abort, or approve another tenant's session immediately throws `SessionAccessDeniedException`.

To support enterprise **Bring-Your-Own-Key (BYOK)**, per-tenant model routing, or per-tenant permission narrowing, implement `SpringAgUiRunOptionsResolver` (or `AgUiRunOptionsResolver` in pure JDK):

```java
public static final ToolContextKey<String> TENANT_REGION =
        ToolContextKey.of("tenantRegion", String.class, "us-east-1");

@Bean
SpringAgUiRunOptionsResolver runOptionsResolver(TenantVaultService vault) {
    return (HttpServletRequest req, AgUiRunInput input, Principal principal) -> {
        TenantConfig cfg = vault.loadConfig(principal.tenantId());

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

::: warning Security Guarantee on `RunOptions.permissionPolicy`
OpenHusky always combines runtime, profile, and per-run policies via `PermissionPolicy.strictest(...)`. A `RunOptions` override can **restrict** tools for a tenant or role, never grant a tool that the runtime denied.
:::

## Step 3: Per-Tenant Dynamic Tools & `TENANT_SCOPED_STATEFUL` MCP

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

## Step 4: Guardrails & Per-Tenant Quotas (`QuotaPolicy`)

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

For multi-Pod global quota enforcement, implement the 3-method `QuotaPolicy` SPI (`acquireRun`, `checkBeforeStep`, `recordStepUsage` + `releaseRun`) backed by Redis Lua scripts or PostgreSQL counters.

Pair quotas with:
- `RegexPiiGuardrail` (`Mode.REDACT`) on input to scrub PII before it reaches external LLM providers or session logs.
- `KeywordBlocklistGuardrail` / `SlidingWindowBatchOutputGuardrail` on output streams to prevent secret leakage or policy violations.

## Step 5: Fail-Closed Artifacts, Memory & RAG

- **Artifacts**: Use `JdbcArtifactStore` with `ArtifactToolkit.builder(store).allowTenantScope(false)` (default) so users can only inspect artifacts within their own session or user scope.
- **Memory**: Use `JdbcMemoryStore` scoped to `(tenantId, principalId, agentId, namespace)` so tenant A's preferences never surface in tenant B's recall results.
- **RAG (`KnowledgeRetriever`)**: Always bind `request.principal().tenantId()` as a mandatory hard filter in your vector database / Elasticsearch query, and lock down `KnowledgeToolkit.Builder#allowedFilterKeys(...)` so prompt-injected LLM arguments cannot override tenant filter fields.

## Step 6: GDPR / Right-to-Erasure Workflow

When a customer requests data deletion for `(tenantId, principalId)`, execute a clean deterministic erasure job across all stores:

```java
public ErasureReport eraseUserData(String tenantId, String principalId) {
    Principal target = Principal.of(principalId, tenantId);

    // 1. Delete all cross-session long-term memories across all namespaces & agents
    int deletedMemories = memoryStore.deleteByPrincipal(tenantId, principalId);

    // 2. Delete user-scoped and session-scoped artifacts
    int deletedArtifacts = artifactStore.deleteByScope(ArtifactScope.forUser(target));

    // 3. Cancel active schedules & delete all owned sessions
    List<SessionSummary> sessions = sessionStore.list(
            SessionQuery.builder().tenantId(tenantId).principalId(principalId).build());
    int deletedSessions = 0;
    for (SessionSummary s : sessions) {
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

- [Production Recipes](/manual/recipes) — Copy the complete Governed Enterprise SaaS Copilot recipe.
- [Security & Multi-Tenant Isolation](/guide/security-and-multi-tenant) — Review every kernel security primitive in detail.
- [Production Handbook](/manual/production-handbook) — Operate multi-tenant clusters safely in Kubernetes.
