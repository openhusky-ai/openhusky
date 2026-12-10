# 多 Agent 与编排

单一通用 Prompt 在工具数增多、权限分化或需要确定性流程约束时很快会触及上限。OpenHusky `0.7.0` 提供四种互补的多 Agent 协作原语——各自解决不同粒度的问题，避免用重型图框架硬套所有场景。

## 四种协作模式选型指南

| 模式 | 核心机制 | 适用场景 | 通信与上下文 |
| :--- | :--- | :--- | :--- |
| **同会话 Handoff** | `AgentProfile` + 自动生成 `transfer_to_<id>` 工具 | 客服分诊→账单/技术专家切换、销售→售后无缝转接 | **零复述**：共享同一会话历史，单轮 Turn 内瞬间切换系统提示、最小权限工具集与模型 |
| **异步子代理** | `SubagentTool` (`wait_seconds`) + `BackgroundSubagentManager` | 独立子任务委派、长耗时深度调研、需要隔离上下文防污染 | 独立子会话，同步等待或后台运行后经 `Command.Inject` 汇总结果回父会话 |
| **轻量编排 Flow** | `extensions/openhusky-flow` (`Flows`) | 固定业务流水线、多专家隔离并行分析、条件路由、起草-评审有界循环 | 显式控制流 + 线程安全黑板 `FlowContext`，并行分支强制隔离短 ID 子会话 |
| **跨进程 A2A** | `protocols/openhusky-a2a` | 跨团队、跨语言、跨微服务的远端智能体协作 | 标准 Agent2Agent JSON-RPC 2.0 + SSE + AgentCard 发现 |

::: tip 快速决策口诀
- **同一对话里换专家接管** → 用同会话 **Handoff**（用户无感、零复述）。
- **主代理派发独立脏活累活** → 用 **`SubagentTool`**（上下文隔离、支持后台）。
- **流程拓扑必须由代码严格确定** → 用 **`openhusky-flow`**（零外部依赖、可预测）。
- **调用其他服务或外部组织的代理** → 用 **A2A**（网络解耦、标准协议）。
:::

## 同会话零复述 Handoff：`AgentProfile`

在多角色对话中，最糟糕的体验是把对话转给另一个 Agent 后让用户重头再讲一遍。OpenHusky 的 `AgentProfile` 在同一个 `AgentSession` 内完成无缝交接：

- **最小权限隔离**：每个 `AgentProfile` 默认 `inheritRuntimeTools == false`，只暴露自己的专职工具、专属系统提示、可选独立 `PermissionPolicy` 与独立 `ModelSpec` / `LlmClient` / `ReasoningEffort`。
- **自动生成转接工具**：声明 `.handoffTargets("billing", "technical")` 后，运行时自动挂载 `transfer_to_billing` 与 `transfer_to_technical`（继承 `HandoffTool`，强制 `SEQUENTIAL` 执行并遵循 `PermissionPolicy` 审查）。
- **零 DDL 持久化**：转接时追加 `SessionEntry.ProfileChangeEntry` 并发出 `AgentEvent.AgentHandoff`（AG-UI 自动映射为 `openhusky:agent_handoff`），无需改动任何数据库表结构。支持 `sticky` 黏性保持（下一轮继续由目标专家接待）以及 `maxHandoffsPerRun` 防环路保护。

```java
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;

import java.util.List;

AgentProfile triage = AgentProfile.builder("triage")
        .displayName("一线分诊")
        .description("识别用户诉求并转交给账单或技术专家")
        .systemPrompt("快速判断问题类型，立刻调用 transfer_to_billing 或 transfer_to_technical。")
        .handoffTargets("billing", "technical")
        .build();

AgentProfile billing = AgentProfile.builder("billing")
        .displayName("账单专家")
        .description("处理发票查询、重复扣款与退款申请")
        .systemPrompt("使用 lookup_invoice 核查账单并给出明确处理方案。")
        .tool(lookupInvoiceTool)
        .handoffTarget("triage")
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .profiles(List.of(triage, billing))
        .defaultProfileId("triage")
        .maxHandoffsPerRun(4)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("transfer_to_billing", "transfer_to_triage", "lookup_invoice")
                .build())
        .build();
```

## 确定性编排：`openhusky-flow` 概览

当业务要求严格按代码定义的顺序、并行扇出、条件分支或有界循环编排多个 Agent 与纯 Java 步骤时，引入 `openhusky-flow` 模块（零第三方依赖，仅依赖 `openhusky-core`）：

- `Flows.step(...)` — 纯 Java 确定性处理节点（0 LLM Token）。
- `Flows.agent(...)` — 包装现有 `AgentRuntime`，支持 `{{key}}` 输入模板与 `outputKey` 写回黑板。
- `Flows.sequential(...)` — 顺序管道，遇到 `SUSPENDED_WAITING_APPROVAL` / `ABORTED` / `FAILED` 立即停止并透传。
- `Flows.parallel(...)` — 基于 `HuskyExecutors` 虚拟线程并行扇出；强制为每个分支派生 `<= 128` 字符的隔离 `sessionId`，自动校验兄弟分支 `outputKey` 碰撞。
- `Flows.route(...)` — 确定性或分类器驱动的条件路由（无匹配且无回退时 Fail-Closed）。
- `Flows.loop(...)` / `Flows.whileLoop(...)` — 必须指定 `maxIterations >= 1` 的有界反思/评审循环。

完整的 Flow 节点详解与挂起审批恢复机制，请参阅 [轻量编排 Flow](/zh/integrations/flow)。

## 结构化任务规划：`PlanToolkit`

对于多步骤复杂任务，`PlanToolkit` 为 Agent 提供显式的 `update_plan` 工具。每次计划更新均以标准 `StatePatchEntry("plan", ...)` 持久化到会话树，并通过 `AgentEvent.StateDelta` 实时推送给前端（AG-UI `STATE_DELTA`）和嵌入式 DevUI：

```java
import dev.openhusky.core.plan.PlanToolkit;

AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .systemPrompt("你是企业云运维助手。\n" + PlanToolkit.guidance())
        .tools(PlanToolkit.tools())
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow(PlanToolkit.TOOL_UPDATE_PLAN)
                .build())
        .build();
```

前端与监控系统无需解析自然语言，即可直接基于 `plan` 命名空间的状态快照渲染步骤清单、进行中高亮与完成进度。

## 下一步

- [轻量编排 Flow](/zh/integrations/flow) — 深入 `Flows` API、并行子会话隔离与挂起审批透传
- [A2A 多代理协作](/zh/integrations/a2a) — 将 OpenHusky Agent 接入跨服务 Agent2Agent 协议网络
- [端到端场景配方](/zh/manual/recipes) — 查看 Triage→Billing 同会话 Handoff 与并行研究评审循环的完整可运行代码
