# 快速开始

在 5 分钟内构建并运行你的第一个持久化 Java 21 AI Agent。

## 环境准备

- **JDK 21+**（依赖虚拟线程、`sealed` 接口与模式匹配）
- Maven 3.9+ 或 Gradle 8+
- OpenAI、Anthropic、Google Gemini、DeepSeek 或本地 Ollama / LiteLLM 的 API Key（也可使用内置模拟 `LlmProvider` 离线运行）

## 1. 引入依赖

引入 `openhusky-core` 会自动传递引入 `openhusky-ai` 与 `openhusky-session`。如需 SQLite WAL + FTS5 持久化，可按需追加 `openhusky-session-sqlite`。

::: code-group

```xml [Maven (pom.xml)]
<dependencies>
    <!-- 核心运行时内核（自动传递引入 openhusky-ai 与 openhusky-session） -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-core</artifactId>
        <version>0.1.0</version>
    </dependency>

    <!-- 可选：SQLite WAL + FTS5 持久化插件 -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-session-sqlite</artifactId>
        <version>0.1.0</version>
    </dependency>
</dependencies>
```

```kotlin [Gradle (build.gradle.kts)]
dependencies {
    // 核心运行时内核（自动传递引入 openhusky-ai 与 openhusky-session）
    implementation("dev.openhusky:openhusky-core:0.1.0")

    // 可选：SQLite WAL + FTS5 持久化插件
    implementation("dev.openhusky:openhusky-session-sqlite:0.1.0")
}
```

:::

## 2. 编写声明式 `@Tool` 方法

OpenHusky 通过 `AnnotatedToolScanner` 扫描任意普通 Java 对象，无需继承基类或注入 Spring Bean。对于只读查询建议标注 `ToolExecutionMode.PARALLEL_SAFE`，运行时会自动在虚拟线程上并发执行多个工具调用。

```java
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;

public class OrderTools {

    @Tool(
            name = "lookup_order",
            description = "根据订单号查询物流状态与预计送达时间。",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult lookupOrder(
            ToolContext ctx,
            @ToolParam(name = "orderId", description = "订单编号，例如 #1042") String orderId
    ) {
        ctx.emitProgress("正在查询履约账本 " + orderId + " ...");
        return ToolResult.ok("{\"orderId\":\"" + orderId + "\",\"status\":\"IN_TRANSIT\",\"eta\":\"明日 14:00\"}");
    }

    @Tool(
            name = "refund_order",
            description = "为指定订单发起全额退款（高风险操作，需人工审批）。",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult refundOrder(
            @ToolParam(name = "orderId") String orderId,
            @ToolParam(name = "reason") String reason
    ) {
        return ToolResult.ok("{\"orderId\":\"" + orderId + "\",\"refunded\":true}");
    }
}
```

## 3. 组装 `AgentRuntime` 并发起会话

配置模型客户端、SQLite 会话存储、Fail-Closed 权限策略与 HITL 审批处理器：

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.sqlite.SqliteSessionStore;

import java.nio.file.Path;

public class QuickstartApp {
    public static void main(String[] args) {
        try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
             AgentRuntime runtime = AgentRuntime.builder()
                     .llmClient(LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY")))
                             .withInterceptor(RetryInterceptor.defaults()))
                     .model(ModelCatalog.defaults().require("gpt-4.1"))
                     .systemPromptSupplier(ctx ->
                             "你是一位简洁准确的客服助手，当前用户：" + ctx.principal().id())
                     .sessionStore(store)
                     .toolsFrom(new OrderTools())
                     .permissionPolicy(PermissionPolicy.failClosed()
                             .allow("lookup_order")
                             .requireApproval("refund_order")
                             .build())
                     .approvalHandler((req, signal) -> {
                         System.out.println("[HITL 审批] 放行 " + req.toolName() + " 参数=" + req.arguments());
                         return ApprovalDecision.approveOnce();
                     })
                     .stepInterceptor(DoomLoopGuardInterceptor.defaults())
                     .toolInterceptor(OutputOffloadToolInterceptor.inMemory(32_768))
                     .build()) {

            AgentSession session = runtime.openSession("order-1042", Principal.of("buyer-42"));
            RunResult result = session.prompt("查询订单 #1042 并汇总预计送达时间。", event -> {
                switch (event) {
                    case AgentEvent.TextDelta td -> System.out.print(td.delta());
                    case AgentEvent.ToolCallProgress tp -> System.out.println("\n[进度] " + tp.message());
                    default -> {}
                }
            });

            System.out.printf("%n执行完成：共 %d 步，消耗 tokens=%d%n",
                    result.stepsExecuted(), result.totalUsage().totalTokens());
        }
    }
}
```

## 4. 本地拉取源码与运行演示

想直接查看源码或体验完整的交互式双场景 Showcase（无需 API Key）？

```bash
git clone https://github.com/openhusky-ai/openhusky.git
cd openhusky

# 运行全模块离线测试套件（需要 JDK 21+）
./mvnw -B -ntp verify

# 启动统一交互式 Showcase（http://localhost:8080，零 Key 即可离线体验）
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java
```

## 继续阅读

- [模型网关 (`openhusky-ai`)](/zh/guide/providers) — 多厂商协议驱动、`FallbackProvider`、推理深度与缓存记账。
- [工具与结构化输出](/zh/guide/tools-and-structured-output) — 状态增量同步（`STATE_DELTA`）、工具进度回报与强类型 `promptStructured(...)`。
- [会话树与实时控制](/zh/guide/sessions-and-control) — `fork()`、`rewindTo()`、`steer()`、`followUp()` 与上下文压缩。
