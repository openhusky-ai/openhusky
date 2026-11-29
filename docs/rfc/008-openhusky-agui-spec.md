# RFC-008: `openhusky-agui` — Pure JDK 21 AG-UI v1.0 Protocol Adapter

- **Status**: Approved for Implementation
- **Module**: `openhusky-agui` (new Maven module depending ONLY on `openhusky-core`, `jackson-databind`, `slf4j-api`)
- **Spec Alignment**: AG-UI v1.0 open protocol (`docs.ag-ui.com`)
- **Non-Negotiable Constraints**: Pure JDK 21 LTS (Virtual Threads, `record`, `sealed interface`, built-in `jdk.httpserver`), zero Spring, zero Jakarta/Javax Servlet API, zero Netty, zero Project Reactor, zero JDBC.

---

## 1. Module & Maven Layout

1. Register `<module>openhusky-agui</module>` in root `pom.xml` (after `openhusky-mcp`, before `openhusky-examples`) and add `dev.openhusky:openhusky-agui:${project.version}` in `<dependencyManagement>`.
2. `openhusky-agui/pom.xml`:
   - Dependencies:
     - `dev.openhusky:openhusky-core` (compile)
     - `com.fasterxml.jackson.core:jackson-databind` (compile)
     - `org.slf4j:slf4j-api` (compile)
     - `org.junit.jupiter:junit-jupiter` (test)
     - `ch.qos.logback:logback-classic` (test)
     - `com.tngtech.archunit:archunit-junit5` (test — for `AgUiArchitectureGuardrailTest` enforcing zero Spring / Servlet / Netty / Reactor / JDBC!)
3. Package: `dev.openhusky.agui`

---

## 2. File & Component Specification

### 2.1 `AgUiEventType`
Standard AG-UI v1.0 event discriminator strings:
- Lifecycle: `RUN_STARTED`, `RUN_FINISHED`, `RUN_ERROR`, `STEP_STARTED`, `STEP_FINISHED`
- Text Messages: `TEXT_MESSAGE_START`, `TEXT_MESSAGE_CONTENT`, `TEXT_MESSAGE_END`
- Reasoning (AG-UI v1.0): `REASONING_START`, `REASONING_MESSAGE_START`, `REASONING_MESSAGE_CONTENT`, `REASONING_MESSAGE_END`, `REASONING_END`
- Tool Calls: `TOOL_CALL_START`, `TOOL_CALL_ARGS`, `TOOL_CALL_END`, `TOOL_CALL_RESULT`
- State & Messages Sync: `STATE_SNAPSHOT`, `STATE_DELTA`, `MESSAGES_SNAPSHOT`
- Extensibility: `CUSTOM`

