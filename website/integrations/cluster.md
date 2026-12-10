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
| `JdbcSessionStore` | `openhusky-session-jdbc` | Append-only tree `SessionStore` with optimistic concurrency (`StaleSessionWriteException`), atomic projection, and cursor queries. |
| `JdbcSessionLeaseManager` | `openhusky-cluster-jdbc` | Exclusive per-session fencing leases (`SessionLease`) preventing split-brain concurrent runs across Pods, with automatic renewal and expiry takeover. |
| `JdbcRunControlPlane` | `openhusky-cluster-jdbc` | Durable cross-Pod delivery of `Command.Steer`, `Command.FollowUp`, `Command.Abort`, and `Command.Inject` (`JdbcNudgeDispatcher` + optional PG `LISTEN`/`NOTIFY`). |
| `JdbcEventStreamLog` | `openhusky-cluster-jdbc` | Monotonic AG-UI SSE event log enabling cross-Pod `Last-Event-ID` reconnection (`JdbcEventStreamPoller`). |
| `JdbcScheduleStore` & `JdbcBackgroundTaskStore` | `openhusky-cluster-jdbc` | Distributed claim-leased cron/timer schedules and background subagent task state (`V2` / `V3` migrations). |
| `JdbcArtifactStore` & `JdbcMemoryStore` | `openhusky-cluster-jdbc` | Multi-Pod blob spill storage and cross-session tenant-isolated memory (`V4` migration). |
| `JdbcA2aTaskStore` | `openhusky-cluster-jdbc` | Persistent multi-Pod A2A task state store. |

## Wiring a Stateless Multi-Pod Runtime (Pure Java)

```java
import dev.openhusky.cluster.jdbc.*;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.session.jdbc.JdbcSessionStore;

JdbcSessionStore sessionStore = JdbcSessionStore.builder(dataSource)
        .schemaAutoInit(false) // Use Flyway/Liquibase migrations in production
        .build();

JdbcSessionLeaseManager leaseManager = JdbcSessionLeaseManager.builder(dataSource)
        .schemaAutoInit(false)
        .build();

JdbcRunControlPlane controlPlane = JdbcRunControlPlane.builder(dataSource)
        .pollInterval(Duration.ofMillis(200))
        .build();

JdbcArtifactStore artifactStore = JdbcArtifactStore.builder(dataSource).build();
JdbcMemoryStore memoryStore = JdbcMemoryStore.builder(dataSource).build();
JdbcEventStreamLog eventStreamLog = JdbcEventStreamLog.builder(dataSource)
        .pollInterval(Duration.ofMillis(100))
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .sessionStore(sessionStore)
        .leaseManager(leaseManager)
        .controlPlane(controlPlane)
        .leaseTtl(Duration.ofSeconds(30))
        .approvalMode(ApprovalMode.SUSPEND) // Release Pod thread & lease during human approvals
        .tools(ArtifactToolkit.tools(artifactStore))
        .tools(MemoryToolkit.tools(memoryStore))
        .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(artifactStore, 32_768))
        .build();
```

## Database Migrations (`V1–V4`)

Production deployments MUST keep `schemaAutoInit(false)` and apply the versioned SQL migration scripts bundled in the JARs via Flyway or Liquibase:

| Module | Classpath Location | Scripts |
| --- | --- | --- |
| `openhusky-session-jdbc` | `META-INF/openhusky/sql/{postgresql,mysql}/` | `V1__openhusky_session.sql` |
| `openhusky-cluster-jdbc` | `META-INF/openhusky/sql/{postgresql,mysql}/` | `V1__openhusky_cluster.sql`, `V2__openhusky_wakeup.sql`, `V3__openhusky_wakeup_counters.sql`, `V4__openhusky_artifacts_and_memory.sql` |

All table names support custom prefixes via `.tablePrefix("custom_")` (or `openhusky.cluster.table-prefix` in Spring Boot).

## Extensible `SqlDialect` SPI (`ServiceLoader`)

Beyond the built-in PostgreSQL, MySQL, and H2 dialects (`JdbcDialect`), OpenHusky `0.7.0` exposes `dev.openhusky.session.jdbc.SqlDialect` as a standard Java `ServiceLoader` SPI. Support Oracle, SQL Server, Dameng (DM), or OceanBase without modifying OpenHusky:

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
