# OpenTelemetry GenAI Observability (`openhusky-otel`)

`openhusky-otel` provides zero-lock-in **OpenTelemetry GenAI** tracing for `AgentRuntime` and `LlmClient` while keeping `openhusky-core`, `openhusky-ai`, and `openhusky-session` completely free of OpenTelemetry API/SDK dependencies.

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-otel</artifactId>
    <version>0.5.0</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-otel:0.5.0")
```

:::

---

## Quick Setup (`OpenHuskyOtel.install`)

Install instrumentation onto any `AgentRuntime.Builder` in a single call before `.build()`:

```java
import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.otel.OpenHuskyOtelConfig;
import io.opentelemetry.api.GlobalOpenTelemetry;

AgentRuntime.Builder builder = AgentRuntime.builder()
        .provider(myProvider)
        .model(myModel)
        .toolsFrom(myTools);

OpenHuskyOtel.install(builder, GlobalOpenTelemetry.get(),
        OpenHuskyOtelConfig.builder()
                .agentName("support-desk")
                .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.NO_CONTENT) // Default PII-safe
                .maxCapturedChars(4096)                                                // Triggers gen_ai.truncated=true
                .trajectoryUriResolver(runId -> "s3://trajectories/" + runId + ".jsonl") // Optional _ref link to openhusky-eval
                .recordLifecycleSpanEvents(true)                                       // Lifecycle + first-token + 3-stage cancel events
                .emitLegacyGenAiSystem(true)                                           // Sets both gen_ai.provider.name & gen_ai.system
                .build());

