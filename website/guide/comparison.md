# Framework Comparison & Adoption Guide

The JVM ecosystem already provides capable LLM client libraries such as **Spring AI**, **LangChain4j**, and **Google ADK (Java)**. OpenHusky targets a distinct architectural layer: a **framework-agnostic, embeddable Agent Runtime microkernel** designed for stateful, steerable, fail-closed agent execution on Java 17+ with automatic JDK 21+ Virtual Threads.

---

## Objective Architecture Comparison

| Capability | OpenHusky (`0.5.1`) | Spring AI | LangChain4j | Google ADK (Java) |
|---|---|---|---|---|
| **Primary Architectural Role** | Embeddable **Agent Runtime microkernel** (durable loop, multi-pod cluster, live control, permissions, sandboxes, protocols, replay & eval) | Spring-native AI integration layer (`ChatClient`, Advisors, `VectorStore`, Boot Starters) | LLM / RAG / `AiServices` toolkit and model/embedding ecosystem | Agent orchestration SDK aligned with Gemini & Google Cloud workflows |
| **Framework Coupling** | **Zero** in core, AI gateway, session, cluster, eval & protocol modules (ArchUnit-enforced) + optional `openhusky-spring-boot-starter` | Tightly coupled to Spring Framework / Spring Boot | Lightweight core with dedicated Spring Boot / Quarkus integrations | Independent Java SDK (RxJava / Vert.x / Spring integrations vary by module) |
| **Concurrency Model** | **JDK 17+ compatible** with automatic native **JDK 21+ Virtual Threads** (`HuskyExecutors`), opt-in streaming `eagerToolExecution`, `ReentrantLock` I/O guards, and explicit `ToolContext` / `AbortSignal` | Servlet / WebFlux (`Flux`) depending on stack | Synchronous / streaming callbacks (`TokenStream`) | Reactive / async flow abstractions |
| **Session & Multi-Pod Persistence** | **Event-sourced append-only tree** (`fork`, `rewindTo`, `StatePatchEntry`, cut-point-safe compaction) + **stateless multi-pod JDBC** (fenced leases, `RunControlPlane`, resumable `Last-Event-ID` SSE) | Flat `ChatMemory` message list | Flat `ChatMemory` message list | `SessionService` (in-memory / DB event list) |
| **Mid-Run Control (`steer` / `followUp` / `abort`)** | **First-class** dual-queue control across single-node & multi-pod clusters + 3-stage `CancelTiming` | Not built-in | Not built-in | Interrupts via callback / runner controls |
| **Tool Authorization & HITL** | **Fail-closed `PermissionPolicy`** + blocking & **cross-pod `ApprovalMode.SUSPEND` HITL** (with modified arguments) + AG-UI `/approve` & A2A `input-required` | Manual / custom Advisors | Manual / custom interceptors | Callback / tool confirmation hooks |
| **Multi-Tenant Isolation** | Built-in `Principal(id, tenantId)` + `SessionAccessPolicy` (`TENANT_ISOLATED` default) + per-run BYOK `RunOptions` + HTTP `401`/`403` SPI | Application-managed | Application-managed | App / user / session scoping |
| **Streaming UI & Agent Protocols** | Native **AG-UI v1.0** resumable SSE + RFC 6902 `STATE_DELTA` + **Agent2Agent (A2A)** Client & Server | Custom SSE / `Flux` | `TokenStream` (custom schema) | ADK Web / SSE event stream + A2A |
| **Execution Sandbox Plane** | Built-in vendor-neutral **L0–L4 `AgentSandbox`** (`InMemory`, `LocalHost`, `LocalOs` `bwrap`/Seatbelt, `Docker`, L4 Remote SPI + `openhusky-sandbox-instabox`) | External / custom | External / custom (CodeExecutionEngine) | Container / code executor plugins |
| **Trajectory Replay & Eval** | Built-in **`openhusky-eval`** (redacted JSONL cassettes, fail-closed zero-side-effect replay, chaos `FaultInjector`, ATIF v1.2 / OpenAI RL export, `pass@k` / `pass^k`) + OTel GenAI 2025–2026 | External / custom | External / custom | Built-in ADK evals |
| **Agent Skills (`agentskills.io`)** | Native 3-stage progressive `SKILL.md` + `AGENTS.md` loader | Not built-in | Not built-in | Not built-in |
| **MCP Client** | Native **MCP `2025-11-25`** (Stdio & Streamable HTTP, OAuth 2.1 PKCE) | Supported (via MCP Java SDK) | Supported | Supported (MCPToolset) |
| **RAG / Vector Stores** | Intentionally outside core (expose any retriever as a `PARALLEL_SAFE` `@Tool`) | Rich built-in `VectorStore` ecosystem | Rich built-in `EmbeddingStore` ecosystem | Retrieval tools / Vertex RAG |

---

## Decision Guide

### When OpenHusky Is the Best Fit

Choose **OpenHusky** when building **interactive, stateful, multi-step AI agents** with strict operational guarantees:

- **Live user intervention**: Callers need to redirect (`steer()`), queue (`followUp()`), or cancel (`abort()`) an active agent mid-run while preserving valid tool-call history.
- **High-stakes actions & compliance**: Financial transactions, refunds, workspace edits, or external mutations require fail-closed allowlists, audit trails, and interactive HITL approvals.
- **Multi-tenant B2B / SaaS**: Shared deployments require enforced tenant boundaries across persistence, tool injection (`Principal`), and HTTP endpoints (`401`/`403`).
- **Branching, compaction & observability**: You require non-destructive `fork()` / `rewindTo()`, cut-point-safe compaction, and OpenTelemetry GenAI spans across virtual threads.
- **Framework freedom**: You want one runtime core that embeds cleanly into Spring Boot, Micronaut, Quarkus, Ktor, Vert.x, or standalone JDK 17/21 services without Reactor/Netty dependency conflicts.

### When Spring AI or LangChain4j May Fit Better

Choose **Spring AI** or **LangChain4j** as your primary library when:

- Your workload consists of stateless single-turn completions, document ingestion, or RAG pipelines where a broad catalog of `VectorStore` / `EmbeddingStore` integrations is the main requirement.
- You prefer Spring's `ChatClient` Advisor pipeline and do not need tree-structured sessions, mid-run steering, execution sandboxes, or AG-UI state deltas.

---

## Hybrid Architecture Patterns

OpenHusky is explicitly designed to compose with existing Spring Boot infrastructure and vector databases:

1. **OpenHusky + Spring Boot 3.4+**: Use `openhusky-bom` and `openhusky-spring-boot-starter` (`0.5.1`) to expose `@OpenHuskyTools` beans (with `@Transactional` / `@Cacheable` AOP proxies preserved), stateless JDBC multi-pod clustering, and Spring MVC AG-UI / A2A SSE endpoints. See [Embedding in Spring Boot](/manual/spring-boot-integration).
2. **OpenHusky + Existing VectorStore / RAG**: Retain your Spring AI `VectorStore`, LangChain4j `EmbeddingStore`, or PostgreSQL `pgvector` / Elasticsearch retriever and expose it as a `ToolExecutionMode.PARALLEL_SAFE`, `readOnly = true` `@Tool` method. OpenHusky governs the agent loop, authorization, context compaction, and streaming while your retriever executes hybrid search.
