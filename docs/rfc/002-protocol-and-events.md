# RFC-002: Internal Protocols, Events & Interceptors

## 1. Three-Track Runtime Model

OpenHusky strictly separates three concerns that are often conflated:

1. **Command Track (Inbound Control)**
   - `session.prompt(input)` — Start or continue a run.
   - `session.steer(input)` — Inject high-priority mid-run redirection; drained at the next tool boundary (skips remaining unexecuted tool calls in the current batch and synthesizes explicit skipped `ToolResultBlock`s to preserve protocol validity).
   - `session.followUp(input)` — Queue a follow-up turn to execute automatically once the current turn finishes.
   - `session.abort()` — Cooperative cancellation via `AbortSignal` (propagated to HTTP streams and running tools).
   - `session.fork(entryId)` — Branch a new session from any historical `SessionEntry`.

2. **Waterfall Interceptor Track (Synchronous Extension)**
   - `LlmInterceptor`: Wraps every provider call (Retry, Fallback routing, Rate limiting, Cost accounting, Tracing).
   - `StepInterceptor`: Wraps every agent reasoning step (Dynamic context injection, Guardrails, Step budget enforcement).
   - `ToolInterceptor`: Wraps every tool execution (Fail-Closed permissions, HITL approval, Output offloading, Redaction, Audit).

3. **Event Stream & Session Log Track (Immutable Facts)**
   - `AgentEvent` (`sealed interface`): Aligned with **AG-UI** semantics (`RunStarted`, `TurnStarted`, `StepStarted`, `TextDelta`, `ThinkingDelta`, `ToolCallStarted`, `ToolCallProgress`, `ToolCallFinished`, `ApprovalRequested`, `ApprovalResolved`, `StateDelta`, `SteeringApplied`, `CompactionApplied`, `TurnFinished`, `RunFinished`, `RunError`).
   - `SessionEntry` (`sealed interface`): Append-only tree nodes (`id`, `parentId`, `timestamp`) ensuring **Model-visible means logged**.

## 2. Protocol Alignment Strategy

- **Agent ↔ UI**: Align `AgentEvent` directly with **AG-UI** so `openhusky-agui` is a thin 1:1 serializer to SSE/WebSocket.
- **Agent ↔ Tools**: Native `AgentTool` SPI + 1:1 bridge to **MCP (Model Context Protocol)**.
- **Agent ↔ Agent**: In-process `SubAgent` reuses `AgentSession` directly; cross-service delegation maps cleanly to **A2A**.
- **Agent ↔ LLMs**: Pure Java `LlmProvider` (`openhusky-ai`) with unified multi-provider wire protocols and **LiteLLM Proxy** supported as a first-class upstream gateway provider.
