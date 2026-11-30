# Embedding in Spring Boot

OpenHusky's core modules are intentionally **zero-framework** so they never clash with Spring Boot, Jakarta Servlet, Reactor, or Jackson versions.

You can integrate OpenHusky into Spring Boot 3.4+ (JDK 21) in two ways:
1. **Recommended (`main` / upcoming `0.3.0`)**: Use `openhusky-bom` + `openhusky-spring-boot-starter` for thin auto-configuration, AOP-safe `@OpenHuskyTools` scanning, `AgentRuntimeCustomizer`, and fail-closed AG-UI Spring MVC streaming.
2. **Manual (`0.2.0` on Maven Central)**: Wire `AgentRuntime`, `AgUiRunner`, and `SseEmitter` directly with two small classes.

## Option A: Official `openhusky-spring-boot-starter` (`main` / upcoming `0.3.0`)

::: info Availability
`openhusky-bom` and `openhusky-spring-boot-starter` are available on `main` (`0.2.1-SNAPSHOT`) for the upcoming `0.3.0` release. All published `0.2.0` core/protocol artifacts remain on Maven Central.
:::

Import `openhusky-bom` and add `openhusky-spring-boot-starter` plus any optional integrations (`openhusky-agui`, `openhusky-session-sqlite`, `openhusky-otel`, `spring-boot-starter-web`):

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.2.1-SNAPSHOT</version>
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
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-agui</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-session-sqlite</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-web</artifactId>
    </dependency>
</dependencies>
```

Configure `application.yml` (fail-closed permissions and `TENANT_ISOLATED` sessions are active by default):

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

Annotate tool beans with `@OpenHuskyTools` (meta-annotated with `@Component`; `SpringAnnotatedToolScanner` unwraps CGLIB & JDK AOP proxies while invoking through the proxy so `@Transactional` / `@Cacheable` / `@Aspect` advices execute normally) and expose a `SpringAgUiPrincipalResolver` bean to unlock `/agui/{run,steer,abort,approve}`:

```java
@OpenHuskyTools
public class OrderTools {
    @Transactional
    @Tool(description = "Refund an order")
    public String refundOrder(@ToolParam(description = "Order ID") String orderId) {
        return "Refunded " + orderId;
    }
}

@Bean
SpringAgUiPrincipalResolver agUiPrincipalResolver() {
    return request -> {
        String userId = request.getHeader("X-User-Id");
        String tenantId = request.getHeader("X-Tenant-Id");
        if (userId == null || userId.isBlank()) {
            throw AgUiAuthException.unauthorized("Missing authenticated user");
        }
        return Principal.of(userId, tenantId);
    };
}
```

Use `AgentRuntimeCustomizer` beans to attach `SkillRegistry`, `McpToolkit`, `SandboxToolkit`, or custom `systemPromptSupplier` without replacing the auto-configured `AgentRuntime`.

### Multi-Tenant & Multi-Scenario Isolation

- **One `AgentRuntime`, many tenants/users**: `AgentRuntime` is immutable and thread-safe. Keep a single runtime bean, authenticate callers into `Principal.of(userId, tenantId)` via `SpringAgUiPrincipalResolver` (or pass `Principal` to `runtime.openSession(sessionId, principal)`), inject `Principal` directly into `@Tool` methods (hidden from the LLM schema), and use `AgentRuntimeCustomizer` to supply per-tenant prompts via `systemPromptSupplier(ctx -> ...)`.
- **Multiple distinct scenarios (multiple `AgentRuntime` beans)**: Declare named `@Qualifier` `AgentRuntime` beans (e.g., `shopRuntime` and `supportRuntime`) with physically separated tools, permissions, and providers. Auto-configuration backs off cleanly (`@ConditionalOnMissingBean(AgentRuntime.class)` and `@ConditionalOnSingleCandidate`) while still letting you reuse `SessionStore`, `LlmClient`, and `SpringAnnotatedToolScanner.scan(...)`:

```java
@Configuration
public class MultiScenarioAgentConfig {

