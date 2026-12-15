# What is OpenHusky?

OpenHusky `0.7.2` is a **zero-framework Java 17+ Agent Harness & Durable Runtime** (with automatic native JDK 21+ Virtual Threads) engineered for high-concurrency consumer applications, multi-tenant enterprise SaaS platforms, and crash-resilient long-running workflows.

Instead of wrapping LLM calls in a sprawling chain library, OpenHusky treats an agent as a **stateful, event-sourced, fail-closed runtime** whose single unified `AgentLoop` scales seamlessly from a single-process CLI to a crash-resilient multi-Pod Kubernetes cluster over plain JDBC.

## Three-Layer Progressive Architecture

Every OpenHusky application builds on the same `AgentRuntime` and `@Tool` code, opting into governance and durability only when needed:

1. **L1 · Unified Execution Core (`AgentLoop` + `TurnExecutionHost`)** — Defined in RFC-029, one shared 4-phase reasoning loop (`PROCESS_INPUT → CALL_MODEL → EXECUTE_TOOLS → ROUTE_AFTER_TOOLS`) powers both in-process `DirectTurnHost` (`AgentSession.prompt()`) and distributed `DurableTurnHost` (`DurableTurnRuntime.submit()`).
2. **L2 · Agent Harness & Governance** — Append-only tree sessions, cut-point-safe compaction, `ArtifactStore`, on-demand `MemoryStore`, thin `KnowledgeRetriever` + `Citation`s, `AgentProfile` handoffs, `SubagentTool`, `ScheduleDispatcher`, L0–L4 sandboxes, fail-closed `PermissionPolicy`, streaming guardrails, and `QuotaPolicy`.
3. **L3 · Durable Execution (`DurableTurnRuntime` & `DurableTurnHost`)** — Defined in RFC-028/029, adds strict per-session FIFO queues, DB-clock fencing leases, write-ahead tool journaling (`ohv1:` idempotency keys), fail-closed `SUSPENDED_UNKNOWN_EFFECT` reconciliation, zero-secret cross-Pod `ApprovalMode.SUSPEND` HITL, and `Last-Event-ID` resumable SSE streams.

## Core Design Principles

- **Zero-framework microkernel**: Core, session, protocol, sandbox, eval, flow, DevUI, and cluster modules depend only on the JDK, Jackson, and SLF4J — zero Spring, Project Reactor, Netty, JPA/Hibernate, or Servlet API. Spring Boot 3.x is an optional outer adapter (`openhusky-spring-boot-starter`).
- **Java 17+ baseline, native JDK 21+ Virtual Threads**: All concurrency routes through `HuskyExecutors`. On JDK 21+, OpenHusky automatically runs on genuine Virtual Threads with `ReentrantLock` synchronization (zero `synchronized` pinning over blocking I/O); on JDK 17, it falls back cleanly to named daemon platform threads.
- **Event-sourced tree sessions**: Every turn, tool call, state patch, model switch, profile handoff, compaction checkpoint, and approval grant is persisted as an append-only `SessionEntry` with optimistic concurrency control. Branching, rewinding, and cross-Pod replay are first-class primitives.
- **Fail-closed by default**: Tool execution (`PermissionPolicy.failClosed()`), multi-tenant session isolation (`SessionAccessPolicy.TENANT_ISOLATED`), unknown-effect recovery (`ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`), operator reconciliation (`TurnReconciliationPolicy.denyAll()`), AG-UI/A2A/DevUI HTTP routes, Artifact/Memory/RAG scopes, and offline trajectory replay all fail closed unless explicitly permitted.
- **Protocol-native & vendor-neutral**: Native implementations of **AG-UI v1.0** (including resumable `DurableAgUiStreamBridge`), **MCP `2025-11-25` (bidirectional Client & Pure-JDK Server)**, **Agent2Agent (A2A)**, **Agent Skills (`agentskills.io`)**, and **OpenTelemetry GenAI** traces and metrics.

## Layered Module Map

Every dependency boundary below is enforced automatically at build time by **15 ArchUnit guardrail suites** across all **21 reactor modules** (**18 published artifacts** managed by `openhusky-bom`):

```text
                         ┌─ protocols/openhusky-mcp       ◄─┐
                         ├─ protocols/openhusky-agui      ◄─┼─ openhusky-harness
core/openhusky-ai        ├─ protocols/openhusky-skills    ◄─┤   (Coding Agent Workbench)
        ▲                ├─ sandbox/openhusky-sandbox     ◄─┘
core/openhusky-session   │          ▲
        ▲   ▲            │          └─ sandbox/openhusky-sandbox-instabox
        │   │            ├─ protocols/openhusky-otel
        │   │            ├─ protocols/openhusky-a2a
        │   │            ├─ extensions/openhusky-eval
        │   │            ├─ extensions/openhusky-flow
        │   │            ├─ extensions/openhusky-devui (agui + optional eval)
        │   │            └─ cluster/openhusky-cluster-jdbc (optional agui / a2a)
        │   │
core/openhusky-core ─────┘
        ▲
cluster/openhusky-session-sqlite  /  cluster/openhusky-session-jdbc
        ▲
integrations/openhusky-spring-boot-starter  (Outer Spring Boot 3.x adapter)
```

