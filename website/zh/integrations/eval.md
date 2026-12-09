# 轨迹录制、防副作用回放与评测 (`openhusky-eval`)

`openhusky-eval`（RFC-017，位于 `extensions/openhusky-eval`）是面向 Java 17+ 的零框架扩展模块（在 JDK 21+ 自动启用虚拟线程），为生产级 Agent 提供 **无损轨迹录制**、**默认拒绝（Fail-Closed）零副作用回放**、**混沌故障注入**、**ATIF v1.2 与 OpenAI/RL 多轮 JSONL 导出** 以及 **`pass@k` / `pass^k` 确定性评测引擎**。

受 `EvalArchitectureGuardrailTest` 严格守卫，`openhusky-eval` 主源码仅依赖 `openhusky-core`——零 OpenTelemetry、零 Spring、零 Reactor、零 Netty、零 JDBC、零 Servlet、零 JUnit 依赖。

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-eval</artifactId>
    <version>0.6.0</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-eval:0.6.0")
```

:::

---

## 双平面可观测架构：遥测平面 vs. 轨迹评测平面

生产级 AI Agent 存在两类相互冲突的数据诉求：
- **遥测平面（`openhusky-otel`）**：面向 Jaeger / Tempo / Datadog / Grafana 的实时分布式链路追踪，必须保持 **有界截断**（默认每字段 4,096 字符）且 **默认隐私安全**（`NO_CONTENT`）。
- **轨迹与评测平面（`openhusky-eval`）**：**无损**、只追加的 JSONL Cassette，完整记录经动态 `systemPrompt`、`ContextPipeline` 压缩与工具可见性过滤后的真实 `ChatRequest`、`ChatResponse`、完整 `ToolResult`（含 `stateDelta` 显式 `null` 键删除）、HITL `ApprovalOutcome` 与 RFC-016 细粒度耗时。

两个平面在编译期 **零耦合**，同时支持双向关联：
- `openhusky-eval` 通过零依赖函数式接口 `TraceContextSupplier` 采集 `TraceContext(traceId, spanId, sampled)`；
- `openhusky-otel` 通过 `OpenHuskyOtelConfig.Builder#trajectoryUriResolver(...)` 在 `invoke_agent` Span 上附着 `openhusky.trajectory.uri` 与 `openhusky.trajectory.id` 反向索引。

---

## 1. 无损轨迹录制、默认脱敏与尾采样

```java
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.eval.OpenHuskyEval;
import dev.openhusky.eval.model.TraceContext;
import dev.openhusky.eval.record.JsonlFileTrajectorySink;
import dev.openhusky.eval.record.TraceContextSupplier;
import dev.openhusky.eval.record.TrajectoryFilter;
import dev.openhusky.eval.record.TrajectoryRecorder;
import dev.openhusky.eval.record.TrajectoryRecorderConfig;
import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.otel.OpenHuskyOtelConfig;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;

import java.nio.file.Path;

// 零耦合读取当前 OpenTelemetry SpanContext
TraceContextSupplier otelTrace = () -> {
    var sc = Span.current().getSpanContext();
    return sc.isValid()
            ? new TraceContext(sc.getTraceId(), sc.getSpanId(), sc.isSampled())
            : TraceContext.NONE;
};

try (JsonlFileTrajectorySink sink = new JsonlFileTrajectorySink(Path.of("trajectories/prod.jsonl"))) {
    AgentRuntime.Builder builder = AgentRuntime.builder()
            .provider(myProvider)
            .model(myModel)
            .toolsFrom(myTools);

    TrajectoryRecorder recorder = OpenHuskyEval.installRecorder(builder, sink,
            TrajectoryRecorderConfig.builder()
                    .agentName("support-agent")
                    .traceContextSupplier(otelTrace)
                    .filter(TrajectoryFilter.errorsOrSampled()) // 尾采样：仅保留异常或已采样链路
                    .build());

    // 可选：在 OTel invoke_agent Span 上写入反向轨迹 _ref 链接
    OpenHuskyOtel.install(builder, GlobalOpenTelemetry.get(), OpenHuskyOtelConfig.builder()
            .agentName("support-agent")
            .trajectoryUriResolver(recorder.trajectoryUriResolver(id -> "file://trajectories/prod.jsonl#" + id))
            .build());

    try (AgentRuntime runtime = builder.build()) {
        runtime.openSession().prompt("查询订单 #1042 的当前物流进度");
    }
}
```

