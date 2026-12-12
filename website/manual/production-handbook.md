# Production Operations & SRE Handbook

This handbook covers running OpenHusky `0.7.0` reliably at scale: Kubernetes multi-Pod checklists, Flyway/Liquibase `V1–V4` migrations, extending `SqlDialect` for enterprise databases, `SIGTERM` graceful drain, PromQL / Grafana alerting across all 13 metrics, and systematic latency & token-cost optimization.

## 1. Kubernetes Multi-Pod Readiness Checklist

| Area | Production Setting | Why It Matters |
| --- | --- | --- |
| **Runtime JVM** | JDK 21 LTS+ | Automatically enables native Virtual Threads via `HuskyExecutors` with zero thread-pool starvation during SSE streaming. |
| **Cluster Mode** | `openhusky.cluster.mode=jdbc` | Enables `JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, and `JdbcEventStreamLog` across stateless Pods. |
| **HITL Mode** | `openhusky.cluster.approval-mode=suspend` | Releases Pod threads and fencing leases while waiting on humans (minutes/hours); any Pod resumes the approval. |
| **Schema Auto-Init** | `schema-auto-init=false` | Keep DDL strictly under Flyway/Liquibase change control (`V1–V4`). |
| **Artifact & Memory** | `artifact.store=jdbc`, `memory.store=jdbc` | Avoids losing offloaded tool artifacts or user memory on ephemeral Pod local disks. |
| **Auth Gates** | `agui.mvc.allow-anonymous=false`, `a2a.allow-anonymous=false`, `devui.enabled=false` | Enforces fail-closed auth on all HTTP routes and disables DevUI in production. |
| **Disconnect Policy** | `agui.mvc.disconnect-policy=detach` | Allows mobile/browser clients behind ingress proxies to drop and reconnect with `Last-Event-ID` without killing the active run. |
| **Graceful Drain** | `cluster.graceful-shutdown-timeout=15s` + K8s `terminationGracePeriodSeconds: 30` | Finishes active steps cleanly and releases leases on `SIGTERM`. |

## 2. PostgreSQL & MySQL `V1–V4` Migrations (Flyway / Liquibase)

OpenHusky bundles tested, idempotent DDL scripts directly inside `openhusky-session-jdbc` and `openhusky-cluster-jdbc` using a single unified, collision-free `V1`–`V4` sequence across three flat sibling dialect directories:

- `classpath:META-INF/openhusky/sql/postgresql` (PostgreSQL 14+)
- `classpath:META-INF/openhusky/sql/mysql` (MySQL 8.0+)
- `classpath:META-INF/openhusky/sql/generic` (portable standard SQL / H2)

> **Important:** Always configure **one** dialect subdirectory in Flyway — **never** the parent `classpath:META-INF/openhusky/sql` root (Flyway scans recursively and would collide across sibling dialects).

| Script | Module | Tables Created |
| --- | --- | --- |
| `V1__openhusky_session.sql` | `openhusky-session-jdbc` | Session headers & append-only tree entries. |
| `V2__openhusky_cluster.sql` | `openhusky-cluster-jdbc` | Fencing leases, control plane commands, approval claims, AG-UI event stream log, A2A tasks. |
| `V3__openhusky_scheduling.sql` | `openhusky-cluster-jdbc` | Background subagent tasks, durable schedules, autonomous wakeup circuit-breaker counters, and schedule quota serialization locks. |
| `V4__openhusky_artifacts_and_memory.sql` | `openhusky-cluster-jdbc` | `JdbcArtifactStore` blobs/metadata & `JdbcMemoryStore` records. |

### Flyway Configuration Example (PostgreSQL)

Point Flyway directly at a single dialect classpath subdirectory (or copy the scripts into `src/main/resources/db/migration/` and renumber if your app already uses `V1..V4`):

```yaml
spring:
  flyway:
    enabled: true
    locations:
      - classpath:db/migration
      # Select ONE dialect subdirectory: postgresql, mysql, or generic (never the parent sql/ root)
      - classpath:META-INF/openhusky/sql/postgresql
```

Schedule periodic cleanup jobs (e.g., Spring `@Scheduled` or K8s `CronJob`) to purge expired records:
- `artifactStore.deleteExpired(Instant.now())`
- `memoryStore.deleteExpired(Instant.now())`

## 3. Extending `SqlDialect` for Enterprise Databases

To run OpenHusky's JDBC session & cluster stack on **Oracle, SQL Server, Dameng (DM), or OceanBase**:

1. Implement `dev.openhusky.session.jdbc.SqlDialect` (override `name()`, `matches(DatabaseMetaData)`, `priority()`, DDL column types, `appendLimitOffset(...)`, `appendForUpdateSkipLocked(...)`, and `isDuplicateKeyException(SQLException)`).
2. Publish your implementation in `META-INF/services/dev.openhusky.session.jdbc.SqlDialect`.
3. Provision matching `V1–V4` DDL scripts via Flyway/Liquibase for your database.

`JdbcSessionStore` and all `openhusky-cluster-jdbc` stores automatically discover your `SqlDialect` via `ServiceLoader` (higher `priority()` wins).

## 4. `SIGTERM` Graceful Drain in Kubernetes

Configure Kubernetes `terminationGracePeriodSeconds` slightly above `openhusky.cluster.graceful-shutdown-timeout` so active runs complete their current step cleanly before the container exits:

```yaml
spec:
  terminationGracePeriodSeconds: 30
  containers:
    - name: agent-service
      lifecycle:
        preStop:
          exec:
            command: ["sh", "-c", "sleep 3"] # Allow Service endpoints to stop sending new requests
