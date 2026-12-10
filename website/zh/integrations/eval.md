# 离线回放与评测

修改一段 System Prompt、升级一次模型版本或调整工具描述，很容易在毫不知情的情况下引入隐蔽退化。`openhusky-eval` 提供零框架、无外部网络依赖的**轨迹录制、Fail-Closed 离线回放、混沌故障注入、多数投票 LLM Judge、声明式 `EvalSet` 回归门禁与单文件离线 HTML A/B Diff 报告**。

## 依赖引入

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-eval</artifactId>
    <scope>test</scope>
</dependency>
```

## 1. 轨迹录制与 Fail-Closed 离线回放

### 录制生产/测试轨迹（`TrajectoryRecorder`）

将 `TrajectoryRecorder` 挂载到 `AgentRuntime` 后，可自动录制完整对话轨迹为不可变 `TrajectoryCassette`（通过 `JsonlFileTrajectorySink` 落盘，支持 `DefaultSensitiveKeyRedactor` 自动脱敏 API Key / Token / 密码），也可通过 `SessionTrajectoryImporter` 直接从历史 `SessionStore` 导入，并支持导出为标准 OpenAI JSONL 或 ATIF 格式用于微调/RL 数据集。

### 零副作用离线回放（`ReplayToolProvider` + `ReplayToolInterceptor`）

回放测试的核心底线是**绝对不能触发真实数据库写入、扣款或外部 HTTP 请求**：

- **`ReplayLlmProvider`**：按录制轨迹重放模型响应流。
- **`ReplayToolProvider`**：从录制的 Cassette 自动合成 Fail-Closed 桩工具（包含原动态 `ToolProvider`、MCP 工具与 `RunOptions.extraTools`）。若未挂载 `ReplayToolInterceptor` 而误调用桩工具，会直接抛出 `IllegalStateException`，物理隔绝真实副作用。
- **`ReplayMissPolicy`**：当候选 Prompt 偏离录制轨迹时，可选择 `FAIL_FAST`（严格失败）或自定义策略。

## 2. 确定性混沌测试：`FaultInjector`

在 CI 中验证 Agent 面对工具超时、异常或中途取消时的恢复能力，无需搭建真实故障环境。`FaultInjector` 可在工具调用前按规则精准注入延迟、合成错误结果或抛出异常：

```java
import dev.openhusky.eval.FaultInjector;
import dev.openhusky.eval.FaultRule;

import java.time.Duration;

FaultInjector chaos = FaultInjector.builder()
        .rule(FaultRule.returnError("lookup_invoice", 1, "upstream 503 service unavailable"))
        .rule(FaultRule.delay("calculate_refund", Duration.ofMillis(200)))
        .build();
```

## 3. 声明式评测集（`EvalSet`）与多数投票 `LlmJudgeGrader`

`EvalSet` 支持以纯 JSON 文件维护跨团队共享的回归用例集（`EvalSetLoader.fromJson(...)` / `fromPath(...)` / `fromResource(...)`），并由 `EvalSetRunner` 执行两阶段快速失败评测：

1. **第一阶段：零成本确定性断言（Fast-Fail）**：先校验工具调用序列（`ToolMatchMode.IN_ORDER` / `ANY_ORDER` / `EXACT`）、禁止调用工具（`forbiddenTools`）、必含子串、最大步数、终止原因与最终会话状态（`expectedFinalState`）。确定性校验未通过的用例直接判定失败，节省 Judge 调用费用。
2. **第二阶段：结构化 `LlmJudgeGrader` 多数投票**：通过严格 JSON Schema 输出 `{score, passed, reasoning, evidence}`，支持三大预设（`RUBRIC`、`RESPONSE_EQUIVALENCE`、`HALLUCINATION_CHECK`——基于工具输出与 `Citation` 检测幻觉）、XML 数据围栏防 Prompt 注入、Fail-Closed 裁决解析与奇数次多数投票（如 `judgeVotes(3)`）降低模型打分方差。

## 4. CI 回归门禁与单文件 HTML A/B Diff 报告

在 PR 门禁中对比 Baseline（v1）与 Candidate（v2）两次 `EvalSetReport`，使用 `EvalSetDiff.compute(...)` 计算 pass^k 变化、退化用例与改进用例，并调用 `HtmlEvalReportRenderer.renderDiff(...)` 生成**单文件、零外链、100% 离线可打开**的交互式 HTML 对比报告，直接作为 GitHub Actions / GitLab CI 产物归档：

```java
import dev.openhusky.eval.*;

import java.nio.file.Path;

EvalSet suite = EvalSetLoader.fromPath(Path.of("src/test/resources/evals/refund-suite.json"));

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

EvalSetDiff diff = EvalSetDiff.compute(baseline, candidate);
HtmlEvalReportRenderer.writeDiff(Path.of("target/eval-diff.html"), baseline, candidate);

if (!diff.regressions().isEmpty()) {
    throw new AssertionError("检测到评测退化用例: " + diff.regressions());
}
```

## 下一步

- [嵌入式 DevUI](/zh/integrations/devui) — 一键将真实调试会话导出为 `EvalSet` JSON
- [端到端场景配方](/zh/manual/recipes) — 查看完整的 CI 评测门禁与 JUnit 5 集成配方
- [测试、异常体系与故障排查手册](/zh/manual/testing-and-troubleshooting) — 掌握全套 100% 离线测试技巧
