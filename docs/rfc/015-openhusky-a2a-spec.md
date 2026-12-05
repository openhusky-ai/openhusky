# RFC-015: `extensions/openhusky-a2a` — Agent2Agent (A2A) Protocol Adapter (Client & Server)

- **Status**: Implemented
- **Target Version**: `0.5.0`
- **Modules**:
  - New Outer-Ring Protocol Module (virtual directory grouping under `extensions/`, inheriting root `pom.xml` via `<relativePath>../../pom.xml</relativePath>`): `extensions/openhusky-a2a` (`dev.openhusky:openhusky-a2a`)
  - Integration & Packaging: `openhusky-bom`, `openhusky-spring-boot-starter`
- **JDK Baseline**: Java 17+ (`<maven.compiler.release>17</maven.compiler.release>`) with automatic JDK 21+ Virtual Threads via `HuskyExecutors`

---

## 1. Motivation & Design Goals

OpenHusky's protocol architecture ([RFC-002](002-protocol-and-events.md#L27)) deliberately separates in-process delegation (`SubagentTool`) from cross-service agent collaboration (**A2A — Agent2Agent Protocol**). With MCP (`openhusky-mcp`), AG-UI (`openhusky-agui`), Agent Skills (`openhusky-skills`), OpenTelemetry GenAI (`openhusky-otel`), and Stateless Multi-Pod Clustering ([RFC-014](014-distributed-stateless-runtime.md)) in place, adding `extensions/openhusky-a2a` completes OpenHusky's open-protocol matrix.

### Design Principles
1. **Zero-Framework, Zero-Servlet, Zero-JDBC**: `openhusky-a2a` depends ONLY on `openhusky-core` (+ transitive Jackson/SLF4J) and standard JDK APIs (`java.net.http.HttpClient`, `com.sun.net.httpserver`). Enforced by `A2aArchitectureGuardrailTest`.
2. **Symmetric Client + Server Experience**:
   - **Client (`A2aClient` + `A2aToolkit`)**: Mirrors `McpToolkit` DX — discover a remote agent's `AgentCard` and mount it directly into `AgentRuntime.Builder.tools(a2a.tools())` as a standard `AgentTool` governed by `PermissionPolicy`, `ToolInterceptor`, `AbortSignal`, and `openhusky-otel`.
   - **Server (`A2aTaskRunner` + `A2aJdkHttpHandler`)**: Mirrors `AgUiRunner` + `AgUiJdkHttpHandler` DX — expose any `AgentRuntime` as a standard A2A agent (serving `/.well-known/agent-card.json`, JSON-RPC 2.0 `message/send`, `message/stream`, `tasks/get`, `tasks/cancel`), reusing RFC-014's `ApprovalMode.SUSPEND` (`input-required` ↔ HITL) and multi-pod `SessionStore` / `RunControlPlane`.
3. **Interoperable A2A JSON-RPC 2.0 Wire Format**: Compatible with A2A v0.3 / v1.0 conventions — serves both `/.well-known/agent-card.json` (canonical) and `/.well-known/agent.json` (legacy alias), and accepts `Part` payloads using `"kind"`, `"type"`, or implicit field presence (`"text"` / `"data"` / `"file"`).

---

## 2. Module Layout & ArchUnit Boundaries

```text
openhusky-core  ◄──  extensions/openhusky-a2a  (zero Spring, zero Netty, zero Servlet, zero JDBC)
                              ▲
                   openhusky-spring-boot-starter  (<optional>true</optional> MVC auto-configuration)
```

