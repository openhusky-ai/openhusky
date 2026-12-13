# RFC-019: Durable Scheduled Wakeup, Bounded Recurrence & Time-Aware Long-Running Agents

- **Status**: Polished (Post Adversarial Benchmark & Codebase/SQL Audit)
- **Target Version**: `0.6.0` (developing on `0.5.2-SNAPSHOT`)
- **Depends On**: [RFC-014: Distributed Stateless Runtime](014-distributed-stateless-runtime.md), [RFC-018: Non-Destructive `Command.Inject` & Unified Async Subagents](018-async-subagents-and-durable-wakeup.md)
- **Affected Modules**: `core/openhusky-core`, `cluster/openhusky-cluster-jdbc`, `protocols/openhusky-agui`, `protocols/openhusky-otel`, `integrations/openhusky-spring-boot-starter`
- **Hard Invariants**:
  - Zero Spring / Zero Reactor / Zero Netty / Zero Quartz / Zero JDBC in `core/openhusky-core` (Java 17 compilation baseline, automatic JDK 21+ Virtual Threads via `HuskyExecutors`, `ReentrantLock` only).
  - Strict layer direction enforced by 13 ArchUnit suites (`cluster/openhusky-session-sqlite` MUST NOT depend on `core/openhusky-core`; `JdbcScheduleStore` lives directly in `dev.openhusky.cluster.jdbc`; `OpenHuskyProperties.Schedule` references zero optional integration types).

---

## 1. Problem Statement & Scope

Interactive request-response loops only wake an agent when a human sends a request. Production agents frequently require **durable, time-driven wakeups** across minutes, hours, or days without holding JVM threads, SSE sockets, or session leases open:

1. **Long-Running Delayed Sleep (`ONCE_DELAY` / `ONCE_AT`)**: *"Check an external CI deployment / refund settlement without webhooks in 3 minutes (or at `2026-12-10T09:00:00+08:00`); if a background subagent finishes first, cancel the timer automatically."*
2. **Bounded Recurring Patrols (`INTERVAL` / `CRON`)**: *"Inspect order anomalies every 15 minutes during business hours (`*/15 9-18 * * MON-FRI` in `Asia/Shanghai`), at most 24 times, auto-expiring in 3 days."*
3. **External Enterprise Scheduler Bridge**: Enterprises already operating XXL-Job, PowerJob, `db-scheduler`, Quartz, Temporal, RocketMQ delayed messages, or Redis ZSET must be able to wake OpenHusky sessions cleanly in ~10 lines of glue code while inheriting Fencing Leases, non-destructive `Command.Inject`, HITL protection, and zero-secret BYOK rehydration.

### Explicit Non-Goals (v1)
- **Not a general-purpose batch/ETL scheduler** (no DAG job chains, no Quartz 11-table cluster).
- **No unbounded eternal cron or self-rearming infinite loops**: Every LLM-created schedule is fail-closed bounded by `minInterval`, `maxFutureHorizon`, `maxFires`, `maxTtl`, per-session/per-tenant quotas, and a **session-level autonomous wakeup cap** that resets only on genuine human user turns.
- **No automatic HITL approval bypass**: Generic scheduled wakeups MUST NEVER bypass or supersede an active `ApprovalMode.SUSPEND` checkpoint (privilege-escalation protection). Host-managed HITL approval expiration (`approvalId`-scoped auto-deny via `tryClaimApproval`) is explicitly separated from LLM `Command.Inject` scheduling.
- **No retroactive session-history deletion or ephemeral child-thread patrols in v1**: Schedules target the owning append-only session; silence suppression (`quietOnNoAction`) suppresses outbound notifications/pushes without mutating `SessionStore`.
- **No SQLite schedule store in `cluster/openhusky-session-sqlite`**: `ArchitectureGuardrailTest` forbids `dev.openhusky.session.sqlite..` from depending on `dev.openhusky.core..`. Single-node restart-surviving schedules (if needed later) belong in a module above `openhusky-core` (e.g., `cluster/openhusky-cluster-sqlite` or a SQLite dialect in `cluster/openhusky-cluster-jdbc`).

---

## 2. Industry Benchmark & Architectural Choices

