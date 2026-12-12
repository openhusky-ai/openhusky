# 多 Pod JDBC 集群

在 Kubernetes 多副本无状态部署中，一次对话的 `POST /run`、`POST /steer`、`POST /approve` 与断线重连 `GET /events` 可能被负载均衡打到不同的 Pod。`openhusky-session-jdbc` 与 `openhusky-cluster-jdbc` 使用纯 JDBC（零 JPA / Hibernate / Redis 强依赖）提供完整的无状态多 Pod 协调、Fencing Lease 互斥、跨节点控制面与事件流回放。

## 依赖引入

```xml
<!-- 纯会话持久化（单机共享 DB 或集群基础层） -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-session-jdbc</artifactId>
</dependency>

<!-- 完整多 Pod 集群协调（自动传递 openhusky-session-jdbc） -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-cluster-jdbc</artifactId>
</dependency>
```

## 核心集群原语

| 组件 | 所属模块 | 作用 |
| :--- | :--- | :--- |
| **`JdbcCluster`** | `openhusky-cluster-jdbc` | 推荐的统一 `AutoCloseable` 装配门面，基于单一 `DataSource` 自动对齐方言、表前缀与 `fencingGuard`，按需懒加载各存储并在 `close()` 时优雅关闭控制面 |
| **`JdbcSessionStore`** | `openhusky-session-jdbc` | 树状会话持久层，使用单调递增序号与 Fencing Token 校验防止脑裂写入 |
| **`JdbcSessionLeaseManager`** | `openhusky-cluster-jdbc` | 为每个活跃会话分配独占租约（Lease TTL + 自动心跳续租 + 递增 Fencing Token） |
| **`JdbcRunControlPlane`** | `openhusky-cluster-jdbc` | 持久化跨 Pod 控制指令（`Abort` / `Steer` / `FollowUp` / `Inject`）与 Exactly-Once 审批认领 |
| **`JdbcEventStreamLog`** | `openhusky-cluster-jdbc` | 持久化有序 AG-UI 事件流，支撑任意 Pod 上的 `Last-Event-ID` 断点续传与实时追尾 |
| **`JdbcArtifactStore`** | `openhusky-cluster-jdbc` | 多 Pod 共享大输出产物与文件存储，严格校验 `ArtifactScope` 租户边界 |
| **`JdbcMemoryStore`** | `openhusky-cluster-jdbc` | 多 Pod 共享长期记忆存储，支持键幂等 Upsert、TTL 清理与 GDPR `deleteByPrincipal` |
| **`JdbcScheduleStore` & `JdbcBackgroundTaskStore`** | `openhusky-cluster-jdbc` | 分布式防重复定时唤醒存储与后台子代理状态表 |
| **`JdbcA2aTaskStore`** | `openhusky-cluster-jdbc` | 跨 Pod 共享 A2A 协议任务状态 |

## 关键架构保障

### 1. Fencing Lease 防脑裂

同一会话同一时刻只能被一个 Pod 执行。当某 Pod 因 Full GC 或网络分区失联、租约过期被另一 Pod 接管后，旧 Pod 持有的过期 `fencingToken` 在向 `JdbcSessionStore` 写入时会立即被数据库条件更新拒绝并抛出 `StaleSessionWriteException`，杜绝双写污染。

### 2. 无状态跨 Pod 挂起审批（`ApprovalMode.SUSPEND`）

结合 `ApprovalMode.SUSPEND`，审批等待不再占用任何线程或数据库连接：

1. Pod A 执行到需要审批的工具，持久化 `PendingApprovalEntry`，释放 Fencing Lease 并结束 HTTP 流。
2. 30 分钟后审批人点击批准，请求打到 Pod B。
3. Pod B 通过 `JdbcRunControlPlane` 原子认领该 `approvalId`（防止重复点击并发恢复），抢占会话 Lease，在 Pod B 上无缝续跑。

### 3. 纯 Java 装配示例

推荐使用 `JdbcCluster` 统一装配，它会自动把 `leaseManager.fencingGuard()` 绑定到 `JdbcSessionStore`、统一对齐数据库方言和表前缀，并在 `try-with-resources` 退出时优雅关闭控制面：

