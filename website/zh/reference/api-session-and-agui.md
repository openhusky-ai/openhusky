# 会话存储 SPI 与 AG-UI HTTP 协议参考

本文档汇总 `openhusky-session`（`dev.openhusky.session.*`）与 `openhusky-agui`（`dev.openhusky.agui.*`）在 **`0.3.0`** 版本的存储 SPI 契约与 HTTP/SSE 线协议规范。

---

## `SessionStore` 存储 SPI（`dev.openhusky.session`）

实现 `SessionStore` 即可将 OpenHusky 的事件溯源会话树接入任意数据库或存储引擎：

| 方法 | 契约语义 |
|---|---|
| `SessionHeader create(SessionHeader header)` | 创建新会话头；若 `header.id()` 已存在则抛出 `SessionException`。 |
| `Optional<SessionHeader> getHeader(String sessionId)` | 查询会话元数据（`tenantId`、`principalId`、`parentSessionId`、`metadata`）。 |
| `SessionEntry append(String sessionId, SessionEntry entry)` | 追加条目并推进活跃叶子指针；若会话尚不存在则以 `SessionHeader.defaults(sessionId)` 初始化。 |
| `SessionEntry appendToLeaf(String sessionId, Function<String, SessionEntry> entryFactory)` | **原子操作**：读取当前叶子 → 构造新条目 → 校验 `parentId` 一致性 → 持久化 → 推进活跃叶子，防止并发写入产生意外兄弟分支。 |
| `Optional<String> currentLeafId(String sessionId)` | 返回当前活跃叶子节点 ID。 |
| `void setLeaf(String sessionId, String leafEntryId)` | 将活跃叶子指针移动到指定历史节点（非破坏性 `rewindTo`）。 |
| `List<SessionEntry> getBranch(String sessionId, String leafEntryId)` | 返回从根到目标叶子的有序列表（`leafEntryId == null` 表示当前活跃叶子，等同默认方法 `getActiveBranch(sessionId)`）。 |
| `List<SessionEntry> getAllEntries(String sessionId)` | 按追加顺序返回整棵会话树的全部条目（用于前端树形视图、导出与审计）。 |
| `String fork(String sourceSessionId, String fromEntryId, String targetSessionId)` | 复制截至 `fromEntryId` 的祖先链并分叉出新会话（另提供自定义 `SessionHeader` 重载）。 |
| `List<SessionSummary> list(SessionQuery query)` | 按 `tenantId`、`principalId`、`agentId`、`sessionKey`、`textQuery`、`includeForkedChildren`、`limit`、`offset` 检索会话摘要。 |
| `boolean delete(String sessionId)` | 删除指定会话及其全部节点。 |

### `SessionEntry` 6 种密封条目类型

1. `MessageEntry` — 无损持久化 `openhusky-ai` `Message`（`SystemMessage`、`UserMessage`、`AssistantMessage`、`ToolMessage`）
2. `CompactionEntry` — 压缩摘要 + `firstKeptEntryId` 锚点 + `tokensBefore` + `metadata`
3. `StatePatchEntry` — 命名空间 + 保留 `null` 语义的状态补丁（`null` 表示删除对应键）
4. `ModelChangeEntry` — `providerId`、`modelId`、`reasoningEffort`
5. `SessionInfoEntry` — 只追加会话标题与元数据更新
6. `CustomEntry` — 扩展载荷（`modelVisible = true` 时自动投影为 `UserMessage`）

---

## `AgUiRunner`、`AgUiApprovalBroker` 与 `AgUiSseCodec`

包路径：`dev.openhusky.agui` · 容器无关的 AG-UI 运行时桥接层，可无缝嵌入 JDK `HttpServer`、Spring MVC、WebFlux、Quarkus 或 Netty。

### `AgUiRunner`

