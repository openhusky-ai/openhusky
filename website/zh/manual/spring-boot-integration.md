# Spring Boot 集成实战手册

OpenHusky 核心层刻意保持**零框架依赖**，确保绝不会与你现有项目中的 Spring Boot、Jakarta Servlet、Reactor 或 Jackson 版本冲突。

在 Spring Boot 3.4+（JDK 21）中有两种集成方式：
1. **推荐（`main` 分支 / 即将随 `0.3.0` 发布）**：使用 `openhusky-bom` + `openhusky-spring-boot-starter` 获得开箱即用的自动装配、支持 AOP 代理的 `@OpenHuskyTools` 扫描、`AgentRuntimeCustomizer` 以及默认拒绝（Fail-Closed）的 AG-UI Spring MVC 流式控制器。
2. **手动装配（Maven Central `0.2.0`）**：通过一个 `@Configuration` 类和一个薄控制器直接集成原生 `AgentRuntime` 与 `AgUiRunner`。

## 方案 A：官方 `openhusky-spring-boot-starter`（`main` / 即将发布 `0.3.0`）

::: info 版本说明
`openhusky-bom` 与 `openhusky-spring-boot-starter` 已合入 `main`（`0.2.1-SNAPSHOT`），将随即将发布的 **`0.3.0`** 正式上线 Maven Central；`0.2.0` 已发布的所有核心与协议模块坐标保持不变。
:::

引入 `openhusky-bom` 与 `openhusky-spring-boot-starter`，并按需添加可选集成模块（`openhusky-agui`、`openhusky-session-sqlite`、`openhusky-otel`、`spring-boot-starter-web`）：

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

在 `application.yml` 中配置（默认即开启 Fail-Closed 权限策略与 `TENANT_ISOLATED` 多租户隔离）：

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

使用 `@OpenHuskyTools` 标注业务工具 Bean（`SpringAnnotatedToolScanner` 会自动解包 CGLIB / JDK AOP 代理类的 `@Tool` 元数据，同时仍通过代理对象调用以完整执行 `@Transactional`、`@Cacheable` 或自定义 `@Aspect`），并注册 `SpringAgUiPrincipalResolver` Bean 以启用 `/agui/{run,steer,abort,approve}` 接口：

```java
@OpenHuskyTools
public class OrderTools {
    @Transactional
    @Tool(description = "退款订单")
    public String refundOrder(@ToolParam(description = "订单号") String orderId) {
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

还可以通过 `AgentRuntimeCustomizer` Bean 注入 `SkillRegistry`、`McpToolkit`、`SandboxToolkit` 或动态 `systemPromptSupplier`，无需重写自动装配的 `AgentRuntime`。

### 多租户隔离与多场景（多 `AgentRuntime`）实践

- **单 `AgentRuntime` 服务多租户 / 多用户**：`AgentRuntime` 是不可变且线程安全的共享模板。保持单个 Runtime Bean，通过 `SpringAgUiPrincipalResolver`（或在 `@Service` 中调用 `runtime.openSession(sessionId, Principal.of(userId, tenantId))`）传入真实身份；在 `@Tool` 方法参数中直接注入 `Principal`（不暴露给大模型 Schema）以限定租户数据范围，并用 `AgentRuntimeCustomizer` 注册按租户动态生成的 `systemPromptSupplier(ctx -> ...)`。
- **单应用多业务场景（多个命名 `AgentRuntime`）**：当导购、客服、运维等场景需要物理隔离的工具集、权限策略或不同厂商 API Key 时，直接声明多个带 `@Qualifier` 的 `AgentRuntime` Bean。Starter 会通过 `@ConditionalOnMissingBean(AgentRuntime.class)` 与 `@ConditionalOnSingleCandidate` 自动退让不冲突，同时你依然可以复用公共 `SessionStore` 与 AOP 代理安全的 `SpringAnnotatedToolScanner.scan(...)`：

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

## 方案 B：手动装配（Maven Central `0.2.0`）

## 1. 引入依赖与开启虚拟线程

在 `spring-boot-starter-web` 基础上按需引入 `openhusky-core`（以及可选的 `openhusky-agui`、`openhusky-session-sqlite`、`openhusky-otel`）：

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

    <!-- 可选：AG-UI 事件映射、AgUiRunner 与 HITL 审批协调器 -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-agui</artifactId>
        <version>0.2.0</version>
    </dependency>

    <!-- 可选：SQLite WAL + FTS5 持久化（也可用 JDBC/JPA 自定义 SessionStore） -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-session-sqlite</artifactId>
        <version>0.2.0</version>
    </dependency>
</dependencies>
```

在 `application.yml` 中开启 JDK 21 虚拟线程，使并发 SSE 长连接与 `/steer`、`/approve` 控制请求可以轻松水平扩展：

```yaml
spring:
  threads:
    virtual:
      enabled: true
```

## 2. 将 `AgentRuntime` 与 `AgUiRunner` 声明为 Spring Bean

你现有的业务 `@Component`（内部标注 `@Tool` 方法）可以直接传入 `.toolsFrom(...)`。务必设置 `destroyMethod = "close"`，确保应用停机时优雅释放虚拟线程执行器与存储连接。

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
            OrderTools orderTools, // 普通 Spring @Component，内部包含 @Tool 方法
            @Value("${OPENAI_API_KEY}") String apiKey
    ) {
        LlmClient llmClient = LlmClient.of(Providers.openai(apiKey))
                .withInterceptor(RetryInterceptor.defaults());

        return AgentRuntime.builder()
                .llmClient(llmClient)
                .model(ModelCatalog.defaults().require("gpt-4.1"))
                .systemPromptSupplier(ctx ->
                        "你是租户 " + ctx.principal().tenantId() + " 的企业级订单智能助手。")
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

::: tip 接入 Spring Boot 的 OpenTelemetry
如果项目已集成 OpenTelemetry SDK，只需引入 `openhusky-otel`，在 `builder.build()` 之前调用 `OpenHuskyOtel.install(builder, openTelemetry, config)` 即可自动打通链路追踪。
:::

## 3. 使用 Spring MVC `SseEmitter` 暴露 AG-UI 流式与控制接口

`AgUiRunner` 完全与 HTTP 容器解耦，可以直接桥接到 Spring MVC `SseEmitter`，并将 Spring Security / JWT 解析出的身份映射为 `Principal.of(userId, tenantId)`：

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
        SseEmitter emitter = new SseEmitter(0L); // 由 OpenHusky 的 maxRunDuration 统一控制生命周期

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

::: warning 生产环境鉴权提醒
上面示例中读取 `X-User-Id` / `X-Tenant-Id` 仅作演示。生产环境务必从经过校验的 JWT、OAuth2 或 Spring Security `Authentication` 中提取 `Principal.of(userId, tenantId)`，切勿直接信任未签名的客户端请求头。
:::

## 4. 后台异步任务 / 纯服务调用（无需 `openhusky-agui`）

在定时任务、工单自动分诊或消息队列消费者中，只需直接注入 `AgentRuntime` 即可：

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
