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
// Or with custom configuration:
// OpenHuskyOtel.install(builder, openTelemetry, OpenHuskyOtelConfig.builder()
//         .agentName("support-agent")
//         .captureContent(false)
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
| `captureContent` | `false` | Fail-safe against PII leakage; when `true`, attaches bounded (max 4,096 chars) `gen_ai.tool.call.arguments` and `gen_ai.tool.call.result`. |
| `recordLifecycleSpanEvents` | `true` | Records compaction, steering, approval, doom-loop, and retry events as Span Events on the active `invoke_agent` span. |
| `emitLegacyGenAiSystem` | `true` | Emits legacy `gen_ai.system` alongside `gen_ai.provider.name`. |
