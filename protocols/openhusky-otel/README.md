# `openhusky-otel`

Optional OpenTelemetry GenAI 2025–2026 semantic-convention **distributed tracing and low-cardinality metrics** for `openhusky-core` and `openhusky-ai` (JDK 17+ compatible; native JDK 21+ Virtual Threads).

`openhusky-core`, `openhusky-ai`, and `openhusky-session` remain zero-dependency and free of OpenTelemetry. Add `openhusky-otel` only when you want full distributed tracing and OTel `Meter` instrumentation across agent runs, LLM steps, virtual-thread parallel tools, nested `SubagentTool` delegations, guardrails, quotas, and profile handoffs.

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-otel</artifactId>
    <version>0.7.2</version>
</dependency>
```

*(Version managed automatically when importing `dev.openhusky:openhusky-bom:0.7.2`.)*

## Usage

### 1. Instrument `AgentRuntime` (Traces + Low-Cardinality Metrics)

```java
OpenTelemetry openTelemetry = GlobalOpenTelemetry.get();

AgentRuntime.Builder builder = AgentRuntime.builder()
        .llmClient(myClient)
        .model(myModel)
        .toolsFrom(myTools);

OpenHuskyOtel.install(builder, openTelemetry, OpenHuskyOtelConfig.builder()
        .agentName("support-agent")
        .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.EVENT_ONLY)
        .maxCapturedChars(4096)
        .metricsEnabled(true) // emits all 13 low-cardinality OTel Meter instruments
        .trajectoryUriResolver(runId -> "s3://trajectories/" + runId + ".jsonl")
        .build());

AgentRuntime runtime = builder.build();
```

This records an `invoke_agent` span per run, `chat <model>` client spans per reasoning step, `execute_tool <tool>` spans per tool call (preserving parent linkage across parallel virtual threads and `SubagentTool` delegations), and lifecycle span events (`CompactionApplied`, `SteeringApplied`, `ApprovalRequested`, `ApprovalResolved`, `DoomLoopDetected`, `ModelRetryScheduled`, `GuardrailTriggered`, `AgentHandoff`).

### 2. Standalone `LlmClient` Instrumentation

```java
LlmClient client = LlmClient.of(myProvider)
        .withInterceptor(OpenHuskyOtel.llmInterceptor(openTelemetry));
```

## Low-Cardinality OTel Metrics (RFC-023 & RFC-025)

When `metricsEnabled` is `true` (default), `OpenHuskyOtel` emits 13 low-cardinality instruments via `openTelemetry.getMeter(...)` with bounded attribute keys (never attaching unbounded `sessionId`, `runId`, or `principalId`):

| Metric Name | Type | Unit | Description |
| :--- | :--- | :--- | :--- |
| `gen_ai.client.token.usage` | `LongHistogram` | `{token}` | Input & output token usage per GenAI call |
| `gen_ai.client.operation.duration` | `DoubleHistogram` | `s` | End-to-end GenAI operation duration |
| `gen_ai.client.operation.time_to_first_chunk` | `DoubleHistogram` | `s` | Time to first streaming chunk (TTFT) |
| `openhusky.tool.execution.duration` | `DoubleHistogram` | `s` | Tool execution duration excluding HITL approval wait |
| `openhusky.tool.calls` | `LongCounter` | `{call}` | Tool call count by outcome and eager flag |
| `openhusky.hitl.approvals.pending` | `LongUpDownCounter` | `{approval}` | Current in-flight HITL approvals on this JVM |
| `openhusky.hitl.approval.wait.duration` | `DoubleHistogram` | `s` | Human approval wait duration |
| `openhusky.guardrail.doom_loop.count` | `LongCounter` | `{event}` | Doom-loop detections by action |
| `openhusky.guardrail.triggered.count` | `LongCounter` | `{event}` | Input/output guardrail activations by direction, action & code |
| `openhusky.quota.exceeded.count` | `LongCounter` | `{event}` | Quota-exceeded denials by quota type |
| `openhusky.run.completed` | `LongCounter` | `{run}` | Completed runs by termination reason |
| `openhusky.llm.retries` | `LongCounter` | `{retry}` | Scheduled LLM retries by normalized reason |
| `openhusky.agent.handoffs` | `LongCounter` | `{handoff}` | Same-session `AgentProfile` handoffs (`from_profile` → `to_profile`) |

## Configuration (`OpenHuskyOtelConfig`)

| Option | Default | Description |
| :--- | :--- | :--- |
| `agentName` | `null` | When non-blank, sets `gen_ai.agent.name` and names run spans `"invoke_agent <agentName>"`. |
| `contentCaptureMode` | `NO_CONTENT` | Controls bounded OTel GenAI `parts[]` capture: `NO_CONTENT` (PII-safe default), `SPAN_ONLY` (attaches `gen_ai.system_instructions`, `gen_ai.tool.definitions`, `gen_ai.input.messages`, `gen_ai.output.messages`, `gen_ai.tool.call.arguments`/`result` + `gen_ai.truncated`), `EVENT_ONLY` (emits `gen_ai.client.inference.operation.details` span events while keeping span attributes lean), or `SPAN_AND_EVENT`. |
| `captureContent` | `false` | Backward-compatible toggle mapping `true` → `SPAN_ONLY` and `false` → `NO_CONTENT`. |
| `maxCapturedChars` | `4096` | Per-field character limit for bounded content capture; triggers `gen_ai.truncated = true` when exceeded. |
| `trajectoryUriResolver` | `null` | Optional `Function<String, String>` resolving `runId` → external lossless trajectory URI (`openhusky.trajectory.uri` + `openhusky.trajectory.id` on `invoke_agent` spans) for zero-coupling correlation with `openhusky-eval`. |
| `recordLifecycleSpanEvents` | `true` | Records compaction, steering, approval, doom-loop, retry, guardrail, handoff, and first-token events as Span Events. |
| `emitLegacyGenAiSystem` | `true` | Emits legacy `gen_ai.system` alongside `gen_ai.provider.name`. |
| `metricsEnabled` | `true` | Enables the 13 low-cardinality OTel `Meter` instruments above. |

## Testing

```bash
./mvnw -B -ntp test -pl protocols/openhusky-otel
```

## RFC-033 可恢复交互

通过 `openhusky.durable.turns.interactions.suspended` 观测交互等待量。计数器 `openhusky.durable.interactions.*` 分别记录解决、到期、派发尝试和幂等命中。不要把表单、业务载荷或用户标识放入指标标签。详见[接入、验证与回滚指南](../../docs/guides/rfc-033-interactions-verification.md)。

## RFC-034 参数级权限与条件审批

`OpenHuskyOtel.install(AgentRuntime.Builder, ...)` 自动注册低基数参数策略观察器，新增计数器 `openhusky.policy.argument.decisions` 与直方图 `openhusky.policy.argument.evaluation.duration`（秒）。指标标签仅限有限枚举 `openhusky.policy.decision`、`openhusky.policy.stage`、`openhusky.policy.reason`（及可选 `gen_ai.agent.name`），严禁将 `ruleId`、业务参数、身份、状态或异常正文作为维度。详见[接入与独立验收指南](../../docs/guides/rfc-034-argument-policies-verification.md)。
