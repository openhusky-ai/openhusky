# AGENTS.md — `husky-core`

Module-specific invariants for the Java 21 Virtual-Thread Agent Runtime microkernel (`io.github.huskyruntime.core`).

## 1. Three-Track Runtime Separation (Do Not Conflate)

1. **Control Track (`AgentSession`)**: External imperative commands (`prompt`, `steer`, `followUp`, `abort`, `fork`).
2. **Extension Track (`StepInterceptor`, `ToolInterceptor`)**: Strongly-typed synchronous waterfall chains (`next.proceed(...)`). NEVER re-introduce untyped `Map<String, Object>` hook event buses for interception.
3. **Event & Persistence Track (`AgentEvent` + `SessionStore`)**: Immutable `sealed interface AgentEvent` (aligned with AG-UI semantics) + append-only `SessionEntry` log. Every model-visible fact MUST be recorded in `SessionStore` so history is 100% reconstructable.

## 2. Loop, Steering & Context Invariants

- **Steering at tool boundaries**: When `steeringQueue` is drained mid-batch, any remaining unexecuted `ToolCallBlock`s MUST receive synthesized error `ToolResultBlock`s (marked skipped) so the persisted message history stays protocol-valid.
- **Exact `toolCallId` pairing**: `ToolPairSanitizer.sanitize(...)` runs before EVERY model step inside `ContextPipeline`. Never use boolean flags to track tool call/result pairing; always track exact pending `toolCallId`s.
- **In-loop compaction & overflow recovery**: `ContextPipeline.prepare(...)` runs inside `AgentLoop` before every model call (not only after turn completion). On `ContextOverflowException`, perform at most one emergency compaction + retry and persist a non-destructive `SessionEntry.CompactionEntry`.
- **Fail-Closed permissions**: `PermissionPolicy` MUST default to deny unless a tool matches an explicit `allow` or `requireApproval` rule. Denied tools must also be filtered out of the `ToolSpec` list sent to the LLM.
- **No `ThreadLocal` / `TransmittableThreadLocal`**: Propagate `Principal`, `sessionId`, `runId`, `AbortSignal`, and progress callbacks explicitly via `ToolContext`.

## 3. Architecture Guardrails

- `ArchitectureGuardrailTest` MUST stay green: zero Spring, Reactor, LangGraph4j, TTL, or concrete DB driver imports in `husky-core`.
- Keep `AgentLoop` virtual-thread friendly (use `Executors.newVirtualThreadPerTaskExecutor()` for `PARALLEL_SAFE` tools; no `synchronized` blocks wrapping LLM or tool I/O).