- Located at `extensions/openhusky-a2a` (registered in root `pom.xml` as `<module>extensions/openhusky-a2a</module>`, `<parent><relativePath>../../pom.xml</relativePath></parent>`, flat artifact coordinate `dev.openhusky:openhusky-a2a`).
- MUST NOT depend on `openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, `openhusky-sandbox`, `cluster/*`, `openhusky-harness`, Spring, Reactor, Netty, Servlet API, or `java.sql.*`.

---

## 3. Protocol Model & Codec (`dev.openhusky.a2a.model`)

### 3.1 AgentCard & Discovery
- `AgentCard(schemaVersion, name, description, version, url, supportedInterfaces, capabilities, defaultInputModes, defaultOutputModes, skills, provider, metadata)`
- `AgentInterface(url, protocolBinding, protocolVersion)`
- `AgentCapabilities(a2aVersion, streaming, pushNotifications, stateTransitionHistory, extendedAgentCard)`
- `AgentSkill(id, name, description, tags, examples, inputModes, outputModes)`

### 3.2 Tasks, Messages, Parts & Artifacts
- `A2aTaskState` enum mapped to canonical kebab-case strings:
  `SUBMITTED ("submitted")`, `WORKING ("working")`, `INPUT_REQUIRED ("input-required")`, `AUTH_REQUIRED ("auth-required")`, `COMPLETED ("completed")`, `FAILED ("failed")`, `CANCELED ("canceled")`, `REJECTED ("rejected")`.
- `A2aPart` sealed interface (`TextPart`, `DataPart`, `FilePart`) with tolerant Jackson deserialization across `"kind"`, `"type"`, and implicit fields (`text` / `data` / `file`).
- `A2aMessage(messageId, role, parts, contextId, taskId, metadata)` (`role`: `"user"` | `"agent"`).
- `A2aArtifact(artifactId, name, description, parts, metadata)`.
- `A2aTaskStatus(state, message, timestamp)`.
- `A2aTask(id, contextId, status, artifacts, history, metadata)`.
- Streaming update records (`A2aStreamEvent` sealed interface):
  - `TaskStatusUpdateEvent(taskId, contextId, status, isFinal, metadata)`
  - `TaskArtifactUpdateEvent(taskId, contextId, artifact, append, lastChunk, metadata)`
  - `TaskSnapshotEvent(task)` (for initial/terminal task snapshots)

### 3.3 JSON-RPC 2.0 Envelope & Error Codes (`A2aJsonRpcCodec`)
- Methods: `message/send`, `message/stream`, `tasks/get`, `tasks/cancel`.
- Standard error codes: `-32700` (Parse error), `-32600` (Invalid Request), `-32601` (Method not found), `-32602` (Invalid params), `-32603` (Internal error), `-32001` (Task not found), `-32002` (Task not cancelable), `-32004` (Unsupported operation).
- SSE encoding for `message/stream`: each SSE `data:` frame carries a standard JSON-RPC 2.0 success response (`{"jsonrpc":"2.0","id":...,"result":{...}}`).

---

## 4. Server Side (`dev.openhusky.a2a.server`)

### 4.1 `A2aTaskStore` SPI, `InMemoryA2aTaskStore` & `JdbcA2aTaskStore`
- Tracks `A2aTask` records and owning `Principal` (`save`, `get`, `getOwner`, `findLatestByContextId`, `updateStatus`, `appendArtifact`, `appendHistory`, `mergeMetadata`).
- Default `InMemoryA2aTaskStore` (thread-safe, bounded, zero external deps).
- Stateless multi-pod `JdbcA2aTaskStore` in `cluster/openhusky-cluster-jdbc` (`dev.openhusky.cluster.jdbc.a2a`, `<optional>true</optional>` dependency on `openhusky-a2a`) persists tasks and owning `Principal` in `openhusky_a2a_tasks` with row-level `SELECT ... FOR UPDATE` transactions across PostgreSQL, MySQL 8+, and H2, and is automatically wired by `OpenHuskyClusterAutoConfiguration` when `openhusky.cluster.mode=jdbc`.

### 4.2 `A2aTaskRunner` (Container-Agnostic Execution Bridge)
Maps A2A protocol operations onto `AgentRuntime` & `AgentSession`:
- **`contextId` ↔ `sessionId`**: Reuses OpenHusky's append-only `SessionStore` tree across turns and across pods (`contextId` auto-generated if omitted).
- **`message/send` & `message/stream`**:
  - Enforces `Principal` + `SessionAccessPolicy` and resolves per-request `RunOptions` (BYOK safe).
  - If the target `taskId` / `contextId` has an active suspended approval (`PendingApprovalEntry` / `INPUT_REQUIRED`) and the incoming message supplies an approval decision (either a `DataPart` containing `approvalId` + `kind` (`APPROVE_ONCE` | `APPROVE_SESSION` | `REJECT`) + optional `modifiedArguments`, or a plain-text confirmation bound to the task's pending `approvalId`), resumes via `AgentSession.resumeApproval(...)`!
  - Otherwise runs `AgentSession.prompt(...)`.
  - **Lifecycle mapping**:
    - `RunStarted` / `StepStarted` / `ToolCallStarted` → `TaskStatusUpdateEvent(WORKING, ...)`
    - `TextDelta` → incremental `TaskArtifactUpdateEvent(append=true)`
    - `RunTerminationReason.SUSPENDED_WAITING_APPROVAL` → `A2aTaskState.INPUT_REQUIRED` with `DataPart` metadata (`approvalId`, `toolCallId`, `toolName`, `arguments`, `reason`) and `final=true` on the stream
    - `RunTerminationReason.COMPLETED` → `A2aTaskState.COMPLETED` with final `Artifact` and `final=true`
    - `RunTerminationReason.ABORTED` → `A2aTaskState.CANCELED`
    - Unhandled error → `A2aTaskState.FAILED`
- **`tasks/get`**: Enforces `SessionAccessPolicy` on the task's owning `Principal`, returns `A2aTask` (optionally trimmed by `historyLength`) or `-32001 Task not found`.
- **`tasks/cancel`**: Cancels an active or suspended task via `AgentSession.abort(...)` / `RunControlPlane.Command.Abort` (multi-pod safe!), updating task state to `CANCELED`; returns `-32002 Task not cancelable` when the task is already terminal (`completed`/`failed`/`canceled`/`rejected`).

### 4.3 `A2aJdkHttpHandler` & Security SPIs
- `A2aHttpPrincipalResolver` (fail-closed auth SPI, mirrors `AgUiHttpPrincipalResolver`).
- `A2aRunOptionsResolver` (per-request BYOK `RunOptions`, mirrors `AgUiRunOptionsResolver`).
- Routes:
  - `GET /.well-known/agent-card.json` & `GET /.well-known/agent.json` → `200 OK` `AgentCard` JSON (configurable public discovery vs authenticated).
  - `POST /` (or configurable RPC path, e.g. `/a2a`) → JSON-RPC 2.0 dispatcher:
    - `message/send`, `tasks/get`, `tasks/cancel` → `application/json`
    - `message/stream` → `text/event-stream` (`Cache-Control: no-cache`, `X-Accel-Buffering: no`, configurable heartbeats).

---

## 5. Client Side (`dev.openhusky.a2a.client`)

### 5.1 `A2aClient`
- Pure JDK `java.net.http.HttpClient` (shared via `ProviderConfig.effectiveHttpClient()` or custom client).
- Methods:
  - `fetchAgentCard(URI baseUri)` (tries `/.well-known/agent-card.json`, falls back to `/.well-known/agent.json` on 404).
  - `sendMessage(A2aSendParams params, AbortSignal signal)` → `A2aTask`
  - `streamMessage(A2aSendParams params, AbortSignal signal, Consumer<A2aStreamEvent> listener)` → final `A2aTask`
  - `getTask(String taskId, Integer historyLength, AbortSignal signal)` → `A2aTask`
  - `cancelTask(String taskId)` → `A2aTask`
- **Cooperative Cancellation**: Registers `signal.onAbort(...)` to interrupt the HTTP request AND issue best-effort `tasks/cancel` to the remote agent when a `taskId` is known.
- **Auth & Tracing**: Supports static/dynamic headers (`Authorization: Bearer ...`, API keys) and optional W3C `traceparent` header propagation from `ToolContext.attributes()`.

### 5.2 `A2aToolkit` & `A2aAgentTool`
- Mirrors `McpToolkit` DX:
  ```java
  try (A2aToolkit a2a = A2aToolkit.builder()
          .addAgent("billing", URI.create("https://billing-agent.internal"))
          .bearerToken("...") // optional
          .streaming(true)
          .build()) {
      AgentRuntime runtime = AgentRuntime.builder()
              .tools(a2a.tools())
              .permissionPolicy(PermissionPolicy.failClosed().allow("a2a__billing").build())
              .build();
  }
  ```
- Each remote agent is exposed as an `AgentTool` (default name `a2a__<alias>`, `ToolExecutionMode.PARALLEL_SAFE` by default or configurable):
  - Parameters schema: `message` (required string), optional `contextId` (for multi-turn continuity), optional `taskId` (for resuming an `input-required` task), optional `data` (structured JSON object for `DataPart` / approval decisions).
  - Streams remote `TaskStatusUpdateEvent` / `TaskArtifactUpdateEvent` progress into `ToolContext.emitProgress(...)`.
  - Propagates `ToolContext.abortSignal()` into remote `tasks/cancel`.
  - Returns structured `ToolResult.okWithDetails(text, details)` carrying `taskId`, `contextId`, `state`, and (if `input-required`) the remote agent's input request metadata so the parent agent or user can respond in a follow-up turn.

---

## 6. Spring Boot Starter Integration

- Optional dependency `<optional>true</optional>` on `dev.openhusky:openhusky-a2a` in `openhusky-spring-boot-starter`.
- Properties under `openhusky.a2a.*`: `enabled`, `rpcPath` (default `/a2a`), `agentName`, `agentDescription`, `agentVersion`, `publicUrl`, `streamingEnabled`, `publicAgentCard` (default `true`), `heartbeatInterval`.
- `OpenHuskyA2aAutoConfiguration` & `OpenHuskyA2aMvcAutoConfiguration` + `OpenHuskyA2aMvcController` exposing `GET /.well-known/agent-card.json`, `GET /.well-known/agent.json`, and `POST ${openhusky.a2a.rpc-path:/a2a}` (supporting both JSON and Spring MVC `SseEmitter` streaming).

---

## 7. Phased Implementation Plan

1. **Stage 1 — `extensions/openhusky-a2a` (Core Protocol, Client, Server, BOM & Wire Tests)**:
   - Model records, JSON-RPC 2.0 + SSE codec, `A2aTaskStore`, `A2aTaskRunner`, `A2aJdkHttpHandler`, `A2aClient`, `A2aToolkit`, `A2aAgentTool`;
   - `A2aArchitectureGuardrailTest` + full offline Client ↔ Server JDK `HttpServer` integration tests (discovery, `message/send`, `message/stream`, multi-turn `contextId`, `input-required` HITL suspend/resume with modified args, `tasks/cancel` via `AbortSignal`, `PermissionPolicy`, auth fail-closed, error codes);
   - Register in root `pom.xml` and `openhusky-bom/pom.xml`.
2. **Stage 2 — `openhusky-spring-boot-starter` & Documentation**:
   - `OpenHuskyA2aAutoConfiguration`, `OpenHuskyA2aMvcAutoConfiguration`, `OpenHuskyA2aMvcController`, unit & MockMvc tests;
   - Update `AGENTS.md`, `README.md`, `README.zh-CN.md`, `openhusky-spring-boot-starter/README.md`, `docs/roadmap.md`, and mark RFC-015 Implemented.
