# RFC-014: Stateless Multi-Pod Distributed Runtime, Suspended HITL & Resumable AG-UI Streams

- **Status**: Implemented (Phase 1: Core, AG-UI, JDBC Cluster, Spring Boot Starter, OTel; Phase 2 Redis planned)
- **Target Version**: `0.5.0`
- **Modules**:
  - Core & Protocol (zero-framework, zero-JDBC): `openhusky-session`, `openhusky-core`, `openhusky-agui`, `openhusky-otel`
  - New Outer-Ring Storage & Cluster Modules (virtual directory grouping under `cluster/`, inheriting root `pom.xml` via `<relativePath>../../pom.xml</relativePath>`): `cluster/openhusky-session-jdbc`, `cluster/openhusky-cluster-jdbc` (Phase 1); `cluster/openhusky-cluster-redis` (Phase 2, optional accelerator)
  - Integration & Packaging: `openhusky-bom`, `openhusky-spring-boot-starter`
- **JDK Baseline**: Java 17+ (`<maven.compiler.release>17</maven.compiler.release>`) with automatic JDK 21+ Virtual Threads via `HuskyExecutors`

---

## 1. Motivation & Design Goals

OpenHusky's core value proposition is **"an embeddable, zero-framework Java Agent Runtime"**. When enterprise Java teams deploy services embedding OpenHusky into Kubernetes behind a **stateless L7 load balancer** (Nginx, Envoy, ALB, Higress, Spring Cloud Gateway — with **no sticky sessions**), requests for the same `sessionId` routinely land on different pods (`Pod A`, `Pod B`, `Pod C`):

1. **Inter-turn hopping**: Turn 1 `POST /run` completes on Pod A; Turn 2 `POST /run` lands on Pod B.
2. **Intra-turn concurrency & dual queues**: While Pod A is actively running Turn 1, a user sends a second message (`POST /steer`, `POST /follow-up`, or `POST /run`) or a cancellation (`POST /abort`) that lands on Pod B.
3. **Cross-pod HITL approvals**: Turn 1 pauses for human confirmation (`refund_order`, `edit_file`) on Pod A; seconds or days later (potentially across rolling deployments), `POST /approve` lands on Pod B — or the user ignores the button and types a new message directly.
4. **Mobile/browser disconnects & SSE reconnects**: A client drops SSE mid-run and reconnects to Pod B expecting gap-free replay without re-running the LLM or losing tokens.
5. **Failures & rolling deployments**: Pod A experiences a long GC pause, receives `SIGTERM` during a rolling deploy, or crashes (OOM) mid-tool-execution.

### Why Hybrid (B + A) Architecture?
Industry benchmarking across LangGraph Server, OpenAI Agents SDK, Anthropic Managed Agents, Mastra, Xiaohongshu Leto, Temporal, Restate, Cloudflare Durable Objects, and the Java ecosystem (Spring AI, Spring AI Alibaba, LangChain4j, Google ADK Java, Koog, Embabel, Akka) leads to three firm architectural conclusions:

- **Do NOT require a stateful Actor cluster (Akka) or replay-based Durable Execution engine (Temporal/Restate)** in core: those impose operational gravity, replay determinism taxes, or non-MIT licensing that defeat an embeddable Java library.
- **Adopt Hybrid (B + A)**:
  - **Archetype A during active execution**: Single-writer **Fenced Lease (`epoch`)** with background heartbeat renewal + **Durable Write + Ephemeral Nudge** control plane for cross-pod `/abort`, `/steer`, `/follow-up`.
  - **Archetype B at HITL boundaries**: First-class **Checkpoint Suspend & Resume** (`SUSPENDED_WAITING_APPROVAL`) that persists pending batch state, releases virtual threads/SSE/leases immediately, and resumes cleanly on *any* pod via atomic compare-and-consume.
- **Preserve all ArchUnit invariants**: `openhusky-session`, `openhusky-core`, `openhusky-agui`, and `openhusky-otel` remain **100% zero-Spring, zero-Reactor, zero-Netty, zero-JDBC, zero-Redis**. Concrete multi-pod storage and coordination ship in clean outer-ring modules (`openhusky-session-jdbc` + `openhusky-cluster-jdbc`, with optional `openhusky-cluster-redis`).

---

## 2. Architecture & Module Boundaries

```text
                       ┌───────────────────────────────────────────┐
                       │   Stateless L7 Gateway (No Sticky Req'd)  │
                       └──────────┬──────────────────────┬─────────┘
                                  │                      │
                 Turn 1 /run ─────┘                      └───── Turn 2 /run
               (or SSE tail)                                    /approve (resume)
                     ▼                                          /abort, /steer, /follow-up
            ┌─────────────────┐                        ┌─────────────────┐
            │      Pod A      │                        │      Pod B      │
            │  openhusky-agui │                        │  openhusky-agui │
            │  openhusky-core │                        │  openhusky-core │
            └────────┬────────┘                        └────────┬────────┘
                     │    SPIs (zero-dep in core / agui)        │
                     │  SessionStore · SessionLeaseManager      │
                     │  RunControlPlane · EventStreamLog        │
                     └────────────────────┬─────────────────────┘
                                          ▼
          ┌───────────────────────────────────────────────────────────────┐
          │  Phase 1 (Zero extra infra): PostgreSQL / MySQL via           │
          │    • openhusky-session-jdbc  (JdbcSessionStore)               │
          │    • openhusky-cluster-jdbc  (Lease + ControlInbox + Events)  │
          │  Phase 2 (Optional high-QPS C-end accelerator):               │
          │    • openhusky-cluster-redis (Lua Lease + PubSub + Streams)   │
          └───────────────────────────────┬───────────────────────────────┘
                                          │
                  ┌───────────────────────┴────────────────────────┐
                  ▼                                                ▼
      Stateless MCP / HTTP APIs                        L4 Remote Sandbox Pool
      (naturally cross-pod)                     (bound to sessionId via SandboxHandle)
```

