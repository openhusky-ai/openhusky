# Stateless Multi-Pod Cluster & JDBC (`openhusky-session-jdbc` & `openhusky-cluster-jdbc`)

OpenHusky `0.5.0` introduces a **stateless multi-pod distributed runtime** (RFC-014) designed for Kubernetes deployments behind any L7 load balancer (Nginx, Envoy, ALB, Higress, Spring Cloud Gateway) with **zero sticky sessions** and **zero extra middleware** beyond your existing PostgreSQL or MySQL database.

`openhusky-core`, `openhusky-session`, and `openhusky-agui` remain 100% zero-JDBC and zero-Spring via clean SPIs (`SessionStore`, `SessionLeaseManager`, `RunControlPlane`, `EventStreamLog`). Production JDBC implementations live in two outer-ring modules under `cluster/`:

::: code-group

```xml [Maven]
<!-- Recommended: import openhusky-bom:0.5.0 in <dependencyManagement> -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-session-jdbc</artifactId>
    <version>0.6.0</version>
</dependency>
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-cluster-jdbc</artifactId>
    <version>0.6.0</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-session-jdbc:0.6.0")
implementation("dev.openhusky:openhusky-cluster-jdbc:0.6.0")
```

:::

---

## Hybrid (B + A) Multi-Pod Architecture

```text
                Stateless L7 Gateway (No Sticky Sessions Required)
                 ┌──────────────────────┴──────────────────────┐
      Turn 1 /run │                                             │ Turn 2 /run, /approve,
    (SSE stream)  ▼                                             ▼ /steer, /follow-up, /abort
         ┌─────────────────┐                           ┌─────────────────┐
         │      Pod A      │                           │      Pod B      │
         │  openhusky-agui │                           │  openhusky-agui │
         │  openhusky-core │                           │  openhusky-core │
         └────────┬────────┘                           └────────┬────────┘
                  │  SessionStore · SessionLeaseManager         │
                  │  RunControlPlane · EventStreamLog           │
                  └──────────────────────┬──────────────────────┘
                                         ▼
           PostgreSQL / MySQL / H2 (via openhusky-session-jdbc + openhusky-cluster-jdbc)
           • openhusky_sessions & openhusky_session_entries  (row-locked CAS + fencing_epoch)
           • openhusky_session_leases                        (monotonic fencing_token + TTL)
           • openhusky_control_commands & approval_claims    (durable inbox + exactly-once claim)
           • openhusky_run_streams & openhusky_run_events    (resumable Last-Event-ID SSE log)
           • openhusky_a2a_tasks                             (optional multi-pod A2A task store)
```

OpenHusky avoids stateful actor clusters and replay-based durable execution engines by combining two complementary guarantees:

1. **Active Execution (Archetype A — Fenced Lease + Durable Control Plane)**:
   - `SessionLeaseManager` grants a single-writer exclusive lease with a strictly monotonic `fencingToken` (`>= 1`).
   - Background heartbeat renewal runs every `ttl / 3` independently of LLM token output. If renewal fails (e.g., after a long GC pause when another pod took over), the stale pod immediately aborts its local `AbortSignal` and any late write is rejected by `SessionStore.appendToLeafFenced(...)` (`StaleSessionWriteException`).
   - `RunControlPlane` uses **Durable Write + Ephemeral Nudge**: cross-pod `Abort`, `Steer`, and `FollowUp` commands are persisted durably in `openhusky_control_commands` (with optional PostgreSQL `LISTEN/NOTIFY` fast wakeup), and `AgentLoop` drains `FollowUp` atomically before releasing the lease so queued messages never evaporate.
2. **HITL Boundaries (Archetype B — Checkpoint Suspend & Resume)**:
   - Setting `ApprovalMode.SUSPEND` persists a zero-secret `SessionEntry.PendingApprovalEntry` checkpoint (capturing `completedResults`, `pendingToolCall`, `remainingToolCalls`, `completedToolDetails`, `completedApprovalModifications`, and routing hints — **never** `LlmClient` credentials or raw BYOK keys), returns `RunTerminationReason.SUSPENDED_WAITING_APPROVAL`, and **immediately releases the virtual thread, SSE stream, and session lease**.
   - Minutes or days later (even across rolling deployments), `POST /approve` can land on **any Pod B**. Pod B atomically claims `approvalId` via `RunControlPlane.tryClaimApproval(...)` (`openhusky_approval_claims` PK guard), re-resolves `RunOptions` (BYOK-safe) and re-evaluates `PermissionPolicy`, executes the approved (or argument-modified) tool and any remaining batch tools, appends the complete `ToolMessage`, and resumes `AgentLoop`.

