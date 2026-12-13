# Architecture & Design

OpenHusky `0.7.2` is engineered as a **zero-framework Java 17+ microkernel** (with automatic native JDK 21+ Virtual Threads) built around a **Three-Layer Progressive Architecture** and a **4-Layer Modular Dependency Graph** enforced at build time by 15 ArchUnit guardrail suites across 21 reactor modules (18 published artifacts).

::: info Core Thesis (RFC-028 & RFC-029)
You never rewrite your agents, `@Tool` beans, guardrails, or policies when graduating from a local CLI or low-latency in-process chat to a crash-resilient, multi-Pod distributed runtime. One unified `AgentLoop` powers both `DirectTurnHost` and `DurableTurnHost`.
:::

## Three-Layer Progressive Architecture

OpenHusky separates **reasoning mechanics**, **production governance**, and **crash-resilient durability** into three progressive layers that compose cleanly over the same agent definition:

```text
┌──────────────────────────────────────────────────────────────────────────────┐
│  L3 · Durable Execution (DurableTurnRuntime & DurableTurnHost)               │
│  Per-session FIFO queues · DB-clock fencing leases · Tool WAL & memoization  │
│  Fail-closed unknown-effect reconciliation · Cross-pod SUSPEND HITL ·          │
│  Last-Event-ID resumable SSE (DurableAgUiStreamBridge)                       │
├──────────────────────────────────────────────────────────────────────────────┤
│  L2 · Agent Harness & Governance (openhusky-core + protocols + extensions)   │
│  Append-only tree sessions · StructuredCompactor · Artifacts/Memory/RAG      │
│  Fail-closed PermissionPolicy · Input/OutputStream guardrails · QuotaPolicy  │
│  AgentProfile handoffs · SubagentTool · ScheduleDispatcher · L0-L4 Sandboxes │
├──────────────────────────────────────────────────────────────────────────────┤
│  L1 · Unified Execution Core (AgentLoop + TurnExecutionHost)                 │
│  Shared 4-phase reasoning loop (INPUT -> MODEL -> BATCH -> POST_BATCH)       │
│  DirectTurnHost (in-process) & DurableTurnHost (checkpointed)                │
│  Multi-protocol LlmClient gateway · Eager parallel & 0-RTT @Tool execution   │
└──────────────────────────────────────────────────────────────────────────────┘
```

### L1 · Unified Execution Core (`AgentLoop` + `TurnExecutionHost`)

Defined in RFC-029, OpenHusky avoids the dual-loop trap where an asynchronous durable engine drifts subtly from an interactive in-process loop. Both `AgentSession.prompt()` and `DurableTurnRuntime.submit()` execute the exact same `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)` state machine across four phases (`INPUT`, `MODEL`, `BATCH`, `POST_BATCH`):

| Host Implementation | When Used | Boundary Behavior |
| --- | --- | --- |
| **`DirectTurnHost`** | In-process `AgentSession.prompt()` / `promptStructured()` | Runs on the caller's virtual thread with zero extra durable DB writes; supports `EagerToolDispatcher`, `ParallelGuardrailGate`, and `StructuredOutputTask<T>`. |
| **`DurableTurnHost`** | Distributed `DurableTurnRuntime` workers | Validates branch ancestry, commits `ContinuationCheckpoint` synchronously at phase boundaries, enforces write-ahead `ToolExecutionJournal`, and disables eager/structured fast paths in v1. |

### L2 · Agent Harness & Governance

Built directly around `AgentLoop`, the Harness layer provides production controls that behave identically in both direct and durable modes:

- **Event-Sourced Tree Sessions**: Every message, `StatePatchEntry`, `CompactionEntry`, `ModelChangeEntry`, `ProfileChangeEntry`, and `PendingApprovalEntry` appends to an immutable tree in `SessionStore` with optimistic concurrency control.
- **Fail-Closed Security & Quotas**: `PermissionPolicy.failClosed()`, `SessionAccessPolicy.TENANT_ISOLATED`, `InputGuardrail` (`BLOCKING` & `PARALLEL_TRIPWIRE`), streaming `OutputStreamGuardrail` (`RegexPiiGuardrail`, `KeywordBlocklistGuardrail`), and cross-run `QuotaPolicy` (mapped to HTTP `429`).
- **Context, State & Multi-Agent Primitives**: Token-budgeted cut-point-safe `StructuredCompactor`, `ArtifactStore`, on-demand `MemoryStore`, thin `KnowledgeRetriever` + `Citation`s, same-session `AgentProfile` handoffs, `SubagentTool`, `PlanToolkit`, and durable `ScheduleDispatcher`.