### ArchUnit Dependency Rules & Repository Layout (Updated)
- **Virtual directory grouping**: New cluster/storage modules live under `cluster/` (`cluster/openhusky-session-jdbc`, `cluster/openhusky-cluster-jdbc`, and later `cluster/openhusky-cluster-redis`) and declare `<parent><relativePath>../../pom.xml</relativePath></parent>` directly in the root reactor `pom.xml` — zero intermediate aggregator POMs published to Maven Central, flat coordinates `dev.openhusky:openhusky-*`.
- `cluster/openhusky-session-jdbc` (`dev.openhusky:openhusky-session-jdbc`) depends ONLY on `openhusky-session` (+ JDK `java.sql` / `javax.sql.DataSource`; H2 in `test` scope). **Never** depends on `openhusky-core`, Spring, Reactor, Netty, or JPA/Hibernate.
- `cluster/openhusky-cluster-jdbc` (`dev.openhusky:openhusky-cluster-jdbc`) depends on `openhusky-session-jdbc`, `openhusky-core`, and `openhusky-agui` (`<optional>true</optional>` so non-AG-UI callers can still use `JdbcSessionLeaseManager` and `JdbcRunControlPlane` without pulling `openhusky-agui`) + JDK `java.sql`. **Never** depends on Spring, Reactor, Netty, or `openhusky-harness`.
- `openhusky-core` and `openhusky-agui` continue to have **zero** imports of `java.sql.*`, `javax.sql.*`, Redis clients, or Spring.

---

## 3. Detailed Design by Module

### 3.1 `openhusky-session` Upgrades

#### 3.1.1 Fenced / CAS Append Contract on `SessionStore`
Add backward-compatible default methods on `SessionStore` and a dedicated conflict exception:

```java
package dev.openhusky.session;

public final class StaleSessionWriteException extends SessionException {
    private final String sessionId;
    private final String expectedLeafId;
    private final Long expectedEpoch;
    // constructors & getters
}
```

On `SessionStore`:
```java
/**
 * Atomically verifies that the current active leaf equals {@code expectedLeafId}
 * (or is empty when {@code expectedLeafId == null}) before appending and advancing the leaf.
 * Throws {@link StaleSessionWriteException} on mismatch.
 */
default SessionEntry appendToLeafIfMatch(
        String sessionId,
        String expectedLeafId,
        Function<String, SessionEntry> entryFactory
) {
    return appendToLeaf(sessionId, currentLeafId -> {
        if (!Objects.equals(currentLeafId, expectedLeafId)) {
            throw new StaleSessionWriteException(sessionId, expectedLeafId, null,
                    "Active leaf changed concurrently (expected=" + expectedLeafId + ", actual=" + currentLeafId + ")");
        }
        return entryFactory.apply(currentLeafId);
    });
}

/**
 * Fenced append: verifies that the session's persisted fencing epoch matches {@code expectedEpoch}
 * (when {@code expectedEpoch > 0}) atomically with the append.
 * Prevents zombie pods resuming after GC pauses from corrupting a session taken over by another pod.
 */
default SessionEntry appendToLeafFenced(
        String sessionId,
        long expectedEpoch,
        Function<String, SessionEntry> entryFactory
) {
    return appendToLeaf(sessionId, entryFactory);
}
```
- `InMemorySessionStore` and `JsonlSessionStore` track an optional per-session `lastEpoch` and enforce monotonic fencing (`expectedEpoch < currentEpoch` throws `StaleSessionWriteException`).
- `JdbcSessionStore` enforces `UPDATE openhusky_sessions SET active_leaf_id = ?, epoch = ? WHERE session_id = ? AND epoch <= ?` inside the same DB transaction as inserting the entry.

#### 3.1.2 Durable Entries for Session Approvals & Suspended HITL Checkpoints
Extend `SessionEntry` (sealed interface) with two strongly typed, append-only entries serialized cleanly by `SessionJsonCodec`:

1. **`SessionEntry.ApprovalGrantEntry`** — persists `APPROVE_SESSION` grants across pods:
   ```java
   record ApprovalGrantEntry(
           String id,
           String parentId,
           Instant timestamp,
           String toolName,          // "*" or specific tool name; null when cleared == true
           String policyFingerprint, // hash/id of active PermissionPolicy; prevents cross-policy leakage
           boolean cleared           // true when setPermissionPolicy() invalidates prior session grants
   ) implements SessionEntry
   ```
   - Replaces JVM-local `ToolInvocationRunner.sessionApprovedToolGenerations` as the source of truth across pods.
   - `SessionProjector` folds `ApprovalGrantEntry` along the active branch into `SessionProjection.approvedToolsByPolicy()` (resetting whenever `cleared == true`).
   - Preserves RFC-013's cross-policy isolation: a per-run `RunOptions.permissionPolicy()` with a distinct fingerprint will never inherit grants from another policy, nor leak back into the default session policy.

