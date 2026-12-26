# `openhusky-spring-boot-starter`

Thin Spring Boot 3.4+ auto-configuration starter for OpenHusky (`dev.openhusky:openhusky-spring-boot-starter`, JDK 17+ compatible; native Virtual Threads auto-enabled on JDK 21+).

`openhusky-core` and all protocol/runtime/extension/cluster modules stay 100% framework-free; this starter sits strictly at the outer integration layer and exposes OpenHusky's native types (`AgentRuntime`, `OpenHuskyModelRegistry`, `OpenHuskyAgentRegistry`, `LlmClient`, `ModelSpec`, `SessionStore`, `PermissionPolicy`, `AgUiRunner`, `A2aTaskRunner`, `ArtifactStore`, `MemoryStore`, `McpToolkit`, `SkillRegistry`, etc.) directly as Spring beans with zero proprietary wrapper abstractions (enforced by `SpringStarterArchitectureGuardrailTest`).

## Installation

Import `openhusky-bom` (`0.7.2` on Maven Central) and add `openhusky-spring-boot-starter`:

```xml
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

    <!-- Optional integrations (auto-configured only when on classpath) -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-session-sqlite</artifactId>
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
        <artifactId>openhusky-mcp</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-skills</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-otel</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-agui</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-a2a</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-devui</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-web</artifactId>
    </dependency>
</dependencies>
```

## Quickstart

### 1. Single-Agent or Multi-Model / Multi-Agent `application.yml` (RFC-023)

Configure a single default provider (`openhusky.provider.*`), or declare multiple named providers, `FallbackProvider` model routes (`openhusky.models.*`), and multiple named `AgentRuntime`s (`openhusky.agents.*`) exposed via `OpenHuskyModelRegistry`, `OpenHuskyAgentRegistry`, `/agui/{agentName}/*`, and `/a2a/{agentName}`:

```yaml
spring:
  threads:
    virtual:
      enabled: true

openhusky:
  providers:
    azure-east:
      type: azure-openai
      base-url: https://my-resource.openai.azure.com
      api-key: ${AZURE_OPENAI_API_KEY:}
    anthropic:
      type: anthropic
      api-key: ${ANTHROPIC_API_KEY:}
  models:
    primary-chat:
      provider: azure-east
      model: gpt-4.1
      primary: true
      fallback:
        cooldown: 60s
        routes:
          - provider: anthropic
            model: claude-sonnet-4-5-20250929
  agents:
    support:
      model: primary-chat
      primary: true
      eager-tool-execution: true
      system-prompt: You are a concise enterprise support agent.
      permissions:
        mode: FAIL_CLOSED
        allow-read-only-tools: true
        require-approval:
          - refund_order
  session:
    store: JDBC # IN_MEMORY | JSONL | SQLITE | JDBC (standalone JDBC without requiring cluster mode)
    jdbc:
      schema-auto-init: false
  artifact:
    store: JDBC # NONE | IN_MEMORY | LOCAL_FILE | JDBC
  memory:
    store: JDBC # NONE | IN_MEMORY | JDBC
  devui:
    enabled: false # Set true in local/dev profiles to mount /openhusky-ui
```

### 2. Declare `@OpenHuskyTools` Beans (AOP / `@Transactional` Safe & Agent-Scoped)

`SpringAnnotatedToolScanner` unwraps CGLIB and JDK dynamic proxy target classes for `@Tool` / `@ToolParam` metadata while invoking through the Spring proxy so `@Transactional`, `@Cacheable`, and custom `@Aspect` advices execute normally. Use `agents = { ... }` to scope tools to specific named agents:

```java
@OpenHuskyTools(agents = { "support" })
public class OrderTools {

    @Transactional(readOnly = true)
    @Tool(description = "Look up order status by ID", readOnly = true)
    public String lookupOrder(@ToolParam(description = "Order ID") String orderId) {
        return "Order " + orderId + ": SHIPPED";
    }
}
```

### 3. Customize `AgentRuntime` & Compose `SystemPromptDecorator`s

Use `AgentRuntimeCustomizer` (applies to all agents) or `NamedAgentRuntimeCustomizer` (targets a specific named agent). Multiple `SystemPromptDecorator` beans (such as Skills and MCP server instructions) compose automatically in order:

```java
@Bean
NamedAgentRuntimeCustomizer supportCustomizer(KnowledgeRetriever retriever) {
    return (agentName, builder) -> {
        if ("support".equals(agentName)) {
            builder.tool(KnowledgeToolkit.tool(retriever));
        }
    };
}
```

### 4. Fail-Closed AG-UI, A2A & Embedded DevUI Spring MVC Bridges

