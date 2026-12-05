# Agent2Agent 协议 (`openhusky-a2a`)

`openhusky-a2a`（RFC-015）为 `openhusky-core` 提供零框架、零 Servlet、零 JDBC 的 **Agent2Agent（A2A）** 客户端与服务端协议适配器，与 MCP、AG-UI、Agent Skills 和 OpenTelemetry GenAI 共同组成完整的开放协议矩阵。

`SubagentTool` 负责单个 JVM 进程内的轻量委派，而 `openhusky-a2a` 则面向 **跨服务、跨语言的分布式 Agent 协作**，完整支持 `AgentCard` 服务发现、JSON-RPC 2.0 与 SSE 流式响应。

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-a2a</artifactId>
    <version>0.5.0</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-a2a:0.5.0")
```

:::

---

## 对称式客户端与服务端架构

| 分层 | 核心类 | 能力说明 |
|---|---|---|
| **协议模型与编解码** | `AgentCard`、`AgentCapabilities`、`AgentSkill`、`A2aTask`、`A2aTaskState`、`A2aMessage`、`A2aPart`（`TextPart` / `DataPart` / `FilePart`）、`A2aArtifact`、`A2aStreamEvent`、`A2aJsonRpcCodec` | 兼容 A2A v0.3 / v1.0 约定；容错解析 `"kind"` / `"type"` 及隐式字段 `Part`；内置标准 JSON-RPC 2.0 与 A2A 错误码（`-32700` 至 `-32004`）。 |
| **客户端** | `A2aClient`、`A2aToolkit`、`A2aAgentTool` | 自动发现 `/.well-known/agent-card.json`（404 回退 `/.well-known/agent.json`）；将远端 A2A Agent 直接挂载为标准 `a2a__<alias>` `AgentTool`，统一接受 `PermissionPolicy`、`ToolInterceptor`、`AbortSignal` → 远端 `tasks/cancel`、流式进度与 W3C `traceparent` 传递管控。 |
| **服务端** | `A2aTaskRunner`、`A2aTaskStore`（`InMemoryA2aTaskStore` / `JdbcA2aTaskStore`）、`A2aJdkHttpHandler` | 映射 `contextId` ↔ `sessionId`，无缝衔接 `ApprovalMode.SUSPEND` ↔ A2A `input-required` 挂起恢复式 HITL（支持 `DataPart` 决策与 `modifiedArguments`），强制执行 `SessionAccessPolicy` 与默认拒绝的 `A2aHttpPrincipalResolver`，支持多 Pod `RunControlPlane.Command.Abort`。 |

---

## 客户端：将远端 A2A Agent 挂载为受控工具

`A2aToolkit` 采用与 `McpToolkit` 一致的设计体验，数行代码即可将远端 Agent 编排进 `AgentRuntime`：

```java
import dev.openhusky.a2a.client.A2aToolkit;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;

import java.net.URI;

try (A2aToolkit a2a = A2aToolkit.builder()
        .addAgent("billing", URI.create("https://billing-agent.internal"))
        .bearerToken(System.getenv("BILLING_AGENT_TOKEN"))
        .streaming(true) // 将远端 TaskStatusUpdateEvent / TaskArtifactUpdateEvent 转为 ToolContext.emitProgress
        .build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(llmClient)
             .model(modelSpec)
             .tools(a2a.tools()) // 注册为 "a2a__billing"
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("a2a__billing")
                     .build())
             .build()) {

    AgentSession session = runtime.openSession();
    RunResult result = session.prompt("请向账单 Agent 核查发票 #INV-42 的状态。");
    System.out.println(result.finalText());
}
```

每个 `A2aAgentTool`（默认名称 `a2a__<alias>`、默认 `ToolExecutionMode.PARALLEL_SAFE`）：
- 支持 `message`（必填）、可选 `contextId`（多轮上下文延续）、可选 `taskId`（恢复处于 `input-required` 状态的任务）与可选 `data`（结构化 `DataPart` 载荷或审批决策）。
- 自动将本地 `ToolContext.abortSignal()` 联动至中断 HTTP 请求并尽最大努力向远端发送 `tasks/cancel`。
- 自动从 `ToolContext.attributes()` 透传 W3C `traceparent` 追踪头。
- 返回 `ToolResult.okWithDetails(text, details)`，携带 `taskId`、`contextId`、`state` 以及 `input-required` 元数据。

---

## 服务端：基于 JDK 内置 `HttpServer` 暴露任意 `AgentRuntime`

```java
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.a2a.server.A2aAuthException;
import dev.openhusky.a2a.server.A2aJdkHttpHandler;
import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.runtime.Principal;

