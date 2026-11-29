package io.github.huskyruntime.core.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.ReasoningEffort;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.ContextOverflowException;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import io.github.huskyruntime.core.context.ContextPipeline;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.interceptor.StepInterceptor;
import io.github.huskyruntime.core.interceptor.ToolInterceptor;
import io.github.huskyruntime.core.policy.ApprovalDecision;
import io.github.huskyruntime.core.policy.PermissionPolicy;
import io.github.huskyruntime.core.tool.AgentTool;
import io.github.huskyruntime.core.tool.Principal;
import io.github.huskyruntime.core.tool.ToolContext;
import io.github.huskyruntime.core.tool.ToolExecutionMode;
import io.github.huskyruntime.core.tool.ToolResult;
import io.github.huskyruntime.session.SessionEntry;
import io.github.huskyruntime.session.SessionProjection;
import io.github.huskyruntime.session.SessionProjector;
import io.github.huskyruntime.session.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Pure Java 21 Virtual-Thread Agent Loop.
 *
 * <p>Combines pi-agent-core's Steering &amp; Follow-up queues with dsh's append-only session log
 * and typed waterfall interceptors — with zero graph-engine or reactive-streams boilerplate.</p>
 */
final class AgentLoop {

    private static final Logger LOG = LoggerFactory.getLogger(AgentLoop.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final ThreadFactory APPROVAL_THREAD_FACTORY =
            Thread.ofVirtual().name("husky-approval-", 0).factory();

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final ConcurrentHashMap<String, Long> sessionApprovedToolGenerations = new ConcurrentHashMap<>();

    AgentLoop(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
    }

    void clearSessionApprovedTools() {
        sessionApprovedToolGenerations.clear();
    }

    RunResult run(Message.UserMessage initialUserMessage,
                  Supplier<AgentSession.ModelBinding> modelBindingSupplier,
                  Supplier<AgentSession.PolicyState> policyStateSupplier,
                  Queue<String> steeringQueue,
                  Queue<String> followUpQueue,
                  AbortSignal signal,
                  Map<String, Object> inheritedAttributes,
                  Consumer<AgentEvent> emitter) {
        String runId = UUID.randomUUID().toString();
        Instant runStartedAt = Instant.now();

        TokenUsage totalUsage = TokenUsage.ZERO;
        Message.AssistantMessage lastAssistant = null;
        StopReason finalStopReason = StopReason.END_TURN;
        RunTerminationReason terminationReason = RunTerminationReason.COMPLETED;
        int turnsExecuted = 0;
        int totalSteps = 0;

        Message.UserMessage nextTurnMessage = initialUserMessage;
        try {
            emit(emitter, new AgentEvent.RunStarted(sessionId, runId, runStartedAt));

            while (nextTurnMessage != null) {
                signal.throwIfAborted();
                turnsExecuted++;
                int turnIndex = turnsExecuted;
                emit(emitter, new AgentEvent.TurnStarted(sessionId, runId, turnIndex, nextTurnMessage.plainText(), Instant.now()));
                appendMessage(nextTurnMessage);

                TokenUsage turnUsage = TokenUsage.ZERO;
                int stepInTurn = 0;
                boolean stopRunForBudget = false;

                while (true) {
                    signal.throwIfAborted();
                    stepInTurn++;
                    RunTerminationReason budgetStop = checkBudgetExhausted(totalUsage, runStartedAt);
                    if (budgetStop != null) {
                        finalStopReason = StopReason.MAX_TOKENS;
                        terminationReason = budgetStop;
                        stopRunForBudget = true;
                        break;
                    }
                    if (stepInTurn > runtime.maxStepsPerTurn()) {
                        finalStopReason = StopReason.MAX_TOKENS;
                        terminationReason = RunTerminationReason.MAX_STEPS;
                        break;
                    }
                    totalSteps++;

                    emit(emitter, new AgentEvent.StepStarted(sessionId, runId, totalSteps, Instant.now()));

                    // Snapshot (model, client, effort) atomically once for the entire step.
                    AgentSession.ModelBinding binding = modelBindingSupplier.get();
                    ChatResponse response = executeModelStep(
                            runId, totalSteps, binding, policyStateSupplier, signal, emitter);
                    signal.throwIfAborted();

                    lastAssistant = response.message();
                    turnUsage = turnUsage.plus(response.usage());
                    totalUsage = totalUsage.plus(response.usage());
                    finalStopReason = response.stopReason();
                    terminationReason = finalStopReason == StopReason.MAX_TOKENS
                            ? RunTerminationReason.MODEL_MAX_TOKENS
                            : RunTerminationReason.COMPLETED;
                    appendMessage(lastAssistant);
                    emit(emitter, new AgentEvent.StepFinished(
                            sessionId, runId, totalSteps, response.usage(), Instant.now()));

                    List<ContentBlock.ToolCallBlock> toolCalls = lastAssistant.toolCalls();
                    if (toolCalls.isEmpty()) {
                        signal.throwIfAborted();
                        String lateSteering = drainQueueMerged(steeringQueue);
                        if (lateSteering != null) {
                            emit(emitter, new AgentEvent.SteeringApplied(sessionId, runId, lateSteering, 0, Instant.now()));
                            appendMessage(Message.UserMessage.of(lateSteering, Map.of("steering", true)));
                            continue;
                        }
                        break;
                    }

                    ToolBatchOutcome batchOutcome = executeToolBatch(
                            runId, toolCalls, policyStateSupplier, steeringQueue, signal, inheritedAttributes, emitter);
                    appendMessage(Message.ToolMessage.of(batchOutcome.results()));
                    signal.throwIfAborted();

                    if (batchOutcome.steeringText() != null) {
                        emit(emitter, new AgentEvent.SteeringApplied(
                                sessionId, runId, batchOutcome.steeringText(), batchOutcome.skippedCount(), Instant.now()));
                        appendMessage(Message.UserMessage.of(batchOutcome.steeringText(), Map.of("steering", true)));
                    }
                }

                emit(emitter, new AgentEvent.TurnFinished(sessionId, runId, turnIndex, lastAssistant, turnUsage, Instant.now()));
                if (stopRunForBudget) {
                    nextTurnMessage = null;
                } else {
                    String nextPrompt = followUpQueue.poll();
                    nextTurnMessage = nextPrompt != null ? Message.UserMessage.of(nextPrompt) : null;
                }
            }

            emit(emitter, new AgentEvent.RunFinished(sessionId, runId, finalStopReason, terminationReason, totalUsage, Instant.now()));
            return new RunResult(sessionId, runId, lastAssistant, finalStopReason, terminationReason, totalUsage, turnsExecuted, totalSteps);
        } catch (AbortSignal.AbortedException aborted) {
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ABORTED, RunTerminationReason.ABORTED, totalUsage, Instant.now()));
            return new RunResult(
                    sessionId, runId, lastAssistant, StopReason.ABORTED, RunTerminationReason.ABORTED,
                    totalUsage, turnsExecuted, totalSteps);
        } catch (Exception ex) {
            emit(emitter, new AgentEvent.RunError(sessionId, runId, ex.getMessage(), ex, Instant.now()));
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ERROR, RunTerminationReason.ERROR, totalUsage, Instant.now()));
            throw ex;
        }
    }

    private RunTerminationReason checkBudgetExhausted(TokenUsage totalUsage, Instant runStartedAt) {
        if (runtime.maxTotalTokensPerRun() > 0 && totalUsage.totalTokens() >= runtime.maxTotalTokensPerRun()) {
            return RunTerminationReason.TOKEN_BUDGET_EXHAUSTED;
        }
        Duration maxDuration = runtime.maxRunDuration();
        if (maxDuration != null && !maxDuration.isZero() && !maxDuration.isNegative()
                && Duration.between(runStartedAt, Instant.now()).compareTo(maxDuration) >= 0) {
            return RunTerminationReason.DURATION_BUDGET_EXHAUSTED;
        }
        return null;
    }

    private ChatResponse executeModelStep(String runId,
                                          int stepIndex,
                                          AgentSession.ModelBinding binding,
                                          Supplier<AgentSession.PolicyState> policyStateSupplier,
                                          AbortSignal signal,
                                          Consumer<AgentEvent> emitter) {
        signal.throwIfAborted();
        SessionStore store = runtime.sessionStore();
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        SessionProjection projection = SessionProjector.project(branch);

        ModelSpec model = binding.model();
        LlmClient llmClient = binding.client();
        ReasoningEffort effort = binding.reasoningEffort();

        ContextPipeline.PreparedContext prepared = runtime.contextPipeline()
                .prepareBranch(branch, model, llmClient, ContextPipeline.CompactionMode.PROACTIVE, signal);
        signal.throwIfAborted();
        recordCompactionIfApplied(runId, prepared, signal, emitter);

        ChatRequest request = buildChatRequest(model, effort, policyStateSupplier, projection.state(), prepared.messages());
        try {
            return invokeStepChain(runId, stepIndex, llmClient, request, signal, emitter);
        } catch (ContextOverflowException overflow) {
            signal.throwIfAborted();
            List<SessionEntry> emergencyBranch = prepared.compacted() ? store.getActiveBranch(sessionId) : branch;
            ContextPipeline.PreparedContext emergency = runtime.contextPipeline()
                    .prepareBranch(emergencyBranch, model, llmClient, ContextPipeline.CompactionMode.EMERGENCY, signal);
            signal.throwIfAborted();
            if (!emergency.compacted()) {
                throw overflow;
            }
            recordCompactionIfApplied(runId, emergency, signal, emitter);
            ChatRequest retriedRequest = buildChatRequest(model, effort, policyStateSupplier, projection.state(), emergency.messages());
            return invokeStepChain(runId, stepIndex, llmClient, retriedRequest, signal, emitter);
        }
    }

    private ChatRequest buildChatRequest(ModelSpec model,
                                         ReasoningEffort effort,
                                         Supplier<AgentSession.PolicyState> policyStateSupplier,
                                         Map<String, Map<String, Object>> state,
                                         List<Message> messages) {
        PermissionPolicy policy = effectivePolicyState(policyStateSupplier).policy();
        List<ToolSpec> visibleTools = runtime.tools().values().stream()
                .filter(tool -> policy.evaluate(tool) != PermissionPolicy.Decision.DENY)
                .map(AgentTool::spec)
                .toList();

        String systemPrompt = runtime.systemPrompt();
        if (runtime.systemPromptSupplier() != null) {
            String supplied = runtime.systemPromptSupplier().apply(
                    new AgentRuntime.SessionContext(sessionId, principal, model, state));
            systemPrompt = supplied != null ? supplied : "";
        }

        return ChatRequest.builder(model)
                .systemPrompt(systemPrompt)
                .messages(messages)
                .tools(visibleTools)
                .temperature(runtime.temperature())
                .maxOutputTokens(runtime.maxOutputTokens())
                .reasoningEffort(effort)
                .cacheRetention(runtime.cacheRetention())
                .cacheKey(runtime.cacheKey())
                .build();
    }

    private ChatResponse invokeStepChain(String runId,
                                         int stepIndex,
                                         LlmClient llmClient,
                                         ChatRequest request,
                                         AbortSignal signal,
                                         Consumer<AgentEvent> emitter) {
        Map<String, String> activeToolNames = new ConcurrentHashMap<>();
        AtomicLong attemptStartNanos = new AtomicLong(System.nanoTime());
        AtomicLong firstOutputNanos = new AtomicLong(0L);
        StepInterceptor.Chain terminal = ctx -> llmClient.stream(ctx.request(), signal, streamEvent -> {
            if (streamEvent instanceof StreamEvent.TextDelta td) {
                firstOutputNanos.compareAndSet(0L, System.nanoTime());
                emit(emitter, new AgentEvent.TextDelta(sessionId, runId, td.delta(), Instant.now()));
            } else if (streamEvent instanceof StreamEvent.ThinkingDelta th) {
                firstOutputNanos.compareAndSet(0L, System.nanoTime());
                emit(emitter, new AgentEvent.ThinkingDelta(sessionId, runId, th.delta(), Instant.now()));
            } else if (streamEvent instanceof StreamEvent.ToolCallStart tcs) {
                firstOutputNanos.compareAndSet(0L, System.nanoTime());
                activeToolNames.put(tcs.id(), tcs.name());
                emit(emitter, new AgentEvent.ToolCallDelta(
                        sessionId, runId, tcs.id(), tcs.name(), "", Instant.now()));
            } else if (streamEvent instanceof StreamEvent.ToolCallDelta tcd) {
                firstOutputNanos.compareAndSet(0L, System.nanoTime());
                String toolName = activeToolNames.getOrDefault(tcd.id(), "");
                String delta = tcd.argumentsDelta() != null ? tcd.argumentsDelta() : "";
                emit(emitter, new AgentEvent.ToolCallDelta(
                        sessionId, runId, tcd.id(), toolName, delta, Instant.now()));
            } else if (streamEvent instanceof StreamEvent.RetryScheduled rs) {
                firstOutputNanos.set(0L);
                attemptStartNanos.set(System.nanoTime());
                emit(emitter, new AgentEvent.ModelRetryScheduled(
                        sessionId, runId, rs.attempt(), rs.maxRetries(), rs.delayMs(), rs.reason(), Instant.now()));
            }
        });

        List<StepInterceptor> interceptors = runtime.stepInterceptors();
        StepInterceptor.Chain chain = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            StepInterceptor interceptor = interceptors.get(i);
            StepInterceptor.Chain next = chain;
            chain = ctx -> interceptor.intercept(ctx, next);
        }
        Consumer<AgentEvent> safeEmitter = event -> emit(emitter, event);
        ChatResponse response = chain.proceed(new StepInterceptor.Context(sessionId, runId, stepIndex, request, safeEmitter));
        long endNanos = System.nanoTime();
        long firstNanos = firstOutputNanos.get();
        long startNanos = attemptStartNanos.get();
        long generationMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(
                endNanos - (firstNanos > 0L ? firstNanos : startNanos)));
        long totalMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos));
        return withTimingMetadata(response, generationMs, totalMs);
    }

    private static ChatResponse withTimingMetadata(ChatResponse response, long generationMs, long durationMs) {
        if (response == null || response.message() == null) {
            return response;
        }
        Message.AssistantMessage orig = response.message();
        Map<String, Object> merged = new LinkedHashMap<>(orig.metadata());
        merged.put("generationMs", generationMs);
        merged.put("durationMs", durationMs);
        Message.AssistantMessage enriched = new Message.AssistantMessage(
                orig.content(), orig.stopReason(), orig.usage(), merged);
        return new ChatResponse(enriched, response.stopReason(), response.usage(), response.modelId());
    }

    private ToolBatchOutcome executeToolBatch(String runId,
                                              List<ContentBlock.ToolCallBlock> calls,
                                              Supplier<AgentSession.PolicyState> policyStateSupplier,
                                              Queue<String> steeringQueue,
                                              AbortSignal signal,
                                              Map<String, Object> inheritedAttributes,
                                              Consumer<AgentEvent> emitter) {
        BatchResultLedger ledger = new BatchResultLedger();

        PermissionPolicy batchPolicy = effectivePolicyState(policyStateSupplier).policy();
        List<ContentBlock.ToolCallBlock> parallelSafe = new ArrayList<>();
        List<ContentBlock.ToolCallBlock> sequential = new ArrayList<>();
        for (ContentBlock.ToolCallBlock call : calls) {
            AgentTool tool = runtime.tools().get(call.name());
            PermissionPolicy.Decision perm = tool != null ? batchPolicy.evaluate(tool) : batchPolicy.evaluate(call.name());
            if (tool != null
                    && tool.executionMode() == ToolExecutionMode.PARALLEL_SAFE
                    && perm == PermissionPolicy.Decision.ALLOW) {
                parallelSafe.add(call);
            } else {
                sequential.add(call);
            }
        }

        // Single-call fast path: execute directly on the sequential path with zero outer parallel wrapper.
        if (parallelSafe.size() == 1) {
            sequential.addFirst(parallelSafe.removeFirst());
        }

        try {
            if (parallelSafe.size() > 1) {
                List<PreparedParallelCall> runnableParallel = new ArrayList<>(parallelSafe.size());
                List<ContentBlock.ToolCallBlock> movedToSequential = new ArrayList<>();

                for (ContentBlock.ToolCallBlock call : parallelSafe) {
                    signal.throwIfAborted();
                    String toolName = call.name();
                    AgentTool tool = runtime.tools().get(toolName);
                    AgentSession.PolicyState beforePolicy = effectivePolicyState(policyStateSupplier);
                    PermissionPolicy.Decision decision = tool != null
                            ? beforePolicy.policy().evaluate(tool)
                            : PermissionPolicy.Decision.DENY;

                    if (tool != null && decision == PermissionPolicy.Decision.REQUIRE_APPROVAL) {
                        // Policy changed between classification and pre-flight; run HITL approval sequentially.
                        movedToSequential.add(call);
                        continue;
                    }

                    long startNanos = System.nanoTime();
                    emit(emitter, new AgentEvent.ToolCallStarted(
                            sessionId, runId, call.id(), toolName, call.argumentsJson(), Instant.now()));
                    signal.throwIfAborted();

                    if (tool == null) {
                        ledger.commitAndEmit(runId, call, ToolResult.error("Unknown tool: " + toolName), startNanos, emitter);
                        signal.throwIfAborted();
                        continue;
                    }
                    if (decision == PermissionPolicy.Decision.DENY) {
                        ledger.commitAndEmit(runId, call, ToolResult.error("Permission denied for tool: " + toolName), startNanos, emitter);
                        signal.throwIfAborted();
                        continue;
                    }

                    final Map<String, Object> parsedArgs;
                    try {
                        parsedArgs = parseArgsStrict(call.argumentsJson());
                    } catch (Exception ex) {
                        ledger.commitAndEmit(runId, call,
                                ToolResult.error("Invalid JSON arguments for tool '" + toolName + "': " + ex.getMessage()),
                                startNanos, emitter);
                        signal.throwIfAborted();
                        continue;
                    }

                    runnableParallel.add(new PreparedParallelCall(call, tool, beforePolicy, parsedArgs, startNanos));
                }

                if (!movedToSequential.isEmpty()) {
                    sequential.addAll(0, movedToSequential);
                }

                if (!runnableParallel.isEmpty()) {
                    signal.throwIfAborted();
                    Map<String, Map<String, Object>> projectedState =
                            SessionProjector.project(runtime.sessionStore().getActiveBranch(sessionId)).state();
                    dispatchParallelCalls(
                            runId, runnableParallel, projectedState, policyStateSupplier,
                            signal, inheritedAttributes, emitter, ledger);
                    signal.throwIfAborted();
                }
            }

            signal.throwIfAborted();
            String steering = drainQueueMerged(steeringQueue);
            int skipped = 0;
            if (steering != null && !sequential.isEmpty()) {
                for (ContentBlock.ToolCallBlock call : sequential) {
                    ledger.recordSkipped(call);
                    skipped++;
                }
                return new ToolBatchOutcome(ledger.snapshotOrdered(calls), steering, skipped);
            }

            for (int i = 0; i < sequential.size(); i++) {
                signal.throwIfAborted();
                if (i > 0) {
                    String midSteering = drainQueueMerged(steeringQueue);
                    if (midSteering != null) {
                        for (int j = i; j < sequential.size(); j++) {
                            ledger.recordSkipped(sequential.get(j));
                            skipped++;
                        }
                        return new ToolBatchOutcome(ledger.snapshotOrdered(calls), midSteering, skipped);
                    }
                }
                ContentBlock.ToolCallBlock call = sequential.get(i);
                executeSingleTool(runId, call, policyStateSupplier, signal, inheritedAttributes, emitter, ledger);
                signal.throwIfAborted();
            }

            signal.throwIfAborted();
            if (steering == null) {
                steering = drainQueueMerged(steeringQueue);
            }
            return new ToolBatchOutcome(ledger.snapshotOrdered(calls), steering, skipped);
        } catch (AbortSignal.AbortedException aborted) {
            // Atomically close ledger and persist real results for already-completed tools so late workers
            // can never overwrite results or leak post-RunFinished writes/events.
            ledger.closeAndPersistAborted(calls);
            throw aborted;
        } catch (Throwable ex) {
            // Ensure no unexpected exception can leave the ledger open or leave persisted ToolCallBlocks
            // without a matching ToolMessage.
            ledger.closeAndPersistAborted(calls);
            throw ex;
        }
    }

    private void dispatchParallelCalls(String runId,
                                       List<PreparedParallelCall> runnableParallel,
                                       Map<String, Map<String, Object>> projectedState,
                                       Supplier<AgentSession.PolicyState> policyStateSupplier,
                                       AbortSignal signal,
                                       Map<String, Object> inheritedAttributes,
                                       Consumer<AgentEvent> emitter,
                                       BatchResultLedger ledger) {
        List<Future<?>> workerFutures = new CopyOnWriteArrayList<>();
        List<CompletableFuture<ContentBlock.ToolResultBlock>> completions = new CopyOnWriteArrayList<>();
        List<PendingParallelCall> pendingCalls = new ArrayList<>(runnableParallel.size());
        List<AbortSignal.Controller> toolAborts = new CopyOnWriteArrayList<>();

        try (AutoCloseable batchAbortReg = signal.onAbort(() ->
                cancelParallelTasks(toolAborts, workerFutures, completions, signal))) {
            for (PreparedParallelCall prep : runnableParallel) {
                if (signal.isAborted()) {
                    cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                    throw new AbortSignal.AbortedException(signal.reason());
                }

                // Finding 3 Check #1: verify policy right before dispatch (after SessionProjector I/O).
                String preDispatchPolicyErr = verifyPolicyBeforeExecution(
                        prep.tool(), prep.beforePolicy(), false, policyStateSupplier);
                if (preDispatchPolicyErr != null) {
                    ledger.commitAndEmit(runId, prep.call(), ToolResult.error(preDispatchPolicyErr), prep.startNanos(), emitter);
                    signal.throwIfAborted();
                    continue;
                }

                Map<String, Object> attrs = new LinkedHashMap<>();
                if (inheritedAttributes != null && !inheritedAttributes.isEmpty()) {
                    attrs.putAll(inheritedAttributes);
                }
                attrs.put("projectedState", projectedState);

                ContentBlock.ToolCallBlock call = prep.call();
                AgentTool tool = prep.tool();
                String toolName = tool.spec().name();
                Duration effectiveTimeout = tool.timeout() != null ? tool.timeout() : runtime.toolTimeout();
                boolean hasPositiveTimeout = effectiveTimeout != null
                        && !effectiveTimeout.isZero()
                        && !effectiveTimeout.isNegative();

                AbortSignal.Controller toolAbort = AbortSignal.createLinked(signal);
                toolAborts.add(toolAbort);
                ToolContext toolContext = new ToolContext(
                        sessionId,
                        runId,
                        call.id(),
                        principal,
                        toolAbort.signal(),
                        msg -> emit(emitter, new AgentEvent.ToolCallProgress(sessionId, runId, call.id(), toolName, msg, Instant.now())),
                        attrs
                );

                CompletableFuture<ContentBlock.ToolResultBlock> completion = new CompletableFuture<>();
                completions.add(completion);
                AtomicBoolean done = new AtomicBoolean(false);
                AtomicReference<Future<?>> workerFutureRef = new AtomicReference<>();

                long deadlineNanos = 0L;
                if (hasPositiveTimeout) {
                    long timeoutNanos = effectiveTimeout.toNanos();
                    deadlineNanos = System.nanoTime() + timeoutNanos;
                    // Register per-call timeout watchdog at DISPATCH time so even tasks stuck queued
                    // behind a hung tool on a bounded pool time out promptly.
                    Executor delayed = CompletableFuture.delayedExecutor(timeoutNanos, TimeUnit.NANOSECONDS);
                    delayed.execute(() -> {
                        if (!done.get() && done.compareAndSet(false, true)) {
                            if (signal.isAborted()) {
                                toolAbort.abort(signal.reason());
                                Future<?> wf = workerFutureRef.get();
                                if (wf != null) {
                                    wf.cancel(true);
                                }
                                completion.completeExceptionally(new AbortSignal.AbortedException(signal.reason()));
                                return;
                            }
                            String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
                            toolAbort.abort(timeoutMsg);
                            Future<?> wf = workerFutureRef.get();
                            if (wf != null) {
                                wf.cancel(true);
                            }
                            ContentBlock.ToolResultBlock timeoutBlock = ledger.commitAndEmit(
                                    runId, call, ToolResult.error(timeoutMsg), prep.startNanos(), emitter);
                            completion.complete(timeoutBlock);
                        }
                    });
                }

                pendingCalls.add(new PendingParallelCall(
                        completion, call, toolName, effectiveTimeout, prep.startNanos(),
                        hasPositiveTimeout, deadlineNanos, done, toolAbort, workerFutureRef));

                // Single-layer submission onto runtime.toolExecutor() — never nests another submit!
                final Future<?> submitted;
                try {
                    submitted = runtime.toolExecutor().submit(() -> {
                        try {
                            if (done.get()) {
                                return;
                            }
                            if (signal.isAborted()) {
                                if (done.compareAndSet(false, true)) {
                                    completion.completeExceptionally(new AbortSignal.AbortedException(signal.reason()));
                                }
                                return;
                            }

                            ToolResult result = invokeToolChain(
                                    new ToolInterceptor.Invocation(tool, toolContext, prep.parsedArgs()),
                                    prep.beforePolicy(),
                                    false,
                                    policyStateSupplier);
                            // Do NOT discard a completed tool's normal ToolResult on concurrent abort.
                            if (signal.isAborted() || toolAbort.signal().isAborted()) {
                                Thread.interrupted();
                            }
                            if (done.compareAndSet(false, true)) {
                                ContentBlock.ToolResultBlock committed = ledger.commitAndEmit(
                                        runId, call, result, prep.startNanos(), emitter);
                                completion.complete(committed);
                            }
                        } catch (AbortSignal.AbortedException aborted) {
                            if (signal.isAborted() || toolAbort.signal().isAborted()) {
                                Thread.interrupted();
                            }
                            if (done.compareAndSet(false, true)) {
                                if (signal.isAborted()) {
                                    completion.completeExceptionally(aborted);
                                } else {
                                    ContentBlock.ToolResultBlock abortedBlock = ledger.commitAndEmit(
                                            runId, call,
                                            ToolResult.error("Tool '" + toolName + "' aborted: " + aborted.getMessage()),
                                            prep.startNanos(), emitter);
                                    completion.complete(abortedBlock);
                                }
                            }
                        } catch (Throwable ex) {
                            if (signal.isAborted() || toolAbort.signal().isAborted()) {
                                Thread.interrupted();
                            }
                            if (done.compareAndSet(false, true)) {
                                if (signal.isAborted()) {
                                    completion.completeExceptionally(new AbortSignal.AbortedException(signal.reason()));
                                } else if (ex instanceof Error err) {
                                    completion.completeExceptionally(err);
                                } else {
                                    ContentBlock.ToolResultBlock errBlock = ledger.commitAndEmit(
                                            runId, call,
                                            ToolResult.error("Tool execution failed: " + ex.getMessage()),
                                            prep.startNanos(), emitter);
                                    completion.complete(errBlock);
                                }
                            }
                        } finally {
                            if (signal.isAborted() || toolAbort.signal().isAborted()) {
                                Thread.interrupted();
                            }
                            toolAbort.close();
                        }
                    });
                } catch (RejectedExecutionException rejected) {
                    if (done.compareAndSet(false, true)) {
                        if (signal.isAborted()) {
                            completion.completeExceptionally(new AbortSignal.AbortedException(signal.reason()));
                        } else {
                            ContentBlock.ToolResultBlock errBlock = ledger.commitAndEmit(
                                    runId, call,
                                    ToolResult.error("Tool '" + toolName + "' rejected by executor: " + rejected.getMessage()),
                                    prep.startNanos(), emitter);
                            completion.complete(errBlock);
                        }
                    }
                    toolAbort.close();
                    continue;
                }
                workerFutureRef.set(submitted);
                workerFutures.add(submitted);
                if (done.get() || signal.isAborted()) {
                    submitted.cancel(true);
                }
            }

            if (signal.isAborted()) {
                cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                throw new AbortSignal.AbortedException(signal.reason());
            }

            long graceNanos = TimeUnit.SECONDS.toNanos(2);
            for (PendingParallelCall pending : pendingCalls) {
                CompletableFuture<ContentBlock.ToolResultBlock> cf = pending.completion();
                try {
                    if (!pending.hasPositiveTimeout()) {
                        cf.get();
                    } else {
                        long remainingNanos = Math.max(1L, (pending.deadlineNanos() + graceNanos) - System.nanoTime());
                        try {
                            cf.get(remainingNanos, TimeUnit.NANOSECONDS);
                        } catch (TimeoutException te) {
                            if (pending.done().compareAndSet(false, true)) {
                                if (signal.isAborted()) {
                                    pending.toolAbort().abort(signal.reason());
                                    Future<?> wf = pending.workerFutureRef().get();
                                    if (wf != null) {
                                        wf.cancel(true);
                                    }
                                    throw new AbortSignal.AbortedException(signal.reason());
                                }
                                String timeoutMsg = "Tool '" + pending.toolName() + "' timed out after " + pending.effectiveTimeout();
                                pending.toolAbort().abort(timeoutMsg);
                                Future<?> wf = pending.workerFutureRef().get();
                                if (wf != null) {
                                    wf.cancel(true);
                                }
                                ContentBlock.ToolResultBlock timeoutBlock = ledger.commitAndEmit(
                                        runId, pending.call(), ToolResult.error(timeoutMsg), pending.startNanos(), emitter);
                                cf.complete(timeoutBlock);
                            } else {
                                cf.get(graceNanos, TimeUnit.NANOSECONDS);
                            }
                        }
                    }
                } catch (TimeoutException te) {
                    if (signal.isAborted()) {
                        cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                        throw new AbortSignal.AbortedException(signal.reason());
                    }
                    String timeoutMsg = "Tool '" + pending.toolName() + "' timed out after " + pending.effectiveTimeout();
                    pending.toolAbort().abort(timeoutMsg);
                    Future<?> wf = pending.workerFutureRef().get();
                    if (wf != null) {
                        wf.cancel(true);
                    }
                    ledger.commitAndEmit(runId, pending.call(), ToolResult.error(timeoutMsg), pending.startNanos(), emitter);
                } catch (CancellationException ce) {
                    cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                    if (signal.isAborted()) {
                        throw new AbortSignal.AbortedException(signal.reason());
                    }
                    throw ce;
                } catch (InterruptedException ie) {
                    cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                    if (signal.isAborted()) {
                        throw new AbortSignal.AbortedException(signal.reason());
                    }
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Interrupted while awaiting parallel tool execution", ie);
                } catch (ExecutionException ee) {
                    Throwable cause = ee.getCause();
                    if (cause instanceof AbortSignal.AbortedException ae) {
                        cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                        throw ae;
                    }
                    if (signal.isAborted()) {
                        cancelParallelTasks(toolAborts, workerFutures, completions, signal);
                        throw new AbortSignal.AbortedException(signal.reason());
                    }
                    if (cause instanceof RuntimeException re) {
                        throw re;
                    }
                    if (cause instanceof Error err) {
                        throw err;
                    }
                    throw new RuntimeException(cause);
                }
            }
        } catch (AbortSignal.AbortedException ae) {
            throw ae;
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        } finally {
            for (AbortSignal.Controller tc : toolAborts) {
                tc.close();
            }
        }
    }

    private static void cancelParallelTasks(List<AbortSignal.Controller> toolAborts,
                                            List<Future<?>> workerFutures,
                                            List<CompletableFuture<ContentBlock.ToolResultBlock>> completions,
                                            AbortSignal signal) {
        String reason = signal.reason();
        AbortSignal.AbortedException ae = new AbortSignal.AbortedException(reason != null ? reason : "Aborted");
        for (AbortSignal.Controller tc : toolAborts) {
            tc.abort(reason);
        }
        for (Future<?> f : workerFutures) {
            f.cancel(true);
        }
        for (CompletableFuture<ContentBlock.ToolResultBlock> cf : completions) {
            cf.completeExceptionally(ae);
        }
    }

    private void persistPartialAbortedBatch(List<ContentBlock.ToolCallBlock> calls,
                                            Map<String, ContentBlock.ToolResultBlock> completedByCallId) {
        List<ContentBlock.ToolResultBlock> ordered = new ArrayList<>(calls.size());
        for (ContentBlock.ToolCallBlock call : calls) {
            ContentBlock.ToolResultBlock real = completedByCallId.get(call.id());
            if (real != null) {
                ordered.add(real);
            } else {
                ordered.add(ContentBlock.ToolResultBlock.text(
                        call.id(),
                        call.name(),
                        "Tool execution was aborted before completion.",
                        true
                ));
            }
        }
        appendMessage(Message.ToolMessage.of(ordered));
    }

    private static List<ContentBlock.ToolResultBlock> orderResults(List<ContentBlock.ToolCallBlock> calls,
                                                                   Map<String, ContentBlock.ToolResultBlock> byId) {
        List<ContentBlock.ToolResultBlock> ordered = new ArrayList<>(calls.size());
        for (ContentBlock.ToolCallBlock call : calls) {
            ContentBlock.ToolResultBlock res = byId.get(call.id());
            if (res != null) {
                ordered.add(res);
            }
        }
        return List.copyOf(ordered);
    }

    private ContentBlock.ToolResultBlock executeSingleTool(String runId,
                                                           ContentBlock.ToolCallBlock call,
                                                           Supplier<AgentSession.PolicyState> policyStateSupplier,
                                                           AbortSignal signal,
                                                           Map<String, Object> inheritedAttributes,
                                                           Consumer<AgentEvent> emitter,
                                                           BatchResultLedger ledger) {
        signal.throwIfAborted();
        long startNanos = System.nanoTime();
        String toolName = call.name();
        emit(emitter, new AgentEvent.ToolCallStarted(sessionId, runId, call.id(), toolName, call.argumentsJson(), Instant.now()));
        signal.throwIfAborted();

        AgentTool tool = runtime.tools().get(toolName);
        if (tool == null) {
            return ledger.commitAndEmit(runId, call, ToolResult.error("Unknown tool: " + toolName), startNanos, emitter);
        }

        AgentSession.PolicyState beforePolicy = effectivePolicyState(policyStateSupplier);
        PermissionPolicy.Decision decision = beforePolicy.policy().evaluate(tool);
        if (decision == PermissionPolicy.Decision.DENY) {
            return ledger.commitAndEmit(runId, call, ToolResult.error("Permission denied for tool: " + toolName), startNanos, emitter);
        }

        final Map<String, Object> parsedArgs;
        try {
            parsedArgs = parseArgsStrict(call.argumentsJson());
        } catch (Exception ex) {
            return ledger.commitAndEmit(runId, call,
                    ToolResult.error("Invalid JSON arguments for tool '" + toolName + "': " + ex.getMessage()),
                    startNanos, emitter);
        }

        boolean requiresApproval = decision == PermissionPolicy.Decision.REQUIRE_APPROVAL;
        boolean approvedForCurrentPolicy = Objects.equals(beforePolicy.generation(), sessionApprovedToolGenerations.get(toolName));
        if (requiresApproval && !approvedForCurrentPolicy) {
            ApprovalDecision.Handler handler = runtime.approvalHandler();
            if (handler == null) {
                return ledger.commitAndEmit(runId, call,
                        ToolResult.error("Tool '" + toolName + "' requires approval, but no ApprovalHandler is configured."),
                        startNanos, emitter);
            }
            String approvalId = UUID.randomUUID().toString();
            String reason = "Tool '" + toolName + "' requires user confirmation";
            emit(emitter, new AgentEvent.ApprovalRequested(
                    sessionId, runId, approvalId, call.id(), toolName, call.argumentsJson(), reason, Instant.now()));
            signal.throwIfAborted();

            ApprovalDecision.Request approvalReq = new ApprovalDecision.Request(
                    approvalId, sessionId, runId, call.id(), toolName, parsedArgs, reason);
            ApprovalDecision approval = invokeApprovalWithTimeout(handler, approvalReq, signal);
            signal.throwIfAborted();

            // Re-verify policy generation after waiting for human approval (fail closed on mid-wait policy switch).
            AgentSession.PolicyState afterPolicy = effectivePolicyState(policyStateSupplier);
            PermissionPolicy.Decision postDecision = afterPolicy.policy().evaluate(tool);
            if (afterPolicy.generation() != beforePolicy.generation() || postDecision == PermissionPolicy.Decision.DENY) {
                String policyMsg = "Permission policy changed while awaiting approval; tool '" + toolName + "' blocked.";
                emit(emitter, new AgentEvent.ApprovalResolved(
                        sessionId, runId, approvalId, toolName, false, policyMsg, Instant.now()));
                return ledger.commitAndEmit(runId, call, ToolResult.error(policyMsg), startNanos, emitter);
            }

            boolean approved = approval != null && approval.isApproved();
            if (approval != null && approval.kind() == ApprovalDecision.Kind.APPROVE_SESSION) {
                sessionApprovedToolGenerations.put(toolName, beforePolicy.generation());
                // Guard against concurrent policy mutation right between the check above and cache insertion.
                if (effectivePolicyState(policyStateSupplier).generation() != beforePolicy.generation()) {
                    sessionApprovedToolGenerations.remove(toolName, beforePolicy.generation());
                    String policyMsg = "Permission policy changed while awaiting approval; tool '" + toolName + "' blocked.";
                    emit(emitter, new AgentEvent.ApprovalResolved(
                            sessionId, runId, approvalId, toolName, false, policyMsg, Instant.now()));
                    return ledger.commitAndEmit(runId, call, ToolResult.error(policyMsg), startNanos, emitter);
                }
            }
            emit(emitter, new AgentEvent.ApprovalResolved(
                    sessionId, runId, approvalId, toolName, approved,
                    approval != null ? approval.reason() : null, Instant.now()));
            signal.throwIfAborted();

            if (!approved) {
                String rejectMsg = approval != null && approval.reason() != null ? approval.reason() : "Rejected by user";
                return ledger.commitAndEmit(runId, call, ToolResult.error("Approval rejected: " + rejectMsg), startNanos, emitter);
            }
        }

        Map<String, Map<String, Object>> projectedState =
                SessionProjector.project(runtime.sessionStore().getActiveBranch(sessionId)).state();

        // Finding 3 Check #1: verify policy right before invoking tool execution (after ApprovalResolved & projection I/O).
        String preExecPolicyError = verifyPolicyBeforeExecution(tool, beforePolicy, requiresApproval, policyStateSupplier);
        if (preExecPolicyError != null) {
            return ledger.commitAndEmit(runId, call, ToolResult.error(preExecPolicyError), startNanos, emitter);
        }

        Map<String, Object> attrs = new LinkedHashMap<>();
        if (inheritedAttributes != null && !inheritedAttributes.isEmpty()) {
            attrs.putAll(inheritedAttributes);
        }
        attrs.put("projectedState", projectedState);

        Duration effectiveTimeout = tool.timeout() != null ? tool.timeout() : runtime.toolTimeout();
        try (AbortSignal.Controller toolAbort = AbortSignal.createLinked(signal)) {
            ToolContext toolContext = new ToolContext(
                    sessionId,
                    runId,
                    call.id(),
                    principal,
                    toolAbort.signal(),
                    msg -> emit(emitter, new AgentEvent.ToolCallProgress(sessionId, runId, call.id(), toolName, msg, Instant.now())),
                    attrs
            );

            ToolResult result = invokeWithOptionalTimeout(
                    tool, toolContext, parsedArgs, effectiveTimeout, toolAbort, signal,
                    beforePolicy, requiresApproval, policyStateSupplier);
            // Commit completed tool's real ToolResult BEFORE checking signal.throwIfAborted() so we never discard completed work.
            ContentBlock.ToolResultBlock committed = ledger.commitAndEmit(runId, call, result, startNanos, emitter);
            signal.throwIfAborted();
            return committed;
        } catch (AbortSignal.AbortedException aborted) {
            if (signal.isAborted()) {
                throw aborted;
            }
            return ledger.commitAndEmit(runId, call,
                    ToolResult.error("Tool '" + toolName + "' aborted: " + aborted.getMessage()),
                    startNanos, emitter);
        } catch (Exception ex) {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            return ledger.commitAndEmit(runId, call,
                    ToolResult.error("Tool execution failed: " + ex.getMessage()),
                    startNanos, emitter);
        }
    }

    private ApprovalDecision invokeApprovalWithTimeout(ApprovalDecision.Handler handler,
                                                       ApprovalDecision.Request request,
                                                       AbortSignal parentSignal) {
        parentSignal.throwIfAborted();
        Duration timeout = runtime.approvalTimeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            Thread caller = Thread.currentThread();
            ReentrantLock interruptGate = new ReentrantLock();
            boolean[] active = {true};
            boolean[] interruptedByAbort = {false};
            try (AutoCloseable reg = parentSignal.onAbort(() -> {
                interruptGate.lock();
                try {
                    if (active[0]) {
                        interruptedByAbort[0] = true;
                        caller.interrupt();
                    }
                } finally {
                    interruptGate.unlock();
                }
            })) {
                ApprovalDecision decision = handler.requestApproval(request, parentSignal);
                parentSignal.throwIfAborted();
                return decision;
            } catch (AbortSignal.AbortedException ae) {
                throw ae;
            } catch (Exception ex) {
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval handler failed: " + ex.getMessage());
            } finally {
                interruptGate.lock();
                try {
                    active[0] = false;
                    if (interruptedByAbort[0]) {
                        Thread.interrupted();
                    }
                } finally {
                    interruptGate.unlock();
                }
            }
        }

        // Run timed HITL approval on an isolated virtual thread so it NEVER consumes or starves runtime.toolExecutor().
        try (AbortSignal.Controller approvalAbort = AbortSignal.createLinked(parentSignal)) {
            CompletableFuture<ApprovalDecision> future = new CompletableFuture<>();
            Thread approvalThread = APPROVAL_THREAD_FACTORY.newThread(() -> {
                try {
                    ApprovalDecision decision = handler.requestApproval(request, approvalAbort.signal());
                    future.complete(decision);
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
            try (AutoCloseable abortReg = parentSignal.onAbort(() -> {
                approvalAbort.abort(parentSignal.reason());
                approvalThread.interrupt();
                future.completeExceptionally(new AbortSignal.AbortedException(parentSignal.reason()));
            })) {
                if (parentSignal.isAborted()) {
                    approvalAbort.abort(parentSignal.reason());
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                approvalThread.start();
                if (parentSignal.isAborted()) {
                    approvalAbort.abort(parentSignal.reason());
                    approvalThread.interrupt();
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException te) {
                approvalAbort.abort("Approval timed out after " + timeout);
                approvalThread.interrupt();
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval timed out after " + timeout);
            } catch (CancellationException ce) {
                approvalAbort.abort("Approval cancelled");
                approvalThread.interrupt();
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval cancelled");
            } catch (InterruptedException ie) {
                approvalAbort.abort("Approval interrupted");
                approvalThread.interrupt();
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                Thread.currentThread().interrupt();
                return ApprovalDecision.reject("Approval interrupted");
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof AbortSignal.AbortedException ae) {
                    if (parentSignal.isAborted()) {
                        throw ae;
                    }
                    return ApprovalDecision.reject("Approval aborted: " + ae.getMessage());
                }
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval handler failed: " + (cause != null ? cause.getMessage() : ee.getMessage()));
            }
        } catch (AbortSignal.AbortedException ae) {
            throw ae;
        } catch (Exception ex) {
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return ApprovalDecision.reject("Approval handler failed: " + ex.getMessage());
        }
    }

    private ToolResult invokeWithOptionalTimeout(AgentTool tool,
                                                 ToolContext toolContext,
                                                 Map<String, Object> parsedArgs,
                                                 Duration effectiveTimeout,
                                                 AbortSignal.Controller toolAbort,
                                                 AbortSignal parentSignal,
                                                 AgentSession.PolicyState initialPolicy,
                                                 boolean approvedForInitialGeneration,
                                                 Supplier<AgentSession.PolicyState> policyStateSupplier) {
        parentSignal.throwIfAborted();
        if (effectiveTimeout == null || effectiveTimeout.isZero() || effectiveTimeout.isNegative()) {
            Thread caller = Thread.currentThread();
            ReentrantLock interruptGate = new ReentrantLock();
            boolean[] active = {true};
            boolean[] interruptedByAbort = {false};
            try (AutoCloseable reg = parentSignal.onAbort(() -> {
                interruptGate.lock();
                try {
                    if (active[0]) {
                        interruptedByAbort[0] = true;
                        caller.interrupt();
                    }
                } finally {
                    interruptGate.unlock();
                }
            })) {
                // Do NOT discard a returned ToolResult on abort; caller commits it first and checks abort after.
                return invokeToolChain(
                        new ToolInterceptor.Invocation(tool, toolContext, parsedArgs),
                        initialPolicy,
                        approvedForInitialGeneration,
                        policyStateSupplier);
            } catch (AbortSignal.AbortedException ae) {
                throw ae;
            } catch (RuntimeException re) {
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                throw re;
            } catch (Exception ex) {
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                throw new RuntimeException(ex);
            } finally {
                interruptGate.lock();
                try {
                    active[0] = false;
                    if (interruptedByAbort[0]) {
                        Thread.interrupted();
                    }
                } finally {
                    interruptGate.unlock();
                }
            }
        }

        String toolName = tool.spec().name();
        CompletableFuture<ToolResult> completion = new CompletableFuture<>();
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicReference<Future<?>> workerFutureRef = new AtomicReference<>();

        try (AutoCloseable abortReg = parentSignal.onAbort(() -> {
            toolAbort.abort(parentSignal.reason());
            Future<?> wf = workerFutureRef.get();
            if (wf != null) {
                wf.cancel(true);
            }
            if (done.compareAndSet(false, true)) {
                completion.completeExceptionally(new AbortSignal.AbortedException(parentSignal.reason()));
            }
        })) {
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            long timeoutNanos = effectiveTimeout.toNanos();
            long deadlineNanos = System.nanoTime() + timeoutNanos;
            Executor delayed = CompletableFuture.delayedExecutor(timeoutNanos, TimeUnit.NANOSECONDS);
            delayed.execute(() -> {
                if (!done.get() && done.compareAndSet(false, true)) {
                    if (parentSignal.isAborted()) {
                        toolAbort.abort(parentSignal.reason());
                        Future<?> wf = workerFutureRef.get();
                        if (wf != null) {
                            wf.cancel(true);
                        }
                        completion.completeExceptionally(new AbortSignal.AbortedException(parentSignal.reason()));
                        return;
                    }
                    String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
                    toolAbort.abort(timeoutMsg);
                    Future<?> wf = workerFutureRef.get();
                    if (wf != null) {
                        wf.cancel(true);
                    }
                    completion.complete(ToolResult.error(timeoutMsg));
                }
            });

            final Future<?> submitted;
            try {
                submitted = runtime.toolExecutor().submit(() -> {
                    try {
                        if (done.get()) {
                            return;
                        }
                        if (parentSignal.isAborted()) {
                            if (done.compareAndSet(false, true)) {
                                completion.completeExceptionally(new AbortSignal.AbortedException(parentSignal.reason()));
                            }
                            return;
                        }

                        ToolResult result = invokeToolChain(
                                new ToolInterceptor.Invocation(tool, toolContext, parsedArgs),
                                initialPolicy,
                                approvedForInitialGeneration,
                                policyStateSupplier);
                        if (done.compareAndSet(false, true)) {
                            completion.complete(result != null ? result : ToolResult.ok(""));
                        }
                    } catch (Throwable ex) {
                        if (done.compareAndSet(false, true)) {
                            completion.completeExceptionally(ex);
                        }
                    } finally {
                        if (parentSignal.isAborted() || toolAbort.signal().isAborted()) {
                            Thread.interrupted();
                        }
                    }
                });
            } catch (RejectedExecutionException rejected) {
                if (done.compareAndSet(false, true)) {
                    if (parentSignal.isAborted()) {
                        throw new AbortSignal.AbortedException(parentSignal.reason());
                    }
                    return ToolResult.error("Tool '" + toolName + "' rejected by executor: " + rejected.getMessage());
                }
                return completion.getNow(ToolResult.error("Tool '" + toolName + "' rejected by executor: " + rejected.getMessage()));
            }
            workerFutureRef.set(submitted);
            if (done.get() || parentSignal.isAborted()) {
                submitted.cancel(true);
            }
            long graceNanos = TimeUnit.SECONDS.toNanos(2);
            long remainingNanos = Math.max(1L, (deadlineNanos + graceNanos) - System.nanoTime());
            try {
                return completion.get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException te) {
                if (done.compareAndSet(false, true)) {
                    if (parentSignal.isAborted()) {
                        toolAbort.abort(parentSignal.reason());
                        submitted.cancel(true);
                        throw new AbortSignal.AbortedException(parentSignal.reason());
                    }
                    String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
                    toolAbort.abort(timeoutMsg);
                    submitted.cancel(true);
                    return ToolResult.error(timeoutMsg);
                }
                return completion.get(graceNanos, TimeUnit.NANOSECONDS);
            }
        } catch (TimeoutException te) {
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            String timeoutMsg = "Tool '" + toolName + "' timed out after " + effectiveTimeout;
            toolAbort.abort(timeoutMsg);
            Future<?> wf = workerFutureRef.get();
            if (wf != null) {
                wf.cancel(true);
            }
            return ToolResult.error(timeoutMsg);
        } catch (CancellationException ce) {
            Future<?> wf = workerFutureRef.get();
            if (wf != null) {
                wf.cancel(true);
            }
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return ToolResult.error("Tool '" + toolName + "' cancelled");
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof AbortSignal.AbortedException aborted) {
                throw aborted;
            }
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause);
        } catch (InterruptedException ie) {
            Future<?> wf = workerFutureRef.get();
            if (wf != null) {
                wf.cancel(true);
            }
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            Thread.currentThread().interrupt();
            return ToolResult.error("Tool '" + toolName + "' interrupted");
        } catch (AbortSignal.AbortedException ae) {
            throw ae;
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private String verifyPolicyBeforeExecution(AgentTool tool,
                                               AgentSession.PolicyState initialPolicy,
                                               boolean approvedForInitialGeneration,
                                               Supplier<AgentSession.PolicyState> policyStateSupplier) {
        AgentSession.PolicyState current = effectivePolicyState(policyStateSupplier);
        if (current.generation() == initialPolicy.generation()) {
            return null;
        }
        if (approvedForInitialGeneration) {
            return "Permission policy changed before tool execution; tool '" + tool.spec().name() + "' blocked.";
        }
        if (current.policy().evaluate(tool) == PermissionPolicy.Decision.ALLOW) {
            return null;
        }
        return "Permission policy changed before tool execution; tool '" + tool.spec().name() + "' blocked.";
    }

    private ToolResult invokeToolChain(ToolInterceptor.Invocation invocation,
                                       AgentSession.PolicyState initialPolicy,
                                       boolean approvedForInitialGeneration,
                                       Supplier<AgentSession.PolicyState> policyStateSupplier) {
        ToolInterceptor.Chain terminal = inv -> {
            // Finding 3 Check #2: verify policy right before inv.tool().execute(...) after queue wait & interceptors.
            String blockedMsg = verifyPolicyBeforeExecution(
                    inv.tool(), initialPolicy, approvedForInitialGeneration, policyStateSupplier);
            if (blockedMsg != null) {
                return ToolResult.error(blockedMsg);
            }
            return inv.tool().execute(inv.context(), inv.arguments());
        };
        List<ToolInterceptor> interceptors = runtime.toolInterceptors();
        ToolInterceptor.Chain chain = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            ToolInterceptor.Chain next = chain;
            chain = inv -> interceptor.intercept(inv, next);
        }
        return chain.proceed(invocation);
    }

    private final class BatchResultLedger {
        private final ReentrantLock stateLock = new ReentrantLock();
        private final ReentrantReadWriteLock emitGate = new ReentrantReadWriteLock();
        private final Map<String, ContentBlock.ToolResultBlock> byCallId = new ConcurrentHashMap<>();
        private boolean closed;

        ContentBlock.ToolResultBlock commitAndEmit(String runId,
                                                   ContentBlock.ToolCallBlock call,
                                                   ToolResult rawResult,
                                                   long startNanos,
                                                   Consumer<AgentEvent> emitter) {
            ToolResult result = rawResult != null ? rawResult : ToolResult.ok("");
            ContentBlock.ToolResultBlock resultBlock = new ContentBlock.ToolResultBlock(
                    call.id(), call.name(), result.content(), result.isError());
            emitGate.readLock().lock();
            try {
                AgentEvent.StateDelta stateDeltaEvent = null;
                AgentEvent.ToolCallFinished finishedEvent;
                stateLock.lock();
                try {
                    if (closed) {
                        return null;
                    }
                    if (byCallId.putIfAbsent(call.id(), resultBlock) != null) {
                        return byCallId.get(call.id());
                    }
                    if (result.hasStateDelta()) {
                        String ns = result.stateNamespace() != null ? result.stateNamespace() : "default";
                        appendStatePatch(ns, result.stateDelta());
                        stateDeltaEvent = new AgentEvent.StateDelta(
                                sessionId, runId, ns, result.stateDelta(), Instant.now());
                    }
                    long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                    String preview = truncate(result.plainText(), 240);
                    finishedEvent = new AgentEvent.ToolCallFinished(
                            sessionId, runId, call.id(), call.name(), preview, result.isError(),
                            durationMs, result.details(), Instant.now());
                } finally {
                    stateLock.unlock();
                }

                // Emit outside stateLock so slow subscribers never block other parallel tool workers,
                // while emitGate.readLock() prevents closeAndPersistAborted from returning until done.
                if (stateDeltaEvent != null) {
                    emit(emitter, stateDeltaEvent);
                }
                emit(emitter, finishedEvent);
                return resultBlock;
            } finally {
                emitGate.readLock().unlock();
            }
        }

        void recordSkipped(ContentBlock.ToolCallBlock call) {
            stateLock.lock();
            try {
                if (!closed) {
                    byCallId.putIfAbsent(call.id(), skippedResult(call));
                }
            } finally {
                stateLock.unlock();
            }
        }

        void closeAndPersistAborted(List<ContentBlock.ToolCallBlock> calls) {
            stateLock.lock();
            try {
                if (closed) {
                    return;
                }
                closed = true;
                persistPartialAbortedBatch(calls, byCallId);
            } finally {
                stateLock.unlock();
            }
            if (emitGate.getReadHoldCount() == 0) {
                emitGate.writeLock().lock();
                emitGate.writeLock().unlock();
            }
        }

        List<ContentBlock.ToolResultBlock> snapshotOrdered(List<ContentBlock.ToolCallBlock> calls) {
            stateLock.lock();
            try {
                closed = true;
                return orderResults(calls, byCallId);
            } finally {
                stateLock.unlock();
            }
        }
    }

    private record PendingParallelCall(
            CompletableFuture<ContentBlock.ToolResultBlock> completion,
            ContentBlock.ToolCallBlock call,
            String toolName,
            Duration effectiveTimeout,
            long startNanos,
            boolean hasPositiveTimeout,
            long deadlineNanos,
            AtomicBoolean done,
            AbortSignal.Controller toolAbort,
            AtomicReference<Future<?>> workerFutureRef
    ) {}

    private record PreparedParallelCall(
            ContentBlock.ToolCallBlock call,
            AgentTool tool,
            AgentSession.PolicyState beforePolicy,
            Map<String, Object> parsedArgs,
            long startNanos
    ) {}

    private ContentBlock.ToolResultBlock skippedResult(ContentBlock.ToolCallBlock call) {
        return ContentBlock.ToolResultBlock.text(
                call.id(),
                call.name(),
                "Skipped because user sent a steering instruction mid-turn.",
                true
        );
    }

    private void recordCompactionIfApplied(String runId,
                                           ContextPipeline.PreparedContext prepared,
                                           AbortSignal signal,
                                           Consumer<AgentEvent> emitter) {
        if (!prepared.compacted()) {
            return;
        }
        signal.throwIfAborted();
        SessionStore store = runtime.sessionStore();
        store.appendToLeaf(sessionId, parentId -> new SessionEntry.CompactionEntry(
                UUID.randomUUID().toString(),
                parentId,
                Instant.now(),
                prepared.compactionSummary() != null ? prepared.compactionSummary() : "",
                prepared.firstKeptEntryId(),
                prepared.messagesBefore(),
                Map.of("messagesAfter", prepared.messagesAfter())
        ));
        emit(emitter, new AgentEvent.CompactionApplied(
                sessionId, runId, prepared.messagesBefore(), prepared.messagesAfter(), Instant.now()));
    }

    private void appendMessage(Message message) {
        runtime.sessionStore().appendToLeaf(sessionId, parentId -> new SessionEntry.MessageEntry(
                UUID.randomUUID().toString(), parentId, Instant.now(), message));
    }

    private void appendStatePatch(String namespace, Map<String, Object> patch) {
        runtime.sessionStore().appendToLeaf(sessionId, parentId -> new SessionEntry.StatePatchEntry(
                UUID.randomUUID().toString(), parentId, Instant.now(), namespace, patch));
    }

    private static String drainQueueMerged(Queue<String> queue) {
        List<String> items = new ArrayList<>();
        String item;
        while ((item = queue.poll()) != null) {
            if (!item.isBlank()) {
                items.add(item);
            }
        }
        return items.isEmpty() ? null : String.join("\n", items);
    }

    private static Map<String, Object> parseArgsStrict(String json) throws Exception {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        JsonNode node = MAPPER.readTree(json);
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Arguments must be a JSON object");
        }
        return MAPPER.convertValue(node, MAP_TYPE);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s == null ? "" : s;
        }
        return s.substring(0, max) + "...";
    }

    private static void emit(Consumer<AgentEvent> emitter, AgentEvent event) {
        if (emitter != null) {
            try {
                emitter.accept(event);
            } catch (RuntimeException ex) {
                LOG.warn("Event emitter threw exception while handling {}: {}",
                        event.getClass().getSimpleName(), ex.getMessage(), ex);
            }
        }
    }

    private AgentSession.PolicyState effectivePolicyState(Supplier<AgentSession.PolicyState> policyStateSupplier) {
        AgentSession.PolicyState state = policyStateSupplier != null ? policyStateSupplier.get() : null;
        return state != null ? state : new AgentSession.PolicyState(0L, runtime.permissionPolicy());
    }

    private record ToolBatchOutcome(List<ContentBlock.ToolResultBlock> results, String steeringText, int skippedCount) {}
}
