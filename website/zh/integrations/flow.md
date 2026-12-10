# 轻量编排 Flow

`openhusky-flow` 是零第三方依赖（仅依赖 `openhusky-core`）的确定性工作流编排模块。无需引入重型图引擎（如 LangGraph4j），即可用纯 Java 流畅 API 组合顺序流水线、虚拟线程隔离并行、条件路由与有界评审循环，同时原生保留 OpenHusky 的多租户 `Principal`、Token 汇总与挂起审批语义。

## 依赖引入

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-flow</artifactId>
</dependency>
```

## 编排原语一览（`Flows`）

| 工厂方法 | 节点类型 | 核心特性 |
| :--- | :--- | :--- |
| `Flows.agent(name, runtime)` | `AgentFlowNode` | 封装已有 `AgentRuntime`，支持 `{{key}}` 模板、`inputMapper`、`outputKey`、动态 `runOptionsProvider` 与 `SessionIsolation` |
| `Flows.step(name, [outputKey], fn)` | `StepFlowNode` | 纯 Java 确定性逻辑（校验、格式清洗、调 API），消耗 **0 LLM Token** |
| `Flows.sequential(name, nodes...)` | `SequentialFlowNode` | 顺序执行；遇 `SUSPENDED_WAITING_APPROVAL`、`ABORTED` 或 `FAILED` 立即短路透传 |
| `Flows.parallel(name, [policy], branches...)` | `ParallelFlowNode` | 基于 `HuskyExecutors` 虚拟线程并行扇出与汇合，强制隔离并行子会话并检测 `outputKey` 碰撞 |
| `Flows.route(name, selector, routes, fallback)` | `RouterFlowNode` | 确定性或分类器驱动的条件路由；无匹配路由且未指定 `fallback` 时 Fail-Closed |
| `Flows.loop(name, body, cond, maxIterations)` | `LoopFlowNode` | 后置条件有界循环（起草→评审→修订），强制 `maxIterations >= 1` 防止无限循环 |
| `Flows.whileLoop(name, cond, body, maxIterations)` | `LoopFlowNode` | 前置条件有界循环，同样强制 `maxIterations >= 1` |

## 隔离并行与碰撞校验

多分支并行执行时，最常见的隐患是兄弟分支共用同一 `sessionId` 触发 Fencing Lease 冲突，或相互覆盖黑板变量。`ParallelFlowNode` 在构建期与运行期强制执行三项安全不变量：

1. **强制隔离短 ID 子会话**：自动为每个并行分支派生长度严格 `<= 128` 字符的独立子 `sessionId`（兼容所有数据库主键长度约束），分支间绝不争抢父会话租约。
2. **兄弟分支 `outputKey` 碰撞校验**：若同一并行组内多个分支声明了相同的 `outputKey`，构建期直接抛出异常，杜绝静默覆盖。
3. **可控失败策略（`FailurePolicy`）**：
   - `FAIL_FAST`（默认）：任一分支失败后立即通过 `AbortSignal` 取消其余在途分支。
   - `COLLECT_ALL`：等待所有分支结束并在 `FlowResult.branchResults()` 中完整汇总各分支状态与错误。

## 挂起审批透传（`SUSPENDED_WAITING_APPROVAL`）

当编排链路中的任意 `AgentFlowNode` 命中 `ApprovalMode.SUSPEND` 工具审批时：

- 当前节点与外层 `SequentialFlowNode` / `LoopFlowNode` 会立即优雅挂起，不会触发重试或报错。
- 返回的 `FlowResult` 满足 `result.isSuspended() == true`，精确透传：
  - `result.pendingApproval()` — 待审批详情（`approvalId`、工具名、入参等）。
  - `result.suspendedSessionId()` — 实际挂起的会话 ID（包括并行分支派生出的隔离会话 ID）。
  - `result.suspendedNodeName()` — 挂起所在节点名称。
- 业务方完成人工审批后，调用对应会话的 `resumeApproval(approvalId, decision)` 即可继续。

## 完整编排示例

```java
import dev.openhusky.core.tool.Principal;
import dev.openhusky.flow.*;

import java.util.Map;

FlowNode parallelResearch = Flows.parallel(
        "parallel_analysis",
        FailurePolicy.FAIL_FAST,
        Flows.agent("billing_analyst", billingRuntime)
                .inputTemplate("核查工单账单明细：{{normalizedTicket}}")
                .outputKey("billingSummary")
                .build(),
        Flows.agent("risk_analyst", riskRuntime)
                .inputTemplate("评估交易风控等级：{{normalizedTicket}}")
                .outputKey("riskAssessment")
                .build()
);

FlowNode pipeline = Flows.sequential(
        "dispute_pipeline",
        Flows.step("normalize", "normalizedTicket", ctx -> ctx.input().trim().toUpperCase()),
        parallelResearch,
        Flows.route(
                "risk_router",
                ctx -> ctx.getString("riskAssessment").contains("HIGH") ? "HIGH" : "LOW",
                Map.of(
                        "HIGH", Flows.loop(
                                "review_loop",
                                draftAndCritiqueFlow,
                                ctx -> !"APPROVED".equals(ctx.getString("reviewStatus")),
                                3),
                        "LOW", Flows.step("auto_approve", "finalDecision",
                                ctx -> "自动通过：" + ctx.getString("billingSummary"))
                ),
                null
        )
);

FlowContext context = FlowContext.builder("flow-session-1")
        .input("ticket-2026-88")
        .principal(Principal.of("ops-alice", "acme-corp"))
        .observer(myFlowObserver) // 监听 FlowStarted / NodeStarted / NodeFinished / FlowFinished
        .build();

FlowResult result = Flows.run(pipeline, context);
```

## 生命周期观测：`FlowObserver`

通过 `FlowContext.Builder#observer(FlowObserver)` 可监听整条工作流的 `FlowStarted`、`NodeStarted`、`NodeFinished` 与 `FlowFinished` 事件，汇总每节点耗时、状态与累加 `TokenUsage`，轻松接入业务日志或监控看板。

## 下一步

- [多 Agent 与编排](/zh/guide/multi-agent-and-flow) — 了解 Flow 与同会话 Handoff / `SubagentTool` / A2A 的搭配选型
- [端到端场景配方](/zh/manual/recipes) — 查看可直接运行的并行研究+评审循环完整代码
- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 一键运行 `MultiAgentHandoffAndFlowExample`
