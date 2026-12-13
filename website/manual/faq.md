# Frequently Asked Questions

Answers to the most common architectural, durability, persistence, protocol, and production operations questions for OpenHusky `0.7.2`.

---

## 1. Architecture & JDK 17/21 Virtual Threads

### Why is OpenHusky built as a zero-framework Java 17+ microkernel?
Enterprise Java services run in diverse environments — Spring Boot 3.x microservices, plain JDK CLI/desktop workbenches, or custom internal RPC containers. Keeping `openhusky-ai`, `openhusky-session`, `openhusky-core`, `protocols/*`, `sandbox/*`, `extensions/*`, and `cluster/*` free of Spring, Reactor, Netty, Servlet APIs, and JPA/Hibernate ensures you can embed OpenHusky anywhere with minimal transitive dependencies, deterministic startup, and zero framework lock-in. Optional Spring Boot 3.x auto-configuration lives strictly in `openhusky-spring-boot-starter`, enforced by 15 ArchUnit guardrail suites.

### How does OpenHusky support both JDK 17 and JDK 21+ Virtual Threads?
The compilation baseline is Java 17 (`<maven.compiler.release>17</maven.compiler.release>`), while all executors and threads route through `dev.openhusky.ai.util.HuskyExecutors` (`newVirtualOrCachedExecutor`, `newThreadFactory`, `startThread`, `isVirtual`, `close`). When deployed on JDK 21+, `HuskyExecutors` automatically activates native `VirtualThread` execution without requiring a separate artifact or flag; on JDK 17, it falls back cleanly to named daemon platform threads. All internal locks use `ReentrantLock` rather than `synchronized` across blocking I/O to remain virtual-thread friendly.

### Do I need `openhusky-spring-boot-starter` to use OpenHusky?
No. Every core, durable, protocol (`openhusky-agui`, `openhusky-mcp`, `openhusky-a2a`), and JDBC cluster (`openhusky-cluster-jdbc`) capability is pure Java 17+ and uses JDK's built-in `com.sun.net.httpserver` for standalone HTTP/SSE hosting. Use `openhusky-spring-boot-starter` when you want declarative `application.yml` configuration, Spring MVC controllers, Micrometer bridging, and Spring `SmartLifecycle` integration.

---

## 2. Direct vs. Durable Execution & Unified Loop

### What is the difference between Direct Mode (`AgentSession.prompt()`) and Durable Mode (`DurableTurnRuntime`)?
- **Direct Mode (`AgentSession.prompt()`)** executes synchronously on the caller's pod with zero extra durable queue round-trips, supporting `EagerToolDispatcher` and `promptStructured()`. It is ideal for low-latency interactive chat and local CLIs.
- **Durable Mode (`DurableTurnRuntime.submit()`)** adds strict per-session FIFO queueing (`openhusky_turns`), DB-clock fencing leases, synchronous `ContinuationCheckpoint` persistence, write-ahead tool journaling (`openhusky_turn_tool_executions`), fail-closed unknown-effect reconciliation, and cross-pod resumable SSE (`Last-Event-ID`).

### Do I have to rewrite my agents, tools, or guardrails to enable Durable Mode?
No. Both modes drive the exact same `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)` kernel — parameterized by `DirectTurnHost` vs. `DurableTurnHost` (RFC-029). Your `@Tool` definitions, `ToolProvider`s, `InputGuardrail`s, `OutputStreamGuardrail`s, `PermissionPolicy`, `QuotaPolicy`, `AgentProfile` handoffs, `SessionCompactor`, and `ScheduleDispatcher` work identically in both modes.

### Can I mix `AgentSession.prompt()` and `DurableTurnRuntime.submit()` on the same `sessionId`?
No — by design, session mode adoption is one-way and fail-closed. Once a `sessionId` receives a durable turn (or starts in `durable_mode = TRUE`), any subsequent inline mutation via `AgentSession` is rejected with `DurableSessionConflictException` (`HTTP 409`) so an unjournaled inline write can never corrupt durable checkpoints or branch ancestry. If you need to branch back into a direct interactive session, call `fork()` to create a new `sessionId`.

