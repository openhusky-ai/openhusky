# RFC-030: Durable 跨 Pod 唤醒接缝、自适应轮询与纯 JDBC 热路径降压

- **状态**：Implemented（已实现并通过离线回归验证）
- **目标版本**：`0.8.0`（基于 `0.7.3-SNAPSHOT` / `f6a6a94b`）
- **前置依赖**：
  - [RFC-019: 持久化定时唤醒](019-durable-scheduled-wakeup.md)
  - [RFC-028: 轻量持久化 Turn 运行时](028-lightweight-durable-turn-runtime.md)
  - [RFC-029: 统一主循环与执行宿主](029-unified-agent-loop-and-execution-host.md)
  - [OpenHusky 面向 1.0 的架构总纲](../architecture-towards-1.0.md) 与 [1.0 公开 API 冻结清单](../api-freeze-1.0.md)
- **后续承接**：为 [RFC-031 (`cluster/openhusky-cluster-redis`)](../roadmap.md) 及外部 MQ（RocketMQ/Kafka）唤醒适配器提供零依赖微内核 SPI 接缝。
- **涉及模块（零新增模块、零新增第三方依赖、零 V5 DDL 变更）**：
  - `core/openhusky-core`：`TurnWakeupChannel` SPI、`TurnStore.wakeupChannel()` 默认方法、`DurableTurnRuntime` 空载指数退避与跨 Pod 唤醒、`awaitCompletion` 渐进退避与终态唤醒、`ScheduleDispatcher` 基于 `nextDueAt()` 的动态睡眠。
  - `protocols/openhusky-agui`：`DurableAgUiStreamBridge` 文本/推理 delta 写端微批合并（30ms 窗口，不破坏 `EventStreamLog` 同步 `long seq` 与 fencing 契约）。
  - `cluster/openhusky-cluster-jdbc`：`JdbcEventStreamPoller` 分块批量 `IN (...)` 轮询、`JdbcNudgeDispatcher` PostgreSQL `LISTEN/NOTIFY` 健康态降频兜底与通道多路复用、`JdbcTurnStore` / `JdbcCluster` 复用同一 PG `LISTEN/NOTIFY` 连接驱动 `TurnWakeupChannel`、本机 H2 文件模式一键开发实践示例与文档。
  - `integrations/openhusky-spring-boot-starter`：向后兼容的增量配置项与 `TurnWakeupChannel` 自动发现装配。
- **架构铁律（ArchUnit 守卫）**：
  - Java 17 编译基线（JDK 21+ 自动启用原生虚拟线程，严格通过 `HuskyExecutors` 与 `ReentrantLock`；严禁在阻塞 I/O 上持有 `synchronized`）。
  - `core/openhusky-core` 与 `protocols/openhusky-agui` 零 Spring / 零 Reactor / 零 Netty / 零 Servlet / 零 JDBC / 零 Redis / 零 MQ 依赖。
  - 100% 保持与 `0.7.2` / `api-freeze-1.0.md` 源码与二进制兼容；**零 V5 表结构变更**；所有默认单测 100% 离线纯 JDK 可跑通。

---

## 1. 背景、现状盘点与量化问题

在纯 JDBC 多 Pod 部署中，OpenHusky 当前把「低频强一致真相存储」和「高频实时信号/事件流」都运行在 JDBC 轮询之上。基于基线源码的逐行盘点，当前存在 **5 处空载轮询** 和 **3 处活跃期轮询**：

### 1.1 现状轮询基线盘点

| 组件与源码位置 | 触发条件 | 默认周期 | 行为特征 | 压力放大模型（区分 tick 与 SQL 数） |
|---|---|---|---|---|
| **`DurableTurnRuntime.pollLoop`**<br>`core/.../DurableTurnRuntime.java:721-775` | 空载亦运行（仅 `workerEnabled=true`） | `100ms` | 固定等待 `pollInterval` 调用 `claimNextRunnable`；默认 DB 时钟模式（`clock == null`，`JdbcDurableSupport.resolveNow` 增加 `SELECT CURRENT_TIMESTAMP`）下每次 tick 约 **3 SQL**（1 条时钟 + 最多 2 条候选查询）；仅本机 `submit()` 会即时唤醒 | `10 × N_worker_pods` ticks/s（50 Pod = **500 ticks/s**，默认 DB 时钟下 ≈ **1,500 SQL/s**） |
| **`ScheduleDispatcher.safePollTick`**<br>`core/.../ScheduleDispatcher.java:254` | 空载亦运行（启用调度时） | Core `200ms` / Starter `500ms` | 固定周期执行 `claimDue`（默认 DB 时钟模式下每次空轮询 tick 约 `nextDueAt` + 1 条时钟 + `claimDue` ≈ **3 SQL/tick**） | Core `5 × N_pods` ticks/s（≈ **15 SQL/s/Pod**）；Starter `2 × N_pods` ticks/s（≈ **6 SQL/s/Pod**）；50 Pod = **100~250 ticks/s**（**250~750 SQL/s**） |
| **`JdbcEventStreamPoller.pollSubscribedRunsSafe`**<br>`cluster/.../JdbcEventStreamPoller.java:301-328` | 有活跃 SSE 订阅时（Durable 流式 / 断线重连） | `50ms` | **逐个 `runId` 循环执行 `pollSingleRun(runId)`**，每个订阅流 1~2 条 SQL；哪怕同 Pod 本地直推已跟上，仍每 50ms 扫一次 | `20 × N_active_streams` ticks/s（200 并发流 = **4,000+ 读 SQL/s**） |
| **`JdbcEventStreamLog.appendFrame`**<br>`cluster/.../JdbcEventStreamLog.java:260-396` | 每次 SSE 事件写入 | 逐 token | 每个 `TEXT_MESSAGE_CONTENT` / `REASONING_MESSAGE_CONTENT` chunk 一次独立行锁事务（`FOR UPDATE` + `UPDATE` + `INSERT`） | 1000 token ≈ **200~300 次 DB 写事务/Turn** |
| **`JdbcNudgeDispatcher.pollSubscribedSessionsSafe`**<br>`cluster/.../JdbcNudgeDispatcher.java:145-171` | 有活跃会话订阅时 | `200ms` | 已按 100 个 session 分块 `IN (...)` 批查（较省）；但**即使 PG `LISTEN/NOTIFY` 连接健康，仍每 200ms 照常轮询** | `5 × ceil(N_sessions / 100)` SQL/s |
| **`DurableTurnRuntime.awaitCompletion`**<br>`core/.../DurableTurnRuntime.java:492-518` | 同步阻塞等 Turn 结束时 | `50ms` | 跨 Pod 时每 50ms 固定查一次 `turnStore.getTurn(turnId)` | `20 × N_waiters` SQL/s |
| **`reapStaleSafe` / `safeHeartbeatAndReap` / `purgeExpiredSafe`** | 空载亦运行 | `5s` / `10s` / `5min` | 极低频巡检 | 50 Pod 合计 `< 15 SQL/s`，无需折腾 |

