# 确定性编排 Flow（`openhusky-flow`）

`openhusky-flow` 是**零第三方依赖**（仅依赖 `openhusky-core` 与 `HuskyExecutors`）的确定性工作流编排模块。使用纯 Java 流畅 API 即可组合顺序流水线、基于虚拟线程的隔离并行分支、条件路由与有界评审循环，并原生保留 OpenHusky 的多租户 `Principal`、Token 汇总与挂起审批语义。

::: info `openhusky-flow` 如何与 `DurableTurnRuntime` 互补
- **`openhusky-flow`** 负责在 JVM 进程内编排**确定性的多步与并行 DAG 工作流**——将零 Token 消耗的纯 Java `Flows.step(...)`、并行检索扇出、条件分支路由与有界评审循环组合在一起。
- **`DurableTurnRuntime`** 负责**单轮（Turn）级别的跨 Pod 崩溃恢复、JDBC 队列调度、Fencing Lease 租约、预写工具日志与可续传 SSE**。
- 在流水线中，`Flows.agent(...)` 直接驱动 `AgentRuntime` 会话并完整透传 `Principal`、`RunOptions` 与 `SUSPENDED_WAITING_APPROVAL`；若业务需要单轮跨 Pod 抗崩溃与长时挂起恢复，可结合 [持久执行引擎](/zh/durable/) 一同使用。
:::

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
        <artifactId>openhusky-flow</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-flow")
}
```

:::

## 编排原语一览（`Flows.*`）

| 工厂方法 | 节点类型 | 核心特性 |
| :--- | :--- | :--- |
| `Flows.agent(name, runtime)` | `AgentFlowNode` | 封装 `AgentRuntime`，支持 `inputTemplate("... {{var}} ...")`、`inputMapper`、`outputKey`、动态 `runOptionsProvider` 与 `sessionIsolation`。 |
| `Flows.step(name, [outputKey], fn)` | `StepFlowNode` | 纯 Java 确定性函数（参数校验、清洗、外部 API 调用），消耗 **0 LLM Token**。 |
| `Flows.sequential(name, nodes...)` | `SequentialFlowNode` | 顺序执行；遇到 `SUSPENDED_WAITING_APPROVAL`、`ABORTED` 或 `FAILED` 立即短路透传。 |
| `Flows.parallel(name, [policy], branches...)` | `ParallelFlowNode` | 基于 `HuskyExecutors` 虚拟线程并行扇出与汇合，强制隔离并行子会话并检测 `outputKey` 碰撞。 |
| `Flows.route(name, selector, routes, fallback)` | `RouterFlowNode` | 根据 `selector.apply(ctx)` 分发路由；无匹配且未设 `fallback` 时 Fail-Closed。 |
| `Flows.loop(name, body, continueCond, maxIter)` | `LoopFlowNode` | 后置条件有界循环（如起草 → 评审 → 修订），强制 `maxIterations >= 1` 防止死循环。 |
| `Flows.whileLoop(name, continueCond, body, maxIter)` | `LoopFlowNode` | 前置条件有界循环，同样强制 `maxIterations >= 1`。 |

## 完整编排示例

```java
import dev.openhusky.core.tool.Principal;
import dev.openhusky.flow.*;

import java.util.Map;

FlowNode parallelResearch = Flows.parallelBuilder("parallel_research")
        .failurePolicy(FailurePolicy.FAIL_FAST)
        .branch(Flows.agent("billing_analyst", billingRuntime)
                .inputTemplate("核查工单账单明细：{{normalizedTicket}}")
                .outputKey("billingSummary")
                .build())
        .branch(Flows.agent("risk_analyst", riskRuntime)
                .inputTemplate("评估交易风控等级：{{normalizedTicket}}")
                .outputKey("riskAssessment")
                .build())
        .build();

FlowNode refinementLoop = Flows.loop(
        "critique_loop",
        Flows.sequential("draft_and_check",
                Flows.agent("drafter", drafterRuntime)
                        .inputTemplate("起草处理方案（第 {{loopIteration}} 轮）：{{billingSummary}} | {{riskAssessment}}")
                        .outputKey("draft")
                        .build(),
                Flows.step("quality_gate", "approved",
                        ctx -> ctx.getString("draft").contains("POLICY-") ? "true" : "false")),
        ctx -> !"true".equals(ctx.getString("approved")),
        3
);

FlowNode pipeline = Flows.sequential("dispute_pipeline",
        Flows.step("normalize", "normalizedTicket", ctx -> ctx.input().trim().toUpperCase()),
        parallelResearch,
        Flows.route("risk_router",
                ctx -> ctx.getString("riskAssessment").contains("HIGH") ? "HIGH" : "LOW",
                Map.of("HIGH", refinementLoop, "LOW", autoApproveStep),
                autoApproveStep)
);

FlowContext context = FlowContext.builder("flow-parent-1")
        .principal(Principal.of("ops-alice", "acme-corp"))
        .input("ticket=inv-2026-88 duplicate=$450")
        .observer(myFlowObserver)
        .build();

FlowResult result = Flows.run(pipeline, context);
```

## 内建安全不变量

### 1. 并行分支强制隔离子会话（长度 `<= 128` 字符）

若两个并行 Agent 共用同一父 `sessionId`，会立刻触发 `SessionBusyException` 或消息树交错污染。`ParallelFlowNode` 自动为每个并行分支派生确定性且严格 `<= 128` 字符的隔离子会话 ID（安全兼容 PostgreSQL/MySQL `VARCHAR(128)` 主键）。

### 2. 兄弟分支 `outputKey` 碰撞校验

在构图阶段，`ParallelFlowNode.Builder#build()` 会检查所有实现 `DeclaredOutputKey` 的分支，若同一并行组内声明了重复的 `outputKey`，则**立即抛出异常**，杜绝 `FlowContext` 黑板静默覆盖。

### 3. `SUSPENDED_WAITING_APPROVAL` 人工审批透传

当流水线内任意 `AgentFlowNode` 触发 `ApprovalMode.SUSPEND` 挂起审批时：
- 当前节点与外层 `SequentialFlowNode` / `LoopFlowNode` 会优雅中止后续步骤，向上返回 `result.isSuspended() == true`（`FlowStatus.SUSPENDED_WAITING_APPROVAL`）。
- `result.pendingApproval()` 携带待审批明细，`result.suspendedSessionId()` 给出精确的挂起会话 ID（包含并行分支派生的子会话 ID），`result.suspendedNodeName()` 标明挂起节点。
- 人工决策后直接调用 `runtime.openSession(result.suspendedSessionId(), principal).resumeApproval(approvalId, decision)` 恢复执行。

## 生命周期观测（`FlowObserver`）

通过 `FlowContext.Builder#observer(FlowObserver)` 可监听 `FlowStarted`、`NodeStarted`、`NodeFinished` 与 `FlowFinished` 事件，将流程耗时与累积 `TokenUsage` 桥接到 OpenTelemetry Span、日志或监控面板，同时保持 `openhusky-flow` 对 `io.opentelemetry.*` 零耦合。

## 下一步

- [多 Agent 与编排](/zh/guide/multi-agent-and-flow) — 对比 `openhusky-flow`、同会话 Handoff、`SubagentTool` 与 A2A 选型边界。
- [持久执行引擎概览](/zh/durable/) — 了解 `DurableTurnRuntime` 如何提供跨 Pod 崩溃恢复与持久队列调度。
- [端到端场景配方](/zh/manual/recipes) — 复制完整的“并行研究 + 评审循环”生产级配方。
- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 离线运行 `MultiAgentHandoffAndFlowExample`。