### L3 · Durable Execution (`DurableTurnRuntime` & `DurableTurnHost`)

Opting into L3 durability (`openhusky-cluster-jdbc` or custom SPI stores) wraps the exact same `AgentRuntime` in `DurableTurnRuntime`:

- **Authoritative DB-Clock Fencing**: `SessionLeaseManager` issues monotonically increasing `fencing_token` epochs using database time (`CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)`), rejecting stale pod writes across sessions, turns, tool journals, and event streams.
- **Write-Ahead Tool Journaling & Fail-Closed Reconciliation**: Every mutating (`!readOnly`) tool defaults to `ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`. Before dispatch, `ToolInvocationRunner` writes a `DISPATCHED` journal row with a step-unique 69-character `ToolContext.idempotencyKey()` (`ohv1:<sha256>`). Crashes mid-mutation park the turn in `SUSPENDED_UNKNOWN_EFFECT` until an authorized operator (`TurnReconciliationPolicy`, default `denyAll()`) reconciles it.
- **Zero-Secret Cross-Pod HITL & Resumable SSE**: `ApprovalMode.SUSPEND` frees virtual threads and leases while parked; `DurableAgUiStreamBridge` + `EventStreamLog` serve `Last-Event-ID` replays across pod restarts.

## 4-Layer Modular Microkernel & ArchUnit Boundaries

OpenHusky organizes **21 reactor modules** (**18 published Maven artifacts** managed by `openhusky-bom`) into four strict acyclic dependency layers, verified automatically on every build by **15 ArchUnit guardrail test suites**:

```text
                                         ┌── protocols/openhusky-mcp       ◄──┐
core/openhusky-ai ◄── core/openhusky-session ◄── core/openhusky-core ◄── protocols/openhusky-agui   ◄── openhusky-harness
                           ▲          ▲          ▲    ◄── protocols/openhusky-skills ◄──┘
       cluster/openhusky-session-sqlite│          │    ◄── sandbox/openhusky-sandbox  ◄──┘
       cluster/openhusky-session-jdbc  │          │                ▲
                                                  │                └── sandbox/openhusky-sandbox-instabox
                                                  │    ◄── protocols/openhusky-otel
                                                  │    ◄── protocols/openhusky-a2a
                                                  │    ◄── extensions/openhusky-eval
                                                  │    ◄── extensions/openhusky-flow
                                                  │    ◄── extensions/openhusky-devui (agui + optional eval)
                                                  │    ◄── cluster/openhusky-cluster-jdbc (optional agui/a2a)
                                                  │
                                         openhusky-examples
                                         integrations/openhusky-spring-boot-starter (Spring Boot 3.x adapter)
                                         openhusky-bom (Manages all 18 published artifacts)
```

| Layer | Modules | Strict Dependency Guarantees |
| --- | --- | --- |
| **1. Core Microkernel** | `openhusky-ai`, `openhusky-session`, `openhusky-core` | Zero Spring, Reactor, Netty, JPA, Servlet API, or `java.sql.*`. `openhusky-ai` cannot see `session` or `core`; `session` cannot see `core`. |
| **2. Protocols & Sandboxes** | `openhusky-agui`, `openhusky-mcp`, `openhusky-a2a`, `openhusky-skills`, `openhusky-otel`, `openhusky-sandbox`, `openhusky-sandbox-instabox` | Depend only on `openhusky-core` (plus `openhusky-sandbox` for `instabox`). Zero sibling coupling, zero Servlet API (pure JDK `HttpServer`), zero SnakeYAML in `skills`, zero `docker-java`/`zt-exec` in `sandbox`. |
| **3. Persistence, Cluster & Extensions** | `openhusky-session-sqlite`, `openhusky-session-jdbc`, `openhusky-cluster-jdbc`, `openhusky-flow`, `openhusky-eval`, `openhusky-devui` | Pure-JDBC (`java.sql.*`) lives strictly in `session-sqlite`, `session-jdbc`, and `cluster-jdbc`. `flow`, `eval`, and `devui` remain 100% pure JDK and framework-free (`devui` bridges `eval` strictly via `<optional>true</optional>`). |
| **4. Outer Adapters & Workbenches** | `openhusky-spring-boot-starter`, `openhusky-harness`, `openhusky-examples`, `openhusky-bom` | Spring Boot 3.x auto-configuration and Spring MVC controllers live exclusively in `openhusky-spring-boot-starter` with zero reverse contamination into inner layers. |