| System | Mechanism | What OpenHusky Adopts | What OpenHusky Deliberately Avoids |
|---|---|---|---|
| **DeepSeek Harness (`dsh-schedule` + `dsh-time-context`)** | Session-bound schedule state + `<system-reminder>` dynamic clock/elapsed injection | Opt-in `TimeContextInterceptor` injecting ISO timestamp + elapsed duration on the new turn message without mutating static Prompt Cache prefix | Pausing timers whenever a single local process closes |
| **Claude Code (`ScheduleWakeup` / `CronCreate`)** | Prompt-cache-TTL-aware dynamic sleep (`60–240s`), jittered cron with hard 3–7d TTL expiry | Mandatory TTL expiry, random jitter on recurring schedules, explicit prompt-cache hint in tool description | Ephemeral session-only timers lost on process exit |
| **OpenClaw (`Heartbeat` + `Cron`)** | `HEARTBEAT_OK` silence suppression on no-op patrols + persistent schedules | Optional `quietOnNoAction` sentinel suppression tagging outbound events as suppressed | Requiring a single always-on gateway daemon |
| **Cloudflare Agents (`cf_agents_jobs` + DO Alarm)** | Single physical alarm multiplexed over durable job table + `occurrenceKey` idempotency + per-task retry backoff | Deterministic occurrence idempotency (`commandId = "sched:<id>:<fireCount>"`) + single-scanner multiplexing | Vendor lock-in to Durable Objects (and OpenHusky adds explicit permanent-vs-transient circuit breaking to `DEAD_LETTER`) |
| **Temporal Schedules** | Explicit `OverlapPolicy` + `CatchupWindow` single-flight + jitter | Explicit `OverlapPolicy` (`INJECT_AT_STEP`, `SKIP_IF_BUSY`) + single-flight missed-tick coalescing + Vixie/Temporal DST skip rule | Deterministic workflow replay engine tax |
| **LangGraph `/crons`** | Stateful thread-bound crons vs stateless new-thread crons | Stateful session-bound schedules with hard bounds (`maxFires`, `maxAutonomousWakeups`, `maxTtl`) | Unbounded thread bloat or orphaned stateless threads |
| **AgentScope (`durable-worker`) / `db-scheduler`** | Pure-JDBC multi-pod claim (`FOR UPDATE SKIP LOCKED`) + claim lease + dead-execution recovery + DB server clock | Pure-JDBC `openhusky_schedules` with `claimed_by`/`claim_expires_at`, DB `CURRENT_TIMESTAMP` skew resistance, and dialect-safe locking | Fixed schemas lacking `session_id`/`tenant_id` indexes or `TimerCondition` atomic cancellation |
| **Anthropic Managed Agents** | Session-level cross-wakeup cumulative budget parking cleanly to `IDLE` | Session-level autonomous wakeup counter & cumulative wakeup token budget | Proprietary cloud-only runtime |

---

## 3. Core Architecture & Four-State Convergence

```text
  LLM Tool Call (ScheduleToolkit) / Host Java API / External Scheduler Bridge
          │
          ▼
  ┌─────────────────────────────────────────────────────────────────────┐
  │  ScheduleStore SPI (atomic quotas + portable active_dedup_key)      │
  │   - core: InMemoryScheduleStore (single-node / deterministic tests) │
  │   - cluster-jdbc: JdbcScheduleStore (PostgreSQL / MySQL 8 / H2 2.3) │
  │   - future outer ring: cluster/openhusky-cluster-redis (ZSET + Lua) │
  └──────────────────────────┬──────────────────────────────────────────┘
                             │ atomic claimDue(dbNow, instanceId, claimLease, limit)
                             ▼
  ┌─────────────────────────────────────────────────────────────────────┐
  │  ScheduleDispatcher (lightweight daemon scanner + virtual threads)  │
  │   1. Checks AgentRuntime.isShuttingDown() & autonomous wakeup caps  │
  │   2. Verifies session still exists (no zombie session resurrection) │
  │   3. Applies OverlapPolicy (SKIP_IF_BUSY vs INJECT_AT_STEP)         │
  │   4. Publishes idempotent Command.Inject("sched:<id>:<fireCount>")  │
  │   5. Observes synchronous pre-flight + async WakeupOutcome callback │
  │      - Success -> completeFire (advance > now + jitter / COMPLETED) │
  │      - Permanent error (deleted/BYOK revoked) -> CANCELLED/DLQ      │
  │      - Transient error (5xx/429/timeout) -> exp backoff -> DLQ      │
  └──────────────────────────┬──────────────────────────────────────────┘
                             │
                             ▼
  ┌────────────────────────────────────────────────────────────────────────┐
  │  Unified Delivery Channel (RFC-018): RunControlPlane.Command.Inject    │
  │   - Parent BUSY      ─► AgentLoop step boundary (0 skipped tools!)     │
  │   - Parent IDLE      ─► Lease + WakeupRunOptionsResolver + AG-UI Bridge│
  │   - Parent SUSPENDED ─► Never supersede HITL! (skip or wait for resume)│
  │   - Session DELETED  ─► Cancel schedule (never resurrect zombie!)      │
  └────────────────────────────────────────────────────────────────────────┘
```