2. **`SessionEntry.PendingApprovalEntry`** — durable checkpoint for Archetype B Suspend/Resume HITL:
   ```java
   record PendingApprovalEntry(
           String id,
           String parentId,
           Instant timestamp,
           String approvalId,
           String runId,
           int turnIndex,
           int stepIndex,
           String status, // "PENDING", "RESOLVED", "SUPERSEDED", "CANCELLED"
           String assistantMessageEntryId,
           String pendingToolCallId,
           String pendingToolName,
           String pendingToolArgumentsJson,
           String reason,
           List<dev.openhusky.ai.model.ContentBlock.ToolCallBlock> remainingToolCalls,
           List<dev.openhusky.ai.model.ContentBlock.ToolResultBlock> completedResults,
           Map<String, Map<String, Object>> completedToolDetails,
           Map<String, String> completedApprovalModifications,
           String modelId,
           String providerId,
           String policyFingerprint,
           Map<String, Object> metadata
   ) implements SessionEntry
   ```
   - **Security invariant (Case 7)**: **NEVER** stores `LlmClient`, API keys, bearer tokens, or raw `RunOptions` secrets. Only non-sensitive routing hints (`modelId`, `providerId`, `policyFingerprint`) and tool-batch checkpoint state are persisted.
   - `SessionProjector` folds the active branch and exposes `Optional<SessionEntry.PendingApprovalEntry> activePendingApproval()` (present only if the latest entry for that `approvalId` on the branch has `status == "PENDING"`).
   - `SessionProjection` retains its existing 4-arg constructor as a backward-compatible delegate.

---

### 3.2 `openhusky-core` Upgrades

#### 3.2.1 `SessionLeaseManager` SPI (Replacing Hardcoded `SessionExecutionCoordinator`)
Package: `dev.openhusky.core.cluster` (zero external deps).

```java
public interface SessionLeaseManager {

    /**
     * Attempts to acquire an exclusive, time-bounded lease for {@code sessionId}.
     * Returns {@link Optional#empty()} if another owner holds an unexpired lease.
     */
    Optional<SessionLease> tryAcquire(String sessionId, String ownerId, String operation, Duration ttl);

    /**
     * Inspects whether an unexpired lease currently exists (informational; never a lock).
     */
    boolean isLeased(String sessionId);

    /**
     * Releases all leases owned by {@code ownerId} during graceful shutdown.
     */
    default void releaseAllForOwner(String ownerId) {}
}

public interface SessionLease extends AutoCloseable {
    String sessionId();
    String ownerId();
    String operation();
    long fencingToken(); // strictly monotonic per sessionId (>= 1)
    Instant expiresAt();
    boolean renew(Duration ttl);
    boolean isValid();
    @Override void close();
}
```
- **Default implementation**: `InMemorySessionLeaseManager` (replaces static `SessionExecutionCoordinator`, preserving identical single-JVM behavior with monotonic `AtomicLong` fencing tokens).
- **Independent Heartbeat Renewal**: While a run/compact/rewind executes, `AgentSession` schedules a lightweight renewal task on a shared daemon `ScheduledExecutorService` every `ttl / 3` (e.g., 10s for 30s TTL) — **completely decoupled from LLM token output**, so slow reasoning models never lose their lease.
- **Fail-Fast Split-Brain Protection**: If `lease.renew(...)` returns `false` (lease expired during a GC pause and another pod took over), the renewal task immediately triggers `controller.abort("Session lease lost")` so the stale pod stops LLM/tool execution immediately; any in-flight write also fails via `appendToLeafFenced(sessionId, lease.fencingToken(), ...)`.

#### 3.2.2 `RunControlPlane` SPI (Durable Inbox + Ephemeral Fast Nudge)
Package: `dev.openhusky.core.cluster`.

Solves cross-pod `/abort`, `/steer`, `/follow-up`, and atomic approval consumption without relying solely on volatile Pub/Sub:

