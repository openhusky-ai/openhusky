# AG-UI v1.0 Streaming (`openhusky-agui`)

`openhusky-agui` adapts `openhusky-core` to the open [AG-UI v1.0](https://docs.ag-ui.com) Server-Sent Events (SSE) protocol using standard JDK 17+ APIs (with automatic JDK 21+ Virtual Threads)—without Spring, Jakarta Servlet, Netty, or Project Reactor dependencies.

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-agui</artifactId>
    <version>0.6.0</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-agui:0.6.0")
```

:::

---

## `AgentEvent` to `AgUiEvent` Protocol Mapping

`AgUiEventMapper` (`dev.openhusky.agui.AgUiEventMapper`) is a stateful per-run translator guarded by `ReentrantLock` that enforces strict AG-UI v1.0 open/close bracketing invariants (closing open reasoning blocks before text blocks, and closing all open blocks before `STEP_FINISHED`, `RUN_ERROR`, or `RUN_FINISHED`):

| `AgentEvent` (`openhusky-core`) | Emitted `AgUiEvent` (`openhusky-agui`) | Notes & Payload Details |
|---|---|---|
| `RunStarted` | `RUN_STARTED` | Followed by `STATE_SNAPSHOT` when `AgUiRunner.emitInitialStateSnapshot` is `true` and projected state is non-empty. |
| `StepStarted` | `STEP_STARTED` (`step-<stepIndex>`) | Automatically closes any open reasoning, text, tool call, or prior step first. |
| `StepFinished` | `STEP_FINISHED` *(buffered until step boundary)* | Attaches `metadata.contextTokens` and `metadata.usage`. |
| `ThinkingDelta` | `REASONING_START`, `REASONING_MESSAGE_START`, `REASONING_MESSAGE_CONTENT` | Opens reasoning brackets lazily on the first non-empty delta. |
| `TextDelta` | `TEXT_MESSAGE_START`, `TEXT_MESSAGE_CONTENT` | Closes any open reasoning block; opens assistant text message lazily. |
| `ToolCallDelta` | `TOOL_CALL_START`, `TOOL_CALL_ARGS` | Closes open reasoning/text; links `parentMessageId` to last assistant message. |
| `ToolCallStarted` | `TOOL_CALL_START`, `TOOL_CALL_ARGS`, `TOOL_CALL_END` | Emits `START` + `ARGS` if not already streamed, then `TOOL_CALL_END`. |
| `ToolCallFinished` | (`TOOL_CALL_END`), `TOOL_CALL_RESULT` | Includes `metadata.toolName`, `metadata.isError`, `metadata.durationMs`, and `metadata.details` (rich UI payload excluded from LLM tokens). |
| `StateDelta` | `STATE_DELTA` | Converts each entry in `patch` to RFC 6902 `JsonPatchOp` under `/<namespace>/<key>` (`null` value → `"remove"`, non-null → `"add"`). |
| `RunError` | `RUN_ERROR` | Closes all open blocks; sets `code` to exception class name. |
| `RunFinished` | `RUN_FINISHED` | Closes all open blocks; sets `outcome` (`success` / `error` / `aborted`), `usage`, `metadata.terminationReason`, `metadata.contextTokens`, `metadata.durationMs`. |
| `ApprovalRequested` | `CUSTOM` (`openhusky:approval_requested`) | `value`: `{ approvalId, toolCallId, toolName, argumentsJson, reason }`. |
| `ApprovalResolved` | `CUSTOM` (`openhusky:approval_resolved`) | `value`: `{ approvalId, toolName, approved, reason, modified, effectiveArgumentsJson? }`. |
| `ToolCallProgress` | `CUSTOM` (`openhusky:tool_progress`) | `value`: `{ toolCallId, toolName, message }`. |
| `SteeringApplied` | `CUSTOM` (`openhusky:steering_applied`) | `value`: `{ steeringText, skippedToolsCount }`. |
| `CompactionApplied` | `CUSTOM` (`openhusky:compaction_applied`) | `value`: `{ messagesBefore, messagesAfter }`. |
| `ModelChanged` | `CUSTOM` (`openhusky:model_changed`) | `value`: `{ providerId, modelId, reasoningEffort }`. |
| `PermissionPolicyChanged` | `CUSTOM` (`openhusky:permission_policy_changed`) | `value`: `{ modeName }`. |
| `DoomLoopDetected` | `CUSTOM` (`openhusky:doom_loop_detected`) | `value`: `{ toolName, consecutiveCount, action }`. |
| `ModelRetryScheduled` | `CUSTOM` (`openhusky:model_retry`) | `value`: `{ attempt, maxRetries, delayMs, nextRetryAt, reason }`. |
| `TurnStarted`, `TurnFinished` | *(none)* | Already bracketed by `RUN_*`, `STEP_*`, and `TEXT_MESSAGE_*`. |

---

## `AgUiRunner` & `AgUiApprovalBroker` Lifecycle

`AgUiRunner` (`dev.openhusky.agui.AgUiRunner`) is a container-agnostic execution bridge connecting `AgUiRunInput` to `AgentRuntime`, `AgUiEventMapper`, and `AgUiApprovalBroker`:

1. **Authentication & Session Access Verification**: Resolves `Principal` (using the explicitly authenticated `Principal` passed by the HTTP layer, or `Builder.principalResolver`), opens the session via `sessionResolver` (defaults to `runtime.openSession(threadId, principal)`), and verifies `runtime.sessionAccessPolicy().permits(...)`.
2. **Single-Active-Run Protection**: Atomically registers `threadId` in `activeSessions`. Concurrent runs on the same `threadId` throw `ConcurrentRunException` (mapped to HTTP `409 Conflict`, or `SessionAccessDeniedException` -> `403` across tenants).
3. **Standard Context Attributes (`AgUiContextKeys`)**: Automatically injects `AgUiContextKeys.STATE` (`"agui.state"`), `CONTEXT` (`"agui.context"`), `THREAD_ID` (`"agui.threadId"`), and `RUN_ID` (`"agui.runId"`) into `ToolContext.attributes()`. Untrusted `forwardedProps` are **never** auto-injected.
4. **Race-Free HITL Approvals (`AgUiApprovalBroker`)**: Implements `ApprovalDecision.Handler`, registering pending `CompletableFuture<ApprovalDecision>` entries in `prepareApproval(...)` **before** `openhusky:approval_requested` reaches the SSE stream, and cancelling pending futures automatically on `AbortSignal`, timeout (default `5m`), or `cancelForSession(...)`. `POST /approve` accepts optional `modifiedArguments` (JSON object) or `modifiedArgumentsJson` (JSON string) for `APPROVE_ONCE` (returning HTTP `400` on invalid JSON or when passed with `APPROVE_SESSION`/`REJECT`).
5. **Control & Graceful Shutdown**: Exposes `steer(threadId, instruction, principal)`, `followUp(threadId, instruction, principal)`, `abort(threadId, reason, principal)`, `approve(approvalId, decision, principal)` (supporting both `BLOCKING` broker delivery and `SUSPEND` cross-pod `resumeApproval`), `threadStatus(threadId, principal)`, `isRunning(threadId)`, and `abortAll(reason)`.

### Resumable SSE Streams & Multi-Pod Endpoints (RFC-014)

`AgUiRunner`, `AgUiJdkHttpHandler`, and `OpenHuskyAgUiMvcController` support **gap-free cross-pod SSE reconnection** via the zero-JDBC `EventStreamLog` SPI (`InMemoryEventStreamLog` by default, or `JdbcEventStreamLog` from `openhusky-cluster-jdbc`):

- Every SSE frame encoded by `AgUiSseCodec` emits `id: <seq>` when `sequenceId > 0`.
- **`GET /runs/{runId}/stream`** (with `Last-Event-ID: <seq>` header or `?afterSeq=` query param): executes **subscribe-before-replay deduplication** so mobile/browser disconnects can re-attach to an active or recently finished run on *any* pod with zero lost tokens (falling back to `STATE_SNAPSHOT` + `MESSAGES_SNAPSHOT` if the cursor expired).
- **`POST /follow-up`**: durably publishes a `RunControlPlane.Command.FollowUp` (`202 Accepted`) with atomic lease handoff if no pod is active.
- **`GET /threads/{threadId}/status`**: returns `{"threadId", "state": "IDLE|RUNNING|SUSPENDED_WAITING_APPROVAL", "activeRunId", "pendingApproval": {...}}` so reconnecting UIs know whether to re-attach SSE or display a pending approval card.
- **Suspended HITL `POST /approve`**: when `ApprovalMode.SUSPEND` is active, any pod receiving `POST /approve` claims `approvalId` once, resolves per-request `RunOptions`, resumes via `AgentSession.resumeApproval(...)`, and streams the resumed run (or returns `200 OK` JSON if `Accept: application/json`). See [Multi-Pod Cluster & JDBC](/integrations/cluster).

---

## `AgUiJdkHttpHandler` (Standalone JDK HTTP Server)

Mount `AgUiJdkHttpHandler` directly onto the JDK's built-in `com.sun.net.httpserver.HttpServer`. Always configure a non-blocking concurrent executor (recommended: `HuskyExecutors.newVirtualOrCachedExecutor()`, which uses Virtual Threads on JDK 21+ and a named daemon cached pool on JDK 17) so concurrent `/steer`, `/abort`, and `/approve` requests never queue behind active SSE runs:

```java
AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofMinutes(5));