### 安全脱敏与会话导入特性
- **默认敏感字段脱敏**：默认自动启用 `DefaultSensitiveKeyRedactor`，递归将 `api_key`、`token`、`access_token`、`password`、`secret`、`authorization`、`cookie`、`private_key` 等敏感字段值替换为 `[REDACTED]`，同时严格保留 `ToolResult.stateDelta()` 中的显式 `null` 删除语义。仅在合成单测中可显式指定 `.redactor(TrajectoryRedactor.noop())`。
- **尾采样过滤器（`TrajectoryFilter`）**：内置 `all()`、`errorsOnly()`、`errorsOrSlow(Duration)` 与 `errorsOrSampled()`；每次运行结束（`RunFinished`）均无条件释放内存缓冲，杜绝内存泄漏。
- **既有会话导入（`SessionTrajectoryImporter`）**：可将任意已有 `openhusky-session` 活跃分支（`List<SessionEntry>`）直接转换为种子 `TrajectoryCassette`。

---

## 2. Fail-Closed 零副作用回放与混沌故障注入

在升级模型版本、调整 Prompt 或优化 `ContextPipeline` 时，可 100% 离线回放线上真实 Cassette，彻底杜绝触发真实写库、退款或外部 API 副作用：

```java
import dev.openhusky.eval.codec.TrajectoryCodec;
import dev.openhusky.eval.model.TrajectoryCassette;
import dev.openhusky.eval.replay.FaultInjector;
import dev.openhusky.eval.replay.ReplayLlmProvider;
import dev.openhusky.eval.replay.ReplayMissPolicy;
import dev.openhusky.eval.replay.ReplayToolInterceptor;

import java.nio.file.Path;
import java.time.Duration;

TrajectoryCassette golden = TrajectoryCodec.readAll(Path.of("trajectories/prod.jsonl")).get(0);

// 可选：按 (toolName, 第 N 次调用) 确定性注入延迟、错误或异常
FaultInjector chaos = FaultInjector.builder()
        .delay("lookup_order", 1, Duration.ofMillis(200)) // 感知 AbortSignal 的可中断延迟
        .returnError("charge_card", 1, "503 Service Unavailable")
        .throwException("inventory_api", 2, () -> new IllegalStateException("connection reset"))
        .build();

ReplayToolInterceptor replayTools = ReplayToolInterceptor.builder()
        .fromCassette(golden)
        .ignoreArgPaths("timestamp", "meta.request_id") // 规范化 JSON 自动忽略易变字段
        .missPolicy(ReplayMissPolicy.FAIL_CLOSED_THROW) // 默认 Fail-Closed：参数漂移时绝不穿透真实工具
        .allowPassthrough("read_clock")                 // 仅对显式白名单内的纯只读工具放行
        .faultInjector(chaos)
        .build();

// 零网络确定性流式 LLM 回放（同样完整触发 RFC-016 流式 eagerToolExecution）
ReplayLlmProvider replayLlm = ReplayLlmProvider.fromCassette(golden);

try (AgentRuntime runtime = AgentRuntime.builder()
        .provider(replayLlm)
        .model(myModel)
        .toolsFrom(realTools) // 受 ReplayToolInterceptor 拦截：0 真实副作用！
        .permissionPolicy(PermissionPolicy.allowAll())
        .toolInterceptor(replayTools)
        .build()) {
    runtime.openSession().prompt("查询订单 #1042 的当前物流进度");
}
```

