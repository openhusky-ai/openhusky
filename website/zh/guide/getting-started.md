# 快速开始

本指南带你用 5 分钟接入 OpenHusky `0.7.1`：通过 Maven BOM 引入核心依赖、编写一个带 `@Tool` 工具的流式 Agent，并用一行代码拉起嵌入式 DevUI 进行实时对话与链路观测。

## 环境要求

- **JDK 17 LTS 或更高版本**（推荐 **JDK 21+**，自动启用原生虚拟线程）
- **Maven 3.9+** 或 **Gradle 8+**
- 任意支持的模型 API Key（如 `OPENAI_API_KEY`、`ANTHROPIC_API_KEY`、`GOOGLE_AI_STUDIO_API_KEY`、`DEEPSEEK_API_KEY` 等）

## 1. 引入 BOM 与核心依赖

推荐使用 `openhusky-bom` 统一锁定所有模块版本，避免依赖冲突。

::: code-group

```xml [Maven]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.7.1</version>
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
    implementation(platform("dev.openhusky:openhusky-bom:0.7.1"))
    implementation("dev.openhusky:openhusky-core")
    implementation("dev.openhusky:openhusky-devui") // 可选：嵌入式 DevUI
}
```

:::

::: tip Spring Boot 项目？
如果你使用 Spring Boot 3.x，可以直接引入 `dev.openhusky:openhusky-spring-boot-starter`，通过 `application.yml` 完成自动装配。详见 [Spring Boot 集成手册](/zh/manual/spring-boot-integration)。
:::

## 2. 定义工具与流式 Agent

使用 `@Tool` 和 `@ToolParam` 即可将任意 Java 方法暴露为强类型工具，OpenHusky 会自动生成 JSON Schema 并在调用前完成参数校验。

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;

import java.util.Map;

public final class QuickStartApp {

    public static final class OrderTools {

        @Tool(
            name = "lookup_order",
            description = "根据订单号查询订单状态与金额",
            readOnly = true,
            executionMode = ToolExecutionMode.PARALLEL_SAFE
        )
        public Map<String, Object> lookupOrder(
                @ToolParam(description = "订单编号，例如 ORD-1001") String orderId) {
            return Map.of(
                "orderId", orderId,
                "status", "SHIPPED",
                "amountUsd", 129.00,
                "carrier", "SF-Express"
            );
        }
    }

    public static void main(String[] args) {
        String apiKey = System.getenv("OPENAI_API_KEY");
        ModelSpec model = ModelCatalog.defaults().require("gpt-4.1-mini");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(Providers.openai(apiKey))
                .model(model)
                .systemPrompt("你是一名精准、简洁的订单客服助手。")
                .toolsFrom(new OrderTools())
                // Fail-Closed：仅显式放行只读查询工具
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow("lookup_order")
                        .build())
                .build()) {

            AgentSession session = runtime.openSession("order-session-1", Principal.of("user-1", "acme"));

            RunResult result = session.prompt("帮我查一下订单 ORD-1001 的状态", event -> {
                if (event instanceof AgentEvent.TextDelta delta) {
                    System.out.print(delta.delta());
                } else if (event instanceof AgentEvent.ToolCallStarted tool) {
                    System.out.printf("%n[调用工具] %s(%s)%n", tool.toolName(), tool.argumentsJson());
                }
            });

            System.out.printf("%n%n完成原因=%s，步数=%d，总 Token=%d%n",
                    result.terminationReason(),
                    result.stepsExecuted(),
                    result.totalUsage().totalTokens());
        }
    }
}
```

## 3. 一行代码启动嵌入式 DevUI

在开发调试阶段，不需要部署任何外部服务或前端构建工具。只需对已有的 `AgentRuntime` 调用 `OpenHuskyDevUi.serve(runtime, 8089)`，即可在本地打开完整的交互式调试台：

```java
import dev.openhusky.devui.OpenHuskyDevUi;

try (AgentRuntime runtime = buildRuntime();
     OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(runtime, 8089)) {

    System.out.println("DevUI 已启动: " + devUi.baseUrl());
    // 浏览器访问 http://127.0.0.1:8089
    Thread.currentThread().join();
}
```

在 DevUI 中你可以即时查看：
- **流式对话与 HITL 审批**：直接测试工具调用与人工审批决策（支持参数改写）。
- **零 OTel 瀑布流 Trace**：无需搭建 Jaeger/Grafana，直观查看每步 LLM 耗时、工具执行时长与 Token 消耗。
- **逐步状态 Diff 与分支回退**：检查每个步骤的 `StatePatchEntry` 变更，随时执行 Rewind / Fork / Compaction。
- **一键导出评测集**：将真实调试会话导出为 `EvalSet` JSON 或回放 Cassette，直接接入 CI 回归测试。

::: warning 安全默认项
`OpenHuskyDevUi.serve(...)` 默认严格绑定 `127.0.0.1`，拒绝非本机访问。详见 [嵌入式 DevUI](/zh/integrations/devui)。
:::

## 下一步

- [模型与云网关](/zh/guide/providers) — 切换 OpenAI Responses、Anthropic、Gemini、Azure、Vertex AI 或火山方舟 Ark
- [工具与动态挂载](/zh/guide/tools-and-structured-output) — 使用动态 `ToolProvider`、类型安全上下文与结构化输出
- [会话、状态与唤醒](/zh/guide/sessions-and-control) — 掌握树状会话、实时打断（Steer）与异步子代理
- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 将 OpenHusky 装配到 Spring Boot 生产服务
