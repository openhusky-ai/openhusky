# 核心、模型与持久执行 API 速查

本页汇总 OpenHusky `0.7.2` 中 `openhusky-ai`、`openhusky-core`（含统一执行内核与 `core.durable`）、`openhusky-flow` 与 `openhusky-eval` 的公开接口、枚举与关键入口，所有类型与方法签名均已核对自源码。

## 1. `openhusky-ai`（模型网关 `dev.openhusky.ai.*`）

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`Providers`** | `openai`, `openaiResponses`, `anthropic`, `gemini`, `azureOpenAi`, `azureOpenAiResponses`, `azureOpenAiLegacy`, `vertexAiGemini`, `vertexAiGeminiExpress`, `volcengineArk`, `deepseek`, `qwen`, `zhipu`, `mistral`, `openRouter`, `ollama`, `litellm`, `forConfig` | 线级 `LlmProvider` 便捷工厂 |
| **`RequestAuth`** | `bearer(Supplier)`, `header(name, Supplier)`, `dynamicHeaders(Supplier)`, `none()` | 每请求动态鉴权/签名 SPI（Azure Entra ID / GCP ADC / STS） |
| **`ProviderConfig`** | `builder(providerId, baseUrl)`, `sharedObjectMapper()`, `effectiveHttpClient()` | 三层超时（默认 `connect=30s`、`read=5m`、`streamIdle=120s`、`streamTotal=30m`）与共享序列化/HTTP 客户端 |
| **`LlmClient`** | `of(provider)`, `builder(provider).interceptor(...).build()`, `stream(...)`, `complete(...)`, `ping(model)` | 带拦截器链的统一调用入口 |
| **`FallbackProvider`** | `new FallbackProvider(routes, cooldown, clock)`, `of(Route...)` | 多路由故障转移与冷却保护 |
| **`RetryInterceptor`** | `defaults()`, `builder()` | 指数退避 + Jitter 智能重试 |
| **`ModelCatalog`** | `defaults()`, `fromJson(...)`, `mergeFromJson(...)`, `find(id)`, `require(id)`, `calculateCost(...)` | 外置 JSON 模型目录与前缀/快照归一化匹配 |
| **`ContentBlock` & `Message`** | `Message.{UserMessage, AssistantMessage, ToolMessage}`；`ContentBlock.{TextBlock, ImageBlock, DocumentBlock, ThinkingBlock, ToolCallBlock, ToolResultBlock}` | 统一多模态结构（`sealed interface`） |
| **`ServerTool`** | `webSearch()`, `codeExecution()`, `urlContext()`, `raw(JsonNode)` | 模型服务端内置工具声明 |
| **`HuskyExecutors`** | `newVirtualOrCachedExecutor(prefix)`, `newThreadFactory(...)`, `startThread(...)`, `isVirtual()`, `close(exec)` | Java 17 兼容、JDK 21+ 自动虚拟线程抽象 |

## 2. `openhusky-core`（运行时内核 `dev.openhusky.core.*`）

### 统一执行内核（`core.runtime` — RFC-029）

Direct 模式与 Durable 模式共享同一套 `AgentLoop` 推理循环，通过 `TurnExecutionHost` 参数化边界持久化与恢复行为：

| 类型 | 可见性 | 职责与核心入口 |
| :--- | :--- | :--- |
| **`AgentLoop`** | 包级私有（`core.runtime`） | 统一 4 阶段轮次驱动：`runTurn(TurnFrame, Phase, TurnExecutionHost)`（`PROCESS_INPUT`、`CALL_MODEL`、`EXECUTE_TOOLS`、`ROUTE_AFTER_TOOLS`） |
| **`TurnExecutionHost`** | 包级私有（`core.runtime`） | 主循环宿主 SPI，由 `DirectTurnHost` 与 `DurableTurnHost` 分别实现 |
| **`AgentLoop.DirectTurnHost<T>`** | 私有内部类（`core.runtime`） | 进程内直连宿主，支撑 `AgentSession.prompt()` / `promptStructured()` 与 `EagerToolDispatcher` |
| **`DurableTurnHost`** | 包级私有（`core.runtime`） | 持久宿主：校验会话分支血缘、步级落盘 `ContinuationCheckpoint`、驱动 `ToolExecutionJournal` WAL 与 `ToolRecoveryPolicy`，并禁用 `EagerToolDispatcher` |
| **`DurableExecutionBridge`** | **公开**（`core.runtime`） | 窄执行桥接入口 `DurableExecutionBridge.forRuntime(runtime).executeTurn(ExecutionRequest)`，返回 `ExecutionOutcome`（`OutcomeKind`：`COMPLETED`、`SUSPENDED_WAITING_APPROVAL`、`SUSPENDED_UNKNOWN_EFFECT`、`YIELDED`、`CANCELLED`、`FAILED_PERMANENT`、`FAILED_TRANSIENT`、`SESSION_QUARANTINED`、`LEASE_LOST`、`FORCED_SHUTDOWN`） |
| **`RunOptionsResolver`** | **公开**（`core.runtime`） | 协议无关的函数式 SPI `resolve(ResolveContext)`，在持久轮次认领或唤醒时动态水合 BYOK `LlmClient`、`ModelSpec` 与收紧策略 |

