# 会话存储 SPI 与 AG-UI HTTP 协议参考

本文档汇总 `openhusky-session`（`dev.openhusky.session.*`）与 `openhusky-agui`（`dev.openhusky.agui.*`）在 **`0.6.0`** 版本的存储 SPI 契约与 HTTP/SSE 线协议规范。

---

## `SessionStore` 存储 SPI（`dev.openhusky.session`）

实现 `SessionStore` 即可将 OpenHusky 的事件溯源会话树接入任意数据库或存储引擎：

| 方法 | 契约语义 |
|---|---|
| `SessionHeader create(SessionHeader header)` | 创建新会话头；若 `header.id()` 已存在则抛出 `SessionException`。 |
| `Optional<SessionHeader> getHeader(String sessionId)` | 查询会话元数据（`tenantId`、`principalId`、`parentSessionId`、`metadata`）。 |
| `SessionEntry append(String sessionId, SessionEntry entry)` | 追加条目并推进活跃叶子指针；若会话尚不存在则以 `SessionHeader.defaults(sessionId)` 初始化。 |
| `SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> entryFactory)` | **原子操作**：读取当前叶子 → 构造新条目 → 校验 `parentId` 一致性 → 持久化 → 推进活跃叶子，防止并发写入产生意外兄弟分支。 |
| `SessionEntry appendToLeafIfMatch(String sessionId, String expectedLeafId, Function<String, SessionEntry> entryFactory)` | 乐观锁 CAS 追加：原子校验当前叶子等于 `expectedLeafId`，不匹配抛出 `StaleSessionWriteException`。 |
| `SessionEntry appendToLeafFenced(String sessionId, long expectedEpoch, Function<String, SessionEntry> entryFactory)` | 带 Fencing 校验追加：原子校验单调递增 `fencing_epoch`，防止失联旧 Pod 恢复后覆盖新 Pod 写入。 |
| `Optional<String> currentLeafId(String sessionId)` | 返回当前活跃叶子节点 ID。 |
| `void setLeaf(String sessionId, String leafEntryId)` | 将活跃叶子指针移动到指定历史节点（非破坏性 `rewindTo`）。 |
| `List<SessionEntry> getBranch(String sessionId, String leafEntryId)` | 返回从根到目标叶子的有序列表（`leafEntryId == null` 表示当前活跃叶子，等同默认方法 `getActiveBranch(sessionId)`）。 |
| `List<SessionEntry> getAllEntries(String sessionId)` | 按追加顺序返回整棵会话树的全部条目（用于前端树形视图、导出与审计）。 |
| `String fork(String sourceSessionId, String fromEntryId, String targetSessionId)` | 复制截至 `fromEntryId` 的祖先链并分叉出新会话（另提供自定义 `SessionHeader` 重载）。 |
| `List<SessionSummary> list(SessionQuery query)` | 按 `tenantId`、`principalId`、`agentId`、`sessionKey`、`textQuery`、`includeForkedChildren`、`limit`、`offset` 检索会话摘要。 |
| `boolean delete(String sessionId)` | 删除指定会话及其全部节点。 |

### `SessionEntry` 8 种密封条目类型

1. `MessageEntry` — 无损持久化 `openhusky-ai` `Message`（`SystemMessage`、`UserMessage`、`AssistantMessage`、`ToolMessage`）
2. `CompactionEntry` — 压缩摘要 + `firstKeptEntryId` 锚点 + `tokensBefore` + `metadata`
3. `StatePatchEntry` — 命名空间 + 保留 `null` 语义的状态补丁（`null` 表示删除对应键）
4. `ModelChangeEntry` — `providerId`、`modelId`、`reasoningEffort`
5. `SessionInfoEntry` — 只追加会话标题与元数据更新
6. `CustomEntry` — 扩展载荷（`modelVisible = true` 时自动投影为 `UserMessage`）
7. `ApprovalGrantEntry` — 按 `policyFingerprint` 隔离的跨 Pod `APPROVE_SESSION` 授权记录（`cleared = true` 表示失效清空）
8. `PendingApprovalEntry` — 面向 `ApprovalMode.SUSPEND` 的零密钥持久化挂起检查点（`PENDING` / `RESOLVED` / `SUPERSEDED` / `CANCELLED`）

---

## `AgUiRunner`、`EventStreamLog`、`AgUiApprovalBroker` 与 `AgUiSseCodec`

包路径：`dev.openhusky.agui` · 容器无关的 AG-UI 运行时桥接层，可无缝嵌入 JDK `HttpServer`、Spring MVC、WebFlux、Quarkus 或 Netty。

