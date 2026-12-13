# 会话、状态树与控制面

OpenHusky `0.7.2` 将每一次会话建模为持久化在 `SessionStore` 中的**事件溯源只追加树（Event-Sourced Append-Only Tree）**。这原生解锁了时间旅行调试（`rewindTo`、`fork`）、无损状态投影（`BranchSnapshot`）、切点安全上下文压缩、具备 3 阶段 `CancelTiming` 遥测的实时控制（`steer`、`followUp`、`abort`、`Command.Inject`）、统一异步子代理与持久化定时唤醒。

## 事件溯源树状会话

OpenHusky 永不原地覆写可变的 `List<Message>`，而是通过 `parentId` 串联追加强类型 `SessionEntry` 记录：

| 条目类型 | 职责说明 |
| --- | --- |
| `MessageEntry` | 持久化的 `UserMessage`、`AssistantMessage` 与 `ToolMessage`。 |
| `StatePatchEntry` | 由工具（`ToolResult.okWithState`）发出的命名空间增量补丁（`null` 值表示删除键）。 |
| `CompactionEntry` | 在保留完整历史的前提下，以结构化摘要截断替代早期消息的压缩检查点。 |
| `ModelChangeEntry` | 记录会话运行期切换模型或推理强度（Reasoning Effort）。 |
| `ProfileChangeEntry` | 零额外 DDL 记录同会话 `AgentProfile` 专家交接。 |
| `PendingApprovalEntry` | 持久化 HITL 审批检查点（`PENDING` / `RESOLVED` / `SUPERSEDED` / `CANCELLED`）。 |
| `ApprovalGrantEntry` | 会话级审批授权记录（`approveForSession()`）。 |
| `SessionInfoEntry` / `CustomEntry` | 元数据、标签或业务自定义审计标记。 |

### `BranchSnapshot`、`ActiveSessionWindow` 与切点安全压缩

运行开始时，`SessionStore` 从当前分支叶子节点回溯投影出 `BranchSnapshot`（包含物化后的 `Map<String, Map<String, Object>>` 状态、当前激活 `AgentProfile` 与挂起审批）以及从最近有效 `CompactionEntry` 截断出的 `ActiveSessionWindow`。

在每次 LLM 调用前，`ContextPipeline` 调用 `ContextStrategy`（默认基于 Token 预算的 `StructuredCompactor` + `ToolPairSanitizer`）确保：

1. 压缩切点（`CompactionCutPoint`）绝不把工具调用与对应结果消息拆散成孤立节点。
2. 活跃上下文稳定控制在 `ModelSpec.contextWindow()` 以内；即便上游抛出 `ContextOverflowException`，运行时也能触发紧急压缩并透明重试。

### 分支与时间旅行（`rewindTo`、`fork`、`compactNow`）

```java
AgentSession session = runtime.openSession("support-101", caller);
session.prompt("核查订单 ORD-901");

// 检查历史条目并将活跃叶子指针回退至早期检查点
List<SessionEntry> branch = session.history();
session.rewindTo(branch.get(1).id());

// 或从任意历史节点分叉出一条全新独立会话用于实验对比
AgentSession forked = session.fork(branch.get(1).id(), "support-101-experiment");

// 随时手动触发上下文压缩
session.compactNow();
```

## 实时控制：`steer`、`followUp`、`abort` 与 `Command.Inject`

无论是单机 JVM 还是多 Pod JDBC 集群，调用方均可通过 `RunControlPlane` 安全干预运行中的轮次：

| 操作 | API | 行为语义 |
| --- | --- | --- |
| **实时纠偏** | `session.steer(instruction)` | 在当前工具/步骤结束后立即中断，跳过排队中尚未开始的工具，注入纠偏指令并即时重定向模型。 |
| **追加追问** | `session.followUp(nextPrompt)` | 将后续用户指令排入队列，待当前轮次自然完成后自动接续执行。 |
| **非破坏性注入** | `session.inject(text)` (`Command.Inject`) | **非破坏性**上下文投递：在步骤边界追加外部通知（如后台子代理汇报或定时任务结果）而**不取消**任何在途工具；会话空闲时按需自动唤醒。 |
| **优雅中止** | `session.abort(reason)` | 取消活跃 `AbortSignal`（透传至出站 HTTP 流与运行中工具），并以 `RunTerminationReason.ABORTED` 结束。 |

### 三阶段 `CancelTiming` 取消遥测

每次中止或打断均在 `RunResult.cancelTimingOptional()` 与 `AgentEvent.RunFinished` 中精确记录三阶段延迟指标：

- `cancelAcceptedAt()` → `outputStoppedAt()`（`stopLatencyMs()`）：从接收中止信号到停止出站 Token 输出的耗时。
- `outputStoppedAt()` → `cleanupCompletedAt()`（`cleanupLatencyMs()`）：从停止输出到完成在途工具收尾与租约/会话清理的耗时。

## HITL 审批模式（`BLOCKING` vs. `SUSPEND`）

