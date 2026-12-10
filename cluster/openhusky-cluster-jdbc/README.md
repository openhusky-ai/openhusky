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

- **`JdbcSessionLeaseManager`** (`SessionLeaseManager`): Distributed session ownership leases with strictly monotonic `fencingToken` preventing zombie/split-brain pods from mutating session state after failover.
- **`JdbcRunControlPlane`** (`RunControlPlane`): Durable Write + Ephemeral Nudge cross-Pod inbox supporting idempotent `Abort`, `Steer`, `FollowUp`, `Inject`, atomic `tryClaimApproval(...)` Compare-And-Consume, and optional PostgreSQL `LISTEN/NOTIFY` low-latency wakeups.
- **`JdbcEventStreamLog`** (`dev.openhusky.cluster.jdbc.agui`, optional `openhusky-agui`): Durable `EventStreamLog` enabling `Last-Event-ID` resumable AG-UI SSE streams across Pod restarts and L7 load-balancer reconnects.
- **`JdbcA2aTaskStore`** (`dev.openhusky.cluster.jdbc.a2a`, optional `openhusky-a2a`): Multi-Pod durable storage for A2A tasks and `input-required` HITL suspend/resume checkpoints.
- **`JdbcBackgroundTaskStore` & `JdbcScheduleStore`**: Durable async subagent task tracking (RFC-018) and `FOR UPDATE SKIP LOCKED` cron/delayed scheduled wakeups with DB `CURRENT_TIMESTAMP` skew resistance (RFC-019).
- **`JdbcArtifactStore` & `JdbcMemoryStore`** (RFC-024): Zero-middleware multi-Pod `ArtifactStore` (for `OutputOffloadToolInterceptor.spillingTo(artifactStore, maxInlineChars)`) and tenant/principal-scoped long-term `MemoryStore` with GDPR erasure.

## Versioned SQL Migrations

Production deployments should apply the dialect-specific migrations via Flyway or Liquibase and keep `schemaAutoInit(false)`:

- **PostgreSQL** (`META-INF/openhusky/sql/postgresql/`):
  - `V1__openhusky_cluster.sql` (leases, control plane, approval claims, AG-UI event stream, A2A tasks)
  - `V2__openhusky_wakeup.sql` & `V3__openhusky_wakeup_counters.sql` (background tasks & scheduled wakeups)
  - `V4__openhusky_artifacts_and_memory.sql` (artifacts & long-term memory)
- **MySQL** (`META-INF/openhusky/sql/mysql/`): matching `V1`–`V4` scripts
- **Portable Default** (`META-INF/openhusky/sql/`): matching `V1`–`V4` scripts (or `JdbcClusterSchema.initAll(dataSource)` for local dev/tests)

## Quickstart

```java
import dev.openhusky.cluster.jdbc.*;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.memory.MemoryToolkit;
import dev.openhusky.core.runtime.*;
import dev.openhusky.session.jdbc.JdbcSessionStore;

import javax.sql.DataSource;
import java.time.Duration;

JdbcSessionStore sessionStore = JdbcSessionStore.builder(dataSource).build();
JdbcSessionLeaseManager leaseManager = JdbcSessionLeaseManager.builder(dataSource).build();
JdbcRunControlPlane controlPlane = JdbcRunControlPlane.builder(dataSource)
        .pollInterval(Duration.ofMillis(200))
        .build();
JdbcEventStreamLog eventLog = JdbcEventStreamLog.builder(dataSource).build();
JdbcArtifactStore artifactStore = JdbcArtifactStore.builder(dataSource).build();
JdbcMemoryStore memoryStore = JdbcMemoryStore.builder(dataSource).build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(modelSpec)
        .sessionStore(sessionStore)
        .leaseManager(leaseManager)
        .controlPlane(controlPlane)
        .approvalMode(ApprovalMode.SUSPEND)
        .concurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP)
        .tools(ArtifactToolkit.tools(artifactStore))
        .tools(MemoryToolkit.tools(memoryStore))
        .toolInterceptor(OutputOffloadToolInterceptor.spillingTo(artifactStore, 32_768))
        .build();
```

## Testing

```bash
./mvnw -B -ntp test -pl cluster/openhusky-cluster-jdbc
```
