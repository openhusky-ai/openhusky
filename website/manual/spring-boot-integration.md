# Embedding in Spring Boot

OpenHusky's core and protocol modules are intentionally **framework-free** so they never introduce conflicting Spring, Jakarta Servlet, Reactor, Netty, or Jackson transitive dependencies.

You can integrate OpenHusky into **Spring Boot 3.4+ (JDK 17+; native Virtual Threads auto-enabled on JDK 21+)** in two ways:
1. **Official Starter (Recommended)**: Import `openhusky-bom` (`0.6.0`) and add `openhusky-spring-boot-starter` (`0.6.0`) for thin auto-configuration, AOP-safe `@OpenHuskyTools` scanning, `AgentRuntimeCustomizer` extension hooks, stateless multi-pod JDBC cluster auto-configuration, `SmartLifecycle` graceful shutdown, and fail-closed AG-UI & A2A Spring MVC streaming.
2. **Manual Bean Wiring**: Construct `AgentRuntime`, `AgUiRunner`, and `SseEmitter` endpoints explicitly without the starter when full manual control over bean wiring is preferred.

---

## Option A: Official `openhusky-spring-boot-starter` (`0.6.0`)

### 1. Dependencies

Import `openhusky-bom` (`0.6.0`) and declare `openhusky-spring-boot-starter` along with optional adapters (`openhusky-agui`, `openhusky-a2a`, `openhusky-session-sqlite` or `openhusky-session-jdbc` + `openhusky-cluster-jdbc`, `openhusky-otel`, `spring-boot-starter-web`):

::: code-group

```xml [Maven (pom.xml)]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.6.0</version>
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
    <!-- Single-node persistence (or swap for openhusky-session-jdbc + openhusky-cluster-jdbc on K8s) -->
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

```kotlin [Gradle (build.gradle.kts)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.6.0"))
    implementation("dev.openhusky:openhusky-spring-boot-starter")
    implementation("dev.openhusky:openhusky-agui")
    implementation("dev.openhusky:openhusky-session-sqlite")
    implementation("org.springframework.boot:spring-boot-starter-web")
}
```

:::

### 2. Configuration (`application.yml`)

Configure `openhusky.*` properties (and optionally enable `spring.threads.virtual.enabled=true` when running on JDK 21+; permissions default to `FAIL_CLOSED` and session isolation defaults to `TENANT_ISOLATED`; see the complete [Spring Boot Configuration Properties Reference](/reference/configuration)):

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

### 3. AOP-Safe `@OpenHuskyTools` & Fail-Closed MVC Auth

Annotate Spring tool beans with `@OpenHuskyTools` (meta-annotated with `@Component`). `SpringAnnotatedToolScanner` inspects the underlying target class for `@Tool` and `@ToolParam` metadata—even through CGLIB or JDK dynamic proxies—while invoking methods **through the Spring proxy** so `@Transactional`, `@Cacheable`, and custom `@Aspect` advices execute normally:

```java
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.spring.OpenHuskyTools;
import dev.openhusky.spring.SpringAgUiPrincipalResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.annotation.Transactional;

@OpenHuskyTools
public class OrderTools {

