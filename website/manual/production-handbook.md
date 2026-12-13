# Going to Production: Operations & SRE Handbook

This handbook is your production readiness guide for OpenHusky `0.7.2` — covering single-node SQLite vs. multi-pod PostgreSQL/MySQL (`V1–V5` migrations), DB UTC clock authority & MySQL Connector/J timezone parameters, mixed-version rolling upgrade cutover rules, Kubernetes `SIGTERM` cooperative drain, HikariCP pool sizing, OTel core + durable PromQL alerts, fail-closed DevUI guards, and cost/latency tuning.

## 1. Choosing Your Persistence Tier & Readiness Checklist

- **Single-node local/CLI/desktop (`openhusky-session-sqlite`)**: Use `SqliteSessionStore` (`openhusky.session.store=sqlite`) for direct sessions on a single JVM. Distributed durable turn queues (`openhusky_turns`, `openhusky_turn_tool_executions`) live in `openhusky-cluster-jdbc` (PostgreSQL, MySQL, H2) or custom `TurnStore` SPI implementations.
- **Multi-Pod Stateless Kubernetes (`openhusky-session-jdbc` + `openhusky-cluster-jdbc`)**: Use PostgreSQL 13+ or MySQL 8.0/8.4+ with `openhusky.cluster.mode=jdbc` and `openhusky.durable.enabled=true` (when crash-resilient turn queues are needed).

| Area | Production Setting | Why It Matters |
| --- | --- | --- |
| **Runtime JVM** | JDK 21 LTS+ | Enables native Virtual Threads via `HuskyExecutors` with zero thread-pool starvation during SSE streaming and durable worker I/O. |
| **Cluster & Durable** | `cluster.mode=jdbc`, `durable.enabled=true` | Activates `JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcEventStreamLog`, `JdbcTurnStore`, `JdbcToolExecutionJournal`, and `JdbcApprovalStore`. |
| **HITL Mode** | `cluster.approval-mode=suspend` | Releases worker threads and fencing leases while waiting on humans; any Pod resumes the approval via `openhusky_approvals`. |
| **Schema Auto-Init** | `schema-auto-init=false` | Keep DDL strictly under Flyway/Liquibase change control (`V1–V5`). |
| **DB Clock Authority** | Keep `clock == null` in `JdbcCluster` | Forces lease expiry, durable heartbeats, and schedule claims onto DB `CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)` instead of pod wall clocks. |
| **Auth & DevUI Gates** | `agui.mvc.allow-anonymous=false`, `a2a.allow-anonymous=false`, `devui.enabled=false` | Enforces fail-closed auth on all HTTP routes and keeps DevUI disabled in production (loopback-only even when enabled). |
| **Disconnect Policy** | `agui.mvc.disconnect-policy=detach` | Allows mobile/browser clients behind ingress proxies to drop and reconnect with `Last-Event-ID` without killing the active run. |
| **Graceful Drain** | `durable.graceful-shutdown-timeout=15s` + K8s `terminationGracePeriodSeconds: 45` | Signals `AbortCause.COOPERATIVE_YIELD` at step boundaries without burning `recoveryAttempts`. |

## 2. PostgreSQL & MySQL `V1–V5` Migrations (Flyway / Liquibase)

OpenHusky bundles unified, collision-free `V1`–`V5` DDL scripts inside `openhusky-session-jdbc` and `openhusky-cluster-jdbc` across three flat sibling dialect directories:

- `classpath:META-INF/openhusky/sql/postgresql` (PostgreSQL 13+)
- `classpath:META-INF/openhusky/sql/mysql` (MySQL 8.0 / 8.4+)
- `classpath:META-INF/openhusky/sql/generic` (portable standard SQL / H2)

::: warning Configure ONE Dialect Subdirectory Only
Always configure **one** flat dialect subdirectory in Flyway — **never** the parent `classpath:META-INF/openhusky/sql` root (Flyway scans recursively and would collide across sibling dialects). Keep `openhusky.cluster.schema-auto-init=false` and `openhusky.session.jdbc.schema-auto-init=false` in production.
:::