- **AG-UI (`OpenHuskyAgUiMvcController`)**: Mounts `POST /agui/{run,steer,follow-up,abort,approve}`, `GET /agui/runs/{runId}/stream`, `GET /agui/threads/{threadId}/status` (plus per-agent `/agui/{agentName}/*`), maps `QuotaExceededException` to HTTP `429 Too Many Requests` (`Retry-After`), and stays **disabled by default** until you provide a `SpringAgUiPrincipalResolver` bean (or set `openhusky.agui.mvc.allow-anonymous=true` for local dev).
- **A2A (`OpenHuskyA2aMvcController`)**: Mounts `GET /.well-known/agent-card.json` & `POST /a2a` (plus per-agent `/a2a/{agentName}`), disabled by default until you provide a `SpringA2aPrincipalResolver` bean (or `openhusky.a2a.allow-anonymous=true`).
- **DevUI (`OpenHuskyDevUiMvcController`, RFC-026)**: Opt-in via `openhusky.devui.enabled=true` (mounts at `/openhusky-ui`, loopback-only by default; provide a `SpringDevUiPrincipalResolver` bean for authenticated remote access).

### 5. Stateless Multi-Pod Kubernetes Cluster (RFC-014, RFC-018, RFC-019, RFC-024)

Add `openhusky-session-jdbc` and `openhusky-cluster-jdbc` alongside your Spring Boot `DataSource` (PostgreSQL or MySQL). `OpenHuskyClusterAutoConfiguration` and `OpenHuskyJdbcArtifactMemoryAutoConfiguration` auto-wire `JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcEventStreamLog`, `JdbcBackgroundTaskStore`, `JdbcScheduleStore`, `JdbcArtifactStore`, and `JdbcMemoryStore`, while Spring's `SmartLifecycle` drains active runs cleanly on `SIGTERM`.

### 6. Runtime infrastructure and durable execution (`0.7.2`)

Existing per-SPI beans keep their conditional defaults. To supply a complete namespace, declare a `RuntimeInfrastructure` bean for Direct or a `DurableInfrastructure` bean for Durable. Enable the default agent's worker with `openhusky.durable.enabled=true`. The following beans use a migrated JDBC schema.

```java
@Bean(destroyMethod = "close")
JdbcCluster billingCluster(DataSource dataSource) {
    return JdbcCluster.builder(dataSource).build();
}

@Bean
DurableInfrastructure billingInfrastructure(JdbcCluster billingCluster) {
    return billingCluster.durableInfrastructure();
}
```

The starter exposes the supplied components as borrowed SPI beans. Explicit beans and customizers that bind the same component must use the same instance. A custom `AgentRuntime` bean must bind every component from the bundle, including the turn store and journal for Durable. Startup fails with the component name if a reference is missing or different. Spring stops the durable worker before the runtime. The cluster owns the control plane and Spring closes the cluster above. For an externally managed cluster, its owner must keep it open until the context shuts down.