### `ReplayToolInterceptor` 核心保障
- 使用 `CanonicalJson` 递归排序键名（基于经过 HITL 改写后的 `effectiveArgumentsJson`，跳过 `DENIED` 调用）建立 FIFO 回放队列。
- 完整重放 `ToolResult`（含 `content`、`isError`、`stateNamespace`、保留 `null` 键删除的 `stateDelta` 以及 `details`）。
- **默认拒绝策略**：`ReplayMissPolicy.FAIL_CLOSED_THROW` 抛出附带期望/实际 Diff 的 `ReplayMissException`；`ReplayMissPolicy.FAIL_CLOSED_ERROR` 返回确定性 `ToolResult.error(...)`，绝不误触真实业务工具。

---

## 3. 标准格式导出（ATIF v1.2 与 OpenAI / RL 多轮 JSONL）

```java
import dev.openhusky.eval.export.AtifTrajectoryExporter;
import dev.openhusky.eval.export.OpenAiJsonlTrajectoryExporter;

// 导出标准 ATIF v1.2（对接 Harbor / Terminal-Bench / 跨框架轨迹分析）
new AtifTrajectoryExporter().writeToFile(golden, Path.of("exports/trace.atif.json"));

// 导出 OpenAI Chat/Tool 多轮 JSONL（对接 SFT / verl / RELAX 强化学习训练管线）
// PER_STEP 保留每次上下文压缩后的精确边界；FINAL_TURN 导出最终单条完整对话记录
new OpenAiJsonlTrajectoryExporter().writeJsonl(
        cassettes,
        OpenAiJsonlTrajectoryExporter.ExportMode.PER_STEP,
        Path.of("exports/rollouts.jsonl")
);
```

---

## 4. 确定性断言与 `pass@k` / `pass^k` 评测引擎

`TrajectoryAssertions` 与 `EvalRunner` 零 JUnit 依赖，既可嵌入 JUnit 回归测试，也可用于独立 CI 脚本或定时评测任务：

```java
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.eval.runner.EvalCase;
import dev.openhusky.eval.runner.EvalCaseReport;
import dev.openhusky.eval.runner.EvalRunner;
import dev.openhusky.eval.runner.ExpectedToolCall;
import dev.openhusky.eval.runner.ToolMatchMode;
import dev.openhusky.eval.runner.TrajectoryAssertions;
import dev.openhusky.eval.runner.TrajectoryGrader;

TrajectoryGrader grader = TrajectoryGrader.fromAssertion(cassette -> {
    TrajectoryAssertions.assertTerminationReason(cassette, RunTerminationReason.COMPLETED);
    TrajectoryAssertions.assertToolTrajectory(
            cassette,
            ToolMatchMode.IN_ORDER, // 同时支持 EXACT 与 ANY_ORDER
            ExpectedToolCall.of("lookup_order", "{\"orderId\":1042}", "timestamp")
    );
    TrajectoryAssertions.assertNeverCalled(cassette, "delete_account");
    TrajectoryAssertions.assertMaxSteps(cassette, 5);
    TrajectoryAssertions.assertMaxTotalTokens(cassette, 8_000);
});

EvalCase evalCase = EvalCase.of("order-status-regression", () -> runAgentAndReturnCassette(), grader);

// 支持串行或经由 HuskyExecutors 并行执行 k 次试验
EvalCaseReport report = EvalRunner.sequential().run(evalCase, 3);
System.out.printf("pass@3=%s pass^3=%s passRate=%.2f avgScore=%.2f%n",
        report.passAtK(), report.passPowerK(), report.passRate(), report.averageScore());
```

延伸阅读：[OpenTelemetry GenAI 可观测性](/zh/integrations/otel)、[测试、异常体系与故障排查](/zh/manual/testing-and-troubleshooting) 与 [RFC-017 完整规范](https://github.com/openhusky-ai/openhusky/blob/main/docs/rfc/017-trajectory-recording-replay-and-eval.md)。