| 方法 | 说明 |
|---|---|
| `AgUiRunner.builder(AgentRuntime)` | 支持 `.approvalBroker(AgUiApprovalBroker)`、`.emitInitialStateSnapshot(boolean)`、`.principalResolver(Function<AgUiRunInput, Principal>)`、`.sessionResolver(BiFunction<AgUiRunInput, Principal, AgentSession>)`。 |
| `RunResult run(AgUiRunInput input, Principal authenticatedPrincipal, AbortSignal signal, Consumer<AgUiEvent> sink)` | 同步执行一次 AG-UI Run，并将映射后的 `AgUiEvent` 实时推入 `sink`；自动执行 `SessionAccessPolicy` 与同 `threadId` 互斥运行检查。 |
| `boolean steer(String threadId, String instruction, Principal principal)` | 鉴权后向活跃 `threadId` 投递运行中纠偏指令。 |
| `boolean abort(String threadId, String reason, Principal principal)` | 鉴权后取消活跃 `threadId` 并拒绝其待审批 HITL 请求。 |
| `boolean approve(String approvalId, ApprovalDecision decision, Principal principal)` | 校验调用方对所属会话的访问权限后，完成对应 HITL 审批。 |
| `boolean isRunning(String threadId)` | 查询指定 `threadId` 当前是否存在运行中的任务。 |
| `int abortAll(String reason)` | 中止全部活跃任务并取消所有待审批请求（用于优雅停机）。 |

### `AgUiSseCodec`

- `AgUiSseCodec.encodeJson(AgUiEvent)` — 使用独立的 `ObjectMapper` 副本序列化为带顶层 `"type"` 字段的单行 JSON（忽略 `null` 字段）。
- `AgUiSseCodec.encodeSseFrame(AgUiEvent)` — 格式化为标准 SSE 帧（`data: <json>\n\n`）。
- `AgUiSseCodec.readSseStream(InputStream, AbortSignal, Consumer<JsonNode>)` — 客户端 SSE 流式解析器。

---

## `AgUiJdkHttpHandler` HTTP 接口规范

挂载到 JDK `HttpServer`（必须配置 `server.setExecutor(Executors.newVirtualThreadPerTaskExecutor())`）后，自动暴露以下 4 个 `POST` 路由及 `OPTIONS` CORS 预检；Spring Boot Web 环境下由 `OpenHuskyAgUiMvcController` 暴露相同契约的接口（默认前缀 `/agui`）。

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

### 4. `POST /approve` — 提交 HITL 人工审批结果

```json
// 请求 (decision 取值: "APPROVE_ONCE" | "APPROVE_SESSION" | "REJECT")
{ "approvalId": "appr-7f2a", "decision": "APPROVE_ONCE", "reason": "用户已确认下单" }

// 响应 (200 OK)
{ "resolved": true }
```

### 错误状态码约定（统一 JSON：`{"error": "..."}`）

| HTTP 状态码 | 触发场景 |
|---|---|
| `400 Bad Request` | 请求体为空、JSON 非法、缺少必填字段、缺少用户消息或触发 `SessionCorruptionException`。 |
| `401 Unauthorized` | `AgUiHttpPrincipalResolver` / `SpringAgUiPrincipalResolver` 返回 `null` 或抛出 `AgUiAuthException.unauthorized(...)`。 |
| `403 Forbidden` | `AgUiAuthException.forbidden(...)` 或跨租户访问触发 `SessionAccessDeniedException`。 |
| `404 Not Found` | 未知路由路径。 |
| `405 Method Not Allowed` | 使用了 `POST` / `OPTIONS` 之外的 HTTP 方法（仅 `AgUiJdkHttpHandler`）。 |
| `409 Conflict` | 同一 `threadId` 存在活跃运行冲突（Spring MVC 控制器映射为 `409`）。 |
| `413 Payload Too Large` | 请求体超过 `maxRequestBodyBytes` 上限（仅 `AgUiJdkHttpHandler`）。 |
