# OpenTelemetry GenAI & Metrics (`openhusky-otel`)

`openhusky-otel` provides native **OpenTelemetry GenAI Semantic Convention spans** and **13 low-cardinality production metrics** covering LLM latency, TTFT, token consumption, tool execution, HITL wait times, doom loops, guardrails, tenant quotas, LLM retries, and agent handoffs — with full Micrometer parity in Spring Boot.

## Maven Dependency

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-otel</artifactId>
</dependency>
```

## One-Line Installation

```java
import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.otel.OpenHuskyOtelConfig;
import io.opentelemetry.api.OpenTelemetry;

OpenHuskyOtelConfig otelConfig = OpenHuskyOtelConfig.builder()
        .agentName("support-copilot")
        .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.NO_CONTENT) // PII-safe default
        .metricsEnabled(true)
        .recordLifecycleSpanEvents(true)
        .build();

LlmClient client = LlmClient.builder(provider)
        .interceptor(OpenHuskyOtel.llmInterceptor(openTelemetry, otelConfig))
        .build();

AgentRuntime.Builder runtimeBuilder = AgentRuntime.builder()
        .llmClient(client)
        .model(model);

OpenHuskyOtel.install(runtimeBuilder, openTelemetry, otelConfig);
AgentRuntime runtime = runtimeBuilder.build();
```

## Span Hierarchy & Dynamic Handoff Attribution

Every agent turn emits a clean distributed trace tree:
- **`invoke_agent <agentName>`** (root run span): Carries `gen_ai.agent.name` (dynamically updated on `AgentEvent.AgentHandoff`), `gen_ai.conversation.id`, token totals, termination reason, and optional lifecycle span events (`handoff`, `guardrail`, `compaction`, `approval`).
- **`chat <model>`** (child LLM span): Records `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.response.model`, `gen_ai.usage.input_tokens`, `gen_ai.usage.output_tokens`, cache read/creation tokens, finish reason, and TTFT.
- **`execute_tool <toolName>`** (child tool span): Records tool arguments (only when `contentCaptureMode` opts in), execution duration (excluding HITL approval wait), eager flag, and error status.

### Content Capture Modes (`ContentCaptureMode`)

| Mode | Behavior |
| --- | --- |
| `NO_CONTENT` (default) | Zero prompt/response/tool-argument payloads recorded (GDPR/PII safe). |
| `SPAN_ONLY` | Truncated content (`maxCapturedChars`, default `4096`) stored as span attributes. |
| `EVENT_ONLY` | Content emitted as OTel span events only. |
| `SPAN_AND_EVENT` | Emitted on both span attributes and span events. |

## All 13 Low-Cardinality OTel Metrics

Every metric strictly bounds label cardinality (never putting raw `sessionId`, `runId`, `userId`, or unbounded error messages in metric tags):

| Metric Name | Instrument | Unit | Key Attributes |
| --- | --- | --- | --- |
| `gen_ai.client.token.usage` | `LongHistogram` | `{token}` | `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.response.model`, `gen_ai.token.type` (`input`/`output`/`cache_read`/`cache_creation`) |
| `gen_ai.client.operation.duration` | `DoubleHistogram` | `s` | `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.response.model`, `error.type` |
| `gen_ai.client.operation.time_to_first_chunk` | `DoubleHistogram` | `s` | `gen_ai.provider.name`, `gen_ai.request.model` |
| `openhusky.tool.execution.duration` | `DoubleHistogram` | `s` | `gen_ai.agent.name`, `gen_ai.tool.name`, `openhusky.tool.outcome`, `openhusky.tool.eager` |
| `openhusky.tool.calls` | `LongCounter` | `{call}` | `gen_ai.agent.name`, `gen_ai.tool.name`, `openhusky.tool.outcome`, `openhusky.tool.eager` |
| `openhusky.hitl.approvals.pending` | `LongUpDownCounter` | `{approval}` | `gen_ai.agent.name`, `gen_ai.tool.name` |
| `openhusky.hitl.approval.wait.duration` | `DoubleHistogram` | `s` | `gen_ai.agent.name`, `gen_ai.tool.name`, `openhusky.approval.approved` |
| `openhusky.guardrail.doom_loop.count` | `LongCounter` | `{event}` | `gen_ai.agent.name`, `gen_ai.tool.name`, `openhusky.doom_loop.action` |
| `openhusky.guardrail.triggered.count` | `LongCounter` | `{event}` | `gen_ai.agent.name`, `openhusky.guardrail.direction`, `openhusky.guardrail.action`, `openhusky.guardrail.name`, `openhusky.guardrail.code` |
| `openhusky.quota.exceeded.count` | `LongCounter` | `{event}` | `gen_ai.agent.name`, `openhusky.quota.type` |
| `openhusky.run.completed` | `LongCounter` | `{run}` | `gen_ai.agent.name`, `openhusky.termination.reason` |
| `openhusky.llm.retries` | `LongCounter` | `{retry}` | `gen_ai.provider.name`, `gen_ai.request.model`, `openhusky.retry.reason` |
| `openhusky.agent.handoffs` | `LongCounter` | `{handoff}` | `openhusky.handoff.from_profile`, `openhusky.handoff.to_profile` |

## Micrometer Parity in Spring Boot

If your Spring Boot service uses Micrometer + `/actuator/prometheus` without an OpenTelemetry Meter SDK, `openhusky-spring-boot-starter` automatically registers `OpenHuskyMicrometerAutoConfiguration` exposing the exact same 13 metric names and low-cardinality tags. When OTel metrics are active, the Micrometer bridge backs off automatically to prevent double counting (configurable via `openhusky.metrics.micrometer.enabled`).

## Next Steps

- [Production Handbook](/manual/production-handbook) — Ready-to-use PromQL queries and Grafana alerts for all 13 metrics.
- [Embedded DevUI](/integrations/devui) — Visual local Trace Waterfall Gantt requiring zero OTel collector setup.
- [Spring Boot Integration](/manual/spring-boot-integration) — Configure `openhusky.otel.*` and `openhusky.metrics.micrometer.*`.