| Script | Module | Tables & Columns Created |
| --- | --- | --- |
| `V1__openhusky_session.sql` | `openhusky-session-jdbc` | `openhusky_sessions`, `openhusky_session_entries` (append-only entry tree + fencing epoch). |
| `V2__openhusky_cluster.sql` | `openhusky-cluster-jdbc` | `openhusky_session_leases`, `openhusky_control_commands`, `openhusky_run_streams`, `openhusky_run_events`, `openhusky_a2a_tasks`. |
| `V3__openhusky_scheduling.sql` | `openhusky-cluster-jdbc` | `openhusky_background_tasks`, `openhusky_schedules`, autonomous wakeup counters, schedule quota serialization locks. |
| `V4__openhusky_artifacts_and_memory.sql` | `openhusky-cluster-jdbc` | `openhusky_artifacts`, `openhusky_memories`. |
| `V5__openhusky_durable_turns.sql` | `openhusky-cluster-jdbc` | `openhusky_tenant_quotas`, `openhusky_durable_session_queues`, `openhusky_turns`, `openhusky_turn_tool_executions`, `openhusky_approvals`, `openhusky_turn_reconciliation_audit`, plus `V2`/`V3` durable columns (`open_spans_json`, `writer_generation`, `incarnation`, `claim_state`). |

```yaml
spring:
  flyway:
    enabled: true
    locations:
      - classpath:db/migration
      # Select ONE dialect subdirectory: postgresql, mysql, or generic
      - classpath:META-INF/openhusky/sql/postgresql
```

Schedule periodic cleanup jobs for artifacts and memories (`artifactStore.deleteExpired(Instant.now())`, `memoryStore.deleteExpired(Instant.now())`); `DurableTurnRuntime` automatically runs terminal turn retention cleanup (`cleanup-interval: 5m`, `turn-retention: 7d`) and `DurableAgUiStreamBridge.purgeStaleUnterminated(...)` handles abandoned streams.

## 3. DB UTC Clock, MySQL Connector/J Params & Rolling Upgrades

### Database UTC Clock & MySQL / MariaDB Configuration

When `clock == null` (the production default in `JdbcCluster`), `JdbcSessionLeaseManager`, `JdbcTurnStore`, and `JdbcScheduleStore` use authoritative **database-server time** (`CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)`), preventing lease skew across pods even if container clocks drift.

OpenHusky **never** executes `SET SESSION time_zone` on borrowed connections so shared pools remain untouched. On real MySQL 8.0/8.4+ or MariaDB deployments:

1. Configure the database server in UTC (`--default-time-zone=+00:00`) and ensure every pod shares the exact same session timezone.
2. Configure Connector/J JDBC URL parameters explicitly:
   ```text
   jdbc:mysql://db-host:3306/openhusky?connectionTimeZone=SERVER&forceConnectionTimeZoneToSession=true
   ```
   *(Or explicitly force UTC with `connectionTimeZone=%2B00:00&forceConnectionTimeZoneToSession=true&preserveInstants=true`.)*

### Mixed-Version Rolling Upgrade Cutover Rules

::: danger Coordinated Cutover Required for `V5` or Timezone Alignment
Zero-downtime mixed-version rolling upgrades from earlier OpenHusky releases are safe **only** when legacy pods' JDBC `ResultSet.getTimestamp` decoding timezone agrees with the MySQL session timezone (for example, UTC JVM + UTC MySQL session, or Connector/J `connectionTimeZone=%2B00:00&forceConnectionTimeZoneToSession=true&preserveInstants=true`) **and** the schema is already compatible. Whenever that timezone agreement is absent or unverified—or when upgrading across `V5__openhusky_durable_turns.sql`—**do not run old and new pods concurrently**. Clock divergence can cause premature lease reclamation.
:::

