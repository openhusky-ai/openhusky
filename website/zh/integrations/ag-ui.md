# AG-UI v1.0 流式协议（`openhusky-agui`）

`openhusky-agui` 完整实现 **AG-UI v1.0**（Agent-User Interaction Protocol）前后端双向流式协议，同时支持直接运行（`AgentRuntime`）与跨节点崩溃恢复的持久轮次（`DurableTurnRuntime`）。模块基于 JDK 内置 `com.sun.net.httpserver`（零 Servlet 依赖），或在 Spring Boot 中通过 `openhusky-spring-boot-starter` 自动装配 Spring MVC 控制器。

::: info 直接流式 vs. 跨 Pod 可续传持久流
单轮交互可直接由 `AgUiRunner` 驱动；挂载 `DurableAgUiStreamBridge` 与 `JdbcEventStreamLog` 后，即便经历 Worker 崩溃、HITL 审批挂起或入口 Pod 重启，客户端感知到的依然是**一条连续不断裂的逻辑 SSE 流**。
:::

## 依赖引入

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

## 核心组件

| 组件 | 职责 |
| :--- | :--- |
| `AgUiRunner` | 容器无关的执行桥接器，覆盖直接执行（`run`、`runSequenced`、`resumeApproval`、`steer`、`followUp`、`abort`、`getThreadStatus`）与持久轮次操作（`submitTurn`、`getTurn`、`streamTurn`、`cancelTurn`、`reconcileTurn`、`resumeDurableApproval`）。 |
| `DurableAgUiStreamBridge` | 注册到 `DurableTurnRuntime` 的 `DurableTurnObserver`，保证跨多轮崩溃接管、让出、重试与挂起始终输出单一逻辑流（`open_spans_json` 自动闭合、单次 `RUN_STARTED`、仅终态发送 `RUN_FINISHED`）。 |
| `EventStreamLog` | 单调递增序号的事件流日志 SPI（单机用 `InMemoryEventStreamLog`，多 Pod 集群用 `JdbcEventStreamLog`），内置写入代际栅栏、`StreamIdentity(sessionId, incarnation)` 与游标裁剪回退。 |
| `AgUiEventMapper` | 将内核 `AgentEvent` 无损映射为 AG-UI v1.0 帧（`RUN_*`、`REASONING_*`、`TEXT_MESSAGE_*`、`TOOL_CALL_*`、`STATE_SNAPSHOT`、`STATE_DELTA`、`CUSTOM`），并强制成对开闭不变量。 |
| `AgUiJdkHttpHandler` | 纯 JDK `HttpHandler`，提供 CORS、SSE 心跳保活、`4 MiB` 请求体上限、`Last-Event-ID` / `?afterSeq=` 断点续传，以及可插拔 `AgUiHttpPrincipalResolver` 与 `AgUiRunOptionsResolver`。 |

## 跨 Pod 可续传持久 SSE 架构

在无状态多 Pod 集群中，维持前端 SSE 长连接的接入节点往往不是执行 `DurableTurnRuntime` 的 Worker 节点：

```text
浏览器 / 移动端客户端                 Pod A（入口接入）                Pod B（持久 Worker）
  │                                       │                                │
  ├─ POST /agui/turns (Accept: SSE) ─────►│ submitTurn(principal)          │
  │                                       ├─► openhusky_turns (QUEUED)     │
  │                                       │                                │ claimNextRunnable()
  │                                       │                                ├─► DurableTurnRuntime
  │                                       │                                │     └─ DurableAgUiStreamBridge
  │                                       │◄── JdbcEventStreamPoller ◄─────┼───── appendFenced(seqId)
  │◄── SSE id: 1, 2, 3... ────────────────┤    (openhusky_run_events)      │       + open_spans_json
  │                                       │                                │
  │  （断网重连 / Pod A 重启）             │                                │
  │                                       │                                │
  ├─ GET /agui/turns/{turnId}/events ────►│（或路由到 Pod C）                │
  │  Last-Event-ID: 3                     ├─► readAfter(seq > 3)           │
  │◄── SSE id: 4, 5 ... RUN_FINISHED ─────┤◄── 实时追尾直至终态 ─────────────┘
```

