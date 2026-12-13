# 快速开始

本指南带你用 5 分钟接入 OpenHusky `0.7.2`：通过 Maven BOM 引入核心依赖、编写一个带 `@Tool` 工具的流式 Agent、用一行代码拉起嵌入式 DevUI，并了解如何零代码重写直接演进到抗崩溃持久执行。

## 环境要求

- **JDK 17 LTS 或更高版本**（推荐 **JDK 21+**，通过 `HuskyExecutors` 自动启用原生虚拟线程）
- **Maven 3.9+** 或 **Gradle 8+**
- 任意支持的模型 API Key（如 `OPENAI_API_KEY`、`ANTHROPIC_API_KEY`、`GOOGLE_AI_STUDIO_API_KEY`、`DEEPSEEK_API_KEY` 等；也可使用离线 Stub `LlmProvider` 零密钥运行）

## 1. 引入 BOM 与核心依赖（`0.7.2`）

推荐使用 `openhusky-bom` 统一锁定所有模块版本，避免依赖冲突。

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
    <!-- 核心运行时（自动传递 openhusky-ai 与 openhusky-session） -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-core</artifactId>
    </dependency>

    <!-- 可选：一行启动本地嵌入式调试台 -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-devui</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-core")
    implementation("dev.openhusky:openhusky-devui") // 可选：嵌入式 DevUI
}
```

:::

::: tip 保留 `@Tool` 方法参数名
请在 `maven-compiler-plugin` 中启用 `-parameters`（或在 Gradle 中配置 `options.compilerArgs.add("-parameters")`），以便在省略 `@ToolParam(name = ...)` 时通过反射保留 Java 参数名。
:::

## 2. 定义强类型 `@Tool` 工具

使用 `@Tool` 和 `@ToolParam` 即可将任意 Java 方法暴露为强类型工具，OpenHusky 会自动生成严格 JSON Schema 并在调用前完成参数校验，无需额外 Schema 依赖。

```java
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;

import java.util.Map;

public final class OrderTools {

    @Tool(
        name = "lookup_order",
        description = "根据订单号查询订单物流状态与总金额。",
        mode = ToolExecutionMode.PARALLEL_SAFE,
        readOnly = true
    )
    public Map<String, Object> lookupOrder(
            ToolContext ctx,
            @ToolParam(name = "orderId", description = "订单编号，例如 ORD-901", notBlank = true)
            String orderId
    ) {
        ctx.emitProgress("正在为租户 " + ctx.principal().tenantId() + " 查询订单 " + orderId);
        return Map.of(
            "orderId", orderId,
            "status", "SHIPPED",
            "carrier", "SF-Express",
            "totalUsd", 149.00
        );
    }
}
```

## 3. 运行首个流式 Agent

装配 `LlmClient`、`ModelCatalog.defaults()` 中的 `ModelSpec`、你的 `@Tool` Bean 以及默认拒绝的 `PermissionPolicy`：

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.Principal;

public final class QuickstartApp {

    public static void main(String[] args) {
        ModelSpec model = ModelCatalog.defaults().require("gpt-4.1");
        LlmClient client = LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY")))
                .withInterceptor(RetryInterceptor.defaults());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(client)
                .model(model)
                .systemPrompt("你是一名精准、简洁的订单客服助手。")
                .toolsFrom(new OrderTools())
                // Fail-Closed：仅显式放行只读查询工具
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow("lookup_order")
                        .build())
                .build()) {

            Principal caller = Principal.of("user-42", "acme-corp");
            AgentSession session = runtime.openSession("order-chat-1", caller);

            RunResult result = session.prompt(
                    "帮我查一下订单 ORD-901 的状态",
                    event -> {
                        if (event instanceof AgentEvent.ToolCallStarted ts) {
                            System.out.printf("%n[TOOL] %s(%s)%n", ts.toolName(), ts.argumentsJson());
                        } else if (event instanceof AgentEvent.TextDelta td) {
                            System.out.print(td.delta());
                        }
                    }
            );

            System.out.printf("%n%n完成原因=%s，步数=%d，总 Token=%d%n",
                    result.terminationReason(),
                    result.stepsExecuted(),
                    result.totalUsage().totalTokens());
        }
    }
}
```