Perform a clean coordinated cutover instead:
1. Drain and stop all legacy pods cleanly (`shutdownGracefully`).
2. Back up the database and apply `V5__openhusky_durable_turns.sql` (plus any earlier pending `V1–V4` migrations).
3. Clear stale leases and reconcile any skewed `next_run_at`, `next_attempt_at`, or `deadline_at` timestamps if migrating session timezones to UTC.
4. Start the upgraded `0.7.2` pods together.

## 4. Extending `SqlDialect` for Enterprise Databases

To run OpenHusky's JDBC session & cluster stack on **Oracle, SQL Server, Dameng (DM), or OceanBase**:

1. Implement `dev.openhusky.session.jdbc.SqlDialect` (override `name()`, `matches(productName, jdbcUrl)`, `priority()`, DDL column types, `appendLimitOffset(...)`, `appendForUpdateSkipLocked(...)`, `currentTimestampUtcSql()`, and `isDuplicateKeyException(SQLException)`).
2. Publish your implementation in `META-INF/services/dev.openhusky.session.jdbc.SqlDialect`.
3. Provision matching `V1–V5` DDL scripts via Flyway/Liquibase for your database.

## 5. Kubernetes `SIGTERM` Cooperative Drain & Pool Sizing

### Cooperative `SIGTERM` Drain (`COOPERATIVE_YIELD`)

When Kubernetes sends `SIGTERM`, `OpenHuskyDurableLifecycle` (`SmartLifecycle`) and `DurableTurnRuntime.shutdownGracefully(gracefulShutdownTimeout)`:
1. Immediately stop claiming new turns (`RuntimeShuttingDownException` → HTTP `503` for new direct runs).
2. Signal active workers with `AbortCause.COOPERATIVE_YIELD`. Active turns pause cleanly at the next step boundary, persist `ContinuationCheckpoint`, increment `yield_count` **without** burning `recoveryAttempts`, advance `fencing_token + 1`, and release leases via `releaseAllForOwner(instanceId)`.
3. Ensure Kubernetes `terminationGracePeriodSeconds` is comfortably larger than `spring.lifecycle.timeout-per-shutdown-phase` and `openhusky.durable.graceful-shutdown-timeout`:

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
# Kubernetes Deployment
spec:
  terminationGracePeriodSeconds: 45
  containers:
    - name: agent-service
      lifecycle:
        preStop:
          exec:
            command: ["sh", "-c", "sleep 5"] # Allow Endpoints removal before draining
```

### HikariCP Connection Pool Sizing

Each worker pod runs `maxConcurrentTurns` parallel workers plus background loops (unified lease+turn heartbeat, stale reaper, retention cleanup, `JdbcRunControlPlane` poller, and `JdbcEventStreamLog` SSE tailers). Size HikariCP `maximumPoolSize` comfortably above worker concurrency:

- **Recommended baseline**: `maximumPoolSize >= maxConcurrentTurns + 16` per pod (e.g., `32` connections when `maxConcurrentTurns = 16`).
- On PostgreSQL clusters with many idle pods, configure `JdbcCluster.Builder#pgNotifyChannel(...)` to reduce `JdbcRunControlPlane` polling traffic.

## 6. OTel Core & Durable Metrics / Alerts

Both `openhusky-otel` and Spring Boot's Micrometer bridge (`/actuator/prometheus`) emit low-cardinality core metrics, and `OtelDurableTurnObserver` adds durable turn telemetry & shared-store gauges:

