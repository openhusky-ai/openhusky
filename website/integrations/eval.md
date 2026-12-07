# Trajectory Recording, Fail-Closed Replay & Eval (`openhusky-eval`)

`openhusky-eval` (RFC-017, under `extensions/openhusky-eval`) is a pure-JDK 17+ extension module providing **lossless trajectory recording**, **fail-closed zero-side-effect replay**, **chaos fault injection**, **ATIF v1.2 & OpenAI/RL multi-turn JSONL export**, and **deterministic `pass@k` / `pass^k` evaluation**.

By architectural design (enforced by `EvalArchitectureGuardrailTest`), `openhusky-eval` depends **only** on `openhusky-core`—zero OpenTelemetry, Spring, Reactor, Netty, JDBC, Servlet, or JUnit dependencies in main sources.

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-eval</artifactId>
    <version>0.5.1</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-eval:0.5.1")
```

:::

---

## Dual-Plane Observability: Telemetry vs. Trajectories

Production AI agents have two conflicting data requirements:
- **Telemetry Plane (`openhusky-otel`)**: Real-time distributed traces exported to Jaeger / Tempo / Datadog / Grafana — must stay **bounded** (default 4,096 chars per captured attribute) and **PII-safe by default** (`NO_CONTENT`).
- **Trajectory & Evaluation Plane (`openhusky-eval`)**: **Lossless**, append-only JSONL cassettes storing the exact rendered `ChatRequest` (post dynamic `systemPrompt`, post `ContextPipeline` compaction, post tool-visibility filtering), `ChatResponse`, full `ToolResult` (including explicit `null` deletions in `stateDelta`), HITL `ApprovalOutcome`, and RFC-016 timings.

Both planes stay **zero-coupled** at compile time while supporting bi-directional correlation:
- `openhusky-eval` reads `TraceContext(traceId, spanId, sampled)` via a pure-Java `@FunctionalInterface TraceContextSupplier`.
- `openhusky-otel` attaches `openhusky.trajectory.uri` and `openhusky.trajectory.id` onto `invoke_agent` spans via `OpenHuskyOtelConfig.Builder#trajectoryUriResolver(...)`.

---

## 1. Lossless Trajectory Recording, Redaction & Tail Sampling

```java
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.eval.OpenHuskyEval;
import dev.openhusky.eval.model.TraceContext;
import dev.openhusky.eval.record.JsonlFileTrajectorySink;
import dev.openhusky.eval.record.TraceContextSupplier;
import dev.openhusky.eval.record.TrajectoryFilter;
import dev.openhusky.eval.record.TrajectoryRecorder;
import dev.openhusky.eval.record.TrajectoryRecorderConfig;
import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.otel.OpenHuskyOtelConfig;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;

import java.nio.file.Path;

// Zero-coupling bridge to current OpenTelemetry SpanContext
TraceContextSupplier otelTrace = () -> {
    var sc = Span.current().getSpanContext();
    return sc.isValid()
            ? new TraceContext(sc.getTraceId(), sc.getSpanId(), sc.isSampled())
            : TraceContext.NONE;
};

try (JsonlFileTrajectorySink sink = new JsonlFileTrajectorySink(Path.of("trajectories/prod.jsonl"))) {
    AgentRuntime.Builder builder = AgentRuntime.builder()
            .provider(myProvider)
            .model(myModel)
            .toolsFrom(myTools);

    TrajectoryRecorder recorder = OpenHuskyEval.installRecorder(builder, sink,
            TrajectoryRecorderConfig.builder()
                    .agentName("support-agent")
                    .traceContextSupplier(otelTrace)
                    .filter(TrajectoryFilter.errorsOrSampled()) // Tail-based sampling!
                    .build());

    // Optional reverse _ref link inside OTel invoke_agent spans
    OpenHuskyOtel.install(builder, GlobalOpenTelemetry.get(), OpenHuskyOtelConfig.builder()
            .agentName("support-agent")
            .trajectoryUriResolver(recorder.trajectoryUriResolver(id -> "file://trajectories/prod.jsonl#" + id))
            .build());

    try (AgentRuntime runtime = builder.build()) {
        runtime.openSession().prompt("Help with order #1042");
    }
}
```

### Security & Import Highlights
- **Redacted by Default**: `DefaultSensitiveKeyRedactor` is enabled automatically and recursively replaces sensitive key values (`api_key`, `token`, `access_token`, `password`, `secret`, `authorization`, `cookie`, `private_key`, etc.) with `[REDACTED]` while preserving explicit `null` deletions in `ToolResult.stateDelta()`. Pass `.redactor(TrajectoryRedactor.noop())` only in synthetic tests.
- **Tail-Based Sampling (`TrajectoryFilter`)**: Built-in filters include `all()`, `errorsOnly()`, `errorsOrSlow(Duration)`, and `errorsOrSampled()` — per-run buffers are always released unconditionally on `RunFinished`.
- **Import Existing Sessions (`SessionTrajectoryImporter`)**: Convert any existing `openhusky-session` active branch (`List<SessionEntry>`) directly into a seed `TrajectoryCassette`.

---

## 2. Fail-Closed Zero-Side-Effect Replay & Chaos Fault Injection

When upgrading models, tweaking prompts, or tuning `ContextPipeline`, replay production cassettes **100% offline** without risking real database writes, refunds, or external API calls:

