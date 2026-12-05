# RFC-016: Opt-in Streaming Eager Tool Execution, Fine-Grained Timing & Cancel Telemetry, and `NO_PROGRESS`

- **Status**: Implemented
- **Target Modules**: `openhusky-ai`, `openhusky-core`, `openhusky-otel`
- **Compatibility**: Java 17+ (`--release 17`, native Virtual Threads on JDK 21+ via `HuskyExecutors`), 100% source-compatible with existing public constructors/APIs, zero new dependencies.

---

## 1. Motivation

1. **Streaming Latency Overlap**: Anthropic (`content_block_stop`), OpenAI Responses (`response.output_item.done`), and Gemini emit complete tool calls mid-stream, and OpenAI Chat Completions signals completion of tool call `i` as soon as tool call `i+1` begins. Previously, `AgentLoop` waited until the entire LLM response stream ended before dispatching any tool calls, adding avoidable tail latency when multiple read-only tools or trailing commentary are streamed.
2. **Fine-Grained Observability**: Coarse step/tool/run durations hide where latency actually goes — prefill/TTFT vs. token generation, human approval wait vs. actual tool execution, and cancel acceptance vs. output stoppage vs. cleanup.
3. **Explicit No-Progress Classification**: When `DoomLoopGuardInterceptor` halts a repeating loop (`action = "BREAK"`), reporting `RunTerminationReason.COMPLETED` blurred normal completions with loop-guard halts in metrics and alerting.

---

## 2. Design Overview

### 2.1 `openhusky-ai`: Mid-Stream `ToolCallEnd` & `AbortSignal.abortedAt()`

- **`OpenAiChatCompletionsProvider`**:
  - Tracks `activeToolIndex` and per-accumulator `ended` flag in `StreamAccumulator`.
  - Immediately emits `StreamEvent.ToolCallEnd(prev.index, prev.toBlock())` when a delta for a different tool call `index` arrives mid-stream.
  - On non-blank `finish_reason` or at stream completion (before `UsageDelta` / `Done`), emits `StreamEvent.ToolCallEnd` for any remaining un-ended tool calls in ascending `index` order without duplicates.
- **`AbortSignal`**:
  - Records the exact `Instant` on first transition to aborted via `abortedAt.compareAndSet(null, Instant.now())` before publishing `aborted = true` and invoking listeners.
  - Exposes `public Optional<Instant> abortedAt()` (`Optional.empty()` until aborted; always empty on `AbortSignal.none()`).

### 2.2 `openhusky-core`: Opt-in Streaming Eager Tool Execution

- **Configuration (default `false`)**:
  - `AgentRuntime.Builder#eagerToolExecution(boolean)` / `AgentRuntime#eagerToolExecution()`
  - `RunOptions.Builder#eagerToolExecution(Boolean)` / `RunOptions#eagerToolExecution()`
  - Resolved per run in `EffectiveRunConfig` (`RunOptions` override takes precedence over `AgentRuntime` default).
