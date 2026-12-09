# 快速开始

本指南演示如何在 **JDK 17+** 环境下，分别通过 **标准 Java 17+**（`openhusky-bom`）与 **Spring Boot 3.4+**（`openhusky-spring-boot-starter`）两条路径快速构建并运行持久化 AI Agent。

## 前置条件

- **JDK 17 LTS 或更高版本**（自 `0.3.1+` 起统一以 Java 17 字节码 `61.0` 发布；运行在 **JDK 21+** 时通过 `HuskyExecutors` 自动启用原生**虚拟线程**，运行在 **JDK 17** 时自动降级为命名守护线程池，零配置切换）。
- **Maven 3.9+** 或 **Gradle 8+**。
- **编译器参数 `-parameters`（推荐）**：当 `@Tool` 方法参数未显式指定 `@ToolParam(name = ...)` 时，`AnnotatedToolScanner` 与 `SpringAnnotatedToolScanner` 会通过反射读取 Java 参数名。若未开启 `-parameters`，编译器会将参数名擦除为 `arg0`、`arg1` 并导致启动扫描失败（详见[测试、异常体系与故障排查](/zh/manual/testing-and-troubleshooting)）。

::: code-group

```xml [Maven 编译器配置 (pom.xml)]
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-compiler-plugin</artifactId>
    <version>3.14.0</version>
    <configuration>
        <release>17</release>
        <parameters>true</parameters>
    </configuration>
</plugin>
```

```kotlin [Gradle 编译器配置 (build.gradle.kts)]
tasks.withType<JavaCompile> {
    options.release.set(17)
    options.compilerArgs.add("-parameters")
}
```

:::

- 可选的模型 API Key（OpenAI、Anthropic、Google Gemini、DeepSeek、Qwen、Zhipu 或本地 Ollama / LiteLLM）；单元测试也可直接通过脚本化 `LlmProvider` 离线运行。

---

## 路径一：标准 Java 17+ 集成（基于 `openhusky-bom`）

### 1. 导入 BOM 与核心依赖

通过 `openhusky-bom` 统一锁定版本，引入 `openhusky-core`（自动传递引入 `openhusky-ai` 与 `openhusky-session`）以及可选的 `openhusky-session-sqlite` 持久化插件：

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
    <!-- Agent 运行时微内核（自动传递引入 openhusky-ai 与 openhusky-session） -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-core</artifactId>
    </dependency>

    <!-- 可选：SQLite WAL + FTS5 会话持久化插件（多 Pod 部署可换用 openhusky-session-jdbc + openhusky-cluster-jdbc） -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-session-sqlite</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (build.gradle.kts)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.6.0"))
    implementation("dev.openhusky:openhusky-core")
    implementation("dev.openhusky:openhusky-session-sqlite")
}
```

:::

### 2. 定义声明式 `@Tool` 工具类

OpenHusky 通过 `AnnotatedToolScanner` 扫描任意普通 Java 对象（POJO）。只读查询方法建议标注 `mode = ToolExecutionMode.PARALLEL_SAFE` 与 `readOnly = true`，运行时将在虚拟线程上并发调度同一步内的多个只读调用；写操作则保持 `ToolExecutionMode.SEQUENTIAL` 与 `readOnly = false`：

```java
package com.example.quickstart;

import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;

public class OrderTools {

    @Tool(
            name = "lookup_order",
            description = "根据订单编号查询物流轨迹与预计送达时间。",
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
            description = "为指定订单发起全额退款（高风险写操作，需人工审批）。",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult refundOrder(
            @ToolParam(name = "orderId", description = "待退款订单编号") String orderId,
            @ToolParam(name = "reason", description = "退款原因") String reason
    ) {
        return ToolResult.ok("{\"orderId\":\"" + orderId + "\",\"refunded\":true,\"reason\":\"" + reason + "\"}");
    }
}
```

### 3. 构建 `AgentRuntime` 并执行流式会话

组装模型网关客户端、SQLite 会话存储、默认拒绝（Fail-Closed）权限策略、HITL 人工审批处理器以及内置拦截器：

```java
package com.example.quickstart;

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
        String apiKey = System.getenv("OPENAI_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("请先设置环境变量 OPENAI_API_KEY");
        }

