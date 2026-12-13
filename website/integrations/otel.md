# OpenTelemetry GenAI & Metrics (`openhusky-otel`)

`openhusky-otel` instruments both **direct `AgentRuntime` runs** and **crash-resilient `DurableTurnRuntime` execution** with OpenTelemetry GenAI Semantic Convention spans and strictly low-cardinality metrics — with zero Spring dependencies in `openhusky-otel` itself and automatic Micrometer parity in `openhusky-spring-boot-starter`.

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
        <artifactId>openhusky-otel</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-otel")
}
```

:::

## Installing on Direct & Durable Runtimes

Install `OpenHuskyOtel` on `LlmClient`, `AgentRuntime.Builder`, and `DurableTurnRuntime.Builder`:

```java
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.otel.OpenHuskyOtelConfig;
import dev.openhusky.otel.OtelDurableTurnObserver;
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

// 1. Direct AgentRuntime tracing + 13 OTel metrics
OpenHuskyOtel.install(runtimeBuilder, openTelemetry, otelConfig);
AgentRuntime runtime = runtimeBuilder.build();

// 2. DurableTurnRuntime observer (attempt spans + queue/recovery/shared-store gauges)
try (OtelDurableTurnObserver durableObserver =
        OpenHuskyOtel.durableTurnObserver(openTelemetry, otelConfig, turnStore)) {
    DurableTurnRuntime durableRuntime = DurableTurnRuntime.builder(runtime)
            .turnStore(turnStore)
            .toolExecutionJournal(journal)
            .approvalStore(approvalStore)
            .observer(durableObserver)
            .build();
    // Close durableObserver on shutdown to unregister shared TurnStore batch gauges
}
```

*(If you do not need shared `TurnStore` batch gauges, `OpenHuskyOtel.install(durableBuilder, openTelemetry, otelConfig)` registers `OtelDurableTurnObserver` in one call.)*

## Span Hierarchy & Durable Turn Spans

```text
durable_turn                       [DurableTurnRuntime attempt span: turn.id, attempt, generation, recovered]
  └─ invoke_agent <agentName>      [Root AgentRuntime span: gen_ai.agent.name updated on handoffs]
       ├─ chat <model>             [OtelLlmInterceptor span: tokens, TTFT, finish reason, cache tokens]
       └─ execute_tool <toolName>  [Tool execution span: duration excluding HITL wait, eager flag]
```

- **`durable_turn`** (`OtelDurableTurnObserver`): Emitted per worker attempt with `openhusky.turn.id`, `openhusky.session.id`, `openhusky.turn.attempt`, `openhusky.turn.generation`, `openhusky.turn.recovered`, `openhusky.turn.phase`, `openhusky.turn.status`, and `openhusky.error.code`.
- **`invoke_agent <agentName>`**: Records `gen_ai.agent.name` (dynamically updated on `AgentEvent.AgentHandoff`), `gen_ai.conversation.id`, token totals, termination reason, optional `openhusky.trajectory.uri`, and lifecycle span events (`handoff`, `guardrail`, `compaction`, `approval`).
- **`chat <model>`**: Records `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.response.model`, `gen_ai.usage.input_tokens`, `gen_ai.usage.output_tokens`, cache read/creation tokens, finish reason, and time to first chunk (TTFT).
- **`execute_tool <toolName>`**: Records execution duration (strictly excluding HITL approval wait time), `openhusky.tool.eager`, and error status.

### Content Capture Modes (`ContentCaptureMode`)

| Mode | Behavior |
| --- | --- |
| `NO_CONTENT` (default) | Zero prompt/response/tool-argument payloads recorded (GDPR/PII safe). |
| `SPAN_ONLY` | Truncated content (`maxCapturedChars`, default `4096`) attached as span attributes. |
| `EVENT_ONLY` | Bounded JSON content emitted as `gen_ai.client.inference.operation.details` span events only. |
| `SPAN_AND_EVENT` | Emitted on both span attributes and span events. |

## All 13 Low-Cardinality Core Metrics (`OtelMetrics`)

`OtelMetrics` never places unbounded identifiers (`sessionId`, `runId`, `turnId`, `userId`, or raw exception strings) on metric attributes:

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

## Durable Turn Metrics (`OtelDurableTurnObserver`)

When attached to `DurableTurnRuntime`, `OtelDurableTurnObserver` emits strictly low-cardinality durable execution metrics (keeping `turnId` and `sessionId` exclusively on `durable_turn` trace spans):

- **Lifecycle counters & queue histogram**: `openhusky.durable.turns.submitted`, `openhusky.durable.turns.completed`, `openhusky.durable.turns.failed` (tagged with bounded `openhusky.error.code`), `openhusky.durable.turns.cancelled`, `openhusky.durable.turns.recovered`, `openhusky.durable.turns.yielded`, `openhusky.durable.turns.stale_writer_rejected`, `openhusky.durable.turns.claim_contention`, `openhusky.durable.turns.cleanup_deleted`, and `openhusky.durable.turns.queue_age_ms` (`LongHistogram`).
- **Shared-store gauges (when `TurnStore` is supplied)**: `openhusky.durable.turns.unknown_effects.active`, `openhusky.durable.turns.approvals.suspended`, `openhusky.durable.turns.cleanup_backlog`, and `openhusky.durable.turns.oldest_suspension_age_ms`. Because these four gauges query the shared `TurnStore` directly, do **not** sum them across pod replicas in Prometheus/Grafana—use `max(...)` or scrape from a single leader.

## Micrometer Parity in Spring Boot

If your Spring Boot service uses Micrometer + `/actuator/prometheus` without an OpenTelemetry Meter SDK, `openhusky-spring-boot-starter` automatically registers `OpenHuskyMicrometerAutoConfiguration` exposing the exact same 13 core metric names and low-cardinality tags. When OTel metrics are active, the Micrometer bridge backs off automatically to prevent double counting (configurable via `openhusky.metrics.micrometer.enabled`). When `openhusky.durable.enabled=true` and `openhusky-otel` is on the classpath, `OtelDurableTurnObserver` is also wired automatically.

## Next Steps

- [Multi-Pod Deployment & Custom SPI](/durable/deployment) — Combine `OtelDurableTurnObserver` with `SIGTERM` draining and HikariCP sizing.
- [Production Handbook](/manual/production-handbook) — Ready-to-use PromQL queries and Grafana alerts for all 13 core metrics and durable turn health.
- [Embedded DevUI](/integrations/devui) — Visual local Trace Waterfall Gantt requiring zero OTel collector setup.
- [Spring Boot Integration](/manual/spring-boot-integration) — Configure `openhusky.otel.*` and `openhusky.metrics.micrometer.*`.
