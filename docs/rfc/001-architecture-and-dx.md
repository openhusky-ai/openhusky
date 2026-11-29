# RFC-001: Architecture & Developer Experience

## 1. Goal

Build **OpenHusky** as the benchmark **Java 21 Agent Runtime**:
- **Embeddable first**: Any Java application (e.g., an e-commerce shopping guide backend, SaaS copilot, or coding CLI) can embed `openhusky-core` with zero Spring/Reactor lock-in.
- **Composable**: Cross-cutting capabilities (MCP, permissions, approval, memory, sandboxes, observability, channels) plug in via clean SPI seams and typed interceptors.
- **Observable & Testable**: Every model-visible fact is logged as an immutable session entry and streamed as a typed `AgentEvent`.

## 2. Why Java 21 Virtual Threads (Instead of Reactor or Static State Graphs)

- **vs. Static Graph Engines (LangGraph4j)**: An autonomous agent loop is fundamentally a dynamic turn/step loop with mid-run steering, follow-up queues, streaming tool progress, and in-loop context compaction. A pure ~250-line `AgentLoop` is far simpler, faster, and more controllable than encoding queues and interrupts into graph edges.
- **vs. Reactive Streams (Project Reactor)**: Virtual Threads give Java developers straightforward imperative code, readable stack traces, and effortless high-concurrency I/O (HTTP SSE streaming, parallel tool execution, suspended approval futures) without `Mono`/`Flux` viral complexity.

## 3. Dependency Invariants (Enforced by ArchUnit)

```text
openhusky-ai  ◄──  openhusky-session  ◄──  openhusky-core  ◄──  openhusky-examples / starters / server
```

Hard rules:
1. `openhusky-ai` MUST NOT depend on `openhusky-session`, `openhusky-core`, Spring, Reactor, or LangGraph4j.
2. `openhusky-session` MUST NOT depend on `openhusky-core` or Spring.
3. `openhusky-core` MUST NOT depend on Spring, Reactor, LangGraph4j, or concrete storage drivers (SQLite/PG).
4. Context propagation MUST use explicit context parameters (`ToolContext`, `StepContext`) or `ScopedValue` — never `TransmittableThreadLocal`.

## 4. Roadmap

- **v0.1 (Current Foundation)**: `openhusky-ai` core models & gateway chain, `openhusky-session` tree log & projector, `openhusky-core` AgentLoop + Steering/FollowUp + Fail-Closed Permissions + ToolPairSanitizer + ArchUnit, and runnable E-Commerce Shopping Guide demo.
- **v0.2 (Wire & Standards)**: Native `OpenAiResponsesProvider`, `OpenAiChatProvider` (including LiteLLM Proxy support), `AnthropicMessagesProvider` (thinking signatures + prompt cache breakpoints), `GeminiProvider`, `JsonlSessionStore` & `SqliteSessionStore`, `openhusky-mcp`, `openhusky-agui`, `husky-spring-boot-starter`.
- **v0.3 (Harness & Platform)**: `ExecutionWorld` seam (Local/Docker/SSH), Skills, Memory, SubAgents, Record-Replay evaluation harness, Channels & TUI.
