# 多节点部署与 SPI 扩展

OpenHusky 的持久执行运行时既可以在开发机单节点内存或嵌入式 H2 上瞬间拉起，也可以基于 PostgreSQL 或 MySQL 部署为无状态多 Pod Kubernetes 集群，还可以通过纯 Java SPI 接入任意自定义存储或外部作业调度器。

## 三种部署层级

### 层级一：单节点本地开发与嵌入式测试

适合单元测试、CI 流水线与本地联调：

- **全内存持久栈**：直接组合 `InMemorySessionStore`、`InMemorySessionLeaseManager`、`InMemoryRunControlPlane`、`InMemoryApprovalStore`、`InMemoryTurnStore` 与 `InMemoryToolExecutionJournal`（全部内置于 `openhusky-core`，零外部依赖）。
- **嵌入式 H2 JDBC**：通过 `JdbcCluster.builder(h2DataSource).schemaAutoInit(true).build()` 连接 `jdbc:h2:mem:...;MODE=PostgreSQL`，在毫秒级跑通真实 SQL 事务与完整的 `V1`–`V5` 表结构。

::: info 关于 `openhusky-session-sqlite`
`openhusky-session-sqlite` 面向本地单节点 Direct 会话提供嵌入式 SQLite `SessionStore`（`openhusky.session.store=sqlite`）。分布式持久轮次队列（`openhusky_turns`、`openhusky_turn_tool_executions`）由 `openhusky-cluster-jdbc`（PostgreSQL、MySQL、H2）或自定义 `TurnStore` SPI 承载。
:::

### 层级二：基于 PostgreSQL 16+ / MySQL 8.0/8.4+ 的无状态多 Pod Kubernetes 集群

在生产 Kubernetes 环境中，只需共享一个 PostgreSQL 或 MySQL 实例即可实现水平扩展（`openhusky-session-jdbc` + `openhusky-cluster-jdbc`）：

- **混合全能节点**：默认配置（`workerEnabled = true`），每个 Pod 同时承接 HTTP/SSE 流量并执行持久轮次。
- **入口与计算分离**：在仅负责接收 HTTP 请求与 SSE 推送的网关 Pod 上设置 `workerEnabled(false)`（或 `openhusky.durable.worker-enabled: false`），将重型大模型与工具执行隔离到独立 Worker Pod 池。

#### 官方 `V1`–`V5` SQL 迁移脚本

生产环境务必设置 `schemaAutoInit(false)`，并使用 Flyway 或 Liquibase 指向**单一**方言子目录（`classpath:META-INF/openhusky/sql/postgresql`、`classpath:META-INF/openhusky/sql/mysql` 或 `classpath:META-INF/openhusky/sql/generic`——切勿指向父目录 `META-INF/openhusky/sql/`）：

| 迁移脚本 | 所属模块 | 核心表与职责 |
| --- | --- | --- |
| `V1__openhusky_session.sql` | `openhusky-session-jdbc` | `openhusky_sessions`、`openhusky_session_entries`（Append-Only 会话树与栅栏 Epoch） |
| `V2__openhusky_cluster.sql` | `openhusky-cluster-jdbc` | `openhusky_session_leases`、`openhusky_control_commands`、`openhusky_run_streams`、`openhusky_run_events`、`openhusky_a2a_tasks` |
| `V3__openhusky_scheduling.sql` | `openhusky-cluster-jdbc` | `openhusky_background_tasks`、`openhusky_schedules`、唤醒配额串行锁 |
| `V4__openhusky_artifacts_and_memory.sql` | `openhusky-cluster-jdbc` | `openhusky_artifacts`、`openhusky_memories` |
| `V5__openhusky_durable_turns.sql` | `openhusky-cluster-jdbc` | `openhusky_tenant_quotas`、`openhusky_durable_session_queues`、`openhusky_turns`、`openhusky_turn_tool_executions`、`openhusky_approvals`、`openhusky_turn_reconciliation_audit` 及 `V2`/`V3` 增强列 |

### 层级三：自定义存储与外部编排 SPI 扩展

`openhusky-core` 零 `java.sql.*` 依赖，所有持久层与执行边界均由纯 Java SPI 定义：

| SPI 接口 | 核心职责 |
| --- | --- |
| `TurnStore` | 原子 FIFO 入队、双分支 `claimNextRunnable`、`renewHeartbeat`、`updateCheckpoint`、`suspend`、`yieldForShutdown`、`requeueForRetry`、`markTerminal`、`reclaimStaleRunning`、`requestCancel`、`recordApprovalAndResume`、`purgeTerminalTurns`、`queryMetrics`。 |
| `ToolExecutionJournal` | 写前 `recordDispatched`、原子 `recordFinishedAtomic`、`casRetryApprovedToDispatched`、`recordOrMarkUnknown`、`flushPendingReconciledStatePatches`、`reconcile`。 |
| `ApprovalStore` | 幂等 `recordDecision`、`tryRecordIfAbsent`、`markCancelledIfNotDecided`、`getDecision`、`markApplied`。 |
| `SessionLeaseManager` / `RunControlPlane` / `EventStreamLog` | 独占租约栅栏、两阶段 `STEER`/`INJECT`/`ABORT` 与受栅栏保护的可续传事件流。 |
| `DurableExecutionBridge` | 轻量执行桥接接口（`DurableExecutionBridge.forRuntime(runtime).executeTurn(request)`），便于在外部任务调度器或消息队列消费者中直接驱动 OpenHusky 的 11 阶段状态机。 |