Use explicit Java assembly or separate deployments for [independent durable agents](../../cluster/openhusky-cluster-jdbc/README.md#durable-execution-and-multiple-agents-072-snapshot). The starter configures a single default durable agent. Its chat, agent and durable turn spans share the named agent's `otel-agent-name` or logical agent ID. Single-agent mode keeps `openhusky.otel.agent-name` (default `openhusky-agent`).

## Key Properties

| Prefix | Highlights |
| :--- | :--- |
| `openhusky.enabled` | Master switch (`true`). |
| `openhusky.provider.*` / `providers.*` | `type` (`openai`, `openai-responses`, `anthropic`, `gemini`, `azure-openai`, `azure-openai-responses`, `vertex-ai`, `vertex-ai-express`, `volcengine-ark`, `deepseek`, `qwen`, `zhipu`, `mistral`, `openrouter`, `ollama`, `litellm`), `api-key`, `base-url`, `headers`, `model`, timeouts, `retry-enabled`. |
| `openhusky.models.*` | Named models (`provider`, `model`, `primary`, `fallback.cooldown`, `fallback.routes[]`) wired into `OpenHuskyModelRegistry`. |
| `openhusky.agents.*` | Named `AgentRuntime` definitions (`model`, `primary`, `system-prompt`, `eager-tool-execution`, `permissions`, `tools`, `otel-agent-name`, `a2a.*`) wired into `OpenHuskyAgentRegistry`. |
| `openhusky.runtime.*` | `system-prompt`, `temperature`, `max-output-tokens`, `max-steps-per-turn` (`32`), `reasoning-effort`, `cache-retention`, `tool-timeout` (`2m`), `eager-tool-execution` (`false`), `buffer-output-until-parallel-guardrails-pass` (`true`), `session-access-policy` (`TENANT_ISOLATED`), `doom-loop-guard-enabled` (`true`), `output-offload-max-bytes` (`32768`). |
| `openhusky.permissions.*` | `mode` (`FAIL_CLOSED`), `allow-read-only-tools` (`false`), `allow`, `require-approval`, `deny`. |
| `openhusky.session.*` | `store` (`IN_MEMORY` \| `JSONL` \| `SQLITE` \| `JDBC`), `path`, `jdbc.schema-auto-init`, `jdbc.table-prefix`. |
| `openhusky.cluster.*` | `mode` (`in-memory` \| `jdbc`), `approval-mode` (`blocking` \| `suspend`), `concurrent-run-policy`, `pending-approval-policy`, `lease-ttl` (`30s`), `graceful-shutdown-timeout` (`15s`), `schema-auto-init` (`false`), `table-prefix`. |
| `openhusky.wakeup.*` | `enabled` (`false`), schedule polling/quotas (`min-interval`, `max-autonomous-wakeups-without-human-input`), async subagent limits & toolkit toggles. |
| `openhusky.artifact.*` / `memory.*` / `knowledge.*` | `ArtifactStore` (`NONE` \| `IN_MEMORY` \| `LOCAL_FILE` \| `JDBC`), `MemoryStore` (`NONE` \| `IN_MEMORY` \| `JDBC`, `async-ingestion-enabled`), and `KnowledgeToolkit` (`tool-name`, `default-top-k`, `allowed-filter-keys`). |
| `openhusky.mcp.*` | `servers.*` (Stdio / Streamable HTTP, per-server `agents` allowlist), `session-mode`, `auto-refresh`, `register-resource-tools` (`false`), `resource-max-chars` (`32000`), `include-server-instructions` (`false`). |
| `openhusky.skills.*` | `enabled` (`true`), `locations`, `strict`, `max-resource-bytes`, `auto-register-tools`, `append-to-system-prompt`. |
| `openhusky.otel.*` & `metrics.micrometer.*` | `agent-name`, `content-capture-mode`, `max-captured-chars`, `record-lifecycle-span-events`, `metrics-enabled` (`true`), plus automatic Micrometer `/actuator/prometheus` counters/timers (`openhusky.metrics.micrometer.enabled`). |
| `openhusky.agui.*` / `a2a.*` / `devui.*` | Fail-closed MVC SSE endpoints, heartbeat/timeout settings, `allow-anonymous` (`false`), and opt-in `openhusky.devui.enabled` (`false`, `path: /openhusky-ui`). |

## Progressive Tool Discovery Customizers (RFC-032)

The example enables discovery only for the `ops` agent. To apply the same configuration globally, replace the named customizer with an `AgentRuntimeCustomizer` bean that returns `builder -> builder.toolDiscovery(config)`.

```java
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolDiscoveryConfig.Exposure;
import dev.openhusky.spring.NamedAgentRuntimeCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class ToolDiscoverySpringConfig {

    @Bean
    ToolDiscoveryConfig defaultToolDiscovery() {
        return ToolDiscoveryConfig.builder()
                .classifier(tool -> {
                    String name = tool.spec().name();
                    if (name.startsWith("order_")) {
                        return Exposure.summary("orders");
                    }
                    if (name.startsWith("mcp__github__")) {
                        return Exposure.deferred("github");
                    }
                    return Exposure.direct();
                })
                .groupDescription("github", "Issues, pull requests, and repository operations")
                .maxCatalogBytes(4096)
                .maxActiveTools(16)
                .maxActiveBytes(65_536)
                .build();
    }

    @Bean
    NamedAgentRuntimeCustomizer opsAgentToolDiscoveryCustomizer(ToolDiscoveryConfig config) {
        return (agentName, builder) -> {
            if ("ops".equals(agentName)) {
                builder.toolDiscovery(config);
            }
        };
    }
}
```

## Testing

```bash
./mvnw -B -ntp test -pl integrations/openhusky-spring-boot-starter
```

## RFC-033 可恢复交互

已启用 Durable 的应用可设置 `openhusky.durable.interactions.enabled=true`，并用 `AgentRuntimeCustomizer` 注册工具。使用 JDBC 时先完成 V6。可选的 `openhusky.a2a.durable-enabled` 需唯一的 DurableTurnRuntime、支持绑定的存储及可信 SpringA2aPrincipalResolver。两个开关均默认关闭。详见[接入、验证与回滚指南](../../docs/guides/rfc-033-interactions-verification.md)。

## RFC-034 工具参数级权限与条件审批

不新增 Spring 配置开关。直接通过现有 `AgentRuntimeCustomizer` 或 `NamedAgentRuntimeCustomizer` 调用 `builder.permissionPolicy(...)` 注册 `argumentPolicy(...)` 规则，默认不注册任何规则。多 Agent 场景可使用 `NamedAgentRuntimeCustomizer` 按 Agent 独立配置。详见[接入与独立验收指南](../../docs/guides/rfc-034-argument-policies-verification.md)。
