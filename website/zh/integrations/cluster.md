# 多 Pod JDBC 集群（`openhusky-session-jdbc` & `openhusky-cluster-jdbc`）

OpenHusky 使用**纯 JDBC（`DataSource`）**即可运行无状态、可水平扩展的多 Pod Kubernetes 集群与持久执行队列——零 JPA / Hibernate、零 Redis、零外部消息中间件依赖。开箱支持 PostgreSQL 13+、MySQL 8.0/8.4+ 与 H2，并可通过 `SqlDialect` `ServiceLoader` SPI 扩展任意 SQL 数据库。

::: tip 统一装配门面：`JdbcCluster`
生产代码请始终优先使用 `JdbcCluster.builder(dataSource)`。它会自动在所有存储组件间对齐 `SqlDialect`、表前缀与 `JdbcSessionLeaseManager.fencingGuard()`，在第一条会话记录写入前即消除脑裂配置风险。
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
    <!-- 纯 JDBC 追加写入式树状 SessionStore -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-session-jdbc</artifactId>
    </dependency>
    <!-- 持久轮次队列、工具日志、审批、租约、控制面、事件流、定时唤醒、产物与记忆 -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-cluster-jdbc</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-session-jdbc")
    implementation("dev.openhusky:openhusky-cluster-jdbc")
}
```

:::

*（当类路径存在 `openhusky-agui` 或 `openhusky-a2a` 时，`dev.openhusky.cluster.jdbc.agui` 与 `dev.openhusky.cluster.jdbc.a2a` 中的可选适配器会自动可用。）*

## 集群核心组件

| 组件 | 所属模块 | 职责说明 |
| :--- | :--- | :--- |
| `JdbcCluster` | `openhusky-cluster-jdbc` | 推荐的统一 `AutoCloseable` 装配门面，基于单一 `DataSource` 懒加载全部存储，统一对齐方言、表前缀、数据库权威时钟与 `fencingGuard`。 |
| `JdbcSessionStore` | `openhusky-session-jdbc` | 追加写树状会话存储，提供乐观并发控制（`StaleSessionWriteException`）、原子投影与游标分页查询（`V1`）。 |
| `JdbcSessionLeaseManager` | `openhusky-cluster-jdbc` | 会话级独占租约管理器，提供单调递增 `fencing_token`、自动心跳续租与过期接管（`V2`）。 |
| `JdbcRunControlPlane` | `openhusky-cluster-jdbc` | 持久化的跨 Pod 控制指令收件箱，支持 `STEER`、`FOLLOW_UP`、`ABORT` 与 `INJECT`（`JdbcNudgeDispatcher` + 可选 PostgreSQL `LISTEN`/`NOTIFY`）（`V2`/`V5`）。 |
| `JdbcTurnStore` | `openhusky-cluster-jdbc` | 持久 FIFO 轮次队列（`openhusky_turns`、`openhusky_durable_session_queues`、`openhusky_tenant_quotas`），负责双通道 `claimNextRunnable`、心跳、`ContinuationCheckpoint`、过期回收与保留清理（`V5`）。 |
| `JdbcToolExecutionJournal` | `openhusky-cluster-jdbc` | 预写式工具执行日志（`openhusky_turn_tool_executions`）与不可变对账审计日志（`openhusky_turn_reconciliation_audit`）（`V5`）。 |
| `JdbcApprovalStore` | `openhusky-cluster-jdbc` | 统一幂等 HITL 审批存储（`openhusky_approvals`），支撑 `ApprovalMode.SUSPEND` 与冲突拦截（`V5`）。 |
| `JdbcScheduleStore` & `JdbcBackgroundTaskStore` | `openhusky-cluster-jdbc` | 基于 `FOR UPDATE SKIP LOCKED` 的定时/延迟唤醒调度、配额锁与后台子代理任务状态表（`V3`/`V5`）。 |
| `JdbcArtifactStore` & `JdbcMemoryStore` | `openhusky-cluster-jdbc` | 多 Pod 租户隔离的大输出溢出存储（`OutputOffloadToolInterceptor`）与支持 GDPR 擦除的长期记忆表（`V4`）。 |
| `JdbcEventStreamLog` | `openhusky-cluster-jdbc`（`agui`） | 带写入代际栅栏的 AG-UI 可续传事件日志（`openhusky_run_streams`、`openhusky_run_events`、`open_spans_json`），由 `JdbcEventStreamPoller` 驱动实时追尾（`V2`/`V5`）。 |
| `JdbcA2aTaskStore` | `openhusky-cluster-jdbc`（`a2a`） | 事务行锁保护的 A2A 任务持久化（`openhusky_a2a_tasks`），支持 `input-required` 挂起与跨节点恢复（`V2`）。 |

## 纯 Java 装配多 Pod 持久运行时

```java
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.memory.MemoryToolkit;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;

