# RFC-022: Content Safety Guardrails (Sync / Parallel Tripwire / Real-Time Streaming) & Cross-Run Tenant Quotas

- **Status**: Implemented (Accepted on `0.6.1-SNAPSHOT`)
- **Target Version**: `0.7.0` (developing on `0.6.1-SNAPSHOT`, Wave 1 / P0)
- **Affected Modules**:
  - `core/openhusky-core` (`StepInterceptor`, `RunTerminationReason`, `AgentEvent`, `ToolContext`, `AgentRuntime`, `RunOptions`, `EffectiveRunConfig`, `AgentSession`, `AgentLoop`, `ModelStepExecutor`, `EagerToolDispatcher`, `SubagentTool`, `BackgroundSubagentManager`, new packages `dev.openhusky.core.guardrail.*` & `dev.openhusky.core.quota.*`)
  - `protocols/openhusky-agui` (`AgUiEventMapper`, `AgUiHttpProtocol`, `AgUiJdkHttpSupport`, `AgUiJdkHttpHandler`)
  - `protocols/openhusky-a2a` (`A2aTaskRunner`)
  - `protocols/openhusky-otel` (`OtelRunState`)
  - `extensions/openhusky-eval` (`TrajectoryRecorder`)
  - `integrations/openhusky-spring-boot-starter` (`OpenHuskyAutoConfiguration`, `OpenHuskyAgUiMvcController`, `SpringMvcSseBridge`)
  - `openhusky-harness` (`HarnessSessionEventRecorder`)
- **Hard Invariants (Enforced by ArchUnit)**:
  - **Zero new Maven dependencies / zero frameworks**: No Spring, Project Reactor, Netty, JDBC, Servlet API, third-party moderation SDKs, or `TransmittableThreadLocal` in any core, protocol, or eval module.
  - **JDK 17 compilation baseline + automatic JDK 21+ Virtual Threads**: All concurrency MUST route through `HuskyExecutors` + `ReentrantLock` (never `synchronized` across blocking I/O or callbacks; never direct JDK 18–21+ APIs such as `Thread.ofVirtual()`, `List.getFirst()`, or `switch` type-pattern matching).
  - **100% Backward Compatibility**: All existing public constructors (including 5-arg `StepInterceptor.Context` and 2-arg `AgUiHttpProtocol.HttpError`), wire schemas, and offline test suites MUST continue to compile and pass without modification.
  - **Zero BYOK Bypass & Additive-Only Tightening**: Guardrails and tenant quotas MUST execute inside `openhusky-core` (`AgentRuntime`), never inside `LlmClient` alone; `RunOptions` may ONLY append stricter guardrails and can NEVER skip, remove, or weaken `AgentRuntime`-level safety controls or `QuotaPolicy`.

---

## 1. Motivation & Problem Statement

Enterprise ToB multi-tenant platforms and high-concurrency ToC products deploying OpenHusky in production face three hard compliance and governance blockers that cannot be solved cleanly by `StepInterceptor` or `LlmInterceptor` alone:

1. **No Non-Bypassable Content Safety Layer Across All Entry Points**:
   - Mounting safety checks in `core/openhusky-ai` (`LlmInterceptor`) is **architecturally unsound** for two reasons:
     1. **BYOK Bypass**: `RunOptions.llmClient(customClient)` lets callers replace `LlmClient` per request — any guardrail attached to the runtime's default `LlmClient` is silently bypassed.
     2. **Missing Runtime Context**: `openhusky-ai` has no `Principal`, `sessionId`, `SessionStore`, `Command.Steer`/`FollowUp`/`Inject`, or `EagerToolDispatcher`, making PII-redacted persistence, input-source differentiation, and side-effect gating impossible.
   - Mounting safety checks only in `protocols/openhusky-agui` (`AgUiInputTransformer`) leaves `AgentSession.prompt()`, `promptStructured()`, `steer()`, `followUp()`, `inject()`, `SubagentTool`, `ScheduleDispatcher`, and `openhusky-a2a` completely unprotected.
   - **Architectural Law**: Guardrails and tenant quotas MUST live in **`core/openhusky-core` (anchored on `AgentRuntime`)** so every single execution path (`prompt`, `promptStructured`, `resumeApproval`, `steer`, `followUp`, `inject`, `SubagentTool` sync & async, `ScheduleDispatcher` / `deliverInject`, AG-UI, and A2A) passes through one unified, non-bypassable governance plane.
2. **Latency vs. Zero-Leak Tradeoffs on Input & Streaming Output Safety**:
   - **Input Guardrails** need two distinct execution modes:
     - **`BLOCKING`**: Deterministic regex/AC-automaton PII redaction or fast policy checks that MUST complete *before* `UserMessage` is persisted to `SessionStore` (preventing raw PII or prompt-injection payloads from entering the database or `TurnStarted` telemetry).
     - **`PARALLEL_TRIPWIRE`**: Slower LLM/API-based safety classifiers (100–500 ms) that should run *concurrently* with the primary model call so safe requests pay near-zero TTFT overhead — yet MUST prevent premature persistence (Staged Commit), prevent speculative tool side effects (`EagerToolDispatcher` gate), and optionally prevent unverified first-token leakage (`bufferOutputUntilParallelGuardrailsPass`).
   - **Streaming Output Guardrails** must inspect SSE chunks *in real time* across both `TEXT` and `THINKING` channels, defeat cross-chunk split-word evasion (e.g., `"138"` + `"1234"` + `"5678"` or split sensitive words), immediately cancel upstream HTTP SSE + discard `EagerToolDispatcher` tasks on violation, and **reconstruct `ChatResponse` identically to the sanitized stream** so that **SSE Frontend Output == `SessionStore` Persisted History == Next Turn Context** (eliminating "redacted on UI, plaintext in DB" split-brain).
3. **No Cross-Run / Cross-Pod Tenant Quota & Rate-Limit Governance**:
   - `AgentRuntime.maxTotalTokensPerRun` and `maxRunDuration` only cap a *single* run.
   - Multi-tenant SaaS platforms require a cross-run, tenant-scoped `QuotaPolicy` SPI enforcing concurrent run limits, RPM, TPM, and daily USD spend across main runs, `SubagentTool` child runs, and autonomous `ScheduleDispatcher` / `deliverInject` wakeups — mapping pre-run rejections cleanly to **HTTP `429 Too Many Requests` + `Retry-After`** in AG-UI and cooperative abortable throttling / clean termination mid-run.

### Architectural Four-Quadrant Boundary (from `docs/roadmap.md`)

- **Built into `core/openhusky-core` (0 new Maven dependencies)**:
  - SPIs: `InputGuardrail`, `OutputStreamGuardrail`, `QuotaPolicy`, `QuotaExceededException`;
  - Pure-JDK built-in implementations: `RegexPiiGuardrail`, `KeywordBlocklistGuardrail` (Aho-Corasick), `SlidingWindowBatchOutputGuardrail`, `InMemoryTenantQuotaPolicy`.
- **Protocol / Observability / Starter Synchronization (0 new Maven dependencies)**:
  - `openhusky-agui` (SSE custom events + HTTP 429 & `Retry-After`), `openhusky-a2a`, `openhusky-otel`, `openhusky-eval`, `openhusky-harness`, `openhusky-spring-boot-starter` (bean auto-collection + Spring MVC HTTP 429 & `Retry-After`).
- **Left to caller via SPI (~10 LOC via `SlidingWindowBatchOutputGuardrail` / `InputGuardrail` / `QuotaPolicy`)**:
  - Commercial content moderation APIs (Alibaba Cloud Green / 阿里云绿网, OpenAI Moderation, Google Cloud Model Armor, Azure AI Content Safety);
  - Distributed Redis/DB-backed `QuotaPolicy` implementations.
- **Explicitly Out of Scope**:
  - Bundling vendor moderation HTTP SDKs; adding YAML property explosion in `OpenHuskyProperties`; weakening `AgentRuntime` guardrails from `RunOptions`.

---

## 2. High-Level Architecture Overview

```text
  All Entry Points (Non-Bypassable, BYOK-Proof)
  ├─ AgentSession.prompt / promptStructured / resumeApproval
  ├─ ControlPlane: steer / followUp / inject
  ├─ SubagentTool / BackgroundSubagentManager (isSubagent=true, parentRunId)
  ├─ ScheduleDispatcher / AgentRuntime.deliverInject (idle wakeup)
  └─ AG-UI (/run, /approve) & A2A (message/send, message/stream)
                              │
                              ▼
  ┌──────────────────────────────────────────────────────────────────────────────┐
  │ 1. Run Quota Admission (AgentLoop.executeRunEnvelope — BEFORE RunStarted!)   │
  │    quotaPolicy.acquireRun(RunQuotaRequest) -> QuotaLease                     │
  │      └─ throws QuotaExceededException ──► AG-UI HTTP 429 + Retry-After       │
  │                                           ScheduleDispatcher: transient retry│
  └───────────────────────────┬──────────────────────────────────────────────────┘
                              │  emit AgentEvent.RunStarted
                              ▼
  ┌──────────────────────────────────────────────────────────────────────────────┐
  │ 2. InputGuardrail Pipeline (Runtime baseline ++ RunOptions additive)         │
  │    Covers: USER_PROMPT | FOLLOW_UP | STEERING | CONTEXT_INJECT               │
  │                                                                              │
  │    Phase A [BLOCKING] (sequential, before TurnStarted & SessionStore write): │
  │      Allow  -> continue                                                      │
  │      Modify -> replace UserMessage (preserving multimodal/meta), emit event  │
  │      Block  -> short-circuit, apply HistoryPolicy, emit GuardrailTriggered,  │
  │                optional fallback TextDelta -> GUARDRAIL_BLOCKED              │
  │                                                                              │
  │    Phase B [PARALLEL_TRIPWIRE] (concurrent via HuskyExecutors):              │
  │      • Staged Commit: DO NOT persist UserMessage until all pass              │
  │      • EagerToolDispatcher Gate: buffer ToolCallEnd until all pass           │
  │      • Output Buffer Gate (default ON): buffer deltas until all pass         │
  │      • On Block: abort stepAbortCtrl + discard eager/buffered -> BLOCKED     │
  │      • On All Pass: flush buffered deltas + release eager tools +            │
  │                     commit staged UserMessage BEFORE AssistantMessage        │
  └───────────────────────────┬──────────────────────────────────────────────────┘
                              │
                              ▼  (Before each LLM step in executeStepsForTurn)
  ┌──────────────────────────────────────────────────────────────────────────────┐
  │ 3. Per-Step Quota Check (quotaPolicy.checkBeforeStep)                        │
  │      Allow            -> proceed to ModelStepExecutor                        │
  │      Throttle(delay)  -> AbortSignal-interruptible wait, re-check            │
  │      Deny(...)        -> emit QuotaExceeded -> RunFinished(QUOTA_EXCEEDED)   │
  └───────────────────────────┬──────────────────────────────────────────────────┘
                              │
                              ▼  (Inside ModelStepExecutor.invokeStepChain)
  ┌──────────────────────────────────────────────────────────────────────────────┐
  │ 4. Streaming Step Pipeline (stepAbortCtrl = AbortSignal.createLinked(run))   │
  │    StepInterceptor.Context (+principal, +stepAbortSignal, +turnIndex)        │
  │      └─ StreamEvent.RetryScheduled -> close & recreate Output sessions       │
  │                                                                              │
  │    StreamEvent (TEXT / THINKING)                                             │
  │      ─► OutputStreamGuardrail Pipeline (G_1 -> G_2 -> ... -> G_N)            │
  │           ├─ Emit(text) / Hold() (sliding window / AC trie depth)            │
  │           ├─ Block(code, reason, replacement, retractPrevious):              │
  │           │    1) stepAbortCtrl.abort(...)  (immediately cuts upstream SSE)  │
  │           │    2) eagerDispatcher.cancelAndDiscard()                         │
  │           │    3) emit GuardrailTriggered + optional replacement TextDelta   │
  │           │    4) RunTerminationReason = GUARDRAIL_BLOCKED (NOT ABORTED!)    │
  │           └─ onComplete -> Pass / Rewrite -> rebuild clean ChatResponse      │
  │                (SSE Output == SessionStore Entry == Next Turn Context)       │
  └───────────────────────────┬──────────────────────────────────────────────────┘
                              │  finally (every step attempt, incl. aborted/blocked)
                              ▼
  ┌──────────────────────────────────────────────────────────────────────────────┐
  │ 5. Usage Accounting & Lease Release                                          │
  │    • recordStepUsage(lease, StepUsageReport)  (TokenEstimator fallback if 0) │
  │    • finally: quotaPolicy.releaseRun(lease, RunUsageSummary)                 │
  └──────────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Core Kernel Contracts & Exhaustive Cross-Module Synchronization

### 3.1 Backward-Compatible `StepInterceptor.Context` Upgrade

- **File**: `core/openhusky-core/src/main/java/dev/openhusky/core/interceptor/StepInterceptor.java`
- **Problem**: Custom `StepInterceptor`s currently receive only `(sessionId, runId, stepIndex, request, eventEmitter)`, lacking caller `Principal`, cooperative `AbortSignal`, and `turnIndex`.
- **Change**: Upgrade `StepInterceptor.Context` to an 8-component `record` while preserving the existing 5-argument constructor as an explicit delegating overload:

```java
package dev.openhusky.core.interceptor;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.tool.Principal;