        try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
             AgentRuntime runtime = AgentRuntime.builder()
                     .llmClient(LlmClient.of(Providers.openai(apiKey))
                             .withInterceptor(RetryInterceptor.defaults()))
                     .model(ModelCatalog.defaults().require("gpt-4.1"))
                     .systemPromptSupplier(ctx ->
                             "你是一位严谨、简洁的订单支持助手。当前调用主体：" + ctx.principal().id())
                     .sessionStore(store)
                     .toolsFrom(new OrderTools())
                     .permissionPolicy(PermissionPolicy.failClosed()
                             .allow("lookup_order")
                             .requireApproval("refund_order")
                             .build())
                     .approvalHandler((req, signal) -> {
                         System.out.printf("%n[HITL 审批] 工具=%s 参数=%s%n", req.toolName(), req.arguments());
                         return ApprovalDecision.approveOnce();
                     })
                     .stepInterceptor(DoomLoopGuardInterceptor.defaults())
                     .toolInterceptor(OutputOffloadToolInterceptor.inMemory(32_768))
                     .build()) {

            AgentSession session = runtime.openSession("order-1042", Principal.of("buyer-42", "acme-retail"));
            RunResult result = session.prompt("查询订单 #1042 的状态并说明预计送达时间。", event -> {
                switch (event) {
                    case AgentEvent.ToolCallStarted tcs ->
                            System.out.printf("[工具开始] %s(%s)%n", tcs.toolName(), tcs.argumentsJson());
                    case AgentEvent.ToolCallProgress tcp ->
                            System.out.printf("[工具进度] %s: %s%n", tcp.toolName(), tcp.message());
                    case AgentEvent.TextDelta td ->
                            System.out.print(td.delta());
                    default -> {
                    }
                }
            });

            System.out.printf("%n[完成] stopReason=%s steps=%d totalTokens=%d%n",
                    result.stopReason(), result.stepsExecuted(), result.totalUsage().totalTokens());
        }
    }
}
```

### 预期输出示例

```text
[工具开始] lookup_order({"orderId":"#1042"})
[工具进度] lookup_order: 正在查询履约账本 #1042 ...
订单 #1042 当前处于运输中（IN_TRANSIT），预计送达时间为明日 14:00。
[完成] stopReason=END_TURN steps=2 totalTokens=418
```

---

## 路径二：Spring Boot 3.4+ 集成（`openhusky-spring-boot-starter` `0.5.0`）

在 Spring Boot 应用中，引入 `openhusky-bom` 与 `openhusky-spring-boot-starter` 即可自动装配 `LlmProvider`、`LlmClient`、`ModelSpec`、`SessionStore`、`PermissionPolicy`、`AgentRuntime` 及可选的 JDBC 多 Pod 集群、AG-UI 与 A2A MVC 流式接口。

### 1. 添加 Maven 依赖

```xml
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
        <artifactId>openhusky-session-sqlite</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-web</artifactId>
    </dependency>
</dependencies>
```

### 2. 配置 `application.yml`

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
  runtime:
    system-prompt: "你是一位企业级订单履约助手。"
    max-steps-per-turn: 24
  permissions:
    mode: FAIL_CLOSED
    allow-read-only-tools: true
    require-approval:
      - refund_order
  session:
    store: SQLITE
    path: ./data/sessions.db
```

### 3. 注册 `@OpenHuskyTools` Bean 并注入 `AgentRuntime`

`@OpenHuskyTools` 派生自 `@Component`，`SpringAnnotatedToolScanner` 会自动解包 CGLIB / JDK 动态代理以读取 `@Tool` 注解，同时始终通过代理实例执行方法调用（完整保留 `@Transactional`、`@Cacheable` 等 Spring AOP 切面）：

```java
package com.example.boot;

import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.spring.OpenHuskyTools;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@OpenHuskyTools
public class BillingTools {

    @Tool(
            name = "lookup_invoice",
            description = "查询指定订单的发票记录。",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult lookupInvoice(@ToolParam(name = "orderId") String orderId) {
        return ToolResult.ok("{\"orderId\":\"" + orderId + "\",\"status\":\"PAID\"}");
    }

    @Transactional
    @Tool(
            name = "refund_order",
            description = "执行订单退款。",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult refundOrder(@ToolParam(name = "orderId") String orderId) {
        return ToolResult.ok("{\"orderId\":\"" + orderId + "\",\"refunded\":true}");
    }
}

@Service
public class SupportAgentService {

    private final AgentRuntime runtime;

    public SupportAgentService(AgentRuntime runtime) {
        this.runtime = runtime;
    }

    public String ask(String sessionId, String userId, String tenantId, String prompt) {
        AgentSession session = runtime.openSession(sessionId, Principal.of(userId, tenantId));
        return session.prompt(prompt).finalText();
    }
}
```

如需同时开放 `/agui/{run,steer,abort,approve}` HTTP/SSE 接口或细粒度定制运行时，请继续阅读 [Spring Boot 集成实战手册](/zh/manual/spring-boot-integration) 与 [Spring Boot 配置属性参考](/zh/reference/configuration)。

---

## 从源码运行本地 Showcase 与 Harness 工作台

仓库内附带零 API Key 即可体验的统一 Showcase 应用与完整编程智能体工作台：

```bash
git clone https://github.com/openhusky-ai/openhusky.git
cd openhusky

# 运行全部 19 个 Reactor 模块的离线测试与 ArchUnit 架构守卫（支持 JDK 17+；JDK 21+ 自动启用虚拟线程）
./mvnw -B -ntp test

# 启动统一交互式 Showcase（http://localhost:8080，默认离线剧本模式；设置任意厂商 API Key 后自动切换真实模型）
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java

# 启动独立编程智能体工作台 Harness（默认监听 127.0.0.1:3080）
./mvnw -B -ntp -pl openhusky-harness -am test-compile exec:java \
  -Dexec.mainClass="dev.openhusky.harness.HarnessMain" \
  -Dexec.args="--port 3080 --workspace /tmp/openhusky-harness-ws"
```

## 下一步

- [模型网关 (`openhusky-ai`)](/zh/guide/providers) — 掌握 4 种线协议、弹性重试、故障转移与跨模型转换。
- [工具与结构化输出](/zh/guide/tools-and-structured-output) — 深入 Schema 生成规则、运行时注入、`STATE_DELTA` 与 `promptStructured(...)`。
- [会话树与实时控制](/zh/guide/sessions-and-control) — 掌握 `fork`、`rewindTo`、`steer`、`followUp` 与上下文压缩。
