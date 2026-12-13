# Agent2Agent Protocol (`openhusky-a2a`)

`openhusky-a2a` implements the **Agent2Agent (A2A)** JSON-RPC 2.0 + SSE protocol for cross-service and cross-organization agent interoperability. Publish any `AgentRuntime` as a pure-JDK A2A server with `/.well-known/agent-card.json` discovery, or mount remote A2A agents directly as standard `AgentTool`s.

## Dependencies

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

## Publishing an A2A Server (`A2aTaskRunner` & `A2aJdkHttpHandler`)

`A2aTaskRunner` maps A2A RPC operations (`message/send`, `message/stream`, `tasks/get`, `tasks/cancel`) onto `AgentRuntime` sessions. It supports `InMemoryA2aTaskStore` for single-node runs and `JdbcA2aTaskStore` (`openhusky-cluster-jdbc`, package `dev.openhusky.cluster.jdbc.a2a`) for stateless multi-pod clusters using row-level `SELECT ... FOR UPDATE` locks.

```java
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.a2a.model.*;
import dev.openhusky.a2a.server.*;
import dev.openhusky.ai.util.HuskyExecutors;

import java.net.InetSocketAddress;

AgentCard card = AgentCard.builder("billing-specialist", "https://agents.acme.internal/a2a")
        .description("Resolves invoice disputes, duplicate charges, and credit memos.")
        .version("0.7.2")
        .capabilities(AgentCapabilities.defaults())
        .addSkill(AgentSkill.of("invoice-audit", "Invoice Audit", "Inspects invoices and refunds."))
        .build();

A2aTaskRunner taskRunner = A2aTaskRunner.builder(billingRuntime)
        .agentCard(card)
        .taskStore(new InMemoryA2aTaskStore()) // Or JdbcA2aTaskStore.builder(dataSource).build() for multi-pod
        .build();

A2aJdkHttpHandler handler = A2aJdkHttpHandler.builder(taskRunner)
        .principalResolver(exchange -> authenticateServiceToken(exchange))
        .publicAgentCard(true) // Serves /.well-known/agent-card.json & /.well-known/agent.json
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8085), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor("a2a-http-"));
server.createContext("/", handler);
server.start();
```

### Suspended HITL (`INPUT_REQUIRED`) & Multi-Pod Persistence

When an A2A-backed `AgentRuntime` pauses on `ApprovalMode.SUSPEND`:

1. `A2aTaskRunner` transitions the A2A task into **`A2aTaskState.INPUT_REQUIRED`** carrying the `approvalId` and tool call metadata, releasing the worker thread and session lease.
2. Calling `message/send` or `message/stream` on the same `taskId` with a structured approval response (`A2aApprovalParser`) resumes execution seamlessly—on any pod when backed by `JdbcA2aTaskStore` and `JdbcCluster`.

## Consuming Remote A2A Agents as Tools (`A2aToolkit`)

`A2aToolkit` fetches remote `AgentCard`s automatically at startup and wraps each remote peer as a callable `A2aAgentTool` supporting streaming progress events and `AbortSignal` cancellation propagation:

```java
import dev.openhusky.a2a.client.A2aRemoteConfig;
import dev.openhusky.a2a.client.A2aToolkit;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.ToolExecutionMode;

import java.net.URI;

try (A2aToolkit a2a = A2aToolkit.builder()
        .addAgent("billing", URI.create("https://billing-agent.acme.internal"), ToolExecutionMode.PARALLEL_SAFE)
        .addAgent(A2aRemoteConfig.builder("security", "https://sec-agent.acme.internal")
                .executionMode(ToolExecutionMode.PARALLEL_SAFE)
                .build())
        .bearerToken(serviceJwt)
        .streaming(true)
        .resilientStartup(true) // Record startup errors instead of failing if a peer is temporarily down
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
- [JDBC Multi-Pod Cluster](/integrations/cluster) — Persist A2A tasks across pods with `JdbcA2aTaskStore`.
- [HITL & Unknown-Effect Reconciliation](/durable/interactions) — Understand how `ApprovalMode.SUSPEND` works across pods.
- [Spring Boot Integration](/manual/spring-boot-integration) — Configure `openhusky.a2a.*` and per-agent `AgentCard` metadata.
