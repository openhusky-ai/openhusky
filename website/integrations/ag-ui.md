# AG-UI v1.0 Streaming (`openhusky-agui`)

`openhusky-agui` bridges both direct `AgentRuntime` runs and crash-resilient `DurableTurnRuntime` turns to web, mobile, and desktop frontends over the **AG-UI v1.0** Server-Sent Events (SSE) protocol. It runs standalone on the JDK's `com.sun.net.httpserver` (zero Servlet API) or integrates into Spring MVC via `openhusky-spring-boot-starter`.

::: info Direct vs. Durable Cross-Pod Streaming
Use `AgUiRunner` standalone for interactive direct runs, or attach `DurableAgUiStreamBridge` and `JdbcEventStreamLog` to turn every durable turn into a **single unbroken logical SSE stream** across worker crashes, HITL suspensions, and pod restarts.
:::

## Dependencies

::: code-group

```xml [Maven]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.7.2</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-agui</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-agui")
}
```

:::

## Core Components

| Component | Responsibility |
| --- | --- |
| `AgUiRunner` | Container-agnostic facade managing direct AG-UI runs (`run`, `runSequenced`, `resumeApproval`, `steer`, `followUp`, `abort`, `getThreadStatus`) and durable turn endpoints (`submitTurn`, `getTurn`, `streamTurn`, `cancelTurn`, `reconcileTurn`, `resumeDurableApproval`). |
| `DurableAgUiStreamBridge` | `DurableTurnObserver` connecting `DurableTurnRuntime` to `EventStreamLog` so multi-attempt crashes, yields, and suspensions emit one logical stream (`open_spans_json` span closure, single `RUN_STARTED`, terminal-only `RUN_FINISHED`). |
| `EventStreamLog` | Monotonic sequence-numbered log (`InMemoryEventStreamLog` for single-node or `JdbcEventStreamLog` for multi-pod clusters) with writer-generation fencing, `StreamIdentity(sessionId, incarnation)`, and cursor trimming. |
| `AgUiEventMapper` | Lossless translator from `AgentEvent` records to AG-UI v1.0 frames (`RUN_*`, `REASONING_*`, `TEXT_MESSAGE_*`, `TOOL_CALL_*`, `STATE_SNAPSHOT`, `STATE_DELTA`, `CUSTOM`) enforcing valid open/close bracketing. |
| `AgUiJdkHttpHandler` | Pure-JDK `HttpHandler` supporting CORS, SSE keepalive heartbeats, `4 MiB` request limits, `Last-Event-ID` / `?afterSeq=` resumption, `AgUiHttpPrincipalResolver`, and `AgUiRunOptionsResolver`. |

## Durable Cross-Pod Resumable SSE Architecture

In a stateless Kubernetes cluster, the ingress pod holding the client's SSE connection is often not the worker pod executing the durable turn:

```text
Browser / Mobile Client                 Pod A (Ingress)                Pod B (Durable Worker)
  │                                       │                                │
  ├─ POST /agui/turns (Accept: SSE) ─────►│ submitTurn(principal)          │
  │                                       ├─► openhusky_turns (QUEUED)     │
  │                                       │                                │ claimNextRunnable()
  │                                       │                                ├─► DurableTurnRuntime
  │                                       │                                │     └─ DurableAgUiStreamBridge
  │                                       │◄── JdbcEventStreamPoller ◄─────┼───── appendFenced(seqId)
  │◄── SSE id: 1, 2, 3... ────────────────┤    (openhusky_run_events)      │       + open_spans_json
  │                                       │                                │
  │  (Network drop / Pod A restarts)      │                                │
  │                                       │                                │
  ├─ GET /agui/turns/{turnId}/events ────►│ (or Pod C)                     │
  │  Last-Event-ID: 3                     ├─► readAfter(seq > 3)           │
  │◄── SSE id: 4, 5 ... RUN_FINISHED ─────┤◄── tail live until terminal ───┘
```