| Layer | Modules | Responsibility |
| --- | --- | --- |
| **Model Gateway** | `openhusky-ai` | Unified streaming across OpenAI (Responses & Chat), Anthropic, Google Gemini, Azure OpenAI, Vertex AI, Volcengine Ark, DeepSeek, Qwen, Ollama, and LiteLLM; `RequestAuth`, `DocumentBlock`, `ServerTool`, `ModelCatalog`, `FallbackProvider`, `RetryInterceptor`. |
| **Session Ledger** | `openhusky-session`, `openhusky-session-sqlite`, `openhusky-session-jdbc` | Append-only tree `SessionStore`, branching/forking/rewinding, `BranchSnapshot`, `ActiveSessionWindow`, and extensible `SqlDialect` SPI. |
| **Agent Kernel & Durable Core** | `openhusky-core` | Unified `AgentLoop` + `TurnExecutionHost`, `AgentRuntime`, `DurableTurnRuntime`, `@Tool` & `ToolProvider`, eager parallel & 0-RTT presentation tools, `ToolRecoveryPolicy`, guardrails, `QuotaPolicy`, `ArtifactStore`, `MemoryStore`, `KnowledgeRetriever`, `AgentProfile` handoffs, `PlanToolkit`, `SubagentTool`, and `ScheduleDispatcher`. |
| **Protocols & Sandboxes** | `openhusky-agui`, `openhusky-mcp`, `openhusky-a2a`, `openhusky-skills`, `openhusky-otel`, `openhusky-sandbox`, `openhusky-sandbox-instabox` | Resumable AG-UI SSE (`DurableAgUiStreamBridge`), bidirectional MCP, inter-agent RPC, progressive skills, OTel traces & metrics (`OtelDurableTurnObserver`), and L0–L4 execution sandboxes. |
| **Extensions & Cluster** | `openhusky-flow`, `openhusky-devui`, `openhusky-eval`, `openhusky-cluster-jdbc` | Deterministic flow DAGs, embedded local DevUI inspector, fail-closed replay + LLM-as-a-Judge evaluation, and pure-JDBC multi-Pod durable coordination (`V1`–`V5` schemas). |
| **Integrations** | `openhusky-spring-boot-starter`, `openhusky-bom`, `openhusky-harness` | Zero-boilerplate Spring Boot 3.x auto-configuration, unified BOM, and standalone coding harness workbench. |

## When to Choose OpenHusky

Choose OpenHusky when you are building:

- **High-concurrency consumer & e-commerce copilots** that need eager parallel tool execution, zero-extra-round-trip UI presentation tools, live `steer`/`abort` interruption, and AG-UI state synchronization.
- **Crash-resilient transactional & workflow agents** that require per-session FIFO queues, write-ahead tool journaling, fail-closed unknown-effect protection against duplicate charges/writes, and cross-Pod suspended HITL approvals over plain PostgreSQL or MySQL.
- **Multi-tenant enterprise SaaS agents** with fail-closed `PermissionPolicy`, `Principal`-scoped sessions/artifacts/memories/RAG, streaming PII/secret masking, per-tenant token/cost quotas (`HTTP 429`), and GDPR erasure.
- **Verifiable agent systems** that require deterministic offline CI replay, chaos fault injection, LLM-as-a-Judge rubric gating, and one-line embedded visual trace inspection (`OpenHuskyDevUi`).
- **Java services without framework lock-in** — embeddable in plain JDK apps, Quarkus, Micronaut, Vert.x, or Spring Boot 3.x with zero reactive stack contamination.

::: tip Looking for Spring Boot auto-configuration?
You never have to choose between the pure-JDK microkernel and Spring Boot convenience. Start with `openhusky-core` in plain Java, or add `openhusky-spring-boot-starter` for full `openhusky.*` YAML binding, `openhusky.durable.enabled=true`, multi-agent registries, and Spring MVC SSE endpoints.
:::

## Next Steps

- [Getting Started](/guide/getting-started) — Build and inspect your first streaming agent in 5 minutes, then scale to `DurableTurnRuntime`.
- [Architecture & Design](/guide/architecture) — Deep dive into the Three-Layer Architecture, 4-layer module graph, and deployment decision guide.
- [Durable Execution Overview](/durable/) — Explore crash-resilient execution over plain JDBC.
- [Architectural Design Trade-Offs](/guide/comparison) — Understand OpenHusky's core engineering choices and boundaries.
