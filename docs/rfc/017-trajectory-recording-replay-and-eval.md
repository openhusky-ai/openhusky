# RFC-017: Lossless Trajectory Recording, Fail-Closed Replay, Chaos Fault Injection & OTel GenAI 2025-2026 Unification

- **Status**: Implemented
- **Target Modules**: `openhusky-otel`, `extensions/openhusky-eval` (`dev.openhusky:openhusky-eval`), `openhusky-bom`
- **Compatibility**: Java 17+ (`--release 17`, native Virtual Threads on JDK 21+ via `HuskyExecutors`), 100% backward-compatible with existing `openhusky-otel` public constructors/APIs, zero new third-party dependencies.

---

## 1. Motivation & Dual-Plane Architecture

Production AI agents face two distinct observability and quality needs that conflict if forced into a single storage plane:

1. **Telemetry Plane (`openhusky-otel`)**: Real-time distributed tracing (`invoke_agent`, `chat`, `execute_tool`) exported to Jaeger/Tempo/Datadog/Grafana. Must remain **bounded** (default 4,096 chars per captured attribute), **PII-safe by default** (`NO_CONTENT`), and aligned with the **OpenTelemetry GenAI 2025-2026 Semantic Conventions** (`parts[]` structured messages, `gen_ai.system_instructions`, `gen_ai.tool.definitions`, `gen_ai.client.inference.operation.details` events, and `gen_ai.truncated`).
2. **Trajectory & Evaluation Plane (`extensions/openhusky-eval`)**: Lossless, append-only JSONL cassettes storing the exact rendered `ChatRequest` (post dynamic `systemPrompt`, post `ContextPipeline` compaction, post tool-visibility filtering), `ChatResponse`, full `ToolResult` (including `null`-preserving `stateDelta` deletions), approval decisions, and RFC-016 timings — enabling **100% offline fail-closed regression replay**, **chaos fault injection**, **ATIF v1.2 / OpenAI RL rollout export**, and **`pass@k` / `pass^k` evaluation**.

**Zero-Coupling Unification (`_ref` + `TraceContextSupplier`)**:
- `openhusky-otel` and `extensions/openhusky-eval` have **zero compile-time dependency on each other** (enforced by `OtelArchitectureGuardrailTest` and `EvalArchitectureGuardrailTest`).
- `openhusky-otel` attaches `openhusky.trajectory.uri` and `openhusky.trajectory.id` to `invoke_agent` spans via an optional `Function<String, String> trajectoryUriResolver` (`runId -> URI`).
- `extensions/openhusky-eval` captures `TraceContext(traceId, spanId, sampled)` via a pure-Java `@FunctionalInterface TraceContextSupplier`, enabling tail-based recording (`TrajectoryFilter.errorsOrSampled()`) and bi-directional correlation between OTel traces and lossless JSONL cassettes.

---

## 2. Part A — Targeted OTel GenAI 2025-2026 Upgrade (`openhusky-otel`)

### 2.1 `OpenHuskyOtelConfig`

- Introduces `ContentCaptureMode`:
  - `NO_CONTENT` (default, PII-safe): omits prompts, completions, and tool arguments/results.
  - `SPAN_ONLY`: attaches bounded OTel GenAI JSON structures on `chat` spans (`gen_ai.system_instructions`, `gen_ai.tool.definitions`, `gen_ai.input.messages`, `gen_ai.output.messages`) and `execute_tool` spans (`gen_ai.tool.call.arguments`, `gen_ai.tool.call.result`), plus `gen_ai.truncated = true` whenever any value is clipped.
  - `EVENT_ONLY`: keeps `chat` and `execute_tool` span attributes lean and emits a `gen_ai.client.inference.operation.details` span event on `chat` spans carrying those bounded JSON fields (plus `gen_ai.truncated = true` on the event when clipped).
  - `SPAN_AND_EVENT`: emits both span attributes and `gen_ai.client.inference.operation.details` events.
