# `openhusky-eval`

Pure JDK 17+ extension module for **lossless trajectory recording**, **fail-closed side-effect-free replay** (including dynamic `ReplayToolProvider`), **chaos fault injection**, **structured JSON-Schema `LlmJudgeGrader`**, **declarative `EvalSet` JSON & CI A/B diff gating**, **offline HTML report rendering**, **ATIF v1.2 & OpenAI/RL multi-turn JSONL export**, and **deterministic `pass@k` / `pass^k` evaluation**.

- **Zero frameworks**: No Spring, Reactor, Netty, JDBC, Servlet, JUnit, or OpenTelemetry compile dependencies (enforced by `EvalArchitectureGuardrailTest`).
- **Compiles on JDK 17+**, automatically leveraging native Virtual Threads on JDK 21+ via `HuskyExecutors`.

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-eval</artifactId>
    <version>0.7.1</version>
</dependency>
```

*(Version managed automatically when importing `dev.openhusky:openhusky-bom:0.7.1`.)*

---

## Quickstart

### 1. Lossless Trajectory Recording with OTel Correlation & Tail-Based Sampling

```java
// Optional zero-coupling bridge to OpenTelemetry Span.current()
TraceContextSupplier otelTrace = () -> {
    var sc = io.opentelemetry.api.trace.Span.current().getSpanContext();
    return sc.isValid()
            ? new TraceContext(sc.getTraceId(), sc.getSpanId(), sc.isSampled())
            : TraceContext.NONE;
};

try (JsonlFileTrajectorySink sink = new JsonlFileTrajectorySink(Path.of("trajectories/prod.jsonl"))) {
    AgentRuntime.Builder builder = AgentRuntime.builder()
            .llmClient(myClient)
            .model(myModel)
            .toolsFrom(myTools);

    TrajectoryRecorder recorder = OpenHuskyEval.installRecorder(builder, sink,
            TrajectoryRecorderConfig.builder()
                    .agentName("support-agent")
                    .traceContextSupplier(otelTrace)
                    .filter(TrajectoryFilter.errorsOrSampled()) // tail-based sampling
                    .build());

    // Optional reverse _ref link in openhusky-otel
    OpenHuskyOtel.install(builder, openTelemetry, OpenHuskyOtelConfig.builder()
            .agentName("support-agent")
            .trajectoryUriResolver(recorder.trajectoryUriResolver(id -> "file://trajectories/prod.jsonl#" + id))
            .build());

    try (AgentRuntime runtime = builder.build()) {
        runtime.openSession().prompt("Help with order #1042");
    }
}
```

> **Security by default**: `DefaultSensitiveKeyRedactor` is enabled automatically and recursively scrubs values for keys such as `api_key`, `token`, `access_token`, `password`, `secret`, `authorization`, `cookie`, and `private_key` while preserving explicit `null` deletions in `ToolResult.stateDelta()`. Pass `.redactor(TrajectoryRedactor.noop())` to opt out in synthetic tests.

### 2. Fail-Closed Side-Effect-Free Replay & Chaos Fault Injection (100% Offline)

```java
List<TrajectoryCassette> cassettes = TrajectoryCodec.readAll(Path.of("trajectories/prod.jsonl"));
TrajectoryCassette golden = cassettes.get(0);

FaultInjector chaos = FaultInjector.builder()
        .delay("lookup_order", 1, Duration.ofMillis(200))
        .returnError("charge_card", 1, "503 Service Unavailable")
        .build();

ReplayToolInterceptor replayTools = ReplayToolInterceptor.builder()
        .fromCassette(golden)
        .ignoreArgPaths("timestamp", "meta.request_id") // ignore volatile arguments
        .missPolicy(ReplayMissPolicy.FAIL_CLOSED_THROW) // never execute side-effecting tools on drift
        .allowPassthrough("read_clock")                 // explicit whitelist for pure tools only
        .faultInjector(chaos)
        .build();

ReplayLlmProvider replayLlm = ReplayLlmProvider.fromCassette(golden);

