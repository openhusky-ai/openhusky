# A2A 多代理协作

`openhusky-a2a` 实现了开放的 **Agent2Agent（A2A）协议**，让运行在不同进程、不同语言或不同业务团队的智能体能够通过标准的 AgentCard 发现、JSON-RPC 2.0 同步调用与 SSE 流式任务交互安全协同。

## 依赖引入

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-a2a</artifactId>
</dependency>
```

## 服务端：将 Agent 暴露为标准 A2A 节点

`openhusky-a2a` 服务端保持纯 JDK 零 Servlet 依赖，核心由三部分组成：

- **`AgentCard`**：通过 `/.well-known/agent-card.json`（及兼容路径 `/.well-known/agent.json`）声明代理名称、能力清单、技能列表与 RPC 入口。
- **`A2aTaskRunner`**：将标准 A2A RPC 方法（`message/send`、`message/stream`、`tasks/get`、`tasks/cancel`）桥接到 `AgentRuntime`，并将任务状态持久化到 `A2aTaskStore`（单机用 `InMemoryA2aTaskStore`，集群用 `openhusky-cluster-jdbc` 的 `JdbcA2aTaskStore`）。
- **`A2aJdkHttpHandler`**：纯 JDK HTTP + SSE 处理器；Spring Boot 环境中则由 Starter 自动装配 `OpenHuskyA2aMvcController`（支持单 Agent `/a2a` 与多 Agent `/a2a/{agent}`）。

```java
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.server.A2aJdkHttpHandler;
import dev.openhusky.a2a.server.A2aTaskRunner;

A2aTaskRunner taskRunner = A2aTaskRunner.builder(runtime)
        .agentCard(AgentCard.builder()
                .name("billing-specialist")
                .description("负责企业发票核验与账单争议处理的专职代理")
                .version("0.7.0")
                .url("https://agents.acme.internal/a2a")
                .build())
        .build();

A2aJdkHttpHandler handler = A2aJdkHttpHandler.builder(taskRunner)
        .principalResolver(exchange -> authenticateCaller(exchange))
        .build();
```

::: warning Fail-Closed 身份校验
在 Spring Boot Starter 中，`openhusky.a2a.allow-anonymous` 默认为 `false`。若未注册 `SpringA2aPrincipalResolver` Bean，RPC 端点将拒绝启动或拒绝匿名调用；仅 `/.well-known/agent-card.json` 默认允许公开读取（可通过 `openhusky.a2a.public-agent-card=false` 关闭）。
:::

## 客户端：把远端 A2A 代理挂载为本地工具

通过 `A2aClient` 与 `A2aToolkit`，主 Agent 可以像调用普通本地工具一样委派任务给任意符合 A2A 规范的远端智能体（无论远端是用 Java、Python 还是 Go 编写）：

```java
import dev.openhusky.a2a.client.A2aClient;
import dev.openhusky.a2a.client.A2aRemoteConfig;
import dev.openhusky.a2a.client.A2aToolkit;

A2aToolkit a2aToolkit = A2aToolkit.builder()
        .addAgent(A2aRemoteConfig.builder("risk_auditor", "https://risk.acme.internal")
                .bearerToken(serviceToken)
                .build())
        .build();

AgentRuntime orchestrator = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .tools(a2aToolkit.tools())
        .build();
```

`A2aToolkit` 会自动拉取远端 `AgentCard` 生成对应的 `A2aAgentTool`，调用时支持流式进度回传与协作式 `AbortSignal` 取消透传。

## 何时选 A2A vs 同会话 Handoff / Flow？

- 同一 JVM / 同一业务服务内，优先使用同会话 [Handoff](/zh/guide/multi-agent-and-flow) 或 [轻量编排 Flow](/zh/integrations/flow)，零网络序列化开销。
- 跨越微服务边界、组织边界或异构技术栈时，选择 **A2A** 作为标准化服务契约。

## 下一步

- [多 Agent 与编排](/zh/guide/multi-agent-and-flow) — 全面对比四种多 Agent 协作原语
- [多 Pod JDBC 集群](/zh/integrations/cluster) — 使用 `JdbcA2aTaskStore` 持久化跨节点 A2A 任务状态
- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 了解多 Agent 场景下的 `/a2a/{agent}` 自动路由
