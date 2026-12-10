# 会话、状态与唤醒

生产级 Agent 不是一次性脚本，而是可能跨越数天、多次用户追问、工具失败重试甚至跨 Pod 迁移的长生命周期状态机。OpenHusky 将会话设计为**事件溯源（Event-Sourced）的不可变树结构**，原生支持分支回退、上下文压缩、实时干预、非破坏性注入、异步子代理与持久化定时唤醒。

## 事件溯源树状会话与状态投影

`openhusky-session` 采用 Append-Only 树模型存储每一条会话记录（`SessionEntry`），每个节点通过 `parentId` 串联，永不原地覆盖历史：

- **`MessageEntry`**：用户、助手与工具结果消息。
- **`StatePatchEntry`**：按命名空间组织的增量状态补丁（例如 `cart`、`plan`、`billing`），支持 `null` 值语义删除键。
- **`CompactionEntry`**：记录上下文压缩后的摘要与截断锚点，原始历史仍保留在日志中可供审计。
- **`ModelChangeEntry` / `ProfileChangeEntry` / `PermissionPolicyChangeEntry`**：记录会话运行期模型切换、同会话 Handoff 与权限策略变更。
- **`PendingApprovalEntry` / `ApprovalResolutionEntry`**：持久化挂起审批与审批结果，实现无状态跨 Pod 恢复。

### `BranchSnapshot` 与 `ActiveSessionWindow`

每次加载会话时，内核通过 `SessionProjector` 从当前分支叶子节点回溯投影出两份不可变视图：

- **`BranchSnapshot`**：包含当前分支的完整结构化状态（`Map<String, Map<String, Object>>`）、最新活跃 `activeProfileId`、模型绑定与挂起审批信息。
- **`ActiveSessionWindow`**：从最近一个有效 `CompactionEntry` 截断出的当前活跃消息窗口，直接作为发往 LLM 的上下文输入。

::: tip 零丢失状态语义
`StatePatchEntry.patch` 与 `ToolResult.stateDelta` 均严格保留 `null` 值语义（底层使用 `LinkedHashMap` 而非 `Map.copyOf`），以便精确表达"删除某个状态键"而非忽略它。
:::

## 上下文压缩策略：`ContextStrategy`

随着对话轮次增长，消息窗口会逼近模型上下文上限。`AgentRuntime` 内置基于 Token 预算触发的上下文管理机制：

- **预防性压缩**：在单步请求前估算上下文占用，达到阈值时自动调用 `ContextStrategy` 生成摘要并追加 `CompactionEntry`。
- **溢出自愈重试**：即便上游模型返回 `ContextOverflowException`，运行时也能触发紧急压缩并自动重试当前步骤，避免整轮对话异常崩溃。
- **大输出溢出卸载**：配合 `OutputOffloadToolInterceptor`，超大工具输出会自动溢出至 `ArtifactStore`（见 [产物、记忆与检索](/zh/guide/memory-and-knowledge)），防止单次工具调用撑爆上下文窗口。

## 实时控制与树状操作

运行中的 `AgentSession` 支持全套实时干预与时间旅行操作（在集群模式下通过 `RunControlPlane` 透明路由到持有 Lease 的 Pod）：

| 操作 | 方法 | 行为说明 |
| :--- | :--- | :--- |
| **实时纠偏** | `session.steer(text)` | 在当前正在执行的工具批次之后立即注入纠偏指令，跳过排队中的剩余工具，引导模型转向 |
| **追加追问** | `session.followUp(text)` | 将新消息排入队列，等当前 Turn 自然完成后自动衔接执行 |
| **优雅中止** | `session.abort()` | 触发协作式 `AbortSignal`，安全取消在途 HTTP 流与可中断工具 |
| **分支回退** | `session.rewind(targetEntryId)` | 将会话头指针非破坏性回退至历史任意节点，旧分支仍完整保留 |
| **会话分叉** | `session.fork(targetEntryId, newSessionId)` | 从历史节点分叉出一条全新独立会话，用于 A/B 探索或问题复现 |

