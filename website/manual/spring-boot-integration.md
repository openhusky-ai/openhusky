# Spring Boot 3.x Integration Manual

`openhusky-spring-boot-starter` is an outer Spring Boot 3.x adapter that wires OpenHusky's zero-framework runtime into your Spring application with zero boilerplate — supporting standalone JDBC sessions, multi-provider fallback routing, multi-agent registries, opt-in crash-resilient **Durable Execution (`DurableTurnRuntime`)**, Artifact/Memory/Knowledge stores, MCP, Skills, OTel/Micrometer metrics, and fail-closed DevUI.

## 1. BOM & Starter Dependencies (`0.7.2`)

Import `openhusky-bom` (`0.7.2`) and add `openhusky-spring-boot-starter` plus only the optional modules your application needs:

::: code-group

```xml [Maven]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.7.2</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-spring-boot-starter</artifactId>
    </dependency>
    <!-- Optional modules auto-detected on classpath -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-agui</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-session-jdbc</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-cluster-jdbc</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-otel</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-devui</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-spring-boot-starter")
    implementation("dev.openhusky:openhusky-agui")
    implementation("dev.openhusky:openhusky-session-jdbc")
    implementation("dev.openhusky:openhusky-cluster-jdbc")
    implementation("dev.openhusky:openhusky-otel")
    implementation("dev.openhusky:openhusky-devui")
}
```

:::

::: tip Enable Virtual Threads in Spring Boot 3.2+
On JDK 21+ with Spring Boot 3.2+, enable `spring.threads.virtual.enabled=true` so servlet dispatch aligns end to end with OpenHusky's internal `HuskyExecutors` virtual-thread pools.
:::

## 2. Multi-Provider & Multi-Model Routing (`openhusky.providers.*` & `openhusky.models.*`)

Declare named provider credentials and logical model aliases with automatic `FallbackProvider` cooldown failover and `ModelBindingResolver` support:

```yaml
openhusky:
  default-model: reasoning-primary
  providers:
    openai-prod:
      type: openai-responses
      api-key: ${OPENAI_API_KEY}
      retry-enabled: true
    anthropic-backup:
      type: anthropic
      api-key: ${ANTHROPIC_API_KEY}
    azure-eu:
      type: azure-openai-responses
      base-url: https://acme-eu.openai.azure.com
      auth-bean: azureEntraRequestAuth   # Spring Bean of type RequestAuth
  models:
    reasoning-primary:
      provider: openai-prod
      model: gpt-4.1
      primary: true
      fallback:
        cooldown: 60s
        routes:
          - provider: anthropic-backup
            model: claude-sonnet-4-20250514
          - provider: azure-eu
            model: gpt-4.1
    fast-classifier:
      provider: openai-prod
      model: gpt-4.1-mini
```

Inject `OpenHuskyModelRegistry` anywhere to resolve models dynamically or switch models mid-session (`ModelBindingResolver` is wired automatically so persisted `ModelChangeEntry` switches restore seamlessly across restarts and Pods).

## 3. Multi-Agent Registration (`openhusky.agents.*`)

Define multiple specialized agents sharing providers/models while maintaining distinct system prompts, tool allowlists, permissions, and endpoints:

```yaml
openhusky:
  default-agent: support
  agents:
    support:
      primary: true
      model: reasoning-primary
      system-prompt: "You are Acme's Tier-1 support copilot."
      eager-tool-execution: true
      otel-agent-name: acme-support
      permissions:
        mode: fail-closed
        allow-read-only-tools: true
        require-approval:
          - issue_refund
    billing-auditor:
      model: fast-classifier
      system-prompt: "You audit invoice discrepancies and produce structured reports."
      max-steps-per-turn: 12
      permissions:
        mode: read-only
```

### Targeting Tools & Customizers to Specific Agents

- **`@OpenHuskyTools(agents = { ... })`**: Register Spring beans containing `@Tool` methods. Empty `agents = {}` binds to all agents; explicit names restrict the tools to listed agents only.
- **`NamedAgentRuntimeCustomizer`**: Customize specific `AgentRuntime.Builder` instances (for example, adding `AgentProfile` handoffs, custom `InputGuardrail`s, or `QuotaPolicy`).
- **`OpenHuskyAgentRegistry`**: Inject to look up any runtime (`registry.require("billing-auditor")`).

```java
@Component
@OpenHuskyTools(agents = {"support", "billing-auditor"})
public class InvoiceTools {
    @Tool(name = "lookup_invoice", description = "Fetch invoice line items", readOnly = true,
          mode = ToolExecutionMode.PARALLEL_SAFE)
    public Map<String, Object> lookupInvoice(ToolContext ctx, @ToolParam(name = "invoiceId") String id) {
        return invoiceService.find(ctx.principal().tenantId(), id);
    }
}

@Configuration
public class RuntimeCustomizationConfig {
    @Bean
    NamedAgentRuntimeCustomizer supportGuardrails(QuotaPolicy quotaPolicy) {
        return (agentName, builder) -> {
            if ("support".equals(agentName)) {
                builder.quotaPolicy(quotaPolicy)
                       .inputGuardrail(RegexPiiGuardrail.defaults());
            }
        };
    }
}
```

