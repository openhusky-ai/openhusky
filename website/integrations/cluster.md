# JDBC Multi-Pod Cluster (`openhusky-session-jdbc` & `openhusky-cluster-jdbc`)

OpenHusky runs **stateless, horizontally scalable Kubernetes clusters and durable execution queues** over plain JDBC (`DataSource`) — zero JPA/Hibernate, zero Redis, and zero external message brokers required. PostgreSQL 13+, MySQL 8.0/8.4+, and H2 work out of the box, and any other SQL engine plugs in via the `SqlDialect` `ServiceLoader` SPI.

::: tip One Unified Facade: `JdbcCluster`
Always prefer `JdbcCluster.builder(dataSource)` over wiring individual stores manually. `JdbcCluster` aligns `SqlDialect`, table prefixes, and `JdbcSessionLeaseManager.fencingGuard()` automatically across every store—preventing split-brain writes before the first session row is created.
:::

## Dependencies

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
    <!-- Pure JDBC append-only tree SessionStore -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-session-jdbc</artifactId>
    </dependency>
    <!-- Durable turn queue, journal, approvals, leases, control plane, event log, schedules, artifacts & memory -->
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

*(Optional adapters in `dev.openhusky.cluster.jdbc.agui` and `dev.openhusky.cluster.jdbc.a2a` activate automatically when `openhusky-agui` or `openhusky-a2a` is on the classpath.)*

## Cluster Stores & Coordination Primitives

| Component | Module | Responsibility |
| --- | --- | --- |
| `JdbcCluster` | `openhusky-cluster-jdbc` | Unified `AutoCloseable` facade lazily creating all JDBC stores from one `DataSource` with aligned dialect, table prefixes, DB-clock authority, and automatic `fencingGuard`. |
| `JdbcSessionStore` | `openhusky-session-jdbc` | Append-only session tree `SessionStore` with optimistic concurrency (`StaleSessionWriteException`), atomic projection, and cursor queries (`V1`). |
| `JdbcSessionLeaseManager` | `openhusky-cluster-jdbc` | Exclusive per-session fencing leases (`SessionLease`) with monotonic `fencing_token`, renewal, and stale-lease takeover (`V2`). |
| `JdbcRunControlPlane` | `openhusky-cluster-jdbc` | Durable cross-pod inbox for `STEER`, `FOLLOW_UP`, `ABORT`, and `INJECT` commands (`JdbcNudgeDispatcher` + optional PG `LISTEN`/`NOTIFY`) (`V2`/`V5`). |
| `JdbcTurnStore` | `openhusky-cluster-jdbc` | Durable FIFO turn queue (`openhusky_turns`, `openhusky_durable_session_queues`, `openhusky_tenant_quotas`) with dual-case `claimNextRunnable`, heartbeats, `ContinuationCheckpoint`, stale reclamation, and retention cleanup (`V5`). |
| `JdbcToolExecutionJournal` | `openhusky-cluster-jdbc` | Write-ahead tool execution journal (`openhusky_turn_tool_executions`) and immutable reconciliation audit log (`openhusky_turn_reconciliation_audit`) (`V5`). |
| `JdbcApprovalStore` | `openhusky-cluster-jdbc` | Unified idempotent HITL approval store (`openhusky_approvals`) backing `ApprovalMode.SUSPEND` and conflict guards (`V5`). |
| `JdbcScheduleStore` & `JdbcBackgroundTaskStore` | `openhusky-cluster-jdbc` | `FOR UPDATE SKIP LOCKED` cron/timer wakeups, wakeup quota locks, and async subagent task state (`V3`/`V5`). |
| `JdbcArtifactStore` & `JdbcMemoryStore` | `openhusky-cluster-jdbc` | Multi-pod tenant-isolated blob spill storage (`OutputOffloadToolInterceptor`) and long-term memory with GDPR erasure (`V4`). |
| `JdbcEventStreamLog` | `openhusky-cluster-jdbc` (`agui`) | Writer-fenced resumable SSE log (`openhusky_run_streams`, `openhusky_run_events`, `open_spans_json`) via `JdbcEventStreamPoller` (`V2`/`V5`). |
| `JdbcA2aTaskStore` | `openhusky-cluster-jdbc` (`a2a`) | Transactional row-locked A2A task persistence (`openhusky_a2a_tasks`) supporting `input-required` suspend/resume (`V2`). |

