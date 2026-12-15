# Core Runtime, AI, Durable, Flow & Eval API Reference

Concise, source-verified reference of the primary public types and internal execution kernel seams across `openhusky-ai`, `openhusky-core` (including `core.durable`), `openhusky-flow`, and `openhusky-eval` in OpenHusky `0.7.2`.

## 1. `openhusky-ai` (`dev.openhusky.ai.*`)

| Type | Package | Key Methods / Role |
| --- | --- | --- |
| `Providers` | `ai.transport` | Static factories: `openai`, `openaiResponses`, `anthropic`, `gemini`, `azureOpenAi`, `azureOpenAiResponses`, `azureOpenAiLegacy`, `vertexAiGemini`, `vertexAiGeminiExpress`, `volcengineArk`, `deepseek`, `qwen`, `zhipu`, `mistral`, `openRouter`, `ollama`, `litellm`, `forConfig`. |
| `RequestAuth` | `ai.transport` | Functional SPI `authenticate(RequestContext)` for per-request IAM/OAuth headers (Azure Entra ID, GCP ADC, STS). |
| `ProviderConfig` | `ai.transport` | HTTP timeouts (`connectTimeout=30s`, `readTimeout=5m`, `streamIdleTimeout=120s`, `streamTotalTimeout=30m`), `sharedObjectMapper()`, `effectiveHttpClient()`. |
| `LlmProvider` / `LlmClient` | `ai.provider` | `stream(ChatRequest, AbortSignal, Consumer<StreamEvent>)`; `LlmClient.builder(provider).interceptor(...).build()`. |
| `RetryInterceptor` / `FallbackProvider` / `CostTrackerInterceptor` | `ai.gateway` | Transient retries with jittered backoff, multi-route cooldown failover (`FallbackProvider.Route`), and USD cost metering. |
| `ModelCatalog` / `ModelSpec` | `ai.catalog` / `ai.model` | `ModelCatalog.defaults()`, `fromJson(...)`, `mergeFromJson(...)`, `find(id)`, `require(id)`, `calculateCost(...)`, `ModelSpec.custom(...)`. |
| `Message` & `ContentBlock` | `ai.model` | Sealed `Message` (`UserMessage`, `AssistantMessage`, `ToolMessage`); sealed `ContentBlock` (`TextBlock`, `ThinkingBlock`, `ImageBlock`, `DocumentBlock`, `ToolCallBlock`, `ToolResultBlock`). |
| `ServerTool` | `ai.model` | Provider-native tools: `ServerTool.webSearch()`, `codeExecution()`, `urlContext()`, `raw(JsonNode)`. |
| `HuskyExecutors` | `ai.util` | JDK 17+ / JDK 21+ Virtual Thread portability (`newVirtualOrCachedExecutor`, `newThreadFactory`, `startThread`, `isVirtual`, `close`). |

## 2. `openhusky-core` (`dev.openhusky.core.*`)

### Unified Execution Kernel (`core.runtime` — RFC-029)

Both Direct Mode and Durable Mode execute the exact same `AgentLoop` reasoning state machine parameterized by `TurnExecutionHost`:

| Type | Visibility | Role & Key Entry Points |
| --- | --- | --- |
| `AgentLoop` | Package-private (`core.runtime`) | Unified 4-phase turn loop: `runTurn(TurnFrame, Phase, TurnExecutionHost)` (`PROCESS_INPUT`, `CALL_MODEL`, `EXECUTE_TOOLS`, `ROUTE_AFTER_TOOLS`). |
| `TurnExecutionHost` | Package-private (`core.runtime`) | Host SPI parameterized across `DirectTurnHost` and `DurableTurnHost` (`enter`, `afterThrottle`, `claim`, `accept`, `invoke`, `recordModel`, `onText`, `executeBatch`, `endTurnCatalog`, `commitNext`). |
| `AgentLoop.DirectTurnHost<T>` | Private inner (`core.runtime`) | In-process host for `AgentSession.prompt()` / `promptStructured()`, supporting `EagerToolDispatcher` and zero-overhead transitions. |
| `DurableTurnHost` | Package-private (`core.runtime`) | Durable host validating branch ancestry, persisting `ContinuationCheckpoint` at every boundary, enforcing `ToolExecutionJournal` WAL + `ToolRecoveryPolicy`, and disabling `EagerToolDispatcher`. |
| `DurableExecutionBridge` | **Public** (`core.runtime`) | Narrow bridge `DurableExecutionBridge.forRuntime(runtime).executeTurn(ExecutionRequest)` returning `ExecutionOutcome` (`OutcomeKind`: `COMPLETED`, `SUSPENDED_WAITING_APPROVAL`, `SUSPENDED_UNKNOWN_EFFECT`, `YIELDED`, `CANCELLED`, `FAILED_PERMANENT`, `FAILED_TRANSIENT`, `SESSION_QUARANTINED`, `LEASE_LOST`, `FORCED_SHUTDOWN`). Used by `DurableTurnRuntime` and external orchestrators. |
| `RunOptionsResolver` | **Public** (`core.runtime`) | Protocol-neutral `@FunctionalInterface` `resolve(ResolveContext)` rehydrating BYOK `LlmClient`, `ModelSpec`, and restricted `PermissionPolicy` on durable claims & wakeups. |