```java
import dev.openhusky.eval.codec.TrajectoryCodec;
import dev.openhusky.eval.model.TrajectoryCassette;
import dev.openhusky.eval.replay.FaultInjector;
import dev.openhusky.eval.replay.ReplayLlmProvider;
import dev.openhusky.eval.replay.ReplayMissPolicy;
import dev.openhusky.eval.replay.ReplayToolInterceptor;

import java.nio.file.Path;
import java.time.Duration;

TrajectoryCassette golden = TrajectoryCodec.readAll(Path.of("trajectories/prod.jsonl")).get(0);

// Optional deterministic chaos injection on (toolName, 1-based callIndex)
FaultInjector chaos = FaultInjector.builder()
        .delay("lookup_order", 1, Duration.ofMillis(200)) // AbortSignal-aware delay
        .returnError("charge_card", 1, "503 Service Unavailable")
        .throwException("inventory_api", 2, () -> new IllegalStateException("connection reset"))
        .build();

ReplayToolInterceptor replayTools = ReplayToolInterceptor.builder()
        .fromCassette(golden)
        .ignoreArgPaths("timestamp", "meta.request_id") // Canonical JSON ignores volatile fields
        .missPolicy(ReplayMissPolicy.FAIL_CLOSED_THROW) // Default: never leak real side effects on drift
        .allowPassthrough("read_clock")                 // Explicit whitelist for pure read-only tools only
        .faultInjector(chaos)
        .build();

// Offline deterministic streaming LLM provider (also exercises RFC-016 eagerToolExecution)
ReplayLlmProvider replayLlm = ReplayLlmProvider.fromCassette(golden);

try (AgentRuntime runtime = AgentRuntime.builder()
        .provider(replayLlm)
        .model(myModel)
        .toolsFrom(realTools) // Protected by ReplayToolInterceptor: 0 real side effects!
        .permissionPolicy(PermissionPolicy.allowAll())
        .toolInterceptor(replayTools)
        .build()) {
    runtime.openSession().prompt("Help with order #1042");
}
```

### How `ReplayToolInterceptor` Works
- Indexes recorded tool calls (using `effectiveArgumentsJson` when modified by HITL approval, skipping `DENIED` calls) via `CanonicalJson` key sorting into per-key FIFO queues.
- Replays full `ToolResult` (`content`, `isError`, `stateNamespace`, null-preserving `stateDelta`, and `details`).
- **Fail-Closed Policies**: `ReplayMissPolicy.FAIL_CLOSED_THROW` throws `ReplayMissException` with a structured expected-vs-actual diff; `ReplayMissPolicy.FAIL_CLOSED_ERROR` returns a deterministic `ToolResult.error(...)` without executing the underlying `AgentTool`.

---

## 3. Standard Exporters (ATIF v1.2 & OpenAI / RL Multi-Turn JSONL)

```java
import dev.openhusky.eval.export.AtifTrajectoryExporter;
import dev.openhusky.eval.export.OpenAiJsonlTrajectoryExporter;

// Export to ATIF v1.2 (Harbor / Terminal-Bench / cross-framework analysis)
new AtifTrajectoryExporter().writeToFile(golden, Path.of("exports/trace.atif.json"));

// Export to OpenAI Chat/Tool JSONL for SFT & RL pipelines (verl / RELAX)
// PER_STEP preserves exact post-compaction context boundaries; FINAL_TURN emits one final rollout record
new OpenAiJsonlTrajectoryExporter().writeJsonl(
        cassettes,
        OpenAiJsonlTrajectoryExporter.ExportMode.PER_STEP,
        Path.of("exports/rollouts.jsonl")
);
```

---

## 4. Deterministic Assertions & `pass@k` / `pass^k` Eval Runner

`TrajectoryAssertions` and `EvalRunner` require **zero JUnit dependency**, so you can run regressions inside JUnit tests, CI CLI jobs, or scheduled evaluation services:

```java
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.eval.runner.EvalCase;
import dev.openhusky.eval.runner.EvalCaseReport;
import dev.openhusky.eval.runner.EvalRunner;
import dev.openhusky.eval.runner.ExpectedToolCall;
import dev.openhusky.eval.runner.ToolMatchMode;
import dev.openhusky.eval.runner.TrajectoryAssertions;
import dev.openhusky.eval.runner.TrajectoryGrader;

TrajectoryGrader grader = TrajectoryGrader.fromAssertion(cassette -> {
    TrajectoryAssertions.assertTerminationReason(cassette, RunTerminationReason.COMPLETED);
    TrajectoryAssertions.assertToolTrajectory(
            cassette,
            ToolMatchMode.IN_ORDER, // Also supports EXACT and ANY_ORDER
            ExpectedToolCall.of("lookup_order", "{\"orderId\":1042}", "timestamp")
    );
    TrajectoryAssertions.assertNeverCalled(cassette, "delete_account");
    TrajectoryAssertions.assertMaxSteps(cassette, 5);
    TrajectoryAssertions.assertMaxTotalTokens(cassette, 8_000);
});

EvalCase evalCase = EvalCase.of("order-status-regression", () -> runAgentAndReturnCassette(), grader);

// Run k trials sequentially or in parallel via HuskyExecutors
EvalCaseReport report = EvalRunner.sequential().run(evalCase, 3);
System.out.printf("pass@3=%s pass^3=%s passRate=%.2f avgScore=%.2f%n",
        report.passAtK(), report.passPowerK(), report.passRate(), report.averageScore());
```

See [OpenTelemetry GenAI Observability](/integrations/otel), [Testing, Errors & Troubleshooting](/manual/testing-and-troubleshooting), and [RFC-017](https://github.com/openhusky-ai/openhusky/blob/main/docs/rfc/017-trajectory-recording-replay-and-eval.md).
