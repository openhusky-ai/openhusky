# Spring Boot 集成手册

`openhusky-spring-boot-starter` 是 OpenHusky 面向 Spring Boot 3.x 的外层自动装配适配器。它将零框架的核心与扩展模块按类路径条件自动装配为标准 Spring Bean，支持**单机与多 Pod 集群切换、按需开启抗崩溃持久执行（`DurableTurnRuntime`）、多 Provider / 多 Model 故障转移、多 Agent 隔离注册表与路由、产物/记忆/知识库/MCP/Skills/OTel/Micrometer 全量装配**以及默认 Fail-Closed 的嵌入式 DevUI。

## 1. 引入 BOM 与 Starter（`0.7.2`）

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
    <!-- 核心 Starter（自动引入 openhusky-core） -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-spring-boot-starter</artifactId>
    </dependency>

    <!-- 按需引入协议与扩展模块，Starter 自动检测并装配 -->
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
    <!-- 可选：仅本地开发使用，生产默认关闭 -->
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
    implementation("dev.openhusky:openhusky-mcp")
    implementation("dev.openhusky:openhusky-skills")
    implementation("dev.openhusky:openhusky-otel")
    implementation("dev.openhusky:openhusky-devui")
}
```

:::

::: tip 启用 JDK 21 虚拟线程
在 Spring Boot 3.2+ 与 JDK 21+ 环境中，推荐在 `application.yml` 中同步开启 `spring.threads.virtual.enabled=true`，让 Tomcat / Spring MVC 请求线程与 OpenHusky 内部 `HuskyExecutors` 保持端到端虚拟线程吞吐。
:::

## 2. 单机 JDBC、多 Pod 集群与持久执行（`OpenHuskyDurableAutoConfiguration`）

OpenHusky 将"会话持久化"、"分布式集群协调"与"持久轮次队列"分层解耦，便于从本地单机平滑演进到 K8s 多副本抗崩溃服务：

| 模式 | 配置要点 | 适用场景 |
| :--- | :--- | :--- |
| **单机 JDBC 会话** | `openhusky.session.store=jdbc` + `openhusky.cluster.mode=in-memory` | 单实例服务、内网工具，仅需将树状会话持久化到 PostgreSQL / MySQL / H2，不引入 Lease 表 |
| **多 Pod JDBC 集群** | `openhusky.cluster.mode=jdbc` + `openhusky.cluster.approval-mode=suspend` | K8s 多副本无状态生产环境；自动装配 `JdbcSessionStore`、`JdbcSessionLeaseManager`、`JdbcRunControlPlane`、`JdbcEventStreamLog` 与 `JdbcA2aTaskStore` |
| **持久执行（Opt-in）** | `openhusky.durable.enabled=true`（默认 `false`） | 需要严格会话 FIFO 队列、工具 WAL 日志、崩溃自动恢复与未知副作用对账的任务；`cluster.mode=jdbc` 时自动复用 `JdbcTurnStore`、`JdbcToolExecutionJournal` 与 `JdbcApprovalStore`，否则提供内存实现 |

```yaml
openhusky:
  session:
    store: jdbc
    jdbc:
      schema-auto-init: false   # 生产关闭自动建表，由 Flyway/Liquibase 管理 V1–V5
      table-prefix: openhusky_
  cluster:
    mode: jdbc
    approval-mode: suspend      # 无状态挂起审批，审批回调可命中任意 Pod
    concurrent-run-policy: reject
    lease-ttl: 30s
    graceful-shutdown-timeout: 15s
    schema-auto-init: false
  durable:
    enabled: true               # 显式开启 DurableTurnRuntime 自动装配
    worker-enabled: true        # 纯 API 接入 Pod 可设为 false，仅提交不抢占执行
    max-concurrent-turns: 16
    poll-interval: 100ms
    heartbeat-interval: 10s     # 未配置时默认取 lease-ttl / 3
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
```

### 自动装配的可选持久扩展 Bean 与 `SmartLifecycle` 优雅停机

开启 `openhusky.durable.enabled=true` 后，`OpenHuskyDurableAutoConfiguration` 会自动探测并绑定以下 Spring Bean：

1. **`TurnReconciliationPolicy`** *(默认 `denyAll()`)*：用于校验 `SUSPENDED_UNKNOWN_EFFECT` 人工对账操作员权限的 RBAC 策略 Bean。
2. **`AdmissionInputSanitizer`**：在 `openhusky_turns.input_json` 落盘前执行的同步准入脱敏钩子。
3. **`RunOptionsResolver`**：在跨 Pod 抢占续跑或审批恢复时，按 `(sessionId, principal, source, ...)` 动态水合 BYOK `LlmClient`、`ModelSpec` 与收紧版 `PermissionPolicy`。
4. **`DurableTurnObserver`**：所有已注册的观察者 Bean（当存在 `OpenTelemetry` 与 `openhusky-otel` 时，自动装配 `OtelDurableTurnObserver`）。

```java
@Configuration
public class DurableHooksConfig {