### 1.2 第一性原理定位与两阶段分工

- **低频强一致真相（Source of Truth）**：会话历史、Turn 状态与 Checkpoint、工具预写日志、审批决议、定时任务表 → 继续由 RDBMS（PG / MySQL / H2）提供 ACID 保障。
- **高频信号与流（Ephemeral Signals & Token Stream）**：唤醒通知、控制面 Nudge、高频 token chunk →
  - **RFC-030（本 RFC，纯 JDK / 纯 JDBC，零新模块）**：① 在微内核补齐极简跨 Pod 唤醒接缝；② 用空载退避、动态休眠、写端 delta 合并、读端分块批查与 PG `LISTEN/NOTIFY` 复用，把纯 JDBC 方案（套餐 2）的空载和流式 DB 压力压低 **10x–50x**。
  - **RFC-031（后续 `cluster/openhusky-cluster-redis`）**：零修改复用本 RFC 提供的 SPI 接缝，以 `RedisClusterOverlay` 一键叠加接管高频 SSE 流（Streams+PubSub）、控制面 Nudge、Worker 唤醒与分布式 `QuotaPolicy`（套餐 3）。

### 1.3 1.0 架构门禁自检（对齐 `architecture-towards-1.0.md §6`）

1. **是否让「3 概念 / 2 方式 / 1 循环」更清晰？** 是。普通业务开发者零感知，继续使用 `JdbcCluster` + `DurableInfrastructure`；唯一新增的公开 SPI `TurnWakeupChannel` 属于第 2 层“稳定集成 SPI”，默认无感。
2. **是否破坏 `api-freeze-1.0.md`？** 否。`DurableInfrastructure` 保持既有 3 字段 record 签名不变；所有新增均为默认方法、可选 Builder 方法或包内实现。
3. **是否遵守 `AGENTS.md §5` 复杂度预算？** 是。零新 DDL、零选主脑裂协议、零异步投机 `seq_id` 竞态。

---

## 2. 内核跨 Pod 唤醒接缝与自适应退避（`core/openhusky-core`）

### 2.1 极简 `TurnWakeupChannel` SPI

新增 `dev.openhusky.core.durable.TurnWakeupChannel`（单接口、全默认方法、best-effort 提示语义）：

```java
package dev.openhusky.core.durable;

/**
 * Best-effort cross-pod wakeup channel for {@link DurableTurnRuntime}.
 *
 * <p>Implementations deliver low-latency advisory notifications across pods (e.g., PostgreSQL
 * {@code LISTEN/NOTIFY}, Redis PubSub, RocketMQ/Kafka). Notifications are strictly hints and
 * NEVER authoritative: {@link TurnStore} remains the sole source of truth, and missed signals
 * always fall back to bounded polling.</p>
 */
public interface TurnWakeupChannel extends AutoCloseable {

    /** Best-effort hint that runnable work may now exist in {@link TurnStore}. */
    default void publishWorkAvailable() {
    }

    /** Best-effort hint that {@code turnId} has committed a terminal {@link TurnStatus}. */
    default void publishTurnTerminal(String turnId) {
    }

    /** Subscribes to cross-pod runnable-work hints. Listener must be non-blocking and fast. */
    default AutoCloseable subscribeWorkAvailable(Runnable onWorkAvailable) {
        return () -> {};
    }

    /** Subscribes to cross-pod terminal hints for {@code turnId}. Listener must be non-blocking. */
    default AutoCloseable subscribeTurnTerminal(String turnId, Runnable onTerminal) {
        return () -> {};
    }

    @Override
    default void close() {
    }

    static TurnWakeupChannel noop() {
        return NoopTurnWakeupChannel.INSTANCE;
    }
}
```

**关键集成点（零样板自动接线 + 可显式覆盖）**：
1. **`TurnStore` 新增默认方法**：
   ```java
   default Optional<TurnWakeupChannel> wakeupChannel() {
       return Optional.empty();
   }
   ```
   - `DurableInfrastructure` 保持原 3 字段 record（`runtime`, `turnStore`, `toolExecutionJournal`）**100% 兼容**。
   - `DurableTurnRuntime` 解析通道顺序：`builder.wakeupChannel`（显式优先） → `turnStore.wakeupChannel().orElse(TurnWakeupChannel.noop())`。
   - **所有权规则**：若 `wakeupChannel` 来自 `builder.wakeupChannel(...)` 或 `turnStore.wakeupChannel()`，由其创建者（如 `JdbcCluster`、`RedisClusterOverlay` 或 Spring 容器）负责 `close()`；`DurableTurnRuntime.close()` 只关闭自己创建的订阅句柄（`AutoCloseable`），绝不越权关闭外部共享通道。
2. **发布点（全部在 DB 提交成功之后、best-effort try/catch 吞异常记 debug 日志，绝不影响主事务）**：
   - `publishWorkAvailable()`：在 `submit()`、`cancelTurn()`（已启动转 `CANCEL_CLEANUP_PENDING` 时）、`resumeApproval()`、`reconcileUnknownEffect()`（`turnResumed == true` 时）、`yieldForShutdown()`（无延迟或让出重新入队时）、`reclaimStaleOnce()`（有回收记录时）之后调用。
   - `publishTurnTerminal(turnId)`：在 `markTerminal()`、`quarantineSessionAndFailTurn()`、直接取消未启动 Turn 提交终态之后调用。
3. **订阅点**：
   - `DurableTurnRuntime.start()` 注册 `workWakeupSubscription = wakeupChannel.subscribeWorkAvailable(this::signalWorkAvailable)`，在 `close()` 中取消订阅。
   - `DurableTurnRuntime.awaitCompletion(...)` 在显式 `try { ... } finally { ... }` 块内订阅按 `turnId` 独立的 `TurnWaiter`（`wakeupChannel.subscribeTurnTerminal(turnId, waiter::signal)`，由 `signalTurnTerminal(turnId)` 精准唤醒）并隔离取消订阅异常，终态跨 Pod 毫秒级唤醒。
   - **API-only 节点（`workerEnabled == false`）**：不启动 `pollLoop`，不订阅 `subscribeWorkAvailable`，但在 `submit()` / `resumeApproval()` / `reconcileUnknownEffect()` / `cancelTurn()` 时**依然发布 `publishWorkAvailable()`**，让远端 Worker Pod 立刻醒来领任务！

### 2.2 `DurableTurnRuntime.pollLoop()` 空载指数退避

