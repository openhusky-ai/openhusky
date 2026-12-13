# 多 Agent 与编排

单一通用 Prompt 在工具数增多、权限分化或需要确定性流程约束时很快会触及上限。OpenHusky `0.7.2` 提供**四种互补的多 Agent 协作原语**——各自解决不同粒度的问题，并在直连模式与 `DurableTurnRuntime` 持久模式下保持一致语义。

## 四种协作模式选型指南

| 模式 | 核心机制 | 会话模型 | 适用场景 |
| --- | --- | --- | --- |
| **同会话 Handoff** | `AgentProfile` + 自动生成 `transfer_to_<id>` | **单会话共享**（`ProfileChangeEntry`，零额外 DDL） | 一线分诊 → 账单/技术专家切换，用户全程零复述上下文。 |
| **隔离子代理委派** | `SubagentTool` (`wait_seconds`) + `BackgroundSubagentManager` | 独立子会话（`parent` + `child`） | 深度检索、后台长任务、需要隔离上下文防污染的递归委派。 |
| **确定性流水线 / DAG** | `openhusky-flow` (`Flows.*`) | 顺序共享或 `parallel` 强制**隔离短 ID 子会话** | 固定企业流转：标准化 → 并行分析 → 风险路由 → 起草/评审循环。 |
| **跨服务 / 跨组织网格** | `openhusky-a2a` (A2A JSON-RPC + SSE) | 独立远端服务与 `A2aTaskStore` | 跨微服务、跨语言或跨组织调用外部智能体。 |

::: tip 快速决策口诀
- **同一对话里换专家接管** → 用同会话 **Handoff**（用户无感、零复述）。
- **主代理派发独立任务并支持后台执行** → 用 **`SubagentTool`**（上下文隔离）。
- **流程拓扑必须由代码严格确定** → 用 **`openhusky-flow`**（零外部依赖、可预测）。
- **调用其他服务或外部组织的代理** → 用 **A2A**（网络解耦、标准协议）。
:::

## 1. 同会话零复述 Handoff：`AgentProfile` + `HandoffTool`

在多角色对话中，切换专家最怕让用户重述背景。OpenHusky 的 `AgentProfile` 在同一个 `AgentSession` 与 Turn 内完成无缝交接（独立系统提示、最小权限工具集、可选模型/推理强度、可选 `PermissionPolicy` 与 `historyFilter`）：

- **零额外 DDL**：转接时追加 `SessionEntry.ProfileChangeEntry` 并发出 `AgentEvent.AgentHandoff`（AG-UI 自动映射为 `openhusky:agent_handoff`），同时动态更新 OTel `gen_ai.agent.name`。
- **黏性与非黏性**：`sticky(true)`（默认）使后续轮次继续由目标专家接待；`sticky(false)` 则在下轮交回 `defaultProfileId`。
- **安全执行屏障**：`HandoffTool`（`transfer_to_<id>`）标记为 `SEQUENTIAL`，在切换生效前确保旧 Profile 的在途工具批次完整收尾。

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
        .tool(lookupInvoiceTool())
        .handoffTarget("triage")
        .sticky(true)
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .profiles(List.of(triage, billing))
        .defaultProfileId("triage")
        .maxHandoffsPerRun(4)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("transfer_to_billing", "transfer_to_triage", "lookup_invoice")
                .build())
        .build();
```

## 2. 持久模式无缝兼容（Handoff 与子代理唤醒）

由于 `DurableTurnHost` 与 `DirectTurnHost` 共享完全相同的 `AgentLoop`，多 Agent 协作原语在 `DurableTurnRuntime` 中开箱即用：

- **持久 `AgentProfile` 交接**：`ProfileChangeEntry` 在 Fencing Lease 保护下原子落库。即使专家在挂起审批（`ApprovalMode.SUSPEND`）或节点崩溃后由另一台 Pod 恢复执行，`SessionProjector` 也会精确还原当前 `activeProfileId`。
- **持久子代理与定时唤醒**：在 `BackgroundSubagentManager.builder(...)` 与 `ScheduleDispatcher.builder(...)` 上装配 `.durableTurnRuntime(durableRuntime)` 后，后台子代理完成汇报与定时唤醒会自动经由 `DurableTurnRuntime` 进入按会话 FIFO 队列，绝不与在途轮次并发竞争。

## 3. 确定性编排：`openhusky-flow` 概览

当业务要求严格按代码定义的顺序、并行扇出、条件分支或有界循环编排多个 Agent 与纯 Java 步骤时，引入 `openhusky-flow` 模块（零第三方依赖，仅依赖 `openhusky-core`）：

- `Flows.step(...)` — 纯 Java 确定性处理节点（0 LLM Token）。
- `Flows.agent(...)` — 包装现有 `AgentRuntime`，支持模板输入与 `outputKey` 写回黑板。
- `Flows.sequential(...)` — 顺序管道，遇到 `SUSPENDED_WAITING_APPROVAL` / `ABORTED` / `FAILED` 立即停止并透传。
- `Flows.parallel(...)` — 基于 `HuskyExecutors` 虚拟线程并行扇出；强制为每个分支派生 `<= 128` 字符的隔离 `sessionId`，并在构建期校验兄弟分支 `outputKey` 碰撞。
- `Flows.route(...)` — 确定性或分类器驱动的条件路由（无匹配且无回退时 Fail-Closed）。
- `Flows.loop(...)` / `Flows.whileLoop(...)` — 必须指定 `maxIterations >= 1` 的有界反思/评审循环。
- `FlowObserver` — 发射 `FlowStarted`、`NodeStarted`、`NodeFinished` 与 `FlowFinished` 生命周期回调。

完整的 Flow API 与挂起审批恢复机制，请参阅 [轻量编排 Flow](/zh/integrations/flow)。

## 4. 结构化任务规划：`PlanToolkit`

对于多步骤复杂任务，`PlanToolkit` 为 Agent 提供显式的 `update_plan` 工具。每次计划更新均以标准 `StatePatchEntry("plan", ...)` 持久化到会话树，并通过 `AgentEvent.StateDelta` 实时推送给前端（AG-UI `STATE_DELTA`）和嵌入式 DevUI：

```java
import dev.openhusky.core.plan.PlanToolkit;

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .systemPrompt("你是企业云运维助手。\n" + PlanToolkit.guidance())
        .tools(PlanToolkit.tools())
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow(PlanToolkit.TOOL_UPDATE_PLAN)
                .build())
        .build();
```

## 5. 子代理与 Agent2Agent（A2A）

- 当需要主 Agent 动态委派同进程或同集群隔离子任务（支持 `wait_seconds` 同步/后台切换）时，使用 **`SubagentTool`**（见 [会话、状态树与控制面](/zh/guide/sessions-and-control)）。
- 当需要跨 HTTP JSON-RPC 2.0 + SSE 与外部服务通过 `AgentCard` 协作时，使用 **`openhusky-a2a`**（见 [A2A 多代理协作](/zh/integrations/a2a)）。

## 下一步

- [轻量编排 Flow](/zh/integrations/flow) — 深入 `Flows` API、并行子会话隔离与挂起审批透传。
- [A2A 多代理协作](/zh/integrations/a2a) — 将 OpenHusky Agent 接入跨服务 Agent2Agent 协议网络。
- [持久执行总览](/zh/durable/) — 了解 Handoff 与后台子代理唤醒如何在 `DurableTurnRuntime` 中协同运行。
- [端到端场景配方](/zh/manual/recipes) — 查看 Triage→Billing 同会话 Handoff 与并行研究评审循环的完整可运行代码。
