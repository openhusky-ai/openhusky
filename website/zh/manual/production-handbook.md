# 生产部署与运维手册

本手册面向 OpenHusky `0.7.2` 生产上线与 SRE 运维，涵盖单机 SQLite 与多 Pod PostgreSQL/MySQL（`V1–V5` 迁移）选型、数据库 UTC 时钟与 MySQL Connector/J 时区参数、跨版本滚动升级切换规则、Kubernetes `SIGTERM` 协作排空、连接池容量、OTel 核心与持久执行告警以及 DevUI Fail-Closed 守卫。

## 1. 存储层选型与生产上线检查清单

- **单机本地应用（`openhusky-session-sqlite`）**：适用于单 JVM CLI、桌面工作台（`openhusky-harness`）或单机直连会话（`openhusky.session.store=sqlite`）。分布式的持久轮次队列（`openhusky_turns`、`openhusky_turn_tool_executions`）位于 `openhusky-cluster-jdbc`（PostgreSQL / MySQL / H2）或自定义 `TurnStore` SPI 实现中。
- **K8s 无状态多 Pod 集群（`openhusky-session-jdbc` + `openhusky-cluster-jdbc`）**：生产推荐使用 PostgreSQL 13+ 或 MySQL 8.0/8.4+，启用 `openhusky.cluster.mode=jdbc`；需要崩溃可恢复队列与工具 WAL 时同步开启 `openhusky.durable.enabled=true`。

| 检查项 | 生产推荐值 | 原因 |
| :--- | :--- | :--- |
| **JDK 与虚拟线程** | JDK 21+ + `spring.threads.virtual.enabled=true` | `HuskyExecutors` 自动启用原生虚拟线程，高并发 SSE 长连接与持久 Worker 零线程饥饿 |
| **集群与持久执行** | `cluster.mode=jdbc` + `durable.enabled=true` | 激活 Fencing Lease、跨 Pod 控制面、事件流日志、`JdbcTurnStore`、`JdbcToolExecutionJournal` 与 `JdbcApprovalStore` |
| **HITL 审批模式** | `cluster.approval-mode=suspend` | 审批等待释放线程与租约，审批回调可命中任意 Pod |
| **自动建表开关** | `schema-auto-init=false` | 严禁应用启动自动执行 DDL，统一交由 Flyway / Liquibase 管控 `V1–V5` |
| **数据库时钟权威** | `JdbcCluster` 保持 `clock == null` | 租约到期、心跳与定时调度全部以 DB `CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)` 为准，免疫容器时钟漂移 |
| **认证与 DevUI 防线** | `agui.mvc.allow-anonymous=false`、`a2a.allow-anonymous=false`、`devui.enabled=false` | 防止匿名暴露接口，生产默认关闭 DevUI（且开启时默认仅限本机回环访问） |
| **断线策略** | `agui.mvc.disconnect-policy=detach` | 移动端/网关代理断线后后台轮次继续运行，客户端凭 `Last-Event-ID` 断点续传 |
| **优雅停机排空** | `durable.graceful-shutdown-timeout=15s` + K8s `terminationGracePeriodSeconds: 45` | 停机时以 `AbortCause.COOPERATIVE_YIELD` 安全让出租约，不消耗 `recoveryAttempts` |

## 2. 数据库迁移（PostgreSQL / MySQL `V1–V5`）

`openhusky-session-jdbc` 与 `openhusky-cluster-jdbc` 随 JAR 发布了统一无冲突的 `V1–V5` 标准 SQL 迁移脚本，按三个平级方言目录组织：

- `classpath:META-INF/openhusky/sql/postgresql`（PostgreSQL 13+）
- `classpath:META-INF/openhusky/sql/mysql`（MySQL 8.0 / 8.4+）
- `classpath:META-INF/openhusky/sql/generic`（通用标准 SQL / H2）

::: warning Flyway 切勿指向父目录
Flyway 配置中必须**仅选择其中一个**方言子目录，**切勿**直接指向 `classpath:META-INF/openhusky/sql`（递归扫描会导致不同方言 `V1–V5` 冲突）。生产环境务必保持 `openhusky.cluster.schema-auto-init=false` 与 `openhusky.session.jdbc.schema-auto-init=false`。
:::

