# Multi-Pod Cluster & JDBC (`openhusky-session-jdbc` & `openhusky-cluster-jdbc`)

OpenHusky runs **stateless, horizontally scalable multi-Pod Kubernetes clusters** using only plain JDBC (`DataSource`) — zero Spring Data, zero JPA/Hibernate, zero Redis required. PostgreSQL and MySQL work out of the box, and any other SQL database plugs in cleanly via the `SqlDialect` `ServiceLoader` SPI.

## Maven Dependencies

```xml
<dependencies>
    <!-- Pure JDBC append-only tree SessionStore -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-session-jdbc</artifactId>
    </dependency>
    <!-- Fencing leases, RunControlPlane, EventStreamLog, Schedule/Subagent/Artifact/Memory JDBC stores -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-cluster-jdbc</artifactId>
    </dependency>
</dependencies>
```

## Architecture Components

| Component | Module | Responsibility |
| --- | --- | --- |
| `JdbcCluster` | `openhusky-cluster-jdbc` | Recommended unified `AutoCloseable` facade wiring `JdbcSessionStore` (with automatic `fencingGuard`), `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, and the schedule/background-task/artifact/memory stores from a single `DataSource`. |
| `JdbcSessionStore` | `openhusky-session-jdbc` | Append-only tree `SessionStore` with optimistic concurrency (`StaleSessionWriteException`), atomic projection, and cursor queries. |
| `JdbcSessionLeaseManager` | `openhusky-cluster-jdbc` | Exclusive per-session fencing leases (`SessionLease`) preventing split-brain concurrent runs across Pods, with automatic renewal and expiry takeover. |
| `JdbcRunControlPlane` | `openhusky-cluster-jdbc` | Durable cross-Pod delivery of `Command.Steer`, `Command.FollowUp`, `Command.Abort`, and `Command.Inject` (`JdbcNudgeDispatcher` + optional PG `LISTEN`/`NOTIFY`). |
| `JdbcEventStreamLog` | `openhusky-cluster-jdbc` | Monotonic AG-UI SSE event log enabling cross-Pod `Last-Event-ID` reconnection (`JdbcEventStreamPoller`). |
| `JdbcScheduleStore` & `JdbcBackgroundTaskStore` | `openhusky-cluster-jdbc` | Distributed claim-leased cron/timer schedules, wakeup counters, quota locks, and background subagent task state (`V3` migration). |
| `JdbcArtifactStore` & `JdbcMemoryStore` | `openhusky-cluster-jdbc` | Multi-Pod blob spill storage and cross-session tenant-isolated memory (`V4` migration). |
| `JdbcA2aTaskStore` | `openhusky-cluster-jdbc` | Persistent multi-Pod A2A task state store. |

## Wiring a Stateless Multi-Pod Runtime (Pure Java)

`JdbcCluster` is the recommended entry point for pure-JDK assembly: it wires `JdbcSessionStore` with `leaseManager.fencingGuard()` automatically, aligns dialect and table prefixes across all stores, initializes optional stores lazily, and shuts down the control plane cleanly on `close()`.

```java
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.memory.MemoryToolkit;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;

try (JdbcCluster cluster = JdbcCluster.builder(dataSource)
        .schemaAutoInit(false) // Use Flyway/Liquibase migrations in production
        .controlPollInterval(Duration.ofMillis(200))
        .build();
     JdbcEventStreamLog eventStreamLog = JdbcEventStreamLog.builder(cluster.dataSource())
             .dialect(cluster.dialect())
             .tablePrefix(cluster.tablePrefix())
             .pollInterval(Duration.ofMillis(100))
             .build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(client)
             .model(model)
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .leaseTtl(Duration.ofSeconds(30))
             .approvalMode(ApprovalMode.SUSPEND) // Release Pod thread & lease during human approvals
             .tools(ArtifactToolkit.tools(cluster.artifactStore()))
             .tools(MemoryToolkit.tools(cluster.memoryStore()))
             .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(cluster.artifactStore(), 32_768))
             .build()) {
    // Serve traffic with runtime & eventStreamLog...
}
```

::: info Advanced Per-Store Tuning
Individual store builders (`JdbcSessionLeaseManager.builder(...)`, `JdbcSessionStore.builder(...)`, `JdbcArtifactStore.builder(...)`, etc.) remain available if you need per-store options such as custom `maxObjectBytes` or separate data sources. When constructing `JdbcSessionStore` manually alongside `JdbcSessionLeaseManager`, always attach `.fencingGuard(leaseManager.fencingGuard())`.
:::

## Database Migrations (`V1–V4`)

Production deployments MUST keep `schemaAutoInit(false)` and apply the unified, collision-free `V1`–`V4` SQL migration scripts bundled in the JARs via Flyway or Liquibase. Choose **one** of the three flat sibling dialect directories (`classpath:META-INF/openhusky/sql/postgresql`, `classpath:META-INF/openhusky/sql/mysql`, or `classpath:META-INF/openhusky/sql/generic`) — **never** point Flyway at the parent `META-INF/openhusky/sql/` root, because recursive scanning would load duplicate `V1`–`V4` versions across dialects:

| Module | Classpath Location | Scripts |
| --- | --- | --- |
| `openhusky-session-jdbc` | `META-INF/openhusky/sql/{postgresql,mysql,generic}/` | `V1__openhusky_session.sql` |
| `openhusky-cluster-jdbc` | `META-INF/openhusky/sql/{postgresql,mysql,generic}/` | `V2__openhusky_cluster.sql`, `V3__openhusky_scheduling.sql`, `V4__openhusky_artifacts_and_memory.sql` |

All table names support custom prefixes via `.tablePrefix("custom_")` (or `openhusky.cluster.table-prefix` in Spring Boot).

## Extensible `SqlDialect` SPI (`ServiceLoader`)

Beyond the built-in PostgreSQL, MySQL, and H2 dialects (`JdbcDialect`), OpenHusky `0.7.1` exposes `dev.openhusky.session.jdbc.SqlDialect` as a standard Java `ServiceLoader` SPI. Support Oracle, SQL Server, Dameng (DM), or OceanBase without modifying OpenHusky:

1. Implement `SqlDialect` (overriding DDL types like `longTextTypeSql()`, `binaryTypeSql()`, `booleanTypeSql()`, pagination `appendLimitOffset(...)`, row locking `appendForUpdateSkipLocked(...)`, and `isDuplicateKeyException(SQLException)`).
2. Register your class in `META-INF/services/dev.openhusky.session.jdbc.SqlDialect`.
3. `JdbcSessionStore` and all `openhusky-cluster-jdbc` stores auto-detect it by `DatabaseMetaData` product name and `priority()`, or accept it explicitly via `.dialect(myDialect)`.

::: tip Graceful Kubernetes Drain (`SIGTERM`)
Call `runtime.shutdownGracefully(Duration.ofSeconds(15))` on `SIGTERM` (wired automatically by `openhusky-spring-boot-starter` via `openhusky.cluster.graceful-shutdown-timeout`) so active runs finish their current step cleanly and release leases before Pod termination.
:::

## Next Steps

- [Production Handbook](/manual/production-handbook) — Kubernetes deployment checklist, Flyway setup, and `SIGTERM` drain tuning.
- [Spring Boot Integration](/manual/spring-boot-integration) — Enable standalone `session.store=jdbc` or full `cluster.mode=jdbc` in YAML.
- [AG-UI v1.0 Streaming](/integrations/ag-ui) — Combine `JdbcEventStreamLog` with resumable `Last-Event-ID` SSE streams.