AgentRuntime runtime = AgentRuntime.builder()
        .provider(provider)
        .model(model)
        .sessionStore(store)
        .sessionAccessPolicy(SessionAccessPolicy.TENANT_ISOLATED)
        .toolsFrom(tools)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allowReadOnlyTools()
                .requireApproval("place_order")
                .build())
        .approvalHandler(broker)
        .build();

AgUiRunner runner = AgUiRunner.builder(runtime)
        .approvalBroker(broker)
        .emitInitialStateSnapshot(true)
        .build();

AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
        .principalResolver(exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.startsWith("Bearer ")) {
                throw AgUiAuthException.unauthorized("Missing Bearer token");
            }
            return Principal.of("user-1", "acme-corp"); // Validate token in production
        })
        .heartbeatInterval(Duration.ofSeconds(15))
        .disconnectPolicy(AgUiJdkHttpHandler.DisconnectPolicy.DETACH)
        .maxRequestBodyBytes(AgUiJdkHttpHandler.DEFAULT_MAX_REQUEST_BODY_BYTES) // 4 MiB
        .corsAllowOrigin("https://app.example.com")
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", 8080), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor());
server.createContext("/agui", handler);
server.start();
```

### Handler Configuration Reference

| Builder Method | Default | Behavior |
|---|---|---|
| `principalResolver(AgUiHttpPrincipalResolver)` | `null` | Authenticates every `/run`, `/steer`, `/abort`, `/approve` request pre-stream. Returning `null` yields HTTP `401`; throwing `AgUiAuthException` yields `401` or `403`. |
| `runOptionsResolver(AgUiRunOptionsResolver)` | `null` | Resolves per-request `RunOptions` (BYOK `llmClient`/`model`, `permissionPolicy`, `systemPrompt`, budgets, `toolAttributes`) for `/run`. |
| `inputTransformer(AgUiInputTransformer)` | `null` | Validates or transforms parsed `AgUiRunInput` before `runOptionsResolver` and `AgUiRunner.run(...)`. |
| `heartbeatInterval(Duration)` | `15s` | Emits `: keepalive\n\n` SSE comments while idle (`null` or `<= 0` disables). SSE streams also emit `X-Accel-Buffering: no`. |
| `disconnectPolicy(DisconnectPolicy)` | `DETACH` | `DETACH` stops SSE writes while letting the durable run finish and persist; `ABORT` cancels the active run immediately on client disconnect. |
| `maxRequestBodyBytes(int)` | `4 MiB` (`4 * 1024 * 1024`) | Caps JSON request body size; larger payloads return HTTP `413 Payload Too Large`. |
| `corsAllowOrigin(String)` / `corsAllowHeaders(String)` | `"*"` / `"Content-Type, Authorization, Accept"` | Configures CORS headers and `OPTIONS` preflight responses (`204`). |

---

## Thread Replay, Snapshots & Dual-Track UI (`AgUiSessionProjector`)

Use `AgUiSessionProjector` (`dev.openhusky.agui.AgUiSessionProjector`) to reconstruct AG-UI UI timelines from `session.history()` / `SessionStore.getActiveBranch(threadId)` without losing pre-compaction messages:

- `AgUiSessionProjector.toMessages(branch)`: projects all `MessageEntry` nodes across compaction boundaries into AG-UI standard `user` (text/multimodal), `assistant` (`content`, `reasoning`, `{id, type:"function", function:{name, arguments}}`), and `tool` (`toolCallId`, `toolName`, `content`, `isError`, persisted `details`, `modifiedArguments`) maps.
- `AgUiSessionProjector.toMessagesSnapshot(branch)`: wraps `toMessages(branch)` into an `AgUiEvent.MessagesSnapshot`.
- `AgUiSessionProjector.deriveTitle(branch)`: returns the latest `SessionInfoEntry.title()`, falling back to the collapsed first real user prompt.

### Dual-Track Frontend Rendering Pattern

OpenHusky separates **conversation-timeline UI components** from **global workspace state** so both live streaming and page-reload hydration share one clean contract:

| UI Track | Live SSE Event | Reload / Replay Source | Best For |
|---|---|---|---|
| **Track 1: Timeline Cards & Next Actions** | `TOOL_CALL_RESULT` (`event.metadata.toolName` + `event.metadata.details`) | `MESSAGES_SNAPSHOT` (`msg.toolName` + `msg.details` where `msg.role === 'tool'`) | Product cards, comparison tables, order receipts, contextual next-action suggestion chips anchored to a specific turn (especially paired with `@Tool(endsTurnOnSuccess = true)`). |
| **Track 2: Global Workspace State** | `STATE_SNAPSHOT` + RFC 6902 `STATE_DELTA` | `STATE_SNAPSHOT` (emitted automatically on run start / reconnect) | Persistent cross-turn surfaces: shopping cart, active storefront filters, checkout drawer, open workspace tabs. |

Because `AgUiEventMapper` emits `metadata.toolName` alongside `metadata.details` on live `TOOL_CALL_RESULT` frames—and `AgUiSessionProjector` emits `msg.toolName` alongside `msg.details` in `MESSAGES_SNAPSHOT`—your frontend can route both live and replayed payloads through the exact same component registry (`switch (toolName)` / `details.kind`) without storing duplicate UI state in `STATE_SNAPSHOT`.

---

## `AgUiSseCodec` & Frontend Consumption

`AgUiSseCodec` provides `encodeJson(AgUiEvent)`, `encodeSseFrame(AgUiEvent)`, and `readSseStream(InputStream, AbortSignal, Consumer<JsonNode>)`.

Because AG-UI runs use `POST` requests with JSON bodies and `Authorization` headers (which the browser's `EventSource` API does not support), consume the stream via `fetch()` + `ReadableStream`:

```typescript
const response = await fetch('/agui/run', {
  method: 'POST',
  headers: {
    'Content-Type': 'application/json',
    'Authorization': `Bearer ${token}`,
  },
  body: JSON.stringify({
    threadId,
    messages: [{ id: crypto.randomUUID(), role: 'user', content: prompt }],
  }),
})

