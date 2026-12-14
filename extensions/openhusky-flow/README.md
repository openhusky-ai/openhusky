# `openhusky-flow`

Pure JDK 17+ (native JDK 21+ Virtual Threads via `HuskyExecutors`) lightweight deterministic multi-agent orchestration module — **zero third-party dependencies** beyond `openhusky-core` (no Spring, Reactor, Netty, LangGraph4j, OTel, Servlet, or JDBC; enforced by `FlowArchitectureGuardrailTest`).

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-flow</artifactId>
    <version>0.7.2</version>
</dependency>
```

*(Version managed automatically when importing `dev.openhusky:openhusky-bom:0.7.2`.)*

## Primitives

- **`Flows.agent(name, runtime)` (`AgentFlowNode`)**: Wraps any `AgentRuntime` with `{{var}}` prompt templating (`.inputTemplate(...)` / `.inputMapper(...)`), `.outputKey(...)` blackboard capture, per-node `.runOptions(...)` / `.runOptionsProvider(...)`, and `.sessionIsolation(SessionIsolation.SHARED | ISOLATED)` + `.inheritParentHistory(true)`. Newly isolated sessions use the executing runtime’s `agentId`, including forks that inherit another agent’s history. Existing session headers stay unchanged.
- **`Flows.step(name[, outputKey], fn)` (`StepFlowNode`)**: Pure-Java deterministic transformation, validation, or API step consuming zero LLM tokens.
- **`Flows.sequential(name, nodes...)` (`SequentialFlowNode`)**: Ordered pipeline that halts immediately on `FlowStatus.SUSPENDED_WAITING_APPROVAL`, `ABORTED`, or `FAILED`.
- **`Flows.parallel(name[, failurePolicy], branches...)` (`ParallelFlowNode`)**: Virtual-thread fan-out/join with **mandatory isolated child sessions** (`<parentSessionId>-flow-<shortRunId>-<branch>-<idx>`) and branch-local blackboard deltas so sibling branches never contend on parent `SessionStore` or `FlowContext`. Supports `FailurePolicy.FAIL_FAST` and `FailurePolicy.COLLECT_ALL`, plus custom joiners via `Flows.parallelBuilder(name)`.
- **`Flows.route(name, selector, routes, fallback)` (`RouterFlowNode`)**: Fail-closed conditional branching driven by deterministic logic or a classifier agent.
- **`Flows.loop(name, body, continueCondition, maxIterations)` / `Flows.whileLoop(...)` (`LoopFlowNode`)**: Bounded post-condition or pre-condition iterative loops (e.g., Draft → Critique → Revise).
- **`FlowContext` & `FlowObserver`**: `ReentrantLock`-protected blackboard, cascading `AbortSignal`, unified `AgentEvent` forwarding, and lifecycle hooks (`FlowStarted`, `NodeStarted`, `NodeFinished`, `FlowFinished`).

## Quickstart

```java
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.flow.*;

import java.util.Map;

FlowNode researchAndDraft = Flows.sequential("research-and-draft",
        Flows.parallel("gather-signals", FailurePolicy.FAIL_FAST,
                Flows.agent("market-analyst", analystRuntime)
                        .inputTemplate("Summarize market trends for: {{input}}")
                        .outputKey("market")
                        .build(),
                Flows.agent("risk-analyst", riskRuntime)
                        .inputTemplate("List top compliance risks for: {{input}}")
                        .outputKey("risks")
                        .build()
        ),
        Flows.loop("draft-and-critique",
                Flows.sequential("iteration",
                        Flows.agent("writer", writerRuntime)
                                .inputTemplate("Write executive brief using:\nMarket: {{market}}\nRisks: {{risks}}")
                                .outputKey("draft")
                                .build(),
                        Flows.agent("reviewer", reviewerRuntime)
                                .inputTemplate("Reply APPROVED or list fixes for:\n{{draft}}")
                                .outputKey("review")
                                .build()
                ),
                ctx -> !String.valueOf(ctx.get("review").orElse("")).startsWith("APPROVED"),
                3
        )
);

FlowContext ctx = FlowContext.builder("flow-session-1")
        .principal(Principal.of("user-42", "acme"))
        .input("Launching an EU AI procurement copilot")
        .build();

FlowResult result = Flows.run(researchAndDraft, ctx);
System.out.println(result.status() + " -> " + result.output());
```

## Testing

```bash
./mvnw -B -ntp test -pl extensions/openhusky-flow
```
