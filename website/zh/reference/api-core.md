# 核心与扩展 API 速查

本页汇总 `openhusky-ai`、`openhusky-core`、`openhusky-flow` 与 `openhusky-eval` 的核心类型与常用入口，便于日常开发快速查阅。

## `openhusky-ai`（模型网关）

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`Providers`** | `openai`, `openaiResponses`, `anthropic`, `gemini`, `azureOpenAi`, `azureOpenAiResponses`, `azureOpenAiLegacy`, `vertexAiGemini`, `vertexAiGeminiExpress`, `volcengineArk`, `deepseek`, `qwen`, `zhipu`, `mistral`, `openRouter`, `ollama`, `litellm` | 线级 `LlmProvider` 便捷工厂 |
| **`RequestAuth`** | `bearer(Supplier)`, `header(name, Supplier)`, `dynamicHeaders(Supplier)`, `none()` | 每请求动态鉴权/签名 SPI |
| **`ProviderConfig`** | `builder(providerId, baseUrl)`, `sharedObjectMapper()`, `sharedHttpClient()` | 连接/读/流式超时、代理与共享序列化/HTTP 客户端 |
| **`LlmClient`** | `of(provider)`, `withInterceptor(interceptor)`, `stream(...)`, `complete(...)`, `ping(model)` | 带拦截器链的统一调用入口 |
| **`FallbackProvider`** | `new FallbackProvider(routes, cooldown, clock)`, `of(Route...)` | 多路由故障转移与冷却保护 |
| **`RetryInterceptor`** | `defaults()` | 指数退避 + Jitter 智能重试 |
| **`ModelCatalog`** | `defaults()`, `fromJson(...)`, `mergeFromJson(...)`, `find(id)`, `require(id)`, `calculateCost(...)` | 外置 JSON 模型目录与前缀/快照归一化匹配 |
| **`ContentBlock`** | `TextBlock`, `ImageBlock`, `DocumentBlock.fromBase64(...)`, `ThinkingBlock`, `ToolCallBlock` | 统一多模态内容块（`sealed interface`） |
| **`ServerTool`** | `webSearch()`, `codeExecution()`, `urlContext()`, `raw(JsonNode)` | 模型服务端内置工具声明 |
| **`HuskyExecutors`** | `newVirtualOrCachedExecutor(prefix)`, `newThreadFactory(...)`, `startThread(...)`, `isVirtual()`, `close(exec)` | Java 17 兼容、JDK 21+ 自动虚拟线程抽象 |

## `openhusky-core`（运行时内核）

### 运行时、会话与控制

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`AgentRuntime`** | `builder()`, `openSession(sessionId, principal)`, `shutdownGracefully(timeout)` | 不可变共享运行时实例 |
| **`AgentSession`** | `prompt(...)`, `promptStructured(...)`, `resumeApproval(id, decision)`, `steer(...)`, `followUp(...)`, `abort()`, `rewind(entryId)`, `fork(...)`, `setModel(...)`, `setActiveProfile(id)`, `setPermissionPolicy(...)` | 单会话状态机操作句柄 |
| **`RunOptions`** | `builder().model(...).llmClient(...).permissionPolicy(...).toolAttribute(key, val).extraTools(...).toolProvider(...).toolFilter(...).inputGuardrail(...).outputStreamGuardrail(...)` | 单次运行覆盖参数与 BYOK 入口 |
| **`RunResult`** | `terminationReason()`, `stepsExecuted()`, `totalUsage()`, `pendingApproval()`, `finalMessage()` | 运行结果与终止原因枚举（`RunTerminationReason`） |
| **`StructuredOutputOptions`** | `builder().schemaName(...).strict(true).maxValidationRetries(2)` | 强类型结构化输出选项（配合 `StructuredRunResult<T>`） |
| **`RunControlPlane`** | `Command.Abort`, `Command.Steer`, `Command.FollowUp`, `Command.Inject` | 跨 Pod 控制面与非破坏性步骤边界注入 |

### 工具、权限、护栏与配额

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`@Tool` / `@ToolParam`** | `name`, `description`, `readOnly`, `executionMode`, `endsTurnOnSuccess` | 声明式 Java 工具注解 |
| **`ToolContext` / `ToolContextKey<T>`** | `principal()`, `idempotencyKey()`, `get(key)`, `require(key)`, `state(ns)`, `stateValue(ns, k, cls)`, `emitProgress(msg)` | 类型安全工具上下文与会话状态只读视图 |
| **`ToolProvider`** | `resolve(ToolResolutionContext)` | 按步、按租户、按状态动态解析工具目录 |
| **`PermissionPolicy`** | `failClosed()`, `readOnly()`, `allowAll()`, `strictest(a, b)` | 工具权限判定与最严收紧组合 |
| **`ApprovalDecision`** | `approveOnce()`, `approveOnceWithModifiedArgs(...)`, `approveSession()`, `reject(reason)` | HITL 审批结果与参数改写 |
| **`InputGuardrail`** | `ExecutionMode.BLOCKING`, `ExecutionMode.PARALLEL_TRIPWIRE`, `Result.{Allow,Modify,Block}` | 内核输入护栏 SPI（内置 `RegexPiiGuardrail`） |
| **`OutputStreamGuardrail`** | `openSession(ctx)`, `ChunkAction.{Emit,Hold,Block}`, `FinalAction.{Pass,Rewrite,Block}` | 流式滑窗输出护栏（内置 `KeywordBlocklistGuardrail`、`SlidingWindowBatchOutputGuardrail`） |
| **`QuotaPolicy`** | `acquireRun(...)`, `checkBeforeStep(...)`, `recordStepUsage(...)`, `releaseRun(...)` | 跨 Run 租户配额 SPI（内置 `InMemoryTenantQuotaPolicy`） |

