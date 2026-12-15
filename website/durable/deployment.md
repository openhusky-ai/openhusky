# Multi-Pod Deployment & Custom SPI

OpenHusky's durable runtime runs identically on a single laptop for development and across stateless Kubernetes pods backed by PostgreSQL or MySQL—or plugs into custom storage and external orchestrators through pure-Java SPIs.

## Three Deployment Tiers

### Tier 1: Single-Node Local Dev & Embedded Testing

For unit tests, CI, and local development:

- **In-memory durable stack**: Wire `InMemorySessionStore`, `InMemorySessionLeaseManager`, `InMemoryRunControlPlane`, `InMemoryApprovalStore`, `InMemoryTurnStore`, and `InMemoryToolExecutionJournal` (all included in `openhusky-core`, zero external dependencies).
- **Embedded H2 JDBC**: Use `JdbcCluster.builder(h2DataSource).schemaAutoInit(true).build()` with `jdbc:h2:mem:...;MODE=PostgreSQL` to exercise real SQL transactions and `V1`–`V5` tables in milliseconds.

::: info Note on `openhusky-session-sqlite`
`openhusky-session-sqlite` provides an embedded SQLite `SessionStore` for local single-node direct sessions (`openhusky.session.store=sqlite`). Distributed durable turn queues (`openhusky_turns`, `openhusky_turn_tool_executions`) live in `openhusky-cluster-jdbc` (PostgreSQL, MySQL, H2) or custom `TurnStore` SPI implementations.
:::

### Tier 2: Stateless Multi-Pod Kubernetes (PostgreSQL 16+ / MySQL 8.0/8.4+)

In production Kubernetes clusters, deploy stateless replicas backed by a shared PostgreSQL or MySQL database using `openhusky-session-jdbc` and `openhusky-cluster-jdbc`:

- **Combined API + Worker pods**: Default (`workerEnabled = true`). Every pod serves HTTP/SSE and polls `claimNextRunnable`.
- **Dedicated API Ingress vs. Worker pools**: Set `workerEnabled(false)` (or `openhusky.durable.worker-enabled: false`) on HTTP ingress pods so only isolated worker pods execute LLM calls and tools.

#### Official `V1`–`V5` SQL Migrations

In production, always set `schemaAutoInit(false)` and run Flyway or Liquibase against **one** flat sibling dialect directory (`classpath:META-INF/openhusky/sql/postgresql`, `classpath:META-INF/openhusky/sql/mysql`, or `classpath:META-INF/openhusky/sql/generic`—never the parent `META-INF/openhusky/sql/` root):

| Migration | Module | Tables & Purpose |
| --- | --- | --- |
| `V1__openhusky_session.sql` | `openhusky-session-jdbc` | `openhusky_sessions`, `openhusky_session_entries` (append-only tree + fencing epoch) |
| `V2__openhusky_cluster.sql` | `openhusky-cluster-jdbc` | `openhusky_session_leases`, `openhusky_control_commands`, `openhusky_run_streams`, `openhusky_run_events`, `openhusky_a2a_tasks` |
| `V3__openhusky_scheduling.sql` | `openhusky-cluster-jdbc` | `openhusky_background_tasks`, `openhusky_schedules`, wakeup quota locks |
| `V4__openhusky_artifacts_and_memory.sql` | `openhusky-cluster-jdbc` | `openhusky_artifacts`, `openhusky_memories` |
| `V5__openhusky_durable_turns.sql` | `openhusky-cluster-jdbc` | `openhusky_tenant_quotas`, `openhusky_durable_session_queues`, `openhusky_turns`, `openhusky_turn_tool_executions`, `openhusky_approvals`, `openhusky_turn_reconciliation_audit`, plus `V2`/`V3` durable columns |

### Tier 3: Custom Storage & External Orchestrator SPIs

`openhusky-core` has **zero** `java.sql.*` imports. Every persistence and execution seam is a pure-Java SPI:

| SPI | Responsibility |
| --- | --- |
| `TurnStore` | Atomic FIFO submission, dual-case `claimNextRunnable`, `renewHeartbeat`, `updateCheckpoint`, `suspend`, `yieldForShutdown`, `requeueForRetry`, `markTerminal`, `reclaimStaleRunning`, `requestCancel`, `recordApprovalAndResume`, `purgeTerminalTurns`, `queryMetrics`. |
| `ToolExecutionJournal` | Write-ahead `recordDispatched`, atomic `recordFinishedAtomic`, `casRetryApprovedToDispatched`, `recordOrMarkUnknown`, `flushPendingReconciledStatePatches`, `reconcile`. |
| `ApprovalStore` | Idempotent `recordDecision`, `tryRecordIfAbsent`, `markCancelledIfNotDecided`, `getDecision`, `markApplied`. |
| `SessionLeaseManager` / `RunControlPlane` / `EventStreamLog` | Exclusive lease fencing, two-phase `STEER`/`INJECT`/`ABORT`, and writer-fenced resumable event streaming. |
| `DurableExecutionBridge` | Narrow execution seam (`DurableExecutionBridge.forRuntime(runtime).executeTurn(request)`) for invoking OpenHusky's 11-phase engine directly from an external job scheduler or message-queue worker. |

