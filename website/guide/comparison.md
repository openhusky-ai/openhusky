# Why OpenHusky? (Comparison with Spring AI & LangChain4j)

Java already has capable LLM libraries such as **Spring AI** and **LangChain4j**. OpenHusky exists to solve a different layer of the problem: **the production Agent Runtime microkernel**.

Instead of treating an agent as a single prompt-chain or binding your agent core to one web framework, OpenHusky focuses on **long-lived, steerable, auditable, fail-closed agent execution** on pure Java 21 Virtual Threads.

## Side-by-Side Architecture Comparison

| Capability | OpenHusky (`0.3.0`) | Spring AI | LangChain4j |
|---|---|---|---|
| **Primary Focus** | Embeddable **Agent Runtime microkernel** (durable loop, live control, permissions, sandboxes, protocols) | Spring-native AI integration layer (ChatClient, Advisors, VectorStore, Boot Starters) | Broad LLM / RAG / AiServices toolkit & provider ecosystem |
| **Framework Coupling** | **Zero** in core/AI/session/protocols (pure JDK 21, ArchUnit-enforced) + optional thin `openhusky-spring-boot-starter` | Tightly integrated with Spring Framework / Spring Boot | Lightweight core, separate Spring Boot starters |
| **Session Persistence Model** | **Event-sourced append-only tree** (`fork`, `rewindTo`, `StatePatchEntry`, cut-point-safe compaction) | Flat `ChatMemory` message list | Flat `ChatMemory` message list |
| **Mid-Run Control (`steer` / `followUp` / `abort`)** | **First-class** dual-queue control on virtual threads at tool boundaries | Not built-in | Not built-in |
| **Tool Permissions & HITL** | **Fail-closed `PermissionPolicy`** + synchronous virtual-thread `ApprovalDecision.Handler` + AG-UI `/approve` broker | Manual / custom advisors | Manual / custom interceptors |
| **Multi-Tenant Isolation** | Built-in `Principal(id, tenantId)` + `SessionAccessPolicy` (`TENANT_ISOLATED` default) + HTTP `401`/`403` auth SPI | Application-managed | Application-managed |
| **Streaming Frontend Protocol** | Native **AG-UI v1.0** SSE + RFC 6902 `STATE_DELTA` + progress events | SSE / Flux (custom schema) | TokenStream (custom schema) |
| **Execution Sandbox ("Hand")** | Built-in **L0–L4 `AgentSandbox`** (In-Memory, Host Jail, `bwrap`/Seatbelt, Docker) | External / custom | External / custom |
| **Agent Skills (`agentskills.io`)** | Native 3-stage progressive `SKILL.md` + `AGENTS.md` loader | Not built-in | Not built-in |
| **MCP Client** | Native **MCP `2025-11-25`** (Stdio & Streamable HTTP, OAuth 2.1 PKCE) | Supported (via MCP Java SDK) | Supported |
| **RAG / Vector Stores** | Intentionally outside core (expose any retriever/DB as a `PARALLEL_SAFE` `@Tool`) | Rich built-in `VectorStore` ecosystem | Rich built-in `EmbeddingStore` ecosystem |

## When Should You Choose OpenHusky?

Choose **OpenHusky** when you are building **interactive, stateful, multi-step AI Agents** where correctness and operational safety matter:

- **Live user intervention**: Users need to redirect (`steer`), queue follow-ups (`followUp`), or cancel (`abort`) an agent mid-run without losing state.
- **High-stakes actions**: Financial operations, refunds, code changes, or infrastructure mutations require fail-closed allowlists and interactive Human-in-the-Loop approvals.
- **Multi-tenant B2B / SaaS**: Multiple tenants share a service and you need hard tenant boundaries enforced at the runtime and HTTP layers.
- **Branching & auditability**: You want time-travel `rewindTo`, `fork` experiments, non-destructive compaction, and OpenTelemetry GenAI traces.
- **Framework freedom**: You embed agents in Spring Boot, Quarkus, Micronaut, Vert.x, Ktor, or standalone daemons without pulling in Reactor/Netty or conflicting transitive dependencies.

## Can You Combine OpenHusky with Spring Boot or Existing RAG Pipelines?

**Yes — that is a primary design goal.**

- **With Spring Boot**: Declare `AgentRuntime` and `AgUiRunner` as standard `@Bean`s and bridge streaming to Spring MVC `SseEmitter` in ~30 lines of code. See the [Spring Boot Integration Manual](/manual/spring-boot-integration).
- **With Spring AI / LangChain4j Vector Stores**: Keep your existing vector store or retrieval service and expose it to OpenHusky as a read-only `PARALLEL_SAFE` `@Tool` method. OpenHusky orchestrates the agent loop, permissions, sessions, and streaming while your retriever handles hybrid search.