---

## 4. Detailed Data Model, Cron & SPI Specification

### 4.1 Pure-JDK `CronExpression` (`dev.openhusky.core.schedule.CronExpression`)
- Standard **5-field Unix cron**: `minute (0–59) | hour (0–23) | day-of-month (1–31) | month (1–12 / JAN–DEC) | day-of-week (0–7 / SUN–SAT, 0 and 7 both = Sunday)`.
- Supported syntax: `*`, `*/step`, `a-b`, `a-b/step`, comma lists (`1,15,30`), case-insensitive `JAN–DEC` and `SUN–SAT` names.
- **LLM-friendly DOW ranges**: When `SUN` is used as a range upper bound (e.g., `MON-SUN`, `FRI-SUN`), normalize the upper bound to `7` (`1..7`, `5..7`) rather than rejecting `1 > 0`.
- **Standard Vixie DOM + DOW rule**: When *both* DOM and DOW are restricted (neither is `*`), match if **either** matches; when only one is restricted, match that field.
- **Strict `LocalDateTime`-based DST Semantics** (`ZoneId`, default `UTC`):
  - Progression runs on **`LocalDateTime`** (never `ZonedDateTime.plusHours(1)`, which double-fires on fall-back days!).
  - **Spring-forward gap (non-existent wall time)**: Explicitly **skip/omit** non-existent local times (`zone.getRules().getTransition(ldt).isGap()` → skip and advance to next matching `LocalDateTime`), matching Temporal / Vixie standard.
  - **Fall-back overlap (ambiguous wall time)**: Resolve to **`withEarlierOffsetAtOverlap()`** and enforce strictly `candidate.toInstant().isAfter(after.toInstant())` (if `after` is already at or past the earlier offset of the same wall-clock minute, advance to the next matching `LocalDateTime`, guaranteeing **zero double-firing**).
  - **Bounded search horizon**: 4 years (covers leap day Feb 29), returning `Optional.empty()` for impossible dates (e.g., Feb 31).
- **`minInterval` enforcement on Cron**: `scheduleCron(...)` validates that consecutive sample ticks (`t1`, `t2`, `t3` from `CronExpression.nextAfter`) satisfy `Duration.between(t_i, t_{i+1}) >= minInterval`, preventing LLMs from bypassing `minInterval = 5m` via `* * * * *`.

### 4.2 Enums & Records (`dev.openhusky.core.schedule`)

1. **`ScheduleKind`**: `ONCE_DELAY`, `ONCE_AT`, `INTERVAL`, `CRON`.
2. **`ScheduleStatus`**: `ACTIVE`, `COMPLETED`, `CANCELLED`, `EXPIRED`, `DEAD_LETTER` (lean 5-state machine; no orphaned `PAUSED` state in v1).
3. **`ScheduleDeliveryMode`**:
   - `WAKEUP` (default): publish `Command.Inject` and wake parent session if `IDLE`.
   - `QUIET`: publish `Command.Inject` without waking an `IDLE` parent (delivered on next user turn).