### Automatic Multi-Agent HTTP Routing (AG-UI & A2A)

When `spring-boot-starter-web` is present alongside `openhusky-agui` or `openhusky-a2a`:
- **AG-UI Direct**: Default agent mounts at `/agui/*`; named agents mount at `/agui/{agent}/run`, `/agui/{agent}/steer`, `/agui/{agent}/follow-up`, `/agui/{agent}/abort`, `/agui/{agent}/approve`, `/agui/{agent}/threads/{threadId}/status`, `/agui/{agent}/runs/{runId}/stream`.
- **AG-UI Durable** *(when `openhusky.durable.enabled=true`)*: Exposes `/agui/turns`, `/agui/turns/{turnId}`, `/agui/turns/{turnId}/events` (alias `/stream`), `/agui/turns/{turnId}/cancel`, `/agui/turns/{turnId}/reconcile`, and durable `/agui/approve` (plus `/{agent}/turns/...` for named agents).
- **A2A**: Default agent mounts at `/a2a` + `/.well-known/agent-card.json`; named agents mount at `/a2a/{agent}` + `/a2a/{agent}/.well-known/agent-card.json`.

::: warning Fail-Closed MVC Auth Gate
Both `openhusky.agui.mvc.allow-anonymous` and `openhusky.a2a.allow-anonymous` default to **`false`**. Register a `SpringAgUiPrincipalResolver` / `SpringA2aPrincipalResolver` bean extracting `Principal` from Spring Security / JWT headers in production.
:::

## 4. Sessions, Cluster & Opt-In Durable Execution (`OpenHuskyDurableAutoConfiguration`)

### Choosing Your Persistence & Execution Tier

- **Single-node durable JDBC** (direct sessions only, no lease/control tables): Set `openhusky.session.store: jdbc` with `openhusky-session-jdbc`.
- **Full stateless multi-Pod Kubernetes cluster**: Set `openhusky.cluster.mode: jdbc` with `openhusky-cluster-jdbc` (activates `JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcEventStreamLog`, and `SIGTERM` graceful drain).
- **Crash-resilient Durable Turn Runtime**: Set `openhusky.durable.enabled: true` (disabled by default). `OpenHuskyDurableAutoConfiguration` wires `DurableTurnRuntime`, `SmartLifecycle` graceful drain, `OtelDurableTurnObserver`, and `DurableAgUiStreamBridge`:
  - When `openhusky.cluster.mode=jdbc`, it automatically consumes `JdbcApprovalStore`, `JdbcTurnStore`, and `JdbcToolExecutionJournal` from `OpenHuskyClusterAutoConfiguration`.
  - Otherwise, it provisions thread-safe in-memory stores (`InMemorySessionLeaseManager`, `InMemoryApprovalStore`, `InMemoryTurnStore`, `InMemoryToolExecutionJournal`) sharing one `SessionLeaseManager` for local dev and tests.

```yaml
openhusky:
  session:
    store: jdbc
  cluster:
    mode: jdbc
    approval-mode: suspend
    lease-ttl: 30s
    graceful-shutdown-timeout: 15s
    schema-auto-init: false   # Manage V1–V5 via Flyway/Liquibase in prod
  durable:
    enabled: true
    worker-enabled: true      # Set false on API-only ingress pods
    max-concurrent-turns: 16
    poll-interval: 100ms
    heartbeat-interval: 10s   # Defaults to lease-ttl / 3 when unset
    default-max-attempts: 3
    default-max-yields: 5
    base-retry-backoff: 1s
    max-retry-backoff: 60s
    max-queued-per-session: 64
    max-queued-per-tenant: 1024
    turn-retention: 7d
    reaper-interval: 5s
    cleanup-interval: 5m
    graceful-shutdown-timeout: 15s
  artifact:
    store: jdbc
    register-toolkit: true
    allow-user-scope: true
    allow-tenant-scope: false
  memory:
    store: jdbc
    namespace: customer-prefs
    register-toolkit: true
    async-ingestion-enabled: true
  knowledge:
    register-toolkit: true
    tool-name: search_knowledge
    default-top-k: 5
    allowed-filter-keys: [product, region]
```

### Durable Extension Beans & `SmartLifecycle` Drain

`OpenHuskyDurableAutoConfiguration` automatically detects and wires optional Spring beans onto `DurableTurnRuntime`:

1. **`TurnReconciliationPolicy`** *(defaults to `denyAll()`)*: Register a `@Bean` enforcing operator RBAC before `reconcileUnknownEffect(...)` can resolve `SUSPENDED_UNKNOWN_EFFECT` turns.
2. **`AdmissionInputSanitizer`**: Synchronous pre-persistence hook running before `openhusky_turns.input_json` is written.
3. **`RunOptionsResolver`**: Protocol-neutral SPI rehydrating per-tenant BYOK `LlmClient`s, `ModelSpec`s, or restricted `PermissionPolicy` on every claimed attempt and resumed HITL turn.
4. **`DurableTurnObserver`**: Any registered observer beans (including the auto-configured `OtelDurableTurnObserver` and `DurableAgUiStreamBridge` when `openhusky-otel` / `openhusky-agui` are present).