    @Bean(name = "shopRuntime", destroyMethod = "close")
    public AgentRuntime shopRuntime(SessionStore store, ShopTools shopTools,
                                    @Value("${OPENAI_API_KEY}") String openAiKey) {
        return AgentRuntime.builder()
                .llmClient(LlmClient.of(Providers.openai(openAiKey)))
                .model(ModelCatalog.defaults().require("gpt-4.1"))
                .sessionStore(store)
                .tools(SpringAnnotatedToolScanner.scan(shopTools))
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allowReadOnlyTools()
                        .requireApproval("place_order")
                        .build())
                .build();
    }

    @Bean(name = "supportRuntime", destroyMethod = "close")
    public AgentRuntime supportRuntime(SessionStore store, SupportTools supportTools,
                                       @Value("${ANTHROPIC_API_KEY}") String anthropicKey) {
        return AgentRuntime.builder()
                .llmClient(LlmClient.of(Providers.anthropic(anthropicKey)))
                .model(ModelCatalog.defaults().require("claude-sonnet-4-5-20250929"))
                .sessionStore(store)
                .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
                .tools(SpringAnnotatedToolScanner.scan(supportTools))
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allowReadOnlyTools()
                        .requireApproval("issue_refund")
                        .build())
                .build();
    }
}
```

---

## Option B: Manual Integration (`0.2.0` on Maven Central)

## 1. Dependencies & Virtual Threads

Add `openhusky-core` and (optionally) `openhusky-agui`, `openhusky-session-sqlite`, and `openhusky-otel` alongside `spring-boot-starter-web`:

```xml
<dependencies>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-web</artifactId>
    </dependency>

    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-core</artifactId>
        <version>0.2.0</version>
    </dependency>

    <!-- Optional: AG-UI SSE event mapper, AgUiRunner & HITL approval broker -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-agui</artifactId>
        <version>0.2.0</version>
    </dependency>

    <!-- Optional: SQLite WAL + FTS5 persistence (or implement SessionStore over JDBC/JPA) -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-session-sqlite</artifactId>
        <version>0.2.0</version>
    </dependency>
</dependencies>
```

Enable JDK 21 virtual threads in `application.yml` so concurrent SSE streams and `/steer` / `/approve` calls scale effortlessly:

```yaml
spring:
  threads:
    virtual:
      enabled: true
```

## 2. Wire `AgentRuntime` & `AgUiRunner` as Spring Beans

Mark your Spring-managed domain tool classes as regular `@Component` beans and pass them to `.toolsFrom(...)`. Be sure to configure `destroyMethod = "close"` so Spring gracefully releases the runtime's tool executor and `SessionStore` on shutdown.

```java
package com.example.agent;

import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.sqlite.SqliteSessionStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.time.Duration;

@Configuration
public class OpenHuskyConfiguration {

    @Bean(destroyMethod = "close")
    public SqliteSessionStore sessionStore(
            @Value("${openhusky.session-db:./data/sessions.db}") Path dbPath
    ) {
        return SqliteSessionStore.open(dbPath);
    }

    @Bean
    public AgUiApprovalBroker approvalBroker() {
        return new AgUiApprovalBroker(Duration.ofMinutes(5));
    }

