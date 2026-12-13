# Embedded Developer Workbench (`openhusky-devui`)

`extensions/openhusky-devui` gives every OpenHusky agent an **instant, zero-Node, zero-OTel-collector visual debugger** embedded directly inside your JVM. Launch it in one line (`OpenHuskyDevUi.serve(runtime, 8089)`) during local development or mount it fail-closed under `/openhusky-ui` in Spring Boot.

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
        <artifactId>openhusky-devui</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-devui")
}
```

:::

## One-Line Launch & Multi-Agent Builder

```java
import dev.openhusky.devui.OpenHuskyDevUi;

// Binds strictly to http://127.0.0.1:8089 with a single "default" agent
try (AgentRuntime runtime = buildAgentRuntime();
     OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(runtime, 8089)) {
    System.out.println("DevUI running at " + devUi.baseUrl());
    Thread.currentThread().join();
}
```

Inspect multiple `AgentRuntime`s side by side, reuse an existing `AgUiRunner` or `AgUiApprovalBroker`, or enable read-only mode for staging inspection:

```java
try (OpenHuskyDevUi devUi = OpenHuskyDevUi.builder()
        .agent("triage", triageRuntime)
        .agent("billing", billingRuntime)
        .defaultAgent("triage")
        .host("127.0.0.1")
        .port(8089)
        .readOnly(false)
        .start()) {
    Thread.currentThread().join();
}
```

::: info Approval Broker Note
When using `ApprovalMode.BLOCKING` with an `AgentRuntime` that already holds its own `AgUiApprovalBroker`, pass the same instance via `.approvalBroker(broker)` or `.agent(name, runtime, existingRunner)`. `ApprovalMode.SUSPEND` works automatically across any `SessionStore` with zero shared broker.
:::

## Five Built-In Inspector Views

DevUI runs on JDK `com.sun.net.httpserver` (`DevUiJdkHttpServer`) and reads directly from `SessionStore` and live AG-UI SSE streams — **no OpenTelemetry collector, Docker Compose, or Node.js build required**:

| Inspector View | What You See |
| --- | --- |
| **1. Trace Waterfall Gantt** | Step-by-step LLM latency, tool execution bars, eager vs. sequential timing, token counts, and error callouts reconstructed directly from session entries. |
| **2. Step-by-Step State Diff** | Exact before/after diff of every `StatePatchEntry` across namespaces (`/plan`, `/cart`, `/billing`, etc.), including `null` key deletions. |
| **3. Compaction & Branch Tree** | Visual session tree showing `CompactionEntry` checkpoints and interactive one-click **`rewindTo`** and **`fork`** controls to test alternative prompts from any historical node. |
| **4. Handoff Timeline** | Chronological view of same-session `ProfileChangeEntry` transfers (`triage` → `billing`) with handoff reasons and active profile transitions. |
| **5. Unified HITL Approval Queue** | Inspect pending tool arguments, edit JSON arguments inline, and approve (`approveOnce`, `approveForSession`) or reject for both `BLOCKING` and `SUSPEND` modes. |

## One-Click `EvalSet` & Cassette Export (`DevUiEvalExporter`)

When `openhusky-eval` is on the classpath (`<optional>true</optional>` bridge inside `DevUiEvalExporter`), DevUI activates one-click export routes for any inspected session (returning HTTP `501` cleanly when `openhusky-eval` is absent):

- `GET /api/agents/{agent}/sessions/{sessionId}/export/evalset` — Exports a declarative `EvalSet` JSON ready for `EvalSetRunner` in CI.
- `GET /api/agents/{agent}/sessions/{sessionId}/export/cassette` — Exports a `TrajectoryCassette` JSONL file for deterministic offline replay.

This closes the entire **develop → inspect → export → CI regression gate** loop without hand-authoring test fixtures.

## Fail-Closed Security & Spring Boot Mounting (`/openhusky-ui`)

DevUI is engineered so an accidental production deployment can **never** expose agent internals anonymously:

1. **Disabled by default in Spring Boot**: `openhusky.devui.enabled` defaults to `false`.
2. **Loopback-only by default**: Standalone `OpenHuskyDevUi` refuses to bind non-loopback hosts without `.allowRemote(true)` or `.principalResolver(...)`; Spring Boot rejects non-loopback peers and proxy-forwarded (`X-Forwarded-For`) requests with **HTTP `403`** unless `openhusky.devui.allow-remote=true` is set.
3. **Auth gate on remote access**: If `allow-remote: true` is set without a `SpringDevUiPrincipalResolver` bean, Spring Boot **fails startup** unless `allow-anonymous-remote: true` is explicitly acknowledged.
4. **Optional read-only inspection**: Setting `openhusky.devui.read-only: true` disables all mutating routes (runs, steer, abort, approvals, rewind, fork, compact, delete) with **HTTP `403`**.

```yaml
# application-dev.yml
openhusky:
  devui:
    enabled: true
    path: /openhusky-ui
    allow-remote: false
    read-only: false
```

## Next Steps

- [Trajectory Replay & Evaluation](/integrations/eval) — Turn exported DevUI sessions into deterministic CI regression gates.
- [Checkpoints, Replay & Branching](/durable/checkpoints) — Understand the session tree entries visualized in DevUI.
- [Examples & Coding Harness](/manual/examples-and-harness) — Run `DevUiAndEvalLoopExample` offline to see the full loop in action.
- [Spring Boot Configuration](/reference/configuration) — Review all `openhusky.devui.*` properties.