```

In pure Java without Spring Boot, register a JVM shutdown hook calling `runtime.shutdownGracefully(Duration.ofSeconds(15))` followed by `runtime.close()`. New runs immediately receive `RuntimeShuttingDownException` (mapped to HTTP `503 Service Unavailable`) while in-flight runs finish their current step boundary and release leases.

## 5. PromQL & Grafana Alerts (13 Low-Cardinality Metrics)

Every metric below is emitted identically by `openhusky-otel` and Spring Boot's Micrometer bridge (`/actuator/prometheus`):

```text
# 1. P95 Time-To-First-Token (TTFT) by provider & model
histogram_quantile(0.95,
  sum by (le, gen_ai_provider_name, gen_ai_request_model) (
    rate(gen_ai_client_operation_time_to_first_chunk_seconds_bucket[5m])
  )
)

# 2. Prompt Cache Hit Ratio (higher = lower cost & faster TTFT)
sum(rate(gen_ai_client_token_usage_tokens_sum{gen_ai_token_type="cache_read"}[15m]))
/
clamp_min(
  sum(rate(gen_ai_client_token_usage_tokens_sum{gen_ai_token_type=~"input|cache_read"}[15m])),
  1
)

# 3. Tool Error Rate by agent & tool
sum by (gen_ai_agent_name, gen_ai_tool_name) (rate(openhusky_tool_calls_total{openhusky_tool_outcome="error"}[5m]))
/
clamp_min(sum by (gen_ai_agent_name, gen_ai_tool_name) (rate(openhusky_tool_calls_total[5m])), 0.001)

# 4. Run Failure / Quota / Guardrail Anomalies
sum by (gen_ai_agent_name, openhusky_termination_reason) (rate(openhusky_run_completed_total[5m]))
sum by (gen_ai_agent_name, openhusky_quota_type) (rate(openhusky_quota_exceeded_count_total[5m]))
sum by (gen_ai_agent_name, openhusky_guardrail_name, openhusky_guardrail_action) (rate(openhusky_guardrail_triggered_count_total[5m]))

# 5. Stalled HITL Approvals & Doom Loops
max by (gen_ai_agent_name, gen_ai_tool_name) (openhusky_hitl_approvals_pending)
increase(openhusky_guardrail_doom_loop_count_total[10m]) > 0
```

## 6. Cost & Latency Optimization Playbook

1. **Maximize Prompt Caching (`CacheRetention.SHORT` / `LONG`)**: Keep your system prompt deterministic and cache-stable! Use on-demand `MemoryToolkit` (`memory_recall`) and progressive `SkillToolkit` (`load_skill`) instead of mutating the system prompt on every turn.
2. **Overlap Tool I/O with LLM Generation (`eagerToolExecution(true)`)**: Mark read-only, side-effect-free tools as `ToolExecutionMode.PARALLEL_SAFE` and enable `eagerToolExecution(true)` so tools run while the LLM finishes streaming.
3. **Eliminate Redundant UI Summary Turns (`endsTurnOnSuccess = true`)**: Mark card-rendering and UI-presentation tools with `endsTurnOnSuccess = true` to shave an entire LLM round-trip off every shopping/dashboard turn.
4. **Spill Heavy Payloads (`OutputOffloadToolInterceptor`)**: Offload tool outputs exceeding `16–32 KiB` to `JdbcArtifactStore` so giant JSON responses do not bloat every subsequent step's input tokens.
5. **Tune `ContextStrategy` & `DoomLoopGuardInterceptor`**: Keep `doomLoopGuardEnabled = true` (default) to break repetitive failing tool loops early, and set `maxTotalTokensPerRun` + `maxRunDuration` + `QuotaPolicy` as hard safety ceilings.

## Next Steps

- [Testing & Troubleshooting Manual](/manual/testing-and-troubleshooting) — Offline testing strategies, full HTTP/exception error taxonomy, and incident runbooks.
- [OpenTelemetry GenAI & Metrics](/integrations/otel) — Full attribute table for all 13 metrics and trace spans.
- [Multi-Pod Cluster & JDBC](/integrations/cluster) — Deep dive into fencing leases and control plane internals.