## 生产数据库运维关键实践

### 1. 强制使用数据库服务器 UTC 时钟

生产默认配置下（`clock == null`），`JdbcSessionLeaseManager`、`JdbcTurnStore` 与 `JdbcScheduleStore` 统一以**数据库服务器时钟**（`CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)`）为准，彻底消除不同容器时钟漂移带来的租约误判。

### 2. MySQL 会话时区与 Connector/J 配置

OpenHusky 绝不会在借出的连接上执行 `SET SESSION time_zone`，确保共享连接池配置不被污染。在 MySQL 8.0 / 8.4+ 环境中：

- 推荐服务端统一使用 UTC（`--default-time-zone=+00:00`），并确保所有连接池会话时区一致。
- 推荐 Connector/J 连接串参数：
  ```text
  jdbc:mysql://db-host:3306/openhusky?connectionTimeZone=SERVER&forceConnectionTimeZoneToSession=true
  ```
  *（或显式锁定 UTC：`connectionTimeZone=%2B00:00&forceConnectionTimeZoneToSession=true&preserveInstants=true`。）*

### 3. 跨版本切换检查清单

当前开发版更新了四个 `ContinuationPhase` 名称。JDBC 直接存储枚举名，V5 表结构相同的版本也可能无法读取彼此的检查点。切换命名版本时使用独立空库，保留原库供回滚，避免混用新旧 Worker。

::: warning 执行 V5 迁移与时区切换前务必停旧切新
切勿在 MySQL 会话时区尚未对齐或仍存在旧版写入节点时混跑 `V5` 集群——旧节点 JVM 解码时间与数据库 `UTC_TIMESTAMP(6)` 不一致会导致租约被提前错误抢占。
:::

升级既有集群的标准步骤：
1. 优雅排空并停止所有旧版写入 Pod（`shutdownGracefully`）。
2. 执行 `V5__openhusky_durable_turns.sql` 前完成数据库全量备份。
3. 核查 MySQL Connector/J 的 `connectionTimeZone` 与数据库会话时区一致（若同步迁移为 UTC，先清理历史租约及校准 `next_run_at`/`next_attempt_at`/`deadline_at`）。
4. 按选定方言执行统一 `V1`–`V5` 迁移脚本，然后共同启动相同版本的 Pod。

### 4. 连接池容量、`SIGTERM` 优雅排空与 OTel 指标

- **HikariCP 连接池容量**：建议 `maximumPoolSize` 至少设为 `maxConcurrentTurns + 16`，为心跳续租、过期回收器、清理任务、`RunControlPlane` 轮询与 `EventStreamLog` 追尾留足连接余量。
- **优雅下线（`SIGTERM`）**：`DurableTurnRuntime.shutdownGracefully(Duration.ofSeconds(15))`（Spring Boot 中通过 `SmartLifecycle` 与 `openhusky.durable.graceful-shutdown-timeout` 自动托管）会停止认领新任务、向运行中轮次发送 `AbortCause.COOPERATIVE_YIELD`、主动释放租约并等待退出。Kubernetes 的 `terminationGracePeriodSeconds` 应明显大于排空超时（如设为 `30s`–`45s`）。
- **可观测性（`openhusky-otel`）**：`OpenHuskyOtel.durableTurnObserver(openTelemetry, config, turnStore)` 上报完整链路 Span 与低基数指标，包含 `openhusky.durable.turns.*` 下的四个共享库 Gauge（`unknown_effects.active`、`approvals.suspended`、`cleanup_backlog`、`oldest_suspension_age_ms`）。由于指标直接反映共享库状态，告警聚合时切勿跨 Pod 副本求和。

::: code-group

```yaml [Spring Boot 生产配置]
openhusky:
  cluster:
    mode: jdbc
    schema-auto-init: false
    lease-ttl: 30s
    control-poll-interval: 200ms
    event-stream-poll-interval: 100ms
  durable:
    enabled: true
    worker-enabled: true
    max-concurrent-turns: 16
    poll-interval: 100ms
    heartbeat-interval: 10s
    reaper-interval: 5s
    cleanup-interval: 5m
    turn-retention: 7d
    graceful-shutdown-timeout: 15s
```

```java [纯 JDK 优雅停机钩子]
Runtime.getRuntime().addShutdownHook(new Thread(() -> {
    boolean clean = durableRuntime.shutdownGracefully(Duration.ofSeconds(15));
    durableRuntime.close();
    cluster.close();
}, "openhusky-shutdown"));
```

:::

## 下一步

- [端到端示例](/zh/durable/demo) — 在本地启动 `DurableOrderRefundDemoServer` 实战演练各类故障场景。
- [崩溃恢复矩阵](/zh/durable/recovery) — 核查滚动升级与 `kill -9` 下各阶段的自动恢复保障。
- [Spring Boot 配置全览](/zh/reference/configuration) — 查阅 `openhusky.durable.*` 与 `openhusky.cluster.*` 完整参数表。