4. **`OverlapPolicy`** (when a due tick fires while `sessionId` is `BUSY` or `SUSPENDED_WAITING_APPROVAL`):
   - `INJECT_AT_STEP` (default for one-shot `ONCE_DELAY` / `ONCE_AT`): publish `Command.Inject` into `RunControlPlane`; consumed at next step boundary if `BUSY` (0 skipped tools) or after `resumeApproval` if `SUSPENDED` (`wakeOnIdle = false` while suspended).
   - `SKIP_IF_BUSY` (default for recurring `INTERVAL` / `CRON`): checked **before** calling `deliverInject(...)` — if `leaseManager.isLeased(sessionId)` OR `sessionStore.loadHead(sessionId).flatMap(h -> h.snapshot().activePendingApproval()).isPresent()`, skip this tick cleanly, do NOT publish `Command.Inject`, and advance `nextRunAt`.
5. **`TimerCondition`**:
   - `NONE`
   - `ON_ANY_INJECT` — auto-cancel if any non-schedule `Command.Inject` arrives for `sessionId`
   - `ON_TASK_COMPLETED(String taskId)` — auto-cancel when background subagent `taskId` completes
   - **Creation-time race check**: When `schedule_wakeup(cancel_on_task_id=...)` is called and a `BackgroundTaskStore` is wired, check if `taskId` is already terminal; if so, return immediately as already satisfied instead of creating a stale timer.
   - **Multi-pod cancellation hook**: `AgentRuntime.deliverInject()` invokes registered `ScheduleStore` condition-cancel hooks on **every pod** (even API/worker pods not running `ScheduleDispatcher` polling), ensuring cross-pod `Command.Inject` delivery cancels matching timers immediately.
6. **`ScheduleRecord`**:
   - `scheduleId`, `sessionId`, `tenantId`, `principalId`, `kind`, `cronExpression`, `intervalSeconds`, `timezone`, `prompt`, `deliveryMode`, `overlapPolicy`, `quietOnNoAction`, `discardOnAbort`, `cancelConditionType`, `cancelConditionTarget`, `status`, `nextRunAt`, `lastRunAt`, `fireCount`, `maxFires`, `expiresAt`, `jitterMaxMs`, `consecutiveFailures`, `maxFailures`, `lastError`, `claimedBy`, `claimExpiresAt`, `dedupKey`, `metadata`, `createdAt`, `updatedAt`.
7. **`ScheduleQuotas`**:
   - `maxActivePerSession` (default `10`), `maxActivePerTenant` (default `200`). Enforced **atomically inside `ScheduleStore.create(record, quotas)`** (under `ReentrantLock` in memory; inside the DB transaction in JDBC) to prevent concurrent TOCTOU races.

### 4.3 `ScheduleStore` SPI

```java
public interface ScheduleStore {
    ScheduleRecord create(ScheduleRecord record, ScheduleQuotas quotas); // atomic quota check + active-only dedupKey idempotency
    Optional<ScheduleRecord> get(String scheduleId);
    List<ScheduleRecord> listBySession(String sessionId, boolean activeOnly);
    int countActiveBySession(String sessionId);
    int countActiveByTenant(String tenantId);
    boolean cancel(String scheduleId, String sessionId, Instant now);
    int cancelAllBySession(String sessionId, Instant now);
    int cancelAbortableBySession(String sessionId, Instant now); // only discardOnAbort == true
    int cancelMatchingCondition(String sessionId, String completedTaskId, Instant now);
    List<ScheduleRecord> claimDue(Instant nowOverride, String ownerInstanceId, Duration claimLease, int limit);
    boolean completeFire(String scheduleId, String ownerInstanceId, ScheduleStatus nextStatus,
                         Instant lastRunAt, Instant nextRunAt, int newFireCount, Instant updatedAt);
    boolean recordFailure(String scheduleId, String ownerInstanceId, ScheduleStatus nextStatus,
                          int consecutiveFailures, Instant nextRunAt, String lastError, Instant updatedAt);
    boolean unclaim(String scheduleId, String ownerInstanceId, Instant updatedAt); // fast release on graceful shutdown
    Optional<Instant> nextDueAt();
}
```

### 4.4 Idempotent `RunControlPlane.publish()` & Multi-Pod JDBC Design