1. **先订阅再回放（Subscribe-Before-Replay）**：`AgUiRunStreamTailer` 先向 `EventStreamLog` 注册实时订阅，再按 `Last-Event-ID` 批量拉取历史事件并按序号去重，杜绝回放与追尾切换期丢帧。
2. **持久化开放 Span 自动闭合（`open_spans_json`）**：每次 `appendFenced(...)` 均原子保存 `EventStreamLog.OpenSpansSnapshot`（记录未闭合的文本、思考、工具调用与步序号）。若 Pod B 在输出半途宕机，Pod C 在 `claimWriterGeneration(...)` 接管时会先补发精确闭合帧（`REASONING_END`、`TEXT_MESSAGE_END`、`TOOL_CALL_END`、`STEP_FINISHED`）再继续输出。
3. **跨挂起逻辑单流**：`DurableAgUiStreamBridge` 仅在逻辑 Turn 首次启动时发射一次 `RUN_STARTED`，恢复尝试改为发射 `openhusky:turn_recovered`；遇到 `SUSPENDED_WAITING_APPROVAL` 或 `SUSPENDED_UNKNOWN_EFFECT` 时抑制单次尝试结束帧，直到 `TurnStatus.isTerminal()` 提交才调用 `markTerminalFenced(...)` 发送权威 `RUN_FINISHED`。

## 纯 JDK 托管示例

在同一 `AgUiJdkHttpHandler` 上同时暴露直接流式与持久轮次端点：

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

EventStreamLog eventStreamLog = new InMemoryEventStreamLog(); // 多 Pod 集群替换为 JdbcEventStreamLog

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

## HTTP 路由一览（`AgUiJdkHttpHandler`）

### 直接执行路由

| 方法与路径 | 用途说明 |
| :--- | :--- |
| `POST /agui/run` | 启动直接会话并推送 AG-UI SSE 事件流（配合 `EventStreamLog` 支持 `Last-Event-ID` 回放）。 |
| `GET /agui/runs/{runId}/stream` | 携带 `Last-Event-ID` 或 `?afterSeq=` 重新挂载到正在运行或刚结束的直接 Run 事件流。 |
| `GET /agui/threads/{threadId}/status` | 查询线程状态 `ThreadStatus`（`IDLE`、`RUNNING`、`SUSPENDED_WAITING_APPROVAL` 及待审批详情）。 |
| `POST /agui/steer` | 向运行中的线程下发实时纠偏（`steer`）指令。 |
| `POST /agui/follow-up` | 在当前 Turn 之后追加队列追问。 |
| `POST /agui/abort` | 中止正在执行的 Run（`AbortSignal`）。 |
| `POST /agui/approve` | 提交 `ApprovalDecision`（支持 `BLOCKING` / `SUSPEND` 与参数改写）；若匹配 `turnId` 或活跃持久轮次则自动路由至 `resumeDurableApproval`。 |

### 持久轮次路由（配置 `DurableTurnRuntime` 后自动激活）

| 方法与路径 | 用途说明 |
| :--- | :--- |
| `POST /agui/turns` | 提交 `TurnSubmission`（`USER_PROMPT`、`EXTERNAL`、`FOLLOW_UP`、`AG_UI`）。默认返回 `202 Accepted`（脱敏 `TurnView`），携带 `Accept: text/event-stream` 则直接开启实时 SSE 流。 |
| `GET /agui/turns/{turnId}` | 查询脱敏后的 `TurnView`（跨租户越权返回 `403`，不存在返回 `404`）。 |
| `GET /agui/turns/{turnId}/events`（别名 `/stream`） | 跨 Pod 可断点续传的 AG-UI SSE 流，优先读取 `Last-Event-ID` 请求头，其次回退 `?afterSeq=`。 |
| `POST /agui/turns/{turnId}/cancel` | 调用 `cancelTurn` 并返回最新 `TurnView`（`200 OK`）。 |
| `POST /agui/turns/{turnId}/reconcile` | 受 `TurnReconciliationPolicy` 鉴权的对账端点；返回 `turn`、`turnResumed`、`journalStatus` 与 `auditId`。 |