import java.net.InetSocketAddress;

A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
        .name("billing-agent")
        .description("负责发票核查与退款审批的账单智能体")
        .version("1.0.0")
        .url("https://billing-agent.internal/a2a")
        .streaming(true)
        .build();

A2aJdkHttpHandler handler = A2aJdkHttpHandler.builder(runner)
        .rpcPath("/a2a")
        .publicAgentCard(true)
        .principalResolver(exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.startsWith("Bearer ")) {
                throw A2aAuthException.unauthorized("缺少 Bearer Token");
            }
            return Principal.of("service-client", "acme");
        })
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress(8090), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor());
server.createContext("/", handler);
server.start();
```

### 暴露路由与 JSON-RPC 方法

- `GET /.well-known/agent-card.json` 与 `GET /.well-known/agent.json`：返回 `AgentCard` JSON（可配置是否允许公开发现）。
- `POST /a2a`（可通过 `rpcPath` 自定义）：
  - `message/send`：同步 JSON-RPC 2.0 请求，返回 `A2aTask`。
  - `message/stream`：`text/event-stream` SSE 流（`Cache-Control: no-cache`、`X-Accel-Buffering: no`，支持心跳保活），推送 `TaskStatusUpdateEvent`、`TaskArtifactUpdateEvent` 与终态 `TaskSnapshotEvent`。
  - `tasks/get`：经 `SessionAccessPolicy` 租户校验后查询任务状态（支持 `historyLength` 裁剪）。
  - `tasks/cancel`：经 `AgentSession.abort(...)` / `RunControlPlane.Command.Abort` 协作式取消运行中或挂起任务（原生兼容多 Pod）。

### `input-required` ↔ 挂起式 HITL 无缝映射

当服务端 `AgentRuntime` 配置为 `ApprovalMode.SUSPEND` 时：
1. 触发需要审批的工具后，当前运行返回 `RunTerminationReason.SUSPENDED_WAITING_APPROVAL`，`A2aTaskRunner` 自动将其映射为 `A2aTaskState.INPUT_REQUIRED`，并附带结构化 `DataPart`（包含 `approvalId`、`toolCallId`、`toolName`、`arguments`、`reason`）。
2. 调用方后续向同一 `taskId` / `contextId` 发送 `message/send` 或 `message/stream`，并在 `DataPart` 中提供 `approvalId`、`kind`（`APPROVE_ONCE` | `APPROVE_SESSION` | `REJECT`）及可选 `modifiedArguments`，服务端即自动调用 `AgentSession.resumeApproval(...)` 续跑。

---

## 多 Pod 集群与 Spring Boot 自动装配

在 Spring Boot 3.4+ 中引入 `openhusky-a2a`、`openhusky-spring-boot-starter` 与 `spring-boot-starter-web`：

```yaml
openhusky:
  a2a:
    enabled: true
    mvc-enabled: true
    rpc-path: /a2a
    agent-name: billing-agent
    agent-description: 账单与退款 A2A 智能体
    agent-version: 1.0.0
    public-url: https://billing-agent.internal/a2a
    streaming-enabled: true
    public-agent-card: true
    allow-anonymous: false # 默认拒绝：请注册 SpringA2aPrincipalResolver Bean
```

- **默认拒绝安全基线**：未注册 `SpringA2aPrincipalResolver` Bean 且未显式设置 `openhusky.a2a.allow-anonymous=true` 时，`OpenHuskyA2aMvcController` 不会激活；如需按请求注入 BYOK 配置，可注册 `SpringA2aRunOptionsResolver` Bean。
- **无状态多 Pod 持久化**：同时引入 `openhusky-cluster-jdbc` 并设置 `openhusky.cluster.mode=jdbc` 时，`OpenHuskyClusterAutoConfiguration` 会自动将 `InMemoryA2aTaskStore` 替换为 `JdbcA2aTaskStore`（`openhusky_a2a_tasks`），实现任务状态与归属 `Principal` 的全集群共享。

延伸阅读：[多 Pod 集群与 JDBC](/zh/integrations/cluster)、[Spring Boot 配置属性参考](/zh/reference/configuration) 与 [RFC-015 完整规范](https://github.com/openhusky-ai/openhusky/blob/main/docs/rfc/015-openhusky-a2a-spec.md)。