| 迁移脚本 | 所属模块 | 涵盖表结构与增强字段 |
| :--- | :--- | :--- |
| `V1__openhusky_session.sql` | `openhusky-session-jdbc` | `openhusky_sessions`、`openhusky_session_entries`（追加写事件树与 Fencing 纪元） |
| `V2__openhusky_cluster.sql` | `openhusky-cluster-jdbc` | `openhusky_session_leases`、`openhusky_control_commands`、`openhusky_run_streams`、`openhusky_run_events`、`openhusky_a2a_tasks` |
| `V3__openhusky_scheduling.sql` | `openhusky-cluster-jdbc` | `openhusky_background_tasks`、`openhusky_schedules`、无人值守唤醒计数与配额串行锁表 |
| `V4__openhusky_artifacts_and_memory.sql` | `openhusky-cluster-jdbc` | `openhusky_artifacts`、`openhusky_memories` |
| `V5__openhusky_durable_turns.sql` | `openhusky-cluster-jdbc` | `openhusky_tenant_quotas`、`openhusky_durable_session_queues`、`openhusky_turns`、`openhusky_turn_tool_executions`、`openhusky_approvals`、`openhusky_turn_reconciliation_audit`，以及 `V2`/`V3` 持久增强字段（`open_spans_json`、`writer_generation`、`incarnation`、`claim_state`） |

```yaml
spring:
  flyway:
    enabled: true
    locations:
      - classpath:db/migration
      # 仅选择单个方言子目录：postgresql、mysql 或 generic
      - classpath:META-INF/openhusky/sql/postgresql
```

定期清理过期产物与长期记忆可由业务定时任务调用 `artifactStore.deleteExpired(Instant.now())` 与 `memoryStore.deleteExpired(Instant.now())`；过期终态持久轮次则由 `DurableTurnRuntime` 按 `cleanup-interval`（默认 `5m`）与 `turn-retention`（默认 `7d`）自动清理。

## 3. 数据库 UTC 时钟、MySQL 连接参数与跨版本滚动升级

### 数据库时钟权威与 MySQL / MariaDB 时区配置

生产环境下 `JdbcCluster` 默认 `clock == null`，此时 `JdbcSessionLeaseManager`、`JdbcTurnStore` 与 `JdbcScheduleStore` 均直接以数据库服务器端时钟（PostgreSQL `CURRENT_TIMESTAMP`、MySQL `UTC_TIMESTAMP(6)`）作为唯一时间权威。

OpenHusky **从不在借出的连接上执行 `SET SESSION time_zone`**，以保护共享连接池不受污染。在真实 MySQL 8.0/8.4+ 或 MariaDB 生产环境中：

1. 将数据库服务端时区配置为 UTC（`--default-time-zone=+00:00`），并确保所有 Pod 的数据库会话时区完全一致。
2. 推荐在 Connector/J JDBC URL 中显式配置时区对齐参数：
   ```text
   jdbc:mysql://db-host:3306/openhusky?connectionTimeZone=SERVER&forceConnectionTimeZoneToSession=true
   ```
   *（或显式锁定为 UTC：`connectionTimeZone=%2B00:00&forceConnectionTimeZoneToSession=true&preserveInstants=true`。）*

### 混合版本滚动升级切换规则

::: danger 跨 `V5` 升级或 MySQL 时区不一致时禁止混跑
仅当旧版本 Pod 的 JDBC `ResultSet.getTimestamp` 解码时区与 MySQL 会话时区一致（例如 UTC JVM + UTC MySQL 会话，或 Connector/J 已配置 `connectionTimeZone=%2B00:00&forceConnectionTimeZoneToSession=true&preserveInstants=true`）且表结构兼容时，才支持无停机混跑。**一旦该时区一致性未确认，或涉及从无 `V5` 的旧版升级至 `V5`，严禁新旧 Pod 并发运行**，否则新旧时钟偏差会触发租约被提前误回收。
:::

