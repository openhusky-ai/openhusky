# Trajectory Replay & Evaluation (`openhusky-eval`)

`extensions/openhusky-eval` turns agent quality from guesswork into **deterministic, zero-side-effect CI engineering**. Record redacted JSONL trajectories, replay them offline with fail-closed tool stubbing and chaos fault injection, grade semantic quality with odd-vote LLM judges, export ATIF v1.2 / OpenAI RL datasets, and gate pull requests with `EvalSetDiff` and self-contained HTML reports.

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
        <artifactId>openhusky-eval</artifactId>
        <scope>test</scope>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    testImplementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    testImplementation("dev.openhusky:openhusky-eval")
}
```

:::

## 1. Redacted Trajectory Recording & Dataset Export

Install `TrajectoryRecorder` via `OpenHuskyEval.installRecorder(...)`. Built-in `DefaultSensitiveKeyRedactor` strips API keys, tokens, and secrets before writing cassettes to `InMemoryTrajectorySink` or `JsonlFileTrajectorySink`:

```java
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.eval.*;

InMemoryTrajectorySink sink = new InMemoryTrajectorySink(); // Or new JsonlFileTrajectorySink(path)
AgentRuntime.Builder builder = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .toolsFrom(new OrderTools());

TrajectoryRecorder recorder = OpenHuskyEval.installRecorder(builder, sink);
AgentRuntime runtime = builder.build();
```

You can also import existing branches via `SessionTrajectoryImporter`, or export recorded cassettes to **ATIF v1.2** (`AtifTrajectoryExporter`) or **OpenAI fine-tuning / RL JSONL** (`OpenAiJsonlTrajectoryExporter` with `ExportMode.FINAL_TURN` or `ExportMode.PER_STEP`).

## 2. Fail-Closed Offline Replay & Chaos Fault Injection

Test prompt edits, guardrails, and tool orchestration in CI with **zero external HTTP calls and zero real side effects**:

- **`ReplayLlmProvider`**: Replays recorded `ChatResponse` streams step-by-step (supporting `ThinkingDelta`, `TextDelta`, `ToolCall*` streaming chunks, and recorded errors).
- **`ReplayToolProvider`**: Synthesizes fail-closed stub `AgentTool`s directly from a `TrajectoryCassette` (covering dynamic `ToolProvider`s, MCP tools, and `RunOptions.extraTools`). Invoking a stub without `ReplayToolInterceptor` throws `IllegalStateException`.
- **`ReplayToolInterceptor`**: Intercepts tool calls by `(toolName, canonicalArgs)` (`ignoreArgPaths(...)` skips dynamic timestamps/UUIDs). Defaults to **`ReplayMissPolicy.FAIL_CLOSED_THROW`** (or **`ReplayMissPolicy.FAIL_CLOSED_ERROR`**) so unmatched tool calls never hit live systems unless explicitly allowed via `allowPassthrough(...)`.
- **`FaultInjector`**: Injects deterministic delays, synthetic `ToolResult.error(...)` payloads, exceptions, or `AbortSignal` cancellations via `FaultRule`s before tool replay/execution.

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.eval.*;

import java.time.Duration;

FaultInjector chaos = FaultInjector.builder()
        .delay("lookup_order", 1, Duration.ofMillis(150))
        .returnError("charge_card", 1, "GATEWAY_TIMEOUT")
        .build();

ReplayToolInterceptor replayTools = ReplayToolInterceptor.builder()
        .fromCassette(cassette)
        .ignoreArgPaths("$.requestId", "$.timestamp")
        .missPolicy(ReplayMissPolicy.FAIL_CLOSED_THROW)
        .faultInjector(chaos)
        .build();

AgentRuntime replayRuntime = AgentRuntime.builder()
        .provider(ReplayLlmProvider.fromCassette(cassette))
        .model(model)
        .toolProvider(ReplayToolProvider.fromCassette(cassette))
        .toolInterceptor(replayTools)
        .permissionPolicy(PermissionPolicy.allowAll())
        .build();
```

## 3. LLM-as-a-Judge (`LlmJudgeGrader`)

Combine fast-fail deterministic assertions with semantic LLM grading using three built-in presets (`RUBRIC`, `RESPONSE_EQUIVALENCE`, `HALLUCINATION_CHECK`), XML data fencing, fail-closed JSON-Schema verdict parsing, and **odd-count majority voting** (`votes(3)` / `votes(5)`):

```java
LlmJudgeGrader rubricGrader = LlmJudgeGrader.builder(judgeClient, judgeModel)
        .rubric("Must confirm refund amount ($75.00), order ID (ORD-901), and cite policy REF-POL-2026.")
        .passingScore(0.8)
        .votes(3) // Odd majority vote reduces judge variance
        .build();

// Convenience presets:
// LlmJudgeGrader.responseEquivalence(judgeClient, judgeModel, referenceAnswer)
// LlmJudgeGrader.hallucinationCheck(judgeClient, judgeModel)
```

## 4. Declarative `EvalSet`, `EvalSetRunner`, `EvalSetDiff` & Offline HTML

Load declarative `EvalSet` suites from JSON (`EvalSetLoader.fromJson(...)` / `fromPath(path)` / `fromResource(...)`) or export them directly from `OpenHuskyDevUi`:

```java
import dev.openhusky.eval.*;

import java.nio.file.Path;

EvalSet suite = EvalSetLoader.fromPath(Path.of("evals/refund-regression.json"));

EvalSetReport baseline = EvalSetRunner.builder(baselineRuntime)
        .judge(judgeClient, judgeModel)
        .candidateLabel("v1-baseline")
        .build()
        .run(suite);

EvalSetReport candidate = EvalSetRunner.builder(candidateRuntime)
        .judge(judgeClient, judgeModel)
        .candidateLabel("v2-candidate")
        .build()
        .run(suite);

// Compute CI regression diff (supports GateMode.PASS_POWER_K and GateMode.PASS_AT_K)
EvalSetDiff diff = EvalSetDiff.compute(baseline, candidate, EvalSetDiff.GateMode.PASS_POWER_K);

// Render a single-file, zero-CDN offline HTML diff report for CI artifacts
HtmlEvalReportRenderer.writeDiff(Path.of("target/eval-diff.html"), baseline, candidate);

if (diff.hasRegressions()) {
    throw new AssertionError("Eval regression detected: " + diff.regressions());
}
```

::: tip Fast-Fail Cost Optimization
`EvalSetRunner` always executes deterministic assertions (`ToolMatchMode`, `forbiddenTools`, `requiredSubstrings`, `expectedFinalState`, `expectedTerminationReason`, `maxSteps`) **first** — automatically skipping `LlmJudgeGrader` when a case fails deterministic checks.
:::

## Next Steps

- [Embedded DevUI](/integrations/devui) — Export live debugging sessions directly to `EvalSet` JSON and cassettes.
- [Checkpoints, Replay & Branching](/durable/checkpoints) — Learn how `SessionTrajectoryImporter` maps session entries into replayable cassettes.
- [Production Recipes](/manual/recipes) — Copy the complete Offline CI Regression Gate recipe.
- [Testing & Troubleshooting Manual](/manual/testing-and-troubleshooting) — Offline testing patterns for JUnit 5 and CI pipelines.
