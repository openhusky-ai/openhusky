# What is OpenHusky?

OpenHusky is a **zero-framework Java 17+ Agent Harness & embeddable Agent Runtime** (with automatic native JDK 21+ Virtual Threads) engineered for high-concurrency consumer applications, e-commerce copilots, and multi-tenant enterprise SaaS platforms.

Instead of wrapping LLM calls in a sprawling chain framework, OpenHusky treats an AI agent as a **long-lived, event-sourced, stateful runtime** with strict dependency boundaries, fail-closed security, and first-class operational tooling.

## Core Design Principles

- **Zero-framework microkernel**: Core, session, protocol, sandbox, eval, flow, DevUI, and cluster modules depend only on the JDK, Jackson, and SLF4J — zero Spring, Project Reactor, Netty, JPA/Hibernate, or Servlet API. Spring Boot 3.x is an optional outer adapter (`openhusky-spring-boot-starter`).
- **Java 17+ baseline, native JDK 21+ Virtual Threads**: All concurrency routes through `HuskyExecutors`. On JDK 21+, OpenHusky automatically runs on genuine Virtual Threads with zero `synchronized` pinning over blocking I/O; on JDK 17, it falls back cleanly to named daemon platform threads.
- **Event-sourced tree sessions**: Every turn, tool call, state patch, model switch, profile handoff, compaction checkpoint, and approval grant is persisted as an append-only `SessionEntry` with optimistic concurrency control. Branching, rewinding, and cross-Pod replay are first-class primitives.
- **Fail-closed by default**: Tool execution (`PermissionPolicy.failClosed()`), multi-tenant session isolation (`SessionAccessPolicy.TENANT_ISOLATED`), AG-UI/A2A/DevUI HTTP routes, Artifact/Memory/RAG scopes, and offline trajectory replay all fail closed unless explicitly permitted.
- **Protocol-native & vendor-neutral**: Native implementations of **AG-UI v1.0**, **MCP `2025-11-25` (bidirectional Client & Pure-JDK Server)**, **Agent2Agent (A2A)**, **Agent Skills (`agentskills.io`)**, and **OpenTelemetry GenAI** traces and metrics.

## Layered Architecture

Every dependency boundary below is enforced automatically at build time by ArchUnit tests across all 21 reactor modules (18 published artifacts managed by `openhusky-bom`):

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
| **Agent Kernel** | `openhusky-core` | `AgentRuntime`, `@Tool` & dynamic `ToolProvider`, eager parallel & 0-RTT presentation tools, `InputGuardrail` / `OutputStreamGuardrail`, `QuotaPolicy`, `ArtifactStore`, `MemoryStore`, `KnowledgeRetriever`, `AgentProfile` handoffs, `PlanToolkit`, `SubagentTool`, and durable `ScheduleDispatcher`. |
| **Protocols & Sandboxes** | `openhusky-agui`, `openhusky-mcp`, `openhusky-a2a`, `openhusky-skills`, `openhusky-otel`, `openhusky-sandbox`, `openhusky-sandbox-instabox` | Frontend SSE streaming, bidirectional MCP, inter-agent RPC, progressive skills, OTel traces & 13 metrics, and L0–L4 execution sandboxes. |
| **Extensions & Cluster** | `openhusky-flow`, `openhusky-devui`, `openhusky-eval`, `openhusky-cluster-jdbc` | Deterministic flow DAGs, embedded local DevUI inspector, fail-closed replay + LLM-as-a-Judge evaluation, and stateless multi-Pod JDBC fencing leases. |
| **Integrations** | `openhusky-spring-boot-starter`, `openhusky-bom`, `openhusky-harness` | Zero-boilerplate Spring Boot 3.x auto-configuration, unified BOM, and standalone coding harness workbench. |

## When to Choose OpenHusky

Choose OpenHusky when you are building:

- **High-concurrency consumer & e-commerce copilots** that need eager parallel tool execution, zero-extra-round-trip UI presentation tools, live `steer`/`abort` interruption, and AG-UI state synchronization.
- **Multi-tenant enterprise SaaS agents** running across stateless Kubernetes pods behind PostgreSQL or MySQL with fencing leases, suspended HITL approvals, streaming guardrails, per-tenant token/cost quotas, and GDPR erasure.
- **Verifiable agent systems** that require deterministic offline CI replay, chaos fault injection, LLM-as-a-Judge rubric gating, and one-line embedded visual trace inspection (`OpenHuskyDevUi`).
- **Java services without framework lock-in** — embeddable in plain JDK apps, Quarkus, Micronaut, Vert.x, or Spring Boot 3.x with zero reactive stack contamination.

::: tip Looking for Spring Boot auto-configuration?
You never have to choose between the pure-JDK microkernel and Spring Boot convenience. Start with `openhusky-core` in plain Java, or add `openhusky-spring-boot-starter` for full `openhusky.*` YAML binding, multi-agent registries, and Spring MVC SSE endpoints.
:::

## Next Steps

- [Getting Started](/guide/getting-started) — Build and inspect your first streaming agent in 5 minutes.
- [Framework Comparison](/guide/comparison) — Honest comparison with Spring AI, LangChain4j, Google ADK for Java, and AgentScope Java.
- [Module Matrix](/reference/modules) — Explore all 21 reactor modules and BOM coordinates.