当 `PermissionPolicy` 返回 `REQUIRE_APPROVAL` 时，可选择 `ApprovalMode.BLOCKING`（在虚拟线程上等待 `ApprovalDecision.Handler` 回调，适合短交互）或 `ApprovalMode.SUSPEND`（持久化 `PendingApprovalEntry`、释放线程与租约、返回 `SUSPENDED_WAITING_APPROVAL`，并可在集群任意 Pod 通过 `resumeApproval(...)` 续跑）。详见 [安全护栏、权限与配额](/zh/guide/security-and-multi-tenant) 与 [人工审批与副作用对账](/zh/durable/interactions)。

## 统一子代理原语：`SubagentTool`

通过单一 `SubagentTool` 将专职子任务委托给隔离的子 `AgentRuntime`：

- **同步快路径（`wait_seconds > 0`）**：父会话最多等待 `wait_seconds`，子代理在窗口内完成则直接同步返回结果。
- **自动后台升级**：超过 `wait_seconds`（或显式设为 `0`）时自动由 `BackgroundSubagentManager` 接管后台运行并立即返回 `task_id`；完成后经 `subagentCollectWindow` 合并防抖，通过非破坏性 `Command.Inject` 汇报父会话——当装配了 `.durableTurnRuntime(durable)` 时自动经由持久轮次队列唤醒父会话。

```java
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.SubagentControlToolkit;
import dev.openhusky.core.subagent.SubagentTool;

SubagentTool researchSubagent = SubagentTool.builder(
        "delegate_research",
        "将深度文档或代码库调研委托给隔离的专职子代理。",
        researchRuntime
)
        .backgroundManager(backgroundManager)
        .defaultWaitSeconds(15)
        .maxDelegationDepth(3)
        .readOnly(true)
        .build();

AgentRuntime parentRuntime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .tool(researchSubagent)
        .tools(SubagentControlToolkit.tools(backgroundManager)) // 状态查询与取消工具
        .build();
```

## 持久化定时唤醒：`ScheduleDispatcher` 与 `CronExpression`

借助 `InMemoryScheduleStore`（单机）或 `JdbcScheduleStore`（带抢占租约的多 Pod 集群）为 Agent 提供一次性延时定时器、周期检查与 5 段式 Cron 调度能力：

```java
import dev.openhusky.core.schedule.CronExpression;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleToolkit;

ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(runtime)
        .scheduleStore(scheduleStore)           // InMemoryScheduleStore 或 JdbcScheduleStore
        .durableTurnRuntime(durableRuntime)   // 可选：将 WAKEUP 唤醒投递至 DurableTurnRuntime
        .minInterval(Duration.ofSeconds(60))    // 防止高频死循环
        .defaultMaxFires(100)
        .maxAutonomousWakeupsWithoutHumanInput(50)
        .build();

// 可通过 ScheduleToolkit.tools(dispatcher) 注册给模型调用，或以代码方式注册 Cron：
CronExpression weekdayMorning = CronExpression.parse("0 9 * * 1-5");
dispatcher.start();
```

::: warning 自主唤醒熔断保护
`maxAutonomousWakeupsWithoutHumanInput`（默认 `50`）与 `minInterval`（默认 `60s`）防止无人值守时的无限 LLM 循环；任意人工消息都会通过 `runtime.recordHumanUserTurn(sessionId)` 重置计数器。
:::

## 延伸至多 Pod 持久控制面与检查点

开启 `DurableTurnRuntime`（`openhusky-cluster-jdbc`）后，上述会话控制能力将全面获得跨节点抗崩溃语义：

- **按会话严格 FIFO 排队与远程控制**：`durable.submit(...)`、`steerTurn(...)`、`injectTurn(...)` 与 `cancelTurn(...)` 依托 `openhusky_durable_session_queues` 与两阶段 `RunControlPlane` 安全跨 Pod 协调——详见 [队列、纠偏与轮次控制](/zh/durable/turn-controls)。
- **阶段检查点与分支分叉隔离**：`ContinuationCheckpoint` 在数据库时钟 Fencing Lease 保护下原子推进阶段，`rewindTo` / `fork` 同受过期写入防护——详见 [检查点、回放与分支](/zh/durable/checkpoints)。

## 下一步

- [队列、纠偏与轮次控制](/zh/durable/turn-controls) — 深入持久模式下的按会话 FIFO 排队、`steerTurn`、`injectTurn` 与 `cancelTurn`。
- [检查点、回放与分支](/zh/durable/checkpoints) — 了解持久阶段的检查点恢复、分支血缘校验与时间旅行。
- [产物、记忆与知识检索](/zh/guide/memory-and-knowledge) — 持久化超大工具输出、跨会话记忆与租户级 RAG 引用。
- [多 Agent 与编排](/zh/guide/multi-agent-and-flow) — 对比 `SubagentTool`、同会话 `Handoff`、`openhusky-flow` 与 A2A。