### Runtime & Session Execution (`core.runtime`, `core.event`)

| Type | Key Methods / Members |
| --- | --- |
| `AgentRuntime` | `builder()`, `toBuilder()`, `openSession(sessionId, principal)`, `durableExecutionBridge()`, `turnStore()`, `toolExecutionJournal()`, `approvalStore()`, `runOptionsResolver()`, `shutdownGracefully(gracePeriod)`, `close()`. |
| `AgentSession` | `prompt(...)`, `promptStructured(...)`, `resumeApproval(approvalId, decision)`, `steer(...)`, `followUp(...)`, `inject(...)`, `abort(...)`, `compactNow()`, `rewindTo(...)`, `fork(...)`, `history()`, `projectedState()`, `setModel(...)`, `setActiveProfile(...)`, `setPermissionPolicy(...)`. *(Direct inline mutations reject durable-mode sessions with `DurableSessionConflictException`.)* |
| `RunOptions` | Per-run overrides: `llmClient`, `model`, `reasoningEffort`, `permissionPolicy` (narrowed via `strictest`), `toolAttribute(ToolContextKey<T>, value)`, `maxStepsPerTurn`, `maxTotalTokensPerRun`. |
| `RunResult` / `StructuredRunResult<T>` | `terminationReason()`, `stepsExecuted()`, `turnsExecuted()`, `finalText()`, `totalUsage()`, `pendingApproval()`, `value()` (structured). |
| `RunTerminationReason` | `COMPLETED`, `MAX_STEPS`, `ABORTED`, `SUSPENDED_WAITING_APPROVAL`, `GUARDRAIL_BLOCKED`, `QUOTA_EXCEEDED`, `ERROR`, `QUEUED`, `NO_PROGRESS`. |
| `AgentEvent` | Sealed event hierarchy: `RunStarted`, `TurnStarted`, `StepStarted`, `StepFinished`, `TextDelta`, `ThinkingDelta`, `ToolCallDelta`, `ToolCallStarted`, `ToolCallProgress`, `ToolCallFinished`, `ApprovalRequested`, `ApprovalResolved`, `StateDelta`, `SteeringApplied`, `ContextInjected`, `BackgroundTaskUpdated`, `ScheduleUpdated`, `CompactionApplied`, `ModelChanged`, `AgentHandoff`, `PermissionPolicyChanged`, `DoomLoopDetected`, `ModelRetryScheduled`, `GuardrailTriggered`, `QuotaExceeded`, `TurnFinished`, `RunFinished`, `RunError`. |

### Durable Execution API (`dev.openhusky.core.durable.*`)