## Core Architectural Invariants

1. **Java 17+ Baseline with Automatic JDK 21+ Virtual Threads (`HuskyExecutors`)**: Bytecode targets Java 17 LTS (`<maven.compiler.release>17</maven.compiler.release>`). Every thread pool and background worker routes through `HuskyExecutors`: on JDK 21+, OpenHusky automatically launches native Virtual Threads; on JDK 17, it falls back cleanly to named daemon platform threads.
2. **Virtual-Thread Safe Locking (`ReentrantLock`)**: No module holds `synchronized` monitors across blocking network, subprocess, database, or file I/O—preventing carrier-thread pinning under high-concurrency virtual-thread workloads.
3. **Append-Only Event-Sourced Truth**: Session entries, tool execution journals, approval records, and reconciliation audits are append-only or CAS-guarded state transitions; `StatePatchEntry` and `ToolResult.stateDelta` preserve explicit `null` map entries to model key deletion cleanly.
4. **Fail-Closed by Default**: Tool permissions (`PermissionPolicy.failClosed()`), multi-tenant isolation (`SessionAccessPolicy.TENANT_ISOLATED`), unknown-effect recovery (`ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`), operator reconciliation (`TurnReconciliationPolicy.denyAll()`), artifact scopes (`allowTenantScope = false`), and embedded DevUI (`127.0.0.1` loopback-only) all deny by default.
5. **Pure-JDBC Cluster + Pure-Java SPI Extensibility**: `openhusky-cluster-jdbc` ships production `V1`–`V5` SQL schemas for PostgreSQL, MySQL, and H2 alongside an extensible `SqlDialect` `ServiceLoader` SPI. Meanwhile, `openhusky-core` imports zero `java.sql.*` types—teams can back `SessionStore`, `TurnStore`, `ToolExecutionJournal`, `ApprovalStore`, `SessionLeaseManager`, `RunControlPlane`, and `EventStreamLog` with any storage engine.

## Deployment Mode Decision Guide

Choose the runtime tier that matches your latency budget, persistence requirements, and failure tolerance:

| Decision Factor | Direct In-Process (`InMemory` / `Jsonl`) | Embedded Single-Node (`openhusky-session-sqlite`) | Multi-Pod Durable (`openhusky-cluster-jdbc` + `DurableTurnRuntime`) |
| --- | --- | --- | --- |
| **Best for** | Ephemeral chat APIs, unit tests, local scripts | Desktop apps, local CLIs, Coding Harness, single-VM tools | Multi-pod Kubernetes SaaS, financial/order mutations, long-running HITL workflows |
| **Storage requirement** | None (RAM or local `.jsonl` files) | Single local SQLite file (WAL + FTS5) | Shared PostgreSQL 13+, MySQL 8+, or H2 (`V1`–`V5` schemas) |
| **Latency optimizations** | Supports `eagerToolExecution(true)` & `promptStructured()` | Full direct-mode optimizations + local persistence | Synchronous checkpoints & tool WAL (`eagerToolExecution` disabled in v1) |
| **Pod crash (`kill -9`)** | In-flight turn lost | Session history preserved; caller retries turn | Healthy pod reclaims lease, advances `fencing_token`, resumes or parks safely |
| **Mutating tool crash** | Uncertain outcome | Uncertain outcome | **Fail-closed** (`SUSPENDED_UNKNOWN_EFFECT`) + audited reconciliation |
| **HITL approval wait** | `BLOCKING` (in-process) or `SUSPEND` (single node) | `SUSPEND` persisted locally | Cross-pod `SUSPEND` with zero held threads/leases and zero stored secrets |
| **Where to go next** | [Quickstart](/guide/getting-started) | [Module Matrix](/reference/modules) | [Durable Execution Overview](/durable/) |

## Next Steps

- [Architectural Design Trade-Offs](/guide/comparison) — Understand why OpenHusky chooses a zero-framework microkernel, thin RAG SPI, and pure-JDBC coordination.
- [Durable Execution Overview](/durable/) — Deep dive into `DurableTurnRuntime`, DB-clock fencing leases, tool WAL, and fail-closed reconciliation.
- [Module Matrix](/reference/modules) — Inspect all 21 reactor modules, Maven BOM coordinates, and ArchUnit invariants.
