# OpenTelemetry GenAI 可观测性 (`openhusky-otel`)

`openhusky-otel` 基于 OpenTelemetry GenAI 语义规范为 OpenHusky 提供开箱即用的分布式链路追踪。全部追踪逻辑通过 `openhusky-core` 的事件监听器与拦截器 SPI 注入，确保 `openhusky-core` 与 `openhusky-ai` 本身保持零 OpenTelemetry SDK 依赖。

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-otel</artifactId>
    <version>0.3.1</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-otel:0.3.1")
```

:::

---

## 安装与配置（`OpenHuskyOtel` & `OpenHuskyOtelConfig`）

只需在构建 `AgentRuntime` 前调用 `OpenHuskyOtel.install(...)` 即可一次性挂载运行生命周期监听、`StepInterceptor` 与 `ToolInterceptor`：

```java
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.otel.OpenHuskyOtelConfig;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;

OpenTelemetry openTelemetry = GlobalOpenTelemetry.get();

OpenHuskyOtelConfig otelConfig = OpenHuskyOtelConfig.builder()
        .agentName("support-desk")
        .captureContent(false)              // 默认关闭，避免敏感 Prompt/工具参数进入遥测存储
        .recordLifecycleSpanEvents(true)    // 记录纠偏、压缩、审批与死循环等 Span Events
        .emitLegacyGenAiSystem(true)        // 同步输出 gen_ai.system 以兼容旧版后端看板
        .build();

AgentRuntime.Builder builder = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(modelSpec)
        .toolsFrom(supportTools);

OpenHuskyOtel.install(builder, openTelemetry, otelConfig);

AgentRuntime runtime = builder.build();
```

若仅单独使用 `openhusky-ai` 模型网关而未引入 `openhusky-core`，也可通过 `OpenHuskyOtel.llmInterceptor(openTelemetry, config)` 将 `OtelLlmInterceptor` 直接注册到 `LlmClient.withInterceptor(...)` 中独立采集 `chat <model>` Span。

### `OpenHuskyOtelConfig` 全部选项

| 配置字段 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `agentName` | `String` | `null` | 设置后根 Span 名称为 `"invoke_agent " + agentName`，并写入 `gen_ai.agent.name` 属性。 |
| `captureContent` | `boolean` | `false` | **隐私默认关闭**。启用后将在 Span 中记录工具入参、工具返回值与纠偏文本（截断上限 `4096` 字符）。 |
| `recordLifecycleSpanEvents` | `boolean` | `true` | 是否在当前运行根 Span 上追加生命周期 Span Events。 |
| `emitLegacyGenAiSystem` | `boolean` | `true` | 是否在输出新版 `gen_ai.provider.name` 的同时保留 `gen_ai.system` 属性。 |

---

## Span 层级结构与虚拟线程上下文穿透

`OtelRunState` 通过 `runId` 显式维护活跃运行上下文映射（从不在回调之间悬空持有 `Scope`），确保以下三层 Span 树在 JDK 17+ / JDK 21+ 虚拟线程并发工具扇出与 `SubagentTool` 嵌套委派下依然保持严格的父子 Trace 关联：

```text
invoke_agent <agentName>                 (SpanKind.INTERNAL)
├── chat <modelId>                       (SpanKind.CLIENT — 每次 Step 推理调用)
├── execute_tool <toolName>              (SpanKind.INTERNAL — 并发虚拟线程工具 1)
├── execute_tool <toolName>              (SpanKind.INTERNAL — 并发虚拟线程工具 2)
└── execute_tool research_subagent       (SpanKind.INTERNAL — SubagentTool 父调用)
    └── invoke_agent <subagentName>      (SpanKind.INTERNAL — 子 Agent 根 Span 自动继承父 Scope)
        ├── chat <fastModelId>           (SpanKind.CLIENT)
        └── execute_tool read_file       (SpanKind.INTERNAL)
```

---

## GenAI 语义属性与生命周期 Span Events

### 采集的 Span 属性

| Span 层级 | 采集属性 |
|---|---|
| **`invoke_agent`** | `gen_ai.operation.name="invoke_agent"`、`gen_ai.agent.name`、`gen_ai.conversation.id`、`gen_ai.provider.name`、`gen_ai.request.model`、`gen_ai.usage.input_tokens`、`gen_ai.usage.output_tokens`、`gen_ai.usage.cache_read.input_tokens`、`gen_ai.usage.cache_creation.input_tokens`、`openhusky.session.id`、`openhusky.run.id`、`openhusky.principal.id`、`openhusky.tenant.id`、`openhusky.termination.reason`、`openhusky.stop.reason`、`error.type` |
| **`chat <model>`** | `gen_ai.operation.name="chat"`、`gen_ai.provider.name`、`gen_ai.request.model`、`gen_ai.request.temperature`、`gen_ai.request.max_tokens`、`gen_ai.response.model`、`gen_ai.response.finish_reasons`、`gen_ai.usage.*`、`openhusky.session.id`、`openhusky.run.id`、`openhusky.step.index`、`error.type` |
| **`execute_tool <tool>`** | `gen_ai.operation.name="execute_tool"`、`gen_ai.tool.name`、`gen_ai.tool.call.id`、`openhusky.session.id`、`openhusky.run.id`、`openhusky.tenant.id`；开启 `captureContent=true` 时额外记录 `gen_ai.tool.call.arguments` 与 `gen_ai.tool.call.result`；失败时记录 `error.type="tool_error"` 或异常类名。 |

### 记录的生命周期 Span Events

当 `recordLifecycleSpanEvents = true` 时，以下运行时控制事件会直接附着在对应 `invoke_agent` Span 上：

- `openhusky.compaction_applied`（属性：`messages_before`、`messages_after`）
- `openhusky.steering_applied`（属性：`skipped_tools_count`，启用内容采集时包含截断后的 `steering_text`）
- `openhusky.approval_requested`（属性：`approval_id`、`tool_call_id`、`tool_name`）
- `openhusky.approval_resolved`（属性：`approval_id`、`tool_name`、`approved`）
- `openhusky.doom_loop_detected`（属性：`tool_name`、`consecutive_count`、`action`）
- `openhusky.model_retry_scheduled`（属性：`attempt`、`max_retries`、`delay_ms`、`reason`）

---

## 隐私与 PII 治理及 Spring Boot + OTLP 集成

### 生产环境 PII 脱敏原则

`captureContent` 默认为 `false`。在金融、医疗、SaaS 多租户等生产环境中建议保持关闭，防止用户工单正文、订单号、凭证或工具返回载荷写入外部 APM/Tracing 平台；仅在受控预发调试环境临时开启，或结合 OpenTelemetry Collector Processor 做字段脱敏。

### Spring Boot + OTLP 零配置激活

在 Spring Boot 3.4+ 中引入 `openhusky-spring-boot-starter`、`openhusky-otel` 以及 Spring Boot Actuator / OTLP Tracing 依赖（当容器中存在 `OpenTelemetry` Bean 时），`OpenHuskyOtelAutoConfiguration` 会自动注册 `AgentRuntimeCustomizer` 完成安装。可通过配置属性调整行为（参见[配置属性参考](/zh/reference/configuration)）：

```yaml
openhusky:
  otel:
    enabled: true
    agent-name: order-copilot
    capture-content: false

management:
  tracing:
    sampling:
      probability: 1.0
  otlp:
    tracing:
      endpoint: http://otel-collector:4318/v1/traces
```