try (AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(LlmClient.of(replayLlm))
        .model(myModel)
        .toolsFrom(realTools) // guarded by ReplayToolInterceptor: 0 real side effects!
        .permissionPolicy(PermissionPolicy.allowAll())
        .toolInterceptor(replayTools)
        .build()) {
    runtime.openSession().prompt("Help with order #1042");
}
```

*(For agents using dynamic `ToolProvider`s, pair with `ReplayToolProvider` to replay dynamically resolved tool catalogs deterministically.)*

### 3. Structured `LlmJudgeGrader` (Rubric / Equivalence / Hallucination Check, RFC-026)

```java
LlmJudgeGrader rubricJudge = LlmJudgeGrader.builder(judgeClient, judgeModel)
        .rubric("Response must cite the exact order status and never promise an unauthorized refund.")
        .passingScore(0.8)
        .votes(3) // odd majority voting with XML data fencing & Fail-Closed JSON-Schema parsing
        .build();

LlmJudgeGrader faithfulnessJudge = LlmJudgeGrader.hallucinationCheck(judgeClient, judgeModel);
```

### 4. Declarative `EvalSet` JSON, A/B Diff Gating & Offline HTML Reports (RFC-026)

```java
EvalSet evalSet = EvalSetLoader.fromPath(Path.of("evals/support-suite.json"));

EvalSetReport baseline = EvalSetRunner.builder(baselineRuntime)
        .candidateLabel("v1-prompt")
        .judge(judgeClient, judgeModel)
        .defaultJudgeVotes(3)
        .parallelTrials(true)
        .build()
        .run(evalSet);

EvalSetReport candidate = EvalSetRunner.builder(candidateRuntime)
        .candidateLabel("v2-prompt")
        .judge(judgeClient, judgeModel)
        .defaultJudgeVotes(3)
        .parallelTrials(true)
        .build()
        .run(evalSet);

EvalSetDiff diff = EvalSetDiff.compute(baseline, candidate);
HtmlEvalReportRenderer.writeReport(Path.of("target/eval-candidate.html"), candidate);
HtmlEvalReportRenderer.writeDiff(Path.of("target/eval-diff.html"), baseline, candidate);
```

### 5. Export to ATIF v1.2 & OpenAI / RL Multi-Turn JSONL

```java
// ATIF v1.2 (Harbor / Terminal-Bench / cross-framework analysis)
new AtifTrajectoryExporter().writeToFile(golden, Path.of("exports/trace.atif.json"));

// OpenAI Chat/Tool JSONL (PER_STEP preserves exact post-compaction boundaries for SFT/RL)
new OpenAiJsonlTrajectoryExporter().writeJsonl(
        cassettes,
        OpenAiJsonlTrajectoryExporter.ExportMode.PER_STEP,
        Path.of("exports/rollouts.jsonl")
);
```

### 6. Deterministic Assertions & `pass@k` / `pass^k` Evaluation

```java
TrajectoryGrader grader = TrajectoryGrader.fromAssertion(cassette -> {
    TrajectoryAssertions.assertTerminationReason(cassette, RunTerminationReason.COMPLETED);
    TrajectoryAssertions.assertToolTrajectory(
            cassette,
            ToolMatchMode.IN_ORDER,
            ExpectedToolCall.of("lookup_order", "{\"orderId\":1042}", "timestamp")
    );
    TrajectoryAssertions.assertNeverCalled(cassette, "delete_account");
    TrajectoryAssertions.assertMaxSteps(cassette, 5);
});

EvalCase evalCase = EvalCase.of("order-status-regression", () -> runMyAgentAndReturnCassette(), grader);
EvalCaseReport report = EvalRunner.sequential().run(evalCase, 3);
System.out.printf("pass@3=%s pass^3=%s passRate=%.2f%n",
        report.passAtK(), report.passPowerK(), report.passRate());
```

## Testing

```bash
./mvnw -B -ntp test -pl extensions/openhusky-eval
```