```java
public interface RunControlPlane {

    sealed interface Command permits Command.Abort, Command.Steer, Command.FollowUp {
        String commandId();
        String sessionId();
        String actorId();
        Instant createdAt();

        record Abort(String commandId, String sessionId, String runId, String reason,
                     String actorId, Instant createdAt) implements Command {}
        record Steer(String commandId, String sessionId, String text,
                     String actorId, Instant createdAt) implements Command {}
        record FollowUp(String commandId, String sessionId, String text,
                        String actorId, Instant createdAt) implements Command {}
    }

    /** Durably records a control command and emits a best-effort fast nudge to any listening pod. */
    void publish(Command command);

    /** Atomically claims and removes all pending Steer commands for {@code sessionId}. */
    List<Command.Steer> drainSteer(String sessionId);

    /** Atomically claims and removes the oldest pending FollowUp command for {@code sessionId}. */
    Optional<Command.FollowUp> pollFollowUp(String sessionId);

    /** Returns true if a durable Abort command targets {@code sessionId} (and matching or null {@code runId}). */
    Optional<Command.Abort> pollAbort(String sessionId, String runId);

    /**
     * Atomically claims an {@code approvalId} for single-execution processing (Compare-And-Consume).
     * Returns true ONLY for the first caller across the entire cluster (prevents double-click replay).
     */
    boolean tryClaimApproval(String sessionId, String approvalId, String ownerId);

    /**
     * Subscribes to best-effort low-latency wakeups for {@code sessionId}.
     * Active pods invoke {@code onNudge} to immediately check {@link #pollAbort} / {@link #drainSteer}.
     * Correctness NEVER depends on nudges arriving — step/tool boundaries always poll durably.
     */
    AutoCloseable subscribeNudge(String sessionId, Runnable onNudge);
}
```
- **Default implementation**: `InMemoryRunControlPlane` (backed by `ConcurrentHashMap` + `ConcurrentLinkedQueue`, zero deps).
- **Closing the `FollowUp` Evaporation Race (User Case 2)**:
  1. `AgentSession` **never** calls `followUpQueue.clear()` on normal exit (unlike the old local-only `finally` block).
  2. Before `AgentLoop` exits and releases `SessionLease`, it performs a final `controlPlane.pollFollowUp(sessionId)` **while still holding the lease**. Only when empty does it release the lease.
  3. On Pod B, when `ConcurrentRunPolicy.FOLLOW_UP` (or `POST /follow-up`) publishes a `FollowUp` command and then checks `!leaseManager.isLeased(sessionId)` (i.e., Pod A just exited in that millisecond window), Pod B immediately attempts to acquire the lease, poll the queued `FollowUp`, and start the turn itself (or returns `202` if another pod already grabbed it). **Zero lost messages under any interleaving.**

#### 3.2.3 `ConcurrentRunPolicy`
```java
public enum ConcurrentRunPolicy {
    /** Reject concurrent /run with ConcurrentRunException (HTTP 409). Default. */
    REJECT,
    /** Enqueue the incoming user message as a mid-turn Steer signal for the active pod. */
    STEER,
    /** Enqueue the incoming user message into the durable Follow-Up queue. */
    FOLLOW_UP,
    /** Publish Abort to the active pod, wait up to a bounded grace window for lease release, then start. */
    INTERRUPT
}
```
Configured on `AgentRuntime.Builder.concurrentRunPolicy(...)` (default `REJECT` for full backward compatibility) and overridable per request in `RunOptions`.

#### 3.2.4 Non-Blocking Suspended HITL (`ApprovalMode`) & `resumeApproval(...)`
1. **New enum `ApprovalMode`** (on `AgentRuntime.Builder` & `RunOptions`):
   - `BLOCKING` (default when an `ApprovalDecision.Handler` is configured — 100% backward compatible for CLI, tests, and single-node apps).
   - `SUSPEND` (recommended for stateless multi-pod deployments): when a tool evaluates to `REQUIRE_APPROVAL` and is not already granted via `ApprovalGrantEntry`:
     - `ToolBatchExecutor` persists a `SessionEntry.PendingApprovalEntry` capturing `completedResults`, `pendingToolCall`, `remainingToolCalls`, `completedToolDetails`, `completedApprovalModifications`, and routing hints (`modelId`, `providerId`, `policyFingerprint`).
     - Emits `AgentEvent.ApprovalRequested(...)`.
     - Exits `AgentLoop` cleanly with `StopReason.TOOL_USE` and **`RunTerminationReason.SUSPENDED_WAITING_APPROVAL`**, returning `RunResult` with `Optional<PendingApprovalInfo> pendingApproval()`.
     - Immediately releases the virtual thread, SSE stream, and `SessionLease`!