- Preserves 100% backward compatibility:
  - Existing 4-arg constructor `OpenHuskyOtelConfig(agentName, captureContent, recordLifecycleSpanEvents, emitLegacyGenAiSystem)` maps `captureContent=true` → `SPAN_ONLY` and `false` → `NO_CONTENT`.
  - `Builder#captureContent(boolean)` maps identically.
  - Adds `Builder#contentCaptureMode(ContentCaptureMode)`, `Builder#maxCapturedChars(int)` (default `4096`), and `Builder#trajectoryUriResolver(Function<String, String>)`.

### 2.2 `OtelGenAiContentMapper` (`parts[]` Serialization)

Maps OpenHusky domain types cleanly into OTel GenAI JSON arrays:
- `gen_ai.system_instructions`: `[{"type":"text","content":"..."}]`
- `gen_ai.tool.definitions`: `[{"type":"function","name":"...","description":"...","parameters":{...}}]`
- `gen_ai.input.messages` / `gen_ai.output.messages`: `[{"role":"...","parts":[...],"finish_reason":"..."}]`
  - `ContentBlock.TextBlock` → `{"type":"text","content":"..."}`
  - `ContentBlock.ThinkingBlock` → `{"type":"reasoning","content":"..."}`
  - `ContentBlock.ToolCallBlock` → `{"type":"tool_call","id":"...","name":"...","arguments":...}`
  - `ContentBlock.ToolResultBlock` → `{"type":"tool_call_response","id":"...","name":"...","response":...}`
  - `ContentBlock.ImageBlock` → `{"type":"uri","modality":"image","uri":"..."}` or `{"type":"blob","modality":"image","mime_type":"...","content":"..."}`

---

## 3. Part B — `extensions/openhusky-eval` (`dev.openhusky:openhusky-eval`)

### 3.1 Lossless Trajectory Model, Redaction & Tail-Based Recording

- **Model**: Immutable `TrajectoryCassette` (`schemaVersion: "openhusky-cassette-v1"`), `RecordedStep`, `RecordedRequest`, `RecordedToolCall`, `RecordedLifecycleEvent`, `ApprovalOutcome` (`AUTO_ALLOWED`, `APPROVED`, `APPROVED_MODIFIED`, `DENIED`), and `TraceContext`.
- **Codec (`TrajectoryCodec`)**: Uses a private `.copy()` of `SessionJsonCodec.sharedObjectMapper()` with `JsonInclude.Include.ALWAYS` and `ResponseFormat` MixIn so polymorphic `Message`, `ContentBlock`, `ResponseFormat`, and explicit `null` values in `ToolResult.stateDelta` round-trip losslessly.
- **Sinks (`TrajectorySink`)**:
  - `InMemoryTrajectorySink` (thread-safe via `ReentrantLock`)
  - `JsonlFileTrajectorySink` (append-only UTF-8 JSONL, `ReentrantLock`-guarded, flush-per-line crash safety)
- **Redaction (`TrajectoryRedactor`)**: `DefaultSensitiveKeyRedactor` is enabled by default and recursively replaces values of sensitive keys (`api_key`, `token`, `access_token`, `password`, `secret`, `authorization`, `cookie`, `private_key`, etc.) with `[REDACTED]` while preserving explicit `null` deletions in `stateDelta`. Opt out explicitly with `TrajectoryRedactor.noop()`.
- **Tail-Based Sampling (`TrajectoryFilter`)**: `TrajectoryRecorder` buffers per-run state in memory, unconditionally releases it on `RunFinished`, applies redaction, and evaluates `TrajectoryFilter` (`all()`, `errorsOnly()`, `errorsOrSlow(Duration)`, `errorsOrSampled()`) before writing to the sink.
- **Session Importer (`SessionTrajectoryImporter`)**: Converts any existing `openhusky-session` active branch (`List<SessionEntry>`) into a seed `TrajectoryCassette`.

### 3.2 Fail-Closed Replay & Chaos Fault Injection

