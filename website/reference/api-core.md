# Core Runtime, AI, Flow & Eval API Reference

Concise reference of the primary public types across `openhusky-ai`, `openhusky-core`, `openhusky-flow`, and `openhusky-eval` in OpenHusky `0.7.0`.

## 1. `openhusky-ai` (`dev.openhusky.ai.*`)

| Type | Package | Key Methods / Role |
| --- | --- | --- |
| `Providers` | `ai.transport` | Static factories: `openai`, `openaiResponses`, `anthropic`, `gemini`, `azureOpenAi`, `azureOpenAiResponses`, `azureOpenAiLegacy`, `vertexAiGemini`, `vertexAiGeminiExpress`, `volcengineArk`, `deepseek`, `qwen`, `zhipu`, `mistral`, `openRouter`, `ollama`, `litellm`, `forConfig`. |
| `RequestAuth` | `ai.transport` | Functional SPI `authenticate(RequestContext)` for per-request IAM/OAuth headers (Azure Entra ID, GCP ADC, STS). |
| `ProviderConfig` | `ai.transport` | HTTP timeouts (`connectTimeout`, `readTimeout`, `streamIdleTimeout`, `streamTotalTimeout`), `sharedObjectMapper()`, `sharedHttpClient()`. |
| `LlmProvider` / `LlmClient` | `ai.provider` | `stream(ChatRequest, AbortSignal, Consumer<StreamEvent>)`; `LlmClient.builder(provider).interceptor(...).build()`. |
| `RetryInterceptor` / `FallbackProvider` / `CostTrackerInterceptor` | `ai.gateway` | Transient retries with jittered backoff, multi-route cooldown failover (`FallbackProvider.Route`), and USD cost metering. |
| `ModelCatalog` / `ModelSpec` | `ai.catalog` / `ai.model` | `ModelCatalog.defaults()`, `fromJson(...)`, `mergeFromJson(...)`, `find(id)`, `require(id)`, `calculateCost(...)`, `ModelSpec.custom(...)`. |
| `Message` & `ContentBlock` | `ai.model` | Sealed `Message` (`UserMessage`, `AssistantMessage`, `ToolMessage`); sealed `ContentBlock` (`TextBlock`, `ThinkingBlock`, `ImageBlock`, `DocumentBlock`, `ToolCallBlock`, `ToolResultBlock`). |
| `ServerTool` | `ai.model` | Provider-native tools: `ServerTool.webSearch()`, `codeExecution()`, `urlContext()`, `raw(JsonNode)`. |
| `HuskyExecutors` | `ai.util` | JDK 17+ / JDK 21+ Virtual Thread portability (`newVirtualOrCachedExecutor`, `newThreadFactory`, `startThread`, `isVirtual`, `close`). |

## 2. `openhusky-core` (`dev.openhusky.core.*`)

### Runtime & Session Execution (`core.runtime`, `core.event`)

| Type | Key Methods / Members |
| --- | --- |
| `AgentRuntime` | `builder()`, `toBuilder()`, `openSession(sessionId, principal)`, `listSessions(principal, query)`, `addEventListener(...)`, `recordHumanUserTurn(sessionId)`, `shutdownGracefully(gracePeriod)`, `close()`. |
| `AgentSession` | `prompt(...)`, `promptStructured(...)`, `resumeApproval(approvalId, decision)`, `steer(instruction)`, `followUp(nextPrompt)`, `inject(text)`, `abort(reason)`, `compactNow()`, `rewindTo(entryId)`, `fork(fromEntryId, newSessionId)`, `history()`, `projectedState()`, `setModel(...)`, `setActiveProfile(id)`, `setPermissionPolicy(...)`. |
| `RunOptions` | Per-run overrides: `llmClient`, `model`, `reasoningEffort`, `permissionPolicy` (narrowed via `strictest`), `toolAttribute(ToolContextKey<T>, value)`, `maxStepsPerTurn`, `maxTotalTokensPerRun`. |
| `RunResult` / `StructuredRunResult<T>` | `terminationReason()`, `stepsExecuted()`, `turnsExecuted()`, `finalText()`, `totalUsage()`, `pendingApproval()`, `value()` (structured). |
| `RunTerminationReason` | `COMPLETED`, `MAX_STEPS`, `ABORTED`, `SUSPENDED_WAITING_APPROVAL`, `GUARDRAIL_BLOCKED`, `QUOTA_EXCEEDED`, `ERROR`. |
| `AgentEvent` | Sealed event hierarchy: `RunStarted`, `TurnStarted`, `StepStarted`, `StepFinished`, `TextDelta`, `ThinkingDelta`, `ToolCallDelta`, `ToolCallStarted`, `ToolCallProgress`, `ToolCallFinished`, `ApprovalRequested`, `ApprovalResolved`, `StateDelta`, `SteeringApplied`, `ContextInjected`, `BackgroundTaskUpdated`, `ScheduleUpdated`, `CompactionApplied`, `ModelChanged`, `AgentHandoff`, `PermissionPolicyChanged`, `DoomLoopDetected`, `ModelRetryScheduled`, `GuardrailTriggered`, `QuotaExceeded`, `TurnFinished`, `RunFinished`, `RunError`. |

### Tools, Policy, Guardrails & Quotas (`core.tool`, `core.policy`, `core.guardrail`, `core.quota`)