| Type | Key Methods / Members |
| --- | --- |
| `DurableTurnRuntime` | `builder(AgentRuntime)` (`turnStore`, `toolExecutionJournal`, `approvalStore`, `workerEnabled`, `autoStart`, `maxConcurrentTurns`, `pollInterval`, `heartbeatInterval`, `reaperInterval`, `cleanupInterval`, `turnRetention`, `baseRetryBackoff`, `maxRetryBackoff`, `defaultMaxAttempts`, `defaultMaxYields`, `maxCleanupAttempts`, `quotas`, `reconciliationPolicy`, `inputSanitizer`, `runOptionsResolver`, `clock`, `observer`); API: `submit`, `getTurn`, `getTurnView`, `listTurns`, `cancelTurn`, `steerTurn`, `injectTurn`, `resumeApproval`, `listUnknownEffects`, `reconcileUnknownEffect`, `awaitCompletion`, `processNextTurnOnce`, `reclaimStaleOnce`, `purgeExpiredOnce`, `shutdownGracefully`, `close`. |
| `TurnStore` | Pure-Java queue & checkpoint SPI: `submit`, `claimNextRunnable`, `renewHeartbeat`, `updateCheckpoint`, `suspend`, `yieldForShutdown`, `requeueForRetry`, `markTerminal`, `quarantineSessionAndFailTurn`, `reclaimStaleRunning`, `requestCancel`, `recordApprovalAndResume`, `purgeTerminalTurns`, `queryMetrics`, `isDurableMode`, `isQuarantined`, `getQuarantineReason`. *(Built-in: `InMemoryTurnStore`, `JdbcTurnStore`.)* |
| `TurnSubmission` | Validated request record: `builder(sessionId, promptText)` / `text(sessionId, promptText)` with `turnId` (<= 96 chars), `idempotencyKey` (<= 128 chars), `inputContent`, `source`, `modelId`, `providerId`, `profileId`, `metadata`, `maxAttempts`, `maxYields`, `nextAttemptAt`, `computePayloadDigest()`. |
| `TurnRecord` & `TurnView` | `TurnRecord`: full authoritative persisted turn (`turnId`, `sessionId`, `seqNo`, `status`, `checkpoint`, `executionGeneration`, `recoveryAttempts`, `yieldCount`, `leaseFencingToken`, `executionIncarnation`, `ownership()`, `toView()`). `TurnView`: sanitized HTTP/AG-UI projection (omits fencing tokens & raw stack traces). |
| `TurnStatus` | `QUEUED`, `RUNNING`, `SUSPENDED_WAITING_APPROVAL`, `SUSPENDED_UNKNOWN_EFFECT`, `COMPLETED`, `FAILED`, `CANCELLED` (`isTerminal()`, `isSuspended()`, `isActive()`). |
| `ContinuationPhase` & `ContinuationCheckpoint` | 11-phase deterministic continuation enum: `PROCESS_INPUT_PENDING`, `CALL_MODEL_PENDING`, `EXECUTE_TOOLS_PENDING`, `APPROVAL_PENDING`, `APPROVAL_DECISION_READY`, `UNKNOWN_EFFECT_PENDING`, `ROUTE_AFTER_TOOLS_PENDING`, `FINALIZATION_PENDING`, `CANCEL_CLEANUP_PENDING`, `FAILURE_CLEANUP_PENDING`, `TERMINAL`. |
| `DurableOwnership` & `ClaimedTurn` | `DurableOwnership(ownerInstanceId, executionGeneration, leaseFencingToken, executionIncarnation)` validated on every running-turn and tool-journal write. |
| `ToolExecutionJournal` | Write-ahead tool SPI: `recordDispatched`, `recordFinishedAtomic`, `casRetryApprovedToDispatched`, `recordOrMarkUnknown`, `markUnknown`, `flushPendingReconciledStatePatches`, `reconcile`, `get`, `listByAssistantEntry`, `listByTurn`, `listAuditByTurn`. *(Built-in: `InMemoryToolExecutionJournal`, `JdbcToolExecutionJournal`.)* |
| `JournalEntry`, `JournalEntryStatus`, `JournalResultPayload` | `JournalEntryStatus`: `DISPATCHED`, `COMPLETED`, `FAILED`, `UNKNOWN`, `RECONCILED`, `RETRY_APPROVED`, `SKIPPED`. `JournalResultPayload.fromToolResult(...)` encodes multimodal blocks, `isError`, `stateNamespace`, `stateDelta`, and `details`. |
| `ToolRecoveryPolicy` | `AUTO_RETRY` (default for trusted `readOnly` tools), `SUSPEND_FOR_RECONCILIATION` (**fail-closed default for all non-`readOnly` tools**), `FAIL_TO_MODEL`. |
| `TurnReconciliationPolicy`, `ReconciliationResolution`, `ReconciliationOutcome` | `TurnReconciliationPolicy.canReconcile(operator, turn, unknownEffect, resolution)` (defaults to `denyAll()`). `ReconciliationResolution`: `supplyResult(payload, auditReason)`, `allowRetry(auditReason)`, `failToModel(failureMessage, auditReason)`, `cancelTurn(auditReason)`. `ReconciliationOutcome(turn, journalEntry, auditEntry, turnResumed)`. |
| `ApprovalStore` & `DurableApprovalRecord` | Unified HITL decision SPI (`recordDecision`, `tryRecordIfAbsent`, `markCancelledIfNotDecided`, `getDecision`, `markApplied`). |
| `DurableTurnObserver`, `TurnQuotas`, `AdmissionInputSanitizer` | Lifecycle & telemetry observer SPI; `TurnQuotas(maxQueuedPerSession, maxQueuedPerTenant)`; synchronous pre-persistence input sanitizer SPI. |
| Durable Exceptions | `DurableException`, `DurableInfrastructureException` (`503`), `StaleTurnOwnershipException` (`409`), `DurableSessionConflictException` (`409`), `SessionQuarantinedException` (`409`), `TurnIdempotencyConflictException` (`409`), `ReconciliationDeniedException` (`403`). |

### Tools, Policy, Guardrails & Quotas (`core.tool`, `core.policy`, `core.guardrail`, `core.quota`)

| Type | Key Methods / Members |
| --- | --- |
| `@Tool` / `@ToolParam` / `AgentTool` | `mode` (`SEQUENTIAL` / `PARALLEL_SAFE`), `readOnly`, `recoveryPolicy` (`ToolRecoveryPolicy[]`), `endsTurnOnSuccess`, `timeoutSeconds`, validation constraints (`notBlank`, `pattern`, `minimum`, `maximum`, `minLength`, `maxLength`, `defaultValue`). |
| `ToolContext` & `ToolContextKey<T>` | `principal()`, `sessionId()`, `runId()`, `toolCallId()`, `idempotencyKey()` (69-char `ohv1:<sha256>`), `abortSignal()`, `emitProgress(msg)`, `state(ns)`, `stateValue(ns, key, type)`, `get/require/getOrDefault(ToolContextKey<T>)`. |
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

- [Session, Cluster & Protocol API](/reference/api-session-and-agui) — Explore `JdbcCluster`, `DurableAgUiStreamBridge`, `EventStreamLog`, `/agui/turns`, `OtelDurableTurnObserver`, MCP, A2A, DevUI, and Sandbox APIs.
- [Spring Boot Configuration Reference](/reference/configuration) — Configure everything declaratively in `application.yml`.