- **Eligibility & Dispatch (`EagerToolDispatcher`)**:
  - Instantiated per model step only when `runConfig.eagerToolExecution()` is `true` and `!forceNoTools`, using the read-only `SessionProjection.state()` snapshot computed once before the step.
  - On `StreamEvent.ToolCallEnd`, a tool call is dispatched onto `runtime.toolExecutor()` **only if ALL hold**:
    1. `id` and `name` are non-blank and `id` has not already been dispatched in this step;
    2. Tool is registered in `runtime.tools()` AND `tool.executionMode() == ToolExecutionMode.PARALLEL_SAFE`;
    3. Current effective `PermissionPolicy.evaluate(tool) == PermissionPolicy.Decision.ALLOW` (`SEQUENTIAL`, `REQUIRE_APPROVAL`, and `DENY` are **never** eagerly dispatched);
    4. `ToolInvocationRunner.parseArgsStrict(argumentsJson)` succeeds;
    5. Run `AbortSignal` is not aborted and no steering command is pending (checked non-destructively via `AgentLoop`'s steering buffer).
  - Each eager task runs under an isolated child `AbortSignal.Controller` linked to the run's `AbortSignal`, enforces per-tool/runtime timeout from dispatch time, captures accurate worker `executionMs`, sets `ToolContext.ATTR_EAGER = true` and `ToolContext.ATTR_APPROVAL_WAIT_MS = 0L`, and buffers any `ToolCallProgress` emissions.
- **Safety Invariants**:
  - **Zero pre-`StepFinished` side effects**: Eager workers never emit `ToolCallStarted`, `ToolCallProgress`, `ToolCallFinished`, or `StateDelta`, and never write to `SessionStore`.
  - **Failure / Abort / Retry isolation**: If the LLM step throws, aborts, ends with `StopReason.ERROR`, retries via `RetryInterceptor` / `StepInterceptor` / emergency `ContextOverflowException` compaction, or produces empty `toolCalls`, `EagerToolDispatcher#resetForRetry()` / `#cancelAndDiscard()` cancels all child controllers & futures with zero emitted tool events and zero persisted entries.
  - **Post-`StepFinished` Reconciliation (`ToolBatchExecutor`)**:
    - If steering arrived before tool execution, cancels eager tasks and skips the entire batch identically to normal steering.
    - Matches eager tasks against finalized `state.lastAssistant.toolCalls()` by `(id, name, argumentsJson)` and verifies current policy is still `ALLOW`; cancels any unmatched or policy-changed tasks.
    - For matched eager tasks, emits `ToolCallStarted`, replays buffered `ToolCallProgress` events (and attaches live progress streaming), awaits completion (respecting timeout and `AbortSignal`), commits results and `stateDelta` through `BatchResultLedger` in original `toolCalls` order, and emits `ToolCallFinished` with `eagerlyExecuted = true`.
    - Seamlessly mixes matched eager tasks with remaining non-eager `PARALLEL_SAFE`, `SEQUENTIAL`, and `REQUIRE_APPROVAL` tools in the same batch while preserving exact `ToolMessage` result ordering.

### 2.3 `openhusky-core`: Fine-Grained Timing, 3-Stage Cancel Telemetry & `NO_PROGRESS`

- **`AgentEvent.StepFinished`**:
  - Adds `long ttftMs`, `long generationMs`, `long totalMs` (clamped `>= 0`).
  - `firstTokenNanos` is captured on the first `TextDelta`, `ThinkingDelta`, `ToolCallStart`, `ToolCallDelta`, or `ToolCallEnd` event (reset on retry). When no token event arrives, `ttftMs = totalMs` and `generationMs = 0`; otherwise `generationMs = Math.max(0L, totalMs - ttftMs)`.
  - Preserves existing 5-arg constructor delegating `0L, 0L, 0L`.
- **`AgentEvent.ToolCallFinished`**:
  - Adds `long approvalWaitMs`, `long executionMs`, `boolean eagerlyExecuted` (clamped `>= 0`).
  - `BLOCKING` approvals measure `approvalWaitMs` around `ApprovalDecision.Handler.requestApproval(...)`; `SUSPEND` resumes compute `approvalWaitMs` from `PendingApprovalEntry.timestamp()` to resume time; `executionMs` measures actual tool invocation excluding approval wait.
  - Preserves existing 8-arg and 9-arg constructors.
- **`CancelTiming`**:
  - `public record CancelTiming(Instant cancelAcceptedAt, Instant outputStoppedAt, Instant cleanupCompletedAt)` with `stopLatencyMs()` and `cleanupLatencyMs()`.
  - Added as a nullable field on `AgentEvent.RunFinished` and `RunResult` (with `cancelTimingOptional()`), keeping all existing constructors as backward-compatible overloads passing `null`.
  - Populated whenever a run terminates with `RunTerminationReason.ABORTED`, guaranteeing monotonic ordering `cancelAcceptedAt <= outputStoppedAt <= cleanupCompletedAt`.
- **`RunTerminationReason.NO_PROGRESS`**:
  - Added to `RunTerminationReason`.
  - When `DoomLoopGuardInterceptor` (or any `StepInterceptor`) halts a step by emitting `AgentEvent.DoomLoopDetected` with `action = "BREAK"`, `AgentLoop` sets `terminationReason = RunTerminationReason.NO_PROGRESS` without altering `ChatResponse` or `StepInterceptor` SPI.

### 2.4 `openhusky-otel`: Span Attributes & Events

| Span | Attribute / Event | Type | Semantics |
| :--- | :--- | :--- | :--- |
| `chat` (`OtelLlmInterceptor` & `OtelRunState`) | `openhusky.llm.ttft_ms` | `long` | Time to first stream token (or `total_ms` if non-streaming) |
| `chat` (`OtelLlmInterceptor` & `OtelRunState`) | `openhusky.llm.generation_ms` | `long` | Generation time after first token (`total_ms - ttft_ms`) |
| `chat` (`OtelLlmInterceptor` & `OtelRunState`) | `openhusky.llm.total_ms` | `long` | Total LLM step/call duration |
| `chat` (`OtelLlmInterceptor` & `OtelRunState`) | Event `gen_ai.client.first_token` | Span Event | Emitted on first stream token when `recordLifecycleSpanEvents` is enabled |
| `execute_tool` (`OtelRunState`) | `openhusky.tool.approval_wait_ms` | `long` | Approval wait duration before execution (`0` if none) |
| `execute_tool` (`OtelRunState`) | `openhusky.tool.execution_ms` | `long` | Actual tool execution duration excluding approval wait |
| `execute_tool` (`OtelRunState`) | `openhusky.tool.eager` | `boolean` | `true` if dispatched eagerly during LLM streaming |
| `invoke_agent` (`OtelRunState`) | `openhusky.run.duration_ms` | `long` | End-to-end run duration in milliseconds |
| `invoke_agent` (`OtelRunState`) | `openhusky.run.termination_reason` | `string` | Includes `"NO_PROGRESS"` on doom-loop BREAK |
| `invoke_agent` (`OtelRunState`, on abort) | `openhusky.cancel.stop_latency_ms` | `long` | `CancelTiming.stopLatencyMs()` |
| `invoke_agent` (`OtelRunState`, on abort) | `openhusky.cancel.cleanup_latency_ms` | `long` | `CancelTiming.cleanupLatencyMs()` |
| `invoke_agent` (`OtelRunState`, on abort) | Events `openhusky.cancel_accepted`, `openhusky.output_stopped`, `openhusky.cleanup_completed` | Span Events | Timestamped 3-stage cancellation milestones (when `recordLifecycleSpanEvents` is enabled) |

---

## 3. Backward Compatibility & Architecture Invariants

- All existing public constructors of `AgentEvent.StepFinished`, `AgentEvent.ToolCallFinished`, `AgentEvent.RunFinished`, and `RunResult` remain intact via delegating overloads.
- `eagerToolExecution` defaults to `false` everywhere, so existing applications observe identical execution semantics unless explicitly opted in.
- Zero third-party dependencies added; all ArchUnit architecture guardrails remain strictly satisfied across all 18 reactor modules.