---

## Core Cluster Policies & Self-Healing Guarantees

| Mechanism | Options / API | Behavior |
|---|---|---|
| **Concurrent Run Handling** | `ConcurrentRunPolicy`: `REJECT` (default), `STEER`, `FOLLOW_UP`, `INTERRUPT` | Controls what happens when a new `/run` arrives while another pod holds the session lease (`409 Conflict`, enqueue mid-turn steer, enqueue follow-up, or abort & take over). Overridable per request in `RunOptions`. |
| **HITL Approval Mode** | `ApprovalMode`: `BLOCKING` (default with handler), `SUSPEND` | `SUSPEND` checkpoints tool batches into `PendingApprovalEntry`, releases threads/leases immediately, and resumes on any pod via `AgentSession.resumeApproval(...)`. |
| **Dangling Approval Self-Healing** | `PendingApprovalPolicy`: `SUPERSEDE_AND_CONTINUE` (default), `REJECT_UNTIL_RESOLVED` | If a user ignores a suspended approval card and sends a new message, `SUPERSEDE_AND_CONTINUE` marks the approval `SUPERSEDED`, closes the dangling `AssistantMessage(tool_calls)` with a complete `ToolMessage`, and continues cleanly without LLM `HTTP 400` errors. |
| **Crash Self-Healing & Idempotency** | Automatic recovery + `ToolContext.idempotencyKey()` | If a pod crashes (OOM) after persisting `AssistantMessage(tool_calls)` but before persisting `ToolMessage`, the next pod automatically appends an error recovery `ToolMessage`. Tools receive a deterministic `sessionId:runId:toolCallId` idempotency key for downstream dedup. |
| **Cluster-Wide Session Grants** | `SessionEntry.ApprovalGrantEntry` | Persists `APPROVE_SESSION` grants scoped by `policyFingerprint` inside the append-only session tree so grants survive pod hops without leaking across different per-run `PermissionPolicy` overrides. |
| **Model Auto-Rehydration** | `ModelBindingResolver` | Automatically restores per-session `ModelBinding` (`providerId`, `modelId`, `reasoningEffort`) on cold pod hops when no per-run `RunOptions` override applies. |
| **Graceful Shutdown (`SIGTERM`)** | `AgentRuntime.shutdownGracefully(Duration)` | Rejects new runs with `RuntimeShuttingDownException` (`HTTP 503`), drains active runs cleanly at the next step boundary up to `gracePeriod`, aborts stragglers, and calls `leaseManager.releaseAllForOwner(...)`. |

---

## Pure Java Wiring (No Spring Required)

```java
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.jdbc.JdbcSessionLeaseManager;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.PendingApprovalPolicy;
import dev.openhusky.session.jdbc.JdbcSessionStore;

JdbcSessionStore sessionStore = JdbcSessionStore.builder(dataSource)
        .schemaAutoInit(false) // Use Flyway/Liquibase SQL migrations in production
        .build();

JdbcSessionLeaseManager leaseManager = JdbcSessionLeaseManager.builder(dataSource)
        .schemaAutoInit(false)
        .build();

JdbcRunControlPlane controlPlane = JdbcRunControlPlane.builder(dataSource)
        .schemaAutoInit(false)
        .pollInterval(Duration.ofMillis(200))
        .build();

JdbcEventStreamLog eventStreamLog = JdbcEventStreamLog.builder(dataSource)
        .schemaAutoInit(false)
        .pollInterval(Duration.ofMillis(100))
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(modelSpec)
        .sessionStore(sessionStore)
        .leaseManager(leaseManager)
        .controlPlane(controlPlane)
        .approvalMode(ApprovalMode.SUSPEND)
        .concurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP)
        .pendingApprovalPolicy(PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE)
        .leaseTtl(Duration.ofSeconds(30))
        .toolsFrom(domainTools)
        .permissionPolicy(policy)
        .build();

AgUiRunner runner = AgUiRunner.builder(runtime)
        .eventStreamLog(eventStreamLog)
        .build();
```

