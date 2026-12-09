# Getting Started

Build and run a durable Java AI agent using either **Standard Java 17+** (framework-free) or **Spring Boot 3.4+**.

## Prerequisites

- **JDK 17 LTS** or newer (compiled class version `61.0` from `0.3.1+`; automatically enables native **Virtual Threads** on **JDK 21+** via `HuskyExecutors`, and falls back to named daemon thread pools on JDK 17).
- **Maven 3.9+** or **Gradle 8+**.
- **Compiler `-parameters` flag**: Recommended when omitting explicit `@ToolParam(name = "...")` attributes so `AnnotatedToolScanner` can read Java parameter names at runtime via reflection.
- An API key for OpenAI, Anthropic, Google Gemini, DeepSeek, or a local Ollama / LiteLLM endpoint (or a scripted `LlmProvider` for offline testing).

::: code-group

```xml [Maven Compiler Configuration (pom.xml)]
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

```kotlin [Gradle Compiler Configuration (build.gradle.kts)]
tasks.withType<JavaCompile> {
    options.release.set(17)
    options.compilerArgs.add("-parameters")
}
```

:::

---

## Path 1: Standard Java 17+ (Zero Framework Dependencies)

### 1. Import `openhusky-bom` & Add Modules

`openhusky-core` transitively brings in `openhusky-ai` and `openhusky-session`. Add `openhusky-session-sqlite` when you need durable WAL-mode SQLite persistence and FTS5 search.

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
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-core</artifactId>
    </dependency>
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

### 2. Define Declarative `@Tool` Methods

Annotate methods on any plain Java class. Mark read-only lookups with `mode = ToolExecutionMode.PARALLEL_SAFE` and `readOnly = true` so `AgentLoop` executes multiple calls concurrently on virtual threads while keeping state-mutating calls `SEQUENTIAL`.

```java
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;

public class OrderTools {

    @Tool(
            name = "lookup_order",
            description = "Look up order shipping status and ETA by order ID.",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult lookupOrder(
            ToolContext ctx,
            @ToolParam(name = "orderId", description = "Order identifier, e.g. #1042") String orderId
    ) {
        ctx.emitProgress("Querying fulfillment ledger for " + orderId + "...");
        return ToolResult.ok("{\"orderId\":\"" + orderId + "\",\"status\":\"IN_TRANSIT\",\"eta\":\"Tomorrow 14:00\"}");
    }

    @Tool(
            name = "refund_order",
            description = "Issue a full refund for an order (requires human approval).",
            mode = ToolExecutionMode.SEQUENTIAL,
            readOnly = false
    )
    public ToolResult refundOrder(
            @ToolParam(name = "orderId") String orderId,
            @ToolParam(name = "reason") String reason
    ) {
        return ToolResult.ok("{\"orderId\":\"" + orderId + "\",\"refunded\":true,\"reason\":\"" + reason + "\"}");
    }
}
```

### 3. Wire `AgentRuntime` & Execute a Session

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
                             "You are a concise support assistant for user " + ctx.principal().id())
                     .sessionStore(store)
                     .toolsFrom(new OrderTools())
                     .permissionPolicy(PermissionPolicy.failClosed()
                             .allow("lookup_order")
                             .requireApproval("refund_order")
                             .build())
                     .approvalHandler((req, signal) -> {
                         System.out.println("[HITL] Approving " + req.toolName() + " args=" + req.arguments());
                         return ApprovalDecision.approveOnce();
                     })
                     .stepInterceptor(DoomLoopGuardInterceptor.defaults())
                     .toolInterceptor(OutputOffloadToolInterceptor.inMemory(32_768))
                     .build()) {

            AgentSession session = runtime.openSession("order-1042", Principal.of("buyer-42"));
            RunResult result = session.prompt("Check order #1042 and summarize its ETA.", event -> {
                switch (event) {
                    case AgentEvent.TextDelta td -> System.out.print(td.delta());
                    case AgentEvent.ToolCallProgress tp -> System.out.println("\n[PROGRESS] " + tp.message());
                    default -> {}
                }
            });

            System.out.printf("%nCompleted in %d step(s), tokens=%d%n",
                    result.stepsExecuted(), result.totalUsage().totalTokens());
        }
    }
}
```

**Expected output:**

```text
[PROGRESS] Querying fulfillment ledger for #1042...
Order #1042 is currently IN_TRANSIT with an estimated delivery time of Tomorrow at 14:00.
Completed in 2 step(s), tokens=412
```

---

## Path 2: Spring Boot 3.4+ (`openhusky-spring-boot-starter`)

### 1. Add Dependencies

Import `openhusky-bom` (`0.6.0`) and add `openhusky-spring-boot-starter` alongside `openhusky-session-sqlite` (or `openhusky-session-jdbc` + `openhusky-cluster-jdbc` for multi-pod Kubernetes), `openhusky-agui`, or `openhusky-a2a` as needed.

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

### 2. Configure `application.yml`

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
  permissions:
    mode: FAIL_CLOSED
    allow-read-only-tools: true
    require-approval:
      - refund_order
  session:
    store: SQLITE
    path: ./data/sessions.db
```

### 3. Annotate Tool Beans & Inject `AgentRuntime`

```java
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.spring.OpenHuskyTools;
import org.springframework.stereotype.Service;

@OpenHuskyTools
public class InventoryTools {