## 0.7.2 事件映射与治理扩展

除标准文本、思考、工具与 `RUN_*` 帧外，`AgUiEventMapper` 将内核全部治理事件映射为语义完整的 AG-UI 帧：

| 运行时信号 | AG-UI 协议事件 | 关键载荷 |
| :--- | :--- | :--- |
| `ToolResult.okWithState(...)` / `PlanToolkit` | `STATE_DELTA`（RFC 6902 JSON Patch） | 实时同步 `/plan`、`/cart`、`/ui` 等命名空间；`null` 值自动映射为 `remove` 操作。 |
| `KnowledgeToolkit` 引用溯源 | `TOOL_CALL_RESULT` + `details.citations` | 结构化 `Citation` 对象（`id`、`title`、`sourceUri`、`snippet`、`score`、`metadata`）。 |
| `AgentEvent.AgentHandoff` | `CUSTOM` → `openhusky:agent_handoff` | `fromProfileId`、`toProfileId`、`reason`、`handoffCount`。 |
| `AgentEvent.GuardrailTriggered` | `CUSTOM` → `openhusky:guardrail_triggered` | `direction`、`guardrailName`、`code`、`action`、`reason`。 |
| `AgentEvent.QuotaExceeded` | `CUSTOM` → `openhusky:quota_exceeded` + HTTP `429` | `quotaType`、`reason`、`retryAfterMs`（准入拒载时附带 `Retry-After` 头）。 |
| `AgentEvent.ApprovalRequested` / `Resolved` | `CUSTOM` → `openhusky:approval_requested` / `resolved` | `approvalId`、`toolCallId`、`toolName`、`argumentsJson`、`mode`。 |
| `AgentEvent.ToolCallProgress` | `CUSTOM` → `openhusky:tool_progress` | 来自 `ToolContext#emitProgress` 的工具实时进度提示。 |
| `AgentEvent.BackgroundTaskUpdated` / `ScheduleUpdated` | `CUSTOM` → `openhusky:background_task_updated` / `schedule_updated` | 后台子代理与持久定时唤醒状态更新。 |
| 持久恢复与不确定副作用挂起 | `CUSTOM` → `openhusky:turn_recovered` / `turn_suspended_unknown_effect` | 标示 Worker 接管恢复尝试与等待人工对账的副作用挂起。 |

::: warning HTTP `429` 与 `409` 状态码语义
- `QuotaPolicy` 或 `TurnQuotas` 在流式启动前拒载时，返回 **HTTP `429 Too Many Requests`** 并附带 `Retry-After` 响应头。
- `ConcurrentRunPolicy.REJECT` 拦截并发冲突，或审批/对账发生状态冲突时，返回 **HTTP `409 Conflict`**。
:::

## 下一步

- [可续传 SSE 与事件流](/zh/durable/events) — 深入理解 `DurableAgUiStreamBridge`、写入栅栏与 `open_spans_json` 恢复机制。
- [人工审批与副作用对账](/zh/durable/interactions) — 了解 `POST /agui/approve` 与 `POST /agui/reconcile` 如何驱动挂起轮次恢复。
- [多 Pod JDBC 集群](/zh/integrations/cluster) — 使用 `JdbcEventStreamLog` 与 `JdbcTurnStore` 持久化集群状态。
- [Session SPI 与 AG-UI HTTP 参考](/zh/reference/api-session-and-agui) — 查看全部 AG-UI 端点的完整 JSON 结构。
