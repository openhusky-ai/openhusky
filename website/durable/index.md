# Durable Execution Overview

OpenHusky `0.7.2` provides an opt-in, crash-resilient **Durable Execution** layer (`DurableTurnRuntime`) built directly over the exact same `AgentLoop` as in-process runs—delivering strict per-session FIFO queues, DB-clock fencing leases, write-ahead tool journaling, fail-closed side-effect reconciliation, cross-pod human-in-the-loop (HITL) approvals, and resumable `Last-Event-ID` AG-UI SSE streams with zero external brokers.

::: tip Key Mental Model: Same Agent, Opt-In Durability
You do **not** rewrite agents, tools, guardrails, or policies to gain durability. Enable `DurableTurnRuntime` with plain JDBC (`openhusky-cluster-jdbc`) or custom SPI stores, and OpenHusky wraps the unified `AgentLoop` inside `DurableTurnHost` while preserving 100% of your L1/L2 capabilities.
:::

## Direct Mode vs. Durable Mode

Choose the execution tier that matches your workload's failure tolerance and latency budget:

| Dimension | Direct Mode (`AgentSession.prompt()`) | Durable Mode (`DurableTurnRuntime.submit()`) |
| --- | --- | --- |
| **Best suited for** | Low-latency interactive chat, local CLIs, short-lived stateless requests | Long-running multi-step workflows, payment/order mutations, crash-safe background tasks, multi-pod SaaS |
| **Execution loop** | `AgentLoop.runTurn(..., DirectTurnHost)` | `AgentLoop.runTurn(..., DurableTurnHost)` — identical reasoning & policy order |
| **Overhead per step** | Zero extra durable DB round-trips | Synchronous `ContinuationCheckpoint` + write-ahead `ToolExecutionJournal` writes |
| **Pod crash (`kill -9`)** | In-flight turn stops; caller must retry from last persisted `SessionEntry` | Healthy pod reclaims expired lease, advances `fencing_token`, and resumes from `ContinuationCheckpoint` |
| **Mutating tool crash** | Uncertain whether external call succeeded | **Fail-closed** (`SUSPENDED_UNKNOWN_EFFECT`); prevents LLM from re-issuing duplicate mutation |
| **Submission semantics** | Synchronous/leased run on caller's pod | Enqueued in strict per-session FIFO with `(session_id, idempotency_key)` deduplication |
| **Speculative & typed tools** | Supports `EagerToolDispatcher` and `promptStructured()` | Disabled in v1 (`EagerToolDispatcher` and `submitStructured` are explicitly excluded) |
| **Session isolation** | Zero-overhead when no `TurnStore` is wired | Adopts session into `durable_mode = TRUE`; inline mutations reject with `DurableSessionConflictException` |

## Layered Architecture (L3 Over Unified `AgentLoop`)

OpenHusky avoids the dual-loop trap where an "async durable engine" diverges subtly from an "interactive agent loop." As defined in RFC-029, both execution modes drive one shared `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)`:

```text
                       ┌─────────────────────────────────────────────┐
                       │   Client / API Ingress Pod (HTTP or Java)   │
                       │  POST /agui/turns · GET /agui/turns/{id}/events
                       └──────────┬──────────────────────┬───────────┘
                                  │ submit(principal)    │ tail Last-Event-ID
                                  ▼                      ▼
┌────────────────────────────────────────────────────────────────────────────────┐
│                        Shared Persistence & Coordination                       │
│  ┌──────────────────────┐  ┌─────────────────────────┐  ┌───────────────────┐  │
│  │ openhusky_turns &    │  │ openhusky_session_leases│  │ openhusky_run_    │  │
│  │ session_queues (FIFO)│  │ (DB-clock fencing_token)│  │ streams & events  │  │
│  └──────────┬───────────┘  └────────────┬────────────┘  └─────────▲─────────┘  │
│             │                           │                         │            │
│  ┌──────────┴───────────────────────────┴─────────────────────────┴─────────┐  │
│  │ openhusky_turn_tool_executions (WAL) · openhusky_approvals · sessions    │  │
│  └──────────────────────────────────────▲───────────────────────────────────┘  │
└─────────────────────────────────────────┼──────────────────────────────────────┘
                                          │ claimNextRunnable + unified heartbeat
               ┌──────────────────────────┴──────────────────────────┐
               ▼                                                     ▼
┌──────────────────────────────┐                      ┌──────────────────────────────┐
│  Worker Pod A                │                      │  Worker Pod B                │
│  DurableTurnRuntime          │                      │  DurableTurnRuntime          │
│   └─ DurableExecutionBridge  │                      │   └─ DurableExecutionBridge  │
│       └─ DurableTurnHost     │                      │       └─ DurableTurnHost     │
│           └─ AgentLoop       │                      │           └─ AgentLoop       │
└──────────────────────────────┘                      └──────────────────────────────┘
```

