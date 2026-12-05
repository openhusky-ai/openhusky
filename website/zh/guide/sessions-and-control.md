# 会话树与实时控制

OpenHusky 将每一次会话建模为**事件溯源会话树（Event-Sourced Tree Session）**，由不可变、只追加的节点日志构成，而非可被原地修改的扁平消息列表。配合双队列虚拟线程 `AgentLoop`，调用方可以在不重建会话的前提下实现分支探索、时间回溯、切点安全上下文压缩、运行中实时纠偏与热切换模型。

---

## 只追加事件溯源会话树（`openhusky-session`）

每条记录实现 `sealed interface SessionEntry`，通过 `(id, parentId, timestamp)` 构成有向无环树。全量 8 种密封条目类型如下：

| `SessionEntry` 子类型 | 核心载荷 | 职责说明 |
|---|---|---|
| `MessageEntry` | `Message`（`SystemMessage`、`UserMessage`、`AssistantMessage`、`ToolMessage`） | 无损存储对话消息，完整保留 `ThinkingBlock`（含加密 `signature`）、`ImageBlock`、`ToolCallBlock`（含 `thoughtSignature`）、`ToolResultBlock`、`TokenUsage` 与 `StopReason`。 |
| `CompactionEntry` | `summary`、`firstKeptEntryId`、`tokensBefore`、`metadata` | 非破坏性上下文压缩锚点。压缩点之前的历史条目仍完整保留在树中用于审计、`fork` 与 `rewindTo`；投影器从此摘要锚点向后展开上下文。 |
| `StatePatchEntry` | `namespace`、`patch`（保 `null` 的 `Map<String, Object>`） | 持久化共享领域或 UI 状态增量（对齐 AG-UI `STATE_DELTA`）。`null` 值表示从对应命名空间中删除该键。 |
| `ModelChangeEntry` | `providerId`、`modelId`、`reasoningEffort` | 记录会话分支上的模型与推理深度切换，确保进程重启或跨 Pod 切换后可通过 `SessionProjection.activeModel()` 与 `ModelBindingResolver` 自动恢复。 |
| `SessionInfoEntry` | `title`、`metadata` | 只追加的会话标题与扩展元数据更新（同一分支以最后一条为准）。 |
| `CustomEntry` | `type`、`payload`、`modelVisible` | 插件或业务扩展条目；当 `modelVisible == true` 时，`SessionProjector` 会将其投影为一条 `UserMessage` 注入模型上下文。 |
| `ApprovalGrantEntry` | `toolName`、`policyFingerprint`、`cleared` | 将 `APPROVE_SESSION` 会话级授权按策略指纹持久化到会话树中，支持跨 Pod 共享且隔离不同 `PermissionPolicy`。 |
| `PendingApprovalEntry` | `approvalId`、`status`、待批工具与已完成的批内结果 | 面向 `ApprovalMode.SUSPEND` 的零密钥持久化挂起检查点（`PENDING` / `RESOLVED` / `SUPERSEDED` / `CANCELLED`），绝不落盘任何 API Key。 |

### 单遍折叠投影（`SessionProjector`）与 Fencing CAS 写入

`SessionProjector.project(branch)` 对从根节点到当前活跃叶子节点的有序条目执行一次线性遍历，输出不可变 `SessionProjection`（包含 `messages()`、`state()`、`title()`、`activeModel()`、`approvedToolsByPolicy()` 与 `activePendingApproval()`）。`SessionStore` 同时提供原子 `appendToLeafIfMatch(...)` 与 `appendToLeafFenced(...)`（冲突抛出 `StaleSessionWriteException`），彻底阻断多 Pod 脑裂脏写。

---

## 内置 `SessionStore` 实现与 `SessionQuery`

| 实现类 | 所属模块 | 并发与持久化机制 | 适用场景 |
|---|---|---|---|
| `InMemorySessionStore` | `openhusky-session` | `ConcurrentHashMap` + 分段锁 + 单调 Fencing Epoch | 单元测试、临时会话、内存级低延迟服务 |
| `JsonlSessionStore` | `openhusky-session` | 单会话单文件 `<baseDir>/<sessionId>.jsonl`，按 `sessionId` 分配 `ReentrantLock`、Fencing Epoch 校验、原子临时文件写入 | 零 JDBC 单机持久化，支持 `lenientTrailingLine = true` 崩溃尾行容错恢复 |
| `SqliteSessionStore` | `openhusky-session-sqlite` | SQLite `WAL` 模式 + `synchronous=NORMAL` + `busy_timeout=5000` + `foreign_keys=ON` + `FTS5`（`unicode61` 分词），`ReentrantLock` 串行写事务；支持 `open(Path)` 与 `fromDataSource(DataSource)` | 单节点生产持久化、桌面工作台与内置全文检索 |
| `JdbcSessionStore` | `openhusky-session-jdbc` | PostgreSQL / MySQL / H2 纯 JDBC 实现，行级 `SELECT ... FOR UPDATE` CAS 与单调递增 `fencing_epoch`，附带版本化 `V1__openhusky_session.sql` | 无状态多 Pod Kubernetes 生产部署（详见[多 Pod 集群与 JDBC](/zh/integrations/cluster)） |