import java.util.function.Consumer;

@FunctionalInterface
public interface StepInterceptor {

    ChatResponse intercept(Context context, Chain next);

    record Context(
            String sessionId,
            String runId,
            int stepIndex,
            ChatRequest request,
            Consumer<AgentEvent> eventEmitter,
            Principal principal,
            AbortSignal abortSignal,
            int turnIndex
    ) {
        public Context {
            principal = principal != null ? principal : Principal.anonymous();
            abortSignal = abortSignal != null ? abortSignal : AbortSignal.none();
            turnIndex = Math.max(0, turnIndex);
        }

        /** Backward-compatible 5-arg constructor (RFC-006). */
        public Context(
                String sessionId,
                String runId,
                int stepIndex,
                ChatRequest request,
                Consumer<AgentEvent> eventEmitter
        ) {
            this(sessionId, runId, stepIndex, request, eventEmitter,
                    Principal.anonymous(), AbortSignal.none(), 0);
        }

        public Context withRequest(ChatRequest updated) {
            return new Context(sessionId, runId, stepIndex, updated, eventEmitter,
                    principal, abortSignal, turnIndex);
        }

        public void emitEvent(AgentEvent event) {
            if (eventEmitter != null && event != null) {
                eventEmitter.accept(event);
            }
        }
    }

    @FunctionalInterface
    interface Chain {
        ChatResponse proceed(Context context);
    }
}
```

- **Propagation**: `ModelStepExecutor.executeModelStep(...)` receives `turnIndex` from `AgentLoop.executeStepsForTurn(...)` and passes `(sessionId, runId, stepIndex, request, safeEmitter, principal, stepAbortCtrl.signal(), turnIndex)`. Existing test call sites (`ScheduleWakeupTest`, `ReliabilityInterceptorsTest`) compile and pass unchanged.

### 3.2 `RunTerminationReason` Additions & `StopReason` Pairing

- **File**: `core/openhusky-core/src/main/java/dev/openhusky/core/runtime/RunTerminationReason.java`
- Add two enum constants:
  - `GUARDRAIL_BLOCKED`: The run was halted because an `InputGuardrail` or `OutputStreamGuardrail` returned `Block`.
  - `QUOTA_EXCEEDED`: The run was halted mid-run because `QuotaPolicy.checkBeforeStep(...)` returned `StepQuotaDecision.Deny`.
- **Canonical `StopReason` Pairing Matrix**:

| Scenario | `RunTerminationReason` | `StopReason` | Behavior |
| :--- | :--- | :--- | :--- |
| Pre-run `QuotaPolicy.acquireRun(...)` rejection | *(throws `QuotaExceededException`)* | N/A | Thrown BEFORE `RunStarted`; AG-UI returns **HTTP 429 + `Retry-After`**; `ScheduleDispatcher` treats as transient backoff. |
| Mid-run `QuotaPolicy.checkBeforeStep(...)` → `Deny` | `QUOTA_EXCEEDED` | `StopReason.MAX_TOKENS` | Emits `AgentEvent.QuotaExceeded` + `RunFinished(MAX_TOKENS, QUOTA_EXCEEDED)`. Matches existing `TOKEN_BUDGET_EXHAUSTED` / `DURATION_BUDGET_EXHAUSTED` convention (`AgentLoop.java:395`). |
| `InputGuardrail` (`BLOCKING` or `PARALLEL_TRIPWIRE`) → `Block` | `GUARDRAIL_BLOCKED` | `StopReason.END_TURN` | Emits `AgentEvent.GuardrailTriggered(INPUT, ..., BLOCK)` + optional fallback `TextDelta` + `RunFinished(END_TURN, GUARDRAIL_BLOCKED)`. |
| `OutputStreamGuardrail` → `Block` | `GUARDRAIL_BLOCKED` | `StopReason.END_TURN` | Aborts per-step child `AbortSignal` (NOT `runSignal`), cancels eager tools, emits `AgentEvent.GuardrailTriggered(OUTPUT, ..., BLOCK)` + optional replacement `TextDelta` + `RunFinished(END_TURN, GUARDRAIL_BLOCKED)`. NEVER classified as `ABORTED`. |

> **Why `StopReason.END_TURN` for `GUARDRAIL_BLOCKED`?**
> Using `StopReason.END_TURN` (paired with `RunTerminationReason.GUARDRAIL_BLOCKED`) ensures that a controlled policy refusal is never confused with a client disconnect (`StopReason.ABORTED`) or an unhandled provider crash (`StopReason.ERROR`). Downstream consumers inspect `terminationReason() == RunTerminationReason.GUARDRAIL_BLOCKED` for exact policy handling.

### 3.3 `AgentEvent` Additions

- **File**: `core/openhusky-core/src/main/java/dev/openhusky/core/event/AgentEvent.java`
- Shared public enums in `dev.openhusky.core.guardrail`:
  - `public enum GuardrailDirection { INPUT, OUTPUT }`
  - `public enum GuardrailAction { MODIFY, BLOCK }`
- Add two new permitted `record` variants to `sealed interface AgentEvent`:

```java
    /**
     * Emitted whenever an {@link dev.openhusky.core.guardrail.InputGuardrail} or
     * {@link dev.openhusky.core.guardrail.OutputStreamGuardrail} modifies or blocks content.
     */
    record GuardrailTriggered(
            String sessionId,
            String runId,
            GuardrailDirection direction,
            String guardrailName,
            String code,
            String reason,
            GuardrailAction action,
            boolean retractPrevious,
            Instant timestamp
    ) implements AgentEvent {
        public GuardrailTriggered {
            direction = Objects.requireNonNull(direction, "direction");
            guardrailName = guardrailName != null ? guardrailName : "";
            code = code != null ? code : "";
            reason = reason != null ? reason : "";
            action = Objects.requireNonNull(action, "action");
            timestamp = timestamp != null ? timestamp : Instant.now();
        }
    }

    /**
     * Emitted when a running execution is denied mid-run by
     * {@link dev.openhusky.core.quota.QuotaPolicy#checkBeforeStep}.
     */
    record QuotaExceeded(
            String sessionId,
            String runId,
            String quotaType,
            String reason,
            Duration retryAfter,
            Instant timestamp
    ) implements AgentEvent {
        public QuotaExceeded {
            quotaType = quotaType != null ? quotaType : "QUOTA";
            reason = reason != null ? reason : "";
            if (retryAfter != null && retryAfter.isNegative()) {
                retryAfter = Duration.ZERO;
            }
            timestamp = timestamp != null ? timestamp : Instant.now();
        }
    }
