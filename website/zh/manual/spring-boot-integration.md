# Spring Boot 集成实战手册

OpenHusky 核心运行时与协议模块保持**零框架强制依赖**，避免与项目现有的 Spring Boot、Jakarta Servlet、Reactor 或 Jackson 版本产生冲突。

在 **Spring Boot 3.4+（JDK 17+；JDK 21+ 自动启用原生虚拟线程）** 中，官方提供两种集成模式：
1. **自动装配模式（推荐）**：通过 `openhusky-bom` + `openhusky-spring-boot-starter`（`0.5.1`）获得完整的自动装配、AOP 代理安全的 `@OpenHuskyTools` 扫描、`AgentRuntimeCustomizer`、无状态多 Pod JDBC 集群装配、`SmartLifecycle` 优雅停机以及默认拒绝（Fail-Closed）的 AG-UI 与 A2A Spring MVC 流式控制器。全部配置属性详情参见[配置属性参考](/zh/reference/configuration)。
2. **手动装配模式**：仅引入 `openhusky-core`（及按需模块），通过自定义 `@Configuration` 与控制器显式托管 `AgentRuntime` 与 `AgUiRunner`。

---

## 方案 A：官方 `openhusky-spring-boot-starter` (`0.5.1`)

### 1. 引入依赖

导入 `openhusky-bom`（`0.5.1`）并按需引入 Starter 与可选插件（`openhusky-agui`、`openhusky-a2a`、`openhusky-session-sqlite` 或 `openhusky-session-jdbc` + `openhusky-cluster-jdbc`、`openhusky-otel`、`spring-boot-starter-web`）：

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.5.1</version>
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

### 2. 配置 `application.yml`

Starter 默认启用虚拟线程兼容性与 Fail-Closed 安全基线（`permissions.mode = FAIL_CLOSED`、`runtime.session-access-policy = TENANT_ISOLATED`、`agui.mvc.allow-anonymous = false`）：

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
  agui:
    mvc:
      base-path: /agui
      heartbeat-interval: 15s
      disconnect-policy: DETACH
```

完整属性表与默认值请查阅[配置属性参考](/zh/reference/configuration)。

### 3. 注册 `@OpenHuskyTools`、`SpringAgUiPrincipalResolver` 与 `AgentRuntimeCustomizer`

`@OpenHuskyTools` 标注的 Bean 会由 `SpringAnnotatedToolScanner` 自动扫描——**当 Bean 被 Spring CGLIB 或 JDK 动态代理包装时，扫描器会自动穿透目标类提取 `@Tool` 与 `@ToolParam` 元数据，同时仍通过代理实例执行方法调用**，确保 `@Transactional`、`@Cacheable` 或自定义 `@Aspect` 切面正常生效。

为激活自动装配的 `OpenHuskyAgUiMvcController`（默认拒绝未鉴权激活，暴露 `POST /agui/{run,steer,follow-up,abort,approve}`、`GET /agui/runs/{runId}/stream` 与 `GET /agui/threads/{threadId}/status`），需注册 `SpringAgUiPrincipalResolver` Bean；如需按请求注入 BYOK 模型、策略或 `RunOptions`，可额外注册 `SpringAgUiRunOptionsResolver` Bean。

同时，引入 `dev.openhusky:openhusky-a2a` 并注册 `SpringA2aPrincipalResolver` Bean（或本地设置 `openhusky.a2a.allow-anonymous=true`）即可自动暴露 `OpenHuskyA2aMvcController`（`GET /.well-known/agent-card.json`、`GET /.well-known/agent.json` 与 `POST ${openhusky.a2a.rpc-path:/a2a}`）；引入 `openhusky-session-jdbc` + `openhusky-cluster-jdbc` 并设置 `openhusky.cluster.mode=jdbc` 即可零样板代码启用无状态多 Pod 集群与 `SmartLifecycle` `SIGTERM` 优雅停机（详见[多 Pod 集群与 JDBC](/zh/integrations/cluster) 与 [Agent2Agent 协议](/zh/integrations/a2a)）：

```java
@OpenHuskyTools
public class OrderTools {

    @Transactional
    @Tool(name = "refund_order", description = "为指定订单执行退款")
    public ToolResult refundOrder(
            Principal principal,
            @ToolParam(name = "orderId", description = "订单编号") String orderId
    ) {
        return ToolResult.ok("{\"orderId\":\"" + orderId + "\",\"operator\":\"" + principal.id() + "\"}");
    }
}