#### Required Contract Hardening in `RunControlPlane`
1. **`RunControlPlane.publish(Command)` MUST be idempotent on `command_id`** (returning `boolean`: `true` if inserted, `false` if already seen; or `publishIfAbsent` with `publish` delegating and ignoring duplicates):
   - **`JdbcRunControlPlane.publish()`**: catch `SQLException` where `JdbcDialect.isDuplicateKey(e)` → return without throwing or emitting duplicate nudges!
   - **`InMemoryRunControlPlane.publish()`**: maintain a bounded concurrent seen-`commandId` cache so duplicate `commandId` calls are idempotent no-ops.
   - **`ScheduleDispatcher`**: emits deterministic attempt-scoped occurrence IDs `commandId = "sched:" + scheduleId + ":" + newFireCount + ":a" + consecutiveFailures` (Cloudflare `occurrenceKey` model, extended with attempt index so transient-failure retries are not silently ignored as duplicates). If Pod A publishes `Command.Inject` and crashes right before `completeFire`, Pod B retries after `claim_expires_at` with the same `consecutiveFailures` and `commandId`, hits idempotent no-op, and advances `completeFire` with **zero double-delivery**; if Pod A fails transiently (e.g. HTTP 503), `recordFailure` increments `consecutiveFailures`, so the backoff retry emits `:a1` and genuinely re-executes. `ControlPlaneBridge.mergeInjects()` additionally deduplicates any queued schedule retries sharing `(scheduleId, fireCount)`.
   - **Committed Inject retries** use answered user messages on the active branch. The runtime identifies schedule attempts strictly from `openhusky.durable.consumedCommandIds` (`sched:<scheduleId>:<fireCount>:a<attempt>`). Top-level business fields and guardrail refusals do not establish completion. Compaction folds monotonically increasing fire counts into `openhusky.committedSchedules` (up to 512 recent schedule IDs). An empty map denotes a complete history with no committed schedules. Unknown occurrences behind legacy or truncated anchors (`openhusky.committedSchedulesTruncated`) fall back to a full active-branch read. Rewinding before the anchor removes its evidence. No backfill or schema change is required. Older runtimes ignore the additional metadata and retain their previous full-branch behavior.
   - **Retention Invariant**: Any pruning of `openhusky_control_commands` MUST retain claimed rows for strictly longer than `max(claimLease, maxBackoffWindow)` (e.g., ≥ 1 hour).
   - **Ripple Fix in `AgUiRunner.followUp()` (`AgUiRunner.java:384`)**: On `ConcurrentRunException` handoff re-enqueue, construct a new `Command.FollowUp` with a fresh `UUID.randomUUID().toString()` instead of reusing `claimedCmd.commandId()`.

#### `JdbcScheduleStore` (`dev.openhusky.cluster.jdbc.JdbcScheduleStore`, `V2__openhusky_wakeup.sql` & `V3__openhusky_wakeup_counters.sql`)
- Table `openhusky_session_wakeup_counters` (`V3__openhusky_wakeup_counters.sql`): stores cross-pod shared per-session autonomous wakeup counts (`session_id PRIMARY KEY`, `autonomous_count INT`, `updated_at TIMESTAMP`), incremented atomically via `SELECT ... FOR UPDATE` before delivery, refunded on failure/duplicate, and reset on genuine human turns across all pods (including API pods wired with `ScheduleDispatcher.registerConditionCancelHook`).
- Table `openhusky_schedules` (prefix-aware via `JdbcDialect.normalizeTablePrefix`):
  - `schedule_id VARCHAR(128) PRIMARY KEY`
  - `session_id VARCHAR(128) NOT NULL`, `tenant_id VARCHAR(128)`, `principal_id VARCHAR(128)`
  - `active_dedup_key VARCHAR(128)` — populated with `dedup_key` **only while `status = 'ACTIVE'`**, cleared to `NULL` on every transition to `COMPLETED`/`CANCELLED`/`EXPIRED`/`DEAD_LETTER`.
  - Inline portable constraint: `CONSTRAINT uq_<prefix>schedules_active_dedup UNIQUE (session_id, active_dedup_key)` — works identically across **PostgreSQL**, **MySQL 8+**, and **H2 2.3** (all three permit multiple `NULL`s while enforcing active-only uniqueness without partial unique indexes!).
  - Indexes:
    - `idx_<prefix>schedules_due (status, next_run_at)`
    - `idx_<prefix>schedules_session (session_id, status, created_at)`
    - `idx_<prefix>schedules_tenant (tenant_id, status)`
