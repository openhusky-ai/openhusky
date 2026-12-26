# `openhusky-cluster-jdbc`

Pure-JDBC distributed runtime coordination, resumable event streaming, wakeup scheduling, and multi-Pod artifact/memory persistence for stateless Kubernetes deployments — **zero extra middleware** (PostgreSQL / MySQL / H2 + `SqlDialect` SPI; zero Spring, zero Reactor, zero Netty, zero JPA/Hibernate; enforced by `ClusterJdbcArchitectureGuardrailTest`).

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-cluster-jdbc</artifactId>
    <version>0.7.2</version>
</dependency>
```

*(Transitively brings `openhusky-session-jdbc` and `openhusky-core`. Optional integrations for `openhusky-agui` and `openhusky-a2a` activate only when those modules are on the classpath. Version managed by `dev.openhusky:openhusky-bom:0.7.2`.)*

## Components

- **`JdbcCluster`** (`AutoCloseable`): Recommended unified assembly facade wiring `JdbcSessionLeaseManager`, `JdbcSessionStore` (automatically linked via `.fencingGuard(leaseManager.fencingGuard())` and aligned `sessionTablePrefix`), `JdbcRunControlPlane`, `JdbcScheduleStore`, `JdbcBackgroundTaskStore`, `JdbcArtifactStore`, and `JdbcMemoryStore` from one `DataSource` with lazy store initialization and idempotent shutdown.
- **`JdbcSessionLeaseManager`** (`SessionLeaseManager`): Distributed session ownership leases with strictly monotonic `fencingToken` preventing zombie/split-brain pods from mutating session state after failover.
- **`JdbcRunControlPlane`** (`RunControlPlane`): Durable Write + Ephemeral Nudge cross-Pod inbox supporting idempotent `Abort`, `Steer`, `FollowUp`, `Inject`, atomic `tryClaimApproval(...)` Compare-And-Consume, and optional PostgreSQL `LISTEN/NOTIFY` low-latency wakeups.
- **`JdbcEventStreamLog`** (`dev.openhusky.cluster.jdbc.agui`, optional `openhusky-agui`): Durable `EventStreamLog` enabling `Last-Event-ID` resumable AG-UI SSE streams across Pod restarts and L7 load-balancer reconnects.
- **`JdbcA2aTaskStore`** (`dev.openhusky.cluster.jdbc.a2a`, optional `openhusky-a2a`): Multi-Pod durable storage for A2A tasks and `input-required` HITL suspend/resume checkpoints.
- **`JdbcBackgroundTaskStore` & `JdbcScheduleStore`**: Durable async subagent task tracking (RFC-018) and `FOR UPDATE SKIP LOCKED` cron/delayed scheduled wakeups with DB `CURRENT_TIMESTAMP` skew resistance (RFC-019). `JdbcScheduleStore` also supports `nextClaimableWindow()` (single-query DB time + earliest claimable instant factoring in live `claim_expires_at`) and optional `ScheduleWakeupChannel` post-commit change notifications (RFC-031 §3.3.1), automatically reusing `JdbcCluster.pgNotifyChannel` via `JdbcCluster.scheduleWakeupChannel()` when PostgreSQL `LISTEN/NOTIFY` is configured.
- **`JdbcArtifactStore` & `JdbcMemoryStore`** (RFC-024): Zero-middleware multi-Pod `ArtifactStore` (for `OutputOffloadToolInterceptor.spillingTo(artifactStore, maxInlineChars)`) and tenant/principal-scoped long-term `MemoryStore` with GDPR erasure.

## Versioned SQL Migrations

Production deployments should apply the unified `V1`–`V5` dialect-specific migrations (spanning `openhusky-session-jdbc` and `openhusky-cluster-jdbc` with zero version collisions) via Flyway or Liquibase and keep `schemaAutoInit(false)`. Configure **one** flat sibling dialect subdirectory (never the parent `META-INF/openhusky/sql/` root):

- **PostgreSQL** (`classpath:META-INF/openhusky/sql/postgresql`):
  - `V1__openhusky_session.sql` (from `openhusky-session-jdbc`: session headers & append-only entry tree)
  - `V2__openhusky_cluster.sql` (leases, control plane, approval claims, AG-UI event stream, A2A tasks)
  - `V3__openhusky_scheduling.sql` (background tasks, scheduled wakeups, autonomous wakeup counters, schedule quota serialization locks)
  - `V4__openhusky_artifacts_and_memory.sql` (artifacts & long-term memory)
  - `V5__openhusky_durable_turns.sql` (turn queues, checkpoints, tool journal and unified approvals)
- **MySQL** (`classpath:META-INF/openhusky/sql/mysql`): matching unified `V1`–`V5` scripts
- **Portable Generic** (`classpath:META-INF/openhusky/sql/generic`): matching unified `V1`–`V5` scripts for standard SQL / H2 (or `JdbcClusterSchema.initAll(dataSource)` for local dev/tests)

## Quickstart

Use `JdbcCluster` to share the dialect, prefixes and fencing guard. The bundle methods below are available starting in `0.7.2` (on `0.7.1`, use the individual session, lease and control plane setters).

```java
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.memory.MemoryToolkit;
import dev.openhusky.core.runtime.*;