AgentRuntime runtime = builder.build();
```

For standalone `LlmClient` instrumentation without `AgentRuntime`, wrap it with `OpenHuskyOtel.llmInterceptor(openTelemetry, config)`.

### `OpenHuskyOtelConfig` Options (OTel GenAI 2025–2026 Upgrade, RFC-017)

| Option | Type | Default | Description |
|---|---|---|---|
| `agentName` | `String` | `null` | Suffixes the root span name as `invoke_agent <agentName>` and sets `gen_ai.agent.name`. |
| `contentCaptureMode` | `ContentCaptureMode` | `NO_CONTENT` | Controls bounded OTel GenAI `parts[]` JSON capture: `NO_CONTENT` (PII-safe default), `SPAN_ONLY` (attaches `gen_ai.system_instructions`, `gen_ai.tool.definitions`, `gen_ai.input.messages`, `gen_ai.output.messages`, `gen_ai.tool.call.arguments`/`result` + `gen_ai.truncated`), `EVENT_ONLY` (emits `gen_ai.client.inference.operation.details` span event while keeping span attributes lean), or `SPAN_AND_EVENT`. |
| `captureContent` | `boolean` | `false` | Backward-compatible alias mapping `true` → `SPAN_ONLY` and `false` → `NO_CONTENT`. |
| `maxCapturedChars` | `int` | `4096` | Per-field character bound for captured GenAI content; emits `gen_ai.truncated = true` whenever clipped. |
| `trajectoryUriResolver` | `Function<String, String>` | `null` | Optional zero-coupling correlation hook mapping `runId` → external lossless trajectory URI (`openhusky.trajectory.uri` and `openhusky.trajectory.id` on `invoke_agent` spans) for pairing with [`openhusky-eval`](/integrations/eval). |
| `recordLifecycleSpanEvents` | `boolean` | `true` | Emits structured lifecycle, first-token (`gen_ai.client.first_token`), and 3-stage cancellation Span Events. |
| `emitLegacyGenAiSystem` | `boolean` | `true` | Emits `gen_ai.system` alongside `gen_ai.provider.name` for older collector compatibility. |

---

## Span Hierarchy & Virtual-Thread Context Propagation

`OpenHuskyOtel.install(...)` registers an `eventListener`, a `StepInterceptor`, and a `ToolInterceptor` backed by `OtelRunState`:

```text
invoke_agent support-desk                 (SpanKind.INTERNAL)
├── chat claude-sonnet-4-5-20250929       (SpanKind.CLIENT, stepIndex=1)
├── execute_tool search_catalog           (SpanKind.INTERNAL, virtual thread #1)
├── execute_tool check_inventory          (SpanKind.INTERNAL, virtual thread #2)
├── execute_tool research_subagent        (SpanKind.INTERNAL)
│   └── invoke_agent research-specialist  (nested SubagentTool parent-child span!)
└── chat claude-sonnet-4-5-20250929       (SpanKind.CLIENT, stepIndex=2)
```

### How Virtual-Thread Propagation Works

Because `AgentLoop` executes `PARALLEL_SAFE` tools on separate virtual threads and `SubagentTool` invokes a child `AgentRuntime` inside `execute_tool`, `OtelRunState` stores the active run's OpenTelemetry `Context` in a `ConcurrentHashMap<String, ActiveRun>` keyed by `runId`—and **never leaves a `Scope` open across event callbacks**. Each `StepInterceptor` and `ToolInterceptor` invocation attaches `parentCtx = contextOrCurrent(runId)` and activates `span.makeCurrent()` strictly within a `try (Scope ...)` block, so:

- Parallel `ToolBatchExecutor` virtual threads inherit the exact `invoke_agent` parent span.
- Nested `SubagentTool` calls run inside `execute_tool`'s active `Scope`, automatically making the child `invoke_agent` span a child of `execute_tool <subagent>`.

---

## GenAI Semantic Attributes & Lifecycle Span Events

### Recorded Span Attributes

| Span | Attributes |
|---|---|
| `invoke_agent` | `gen_ai.operation.name="invoke_agent"`, `gen_ai.conversation.id`, `gen_ai.agent.name`, `gen_ai.provider.name`, `gen_ai.system`, `gen_ai.request.model`, `gen_ai.usage.input_tokens`, `gen_ai.usage.output_tokens`, `gen_ai.usage.cache_read.input_tokens`, `gen_ai.usage.cache_creation.input_tokens`, `openhusky.session.id`, `openhusky.run.id`, `openhusky.principal.id`, `openhusky.tenant.id`, `openhusky.run.duration_ms`, `openhusky.run.termination_reason` (incl. `NO_PROGRESS`, `SUSPENDED_WAITING_APPROVAL`), `openhusky.stop.reason`, `openhusky.run.suspended`, `openhusky.lease.epoch`, `openhusky.cancel.stop_latency_ms`, `openhusky.cancel.cleanup_latency_ms`, `openhusky.trajectory.uri`, `openhusky.trajectory.id`, `error.type` |
| `chat <model>` | `gen_ai.operation.name="chat"`, `gen_ai.provider.name`, `gen_ai.system`, `gen_ai.request.model`, `gen_ai.request.temperature`, `gen_ai.request.max_tokens`, `gen_ai.response.model`, `gen_ai.response.finish_reasons`, token usage attributes, `openhusky.session.id`, `openhusky.run.id`, `openhusky.step.index`, `openhusky.llm.ttft_ms`, `openhusky.llm.generation_ms`, `openhusky.llm.total_ms`, optional `parts[]` JSON (`gen_ai.system_instructions`, `gen_ai.tool.definitions`, `gen_ai.input.messages`, `gen_ai.output.messages`, `gen_ai.truncated`), `error.type` |
| `execute_tool <tool>` | `gen_ai.operation.name="execute_tool"`, `gen_ai.tool.name`, `gen_ai.tool.call.id`, `openhusky.session.id`, `openhusky.run.id`, `openhusky.tenant.id`, `openhusky.tool.approval_wait_ms`, `openhusky.tool.execution_ms`, `openhusky.tool.eager`, `error.type` (`tool_error` on `ToolResult.isError()`), plus `gen_ai.tool.call.arguments` & `gen_ai.tool.call.result` when `SPAN_ONLY` / `SPAN_AND_EVENT` |

### Lifecycle, Content & Timing Span Events

When `recordLifecycleSpanEvents` is `true`, `OtelRunState` and `OtelLlmInterceptor` record structured Span Events:

- `gen_ai.client.first_token` (on `chat` span upon first streaming delta)
- `gen_ai.client.inference.operation.details` (on `chat` span when `ContentCaptureMode` is `EVENT_ONLY` or `SPAN_AND_EVENT`, carrying bounded `parts[]` JSON & `gen_ai.truncated`)
- `openhusky.compaction_applied` (`messages_before`, `messages_after`)
- `openhusky.steering_applied` (`skipped_tools_count`, optional `steering_text`)
- `openhusky.approval_requested` (`approval_id`, `tool_call_id`, `tool_name`)
- `openhusky.approval_resolved` (`approval_id`, `tool_name`, `approved`, `modified`)
- `openhusky.doom_loop_detected` (`tool_name`, `consecutive_count`, `action`)
- `openhusky.model_retry_scheduled` (`attempt`, `max_retries`, `delay_ms`, `reason`)
- `openhusky.cancel_accepted`, `openhusky.output_stopped`, `openhusky.cleanup_completed` (timestamped 3-stage RFC-016 cancellation milestones on `invoke_agent`)

---

## Privacy & Spring Boot OTLP Integration

- **PII-Safe by Default**: `captureContent` defaults to `false` so customer prompts, tool arguments, tool outputs, and steering text are never exported to external telemetry backends unless explicitly enabled. Even when enabled, strings are truncated to `4096` characters (`...[truncated]`).
- **Spring Boot Auto-Configuration**: When `openhusky-spring-boot-starter`, `openhusky-otel`, and an `OpenTelemetry` bean (e.g., from `spring-boot-starter-actuator` + `opentelemetry-exporter-otlp`) are on the classpath, `OpenHuskyOtelAutoConfiguration` registers an `AgentRuntimeCustomizer` automatically, configurable via `openhusky.otel.enabled`, `openhusky.otel.agent-name`, and `openhusky.otel.capture-content`.