### 运行时、会话与控制

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`AgentRuntime`** | `builder()`, `toBuilder()`, `openSession(sessionId, principal)`, `durableExecutionBridge()`, `turnStore()`, `toolExecutionJournal()`, `approvalStore()`, `runOptionsResolver()`, `shutdownGracefully(timeout)` | 不可变共享运行时实例 |
| **`AgentSession`** | `prompt(...)`, `promptStructured(...)`, `resumeApproval(id, decision)`, `steer(...)`, `followUp(...)`, `inject(...)`, `abort(...)`, `compactNow()`, `rewindTo(...)`, `fork(...)`, `setModel(...)`, `setActiveProfile(id)`, `setPermissionPolicy(...)` | 单会话操作句柄（持久模式会话禁止 Direct 内联写入，违规抛 `DurableSessionConflictException`） |
| **`RunOptions`** | `builder().model(...).llmClient(...).permissionPolicy(...).toolAttribute(key, val).extraTools(...).toolProvider(...).toolFilter(...).inputGuardrail(...).outputStreamGuardrail(...)` | 单次运行覆盖参数与 BYOK 入口 |
| **`RunResult`** | `terminationReason()`, `stepsExecuted()`, `turnsExecuted()`, `totalUsage()`, `pendingApproval()`, `finalText()` | 运行结果与终止原因枚举（`RunTerminationReason`） |
| **`AgentEvent`** | `RunStarted`, `TurnStarted`, `StepStarted`, `StepFinished`, `TextDelta`, `ThinkingDelta`, `ToolCallDelta`, `ToolCallStarted`, `ToolCallProgress`, `ToolCallFinished`, `ApprovalRequested`, `ApprovalResolved`, `StateDelta`, `SteeringApplied`, `ContextInjected`, `BackgroundTaskUpdated`, `ScheduleUpdated`, `CompactionApplied`, `ModelChanged`, `AgentHandoff`, `DoomLoopDetected`, `GuardrailTriggered`, `QuotaExceeded`, `TurnFinished`, `RunFinished`, `RunError` | `sealed interface` 强类型运行时事件流 |