遇到上述升级场景时，请执行受控停机切换：
1. 优雅排空并停止全部旧版 Pod（`shutdownGracefully`）。
2. 备份数据库，并执行 `V5__openhusky_durable_turns.sql`（及此前未应用的 `V1–V4` 脚本）。
3. 若同步将 MySQL 时区迁移至 UTC，清理残留租约并修正历史 `next_run_at`、`next_attempt_at`、`deadline_at` 时间戳。
4. 统一拉起升级后的 `0.7.2` Pod。

## 4. 对接 Oracle / SQL Server / 达梦（DM8）/ OceanBase

通过 `dev.openhusky.session.jdbc.SqlDialect` `ServiceLoader` SPI 可扩展任意商业或国产数据库：

1. 实现 `SqlDialect` 接口，覆写 `name()`、`matches(productName, jdbcUrl)`、`priority()`、DDL 列类型钩子、`appendLimitOffset(...)`、`appendForUpdateSkipLocked(...)`、`currentTimestampUtcSql()` 及 `isDuplicateKeyException(SQLException)`。
2. 在类路径创建 `META-INF/services/dev.openhusky.session.jdbc.SqlDialect`，写入实现类全限定名。
3. 通过 Flyway / Liquibase 提供适配目标数据库语法的 `V1–V5` DDL 脚本。

## 5. K8s `SIGTERM` 协作排空与连接池容量规划

### `SIGTERM` 协作让出（`COOPERATIVE_YIELD`）

收到 `SIGTERM` 时，Spring Boot 的 `OpenHuskyDurableLifecycle`（`SmartLifecycle`）与 `DurableTurnRuntime.shutdownGracefully(gracefulShutdownTimeout)` 会按顺序执行：
1. 立即停止认领新轮次（新直连请求直接返回 `RuntimeShuttingDownException` → HTTP `503`）。
2. 向在途 Worker 广播 `AbortCause.COOPERATIVE_YIELD`。运行中轮次在最近步骤边界持久化 `ContinuationCheckpoint`，递增 `yield_count`（**不消耗** `recoveryAttempts` 重试预算），原子推进 `fencing_token + 1`，并通过 `releaseAllForOwner(instanceId)` 释放租约。
3. 确保 K8s `terminationGracePeriodSeconds` 大于 `spring.lifecycle.timeout-per-shutdown-phase` 与 `graceful-shutdown-timeout`：

```yaml
# application.yml
server:
  shutdown: graceful
spring:
  lifecycle:
    timeout-per-shutdown-phase: 30s
openhusky:
  cluster:
    graceful-shutdown-timeout: 15s
  durable:
    graceful-shutdown-timeout: 15s
```

```yaml
# K8s Deployment 关键片段
spec:
  terminationGracePeriodSeconds: 45
  containers:
    - name: agent-service
      lifecycle:
        preStop:
          exec:
            command: ["sh", "-c", "sleep 5"] # 等待 Service Endpoint 摘除流量
```

### HikariCP 连接池容量建议

每个 Worker Pod 同时运行 `maxConcurrentTurns` 个并发轮次以及后台心跳、Stale Reaper、过期清理、`JdbcRunControlPlane` 轮询和 `JdbcEventStreamLog` SSE 追尾线程：
- **推荐基线**：单 Pod HikariCP `maximumPoolSize >= maxConcurrentTurns + 16`（例如 `maxConcurrentTurns = 16` 时建议连接池设为 `32`）。
- 若使用 PostgreSQL 且空闲 Pod 较多，可通过 `JdbcCluster.Builder#pgNotifyChannel(...)` 开启 `LISTEN/NOTIFY` 降低控制面轮询频率。

## 6. OTel 核心与持久执行告警（PromQL 指南）

`openhusky-otel`（及 Spring Boot Micrometer 自动桥接）提供核心运行指标，同时 `OtelDurableTurnObserver` 输出持久执行专项指标与共享存储 Gauge：