@Configuration
public class OpenHuskySpringConfig {

    @Bean
    public SpringAgUiPrincipalResolver agUiPrincipalResolver(JwtVerifier jwtVerifier) {
        return request -> {
            String auth = request.getHeader("Authorization");
            if (auth == null || !auth.startsWith("Bearer ")) {
                throw AgUiAuthException.unauthorized("Missing Bearer token");
            }
            var claims = jwtVerifier.verify(auth.substring(7).trim());
            return Principal.of(claims.subject(), claims.tenantId());
        };
    }

    @Bean
    public AgentRuntimeCustomizer customizer(SkillRegistry skills, McpToolkit mcp) {
        return builder -> builder
                .systemPromptSupplier(SkillContextComposer.builder()
                        .baseSystemPrompt("你是一位严格遵守权限与租户隔离规范的订单支持助手。")
                        .skillRegistry(skills)
                        .build())
                .tools(SkillToolkit.tools(skills))
                .tools(mcp.tools());
    }
}
```

### 4. 多租户与多场景（多 `AgentRuntime`）架构模式

- **单 `AgentRuntime` 服务多租户**：`AgentRuntime` 为不可变线程安全模板，在多租户 SaaS 中只需维护单个 Runtime Bean，由 `SpringAgUiPrincipalResolver`（或 `runtime.openSession(sessionId, Principal.of(userId, tenantId))`）传入每次请求的真实身份；并在 `@Tool` 方法签名中直接声明 `Principal` 参数限定数据边界。
- **单应用隔离多业务场景（多命名 `AgentRuntime` Bean）**：当导购、客服、运维子系统需要物理隔离的工具集、模型供应商或权限策略时，直接声明多个带 `@Qualifier` 的 `AgentRuntime` Bean。Starter 的 `@ConditionalOnMissingBean(AgentRuntime.class)` 与 `@ConditionalOnSingleCandidate` 会自动退让，同时各场景仍可共享 `SessionStore` 与 `SpringAnnotatedToolScanner.scan(...)`：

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

## 方案 B：纯手动装配（不使用 Starter）

若希望完全自主控制 Bean 注册、路由结构或自定义安全拦截逻辑，可仅引入 `openhusky-core`、`openhusky-agui` 与 `openhusky-session-sqlite`，无需引入 Starter。

### 1. 声明 Bean 与生命周期管理

确保为 `AgentRuntime` 与 `SqliteSessionStore` 指定 `destroyMethod = "close"`，以便 Spring 容器停机时优雅释放虚拟线程执行器与 SQLite WAL 连接：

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
public class OpenHuskyManualConfig {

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
            OrderTools orderTools,
            @Value("${OPENAI_API_KEY}") String apiKey
    ) {
        LlmClient llmClient = LlmClient.of(Providers.openai(apiKey))
                .withInterceptor(RetryInterceptor.defaults());

        return AgentRuntime.builder()
                .llmClient(llmClient)
                .model(ModelCatalog.defaults().require("gpt-4.1"))
                .systemPromptSupplier(ctx ->
                        "你是租户 " + ctx.principal().tenantId() + " 的企业级订单支持助手。")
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

### 2. 使用 Spring MVC `SseEmitter` 暴露自定义控制器

`AgUiRunner` 可直接对接 `SseEmitter`，并在 `@PreDestroy` 停机钩子中调用 `runner.abortAll(...)`：

```java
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
            Authentication authentication
    ) {
        AgUiRunInput input = AgUiRunInput.fromJson(rawJson);
        Principal principal = extractPrincipalFromAuth(authentication);
        SseEmitter emitter = new SseEmitter(0L);

        AbortSignal.Controller signal = AbortSignal.create();
        emitter.onTimeout(() -> signal.abort("SSE timeout"));
        emitter.onError(ex -> signal.abort("SSE client disconnected"));

        HuskyExecutors.startThread("agui-run-" + input.effectiveThreadId(), () -> {
            try (signal) {
                runner.run(input, principal, signal.signal(), event -> {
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

## 后台异步任务与非 HTTP 场景

在定时任务、消息队列消费者或内部业务分诊服务中，可直接注入 `AgentRuntime` 调用 `prompt` 或 `promptStructured`：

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
