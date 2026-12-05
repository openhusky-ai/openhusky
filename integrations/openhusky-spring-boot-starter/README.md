# `openhusky-spring-boot-starter`

Thin Spring Boot 3.4+ auto-configuration starter for OpenHusky (`dev.openhusky:openhusky-spring-boot-starter`, JDK 17+ compatible; native Virtual Threads auto-enabled on JDK 21+).

`openhusky-core` and all protocol/runtime modules stay 100% framework-free; this starter sits strictly at the outer integration layer and exposes OpenHusky's native types (`AgentRuntime`, `LlmClient`, `ModelSpec`, `SessionStore`, `PermissionPolicy`, `AgUiRunner`, `AgUiApprovalBroker`, `AgentCard`, `A2aTaskStore`, `A2aTaskRunner`) directly as Spring beans with zero proprietary wrapper abstractions.

## Installation

Import `openhusky-bom` (`0.5.0` on Maven Central) and add `openhusky-spring-boot-starter`:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.5.0</version>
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
    <!-- Optional: Stateless multi-pod Kubernetes cluster over PostgreSQL / MySQL (RFC-014) -->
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
        <artifactId>openhusky-agui</artifactId>
    </dependency>
    <!-- Optional: Agent2Agent (A2A) JSON-RPC 2.0 + SSE server & AgentCard auto-configuration (RFC-015) -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-a2a</artifactId>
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

When `openhusky-agui` and `spring-boot-starter-web` are present, `OpenHuskyAgUiMvcController` (`POST /agui/{run,steer,follow-up,abort,approve}`, `GET /agui/runs/{runId}/stream`, `GET /agui/threads/{threadId}/status`) stays **disabled by default** until you provide a `SpringAgUiPrincipalResolver` bean (or explicitly set `openhusky.agui.mvc.allow-anonymous=true` for local development):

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

### 5. Fail-Closed A2A (Agent2Agent) Spring MVC Server (RFC-015)

When `openhusky-a2a` and `spring-boot-starter-web` are present, `OpenHuskyA2aAutoConfiguration` wires `AgentCard`, `A2aTaskStore`, and `A2aTaskRunner`, while `OpenHuskyA2aMvcController` (`GET /.well-known/agent-card.json`, `GET /.well-known/agent.json`, `POST ${openhusky.a2a.rpc-path:/a2a}` supporting `message/send`, `message/stream`, `tasks/get`, `tasks/cancel`) stays **disabled by default** until you provide a `SpringA2aPrincipalResolver` bean (or explicitly set `openhusky.a2a.allow-anonymous=true` for local development):

```java
@Bean
SpringA2aPrincipalResolver a2aPrincipalResolver() {
    return request -> {
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            throw A2aAuthException.unauthorized("Missing bearer token");
        }
        return Principal.of("service-client", "acme");
    };
}
```

### 6. Stateless Multi-Pod Kubernetes Deployment (RFC-014)

Add `openhusky-session-jdbc` and `openhusky-cluster-jdbc` alongside your Spring Boot `DataSource` (PostgreSQL or MySQL) to run behind any stateless L7 load balancer with no sticky sessions. `OpenHuskyClusterAutoConfiguration` auto-wires `JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, and `JdbcEventStreamLog`, while Spring's `SmartLifecycle` invokes `AgentRuntime.shutdownGracefully(...)` on `SIGTERM`:

```yaml
openhusky:
  cluster:
    mode: jdbc
    approval-mode: suspend
    concurrent-run-policy: follow-up
    pending-approval-policy: supersede-and-continue
    lease-ttl: 30s
    graceful-shutdown-timeout: 15s
    schema-auto-init: false # Use V1__openhusky_session.sql + V1__openhusky_cluster.sql via Flyway/Liquibase in prod
```

## Key Properties

| Prefix | Highlights |
| :--- | :--- |
| `openhusky.enabled` | Master switch (`true`). |
| `openhusky.provider.*` | `type`, `api-key`, `base-url`, `model` (`gpt-4.1`), `context-window`, `max-output-tokens`, `retry-enabled` (`true`). |
| `openhusky.runtime.*` | `system-prompt`, `temperature`, `max-output-tokens`, `max-steps-per-turn` (`32`), `reasoning-effort`, `cache-retention`, `tool-timeout` (`2m`), `approval-timeout`, `max-total-tokens-per-run`, `max-run-duration`, `session-access-policy` (`TENANT_ISOLATED`), `doom-loop-guard-enabled` (`true`), `output-offload-max-bytes` (`32768`). |
| `openhusky.permissions.*` | `mode` (`FAIL_CLOSED`), `allow-read-only-tools` (`false`), `allow`, `require-approval`, `deny`. |
| `openhusky.session.*` | `store` (`IN_MEMORY` \| `JSONL` \| `SQLITE`), `path`. |
| `openhusky.cluster.*` | `mode` (`in-memory` \| `jdbc`), `approval-mode` (`blocking` \| `suspend`), `concurrent-run-policy` (`reject` \| `steer` \| `follow-up` \| `interrupt`), `pending-approval-policy` (`supersede-and-continue` \| `reject-until-resolved`), `lease-ttl` (`30s`), `graceful-shutdown-timeout` (`15s`), `schema-auto-init` (`false`), `table-prefix`, `control-poll-interval` (`200ms`), `event-stream-poll-interval` (`100ms`). |
| `openhusky.tools.auto-scan` | Auto-register `@OpenHuskyTools` and `AgentTool` beans (`true`). |
| `openhusky.otel.*` | `enabled` (`true`), `agent-name` (`openhusky-agent`), `capture-content` (`false`). |
| `openhusky.agui.*` | `enabled` (`true`), `approval-timeout` (`5m`), `emit-initial-state-snapshot` (`true`), `mvc.enabled`, `mvc.base-path` (`/agui`), `mvc.allow-anonymous` (`false`), `mvc.heartbeat-interval` (`15s`), `mvc.disconnect-policy` (`DETACH`). |
| `openhusky.a2a.*` | `enabled` (`true`), `mvc-enabled` (`true`), `rpc-path` (`/a2a`), `agent-name` (`openhusky-agent`), `agent-description`, `agent-version` (`1.0.0`), `public-url`, `streaming-enabled` (`true`), `public-agent-card` (`true`), `allow-anonymous` (`false`), `heartbeat-interval` (`15s`), `sse-timeout` (`0s`). |