    @Transactional
    @Tool(description = "Refund an order")
    public String refundOrder(@ToolParam(description = "Order ID") String orderId) {
        return "Refunded " + orderId;
    }
}
```

`OpenHuskyAgUiMvcAutoConfiguration` is **fail-closed by default**: it refuses to register `OpenHuskyAgUiMvcController` (`POST /agui/{run,steer,follow-up,abort,approve}`, `GET /agui/runs/{runId}/stream`, `GET /agui/threads/{threadId}/status`) unless either a `SpringAgUiPrincipalResolver` bean is present or `openhusky.agui.mvc.allow-anonymous=true` is explicitly configured. SSE responses include `X-Accel-Buffering: no`, `/agui/approve` supports both blocking and suspended HITL resume (with optional `modifiedArguments` / `modifiedArgumentsJson` for `APPROVE_ONCE`), and registering an optional `SpringAgUiRunOptionsResolver` bean injects per-request BYOK `RunOptions` automatically.

Similarly, adding `dev.openhusky:openhusky-a2a` enables `OpenHuskyA2aAutoConfiguration` and fail-closed `OpenHuskyA2aMvcController` (`GET /.well-known/agent-card.json`, `GET /.well-known/agent.json`, `POST ${openhusky.a2a.rpc-path:/a2a}`) once a `SpringA2aPrincipalResolver` bean is registered (or `openhusky.a2a.allow-anonymous=true` for local dev). See [Agent2Agent Protocol](/integrations/a2a).

### 3.5. Stateless Multi-Pod Kubernetes & `SmartLifecycle` Graceful Shutdown

Add `openhusky-session-jdbc` and `openhusky-cluster-jdbc` alongside your Spring Boot `DataSource` and set `openhusky.cluster.mode=jdbc` to auto-wire `JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcEventStreamLog`, and `JdbcA2aTaskStore`. `OpenHuskyAutoConfiguration` also registers a Spring `SmartLifecycle` bean that calls `AgentRuntime.shutdownGracefully(gracefulShutdownTimeout)` on `SIGTERM` to drain active runs cleanly at step boundaries. See [Multi-Pod Cluster & JDBC](/integrations/cluster).

```java
@Bean
public SpringAgUiPrincipalResolver agUiPrincipalResolver(JwtVerifier jwtVerifier) {
    return request -> {
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            throw AgUiAuthException.unauthorized("Missing Bearer token");
        }
        JwtClaims claims = jwtVerifier.verify(auth.substring(7).trim());
        return Principal.of(claims.subject(), claims.tenantId());
    };
}
```

### 4. Extending `AgentRuntime` with `AgentRuntimeCustomizer`

Register one or more `AgentRuntimeCustomizer` beans to attach `SkillRegistry`, `McpToolkit`, `SandboxToolkit`, or dynamic `systemPromptSupplier` functions without replacing the auto-configured `AgentRuntime`:

```java
@Bean
public AgentRuntimeCustomizer skillsCustomizer(SkillRegistry registry) {
    return builder -> builder
            .tools(SkillToolkit.tools(registry))
            .systemPromptSupplier(SkillContextComposer.builder()
                    .baseSystemPrompt("You are an enterprise support specialist.")
                    .skillRegistry(registry)
                    .build());
}
```

### 5. Multi-Tenant & Multi-Scenario Topologies

- **Single `AgentRuntime`, Multiple Tenants**: `AgentRuntime` is immutable and thread-safe. Share one `AgentRuntime` bean, resolve `Principal.of(userId, tenantId)` via `SpringAgUiPrincipalResolver`, inject `Principal` into `@Tool` methods (excluded from the LLM JSON Schema), and customize per-tenant instructions in `systemPromptSupplier(ctx -> ...)`.
- **Multiple Distinct Agent Profiles (Multiple `AgentRuntime` Beans)**: Declare named `@Qualifier` `AgentRuntime` beans with isolated toolkits, policies, and providers. Auto-configuration backs off cleanly via `@ConditionalOnMissingBean(AgentRuntime.class)` and `@ConditionalOnSingleCandidate`, while still allowing reuse of `SessionStore`, `LlmClient`, and `SpringAnnotatedToolScanner.scan(...)`:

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

## Option B: Manual Wiring (Without Starter)

If you prefer explicit `@Bean` definitions without `openhusky-spring-boot-starter`, depend directly on `openhusky-core` (and optionally `openhusky-agui`, `openhusky-session-sqlite`, `openhusky-otel`) alongside `spring-boot-starter-web`:

```java
@Configuration
public class OpenHuskyConfiguration {

    @Bean(destroyMethod = "close")
    public SqliteSessionStore sessionStore(@Value("${openhusky.session-db:./data/sessions.db}") Path dbPath) {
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
            OrderTools orderTools,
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

### Bridging `AgUiRunner` to Spring MVC `SseEmitter`

```java
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final AgUiRunner runner;

    public AgentController(AgUiRunner runner) {
        this.runner = runner;
    }

    @PostMapping(path = "/run", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter run(@RequestBody String rawJson, Principal authenticatedPrincipal) {
        AgUiRunInput input = AgUiRunInput.fromJson(rawJson);
        SseEmitter emitter = new SseEmitter(0L);
        AbortSignal.Controller signal = AbortSignal.create();
        emitter.onTimeout(() -> signal.abort("SSE timeout"));
        emitter.onError(ex -> signal.abort("SSE client disconnected"));

        HuskyExecutors.startThread("agui-run-" + input.effectiveThreadId(), () -> {
            try (signal) {
                runner.run(input, authenticatedPrincipal, signal.signal(), event -> {
                    try {
                        emitter.send(SseEmitter.event().data(AgUiSseCodec.encodeJson(event)));
                    } catch (IOException ioEx) {
                        signal.abort("Client disconnected");
                    }
                });
                emitter.complete();
            } catch (Exception ex) {
                emitter.completeWithError(ex);
            }
        });
        return emitter;
    }

    @PreDestroy
    public void onShutdown() {
        runner.abortAll("Spring application shutting down");
    }
}
```

---

## Background & Non-Streaming `@Service` Invocation

For asynchronous queues, ticket triage, or scheduled Spring `@Service` beans, inject `AgentRuntime` directly without `openhusky-agui`:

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