### 非破坏性上下文注入：`Command.Inject`

与会打断后续工具的 `Steer` 不同，`RunControlPlane.Command.Inject` 是一种**非破坏性的步骤边界注入**机制：

- 若目标会话正在运行：`Inject` 等待当前工具批次完整提交后，将外部事件（如后台子代理完成汇报、定时任务触发或业务系统回调）安全追加到下一步上下文中，**不取消、不跳过**任何在途或排队工具。
- 若目标会话处于空闲：自动触发唤醒（Wakeup），拉起一次新 Run 处理该注入消息。

## 统一异步子代理：`SubagentTool`

当主 Agent 需要将耗时研究、并行对比或隔离上下文的子任务委托给专职子代理时，使用统一的 `SubagentTool`：

- **同一工具平滑切换同步/异步**：通过工具参数 `wait_seconds` 动态控制——默认等待 `30` 秒，若子代理在时间内完成则直接同步返回结果；若设为 `0` 或超时未完成，则自动转入后台执行（由 `BackgroundSubagentManager` 托管）并立即返回任务句柄。
- **合并防抖唤醒**：当多个并行子代理在短时间内相继完成时，通过 `subagentCollectWindow`（默认 `200ms`）合并为单条 `Command.Inject` 唤醒父会话，避免惊群重入。
- **配额与生命周期管控**：可精细配置单会话最大并发子代理数、单会话累计上限、全局并发上限、单任务超时与父会话关闭联动策略（`ParentClosePolicy`），并配套 `SubagentControlToolkit`（查询、追发消息、取消任务）。

```java
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.SubagentTool;

SubagentTool researcherTool = SubagentTool.builder("research_agent", researcherRuntime)
        .description("委托专职研究代理执行深度资料检索，支持 wait_seconds 控制同步等待或转入后台")
        .backgroundManager(backgroundManager)
        .defaultWaitSeconds(30)
        .build();
```

## 持久化定时唤醒：`ScheduleDispatcher`

对于"10 分钟后复查部署健康度"或"每天 09:00 生成巡检简报"这类长时异步场景，`ScheduleDispatcher` 配合 `ScheduleStore`（内存或 JDBC 持久化）与 `ScheduleToolkit` 提供生产级定时唤醒能力：

- **支持一次性与 Cron 周期调度**：支持延迟唤醒（`scheduleOnceDelay`）、定点唤醒（`scheduleOnceAt`）以及标准 Cron 表达式（`CronExpression`），支持随机 Jitter 削峰与重叠策略（`OverlapPolicy`）。
- **分布式防重复触发**：多 Pod 部署时通过 `JdbcScheduleStore` 领取租约（`scheduleClaimLease`），确保同一到期任务只触发一次。
- **防失控安全边界**：内置最短触发间隔（默认 `60s`）、默认过期 TTL（`7d`）、单会话/单租户最大活跃定时数、连续失败转入 `DEAD_LETTER`，以及**无人值守连续自主唤醒上限**（默认 `50` 次，收到人工消息后自动清零）。
- **条件取消钩子**：支持 `TimerCondition`，例如当某后台子代理提前回报结果时自动取消冗余的兜底定时器。

::: info Spring Boot 显式启用唤醒组件
在 `openhusky-spring-boot-starter` 中，`ScheduleDispatcher` 与 `BackgroundSubagentManager` 遵循 Fail-Closed 原则默认关闭，需显式设置 `openhusky.wakeup.enabled=true` 启用。
:::

## 下一步

- [产物、记忆与检索](/zh/guide/memory-and-knowledge) — 了解大输出溢出卸载、跨会话长期记忆与带引用知识检索
- [多 Agent 与编排](/zh/guide/multi-agent-and-flow) — 对比 `SubagentTool`、同会话 `Handoff`、`openhusky-flow` 与 A2A 的适用边界
- [多 Pod JDBC 集群](/zh/integrations/cluster) — 将会话树、控制面与定时唤醒无缝扩展到多副本 K8s 集群