### 多租户条件查询与全文检索（`SessionQuery`）

`SessionQuery` 支持按 `tenantId`、`principalId`、`agentId`、`sessionKey`、`textQuery`、`includeForkedChildren`、`limit`（默认 `50`）与 `offset` 进行分页查询：

```java
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionSummary;
import dev.openhusky.session.sqlite.SqliteSessionStore;

import java.nio.file.Path;
import java.util.List;

try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("data/sessions.db"))) {
    List<SessionSummary> hits = store.list(SessionQuery.builder()
            .tenantId("acme-retail")
            .principalId("buyer-42")
            .textQuery("SAML")
            .includeForkedChildren(false)
            .limit(20)
            .offset(0)
            .build());
}
```

在多租户生产代码中，建议通过 `AgentRuntime.listSessions(principal, query)` 发起查询，由运行时自动强制注入当前 `SessionAccessPolicy` 隔离条件（详见[安全权限与多租户隔离](/zh/guide/security-and-multi-tenant)）。

---

## 树操作：`fork`、`rewindTo`、`history` 与 `projectedState`

由于所有历史条目均为只追加且不可变，分叉与回溯操作不会破坏已有审计记录：

```java
// 获取当前活跃分支从根到叶子的全部节点
List<SessionEntry> entries = session.history();
String checkpointId = entries.get(2).id();

// 1. 从任意历史节点分叉出独立新会话（继承租户/主体归属与祖先链）
AgentSession branchSession = session.fork(checkpointId, "order-1042-alt");

// 2. 将当前会话的活跃叶子指针无损回溯到早期节点（原后续节点仍保留在树中）
session.rewindTo(checkpointId);

// 3. 读取当前活跃分支折叠后的共享命名空间状态
Map<String, Map<String, Object>> state = session.projectedState();
```

---

## 切点安全上下文压缩（Context Compaction）

长会话多轮调用工具后，消息体积会逼近模型上下文窗口上限。`ContextPipeline` 在每次推理步前自动执行三阶段治理：

1. **L0 滑动轮次窗口（`maxRecentTurns`）**：可选的内存级滑窗裁剪（`ContextPipeline.builder().maxRecentTurns(n)` 或单次 `RunOptions.builder().maxRecentTurns(n)`），仅保留最近 `n` 轮真实用户提问（排除 `steering`、`structuredOutputRetry` 与 `compactionEntryId`），绝不改写 `SessionStore` 中的持久化完整历史。
2. **L1 协议成对修复（`ToolPairSanitizer`）**：确保每条 `AssistantMessage` 中的每个 `ToolCallBlock` 都有精确匹配的 `ToolResultBlock`（按 `toolCallId` 校验），自动丢弃孤立工具结果并为中断/未完成的调用合成占位错误结果，防止模型 API 返回 HTTP 400。
3. **L2 历史输出微裁剪**：在保护最近 `protectedTailMessages`（默认 `6` 条）消息的前提下，对更早轮次的超大 `ToolResultBlock` 文本按 `maxOldToolResultChars`（默认 `4000` 字符）执行轻量裁剪。
4. **L3 切点安全压缩（`CompactionCutPoint` + `StructuredCompactor`）**：
   - **触发条件**：当估算 Token 数达到 `(contextWindow - maxOutputTokens) * compactionThresholdRatio`（默认 `0.80`），或调用方显式调用 `session.compactNow()` 时触发。
   - **切点安全不变量**：`CompactionCutPoint.findCutPoint(...)` 向后回溯保留 `keepRecentTokens`（默认 `8000`）与 `protectedTailMessages` 之后，**若切点恰好落在 `ToolMessage` 上，会继续向前移动直到跨越对应的 `AssistantMessage`**，确保绝不把一次工具调用与其结果拆散在摘要两侧。
   - **结构化增量摘要**：`StructuredCompactor` 调用当前活跃模型（或独立的摘要专用模型）将待压缩窗口与先前的摘要合并为包含 `Goal`、`Constraints & Preferences`、`Progress`、`Key Findings & Artifacts`、`Next Steps` 五段式的 Markdown 摘要，持久化为一条 `CompactionEntry`；若摘要模型临时不可用（非取消异常），自动降级为确定性结构化摘要兜底。
   - **紧急溢出恢复**：即便前置估算放行，若上游模型接口依然返回 `ContextOverflowException`，`AgentLoop` 会捕获异常并以 `CompactionMode.EMERGENCY`（最小尾消息保护放宽至 `1`）执行紧急压缩后干净重放当前推理步。

```java
// 显式手动触发压缩
boolean compacted = session.compactNow();
```

---

## 运行中实时纠偏、多 Pod 租约与三阶段取消观测

