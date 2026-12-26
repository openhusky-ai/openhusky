# openhusky-cluster-redis

Redis hybrid cluster overlay (Jedis 5.2.0) implementing **RFC-031** for PostgreSQL/MySQL + Redis OpenHusky clusters.

## Enable the adapter

Use the same version of `dev.openhusky:openhusky-cluster-redis` and `dev.openhusky:openhusky-cluster-jdbc`. For streaming also add `dev.openhusky:openhusky-agui`. The [Java and Spring Boot examples](../../docs/rfc/031-redis-hybrid-cluster-overlay.md#1-解决什么问题) assume an existing JDBC deployment. Configure all workers and API instances in a partition together.

On an existing Spring Boot JDBC cluster, the following enables event streams, control notifications and turn wakeups. Distributed quotas require separate configuration and initialization.

```yaml
openhusky:
  cluster:
    mode: jdbc
    redis:
      enabled: true
      uri: ${OPENHUSKY_REDIS_URI}
      key-prefix: "billing-prod:"
```

For a prefix of `billing-prod:`, provision `billing-prod:quota:ready` before enabling quotas. On a stream resync error, close the subscription, discard the previous cursor and replace client state with the authorized snapshot. Check the Turn status separately. Session snapshots contain committed state only.

## What It Accelerates

| Path | Redis Role | Source of Truth / Failure Boundary |
|---|---|---|
| AG-UI event stream | Streams (bounded replay history, default 2000 frames) + Pub/Sub wakeups | Session & Turn remain in JDBC. Missing/expired/corrupted logs fall back to authorized session snapshots + `RUN_ERROR(STREAM_INCOMPLETE)` / `RUN_ERROR(STREAM_BACKEND_UNAVAILABLE)`. |
| Control plane nudges | Pub/Sub `Pch:ctrl:S` wakeups | Commands commit in JDBC first. Healthy pods still run low-frequency fallback checks (default `5s`; `500ms` degraded). Zero polling when idle. |
| Durable turn wakeup | Pub/Sub `Pch:turn:work` (10ms publisher coalescing) & `Pch:turn:term:R` | Advisory hints only; `TurnStore` stays authoritative. |
| Scheduled task wakeup | Pub/Sub `Pch:schedule:changed` (prefix-scoped, no task ID/tenant/body) | JDBC stays authoritative for due times, leases, and claims. Healthy confirmed subscriptions extend fallback wait to `60s`; disconnect interrupts long wait and falls back to `5s`. |
| Distributed tenant quota | Same-slot Lua concurrency leases, sliding-window RPM/TPM, micro-USD daily spend | Requires out-of-band readiness marker `Pquota:ready = "1"`. Defaults to `FAIL_CLOSED` with `retryAfter=1s`. |

## Topologies

- **Standalone**: `uri: redis://host:6379` (or `rediss://` for TLS). Borrowed `JedisPool` is supported strictly in standalone mode paired with a matching subscriber config or factory.
- **Sentinel**: `sentinel-master` + `nodes` (supports separate Sentinel credentials). Re-resolves current master on failover and re-subscribes active channels before restoring health.
- **Cluster**: seed `nodes`. All Lua scripts execute on co-located same-slot keys (`{bB}` for streams across 256 CRC32 buckets, `{tT}` for quotas) via direct slot/node `Connection`s with transparent write-replay disabled. Only explicitly non-executed `MOVED`, `ASK`, and `NOSCRIPT` responses trigger bounded redirect/reload; ambiguous failures throw `RedisAmbiguousWriteException`.

## Key & Channel Schema

Prefix `P` defaults to `openhusky:` (must be unique per environment/app/datasource; braces `{}` are forbidden). Variable IDs use unpadded UTF-8 Base64URL encoding.

- Streams (`B = CRC32(UTF8(runId)) % 256`): `Pstream:{bB}:R:meta`, `Pstream:{bB}:R:events`, `Pstream:{bB}:active_index`
- Advisory thread active-run hint: `Pthread:{sS}:active_run`
- Pub/Sub channels: `Pch:stream:R`, `Pch:ctrl:S`, `Pch:turn:work`, `Pch:turn:term:R`, `Pch:schedule:changed`
- Quotas: `Pquota:{tT}:main`, `:sub`, `:rpm`, `:tpm`, `:cost:YYYY-MM-DD`, `:usage_seen`
- Standalone quota readiness marker (no TTL): `Pquota:ready` = `"1"`

## Operations Checklist (RFC-031 §5)

1. **Provision `Pquota:ready` before enabling distributed quota**:
   ```redis
   SET openhusky:quota:ready 1
   ```
   Runtime code NEVER auto-creates this marker; if missing (e.g., after `FLUSHALL`), quota checks fail closed as `QUOTA_BACKEND_UNAVAILABLE`.
2. **Persistence & Eviction**: When running distributed quota, configure AOF/RDB persistence and `maxmemory-policy noeviction`. Restrict ACL access to the namespace prefix and disable dangerous admin commands (`FLUSHALL`, `FLUSHDB`, `CONFIG`, `DEBUG`).
3. **Monitoring**: Track `RedisOverlayMetrics` (pub/sub reconnects, catch-up runs/coalesced, missing/corrupted/stale/ambiguous stream counters, reaper scanned/deleted/skipped, control publish failures & fallback polls, quota renew failures/lease lost/denied/fail-open/unconfirmed usage/ready missing). Never put raw tenant, session, turn IDs, or credentials in metric labels.
4. **Rollback**: Stop new submissions on the Redis-backed partition while retaining API/Worker pods able to read the existing log. Start new traffic on an isolated JDBC partition (separate table prefix & entry point). In-place backend switching requires draining all active/suspended turns AND expiring replay retention AND retiring old turn IDs so they cannot be queried against a new log.
5. **Performance Note**: Experimental targets (90%–98% event-path SQL/s reduction, ~2ms intra-DC nudge latency) must be benchmarked against the RFC-030 baseline on target hardware before production capacity commitments.

## Build & Testing

- Default offline suite (pure JDK + loopback RESP2 stub, zero Docker/Redis dependency):
  ```bash
  ./mvnw -B -ntp -pl cluster/openhusky-cluster-redis -am test
  ```
- Real Redis 7+ live integration tests (`@Tag("live")`, guarded by env vars `REDIS_URL`, `REDIS_SENTINEL_MASTER` + `REDIS_SENTINEL_NODES`, `REDIS_CLUSTER_NODES`):
  ```bash
  REDIS_URL=redis://localhost:6379 ./mvnw -B -ntp -Plive-tests -pl integrations/openhusky-spring-boot-starter -am -Dtest="RedisLiveIntegrationTest,RedisAgUiMvcLiveTest" test
  ```

### Scheduled wakeups

Spring Boot selects a host-provided `ScheduleWakeupChannel` first, then enabled Redis, then PostgreSQL with `openhusky.cluster.pg-notify-channel` configured. This does not turn on Redis or start a scheduler by itself. A writer-only API node can keep `openhusky.wakeup.enabled=false`. With plain Java, use `JdbcRedisOverlay.scheduleStore(jdbc, overlay)` on writers and schedulers. Pass the store to `ScheduleDispatcher.builder(runtime).scheduleStore(store)` on schedulers.

The dispatcher waits until the next claimable time or a fallback check, whichever comes first. A confirmed subscription allows up to 60 seconds between checks. A detected disconnect triggers a recheck and restores the ordinary 5-second maximum. When a writer misses a notification, a new task may remain undiscovered for nearly a minute. For a rolling upgrade, set `openhusky.wakeup.schedule-notified-max-poll-interval` to the ordinary `openhusky.wakeup.schedule-max-poll-interval` until all writers and schedulers share the same channel. Set `openhusky.wakeup.schedule-notify-enabled=false` to disable schedule notifications independently.

To run the scheduled-wakeup integration tests, use isolated databases and Redis. Set `OPENHUSKY_TEST_PG_JDBC_URL`, `OPENHUSKY_TEST_PG_USER`, `OPENHUSKY_TEST_PG_PASSWORD`, `OPENHUSKY_TEST_MYSQL_JDBC_URL`, `OPENHUSKY_TEST_MYSQL_USER`, `OPENHUSKY_TEST_MYSQL_PASSWORD` and `REDIS_URL` in the environment. Point `PG_JAR` and `MYSQL_JAR` at local JDBC driver files. Tests without the corresponding URLs are skipped.

```bash
./mvnw -B -ntp -Plive-tests -pl cluster/openhusky-cluster-redis -am \
  -Dtest=ScheduleWakeupLiveIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dmaven.test.additionalClasspath="$PG_JAR,$MYSQL_JAR" test
```

## RFC-033 可恢复交互

Redis 复用任务唤醒通道，待办、回调收据和派发状态由 JDBC 持久化。请先启用 JDBC V6 和运行时交互配置，再用 `RedisClusterOverlay` 包装基础设施。通知断线后仍可通过 JDBC 恢复，客户端重连后查询当前待办。详见[接入、验证与回滚指南](../../docs/guides/rfc-033-interactions-verification.md)。
