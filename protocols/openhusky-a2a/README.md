# `openhusky-a2a`

Pure JDK 17+ (automatic JDK 21+ Virtual Threads via `HuskyExecutors`) **Agent2Agent (A2A)** protocol adapter for `openhusky-core` — zero Spring, zero Jakarta/Javax Servlet API, zero Netty, zero Project Reactor, zero JDBC.

## Features

- **Interoperable A2A Protocol Model & JSON-RPC 2.0 / SSE Codec (`dev.openhusky.a2a.model`, `dev.openhusky.a2a.codec`)**:
  - `AgentCard`, `AgentInterface`, `AgentCapabilities`, `AgentSkill`, `AgentProvider` (A2A v0.3 / v1.0 compatible).
  - `A2aTask`, `A2aTaskStatus`, `A2aTaskState`, `A2aMessage`, `A2aArtifact`, `A2aPart` (`TextPart`, `DataPart`, `FilePart` with tolerant `"kind"` / `"type"` / implicit-field deserialization), and `A2aStreamEvent` (`TaskStatusUpdateEvent`, `TaskArtifactUpdateEvent`, `TaskSnapshotEvent`).
  - `A2aJsonRpcCodec` handling `message/send`, `message/stream`, `tasks/get`, `tasks/cancel`, standard JSON-RPC 2.0 + A2A error codes (`-32700`, `-32600`, `-32601`, `-32602`, `-32603`, `-32001`, `-32002`, `-32004`), and SSE frames.
- **Client (`A2aClient` + `A2aToolkit` + `A2aAgentTool`)**:
  - Pure JDK `java.net.http.HttpClient` with automatic discovery (`/.well-known/agent-card.json` with legacy `/.well-known/agent.json` fallback).
  - Mounts remote A2A agents directly into `AgentRuntime.Builder.tools(a2a.tools())` as standard `AgentTool`s (`a2a__<alias>`) governed by `PermissionPolicy`, `ToolInterceptor`, `AbortSignal` (propagated to remote `tasks/cancel`), progress callbacks, and W3C `traceparent`.
- **Server (`A2aTaskRunner` + `A2aTaskStore` + `A2aJdkHttpHandler`)**:
  - Container-agnostic `A2aTaskRunner` mapping `contextId` ↔ `sessionId`, RFC-014 `ApprovalMode.SUSPEND` ↔ A2A `input-required` HITL pause/resume (with `DataPart` decisions and `modifiedArguments`), multi-tenant `SessionAccessPolicy`, and multi-pod `RunControlPlane.Command.Abort`.
  - Pluggable `A2aTaskStore` SPI: default bounded `InMemoryA2aTaskStore` for single-node deployments, or `JdbcA2aTaskStore` (in `cluster/openhusky-cluster-jdbc`) for 100% stateless multi-pod A2A servers (auto-wired by `openhusky-spring-boot-starter` under `openhusky.cluster.mode=jdbc`).
  - Pure JDK `com.sun.net.httpserver.HttpHandler` (`A2aJdkHttpHandler`) with fail-closed `A2aHttpPrincipalResolver`, per-request `A2aRunOptionsResolver`, SSE heartbeats, and CORS support.

## Quickstart

### 1. Client: Mount Remote A2A Agents as Tools (`A2aToolkit`)

```java
try (A2aToolkit a2a = A2aToolkit.builder()
        .addAgent("billing", URI.create("https://billing-agent.internal"))
        .bearerToken(System.getenv("BILLING_AGENT_TOKEN"))
        .streaming(true)
        .build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY"))))
             .model(ModelSpec.custom("gpt-4.1", 1_047_576, 32_768))
             .tools(a2a.tools())
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("a2a__billing")
                     .build())
             .build()) {

    AgentSession session = runtime.openSession();
    RunResult result = session.prompt("Ask the billing agent to verify invoice #INV-42.");
    System.out.println(result.finalText());
}
```

### 2. Server: Expose Any `AgentRuntime` Over Pure JDK HTTP (`A2aJdkHttpHandler`)

```java
A2aTaskRunner runner = A2aTaskRunner.builder(runtime)
        .name("billing-agent")
        .description("Handles invoice verification and refund approvals")
        .version("1.0.0")
        .url("http://localhost:8090/a2a")
        .streaming(true)
        .build();

A2aJdkHttpHandler handler = A2aJdkHttpHandler.builder(runner)
        .rpcPath("/a2a")
        .publicAgentCard(true)
        .principalResolver(exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!"Bearer secret-token".equals(auth)) {
                throw A2aAuthException.unauthorized("Missing or invalid bearer token");
            }
            return Principal.of("service-client", "acme");
        })
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress(8090), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor());
server.createContext("/", handler);
server.start();
```

### 3. Spring Boot Integration (`openhusky-spring-boot-starter`)

Add `dev.openhusky:openhusky-a2a` alongside `openhusky-spring-boot-starter` and `spring-boot-starter-web`:

```yaml
openhusky:
  a2a:
    agent-name: billing-agent
    agent-description: Billing & Refunds A2A Agent
    rpc-path: /a2a
    public-agent-card: true
    streaming-enabled: true
```

Register a `SpringA2aPrincipalResolver` bean (fail-closed by default; or set `openhusky.a2a.allow-anonymous=true` for local development) to automatically expose `GET /.well-known/agent-card.json`, `GET /.well-known/agent.json`, and `POST /a2a` (`message/send`, `message/stream`, `tasks/get`, `tasks/cancel`).

## Testing

```bash
./mvnw -B -ntp test -pl protocols/openhusky-a2a -am
```

## RFC-033 可恢复交互

启用 Durable 绑定须配置可信主体、支持绑定的任务存储和 DurableTurnRuntime。JDBC 需 V6 与 `durableBindingEnabled(true)`。发送时提供稳定的 contextId 和 messageId。任务 ID 与 Turn ID 一致，发送与流式发送返回当前快照，跨节点通过 `tasks/get` 查询进展。仅允许回答用户问题和审批，禁止回填外部服务结果。详见[接入、验证与回滚指南](../../docs/guides/rfc-033-interactions-verification.md)。

## RFC-034 参数级权限与条件审批

Durable A2A 在 `SUSPENDED_WAITING_APPROVAL` 的现有 approval `DataPart` 中，仅按已授权的 `turnId`、`executionIncarnation` 与 `activeApprovalId` 匹配受控请求并增加可选安全 `reason`（含稳定 `ruleId` 与一次性提示），绝不直接暴露内部 `metadata`。详见[接入与独立验收指南](../../docs/guides/rfc-034-argument-policies-verification.md)。