| Type | Key Methods / Members |
| --- | --- |
| `@Tool` / `@ToolParam` / `AgentTool` | `mode` (`SEQUENTIAL` / `PARALLEL_SAFE`), `readOnly`, `endsTurnOnSuccess`, `timeoutSeconds`, validation constraints (`notBlank`, `pattern`, `minimum`, `maximum`, `minLength`, `maxLength`, `defaultValue`). |
| `ToolContext` & `ToolContextKey<T>` | `principal()`, `sessionId()`, `runId()`, `toolCallId()`, `idempotencyKey()`, `abortSignal()`, `emitProgress(msg)`, `state(ns)`, `stateValue(ns, key, type)`, `get/require/getOrDefault(ToolContextKey<T>)`. |
| `ToolProvider` | Functional SPI `resolve(ToolResolutionContext)` evaluated per LLM step into immutable `ResolvedToolCatalog`. |
| `PermissionPolicy` & `ApprovalDecision` | `failClosed()`, `readOnly()`, `requireApprovalForWrites()`, `allowAll()`, `strictest(a, b)`; `approveOnce()`, `approveOnceWithModifiedArgs(...)`, `approveForSession()`, `reject(reason)`. |
| `InputGuardrail` & `OutputStreamGuardrail` | `ExecutionMode` (`BLOCKING`, `PARALLEL_TRIPWIRE`), `RegexPiiGuardrail`, `KeywordBlocklistGuardrail`, `SlidingWindowBatchOutputGuardrail`. |
| `QuotaPolicy` & `InMemoryTenantQuotaPolicy` | `acquireRun`, `checkBeforeStep`, `recordStepUsage`, `releaseRun`; throws `QuotaExceededException(quotaType, reason, retryAfter)`. |

### Artifacts, Memory, Knowledge, Handoffs, Plans, Subagents & Schedules

| Package | Primary Types |
| --- | --- |
| `core.artifact` | `ArtifactStore`, `InMemoryArtifactStore`, `LocalFileArtifactStore`, `ArtifactScope`, `ArtifactToolkit` (`read_artifact`, `list_artifacts`), `OutputOffloadToolInterceptor.spillingTo(...)`. |
| `core.memory` | `MemoryStore`, `InMemoryMemoryStore`, `MemoryScope`, `MemoryToolkit` (`memory_remember`, `memory_recall`, `memory_forget`), `MemoryExtractor`, `AsyncMemoryIngestionListener`. |
| `core.knowledge` | `KnowledgeRetriever`, `KnowledgeRequest`, `KnowledgeChunk`, `KnowledgeToolkit` (`search_knowledge`), `Citation` (`Citation.extractFromDetails`). |
| `core.handoff` | `AgentProfile`, `HandoffTool` (`transfer_to_<id>`). |
| `core.plan` | `PlanToolkit` (`update_plan`, `STATE_NAMESPACE = "plan"`, `guidance()`), `PlanSnapshot`, `PlanStep`, `PlanStepStatus`. |
| `core.subagent` | `SubagentTool` (`wait_seconds`), `BackgroundSubagentManager`, `BackgroundTaskStore`, `SubagentControlToolkit`. |
| `core.schedule` | `ScheduleDispatcher`, `ScheduleStore`, `ScheduleToolkit`, `CronExpression`, `ScheduleQuotas`, `TimeContextInterceptor`. |

## 3. `openhusky-flow` (`dev.openhusky.flow.*`)

| Type | Key Methods / Members |
| --- | --- |
| `Flows` | `run(root, ctx)`, `agent(name, runtime)`, `step(name, [outputKey], fn)`, `sequential(name, ...)`, `parallel(name, [policy], ...)`, `parallelBuilder(name)`, `route(name, selector, routes, fallback)`, `loop(name, body, cond, maxIter)`, `whileLoop(name, cond, body, maxIter)`. |
| `FlowContext` | `builder(sessionId)`, `principal(...)`, `input(...)`, `observer(FlowObserver)`, `get(key)`, `getString(key)`, `put(key, val)`, `variables()`, `loopIteration()`. |
| `FlowResult` & `FlowStatus` | `status()` (`COMPLETED`, `SUSPENDED_WAITING_APPROVAL`, `ABORTED`, `FAILED`), `output()`, `outputs()`, `branchResults()`, `pendingApproval()`, `suspendedSessionId()`, `suspendedNodeName()`, `totalUsage()`. |
| `FailurePolicy` / `SessionIsolation` | `FAIL_FAST`, `COLLECT_ALL`; `SHARED`, `ISOLATED_CHILD`. |

## 4. `openhusky-eval` (`dev.openhusky.eval.*`)

| Type | Key Methods / Members |
| --- | --- |
| `OpenHuskyEval` & `TrajectoryRecorder` | `installRecorder(runtimeBuilder, sink)`, `InMemoryTrajectorySink`, `JsonlFileTrajectorySink`, `DefaultSensitiveKeyRedactor`. |
| `ReplayLlmProvider` / `ReplayToolInterceptor` / `ReplayToolProvider` | Deterministic fail-closed (`ReplayMissPolicy.FAIL`) offline replay from `TrajectoryCassette`. |
| `FaultInjector` & `FaultRule` | `delay`, `returnError`, `throwException`, `abort`, `custom` per tool & call index. |
| `LlmJudgeGrader` | `rubric(...)`, `responseEquivalence(...)`, `hallucinationCheck(...)`, `builder(client, model).votes(3).passingScore(0.8)`. |
| `EvalSet` / `EvalSetLoader` / `EvalSetRunner` / `EvalSetDiff` / `HtmlEvalReportRenderer` | `fromJson`, `fromPath`, `fromResource`, `EvalSetRunner.builder(runtime).judge(...).run(suite)`, `EvalSetDiff.compute(base, cand, gateMode)`, `HtmlEvalReportRenderer.writeDiff(...)`. |

## Next Steps

- [Session, Cluster & Protocol API](/reference/api-session-and-agui) — Explore Session SPI, JDBC cluster, AG-UI, A2A, MCP, DevUI, OTel, and Sandbox APIs.
- [Spring Boot Configuration Reference](/reference/configuration) — Configure everything declaratively in `application.yml`.
