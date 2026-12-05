# Session SPI & AG-UI HTTP API Reference

Contract reference for `openhusky-session` (`dev.openhusky.session.*`) and `openhusky-agui` (`dev.openhusky.agui.*`) at **`0.5.0`**.

---

## `SessionStore` SPI (`dev.openhusky.session`)

Implement `SessionStore` to persist OpenHusky's append-only tree sessions in any database or storage engine:

| Method | Semantics |
|---|---|
| `SessionHeader create(SessionHeader header)` | Creates a new session header; fails if `header.id()` already exists. |
| `Optional<SessionHeader> getHeader(String sessionId)` | Looks up session metadata (`tenantId`, `principalId`, `parentSessionId`, `metadata`). |
| `SessionEntry append(String sessionId, SessionEntry entry)` | Appends an entry and advances the active leaf; initializes with defaults if missing. |
| `SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> entryFactory)` | **Atomic** read-leaf → construct-entry → persist → advance-leaf operation preventing accidental sibling forks under concurrent writes. |
| `SessionEntry appendToLeafIfMatch(String sessionId, String expectedLeafId, Function<String, SessionEntry> entryFactory)` | CAS append verifying `currentLeafId == expectedLeafId` atomically; throws `StaleSessionWriteException` on mismatch. |
| `SessionEntry appendToLeafFenced(String sessionId, long expectedEpoch, Function<String, SessionEntry> entryFactory)` | Fenced append verifying monotonic fencing epoch (`expectedEpoch >= currentEpoch`) atomically; prevents zombie pod writes after lease loss. |
| `Optional<String> currentLeafId(String sessionId)` | Returns the active leaf entry ID if any entries exist. |
| `void setLeaf(String sessionId, String leafEntryId)` | Moves the active leaf pointer to an existing entry (non-destructive `rewindTo`). |
| `List<SessionEntry> getBranch(String sessionId, String leafEntryId)` | Returns root-to-leaf entries (`leafEntryId == null` uses active leaf; shorthand `getActiveBranch(sessionId)`). |
| `List<SessionEntry> getAllEntries(String sessionId)` | Returns every entry in the tree in append order (for tree UIs, export, and audit). |
| `String fork(String sourceSessionId, String fromEntryId, String targetSessionId)` | Forks ancestry up to `fromEntryId` into a new session (also supports custom `SessionHeader` overload). |
| `List<SessionSummary> list(SessionQuery query)` | Lists matching sessions filtered by `tenantId`, `principalId`, `agentId`, `sessionKey`, `textQuery`, `includeForkedChildren`, `limit`, `offset`. |
| `boolean delete(String sessionId)` | Deletes a session and its entries. |

### `SessionEntry` (8 Sealed Types)
1. `MessageEntry` — lossless `openhusky-ai` `Message` (`UserMessage`, `AssistantMessage`, `ToolMessage`)
2. `CompactionEntry` — summary + `firstKeptEntryId` anchor + `messagesBefore`
3. `StatePatchEntry` — namespace + null-preserving state patch (`null` value deletes a key)
4. `ModelChangeEntry` — `providerId`, `modelId`, `reasoningEffort`
5. `SessionInfoEntry` — append-only session title / metadata update
6. `CustomEntry` — extension payload (`modelVisible = true` projects as a `UserMessage`)
7. `ApprovalGrantEntry` — cluster-wide `APPROVE_SESSION` grant scoped by `policyFingerprint` (or `cleared = true` invalidation)
8. `PendingApprovalEntry` — zero-secret durable checkpoint for `ApprovalMode.SUSPEND` HITL (`PENDING`, `RESOLVED`, `SUPERSEDED`, `CANCELLED`)

---

## `AgUiRunner`, `EventStreamLog`, `AgUiApprovalBroker` & `AgUiSseCodec`

Package: `dev.openhusky.agui` · Container-agnostic bridge between `AgentRuntime` and any HTTP/WebSocket server.

### `AgUiRunner`