在 `DurableTurnRuntime` 中引入有界空载指数退避：

- **常量与配置**：
  - 既有 `DEFAULT_POLL_INTERVAL = Duration.ofMillis(100)` 不变。
  - 新增 `DEFAULT_MAX_POLL_INTERVAL = Duration.ofSeconds(1)`，以及 `Builder.maxPollInterval(Duration)`。
  - **向下兼容测试保护规则**：若调用方未显式设置 `maxPollInterval`：
    - 当 `pollInterval` 未显式设置（使用默认 `100ms`）或 `>= 100ms` 时，`effectiveMaxPollInterval = max(pollInterval, DEFAULT_MAX_POLL_INTERVAL)`（默认 `1s`）；
    - 当调用方显式设置了极短的 `pollInterval < 100ms`（典型如单测 `.pollInterval(Duration.ofMillis(10))`）且未设置 `maxPollInterval` 时，`effectiveMaxPollInterval = pollInterval`（保持单测毫秒级确定性行为，零回归！）。
  - 若显式设置 `maxPollInterval < pollInterval`，在 `build()` 抛 `IllegalArgumentException`。
- **退避状态机（仅 `pollLoop` 单线程读写 + `volatile boolean resetBackoff`）**：
  - 初始 `currentWaitNanos = pollInterval.toNanos()`。
  - 每次 `claimNextRunnable` 返回空或遇到瞬时竞争/异常：
    - 等待 `awaitPollInterval(currentWaitNanos)`（在 `lifecycleLock` + `workAvailable.awaitNanos(waitNanos)` 上等待）；
    - 如果是被 `signalWorkAvailable()` 唤醒（`resetBackoff` 置 `true`），立刻重置 `currentWaitNanos = pollInterval.toNanos()`；
    - 如果是自然超时醒来，则翻倍：`currentWaitNanos = Math.min(maxPollInterval.toNanos(), currentWaitNanos * 2)`（`100ms → 200ms → 400ms → 800ms → 1000ms`）。
  - 每次成功领到 Turn、或任一在途 Worker 结束/重排带短退避重试时，重置 `currentWaitNanos = pollInterval.toNanos()` 并唤醒 `workAvailable`。
- **收益**：空载多 Pod 场景下，**无需任何配置改动，空载轮询 tick 立降 10x**（50 Pod 从 500 ticks/s → 50 ticks/s；默认 DB 时钟模式 `clock == null` 下 `JdbcTurnStore.claimNextRunnable` 每次空轮询 tick 约 3 SQL = 1 条时钟 + 2 条候选查询，即 **≈ 1,500 SQL/s → ≈ 150 SQL/s**）；若配合 PG `LISTEN/NOTIFY` 或 RFC-031 Redis 并设 `maxPollInterval = 5s`，50 Pod 空载降至 **10 ticks/s**（≈ **30 SQL/s**），同时提交到执行的跨 Pod 延迟改为低延迟推送唤醒。

### 2.3 `DurableTurnRuntime.awaitCompletion()` 渐进退避与唤醒

