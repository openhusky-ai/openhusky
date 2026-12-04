# `openhusky-spring-boot-starter`

Thin Spring Boot 3.4+ auto-configuration starter for OpenHusky (`dev.openhusky:openhusky-spring-boot-starter`, JDK 17+ compatible; native Virtual Threads auto-enabled on JDK 21+).

`openhusky-core` and all protocol/runtime modules stay 100% framework-free; this starter sits strictly at the outer integration layer and exposes OpenHusky's native types (`AgentRuntime`, `LlmClient`, `ModelSpec`, `SessionStore`, `PermissionPolicy`, `AgUiRunner`, `AgUiApprovalBroker`) directly as Spring beans with zero proprietary wrapper abstractions.

## Installation

Import `openhusky-bom` (`0.4.0` on Maven Central) and add `openhusky-spring-boot-starter`:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.4.0</version>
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
        <artifactId>openhusky-otel</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-agui</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-web</artifactId>
    </dependency>
</dependencies>
```

## Quickstart

### 1. Configure `application.yml`

```yaml
spring:
  threads:
    virtual:
      enabled: true

openhusky:
  provider:
    type: openai
    api-key: ${OPENAI_API_KEY:}
    model: gpt-4.1
  permissions:
    mode: FAIL_CLOSED
    allow-read-only-tools: true
    require-approval:
      - refund_order
  session:
    store: SQLITE
    path: ./data/sessions.db
```

### 2. Declare `@OpenHuskyTools` Beans (AOP / `@Transactional` Safe)

`SpringAnnotatedToolScanner` unwraps CGLIB and JDK dynamic proxy target classes for `@Tool` / `@ToolParam` metadata while invoking through the Spring proxy so `@Transactional`, `@Cacheable`, and custom `@Aspect` advices execute normally:

```java
@OpenHuskyTools
public class OrderTools {

    @Transactional(readOnly = true)
    @Tool(description = "Look up order status by ID", readOnly = true)
    public String lookupOrder(@ToolParam(description = "Order ID") String orderId) {
        return "Order " + orderId + ": SHIPPED";
    }
}
```

### 3. Customize `AgentRuntime` Without Rewriting Beans

```java
@Bean
AgentRuntimeCustomizer mcpCustomizer(McpToolkit mcpToolkit) {
    return builder -> builder.tools(mcpToolkit.tools());
}
```

### 4. Fail-Closed AG-UI Spring MVC Streaming

When `openhusky-agui` and `spring-boot-starter-web` are present, `OpenHuskyAgUiMvcController` (`POST /agui/{run,steer,abort,approve}`) stays **disabled by default** until you provide a `SpringAgUiPrincipalResolver` bean (or explicitly set `openhusky.agui.mvc.allow-anonymous=true` for local development):

```java
@Bean
SpringAgUiPrincipalResolver agUiPrincipalResolver() {
    return request -> {
        String user = request.getHeader("X-User-Id");
        String tenant = request.getHeader("X-Tenant-Id");
        if (user == null || user.isBlank()) {
            throw AgUiAuthException.unauthorized("Missing authenticated user");
        }
        return Principal.of(user, tenant);
    };
}
```

## Key Properties

| Prefix | Highlights |
| :--- | :--- |
| `openhusky.enabled` | Master switch (`true`). |
| `openhusky.provider.*` | `type`, `api-key`, `base-url`, `model` (`gpt-4.1`), `context-window`, `max-output-tokens`, `retry-enabled` (`true`). |
| `openhusky.runtime.*` | `system-prompt`, `temperature`, `max-output-tokens`, `max-steps-per-turn` (`32`), `reasoning-effort`, `cache-retention`, `tool-timeout` (`2m`), `approval-timeout`, `max-total-tokens-per-run`, `max-run-duration`, `session-access-policy` (`TENANT_ISOLATED`), `doom-loop-guard-enabled` (`true`), `output-offload-max-bytes` (`32768`). |
| `openhusky.permissions.*` | `mode` (`FAIL_CLOSED`), `allow-read-only-tools` (`false`), `allow`, `require-approval`, `deny`. |
| `openhusky.session.*` | `store` (`IN_MEMORY` \| `JSONL` \| `SQLITE`), `path`. |
| `openhusky.tools.auto-scan` | Auto-register `@OpenHuskyTools` and `AgentTool` beans (`true`). |
| `openhusky.otel.*` | `enabled` (`true`), `agent-name` (`openhusky-agent`), `capture-content` (`false`). |
| `openhusky.agui.*` | `enabled` (`true`), `approval-timeout` (`5m`), `emit-initial-state-snapshot` (`true`), `mvc.enabled`, `mvc.base-path` (`/agui`), `mvc.allow-anonymous` (`false`), `mvc.heartbeat-interval` (`15s`), `mvc.disconnect-policy` (`DETACH`). |