## 4. 一行代码启动嵌入式 DevUI

在开发调试阶段，不需要部署任何外部服务或前端构建工具。只需对已有的 `AgentRuntime` 调用 `OpenHuskyDevUi.serve(runtime, 8089)`，即可在本地打开完整的交互式调试台：

```java
import dev.openhusky.devui.OpenHuskyDevUi;

try (AgentRuntime runtime = buildRuntime();
     OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(runtime, 8089)) {
    System.out.println("DevUI 已启动: " + devUi.baseUrl());
    Thread.currentThread().join();
}
```

在浏览器访问 `http://127.0.0.1:8089` 即可实时查看 Trace 瀑布流、逐步状态 Diff、分支树、Handoff 时间线与 HITL 审批队列，并支持一键导出为 `EvalSet` JSON 或回放 Cassette 用于 CI 回归测试。

::: warning 安全默认项
`OpenHuskyDevUi.serve(...)` 默认严格绑定 `127.0.0.1`，拒绝非本机访问。详见 [嵌入式 DevUI](/zh/integrations/devui)。
:::

## 5. 平滑演进至抗崩溃持久执行（零代码重写）

由于 OpenHusky 在直连与持久模式下运行完全同一套 `AgentLoop`，将上述 `QuickstartApp` 升级为抗崩溃的多 Pod 持久执行**无需改动** `OrderTools`、提示词或安全策略。只需引入 `openhusky-cluster-jdbc`，将 `JdbcCluster` 装配给 `AgentRuntime`，再交给 `DurableTurnRuntime` 托管即可：

```java
// 复用完全相同的 OrderTools、ModelSpec 与 PermissionPolicy：
try (JdbcCluster cluster = JdbcCluster.builder(dataSource).schemaAutoInit(true).build();
     AgentRuntime runtime = AgentRuntime.builder()
             .instanceId("pod-1")
             .llmClient(client)
             .model(model)
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .turnStore(cluster.turnStore())
             .toolExecutionJournal(cluster.toolExecutionJournal())
             .approvalStore(cluster.approvalStore())
             .toolsFrom(new OrderTools())
             .permissionPolicy(PermissionPolicy.failClosed().allow("lookup_order").build())
             .build();
     DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
             .instanceId("pod-1")
             .autoStart(true)
             .build()) {

    TurnRecord submitted = durable.submit(caller, TurnSubmission.text("order-chat-1", "帮我查一下订单 ORD-901 的状态"));
    TurnRecord finished = durable.awaitCompletion(caller, submitted.turnId(), Duration.ofSeconds(30));
    System.out.println(finished.finalOutputText());
}
```

前往 [持久执行快速上手](/zh/durable/quickstart) 查看包含 `ApprovalMode.SUSPEND` 挂起审批与 `ToolContext.idempotencyKey()` 幂等键的完整可运行示例。

## Spring Boot 3.x 快速接入

如果你在 Spring Boot 3.x 服务中集成 OpenHusky，可将 `openhusky-core` 替换为 `openhusky-spring-boot-starter`，配置 `application.yml` 并为工具 Bean 添加 `@OpenHuskyTools`：

```yaml
openhusky:
  provider:
    type: openai
    api-key: ${OPENAI_API_KEY}
    model: gpt-4.1
  permissions:
    mode: fail-closed
    allow:
      - lookup_order
  devui:
    enabled: true   # 挂载于 /openhusky-ui（默认仅本机回环访问）
```

完整的多模型故障转移、多 Agent 注册表、`openhusky.durable.enabled=true` 与 Prometheus 指标配置请参考 [Spring Boot 集成手册](/zh/manual/spring-boot-integration)。

## 下一步

- [架构与设计原则](/zh/guide/architecture) — 理解三层渐进式架构与 ArchUnit 模块边界。
- [持久执行快速上手](/zh/durable/quickstart) — 基于纯 JDBC 快速搭建抗崩溃多 Pod 持久运行时。
- [模型与云网关](/zh/guide/providers) — 切换 OpenAI Responses、Anthropic、Gemini、Azure、Vertex AI 或火山方舟 Ark。
- [工具与动态挂载](/zh/guide/tools-and-structured-output) — 使用动态 `ToolProvider`、及早并行执行与结构化输出。