修改 [DurableTurnRuntime.java:492-518](../../core/openhusky-core/src/main/java/dev/openhusky/core/durable/DurableTurnRuntime.java#L492-L518)：
- 订阅按 `turnId` 独立的 `TurnWaiter`：`wakeupChannel.subscribeTurnTerminal(turnId, waiter::signal)`（显式 `try { ... } finally { ... }` 隔离 `close()` 异常，确保退出必取消且绝不覆盖返回值或 `AWAIT_*` 异常）。
- 轮询兜底间隔改为渐进退避：`50ms → 100ms → 200ms → 500ms`（封顶 `500ms`，始终受 `remainingNanos` 裁剪）；同 Pod 状态变化或收到跨 Pod 终态通知时立刻唤醒查一次 `requireSameTurn(initial)`。
- 严格保留既有 `executionIncarnation` 校验与 `AWAIT_TIMEOUT` / `AWAIT_INTERRUPTED` / `TURN_NOT_FOUND` 异常契约。

### 2.4 `ScheduleDispatcher` 基于 `nextDueAt()` 的动态睡眠（与单 Leader 取舍分析）

#### 设计方案
修改 [ScheduleDispatcher.java](../../core/openhusky-core/src/main/java/dev/openhusky/core/schedule/ScheduleDispatcher.java)：
- 新增 `DEFAULT_MAX_POLL_INTERVAL = Duration.ofSeconds(5)` 与 `Builder.maxPollInterval(Duration)`（同样遵守：若调用方显式传了 `< 100ms` 的测试 `pollInterval` 且未传 `maxPollInterval`，则 `effectiveMax = pollInterval`，保护现有高频快测）。
- 将固定周期 `pollerExecutor.scheduleWithFixedDelay(this::safePollTick, periodMs, periodMs, ...)` 升级为基于 `ReentrantLock` + `Condition` 的动态睡眠循环（由 `HuskyExecutors.startThread("openhusky-schedule-poller-" + runtime.instanceId(), this::pollLoop)` 驱动，遵循 JDK 17+ 与虚拟线程规范）：
  1. 执行 `int claimed = pollOnce()`。
  2. 若 `claimed >= batchLimit`（仍有积压到期任务），立刻进入下一轮（不睡眠）。
  3. 否则调用 `Optional<Instant> nextDue = scheduleStore.nextDueAt()` 计算睡眠时长：
     - 若 `nextDue.isEmpty()`：睡 `effectiveMaxPollInterval`（默认 `5s`）；
     - 若 `nextDue.isPresent()`：`delay = Duration.between(now, nextDue.get())`，裁剪到 `[pollInterval, effectiveMaxPollInterval]` 区间内（若 `delay <= 0` 则短等 `pollInterval` 防空转）。
  4. **本机新建调度即时打断睡眠**：在 `createOneShot`、`scheduleInterval`、`scheduleCron` 成功写入 `scheduleStore` 后，调用 `signalPoller()` 立刻唤醒循环重新计算 `nextDueAt()`，保证本机创建的短延迟定时器零额外延迟。
  5. **防跨 Pod 时钟漂移与新调度盲区**：睡眠上限受 `effectiveMaxPollInterval`（默认 `5s`）封顶，因此即使另一个 Pod 插入了一个 3 秒后到期的新任务，最迟 `maxPollInterval` 内（且创建 Pod 自己也会立即触发）即可被发现。

#### 为什么本 RFC 不引入数据库 Leader Election 选主表？（`AGENTS.md §5` 权衡）
- 动态睡眠（`maxPollInterval = 5s`）上线后，**50 个 Pod 全开调度器的空载查询总和仅 `50 / 5 = 10` ticks/s**（默认 DB 时钟模式 `clock == null` 下每次空轮询 tick 约 `nextDueAt` + 1 条时钟 + `claimDue` ≈ **3 SQL/tick**，合计约 **30 SQL/s**，相比优化前 50 Pod 的 **250–750 SQL/s** 显著下降，且走 `idx_openhusky_schedules_due (status, next_run_at)` 索引，微秒级）。
- 引入数据库 Leader Election 需要新增表/行锁租约、Leader 续期心跳、故障切换窗口与测试矩阵（还要破环零 DDL 目标），收益微乎其微。
- 超大规模集群（200+ Pod）本就只需在专用 Worker Pod 上开启 `openhusky.wakeup.enabled=true`，或按 RFC-019 §1 桥接外部调度器（XXL-Job / RocketMQ 延迟消息）。**不做单 Leader 选主，保持零 DDL 与极简状态机。**

---

## 3. 纯 JDBC 轮询与流式热路径降压（`cluster/openhusky-cluster-jdbc` + `protocols/openhusky-agui`）

### 3.1 `JdbcEventStreamPoller` 分块批量 `IN (...)` 轮询

#### 现状瓶颈
[JdbcEventStreamPoller.java:318-328](../../cluster/openhusky-cluster-jdbc/src/main/java/dev/openhusky/cluster/jdbc/agui/JdbcEventStreamPoller.java#L318-L328) 的 `pollSubscribedRunsSafe()` 对每个订阅的 `runId` 逐一调用 `pollSingleRun(runId)`。在 200 并发流式 SSE 下，每 50ms 触发 200~400 次独立 JDBC 往返。

#### 两阶段分块批查设计（100% 兼容 PostgreSQL / MySQL 8+ / H2 2.3）
在 `JdbcEventStreamLog` 中新增包级批查方法，由 `JdbcEventStreamPoller` 按 `CHUNK_SIZE = 100` 分块调用：

1. **阶段 1：单条元数据批量探测（每 100 个 `runId` 仅 1 条 SQL）**
   ```sql
   SELECT run_id, thread_id, incarnation, last_seq, trimmed_through_seq, is_terminal, updated_at
   FROM <prefix>run_streams
   WHERE run_id IN (?, ?, ...)
   ```
   对每个返回的 `runId`：
   - 过滤已过期流（`isExpired(meta, now)`）；
   - 构造 `StreamIdentity(meta.threadId(), meta.incarnation())`；
   - 计算本 Pod 对该 identity 的最小已投递位点 `minSeq = minSeqForIdentity(subs, identity)`；
   - **零开销快路径跳过**：
     - 若 `minSeq == Long.MAX_VALUE` 或 `meta.lastSeq() <= minSeq`：说明该 `runId` 无新事件（含**同 Pod 本地写入已由 `deliverToLocalSubscribers` 直推追平的情况**！），**跳过阶段 2**；仅当 `meta.terminal()` 时进入 `tryNotifyTerminalOrDefer(...)`。
     - 否则记为「脏流」`DirtyRun(runId, identity, afterSeq = minSeq, meta)`，进入阶段 2。

2. **阶段 2：仅对脏流执行分块批量事件拉取（每批最多 `EVENT_CHUNK_SIZE = 32` 个脏流，`BATCH_LIMIT = 500` 行）**
   ```sql
   SELECT e.run_id, e.seq_id, e.event_type, e.payload_json,
          s.thread_id, s.incarnation, s.trimmed_through_seq, s.last_seq, s.is_terminal
   FROM <prefix>run_events e
   JOIN <prefix>run_streams s ON s.run_id = e.run_id
   WHERE e.seq_id > s.trimmed_through_seq
     AND e.seq_id <= s.last_seq
     AND (
       (e.run_id = ? AND e.seq_id > ?)
       OR (e.run_id = ? AND e.seq_id > ?)
       ...
     )
   ORDER BY e.run_id ASC, e.seq_id ASC
   LIMIT ?
   ```
   *(分页通过 `dialect.appendLimitOffset(sql, false)` 生成，保证全方言兼容；`(e.run_id = ? AND e.seq_id > ?)` 直接命中主键 `(run_id, seq_id)` 范围扫描。)*

3. **截断与身份漂移安全不变量**：
   - 按行校验 `s.thread_id` / `s.incarnation` 与 `DirtyRun.identity` 一致；若某 `runId` 在阶段 1 与阶段 2 之间发生复用/identity 变化，丢弃该 `runId` 本批结果并调用 `requestPoll(runId)` 回退到精确单流 `pollSingleRun(runId)` 重试。
   - 按 `runId` 分组依次调用 `sub.deliverFromPoller(runId, se, trimmedThrough)`；保留原有 `hasGap → requestPoll(runId)` 补帧逻辑。
   - **防截断饥饿**：如果本批总行数 `totalRows == BATCH_LIMIT`，对本次批量中**最后一个出现的 `runId`** 以及排序在其后未读到的脏流，触发 `requestPoll(runId)` 立即续拉（不提前发 terminal 通知），直到完全追平。
   - 单流紧急补帧 `requestPoll(runId)` 继续复用单流 `pollSingleRun(runId)`，低延迟且零改动既有测试契约。

4. **量化收益**：
   - 200 并发流中若 150 个已追平、50 个正在吐字：旧方案每 50ms 发 **250+ 条 SQL**；新方案阶段 1 仅 **2 条 SQL** + 阶段 2 仅 **2 条 SQL** = **4 条 SQL（降低 60x+）**！

### 3.2 `DurableAgUiStreamBridge` 写端 Delta 微批合并（为什么不放在 `JdbcEventStreamLog` 内部做异步缓冲）

#### 关键设计权衡分析
`EventStreamLog.append(...)` 与 `appendFenced(...)` 的既有契约是**同步返回权威持久化后的 `long seq_id`**，且失锁/过期写入必须同步抛出 `StaleStreamWriteException`：
- 若在 `JdbcEventStreamLog` 内部做异步缓冲并先返回一个「投机 `seq_id`」，一旦 30ms 后真正刷库时发生 `StaleStreamWriteException` 或 DB 瞬断，调用方早已把虚假 `seq_id` 推出去，破坏 `Last-Event-ID` 精确单调与 fencing 语义。
- 反观高频写入来源：90%+ 的事件帧是同一 `messageId` 下连续产生的 **`AgUiEvent.TextMessageContent(messageId, delta)`** 和 **`AgUiEvent.ReasoningMessageContent(messageId, delta)`**（每秒 30–100 次）。

因此，**最干净、零竞态的第一性原理方案是在 `DurableAgUiStreamBridge` 内做 per-attempt 写端 Delta 合并（Delta Coalescing）**：

- **合并规则**（仅作用于连续同类型、同 `messageId` 的 `TextMessageContent` 或 `ReasoningMessageContent`）：
  - 新增配置项 `deltaCoalesceWindow`（`DurableAgUiStreamBridge` 重载工厂方法与配置对象，默认 **`Duration.ofMillis(30)`**；传 `Duration.ZERO` 完全禁用，保持逐帧直写）。
  - 合并上限保护：`maxCoalescedChars = 2048`、`maxCoalescedFrames = 16`。
  - 收到 delta 事件时：
    - 若当前缓冲区为空，暂存 `(eventType, messageId, StringBuilder delta, firstTimestamp, openSpans)` 并记录 `firstBufferedAtNanos`；调度一个一次性定时 flush（或在 `deltaCoalesceWindow` 到期后由虚拟线程触发 `flushPendingDelta()`，在 `ActiveAttemptStream` 的 `ReentrantLock` 下与流事件串行化）。
    - 若缓冲区已有同类型同 `messageId` 的 delta，直接 `StringBuilder.append(delta)`；若达到 `maxCoalescedChars` / `maxCoalescedFrames` 或 `System.nanoTime() - firstBufferedAtNanos >= windowNanos`，**立刻同步刷写**。
  - **强制立即同步刷写点（0ms 延迟，先 flush 缓冲的 delta 再写当前事件）**：
    1. 任何非 delta 事件（`RUN_STARTED`、`STEP_*`、`TEXT_MESSAGE_START/END`、`REASONING_MESSAGE_START/END`、`TOOL_CALL_*`、`STATE_*`、`CUSTOM`、`RUN_FINISHED`、`RUN_ERROR`）；
    2. `messageId` 或 `delta` 类型切换（如从 `ReasoningMessageContent` 切到 `TextMessageContent`）；
    3. `DurableTurnObserver.onBeforeTurnOutcomeCommit`（提交前 flush 屏障，在 `TurnStore` 提交任何终态或挂起状态之前同步刷写缓冲或持久化 `streamIncomplete = true`）、`onTurnAttemptEnded`、暂停/让出/取消/失败、`markTerminalFenced`、`close()`。
- **锁与 Fencing 安全性、缓冲与刷写失败语义**：
  - `ActiveAttemptStream` 使用 `ReentrantLock` 串行化状态变更与 flush；缓冲期间仅检查 `fencedOut`（**0 次 `getTurn()` DB 读取**），仅在真正刷写时执行 1 次 `isCurrentTurn()` 校验（`Duration.ZERO` 模式下每帧最多 1 次 `getTurn()`，与 RFC-030 之前一致）。
  - **有序缓冲队列、有界容量保护与写前瞬态失败退避**：每个 `ActiveAttemptStream` 维护有序 FIFO `pendingFrames`（`ArrayDeque<AgUiEvent>`）与队尾可合并的 `trailingDelta`（`PendingDelta`），并仅在写前失败退避期间（`consecutivePreWriteFailures > 0`）启用硬容量上限 **`DEFAULT_MAX_PENDING_FRAMES = 64` 帧**与 **`DEFAULT_MAX_PENDING_CHARS = 32 KiB`**（超过上限时触发 `markStreamCorruptedLocked()`，避免持续 DB 故障下缓冲无限增长；健康大帧无论 `TextDelta`、`ThinkingDelta`、`ToolCallArgs` 或 `Duration.ZERO` 均正常排空、绝不误判溢出）。每次 `onTurnEvent(...)` 先将**全部**映射事件（含可选 `StateSnapshot`）入队，再从队头执行「peek → `isCurrentTurn()` → `appendFenced()` → pop」。若 `isCurrentTurn()` 抛瞬态 `RuntimeException`（含跨事件类型切换如 Thinking → Text、Text → ToolCall 或终态回调刷写），**不丢弃任何已入队帧或 `trailingDelta`**，并启动指数退避（**`50ms–1s`**，按 `max(deltaCoalesceWindow, 50ms) << min(5, failures - 1)` 封顶 `1s`），退避窗口内不因每个新 token 重复打 `getTurn()`，而是在退避定时到期、后续事件过窗口或终态 `flushAllPendingLocked()` 时完整有序刷写，**零数据丢失、零 span 错序、零重复**。
  - **确定性失锁/过期**（`isCurrentTurn()` 返回 `false` 或 `appendFenced` 抛 `StaleStreamWriteException`）：置 `attempt.fencedOut = true`、丢弃缓冲，并通知 `durableTurnRuntime.notifyStaleWriterRejected(turnId)`。
  - **含糊写入失败与跨 Attempt/跨 Pod 逻辑完整性持久化**（`appendFenced` 抛其他 `RuntimeException`，提交结果未知，或持续写前故障下缓冲溢出）：**不重试**（避免重复文本），调用 `markStreamCorruptedLocked()` 置 `attempt.streamCorrupted = true`、`attempt.fencedOut = true`、更新 `spans = spans.withStreamIncomplete()`、丢弃缓冲，并先从 `eventStreamLog.loadOpenSpans(turnId)` 读取权威已提交 span 再经 incarnation 感知的 `updateOpenSpans(turnId, generation, incarnation, merged)` 持久化 `OpenSpansSnapshot.streamIncomplete = true`（既不漏关已提交的开放 span，也不重复关闭已闭合 span；失败时在后续 `onTurnEvent`、`onBeforeTurnOutcomeCommit`、`pauseAttemptWithoutTerminal`、`onTurnAttemptEnded` 与 `close()` 撤销写代前节流重试）。新 Attempt（如审批挂起恢复后的 Attempt 2）继承 `streamIncomplete = true` 并在每次 `afterFrame(...)` 写入时保持该标记不被清空。
  - **幂等 `STREAM_INCOMPLETE` 终态收口**：在 `finishTerminalStream` 中按 `streamCorrupted || claim.openSpans().streamIncomplete() || lastWasIncompleteCustom` 判定流已损坏——即便由远端 API Pod 抢先收口也不再伪造 `RUN_FINISHED(success)`，而是接管写代并补齐开放 span 后依次发射 `Custom("openhusky:stream_incomplete", {turnId, reason: "STREAM_WRITE_FAILED", resyncFromSession: true, turnStatus})` 与 `RunError(code = "STREAM_INCOMPLETE", metadata = {resyncFromSession: true, turnStatus})`，再调用 `markTerminalFenced`；若重试收口时观察到末帧已是 `Custom("openhusky:stream_incomplete")`，则仅补写缺失的 `RunError("STREAM_INCOMPLETE")` 并 `markTerminalFenced`；若末帧已是 `RunFinished` 或 `RunError("STREAM_INCOMPLETE")`，直接跳过写帧并执行 `markTerminalFenced`，绝不追加重复 `CUSTOM` 或矛盾的 `RUN_FINISHED(success)`。
  - **物理边界**：若事件流数据库从含糊写入失败起**全程 100% 不可达**直到另一台未持有本地内存态的 Pod 完成终态化（即 Worker 连 `updateOpenSpans` 都无法在终态收口前成功落库），则跨 Pod 视角在物理上无法观测到内存中的损坏标志；其余一旦 DB 恢复且 Worker 仍在运行/暂停/结束前的场景均通过 `open_spans_json.streamIncomplete` 闭环保障。
  - `close()` 对每个活跃 attempt 调用 `onTurnAttemptEnded`。若关闭时写前校验抛出异常、缓冲仍未刷出，先尝试持久化 `streamIncomplete = true`，再在 `finally` 中撤销写入权限。单个 attempt 清理失败不影响其余 attempt 和执行器的清理。关闭前应先排空 Worker，避免解除监听后仍有新事件产生。
  - 真正调用 `eventStreamLog.appendFenced(...)` 时，依然拿到真实 DB 分配的 `seq_id`。
  - **进程崩溃边界**：最坏情况（进程在 30ms 窗口内 `kill -9`）仅丢失尚未提交到 `EventStreamLog` 的最后 ≤30ms 临时流文本——而完整 `AssistantMessage` 本身尚未完成或将在恢复重试后由下一 attempt 重新生成并经 `open_spans_json` 闭环，**绝对不会丢失任何已提交的 Session 事实或破坏流结构闭合**。
- **量化收益（取决于模型吐字速率与默认 30ms 窗口）**：
  - 低速（~30 chunks/s）：≈ **1x**（每 ~33ms 一块，窗口内基本无堆积）；
  - 中速（~100 chunks/s）：≈ **3–4x**；
  - 高速（~200–300 chunks/s）：≈ **6–10x**（单次高频长回复 DB 写事务、`openhusky_run_events` 行数与 JSON 编解码同步下降，30ms / 33 FPS 刷新率对前端打字机观感无损）。

### 3.3 PostgreSQL `LISTEN/NOTIFY` 统一降频与复用（`JdbcNudgeDispatcher` + `JdbcCluster`）

#### 1. `JdbcNudgeDispatcher` 健康态自动降频
修改 [JdbcNudgeDispatcher.java](../../cluster/openhusky-cluster-jdbc/src/main/java/dev/openhusky/cluster/jdbc/JdbcNudgeDispatcher.java)：
- 新增 `pgFallbackPollInterval`（默认 `Duration.ofSeconds(3)`，通过 `JdbcRunControlPlane.Builder.pgFallbackPollInterval(Duration)` 和 `JdbcCluster.Builder.pgFallbackPollInterval(Duration)` 配置）。
- 维护 `private volatile boolean pgListenHealthy = false;`：
  - 在 `runPgListenLoop()` 成功执行 `LISTEN <channel>` 后置 `pgListenHealthy = true`；
  - 在任何异常、连接断开、重连或 `close()` 时立即置 `pgListenHealthy = false`。
- 将 `poller` 改为可控间隔循环（或每次 tick 检查 `pgListenHealthy` 并决定下次等待 `pgFallbackPollInterval` 还是 `pollInterval`，在健康态骤降为 `false` 时立即唤醒一次补偿轮询）：
  - **PG `LISTEN` 正常时**：控制面兜底轮询自动从 **200ms 降频到 3s**（QPS 降 15x），指令送达由 `NOTIFY` 毫秒级驱动；
  - **PG `LISTEN` 断线重连期间**：秒级自动退回 **200ms** 轮询兜底，零消息丢失；
  - **MySQL / H2**：`pgListenHealthy` 恒为 `false`，保持原 `pollInterval` 行为不变。

#### 2. 单条 PG `LISTEN` 连接多路复用为 `TurnWakeupChannel`
- **零新增常驻连接**：复用 `JdbcNudgeDispatcher` 既有的 `pgNotifyChannel` 与 `pgListenConnectionSupplier`，通过轻量 payload 前缀协议多路复用（100% 向后兼容旧版裸 `<sessionId>` payload）：
  - `"__oh:turn:work"` → 触发所有注册在 `JdbcNudgeDispatcher` 上的 Durable work listener；
  - `"__oh:turn:term:<turnId>"` → 触发对应 `turnId` 的 terminal listener；
  - 其他任意非空字符串（不含 `"__oh:"` 前缀）→ 原逻辑 `fireNudges(sessionId)`。
- **注意**：`JdbcNudgeDispatcher` 需要允许在没有 `nudgeListeners`（尚无活跃控制面会话）但有 `workWakeupListeners` / `terminalWakeupListeners` 时，也启动 `pgListenerThread`（**无需启动控制面 DB 轮询器**，控制面轮询仅在 `nudgeListeners` 非空时才查 `openhusky_control_commands`！）。
- **`JdbcPgTurnWakeupChannel`（包内 `final` 类）**：
  - 实现 `TurnWakeupChannel`：
    - `publishWorkAvailable()`：在 `!closed && pgNotifyChannel != null && dialect.supportsPgNotify()` 时，执行一次 best-effort `SELECT pg_notify(?, '__oh:turn:work')`（可做简单 5ms 写端合并节流防高并发 submit 风暴），异常仅记 debug 日志；
    - `publishTurnTerminal(turnId)`：执行 best-effort `SELECT pg_notify(?, '__oh:turn:term:' || ?)`（长度受 PostgreSQL 8000 字节 NOTIFY 上限保护，而 `turnId <= 96` 字节天然安全）；
    - `subscribeWorkAvailable` / `subscribeTurnTerminal`：直接委托给 `JdbcNudgeDispatcher`。
- **`JdbcCluster` 自动接线**：
  - 当 `JdbcCluster` 配置了 `pgNotifyChannel`（且 `dialect.supportsPgNotify()`）时，`JdbcCluster` 惰性创建共享的 `JdbcNudgeDispatcher` / `JdbcPgTurnWakeupChannel`，并将其自动注入 `JdbcTurnStore`（通过 `JdbcTurnStore.Builder.wakeupChannel(...)`）与 `JdbcRunControlPlane`！
  - 用户调用 `cluster.durableInfrastructure()` + `DurableTurnRuntime.builder(runtime)` 时，**零额外接线**即自动获得 PG `LISTEN/NOTIFY` 跨 Pod 唤醒；同时 `JdbcCluster` 提供 `cluster.turnWakeupChannel()` 供显式获取。

---

## 4. 本机全功能开发体验（H2 文件模式 + `JdbcCluster`）

为了消除“新手误用 SQLite 跑 Durable”或“想测跨重启恢复必须先装 PostgreSQL”的上手阻力（不给 `openhusky-cluster-jdbc` 添加 H2 编译依赖，保持 `com.h2database:h2` 为 `test` scope）：

1. **推荐本机开发配方（已写入 [cluster/openhusky-cluster-jdbc/README.md](../../cluster/openhusky-cluster-jdbc/README.md)）**：
   - 使用纯 Java 的 `com.h2database:h2` + `jdbc:h2:file:./data/openhusky;AUTO_SERVER=TRUE` + `JdbcCluster.builder(ds).schemaAutoInit(true).build()` + `InMemoryEventStreamLog`（单机零跨 Pod 事件轮询）。
   - 100% 覆盖 Direct、Durable（审批挂起、崩溃恢复、未知副作用对账）、Cron/Timer 调度、异步子 Agent、Artifact、Memory，且 `kill -9` 重启后从 `.mv.db` 真实恢复；上生产切 PG/MySQL 业务代码零改动。
2. **跨重启恢复自动化验证**：
   - 由 `JdbcNudgeAndWakeupOptimizationTest#h2FileModePersistsSuspendedTurnAcrossClusterRestartAndResumesToCompletion` 直接验证两阶段独立 `DataSource` / `JdbcCluster` / `AgentRuntime` / `DurableTurnRuntime` 重启后从 `.mv.db` 恢复 `SUSPENDED_WAITING_APPROVAL` 并完成审批续跑。

---

## 5. Spring Boot Starter 装配与 RFC-031 对接契约

### 5.1 新增配置属性（全部向后兼容默认值）

在 `OpenHuskyProperties` 中增量添加：

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `openhusky.durable.max-poll-interval` | `Duration` | `1s` | Worker 空载指数退避上限（`>= poll-interval`） |
| `openhusky.wakeup.schedule-max-poll-interval` | `Duration` | `5s` | `ScheduleDispatcher` 动态睡眠最大兜底上限 |
| `openhusky.cluster.pg-notify-channel` | `String` | `null`（关闭） | 开启后在 PostgreSQL 上启用统一的 `LISTEN/NOTIFY`（同时驱动控制面与 Durable 唤醒） |
| `openhusky.cluster.pg-fallback-poll-interval` | `Duration` | `3s` | PG `LISTEN` 健康态下的控制面兜底轮询间隔 |
| `openhusky.agui.durable-delta-coalesce-window` | `Duration` | `30ms` | `DurableAgUiStreamBridge` 写端文本/推理 delta 合并窗口（`0ms` 禁用） |

### 5.2 自动装配与 RFC-031 无缝插槽

- `OpenHuskyClusterAutoConfiguration`：
  - 当 `openhusky.cluster.mode=jdbc` 且配置了 `pg-notify-channel` 时，在 PostgreSQL `DataSource` 上自动把 `pgNotifyChannel`、`pgFallbackPollInterval` 和 `dataSource::getConnection` 接入 `JdbcRunControlPlane` 与 `JdbcTurnStore`（暴露 `TurnWakeupChannel` Bean，`@ConditionalOnMissingBean(TurnWakeupChannel.class)`）。
- `OpenHuskyDurableAutoConfiguration`：
  - 注入 `ObjectProvider<TurnWakeupChannel>`（经 `SpringBeanResolution.resolveOptionalUnique` 校验唯一性），若存在则调用 `builder.wakeupChannel(channel)`，并绑定 `maxPollInterval`；
  - `AgUiDurableStreamBridgeConfiguration` 传递 `properties.getAgui().getDurableDeltaCoalesceWindow()`。
- **RFC-031（`openhusky-cluster-redis`）零修改接入验证**：
  - 未来引入 `openhusky-cluster-redis` 后，只需提供 `RedisEventStreamLog`（替换 `EventStreamLog`）、`RedisAcceleratedRunControlPlane`（替换 `RunControlPlane`）、`RedisTurnWakeupChannel`（替换 `TurnWakeupChannel`）与 `RedisTenantQuotaPolicy`（替换 `QuotaPolicy`），并打包在 `RedisClusterOverlay` 门面中——**`openhusky-core` 与 `OpenHuskyDurableAutoConfiguration` 无需任何修改**。

---

## 6. 故障模式、边界条件与不变量

| 故障 / 边界场景 | 预期行为与保障 |
|---|---|
| **PG `LISTEN` 连接默认装配与事务安全** | `JdbcCluster` / `JdbcRunControlPlane` 在未显式传入 `pgListenConnectionSupplier` 且为 PostgreSQL 方言时，默认回退至 `dataSource.getConnection()`（占用 1 条池连接；PgBouncer 事务池部署应显式传入会话级直连）；`runPgListenLoop` 在执行双引号标识符 `LISTEN "<channel>"` 前强制 `setAutoCommit(true)`；`JdbcPgTurnWakeupChannel.emitNotify` 在 `autoCommit=false` 时显式 `commit()`，确保大小写敏感通道名与非自动提交连接均可正常送达。 |
| **PG `NOTIFY` 丢失或连接闪断** | `pgListenHealthy` 置 `false`，`JdbcNudgeDispatcher` 立刻退回 `200ms` 轮询；`DurableTurnRuntime` 最迟在 `maxPollInterval`（默认 `1s`）内通过 DB `claimNextRunnable` 领走任务；`awaitCompletion` 按 `turnId` 独立等待，最迟 `500ms` 查库感知终态，且 `termSub.close()` 异常隔离绝不覆盖返回值或 `AWAIT_*` 异常。**绝不丢任务、绝不死等。** |
| **PG `LISTEN` 仅用于 Durable（无活跃控制面 session）** | `pgListenerThread` 正常启动监听 `__oh:turn:*`，但控制面 DB 轮询器仅在 `nudgeListeners` 非空时才查 `openhusky_control_commands`，避免额外无效查表。 |
| **Delta 合并缓冲写前失败 / 缓冲溢出 / Fencing 失锁 / 含糊写失败** | 写前 `isCurrentTurn()` 瞬态失败保留 `pending` 并按 `50ms–1s` 指数退避重试（退避期不重复查 `getTurn()`）；缓冲仅在写前失败退避期间（`consecutivePreWriteFailures > 0`）超过 `64` 帧或 `32 KiB` 时触发 `streamCorrupted` 防 OOM，健康大帧不受限制；Worker 在 `TurnStore` 提交终态/挂起前触发 `onBeforeTurnOutcomeCommit` 屏障同步刷写缓冲（失败则立即持久化 `streamIncomplete = true`）；确定性失锁或 `StaleStreamWriteException` 置 `fencedOut = true`、丢弃缓冲并通知 `notifyStaleWriterRejected`；含糊写失败不重试，先合并 `loadOpenSpans(turnId)` 权威已提交 span 再持久化 `OpenSpansSnapshot.streamIncomplete = true`（跨 Attempt/跨 Pod 生效），终态收口幂等发射 `openhusky:stream_incomplete` + `RunError("STREAM_INCOMPLETE")`（末帧已是 `openhusky:stream_incomplete` 时仅补写 `RunError`，末帧已是 `STREAM_INCOMPLETE` 时直接 `markTerminalFenced`，不追加重复 `CUSTOM` 或矛盾 `RUN_FINISHED`）。仅当事件流 DB 从失败起全程 100% 不可达直至他 Pod 抢先收口时受限于物理边界无法跨 Pod 传播内存损坏位。`onTurnAttemptEnded` / `close()` 在外层 `finally` 中保证持久化重试、`revokeWriter` 与执行器清理。 |
| **Delta 合并缓冲期间进程 `kill -9`** | 仅可能丢弃最后 ≤30ms 未落库流式片段；`SessionStore` 事实与 `open_spans_json` 完整无损，新 Worker 接管后先补齐开放 span 再继续执行。 |
| **批量拉取 `JdbcEventStreamPoller` 命中 `LIMIT 500` 截断** | 对本批最后一个 `runId` 及后续未读到的脏流触发 `requestPoll(runId)` 立即续拉，且在未追平前绝不提前触发 `terminal` 回调。 |
| **批量拉取期间某 `runId` 发生复用 / `incarnation` 变化** | 阶段 2 行级校验 `thread_id` 与 `incarnation` 不匹配时丢弃该 `runId` 本批结果并调度 `requestPoll(runId)` 走单流精确重同步。 |
| **外部/跨 Pod 插入更早的定时任务** | `ScheduleDispatcher` 睡眠受 `maxPollInterval`（默认 `5s`）封顶，最迟 5s 发现；本机插入立即 `signalPoller()` 零延迟唤醒。 |
| **测试中短周期配置（如 `pollInterval = 10ms`）** | 未显式配置 `maxPollInterval` 且显式 `pollInterval < 100ms` 时，自动关闭放大退避（`effectiveMax = pollInterval`），确保所有既有单测与新故障注入测试毫秒级快速通过。 |
| **高并发 `submit` 触发 `pg_notify` 风暴** | `JdbcPgTurnWakeupChannel.publishWorkAvailable()` 使用轻量时间戳 CAS 节流（例如 10ms 内合并为一次 `pg_notify('__oh:turn:work')`），既保毫秒级唤醒又避免每笔提交都发冗余广播。 |

---

## 7. 明确不做（Non-Goals）

1. **不做选主 Master 轮询再分发 Worker**：避免引入选主脑裂、Worker 注册发现与 RPC 分发复杂度。
2. **不做数据库 `ScheduleDispatcher` 单 Leader 选主表**：`nextDueAt()` 动态睡眠（`maxPollInterval=5s`）已将 50 Pod 扫表压到 10 ticks/s（默认 DB 时钟下约 **30 SQL/s**，与 §2.4 一致）且零 DDL。
3. **不在 `JdbcEventStreamLog` 内做异步投机 `seq_id` 缓冲**：保持 `EventStreamLog` 同步 `long seq` 与精确 `StaleStreamWriteException` 契约不变，写端降压通过 `DurableAgUiStreamBridge` Delta 合并实现。
4. **不引入 Redis / MQ / H2 编译期依赖**：Redis 混合集群套餐留待 RFC-031（`cluster/openhusky-cluster-redis`），H2 保持 `test` 依赖并在文档/示例中提供本机开发最佳实践。

---

## 8. 验证与测试计划（100% 离线纯 JDK，JDK 17 & 21）

| 测试类别 | 覆盖用例与断言要点 |
|---|---|
| **`core/openhusky-core` 单测** | 1. `DurableTurnRuntimeWakeupAndBackoffTest`：验证空载退避递增至 `maxPollInterval`、收到 `TurnWakeupChannel.publishWorkAvailable` 或本机 `submit` 后立刻重置回 `pollInterval` 并毫秒级领取；验证 `workerEnabled=false` 节点仍发布唤醒信号；验证 `awaitCompletion` 渐进退避与 `publishTurnTerminal` 即时跨 Pod 唤醒；验证短 `pollInterval(<100ms)` 单测兼容规则。<br>2. `ScheduleDispatcherDynamicSleepTest`：验证空表时按 `maxPollInterval` 睡眠、有远期任务时按 `nextDueAt` 裁剪睡眠、本机插入近距任务立即唤醒触发、取消/关闭不泄漏线程。 |
| **`protocols/openhusky-agui` 单测** | `DurableAgUiDeltaCoalescingTest`：验证连续同 `messageId` 的 `TextMessageContent` / `ReasoningMessageContent` 在窗口内合并成单次 `appendFenced`；验证 `TOOL_CALL_START` / `TEXT_MESSAGE_END` / `messageId` 切换 / `maxCoalescedChars` / `markTerminalFenced` / `close` 强制立刻先 flush；验证 `deltaCoalesceWindow = Duration.ZERO` 逐帧透传；验证 flush 时抛 `StaleStreamWriteException` 正确触发 `fencedOut` 与 `notifyStaleWriterRejected`。 |
| **`cluster/openhusky-cluster-jdbc` 单测** | 1. `JdbcEventStreamPollerBatchingTest`：使用计数代理 `DataSource` 验证 50 个订阅 `runId`（含已追平与活跃流）单次 tick SQL 数从 `>= 50` 降至 `<= 4`；验证 `LIMIT` 截断不丢帧不提前 terminal；验证并发复用 `incarnation` 变更安全回退；验证与本地直推协同无重复无缺口。<br>2. `JdbcNudgeAndWakeupOptimizationTest`：模拟 PG `LISTEN` 健康态/断线态切换验证 `pgFallbackPollInterval` 降频与断线恢复 `pollInterval`；验证 `__oh:turn:work` / `__oh:turn:term:<turnId>` / 裸 `<sessionId>` 三类 payload 路由互不干扰；验证 `JdbcPgTurnWakeupChannel` 10ms 节流合并；验证 H2 文件模式重启恢复端到端测试。 |
| **`integrations/openhusky-spring-boot-starter` 单测** | `OpenHuskyRfc030AutoConfigurationTest`：验证新增属性绑定、自定义 `TurnWakeupChannel` Bean 自动注入 `DurableTurnRuntime`、多候选 Bean 无 `@Primary` 启动 fail-fast、`durable-delta-coalesce-window` 注入 `DurableAgUiStreamBridge`。 |
| **全量回归与架构守卫** | `./mvnw -B -ntp test` 全 Reactor 离线测试（含全部 15 套 ArchUnit 守卫、RFC-028/029 故障注入与 DirectVsDurable 对照测试）在 JDK 17 与 JDK 21 全绿。 |