import java.time.Duration;

try (JdbcCluster cluster = JdbcCluster.builder(dataSource)
        .schemaAutoInit(false) // 生产环境关闭自动建表，改用 Flyway/Liquibase V1–V5 迁移脚本
        .controlPollInterval(Duration.ofMillis(200))
        .build();
     JdbcEventStreamLog eventStreamLog = JdbcEventStreamLog.builder(cluster.dataSource())
             .dialect(cluster.dialect())
             .tablePrefix(cluster.tablePrefix())
             .pollInterval(Duration.ofMillis(100))
             .build();
     AgentRuntime agentRuntime = AgentRuntime.builder()
             .llmClient(llmClient)
             .model(model)
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .approvalStore(cluster.approvalStore())
             .approvalMode(ApprovalMode.SUSPEND)
             .tools(ArtifactToolkit.tools(cluster.artifactStore()))
             .tools(MemoryToolkit.tools(cluster.memoryStore()))
             .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(cluster.artifactStore(), 32_768))
             .build();
     DurableTurnRuntime durableRuntime = DurableTurnRuntime.builder(agentRuntime)
             .turnStore(cluster.turnStore())
             .toolExecutionJournal(cluster.toolExecutionJournal())
             .approvalStore(cluster.approvalStore())
             .maxConcurrentTurns(16)
             .build();
     DurableAgUiStreamBridge streamBridge =
             DurableAgUiStreamBridge.attach(durableRuntime, eventStreamLog)) {

    AgUiRunner agUiRunner = AgUiRunner.builder(agentRuntime)
            .eventStreamLog(eventStreamLog)
            .durableTurnRuntime(durableRuntime)
            .durableStreamBridge(streamBridge)
            .build();
    // 通过 AgUiJdkHttpHandler 或 Spring Boot 对外提供服务...
}
```

## 官方 `V1`–`V5` SQL 迁移脚本（PostgreSQL / MySQL / Generic）

生产环境请保持 `schemaAutoInit(false)`，使用 Flyway 或 Liquibase 从三个平级方言目录中**仅选择其一**——**切勿**将扫描路径设为父目录 `META-INF/openhusky/sql/`，否则递归扫描会同时加载多种方言的重复 `V1`–`V5` 版本脚本：

| 数据库方言 | 精确 Classpath 路径 | 包含脚本 |
| :--- | :--- | :--- |
| **PostgreSQL 13+** | `classpath:META-INF/openhusky/sql/postgresql` | `V1`–`V5` |
| **MySQL 8.0 / 8.4+** | `classpath:META-INF/openhusky/sql/mysql` | `V1`–`V5` |
| **Generic / H2** | `classpath:META-INF/openhusky/sql/generic` | `V1`–`V5` |

| 迁移脚本 | 所属模块 | 表结构与涵盖范围 |
| :--- | :--- | :--- |
| `V1__openhusky_session.sql` | `openhusky-session-jdbc` | `openhusky_sessions`、`openhusky_session_entries`（追加写事件树与 Fencing 纪元） |
| `V2__openhusky_cluster.sql` | `openhusky-cluster-jdbc` | `openhusky_session_leases`、`openhusky_control_commands`、`openhusky_run_streams`、`openhusky_run_events`、`openhusky_a2a_tasks` |
| `V3__openhusky_scheduling.sql` | `openhusky-cluster-jdbc` | `openhusky_background_tasks`、`openhusky_schedules`、无人值守唤醒计数表、调度配额串行锁表 |
| `V4__openhusky_artifacts_and_memory.sql` | `openhusky-cluster-jdbc` | `openhusky_artifacts`（`BYTEA`/`LONGBLOB`）、`openhusky_memories` |
| `V5__openhusky_durable_turns.sql` | `openhusky-cluster-jdbc` | `openhusky_tenant_quotas`、`openhusky_durable_session_queues`、`openhusky_turns`、`openhusky_turn_tool_executions`、`openhusky_approvals`、`openhusky_turn_reconciliation_audit`，以及 `V2`/`V3` 持久增强字段（`open_spans_json`、`writer_generation`、`incarnation`、`claim_state`） |

全部表名均支持通过 `.tablePrefix("custom_")`（或 Spring Boot 中的 `openhusky.cluster.table-prefix`）自定义前缀。

## 可扩展 `SqlDialect` SPI（`ServiceLoader`）

除内置的 `JdbcDialect`（`POSTGRESQL`、`MYSQL`、`H2`）外，`dev.openhusky.session.jdbc.SqlDialect` 以标准 Java `ServiceLoader` SPI 开放，可无缝对接 Oracle、SQL Server、达梦（DM8）、OceanBase、人大金仓（KingbaseES）等数据库：

1. 实现 `SqlDialect`（`matches(productName, jdbcUrl)`、`priority()`、DDL 字段类型钩子、`appendLimitOffset(...)`、`appendForUpdateSkipLocked(...)`、`currentTimestampUtcSql()` 与 `isDuplicateKeyException(SQLException)`）。
2. 在 `META-INF/services/dev.openhusky.session.jdbc.SqlDialect` 中注册实现类全限定名。
3. `JdbcCluster`、`JdbcSessionStore` 与所有集群存储均会自动依据 `DatabaseMetaData` 产品名及优先级匹配，亦可通过 `.dialect(myDialect)` 显式指定。

## 生产数据库时钟、MySQL 时区与滚动升级规范

### 1. 数据库服务端 UTC 时钟权威

当 `clock == null`（`JdbcCluster` 的默认生产模式）时，`JdbcSessionLeaseManager`、`JdbcTurnStore` 与 `JdbcScheduleStore` 均直接以**数据库服务端时钟**（PostgreSQL `CURRENT_TIMESTAMP` / MySQL `UTC_TIMESTAMP(6)`）为准计算租约过期、任务认领与定时触发——即使各 Kubernetes 节点系统时钟存在漂移，也不会导致误抢占或脑裂。

### 2. MySQL 会话时区与 Connector/J 参数配置

OpenHusky 绝不在借出的数据库连接上执行 `SET SESSION time_zone`，以保护共享连接池状态。在 MySQL 8.0 / 8.4+ 或 MariaDB 环境下：

- 推荐服务端统一使用 UTC（`--default-time-zone=+00:00`），并确保所有 Pod 的数据库会话时区完全一致。
- 推荐的 Connector/J JDBC URL 参数：
  ```text
  jdbc:mysql://db-host:3306/openhusky?connectionTimeZone=SERVER&forceConnectionTimeZoneToSession=true
  ```
  *（或显式锁定客户端连接会话为 UTC：`connectionTimeZone=%2B00:00&forceConnectionTimeZoneToSession=true&preserveInstants=true`。）*

### 3. 跨版本混合滚动升级前置条件

::: warning 升级 V5 Schema 或切换 UTC 时区前必须协调停机切换
严禁在 `V5` 表结构变更期间或 MySQL 会话时区不一致的情况下新旧版本 Pod 混跑——旧版本 JVM 解码时区若与数据库 `UTC_TIMESTAMP(6)` 不一致，会导致租约被提前回收。
:::

从早期版本升级至 `0.7.2` + `V5` 前，请按顺序执行：
1. 优雅排空并停止所有旧版本节点（`shutdownGracefully`）。
2. 备份数据库，并核对 MySQL Connector/J `connectionTimeZone` 与服务端会话时区一致（若同时迁移至 UTC，需清理过期租约并校正倾斜的 `next_run_at`/`next_attempt_at`/`deadline_at` 字段）。
3. 执行对应方言的 `V1`–`V5` 迁移脚本，随后统一启动 `0.7.2` 新版本 Pod。

## 下一步

- [多 Pod 部署与自定义 SPI](/zh/durable/deployment) — 查看连接池容量估算、`SIGTERM` 优雅排空以及接入与 Worker 节点分离部署模式。
- [崩溃恢复矩阵](/zh/durable/recovery) — 核对滚动发版与 `kill -9` 场景下租约和活跃轮次的恢复行为。
- [AG-UI v1.0 流式协议](/zh/integrations/ag-ui) — 结合 `JdbcEventStreamLog` 与 `DurableAgUiStreamBridge` 实现跨节点 `Last-Event-ID` 断点续传。
- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 通过 `openhusky.cluster.*` 与 `openhusky.durable.*` 一键完成 YAML 自动装配。
