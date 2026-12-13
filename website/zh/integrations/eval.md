# 离线回放与评测（`openhusky-eval`）

`extensions/openhusky-eval` 将 Agent 质量保障从主观抽查转变为**零外部副作用的确定性 CI 工程**。支持脱敏 JSONL 轨迹录制、Fail-Closed 离线工具回放与混沌故障注入、奇数投票 LLM Judge 语义评分、ATIF v1.2 / OpenAI RL 数据集导出，以及面向 Pull Request 的 `EvalSetDiff` 与单文件离线 HTML 对比报告。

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
        <artifactId>openhusky-eval</artifactId>
        <scope>test</scope>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    testImplementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    testImplementation("dev.openhusky:openhusky-eval")
}
```

:::

## 1. 脱敏轨迹录制与数据集导出

通过 `OpenHuskyEval.installRecorder(...)` 一行挂载 `TrajectoryRecorder`。内置 `DefaultSensitiveKeyRedactor` 会在写入 `InMemoryTrajectorySink` 或 `JsonlFileTrajectorySink` 前自动脱敏 API Key、Token 与敏感字段：

```java
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.eval.*;

InMemoryTrajectorySink sink = new InMemoryTrajectorySink(); // 或 new JsonlFileTrajectorySink(path)
AgentRuntime.Builder builder = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .toolsFrom(new OrderTools());

TrajectoryRecorder recorder = OpenHuskyEval.installRecorder(builder, sink);
AgentRuntime runtime = builder.build();
```

此外，还可通过 `SessionTrajectoryImporter` 从已有 `SessionStore` 导入历史轨迹，或导出为 **ATIF v1.2**（`AtifTrajectoryExporter`）与 **OpenAI 微调/RL JSONL**（`OpenAiJsonlTrajectoryExporter`，支持 `ExportMode.FINAL_TURN` 与 `ExportMode.PER_STEP`）。

## 2. Fail-Closed 离线回放与混沌故障注入

在 CI 中验证提示词调整、护栏与工具编排，做到**零外网调用、零真实写库副作用**：

- **`ReplayLlmProvider`**：按步确定性重放录制的 `ChatResponse` 流（完整模拟 `ThinkingDelta`、`TextDelta`、`ToolCall*` 分片及异常）。
- **`ReplayToolProvider`**：直接从 `TrajectoryCassette` 合成 Fail-Closed 桩工具（覆盖动态 `ToolProvider`、MCP 工具与 `RunOptions.extraTools`）；若未挂载 `ReplayToolInterceptor` 而直接执行桩工具会立刻抛出 `IllegalStateException`。
- **`ReplayToolInterceptor`**：按 `(toolName, canonicalArgs)` 命中并按 FIFO 返回录制结果（支持 `ignoreArgPaths(...)` 忽略时间戳/UUID 等动态字段）。默认采用 **`ReplayMissPolicy.FAIL_CLOSED_THROW`**（亦可选 **`ReplayMissPolicy.FAIL_CLOSED_ERROR`**），未显式通过 `allowPassthrough(...)` 放行的未命中调用绝不会穿透到真实系统。
- **`FaultInjector`**：通过 `FaultRule` 在工具回放或执行前精确注入延迟、合成 `ToolResult.error(...)`、运行时异常或 `AbortSignal` 取消。

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.eval.*;

import java.time.Duration;

FaultInjector chaos = FaultInjector.builder()
        .delay("lookup_order", 1, Duration.ofMillis(150))
        .returnError("charge_card", 1, "GATEWAY_TIMEOUT")
        .build();

ReplayToolInterceptor replayTools = ReplayToolInterceptor.builder()
        .fromCassette(cassette)
        .ignoreArgPaths("$.requestId", "$.timestamp")
        .missPolicy(ReplayMissPolicy.FAIL_CLOSED_THROW)
        .faultInjector(chaos)
        .build();

AgentRuntime replayRuntime = AgentRuntime.builder()
        .provider(ReplayLlmProvider.fromCassette(cassette))
        .model(model)
        .toolProvider(ReplayToolProvider.fromCassette(cassette))
        .toolInterceptor(replayTools)
        .permissionPolicy(PermissionPolicy.allowAll())
        .build();
```

## 3. 多数投票 `LlmJudgeGrader`

将快速失败的确定性断言与语义评判相结合。`LlmJudgeGrader` 内置三大预设（`RUBRIC`、`RESPONSE_EQUIVALENCE`、`HALLUCINATION_CHECK`），采用 XML 数据围栏防 Prompt 注入、严格 JSON Schema Fail-Closed 解析，并支持**奇数次多数投票**（`votes(3)` / `votes(5)`）：

```java
LlmJudgeGrader rubricGrader = LlmJudgeGrader.builder(judgeClient, judgeModel)
        .rubric("必须确认退款金额（$75.00）、订单号（ORD-901），并引用政策编号 REF-POL-2026。")
        .passingScore(0.8)
        .votes(3) // 奇数次多数投票降低评审方差
        .build();

// 快捷预设方法：
// LlmJudgeGrader.responseEquivalence(judgeClient, judgeModel, referenceAnswer)
// LlmJudgeGrader.hallucinationCheck(judgeClient, judgeModel)
```

## 4. 声明式 `EvalSet`、`EvalSetRunner`、`EvalSetDiff` 与离线 HTML 报告

通过 `EvalSetLoader`（`fromJson(...)` / `fromPath(...)` / `fromResource(...)`）加载受版本控制的 JSON 用例集，或直接从 `OpenHuskyDevUi` 导出：

```java
import dev.openhusky.eval.*;

import java.nio.file.Path;

EvalSet suite = EvalSetLoader.fromPath(Path.of("evals/refund-regression.json"));

EvalSetReport baseline = EvalSetRunner.builder(baselineRuntime)
        .judge(judgeClient, judgeModel)
        .candidateLabel("v1-baseline")
        .build()
        .run(suite);

EvalSetReport candidate = EvalSetRunner.builder(candidateRuntime)
        .judge(judgeClient, judgeModel)
        .candidateLabel("v2-candidate")
        .build()
        .run(suite);

// 计算 CI 回归差异（支持 GateMode.PASS_POWER_K 与 GateMode.PASS_AT_K）
EvalSetDiff diff = EvalSetDiff.compute(baseline, candidate, EvalSetDiff.GateMode.PASS_POWER_K);

// 生成零外链、100% 离线可打开的单文件 HTML Diff 报告
HtmlEvalReportRenderer.writeDiff(Path.of("target/eval-diff.html"), baseline, candidate);

if (diff.hasRegressions()) {
    throw new AssertionError("检测到评测退化用例: " + diff.regressions());
}
```

::: tip Fast-Fail 成本优化
`EvalSetRunner` 总是优先执行零成本确定性校验（`ToolMatchMode`、`forbiddenTools`、`requiredSubstrings`、`expectedFinalState`、`expectedTerminationReason`、`maxSteps`），若用例在确定性阶段已失败则自动跳过 `LlmJudgeGrader`。
:::

## 下一步

- [嵌入式 DevUI](/zh/integrations/devui) — 一键将真实调试会话导出为 `EvalSet` JSON 与 Cassette。
- [检查点、回放与分支](/zh/durable/checkpoints) — 了解 `SessionTrajectoryImporter` 如何将持久会话树转换为可回放轨迹。
- [端到端场景配方](/zh/manual/recipes) — 复制完整的离线 CI 回归门禁配方。
- [测试、异常体系与故障排查手册](/zh/manual/testing-and-troubleshooting) — 掌握 JUnit 5 与 CI 流水线的离线测试实践。
