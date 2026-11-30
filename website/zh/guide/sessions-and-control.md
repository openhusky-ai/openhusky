# 会话树与实时控制

OpenHusky 的每一条会话都由**只追加、事件溯源的树状日志**驱动，而非可变扁平消息数组。配合双队列虚拟线程 `AgentLoop`，调用方可以在不重启会话的前提下随时分叉、回溯、安全压缩上下文、实时纠偏与拦截每一步执行。

## 只追加可分叉会话树（`openhusky-session`）

`openhusky-session` 将会话历史建模为通过 `(id, parentId, timestamp)` 链接的不可变 `SessionEntry` 节点：

- `MessageEntry` — 无损存储 `openhusky-ai` `Message`（完整保留 `ThinkingBlock`、`ImageBlock`、`ToolCallBlock`、`ToolResultBlock`、`TokenUsage`、`StopReason`）
- `CompactionEntry` — 非破坏性摘要锚点，精确记录 `firstKeptEntryId`
- `StatePatchEntry` — 持久化领域/UI 状态增量（兼容 AG-UI `STATE_DELTA` 语义，`null` 值删除键）
- `ModelChangeEntry` — 厂商、模型与 `ReasoningEffort` 切换记录
- `SessionInfoEntry` — 只追加的标题与元数据更新
- `CustomEntry` — 插件扩展状态或分支摘要（`modelVisible = true` 时投影为 `UserMessage`）

`SessionProjector.project(branch)` 可在单遍遍历内将活跃分支折叠为 `SessionProjection(messages, state, title, activeModel)`。

### 可插拔存储（`SessionStore` SPI）

| 存储实现 | 所属模块 | 适用场景 |
|---|---|---|
| `InMemorySessionStore` | `openhusky-session` | 单元测试、临时会话、无状态高并发网关 |
| `JsonlSessionStore` | `openhusky-session` | 零 JDBC 单文件 `<baseDir>/<sessionId>.jsonl` 持久化，支持原子 `create`/`fork` 与 `lenientTrailingLine` 崩溃恢复 |
| `SqliteSessionStore` | `openhusky-session-sqlite` | 生产单节点或外部 `DataSource` 持久化，基于 SQLite WAL 模式与事务级 FTS5（`unicode61`）全文检索 |

```java
try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("data/sessions.db"))) {
    List<SessionSummary> hits = store.list(
            SessionQuery.builder().textQuery("跑鞋").build()
    );
}
```

### `fork`、`rewindTo` 与切点安全压缩

由于历史条目从不原地覆盖修改，分支探索与时间回溯均是非破坏性的：

```java
// 从任意历史节点分叉出一条独立新会话
AgentSession branched = session.fork(entryId, "session-branch-2");

// 将当前活跃叶子节点回溯到早期节点（不删除原有历史）
session.rewindTo(entryId);

// 手动触发切点安全压缩（绝不会把 ToolCall 与对应的 ToolResult 拆散）
boolean compacted = session.compactNow();
```

`CompactionCutPoint`、`ToolPairSanitizer` 与 `StructuredCompactor` 共同保证压缩切点绝不会孤立 `ToolCallBlock`，并生成包含「目标 / 约束 / 进展 / 产物 / 下一步」的结构化摘要。当模型服务端依然返回上下文溢出信号（`ContextOverflowException`）时，`AgentLoop` 会自动触发紧急压缩并完成一次干净重试。

## 运行中双队列实时控制

当 `session.prompt(...)` 正在一条虚拟线程上运行时，另一条线程（或 AG-UI 的 `/steer`、`/abort` 接口）可以随时安全介入：

```java
// 在下一个工具边界立即介入纠偏，并干净合成被跳过工具的 ToolResultBlock
session.steer("跳过厚重抓绒外套，只保留超轻防水冲锋衣。");

// 排队追加下一轮指令，待当前轮次结束后自动接续执行
session.followUp("用两条要点总结最终推荐款。");

// 通过联动 AbortSignal 协作式取消当前运行
session.abort("用户点击了停止");

// 会话中途无损切换模型与推理深度
session.setModel(ModelCatalog.defaults().require("claude-sonnet-4-5-20250929"));
session.setReasoningEffort(ReasoningEffort.HIGH);
```

## 三级拦截器与全局事件监听

OpenHusky 提供三组同步瀑布拦截器与运行时级事件监听机制：

- **`LlmInterceptor`**（`openhusky-ai`）：`RetryInterceptor`、`CostTrackerInterceptor` 以及自定义请求头/审计钩子。
- **`StepInterceptor`**（`openhusky-core`）：`DoomLoopGuardInterceptor`（基于历史无状态检测重复相同的工具调用循环，默认 `nudgeThreshold = 3`、`breakThreshold = 5`）。
- **`ToolInterceptor`**（`openhusky-core`）：`OutputOffloadToolInterceptor`（对超大工具输出进行内存截断或磁盘溢写，同时保留 `ImageBlock` 与 `details`）。
- **运行时 `eventListener(...)`** <VersionBadge />：在 `AgentRuntime.Builder` 上统一订阅全量会话的 `(EventContext, AgentEvent)`（`openhusky-otel` 与跨会话记忆旁路即基于此构建）：

```java
AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .stepInterceptor(DoomLoopGuardInterceptor.defaults())
        .toolInterceptor(OutputOffloadToolInterceptor.inMemory(32_768))
        .eventListener((ctx, event) -> auditSink.record(ctx.principal(), event))
        .build();
```
