# 核心运行时与模型网关 API 参考

本文档汇总 `openhusky-core`（`dev.openhusky.core.*`）与 `openhusky-ai`（`dev.openhusky.ai.*`）在 **`0.4.0`** 版本的公开契约（兼容 JDK 17+，在 JDK 21+ 自动经由 `dev.openhusky.ai.util.HuskyExecutors` 启用原生虚拟线程）、默认值与枚举值。完整类与方法文档请见 [Javadoc](https://javadoc.io/doc/dev.openhusky/openhusky-core)。

---

## `AgentRuntime` 与 `AgentRuntime.Builder`

包路径：`dev.openhusky.core.runtime` · 实现 `AutoCloseable`（线程安全、不可变；每个 Agent 画像创建一次并在全应用复用）。

### `Builder` 全部配置项

| 配置方法 | 必填 / 默认值 | 说明 |
|---|---|---|
| `llmClient(LlmClient)` / `provider(LlmProvider)` | **必填** | 模型网关客户端（传入 `LlmProvider` 时自动包装为 `LlmClient.of(...)`）。 |
| `model(ModelSpec)` | **必填** | 默认模型规格（`ModelCatalog.defaults().require(...)` 或 `ModelSpec.custom(...)`）。 |
| `systemPrompt(String)` | `""` | 静态系统提示词。 |
| `systemPromptSupplier(Function<SessionContext, String>)` | `null` | 动态系统提示词构建函数，入参 `SessionContext(sessionId, principal, model, state)`。 |
| `temperature(Double)` | `null`（厂商默认） | 采样温度。 |
| `maxOutputTokens(Integer)` | `null`（模型默认） | 单步最大输出 Token 数。 |
| `maxStepsPerTurn(int)` | `32` | 单轮对话最大「推理 + 工具」循环步数（必须 `> 0`）。 |
| `reasoningEffort(ReasoningEffort)` | `ReasoningEffort.NONE` | 推理深度（`NONE`、`MINIMAL`、`LOW`、`MEDIUM`、`HIGH`、`XHIGH`）。 |
| `cacheRetention(CacheRetention)` | `CacheRetention.SHORT` | Prompt 缓存保留策略（`NONE`、`SHORT`、`LONG`）。 |
| `cacheKey(String)` | `null` | 可选的 Prompt 缓存路由键。 |
| `toolTimeout(Duration)` | `Duration.ofMinutes(2)` | 默认单工具执行超时（若 `AgentTool.timeout()` 非空则以工具级为准）。 |
| `approvalTimeout(Duration)` | `null`（等待直至审批或取消） | HITL 审批处理器最长等待时长。 |
| `maxTotalTokensPerRun(int)` | `0`（不限） | 单次 Run 累计 Token 硬上限（`>= 0`）。 |
| `maxRunDuration(Duration)` | `null`（不限） | 单次 Run 最大挂钟时长。 |
| `tool(AgentTool)` / `tools(...)` | 空 | 注册编程式 `AgentTool`（MCP、Sandbox、Skills、Subagent 或自定义工具）。 |
| `toolsFrom(Object... beans)` | 空 | 通过 `AnnotatedToolScanner` 扫描普通 Java 对象上的 `@Tool` 方法。 |
| `removeTool(String)` / `clearTools()` | — | 配合 `runtime.toBuilder()` 克隆派生配置时剔除工具。 |
| `permissionPolicy(PermissionPolicy)` | `PermissionPolicy.failClosed().build()` | 默认拒绝（Fail-Closed）权限策略。 |
| `approvalHandler(ApprovalDecision.Handler)` | `null` | 当策略判定为 `REQUIRE_APPROVAL` 时回调的人工审批处理器。 |
| `sessionStore(SessionStore)` | `new InMemorySessionStore()` | 底层只追加会话树存储实现。 |
| `sessionAccessPolicy(SessionAccessPolicy)` | `TENANT_ISOLATED` | 多租户访问隔离策略（`TENANT_ISOLATED`、`PRINCIPAL_ISOLATED`、`UNRESTRICTED`）。 |
| `contextPipeline(ContextPipeline)` | `ContextPipeline.withDefaultCompactor()` | 会话分支投影与切点安全自动压缩管线。 |
| `stepInterceptor(StepInterceptor)` | 空 | 追加推理步拦截器（如 `DoomLoopGuardInterceptor`）。 |
| `toolInterceptor(ToolInterceptor)` | 空 | 追加工具执行拦截器（如 `OutputOffloadToolInterceptor`）。 |
| `eventListener(Consumer<AgentEvent>)` / `BiConsumer<EventContext, AgentEvent>` | 空 | 运行时全局事件监听器（`openhusky-otel` 与旁路记忆模块均基于此构建）。 |
| `toolExecutor(ExecutorService)` | 虚拟线程执行器 | 自定义工具执行线程池（外部传入的执行器**不会**被 `runtime.close()` 关闭）。 |

### `AgentRuntime` 实例方法

| 方法签名 | 说明 |
|---|---|
| `AgentSession openSession()` | 使用随机 UUID 与 `Principal.anonymous()` 打开新会话。 |
| `AgentSession openSession(String sessionId, Principal principal)` | 打开或恢复 `sessionId`；若会话已存在则立即校验 `SessionAccessPolicy`。 |
| `List<SessionSummary> listSessions(Principal principal)` | 按当前 `SessionAccessPolicy` 列出 `principal` 可见的会话列表。 |
| `List<SessionSummary> listSessions(Principal principal, SessionQuery query)` | 带过滤条件的租户安全查询（越权查询其他租户或主体时抛出 `SessionAccessDeniedException`）。 |
| `Builder toBuilder()` | 基于当前不可变 Runtime 复制出新的 `Builder`。 |
| `void close()` | 关闭 Runtime 内部创建的虚拟线程工具执行器。 |

---

## `AgentSession`（控制轨 API）

包路径：`dev.openhusky.core.runtime` · 每个 `(SessionStore, sessionId)` 同时仅允许一个活跃执行租约（由 `SessionExecutionCoordinator` 强制保证）。

### 执行与强类型结构化输出

| 方法 | 返回值 | 说明 |
|---|---|---|
| `prompt(String)` / `prompt(String, Consumer<AgentEvent>)` | `RunResult` | 同步执行一轮对话（面向虚拟线程设计），可选传入单次运行的事件回调。 |
| `prompt(Message.UserMessage)` / `prompt(Message.UserMessage, Consumer<AgentEvent>)` | `RunResult` | 多模态输入（文本 + `ImageBlock`）。 |
| `promptStructured(String, Class<T>)` | `StructuredRunResult<T>` | 从 `Class<T>` 自动生成 JSON Schema、注入 `ResponseFormat`、反序列化校验并在失败时自动重试。 |
| `promptStructured(String, Class<T>, StructuredOutputOptions, Consumer<AgentEvent>)` | `StructuredRunResult<T>` | 完整重载，支持自定义 Schema 名称、严格模式、重试次数（`maxValidationRetries`）与事件监听。 |
| `promptStructured(String, TypeReference<T>, ...)` | `StructuredRunResult<T>` | 支持泛型目标类型（例如 `List<Item>`）。 |

### 运行中控制、树操作与热切换

| 方法 | 说明 |
|---|---|
| `void steer(String instruction)` | 向运行中会话投递纠偏指令，在下一个工具边界立即生效并优雅跳过剩余待执行工具。 |
| `void followUp(String nextPrompt)` | 排队追加下一轮指令，当前轮结束后自动无缝执行。 |
| `void abort(String reason)` | 通过联动 `AbortSignal` 协作式取消当前运行。 |
| `boolean compactNow()` / `compactNow(AbortSignal)` | 手动触发切点安全上下文压缩，写入 `CompactionEntry`（保证不拆断 `ToolCall`/`ToolResult` 成对关系）。 |
| `AgentSession fork(String fromEntryId, String newSessionId)` | 从指定节点 `fromEntryId` 分叉出独立新会话。 |
| `void rewindTo(String entryId)` | 将当前活跃叶子指针回溯到历史节点 `entryId`（不删除任何历史节点）。 |
| `List<SessionEntry> history()` | 返回从根节点到当前活跃叶子的有序历史条目。 |
| `Map<String, Map<String, Object>> projectedState()` | 折叠活跃分支上的全部 `StatePatchEntry`，返回当前命名空间状态快照。 |
| `void setModel(ModelSpec)` / `setModel(ModelSpec, LlmClient)` / `setModel(ModelSpec, LlmClient, ReasoningEffort)` | 原子切换模型、客户端与推理深度，并持久化一条 `ModelChangeEntry`。 |
| `void restoreModelBinding(ModelSpec, LlmClient, ReasoningEffort)` | 服务重启或回放恢复会话句柄时仅恢复内存绑定，**不写入**冗余 `ModelChangeEntry`。 |
| `void setReasoningEffort(ReasoningEffort)` | 动态调整推理深度并写入 `ModelChangeEntry`。 |
| `void setPermissionPolicy(PermissionPolicy, String modeName)` | 运行时切换权限模式并清空此前 `APPROVE_SESSION` 授权缓存。 |
| `AutoCloseable subscribe(Consumer<AgentEvent>)` | 订阅会话级事件流；关闭返回的句柄即可取消订阅。 |

---

## `RunResult`、`StructuredRunResult<T>` 与 `StructuredOutputOptions`

- **`RunResult`**：`record(String sessionId, String runId, Message.AssistantMessage finalMessage, StopReason stopReason, RunTerminationReason terminationReason, TokenUsage totalUsage, int turnsExecuted, int stepsExecuted)`，提供便捷方法 `finalText()` 与 `finalMessageOptional()`。
- **`StructuredRunResult<T>`**：`record(T value, RunResult runResult)`，提供便捷方法 `sessionId()`、`runId()`、`totalUsage()`、`stepsExecuted()`、`turnsExecuted()`、`rawText()`。
- **`StructuredOutputOptions`**：`StructuredOutputOptions.builder().schemaName(...).schemaDescription(...).strict(true).maxValidationRetries(2).build()`。校验重试耗尽或提前终止时抛出 `StructuredOutputException`（携带 `rawText()` 与 `runResult()`）。

---

## `AgentEvent`（全部 22 种密封事件类型）

包路径：`dev.openhusky.core.event` · `sealed interface AgentEvent`，支持 Java 17 `instanceof` 模式匹配与 Java 21 穷尽 `switch` 模式匹配；所有事件均携带 `sessionId()` 与 `timestamp()`。

| 分类 | 事件记录类型 | 核心字段 |
|---|---|---|
| **Run / Turn** | `RunStarted` | `runId` |
| | `TurnStarted` | `runId`, `turnIndex`, `userPrompt` |
| | `TurnFinished` | `runId`, `turnIndex`, `finalMessage`, `usage` |
| | `RunFinished` | `runId`, `stopReason`, `terminationReason`, `totalUsage` |
| | `RunError` | `runId`, `message`, `cause` |
| **LLM 推理步** | `StepStarted` | `runId`, `stepIndex` |
| | `StepFinished` | `runId`, `stepIndex`, `usage` |
| | `TextDelta` | `runId`, `delta` |
| | `ThinkingDelta` | `runId`, `delta` |
| | `ToolCallDelta` | `runId`, `toolCallId`, `toolName`, `argumentsDelta` |
| **工具执行** | `ToolCallStarted` | `runId`, `toolCallId`, `toolName`, `argumentsJson` |
| | `ToolCallProgress` | `runId`, `toolCallId`, `toolName`, `message` |
| | `ToolCallFinished` | `runId`, `toolCallId`, `toolName`, `outputPreview`, `isError`, `durationMs`, `details` |
| **审批与策略** | `ApprovalRequested` | `runId`, `approvalId`, `toolCallId`, `toolName`, `argumentsJson`, `reason` |
| | `ApprovalResolved` | `runId`, `approvalId`, `toolName`, `approved`, `reason` |
| | `PermissionPolicyChanged` | `runId`, `modeName` |
| **状态与控制** | `StateDelta` | `runId`, `namespace`, `patch`（`null` 表示删除键） |
| | `SteeringApplied` | `runId`, `steeringText`, `skippedToolsCount` |
| | `CompactionApplied` | `runId`, `messagesBefore`, `messagesAfter` |
| | `ModelChanged` | `runId`, `providerId`, `modelId`, `reasoningEffort` |
| **容错保护** | `DoomLoopDetected` | `runId`, `toolName`, `consecutiveCount`, `action` |
| | `ModelRetryScheduled` | `runId`, `attempt`, `maxRetries`, `delayMs`, `reason` |

---

## 工具、权限与拦截器 SPI

### `AgentTool` 与 `ToolResult`（`dev.openhusky.core.tool`）

- `AgentTool`：实现 `spec()` 与 `execute(ToolContext, Map<String, Object>)`，按需重写 `executionMode()`（默认 `SEQUENTIAL`，只读无副作用可设 `PARALLEL_SAFE`）、`readOnly()`（默认 `false`）与 `timeout()`（默认 `null` 继承运行时配置）。
- `ToolResult` 工厂方法：
  - `ToolResult.ok(String text)` / `ok(List<ContentBlock>)` / `ok(List<ContentBlock>, Map<String, Object> details)`
  - `ToolResult.okWithDetails(String text, Map<String, Object> details)`
  - `ToolResult.okWithState(String text, String namespace, Map<String, Object> stateDelta)`
  - `ToolResult.error(String message)` / `error(String message, Map<String, Object> details)`

### `PermissionPolicy` 与 `ApprovalDecision`（`dev.openhusky.core.policy`）

- 判定优先级（默认拒绝）：**`deny`** → **`requireApproval`** → **`allow`** → **`readOnlyDefault` / `writeDefault`**（默认均为 `DENY`）。支持精确工具名、`*` 与末尾前缀通配符（如 `"mcp__docs__*"`）。
- 预设策略：`PermissionPolicy.failClosed()`、`readOnly()`、`requireApprovalForWrites()`、`allowAll()`。
- `ApprovalDecision` 工厂：`approveOnce()`、`approveForSession()`、`reject(String reason)`。
- `ApprovalDecision.Handler`：实现 `requestApproval(Request, AbortSignal)`；异步审批协调器还可重写 `prepareApproval(Request)` 与 `cancelApproval(String approvalId, String reason)` 以消除事件发送与注册竞态。

### 三轨拦截器接口

- `LlmInterceptor`（`dev.openhusky.ai.provider`）：`ChatResponse intercept(ChatRequest, AbortSignal, Consumer<StreamEvent>, Chain)`
- `StepInterceptor`（`dev.openhusky.core.interceptor`）：`ChatResponse intercept(Context, Chain)`
- `ToolInterceptor`（`dev.openhusky.core.interceptor`）：`ToolResult intercept(Invocation, Chain)`

---

## 模型网关（`openhusky-ai`）

- **`Providers` 工厂方法**（`dev.openhusky.ai.transport.Providers`）：
  - `openai(apiKey)` / `openai(apiKey, baseUrl)`
  - `openaiResponses(apiKey)` / `openaiResponses(apiKey, baseUrl)`
  - `anthropic(apiKey)` / `anthropic(apiKey, baseUrl)`
  - `gemini(apiKey)` / `gemini(apiKey, baseUrl)`
  - `deepseek(apiKey)` / `qwen(apiKey)` / `zhipu(apiKey)` / `mistral(apiKey)` / `openRouter(apiKey)` *（均提供 `(apiKey, baseUrl)` 重载）*
  - `ollama()` / `ollama(baseUrl)`
  - `litellm(baseUrl, apiKey)` / `litellm(baseUrl, apiKey, defaultHeaders)`
  - `forConfig(ModelSpec.Protocol, ProviderConfig)`
- **`LlmClient`**：`LlmClient.of(provider).withInterceptor(RetryInterceptor.defaults()).withInterceptor(costTracker)`。
- **`ModelSpec`**：`ModelCatalog.defaults().require("gpt-4.1")` 或 `ModelSpec.custom(id, contextWindow, maxOutputTokens)`。