```java
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.memory.MemoryToolkit;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;

try (JdbcCluster cluster = JdbcCluster.builder(dataSource)
        .schemaAutoInit(false) // 生产环境请使用 Flyway/Liquibase 迁移脚本
        .build();
     JdbcEventStreamLog eventLog = JdbcEventStreamLog.builder(cluster.dataSource())
             .dialect(cluster.dialect())
             .tablePrefix(cluster.tablePrefix())
             .build();
     AgentRuntime runtime = AgentRuntime.builder()
             .provider(provider)
             .model(model)
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .approvalMode(ApprovalMode.SUSPEND)
             .tools(ArtifactToolkit.tools(cluster.artifactStore()))
             .tools(MemoryToolkit.tools(cluster.memoryStore()))
             .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(cluster.artifactStore(), 32_768))
             .build()) {

    AgUiRunner agUiRunner = AgUiRunner.builder(runtime)
            .eventStreamLog(eventLog)
            .build();
    // 对外提供 AG-UI 流式服务...
}
```

::: info 单组件高级调优
如需为单个存储定制高级参数（例如 `JdbcArtifactStore.Builder.maxObjectBytes(...)`），仍可继续使用各组件独立的 `Builder`；手动组合 `JdbcSessionStore` 与 `JdbcSessionLeaseManager` 时，务必为 `JdbcSessionStore` 配置 `.fencingGuard(leaseManager.fencingGuard())`。
:::

## 生产数据库迁移脚本（`V1–V4`）

生产环境默认关闭 `schemaAutoInit`（Fail-Closed），推荐使用 Flyway 或 Liquibase 直接加载仓库内随 JAR 发布的统一无冲突版本化 SQL 迁移脚本，从三个平级方言子目录中**仅选择其一**（`classpath:META-INF/openhusky/sql/postgresql`、`classpath:META-INF/openhusky/sql/mysql` 或通用标准 SQL `classpath:META-INF/openhusky/sql/generic`；**切勿**直接指向父目录 `META-INF/openhusky/sql/`，否则 Flyway 递归扫描会加载多个方言的重复 `V1`–`V4` 版本）：

| 脚本 | 所属模块 | 包含表结构 |
| :--- | :--- | :--- |
| `V1__openhusky_session.sql` | `openhusky-session-jdbc` | 会话头表、事件树表（支持前缀自定义，默认 `openhusky_`） |
| `V2__openhusky_cluster.sql` | `openhusky-cluster-jdbc` | 会话租约表、控制面指令与审批认领表、事件流日志表、A2A 任务表 |
| `V3__openhusky_scheduling.sql` | `openhusky-cluster-jdbc` | 后台子代理任务表、定时唤醒表、无人值守连续唤醒安全计数表、定时唤醒配额并发串行化锁表 |
| `V4__openhusky_artifacts_and_memory.sql` | `openhusky-cluster-jdbc` | 租户隔离产物表（`BYTEA`/`LONGBLOB`）与长期记忆表 |

## 可扩展 `SqlDialect` SPI（国产与商业数据库）

除内置的 `JdbcDialect`（`POSTGRESQL`、`MYSQL`、`H2`）外，`openhusky-session-jdbc` 提供 `SqlDialect` SPI，可通过 Java `ServiceLoader`（`META-INF/services/dev.openhusky.session.jdbc.SqlDialect`）或在 Builder 上调用 `.dialect(customDialect)` 无缝对接 **Oracle、SQL Server、达梦（DM8）、OceanBase、人大金仓（KingbaseES）** 等数据库：

- `matches(databaseProductName, jdbcUrl)` & `priority()` — 自动识别 JDBC 元数据与优先级覆盖。
- DDL 类型钩子：`identityPrimaryKeySql()`、`textTypeSql()`、`longTextTypeSql()`、`binaryTypeSql()`、`timestampTypeSql()`、`booleanTypeSql()`、`booleanTrueLiteral()` / `booleanFalseLiteral()`、`supportsCreateIndexIfNotExists()`。
- DML、分页、锁与时钟钩子：统一屏蔽不同数据库的 `LIMIT/OFFSET`、`FOR UPDATE SKIP LOCKED` 与数据库时间语法差异。

## 下一步

- [生产部署与运维手册](/zh/manual/production-handbook) — 查看 K8s 上线清单、Flyway 集成与 `SIGTERM` 优雅停机排空
- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 对比单机 `session.store=jdbc` 与 `cluster.mode=jdbc` 自动装配
- [产物、记忆与检索](/zh/guide/memory-and-knowledge) — 结合 `JdbcArtifactStore` 与 `JdbcMemoryStore` 构建集群数据面