import javax.sql.DataSource;
import java.time.Duration;

try (JdbcCluster cluster = JdbcCluster.builder(dataSource)
        .controlPollInterval(Duration.ofMillis(200))
        .build();
     JdbcEventStreamLog eventLog = JdbcEventStreamLog.builder(cluster.dataSource())
             .dialect(cluster.dialect())
             .tablePrefix(cluster.tablePrefix())
             .build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(llmClient)
             .model(modelSpec)
             .infrastructure(cluster.infrastructure())
             .approvalMode(ApprovalMode.SUSPEND)
             .concurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP)
             .tools(ArtifactToolkit.tools(cluster.artifactStore()))
             .tools(MemoryToolkit.tools(cluster.memoryStore()))
             .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(cluster.artifactStore(), 32_768))
             .build()) {
    // Serve requests with runtime and eventLog...
}
```

### Durable execution and multiple agents (`0.7.2`)

Keep the same `AgentDefinition` and client as in the [local refund example](../../openhusky-examples/src/main/java/dev/openhusky/examples/durable/DurableOrderRefundDemoServer.java). Replace `DurableInfrastructure.inMemory()` with `cluster.durableInfrastructure()` for JDBC.

```java
try (var cluster = JdbcCluster.builder(dataSource).tablePrefix("billing_")
             .sessionTablePrefix("billing_sessions_").build();
     var runtime = AgentRuntime.builder(billing).llmClient(llmClient)
             .infrastructure(cluster.durableInfrastructure()).approvalMode(ApprovalMode.SUSPEND).build();
     var worker = DurableTurnRuntime.builder(runtime).autoStart(true).build()) {
    // Serve requests and submit turns while the worker is running.
}
```

Both bundles borrow the cluster's stores. Close workers before their runtimes and close the cluster last. The data source remains caller-owned. The durable bundle also binds the turn store to the agent so inline writes to adopted sessions fail.

Use profiles and handoff for specialists within one business agent. Workers for independent agents must have separate queues, approvals, journals and session tables. On one data source, give each agent a unique `tablePrefix` and a unique `sessionTablePrefix` (defaults to its table prefix). The bundled SQL uses the default prefix. Provision matching table and index names for each namespace before deployment. Changing prefixes selects a new namespace and does not migrate data. Workers claim turns without filtering by `agentId`.

> **Advanced per-store tuning:** Individual store builders (`JdbcSessionLeaseManager.builder(...)`, `JdbcSessionStore.builder(...)`, `JdbcArtifactStore.builder(...)`, etc.) remain available when you need per-store overrides such as custom `maxObjectBytes`; when assembling `JdbcSessionStore` manually alongside `JdbcSessionLeaseManager`, always wire `.fencingGuard(leaseManager.fencingGuard())`.
>
> **MySQL / MariaDB timezone & upgrade guidance:**
> - **No shared-pool mutation:** OpenHusky never executes `SET SESSION time_zone` on borrowed connections, keeping shared connection pools untouched. On real MySQL / MariaDB servers, DB-clock queries (`clock == null`) use `UTC_TIMESTAMP(6)` directly.
> - **Consistent session timezone:** All pods sharing a MySQL database must use the same session timezone; UTC (`connectionTimeZone=%2B00:00&forceConnectionTimeZoneToSession=true` or server `--default-time-zone=+00:00`) is strongly recommended to prevent DST gaps and cross-pod drift.
> - **Rolling-upgrade prerequisite:** Zero-downtime mixed-version rolling upgrades from earlier OpenHusky releases are safe **only** when you have verified that legacy pods' JDBC `ResultSet.getTimestamp` decoding timezone agrees with the MySQL session timezone (i.e., legacy pods' `SELECT CURRENT_TIMESTAMP` decoded to real UTC `Instant.now()`, such as UTC JVM + UTC MySQL session, or Connector/J `connectionTimeZone=%2B00:00&forceConnectionTimeZoneToSession=true&preserveInstants=true`). Whenever that agreement is absent or unverified — including UTC MySQL sessions queried from a non-UTC JVM under Connector/J's default `connectionTimeZone=LOCAL`, or non-UTC MySQL sessions queried from a UTC JVM — **do not run old and new pods concurrently** (old and new clocks can diverge by hours and cause premature lease reclamation). Instead, perform a coordinated cutover: stop all old pods first, clear stale leases and reconcile any skewed `next_run_at`/`next_attempt_at`/`deadline_at` rows (converting existing `TIMESTAMP(6)` columns if migrating session timezone to UTC), and then start the upgraded pods together.

## Testing

```bash
./mvnw -B -ntp test -pl cluster/openhusky-cluster-jdbc
```

## Local All-In-One Dev with H2 File Mode

For local development and crash-recovery testing without installing PostgreSQL or MySQL, pair
`com.h2database:h2` file mode (`AUTO_SERVER=TRUE`) with `JdbcCluster.builder(ds).schemaAutoInit(true).build()`
and `InMemoryEventStreamLog` (single-JVM, zero cross-pod event polling):

```java
JdbcDataSource ds = new JdbcDataSource();
ds.setURL("jdbc:h2:file:./data/openhusky;AUTO_SERVER=TRUE");
ds.setUser("sa");
ds.setPassword("");