2. **New `AgentSession.resumeApproval(...)` API**:
   ```java
   public RunResult resumeApproval(
           String approvalId,
           ApprovalDecision decision,
           RunOptions runOptions,
           AbortSignal externalSignal,
           Consumer<AgentEvent> perRunListener
   )
   ```
   Execution sequence on *any* Pod B:
   1. Verify `SessionAccessPolicy` against `session.principal()`.
   2. Acquire `SessionLease` (throws `SessionBusyException` / `ConcurrentRunException` if busy).
   3. Project active branch and locate matching `PendingApprovalEntry` (`status == "PENDING"`). Reject with `IllegalStateException` / HTTP `409` if missing or already resolved.
   4. Call `controlPlane.tryClaimApproval(sessionId, approvalId, ownerId)` — **guarantees exactly-once execution** even if duplicate `POST /approve` requests hit Pod B and Pod C simultaneously (Case 5).
   5. Re-validate `PermissionPolicy` from the resolved `RunOptions` (fail-closed if policy was tightened to `DENY` since suspension; never relies on persisted credentials — Case 7).
   6. Emit `AgentEvent.ApprovalResolved(...)` and append a `PendingApprovalEntry(..., status="RESOLVED")` audit record.
   7. If `decision.kind() == APPROVE_SESSION`, persist `SessionEntry.ApprovalGrantEntry(toolName, policyFingerprint, cleared=false)`.
   8. Execute the approved tool (with modified arguments if `decision.hasModifiedArguments()`, reusing RFC-013's fail-closed JSON validation and `[Approved with user-modified arguments: ...]` prefix) OR build error `ToolResult` on `REJECT`.
   9. Continue executing `remainingToolCalls` in the batch via `ToolBatchExecutor`:
      - If another tool in the same batch also requires approval, suspend again with a new `PendingApprovalEntry` carrying all accumulated results so far!
      - Once the batch completes, append the single complete `Message.ToolMessage` (matching all `toolCalls` in the original `AssistantMessage` in order!) and re-enter `AgentLoop`'s inner step loop seamlessly.

3. **Dangling Approval & Crash Self-Healing (Cases 4 & 8)**:
   - **`PendingApprovalPolicy`** (on `AgentRuntime.Builder`):
     - `SUPERSEDE_AND_CONTINUE` (default): when a new `prompt(userMessage)` arrives while `activePendingApproval()` is present, `AgentLoop` appends `PendingApprovalEntry(..., status="SUPERSEDED")`, closes the dangling `AssistantMessage(tool_calls)` by appending a complete `Message.ToolMessage` (preserving any `completedResults` and marking the pending + remaining calls as `ToolResult.error("Superseded by new user message")`), and proceeds with the new `UserMessage`. Guarantees LLM providers never fail with HTTP 400!
     - `REJECT_UNTIL_RESOLVED`: rejects new `prompt(...)` with `PendingApprovalConflictException` until the pending approval is resolved.
   - **Worker Crash Recovery (Case 8)**: If a pod crashed (OOM/power loss) after persisting `AssistantMessage(tool_calls)` but before persisting either `ToolMessage` or `PendingApprovalEntry`, the next pod acquiring the lease detects the unclosed `tool_calls` tail and appends a recovery `Message.ToolMessage` with `ToolResult.error("Interrupted by worker failure before completion")` before continuing.
   - **Deterministic Tool Idempotency Key**: Add `default String idempotencyKey()` on `ToolContext` returning `sessionId + ":" + runId + ":" + toolCallId`, so business tools can pass it directly to payment/order/external APIs.

4. **Model Auto-Rehydration & Graceful Shutdown (Cases 1 & 7)**:
   - Optional `@FunctionalInterface ModelBindingResolver` on `AgentRuntime.Builder`:
     `Optional<AgentSession.ModelBinding> resolve(String providerId, String modelId, ReasoningEffort effort, Principal principal)`.
     When `openSession(sessionId, principal)` runs on Pod B and `SessionProjection.activeModel()` is present (and no per-run `RunOptions` override applies), `AgentSession` invokes the resolver to auto-hydrate `ModelBinding`.
   - `AgentRuntime.shutdownGracefully(Duration gracePeriod)`:
     - Sets an `AtomicBoolean shuttingDown = true` (rejecting new runs with `RuntimeShuttingDownException` → HTTP `503 Service Unavailable`);
     - Signals active `AgentLoop`s to stop cleanly at the next step boundary (draining in-flight step & persisting state before exiting);
     - Waits up to `gracePeriod`, then triggers `AbortSignal` on remaining stragglers and calls `leaseManager.releaseAllForOwner(runtimeInstanceId)`.

---

### 3.3 `openhusky-agui` Upgrades

#### 3.3.1 `EventStreamLog` SPI (Cross-Pod Resumable SSE)
Package: `dev.openhusky.agui`.

```java
public interface EventStreamLog {

    record SequencedEvent(long sequenceId, AgUiEvent event) {}

    /** Appends an event for {@code runId} and returns its strictly monotonic sequence ID (>= 1). */
    long append(String runId, AgUiEvent event);

    /** Returns all retained events with {@code sequenceId > afterSequenceId} in ascending order. */
    List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit);

    /** Marks the run stream terminal (retains events for replay TTL, wakes active tailers). */
    void markTerminal(String runId);

    /** Checks whether events after {@code afterSequenceId} are still available (false if trimmed/expired). */
    boolean hasCursor(String runId, long afterSequenceId);

    /** Subscribes to live events for {@code runId} (subscribe-before-replay avoids gap races). */
    AutoCloseable subscribe(String runId, Consumer<SequencedEvent> listener);
}
```
- **Default implementation**: `InMemoryEventStreamLog` (bounded per-run ring buffer with configurable max events & TTL, zero deps).
- **Gap-Free Reconnect Algorithm** (`GET /runs/{runId}/stream` with `Last-Event-ID: <seq>`):
  1. Subscribe to `eventStreamLog.subscribe(runId, bufferQueue::add)` **first** (before reading history);
  2. Verify `eventStreamLog.hasCursor(runId, lastSeq)`: if expired/trimmed, emit `STATE_SNAPSHOT` + `MESSAGES_SNAPSHOT` reconstructed from `SessionStore` via `AgUiSessionProjector`, then switch to live tailing (or close if terminal);
  3. Replay `readAfter(runId, lastSeq, ...)` tracking `highWaterSeq`;
  4. Drain `bufferQueue`, skipping any `event.sequenceId() <= highWaterSeq`;
  5. Switch to direct live streaming until terminal event (`RUN_FINISHED` / `RUN_ERROR`).
- Every SSE frame encoded by `AgUiSseCodec` emits `id: <seq>\n` when `sequenceId > 0`.

#### 3.3.2 HTTP Endpoints (`AgUiJdkHttpHandler` & `OpenHuskyAgUiMvcController`)
All endpoints enforce `AgUiHttpPrincipalResolver` + `SessionAccessPolicy`:

| Endpoint | Behavior in Stateless Multi-Pod Mode |
| :--- | :--- |
| `POST /run` | Starts run (streaming SSE with `id: <seq>`). If session is leased by another pod, applies `ConcurrentRunPolicy` (`409` for `REJECT`; `202 Accepted` with `{"status":"queued","mode":"steer\|follow_up"}` for `STEER`/`FOLLOW_UP`). If `ApprovalMode.SUSPEND` triggers, emits `openhusky:approval_requested` + `RUN_FINISHED` (metadata `terminationReason: "SUSPENDED_WAITING_APPROVAL"`, `approvalId`) and closes SSE cleanly. |
| `POST /approve` | **Blocking mode**: resolves local `AgUiApprovalBroker` or publishes via `RunControlPlane`. **Suspend mode**: resolves `RunOptions` via `AgUiRunOptionsResolver`, invokes `session.resumeApproval(...)` on **whichever pod received the request**, and streams the resumed run via SSE (or returns `200 OK` JSON if `Accept: application/json`). Returns `409` if `approvalId` was already claimed/consumed. |
| `POST /steer` | Publishes `Command.Steer` to `RunControlPlane` (works regardless of which pod holds the lease); returns `202 Accepted`. |
| `POST /follow-up` | **New.** Publishes `Command.FollowUp` to `RunControlPlane` (with atomic lease handoff if no pod is active); returns `202 Accepted`. |
| `POST /abort` | Publishes `Command.Abort` to `RunControlPlane` (and aborts locally if this pod owns the run); returns `202 Accepted`. |
| `GET /runs/{runId}/stream` | **New.** Re-attaches to an in-flight or recently completed run from *any* pod using `Last-Event-ID` header (or `?afterSeq=` query param). |
| `GET /threads/{threadId}/status` | **New.** Returns `{"threadId", "state": "IDLE\|RUNNING\|SUSPENDED_WAITING_APPROVAL", "activeRunId", "pendingApproval": {...}}` so reconnecting UIs know whether to attach SSE, show an approval card, or render idle state. |

---

### 3.4 New Outer-Ring Modules: `cluster/openhusky-session-jdbc` & `cluster/openhusky-cluster-jdbc`

To allow Java teams to deploy stateless multi-pod OpenHusky on Kubernetes with **zero extra middleware beyond their existing PostgreSQL or MySQL database**, Phase 1 ships two pure-JDBC modules under `cluster/` (using virtual directory grouping with `<relativePath>../../pom.xml</relativePath>`, zero Spring, zero JPA, zero Hibernate; tested 100% offline with H2 in PostgreSQL/MySQL compatibility modes):

#### 3.4.1 `cluster/openhusky-session-jdbc` (`dev.openhusky:openhusky-session-jdbc`)
- Depends ONLY on `openhusky-session` + JDK `java.sql` (`javax.sql.DataSource`).
- Class: `dev.openhusky.session.jdbc.JdbcSessionStore implements SessionStore` (with `JdbcDialect`: `POSTGRESQL`, `MYSQL`, `H2`, auto-detected from `DatabaseMetaData`).
- Optional `schemaAutoInit(true)` for quickstart; ships standalone versioned SQL migration files (`V1__openhusky_session.sql`) for production Flyway/Liquibase teams.

#### 3.4.2 `cluster/openhusky-cluster-jdbc` (`dev.openhusky:openhusky-cluster-jdbc`)
- Depends on `openhusky-session-jdbc`, `openhusky-core`, and `openhusky-agui` (`<optional>true</optional>`) + JDK `java.sql`.
- Provides:
  - `JdbcSessionLeaseManager implements SessionLeaseManager` (atomic CAS acquire & renew, monotonic `fencing_token` per session);
  - `JdbcRunControlPlane implements RunControlPlane` (durable inbox table + atomic `tryClaimApproval` + configurable poll interval, plus optional dedicated-connection PostgreSQL `LISTEN/NOTIFY` fast nudge that automatically bypasses PgBouncer transaction pools when disabled);
  - `JdbcEventStreamLog implements EventStreamLog` (DB-backed ordered SSE event table with TTL cleanup, sufficient for small-to-medium concurrency without Redis).

#### 3.4.3 Reference SQL Schema (PostgreSQL / MySQL / H2 Compatible)

```sql
-- 1. Session headers, active leaf pointer, and monotonic fencing epoch
CREATE TABLE openhusky_sessions (
    session_id     VARCHAR(128) PRIMARY KEY,
    owner_id       VARCHAR(128),
    tenant_id      VARCHAR(128),
    title          VARCHAR(512),
    active_leaf_id VARCHAR(128),
    fencing_epoch  BIGINT       NOT NULL DEFAULT 0,
    metadata_json  TEXT,
    created_at     TIMESTAMP    NOT NULL,
    updated_at     TIMESTAMP    NOT NULL
);
CREATE INDEX idx_oh_sessions_tenant_updated ON openhusky_sessions (tenant_id, updated_at DESC);

-- 2. Append-only session tree entries
CREATE TABLE openhusky_session_entries (
    seq_no       BIGINT       GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    entry_id     VARCHAR(128) NOT NULL UNIQUE,
    session_id   VARCHAR(128) NOT NULL,
    parent_id    VARCHAR(128),
    entry_type   VARCHAR(64)  NOT NULL,
    payload_json TEXT         NOT NULL,
    created_at   TIMESTAMP    NOT NULL,
    FOREIGN KEY (session_id) REFERENCES openhusky_sessions (session_id) ON DELETE CASCADE
);
CREATE INDEX idx_oh_entries_session_seq ON openhusky_session_entries (session_id, seq_no);

-- 3. Distributed active-run leases with monotonic fencing token
CREATE TABLE openhusky_session_leases (
    session_id    VARCHAR(128) PRIMARY KEY,
    owner_id      VARCHAR(128) NOT NULL,
    operation     VARCHAR(64)  NOT NULL,
    fencing_token BIGINT       NOT NULL,
    expires_at    TIMESTAMP    NOT NULL,
    updated_at    TIMESTAMP    NOT NULL
);

-- 4. Durable cross-pod control inbox (ABORT / STEER / FOLLOW_UP)
CREATE TABLE openhusky_control_commands (
    seq_no       BIGINT       GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    command_id   VARCHAR(128) NOT NULL UNIQUE,
    session_id   VARCHAR(128) NOT NULL,
    run_id       VARCHAR(128),
    command_type VARCHAR(32)  NOT NULL, -- ABORT | STEER | FOLLOW_UP
    actor_id     VARCHAR(128),
    payload_json TEXT,
    claimed_at   TIMESTAMP,
    created_at   TIMESTAMP    NOT NULL
);
CREATE INDEX idx_oh_ctrl_session_unclaimed ON openhusky_control_commands (session_id, command_type, seq_no);

-- 5. Exactly-once approval claim guard (prevents double-click replay across pods)
CREATE TABLE openhusky_approval_claims (
    approval_id VARCHAR(128) PRIMARY KEY,
    session_id  VARCHAR(128) NOT NULL,
    claimed_by  VARCHAR(128) NOT NULL,
    claimed_at  TIMESTAMP    NOT NULL
);

-- 6. Resumable SSE event log (short-TTL retention, purged periodically)
CREATE TABLE openhusky_run_events (
    run_id       VARCHAR(128) NOT NULL,
    seq_id       BIGINT       NOT NULL,
    event_type   VARCHAR(64)  NOT NULL,
    payload_json TEXT         NOT NULL,
    is_terminal  BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at   TIMESTAMP    NOT NULL,
    PRIMARY KEY (run_id, seq_id)
);
CREATE INDEX idx_oh_run_events_created ON openhusky_run_events (created_at);
```

#### 3.4.4 Phase 2 Optional Accelerator: `openhusky-cluster-redis`
For high-concurrency C-end traffic (thousands of concurrent SSE streams & sub-5ms control wakeups), a subsequent optional module will implement:
- `RedisSessionLeaseManager`: atomic `SET NX PX` + Lua heartbeat renewal / owner-checked release + `INCR` fencing token;
- `RedisNudgeRunControlPlane`: decorator wrapping any durable `RunControlPlane` (e.g., `JdbcRunControlPlane`) with 1ms Redis Pub/Sub wakeups;
- `RedisEventStreamLog`: Redis Streams (`XADD MAXLEN ~ 2000`, `EXPIRE`, `XRANGE`) paired with **1–N shared Pub/Sub multiplexer connections per pod** (never 1 `XREAD BLOCK` connection per SSE client!).

---

### 3.5 `openhusky-spring-boot-starter` & `openhusky-bom` Integration
- Add `openhusky-session-jdbc` and `openhusky-cluster-jdbc` to `openhusky-bom/pom.xml`.
- Properties under `openhusky.cluster.*`:
  - `openhusky.cluster.mode`: `in-memory` (default) | `jdbc`
  - `openhusky.cluster.approval-mode`: `blocking` | `suspend`
  - `openhusky.cluster.concurrent-run-policy`: `reject` | `steer` | `follow-up` | `interrupt`
  - `openhusky.cluster.lease-ttl`: `30s`
  - `openhusky.cluster.schema-auto-init`: `false` (fail-safe default in production)
- `OpenHuskyClusterAutoConfiguration` activates conditionally when `DataSource` and `openhusky-cluster-jdbc` are on the classpath and `openhusky.cluster.mode=jdbc`.
- `OpenHuskyAgUiMvcController` exposes `/follow-up`, `/runs/{runId}/stream`, `/threads/{threadId}/status`, and Suspend/Resume `/approve`.
- Hooks Spring's `SmartLifecycle` / `DisposableBean` into `AgentRuntime.shutdownGracefully(...)` for clean K8s `SIGTERM` draining.

---

## 4. Verification Matrix: All 9 User Cases Covered

| # | User / Ops Case | Verified Mechanism |
| :--- | :--- | :--- |
| 1 | Turn 1 → Pod A, Turn 2 → Pod B | Shared `JdbcSessionStore` + persisted `ApprovalGrantEntry` + `ModelBindingResolver` auto-hydration |
| 2 | Pod A running, `/steer` or `/follow-up` hits Pod B (or unified `/run` + `ConcurrentRunPolicy`) | `RunControlPlane` durable inbox + fast nudge + atomic lease-release follow-up handoff (zero evaporation) |
| 3 | Mixed tool batch (`read` + `refund` + `email`) suspends on Pod A; `/approve` (with optional modified args) hits Pod B days later | `PendingApprovalEntry` checkpoint → release thread/SSE/lease → Pod B executes `refund` + `email`, writes single complete `ToolMessage`, re-enters `AgentLoop` |
| 4 | User ignores approval card and types a new message directly | `PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE` marks approval `SUPERSEDED`, closes dangling `ToolMessage`, continues without LLM 400 |
| 5 | Weak network / double-click sends duplicate `POST /approve` to Pod B & Pod C | `openhusky_approval_claims` PK insert (`tryClaimApproval`) enforces cluster-wide exactly-once execution |
| 6 | Mobile background / page refresh disconnects SSE, reconnects to Pod B | `DisconnectPolicy.DETACH` + `GET /runs/{runId}/stream` (`Last-Event-ID`) + subscribe-before-replay deduplication (fallback `STATE_SNAPSHOT`) |
| 7 | K8s rolling deploy sends `SIGTERM` to active Pod A | `shutdownGracefully(gracePeriod)` returns `503` for new runs, stops at next step checkpoint, releases leases cleanly |
| 8 | Pod A OOM crashes mid-tool-execution | Next pod self-heals dangling `AssistantMessage(tool_calls)` with error `ToolResult`; `ToolContext.idempotencyKey()` enables downstream dedup |
| 9 | Multi-tenant BYOK (`RunOptions`) across Pod A → Pod B approval resume | Zero secrets persisted in `PendingApprovalEntry`; Pod B re-resolves `LlmClient` & `PermissionPolicy` via `AgUiRunOptionsResolver` |

---

## 5. Phased Implementation Plan (Ready for Subagent Execution)

To keep PRs small, reviewable, and 100% green on `./mvnw -B -ntp test` at every step:

1. **Stage 1 — `openhusky-session` + `openhusky-core` Distributed SPIs & Suspend HITL**:
   - `StaleSessionWriteException`, fenced/CAS `SessionStore` defaults, `ApprovalGrantEntry`, `PendingApprovalEntry`, `SessionProjection` updates & `SessionJsonCodec` round-trip tests;
   - `SessionLeaseManager` + `InMemorySessionLeaseManager` + heartbeat renewal + fencing enforcement;
   - `RunControlPlane` + `InMemoryRunControlPlane` + `ConcurrentRunPolicy` + atomic follow-up release handoff;
   - `ApprovalMode.SUSPEND`, `AgentSession.resumeApproval(...)`, `PendingApprovalPolicy`, crash self-healing, `ToolContext.idempotencyKey()`, `ModelBindingResolver`, `shutdownGracefully(...)`;
   - **Dual-Runtime Simulated Multi-Pod Test Suite** (two independent `AgentRuntime` instances sharing one `InMemorySessionStore` + `InMemorySessionLeaseManager` + `InMemoryRunControlPlane` verifying all 9 cases).
2. **Stage 2 — `openhusky-agui` Resumable Streams & Multi-Pod Endpoints**:
   - `EventStreamLog` + `InMemoryEventStreamLog`, `id: <seq>` in `AgUiSseCodec`, subscribe-before-replay reconnect logic;
   - `/follow-up`, `/runs/{runId}/stream`, `/threads/{threadId}/status`, and Suspend/Resume `/approve` on `AgUiRunner` + `AgUiJdkHttpHandler`;
   - Dual-HTTP-Server (`Pod A` & `Pod B`) wire tests over JDK `HttpServer`.
3. **Stage 3 — `cluster/openhusky-session-jdbc` & `cluster/openhusky-cluster-jdbc`**:
   - Register `<module>cluster/openhusky-session-jdbc</module>` and `<module>cluster/openhusky-cluster-jdbc</module>` in root `pom.xml` (inheriting via `<relativePath>../../pom.xml</relativePath>`);
   - Pure JDBC implementations (`JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcEventStreamLog`), SQL migrations, ArchUnit guardrail tests (`SessionJdbcArchitectureGuardrailTest`, `ClusterJdbcArchitectureGuardrailTest`);
   - Full dual-pod H2 integration tests (PostgreSQL & MySQL compatibility modes) running 100% offline in `./mvnw test`.
4. **Stage 4 — `openhusky-bom`, `openhusky-spring-boot-starter`, `openhusky-otel` & Docs**:
   - BOM entries, Spring Boot auto-configuration, MVC controller endpoints, `SmartLifecycle` graceful shutdown, OTel attributes (`openhusky.run.suspended`, `openhusky.lease.epoch`), README & module `AGENTS.md` updates.
5. **Stage 5 (Follow-up) — `cluster/openhusky-cluster-redis`**:
   - Optional Redis Lua lease + Pub/Sub nudge + Redis Streams multiplexed `EventStreamLog`.
