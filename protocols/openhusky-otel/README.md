# `openhusky-otel`

Optional OpenTelemetry GenAI semantic-convention instrumentation for `openhusky-core` and `openhusky-ai`.

`openhusky-core`, `openhusky-ai`, and `openhusky-session` remain zero-dependency and free of OpenTelemetry. Add `openhusky-otel` only when you want distributed tracing across agent runs, LLM steps, virtual-thread parallel tools, and nested `SubagentTool` delegations.

## Usage

### 1. Instrument `AgentRuntime` (Full Span Tree)

```java
OpenTelemetry openTelemetry = GlobalOpenTelemetry.get();

AgentRuntime.Builder builder = AgentRuntime.builder()
        .provider(myProvider)
        .model(myModel)
        .toolsFrom(myTools);

OpenHuskyOtel.install(builder, openTelemetry);
// Or with custom configuration (including opt-in OTel GenAI parts[] capture & trajectory correlation):
// OpenHuskyOtel.install(builder, openTelemetry, OpenHuskyOtelConfig.builder()
//         .agentName("support-agent")
//         .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.EVENT_ONLY)
//         .maxCapturedChars(4096)
//         .trajectoryUriResolver(runId -> "s3://trajectories/" + runId + ".jsonl")
//         .build());

AgentRuntime runtime = builder.build();
```

This records an `invoke_agent` span per run, `chat <model>` client spans per reasoning step, `execute_tool <tool>` spans per tool call (preserving parent linkage across parallel virtual threads and `SubagentTool` delegations), and lifecycle span events (`CompactionApplied`, `SteeringApplied`, `ApprovalRequested`, `ApprovalResolved`, `DoomLoopDetected`, `ModelRetryScheduled`).

### 2. Standalone `LlmClient` Instrumentation

```java
LlmClient client = LlmClient.of(myProvider)
        .withInterceptor(OpenHuskyOtel.llmInterceptor(openTelemetry));
```

## Configuration (`OpenHuskyOtelConfig`)

| Option | Default | Description |
| :--- | :--- | :--- |
| `agentName` | `null` | When non-blank, sets `gen_ai.agent.name` and names run spans `"invoke_agent <agentName>"`. |
| `contentCaptureMode` | `NO_CONTENT` | Controls bounded OTel GenAI `parts[]` capture: `NO_CONTENT` (PII-safe default), `SPAN_ONLY` (attaches `gen_ai.system_instructions`, `gen_ai.tool.definitions`, `gen_ai.input.messages`, `gen_ai.output.messages`, `gen_ai.tool.call.arguments`/`result` + `gen_ai.truncated`), `EVENT_ONLY` (emits `gen_ai.client.inference.operation.details` span events while keeping span attributes lean), or `SPAN_AND_EVENT`. |
| `captureContent` | `false` | Backward-compatible toggle mapping `true` → `SPAN_ONLY` and `false` → `NO_CONTENT`. |
| `maxCapturedChars` | `4096` | Per-field character limit for bounded content capture; triggers `gen_ai.truncated = true` when exceeded. |
| `trajectoryUriResolver` | `null` | Optional `Function<String, String>` resolving `runId` → external lossless trajectory URI (`openhusky.trajectory.uri` + `openhusky.trajectory.id` on `invoke_agent` spans) for zero-coupling correlation with `openhusky-eval`. |
| `recordLifecycleSpanEvents` | `true` | Records compaction, steering, approval, doom-loop, retry, and first-token events as Span Events. |
| `emitLegacyGenAiSystem` | `true` | Emits legacy `gen_ai.system` alongside `gen_ai.provider.name`. |