    @Bean
    public TurnReconciliationPolicy opsReconciliationPolicy() {
        return (operator, turn, unknownEffect, resolution) ->
                operator.roles().contains("OPS_ADMIN")
                        && operator.tenantId().equals(turn.tenantId());
    }

    @Bean
    public RunOptionsResolver durableTenantOptionsResolver(TenantVaultService vault) {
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

- **`SmartLifecycle` 协作排空**：`OpenHuskyDurableLifecycle`（Phase 为 `SmartLifecycle.DEFAULT_PHASE - 75`）在 Spring 容器启动后自动启动后台轮询，并在收到 `SIGTERM` 时自动调用 `durableTurnRuntime.shutdownGracefully(gracefulShutdownTimeout)` 与 `close()`，让运行中轮次以 `AbortCause.COOPERATIVE_YIELD` 在最近步骤边界安全让出租约，且不消耗 `recoveryAttempts`。
- **AG-UI 持久端点自动连通**：当类路径存在 `openhusky-agui` 与 `EventStreamLog` 时，Starter 自动装配 `DurableAgUiStreamBridge` 并挂载至 `AgUiRunner`，同步激活 `/agui/turns`、`/agui/turns/{turnId}`、`/agui/turns/{turnId}/events`（支持 `Last-Event-ID`）、`/agui/turns/{turnId}/cancel`、`/agui/turns/{turnId}/reconcile` 与持久 `/agui/approve` 路由。

::: info 多 Agent 场景下的 `DurableTurnRuntime` 说明
自动装配的 `DurableTurnRuntime` Bean 使用 `@ConditionalOnSingleCandidate(AgentRuntime.class)` 条件生效。若应用在 `openhusky.agents.*` 中配置了多个独立 `AgentRuntime`，请通过 `DurableTurnRuntime.builder(agentRegistry.require("..."))` 为目标 Agent 显式声明对应的持久运行时 Bean。
:::

## 3. 多 Provider、多 Model 与 `FallbackProvider`

通过 `openhusky.providers.*` 与 `openhusky.models.*`，可在配置中声明多个云厂商、动态 `RequestAuth` Bean（如 Azure Entra ID / GCP ADC）以及故障转移路由链。Starter 自动创建 `OpenHuskyModelRegistry` 与跨 Pod `ModelBindingResolver`（当会话中途切换模型并漂移到另一 Pod 时自动复原对应的 `ModelSpec` 与 `LlmClient`）：

```yaml
openhusky:
  default-model: prod-chat
  providers:
    azure-east:
      type: azure-openai
      base-url: https://acme-east.openai.azure.com
      auth-bean: azureEntraRequestAuth   # 引用 Spring Bean: RequestAuth
    anthropic-backup:
      type: anthropic
      api-key: ${ANTHROPIC_API_KEY}
    ark-cn:
      type: volcengine-ark
      api-key: ${ARK_API_KEY}

  models:
    prod-chat:
      provider: azure-east
      model: gpt-4.1
      primary: true
      fallback:
        cooldown: 60s
        routes:
          - provider: anthropic-backup
            model: claude-sonnet-4-20250514
    fast-classifier:
      provider: ark-cn
      model: ep-202601-fast
      reasoning-effort: none
```

```java
@Configuration
public class CloudAuthConfig {

    @Bean("azureEntraRequestAuth")
    public RequestAuth azureEntraRequestAuth(TokenCredential credential) {
        return RequestAuth.bearer(() ->
                credential.getTokenSync(new TokenRequestContext()
                        .addScopes("https://cognitiveservices.azure.com/.default"))
                        .getToken());
    }
}
```

## 4. 多 Agent 注册表、定向工具绑定与路由

当一个微服务需要同时承载多个专职 Agent（如 `support`、`billing`、`analyst`）时，在 `openhusky.agents.*` 中声明即可。Starter 自动装配 `OpenHuskyAgentRegistry`，并为每个 Agent 隔离工具集、权限策略、模型绑定、OTel `gen_ai.agent.name` 与 HTTP 路由：

```yaml
openhusky:
  default-agent: support
  agents:
    support:
      primary: true
      model: prod-chat
      otel-agent-name: acme-support
      system-prompt: "你是企业一线技术支持助手。"
      eager-tool-execution: true
      permissions:
        mode: fail-closed
        allow: ["lookup_ticket", "search_knowledge", "mcp__kb__*"]
    billing:
      model: prod-chat
      otel-agent-name: acme-billing
      system-prompt: "你是财务账单与退款专员。"
      permissions:
        mode: fail-closed
        allow: ["lookup_invoice"]
        require-approval: ["issue_refund"]
```

### 按 Agent 定向绑定工具：`@OpenHuskyTools(agents = ...)`

```java
import dev.openhusky.core.tool.Tool;
import dev.openhusky.spring.OpenHuskyTools;

// 仅绑定到 billing Agent，support Agent 完全不可见
@OpenHuskyTools(agents = {"billing"})
public class BillingTools {

    @Tool(name = "lookup_invoice", description = "查询发票明细", readOnly = true)
    public Invoice lookupInvoice(String invoiceId) { ... }

    @Tool(name = "issue_refund", description = "发起原路退款", readOnly = false)
    public RefundReceipt issueRefund(String invoiceId, double amount) { ... }
}
```

### 代码级按名定制：`NamedAgentRuntimeCustomizer`

```java
import dev.openhusky.spring.NamedAgentRuntimeCustomizer;

@Bean
public NamedAgentRuntimeCustomizer agentCustomizer(QuotaPolicy quotaPolicy) {
    return (agentName, builder) -> {
        builder.quotaPolicy(quotaPolicy);
        if ("billing".equals(agentName)) {
            builder.inputGuardrail(RegexPiiGuardrail.builder().build());
        }
    };
}
```

### 自动暴露的 HTTP 路由

- **单 Agent 或默认 Agent**：Direct 路由 `/agui/run`、`/agui/approve`、`/agui/steer`、`/agui/follow-up`、`/agui/abort`、`/agui/runs/{runId}/stream`、`/agui/threads/{threadId}/status`；开启持久执行后额外激活 `/agui/turns`、`/agui/turns/{turnId}`、`/agui/turns/{turnId}/events`、`/agui/turns/{turnId}/cancel`、`/agui/turns/{turnId}/reconcile`；A2A 路由 `/a2a` 与 `/.well-known/agent-card.json`。
- **多 Agent 命名路由**：`/agui/{agent}/...` 与 `/a2a/{agent}`、`/a2a/{agent}/.well-known/agent-card.json`。

::: danger Fail-Closed 认证要求
`openhusky.agui.mvc.allow-anonymous` 与 `openhusky.a2a.allow-anonymous` 默认均为 `false`。生产环境中务必注册 `SpringAgUiPrincipalResolver`（及 `SpringA2aPrincipalResolver`）从 Spring Security / JWT 解析出真实 `Principal`。
:::

## 5. 全量能力装配（Artifact / Memory / Knowledge / MCP / Skills / OTel / DevUI）

```yaml
openhusky:
  artifact:
    store: jdbc                 # none | memory | local | jdbc
    max-inline-chars: 8000
    ttl: 24h
    allow-user-scope: true
    allow-tenant-scope: false
  memory:
    store: jdbc                 # none | memory | jdbc
    namespace: prod
    share-across-agents: false
    async-ingestion-enabled: true
  knowledge:
    register-toolkit: true      # 容器中存在 KnowledgeRetriever Bean 时自动注册 search_knowledge
    default-top-k: 5
    allowed-filter-keys: ["product", "region"]
  mcp:
    session-mode: tenant-scoped-stateful
    register-resource-tools: true
    include-server-instructions: true
    servers:
      crm:
        transport: http
        url: https://crm-mcp.internal/mcp
        agents: ["support"]
  skills:
    locations: ["classpath:META-INF/skills", "file:/etc/openhusky/skills"]
  otel:
    enabled: true
    content-capture-mode: no-content
    metrics-enabled: true
  metrics:
    micrometer:
      enabled: true             # 若未启用 OTel Metrics，则自动桥接到 Spring Actuator MeterRegistry
  devui:
    enabled: false              # 生产务必保持 false；仅在 application-local.yml 中设为 true
    path: /openhusky-ui
    allow-remote: false
```

当 Spring 容器中声明了 `KnowledgeRetriever`、`MemoryExtractor`、`InputGuardrail`、`OutputStreamGuardrail`、`QuotaPolicy`、`ToolProvider` 或 `ToolInterceptor` Bean 时，Starter 会自动将它们装配到 `AgentRuntime` 中。

## 下一步

- [持久执行快速上手](/zh/durable/quickstart) — 查看纯 Java 与 Spring Boot 持久执行最小闭环
- [Spring Boot 配置参考](/zh/reference/configuration) — 查阅包含 `openhusky.durable.*` 在内的全部属性与默认值
- [多租户 SaaS 架构实战](/zh/manual/multi-tenant-saas) — 深入 Spring Security 鉴权、持久隔离、BYOK 与租户配额完整实现
- [生产部署与运维手册](/zh/manual/production-handbook) — Flyway `V1–V5` 迁移、MySQL 时钟规范与 K8s 排空配置