`AgentSession` 通过 `SessionLeaseManager`（默认 `InMemorySessionLeaseManager`，集群模式换用 `JdbcSessionLeaseManager`）获取带单调 `fencingToken` 的独占租约，并经 `RunControlPlane` 路由跨线程与跨 Pod 控制指令：

```java
// 1. 运行中实时纠偏（Steering）：在下一工具边界立即排空并注入模型，同时安全跳过未执行的排队工具
session.steer("无需再查询历史订单，仅聚焦当前订单 #1042 的退款资格。");

// 2. 后续指令队列（Follow-Up）：持久化入队并在释放租约前原子消费（多 Pod 下零蒸发）
session.followUp("请将最终结论整理为 3 条简明要点。");

// 3. 协作式取消（Abort）：触发联动 AbortSignal，并在 RunFinished / RunResult 记录三阶段 CancelTiming
session.abort("用户主动取消请求");
```

- **并发运行策略（`ConcurrentRunPolicy`）**：支持 `REJECT`（默认返回 `ConcurrentRunException` / HTTP 409）、`STEER`、`FOLLOW_UP` 与 `INTERRUPT`，均可在 `RunOptions` 中按请求覆盖。
- **三阶段取消埋点（`CancelTiming`，RFC-016）**：当运行以 `RunTerminationReason.ABORTED` 终止时，`RunResult.cancelTimingOptional()` 与 `AgentEvent.RunFinished.cancelTiming()` 精确给出单调递进的 `cancelAcceptedAt <= outputStoppedAt <= cleanupCompletedAt` 及 `stopLatencyMs()` / `cleanupLatencyMs()`。
- **优雅停机（`AgentRuntime.shutdownGracefully(Duration)`）**：收到 K8s `SIGTERM` 时立即以 `RuntimeShuttingDownException`（HTTP 503）拒绝新请求，在 Step 边界优雅排空活跃运行，超时后中止剩余任务并释放当前节点持有的全部租约。

---

## 会话中途热切换（Model / ReasoningEffort / PermissionPolicy）

`AgentSession` 将 `(ModelSpec, LlmClient, ReasoningEffort)` 打包为不可变原子快照 `ModelBinding`，确保正在执行的推理步绝不会读到撕裂配置：

```java
// 同厂商与同协议内切换模型（沿用当前 LlmClient 与 ReasoningEffort）
session.setModel(ModelCatalog.defaults().require("gpt-5"));

// 跨厂商或跨协议切换模型时，必须同步传入匹配的 LlmClient
LlmClient anthropicClient = LlmClient.of(Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")));
session.setModel(
        ModelCatalog.defaults().require("claude-sonnet-4-5-20250929"),
        anthropicClient,
        ReasoningEffort.HIGH
);

// 仅调整思考深度
session.setReasoningEffort(ReasoningEffort.MEDIUM);

// 运行时切换权限策略（自动递增策略代次并清空当前会话已缓存的 APPROVE_SESSION 授权）
session.setPermissionPolicy(PermissionPolicy.readOnly(), "read-only");
```

::: tip 冷启动恢复与 `restoreModelBinding`
`setModel(...)` 会向 `SessionStore` 追加一条 `ModelChangeEntry` 并广播 `AgentEvent.ModelChanged`。当服务端进程重启或从数据库重新加载历史会话句柄时，请调用 `session.restoreModelBinding(model, client, effort)`——它仅在内存中恢复绑定而不追加冗余 `ModelChangeEntry`。
:::

---

## 扩展轨：三级同步拦截器与全局事件监听

| 扩展点 | 包路径 | 内置实现 | 典型用途 |
|---|---|---|---|
| `LlmInterceptor` | `dev.openhusky.ai.provider` | `RetryInterceptor`、`CostTrackerInterceptor`、`OtelLlmInterceptor` | 传输层重试、美元成本核算、链路追踪与自定义请求头 |
| `StepInterceptor` | `dev.openhusky.core.interceptor` | `DoomLoopGuardInterceptor` | 基于消息历史检测连续重复或周期性死循环工具调用（默认第 3 次注入纠偏提示 `NUDGE`，第 5 次以 **`RunTerminationReason.NO_PROGRESS`** 安全熔断 `BREAK`；周期上限 `maxCyclePeriod = 4`） |
| `ToolInterceptor` | `dev.openhusky.core.interceptor` | `OutputOffloadToolInterceptor`、`ReplayToolInterceptor` | 工具执行审计、限流、敏感数据脱敏、大输出截断溢写与 Fail-Closed 离线回放 |
| `eventListener` | `AgentRuntime.Builder` | `OpenHuskyOtel` | 全局订阅 `(EventContext, AgentEvent)`，驱动跨会话记忆旁路、计量与实时监控 |

```java
AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(model)
        .stepInterceptor(DoomLoopGuardInterceptor.builder()
                .nudgeThreshold(3)
                .breakThreshold(5)
                .maxCyclePeriod(4)
                .build())
        .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(Path.of("./data/offload"), 32_768))
        .eventListener((ctx, event) -> auditSink.record(ctx.principal(), event))
        .build();
```