## Production Database Operations

### 1. Database-Server UTC Clock Authority

When `clock == null` (the production default in `JdbcCluster`), `JdbcSessionLeaseManager`, `JdbcTurnStore`, and `JdbcScheduleStore` use authoritative **database-server time** (`CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)`), eliminating lease skew across pods even if container clocks drift.

### 2. MySQL Session Timezone & Connector/J Configuration

OpenHusky never executes `SET SESSION time_zone` on borrowed connections so shared pools remain untouched. On MySQL 8.0 / 8.4+:

- Configure your server in UTC (`--default-time-zone=+00:00`), and ensure all pods share the exact same session timezone.
- Recommended Connector/J JDBC URL parameters:
  ```text
  jdbc:mysql://db-host:3306/openhusky?connectionTimeZone=SERVER&forceConnectionTimeZoneToSession=true
  ```
  *(Or explicitly force UTC with `connectionTimeZone=%2B00:00&forceConnectionTimeZoneToSession=true&preserveInstants=true`.)*

### 3. Version Cutover Checklist

The development version renames four `ContinuationPhase` values. JDBC stores enum names directly, so workers can use the same V5 table layout and still disagree on checkpoint values. Use a fresh development database for the new names and keep the original database for rollback. Run only one naming version per queue.

::: warning Coordinated Cutover Before Schema V5 / Clock Changes
Do **not** run legacy pods concurrently with `V5` or mismatched MySQL session timezones—clock divergence between legacy JVM decoding and DB `UTC_TIMESTAMP(6)` can cause premature lease reclamation.
:::

Before upgrading an existing cluster:
1. Drain and stop all legacy writers cleanly (`shutdownGracefully`).
2. Back up the database before applying `V5__openhusky_durable_turns.sql`.
3. Verify MySQL Connector/J `connectionTimeZone` agrees with the server session timezone (and clear any stale leases or skewed `next_run_at`/`next_attempt_at`/`deadline_at` rows if migrating timezones to UTC).
4. Apply the unified `V1`–`V5` migrations for your dialect, then roll out pods of the same version together.

### 4. Connection Pool Sizing, `SIGTERM` Draining & OTel Metrics

- **HikariCP Pool Sizing**: Size `maximumPoolSize` above `maxConcurrentTurns` plus background loops (`heartbeat`, `reaper`, `cleanup`, `RunControlPlane` pollers, and `EventStreamLog` tailers). A safe baseline is `maxConcurrentTurns + 16` connections per pod.
- **Graceful `SIGTERM` Draining**: On shutdown, `DurableTurnRuntime.shutdownGracefully(Duration.ofSeconds(15))` (wired automatically via `SmartLifecycle` in Spring Boot using `openhusky.durable.graceful-shutdown-timeout`) stops claiming new work, signals active turns with `AbortCause.COOPERATIVE_YIELD`, releases leases, and awaits clean exit. Set Kubernetes `terminationGracePeriodSeconds` comfortably higher (e.g., `30s`–`45s`).
- **Observability (`openhusky-otel`)**: `OpenHuskyOtel.durableTurnObserver(openTelemetry, config, turnStore)` records spans and low-cardinality metrics—including four shared-store gauges under `openhusky.durable.turns.*` (`unknown_effects.active`, `approvals.suspended`, `cleanup_backlog`, `oldest_suspension_age_ms`). Because these gauges query the shared `TurnStore`, do not sum them across pod replicas.

::: code-group

```yaml [Spring Boot Production Profile]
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

```java [Pure-JDK Graceful Shutdown Hook]
Runtime.getRuntime().addShutdownHook(new Thread(() -> {
    boolean clean = durableRuntime.shutdownGracefully(Duration.ofSeconds(15));
    durableRuntime.close();
    cluster.close();
}, "openhusky-shutdown"));
```

:::

## Next Steps

- [End-to-End Demo](/durable/demo) — Run `DurableOrderRefundDemoServer` locally and test cross-pod failures.
- [Crash Recovery Matrix](/durable/recovery) — Verify how rolling deploys and `kill -9` affect active turns.
- [Spring Boot Configuration](/reference/configuration) — Full reference of `openhusky.durable.*` and `openhusky.cluster.*` properties.