- **Multi-Pod Clock-Skew Resistance (`claimDue`)**:
  - When `nowOverride == null` (production default), `JdbcScheduleStore.claimDue()` reads the **database server `CURRENT_TIMESTAMP`** inside the transaction (preventing JVM clock skew between Pod A and Pod B from prematurely stealing live claims!). Explicit `Clock` / `nowOverride` is reserved for deterministic tests.
  - Truncate persisted/compared `Instant` values to `ChronoUnit.MICROS` for PG/MySQL/H2 timestamp parity; validate schedule horizon within MySQL `TIMESTAMP(6)` upper bound (`2038-01-19`) when dialect is `MYSQL`.
- **Dialect-Safe Locking**:
  - Uses `SELECT ... FROM <table_schedules> WHERE status = 'ACTIVE' AND next_run_at <= ? AND (claim_expires_at IS NULL OR claim_expires_at <= ?) ORDER BY next_run_at ASC LIMIT ? FOR UPDATE SKIP LOCKED` (empirically verified on H2 `2.3.232` across native, `MODE=PostgreSQL`, and `MODE=MySQL`, as well as PostgreSQL 12+ and MySQL 8+).
  - Note: Under H2 MVStore, a single uncommitted `LIMIT 1 FOR UPDATE SKIP LOCKED` scan can temporarily lock scanned rows until commit; multi-pod H2 tests assert zero-duplicate claims across commits/ticks.
- **Claim Fencing**:
  - `completeFire` and `recordFailure` enforce `WHERE schedule_id = ? AND claimed_by = ? AND status = 'ACTIVE'`, rejecting stale commits from GC-paused pods whose claim expired.

---

## 5. Failure Feedback, Anti-Runaway Guardrails & Lifecycle Safety

### 5.1 Closing the Async Wakeup Feedback Loop (Permanent vs Transient Failures)
`AgentRuntime.deliverInject(...)` returns a `CompletableFuture<WakeupOutcome>` (or accepts a completion callback) instead of fire-and-forget swallowing exceptions:
- **Synchronous Pre-Flight**:
  1. Check `sessionStore.getHeader(sessionId).isPresent()` — if the session was deleted, immediately cancel the schedule (`CANCELLED`, **never resurrect a zombie session**!).
  2. Check HITL suspend state (`sessionStore.loadHead(sessionId).flatMap(h -> h.snapshot().activePendingApproval()).isPresent()`): never wake a suspended session.
  3. Under `OverlapPolicy.SKIP_IF_BUSY`, skip cleanly before publishing `Command.Inject`.
- **Outcome Classification**:
  - **Delivered / Enqueued** → `scheduleStore.completeFire(...)`, resetting `consecutiveFailures = 0`.
  - **Permanent Failure** (session deleted, `SessionAccessDeniedException`, tenant disabled autonomous wakeups, BYOK key revoked / HTTP 401/403 from `WakeupRunOptionsResolver` or provider) → transition immediately to `CANCELLED` or `DEAD_LETTER` without burning retries.
  - **Transient Failure** (HTTP 429/5xx, network/DB timeout) → `recordFailure(...)` with exponential backoff `min(5 min, 5s * 2^(failures - 1))` → `DEAD_LETTER` once `consecutiveFailures >= maxFailures` (default `5`).

### 5.2 Complete Anti-Runaway Guardrails
1. **Self-Rearming Chain Cap**: Track `autonomousWakeupsSinceHumanTurn` (default cap `50`, configurable) and optional `maxCumulativeWakeupTokens` per session — incremented on every scheduled wakeup and **reset only when a genuine human user message runs**. Prevents an LLM from chaining infinite 1-shot `schedule_wakeup(delay_seconds=10)` calls!
2. **Creation Bounds (for LLM `ScheduleToolkit` calls)**:
   - `minInterval` (default `10s` in core, `60s` recommended in Spring Boot production) enforced on `ONCE_DELAY`, `INTERVAL`, **and** `CRON`.
   - `maxFutureHorizon` (default `<= maxTtl`, e.g., `7 days`) enforced on `ONCE_DELAY` and `ONCE_AT`.
   - `maxFires` ceiling (default `100` for recurring, `1` for one-shot) & `maxTtl` (default `7 days`).
   - Atomic `maxActivePerSession` (`10`) and `maxActivePerTenant` (`200`).