```java
@Configuration
public class DurableHooksConfig {

    @Bean
    TurnReconciliationPolicy opsReconciliationPolicy() {
        return (operator, turn, unknownEffect, resolution) ->
                operator.roles().contains("OPS_ADMIN")
                        && operator.tenantId().equals(turn.tenantId());
    }

    @Bean
    RunOptionsResolver durableTenantOptionsResolver(TenantVaultService vault) {
        return ctx -> {
            TenantConfig cfg = vault.loadConfig(ctx.principal().tenantId());
            if (!cfg.hasByokKey()) {
                return RunOptions.empty();
            }
            return RunOptions.builder()
                    .llmClient(LlmClient.of(Providers.openai(cfg.byokApiKey())))
                    .model(ModelCatalog.defaults().require(cfg.preferredModel()))
                    .build();
        };
    }
}
```

On context startup and `SIGTERM`, `OpenHuskyDurableLifecycle` (`SmartLifecycle` at phase `SmartLifecycle.DEFAULT_PHASE - 75`) starts worker polling cleanly and drains in-flight turns via `durableTurnRuntime.shutdownGracefully(gracefulShutdownTimeout)` followed by `close()` — cooperating at step boundaries with `AbortCause.COOPERATIVE_YIELD` without burning `recoveryAttempts`.

When `EventStreamLog` and `openhusky-agui` are on the classpath, `OpenHuskyDurableAutoConfiguration` also wires `DurableAgUiStreamBridge` and attaches both `DurableTurnRuntime` and `DurableAgUiStreamBridge` onto the auto-configured `AgUiRunner`, unlocking durable `/agui/turns` routes and cross-pod `Last-Event-ID` streaming automatically.

::: info Single-Agent Requirement for Auto-Configured `DurableTurnRuntime`
`OpenHuskyDurableAutoConfiguration` auto-wires a `DurableTurnRuntime` bean when a single candidate `AgentRuntime` bean is present (`@ConditionalOnSingleCandidate(AgentRuntime.class)`). In multi-agent Spring Boot deployments, declare custom `DurableTurnRuntime` bean(s) per target runtime via `DurableTurnRuntime.builder(agentRegistry.require("..."))`.
:::

## 5. MCP, Skills & `SystemPromptDecorator` Chaining

```yaml
openhusky:
  mcp:
    session-mode: tenant-scoped-stateful
    auto-refresh: true
    register-resource-tools: true
    include-server-instructions: true
    servers:
      crm:
        transport: http
        url: https://mcp-crm.internal/mcp
        trust-read-only-hint: false
        agents: [support]
  skills:
    locations:
      - classpath:skills
      - file:/etc/openhusky/skills
    append-to-system-prompt: true
```

Both `OpenHuskySkillsAutoConfiguration` and `OpenHuskyMcpAutoConfiguration` compose system prompts via the `SystemPromptDecorator` functional bean chain — so base prompts, `AGENTS.md`, `SkillContextComposer`, MCP `serverInstructions()`, and your custom `SystemPromptDecorator` beans combine deterministically without overwriting each other.

## 6. Observability (OTel & Micrometer `/actuator/prometheus`)

```yaml
openhusky:
  otel:
    enabled: true
    agent-name: acme-support
    content-capture-mode: no-content
    metrics-enabled: true
  metrics:
    micrometer:
      enabled: true   # Auto-enabled when MeterRegistry exists and OTel metrics are inactive
```

Expose `/actuator/prometheus` via Spring Boot Actuator to scrape all 13 low-cardinality runtime metrics plus `openhusky.durable.turns.*` metrics and shared-store gauges (`unknown_effects.active`, `approvals.suspended`, `cleanup_backlog`, `oldest_suspension_age_ms`).

## 7. Fail-Closed Embedded DevUI (`/openhusky-ui`)

Enable DevUI strictly in local/dev profiles (`application-dev.yml`):

```yaml
openhusky:
  devui:
    enabled: true
    path: /openhusky-ui
    allow-remote: false
    read-only: false
```

For remote staging access, set `allow-remote: true`, `read-only: true`, and register a `SpringDevUiPrincipalResolver` bean so only authenticated engineers can inspect sessions.

## Next Steps

- [Durable Quickstart](/durable/quickstart) — Pure-Java and Spring Boot quickstart for `DurableTurnRuntime`.
- [Spring Boot Configuration Reference](/reference/configuration) — Exhaustive table of every `openhusky.*` property and default value.
- [Multi-Tenant SaaS Manual](/manual/multi-tenant-saas) — End-to-end tenant authentication, durable RBAC, BYOK `RunOptions`, and GDPR erasure.
- [Production Handbook](/manual/production-handbook) — Flyway/Liquibase `V1–V5` migrations, MySQL clocks, Kubernetes drain, and PromQL alerts.
