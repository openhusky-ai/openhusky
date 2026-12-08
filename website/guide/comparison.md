# Framework Comparison & Adoption Guide

The JVM ecosystem already provides capable LLM client libraries such as **Spring AI**, **LangChain4j**, and **Google ADK (Java)**. OpenHusky targets a distinct architectural layer: a **production-grade Agent Harness & zero-framework embeddable Agent Runtime microkernel** on Java 17+ (auto-enabling native JDK 21+ Virtual Threads), built for high-concurrency consumer (ToC) apps, e-commerce copilots, coding workbenches, and strict enterprise (ToB) automation.

---

## Objective Architecture Comparison

| Capability | OpenHusky (`0.5.1`) | Spring AI | LangChain4j | Google ADK (Java) |
|---|---|---|---|---|
| **Primary Architectural Role** | Production **Agent Harness & embeddable Runtime microkernel** (durable loop, governance, multi-pod cluster, live control, permissions, sandboxes, protocols, replay & RL eval) | Spring-native AI integration layer (`ChatClient`, Advisors, `VectorStore`, Boot Starters) | LLM / RAG / `AiServices` toolkit and model/embedding ecosystem | Agent orchestration SDK aligned with Gemini & Google Cloud workflows |
| **Framework Coupling** | **Zero** in core, AI gateway, session, cluster, eval & protocol modules (13 ArchUnit suites) + thin `openhusky-spring-boot-starter` | Tightly coupled to Spring Framework / Spring Boot | Lightweight core with dedicated Spring Boot / Quarkus integrations | Independent Java SDK (RxJava / Vert.x / Spring integrations vary by module) |
| **Concurrency & Latency** | **JDK 17+ compatible** with automatic native **JDK 21+ Virtual Threads** (`HuskyExecutors`), opt-in mid-stream **`eagerToolExecution(true)`**, `ReentrantLock` I/O guards, and explicit `ToolContext` / `AbortSignal` | Servlet / WebFlux (`Flux`) depending on stack | Synchronous / streaming callbacks (`TokenStream`) | Reactive / async flow abstractions |
| **Presentation Tools & Dual-Track UI** | **First-class**: **`endsTurnOnSuccess()`** closes pure presentation batches as `END_TURN` (zero extra LLM round-trip) + `ToolResult.details` (AG-UI `TOOL_CALL_RESULT` `metadata.toolName` + `metadata.details`, restored via `MESSAGES_SNAPSHOT`) + RFC 6902 `STATE_DELTA` | Custom SSE / `Flux` wiring | Custom `TokenStream` mapping | Custom UI payload mapping |
| **Session & Multi-Pod Persistence** | **Event-sourced append-only tree** (`fork`, `rewindTo`, `StatePatchEntry`, cut-point-safe compaction) + **stateless multi-pod JDBC** (PostgreSQL/MySQL, zero extra middleware, resumable `Last-Event-ID` SSE) | Flat `ChatMemory` message list | Flat `ChatMemory` message list | `SessionService` (in-memory / DB event list) |
| **Cancel, Fencing & Recovery Boundaries** | Monotonic **Fencing leases** (anti-split-brain), cross-pod `steer()` / `followUp()` / `abort()`, request-scoped cascading `AbortSignal`, **3-stage `CancelTiming`**, safe pre-stream retries, and `SIGTERM` graceful draining | Not built-in | Not built-in | Callback / runner-level interrupts |
| **Tool Authorization & HITL** | **Fail-closed `PermissionPolicy`** + blocking & zero-secret **cross-pod `ApprovalMode.SUSPEND` HITL** (with modified arguments) + AG-UI `/approve` & A2A `input-required` | Manual / custom Advisors | Manual / custom interceptors | Callback / tool confirmation hooks |
| **Multi-Tenant Isolation** | Built-in `Principal(id, tenantId)` + `SessionAccessPolicy` (`TENANT_ISOLATED` default) + per-run BYOK `RunOptions` + HTTP `401`/`403` SPI | Application-managed | Application-managed | App / user / session scoping |
| **Streaming UI & Agent Protocols** | Native **AG-UI v1.0** resumable SSE + RFC 6902 `STATE_DELTA` + **Agent2Agent (A2A)** Client & Server | Custom SSE / `Flux` | `TokenStream` (custom schema) | ADK Web / SSE event stream + A2A |
| **Execution Sandbox Plane** | Built-in vendor-neutral **L0–L4 `AgentSandbox`** (`InMemory`, `LocalHost`, `LocalOs` `bwrap`/Seatbelt, `Docker`, L4 Remote SPI + `openhusky-sandbox-instabox`) | External / custom | External / custom (`CodeExecutionEngine`) | Container / code executor plugins |
| **Offline Replay & RL Loop** | Built-in **`openhusky-eval`**: redacted JSONL cassettes, **fail-closed zero-side-effect offline replay**, chaos `FaultInjector`, ATIF v1.2 & **OpenAI RL JSONL export**, `pass@k` / `pass^k` + OTel GenAI 2025–2026 | External / custom | External / custom | Built-in ADK evals |
| **Agent Skills (`agentskills.io`)** | Native 3-stage progressive `SKILL.md` + `AGENTS.md` loader (Prompt-Cache friendly) | Not built-in | Not built-in | Not built-in |
| **MCP Client** | Native **MCP `2025-11-25`** (Stdio & Streamable HTTP, OAuth 2.1 PKCE) | Supported (via MCP Java SDK) | Supported | Supported (`MCPToolset`) |
| **RAG / Vector Stores** | Intentionally outside core (expose any retriever as a `PARALLEL_SAFE` `@Tool`) | Rich built-in `VectorStore` ecosystem | Rich built-in `EmbeddingStore` ecosystem | Retrieval tools / Vertex RAG |