### 持久执行 API（`dev.openhusky.core.durable.*`）

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`DurableTurnRuntime`** | `builder(AgentRuntime)`（`turnStore`、`toolExecutionJournal`、`approvalStore`、`workerEnabled`、`autoStart`、`maxConcurrentTurns`、`pollInterval`、`heartbeatInterval`、`reaperInterval`、`cleanupInterval`、`turnRetention`、`baseRetryBackoff`、`maxRetryBackoff`、`defaultMaxAttempts`、`defaultMaxYields`、`maxCleanupAttempts`、`quotas`、`reconciliationPolicy`、`inputSanitizer`、`runOptionsResolver`、`clock`、`observer`）；公开方法：`submit`、`getTurn`、`getTurnView`、`listTurns`、`cancelTurn`、`steerTurn`、`injectTurn`、`resumeApproval`、`listUnknownEffects`、`reconcileUnknownEffect`、`awaitCompletion`、`processNextTurnOnce`、`reclaimStaleOnce`、`purgeExpiredOnce`、`shutdownGracefully`、`close` | 持久轮次运行时核心编排器，所有操作强制校验 `Principal` |
| **`TurnStore`** | `submit`、`claimNextRunnable`、`renewHeartbeat`、`updateCheckpoint`、`suspend`、`yieldForShutdown`、`requeueForRetry`、`markTerminal`、`quarantineSessionAndFailTurn`、`reclaimStaleRunning`、`requestCancel`、`recordApprovalAndResume`、`purgeTerminalTurns`、`queryMetrics`、`isDurableMode`、`isQuarantined`、`getQuarantineReason` | 纯 Java 持久队列与检查点 SPI（内置 `InMemoryTurnStore`、`JdbcTurnStore`） |
| **`TurnSubmission`** | `builder(sessionId, promptText)` / `text(sessionId, promptText)`、`turnId`（<=96）、`idempotencyKey`（<=128）、`inputContent`、`source`、`modelId`、`providerId`、`profileId`、`metadata`、`maxAttempts`、`maxYields`、`nextAttemptAt`、`computePayloadDigest()` | 经过校验与摘要计算的持久轮次提交对象 |
| **`TurnRecord` & `TurnView`** | `TurnRecord`（含 `executionGeneration`、`leaseFencingToken`、`executionIncarnation`、`ownership()`、`toView()`）；`TurnView`（对 HTTP/AG-UI 脱敏投影，隐藏内部栅栏令牌与原始堆栈） | 持久轮次全量存储记录与对外安全视图 |
| **`TurnStatus`** | `QUEUED`、`RUNNING`、`SUSPENDED_WAITING_APPROVAL`、`SUSPENDED_UNKNOWN_EFFECT`、`COMPLETED`、`FAILED`、`CANCELLED`（`isTerminal()`、`isSuspended()`、`isActive()`） | 7 态持久轮次生命周期枚举 |
| **`ContinuationPhase` & `ContinuationCheckpoint`** | 11 阶段枚举：`PROCESS_INPUT_PENDING`、`CALL_MODEL_PENDING`、`EXECUTE_TOOLS_PENDING`、`APPROVAL_PENDING`、`APPROVAL_DECISION_READY`、`UNKNOWN_EFFECT_PENDING`、`ROUTE_AFTER_TOOLS_PENDING`、`FINALIZATION_PENDING`、`CANCEL_CLEANUP_PENDING`、`FAILURE_CLEANUP_PENDING`、`TERMINAL` | 抗崩溃步级恢复状态机与持久化检查点 |
| **`DurableOwnership` & `ClaimedTurn`** | `DurableOwnership(ownerInstanceId, executionGeneration, leaseFencingToken, executionIncarnation)` | 每次写轮次或工具日志时强校验的四元组所有权凭证 |
| **`ToolExecutionJournal`** | `recordDispatched`、`recordFinishedAtomic`、`casRetryApprovedToDispatched`、`recordOrMarkUnknown`、`markUnknown`、`flushPendingReconciledStatePatches`、`reconcile`、`get`、`listByAssistantEntry`、`listByTurn`、`listAuditByTurn` | 预写式工具执行日志 SPI（内置 `InMemoryToolExecutionJournal`、`JdbcToolExecutionJournal`） |
| **`JournalEntry` / `JournalEntryStatus` / `JournalResultPayload`** | `JournalEntryStatus`：`DISPATCHED`、`COMPLETED`、`FAILED`、`UNKNOWN`、`RECONCILED`、`RETRY_APPROVED`、`SKIPPED`；`JournalResultPayload.fromToolResult(...)` | 持久日志条目、状态与多模态/状态补丁载荷 |
| **`ToolRecoveryPolicy`** | `AUTO_RETRY`（仅限只读工具默认）、`SUSPEND_FOR_RECONCILIATION`（**非只读工具 Fail-Closed 默认**）、`FAIL_TO_MODEL` | 工具执行中途崩溃/超时的恢复策略枚举 |
| **`TurnReconciliationPolicy` / `ReconciliationResolution` / `ReconciliationOutcome`** | `TurnReconciliationPolicy.canReconcile(operator, turn, unknownEffect, resolution)`（默认 `denyAll()`）；`ReconciliationResolution.{supplyResult, allowRetry, failToModel, cancelTurn}`；`ReconciliationOutcome(turn, journalEntry, auditEntry, turnResumed)` | 未知副作用人工核账权限策略、决议与审计结果 |
| **`ApprovalStore` & `DurableApprovalRecord`** | `recordDecision`、`tryRecordIfAbsent`、`markCancelledIfNotDecided`、`getDecision`、`markApplied` | 跨模式统一幂等人工审批持久化 SPI |
| **`DurableTurnObserver` / `TurnQuotas` / `AdmissionInputSanitizer`** | `DurableTurnObserver` 生命周期回调；`TurnQuotas(maxQueuedPerSession, maxQueuedPerTenant)`；`AdmissionInputSanitizer` 准入同步脱敏 | 可观测性、排队配额与准入脱敏 SPI |
| **持久异常体系** | `DurableException`、`DurableInfrastructureException`（`503`）、`StaleTurnOwnershipException`（`409`）、`DurableSessionConflictException`（`409`）、`SessionQuarantinedException`（`409`）、`TurnIdempotencyConflictException`（`409`）、`ReconciliationDeniedException`（`403`） | 持久执行专属受检/运行时异常与 HTTP 映射 |