InMemoryEventStreamLog eventLog = new InMemoryEventStreamLog();
try (JdbcCluster cluster = JdbcCluster.builder(ds)
        .schemaAutoInit(true)
        .build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(llmClient)
             .model(modelSpec)
             .infrastructure(cluster.durableInfrastructure())
             .approvalMode(ApprovalMode.SUSPEND)
             .build();
     DurableTurnRuntime worker = DurableTurnRuntime.builder(runtime)
             .autoStart(true)
             .build();
     DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.attach(worker, eventLog)) {
    // Supports Direct, Durable (approval suspend, crash recovery, unknown-effect reconciliation),
    // schedules, subagents, artifacts, and memory across process restarts (.mv.db).
    // Switch to PostgreSQL/MySQL in production with zero application code changes.
}
```

## RFC-033 可恢复交互

生产库先按方言从 V5 升级到 `V6__openhusky_turn_interactions.sql`，再为同一队列的所有节点开启 `JdbcCluster.builder(ds).interactionsEnabled(true)` 和运行时交互配置。自定义前缀须同步修改迁移脚本。等待行与 Turn 关联，清理已完成任务时级联删除。降级前先排空等待、在途派发和待对账记录。详见[接入、验证与回滚指南](../../docs/guides/rfc-033-interactions-verification.md)。
