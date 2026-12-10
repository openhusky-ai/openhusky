# Trajectory Replay & Evaluation (`openhusky-eval`)

`extensions/openhusky-eval` turns agent quality from guesswork into **deterministic, zero-side-effect CI engineering**. Record production or DevUI trajectories, replay them offline with fail-closed tool stubbing and chaos fault injection, grade semantic quality with odd-vote LLM judges, and gate pull requests with `EvalSetDiff` and self-contained HTML reports.

## Maven Dependency

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-eval</artifactId>
</dependency>
```

## 1. Recording Trajectories (`TrajectoryRecorder`)

Install `TrajectoryRecorder` on any `AgentRuntime.Builder` via `OpenHuskyEval.installRecorder(...)`. Built-in `DefaultSensitiveKeyRedactor` strips secrets/tokens before writing cassettes to `InMemoryTrajectorySink` or `JsonlFileTrajectorySink`:

```java
import dev.openhusky.eval.*;

InMemoryTrajectorySink sink = new InMemoryTrajectorySink(); // or new JsonlFileTrajectorySink(path)
AgentRuntime.Builder builder = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .toolsFrom(new OrderTools());

TrajectoryRecorder recorder = OpenHuskyEval.installRecorder(builder, sink);
AgentRuntime runtime = builder.build();
```

You can also export recorded trajectories to OpenAI fine-tuning JSONL (`OpenAiJsonlTrajectoryExporter`) or ATIF format (`AtifTrajectoryExporter`), or import existing sessions via `SessionTrajectoryImporter`.

## 2. Fail-Closed Offline Replay & Chaos Fault Injection

Test prompt changes, guardrails, and tool orchestration in CI with **zero external HTTP calls and zero real side effects**:

- **`ReplayLlmProvider`**: Replays recorded LLM responses deterministically (step-by-step streaming chunks or injected errors).
- **`ReplayToolInterceptor`**: Intercepts tool calls and serves recorded results matching tool name + canonical JSON args (`ignoreArgPaths(...)` skips dynamic timestamps/UUIDs). Defaults to **`ReplayMissPolicy.FAIL`** (fail-closed) so unexpected tool calls never hit live APIs.
- **`ReplayToolProvider`**: Synthesizes virtual `AgentTool`s directly from a cassette when the real backing service/MCP server isn't even instantiated in unit tests.
- **`FaultInjector`**: Injects deterministic delays, tool error payloads, exceptions, or `AbortSignal` cancellations on specific tools and call indices to verify agent resilience.

```java
FaultInjector chaos = FaultInjector.builder()
        .delay("lookup_order", 0, Duration.ofMillis(150))
        .returnError("charge_card", 0, "GATEWAY_TIMEOUT")
        .build();

ReplayToolInterceptor replayTools = ReplayToolInterceptor.builder()
        .fromCassette(cassette)
        .ignoreArgPaths("$.requestId", "$.timestamp")
        .missPolicy(ReplayMissPolicy.FAIL)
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

Combine fast-fail deterministic checks (tool sequence, forbidden tools, required substrings, expected final state, max steps) with semantic LLM grading using three built-in presets and **odd-count majority voting** (`votes(3)` / `votes(5)`):

```java
LlmJudgeGrader rubricGrader = LlmJudgeGrader.builder(judgeClient, judgeModel)
        .rubric("Must confirm refund amount ($75.00), order ID (ORD-901), and cite policy REF-POL-2026.")
        .passingScore(0.8)
        .votes(3) // Odd majority vote for variance reduction
        .build();

// Also available:
// LlmJudgeGrader.responseEquivalence(judgeClient, judgeModel, referenceAnswer)
// LlmJudgeGrader.hallucinationCheck(judgeClient, judgeModel)
```

## 4. Declarative `EvalSet`, `EvalSetRunner`, `EvalSetDiff` & Offline HTML

Author evaluation suites as version-controlled JSON (`EvalSetLoader.fromJson(...)` / `EvalSetLoader.fromPath(path)` / `EvalSetLoader.fromResource(...)`) or export them directly from `OpenHuskyDevUi`:

```java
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

// Compute CI regression diff (supports pass@k and pass^k gating)
EvalSetDiff diff = EvalSetDiff.compute(baseline, candidate);

// Render a single-file, zero-CDN offline HTML diff report for GitHub Actions artifacts
HtmlEvalReportRenderer.writeDiff(Path.of("target/eval-diff.html"), baseline, candidate);

if (diff.hasRegressions()) {
    throw new AssertionError("Eval regression detected: " + diff.regressions());
}
```

::: tip Fast-Fail Cost Optimization
`EvalSetRunner` always runs deterministic checks (`ToolMatchMode`, `forbiddenTools`, `requiredSubstrings`, `expectedFinalState`, `expectedTerminationReason`, `maxSteps`) **first** — skipping the LLM Judge automatically when a case already failed deterministic assertions.
:::

## Next Steps

- [Embedded DevUI](/integrations/devui) — Export live debugging sessions directly to `EvalSet` JSON.
- [Production Recipes](/manual/recipes) — Copy the complete Offline CI Regression Gate recipe.
- [Testing & Troubleshooting Manual](/manual/testing-and-troubleshooting) — Offline testing patterns for JUnit 5 and CI pipelines.
