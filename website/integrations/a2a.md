# Agent2Agent Protocol (`openhusky-a2a`)

`openhusky-a2a` implements the **Agent2Agent (A2A)** JSON-RPC 2.0 + SSE protocol for cross-service and cross-organization agent interoperability. Publish any `AgentRuntime` as an A2A server with `/.well-known/agent-card.json` discovery, or connect remote A2A agents directly as standard `AgentTool`s.

## Maven Dependency

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-a2a</artifactId>
</dependency>
```

## Publishing an A2A Server

`A2aTaskRunner` maps A2A tasks (`message/send`, `message/stream`, `tasks/get`, `tasks/cancel`) onto `AgentRuntime` sessions, supporting both `InMemoryA2aTaskStore` and `JdbcA2aTaskStore` (`openhusky-cluster-jdbc`) for stateless multi-Pod deployments.

```java
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.a2a.model.*;
import dev.openhusky.a2a.server.*;
import dev.openhusky.ai.util.HuskyExecutors;

AgentCard card = AgentCard.builder("billing-specialist", "https://agents.acme.internal/a2a")
        .description("Resolves invoice disputes, duplicate charges, and credit memos.")
        .version("1.0.0")
        .capabilities(AgentCapabilities.defaults())
        .addSkill(AgentSkill.of("invoice-audit", "Invoice Audit", "Inspects invoices and refunds."))
        .build();

A2aTaskRunner taskRunner = A2aTaskRunner.builder(billingRuntime)
        .agentCard(card)
        .taskStore(new InMemoryA2aTaskStore()) // or JdbcA2aTaskStore in multi-Pod clusters
        .build();

A2aJdkHttpHandler handler = A2aJdkHttpHandler.builder(taskRunner)
        .principalResolver(exchange -> authenticateServiceToken(exchange))
        .publicAgentCard(true) // Serves /.well-known/agent-card.json & /.well-known/agent.json
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8085), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor());
server.createContext("/", handler);
server.start();
```

### Suspended HITL over A2A

When an A2A-backed `AgentRuntime` pauses on `ApprovalMode.SUSPEND`, `A2aTaskRunner` transitions the A2A task into **`INPUT_REQUIRED`** (`A2aTaskState.INPUT_REQUIRED`) carrying the `approvalId` and tool call metadata. Calling `message/send` or `message/stream` on the same `taskId` with a structured approval response (`A2aApprovalParser`) resumes execution seamlessly on any Pod.

## Consuming Remote A2A Agents as Tools (`A2aToolkit`)

`A2aToolkit` fetches remote `AgentCard`s automatically and wraps each remote agent as a callable `A2aAgentTool`:

```java
import dev.openhusky.a2a.client.A2aToolkit;
import dev.openhusky.core.tool.ToolExecutionMode;

try (A2aToolkit a2a = A2aToolkit.builder()
        .addAgent("billing", "https://billing-agent.acme.internal", ToolExecutionMode.PARALLEL_SAFE)
        .addAgent("security", "https://sec-agent.acme.internal", ToolExecutionMode.PARALLEL_SAFE)
        .bearerToken(serviceJwt)
        .streaming(true)
        .resilientStartup(true) // Don't fail startup if a remote peer is temporarily down
        .build()) {

    AgentRuntime coordinator = AgentRuntime.builder()
            .llmClient(client)
            .model(model)
            .tools(a2a.tools())
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allow("a2a__billing", "a2a__security")
                    .build())
            .build();
}
```

## Spring Boot Multi-Agent A2A Routing

With `openhusky-spring-boot-starter`, configuring multiple named agents under `openhusky.agents.*` automatically exposes per-agent A2A endpoints and agent cards:

- Default agent: `POST /a2a` & `GET /.well-known/agent-card.json`
- Named agents: `POST /a2a/{agent}` & `GET /a2a/{agent}/.well-known/agent-card.json`

All A2A MVC routes are **fail-closed by default** (`openhusky.a2a.allow-anonymous=false`) and require a `SpringA2aPrincipalResolver` bean in production.

## Next Steps

- [Multi-Agent & Flow Orchestration](/guide/multi-agent-and-flow) — Compare A2A against `SubagentTool`, Same-Session Handoffs, and `openhusky-flow`.
- [Spring Boot Integration](/manual/spring-boot-integration) — Configure `openhusky.a2a.*` and per-agent `AgentCard` metadata.
- [Multi-Pod Cluster & JDBC](/integrations/cluster) — Persist A2A tasks across Pods with `JdbcA2aTaskStore`.