```

### 3.4 `QuotaExceededException` & HTTP 429 + `Retry-After` Mapping

1. **New Exception (`core/openhusky-core/src/main/java/dev/openhusky/core/quota/QuotaExceededException.java`)**:
   ```java
   package dev.openhusky.core.quota;

   import java.time.Duration;

   /**
    * Thrown by {@link QuotaPolicy#acquireRun} when a tenant or principal exceeds its
    * configured concurrency, rate (RPM/TPM), or spend quota before a run starts.
    *
    * <p>Mapped by AG-UI HTTP transports to HTTP {@code 429 Too Many Requests} with an optional
    * {@code Retry-After} header.</p>
    */
   public final class QuotaExceededException extends RuntimeException {
       private final String quotaType;
       private final String reason;
       private final Duration retryAfter; // nullable

       public QuotaExceededException(String quotaType, String reason, Duration retryAfter) {
           super(formatMessage(quotaType, reason));
           this.quotaType = (quotaType == null || quotaType.isBlank()) ? "QUOTA" : quotaType.trim();
           this.reason = reason != null ? reason : "";
           this.retryAfter = (retryAfter != null && retryAfter.isNegative()) ? Duration.ZERO : retryAfter;
       }

       public QuotaExceededException(String quotaType, String reason) {
           this(quotaType, reason, null);
       }

       public String quotaType() { return quotaType; }
       public String reason() { return reason; }
       /** Optional suggested wait duration before retrying, or {@code null} if unspecified. */
       public Duration retryAfter() { return retryAfter; }

       private static String formatMessage(String quotaType, String reason) {
           String type = (quotaType == null || quotaType.isBlank()) ? "QUOTA" : quotaType.trim();
           return (reason == null || reason.isBlank())
                   ? "Quota exceeded (" + type + ")"
                   : "Quota exceeded (" + type + "): " + reason;
       }
   }
   ```
2. **HTTP 429 + `Retry-After` Mapping (`protocols/openhusky-agui` & `integrations/openhusky-spring-boot-starter`)**:
   - Upgrade `AgUiHttpProtocol.HttpError` backward-compatibly with optional HTTP response headers:
     ```java
     public record HttpError(int statusCode, String message, Map<String, String> headers) {
         public HttpError {
             headers = (headers == null || headers.isEmpty()) ? Map.of() : Map.copyOf(headers);
         }

         /** Backward-compatible 2-arg constructor. */
         public HttpError(int statusCode, String message) {
             this(statusCode, message, Map.of());
         }
     }
     ```
   - In `AgUiHttpProtocol.mapException(Throwable ex)`:
     - Check `if (ex instanceof QuotaExceededException quotaEx)` **first** (before generic handlers):
       - Compute RFC 9110 §10.2.3 `Retry-After` delay-seconds when `quotaEx.retryAfter() != null`:
         ```java
         Map<String, String> headers = Map.of();
         Duration retryAfter = quotaEx.retryAfter();
         if (retryAfter != null && !retryAfter.isNegative()) {
             long seconds = retryAfter.toSeconds();
             if (seconds == 0L && retryAfter.toNanos() > 0L) {
                 seconds = 1L; // Ceil positive sub-second wait to 1s per RFC 9110 integer delay-seconds
             }
             headers = Map.of("Retry-After", Long.toString(seconds));
         }
         return new HttpError(429, messageOrDefault(quotaEx, "Too Many Requests"), headers);
         ```
   - **`AgUiJdkHttpSupport.sendError(HttpExchange exchange, AgUiHttpProtocol.HttpError error)`**:
     - Apply every `(name, value)` in `error.headers()` to `exchange.getResponseHeaders()` before calling `sendJson(...)`.
     - If `error.headers().containsKey("Retry-After")`, also set `Access-Control-Expose-Headers: Retry-After` so browser clients behind CORS can read `Retry-After`.
   - **`AgUiJdkHttpHandler`**:
     - `handleRun` (`line 218`), `handleSuspendApproveSse` (`line 430`), `handleSuspendApproveJson` (`line 405`), and `sendMappedError` (`line 518`) all delegate to `AgUiHttpProtocol.mapException(ex)` → `httpSupport.sendError(...)`, so HTTP 429 + `Retry-After` automatically works on `/run` AND `/approve` (both SSE and JSON)!
   - **`SpringMvcSseBridge` & `OpenHuskyAgUiMvcController`**:
     - Extend `SpringMvcSseBridge.EarlyJsonResponse` with `Map<String, String> headers` (retaining 2-arg factories) and apply headers onto `HttpServletResponse` in `awaitStartupOutcome(...)` before `writeJsonBytes(...)`.
     - Update `OpenHuskyAgUiMvcController.toEarlyError`, `writeMappedError`, `mappedErrorEntity`, and `threadStatus` to copy `httpError.headers()` onto `ResponseEntity` / `HttpServletResponse` (and expose `Retry-After` in `Access-Control-Expose-Headers` when present).

### 3.5 Complete Repository-Wide Exhaustive Consumer Audit

A repository-wide audit of every `src/main` reference to `AgentEvent` and `RunTerminationReason` identified all 8 consumer sites requiring updates:

| Module | File | Exhaustive? | Required RFC-022 Update |
| :--- | :--- | :--- | :--- |
| `protocols/openhusky-agui` | `AgUiEventMapper.java` | **YES** (throws `IllegalStateException` at line 280!) | Map `GuardrailTriggered` → if `retractPrevious` is `true`, capture `retractedMessageId = openTextMessageId`, call `closeReasoning` / `closeText` / `closeOpenToolCalls` (so any subsequent replacement `TextDelta` opens a fresh `TextMessageStart`), then emit `AgUiEvent.Custom("openhusky:guardrail_triggered", {direction, guardrailName, code, reason, action, retractPrevious, [retractedMessageId]})`. Map `QuotaExceeded` → emit `AgUiEvent.Custom("openhusky:quota_exceeded", {quotaType, reason, [retryAfterMs]})`. |
| `protocols/openhusky-agui` | `AgUiHttpProtocol.java`, `AgUiJdkHttpSupport.java`, `AgUiJdkHttpHandler.java` | N/A | Map `QuotaExceededException` → `HttpError(429, msg, {"Retry-After": seconds})` and emit headers on response. |
| `integrations/openhusky-spring-boot-starter` | `OpenHuskyAgUiMvcController.java`, `SpringMvcSseBridge.java`, `OpenHuskyAutoConfiguration.java` | N/A | Propagate `HttpError.headers()` (`Retry-After`) in MVC responses & early SSE rejections; auto-collect `InputGuardrail` / `OutputStreamGuardrail` / `QuotaPolicy` beans. |
| `protocols/openhusky-otel` | `OtelRunState.java` | No (`else` fallback) | Record lifecycle span events `"openhusky.guardrail_triggered"` (low-cardinality attrs only: `direction`, `guardrail_name`, `code`, `action`, `retract_previous` — NEVER raw user/output text!) and `"openhusky.quota_exceeded"` (`quota_type`, `retry_after_ms`). `handleRunFinished` already exports `terminationReason.name()` automatically. |
| `extensions/openhusky-eval` | `TrajectoryRecorder.java` | No (`if/else if`) | Record `"GuardrailTriggered"` and `"QuotaExceeded"` into `ActiveTrajectory` lifecycle events so offline eval assertions & cassette exports preserve safety/quota provenance. |
| `openhusky-harness` | `HarnessSessionEventRecorder.java` | No (`switch` with `default`) | Handle `case GUARDRAIL_BLOCKED` and `case QUOTA_EXCEEDED` in `RunFinished` `switch` to record a clear UI status notice when a run is stopped by guardrails or tenant quota. |
| `protocols/openhusky-a2a` | `A2aTaskRunner.java` | No (`if` chain) | Catch `QuotaExceededException` → `A2aTaskState.FAILED`; in `finalizeFromRunResult`: map `GUARDRAIL_BLOCKED` → `A2aTaskState.REJECTED` (carrying refusal `finalText()` in status message), `QUOTA_EXCEEDED` → `A2aTaskState.FAILED`. |
| `core/openhusky-core` | `SubagentTool.java`, `BackgroundSubagentManager.java`, `AgentRuntime.java` | N/A | Propagate `isSubagent`/`parentSessionId`/`parentRunId`/`triggerSource`; include `terminationReason` in subagent `details`; treat child `QUOTA_EXCEEDED` as `ToolResult.error` / `BackgroundTaskStatus.FAILED`; classify `QuotaExceededException` as `WakeupOutcome.failedTransient` in `AgentRuntime.classifyWakeupFailure`. |

---

## 4. Deliverable 1: `InputGuardrail` SPI (Synchronous Blocking + Parallel Tripwire)

### 4.1 Public SPI (`dev.openhusky.core.guardrail.InputGuardrail`)

```java
package dev.openhusky.core.guardrail;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.Principal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Kernel-level input safety guardrail evaluated before new external input is persisted to
 * {@code SessionStore} and before it can trigger model or tool side effects.
 *
 * <p>Covers all input channels uniformly: {@link Source#USER_PROMPT}, {@link Source#FOLLOW_UP},
 * {@link Source#STEERING}, and {@link Source#CONTEXT_INJECT}.</p>
 */
@FunctionalInterface
public interface InputGuardrail {

    Result evaluate(Context context);

    /** Stable identifier used in {@code AgentEvent.GuardrailTriggered} and OTel span events. */
    default String name() {
        String simple = getClass().getSimpleName();
        return simple.isBlank() ? getClass().getName() : simple;
    }

    /** Execution strategy: {@link ExecutionMode#BLOCKING} (default) or {@link ExecutionMode#PARALLEL_TRIPWIRE}. */
    default ExecutionMode executionMode() {
        return ExecutionMode.BLOCKING;
    }

    enum ExecutionMode {
        /** Runs sequentially before UserMessage persistence and before calling the LLM; supports Allow, Modify, Block. */
        BLOCKING,
        /**
         * Runs concurrently with the primary LLM call via {@code HuskyExecutors};
         * uses Staged Commit + EagerToolDispatcher gate + optional output buffer gate.
         * Supports Allow and Block ONLY (returning Modify fails closed with IllegalStateException).
         */
        PARALLEL_TRIPWIRE
    }

    enum Source {
        USER_PROMPT,
        FOLLOW_UP,
        STEERING,
        CONTEXT_INJECT
    }

    enum HistoryPolicy {
        /** Persist neither the blocked UserMessage nor the refusal AssistantMessage (default). */
        OMIT,
        /** Persist a redacted placeholder UserMessage + refusal AssistantMessage (for compliance audit). */
        PERSIST_REDACTED,
        /** Omit the blocked UserMessage; persist only the refusal AssistantMessage (if non-empty). */
        PERSIST_REFUSAL_ONLY
    }

    record Context(
            String sessionId,
            String runId,
            int turnIndex,
            Principal principal,
            Source source,
            Message.UserMessage message,
            Map<String, Map<String, Object>> sessionState,
            Map<String, Object> attributes,
            AbortSignal abortSignal
    ) {
        public Context {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            runId = Objects.requireNonNull(runId, "runId");
            turnIndex = Math.max(0, turnIndex);
            principal = principal != null ? principal : Principal.anonymous();
            source = Objects.requireNonNull(source, "source");
            message = Objects.requireNonNull(message, "message");
            sessionState = sessionState == null ? Map.of() : sessionState;
            attributes = attributes == null ? Map.of() : attributes;
            abortSignal = abortSignal != null ? abortSignal : AbortSignal.none();
        }

        /** Convenience accessor for the concatenated plain text of {@code message}. */
        public String plainText() {
            return message.plainText();
        }
    }

    sealed interface Result permits Result.Allow, Result.Modify, Result.Block {

        Allow ALLOW_SINGLETON = new Allow();

        record Allow() implements Result {}

        record Modify(
                Message.UserMessage sanitizedMessage,
                String code,
                String reason
        ) implements Result {
            public Modify {
                sanitizedMessage = Objects.requireNonNull(sanitizedMessage, "sanitizedMessage");
                code = (code == null || code.isBlank()) ? "INPUT_MODIFIED" : code.trim();
                reason = reason != null ? reason : "";
            }
        }

        record Block(
                String code,
                String reason,
                String fallbackMessage,
                HistoryPolicy historyPolicy
        ) implements Result {
            public Block {
                code = (code == null || code.isBlank()) ? "INPUT_BLOCKED" : code.trim();
                reason = reason != null ? reason : "";
                fallbackMessage = fallbackMessage != null ? fallbackMessage : "";
                historyPolicy = historyPolicy != null ? historyPolicy : HistoryPolicy.OMIT;
            }
        }

        static Allow allow() {
            return ALLOW_SINGLETON;
        }

        static Modify modify(Message.UserMessage sanitizedMessage, String code, String reason) {
            return new Modify(sanitizedMessage, code, reason);
        }

        static Block block(String code, String reason, String fallbackMessage) {
            return new Block(code, reason, fallbackMessage, HistoryPolicy.OMIT);
        }

        static Block block(String code, String reason, String fallbackMessage, HistoryPolicy historyPolicy) {
            return new Block(code, reason, fallbackMessage, historyPolicy);
        }
    }

    /**
     * Multimodal-safe helper that transforms every {@link ContentBlock.TextBlock} inside {@code original}
     * while preserving {@code ImageBlock}, {@code DocumentBlock}, and {@code original.metadata()}.
     * Returns {@code original} unchanged if no text block was modified.
     */
    static Message.UserMessage mapTextBlocks(Message.UserMessage original, UnaryOperator<String> textTransform) {
        Objects.requireNonNull(original, "original");
        Objects.requireNonNull(textTransform, "textTransform");
        List<ContentBlock> blocks = original.content();
        List<ContentBlock> updated = null;
        for (int i = 0; i < blocks.size(); i++) {
            ContentBlock block = blocks.get(i);
            if (block instanceof ContentBlock.TextBlock tb) {
                String rewritten = textTransform.apply(tb.text());
                if (!Objects.equals(rewritten, tb.text())) {
                    if (updated == null) {
                        updated = new ArrayList<>(blocks);
                    }
                    updated.set(i, new ContentBlock.TextBlock(rewritten != null ? rewritten : ""));
                }
            }
        }
        return updated == null ? original : new Message.UserMessage(updated, original.metadata());
    }
}
```

### 4.2 `AgentRuntime`, `RunOptions` & `EffectiveRunConfig` Wiring (Additive-Only Law)

- **`AgentRuntime.Builder` additions** (all copied cleanly by `AgentRuntime.toBuilder()`):
  - `inputGuardrail(InputGuardrail guardrail)` / `inputGuardrails(Collection<? extends InputGuardrail>)` / `clearInputGuardrails()`
  - `outputStreamGuardrail(OutputStreamGuardrail guardrail)` / `outputStreamGuardrails(Collection<? extends OutputStreamGuardrail>)` / `clearOutputStreamGuardrails()`
  - `bufferOutputUntilParallelGuardrailsPass(boolean enabled)` — **default `true`** (zero-leak default).
  - `quotaPolicy(QuotaPolicy quotaPolicy)` — default `null` (equivalent to `QuotaPolicy.unlimited()`, zero overhead when unconfigured).
- **`RunOptions.Builder` additions** (strictly additive — **NO** `clear*`, **NO** `quotaPolicy`, **NO** `bufferOutputUntilParallelGuardrailsPass(false)`):
  - `inputGuardrail(InputGuardrail guardrail)` / `inputGuardrails(Collection<? extends InputGuardrail>)`
  - `outputStreamGuardrail(OutputStreamGuardrail guardrail)` / `outputStreamGuardrails(Collection<? extends OutputStreamGuardrail>)`
- **`EffectiveRunConfig.resolve(...)`**:
  - `effectiveInputGuardrails = concat(runtime.inputGuardrails(), opts.inputGuardrails())` (immutable list; runtime baseline always runs first).
  - `effectiveOutputStreamGuardrails = concat(runtime.outputStreamGuardrails(), opts.outputStreamGuardrails())` (immutable list; runtime baseline always runs first).
  - Fast path: when both lists are empty (`List.of()`), zero allocations and zero extra threads are created per step!

### 4.3 Synchronous `BLOCKING` Evaluation Semantics

Given an incoming `(Message.UserMessage message, InputGuardrail.Source source)`:

1. Partition `effectiveInputGuardrails` preserving relative order into `blockingGuardrails` (`ExecutionMode.BLOCKING`) and `parallelGuardrails` (`ExecutionMode.PARALLEL_TRIPWIRE`).
2. Run each `g` in `blockingGuardrails` sequentially:
   - Pass current `effectiveMessage` (so guardrail #2 inspects the PII-sanitized output of guardrail #1).
   - **`Result.Allow`**: continue.
   - **`Result.Modify(sanitized, code, reason)`**:
     - Update `effectiveMessage = sanitized`.
     - Emit `AgentEvent.GuardrailTriggered(sessionId, runId, INPUT, g.name(), code, reason, MODIFY, false, Instant.now())`.
     - Continue to next guardrail (all subsequent guardrails, `TurnStarted`, `SessionStore`, and the LLM receive `sanitized`).
   - **`Result.Block(code, reason, fallbackMessage, historyPolicy)`**:
     - Short-circuit immediately (do NOT run remaining `BLOCKING` or `PARALLEL_TRIPWIRE` guardrails; do NOT call the LLM).
     - Emit `AgentEvent.GuardrailTriggered(sessionId, runId, INPUT, g.name(), code, reason, BLOCK, false, Instant.now())`.
     - Apply `historyPolicy` (see below).
     - If `!fallbackMessage.isEmpty()`:
       - Emit `AgentEvent.TextDelta(sessionId, runId, fallbackMessage, Instant.now())`.
       - Set `state.lastAssistant = synthesizedRefusal(fallbackMessage, g.name(), code, reason)`.
     - Else (`fallbackMessage.isEmpty()`):
       - Emit NO `TextDelta` and set `state.lastAssistant = null` (preventing a prior turn's assistant message from leaking as `RunResult.finalText()` on a blocked follow-up turn).
     - Set `state.finalStopReason = StopReason.END_TURN`, `state.terminationReason = RunTerminationReason.GUARDRAIL_BLOCKED`, and terminate the outer run loop immediately.
   - **Uncaught exception** (other than `AbortSignal.AbortedException`): **Fail-Closed** — propagate directly (triggers `RunError` + `RunFinished(ERROR)` without persisting the unverified `UserMessage`).
   - **`null` return**: **Fail-Closed** — throw `IllegalStateException("InputGuardrail '" + g.name() + "' returned null")`.
3. **`TurnStarted` PII Hygiene**:
   - In `drainFollowUpTurns`, run `blockingGuardrails` **before** `TurnStarted` and `recordHumanUserTurn`.
   - If modified: `TurnStarted.userPrompt()` receives the **sanitized** text (never leaking raw PII into telemetry or `HarnessSessionEventRecorder` auto-titles!).
   - If blocked: omit `TurnStarted` / `TurnFinished` (matching existing pre-turn `drainRequested` behavior at `AgentLoop.java:277`) so hostile prompts never pollute session titles or turn logs.
4. **Exact `HistoryPolicy` Persistence Rules**:
   - `OMIT` (default): Write **nothing** to `SessionStore`.
   - `PERSIST_REDACTED`: Append `Message.UserMessage.of("[REDACTED BY INPUT GUARDRAIL: " + code + "]", redactedMeta)` (stripping all original text/image/document blocks), and if `!fallbackMessage.isEmpty()`, append `synthesizedRefusal(...)`.
   - `PERSIST_REFUSAL_ONLY`: Omit the `UserMessage`; if `!fallbackMessage.isEmpty()`, append `synthesizedRefusal(...)`.

### 4.4 `PARALLEL_TRIPWIRE` Concurrency Protocol (Zero-Race Design)

When `parallelGuardrails` is non-empty (and all `blockingGuardrails` passed):

```text
  [Post-BLOCKING sanitized UserMessage]
          │
          ├─── (NOT persisted to SessionStore yet — Staged Commit!)
          │
          ├──► Thread Pool (runtime.toolExecutor / HuskyExecutors):
          │      ParallelGuardrailGate runs all PARALLEL_TRIPWIRE guardrails
          │      under tripwireAbortCtrl = AbortSignal.createLinked(runSignal)
          │
          └──► Main Step Thread (ModelStepExecutor):
                 1. ContextStrategy.prepare(REAL persisted branch & projection)
                    -> CompactionEntry.firstKeptEntryId NEVER points to staged msg!
                 2. safeMessages = ToolPairSanitizer.sanitize(prepared.messages()) + stagedUserMessage
                 3. llmClient.stream(request, stepAbortCtrl.signal(), ...)
                      ├─ TextDelta / ThinkingDelta / ToolCallDelta
                      │    └─► [Output Buffer Gate] (if bufferOutputUntilParallelGuardrailsPass == true)
                      │          • Gate PENDING  -> queue event in FIFO buffer
                      │          • Gate PASSED   -> flush FIFO buffer once, then direct pass-through
                      │          • Gate BLOCKED  -> drop buffer (ZERO LEAK, retractPrevious = false)
                      └─ ToolCallEnd
                           └─► [EagerToolDispatcher Gate]
                                 • Gate PENDING  -> hold ToolCallBlock in pending list (NO execution!)
                                 • Gate PASSED   -> release all held ToolCallBlocks to EagerToolDispatcher
                                 • Gate BLOCKED  -> discard all held ToolCallBlocks (ZERO side effects!)
                 4. End-of-Step Settlement Barrier:
                      await ParallelGuardrailGate.awaitSettled(runSignal)
                      ├─ PASSED  -> commit stagedUserMessage to SessionStore BEFORE AssistantMessage!
                      ├─ BLOCKED -> absorb stepAbortCtrl AbortedException (iff !runSignal.isAborted()),
                      │             report estimated step usage to QuotaPolicy,
                      │             apply HistoryPolicy, emit GuardrailTriggered(retractPrevious=emittedAny),
                      │             emit optional fallbackMessage -> GUARDRAIL_BLOCKED!
                      └─ FAILED  -> discard stagedUserMessage & eager tools, rethrow (Fail-Closed).
```

#### Critical Concurrency Invariants of `ParallelGuardrailGate` (Package-Private Collaborator)

1. **Lock Discipline (`ReentrantLock`, never held across I/O or event callbacks)**:
   - Internal state (`PENDING` | `PASSED` | `BLOCKED` | `FAILED`), `remainingCount`, `bufferedEvents` (`ArrayList<AgentEvent>`), `heldToolCalls` (`ArrayList<ContentBlock.ToolCallBlock>`), and `emittedAnyDeltaToClient` (`boolean`) are guarded by a short `ReentrantLock` + `Condition settled`.
   - When transitioning `PENDING -> PASSED`, copy and clear `bufferedEvents` and `heldToolCalls` under the lock, release the lock, and **only then** emit events and dispatch eager tools!
   - When `bufferedEvents` are being flushed on `PASSED`, serialize flushing via a lightweight `flushLock` (`ReentrantLock`) so a concurrently arriving `TextDelta` from the LLM stream thread can NEVER overtake a buffered earlier delta (guaranteeing strict FIFO delta ordering!).
2. **Contract Violation Guard**:
   - If any `PARALLEL_TRIPWIRE` guardrail returns `Result.Modify` or `null`, transition gate to `FAILED(new IllegalStateException(...))` and abort `stepAbortCtrl` + `tripwireAbortCtrl` immediately (Fail-Closed).
3. **Race Disambiguation (`runSignal` vs `stepAbortCtrl` vs `OutputStreamGuardrail`)**:
   - **External User Abort wins**: If `runSignal.isAborted()` is true when unwinding, `RunTerminationReason.ABORTED` takes precedence (do NOT mask user cancellation as `GUARDRAIL_BLOCKED`).
   - **Parallel Input Block vs Output Stream Block**:
     - If `ParallelGuardrailGate` is already `BLOCKED` when `OutputStreamGuardrail` also blocks (or vice versa): whichever transitioned first sets the primary trigger; however, if `OutputStreamGuardrail` trips while `ParallelGuardrailGate` is still `PENDING`, cancel `tripwireAbortCtrl`, do **NOT** persist the unverified `stagedUserMessage` (preventing a hostile prompt from slipping into `SessionStore`), and emit the `OUTPUT` `GuardrailTriggered` + refusal!
4. **Accurate `retractPrevious` Calculation**:
   - When `bufferOutputUntilParallelGuardrailsPass == true` (default): `emittedAnyDeltaToClient` is guaranteed `false` while `PENDING` → `retractPrevious == false` (zero leak!).
   - When `bufferOutputUntilParallelGuardrailsPass == false`: deltas emitted before tripwire fires set `emittedAnyDeltaToClient = true` → `retractPrevious == true` (signals AG-UI/clients to retract the partial bubble). If tripwire fires *before* the first token arrives, `emittedAnyDeltaToClient == false` → `retractPrevious == false`.
5. **`ContextOverflowException` Emergency Compaction Interaction**:
   - If the initial attempt throws `ContextOverflowException` while `ParallelGuardrailGate` is still `PENDING` or already `PASSED`:
     - If already `BLOCKED`, short-circuit immediately into `GUARDRAIL_BLOCKED` without wasting an emergency compaction call!
     - Otherwise, reuse the SAME `ParallelGuardrailGate` instance for the emergency retry (do NOT re-invoke the parallel input guardrails a second time on the same `UserMessage`!).

### 4.5 Exact Interaction Matrix Across All Entry Points & Commands

| Input Path | `InputGuardrail.Source` | Exact Hook Point in `AgentLoop` | Behavior on `Modify` / `Block` |
| :--- | :--- | :--- | :--- |
| `AgentSession.prompt(...)` / AG-UI `/run` / A2A | `USER_PROMPT` | Top of `drainFollowUpTurns` (turn 1) | `BLOCKING`: before `TurnStarted` & `appendMessage`. `PARALLEL_TRIPWIRE`: staged through step 1 of turn 1. |
| `AgentSession.promptStructured(...)` | `USER_PROMPT` / `FOLLOW_UP` / `STEERING` | Same `AgentLoop.runStructured` pipeline | On `Block`: stops immediately without invoking `StructuredOutputCodec.decode` or `maxValidationRetries`; `AgentSession.promptStructuredInternal` (`line 538`) throws `StructuredOutputException` whose `runResult().terminationReason() == GUARDRAIL_BLOCKED`. Internal `structuredOutputRetry` prompts are **skipped** by `InputGuardrail`. |
| `Command.FollowUp` (including `ConcurrentRunAdmission` tail handoff) | `FOLLOW_UP` | `drainFollowUpTurns` via internal `TurnInput(msg, FOLLOW_UP)` wrapper (zero metadata pollution) | `Modify`: sanitized text used for `TurnStarted` + `appendMessage`. `Block`: terminates outer loop (`GUARDRAIL_BLOCKED`), clears remaining turn execution. |
| `Command.Steer` (mid-batch & late steering) | `STEERING` | `commitToolBatchOutcome` (`line 506`) & `handleNoToolCallsBranch` (`line 441`) — **BEFORE** `SteeringApplied` & `appendMessage` | `Modify`: sanitized steering text emitted in `SteeringApplied` and persisted in `UserMessage(meta={"steering": true})`. `Block`: no `SteeringApplied`, applies `HistoryPolicy`, terminates run immediately (`GUARDRAIL_BLOCKED`). `PARALLEL_TRIPWIRE`: carried as `pendingStagedMessage` into the immediately following model step! |
| `Command.Inject` (idle wakeup, between-turn, mid-turn) | `CONTEXT_INJECT` | All 3 paths (`executeIdleWakeup` detected via `ControlPlaneBridge.META_INJECTED`, `pollNextFollowUpOrInject`, `handleNoToolCallsBranch` & `commitToolBatchOutcome`) — **BEFORE** `ContextInjected` & `appendMessage` | `Modify`: sanitized text used in `ContextInjected.textPreview` & `appendMessage`. `Block`: no `ContextInjected`, applies `HistoryPolicy`, terminates run (`GUARDRAIL_BLOCKED`). Idle wakeup completes cleanly (does NOT dead-letter or infinite-retry in `ScheduleDispatcher`). |
| `AgentSession.resumeApproval(...)` | N/A for resumed tool batch; `STEERING`/`FOLLOW_UP`/`CONTEXT_INJECT` if drained later | Resumed turn enters normal `commitToolBatchOutcome` / `drainFollowUpTurns` | Any post-approval `OutputStreamGuardrail`, `QuotaPolicy`, or subsequent `STEERING`/`FOLLOW_UP`/`CONTEXT_INJECT` `InputGuardrail` executes normally. |

---

## 5. Deliverable 2: `OutputStreamGuardrail` SPI (Real-Time Streaming Interception & Consistent Persistence)

### 5.1 Public SPI (`dev.openhusky.core.guardrail.OutputStreamGuardrail`)

```java
package dev.openhusky.core.guardrail;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.Principal;

import java.util.Map;
import java.util.Objects;

/**
 * Kernel-level streaming output safety guardrail embedded in {@code ModelStepExecutor}'s
 * {@code StreamEvent -> AgentEvent} translation pipeline.
 *
 * <p>A fresh {@link Session} is opened for every LLM step attempt (including automatic recreation on
 * {@code StreamEvent.RetryScheduled} and emergency compaction retries) and unconditionally closed
 * in a {@code finally} block.</p>
 */
public interface OutputStreamGuardrail {

    Session openSession(Context context);

    default String name() {
        String simple = getClass().getSimpleName();
        return simple.isBlank() ? getClass().getName() : simple;
    }

    enum Channel {
        TEXT,
        THINKING
    }

    record Context(
            String sessionId,
            String runId,
            int turnIndex,
            int stepIndex,
            int attempt,
            Principal principal,
            ModelSpec model,
            Map<String, Map<String, Object>> sessionState,
            Map<String, Object> attributes,
            AbortSignal abortSignal
    ) {
        public Context {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            runId = Objects.requireNonNull(runId, "runId");
            turnIndex = Math.max(0, turnIndex);
            stepIndex = Math.max(0, stepIndex);
            attempt = Math.max(1, attempt);
            principal = principal != null ? principal : Principal.anonymous();
            sessionState = sessionState == null ? Map.of() : sessionState;
            attributes = attributes == null ? Map.of() : attributes;
            abortSignal = abortSignal != null ? abortSignal : AbortSignal.none();
        }
    }

    /**
     * Stateful per-attempt streaming inspection session.
     * Invoked sequentially per stream callback thread; implementations need not be re-entrant across
     * threads unless they spawn async workers internally (e.g., optimistic batch moderation).
     */
    interface Session extends AutoCloseable {

        /** Inspects an incremental delta on {@code channel}. */
        ChunkAction onChunk(Channel channel, String delta);

        /** Flushes any buffered tail at end-of-stream for {@code channel}. */
        FinalAction onComplete(Channel channel);

        @Override
        default void close() {}
    }

    sealed interface ChunkAction permits ChunkAction.Emit, ChunkAction.Hold, ChunkAction.Block {
        Hold HOLD_SINGLETON = new Hold();

        record Emit(String text) implements ChunkAction {
            public Emit {
                text = text != null ? text : "";
            }
        }

        record Hold() implements ChunkAction {}

        record Block(
                String code,
                String reason,
                String replacementText,
                boolean retractPrevious
        ) implements ChunkAction {
            public Block {
                code = (code == null || code.isBlank()) ? "OUTPUT_BLOCKED" : code.trim();
                reason = reason != null ? reason : "";
                replacementText = replacementText != null ? replacementText : "";
            }
        }

        static Emit emit(String text) { return new Emit(text); }
        static Hold hold() { return HOLD_SINGLETON; }
        static Block block(String code, String reason, String replacementText, boolean retractPrevious) {
            return new Block(code, reason, replacementText, retractPrevious);
        }
    }

    sealed interface FinalAction permits FinalAction.Pass, FinalAction.Rewrite, FinalAction.Block {
        Pass PASS_EMPTY = new Pass("");

        record Pass(String trailingText) implements FinalAction {
            public Pass {
                trailingText = trailingText != null ? trailingText : "";
            }
        }

        record Rewrite(
                String trailingText,
                String finalFullText,
                Map<String, Object> metadata
        ) implements FinalAction {
            public Rewrite {
                trailingText = trailingText != null ? trailingText : "";
                metadata = (metadata == null || metadata.isEmpty()) ? Map.of() : Map.copyOf(metadata);
            }
        }

        record Block(
                String code,
                String reason,
                String replacementText,
                boolean retractPrevious
        ) implements FinalAction {
            public Block {
                code = (code == null || code.isBlank()) ? "OUTPUT_BLOCKED" : code.trim();
                reason = reason != null ? reason : "";
                replacementText = replacementText != null ? replacementText : "";
            }
        }

        static Pass pass() { return PASS_EMPTY; }
        static Pass pass(String trailingText) { return new Pass(trailingText); }
        static Rewrite rewrite(String trailingText, String finalFullText) {
            return new Rewrite(trailingText, finalFullText, Map.of());
        }
        static Rewrite rewrite(String trailingText, String finalFullText, Map<String, Object> metadata) {
            return new Rewrite(trailingText, finalFullText, metadata);
        }
        static Block block(String code, String reason, String replacementText, boolean retractPrevious) {
            return new Block(code, reason, replacementText, retractPrevious);
        }
    }
}
```

### 5.2 Streaming Pipeline Inside `ModelStepExecutor.invokeStepChain`

1. **Per-Step Child `AbortSignal`**:
   - At the start of `invokeStepChain(...)`, create `AbortSignal.Controller stepAbortCtrl = AbortSignal.createLinked(runSignal)` (closed in `finally`).
   - Pass `stepAbortCtrl.signal()` into `llmClient.stream(ctx.request(), stepAbortCtrl.signal(), ...)`, `StepInterceptor.Context`, `OutputStreamGuardrail.Context`, and `EagerToolDispatcher`.
   - Because `AbortSignal.createLinked(runSignal)` propagates *downward only*, aborting `stepAbortCtrl` cleanly cuts the upstream HTTP SSE stream and `RetryInterceptor` (`RetryInterceptor.java:110` never retries `AbortedException`) **without** aborting `runSignal`!
2. **Attempt Isolation & `StreamEvent.RetryScheduled` Reset**:
   - Maintain an `AtomicReference<OutputGuardrailPipeline> pipelineRef` and `AtomicInteger attemptSeq`.
   - At the start of `terminal` execution AND whenever `StreamEvent.RetryScheduled` arrives:
     - Close the previous `OutputGuardrailPipeline` (closing every `Session` safely);
     - Increment `attemptSeq` and open a brand-new `OutputGuardrailPipeline` with empty buffers so partial text from a failed/retried upstream attempt NEVER contaminates the retried attempt!
3. **Multi-Guardrail Streaming Filter Chain (`G_1 → G_2 → ... → G_N`)**:
   - On `StreamEvent.TextDelta(delta)` (or `ThinkingDelta(delta)`):
     - Feed `delta` into `G_1.onChunk(channel, delta)`.
     - If `Hold` → stop forwarding for this chunk.
     - If `Emit(out)` → if `!out.isEmpty()`, feed `out` into `G_2.onChunk(channel, out)` ... through `G_N`.
     - Whatever emerges from `G_N` (when non-empty):
       - Record `firstOutputNanos.compareAndSet(0L, System.nanoTime())` (accurate TTFT!);
       - Append to `emittedBuffer[channel]`;
       - Forward to the output sink (which is either direct `emitter` or `ParallelGuardrailGate`'s output buffer gate).
     - If any `G_i` returns `ChunkAction.Block(...)` → trigger immediate block (§5.3).
   - On stream completion (immediately after `llmClient.stream(...)` returns normally, BEFORE returning from `terminal`):
     - **Non-Streaming / Mock Provider Safeguard**: If `!pipeline.sawChunks(Channel.TEXT)` and `response.message()` contains non-empty `TextBlock`s (e.g., a custom `LlmProvider` that returns a complete `ChatResponse` without emitting `StreamEvent.TextDelta`), feed the raw text through `pipeline.onChunk(TEXT, rawText)` (suppressing duplicate `TextDelta` emission on normal pass so non-streaming contracts don't change, while STILL enforcing redaction and `Block`!). Apply the same check for `Channel.THINKING`.
     - Flush `G_1 → G_2 → ... → G_N` sequentially for `Channel.THINKING` (if seen) and `Channel.TEXT`:
       - Call `G_i.onComplete(channel)`:
         - `Pass(trailing)`: if `!trailing.isEmpty()`, feed `trailing` through `G_{i+1}..G_N` via `onChunk` before calling `G_{i+1}.onComplete(channel)`.
         - `Rewrite(trailing, finalFullText, metadata)`: feed `trailing` through `G_{i+1}..G_N`; record `finalFullText` override (if non-null) and merge `metadata` into `guardrailMetadata`.
         - `Block(...)`: trigger immediate block (§5.3).
   - Always close every opened `Session` in a `finally` block (swallowing/logging secondary `close()` exceptions without masking primary errors).

### 5.3 Real-Time `Block` Interception Semantics

When any `OutputStreamGuardrail.Session` returns `ChunkAction.Block` or `FinalAction.Block`:

1. Atomically latch the first `OutputBlockDecision(guardrailName, code, reason, replacementText, effectiveRetractPrevious)` (subsequent events while the socket tears down are ignored):
   - `effectiveRetractPrevious = block.retractPrevious() && hasEmittedDeltaToClientForStep` (if zero deltas reached the client before the block — e.g., held inside a sliding window or output buffer gate — `retractPrevious` is cleanly `false`).
2. Immediately execute:
   - `stepAbortCtrl.abort("Output guardrail blocked: " + code)` → terminates upstream HTTP SSE immediately;
   - `if (eagerDispatcher != null) eagerDispatcher.cancelAndDiscard()` → cancels any speculatively started tools;
   - If a `ParallelGuardrailGate` is still `PENDING`, cancel `tripwireAbortCtrl` so parallel input guardrails don't waste compute.
3. When `llmClient.stream(...)` unwinds (via `AbortSignal.AbortedException` or partial return):
   - If `runSignal.isAborted()` → rethrow `AbortSignal.AbortedException` (user abort wins).
   - Otherwise (`!runSignal.isAborted() && pipeline.isBlocked()`):
     - Emit `AgentEvent.GuardrailTriggered(sessionId, runId, OUTPUT, guardrailName, code, reason, BLOCK, effectiveRetractPrevious, Instant.now())`.
     - Build clean refusal `AssistantMessage`:
       - If `!replacementText.isEmpty()`:
         - Emit `AgentEvent.TextDelta(sessionId, runId, replacementText, Instant.now())`.
         - `content = List.of(new ContentBlock.TextBlock(replacementText))` (strips ALL violating text, thinking, and `ToolCallBlock`s!).
       - Else:
         - `content = List.of()`.
       - `metadata` includes `guardrailBlocked=true`, `guardrailName`, `guardrailCode`, `guardrailReason`.
     - Return `ModelStepResult` with `guardrailBlocked = true`, `eagerDispatcher = null`, and `ChatResponse(blockedAssistant, StopReason.END_TURN, effectiveUsage, modelId)`.
4. In `AgentLoop`:
   - Set `state.terminationReason = RunTerminationReason.GUARDRAIL_BLOCKED`, `state.finalStopReason = StopReason.END_TURN`.
   - Persist `blockedAssistant` to `SessionStore` **iff `!blockedAssistant.content().isEmpty()`** (never persisting a 0-block empty `AssistantMessage`, which Anthropic/Gemini reject on subsequent turns!).
   - Stop the turn AND stop the outer follow-up loop immediately (skipping tool batch execution, steering, follow-ups, and structured output validation retries).

### 5.4 Consistent `ChatResponse` & `SessionStore` Reconstruction

When all `OutputStreamGuardrail`s complete with `Pass` or `Rewrite`:

- **Zero-Allocation Fast Path**: If `outputStreamGuardrails.isEmpty()` OR no guardrail modified emitted text, rewrote `finalFullText`, or added metadata (verified by comparing `emittedText` against original `AssistantMessage.plainText()`), return the original `ChatResponse` untouched.
- **Rewritten Path**: Rebuild `Message.AssistantMessage` preserving:
  1. All non-text/non-thinking `ContentBlock`s in order (`ToolCallBlock`, `ImageBlock`, `DocumentBlock`);
  2. All original `AssistantMessage.metadata()` (`provider`, `model`, `citations`, `groundingMetadata`, `serverToolResults`, etc.) merged with any `FinalAction.Rewrite.metadata()`;
  3. **Text Channel**: Replace original `TextBlock`s with a single `ContentBlock.TextBlock(effectiveFinalText)` where `effectiveFinalText = finalFullTextOverride != null ? finalFullTextOverride : emittedTextBuffer.toString()` (omitted if empty and other blocks exist);
  4. **Thinking Channel**:
     - If thinking text was **unchanged**, preserve original `ContentBlock.ThinkingBlock`s verbatim (retaining provider cryptographic `signature` / `redacted` blobs required by Anthropic, Gemini, and OpenAI Responses on Turn 2!).
     - If a guardrail **modified** thinking text, emit updated `ThinkingBlock` with the sanitized text and `signature = null` (preventing provider signature-mismatch HTTP 400 errors on Turn 2!).
- **Invariant Guaranteed**: `SSE Frontend Output == Reconstructed ChatResponse == SessionStore Persisted AssistantMessage == Next Turn Context`.

---

## 6. Deliverable 3: `QuotaPolicy` SPI (Cross-Run / Multi-Pod Tenant Quotas & Throttling)

### 6.1 Public SPI (`dev.openhusky.core.quota.QuotaPolicy`)

```java
package dev.openhusky.core.quota;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * Cross-run, tenant-aware quota and rate-limit governance SPI anchored on {@code AgentRuntime}.
 *
 * <p>Implementations MUST be thread-safe and virtual-thread friendly (never hold {@code synchronized}
 * locks across network/Redis/DB calls).</p>
 */
public interface QuotaPolicy {

    /**
     * Admits a new run before {@code AgentEvent.RunStarted} is emitted.
     *
     * @return a non-null {@link QuotaLease} released unconditionally via {@link #releaseRun}
     * @throws QuotaExceededException if the tenant/principal exceeds pre-run limits (mapped to HTTP 429 in AG-UI)
     */
    QuotaLease acquireRun(RunQuotaRequest request);

    /**
     * Checked before each LLM step inside the run.
     */
    default StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest request) {
        return StepQuotaDecision.allow();
    }

    /**
     * Records actual (or locally estimated) step token and USD cost usage after every LLM step attempt.
     */
    default void recordStepUsage(QuotaLease lease, StepUsageReport report) {}

    /**
     * Unconditionally invoked in a {@code finally} block when the run exits.
     * MUST be idempotent and MUST NOT throw.
     */
    default void releaseRun(QuotaLease lease, RunUsageSummary summary) {}

    static QuotaPolicy unlimited() {
        return UnlimitedQuotaPolicy.INSTANCE;
    }

    record QuotaLease(
            String leaseId,
            String tenantId,
            String principalId,
            String sessionId,
            String runId,
            boolean isSubagent,
            String parentRunId,
            Instant acquiredAt,
            Map<String, Object> attributes
    ) {
        public QuotaLease {
            leaseId = Objects.requireNonNull(leaseId, "leaseId");
            tenantId = tenantId != null ? tenantId : "default";
            principalId = principalId != null ? principalId : "anonymous";
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            runId = Objects.requireNonNull(runId, "runId");
            acquiredAt = acquiredAt != null ? acquiredAt : Instant.now();
            attributes = (attributes == null || attributes.isEmpty()) ? Map.of() : Map.copyOf(attributes);
        }
    }

    record RunQuotaRequest(
            String sessionId,
            String runId,
            Principal principal,
            ModelSpec model,
            boolean isSubagent,
            String parentSessionId,
            String parentRunId,
            String triggerSource,
            Map<String, Object> attributes
    ) {
        public RunQuotaRequest {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            runId = Objects.requireNonNull(runId, "runId");
            principal = principal != null ? principal : Principal.anonymous();
            triggerSource = (triggerSource == null || triggerSource.isBlank()) ? "USER_PROMPT" : triggerSource;
            attributes = (attributes == null || attributes.isEmpty()) ? Map.of() : Map.copyOf(attributes);
        }
    }

    record StepQuotaRequest(
            int turnIndex,
            int stepIndex,
            ModelSpec model,
            int estimatedInputTokens,
            int maxOutputTokens,
            TokenUsage cumulativeRunUsage,
            double cumulativeRunCostUsd
    ) {
        public StepQuotaRequest {
            turnIndex = Math.max(0, turnIndex);
            stepIndex = Math.max(1, stepIndex);
            estimatedInputTokens = Math.max(0, estimatedInputTokens);
            maxOutputTokens = Math.max(0, maxOutputTokens);
            cumulativeRunUsage = cumulativeRunUsage != null ? cumulativeRunUsage : TokenUsage.ZERO;
            cumulativeRunCostUsd = Math.max(0.0, cumulativeRunCostUsd);
        }
    }

    sealed interface StepQuotaDecision permits
            StepQuotaDecision.Allow,
            StepQuotaDecision.Throttle,
            StepQuotaDecision.Deny {

        Allow ALLOW_SINGLETON = new Allow();

        record Allow() implements StepQuotaDecision {}

        record Throttle(Duration delay, String reason) implements StepQuotaDecision {
            public Throttle {
                delay = (delay == null || delay.isNegative()) ? Duration.ZERO : delay;
                reason = reason != null ? reason : "";
            }
        }

        record Deny(String quotaType, String reason, Duration retryAfter) implements StepQuotaDecision {
            public Deny {
                quotaType = (quotaType == null || quotaType.isBlank()) ? "QUOTA" : quotaType.trim();
                reason = reason != null ? reason : "";
                if (retryAfter != null && retryAfter.isNegative()) {
                    retryAfter = Duration.ZERO;
                }
            }
        }

        static Allow allow() { return ALLOW_SINGLETON; }
        static Throttle throttle(Duration delay, String reason) { return new Throttle(delay, reason); }
        static Deny deny(String quotaType, String reason, Duration retryAfter) {
            return new Deny(quotaType, reason, retryAfter);
        }
    }

    record StepUsageReport(
            int turnIndex,
            int stepIndex,
            ModelSpec model,
            String responseModelId,
            TokenUsage usage,
            double costUsd,
            boolean estimated,
            boolean abortedOrBlocked
    ) {
        public StepUsageReport {
            turnIndex = Math.max(0, turnIndex);
            stepIndex = Math.max(1, stepIndex);
            usage = usage != null ? usage : TokenUsage.ZERO;
            costUsd = Math.max(0.0, costUsd);
        }
    }

    record RunUsageSummary(
            RunTerminationReason terminationReason,
            TokenUsage totalUsage,
            double totalCostUsd,
            int turnsExecuted,
            int stepsExecuted,
            long durationMs
    ) {
        public RunUsageSummary {
            terminationReason = terminationReason != null ? terminationReason : RunTerminationReason.COMPLETED;
            totalUsage = totalUsage != null ? totalUsage : TokenUsage.ZERO;
            totalCostUsd = Math.max(0.0, totalCostUsd);
            turnsExecuted = Math.max(0, turnsExecuted);
            stepsExecuted = Math.max(0, stepsExecuted);
            durationMs = Math.max(0L, durationMs);
        }
    }
}
```

### 6.2 Complete Run Lifecycle Integration

1. **Pre-Run Admission (`acquireRun`) — Strictly BEFORE `AgentEvent.RunStarted`**:
   - Inside `AgentLoop.executeRunEnvelope`, immediately after generating `runId` and **before** emitting `AgentEvent.RunStarted`:
     - If `runtime.quotaPolicy() != null`: call `QuotaLease lease = runtime.quotaPolicy().acquireRun(request)`.
     - If `acquireRun` returns `null`, throw `IllegalStateException("QuotaPolicy.acquireRun returned null")` (Fail-Closed).
     - If `acquireRun` throws `QuotaExceededException`:
       - Do **NOT** emit `RunStarted`, `QuotaExceeded`, `RunError`, or `RunFinished` (keeping the HTTP response uncommitted so `AgUiJdkHttpHandler` & `OpenHuskyAgUiMvcController` return **HTTP 429 + `Retry-After`** instead of HTTP 200 SSE!).
       - Do **NOT** call `releaseRun` (no lease was acquired).
       - Clean up `ctx.activeRunIdRef()` and rethrow `QuotaExceededException`.
2. **Pre-Step Enforcement (`checkBeforeStep`) — Abort-Aware `Throttle` & Clean `Deny`**:
   - Runs before every LLM step in `AgentLoop.executeStepsForTurn` (after `checkPreStepStop` and before `StepStarted` / `ModelStepExecutor.executeModelStep`):
     - Compute `estimatedInputTokens` cheaply (latest projection token estimate or `HeuristicTokenEstimator` estimate).
     - Loop (bounded by `MAX_THROTTLE_ITERATIONS = 16` to prevent policy livelock):
       - Evaluate `StepQuotaDecision decision = quotaPolicy.checkBeforeStep(lease, stepRequest)`.
       - **`Allow`**: break and execute step.
       - **`Throttle(delay, reason)`**:
         - Cap sleep against remaining `maxRunDuration` (if configured; if expired, terminate cleanly with `DURATION_BUDGET_EXHAUSTED`).
         - Wait using an **interruptible `AbortSignal` latch** (exact pattern of `RetryInterceptor.DEFAULT_SLEEPER`: `CountDownLatch(1)` + `runSignal.onAbort(latch::countDown)` + `latch.await(delayNanos, NANOSECONDS)` in `try/finally { hook.close(); }`) — **never uninterruptible `Thread.sleep`**, zero thread pinning!
         - Re-poll `controlPlane.pollAbort`, check `runSignal.throwIfAborted()` and `ctx.drainRequested()`.
         - Re-check `checkBeforeStep`; if `MAX_THROTTLE_ITERATIONS` is reached, treat as `Deny("THROTTLE_EXHAUSTED", "Step quota throttle limit exceeded", delay)`.
       - **`Deny(quotaType, reason, retryAfter)`**:
         - Emit `AgentEvent.QuotaExceeded(sessionId, runId, quotaType, reason, retryAfter, Instant.now())`.
         - Set `state.finalStopReason = StopReason.MAX_TOKENS`, `state.terminationReason = RunTerminationReason.QUOTA_EXCEEDED`.
         - Stop the turn AND outer loop immediately (returning `RunResult` with `QUOTA_EXCEEDED`).
3. **Post-Step Usage & Cost Accounting (`recordStepUsage`)**:
   - Invoked after every LLM step attempt inside `ModelStepExecutor` / `AgentLoop` — **including** normal steps, `OutputStreamGuardrail`-blocked steps, `PARALLEL_TRIPWIRE`-blocked steps, and `AbortSignal`-cancelled mid-stream steps!
   - **Estimated Token Fallback**: When an aborted/blocked stream yields `usage.totalTokens() == 0` (common because providers send SSE usage frames only at stream end), compute:
     - `estInput = ContextPipeline.estimateRequestTokens(sentRequest.systemPrompt(), sentRequest.tools(), sentRequest.messages(), stepEstimator)`
     - `estOutput = stepEstimator.estimateText(rawGeneratedTextSoFar + rawGeneratedThinkingSoFar)`
     - Construct `TokenUsage(estInput, estOutput, 0, 0)` and report with `estimated = true, abortedOrBlocked = true`!
   - **USD Cost Calculation**: Compute `costUsd = ModelCatalog.defaults().calculateCost(billedModel, effectiveUsage).totalCostUsd()` (zero new dependency; respects `ModelSpec.pricing()` and RFC-021 prefix resolution) and accumulate `state.totalCostUsd += costUsd`.
4. **Unconditional Lease Release (`finally { releaseRun(...) }`)**:
   - Executed in the `finally` block of `executeRunEnvelope` whenever `quotaLease != null`, covering ALL exit paths (`COMPLETED`, `GUARDRAIL_BLOCKED`, `QUOTA_EXCEEDED`, `SUSPENDED_WAITING_APPROVAL`, `ABORTED`, `ERROR`, and thrown exceptions).
   - Exceptions thrown by `releaseRun(...)` are caught and logged as `WARN` so cleanup never masks the run outcome.

### 6.3 Unified Multi-Entry Accounting & Anti-Spoofing

- **Reserved Internal Attributes** (added to `ToolContext.isReservedAttributeKey(String)` via prefix `"openhusky.internal."`):
  - `openhusky.internal.isSubagent` (`Boolean`)
  - `openhusky.internal.parentSessionId` (`String`)
  - `openhusky.internal.parentRunId` (`String`)
  - `openhusky.internal.triggerSource` (`String`: `"USER_PROMPT"`, `"RESUME_APPROVAL"`, `"SUBAGENT"`, `"SCHEDULE"`, `"INJECT_WAKEUP"`, `"HANDOFF_FOLLOW_UP"`)
  - Because `ToolInvocationRunner.buildToolAttributes` and `ToolContextKey.of(...)` already strip/reject reserved keys from caller-supplied `RunOptions.toolAttributes`, untrusted callers **cannot spoof** `isSubagent=true` or forge `parentRunId`.
- **Unified Entry Coverage**:
  1. **`SubagentTool.execute(...)`** (`SubagentTool.java:224`): populates `isSubagent=true`, `parentSessionId=context.sessionId()`, `parentRunId=context.runId()`, `triggerSource="SUBAGENT"` in `inheritedAttributes`.
  2. **`BackgroundSubagentManager.spawnChildExecution(...)`** (`BackgroundSubagentManager.java:508`): captures `parentRunId` from `ToolContext.runId()` (or `null` when resumed via `sendToTask`), populates `isSubagent=true`, `parentSessionId=record.parentSessionId()`, `parentRunId`, `triggerSource="SUBAGENT"`.
  3. **`AgentRuntime.toBuilder()`**: copies `quotaPolicy`, `inputGuardrails`, `outputStreamGuardrails`, and `bufferOutputUntilParallelGuardrailsPass` so child runtimes derived via `parentRuntime.toBuilder()...build()` automatically share the parent's `QuotaPolicy` ledger and safety baseline! (Standalone child runtimes simply pass the same shared `QuotaPolicy` instance or receive the Spring `QuotaPolicy` bean.)
  4. **`AgentRuntime.executeIdleWakeup(...)`** (`AgentRuntime.java:431`, invoked by `ScheduleDispatcher` and async subagent completion wakeups): passes `triggerSource = "SCHEDULE"` (when `ScheduleDispatcher.SOURCE_SCHEDULE.equals(batch.primarySource())`) or `"INJECT_WAKEUP"` into `session.executeUnderAcquiredLease(...)`.
  5. **`AgentRuntime.classifyWakeupFailure(...)`** (`AgentRuntime.java:451`): explicitly classifies `QuotaExceededException` as `WakeupOutcome.failedTransient(msg)` so `ScheduleDispatcher` backs off and retries instead of permanently dead-lettering scheduled jobs during transient quota saturation.

---

## 7. Deliverable 4: Zero-Dependency Pure-JDK Built-In Implementations & Spring Boot Auto-Wiring

All four built-in classes live in `core/openhusky-core` with **zero third-party dependencies**, **zero `synchronized` blocks across I/O**, and full **JDK 17+ compatibility**.

### 7.1 `RegexPiiGuardrail` (`dev.openhusky.core.guardrail.RegexPiiGuardrail`)

- Implements **both** `InputGuardrail` (`ExecutionMode.BLOCKING`) and `OutputStreamGuardrail`.
- **Pre-Compiled ReDoS-Safe Built-In Detectors (`PiiType` enum, all individually toggleable)**:
  - `CN_MOBILE`: `(?<!\d)1[3-9]\d{9}(?!\d)` → `[REDACTED:PHONE]`
  - `CN_ID_CARD`: `(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)` + optional **GB 11643-1999 mod-11 check-digit validation** (enabled by default, eliminating false positives on random 18-digit numbers!) → `[REDACTED:ID_CARD]`
  - `EMAIL`: `(?i)[a-z0-9._%+\-]{1,64}@[a-z0-9.\-]{1,253}\.[a-z]{2,24}` → `[REDACTED:EMAIL]`
  - `BANK_CARD`: `(?<!\d)[3-6]\d{12,18}(?!\d)` + **Luhn mod-10 checksum validation** (enabled by default, preventing false positives on timestamps and order numbers!) → `[REDACTED:BANK_CARD]`
  - `API_KEY`: `(?:\b(?:sk-[a-zA-Z0-9_\-]{16,128}|sk-proj-[a-zA-Z0-9_\-]{16,128}|AIza[0-9A-Za-z_\-]{30,64}|AKIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]{30,64}|xox[baprs]-[A-Za-z0-9\-]{10,64})\b|(?i)\bBearer\s+[A-Za-z0-9\-._~+/]{20,256}=*)` → `[REDACTED:API_KEY]`
- **Extensibility**:
  - `Mode.REDACT` (default: input returns `Modify` via `InputGuardrail.mapTextBlocks(...)`, output redacts in-stream) vs `Mode.BLOCK` (input/output returns `Block` with configurable `fallbackMessage` / `replacementText` and `HistoryPolicy`).
  - `addCustomRule(String ruleName, Pattern pattern, String replacement)` for enterprise-specific identifiers (e.g., employee IDs, internal ticket secrets).
  - `scanThinking(boolean)` (default `false` for `TEXT`-only redaction; `true` to also scrub `Channel.THINKING`).
- **Cross-Chunk Streaming Holdback Algorithm**:
  - Maintains a rolling `StringBuilder` per channel with `holdbackChars` (default `64`, dynamically extended up to `maxHoldbackChars = 256` if the buffer tail contains an unfinished token/digit/email/`sk-`/`Bearer ` prefix!).
  - On `onChunk`: append delta → scan buffer:
    - In `Mode.BLOCK`: if any pattern matches, return `ChunkAction.Block(...)` immediately (before emitting anything in the holdback window!).
    - In `Mode.REDACT`: apply all enabled patterns + validators on `buffer`; compute `safeEnd = max(0, buffer.length() - effectiveHoldback)`; if `safeEnd > 0`, emit `buffer.substring(0, safeEnd)` and delete `[0, safeEnd)`; else return `ChunkAction.hold()`.
  - On `onComplete`: run all patterns on remaining buffer and return `FinalAction.pass(remaining)` (or `FinalAction.block(...)` in `Mode.BLOCK`).

### 7.2 `KeywordBlocklistGuardrail` (`dev.openhusky.core.guardrail.KeywordBlocklistGuardrail`)

- Implements **both** `InputGuardrail` (`ExecutionMode.BLOCKING`) and `OutputStreamGuardrail`.
- **Pure Java Aho-Corasick Automaton**:
  - Immutable trie + failure links + longest-match output links built once at construction time (`O(Σ|keyword|)` build, **`O(n)`** runtime scan regardless of whether the blocklist has 10 or 100,000 entries!).
  - Zero per-request allocations beyond a small per-session `StringBuilder` and an integer node index.
  - Supports `caseSensitive(boolean)` (default `false`), `Mode.BLOCK` (default) vs `Mode.MASK` (replace hits with `maskText`, default `"***"`), `scanThinking(boolean)` (default `false`), and `HistoryPolicy`.
- **Zero-Overhead Active-Trie-Depth Streaming Holdback (Defeats Cross-Chunk Splitting!)**:
  - Standard naive sliding windows always delay every token by `maxKeywordLength - 1` characters, hurting TTFT even on completely benign text.
  - `KeywordBlocklistGuardrail` tracks the Aho-Corasick automaton's current `node.depth` (length of the longest currently active keyword prefix at the tail of the buffer!):
    - When `node.depth == 0` (the common case — normal text!), **flush 100% of the buffer immediately with ZERO holdback latency**!
    - When `node.depth > 0` (e.g., `"pass"` arrived when `"password"` is blocked), hold back strictly the trailing `node.depth` characters (`"pass"`).
    - On the next chunk:
      - If `"word"` arrives → AC immediately hits `"password"` BEFORE `"pass"` was ever emitted → **zero-leak `Block(..., retractPrevious=false)`** or seamless **`Mask` (`"***"`)**!
      - If `"port"` arrives → AC diverges (`depth == 0`) → `"passport"` flushes immediately!
    - On `onComplete`: flush any remaining partial prefix (`depth > 0`, never completed a keyword) via `FinalAction.pass(tail)`.

### 7.3 `SlidingWindowBatchOutputGuardrail` (`dev.openhusky.core.guardrail.SlidingWindowBatchOutputGuardrail`)

- Pure-JDK `OutputStreamGuardrail` skeleton eliminating all streaming chunking, overlap, sentence-boundary, and `AbortSignal` boilerplate for remote moderation APIs.
- **Configuration (`Builder`)**:
  - `evaluator(ModerationEvaluator)` (`@FunctionalInterface`: `ModerationVerdict evaluate(BatchRequest request)` where `BatchRequest(String text, Channel channel, Context context, AbortSignal abortSignal)` and `ModerationVerdict` is `Allow | Block(code, reason, replacementText)`).
  - `chunkSize(int)` (default `200` chars) & `overlapChars(int)` (default `40` chars, must be `< chunkSize`).
  - `preferSentenceBoundary(boolean)` (default `true`, searches within `sentenceWindow = 40` chars for `.` / `。` / `!` / `！` / `?` / `？` / `\n`).
  - `emitMode(EmitMode)`:
    - `HOLD_UNTIL_VERIFIED` (default): holds the current window until `evaluator` returns `Allow`, then emits with zero leakage (`retractPrevious = false`).
    - `OPTIMISTIC_STREAM`: emits text immediately for minimal TTFT while dispatching `evaluator` asynchronously via `HuskyExecutors` (`AbortSignal`-linked); if any async batch returns `Block`, immediately surfaces `ChunkAction.Block(..., retractPrevious = true)` on the next chunk or `onComplete` (which aborts `stepAbortCtrl`).
  - `failOpen(boolean)` (default `false` — Fail-Closed on evaluator exception; `true` logs warning and allows).
  - `scanThinking(boolean)` (default `false`).
- **10-Line Enterprise Integration Example (Alibaba Cloud Green / OpenAI Moderation / Model Armor)**:
  ```java
  OutputStreamGuardrail remoteModeration = SlidingWindowBatchOutputGuardrail.builder("cloud-moderation",
          req -> {
              boolean flagged = myModerationClient.isFlagged(req.text(), req.abortSignal());
              return flagged
                      ? ModerationVerdict.block("CONTENT_UNSAFE", "Flagged by moderation API", "抱歉，该回复触发了内容安全策略。")
                      : ModerationVerdict.allow();
          })
          .chunkSize(200)
          .overlapChars(40)
          .preferSentenceBoundary(true)
          .emitMode(SlidingWindowBatchOutputGuardrail.EmitMode.HOLD_UNTIL_VERIFIED)
          .build();
  ```

### 7.4 `InMemoryTenantQuotaPolicy` (`dev.openhusky.core.quota.InMemoryTenantQuotaPolicy`)

- Pure-JDK, thread-safe, single-node / test `QuotaPolicy` implementation backed by `ConcurrentHashMap<String, TenantLedger>` with per-tenant `ReentrantLock` (zero `synchronized`, zero global lock contention, injectable `Clock` for deterministic offline testing).
- **Dimensions (`TenantLimits` immutable record, configurable globally + per-tenant via `limitsResolver(Function<String, TenantLimits>)`)**:
  - `maxConcurrentRuns` (`<= 0` means unlimited): checked in `acquireRun`, tracked via idempotent `Set<String> activeLeaseIds` so duplicate `releaseRun` calls never underflow.
    - **Subagent Deadlock Prevention**: By default `countSubagentsTowardConcurrency = false` (with optional independent `maxConcurrentSubagentRuns` cap) so `maxConcurrentRuns = 1` does NOT self-deadlock synchronous `SubagentTool` delegation, while **RPM, TPM, and daily USD cost STILL aggregate across parent + subagent + wakeup runs**! Callers wanting strict flat concurrency counting can opt into `.countSubagentsTowardConcurrency(true)`.
  - `requestsPerMinute` (RPM, `<= 0` unlimited): exact sliding 60-second `ArrayDeque<Instant>` checked in `acquireRun` (throws `QuotaExceededException("RPM", ..., retryAfter)`) AND `checkBeforeStep` (configurable `stepRateLimitBehavior`: `DENY` default or `THROTTLE` using computed `retryAfter = oldest + 60s - now`!).
  - `tokensPerMinute` (TPM, `<= 0` unlimited): exact sliding 60-second `ArrayDeque<TokenEntry>` checked in `checkBeforeStep` (considering `estimatedInputTokens`) and updated in `recordStepUsage`, computing exact `retryAfter`.
  - `maxDailyCostUsd` (`<= 0.0` unlimited): per-day cumulative USD cost tracked against `LocalDate.now(clock.withZone(resetZone))` (default `ZoneOffset.UTC`), checked in both `acquireRun` (pre-run fast fail with `retryAfter = durationUntilNextMidnight`) and `checkBeforeStep`, updated in `recordStepUsage`.
- **Memory Hygiene**: Opportunistically prunes expired sliding-window entries on access and supports `reset()` / `snapshot(tenantId)` for observability and testing.

### 7.5 `integrations/openhusky-spring-boot-starter` Auto-Wiring

- **File**: `integrations/openhusky-spring-boot-starter/src/main/java/dev/openhusky/spring/OpenHuskyAutoConfiguration.java`
- In `openHuskyAgentRuntime(...)`, add three `ObjectProvider` parameters (100% additive, zero new YAML properties):
  - `ObjectProvider<InputGuardrail> inputGuardrails` → `inputGuardrails.orderedStream().forEach(builder::inputGuardrail);`
  - `ObjectProvider<OutputStreamGuardrail> outputStreamGuardrails` → `outputStreamGuardrails.orderedStream().forEach(builder::outputStreamGuardrail);`
  - `ObjectProvider<QuotaPolicy> quotaPolicyProvider` → `quotaPolicyProvider.ifUnique(builder::quotaPolicy);`
- Users declare `@Bean @Order(1) InputGuardrail ...`, `@Bean OutputStreamGuardrail ...`, or `@Bean QuotaPolicy ...` and get zero-config wiring into `AgentRuntime` (and HTTP 429 + `Retry-After` in `OpenHuskyAgUiMvcController` automatically!).

---

## 8. Security & Architectural Invariants Checklist

1. **Zero BYOK Bypass**: All guardrails (`InputGuardrail`, `OutputStreamGuardrail`) and `QuotaPolicy` execute inside `AgentLoop` / `ModelStepExecutor` regardless of `RunOptions.llmClient(...)` overrides.
2. **Additive-Only `RunOptions`**: `RunOptions` can ONLY append extra guardrails after `AgentRuntime`'s baseline list; it cannot clear, skip, or disable runtime guardrails, `bufferOutputUntilParallelGuardrailsPass`, or `QuotaPolicy`.
3. **Fail-Closed Everywhere**:
   - Uncaught guardrail exceptions or `null` verdicts abort fail-closed without committing unverified messages.
   - `PARALLEL_TRIPWIRE` returning `Result.Modify` fails closed with `IllegalStateException`.
   - `QuotaPolicy.acquireRun` returning `null` fails closed with `IllegalStateException`.
   - `ToolContext.isReservedAttributeKey` rejects `"openhusky.internal.*"` keys from `RunOptions.toolAttributes` and `ToolContextKey.of(...)`, preventing tenant quota `isSubagent` spoofing.
4. **Zero Leakage & Consistent Persistence**:
   - `BLOCKING` `Modify` runs before `TurnStarted` & `SessionStore`, ensuring raw PII never enters logs, titles, or DB.
   - `PARALLEL_TRIPWIRE` holds `UserMessage` (Staged Commit), holds `EagerToolDispatcher`, and defaults `bufferOutputUntilParallelGuardrailsPass = true`.
   - `OutputStreamGuardrail` rebuilds `ChatResponse` from the exact emitted/rewritten text (`SSE == SessionStore == Next Turn Context`) and strips `ToolCallBlock`s on `Block`.
   - `OtelRunState` records only low-cardinality guardrail/quota metadata (never raw blocked payloads).
5. **Virtual-Thread & JDK 17 Safety**:
   - Zero `synchronized` blocks across blocking I/O or callbacks; all locks are short `ReentrantLock`s.
   - `StepQuotaDecision.Throttle` uses an `AbortSignal`-linked `CountDownLatch` (never uninterruptible `Thread.sleep`).
   - All async tasks route through `runtime.toolExecutor()` / `HuskyExecutors`.
   - Zero JDK 18–21+ APIs; all sealed dispatches use Java 17 `if (x instanceof Sub s) ... else ...`.
6. **ArchUnit & Zero-Dependency Compliance**:
   - Zero new Maven dependencies in any `pom.xml`.
   - All 13 existing ArchUnit guardrail suites remain 100% green.

---

## 9. Phased Implementation Plan

### Phase 1 — Core Contracts, SPIs & `StepInterceptor.Context` (`core/openhusky-core`)
- Add `dev.openhusky.core.guardrail`: `GuardrailDirection`, `GuardrailAction`, `InputGuardrail`, `OutputStreamGuardrail`.
- Add `dev.openhusky.core.quota`: `QuotaExceededException`, `QuotaPolicy`.
- Upgrade `StepInterceptor.Context` to 8-arg record (+ 5-arg compat ctor).
- Add `RunTerminationReason.GUARDRAIL_BLOCKED` & `QUOTA_EXCEEDED`; add `AgentEvent.GuardrailTriggered` & `QuotaExceeded`.
- Reserve `"openhusky.internal."` prefix in `ToolContext.isReservedAttributeKey`.
- Extend `AgentRuntime.Builder` (+ `toBuilder()`), `RunOptions.Builder`, and `EffectiveRunConfig`.

### Phase 2 — Runtime Engine Integration (`core/openhusky-core`)
- Implement package-private `ParallelGuardrailGate` (Staged Commit, FIFO output buffer gate, `EagerToolDispatcher` holdback/release/discard gate, settlement barrier) and `OutputGuardrailPipeline` (multi-guardrail streaming chain, retry reset, `ChatResponse` reconstruction preserving unmodified `ThinkingBlock` signatures & metadata).
- Wire `InputGuardrail` (`BLOCKING` + `PARALLEL_TRIPWIRE`) into `AgentLoop` across `USER_PROMPT`, `FOLLOW_UP`, `STEERING`, and `CONTEXT_INJECT` (including `promptStructured` interaction).
- Wire `OutputStreamGuardrail` & per-step child `AbortSignal.Controller` into `ModelStepExecutor.invokeStepChain` (including `StreamEvent.RetryScheduled` reset and non-streaming provider safeguard).
- Wire `QuotaPolicy` (`acquireRun` pre-`RunStarted`, abortable `checkBeforeStep`, `recordStepUsage` with `TokenEstimator` fallback, `finally { releaseRun }`) into `AgentLoop`, `SubagentTool`, `BackgroundSubagentManager`, and `AgentRuntime.executeIdleWakeup` / `classifyWakeupFailure`.

### Phase 3 — Pure-JDK Built-In Implementations (`core/openhusky-core`)
- Implement `RegexPiiGuardrail` (with GB 11643-1999 ID & Luhn bank card validators + dynamic streaming holdback).
- Implement `KeywordBlocklistGuardrail` (pure Java Aho-Corasick automaton + active-trie-depth zero-overhead holdback).
- Implement `SlidingWindowBatchOutputGuardrail` (`HOLD_UNTIL_VERIFIED` & `OPTIMISTIC_STREAM` + sentence-boundary slicing + `AbortSignal`).
- Implement `InMemoryTenantQuotaPolicy` (per-tenant `ReentrantLock`, injectable `Clock`, concurrency + subagent policy, sliding-window RPM/TPM, daily USD spend).

### Phase 4 — Protocol, Observability, Eval, Harness & Spring Boot Synchronization
- `protocols/openhusky-agui`: `AgUiEventMapper` (`openhusky:guardrail_triggered` w/ `retractedMessageId`, `openhusky:quota_exceeded`), `AgUiHttpProtocol` (`HttpError` headers + `QuotaExceededException -> 429 + Retry-After`), `AgUiJdkHttpSupport`, `AgUiJdkHttpHandler`.
- `protocols/openhusky-a2a`: `A2aTaskRunner` (`GUARDRAIL_BLOCKED -> REJECTED`, `QUOTA_EXCEEDED` / `QuotaExceededException -> FAILED`).
- `protocols/openhusky-otel`: `OtelRunState` lifecycle span events.
- `extensions/openhusky-eval`: `TrajectoryRecorder` lifecycle event recording.
- `openhusky-harness`: `HarnessSessionEventRecorder` termination notices.
- `integrations/openhusky-spring-boot-starter`: `OpenHuskyAutoConfiguration` bean collection, `OpenHuskyAgUiMvcController` & `SpringMvcSseBridge` HTTP 429 + `Retry-After` parity.

---

## 10. Verification & Offline Test Matrix

All tests MUST run **100% offline** (mock/in-memory `LlmProvider`, JDK `HttpServer`, injectable `Clock`) under `./mvnw -B -ntp test` on **both JDK 17 and JDK 21**:

| Deliverable | Test Class / Scope | Mandatory Offline Test Cases |
| :--- | :--- | :--- |
| **1. Core Contracts & BYOK Law** | `GuardrailContractsTest` (`openhusky-core`) | (1) 5-arg `StepInterceptor.Context` compiles & delegates cleanly; 8-arg receives `Principal`, step `AbortSignal`, `turnIndex`; (2) BYOK `RunOptions.llmClient(custom)` STILL enforces runtime `InputGuardrail`, `OutputStreamGuardrail`, and `QuotaPolicy`; (3) `RunOptions` guardrails run *after* runtime guardrails and cannot skip runtime baseline; (4) `AgentRuntime.toBuilder()` preserves guardrails, buffer flag, and `QuotaPolicy`; (5) `ToolContextKey.of("openhusky.internal.isSubagent", ...)` throws `IllegalArgumentException` and untrusted `RunOptions` cannot spoof `isSubagent`. |
| **2. `InputGuardrail` (`BLOCKING` & `PARALLEL_TRIPWIRE`)** | `InputGuardrailTest` (`openhusky-core`) | (1) `BLOCKING` `Modify` sanitizes PII before `TurnStarted`, `SessionStore`, and LLM while preserving `ImageBlock`/`DocumentBlock`/metadata; (2) Chained `BLOCKING` guardrails see prior guardrail's sanitized message; (3) `BLOCKING` `Block` tests all 3 `HistoryPolicy` modes (`OMIT`, `PERSIST_REDACTED`, `PERSIST_REFUSAL_ONLY`), empty vs non-empty `fallbackMessage`, and `GUARDRAIL_BLOCKED`; (4) `PARALLEL_TRIPWIRE` executes concurrently with LLM, delays `UserMessage` persistence (Staged Commit) and commits `User -> Assistant` in exact order on pass; (5) `PARALLEL_TRIPWIRE` blocks mid-stream: aborts step SSE, holds & discards `EagerToolDispatcher` (0 tool executions!), zeroes leaked output when `bufferOutputUntilParallelGuardrailsPass=true` (`retractPrevious=false`), sets `retractPrevious=true` when `false` and deltas emitted; (6) LLM finishes faster than slow `PARALLEL_TRIPWIRE`: settlement barrier waits before committing or running tools; (7) `PARALLEL_TRIPWIRE` returning `Modify` fails closed; (8) Uniform coverage across `USER_PROMPT`, `FOLLOW_UP`, `STEERING`, `CONTEXT_INJECT` (idle/between-turn/mid-turn), and `promptStructured` (throws `StructuredOutputException` with `GUARDRAIL_BLOCKED`, no validation retries). |
| **3. `OutputStreamGuardrail`** | `OutputStreamGuardrailTest` (`openhusky-core`) | (1) Multi-guardrail streaming pipeline (`G_1 -> G_2`) with `Hold` + `Emit` + `Pass(trailing)` / `Rewrite(trailing, finalFull, meta)`; (2) `SSE Output == SessionStore AssistantMessage == Turn 2 ChatRequest message` consistency invariant verified; (3) Real-time `Block` aborts upstream HTTP/mock SSE stream immediately, cancels `EagerToolDispatcher`, emits `GuardrailTriggered(OUTPUT, BLOCK)` + optional `replacementText`, strips `ToolCallBlock`s, terminates with `GUARDRAIL_BLOCKED` (NOT `ABORTED`), and never persists 0-block empty `AssistantMessage`; (4) `StreamEvent.RetryScheduled` closes old session and opens a fresh session with clean buffers (attempt=2); (5) `Channel.THINKING` scanned independently and unmodified `ThinkingBlock.signature` preserved; (6) Non-streaming mock `LlmProvider` (no `TextDelta` emitted) still inspected & enforced; (7) External `runSignal` abort takes precedence over guardrail block (`ABORTED`). |
| **4. `QuotaPolicy`** | `QuotaPolicyTest` (`openhusky-core`) | (1) Pre-run `acquireRun` rejection throws `QuotaExceededException` before `RunStarted` and does NOT call `releaseRun`; (2) `checkBeforeStep -> Throttle` waits and resumes on pass, and wakes up immediately when `AbortSignal` fires (zero dead wait!); (3) `checkBeforeStep -> Deny` emits `AgentEvent.QuotaExceeded` + `RunFinished(MAX_TOKENS, QUOTA_EXCEEDED)`; (4) `recordStepUsage` called with provider usage on normal step AND with `estimated=true, abortedOrBlocked=true` when stream is cut by guardrail/abort with 0 reported tokens; (5) `releaseRun` called unconditionally on `COMPLETED`, `GUARDRAIL_BLOCKED`, `QUOTA_EXCEEDED`, `ABORTED`, `SUSPENDED_WAITING_APPROVAL`, and `ERROR`; (6) `SubagentTool` (sync & async `BackgroundSubagentManager`) and `ScheduleDispatcher` idle wakeups share tenant ledger with `isSubagent`/`parentRunId`/`triggerSource`; (7) `ScheduleDispatcher` retries transiently on `QuotaExceededException`. |
| **5. Pure-JDK Built-Ins** | `BuiltInGuardrailsAndQuotaTest` (`openhusky-core`) | (1) `RegexPiiGuardrail`: redacts/blocks CN mobile, valid GB-11643-1999 CN ID (ignores invalid checksum), email, Luhn-valid bank card (ignores non-Luhn order ID), `sk-*` & `Bearer` keys — including **1-char-at-a-time SSE chunking** (zero partial PII leak!); (2) `KeywordBlocklistGuardrail`: AC automaton matches/masks/blocks multi-keyword dictionary across split SSE chunks (`"se"+"cr"+"et"`) with zero holdback delay on benign text; (3) `SlidingWindowBatchOutputGuardrail`: verifies `chunkSize`, `overlapChars` boundary catch, sentence-boundary slicing, `HOLD_UNTIL_VERIFIED` vs `OPTIMISTIC_STREAM` (`retractPrevious=true`), and `AbortSignal` cancellation; (4) `InMemoryTenantQuotaPolicy`: deterministic `Clock` tests for concurrent run cap, subagent concurrency exemption + shared RPM/TPM/daily-USD accounting, sliding-window expiration & exact `retryAfter`, daily UTC rollover, and high-concurrency virtual-thread stress test. |
| **6. Protocol / OTel / Eval / Harness / Spring Boot** | `AgUiGuardrailAndQuotaTest`, `A2aGuardrailTest`, `OtelGuardrailTest`, `EvalGuardrailTest`, `OpenHuskyAutoConfigurationTest`, `OpenHuskyAgUiMvcControllerTest` | (1) `AgUiEventMapper` maps `GuardrailTriggered` (closing open text & setting `retractedMessageId` on `retractPrevious=true`) and `QuotaExceeded`; (2) Both `AgUiJdkHttpHandler` and `OpenHuskyAgUiMvcController` return **HTTP 429 + `Retry-After` header** on pre-run `QuotaExceededException` (on both `/run` and `/approve`); (3) `A2aTaskRunner` maps `GUARDRAIL_BLOCKED -> REJECTED` and `QUOTA_EXCEEDED -> FAILED`; (4) `OtelRunState` emits span events without raw payload leakage; (5) `TrajectoryRecorder` records lifecycle events; (6) Spring Boot auto-wires `@Bean InputGuardrail`, `OutputStreamGuardrail`, and `QuotaPolicy` into `AgentRuntime`. |
| **7. Guardrails & JDK 17/21** | Full `./mvnw -B -ntp test` | All 19 reactor modules and all 13 ArchUnit guardrail suites pass cleanly on JDK 17 and JDK 21. |

---

## 11. Recommended Defaults & Open Decisions for Sign-Off

Every design choice above has a concrete, safe default; four minor boundary choices are highlighted here for quick sign-off before implementation:

1. **`InMemoryTenantQuotaPolicy` Subagent Concurrency Counting (§7.4)**:
   - *Recommended Default*: `countSubagentsTowardConcurrency = false` (subagents still count toward tenant RPM, TPM, and daily USD spend, and may have an optional separate `maxConcurrentSubagentRuns` cap). This prevents `maxConcurrentRuns = 1` from self-deadlocking synchronous `SubagentTool` delegation.
2. **A2A `GUARDRAIL_BLOCKED` Task State Mapping (§3.5)**:
   - *Recommended Default*: Map `RunTerminationReason.GUARDRAIL_BLOCKED` to `A2aTaskState.REJECTED` (which already exists in `A2aTaskState.java:19`) with the safe refusal `finalText()` as the status message, rather than `COMPLETED`.
3. **`OutputStreamGuardrail` Block During `Channel.THINKING` (§5.3)**:
   - *Recommended Default*: Emit `replacementText` on `Channel.TEXT` (as the user-visible refusal answer) and discard all prior thinking/text/tool calls in that step.
4. **Guardrail Uncaught Exception Policy (§4.3 & §5.2)**:
   - *Recommended Default*: **Fail-Closed** at the kernel level (uncaught runtime exceptions terminate the run with `RunError` and never persist unverified input/output); callers wanting fail-open on remote moderation API timeouts handle errors inside their guardrail or set `SlidingWindowBatchOutputGuardrail.Builder.failOpen(true)`.
