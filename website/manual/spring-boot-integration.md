# Spring Boot 3.x Integration Manual

`openhusky-spring-boot-starter` is an outer Spring Boot 3.x adapter that wires OpenHusky's zero-framework runtime into your Spring application with zero boilerplate — supporting standalone JDBC sessions, multi-provider fallback routing, multi-agent registries, Artifact/Memory/Knowledge stores, MCP, Skills, OTel/Micrometer metrics, and fail-closed DevUI.

## 1. BOM & Starter Dependencies

Import `openhusky-bom` (`0.7.0`) and add `openhusky-spring-boot-starter` plus only the optional modules your application needs:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.7.0</version>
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

## 2. Multi-Provider & Multi-Model Routing (`openhusky.providers.*` & `openhusky.models.*`)

Instead of binding a single provider, declare named provider credentials and logical model aliases with automatic `FallbackProvider` cooldown failover and `ModelBindingResolver` support:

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
- **AG-UI**: Default agent mounts at `/agui/*`; named agents mount at `/agui/{agent}/run`, `/agui/{agent}/steer`, `/agui/{agent}/abort`, `/agui/{agent}/approve`, `/agui/{agent}/threads/{threadId}/status`, `/agui/{agent}/runs/{runId}/events`.
- **A2A**: Default agent mounts at `/a2a` + `/.well-known/agent-card.json`; named agents mount at `/a2a/{agent}` + `/a2a/{agent}/.well-known/agent-card.json`.

::: warning Fail-Closed MVC Auth Gate
Both `openhusky.agui.mvc.allow-anonymous` and `openhusky.a2a.allow-anonymous` default to **`false`**. Register a `SpringAgUiPrincipalResolver` / `SpringA2aPrincipalResolver` bean extracting `Principal` from Spring Security / JWT headers in production.
:::

## 4. Sessions, Cluster, Artifacts, Memory & Knowledge

### Standalone JDBC Sessions vs. Full Multi-Pod Cluster

- **Single-node durable JDBC** (no lease/control tables needed): Set `openhusky.session.store: jdbc` with `openhusky-session-jdbc` on the classpath.
- **Full stateless multi-Pod Kubernetes cluster**: Set `openhusky.cluster.mode: jdbc` with `openhusky-cluster-jdbc` on the classpath (automatically activates `JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcEventStreamLog`, and `SIGTERM` graceful drain).

```yaml
openhusky:
  session:
    store: jdbc
  cluster:
    mode: jdbc
    approval-mode: suspend
    lease-ttl: 30s
    graceful-shutdown-timeout: 15s
    schema-auto-init: false   # Always manage V1-V4 via Flyway/Liquibase in prod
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

Simply define a `KnowledgeRetriever` bean (and optional `MemoryExtractor` bean for async background ingestion) and the starter auto-registers `ArtifactToolkit`, `OutputOffloadToolInterceptor.spillingTo(artifactStore, ...)`, `MemoryToolkit`, `AsyncMemoryIngestionListener`, and `KnowledgeToolkit`.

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

Expose `/actuator/prometheus` via Spring Boot Actuator to scrape all 13 low-cardinality metrics (`gen_ai.client.token.usage`, `gen_ai.client.operation.time_to_first_chunk`, `openhusky.tool.calls`, `openhusky.hitl.approvals.pending`, `openhusky.guardrail.triggered.count`, `openhusky.quota.exceeded.count`, `openhusky.agent.handoffs`, etc.).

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

- [Spring Boot Configuration Reference](/reference/configuration) — Exhaustive table of every `openhusky.*` property and default value.
- [Multi-Tenant SaaS Manual](/manual/multi-tenant-saas) — End-to-end tenant authentication, BYOK `RunOptions`, quotas, and GDPR erasure.
- [Production Handbook](/manual/production-handbook) — Flyway/Liquibase migrations, Kubernetes probes, and PromQL alerts.
