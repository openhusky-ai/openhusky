# `openhusky-cluster-jdbc`

Pure-JDBC distributed runtime coordination, resumable event streaming, wakeup scheduling, and multi-Pod artifact/memory persistence for stateless Kubernetes deployments — **zero extra middleware** (PostgreSQL / MySQL / H2 + `SqlDialect` SPI; zero Spring, zero Reactor, zero Netty, zero JPA/Hibernate; enforced by `ClusterJdbcArchitectureGuardrailTest`).

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-cluster-jdbc</artifactId>
    <version>0.7.0</version>
</dependency>
```

*(Transitively brings `openhusky-session-jdbc` and `openhusky-core`. Optional integrations for `openhusky-agui` and `openhusky-a2a` activate only when those modules are on the classpath. Version managed by `dev.openhusky:openhusky-bom:0.7.0`.)*

## Components

- **`JdbcCluster`** (`AutoCloseable`): Recommended unified assembly facade wiring `JdbcSessionLeaseManager`, `JdbcSessionStore` (automatically linked via `.fencingGuard(leaseManager.fencingGuard())` and aligned `sessionTablePrefix`), `JdbcRunControlPlane`, `JdbcScheduleStore`, `JdbcBackgroundTaskStore`, `JdbcArtifactStore`, and `JdbcMemoryStore` from one `DataSource` with lazy store initialization and idempotent shutdown.
- **`JdbcSessionLeaseManager`** (`SessionLeaseManager`): Distributed session ownership leases with strictly monotonic `fencingToken` preventing zombie/split-brain pods from mutating session state after failover.
- **`JdbcRunControlPlane`** (`RunControlPlane`): Durable Write + Ephemeral Nudge cross-Pod inbox supporting idempotent `Abort`, `Steer`, `FollowUp`, `Inject`, atomic `tryClaimApproval(...)` Compare-And-Consume, and optional PostgreSQL `LISTEN/NOTIFY` low-latency wakeups.
- **`JdbcEventStreamLog`** (`dev.openhusky.cluster.jdbc.agui`, optional `openhusky-agui`): Durable `EventStreamLog` enabling `Last-Event-ID` resumable AG-UI SSE streams across Pod restarts and L7 load-balancer reconnects.
- **`JdbcA2aTaskStore`** (`dev.openhusky.cluster.jdbc.a2a`, optional `openhusky-a2a`): Multi-Pod durable storage for A2A tasks and `input-required` HITL suspend/resume checkpoints.
- **`JdbcBackgroundTaskStore` & `JdbcScheduleStore`**: Durable async subagent task tracking (RFC-018) and `FOR UPDATE SKIP LOCKED` cron/delayed scheduled wakeups with DB `CURRENT_TIMESTAMP` skew resistance (RFC-019).
- **`JdbcArtifactStore` & `JdbcMemoryStore`** (RFC-024): Zero-middleware multi-Pod `ArtifactStore` (for `OutputOffloadToolInterceptor.spillingTo(artifactStore, maxInlineChars)`) and tenant/principal-scoped long-term `MemoryStore` with GDPR erasure.

## Versioned SQL Migrations

Production deployments should apply the unified `V1`–`V4` dialect-specific migrations (spanning `openhusky-session-jdbc` and `openhusky-cluster-jdbc` with zero version collisions) via Flyway or Liquibase and keep `schemaAutoInit(false)`. Configure **one** flat sibling dialect subdirectory (never the parent `META-INF/openhusky/sql/` root):

- **PostgreSQL** (`classpath:META-INF/openhusky/sql/postgresql`):
  - `V1__openhusky_session.sql` (from `openhusky-session-jdbc`: session headers & append-only entry tree)
  - `V2__openhusky_cluster.sql` (leases, control plane, approval claims, AG-UI event stream, A2A tasks)
  - `V3__openhusky_scheduling.sql` (background tasks, scheduled wakeups, autonomous wakeup counters, schedule quota serialization locks)
  - `V4__openhusky_artifacts_and_memory.sql` (artifacts & long-term memory)
- **MySQL** (`classpath:META-INF/openhusky/sql/mysql`): matching unified `V1`–`V4` scripts
- **Portable Generic** (`classpath:META-INF/openhusky/sql/generic`): matching unified `V1`–`V4` scripts for standard SQL / H2 (or `JdbcClusterSchema.initAll(dataSource)` for local dev/tests)

## Quickstart

Use `JdbcCluster` (recommended) so every store shares the same dialect, table prefixes, and transactional fencing guard automatically:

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
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .approvalMode(ApprovalMode.SUSPEND)
             .concurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP)
             .tools(ArtifactToolkit.tools(cluster.artifactStore()))
             .tools(MemoryToolkit.tools(cluster.memoryStore()))
             .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(cluster.artifactStore(), 32_768))
             .build()) {
    // Serve requests with runtime and eventLog...
}
```

> **Advanced per-store tuning:** Individual store builders (`JdbcSessionLeaseManager.builder(...)`, `JdbcSessionStore.builder(...)`, `JdbcArtifactStore.builder(...)`, etc.) remain available when you need per-store overrides such as custom `maxObjectBytes`; when assembling `JdbcSessionStore` manually alongside `JdbcSessionLeaseManager`, always wire `.fencingGuard(leaseManager.fencingGuard())`.

## Testing

```bash
./mvnw -B -ntp test -pl cluster/openhusky-cluster-jdbc
```