- **`CanonicalJson`**: Recursively sorts JSON object keys and strips configurable volatile field paths (e.g. `"timestamp"`, `"meta.request_id"`, `"idempotencyKey"`), avoiding brittle exact-string mismatches on dynamic parameters.
- **`ReplayToolInterceptor`**:
  - Indexes recorded tool calls (using `effectiveArgumentsJson` when modified by HITL approval, skipping `DENIED` calls) into per-key FIFO queues (`(toolName, canonicalArgs) -> Deque<StubEntry>`).
  - Replays full `ToolResult` including `content`, `isError`, `stateNamespace`, null-preserving `stateDelta`, and `details` without ever invoking the real `AgentTool`.
  - **Fail-Closed by default**:
    - `ReplayMissPolicy.FAIL_CLOSED_THROW`: throws `ReplayMissException` containing a structured expected-vs-actual diff.
    - `ReplayMissPolicy.FAIL_CLOSED_ERROR`: returns deterministic `ToolResult.error(...)` without executing the real tool.
    - Explicit opt-in `allowPassthrough(String... toolNames)` allows only explicitly whitelisted read-only/pure tools to reach real execution.
- **`FaultInjector` / `FaultRule`**: Deterministic pre-execution chaos hooks matching `(toolName, callIndex)` for `delay(Duration)` (abort-aware via `AbortSignal`), `returnError`, `throwException`, `abort`, and custom actions.
- **`ReplayLlmProvider`**: Offline deterministic `LlmProvider` replaying recorded `ChatResponse`s in step order and emitting synthetic `StreamEvent`s (`ThinkingDelta`, `TextDelta`, `ToolCallStart`/`Delta`/`End`, `UsageDelta`, `Done`) so RFC-016 `eagerToolExecution(true)` and streaming cancellation can be tested without any network calls.

### 3.3 Standard Exporters, Assertions & `pass@k` / `pass^k` Eval Runner

- **`AtifTrajectoryExporter`**: Exports `TrajectoryCassette` → **ATIF v1.2** (`schema_version: "ATIF-v1.2"`, `session_id`, `agent`, `steps[]` with `source`, `message`, `reasoning_content`, `tool_calls`, `observation.results[].source_call_id`, `metrics`, `final_metrics`, and `extra` carrying `openhusky_run_id`, `trace_id`, `span_id`, `termination_reason`, `state_delta`, `final_state`).
- **`OpenAiJsonlTrajectoryExporter`**: Exports standard multi-turn OpenAI Chat/Tool JSONL (`messages`, `tools`, `metadata`) in both:
  - `FINAL_TURN`: single record from the final step's rendered context + final assistant reply;
  - `PER_STEP`: one record per reasoning step, preserving exact post-compaction context boundaries for SFT/RL pipelines (RELAX / verl).
- **`TrajectoryAssertions`**: Zero-JUnit-dependency assertions (`ToolMatchMode.EXACT` / `IN_ORDER` / `ANY_ORDER` with ignored volatile paths, `assertNeverCalled`, `assertTerminationReason`, `assertMaxSteps`, `assertMaxTotalTokens`, `assertFinalStateContains`).
- **`EvalRunner` & `TrajectoryGrader`**: Executes each `EvalCase` across `k` trials (sequentially or in parallel via `HuskyExecutors`) and reports `passAtK` (`pass@k`), `passPowerK` (`pass^k`), `passRate`, `averageScore`, and per-trial diagnostics.

---

## 4. Architecture & Guardrails

- Registered in root `pom.xml` (`<module>extensions/openhusky-eval</module>`) and `openhusky-bom/pom.xml` (16 BOM modules, 19 reactor modules total).
- `EvalArchitectureGuardrailTest` enforces that `dev.openhusky.eval..` depends strictly on `openhusky-core` (and transitively `openhusky-ai` / `openhusky-session` / Jackson / SLF4J) — zero OpenTelemetry, Spring, Reactor, Netty, JDBC, Servlet, JUnit, or sibling extensions.
- `OtelArchitectureGuardrailTest` enforces that `dev.openhusky.otel..` never depends on `dev.openhusky.eval..`.