### Are `EagerToolDispatcher` and `promptStructured()` supported in Durable Mode?
Not in RFC-028 v1. `DurableTurnHost` disables `EagerToolDispatcher` (`disableEagerExecution = true`) so every tool batch commits cleanly in step order, and `DurableTurnRuntime.submitStructured(...)` throws `UnsupportedOperationException` (passing `"responseFormat"` / `"structuredOutput"` in `TurnSubmission.metadata()` is also rejected). For typed structured extraction, run `AgentSession.promptStructured(...)` in Direct Mode or return structured JSON from a tool.

---

## 3. Crash Recovery, `kill -9` & Unknown-Effect Reconciliation

### What happens if a worker pod crashes (`kill -9` or OOM) mid-turn?
Once the worker's unified heartbeat stops and `openhusky_session_leases.expires_at <= dbNow`, another healthy pod's reaper (`reclaimStaleOnce()`) atomically increments `fencing_token = fencing_token + 1` (immediately fencing any zombie pod writes via `StaleTurnOwnershipException`), increments `recovery_attempts`, revokes the old stream writer, and transitions the turn back to `QUEUED`. When claimed, `DurableTurnHost` resumes from `ContinuationCheckpoint` without re-calling completed LLM steps or re-running finalized tools.

### How does OpenHusky prevent duplicate charges or mutations after a crash?
Three coordinated safeguards protect non-`readOnly` tools:
1. **Write-Ahead `DISPATCHED` Journal**: Before calling a mutating tool, `ToolInvocationRunner` persists a `DISPATCHED` row in `openhusky_turn_tool_executions`.
2. **Step-Unique 69-Char `ToolContext.idempotencyKey()`**: Every invocation receives a deterministic `ohv1:<sha256>` key derived from `(sessionId, turnId, assistantMessageEntryId, toolCallId)` so downstream payment/order APIs can deduplicate retries end to end.
3. **Fail-Closed `ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`**: Non-`readOnly` tools default to `SUSPEND_FOR_RECONCILIATION`. If a worker dies mid-execution, the turn parks in `SUSPENDED_UNKNOWN_EFFECT` rather than blindly retrying or letting the LLM invent a duplicate call.

### Who can resolve a `SUSPENDED_UNKNOWN_EFFECT` turn, and what options exist?
Only a `Principal` authorized by BOTH `SessionAccessPolicy` AND `TurnReconciliationPolicy` (which defaults to `TurnReconciliationPolicy.denyAll()`). An authorized operator inspects `listUnknownEffects(operator, turnId)` (using `durableIdempotencyKey()` against the external ledger) and calls `reconcileUnknownEffect(...)` (or `POST /agui/turns/{turnId}/reconcile`) with one of four `ReconciliationResolution` types:
- `SUPPLY_RESULT`: Record the verified external outcome (`JournalResultPayload`) without re-running the tool.
- `ALLOW_RETRY`: Confirm the external side effect never happened and allow one guarded re-execution.
- `FAIL_TO_MODEL`: Feed a structured error back to the LLM to decide the next step.
- `CANCEL_TURN`: Abort the turn cleanly with session cleanup.

### How does `ApprovalMode.SUSPEND` differ from `ApprovalMode.BLOCKING` in multi-pod deployments?
In `BLOCKING` mode, the worker thread stays blocked waiting on an in-memory `AgUiApprovalBroker`, so the approval callback must hit the same JVM. In `ApprovalMode.SUSPEND`, requesting approval releases the session lease, advances `fencing_token + 1`, frees the virtual thread, and persists `SUSPENDED_WAITING_APPROVAL` (with `openhusky_approvals` in durable mode). Any pod in the cluster can handle `resumeApproval(...)` / `POST /agui/approve`, and `RunOptionsResolver` rehydrates per-tenant `LlmClient` secrets fresh when execution resumes — zero secrets are ever stored in the database.

---

## 4. Storage, SQLite / PG / MySQL & Custom Non-JDBC SPI

### Can I run Durable Execution (`DurableTurnRuntime`) with SQLite?
`openhusky-session-sqlite` implements `SessionStore` (`SqliteSessionStore`) for single-node direct sessions (`openhusky.session.store=sqlite`), such as `openhusky-harness` and local desktop apps. Out-of-the-box durable turn queues (`JdbcTurnStore`, `JdbcToolExecutionJournal`, `JdbcApprovalStore`) live in `openhusky-cluster-jdbc` targeting PostgreSQL 13+, MySQL 8.0/8.4+, and H2 (plus `InMemoryTurnStore` in `openhusky-core` for local dev/tests).

