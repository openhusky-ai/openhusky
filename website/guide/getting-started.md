# Getting Started

Build a streaming tool-calling agent in pure Java 17+ (native Virtual Threads on JDK 21+) and inspect every step in the embedded DevUI in under five minutes—then scale the exact same agent to crash-resilient durable execution.

## Prerequisites

- **JDK 17 LTS or newer** (JDK 21+ automatically enables native Virtual Threads via `HuskyExecutors`)
- **Maven 3.9+** or **Gradle 8+**
- An API key for OpenAI, Anthropic, Google Gemini, Azure OpenAI, or any OpenAI-compatible gateway (or run completely offline with a stub `LlmProvider`)

## 1. Add the OpenHusky BOM (`0.7.2`)

Import `openhusky-bom` so every module version stays aligned. Add `openhusky-core` for the runtime and `openhusky-devui` for the one-line visual inspector.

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
        <artifactId>openhusky-core</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-devui</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-core")
    implementation("dev.openhusky:openhusky-devui")
}
```

:::

::: tip Keep parameter names for `@Tool` methods
Ensure `-parameters` is enabled in `maven-compiler-plugin` (or `options.compilerArgs.add("-parameters")` in Gradle) so `@Tool` parameter reflection preserves Java method parameter names when `@ToolParam(name = ...)` is omitted.
:::

## 2. Define a Typed `@Tool`

OpenHusky generates strict JSON Schema and pre-compiled parameter validators directly from Java types and annotations — zero external schema libraries required.

```java
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;

import java.util.Map;

public final class OrderTools {

    @Tool(
        name = "lookup_order",
        description = "Look up order shipping status and total amount by order ID.",
        mode = ToolExecutionMode.PARALLEL_SAFE,
        readOnly = true
    )
    public Map<String, Object> lookupOrder(
            ToolContext ctx,
            @ToolParam(name = "orderId", description = "Order ID, e.g. ORD-901", notBlank = true)
            String orderId
    ) {
        ctx.emitProgress("Querying order " + orderId + " for tenant " + ctx.principal().tenantId());
        return Map.of(
            "orderId", orderId,
            "status", "SHIPPED",
            "carrier", "DHL Express",
            "totalUsd", 149.00
        );
    }
}
```

## 3. Run Your First Streaming Agent

Wire an `LlmClient` over `Providers`, a `ModelSpec` from `ModelCatalog.defaults()`, your `@Tool` bean, and a fail-closed `PermissionPolicy`:

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.Principal;

public final class QuickstartApp {

    public static void main(String[] args) {
        ModelSpec model = ModelCatalog.defaults().require("gpt-4.1");
        LlmClient client = LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY")))
                .withInterceptor(RetryInterceptor.defaults());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(client)
                .model(model)
                .systemPrompt("You are a concise, helpful order-support assistant.")
                .toolsFrom(new OrderTools())
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow("lookup_order")
                        .build())
                .build()) {

            Principal caller = Principal.of("user-42", "acme-corp");
            AgentSession session = runtime.openSession("order-chat-1", caller);

            RunResult result = session.prompt(
                    "Where is order ORD-901?",
                    event -> {
                        if (event instanceof AgentEvent.ToolCallStarted ts) {
                            System.out.printf("%n[TOOL] %s(%s)%n", ts.toolName(), ts.argumentsJson());
                        } else if (event instanceof AgentEvent.TextDelta td) {
                            System.out.print(td.delta());
                        }
                    }
            );

            System.out.printf("%n%nStatus=%s, Steps=%d, Tokens=%d%n",
                    result.terminationReason(),
                    result.stepsExecuted(),
                    result.totalUsage().totalTokens());
        }
    }
}
```

## 4. Launch Embedded DevUI in One Line

Add `OpenHuskyDevUi.serve(runtime, 8089)` to chat interactively with your agent and inspect its Trace Waterfall Gantt, Step-by-Step State Diff, Branch Tree, Handoff Timeline, and HITL Approval queue — bound strictly to `127.0.0.1` by default:

```java
import dev.openhusky.devui.OpenHuskyDevUi;

try (AgentRuntime runtime = buildRuntime();
     OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(runtime, 8089)) {
    System.out.println("DevUI ready at " + devUi.baseUrl());
    Thread.currentThread().join();
}
```

Open `http://127.0.0.1:8089` in your browser. Every live run can be exported with one click as a declarative `EvalSet` JSON or replay cassette for CI regression testing.

## 5. Scale to Durable Execution (Zero Rewrite)

Because OpenHusky runs both direct and durable modes over the **same unified `AgentLoop`**, graduating `QuickstartApp` to crash-resilient multi-Pod execution requires **no changes** to `OrderTools`, prompts, or policies. Simply add `openhusky-cluster-jdbc`, wire `JdbcCluster` into `AgentRuntime`, and wrap it with `DurableTurnRuntime`:

```java
// Reuse the exact same AgentRuntime tools, model, and PermissionPolicy:
try (JdbcCluster cluster = JdbcCluster.builder(dataSource).schemaAutoInit(true).build();
     AgentRuntime runtime = AgentRuntime.builder()
             .instanceId("pod-1")
             .llmClient(client)
             .model(model)
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .turnStore(cluster.turnStore())
             .toolExecutionJournal(cluster.toolExecutionJournal())
             .approvalStore(cluster.approvalStore())
             .toolsFrom(new OrderTools())
             .permissionPolicy(PermissionPolicy.failClosed().allow("lookup_order").build())
             .build();
     DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
             .instanceId("pod-1")
             .autoStart(true)
             .build()) {

    TurnRecord submitted = durable.submit(caller, TurnSubmission.text("order-chat-1", "Where is order ORD-901?"));
    TurnRecord finished = durable.awaitCompletion(caller, submitted.turnId(), Duration.ofSeconds(30));
    System.out.println(finished.finalOutputText());
}
```

Head to the [Durable Quickstart](/durable/quickstart) for the complete runnable H2/PostgreSQL walkthrough including `ApprovalMode.SUSPEND` and `ToolContext.idempotencyKey()`.

## Spring Boot 3.x Quickstart

If you are embedding OpenHusky inside an existing Spring Boot 3.x service, replace `openhusky-core` with `openhusky-spring-boot-starter`, configure `application.yml`, and annotate your tool beans with `@OpenHuskyTools`:

```yaml
openhusky:
  provider:
    type: openai
    api-key: ${OPENAI_API_KEY}
    model: gpt-4.1
  permissions:
    mode: fail-closed
    allow:
      - lookup_order
  devui:
    enabled: true   # Mounted at /openhusky-ui (loopback-only by default)
```

See the full [Spring Boot Integration Manual](/manual/spring-boot-integration) for multi-provider fallback, multi-agent registries, `openhusky.durable.enabled=true`, and Prometheus metrics.

## Next Steps

- [Architecture & Design](/guide/architecture) — Understand the Three-Layer Architecture and ArchUnit module boundaries.
- [Durable Quickstart](/durable/quickstart) — Stand up crash-resilient multi-Pod turns over plain JDBC.
- [Model Gateway (`openhusky-ai`)](/guide/providers) — Configure OpenAI, Anthropic, Gemini, Azure OpenAI, Vertex AI, and fallback chains.
- [Tools & Structured Output](/guide/tools-and-structured-output) — Eager parallel tools, 0-RTT presentation tools, dynamic `ToolProvider`, and typed `promptStructured`.
