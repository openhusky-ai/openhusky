# AGENTS.md — `openhusky-agui`

Module-specific invariants for the pure JDK 21 AG-UI v1.0 protocol adapter (`dev.openhusky.agui`).

## 1. Zero-Framework & Dependency Guardrails (Enforced by `AgUiArchitectureGuardrailTest`)

- `openhusky-agui` MUST depend ONLY on `openhusky-core` (and transitively `openhusky-session` / `openhusky-ai`), `jackson-databind`, and `slf4j-api` at compile scope.
- NEVER add Spring, Jakarta/Javax Servlet API, Project Reactor, Netty, LangGraph4j, `TransmittableThreadLocal`, or JDBC/SQLite dependencies.
- Reuse `ProviderConfig.sharedObjectMapper()`, `SseReader`, and `AbortSignal` from `openhusky-ai`; `AgUiSseCodec` MUST use a `.copy()` of `ProviderConfig.sharedObjectMapper()` rather than mutating the shared mapper.

## 2. Virtual-Thread & Protocol Invariants

- **Never hold `synchronized` across I/O**: Use `ReentrantLock` for SSE stream writes in `AgUiJdkHttpHandler`.
- **Strict AG-UI v1.0 bracketing**: `AgUiEventMapper` MUST always close any open reasoning, text, tool call, and step blocks before transitioning or terminating (`RUN_FINISHED` / `RUN_ERROR`), and deduplicate streaming (`ToolCallDelta`) vs execution (`ToolCallStarted`) tool call opens.
- **RFC 6902 / 6901 state patches**: `null` values in `AgentEvent.StateDelta` MUST map to `JsonPatchOp.remove(...)` with `"value"` omitted on the wire; pointer segments MUST escape `~` -> `~0` and `/` -> `~1`.
- **Clean disconnect cancellation**: Client write failures (`IOException`) in `AgUiJdkHttpHandler` MUST immediately trigger `AbortSignal` so the underlying `AgentSession` stops cleanly.
