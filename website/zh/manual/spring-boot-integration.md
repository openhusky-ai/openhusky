# Spring Boot 集成手册

`openhusky-spring-boot-starter` 是 OpenHusky 面向 Spring Boot 3.x 的外层自动装配适配器。它将零框架的核心与扩展模块按类路径条件自动装配为标准 Spring Bean，支持**单机与多 Pod 集群切换、多 Provider / 多 Model 故障转移、多 Agent 隔离注册表与路由、产物/记忆/知识库/MCP/Skills/OTel/Micrometer 全量装配**以及默认 Fail-Closed 的嵌入式 DevUI。

## 1. 引入 BOM 与 Starter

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

::: tip 启用 JDK 21 虚拟线程
在 Spring Boot 3.2+ 与 JDK 21+ 环境中，推荐在 `application.yml` 中同步开启 `spring.threads.virtual.enabled=true`，让 Tomcat / Spring MVC 请求线程与 OpenHusky 内部 `HuskyExecutors` 保持端到端虚拟线程吞吐。
:::

## 2. 单机 JDBC 会话 vs 多 Pod 集群模式

OpenHusky 将“会话持久化”与“分布式集群协调”解耦，便于从单机平滑演进到 K8s 多副本：

| 模式 | 配置要点 | 适用场景 |
| :--- | :--- | :--- |
| **单机 JDBC 会话** | `openhusky.session.store=jdbc` + `openhusky.cluster.mode=in-memory` | 单实例服务、内网工具，仅需将树状会话持久化到 PostgreSQL / MySQL / H2，不引入 Lease 表 |
| **多 Pod JDBC 集群** | `openhusky.cluster.mode=jdbc` + `openhusky.cluster.approval-mode=suspend` | K8s 多副本无状态生产环境；自动装配 `JdbcSessionStore`、`JdbcSessionLeaseManager`、`JdbcRunControlPlane`、`JdbcEventStreamLog` 与 `JdbcA2aTaskStore` |

```yaml
openhusky:
  session:
    store: jdbc
    jdbc:
      schema-auto-init: false   # 生产关闭自动建表，由 Flyway/Liquibase 管理 V1-V4
      table-prefix: openhusky_
  cluster:
    mode: jdbc
    approval-mode: suspend      # 无状态挂起审批，审批回调可命中任意 Pod
    concurrent-run-policy: reject
    lease-ttl: 30s
    graceful-shutdown-timeout: 15s
```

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

- **单 Agent 或默认 Agent**：`/agui/run`、`/agui/approve`、`/agui/steer`、`/agui/abort` 与 `/a2a`、`/.well-known/agent-card.json`。
- **多 Agent 命名路由**：`/agui/{agent}/run`、`/agui/{agent}/approve` 等，以及 `/a2a/{agent}` 与 `/{agent}/.well-known/agent-card.json`。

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

- [多租户 SaaS 架构实战](/zh/manual/multi-tenant-saas) — 深入 Spring Security 鉴权、BYOK 与租户配额完整实现
- [Spring Boot 配置参考](/zh/reference/configuration) — 查阅全部 `openhusky.*` 属性的类型、默认值与说明
- [生产部署与运维手册](/zh/manual/production-handbook) — K8s 迁移脚本、优雅停机与监控告警指南