| Method | Description |
|---|---|
| `AgUiRunner.builder(AgentRuntime)` | Options: `.approvalBroker(AgUiApprovalBroker)`, `.eventStreamLog(EventStreamLog)`, `.emitInitialStateSnapshot(boolean)`, `.principalResolver(Function<AgUiRunInput, Principal>)`, `.sessionResolver(BiFunction<AgUiRunInput, Principal, AgentSession>)`. |
| `RunResult run(AgUiRunInput input, Principal authenticatedPrincipal, RunOptions, AbortSignal signal, Consumer<AgUiEvent> sink)` | Executes one AG-UI run synchronously, streaming mapped `AgUiEvent`s to `sink` (and appending sequenced events to `EventStreamLog`). Enforces `SessionAccessPolicy` and `ConcurrentRunPolicy`. |
| `boolean steer(String threadId, String instruction, Principal principal)` | Publishes mid-run steering via `RunControlPlane` (single-node or cross-pod) after access verification. |
| `boolean followUp(String threadId, String instruction, Principal principal)` | Durably publishes a follow-up prompt via `RunControlPlane` with atomic lease handoff if idle. |
| `boolean abort(String threadId, String reason, Principal principal)` | Cancels an active run (local or remote pod) and any pending approvals for that session. |
| `boolean approve(String approvalId, ApprovalDecision decision, Principal principal)` | Resolves a pending `BLOCKING` HITL approval (or resumes a `SUSPEND` approval via `resumeApproval(...)`). |
| `ThreadStatus threadStatus(String threadId, Principal principal)` | Inspects whether `threadId` is `IDLE`, `RUNNING`, or `SUSPENDED_WAITING_APPROVAL` (with `activeRunId` & `pendingApproval`). |
| `boolean isRunning(String threadId)` | Returns `true` when `threadId` currently has an active run. |
| `int abortAll(String reason)` | Aborts all active runs and cancels all pending approvals (for graceful shutdown). |

### `EventStreamLog` & `AgUiSseCodec`
- `EventStreamLog` (`InMemoryEventStreamLog` default, or `JdbcEventStreamLog` from `openhusky-cluster-jdbc`): `append(runId, event)`, `readAfter(runId, afterSeq, limit)`, `markTerminal(runId)`, `hasCursor(runId, afterSeq)`, `subscribe(runId, listener)`.
- `AgUiSseCodec.encodeJson(AgUiEvent)` — single-line JSON string with top-level `"type"` field (`NON_NULL` serialization).
- `AgUiSseCodec.encodeSseFrame(AgUiEvent)` / `encodeSseFrame(long sequenceId, AgUiEvent)` — formatted SSE frame (`id: <seq>\ndata: <json>\n\n` when `sequenceId > 0`).
- `AgUiSseCodec.readSseStream(InputStream, AbortSignal, Consumer<JsonNode>)` — client-side SSE stream reader.

---

## `AgUiJdkHttpHandler` HTTP Protocol Specification

When mounted on `com.sun.net.httpserver.HttpServer` (e.g., `server.createContext("/agui", handler)` with `HuskyExecutors.newVirtualOrCachedExecutor()`), `AgUiJdkHttpHandler` (and Spring MVC `OpenHuskyAgUiMvcController`) serves 7 routes (plus `OPTIONS` CORS preflight):

### Builder Options

| Method | Default | Description |
|---|---|---|
| `principalResolver(AgUiHttpPrincipalResolver)` | `null` | Authenticates every HTTP request before invoking `AgUiRunner`. Returning `null` yields `401`; throwing `AgUiAuthException` yields `401` or `403`. |
| `heartbeatInterval(Duration)` | `15s` | Periodic `: keepalive\n\n` SSE comment interval (`null` or `<= 0` disables). |
| `disconnectPolicy(DisconnectPolicy)` | `DETACH` | `DETACH` lets the durable run finish & persist on client disconnect; `ABORT` cancels the run immediately. |
| `maxRequestBodyBytes(int)` | `4 MiB` | Hard cap on request body size; larger payloads return `413 Payload Too Large`. |
| `corsAllowOrigin(String)` / `corsAllowHeaders(String)` | `"*"` / `"Content-Type, Authorization, Accept"` | CORS response headers. |