### Can I use OpenHusky's Durable Engine with Redis, MongoDB, Temporal, or an internal message queue instead of JDBC?
Yes. `openhusky-core` has zero `java.sql.*` dependencies. You can either:
1. Implement the pure-Java SPIs (`TurnStore`, `ToolExecutionJournal`, `ApprovalStore`, `SessionLeaseManager`, `RunControlPlane`, `SessionStore`) backed by your own datastore; or
2. Drive OpenHusky's 11-phase durable continuation state machine directly from an external orchestrator (e.g., Temporal or MQ workers) via `DurableExecutionBridge.forRuntime(runtime).executeTurn(request)`.

### How do I run OpenHusky on Oracle, SQL Server, Dameng (DM8), or OceanBase?
Implement `dev.openhusky.session.jdbc.SqlDialect` (override `name()`, `matches(...)`, `priority()`, DDL types, `appendLimitOffset`, `appendForUpdateSkipLocked`, `currentTimestampUtcSql`, and `isDuplicateKeyException`), register it via `META-INF/services/dev.openhusky.session.jdbc.SqlDialect`, and provision matching `V1–V5` DDL scripts via Flyway/Liquibase.

---

## 5. Tools, Guardrails, Protocols & Sandboxes

### Why are my registered tools or MCP tools being denied by the runtime?
`AgentRuntime` defaults to `PermissionPolicy.failClosed()` (all tools denied unless explicitly permitted), and remote MCP tools default to `trustReadOnlyHint = false`. Explicitly allow tools by name or prefix wildcard (`mcp__<server>__<tool>`, `transfer_to_<profile>`), keeping precedence in mind: `DENY > REQUIRE_APPROVAL > ALLOW`.

### How do AG-UI SSE streams survive pod restarts and mobile network drops?
In `openhusky-agui`, `DurableAgUiStreamBridge` persists every sequenced event (`id: <seqId>`) and `OpenSpansSnapshot` (`open_spans_json`) into `EventStreamLog` (`JdbcEventStreamLog`). When a client reconnects to `GET /agui/turns/{turnId}/events` with `Last-Event-ID`, `AgUiRunStreamTailer` replays missed frames (or reconstructs a clean `STATE_SNAPSHOT` / `MESSAGES_SNAPSHOT` if retention trimmed old frames) and continues streaming across worker crashovers — synthesizing closing frames (`TEXT_MESSAGE_END`, `TOOL_CALL_END`, `STEP_FINISHED`) for any spans abandoned mid-crash.

---

## 6. Spring Boot & Production Operations

### Why does Spring Boot fail startup or return `403` on AG-UI, A2A, or DevUI routes?
All HTTP surface integrations are **fail-closed by default**:
- `openhusky.agui.mvc.allow-anonymous` and `openhusky.a2a.allow-anonymous` default to `false`; register `SpringAgUiPrincipalResolver` / `SpringA2aPrincipalResolver` in production (only set `allow-anonymous: true` for local dev).
- `openhusky.devui.enabled` defaults to `false`, and `openhusky.devui.allow-remote` defaults to `false` (rejecting non-loopback peers and `X-Forwarded-*` proxy headers with `403`).

### What happens to active durable turns during a Kubernetes rolling deploy (`SIGTERM`)?
`OpenHuskyDurableLifecycle` (`SmartLifecycle`) calls `DurableTurnRuntime.shutdownGracefully(gracefulShutdownTimeout)` (`15s` default). The pod stops claiming new turns and signals active workers with `AbortCause.COOPERATIVE_YIELD`. Active turns checkpoint cleanly at the next step boundary, increment `yield_count` **without** consuming `recoveryAttempts`, release leases (`fencing_token + 1`), and get picked up immediately by healthy pods. Make sure `terminationGracePeriodSeconds` in Kubernetes exceeds `graceful-shutdown-timeout`.

## Next Steps

- [Durable Execution Overview](/durable/) — Deep dive into guarantees and Direct vs. Durable trade-offs.
- [Production Operations Handbook](/manual/production-handbook) — Flyway `V1–V5`, MySQL UTC clocks, and PromQL alerts.
- [Testing & Troubleshooting Manual](/manual/testing-and-troubleshooting) — Offline fault injection and complete error taxonomy.
