# OpenTelemetry 链路与指标（`openhusky-otel`）

`openhusky-otel` 原生遵循 **OpenTelemetry GenAI 语义规范**，同时覆盖**直接运行的 `AgentRuntime`** 与**崩溃可恢复的 `DurableTurnRuntime`**，提供层级化分布式追踪与严格受控的低基数生产指标；在 Spring Boot 中则由 `openhusky-spring-boot-starter` 自动与 Micrometer 指标保持对齐。

## 依赖引入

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

## 为直接运行时与持久运行时接入观测

分别向 `LlmClient`、`AgentRuntime.Builder` 与 `DurableTurnRuntime.Builder` 挂载观测拦截器与观察者：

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
        .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.NO_CONTENT) // 生产默认：不捕获敏感正文
        .metricsEnabled(true)
        .recordLifecycleSpanEvents(true)
        .build();

LlmClient client = LlmClient.builder(provider)
        .interceptor(OpenHuskyOtel.llmInterceptor(openTelemetry, otelConfig))
        .build();

AgentRuntime.Builder runtimeBuilder = AgentRuntime.builder()
        .llmClient(client)
        .model(model);

// 1. 直接 AgentRuntime 链路追踪 + 13 项核心 OTel 指标
OpenHuskyOtel.install(runtimeBuilder, openTelemetry, otelConfig);
AgentRuntime runtime = runtimeBuilder.build();

// 2. DurableTurnRuntime 观察者（单次尝试 Span + 队列/恢复/共享存储仪表盘）
try (OtelDurableTurnObserver durableObserver =
        OpenHuskyOtel.durableTurnObserver(openTelemetry, otelConfig, turnStore)) {
    DurableTurnRuntime durableRuntime = DurableTurnRuntime.builder(runtime)
            .turnStore(turnStore)
            .toolExecutionJournal(journal)
            .approvalStore(approvalStore)
            .observer(durableObserver)
            .build();
    // 停机时关闭 durableObserver 以反注册共享 TurnStore 批量仪表
}
```

*（如果不需要共享 `TurnStore` 批量仪表，调用 `OpenHuskyOtel.install(durableBuilder, openTelemetry, otelConfig)` 即可一行完成注册。）*

## 链路 Span 层级与持久轮次 Span

```text
durable_turn                       [DurableTurnRuntime 尝试 Span：turn.id、attempt、generation、recovered]
  └─ invoke_agent <agentName>      [AgentRuntime 根 Span：Handoff 时动态更新 gen_ai.agent.name]
       ├─ chat <model>             [OtelLlmInterceptor Span：Token 消耗、TTFT、停止原因、缓存命中]
       └─ execute_tool <toolName>  [工具执行 Span：严格剔除 HITL 审批等待时间，记录 eager 标记]
```

- **`durable_turn`**（`OtelDurableTurnObserver`）：为每次 Worker 执行尝试生成 Span，标注 `openhusky.turn.id`、`openhusky.session.id`、`openhusky.turn.attempt`、`openhusky.turn.generation`、`openhusky.turn.recovered`、`openhusky.turn.phase`、`openhusky.turn.status` 与 `openhusky.error.code`。
- **`invoke_agent <agentName>`**：记录 `gen_ai.agent.name`（随 `AgentEvent.AgentHandoff` 动态更新）、`gen_ai.conversation.id`、Token 汇总、终止原因、可选 `openhusky.trajectory.uri` 及生命周期 Span 事件（`handoff`、`guardrail`、`compaction`、`approval`）。
- **`chat <model>`**：记录 `gen_ai.provider.name`、`gen_ai.request.model`、`gen_ai.response.model`、`gen_ai.usage.input_tokens`、`gen_ai.usage.output_tokens`、缓存读写 Token、结束原因及首块延迟（TTFT）。
- **`execute_tool <toolName>`**：记录纯工具执行耗时（不包含 HITL 人工审批等待时间）、`openhusky.tool.eager` 与异常状态。

### 隐私与内容捕获策略（`ContentCaptureMode`）

| 模式 | 行为说明 |
| :--- | :--- |
| `NO_CONTENT`（默认） | 绝不记录 Prompt、模型输出与工具参数正文（满足 GDPR/PII 隐私合规）。 |
| `SPAN_ONLY` | 将截断后的正文（受 `maxCapturedChars` 默认 `4096` 限制）写入 Span 属性。 |
| `EVENT_ONLY` | 仅通过 `gen_ai.client.inference.operation.details` Span Event 发送受控 JSON 内容。 |
| `SPAN_AND_EVENT` | 同时写入 Span 属性与 Span Event。 |

## 13 项低基数核心生产指标（`OtelMetrics`）

`OtelMetrics` 严格限制标签基数，绝不将 `sessionId`、`runId`、`turnId`、`userId` 或原始异常信息放入 Metric Label：

| 指标名称 | 类型 | 单位 | 核心维度标签 |
| :--- | :--- | :--- | :--- |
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

## 持久轮次指标（`OtelDurableTurnObserver`）

挂载到 `DurableTurnRuntime` 后，`OtelDurableTurnObserver` 会采集严格低基数的持久执行指标（高基数的 `turnId` 与 `sessionId` 仅保存在 `durable_turn` Span 上）：

- **生命周期计数器与排队延迟直方图**：`openhusky.durable.turns.submitted`、`openhusky.durable.turns.completed`、`openhusky.durable.turns.failed`（带截断后的 `openhusky.error.code`）、`openhusky.durable.turns.cancelled`、`openhusky.durable.turns.recovered`、`openhusky.durable.turns.yielded`、`openhusky.durable.turns.stale_writer_rejected`、`openhusky.durable.turns.claim_contention`、`openhusky.durable.turns.cleanup_deleted`，以及 `openhusky.durable.turns.queue_age_ms`（`LongHistogram`）。
- **共享存储全集群仪表（传入 `TurnStore` 时启用）**：`openhusky.durable.turns.unknown_effects.active`、`openhusky.durable.turns.approvals.suspended`、`openhusky.durable.turns.cleanup_backlog` 与 `openhusky.durable.turns.oldest_suspension_age_ms`。由于这四项 Gauge 直接查询共享 `TurnStore`，在 Prometheus/Grafana 中请勿跨 Pod 副本求 `sum(...)`，应使用 `max(...)` 或由单节点采集。

## 与 Spring Boot Micrometer 桥接

若 Spring Boot 服务仅接入了 Micrometer + `/actuator/prometheus` 而未配置 OpenTelemetry Meter SDK，`openhusky-spring-boot-starter` 中的 `OpenHuskyMicrometerAutoConfiguration` 会自动暴露完全一致的 13 项核心指标名称与低基数标签。当检测到 OTel Metrics 已启用时，Micrometer 桥接会自动退避以避免重复计数（可通过 `openhusky.metrics.micrometer.enabled` 显式开关）。当开启 `openhusky.durable.enabled=true` 且类路径包含 `openhusky-otel` 时，`OtelDurableTurnObserver` 也会自动装配。

## 下一步

- [多 Pod 部署与自定义 SPI](/zh/durable/deployment) — 将 `OtelDurableTurnObserver` 与 `SIGTERM` 优雅排空及连接池规划结合使用。
- [生产部署与运维手册](/zh/manual/production-handbook) — 获取覆盖 13 项核心指标与持久轮次健康度的 PromQL 及 Grafana 告警模板。
- [嵌入式 DevUI](/zh/integrations/devui) — 无需搭建任何 OTel 采集端即可在本地查看瀑布流 Trace。
- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 配置 `openhusky.otel.*` 与 `openhusky.metrics.micrometer.*`。