### 工具、权限、护栏与配额

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`@Tool` / `@ToolParam`** | `name`, `description`, `readOnly`, `recoveryPolicy`, `mode` (`SEQUENTIAL` / `PARALLEL_SAFE`), `endsTurnOnSuccess`, `timeoutSeconds` | 声明式 Java 工具注解 |
| **`ToolContext` / `ToolContextKey<T>`** | `principal()`, `idempotencyKey()`（69 字符 `ohv1:<sha256>`）, `get(key)`, `require(key)`, `state(ns)`, `stateValue(ns, k, cls)`, `emitProgress(msg)` | 类型安全工具上下文与会话状态只读视图 |
| **`ToolProvider`** | `resolve(ToolResolutionContext)` | 按步、按租户、按状态动态解析工具目录 |
| **`PermissionPolicy`** | `failClosed()`, `readOnly()`, `requireApprovalForWrites()`, `allowAll()`, `strictest(a, b)` | 工具权限判定与最严收紧组合 |
| **`ApprovalDecision`** | `approveOnce()`, `approveOnceWithModifiedArgs(...)`, `approveForSession()`, `reject(reason)` | HITL 审批结果与参数改写 |
| **`InputGuardrail` & `OutputStreamGuardrail`** | `ExecutionMode.{BLOCKING, PARALLEL_TRIPWIRE}`；`RegexPiiGuardrail`、`KeywordBlocklistGuardrail`、`SlidingWindowBatchOutputGuardrail` | 内核输入与流式输出护栏 |
| **`QuotaPolicy`** | `acquireRun(...)`, `checkBeforeStep(...)`, `recordStepUsage(...)`, `releaseRun(...)` | 跨 Run 租户配额 SPI（内置 `InMemoryTenantQuotaPolicy`） |

### 产物、记忆、知识、Handoff、计划与唤醒

| 类型 | 关键方法 / 成员 | 说明 |
| :--- | :--- | :--- |
| **`ArtifactStore` / `ArtifactToolkit`** | `put(...)`, `readUtf8Slice(...)`, `list(...)`；`OutputOffloadToolInterceptor.spillingTo(store, maxChars)` | 多 Pod 大输出溢出存储与切片回读 |
| **`MemoryStore` / `MemoryToolkit`** | `upsert(...)`, `search(...)`, `deleteByPrincipal(tenantId, principalId)`；`AsyncMemoryIngestionListener` | 租户隔离长期记忆与 GDPR 清理 |
| **`KnowledgeRetriever` / `KnowledgeToolkit`** | `retrieve(KnowledgeRequest)`；`Citation.extractFromDetails(details)` | 轻量 RAG SPI 与引用溯源 |
| **`AgentProfile` / `HandoffTool`** | `AgentProfile.builder(id).tools(...).handoffTargets(...).sticky(true)` | 同会话零复述专家切换（`transfer_to_<id>`） |
| **`PlanToolkit`** | `tools()`, `guidance()`, `TOOL_UPDATE_PLAN`, `STATE_NAMESPACE`（`"plan"`） | 基于 `StatePatchEntry` 的结构化任务计划 |
| **`SubagentTool` / `ScheduleDispatcher`** | `SubagentTool.builder(name, runtime).backgroundManager(...)`；`ScheduleDispatcher.builder(runtime)` | `wait_seconds` 统一子代理与持久化定时唤醒 |

## 3. `openhusky-flow` & `openhusky-eval`

| 模块 | 核心类型与方法 |
| :--- | :--- |
| **`openhusky-flow`** | `Flows.{run, agent, step, sequential, parallel, parallelBuilder, route, loop, whileLoop}`、`FlowContext`、`FlowResult`（`FlowStatus`）、`FailurePolicy.{FAIL_FAST, COLLECT_ALL}`、`SessionIsolation.{SHARED, ISOLATED_CHILD}` |
| **`openhusky-eval`** | `TrajectoryRecorder`、`ReplayLlmProvider` / `ReplayToolProvider` / `ReplayToolInterceptor`、`FaultInjector` / `FaultRule`、`LlmJudgeGrader`、`EvalSetLoader` / `EvalSetRunner` / `EvalSetDiff` / `HtmlEvalReportRenderer` |

## 下一步

- [会话、集群与协议 API 速查](/zh/reference/api-session-and-agui) — 查阅 `JdbcCluster`、`DurableAgUiStreamBridge`、`EventStreamLog`、`/agui/turns`、`OtelDurableTurnObserver`、MCP、A2A、DevUI 与 Sandbox API
- [模块矩阵与依赖边界](/zh/reference/modules) — 核对模块坐标与依赖方向
