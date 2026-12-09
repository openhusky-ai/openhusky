# AG-UI v1.0 流式协议 (`openhusky-agui`)

`openhusky-agui` 为 OpenHusky 微内核提供符合 [AG-UI v1.0](https://docs.ag-ui.com) 规范的流式事件映射、线程会话调度、非竞态人工审批（HITL）桥接以及零 Servlet API 的原生 JDK 17+ HTTP/SSE 服务端实现（JDK 21+ 自动虚拟线程）。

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

## 核心架构与协议边界

`openhusky-agui` 严格遵守零重型框架依赖原则，核心组件分为三层：

1. **事件与编解码层（`AgUiEvent`、`AgUiEventMapper`、`AgUiSseCodec`）**：将 `AgentEvent` 有状态地映射为 21 种符合 AG-UI v1.0 规范的密封事件，并在整个流生命周期内强制维持 `START` / `END` 成对闭合不变量。
2. **容器无关执行桥接层（`AgUiRunner`、`AgUiApprovalBroker`）**：管理按 `threadId` 索引的活跃会话、单一活跃运行互斥保护、多租户归属鉴权以及基于 `CompletableFuture` 的审批挂起与恢复。
3. **HTTP/SSE 传输层（`AgUiJdkHttpHandler`）**：基于标准 JDK `com.sun.net.httpserver.HttpHandler` 直接暴露标准 POST 与 SSE 接口；Spring Boot Web 应用也可通过 `openhusky-spring-boot-starter` 的 `OpenHuskyAgUiMvcController` 无缝桥接至 `SseEmitter`。

---

## `AgentEvent` → `AgUiEvent` 完整映射矩阵

`AgUiEventMapper`（内部使用 `ReentrantLock` 保证线程安全）将核心运行时事件流一一对应地转换并自动闭合前序打开的推理、文本或工具调用段落：

| `AgentEvent` 源事件 | 映射生成的 `AgUiEvent` | 关键载荷与状态机语义 |
|---|---|---|
| `AgentEvent.RunStarted` | `RUN_STARTED` | 携带 `threadId`、`runId`、`timestamp`；若启用 `emitInitialStateSnapshot`，随后立即发射 `STATE_SNAPSHOT`。 |
| `AgentEvent.StepStarted` | `STEP_STARTED` | 先自动闭合任何尚未结束的推理、文本或工具段，随后以 `stepName = "step-" + stepIndex` 开启新步。 |
| `AgentEvent.StepFinished` | *（聚合至 `STEP_FINISHED`）* | 暂存当前步 `TokenUsage`，在下一步开启或运行收尾闭合 `STEP_FINISHED` 时写入 `metadata.usage` 与 `metadata.contextTokens`。 |
| `AgentEvent.ThinkingDelta` | `REASONING_START` → `REASONING_MESSAGE_START` → `REASONING_MESSAGE_CONTENT` | 若存在未关闭文本段则先闭合文本，随后流式推送思维链增量。 |
| `AgentEvent.TextDelta` | `TEXT_MESSAGE_START` → `TEXT_MESSAGE_CONTENT` | 若存在未关闭推理段则先闭合推理，随后流式推送助手正文增量。 |
| `AgentEvent.ToolCallDelta` | `TOOL_CALL_START` → `TOOL_CALL_ARGS` | 自动闭合前序推理与文本段，流式输出工具参数 JSON 增量。 |
| `AgentEvent.ToolCallStarted` | `TOOL_CALL_START` / `TOOL_CALL_ARGS` / `TOOL_CALL_END` | 若此前未经过流式参数帧则补齐 `START`/`ARGS`，随后闭合参数流（`TOOL_CALL_END`）。 |
| `AgentEvent.ToolCallFinished` | `TOOL_CALL_RESULT`（必要时补齐 `END`） | 携带 `content`、`role="tool"`，并在 `metadata` 中附带 `toolName`、`isError`、`durationMs` 与 `details`（面向前端卡片的结构化载荷，不计入模型 Token）。 |
| `AgentEvent.StateDelta` | `STATE_DELTA` | 转换为 `/<namespace>/<key>` 路径的 RFC 6902 `JsonPatchOp`：`null` 值生成 `remove`，非空值生成 `add`。 |
| `AgentEvent.RunFinished` | `STEP_FINISHED` → `RUN_FINISHED` | 闭合全部未关闭段落，映射 `outcome`（`success` / `aborted` / `error`）、`usage` 与 `metadata.terminationReason` / `durationMs`。 |
| `AgentEvent.RunError` | `STEP_FINISHED` → `RUN_ERROR` | 闭合全部未关闭段落，携带 `message` 与异常全类名 `code`。 |
| `AgentEvent.ApprovalRequested` | `CUSTOM`（`openhusky:approval_requested`） | `value` 包含 `approvalId`、`toolCallId`、`toolName`、`argumentsJson`、`reason`。 |
| `AgentEvent.ApprovalResolved` | `CUSTOM`（`openhusky:approval_resolved`） | `value` 包含 `approvalId`、`toolName`、`approved`、`reason`、`modified`，并在改写参数时附带 `effectiveArgumentsJson`。 |
| `AgentEvent.ToolCallProgress` | `CUSTOM`（`openhusky:tool_progress`） | `value` 包含 `toolCallId`、`toolName`、`message`。 |
| `AgentEvent.SteeringApplied` | `CUSTOM`（`openhusky:steering_applied`） | `value` 包含 `steeringText`、`skippedToolsCount`。 |
| `AgentEvent.CompactionApplied` | `CUSTOM`（`openhusky:compaction_applied`） | `value` 包含 `messagesBefore`、`messagesAfter`。 |
| `AgentEvent.ModelChanged` | `CUSTOM`（`openhusky:model_changed`） | `value` 包含 `providerId`、`modelId`、`reasoningEffort`。 |
| `AgentEvent.PermissionPolicyChanged` | `CUSTOM`（`openhusky:permission_policy_changed`） | `value` 包含 `modeName`。 |
| `AgentEvent.DoomLoopDetected` | `CUSTOM`（`openhusky:doom_loop_detected`） | `value` 包含 `toolName`、`consecutiveCount`、`action`（`NUDGE` / `BREAK`）。 |
| `AgentEvent.ModelRetryScheduled` | `CUSTOM`（`openhusky:model_retry`） | `value` 包含 `attempt`、`maxRetries`、`delayMs`、`nextRetryAt`、`reason`。 |

*注：`TurnStarted` 与 `TurnFinished` 已由 `RUN_*`、`STEP_*` 与 `TEXT_MESSAGE_*` 边界完整涵盖，映射层不重复输出冗余事件；此外 `AgUiEvent` 密封层次还包含 `MESSAGES_SNAPSHOT` 类型供状态重建使用。*

---

## `AgUiRunner` 与 `AgUiApprovalBroker` 生命周期

### `AgUiRunner`

- **单一活跃运行互斥**：通过 `ConcurrentHashMap<String, AgentSession>` 追踪当前运行中的 `threadId`。若对同一 `threadId` 并发发起第二个 `/run` 请求，立即拒绝（跨租户抛出 `SessionAccessDeniedException` 映射 HTTP `403`，同租户抛出 `ConcurrentRunException` 映射 HTTP `409 Conflict`）。
- **默认注入上下文键（`AgUiContextKeys`）**：自动将 `AgUiContextKeys.STATE`（`"agui.state"`）、`CONTEXT`（`"agui.context"`）、`THREAD_ID`（`"agui.threadId"`）与 `RUN_ID`（`"agui.runId"`）注入 `ToolContext.attributes()`；不可信的 `forwardedProps` **绝不**自动注入。
- **默认初始状态快照**：`emitInitialStateSnapshot` 默认为 `true`，在 `RUN_STARTED` 之后若会话分支已有 `projectedState()`，自动向客户端推送一条 `STATE_SNAPSHOT`，确保页面刷新重连后无需额外接口即可恢复共享状态。
- **控制权校验与优雅停机**：`steer`、`followUp`、`abort`、`approve`（同时支持 `BLOCKING` 协调器与 `SUSPEND` 跨 Pod 恢复）与 `threadStatus` 均强制执行 `AgentRuntime.sessionAccessPolicy()` 校验；`POST /approve` 支持为 `APPROVE_ONCE` 传递可选 `modifiedArguments`（JSON 对象）或 `modifiedArgumentsJson`（JSON 字符串），非法请求返回 HTTP `400`。进程退出时调用 `runner.abortAll("Server shutting down")` 可一次性中止所有运行中的线程并取消全部待审批请求。

### 可续传 SSE 流与多 Pod 端点（RFC-014）

`AgUiRunner`、`AgUiJdkHttpHandler` 与 `OpenHuskyAgUiMvcController` 通过零 JDBC 的 `EventStreamLog` SPI（默认 `InMemoryEventStreamLog`，多 Pod 集群切换 `openhusky-cluster-jdbc` 的 `JdbcEventStreamLog`）原生支持跨节点无漏帧断线续传：

- `AgUiSseCodec` 在 `sequenceId > 0` 时为每帧 SSE 写入递增 `id: <seq>`。
- **`GET /runs/{runId}/stream`**（通过 `Last-Event-ID` 请求头或 `?afterSeq=` 参数）：执行 **先订阅再回放去重** 算法，移动端切后台或页面刷新后可在集群任意 Pod 上无漏帧续传活跃或刚结束的 SSE 流（游标过期时自动回退下发 `STATE_SNAPSHOT` + `MESSAGES_SNAPSHOT`）。
- **`POST /follow-up`**：向 `RunControlPlane` 持久化写入追问指令（返回 `202 Accepted`），并在无活跃租约时原子接管执行。
- **`GET /threads/{threadId}/status`**：返回 `{"threadId", "state": "IDLE|RUNNING|SUSPENDED_WAITING_APPROVAL", "activeRunId", "pendingApproval": {...}}`，帮助重连前端准确恢复界面状态。
- **挂起式 HITL `POST /approve`**：在 `ApprovalMode.SUSPEND` 模式下，任意收到回调的 Pod 防重认领 `approvalId`、解析当次 `RunOptions`、调用 `AgentSession.resumeApproval(...)` 并以 SSE 流式返回续跑结果（或按 `Accept: application/json` 返回 `200 OK` JSON）。详见[无状态多 Pod 集群与 JDBC](/zh/integrations/cluster)。

### `AgUiApprovalBroker`

`AgUiApprovalBroker` 实现了 `ApprovalDecision.Handler` 接口（默认审批超时为 `Duration.ofMinutes(5)`）：

1. 在发出 SSE `openhusky:approval_requested` 之前，框架先同步调用 `prepareApproval(request)` 将 `(sessionId, CompletableFuture)` 预置入待审批映射表。
2. 虚拟线程在 `requestApproval(request, signal)` 中阻塞等待前端通过 `POST /approve` 投递结果；若在此期间客户端调用 `/abort`、运行超时或连接按 `DisconnectPolicy.ABORT` 断开，`cancelForSession` / `AbortSignal` 会立即唤醒并返回拒绝结果。

---

## 配置 `AgUiJdkHttpHandler` 与 JDK 内置 `HttpServer`

挂载到 JDK 内置 `HttpServer` 时，**务必配置非阻塞并发执行器**（推荐 `HuskyExecutors.newVirtualOrCachedExecutor()`——在 JDK 21+ 自动启用虚拟线程，在 JDK 17 自动降级为命名守护缓存线程池），否则在活跃 `/run` 长连接占用线程池期间，并发到达的 `/approve`、`/steer` 或 `/abort` 控制请求将被阻塞，导致人工审批死锁。

```java
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.agui.AgUiHttpPrincipalResolver;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.Principal;

import dev.openhusky.ai.util.HuskyExecutors;

import java.net.InetSocketAddress;
import java.time.Duration;

AgUiApprovalBroker approvalBroker = new AgUiApprovalBroker(Duration.ofMinutes(5));

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(modelSpec)
        .toolsFrom(orderTools)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allowReadOnlyTools()
                .requireApproval("refund_order")
                .build())
        .approvalHandler(approvalBroker)
        .build();

AgUiRunner runner = AgUiRunner.builder(runtime)
        .approvalBroker(approvalBroker)
        .emitInitialStateSnapshot(true)
        .build();

AgUiHttpPrincipalResolver principalResolver = exchange -> {
    String token = exchange.getRequestHeaders().getFirst("Authorization");
    if (token == null || !token.startsWith("Bearer ")) {
        throw AgUiAuthException.unauthorized("Missing Bearer token");
    }
    return verifyTokenAndExtractPrincipal(token.substring(7).trim());
};

AgUiJdkHttpHandler aguiHandler = AgUiJdkHttpHandler.builder(runner)
        .principalResolver(principalResolver)
        .runOptionsResolver((exchange, input, principal) -> resolveTenantRunOptions(exchange, principal))
        .inputTransformer((exchange, input, principal) -> normalizeInput(input))
        .heartbeatInterval(Duration.ofSeconds(15)) // SSE 流自动附带 X-Accel-Buffering: no
        .disconnectPolicy(AgUiJdkHttpHandler.DisconnectPolicy.DETACH)
        .maxRequestBodyBytes(AgUiJdkHttpHandler.DEFAULT_MAX_REQUEST_BODY_BYTES) // 4 MiB
        .corsAllowOrigin("https://app.example.com")
        .build();

HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", 8080), 0);
server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor());
server.createContext("/agui", aguiHandler);
server.start();
```

### `DisconnectPolicy` 与心跳配置

| `DisconnectPolicy` | 行为说明 | 适用场景 |
|---|---|---|
| `DETACH` *（默认值）* | SSE 写入失败（客户端断连或页面刷新）时停止写流与心跳，但允许后端运行继续完成并持久化至 `SessionStore` | 移动端弱网、多端重连、不允许后台工具写操作半途中断的持久化任务 |
| `ABORT` | SSE 写入失败时立即触发 `AbortSignal.Controller.abort(...)`，级联终止 LLM 流、工具执行与挂起审批 | 强交互即时取消场景，避免无人消费的下游 Token 消耗 |

### 会话历史回放、双轨 UI 渲染与标题派生（`AgUiSessionProjector`）

使用 `AgUiSessionProjector` 可从 `session.history()`（包含 `CompactionEntry` 之前的完整 `MessageEntry` 历史）无损重构 AG-UI 标准消息列表：

- `AgUiSessionProjector.toMessages(branch)`：输出标准 `user`（文本/多模态）、`assistant`（`content`、`reasoning`、AG-UI `{id, type:"function", function:{name, arguments}}`）与 `tool`（`toolCallId`、`toolName`、`content`、`isError`、持久化 `details`、`modifiedArguments`）。
- `AgUiSessionProjector.toMessagesSnapshot(branch)`：构建 `AgUiEvent.MessagesSnapshot`。
- `AgUiSessionProjector.deriveTitle(branch)`：优先返回最新 `SessionInfoEntry.title()`，否则回退为折叠空白后的首条真实用户提问。

#### 双轨前端渲染模式（时间线卡片 vs. 全局工作区状态）

OpenHusky 将**锚定在对话时间线上的卡片组件**与**跨轮次持久化的全局工作区状态**清晰拆分为两条轨道，让实时流式推送与刷新回放共用同一套渲染逻辑：

| UI 轨道 | 实时 SSE 事件 | 刷新 / 重连回放来源 | 典型组件 |
|---|---|---|---|
| **轨道一：时间线卡片与 Next Actions** | `TOOL_CALL_RESULT`（`event.metadata.toolName` + `event.metadata.details`） | `MESSAGES_SNAPSHOT`（`msg.role === 'tool'` 的 `msg.toolName` + `msg.details`） | 商品卡片、参数对比表、订单凭证、上下文 Next Actions 推荐胶囊（常搭配 `@Tool(endsTurnOnSuccess = true)` 实现零额外 LLM 轮次渲染）。 |
| **轨道二：全局工作区状态** | `STATE_SNAPSHOT` + RFC 6902 `STATE_DELTA` | `STATE_SNAPSHOT`（启动运行或重连时自动下发） | 跨轮次常驻面板：购物车、商城筛选条件、结账抽屉、侧边栏表单或已打开文件列表。 |

由于 `AgUiEventMapper` 在实时 `TOOL_CALL_RESULT` 中同时提供 `metadata.toolName` 与 `metadata.details`，而 `AgUiSessionProjector` 在 `MESSAGES_SNAPSHOT` 中同样提供 `msg.toolName` 与 `msg.details`，前端可直接用同一张组件路由表渲染实时帧与历史回放，无需在全局 `STATE_SNAPSHOT` 中冗余拷贝每轮卡片数据。

---

## 前端消费示例（`fetch` + SSE + `/steer` / `/abort` / `/approve`）

```typescript
const threadId = 'order-1042'

// 1. 发起流式对话（POST /agui/run）
const response = await fetch('/agui/run', {
  method: 'POST',
  headers: {
    'Content-Type': 'application/json',
    'Authorization': `Bearer ${accessToken}`,
  },
  body: JSON.stringify({
    threadId,
    runId: crypto.randomUUID(),
    messages: [{ id: 'm1', role: 'user', content: '查询订单 #1042 并在确认后执行退款。' }],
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
        // 轨道一：通过 metadata.toolName + metadata.details 渲染时间线卡片 / Next Actions
        // 刷新页面时直接用 MESSAGES_SNAPSHOT 中 tool 消息的 msg.toolName + msg.details 走同一渲染器
        if (event.metadata?.details) {
          renderTimelineCard(event.toolCallId, event.metadata.toolName, event.metadata.details)
        }
        break
      case 'STATE_DELTA':
        // 轨道二：通过 RFC 6902 patch 增量同步购物车、侧边栏等全局状态
        applyJsonPatch(event.delta)
        break
      case 'CUSTOM':
        if (event.name === 'openhusky:approval_requested') {
          showApprovalModal(event.value) // 包含 approvalId, toolName, argumentsJson
        } else if (event.name === 'openhusky:tool_progress') {
          updateToolProgress(event.value.toolCallId, event.value.message)
        }
        break
    }
  }
}

// 2. 提交人工审批决策（APPROVE_ONCE | APPROVE_SESSION | REJECT）
async function submitApproval(approvalId: string, decision: 'APPROVE_ONCE' | 'APPROVE_SESSION' | 'REJECT') {
  await fetch('/agui/approve', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${accessToken}` },
    body: JSON.stringify({ approvalId, decision, reason: '操作员已复核确认' }),
  })
}

// 3. 运行中实时纠偏与中止
async function steerRun(instruction: string) {
  await fetch('/agui/steer', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${accessToken}` },
    body: JSON.stringify({ threadId, instruction }),
  })
}

async function abortRun(reason: string) {
  await fetch('/agui/abort', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${accessToken}` },
    body: JSON.stringify({ threadId, reason }),
  })
}
```
