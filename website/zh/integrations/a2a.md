# A2A 多代理协作（`openhusky-a2a`）

`openhusky-a2a` 实现开放的 **Agent2Agent（A2A）** JSON-RPC 2.0 + SSE 协议，让跨进程、跨语言或跨服务边界的智能体通过标准的 `/.well-known/agent-card.json` 发现、同步调用与流式任务安全协作。

## 依赖引入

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
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-a2a</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-a2a")
}
```

:::

## 服务端：将 `AgentRuntime` 暴露为标准 A2A 节点

`openhusky-a2a` 保持纯 JDK 零 Servlet 依赖，核心由三部分组成：

- **`AgentCard`**：通过 `/.well-known/agent-card.json`（及兼容别名 `/.well-known/agent.json`）声明名称、能力清单、技能列表与 RPC 入口。
- **`A2aTaskRunner`**：将标准 A2A 方法（`message/send`、`message/stream`、`tasks/get`、`tasks/cancel`）映射到 `AgentRuntime` 会话，并将任务状态写入 `A2aTaskStore`（单机用 `InMemoryA2aTaskStore`，集群用 `openhusky-cluster-jdbc` 的 `JdbcA2aTaskStore`）。
- **`A2aJdkHttpHandler`**：纯 JDK HTTP + SSE 处理器；在 Spring Boot 中由 Starter 自动装配 `OpenHuskyA2aMvcController`（支持单 Agent `/a2a` 与多 Agent `/a2a/{agent}`）。

```java
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.a2a.model.*;
import dev.openhusky.a2a.server.*;
import dev.openhusky.ai.util.HuskyExecutors;

import java.net.InetSocketAddress;

AgentCard card = AgentCard.builder("billing-specialist", "https://agents.acme.internal/a2a")
        .description("负责企业发票核验与账单争议处理的专职代理。")
        .version("0.7.2")
        .capabilities(AgentCapabilities.defaults())
        .addSkill(AgentSkill.of("invoice-audit", "Invoice Audit", "核验发票与退款单据。"))
        .build();

A2aTaskRunner taskRunner = A2aTaskRunner.builder(billingRuntime)
        .agentCard(card)
        .taskStore(new InMemoryA2aTaskStore()) // 多 Pod 集群替换为 JdbcA2aTaskStore.builder(dataSource).build()
        .build();

A2aJdkHttpHandler handler = A2aJdkHttpHandler.builder(taskRunner)
        .principalResolver(exchange -> authenticateCaller(exchange))
        .publicAgentCard(true)
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8085), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor("a2a-http-"));
server.createContext("/", handler);
server.start();
```

### A2A 挂起审批（`INPUT_REQUIRED`）与多 Pod 持久化

当 A2A 后端的 `AgentRuntime` 命中 `ApprovalMode.SUSPEND` 时：

1. `A2aTaskRunner` 会将任务转为 **`A2aTaskState.INPUT_REQUIRED`** 并附带 `approvalId` 与工具调用元数据，同时释放 Worker 线程与会话租约。
2. 审批完成后，通过同一 `taskId` 发送带结构化审批结果的 `message/send` 或 `message/stream` 请求（由 `A2aApprovalParser` 解析），即可在集群任意 Pod 上续跑（搭配 `openhusky-cluster-jdbc` 中的 `JdbcA2aTaskStore` 使用行级 `SELECT ... FOR UPDATE` 事务锁保证并发安全）。

::: warning Fail-Closed 身份校验
在 Spring Boot Starter 中，`openhusky.a2a.allow-anonymous` 默认为 `false`。若未注册 `SpringA2aPrincipalResolver` Bean，RPC 端点将拒绝匿名调用或阻断启动；仅 `/.well-known/agent-card.json` 默认允许公开读取（可通过 `openhusky.a2a.public-agent-card=false` 关闭）。
:::

## 客户端：将远端 A2A 代理挂载为本地工具

`A2aToolkit` 在启动时自动拉取远端 `AgentCard` 并封装为标准 `A2aAgentTool`，原生支持流式进度回传与 `AbortSignal` 取消透传：

```java
import dev.openhusky.a2a.client.A2aRemoteConfig;
import dev.openhusky.a2a.client.A2aToolkit;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.ToolExecutionMode;

import java.net.URI;

try (A2aToolkit a2a = A2aToolkit.builder()
        .addAgent("billing", URI.create("https://billing-agent.acme.internal"), ToolExecutionMode.PARALLEL_SAFE)
        .addAgent(A2aRemoteConfig.builder("risk_auditor", "https://risk.acme.internal")
                .executionMode(ToolExecutionMode.PARALLEL_SAFE)
                .build())
        .bearerToken(serviceToken)
        .streaming(true)
        .resilientStartup(true) // 远端节点暂时不可达时记录 startupErrors，不阻断主应用启动
        .build()) {

    AgentRuntime orchestrator = AgentRuntime.builder()
            .llmClient(client)
            .model(model)
            .tools(a2a.tools())
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allow("a2a__billing", "a2a__risk_auditor")
                    .build())
            .build();
}
```

## 何时选 A2A vs 同会话 Handoff / `openhusky-flow`？

- 同一 JVM / 同一业务服务内部，优先使用同会话 [Handoff](/zh/guide/multi-agent-and-flow) 或确定性 [Flow 编排](/zh/integrations/flow)，零网络序列化开销。
- 跨越微服务边界、组织边界或异构语言栈时，使用 **A2A** 作为标准化服务契约。

## 下一步

- [多 Agent 与编排](/zh/guide/multi-agent-and-flow) — 全面对比四种多 Agent 协作原语。
- [多 Pod JDBC 集群](/zh/integrations/cluster) — 使用 `JdbcA2aTaskStore` 持久化跨节点 A2A 任务状态。
- [人工审批与副作用对账](/zh/durable/interactions) — 了解跨节点 `ApprovalMode.SUSPEND` 挂起与恢复语义。
- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 了解多 Agent 场景下的 `/a2a/{agent}` 自动路由。