    @Tool(description = "Check warehouse stock for a SKU",
          mode = ToolExecutionMode.PARALLEL_SAFE, readOnly = true)
    public ToolResult checkStock(@ToolParam(description = "Product SKU") String sku) {
        return ToolResult.ok("{\"sku\":\"" + sku + "\",\"inStock\":18}");
    }
}

@Service
public class OrderAssistantService {

    private final AgentRuntime runtime;

    public OrderAssistantService(AgentRuntime runtime) {
        this.runtime = runtime;
    }

    public String ask(String tenantId, String userId, String sessionId, String question) {
        AgentSession session = runtime.openSession(sessionId, Principal.of(userId, tenantId));
        return session.prompt(question).finalText();
    }
}
```

See [Embedding in Spring Boot](/manual/spring-boot-integration) for AOP proxy handling, `AgentRuntimeCustomizer`, and AG-UI Spring MVC SSE endpoints, and [Configuration Properties Reference](/reference/configuration) for all `openhusky.*` properties.

---

## Running Reference Applications from Source

Clone the repository to execute the full offline test suite or launch the Interactive Showcase (`openhusky-examples`) and Coding Agent Harness (`openhusky-harness`):

```bash
git clone https://github.com/openhusky-ai/openhusky.git
cd openhusky

# Run the offline test suite and ArchUnit guardrails across all 19 reactor modules (JDK 17+; JDK 21+ enables native Virtual Threads)
./mvnw -B -ntp test

# Launch the Unified Interactive Showcase (http://127.0.0.1:8080, zero API key required)
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java

# Launch the Coding Agent Harness (http://127.0.0.1:3080)
./mvnw -B -ntp -pl openhusky-harness -am test-compile exec:java \
  -Dexec.mainClass="dev.openhusky.harness.HarnessMain" \
  -Dexec.args="--port 3080 --workspace /tmp/openhusky-harness-ws"
```

## What to Explore Next

- [Model Gateway (`openhusky-ai`)](/guide/providers) — Wire protocols, `OpenAiCompat` flags, `RetryInterceptor`, `FallbackProvider`, and cost accounting.
- [Tools & Structured Output](/guide/tools-and-structured-output) — State deltas (`STATE_DELTA`), progress streaming, and typed `promptStructured(...)`.
- [Sessions, State & Live Control](/guide/sessions-and-control) — `fork()`, `rewindTo()`, `steer()`, `followUp()`, and cut-point-safe compaction.
- [Testing, Errors & Troubleshooting](/manual/testing-and-troubleshooting) — Scripted offline JUnit tests and exception diagnostics.
