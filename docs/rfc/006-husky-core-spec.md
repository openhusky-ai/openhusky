# RFC-006: `husky-core` v1.0 Production Runtime Specification

- **Status**: Approved for Implementation
- **Modules**: `husky-ai` (minor `AbortSignal.createLinked` addition), `husky-core`
- **Benchmarks**: `pi-agent-core` (`@mariozechner/pi-mono`), `dsh` (`deepseek-harness`), `OpenAI Agents SDK` / `Anthropic Agent SDK`, `Spring AI` / `Google ADK` Java ergonomics
- **Non-Negotiable Constraints**: Pure Java 21 LTS (Virtual Threads, `record`, `sealed interface`), zero Spring, zero Project Reactor, zero LangGraph4j, zero `TransmittableThreadLocal`, zero JDBC/SQLite in `husky-core`, all ArchUnit rules in `ArchitectureGuardrailTest` green.

---

## 1. Goals & Architectural Boundaries

Upgrade `husky-core` from its v0.1 skeleton into a production-ready, zero-framework Java 21 Agent microkernel while keeping the design flat, minimal, and strictly aligned with the Three-Track Architecture (`Control Track`, `Extension Track`, `Event & Persistence Track`).

### Explicitly In Scope
1. **Fix 2 v0.1 bugs**:
   - Persist exact `CompactionEntry.firstKeptEntryId` (instead of `null`) so `SessionProjector` retains the protected recent tail across reloads.
   - Allow `null` values in `ToolResult.stateDelta` (key deletion semantics matching `husky-session`'s `StatePatchEntry`), plus add UI-only `ToolResult.details` and multimodal `ToolResult.ok(List<ContentBlock>)`.
2. **Control Track Parity (`pi-agent-core`)**:
   - `AgentRuntime.Builder`: `reasoningEffort`, `cacheRetention`, `cacheKey`, `systemPromptSupplier`, `toolTimeout`, `maxTotalTokensPerRun`, `maxRunDuration`, `toolsFrom(Object...)`, and `AgentRuntime.toBuilder()`.
   - `AgentSession`: multimodal `prompt(Message.UserMessage, ...)`, live `setModel(...)` / `setReasoningEffort(...)` (persisting `ModelChangeEntry` + emitting `AgentEvent.ModelChanged`), `compactNow()`, and single-active-run concurrency guard.
   - `AgentEvent`: add `ToolCallDelta`, `ModelChanged`, `DoomLoopDetected`, and `details` on `ToolCallFinished` (preserving backward-compatible constructors).
3. **Loop & Tool Execution Hardening (`dsh` / `Claude Code`)**:
   - `AbortSignal.createLinked(AbortSignal parent)` in `husky-ai` (returning an `AutoCloseable` controller that propagates parent cancellation without leaking listeners).
   - Per-tool execution timeout (`AgentTool.timeout()` overriding `AgentRuntime.toolTimeout()`) with linked child `AbortSignal` cancellation.
   - Malformed JSON tool arguments return an explicit `ToolResult.error(...)` so the model can self-correct instead of silently receiving `Map.of()`.
   - Stream `StreamEvent.ToolCallStart` / `ToolCallDelta` from `LlmClient` into `AgentEvent.ToolCallDelta`.
   - Enforce optional `maxTotalTokensPerRun` and `maxRunDuration` budgets cleanly.
4. **Cut-Point-Safe Context Compaction (`CompactionCutPoint` + `StructuredCompactor`)**:
   - `CompactionCutPoint` operates on `List<SessionEntry>` and guarantees cut points never split a `ToolCallBlock`/`ToolResultBlock` pair.
   - Built-in `StructuredCompactor` calls an `LlmClient` + `ModelSpec` to synthesize structured Goal/Constraints/Progress/Artifacts/Next-Steps summaries (supporting incremental merge with prior `CompactionEntry` and deterministic fallback on LLM failure).
5. **Production Reliability Interceptors**:
   - `OutputOffloadToolInterceptor`: spills oversized tool text output to disk (or bounded head+tail in memory), preserving non-text blocks (`ImageBlock`) and recording `offloadPath` + `originalChars` in `ToolResult.details`.
   - `DoomLoopGuardInterceptor`: detects consecutive repeated identical tool calls (or repeated tool errors), nudges at `nudgeThreshold` (default 3), and cleanly breaks the loop at `breakThreshold` (default 5) with `AgentEvent.DoomLoopDetected`.
6. **Declarative Java 21 Tool DX (`@Tool`, `@ToolParam`, `AnnotatedToolScanner`)**:
   - Pure JDK 21 reflection + Jackson JSON Schema generation and argument binding, with automatic injection of `ToolContext`, `Principal`, and `AbortSignal`.
7. **Minimal Multi-Agent Primitive (`SubagentTool`)**:
   - Agent-as-Tool delegation with `SessionHeader.parentSessionId` lineage, optional `inheritHistory` (`SessionStore.fork`), linked `AbortSignal` cancellation, `maxDelegationDepth` cycle guard (default 3), and progress forwarding.

### Explicitly Out of Scope (No Over-Abstraction)
- No graph/DAG workflow engine, no Spring/DI container, no MCP client, no HTTP/AG-UI servlet adapters inside `husky-core`.

---

## 2. Detailed Component Contracts

### 2.1 `husky-ai`: Linked Cancellation (`AbortSignal`)

File: `husky-ai/src/main/java/io/github/huskyruntime/ai/provider/AbortSignal.java`

- Make `AbortSignal.Controller` implement `AutoCloseable` (default `close()` detaches any parent abort listener; safe to call multiple times; never aborts the signal).
- Add factory:
  ```java
  public static Controller createLinked(AbortSignal parent)
  ```
  - Creates a new child `AbortSignal` and `Controller`.
  - If `parent != null && parent != NEVER`:
    - Registers an `onAbort` listener on `parent` that triggers `child.trigger(parent.reason())`.
    - Stores the registration `AutoCloseable` handle on the child `Controller` so `controller.close()` unregisters the listener from `parent` (preventing memory leaks on long-lived parents).
  - Aborting the child controller MUST NOT abort `parent`.

### 2.2 `ToolResult`, `AgentTool`, `AgentEvent`

1. **`ToolResult`** (`io.github.huskyruntime.core.tool.ToolResult`):
   ```java
   public record ToolResult(
           List<ContentBlock> content,
           boolean isError,
           String stateNamespace,
           Map<String, Object> stateDelta,
           Map<String, Object> details
   )
   ```
   - Keep 4-arg convenience constructor `(content, isError, stateNamespace, stateDelta)` delegating with `Map.of()` for `details`.
   - `stateDelta` and `details` MUST preserve `null` values via `Collections.unmodifiableMap(new LinkedHashMap<>(...))` (empty -> `Map.of()`).
   - Add factories:
     - `ToolResult.ok(List<ContentBlock> content)`
     - `ToolResult.okWithDetails(String text, Map<String, Object> details)`
     - `ToolResult.ok(List<ContentBlock> content, Map<String, Object> details)`
     - `ToolResult.error(String message, Map<String, Object> details)`
     - `withDetails(Map<String, Object> mergedDetails)` helper returning a copy with merged `details`.

2. **`AgentTool`** (`io.github.huskyruntime.core.tool.AgentTool`):
   - Add:
     ```java
     default Duration timeout() {
         return null;
     }
     ```
     (`null` means inherit `AgentRuntime.toolTimeout()`).

3. **`AgentEvent`** (`io.github.huskyruntime.core.event.AgentEvent`):
   - Add permitted variants:
     - `record ToolCallDelta(String sessionId, String runId, String toolCallId, String toolName, String argumentsDelta, Instant timestamp) implements AgentEvent {}`
     - `record ModelChanged(String sessionId, String runId, String providerId, String modelId, String reasoningEffort, Instant timestamp) implements AgentEvent {}`
     - `record DoomLoopDetected(String sessionId, String runId, String toolName, int consecutiveCount, String action, Instant timestamp) implements AgentEvent {}`
   - Enhance `ToolCallFinished`:
     ```java
     record ToolCallFinished(
             String sessionId,
             String runId,
             String toolCallId,
             String toolName,
             String outputPreview,
             boolean isError,
             long durationMs,
             Map<String, Object> details,
             Instant timestamp
     ) implements AgentEvent {
         public ToolCallFinished {
             details = details == null || details.isEmpty()
                     ? Map.of()
                     : Collections.unmodifiableMap(new LinkedHashMap<>(details));
         }
         // Backward-compatible 8-arg constructor
         public ToolCallFinished(String sessionId, String runId, String toolCallId, String toolName,
                                 String outputPreview, boolean isError, long durationMs, Instant timestamp) {
             this(sessionId, runId, toolCallId, toolName, outputPreview, isError, durationMs, Map.of(), timestamp);
         }
     }
     ```

### 2.3 `AgentRuntime`, `AgentSession`, `AgentLoop`

1. **`AgentRuntime`** (`io.github.huskyruntime.core.runtime.AgentRuntime`):
   - Nested record:
     ```java
     public record SessionContext(
             String sessionId,
             Principal principal,
             ModelSpec model,
             Map<String, Map<String, Object>> state
     ) {}
     ```
   - New fields + accessors + Builder methods:
     - `ReasoningEffort reasoningEffort` (default `ReasoningEffort.NONE`)
     - `CacheRetention cacheRetention` (default `CacheRetention.SHORT`)
     - `String cacheKey` (default `null`)
     - `Function<SessionContext, String> systemPromptSupplier` (default `null`; when set, called per step; falls back to static `systemPrompt`)
     - `Duration toolTimeout` (default `Duration.ofMinutes(2)`; `null` or `<= 0` disables timeout)
     - `int maxTotalTokensPerRun` (default `0` = unlimited; `< 0` throws `IllegalArgumentException`)
     - `Duration maxRunDuration` (default `null` = unlimited)
     - `Builder.toolsFrom(Object... beans)` -> scans via `AnnotatedToolScanner.scan(beans)` and registers each tool
     - `AgentRuntime.toBuilder()` -> returns a new `Builder` pre-populated with all current runtime settings (including tools and interceptors).

2. **`AgentSession`** (`io.github.huskyruntime.core.runtime.AgentSession`):
   - Per-session mutable active configuration (thread-safe via `volatile` / `AtomicReference`):
     - `activeModel`: initialized to `runtime.modelSpec()`; updated via `setModel(ModelSpec)` / `setModel(ModelSpec, LlmClient)`.
     - `activeLlmClient`: initialized to `runtime.llmClient()`; optionally updated via `setModel(ModelSpec, LlmClient)`.
     - `activeReasoningEffort`: initialized to `runtime.reasoningEffort()`; updated via `setReasoningEffort(ReasoningEffort)`.
   - Switching APIs:
     - `public void setModel(ModelSpec model)` / `public void setModel(ModelSpec model, LlmClient client)`
     - `public void setReasoningEffort(ReasoningEffort effort)`
     - Both persist a `SessionEntry.ModelChangeEntry(UUID, currentLeafId, Instant.now(), model.provider(), model.id(), effort.name())` to `SessionStore` and notify `subscribers` with `AgentEvent.ModelChanged(sessionId, null, model.provider(), model.id(), effort.name(), Instant.now())`.
     - Accessors: `public ModelSpec activeModel()`, `public ReasoningEffort activeReasoningEffort()`.
   - Multimodal prompt overloads:
     - `public RunResult prompt(Message.UserMessage userMessage)`
     - `public RunResult prompt(Message.UserMessage userMessage, Consumer<AgentEvent> perRunListener)`
     - Existing `prompt(String)` and `prompt(String, Consumer)` delegate to `Message.UserMessage.of(userPrompt)`.
   - Manual compaction:
     - `public boolean compactNow()`: acquires the session active-run guard, runs `ContextPipeline.prepareBranch(branch, activeModel(), true)`, persists `CompactionEntry` with exact `firstKeptEntryId` if compacted, broadcasts `AgentEvent.CompactionApplied`, and returns `true` if compacted (`false` otherwise).
   - Single-active-run guard:
     - `private final AtomicBoolean running = new AtomicBoolean(false);`
     - If `!running.compareAndSet(false, true)`, throw `IllegalStateException("Session '" + sessionId + "' already has an active run; use steer() or followUp()")`. Always reset in `finally`.
   - Package-private delegation entry point:
     - `RunResult promptWithParentSignal(Message.UserMessage userMessage, AbortSignal parentSignal, Map<String, Object> inheritedAttributes, Consumer<AgentEvent> perRunListener)` — links `activeAbort` to `parentSignal` via `AbortSignal.createLinked(parentSignal)` and closes the link in `finally`.

3. **`AgentLoop`** (`io.github.huskyruntime.core.runtime.AgentLoop`):
   - Uses `session.activeModel()`, `session.activeLlmClient()`, `session.activeReasoningEffort()`.
   - Builds `ChatRequest` with:
     - `systemPrompt`: resolved from `runtime.systemPromptSupplier()` if present (passing `new SessionContext(sessionId, principal, model, projection.state())`), else `runtime.systemPrompt()`.
     - `reasoningEffort(session.activeReasoningEffort())`
     - `cacheRetention(runtime.cacheRetention())`
     - `cacheKey(runtime.cacheKey())`
   - Forwards `StreamEvent.ToolCallStart` and `StreamEvent.ToolCallDelta` to `AgentEvent.ToolCallDelta` (tracking `callId -> toolName` during the stream).
   - Enforces `maxTotalTokensPerRun` (comparing `totalUsage.totalTokens() >= maxTotalTokensPerRun`) and `maxRunDuration` (`Duration.between(runStartedAt, Instant.now()) >= maxRunDuration`) before each model step; stops cleanly with `StopReason.MAX_TOKENS`.
   - Strict JSON argument parsing:
     - Rejects malformed JSON or non-object JSON (e.g. JSON array/primitive) by returning `ToolResult.error("Invalid JSON arguments for tool '" + toolName + "': ...")` directly without executing the tool.
   - Tool timeout & linked cancellation:
     - Resolves `Duration effectiveTimeout = tool.timeout() != null ? tool.timeout() : runtime.toolTimeout()`.
     - Creates `try (AbortSignal.Controller toolAbort = AbortSignal.createLinked(signal))`.
     - If `effectiveTimeout != null && !effectiveTimeout.isZero() && !effectiveTimeout.isNegative()`, executes the tool on a virtual thread (`Executors.newVirtualThreadPerTaskExecutor()`) and awaits with `future.get(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS)`.
     - On `TimeoutException`: calls `toolAbort.abort("Tool '" + toolName + "' timed out after " + effectiveTimeout)`, cancels the future (`cancel(true)`), and returns `ToolResult.error("Tool '" + toolName + "' timed out after " + effectiveTimeout)`.
     - If parent `signal.isAborted()`, rethrows `AbortSignal.AbortedException`.
   - `ToolContext.attributes()`: includes `"projectedState"` (current projected state map) merged with any `inheritedAttributes` (e.g., `"delegationDepth"`).
   - Emits `ToolCallFinished` including `result.details()`.
   - Uses `ContextPipeline.prepareBranch(branch, model, forceCompact)` and persists `prepared.firstKeptEntryId()` in `CompactionEntry`!

### 2.4 `CompactionCutPoint`, `ContextPipeline`, `StructuredCompactor`

1. **`CompactionCutPoint`** (`io.github.huskyruntime.core.context.CompactionCutPoint`):
   - Public `final` utility class with:
     ```java
     public record CutResult(
             List<SessionEntry> entriesToCompact,
             List<SessionEntry> keptEntries,
             String firstKeptEntryId,
             String previousSummary
     ) {}

     public static Optional<CutResult> findCutPoint(List<SessionEntry> activeBranch,
                                                    int keepRecentTokens,
                                                    int protectedTailMessages)
     ```
   - Algorithm:
     1. Locate the latest `CompactionEntry` in `activeBranch` (if any); capture its `summary` as `previousSummary` and slice the active window starting at its `firstKeptEntryId` (or right after the `CompactionEntry` if `firstKeptEntryId == null`).
     2. Collect message-bearing entries (`MessageEntry` and model-visible `CustomEntry`) in the active window. If count `<= protectedTailMessages`, return `Optional.empty()` (nothing safe to compact).
     3. Walk backward from the end accumulating estimated tokens and message count until BOTH `keptMessages >= protectedTailMessages` AND `keptTokens >= keepRecentTokens` (or we run out of earlier entries).
     4. **Tool-pair safety invariant**: if the candidate cut index lands on a `MessageEntry` whose `message()` is a `Message.ToolMessage`, walk backward to include the immediately preceding `AssistantMessage` (with matching tool calls) in `keptEntries` so a `ToolCall`/`ToolResult` pair is NEVER split! If walking backward reaches index 0 (leaving `entriesToCompact` empty), return `Optional.empty()`.
     5. Return `CutResult` with non-empty `entriesToCompact`, non-empty `keptEntries`, and `firstKeptEntryId = keptEntries.get(0).id()`.

2. **`ContextPipeline`** (`io.github.huskyruntime.core.context.ContextPipeline`):
   - Add `keepRecentTokens` (default `8_000`) and Builder (`ContextPipeline.builder()...build()`) while keeping existing 4-arg constructor and `defaults()` backward-compatible.
   - Add `PreparedContext` field `String firstKeptEntryId` (with backward-compatible 5-arg constructor passing `null`).
   - Add `public PreparedContext prepareBranch(List<SessionEntry> activeBranch, ModelSpec modelSpec, boolean forceCompact)`:
     - Projects active branch via `SessionProjector.project(activeBranch)`.
     - Runs L1 (`ToolPairSanitizer.sanitize`) + L2 (`microPruneOldToolResults`).
     - Checks `forceCompact || estimatedTokens >= threshold`.
     - If triggered and `compactor != null`:
       - Calls `CompactionCutPoint.findCutPoint(activeBranch, keepRecentTokens, protectedTailMessages)`.
       - If a safe cut point exists, invokes `compactor.compact(toCompactMessages, modelSpec, estimatedTokens)` (or `CompactionInput` overload / `StructuredCompactor` passing `previousSummary`), builds compacted message list `[compactionSummaryUserMessage, ...keptMessages]`, sanitizes with `ToolPairSanitizer`, and returns `PreparedContext(finalMessages, true, summary, firstKeptEntryId, beforeCount, finalMessages.size())`.
       - If no safe cut point exists on `activeBranch`, falls back to `prepare(projected.messages(), modelSpec, forceCompact)` cleanly (preserving backward compatibility with custom lambda compactors in existing tests!).

3. **`StructuredCompactor`** (`io.github.huskyruntime.core.context.StructuredCompactor`):
   - `public final class StructuredCompactor implements ContextPipeline.Compactor`
   - Uses `LlmClient` + `ModelSpec` (optional `customInstructions`, `maxSummaryTokens` default 1500).
   - Formats the messages to compact as a concise transcript (truncating huge individual tool outputs inside the transcript so the compaction prompt itself never overflows!).
   - Prompts the LLM to produce (or incrementally update from `previousSummary`) a structured Markdown summary with sections: `## Goal`, `## Constraints & Preferences`, `## Progress`, `## Key Findings & Artifacts`, `## Next Steps`.
   - On any non-abort exception from the compaction LLM call, degrades gracefully to a deterministic fallback summary listing the key user requests and latest assistant context so compaction never crashes the session.

### 2.5 Built-in Production Interceptors

1. **`OutputOffloadToolInterceptor`** (`io.github.huskyruntime.core.interceptor.OutputOffloadToolInterceptor`):
   - `public final class OutputOffloadToolInterceptor implements ToolInterceptor`
   - Configurable via `builder()`:
     - `maxInlineChars` (default `32_768`, minimum `256`)
     - `offloadDir` (`Path`, optional; `null` = in-memory head+tail truncation without disk spill)
     - `headRatio` (default `0.60`), `tailRatio` (default `0.20`)
   - Static convenience factories: `inMemory(int maxInlineChars)`, `spillingTo(Path offloadDir, int maxInlineChars)`.
   - Behavior:
     - Calls `ToolResult result = next.proceed(invocation)`.
     - Computes total text chars across all `ContentBlock.TextBlock` items. If `<= maxInlineChars`, returns `result` unchanged.
     - Otherwise:
       - If `offloadDir != null`, sanitizes `sessionId` and `toolCallId` (reusing safe filename rules, preventing path traversal), writes full text atomically to `<offloadDir>/<safeSessionId>/<safeToolCallId>.txt`.
       - Builds truncated text: head slice + `\n\n... [output truncated from <N> chars` + (if spilled: `; full output saved to <path>`) + `] ...\n\n` + tail slice.
       - Replaces text blocks with a single truncated `TextBlock` while preserving any non-text blocks (e.g., `ImageBlock`) untouched!
       - Merges `truncated=true`, `originalChars=N`, and `offloadPath=<path>` (when spilled) into `result.details()`.

2. **`DoomLoopGuardInterceptor`** (`io.github.huskyruntime.core.interceptor.DoomLoopGuardInterceptor`):
   - `public final class DoomLoopGuardInterceptor implements StepInterceptor`
   - Configurable via `builder()`:
     - `nudgeThreshold` (default `3`, must be `>= 2`)
     - `breakThreshold` (default `5`, must be `> nudgeThreshold`)
     - `onDetected(Consumer<AgentEvent.DoomLoopDetected>)` (optional callback)
   - Behavior:
     - Inspects the trailing tool-call steps in `context.request().messages()` (stateless across requests — inspects actual history in `context.request().messages()`, so zero memory leaks across runs and 100% deterministic even across restarts!).
     - Extracts the canonical fingerprint for each trailing assistant tool-call turn: sorted list of `toolName + ":" + canonicalJson(argumentsJson)`.
     - Counts how many consecutive trailing tool-call assistant messages share the EXACT same fingerprint.
     - If `consecutiveCount >= breakThreshold`:
       - Fires `onDetected` (`action = "BREAK"`).
       - Returns a synthetic `ChatResponse` with `StopReason.END_TURN` explaining that execution was halted due to repeated identical calls to `<toolName>` (`consecutiveCount` times) without making progress.
     - Else if `consecutiveCount >= nudgeThreshold`:
       - Fires `onDetected` (`action = "NUDGE"`).
       - Appends a corrective `Message.UserMessage` to `context.request()` instructing the model to try a different approach or explain the blocker to the user, then calls `next.proceed(updatedContext)`.

### 2.6 Declarative `@Tool` / `@ToolParam` + `AnnotatedToolScanner`

Package: `io.github.huskyruntime.core.tool`

1. **`@Tool`** (`@Retention(RUNTIME)`, `@Target(METHOD)`):
   - `String name() default "";` (empty -> camelCase to snake_case, e.g., `lookupOrder` -> `lookup_order`)
   - `String description();`
   - `ToolExecutionMode mode() default ToolExecutionMode.SEQUENTIAL;`
   - `long timeoutSeconds() default -1;` (`<= 0` -> inherit runtime timeout)
2. **`@ToolParam`** (`@Retention(RUNTIME)`, `@Target(PARAMETER)`):
   - `String name() default "";` (empty -> reflection `Parameter.getName()` when compiled with `-parameters`)
   - `String description() default "";`
   - `boolean required() default true;`
3. **`AnnotatedToolScanner`** (`public final class AnnotatedToolScanner`):
   - `public static List<AgentTool> scan(Object... beans)`
   - Scans public methods annotated with `@Tool` on each bean (deterministic order sorted by tool name; rejects duplicate tool names within a scan).
   - Context parameter auto-injection (omitted from JSON Schema): `ToolContext`, `Principal`, `AbortSignal`.
   - Pure JDK 21 + Jackson JSON Schema generation:
     - `String` / `CharSequence` -> `{"type":"string"}`
     - `int`/`Integer`/`long`/`Long`/`short`/`Short`/`byte`/`Byte`/`BigInteger` -> `{"type":"integer"}`
     - `double`/`Double`/`float`/`Float`/`BigDecimal` -> `{"type":"number"}`
     - `boolean`/`Boolean` -> `{"type":"boolean"}`
     - `Enum<?>` -> `{"type":"string","enum":[...]}`
     - `List<T>` / `Set<T>` / `Collection<T>` / `T[]` -> `{"type":"array","items":...}`
     - `Map<String, V>` -> `{"type":"object","additionalProperties":...}`
     - `Optional<T>` -> unwraps `T` and forces `required = false`
     - Java `record` / POJO -> `{"type":"object","properties":{...},"required":[...]}` (cycle-safe via `Set<Type> visiting`)
   - Argument binding:
     - Validates required parameters are present (returning `ToolResult.error("Missing required argument: <name>")` if absent).
     - Converts arguments via shared Jackson `ObjectMapper` (`convertValue` with `TypeFactory.constructType(param.getParameterizedType())`).
     - Unwraps `InvocationTargetException`: rethrows `AbortSignal.AbortedException`; converts other exceptions to `ToolResult.error(...)`.
   - Return value conversion:
     - `ToolResult` -> passthrough
     - `String` -> `ToolResult.ok(str)`
     - `null` / `void` -> `ToolResult.ok("OK")`
     - Other objects -> `ToolResult.ok(MAPPER.writeValueAsString(value))`

### 2.7 Minimal Multi-Agent Delegation (`SubagentTool`)

Package: `io.github.huskyruntime.core.subagent`

- **`SubagentTool`** (`public final class SubagentTool implements AgentTool`):
  - `public static final String ATTR_DELEGATION_DEPTH = "delegationDepth";`
  - `public static Builder builder(String name, String description, AgentRuntime childRuntime)`:
    - `.inheritHistory(boolean)` (default `false`)
    - `.maxDelegationDepth(int)` (default `3`, must be `>= 1`)
    - `.timeout(Duration)` (default `null`, inherits runtime timeout)
  - `executionMode()` returns `ToolExecutionMode.PARALLEL_SAFE` (multiple subagents can run concurrently on virtual threads!).
  - Input schema: `{"type":"object","properties":{"task":{"type":"string","description":"Clear, self-contained task description for the subagent."}},"required":["task"]}`.
  - Execution:
    1. Read `depth` from `context.attributes().get(ATTR_DELEGATION_DEPTH)` (default `0`). If `depth >= maxDelegationDepth`, return `ToolResult.error("Maximum subagent delegation depth (" + maxDelegationDepth + ") exceeded")`.
    2. Extract `task` string; if blank, return `ToolResult.error("Missing required argument: task")`.
    3. Create child session ID (`context.sessionId() + "-sub-" + UUID.randomUUID().toString().substring(0, 8)`).
    4. Persist lineage on `childRuntime.sessionStore()`:
       - If `inheritHistory` and parent session exists in `childRuntime.sessionStore()`: call `fork(context.sessionId(), null, childHeader)` (inheriting parent's active branch!).
       - Otherwise: call `create(SessionHeader.builder(childSessionId).principalId(context.principal().id()).parentSessionId(context.sessionId()).build())`.
    5. Open child `AgentSession` on `childRuntime` with `context.principal()` and invoke `promptWithParentSignal(Message.UserMessage.of(task), context.abortSignal(), Map.of(ATTR_DELEGATION_DEPTH, depth + 1), childEvent -> ...)` forwarding concise `ToolCallStarted` / `TurnFinished` updates via `context.emitProgress(...)`.
    6. Return `ToolResult` with child's `finalText()` and `details` containing `childSessionId`, `stepsExecuted`, `turnsExecuted`, `stopReason`, `inputTokens`, `outputTokens`. If child ended with `StopReason.ABORTED`, rethrow `AbortSignal.AbortedException`; if `ERROR`, return `ToolResult.error(...)`.

---

## 3. Verification & Acceptance Criteria

1. **Unit Tests (`husky-ai` & `husky-core`)**:
   - `AbortSignalTest` (in `husky-ai`): linked child cancels on parent abort, child abort does not cancel parent, `close()` detaches listener.
   - `AnnotatedToolScannerTest`: primitives, enums, lists, maps, nested `record`s, `Optional<T>`, `ToolContext`/`Principal`/`AbortSignal` injection, missing required arg error, exception handling, `camelCase -> snake_case`, `AgentRuntime.Builder.toolsFrom(...)`.
   - `CompactionTest`: `CompactionCutPoint` never splits a `ToolCall`/`ToolResult` pair, `StructuredCompactor` incremental summary + fallback on LLM failure, `AgentLoop` persists exact `firstKeptEntryId` so `SessionProjector` keeps recent tail after reload, `AgentSession.compactNow()`.
   - `ReliabilityInterceptorsTest`: `OutputOffloadToolInterceptor` disk spill + head/tail preview + `ImageBlock` preservation + `details`, `DoomLoopGuardInterceptor` nudge at 3 + hard break at 5 + `DoomLoopDetected` event.
   - `SubagentToolTest`: fresh & `inheritHistory=true` fork lineage, concurrent parallel subagents on virtual threads, linked `AbortSignal` parent-to-child cancellation, `maxDelegationDepth` rejection, progress forwarding.
   - `AgentRuntimeCoreTest` expansions: multimodal `prompt(UserMessage)`, live `setModel`/`setReasoningEffort` + `ModelChangeEntry` + `ModelChanged`, malformed JSON tool args self-correction, tool timeout + linked abort, single-active-run guard, `ToolCallDelta` streaming, `ToolResult.stateDelta` with `null` key deletion, `maxTotalTokensPerRun` budget guard, `AgentRuntime.toBuilder()`.
   - `ArchitectureGuardrailTest`: stays 100% green across all modules.
2. **Documentation**:
   - Update `husky-core/AGENTS.md` and `husky-core/README.md`.
3. **Full Maven Build**:
   - `JAVA_HOME="$HOME/.jdks/temurin-21" PATH="$HOME/.jdks/temurin-21/bin:$PATH" ./mvnw -B -ntp test` passes 100% across all 6 reactor modules with 0 failures and 0 errors.