```text
# 1. LLM 首字延迟 P95（TTFT）
histogram_quantile(0.95,
  sum by (le, gen_ai_provider_name, gen_ai_request_model) (
    rate(gen_ai_client_operation_time_to_first_chunk_seconds_bucket[5m])
  )
)

# 2. Prompt Cache 命中率
sum(rate(gen_ai_client_token_usage_tokens_sum{gen_ai_token_type="cache_read"}[15m]))
/
clamp_min(sum(rate(gen_ai_client_token_usage_tokens_sum{gen_ai_token_type=~"input|cache_read"}[15m])), 1)

# 3. 未知副作用挂起告警（> 0 时立即通知 SRE 人工对账）
max(openhusky_durable_turns_unknown_effects_active) > 0

# 4. 挂起人工审批积压数与最长等待时长（超过 1 小时预警）
max(openhusky_durable_turns_approvals_suspended)
max(openhusky_durable_turns_oldest_suspension_age_ms) > 3600000

# 5. 过期写入被栅栏拦截次数（排查 GC 长停顿或 leaseTtl 过短）
sum(rate(openhusky_durable_turns_stale_writer_rejected_total[5m])) > 0

# 6. 崩溃恢复速率与排队等待 P95
sum(rate(openhusky_durable_turns_recovered_total[5m]))
histogram_quantile(0.95, sum by (le) (rate(openhusky_durable_turns_queue_age_ms_bucket[5m])))

# 7. 工具失败率、租户限流与死循环
sum by (gen_ai_agent_name, gen_ai_tool_name) (rate(openhusky_tool_calls_total{openhusky_tool_outcome="error"}[5m]))
sum by (gen_ai_agent_name, openhusky_quota_type) (rate(openhusky_quota_exceeded_count_total[5m]))
increase(openhusky_guardrail_doom_loop_count_total[10m]) > 0
```

::: warning 切勿对共享存储 Gauge 使用 `sum()` 聚合
`openhusky.durable.turns.unknown_effects.active`、`openhusky.durable.turns.approvals.suspended`、`openhusky.durable.turns.cleanup_backlog` 与 `openhusky.durable.turns.oldest_suspension_age_ms` 由各 Pod 直接查询共享 `TurnStore` 上报，PromQL 中请使用 `max(...)` 或 `avg(...)`，切勿跨副本 `sum(...)`。
:::

## 7. 生产环境 DevUI 安全防线

生产环境保持默认的 `openhusky.devui.enabled=false`。若必须在预发环境开启远程排障：
- 配置 `openhusky.devui.allow-remote: true` 与 `openhusky.devui.read-only: true`（写路由一律返回 `403`）。
- 注册要求 SRE 角色的 `SpringDevUiPrincipalResolver` Bean；未注册时除非显式设置 `allow-anonymous-remote=true`，否则应用拒绝启动。

## 8. 性能与成本调优指南

| 优化方向 | 具体措施 | 预期收益 |
| :--- | :--- | :--- |
| **Prompt Cache 命中率最大化** | 保持系统提示与静态工具稳定；动态数据通过 `ToolProvider` 或消息注入；合理设置 `cacheRetention` 与 `cacheKey` | 输入 Token 成本降低 50%–80%，TTFT 明显下降 |
| **Direct 模式并行工具重叠** | 为只读检索工具标注 `ToolExecutionMode.PARALLEL_SAFE` 并开启 `eagerToolExecution(true)` | 工具 I/O 与流式输出重叠，端到端延迟降低 30%–50% |
| **消除冗余总结轮次** | 对纯卡片渲染类工具开启 `endsTurnOnSuccess = true` | 省去一次完整 LLM 往返耗时与输出 Token |
| **控制上下文与检查点体积** | 配置 `OutputOffloadToolInterceptor.spillingTo(jdbcArtifactStore, 16_384)` | 防止超大工具日志撑大后续模型上下文与检查点 |
| **预算护栏兜底** | 启用 `doomLoopGuardEnabled = true`，设置 `maxStepsPerTurn`、`maxTotalTokensPerRun`、`QuotaPolicy` 与 `TurnQuotas` | 阻断异常死循环与单租户账单击穿 |

## 下一步

- [测试、异常体系与故障排查手册](/zh/manual/testing-and-troubleshooting) — 持久执行故障注入测试与高频排错对照表
- [多节点部署与 SPI](/zh/durable/deployment) — 深入三层部署架构与自定义存储 SPI
- [OpenTelemetry 链路与指标](/zh/integrations/otel) — 查阅全部核心与持久执行指标属性表