### `AgUiRunner`

| 方法 | 说明 |
|---|---|
| `AgUiRunner.builder(AgentRuntime)` | 支持 `.approvalBroker(AgUiApprovalBroker)`、`.eventStreamLog(EventStreamLog)`、`.emitInitialStateSnapshot(boolean)`、`.principalResolver(Function<AgUiRunInput, Principal>)`、`.sessionResolver(BiFunction<AgUiRunInput, Principal, AgentSession>)`。 |
| `RunResult run(AgUiRunInput input, Principal authenticatedPrincipal, RunOptions, AbortSignal signal, Consumer<AgUiEvent> sink)` | 同步执行一次 AG-UI Run，并将映射后的 `AgUiEvent` 实时推入 `sink`（同时附带递增序号写入 `EventStreamLog`）；自动执行 `SessionAccessPolicy` 与 `ConcurrentRunPolicy`。 |
| `boolean steer(String threadId, String instruction, Principal principal)` | 鉴权后经 `RunControlPlane` 向活跃 `threadId` 投递纠偏指令（单机与跨 Pod 均生效）。 |
| `boolean followUp(String threadId, String instruction, Principal principal)` | 鉴权后持久化投递追问指令，并在无活跃租约时原子接管执行。 |
| `boolean abort(String threadId, String reason, Principal principal)` | 鉴权后取消本地或远端 Pod 的活跃运行并释放挂起审批。 |
| `boolean approve(String approvalId, ApprovalDecision decision, Principal principal)` | 校验权限后完成 `BLOCKING` 审批，或在 `SUSPEND` 模式下触发跨 Pod `resumeApproval(...)`。 |
| `ThreadStatus threadStatus(String threadId, Principal principal)` | 查询线程当前状态（`IDLE` / `RUNNING` / `SUSPENDED_WAITING_APPROVAL`、`activeRunId`、`pendingApproval`）。 |
| `boolean isRunning(String threadId)` | 查询指定 `threadId` 当前是否存在运行中的任务。 |
| `int abortAll(String reason)` | 中止全部活跃任务并取消所有待审批请求（用于优雅停机）。 |

### `EventStreamLog` 与 `AgUiSseCodec`

- `EventStreamLog`（默认 `InMemoryEventStreamLog`，多 Pod 集群切换 `openhusky-cluster-jdbc` 的 `JdbcEventStreamLog`）：`append`、`readAfter`、`markTerminal`、`hasCursor`、`subscribe`。
- `AgUiSseCodec.encodeJson(AgUiEvent)` — 使用独立的 `ObjectMapper` 副本序列化为带顶层 `"type"` 字段的单行 JSON（忽略 `null` 字段）。
- `AgUiSseCodec.encodeSseFrame(AgUiEvent)` / `encodeSseFrame(long sequenceId, AgUiEvent)` — 格式化为标准 SSE 帧（`sequenceId > 0` 时附带 `id: <seq>\n`）。
- `AgUiSseCodec.readSseStream(InputStream, AbortSignal, Consumer<JsonNode>)` — 客户端 SSE 流式解析器。

---

## `AgUiJdkHttpHandler` HTTP 接口规范

挂载到 JDK `HttpServer`（必须配置 `server.setExecutor(HuskyExecutors.newVirtualOrCachedExecutor())`）后，自动暴露以下 7 个路由及 `OPTIONS` CORS 预检；Spring Boot Web 环境下由 `OpenHuskyAgUiMvcController` 暴露相同契约的接口（默认前缀 `/agui`）。

### `Builder` 配置项

| 配置方法 | 默认值 | 说明 |
|---|---|---|
| `principalResolver(AgUiHttpPrincipalResolver)` | `null` | 在进入 `AgUiRunner` 前统一鉴权；返回 `null` 响应 `401`，抛出 `AgUiAuthException` 响应 `401` 或 `403`。 |
| `heartbeatInterval(Duration)` | `15s` | SSE 保活注释帧（`: keepalive\n\n`）发送间隔；`null` 或 `<= 0` 关闭心跳。 |
| `disconnectPolicy(DisconnectPolicy)` | `DETACH` | 客户端断连策略：`DETACH` 仅停止写流但允许持久化任务继续完成；`ABORT` 立即取消 Run。 |
| `maxRequestBodyBytes(int)` | `4 MiB` (`4194304`) | 请求体字节上限，超出返回 `413 Payload Too Large`。 |
| `corsAllowOrigin(String)` / `corsAllowHeaders(String)` | `"*"` / `"Content-Type, Authorization, Accept"` | CORS 响应头配置。 |

