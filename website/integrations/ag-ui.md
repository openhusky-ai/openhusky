# AG-UI v1.0 Streaming (`openhusky-agui`)

`openhusky-agui` bridges `AgentRuntime` to web, mobile, and desktop frontends over the **AG-UI v1.0** Server-Sent Events (SSE) protocol. It runs standalone on the JDK's `com.sun.net.httpserver` (zero Servlet API) or integrates into Spring MVC via `openhusky-spring-boot-starter`.

## Maven Dependency

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-agui</artifactId>
</dependency>
```

## Core Architecture

- **`AgUiRunner`**: Manages AG-UI thread runs (`run`, `runSequenced`, `resumeApproval`, `steer`, `followUp`, `abort`, `approve`, `getThreadStatus`, `streamRun`) and coordinates optional `AgUiApprovalBroker` and `EventStreamLog`.
- **`AgUiEventMapper`**: Losslessly translates `AgentEvent` records into AG-UI v1.0 events (`RUN_STARTED`, `TEXT_MESSAGE_*`, `TOOL_CALL_*`, `STATE_SNAPSHOT`, `STATE_DELTA`, `CUSTOM`, `RUN_FINISHED`, `RUN_ERROR`).
- **`AgUiJdkHttpHandler`**: Pure-JDK HTTP + SSE handler supporting CORS, keepalive heartbeats, body size limits (`4 MiB` default), `Last-Event-ID` resumption, and pluggable `AgUiHttpPrincipalResolver` + `AgUiRunOptionsResolver`.

## Hosting a Pure-JDK AG-UI Endpoint

```java
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.InMemoryEventStreamLog;
import dev.openhusky.ai.util.HuskyExecutors;

AgUiApprovalBroker broker = new AgUiApprovalBroker();
AgUiRunner runner = AgUiRunner.builder(runtime)
        .approvalBroker(broker)
        .eventStreamLog(new InMemoryEventStreamLog()) // or JdbcEventStreamLog for multi-Pod
        .emitInitialStateSnapshot(true)
        .build();

AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
        .principalResolver(exchange -> authenticateJwt(exchange.getRequestHeaders()))
        .heartbeatInterval(Duration.ofSeconds(15))
        .disconnectPolicy(AgUiJdkHttpHandler.DisconnectPolicy.DETACH)
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8080), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor());
server.createContext("/agui", handler);
server.start();
```

### Standard HTTP Endpoints

| Method & Path | Purpose |
| --- | --- |
| `POST /agui/run` | Starts a turn and streams AG-UI SSE events (supports `Last-Event-ID` replay when paired with `EventStreamLog`). |
| `GET /agui/runs/{runId}/events` | Re-attaches to an active or recently finished run stream from `Last-Event-ID` across any Pod. |
| `GET /agui/threads/{threadId}/status` | Returns `ThreadStatus` (`IDLE`, `RUNNING`, `SUSPENDED_WAITING_APPROVAL`, pending approval details). |
| `POST /agui/steer` | Delivers a mid-turn `steer` instruction to a running thread. |
| `POST /agui/followup` | Queues a follow-up prompt for execution after the active turn. |
| `POST /agui/abort` | Cancels an in-flight run (`AbortSignal`). |
| `POST /agui/approve` | Submits an `ApprovalDecision` (including optional edited arguments) for `BLOCKING` or `SUSPEND` HITL. |

## Event Mapping & OpenHusky Extensions (`0.7.0`)

Beyond standard AG-UI text, tool, and `RUN_*` frames, `AgUiEventMapper` surfaces every `0.7.0` runtime feature:

| Runtime Signal | AG-UI Wire Event | Payload Highlights |
| --- | --- | --- |
| `ToolResult.okWithState(...)` / `PlanToolkit` | `STATE_DELTA` (RFC 6902 JSON Patch) | Live updates to `/plan`, `/cart`, `/ui`, or custom namespaces; `null` values map to `remove` ops. |
| `KnowledgeToolkit` citations | `TOOL_CALL_RESULT` + `details.citations` | Structured `Citation` objects (`id`, `title`, `sourceUri`, `snippet`, `score`, `metadata`). |
| `AgentEvent.AgentHandoff` | `CUSTOM` → `openhusky:agent_handoff` | `fromProfileId`, `toProfileId`, `reason`, `handoffCount`. |
| `AgentEvent.GuardrailTriggered` | `CUSTOM` → `openhusky:guardrail_triggered` | `direction`, `guardrailName`, `code`, `action`, `reason`. |
| `AgentEvent.QuotaExceeded` | `CUSTOM` → `openhusky:quota_exceeded` + HTTP `429` | `quotaType`, `reason`, `retryAfterMs` (and HTTP `Retry-After` header). |
| `AgentEvent.ApprovalRequested` / `Resolved` | `CUSTOM` → `openhusky:approval_requested` / `resolved` | `approvalId`, `toolCallId`, `toolName`, `argumentsJson`, `mode`. |
| `AgentEvent.ToolCallProgress` | `CUSTOM` → `openhusky:tool_progress` | Live tool status messages emitted via `ToolContext#emitProgress`. |
| `AgentEvent.BackgroundTaskUpdated` / `ScheduleUpdated` | `CUSTOM` → `openhusky:background_task_updated` / `schedule_updated` | Async subagent and durable schedule status updates. |

::: warning HTTP `429` & `409` Semantics
- When `QuotaPolicy` rejects a run before streaming starts, `AgUiJdkHttpHandler` and `OpenHuskyAgUiMvcController` return **HTTP `429 Too Many Requests`** with a `Retry-After` header.
- When `ConcurrentRunPolicy.REJECT` rejects a duplicate run on the same thread, HTTP **`409 Conflict`** is returned.
:::

## Resumable Multi-Pod SSE (`Last-Event-ID`)

In Kubernetes deployments where load balancers or mobile clients drop SSE connections, attach `JdbcEventStreamLog` (`openhusky-cluster-jdbc`) to `AgUiRunner`:
1. Every AG-UI event receives a monotonic sequence ID written to the event stream log.
2. When a browser reconnects with `Last-Event-ID: <seq>` (or polls `GET /agui/runs/{runId}/events`), **any Pod** tails missed events cleanly without duplicating frames or breaking the running turn (keep `disconnectPolicy = DETACH`).

## Next Steps

- [Multi-Pod Cluster & JDBC](/integrations/cluster) — Persist `JdbcEventStreamLog` and cross-Pod `JdbcRunControlPlane`.
- [Embedded DevUI](/integrations/devui) — Built directly on `openhusky-agui` with zero extra configuration.
- [Session SPI & AG-UI HTTP API Reference](/reference/api-session-and-agui) — Exact JSON schemas for every AG-UI endpoint.