1. **Subscribe-before-replay**: `AgUiRunStreamTailer` subscribes to `EventStreamLog` *before* reading persisted frames after `Last-Event-ID`, guaranteeing zero dropped frames during handoff from replay to live tailing.
2. **Persisted open-span closure (`open_spans_json`)**: Every `appendFenced(...)` atomically saves `EventStreamLog.OpenSpansSnapshot` (`openTextMessageId`, `openReasoningId`, `openToolCallIds`, `openStepIndex`). If Pod B dies mid-stream, Pod C reads `open_spans_json` during `claimWriterGeneration(...)` and synthesizes closing frames (`REASONING_END`, `TEXT_MESSAGE_END`, `TOOL_CALL_END`, `STEP_FINISHED`) before emitting new events.
3. **Single logical stream across suspensions**: `DurableAgUiStreamBridge` emits `RUN_STARTED` once per logical turn, emits `openhusky:turn_recovered` on recovery attempts, suppresses attempt-level `RUN_FINISHED` / `RUN_ERROR` on `SUSPENDED_WAITING_APPROVAL` or `SUSPENDED_UNKNOWN_EFFECT`, and calls `markTerminalFenced(...)` strictly when `TurnStatus.isTerminal()` commits.

## Hosting a Pure-JDK AG-UI Endpoint

Wire both direct and durable endpoints on a single `AgUiJdkHttpHandler`:

```java
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.InMemoryEventStreamLog;
import dev.openhusky.ai.util.HuskyExecutors;

import java.net.InetSocketAddress;
import java.time.Duration;

EventStreamLog eventStreamLog = new InMemoryEventStreamLog(); // Use JdbcEventStreamLog in multi-pod clusters

DurableAgUiStreamBridge streamBridge =
        DurableAgUiStreamBridge.attach(durableRuntime, eventStreamLog);

AgUiRunner runner = AgUiRunner.builder(agentRuntime)
        .approvalBroker(new AgUiApprovalBroker())
        .eventStreamLog(eventStreamLog)
        .durableTurnRuntime(durableRuntime)
        .durableStreamBridge(streamBridge)
        .emitInitialStateSnapshot(true)
        .build();

AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
        .principalResolver(exchange -> authenticateJwt(exchange.getRequestHeaders()))
        .heartbeatInterval(Duration.ofSeconds(15))
        .disconnectPolicy(AgUiJdkHttpHandler.DisconnectPolicy.DETACH)
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8080), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor("agui-http-"));
server.createContext("/agui", handler);
server.start();
```

## HTTP Routes (`AgUiJdkHttpHandler`)

### Direct Execution Routes

| Method & Path | Purpose |
| --- | --- |
| `POST /agui/run` | Starts a direct turn and streams AG-UI SSE events (supports `Last-Event-ID` replay with `EventStreamLog`). |
| `GET /agui/runs/{runId}/stream` | Re-attaches to an active or recently finished direct run stream from `Last-Event-ID` or `?afterSeq=`. |
| `GET /agui/threads/{threadId}/status` | Returns `ThreadStatus` (`IDLE`, `RUNNING`, `SUSPENDED_WAITING_APPROVAL`, pending approval details). |
| `POST /agui/steer` | Delivers a mid-turn `steer` instruction to a running thread. |
| `POST /agui/follow-up` | Queues a follow-up prompt for execution after the active turn. |
| `POST /agui/abort` | Cancels an in-flight run (`AbortSignal`). |
| `POST /agui/approve` | Submits an `ApprovalDecision` (including optional edited arguments) for `BLOCKING` or `SUSPEND` HITL; routes to `resumeDurableApproval` when `turnId` (or an active durable turn on `threadId`) matches. |

### Durable Turn Routes (Active When `DurableTurnRuntime` Is Wired)