```text
# 1. P95 Time-To-First-Token (TTFT)
histogram_quantile(0.95,
  sum by (le, gen_ai_provider_name, gen_ai_request_model) (
    rate(gen_ai_client_operation_time_to_first_chunk_seconds_bucket[5m])
  )
)

# 2. Prompt Cache Hit Ratio
sum(rate(gen_ai_client_token_usage_tokens_sum{gen_ai_token_type="cache_read"}[15m]))
/
clamp_min(sum(rate(gen_ai_client_token_usage_tokens_sum{gen_ai_token_type=~"input|cache_read"}[15m])), 1)

# 3. Durable Unknown-Effect Alert (Page SRE immediately if > 0!)
max(openhusky_durable_turns_unknown_effects_active) > 0

# 4. Suspended HITL Approvals Backlog & Oldest Suspension Age
max(openhusky_durable_turns_approvals_suspended)
max(openhusky_durable_turns_oldest_suspension_age_ms) > 3600000

# 5. Stale Writer Rejections (Indicates GC pauses or leaseTtl too tight)
sum(rate(openhusky_durable_turns_stale_writer_rejected_total[5m])) > 0

# 6. Crash Recovery Rate & Queue Wait P95
sum(rate(openhusky_durable_turns_recovered_total[5m]))
histogram_quantile(0.95, sum by (le) (rate(openhusky_durable_turns_queue_age_ms_bucket[5m])))

# 7. Tool Error Rate, Quota Denials & Doom Loops
sum by (gen_ai_agent_name, gen_ai_tool_name) (rate(openhusky_tool_calls_total{openhusky_tool_outcome="error"}[5m]))
sum by (gen_ai_agent_name, openhusky_quota_type) (rate(openhusky_quota_exceeded_count_total[5m]))
increase(openhusky_guardrail_doom_loop_count_total[10m]) > 0
```

::: warning Do Not `sum()` Shared-Store Durable Gauges Across Pods
`openhusky.durable.turns.unknown_effects.active`, `openhusky.durable.turns.approvals.suspended`, `openhusky.durable.turns.cleanup_backlog`, and `openhusky.durable.turns.oldest_suspension_age_ms` query the shared `TurnStore` from each pod. Always aggregate them with `max(...)` or `avg(...)` in PromQL — never `sum(...)`.
:::

## 7. Fail-Closed DevUI Guard in Production

Keep `openhusky.devui.enabled=false` (the default) in production. In staging environments where remote inspection is required:
- Set `openhusky.devui.allow-remote: true` and `openhusky.devui.read-only: true` (blocks all mutating routes with `403`).
- Register a `SpringDevUiPrincipalResolver` bean requiring an SRE role; without it, startup fails unless `allow-anonymous-remote=true` is explicitly set.

## 8. Cost & Latency Optimization Playbook

1. **Maximize Prompt Caching (`CacheRetention.SHORT` / `LONG`)**: Keep your system prompt deterministic and cache-stable; use on-demand `MemoryToolkit` (`memory_recall`) and progressive `SkillToolkit` (`load_skill`) instead of mutating the system prompt on every turn.
2. **Overlap Tool I/O in Direct Mode (`eagerToolExecution(true)`)**: Mark side-effect-free tools as `ToolExecutionMode.PARALLEL_SAFE` and enable `eagerToolExecution(true)` for interactive low-latency direct runs.
3. **Eliminate Redundant UI Summary Turns (`endsTurnOnSuccess = true`)**: Mark card-rendering tools with `endsTurnOnSuccess = true` to avoid an extra LLM round-trip.
4. **Spill Heavy Payloads (`OutputOffloadToolInterceptor`)**: Offload tool outputs exceeding `16–32 KiB` to `JdbcArtifactStore` so giant JSON payloads do not bloat subsequent steps or `openhusky_turns` checkpoints.
5. **Enforce Hard Ceilings**: Keep `doomLoopGuardEnabled = true`, configure `maxStepsPerTurn`, `maxTotalTokensPerRun`, `maxRunDuration`, `QuotaPolicy`, and `TurnQuotas`.

## Next Steps

- [Testing & Troubleshooting Manual](/manual/testing-and-troubleshooting) — Offline testing strategies, fault injection, and full error/troubleshooting runbooks.
- [Multi-Pod Deployment & SPI](/durable/deployment) — Tiered deployment overview and SPI contracts.
- [OpenTelemetry GenAI & Metrics](/integrations/otel) — Full attribute table for core and durable OTel telemetry.