3. **Missed-Tick Coalescing (Single-Flight)**: After outage recovery, fire at most once and advance `nextRunAt` strictly `> now` (+ bounded random jitter `0..jitterMaxMs`, default `5_000ms` for recurring, `0` for exact one-shot).
4. **Abort vs Deletion Distinction**:
   - Single-turn user `/abort` cancels **only** `discardOnAbort == true` one-shot timers (`cancelAbortableBySession`), NEVER wiping unrelated future reminders (e.g., daily 9 AM digest).
   - Explicit session deletion calls `cancelAllBySession`.
5. **Security & Zero-Secret BYOK**:
   - `ScheduleToolkit` binds `sessionId`, `tenantId`, `principalId` strictly from `ToolContext` (LLM cannot target another session/tenant).
   - Escape `</scheduled-wakeup>` inside `record.prompt()` to prevent tag-breakout prompt spoofing.
   - `WakeupRunOptionsResolver` rehydrates both tenant BYOK credentials and non-secret `Principal` roles/attributes on wakeup (zero secrets ever persisted).

### 5.3 Silence Suppression (`quietOnNoAction`)
- Optional `quietOnNoAction` boolean on recurring schedules (OpenClaw `HEARTBEAT_OK` pattern).
- When enabled and the woken turn's final assistant text ends with (or equals) the configured sentinel (e.g., `NO_ACTION` / `HEARTBEAT_OK`), tag `AgentEvent.RunFinished` / runtime metadata so outbound push channels (AG-UI notifications, webhooks, IM bots) stay silent while keeping the append-only session audit intact.

---

## 6. AG-UI Visibility, Tooling, OTel & Spring Boot Lifecycle

### 6.1 AG-UI & `EventStreamLog` Visibility for Scheduled IDLE Wakeups (`protocols/openhusky-agui`)
- **`AgUiEventMapper`**: Add mappings for `AgentEvent.ContextInjected` (`openhusky:context_injected`), `AgentEvent.BackgroundTaskUpdated` (`openhusky:background_task_updated`), and `AgentEvent.ScheduleUpdated` (`openhusky:schedule_updated`).
- **`AgUiRunner` Runtime Event Bridge** (`AutoCloseable`, wired with `destroyMethod = "close"`):
  - Registers a lightweight listener via `runtime.addEventListener(...)` tracking `locallyTrackedRunIds` started by HTTP `/run` or `/approve`.
  - When `AgentEvent.RunStarted` arrives for an untracked background/scheduled wakeup `runId`, allocates a per-run `AgUiEventMapper(sessionId, runId)`, calls `eventStreamLog.registerRunThread(runId, sessionId)`, appends mapped `AgUiEvent`s, and calls `eventStreamLog.markTerminal(runId)` on `RunFinished`/`RunError`.
  - Reconnecting clients polling `GET /threads/{threadId}/status` or tailing `GET /runs/{runId}/stream` seamlessly observe scheduled wakeup runs!

### 6.2 `ScheduleToolkit` (3 Compact Tools) & `TimeContextInterceptor`
1. **`schedule_wakeup`**: `delay_seconds` OR `run_at` (ISO-8601), `prompt`, `cancel_on_task_id?`, `cancel_on_any_notification?`, `delivery_mode?` (`wakeup` | `quiet`), `discard_on_abort?`. Includes prompt-cache hint (`60–240s` delays stay within typical 5-minute prompt-cache windows).
2. **`schedule_recurring`**: `interval_seconds` OR `cron` (5-field), `timezone?` (IANA TZ), `prompt`, `max_fires?`, `ttl_hours?`, `overlap_policy?` (`skip_if_busy` default | `inject_at_step`), `quiet_on_no_action?`, `delivery_mode?`.
3. **`manage_schedules`**: `action` (`list` | `cancel`), `schedule_id?`.
4. **`TimeContextInterceptor`** (`StepInterceptor`, opt-in): Attaches `<time-context now="..." zone="..." elapsed="..."/>` to the **current turn's new user/injected message** (never mutating historical messages or the static system prompt prefix) on wakeup turns or when elapsed wall-clock time exceeds `minElapsedThreshold` (default `5m`).

