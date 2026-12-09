# Agent2Agent Protocol (`openhusky-a2a`)

`openhusky-a2a` (RFC-015) provides a zero-framework, zero-Servlet, zero-JDBC **Agent2Agent (A2A)** Client and Server protocol adapter for `openhusky-core`—completing OpenHusky's open-protocol matrix alongside MCP, AG-UI, Agent Skills, and OpenTelemetry GenAI.

While `SubagentTool` handles in-process delegation within a single JVM, `openhusky-a2a` enables **cross-service, cross-language agent collaboration** over standard HTTP, `AgentCard` discovery, JSON-RPC 2.0, and SSE streaming.

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-a2a</artifactId>
    <version>0.6.0</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-a2a:0.6.0")
```

:::

---

## Symmetric Client & Server Architecture

| Side | Key Classes | Capabilities |
|---|---|---|
| **Protocol Model & Codec** | `AgentCard`, `AgentCapabilities`, `AgentSkill`, `A2aTask`, `A2aTaskState`, `A2aMessage`, `A2aPart` (`TextPart`, `DataPart`, `FilePart`), `A2aArtifact`, `A2aStreamEvent`, `A2aJsonRpcCodec` | Interoperable with A2A v0.3 / v1.0 conventions; tolerant `"kind"` / `"type"` / implicit-field `Part` deserialization; standard JSON-RPC 2.0 & A2A error codes (`-32700` to `-32004`). |
| **Client** | `A2aClient`, `A2aToolkit`, `A2aAgentTool` | Automatic `/.well-known/agent-card.json` (with `/.well-known/agent.json` fallback) discovery; mounts remote A2A agents directly into `AgentRuntime` as standard `a2a__<alias>` `AgentTool`s governed by `PermissionPolicy`, `ToolInterceptor`, `AbortSignal` → remote `tasks/cancel`, progress streaming, and W3C `traceparent`. |
| **Server** | `A2aTaskRunner`, `A2aTaskStore` (`InMemoryA2aTaskStore` / `JdbcA2aTaskStore`), `A2aJdkHttpHandler` | Maps `contextId` ↔ `sessionId`, maps `ApprovalMode.SUSPEND` ↔ A2A `input-required` HITL pause/resume (including `DataPart` decisions & `modifiedArguments`), enforces `SessionAccessPolicy` + fail-closed `A2aHttpPrincipalResolver`, and supports multi-pod `RunControlPlane.Command.Abort`. |

---

## Client: Mount Remote A2A Agents as Governed Tools

`A2aToolkit` mirrors `McpToolkit` ergonomics—discover remote agents and attach them straight into `AgentRuntime`:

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
        .streaming(true) // Streams TaskStatusUpdateEvent / TaskArtifactUpdateEvent to ToolContext.emitProgress
        .build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(llmClient)
             .model(modelSpec)
             .tools(a2a.tools()) // Registers "a2a__billing"
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("a2a__billing")
                     .build())
             .build()) {

    AgentSession session = runtime.openSession();
    RunResult result = session.prompt("Ask the billing agent to verify invoice #INV-42.");
    System.out.println(result.finalText());
}
```

Each `A2aAgentTool` (`a2a__<alias>`, `ToolExecutionMode.PARALLEL_SAFE` by default):
- Accepts `message` (required), optional `contextId` (multi-turn continuity), optional `taskId` (resuming an `input-required` task), and optional `data` (structured `DataPart` payloads / approval decisions).
- Propagates `ToolContext.abortSignal()` into both HTTP request interruption and a best-effort remote `tasks/cancel` call.
- Propagates optional W3C `traceparent` headers from `ToolContext.attributes()`.
- Returns `ToolResult.okWithDetails(text, details)` containing `taskId`, `contextId`, `state`, and any `input-required` metadata.

---

## Server: Expose Any `AgentRuntime` Over JDK `HttpServer`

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
        .description("Handles invoice verification and refund approvals")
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
                throw A2aAuthException.unauthorized("Missing bearer token");
            }
            return Principal.of("service-client", "acme");
        })
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress(8090), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor());
server.createContext("/", handler);
server.start();
```

### Exposed Routes & JSON-RPC Methods

- `GET /.well-known/agent-card.json` & `GET /.well-known/agent.json` → `AgentCard` JSON (configurable public discovery or authenticated).
- `POST /a2a` (configurable `rpcPath`):
  - `message/send` → synchronous JSON-RPC 2.0 `A2aTask` response.
  - `message/stream` → `text/event-stream` SSE (`Cache-Control: no-cache`, `X-Accel-Buffering: no`, configurable heartbeats) streaming `TaskStatusUpdateEvent`, `TaskArtifactUpdateEvent`, and terminal `TaskSnapshotEvent`.
  - `tasks/get` → tenant-checked task inspection (with optional `historyLength`).
  - `tasks/cancel` → cooperative cancellation via `AgentSession.abort(...)` / `RunControlPlane.Command.Abort` (multi-pod safe).

### `input-required` ↔ Suspended HITL Mapping

When the server `AgentRuntime` uses `ApprovalMode.SUSPEND`:
1. A tool requiring approval terminates the turn with `RunTerminationReason.SUSPENDED_WAITING_APPROVAL`, which `A2aTaskRunner` maps to `A2aTaskState.INPUT_REQUIRED` carrying a structured `DataPart` (`approvalId`, `toolCallId`, `toolName`, `arguments`, `reason`).
2. The remote caller resumes the exact suspended task by sending a follow-up `message/send` or `message/stream` with the same `taskId` / `contextId` and a `DataPart` containing `approvalId`, `kind` (`APPROVE_ONCE` | `APPROVE_SESSION` | `REJECT`), and optional `modifiedArguments`.

---

## Multi-Pod A2A & Spring Boot Auto-Configuration

When `openhusky-a2a`, `openhusky-spring-boot-starter`, and `spring-boot-starter-web` are on the classpath:

```yaml
openhusky:
  a2a:
    enabled: true
    mvc-enabled: true
    rpc-path: /a2a
    agent-name: billing-agent
    agent-description: Billing & Refunds A2A Agent
    agent-version: 1.0.0
    public-url: https://billing-agent.internal/a2a
    streaming-enabled: true
    public-agent-card: true
    allow-anonymous: false # Fail-closed: register a SpringA2aPrincipalResolver bean!
```

- **Fail-Closed by Default**: `OpenHuskyA2aMvcController` stays inactive until you define a `SpringA2aPrincipalResolver` bean (or explicitly set `openhusky.a2a.allow-anonymous=true` for local dev). Per-request BYOK overrides are supported via `SpringA2aRunOptionsResolver`.
- **Stateless Multi-Pod Persistence**: Add `openhusky-cluster-jdbc` and set `openhusky.cluster.mode=jdbc` — `OpenHuskyClusterAutoConfiguration` automatically replaces `InMemoryA2aTaskStore` with `JdbcA2aTaskStore` (`openhusky_a2a_tasks`), sharing task state and `Principal` ownership across all Kubernetes pods.

See [Multi-Pod Cluster & JDBC](/integrations/cluster), [Spring Boot Configuration Properties](/reference/configuration), and [RFC-015](https://github.com/openhusky-ai/openhusky/blob/main/docs/rfc/015-openhusky-a2a-spec.md).
