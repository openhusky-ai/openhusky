# Deterministic Flow Orchestration (`openhusky-flow`)

`extensions/openhusky-flow` is a **zero-third-party-dependency** deterministic workflow orchestrator built directly on `openhusky-core` and `HuskyExecutors`. Compose `AgentRuntime` nodes and pure Java transformations into sequential pipelines, virtual-thread parallel fan-outs with mandatory child session isolation, conditional routers, and bounded refinement loops.

::: info How `openhusky-flow` Complements `DurableTurnRuntime`
- **`openhusky-flow`** orchestrates **deterministic multi-step / parallel DAG workflows** in memory inside a JVM—combining zero-token Java `Flows.step(...)` transforms, parallel research fan-outs, conditional routers, and bounded critique loops.
- **`DurableTurnRuntime`** provides **per-turn crash recovery, JDBC queueing, fencing leases, write-ahead tool journals, and resumable SSE** across Kubernetes pod restarts.
- Inside a `FlowNode`, `Flows.agent(...)` drives `AgentRuntime` sessions with full `Principal`, `RunOptions`, and `SUSPENDED_WAITING_APPROVAL` propagation; for long-lived, crash-resilient individual agent turns or cross-pod resumable endpoints, pair your flow services with [Durable Execution](/durable/).
:::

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
        <artifactId>openhusky-flow</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-flow")
}
```

:::

## Core Primitives (`Flows.*`)

| Factory Method | Node Type | Behavior |
| --- | --- | --- |
| `Flows.agent(name, runtime)` | `AgentFlowNode` | Wraps an `AgentRuntime` with `inputTemplate("... {{var}} ...")`, `inputMapper`, `outputKey`, `sessionIsolation`, and `runOptionsProvider`. |
| `Flows.step(name, [outputKey], fn)` | `StepFlowNode` | Pure Java deterministic function reading/writing `FlowContext` blackboard variables (**0 LLM tokens**). |
| `Flows.sequential(name, nodes...)` | `SequentialFlowNode` | Executes nodes in order; short-circuits immediately on `SUSPENDED_WAITING_APPROVAL`, `ABORTED`, or `FAILED`. |
| `Flows.parallel(name, [policy], branches...)` | `ParallelFlowNode` | Runs branches concurrently on Virtual Threads (`HuskyExecutors`) with **mandatory isolated child sessions**, `FailurePolicy.FAIL_FAST` (default) or `COLLECT_ALL`, and optional `joinOutputCombiner`. |
| `Flows.route(name, selector, routes, fallback)` | `RouterFlowNode` | Dispatches by key from `selector.apply(ctx)`; fail-closed if no match and `fallback == null`. |
| `Flows.loop(name, body, continueCond, maxIter)` | `LoopFlowNode` | Post-condition bounded loop (`maxIterations >= 1`, e.g., Draft → Critique → Revise). |
| `Flows.whileLoop(name, continueCond, body, maxIter)` | `LoopFlowNode` | Pre-condition bounded loop (`maxIterations >= 1`). |

## End-to-End Example

```java
import dev.openhusky.core.tool.Principal;
import dev.openhusky.flow.*;

import java.util.Map;

FlowNode parallelResearch = Flows.parallelBuilder("parallel_research")
        .failurePolicy(FailurePolicy.FAIL_FAST)
        .branch(Flows.agent("billing_analyst", billingRuntime)
                .inputTemplate("Analyze billing evidence for ticket: {{normalizedTicket}}")
                .outputKey("billingSummary")
                .build())
        .branch(Flows.agent("risk_analyst", riskRuntime)
                .inputTemplate("Assess fraud risk for ticket: {{normalizedTicket}}")
                .outputKey("riskAssessment")
                .build())
        .build();

FlowNode refinementLoop = Flows.loop(
        "critique_loop",
        Flows.sequential("draft_and_check",
                Flows.agent("drafter", drafterRuntime)
                        .inputTemplate("Draft resolution (attempt {{loopIteration}}): {{billingSummary}} | {{riskAssessment}}")
                        .outputKey("draft")
                        .build(),
                Flows.step("quality_gate", "approved",
                        ctx -> ctx.getString("draft").contains("POLICY-") ? "true" : "false")),
        ctx -> !"true".equals(ctx.getString("approved")),
        3
);

FlowNode pipeline = Flows.sequential("dispute_pipeline",
        Flows.step("normalize", "normalizedTicket", ctx -> ctx.input().trim().toUpperCase()),
        parallelResearch,
        Flows.route("risk_router",
                ctx -> ctx.getString("riskAssessment").contains("HIGH") ? "HIGH" : "LOW",
                Map.of("HIGH", refinementLoop, "LOW", autoApproveStep),
                autoApproveStep)
);

FlowContext ctx = FlowContext.builder("flow-parent-1")
        .principal(Principal.of("ops-alice", "acme-corp"))
        .input("ticket=inv-2026-88 duplicate=$450")
        .observer(myFlowObserver)
        .build();

FlowResult result = Flows.run(pipeline, ctx);
```

## Safety Invariants Built into `openhusky-flow`

### 1. Mandatory Isolated Child Sessions in `parallel` (`<= 128` Chars)

Running two parallel LLM agents against the same parent session ID would cause `SessionBusyException` or interleaved history corruption. `ParallelFlowNode` automatically assigns every branch a deterministic, isolated child session ID bounded strictly to `<= 128` characters (safe for PostgreSQL/MySQL `VARCHAR(128)` primary keys).

### 2. Sibling `outputKey` Collision Guard

At flow construction time, `ParallelFlowNode.Builder#build()` inspects every branch implementing `DeclaredOutputKey` and **throws immediately** if two sibling branches declare the same `outputKey`, preventing silent race conditions on the `FlowContext` blackboard.

### 3. `SUSPENDED_WAITING_APPROVAL` HITL Passthrough

If any nested `AgentFlowNode` triggers a suspended approval (`ApprovalMode.SUSPEND`):
- Execution halts cleanly and bubbles `FlowResult` with `result.isSuspended() == true` (`FlowStatus.SUSPENDED_WAITING_APPROVAL`).
- `result.pendingApproval()` carries `PendingApprovalInfo`, `result.suspendedSessionId()` provides the exact session ID (including isolated child session IDs inside parallel branches), and `result.suspendedNodeName()` identifies the paused node.
- Resume directly on `runtime.openSession(result.suspendedSessionId(), principal).resumeApproval(approvalId, decision)`.

## Observing Flows (`FlowObserver`)

Attach a `FlowObserver` via `FlowContext.Builder#observer(...)` to bridge flow lifecycle events (`FlowStarted`, `NodeStarted`, `NodeFinished`, `FlowFinished`) into OpenTelemetry spans, structured logs, or custom metrics without coupling `openhusky-flow` to `io.opentelemetry.*`.

## Next Steps

- [Multi-Agent & Flow Orchestration](/guide/multi-agent-and-flow) — Decide between `openhusky-flow`, Same-Session Handoffs, `SubagentTool`, and A2A.
- [Durable Execution Overview](/durable/) — Learn how `DurableTurnRuntime` adds crash-resilient queueing and cross-pod recovery.
- [Production Recipes](/manual/recipes) — Copy the complete Parallel Research & Critique Loop recipe.
- [Examples & Coding Harness](/manual/examples-and-harness) — Run `MultiAgentHandoffAndFlowExample` offline.
