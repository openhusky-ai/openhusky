# OTel 链路与指标

`openhusky-otel` 原生对齐 **OpenTelemetry GenAI 语义规范（Semantic Conventions）**，同时提供分布式链路追踪（Tracing）与 13 项低基数生产指标（Metrics）。它不引入任何 Spring 或专有代理依赖，在纯 Java 与 Spring Boot 中均可一行安装。

## 依赖引入

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-otel</artifactId>
</dependency>
```

## 快速接入

调用 `OpenHuskyOtel.install(...)` 即可一次性向 `AgentRuntime.Builder` 挂载链路追踪与指标采集：

```java
import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.otel.OpenHuskyOtelConfig;
import io.opentelemetry.api.OpenTelemetry;

OpenHuskyOtelConfig otelConfig = OpenHuskyOtelConfig.builder()
        .agentName("billing-assistant")
        // 默认 NO_CONTENT，不向链路导出用户敏感 Prompt/Response 原文
        .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.NO_CONTENT)
        .metricsEnabled(true)
        .build();

AgentRuntime.Builder builder = AgentRuntime.builder()
        .provider(provider)
        .model(model);

OpenHuskyOtel.install(builder, openTelemetry, otelConfig);
AgentRuntime runtime = builder.build();
```

## 分布式链路追踪（GenAI Spans）

每次 Agent 运行自动构建标准层级 Span 树，并将 `traceparent` 上下文透明传递至下游工具与 HTTP/MCP/A2A 调用：

- **`invoke_agent <agentName>`**：覆盖完整 Run 生命周期，动态标注 `gen_ai.agent.name`（在同会话 Handoff 切换 Profile 或多 Agent 注册表场景下自动精确区分）。
- **`chat <model>`**：覆盖单次 LLM 调用（由 `OtelLlmInterceptor` 采集），记录请求/响应模型、Token 消耗、首字延迟（TTFT）、停止原因、缓存命中与重试事件。
- **`execute_tool <toolName>`**：覆盖单次工具调用，严格区分"工具执行耗时"与"HITL 审批等待耗时"。

### 隐私与内容捕获策略（`ContentCaptureMode`）

| 模式 | 行为说明 | 推荐环境 |
| :--- | :--- | :--- |
| `NO_CONTENT`（默认） | 仅记录元数据与 Token/耗时统计，不导出 Prompt/工具入参/响应正文 | 生产环境（隐私合规） |
| `SPAN_ONLY` | 在 Span 属性中附带截断后的正文（受 `maxCapturedChars` 默认 4096 限制） | 预发 / 排障环境 |
| `EVENT_ONLY` | 通过标准 OTel GenAI Log/Event 记录内容 | 配合独立审计日志管道 |
| `SPAN_AND_EVENT` | 同时写入 Span 属性与事件 | 本地深度调试 |

## 13 项低基数生产指标（OTel Metrics）

`OtelMetrics` 内置 13 项严格控制标签基数（绝不把 `sessionId`、`runId` 或 `userId` 作为 Metric Label，避免 Prometheus/Mimir 基数爆炸）的指标，并预设合理的直方图分桶边界：

| 指标名称 | 类型 | 单位 | 核心维度标签 |
| :--- | :--- | :--- | :--- |
| `gen_ai.client.token.usage` | Histogram | `{token}` | `gen_ai.token.type` (`input`/`output`), `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.agent.name` |
| `gen_ai.client.operation.duration` | Histogram | `s` | `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.agent.name` |
| `gen_ai.client.operation.time_to_first_chunk` | Histogram | `s` | 同上（流式 TTFT） |
| `openhusky.tool.execution.duration` | Histogram | `s` | `gen_ai.tool.name`, `openhusky.tool.outcome`, `openhusky.tool.eager`（剔除审批等待时间） |
| `openhusky.tool.calls` | Counter | `{call}` | `gen_ai.tool.name`, `openhusky.tool.outcome`, `openhusky.tool.eager` |
| `openhusky.hitl.approvals.pending` | UpDownCounter | `{approval}` | 当前 JVM 挂起中的审批数 |
| `openhusky.hitl.approval.wait.duration` | Histogram | `s` | `gen_ai.tool.name`, `openhusky.approval.approved` |
| `openhusky.guardrail.doom_loop.count` | Counter | `{event}` | `openhusky.doom_loop.action` |
| `openhusky.guardrail.triggered.count` | Counter | `{event}` | `openhusky.guardrail.direction`, `openhusky.guardrail.action`, `openhusky.guardrail.name`, `openhusky.guardrail.code` |
| `openhusky.quota.exceeded.count` | Counter | `{event}` | `openhusky.quota.type` |
| `openhusky.run.completed` | Counter | `{run}` | `gen_ai.agent.name`, `openhusky.termination.reason` |
| `openhusky.llm.retries` | Counter | `{retry}` | `gen_ai.provider.name`, `openhusky.retry.reason` |
| `openhusky.agent.handoffs` | Counter | `{handoff}` | `openhusky.handoff.from_profile`, `openhusky.handoff.to_profile` |

## 与 Spring Boot Micrometer 对齐

在 Spring Boot 应用中，若类路径存在 Spring Boot Actuator `MeterRegistry` 且未启用 OTel Metrics，`openhusky-spring-boot-starter` 中的 `OpenHuskyMicrometerAutoConfiguration` 会自动桥接上述同名指标到 Micrometer / Prometheus（`/actuator/prometheus`），无需额外引入 OpenTelemetry SDK 即可获得完全一致的监控面板。你也可以通过 `openhusky.metrics.micrometer.enabled` 显式开关。

## 下一步

- [生产部署与运维手册](/zh/manual/production-handbook) — 获取基于上述指标的 PromQL 与 Grafana 告警规则模板
- [嵌入式 DevUI](/zh/integrations/devui) — 无需搭建任何 OTel 后端，在本地直接查看瀑布流 Trace
- [Spring Boot 配置参考](/zh/reference/configuration) — 查看 `openhusky.otel.*` 与 `openhusky.metrics.*` 配置项