---

## Decision Guide

### When OpenHusky Is the Best Fit

Choose **OpenHusky** when building **production interactive, stateful, multi-step AI agents** with strict latency, governance, and reliability guarantees:

- **High-concurrency consumer & e-commerce copilots**: You need low tail latency (`eagerToolExecution(true)`), zero-extra-round-trip generative UI cards (`endsTurnOnSuccess()` + `ToolResult.details` + AG-UI `STATE_DELTA`), Prompt Caching, and resumable `Last-Event-ID` SSE streams for mobile/web clients.
- **Stateless multi-pod scale & strict recovery boundaries**: You deploy behind Kubernetes L7 load balancers and require monotonic Fencing leases (no zombie-pod corruption), durable cross-pod `steer()` / `followUp()` / `abort()`, 3-stage `CancelTiming`, and `SIGTERM` graceful draining without standing up extra coordination middleware.
- **High-stakes actions & enterprise compliance**: Orders, refunds, price updates, workspace edits, or external mutations require fail-closed allowlists, tenant isolation (`TENANT_ISOLATED`), audit trails, and zero-secret cross-pod `ApprovalMode.SUSPEND` HITL approvals with modified arguments.
- **Production stability & offline regression**: You want to record redacted production trajectories, reproduce failures offline with fail-closed zero-side-effect replay and chaos `FaultInjector`, export ATIF v1.2 / OpenAI RL datasets, and gate releases with `pass@k` / `pass^k`.
- **Framework freedom**: You want one runtime core that embeds cleanly into Spring Boot, Micronaut, Quarkus, Ktor, Vert.x, or standalone JDK 17/21 services without Reactor/Netty dependency conflicts.

### When Spring AI or LangChain4j May Fit Better

Choose **Spring AI** or **LangChain4j** as your primary library when:

- Your workload consists of stateless single-turn completions, document ingestion, or RAG pipelines where a broad catalog of `VectorStore` / `EmbeddingStore` integrations is the main requirement.
- You prefer Spring's `ChatClient` Advisor pipeline and do not need tree-structured sessions, mid-run steering, zero-round-trip presentation tools, fencing clusters, execution sandboxes, or fail-closed offline replay.

---

## Hybrid Architecture Patterns

OpenHusky is explicitly designed to compose with existing Spring Boot infrastructure and vector databases:

1. **OpenHusky + Spring Boot 3.4+**: Use `openhusky-bom` and `openhusky-spring-boot-starter` (`0.5.1`) to expose `@OpenHuskyTools` beans (with `@Transactional` / `@Cacheable` AOP proxies preserved), stateless JDBC multi-pod clustering, and Spring MVC AG-UI / A2A SSE endpoints. See [Embedding in Spring Boot](/manual/spring-boot-integration).
2. **OpenHusky + Existing VectorStore / RAG**: Retain your Spring AI `VectorStore`, LangChain4j `EmbeddingStore`, or PostgreSQL `pgvector` / Elasticsearch retriever and expose it as a `ToolExecutionMode.PARALLEL_SAFE`, `readOnly = true` `@Tool` method. OpenHusky governs the agent loop, eager dispatch, authorization, context compaction, dual-track UI, and offline replay while your retriever executes hybrid search.