| Method & Path | Purpose |
| --- | --- |
| `POST /agui/turns` | Submits a `TurnSubmission` (`USER_PROMPT`, `EXTERNAL`, `FOLLOW_UP`, `AG_UI`). Returns `202 Accepted` with sanitized `TurnView`, or `200 text/event-stream` when `Accept: text/event-stream` is sent. |
| `GET /agui/turns/{turnId}` | Returns sanitized `TurnView` (`403` on principal/tenant mismatch, `404` if missing). |
| `GET /agui/turns/{turnId}/events` (alias `/stream`) | Resumable cross-pod AG-UI SSE stream honoring `Last-Event-ID` (preferred) or `?afterSeq=`. |
| `POST /agui/turns/{turnId}/cancel` | Calls `cancelTurn` and returns updated `TurnView` (`200 OK`). |
| `POST /agui/turns/{turnId}/reconcile` | Operator-authorized (`TurnReconciliationPolicy`) reconciliation; returns `turn`, `turnResumed`, `journalStatus`, and `auditId`. |

## Event Mapping & OpenHusky Extensions

Beyond standard AG-UI text, reasoning, tool, and `RUN_*` frames, `AgUiEventMapper` maps every `0.7.2` runtime signal:

| Runtime Signal | AG-UI Wire Event | Payload Highlights |
| --- | --- | --- |
| `ToolResult.okWithState(...)` / `PlanToolkit` | `STATE_DELTA` (RFC 6902 JSON Patch) | Live updates to `/plan`, `/cart`, `/ui`, or custom namespaces; `null` values map to `remove` ops. |
| `KnowledgeToolkit` citations | `TOOL_CALL_RESULT` + `details.citations` | Structured `Citation` records (`id`, `title`, `sourceUri`, `snippet`, `score`, `metadata`). |
| `AgentEvent.AgentHandoff` | `CUSTOM` → `openhusky:agent_handoff` | `fromProfileId`, `toProfileId`, `reason`, `handoffCount`. |
| `AgentEvent.GuardrailTriggered` | `CUSTOM` → `openhusky:guardrail_triggered` | `direction`, `guardrailName`, `code`, `action`, `reason`. |
| `AgentEvent.QuotaExceeded` | `CUSTOM` → `openhusky:quota_exceeded` + HTTP `429` | `quotaType`, `reason`, `retryAfterMs` (plus HTTP `Retry-After` header). |
| `AgentEvent.ApprovalRequested` / `Resolved` | `CUSTOM` → `openhusky:approval_requested` / `resolved` | `approvalId`, `toolCallId`, `toolName`, `argumentsJson`, `mode`. |
| `AgentEvent.ToolCallProgress` | `CUSTOM` → `openhusky:tool_progress` | Live tool status messages emitted via `ToolContext#emitProgress`. |
| `AgentEvent.BackgroundTaskUpdated` / `ScheduleUpdated` | `CUSTOM` → `openhusky:background_task_updated` / `schedule_updated` | Async subagent and durable schedule status updates. |
| Durable recovery & unknown effect | `CUSTOM` → `openhusky:turn_recovered` / `turn_suspended_unknown_effect` | Surfaces worker failover recovery attempts and uncertain-effect reconciliation pauses. |

::: warning HTTP `429` & `409` Semantics
- When `QuotaPolicy` or `TurnQuotas` rejects admission before streaming starts, `AgUiJdkHttpHandler` and `OpenHuskyAgUiMvcController` return **HTTP `429 Too Many Requests`** with a `Retry-After` header.
- When `ConcurrentRunPolicy.REJECT` rejects a duplicate run or an approval/reconciliation state conflict occurs, **HTTP `409 Conflict`** is returned.
:::

## Next Steps

- [Resumable SSE & Events](/durable/events) — Deep dive into `DurableAgUiStreamBridge`, writer fencing, and `open_spans_json` recovery.
- [HITL & Unknown-Effect Reconciliation](/durable/interactions) — Learn how `POST /agui/approve` and `POST /agui/reconcile` drive suspended durable turns.
- [JDBC Multi-Pod Cluster](/integrations/cluster) — Persist `JdbcEventStreamLog` and `JdbcTurnStore` across Kubernetes replicas.
- [Session SPI & AG-UI HTTP API Reference](/reference/api-session-and-agui) — Exact JSON schemas for every AG-UI endpoint.
