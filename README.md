# HuskyRuntimeAgent

**A modern, zero-framework Java 21 Agent Runtime.**

Built on **Java 21 Virtual Threads**, **sealed event/content types**, **append-only tree sessions**, **Steering & Follow-up queues**, and **typed waterfall interceptors** — designed so any Java team can embed a production-grade Agent Runtime in minutes, or compose it into a full multi-channel agent platform.

> Inspired by the best ideas from **pi (`pi-ai` / `pi-agent-core`)**, **DeepSeek Harness (`dsh`)**, and **AgentScope**, re-imagined natively for modern Java 21 without Reactor or static state-graph boilerplate.

---

## Core Design Principles

1. **Zero-Framework Microkernel (`husky-ai` → `husky-session` → `husky-core`)**
   - No Spring, no Reactor, no LangGraph4j inside the kernel.
   - Enforced continuously by **ArchUnit** tests.
2. **Three-Track Architecture (Command · Waterfall Interceptor · Event Stream)**
   - **Control Track**: Explicit commands (`prompt`, `steer`, `followUp`, `abort`, `fork`).
   - **Extension Track**: Strongly-typed waterfall interceptors (`StepInterceptor`, `ToolInterceptor`, `LlmInterceptor`) for permissions, HITL approval, rate limits, auditing, output offloading, and fallback routing.
   - **Event & Persistence Track**: A single immutable `sealed interface AgentEvent` stream (aligned with **AG-UI** semantics) feeding UI streaming, append-only persistence, telemetry, and replay testing.
3. **Single Source of Truth: Append-Only Tree Session Log**
   - Every model-visible fact is an immutable `SessionEntry(id, parentId, ...)`.
   - Supports non-destructive `CompactionEntry`, `fork`, `rewind`, and deterministic `SessionProjector`.
4. **In-Loop Context Governance**
   - Exact `toolCallId`-based `ToolPairSanitizer` invariant runs before **every** model step (never emits orphaned tool calls/results).
   - Loop-internal pruning, compaction, and context-overflow auto-recovery.

---

## Module Layout

```text
husky-ai         Pure Java 21 LLM abstraction (ContentBlock, ModelSpec, LlmProvider, AbortSignal, Gateway interceptors)
   ▲
husky-session    Append-only tree session log, JSONL / SQLite SPI, non-destructive CompactionEntry, SessionProjector
   ▲
husky-core       AgentLoop, AgentSession, Steering/FollowUp, Typed Interceptors, Fail-Closed Permissions, ContextPipeline
   ▲
husky-examples   Runnable reference agents (starting with E-Commerce Shopping Guide Agent)
```

Planned next modules (v0.2+):
- `husky-mcp`: Pure Java MCP Client/Server bridge
- `husky-agui`: AG-UI SSE/WebSocket adapter
- `husky-spring-boot-starter`: One-dependency Spring Boot auto-configuration
- `husky-harness`: Unified `ExecutionWorld` (Local/Docker/SSH), Skills, Memory, SubAgents

---

## Quick Taste: E-Commerce Shopping Guide Agent

See [EcommerceGuideExample.java](husky-examples/src/main/java/io/github/huskyruntime/examples/ecommerce/EcommerceGuideExample.java) for a full runnable example showcasing:
- Parallel-safe product search (`search_products`)
- Shared UI state updates (`add_to_cart` → `AgentEvent.StateDelta`)
- Fail-Closed permission policy with HITL approval (`create_order` → `ApprovalRequested`)
- Mid-run `session.steer(...)` redirecting the agent cleanly at a tool boundary

---

## Build & Test (Requires Java 21)

```bash
./mvnw test
```

## Architecture RFCs

- [RFC-001: Architecture & Developer Experience](docs/rfc/001-architecture-and-dx.md)
- [RFC-002: Internal Protocols, Events & Interceptors](docs/rfc/002-protocol-and-events.md)