### 2.2 `JsonPatchOp`
Minimal RFC 6902 JSON Patch operation record:
```java
public record JsonPatchOp(String op, String path, Object value) {
    public static JsonPatchOp add(String path, Object value) { return new JsonPatchOp("add", path, value); }
    public static JsonPatchOp replace(String path, Object value) { return new JsonPatchOp("replace", path, value); }
    public static JsonPatchOp remove(String path) { return new JsonPatchOp("remove", path, null); }

    /** RFC 6901 JSON Pointer segment escaping (~ -> ~0, / -> ~1). */
    public static String escapeSegment(String segment) { ... }
    public static String pointer(String... segments) { ... }
}
```
Note: `remove` omits `"value"` during JSON serialization (`@JsonInclude(NON_NULL)` on `AgUiSseCodec`'s dedicated mapper or custom serialization).

### 2.3 `AgUiEvent`
Sealed interface with base accessors `AgUiEventType type()`, `long timestamp()` (Unix epoch milliseconds), and optional `Map<String, Object> metadata()`.
Concrete immutable `record`s matching AG-UI v1.0 JSON field names:
1. `RunStarted(String threadId, String runId, long timestamp, Map<String, Object> metadata)`
2. `RunFinished(String threadId, String runId, String outcome, Object result, Map<String, Object> usage, long timestamp, Map<String, Object> metadata)` (`outcome` defaults to `"success"`)
3. `RunError(String message, String code, long timestamp, Map<String, Object> metadata)`
4. `StepStarted(String stepName, long timestamp, Map<String, Object> metadata)`
5. `StepFinished(String stepName, long timestamp, Map<String, Object> metadata)`
6. `TextMessageStart(String messageId, String role, long timestamp, Map<String, Object> metadata)` (`role` defaults to `"assistant"`)
7. `TextMessageContent(String messageId, String delta, long timestamp, Map<String, Object> metadata)`
8. `TextMessageEnd(String messageId, long timestamp, Map<String, Object> metadata)`
9. `ReasoningStart(String messageId, long timestamp, Map<String, Object> metadata)`
10. `ReasoningMessageStart(String messageId, String role, long timestamp, Map<String, Object> metadata)` (`role` fixed `"reasoning"`)
11. `ReasoningMessageContent(String messageId, String delta, long timestamp, Map<String, Object> metadata)`
12. `ReasoningMessageEnd(String messageId, long timestamp, Map<String, Object> metadata)`
13. `ReasoningEnd(String messageId, long timestamp, Map<String, Object> metadata)`
14. `ToolCallStart(String toolCallId, String toolCallName, String parentMessageId, long timestamp, Map<String, Object> metadata)`
15. `ToolCallArgs(String toolCallId, String delta, long timestamp, Map<String, Object> metadata)`
16. `ToolCallEnd(String toolCallId, long timestamp, Map<String, Object> metadata)`
17. `ToolCallResult(String messageId, String toolCallId, String content, String role, long timestamp, Map<String, Object> metadata)` (`role` defaults to `"tool"`)
18. `StateSnapshot(Map<String, Object> snapshot, long timestamp, Map<String, Object> metadata)`
19. `StateDelta(List<JsonPatchOp> delta, long timestamp, Map<String, Object> metadata)`
20. `MessagesSnapshot(List<Map<String, Object>> messages, long timestamp, Map<String, Object> metadata)`
21. `Custom(String name, Object value, long timestamp, Map<String, Object> metadata)`

Wire serialization MUST emit `"type": "<EVENT_TYPE>"` at top level, omit `null` / empty optional fields (`metadata` omitted if empty), and serialize cleanly via `AgUiSseCodec`.

### 2.4 `AgUiRunInput`
Immutable record representing AG-UI `RunAgentInput`:
```java
public record AgUiRunInput(
        String threadId,
        String runId,
        Map<String, Object> state,
        List<InputMessage> messages,
        List<Map<String, Object>> tools,
        List<Map<String, Object>> context,
        Map<String, Object> forwardedProps
)
```
- `InputMessage(String id, String role, Object content)` where `content` can be either a plain `String` or a `List<Map<String, Object>>` of multimodal parts (supporting `{"type":"text","text":"..."}` and `{"type":"binary"|"image", "mimeType":..., "data":..., "url":...}` / OpenAI-style `image_url`).
- Static parser: `AgUiRunInput.fromJson(String json)`.
- Helper `Optional<Message.UserMessage> extractLatestUserMessage()`: extracts the last `"user"` message in `messages` and converts it cleanly into `Message.UserMessage` (preserving both `TextBlock` and `ImageBlock`s!).
- Helper `String effectiveThreadId()`: returns `threadId` if non-blank, else generates a UUID.
- Helper `String effectiveRunId()`: returns `runId` if non-blank, else generates a UUID.

### 2.5 `AgUiEventMapper`
Stateful per-run mapper (`public final class AgUiEventMapper`) translating each `AgentEvent` into 0..N spec-compliant `AgUiEvent`s while strictly enforcing AG-UI open/close invariants:
- Constructor: `AgUiEventMapper(String threadId, String runId)` (if `runId` is null, adopts `AgentEvent`'s runId).
- `public List<AgUiEvent> map(AgentEvent event)`:
  - `RunStarted` -> emits `RUN_STARTED(threadId, effectiveRunId, ts)`.
  - `StepStarted` -> closes any open reasoning/text/step (`STEP_FINISHED`), opens `STEP_STARTED("step-" + stepIndex)`.
  - `ThinkingDelta` -> closes any open text message; if no reasoning block is open, opens `REASONING_START(rId)` + `REASONING_MESSAGE_START(rId, "reasoning")`; emits `REASONING_MESSAGE_CONTENT(rId, delta)`.
  - `TextDelta` -> closes any open reasoning block (`REASONING_MESSAGE_END` + `REASONING_END`); if no text message is open, opens `TEXT_MESSAGE_START(msgId, "assistant")`; emits `TEXT_MESSAGE_CONTENT(msgId, delta)`.
  - `ToolCallDelta` -> closes any open reasoning/text blocks; tracks active `toolCallId`: on first sight emits `TOOL_CALL_START(callId, toolName, lastAssistantMessageId)`; if `argumentsDelta` non-empty emits `TOOL_CALL_ARGS(callId, argumentsDelta)`. Marks `streamedToolCalls.add(callId)`.
  - `ToolCallStarted` -> closes any open reasoning/text blocks; if `toolCallId` was NOT already streamed via `ToolCallDelta`, emits `TOOL_CALL_START(callId, toolName, lastAssistantMessageId)` + (if `argumentsJson` non-empty) `TOOL_CALL_ARGS(callId, argumentsJson)`; then closes `TOOL_CALL_END(callId)` (if not already closed).
  - `ToolCallFinished` -> ensures `TOOL_CALL_END(callId)` was emitted if missed, then emits `TOOL_CALL_RESULT(UUID, callId, outputPreview, "tool", ts, detailsMetadata)` (putting `isError`, `durationMs`, and `details` into `metadata`).
  - `StateDelta(namespace, patch)` -> emits `STATE_DELTA` with RFC 6902 ops:
    - For each `(k, v)` in `patch`:
      - Path: `JsonPatchOp.pointer(namespace, k)` (escaped per RFC 6901)
      - If `v == null`: `JsonPatchOp.remove(path)`
      - Else: `JsonPatchOp.add(path, v)` (RFC 6902 `add` creates or replaces an object member idempotently!)
  - `RunError` -> closes all open reasoning/text/tool/step blocks, emits `RUN_ERROR(message, causeClassName)`.
  - `RunFinished` -> closes all open reasoning/text/tool/step blocks, emits `RUN_FINISHED(threadId, effectiveRunId, outcome, null, usageMap)` (where `outcome` is `"error"` for `ERROR`, `"aborted"` for `ABORTED`, else `"success"`).
  - Husky-specific events -> emitted as `AgUiEvent.Custom`:
    - `ApprovalRequested` -> `CUSTOM("openhusky:approval_requested", {approvalId, toolCallId, toolName, argumentsJson, reason})`
    - `ApprovalResolved` -> `CUSTOM("openhusky:approval_resolved", {approvalId, toolName, approved, reason})`
    - `ToolCallProgress` -> `CUSTOM("openhusky:tool_progress", {toolCallId, toolName, message})`
    - `SteeringApplied` -> `CUSTOM("openhusky:steering_applied", {steeringText, skippedToolsCount})`
    - `CompactionApplied` -> `CUSTOM("openhusky:compaction_applied", {messagesBefore, messagesAfter})`
    - `ModelChanged` -> `CUSTOM("openhusky:model_changed", {providerId, modelId, reasoningEffort})`
    - `DoomLoopDetected` -> `CUSTOM("openhusky:doom_loop_detected", {toolName, consecutiveCount, action})`
    - `TurnStarted` / `TurnFinished` -> no-op (already bracketed by `RUN_*` / `STEP_*` / `TEXT_MESSAGE_*`).

### 2.6 `AgUiSseCodec`
- `public final class AgUiSseCodec`:
  - Uses dedicated static `ObjectMapper` configured with `JsonInclude.Include.NON_NULL` (does NOT mutate `ProviderConfig.sharedObjectMapper()`!).
  - `public static String encodeJson(AgUiEvent event)` -> single-line JSON string with `"type"` discriminator.
  - `public static String encodeSseFrame(AgUiEvent event)` -> `"data: " + encodeJson(event) + "\n\n"`.
  - `public static void readSseStream(InputStream stream, AbortSignal signal, Consumer<JsonNode> onEvent)` -> reuses `SseReader.read(...)` to parse AG-UI SSE frames cleanly (useful for Java clients and E2E tests!).

### 2.7 `AgUiApprovalBroker`
Lightweight HITL approval coordinator (`public final class AgUiApprovalBroker implements ApprovalDecision.Handler`):
- Stores pending approvals in `ConcurrentHashMap<String, CompletableFuture<ApprovalDecision>>` keyed by `approvalId`.
- Configurable `approvalTimeout` (default `Duration.ofMinutes(5)`).
- `requestApproval(ApprovalDecision.Request req)`: blocks the calling Virtual Thread awaiting `resolve(approvalId, decision)` (or timeout -> returns `ApprovalDecision.reject("Approval timed out")`).
- `public boolean resolve(String approvalId, ApprovalDecision decision)`: completes the pending future and returns `true` if found, `false` otherwise.
- `public boolean hasPending(String approvalId)` / `public int pendingCount()`.

### 2.8 `AgUiRunner`
Framework-agnostic execution bridge (`public final class AgUiRunner`):
- Builder: `AgUiRunner.builder(AgentRuntime runtime)`
  - `.emitInitialStateSnapshot(boolean)` (default `true`)
  - `.principalResolver(Function<AgUiRunInput, Principal>)` (defaults to reading `forwardedProps.principalId` or `Principal.anonymous()`)
  - `.approvalBroker(AgUiApprovalBroker)` (optional; stored for convenience by HTTP handlers)
- Tracks active sessions in `ConcurrentHashMap<String, AgentSession>` by `threadId` so mid-run control actions work cleanly:
  - `public RunResult run(AgUiRunInput input, AbortSignal signal, Consumer<AgUiEvent> sink)`:
    - Opens/reuses `AgentSession` for `threadId`.
    - Extracts latest user message (throwing `IllegalArgumentException` if none present).
    - Instantiates `AgUiEventMapper(threadId, runId)`.
    - Registers `signal.onAbort(...)` to call `session.abort(signal.reason())`.
    - When `RunStarted` is mapped and `emitInitialStateSnapshot` is `true` and `!session.projectedState().isEmpty()`, emits `STATE_SNAPSHOT(projectedState)` immediately after `RUN_STARTED`!
    - Runs `session.prompt(userMessage, agentEvent -> mapper.map(agentEvent).forEach(sink))`.
    - Cleans up active session entry and abort registration in `finally`.
  - `public boolean steer(String threadId, String instruction)` -> finds active session and calls `session.steer(instruction)`.
  - `public boolean abort(String threadId, String reason)` -> finds active session and calls `session.abort(reason)`.
  - `public boolean approve(String approvalId, ApprovalDecision decision)` -> delegates to configured `AgUiApprovalBroker` (returns `false` if none configured).

### 2.9 `AgUiJdkHttpHandler`
Zero-dependency `com.sun.net.httpserver.HttpHandler` adapter (`public final class AgUiJdkHttpHandler implements HttpHandler`):
- Factory: `AgUiJdkHttpHandler.of(AgUiRunner runner)` / `AgUiJdkHttpHandler.builder(AgUiRunner runner).corsAllowOrigin("*").build()`.
- Routes (relative to mounted context path, e.g., `/ag-ui`):
  - `OPTIONS *` -> `204 No Content` with CORS headers (`Access-Control-Allow-Origin`, `Access-Control-Allow-Methods: POST, OPTIONS`, `Access-Control-Allow-Headers: Content-Type, Authorization, Accept`).
  - `POST` on base path (`""`, `"/"`, or `"/run"`):
    - Parses `AgUiRunInput` JSON body.
    - Sets `Content-Type: text/event-stream; charset=utf-8`, `Cache-Control: no-cache`, `Connection: keep-alive`, CORS headers, and `sendResponseHeaders(200, 0)`.
    - Streams every `AgUiEvent` via `AgUiSseCodec.encodeSseFrame(event)` + `flush()` (protected by a `ReentrantLock` for virtual-thread write safety).
    - If client disconnects (`IOException` on write), immediately triggers `AbortSignal` to cancel the underlying `AgentSession`!
  - `POST /steer` -> JSON `{"threadId":"...","instruction":"..."}` -> `200 {"accepted": true/false}`
  - `POST /abort` -> JSON `{"threadId":"...","reason":"..."}` -> `200 {"aborted": true/false}`
  - `POST /approve` -> JSON `{"approvalId":"...","decision":"APPROVE_ONCE"|"APPROVE_SESSION"|"REJECT","reason":"..."}` -> `200 {"resolved": true/false}`
  - Invalid JSON -> `400 Bad Request`; unknown method/path -> `404` / `405`.

---

## 3. Documentation, Guardrails & Verification Plan

1. Add `openhusky-agui/README.md` and `openhusky-agui/AGENTS.md`.
2. Add `AgUiArchitectureGuardrailTest` (ArchUnit) enforcing zero Spring, Jakarta/Javax Servlet, Netty, Reactor, LangGraph4j, or JDBC/SQLite imports in `openhusky-agui`.
3. Unit & E2E Tests:
   - `AgUiEventMapperTest`: full lifecycle state machine tests (reasoning open/close, text open/close, streaming vs non-streaming tool call dedup, RFC 6902 JSON Patch including `null -> remove` and `~`/`/` escaping, error closing, `CUSTOM` event mapping).
   - `AgUiSseCodecAndInputTest`: JSON/SSE round-trip via `AgUiSseCodec`, `AgUiRunInput` parsing (text + multimodal images).
   - `AgUiHttpEndToEndTest`: real JDK `HttpServer` + `AgUiJdkHttpHandler` + `java.net.http.HttpClient`:
     1. Full SSE streaming sequence (`RUN_STARTED`, `STATE_SNAPSHOT`, `STEP_STARTED`, `REASONING_*`, `TOOL_CALL_*`, `TOOL_CALL_RESULT`, `STATE_DELTA`, `TEXT_MESSAGE_*`, `STEP_FINISHED`, `RUN_FINISHED`);
     2. Concurrent HITL approval via `POST /ag-ui/approve` unblocking a paused sensitive tool;
     3. Mid-run `POST /ag-ui/steer` and `POST /ag-ui/abort`.
4. Full Maven build on JDK 21 across all 8 reactor modules (`parent` + `openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`, `openhusky-core`, `openhusky-mcp`, `openhusky-agui`, `openhusky-examples`): 100% PASS, 0 failures, 0 errors.