Because `AgentLoop` stays constant across `DirectTurnHost` and `DurableTurnHost`, **every core capability works identically in Durable Mode**:

- `InputGuardrail` and `OutputStreamGuardrail` evaluation order and block semantics
- `QuotaPolicy` enforcement, throttling, and token/duration budgets
- `AgentProfile` same-session specialist handoffs (`HandoffTool`)
- `BackgroundSubagentManager` and `ScheduleDispatcher` wakeups routed through `DurableTurnRuntime`
- `SessionCompactor` overflow recovery and OpenTelemetry (`OtelDurableTurnObserver`) spans & metrics

## Six Core Guarantees

1. **Authoritative Fencing Leases**: Every running turn is bound to a tuple `DurableOwnership(ownerInstanceId, executionGeneration, leaseFencingToken, executionIncarnation)`. Releasing, yielding, or reclaiming a lease atomically increments `fencing_token = fencing_token + 1` using the database clock (`CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)`), instantaneously fencing stale writers across `SessionStore`, `TurnStore`, `ToolExecutionJournal`, and `EventStreamLog`.
2. **Strict Per-Session FIFO**: `openhusky_durable_session_queues` reserves a logical `active_turn_id` head across all non-terminal states (`QUEUED`, `RUNNING`, `SUSPENDED_WAITING_APPROVAL`, `SUSPENDED_UNKNOWN_EFFECT`). Delayed or suspended head turns are never overtaken by newer submissions on the same session.
3. **Write-Ahead Journaling & Memoization**: Before invoking a mutating tool, `ToolInvocationRunner` persists a `DISPATCHED` row in `openhusky_turn_tool_executions` and attaches a canonical, step-unique 69-character `ToolContext.idempotencyKey()` (`ohv1:<sha256>`). Finalized tool results, `StatePatchEntry` deltas, and `ProfileChangeEntry` handoffs commit in a single fenced transaction and memoize cleanly on crash recovery.
4. **Fail-Closed Unknown-Effect Reconciliation**: Non-`readOnly` tools default to `ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`. If a worker crashes (`kill -9`) or times out mid-execution, the turn parks in `SUSPENDED_UNKNOWN_EFFECT` instead of blindly retrying or asking the LLM to re-call the payment/mutation tool. Operators resolve uncertainty via `reconcileUnknownEffect(...)` gated by `TurnReconciliationPolicy` (default `denyAll()`).
5. **Zero-Secret Cross-Pod Suspended HITL**: With `ApprovalMode.SUSPEND`, requesting human approval releases the session lease, increments `fencing_token`, frees the virtual thread, and parks in `SUSPENDED_WAITING_APPROVAL`. Any healthy pod can receive the `resumeApproval(...)` call, persist the decision atomically in `openhusky_approvals`, and resume execution via `RunOptionsResolver`—without ever storing API keys or `LlmClient` secrets in database tables.
6. **Zero-Middleware Pure JDBC + Pluggable SPI**: The entire distributed runtime runs out of the box on PostgreSQL, MySQL, or H2 via `openhusky-cluster-jdbc` with zero Redis, Kafka, or external workflow servers required. Every persistence and control seam (`TurnStore`, `ToolExecutionJournal`, `ApprovalStore`, `SessionLeaseManager`, `RunControlPlane`, `EventStreamLog`, `DurableExecutionBridge`) is a pure-Java SPI with zero `java.sql.*` coupling in `openhusky-core`.

::: info Physical Boundaries Stated Explicitly
Fencing prevents stale database writes inside OpenHusky, but it cannot recall an HTTP request or LLM call that has already left the JVM. Downstream external APIs should honor OpenHusky's stable `ToolContext.idempotencyKey()` to achieve end-to-end deduplication across network retries and crash recovery.
:::

## Next Steps

- [Durable Quickstart](/durable/quickstart) — Wire `JdbcCluster`, `DurableTurnRuntime`, and Spring Boot auto-configuration in minutes.
- [Execution Model & Unified Loop](/durable/execution-model) — Explore the 5-level entity hierarchy, `TurnStatus`, and the 11-phase continuation state machine.
- [Crash Recovery Matrix](/durable/recovery) — Inspect exact automated recovery behavior across every execution boundary and outage scenario.