### 6.3 Spring Boot `SmartLifecycle` Graceful Shutdown Order (`integrations/openhusky-spring-boot-starter`)
- **Critical Phase Ordering** (Spring stops `SmartLifecycle` beans in **descending** phase order):
  - Lower `OpenHuskyRuntimeGracefulShutdownLifecycle.getPhase()` from `SmartLifecycle.DEFAULT_PHASE` (`Integer.MAX_VALUE`) to **`SmartLifecycle.DEFAULT_PHASE - 100`**.
  - Register `ScheduleDispatcher` and `BackgroundSubagentManager` lifecycle wrappers at **`SmartLifecycle.DEFAULT_PHASE - 50`** so they ALWAYS stop claiming new schedules/tasks (and call `unclaim(...)` on any unstarted claims) **before** `AgentRuntime.shutdownGracefully(Duration)` drains active runs!
- Wire `ObjectProvider<WakeupRunOptionsResolver>` into `OpenHuskyAutoConfiguration`'s `AgentRuntime.Builder` (alongside `ModelBindingResolver`).
- Wire `JdbcScheduleStore` and `JdbcBackgroundTaskStore` inside `OpenHuskyClusterAutoConfiguration` (under `@ConditionalOnClass`) and keep `OpenHuskyProperties.Wakeup` strictly free of optional integration types (`openhusky.wakeup.enabled=false` default opt-in).

### 6.4 External Scheduler Bridge (Zero Lock-In)
Host apps running XXL-Job, PowerJob, Quartz, `db-scheduler`, Temporal, Spring `@Scheduled`, or Redis ZSET call:
```java
runtime.deliverInject(
        sessionId,
        principal,
        new RunControlPlane.Command.Inject(
                "ext-job:" + jobId + ":" + occurrenceId, // idempotent commandId!
                sessionId,
                prompt,
                "SCHEDULE",
                Map.of("scheduleId", jobId, "occurrenceId", occurrenceId),
                false,
                "external-scheduler",
                Instant.now()),
        true // wakeOnIdle
);
```
Requires idempotent `RunControlPlane.publish()` (§4.4) and `WakeupRunOptionsResolver` for BYOK tenants.

---

## 7. Implementation & Verification Checklist

1. **Core Hardening (aligning Phase 1 code to polished RFC-019)**:
   - Idempotent `publish()` on `RunControlPlane`, `InMemoryRunControlPlane`, `JdbcRunControlPlane` + fresh `UUID` re-enqueue fix in `AgUiRunner.java:384`.
   - `CronExpression` rewritten to `LocalDateTime` DST-safe progression (zero fall-back double-fire, explicit spring-forward skip, `MON-SUN` range) + `minInterval` check on `scheduleCron`.
   - `ScheduleRecord` / `ScheduleStore` / `ScheduleDispatcher` updated with `OverlapPolicy`, `active_dedup_key` eviction on terminal states, atomic `ScheduleQuotas`, `maxAutonomousWakeupsWithoutHumanInput`, deterministic `commandId = "sched:<id>:<fireCount>"`, deleted-session guard, permanent-vs-transient failure callback, `</scheduled-wakeup>` escaping, `quietOnNoAction`, and multi-pod `TimerCondition` hook.
2. **Phase 2 (`cluster/openhusky-cluster-jdbc`)**:
   - `V2__openhusky_wakeup.sql`, `JdbcClusterSchema.initWakeupTables`, `JdbcBackgroundTaskStore`, `JdbcScheduleStore` (DB `CURRENT_TIMESTAMP`, `ChronoUnit.MICROS`, `active_dedup_key` unique constraint, `FOR UPDATE SKIP LOCKED`) + H2 native/PostgreSQL/MySQL tests + `ClusterJdbcArchitectureGuardrailTest`.
3. **Phase 3 (`protocols/openhusky-agui` & `integrations/openhusky-spring-boot-starter`)**:
   - `AgUiEventMapper` mappings for the 3 new `AgentEvent`s + `AgUiRunner` runtime event bridge into `EventStreamLog` + `AgUiRunner.close()`.
   - `OpenHuskyProperties.Wakeup`, `WakeupRunOptionsResolver` auto-wiring, `OpenHuskyClusterAutoConfiguration` JDBC store beans, `SmartLifecycle` phase ordering (`DEFAULT_PHASE - 50` before `DEFAULT_PHASE - 100`), plus full `./mvnw -B -ntp verify` across all 19 modules.