    @Bean(destroyMethod = "close")
    public AgentRuntime agentRuntime(
            SessionStore sessionStore,
            AgUiApprovalBroker approvalBroker,
            OrderTools orderTools, // Regular Spring @Component with @Tool methods
            @Value("${OPENAI_API_KEY}") String apiKey
    ) {
        LlmClient llmClient = LlmClient.of(Providers.openai(apiKey))
                .withInterceptor(RetryInterceptor.defaults());

        return AgentRuntime.builder()
                .llmClient(llmClient)
                .model(ModelCatalog.defaults().require("gpt-4.1"))
                .systemPromptSupplier(ctx ->
                        "You are an enterprise order assistant for tenant " + ctx.principal().tenantId())
                .sessionStore(sessionStore)
                .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
                .toolsFrom(orderTools)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allowReadOnlyTools()
                        .requireApproval("refund_order")
                        .build())
                .approvalHandler(approvalBroker)
                .stepInterceptor(DoomLoopGuardInterceptor.defaults())
                .toolInterceptor(OutputOffloadToolInterceptor.inMemory(32_768))
                .build();
    }

    @Bean
    public AgUiRunner agUiRunner(AgentRuntime runtime, AgUiApprovalBroker approvalBroker) {
        return AgUiRunner.builder(runtime)
                .approvalBroker(approvalBroker)
                .build();
    }
}
```

::: tip Wiring OpenTelemetry in Spring Boot
If you use `openhusky-otel` alongside Spring Boot's OpenTelemetry SDK, simply pass your injected `OpenTelemetry` bean into `OpenHuskyOtel.install(builder, openTelemetry, config)` before calling `builder.build()`.
:::

## 3. Expose AG-UI SSE & Control Routes via Spring MVC

`AgUiRunner` is completely HTTP-container agnostic. Bridge it directly into Spring MVC's `SseEmitter` on a virtual thread, and map Spring Security's `Authentication` / JWT claims to `Principal.of(userId, tenantId)`:

```java
package com.example.agent;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.agui.AgUiRunInput;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.Principal;
import jakarta.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final AgUiRunner runner;

    public AgentController(AgUiRunner runner) {
        this.runner = runner;
    }

    @PostMapping(path = "/run", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter run(
            @RequestBody String rawJson,
            @RequestHeader("X-User-Id") String userId,
            @RequestHeader("X-Tenant-Id") String tenantId
    ) {
        AgUiRunInput input = AgUiRunInput.fromJson(rawJson);
        Principal principal = Principal.of(userId, tenantId);
        SseEmitter emitter = new SseEmitter(0L); // No servlet timeout; runtime budgets govern lifetime

        AbortSignal.Controller signal = AbortSignal.create();
        emitter.onTimeout(() -> signal.abort("SSE timeout"));
        emitter.onError(ex -> signal.abort("SSE client disconnected"));

        Thread.ofVirtual().name("agui-run-" + input.effectiveThreadId()).start(() -> {
            try (signal) {
                runner.run(input, principal, signal.signal(), event -> {
                    try {
                        emitter.send(SseEmitter.event().data(AgUiSseCodec.encodeJson(event)));
                    } catch (IOException ioEx) {
                        signal.abort("Client disconnected");
                    }
                });
                emitter.complete();
            } catch (SessionAccessDeniedException denied) {
                emitter.completeWithError(denied);
            } catch (Exception ex) {
                emitter.completeWithError(ex);
            }
        });

        return emitter;
    }

    @PostMapping("/steer")
    public Map<String, Object> steer(
            @RequestBody SteerRequest req,
            @RequestHeader("X-User-Id") String userId,
            @RequestHeader("X-Tenant-Id") String tenantId
    ) {
        boolean accepted = runner.steer(req.threadId(), req.instruction(), Principal.of(userId, tenantId));
        return Map.of("accepted", accepted);
    }

    @PostMapping("/abort")
    public Map<String, Object> abort(
            @RequestBody AbortRequest req,
            @RequestHeader("X-User-Id") String userId,
            @RequestHeader("X-Tenant-Id") String tenantId
    ) {
        boolean aborted = runner.abort(req.threadId(), req.reason(), Principal.of(userId, tenantId));
        return Map.of("aborted", aborted);
    }

    @PostMapping("/approve")
    public Map<String, Object> approve(
            @RequestBody ApproveRequest req,
            @RequestHeader("X-User-Id") String userId,
            @RequestHeader("X-Tenant-Id") String tenantId
    ) {
        ApprovalDecision decision = switch (req.decision().toUpperCase()) {
            case "APPROVE_ONCE" -> ApprovalDecision.approveOnce();
            case "APPROVE_SESSION" -> ApprovalDecision.approveForSession();
            default -> ApprovalDecision.reject(req.reason());
        };
        boolean resolved = runner.approve(req.approvalId(), decision, Principal.of(userId, tenantId));
        return Map.of("resolved", resolved);
    }

    @ExceptionHandler(SessionAccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleAccessDenied(SessionAccessDeniedException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", ex.getMessage()));
    }

    @PreDestroy
    public void onShutdown() {
        runner.abortAll("Spring application shutting down");
    }

    public record SteerRequest(String threadId, String instruction) {}
    public record AbortRequest(String threadId, String reason) {}
    public record ApproveRequest(String approvalId, String decision, String reason) {}
}
```

::: warning Authenticate via Spring Security in Production
The `X-User-Id` / `X-Tenant-Id` headers above are simplified for illustration. In production, always derive `Principal.of(userId, tenantId)` from verified JWT / OAuth2 / Spring Security `Authentication` claims—never trust unverified client headers.
:::

## 4. Non-Streaming / Backend Services (`@Service`)

For background jobs, ticket triage, or scheduled workflows, inject `AgentRuntime` directly into any Spring `@Service` without `openhusky-agui`:

```java
@Service
public class TicketTriageService {

    private final AgentRuntime runtime;

    public TicketTriageService(AgentRuntime runtime) {
        this.runtime = runtime;
    }

    public TicketTriage triage(String ticketId, String tenantId, String body) {
        AgentSession session = runtime.openSession("ticket-" + ticketId, Principal.of("system", tenantId));
        return session.promptStructured(body, TicketTriage.class).value();
    }
}
```
