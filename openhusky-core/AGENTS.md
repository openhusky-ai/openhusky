# AGENTS.md — `husky-core`

Module-specific invariants for the Java 21 Virtual-Thread Agent Runtime microkernel (`io.github.huskyruntime.core`).

## 1. Three-Track Runtime Separation (Do Not Conflate)

1. **Control Track (`AgentSession`)**: External imperative commands (`prompt`, `steer`, `followUp`, `abort`, `fork`, `setModel`, `setReasoningEffort`, `compactNow`). Enforces single-active-run exclusivity via `AtomicBoolean`.
2. **Extension Track (`StepInterceptor`, `ToolInterceptor`)**: Strongly-typed synchronous waterfall chains (`next.proceed(...)`). Includes built-in `OutputOffloadToolInterceptor` and `DoomLoopGuardInterceptor`. NEVER re-introduce untyped `Map<String, Object>` hook event buses for interception.
3. **Event & Persistence Track (`AgentEvent` + `SessionStore`)**: Immutable `sealed interface AgentEvent` (aligned with AG-UI semantics, including `ToolCallDelta`, `ModelChanged`, `DoomLoopDetected`, and `ToolCallFinished.details`) + append-only `SessionEntry` log (`MessageEntry`, `CompactionEntry` with exact `firstKeptEntryId`, `StatePatchEntry` preserving `null` values for key deletion, `ModelChangeEntry`). Every model-visible fact MUST be recorded in `SessionStore` so history is 100% reconstructable.

## 2. Loop, Steering & Context Invariants

- **Steering at tool boundaries**: When `steeringQueue` is drained mid-batch, any remaining unexecuted `ToolCallBlock`s MUST receive synthesized error `ToolResultBlock`s (marked skipped) so the persisted message history stays protocol-valid.
- **Exact `toolCallId` pairing**: `ToolPairSanitizer.sanitize(...)` runs before EVERY model step inside `ContextPipeline`. Never use boolean flags to track tool call/result pairing; always track exact pending `toolCallId`s.
- **Cut-point-safe compaction & overflow recovery**: `ContextPipeline.prepareBranch(...)` runs inside `AgentLoop` before every model call (not only after turn completion). `CompactionCutPoint.findCutPoint(...)` guarantees cut points never split a `ToolCallBlock`/`ToolResultBlock` pair, and `AgentLoop` / `AgentSession.compactNow()` persist `CompactionEntry.firstKeptEntryId` so `SessionProjector` retains the protected tail across reloads. On `ContextOverflowException`, perform at most one emergency compaction + retry.
- **Fail-Closed permissions & strict JSON**: `PermissionPolicy` MUST default to deny unless a tool matches an explicit `allow` or `requireApproval` rule. Denied tools must also be filtered out of the `ToolSpec` list sent to the LLM. Malformed or non-object JSON tool arguments MUST return `ToolResult.error(...)` without executing the tool.
- **Linked cancellation & timeouts**: Every tool invocation runs under a linked `AbortSignal.createLinked(parent)` (closed after execution to prevent listener leaks) and enforces `AgentTool.timeout()` / `AgentRuntime.toolTimeout()`. `SubagentTool` propagates parent `AbortSignal`, `SessionHeader.parentSessionId` lineage, and `maxDelegationDepth`.
- **No `ThreadLocal` / `TransmittableThreadLocal`**: Propagate `Principal`, `sessionId`, `runId`, `AbortSignal`, `projectedState`, and progress callbacks explicitly via `ToolContext`.

## 3. Architecture Guardrails

- `ArchitectureGuardrailTest` MUST stay green: zero Spring, Reactor, LangGraph4j, TTL, or concrete DB driver imports in `husky-core`.
- Keep `AgentLoop` virtual-thread friendly (use `Executors.newVirtualThreadPerTaskExecutor()` for `PARALLEL_SAFE` tools and tool timeouts; no `synchronized` blocks wrapping LLM or tool I/O).