### 1. `POST /run`（或挂载根路径 `/`）— 流式运行 Agent

**请求体（`application/json` — AG-UI `RunAgentInput`）：**

```json
{
  "threadId": "order-1042",
  "runId": "run-001",
  "messages": [
    { "id": "m1", "role": "user", "content": "查一下订单 #1042 并高亮匹配商品。" }
  ]
}
```

*（同样支持多模态 `content` 数组，包含 `{"type":"text","text":"..."}` 与 `{"type":"image","url":"..."}` / `{"type":"binary","mimeType":"image/png","data":"..."}`。）*

**响应（`200 OK`，`Content-Type: text/event-stream; charset=utf-8`）：**

```text
data: {"type":"RUN_STARTED","threadId":"order-1042","runId":"run-001","timestamp":1764480000000}

data: {"type":"TEXT_MESSAGE_CONTENT","messageId":"...","delta":"订单 #1042 正在运输中。"}

data: {"type":"STATE_DELTA","delta":[{"op":"add","path":"/storefront/cart","value":{...}}]}

data: {"type":"RUN_FINISHED","threadId":"order-1042","runId":"run-001","outcome":"success","timestamp":1764480002400}
```

### 2. `POST /steer` — 运行中实时纠偏

```json
// 请求
{ "threadId": "order-1042", "instruction": "只看 200 美元以内的防水款。" }

// 响应 (200 OK)
{ "accepted": true }
```

### 3. `POST /abort` — 中止运行中的任务

```json
// 请求
{ "threadId": "order-1042", "reason": "用户点击停止" }

// 响应 (200 OK)
{ "aborted": true }
```

### 4. `POST /approve` — 提交 HITL 人工审批结果（阻塞或挂起模式）

```json
// 请求 (decision: "APPROVE_ONCE" | "APPROVE_SESSION" | "REJECT"；APPROVE_ONCE 支持可选 modifiedArguments)
{ "approvalId": "appr-7f2a", "threadId": "order-1042", "decision": "APPROVE_ONCE", "reason": "用户已确认下单" }

// 响应（阻塞模式返回 200 OK JSON；挂起模式默认流式返回续跑 SSE，带 Accept: application/json 时返回 JSON）
{ "resolved": true }
```

### 5. `POST /follow-up` — 持久化追问队列

```json
// 请求
{ "threadId": "order-1042", "instruction": "请用两点总结最终建议。" }

// 响应 (202 Accepted)
{ "accepted": true }
```

### 6. `GET /runs/{runId}/stream` — 跨 Pod 可续传 SSE 重连

通过 `Last-Event-ID: <seq>` 请求头（或 `?afterSeq=<seq>` 参数）在任意 Pod 上续传活跃或刚结束的运行流（采用先订阅再回放去重算法，游标过期时自动回退下发 `STATE_SNAPSHOT` + `MESSAGES_SNAPSHOT`）。

### 7. `GET /threads/{threadId}/status` — 查询线程与挂起审批状态

```json
// 响应 (200 OK)
{
  "threadId": "order-1042",
  "state": "SUSPENDED_WAITING_APPROVAL",
  "activeRunId": "run-001",
  "pendingApproval": { "approvalId": "appr-7f2a", "toolName": "refund_order" }
}
```

### 错误状态码约定（统一 JSON：`{"error": "..."}`）

| HTTP 状态码 | 触发场景 |
|---|---|
| `400 Bad Request` | 请求体为空、JSON 非法、`modifiedArguments` 格式错误、缺少必填字段或触发 `SessionCorruptionException`。 |
| `401 Unauthorized` | `AgUiHttpPrincipalResolver` / `SpringAgUiPrincipalResolver` 返回 `null` 或抛出 `AgUiAuthException.unauthorized(...)`。 |
| `403 Forbidden` | `AgUiAuthException.forbidden(...)` 或跨租户访问触发 `SessionAccessDeniedException`。 |
| `404 Not Found` | 未知路由路径。 |
| `405 Method Not Allowed` | 目标路由不支持的 HTTP 方法。 |
| `409 Conflict` | `ConcurrentRunPolicy.REJECT` 下的活跃会话冲突，或 `/approve` 重复认领已消费的 `approvalId`。 |
| `413 Payload Too Large` | 请求体超过 `maxRequestBodyBytes` 上限（仅 `AgUiJdkHttpHandler`）。 |
| `503 Service Unavailable` | `AgentRuntime.shutdownGracefully(...)` 优雅停机期间拒绝新请求（`RuntimeShuttingDownException`）。 |