### 1. `POST /run` (or `/` on mount path) — Stream an Agent Run

**Request (`application/json` — AG-UI `RunAgentInput`):**
```json
{
  "threadId": "order-1042",
  "runId": "run-001",
  "messages": [
    { "id": "m1", "role": "user", "content": "Check order #1042 and highlight matching items." }
  ]
}
```
*(Multimodal `content` arrays with `{"type":"text","text":"..."}` and `{"type":"image","url":"..."}` / base64 `data` are also supported.)*

**Response (`200 OK`, `Content-Type: text/event-stream; charset=utf-8`):**
```text
data: {"type":"RUN_STARTED","threadId":"order-1042","runId":"run-001","timestamp":1764480000000}

data: {"type":"TEXT_MESSAGE_CONTENT","messageId":"...","delta":"Order #1042 is in transit."}

data: {"type":"STATE_DELTA","delta":[{"op":"add","path":"/storefront/cart","value":{...}}]}

data: {"type":"RUN_FINISHED","threadId":"order-1042","runId":"run-001","outcome":"success","timestamp":1764480002400}
```

### 2. `POST /steer` — Mid-Run Steering
```json
// Request
{ "threadId": "order-1042", "instruction": "Focus only on waterproof models under $200." }

// Response (200 OK)
{ "accepted": true }
```

### 3. `POST /abort` — Cancel Active Run
```json
// Request
{ "threadId": "order-1042", "reason": "User clicked stop" }

// Response (200 OK)
{ "aborted": true }
```

### 4. `POST /approve` — Resolve Pending HITL Approval (Blocking or Suspended)
```json
// Request (decision: "APPROVE_ONCE" | "APPROVE_SESSION" | "REJECT"; optional modifiedArguments for APPROVE_ONCE)
{ "approvalId": "appr-7f2a", "threadId": "order-1042", "decision": "APPROVE_ONCE", "reason": "Confirmed by buyer" }

// Response (Blocking: 200 OK JSON; Suspend: 200 OK SSE stream of resumed run, or JSON if Accept: application/json)
{ "resolved": true }
```

### 5. `POST /follow-up` — Durable Follow-Up Queue
```json
// Request
{ "threadId": "order-1042", "instruction": "Summarize the top pick in 2 bullets." }

// Response (202 Accepted)
{ "accepted": true }
```

### 6. `GET /runs/{runId}/stream` — Resumable Cross-Pod SSE Reconnect
Re-attaches to an active or recently finished run using `Last-Event-ID: <seq>` (or `?afterSeq=<seq>`). Performs subscribe-before-replay deduplication over `EventStreamLog`, falling back to `STATE_SNAPSHOT` + `MESSAGES_SNAPSHOT` if the cursor expired.

### 7. `GET /threads/{threadId}/status` — Inspect Thread & Pending Approval State
```json
// Response (200 OK)
{
  "threadId": "order-1042",
  "state": "SUSPENDED_WAITING_APPROVAL",
  "activeRunId": "run-001",
  "pendingApproval": { "approvalId": "appr-7f2a", "toolName": "refund_order" }
}
```

### Error Status Codes (JSON `{"error": "..."}`)

| HTTP Status | Condition |
|---|---|
| `400 Bad Request` | Blank/invalid JSON, missing required fields, invalid `modifiedArguments`, or missing user message. |
| `401 Unauthorized` | `AgUiHttpPrincipalResolver` returned `null` or threw `AgUiAuthException.unauthorized(...)`. |
| `403 Forbidden` | `AgUiAuthException.forbidden(...)` or cross-tenant `SessionAccessDeniedException`. |
| `404 Not Found` | Unknown route under the handler context path. |
| `405 Method Not Allowed` | Unsupported HTTP method for the target route. |
| `409 Conflict` | `ConcurrentRunException` under `ConcurrentRunPolicy.REJECT`, or duplicate/already-claimed `approvalId` on `/approve`. |
| `413 Payload Too Large` | Request body exceeded `maxRequestBodyBytes`. |
| `503 Service Unavailable` | `RuntimeShuttingDownException` after `AgentRuntime.shutdownGracefully(...)` started. |