## Wiring a Multi-Pod Durable Runtime (Pure Java)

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
        .schemaAutoInit(false) // Use Flyway/Liquibase V1–V5 migrations in production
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
    // Serve traffic via AgUiJdkHttpHandler or Spring Boot...
}
```

## Official `V1`–`V5` PostgreSQL, MySQL & Generic Migrations

In production, keep `schemaAutoInit(false)` and run Flyway or Liquibase against **one** flat sibling dialect directory — **never** point Flyway at the parent `META-INF/openhusky/sql/` root, because recursive scanning would detect duplicate `V1`–`V5` versions across dialects:

| Dialect | Exact Classpath Directory | Scripts |
| --- | --- | --- |
| **PostgreSQL 13+** | `classpath:META-INF/openhusky/sql/postgresql` | `V1`–`V5` |
| **MySQL 8.0 / 8.4+** | `classpath:META-INF/openhusky/sql/mysql` | `V1`–`V5` |
| **Portable Generic / H2** | `classpath:META-INF/openhusky/sql/generic` | `V1`–`V5` |

| Migration File | Source Module | Tables & Schema Scope |
| --- | --- | --- |
| `V1__openhusky_session.sql` | `openhusky-session-jdbc` | `openhusky_sessions`, `openhusky_session_entries` (append-only entry tree + fencing epoch) |
| `V2__openhusky_cluster.sql` | `openhusky-cluster-jdbc` | `openhusky_session_leases`, `openhusky_control_commands`, `openhusky_run_streams`, `openhusky_run_events`, `openhusky_a2a_tasks` |
| `V3__openhusky_scheduling.sql` | `openhusky-cluster-jdbc` | `openhusky_background_tasks`, `openhusky_schedules`, autonomous wakeup counters, schedule quota serialization locks |
| `V4__openhusky_artifacts_and_memory.sql` | `openhusky-cluster-jdbc` | `openhusky_artifacts` (`BYTEA`/`LONGBLOB`), `openhusky_memories` |
| `V5__openhusky_durable_turns.sql` | `openhusky-cluster-jdbc` | `openhusky_tenant_quotas`, `openhusky_durable_session_queues`, `openhusky_turns`, `openhusky_turn_tool_executions`, `openhusky_approvals`, `openhusky_turn_reconciliation_audit`, plus `V2`/`V3` durable columns (`open_spans_json`, `writer_generation`, `incarnation`, `claim_state`) |

All table names support custom prefixes via `.tablePrefix("custom_")` (or `openhusky.cluster.table-prefix` in Spring Boot).

## Extensible `SqlDialect` SPI (`ServiceLoader`)

Beyond the built-in `JdbcDialect` presets (`POSTGRESQL`, `MYSQL`, `H2`), `dev.openhusky.session.jdbc.SqlDialect` is a standard `ServiceLoader` SPI for databases such as Oracle, SQL Server, Dameng (DM8), OceanBase, or KingbaseES:

1. Implement `SqlDialect` (`matches(productName, jdbcUrl)`, `priority()`, DDL type hooks, `appendLimitOffset(...)`, `appendForUpdateSkipLocked(...)`, `currentTimestampUtcSql()`, and `isDuplicateKeyException(SQLException)`).
2. Register the implementation class in `META-INF/services/dev.openhusky.session.jdbc.SqlDialect`.
3. `JdbcCluster`, `JdbcSessionStore`, and all cluster stores auto-detect it by `DatabaseMetaData` product name and priority, or accept it explicitly via `.dialect(myDialect)`.

## Production Clock, MySQL Timezone & Upgrade Rules

### 1. Database-Server UTC Clock Authority

When `clock == null` (the production default inside `JdbcCluster`), `JdbcSessionLeaseManager`, `JdbcTurnStore`, and `JdbcScheduleStore` use **database-server time** (`CURRENT_TIMESTAMP` on PostgreSQL, `UTC_TIMESTAMP(6)` on MySQL/MariaDB) for lease expiration, claim eligibility, and schedule wakeups—preventing split-brain lease reclamation even if Kubernetes node clocks drift.

### 2. MySQL Session Timezone & Connector/J Configuration

OpenHusky never executes `SET SESSION time_zone` on borrowed connections so shared pools remain untouched. On MySQL 8.0 / 8.4+ or MariaDB:

- Configure the server in UTC (`--default-time-zone=+00:00`), and ensure all pods share the exact same session timezone.
- Recommended Connector/J JDBC URL parameters:
  ```text
  jdbc:mysql://db-host:3306/openhusky?connectionTimeZone=SERVER&forceConnectionTimeZoneToSession=true
  ```
  *(Or explicitly lock UTC on the client session with `connectionTimeZone=%2B00:00&forceConnectionTimeZoneToSession=true&preserveInstants=true`.)*

### 3. Mixed-Version Rolling Upgrade Prerequisites

::: warning Coordinated Cutover Before `V5` or Timezone Changes
Do **not** run legacy pods concurrently alongside `V5` schema changes or mismatched MySQL session timezones—timestamp decoding divergence between legacy JVMs and `UTC_TIMESTAMP(6)` can cause premature lease expiration.
:::

Before upgrading an existing cluster to `0.7.2` + `V5`:
1. Drain and stop all legacy writers cleanly (`shutdownGracefully`).
2. Back up the database and verify MySQL Connector/J `connectionTimeZone` matches the server session timezone (clearing stale leases and reconciling any skewed `next_run_at`/`next_attempt_at`/`deadline_at` columns if migrating to UTC).
3. Apply `V1`–`V5` migrations for your dialect, then start the upgraded `0.7.2` pods together.

## Next Steps

- [Multi-Pod Deployment & Custom SPI](/durable/deployment) — Configure connection pool sizing, `SIGTERM` draining, and dedicated ingress vs. worker pools.
- [Crash Recovery Matrix](/durable/recovery) — Verify how rolling deploys and `kill -9` affect leased sessions and active turns.
- [AG-UI v1.0 Streaming](/integrations/ag-ui) — Pair `JdbcEventStreamLog` with `DurableAgUiStreamBridge` for resumable `Last-Event-ID` SSE.
- [Spring Boot Integration](/manual/spring-boot-integration) — Auto-configure `openhusky.cluster.*` and `openhusky.durable.*` in YAML.