### 产物、记忆、知识、Handoff、计划与唤醒

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`ArtifactStore` / `ArtifactToolkit`** | `put(...)`, `readUtf8Slice(...)`, `list(...)`；`ArtifactToolkit.tools(store)`；`OutputOffloadToolInterceptor.spillingTo(store, maxChars)` | 多 Pod 大输出溢出存储与安全分页切片回读 |
| **`MemoryStore` / `MemoryToolkit`** | `upsert(...)`, `search(...)`, `deleteByPrincipal(tenantId, principalId)`；`MemoryToolkit.tools(store)`；`AsyncMemoryIngestionListener` | 租户隔离长期记忆、后台异步沉淀与 GDPR 清理 |
| **`KnowledgeRetriever` / `KnowledgeToolkit`** | `retrieve(KnowledgeRequest)`；`KnowledgeToolkit.tool(retriever)`；`Citation.extractFromDetails(details)` | 轻量 RAG SPI 与结构化引用溯源 |
| **`AgentProfile` / `HandoffTool`** | `AgentProfile.builder(id).tools(...).handoffTargets(...).sticky(true)` | 同会话零复述专家切换（自动生成 `transfer_to_<id>`） |
| **`PlanToolkit`** | `tools()`, `guidance()`, `TOOL_UPDATE_PLAN`, `STATE_NAMESPACE` (`"plan"`) | 基于 `StatePatchEntry` 的结构化任务计划 |
| **`SubagentTool` / `ScheduleDispatcher`** | `SubagentTool.builder(name, runtime).backgroundManager(...)`；`ScheduleDispatcher.builder(runtime)` | `wait_seconds` 同步/异步统一子代理与持久化定时唤醒 |

## `openhusky-flow`（轻量确定性编排）

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`Flows`** | `run(root, ctx)`, `agent(name, runtime)`, `step(name, [key], fn)`, `sequential(...)`, `parallel(...)`, `route(...)`, `loop(...)`, `whileLoop(...)` | 流式工作流编排与执行入口 |
| **`FlowContext`** | `builder(sessionId).input(...).principal(...).observer(...).build()`, `getString(key)`, `put(key, val)`, `loopIteration()` | 线程安全黑板与隔离并行子会话派生 |
| **`FlowResult`** | `status()` (`FlowStatus`), `output()`, `outputs()`, `totalUsage()`, `branchResults()`, `pendingApproval()`, `suspendedSessionId()`, `suspendedNodeName()` | 工作流执行结果与挂起审批透传 |
| **`FailurePolicy`** | `FAIL_FAST`, `COLLECT_ALL` | 并行扇出失败处理策略 |

## `openhusky-eval`（离线回放与评测）

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`TrajectoryRecorder`** | 挂载至 `AgentRuntime`，配合 `JsonlFileTrajectorySink` / `DefaultSensitiveKeyRedactor` | 录制脱敏轨迹 `TrajectoryCassette` |
| **`ReplayLlmProvider` / `ReplayToolProvider`** | `ReplayToolProvider.fromCassette(cassette)` + `ReplayToolInterceptor` | 100% 离线、Fail-Closed 零副作用轨迹回放 |
| **`FaultInjector` / `FaultRule`** | `FaultRule.returnError(...)`, `delay(...)`, `throwException(...)`, `abort(...)` | CI 确定性混沌故障注入 |
| **`LlmJudgeGrader`** | `Preset.{RUBRIC, RESPONSE_EQUIVALENCE, HALLUCINATION_CHECK}` | 严格 JSON Schema + 奇数多数投票裁判 |
| **`EvalSetLoader` / `EvalSetRunner`** | `fromJson(...)`, `fromPath(...)`, `fromResource(...)`；`EvalSetRunner.builder(runtime).judge(...).run(suite)` | 声明式评测集加载与两阶段快速失败执行 |
| **`EvalSetDiff` / `HtmlEvalReportRenderer`** | `EvalSetDiff.compute(baseline, candidate)`；`renderDiff(...)` / `writeDiff(...)` | CI 回归对比与单文件离线 HTML 报告渲染 |

## 下一步

- [会话、集群与协议 API 速查](/zh/reference/api-session-and-agui) — 查阅 Session、JDBC Cluster、AG-UI、MCP、A2A、DevUI、OTel 与 Sandbox API
- [模块矩阵与依赖边界](/zh/reference/modules) — 核对模块坐标与依赖方向