const reader = response.body!.getReader()
const decoder = new TextDecoder()
let buffer = ''

while (true) {
  const { done, value } = await reader.read()
  if (done) break
  buffer += decoder.decode(value, { stream: true })
  const frames = buffer.split('\n\n')
  buffer = frames.pop() ?? ''

  for (const frame of frames) {
    if (!frame.startsWith('data: ')) continue
    const event = JSON.parse(frame.slice(6))
    switch (event.type) {
      case 'TEXT_MESSAGE_CONTENT':
        appendAssistantDelta(event.delta)
        break
      case 'TOOL_CALL_RESULT':
        // Track 1: render timeline-anchored cards / Next Actions via metadata.toolName + metadata.details
        // On page reload, hydrate the exact same component from MESSAGES_SNAPSHOT tool msg.toolName + msg.details
        if (event.metadata?.details) {
          renderTimelineCard(event.toolCallId, event.metadata.toolName, event.metadata.details)
        }
        break
      case 'STATE_DELTA':
        // Track 2: sync global workspace surfaces (cart, filters, sidebar) via RFC 6902 patch array
        applyJsonPatch(storefrontState, event.delta)
        break
      case 'CUSTOM':
        if (event.name === 'openhusky:approval_requested') {
          openApprovalModal(event.value) // Resolve via POST /agui/approve
        } else if (event.name === 'openhusky:tool_progress') {
          showToolProgress(event.value.toolName, event.value.message)
        }
        break
    }
  }
}
```

For Spring Boot servlet applications, `openhusky-spring-boot-starter` includes `OpenHuskyAgUiMvcController`, which exposes the exact same `/run`, `/steer`, `/follow-up`, `/abort`, `/approve`, `GET /runs/{runId}/stream`, and `GET /threads/{threadId}/status` contract over Spring MVC `SseEmitter`. See [Multi-Pod Cluster & JDBC](/integrations/cluster), [Embedding in Spring Boot](/manual/spring-boot-integration), and [Session SPI & AG-UI HTTP API Reference](/reference/api-session-and-agui).