---

## Spring Boot 3.4+ Zero-Boilerplate Setup

Add `openhusky-session-jdbc` and `openhusky-cluster-jdbc` alongside `openhusky-spring-boot-starter` and your existing Spring Boot `DataSource` (PostgreSQL or MySQL):

```yaml
openhusky:
  cluster:
    mode: jdbc
    approval-mode: suspend
    concurrent-run-policy: follow-up
    pending-approval-policy: supersede-and-continue
    lease-ttl: 30s
    graceful-shutdown-timeout: 15s
    schema-auto-init: false   # Keep false in production; run V1 SQL scripts via Flyway/Liquibase
    control-poll-interval: 200ms
    event-stream-poll-interval: 100ms
```

When `openhusky.cluster.mode=jdbc` is active, `OpenHuskyClusterAutoConfiguration` automatically wires:
- `JdbcSessionStore` (`SessionStore`)
- `JdbcSessionLeaseManager` (`SessionLeaseManager`)
- `JdbcRunControlPlane` (`RunControlPlane`)
- `JdbcEventStreamLog` (`EventStreamLog`, when `openhusky-agui` is on the classpath)
- `JdbcA2aTaskStore` (`A2aTaskStore`, when `openhusky-a2a` is on the classpath)
- Spring `SmartLifecycle` hook invoking `AgentRuntime.shutdownGracefully(gracefulShutdownTimeout)` on Kubernetes `SIGTERM`.

---

## Production SQL Migrations (PostgreSQL / MySQL / H2)

Both JDBC modules ship ready-to-use DDL files inside the JAR classpath for Flyway / Liquibase teams:

- `META-INF/openhusky/sql/V1__openhusky_session.sql` (from `openhusky-session-jdbc`) — creates `openhusky_sessions` and `openhusky_session_entries`.
- `META-INF/openhusky/sql/V1__openhusky_cluster.sql` (from `openhusky-cluster-jdbc`) — creates `openhusky_session_leases`, `openhusky_control_commands`, `openhusky_approval_claims`, `openhusky_run_streams`, `openhusky_run_events`, and `openhusky_a2a_tasks`.

`JdbcDialect` (`POSTGRESQL`, `MYSQL`, `H2`) is auto-detected from `DatabaseMetaData`. Custom table prefixes are supported via `.tablePrefix(...)` or `openhusky.cluster.table-prefix`.

---

## Resumable AG-UI Endpoints in Multi-Pod Mode

All endpoints on `AgUiJdkHttpHandler` and `OpenHuskyAgUiMvcController` work seamlessly across pods:

- `POST /run` — streams SSE with monotonic `id: <seq>` headers; applies `ConcurrentRunPolicy` on active lease conflicts; closes cleanly with `SUSPENDED_WAITING_APPROVAL` metadata when `ApprovalMode.SUSPEND` triggers.
- `POST /approve` — in `SUSPEND` mode, resolves `RunOptions` on whichever pod received the callback, claims `approvalId` exactly once, resumes via `AgentSession.resumeApproval(...)`, and streams the resumed run (or returns `200 OK` JSON if `Accept: application/json`, `409 Conflict` if already claimed).
- `POST /steer` & `POST /follow-up` — durably publish cross-pod `Steer` / `FollowUp` commands (`202 Accepted`) with zero follow-up evaporation.
- `POST /abort` — publishes durable `Abort` command (`202 Accepted`) and immediately aborts the owning pod.
- `GET /runs/{runId}/stream` — gap-free cross-pod SSE reconnect using `Last-Event-ID` (or `?afterSeq=`) via subscribe-before-replay deduplication (falling back to `STATE_SNAPSHOT` + `MESSAGES_SNAPSHOT` if trimmed).
- `GET /threads/{threadId}/status` — returns `{"threadId", "state": "IDLE|RUNNING|SUSPENDED_WAITING_APPROVAL", "activeRunId", "pendingApproval": {...}}` so reconnecting UIs immediately recover state.

See [AG-UI v1.0 Streaming](/integrations/ag-ui), [Spring Boot Configuration Properties](/reference/configuration), and [RFC-014](https://github.com/openhusky-ai/openhusky/blob/main/docs/rfc/014-distributed-stateless-runtime.md) for complete protocol details.
