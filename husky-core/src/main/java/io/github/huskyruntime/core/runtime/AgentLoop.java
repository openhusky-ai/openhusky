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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Pure Java 21 Virtual-Thread Agent Loop.
 *
 * <p>Combines pi-agent-core's Steering &amp; Follow-up queues with dsh's append-only session log
 * and typed waterfall interceptors — with zero graph-engine or reactive-streams boilerplate.</p>
 */
final class AgentLoop {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final ExecutorService TOOL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final Set<String> sessionApprovedTools = ConcurrentHashMap.newKeySet();

    AgentLoop(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
    }

    void clearSessionApprovedTools() {
        sessionApprovedTools.clear();
    }

    RunResult run(Message.UserMessage initialUserMessage,
                  Supplier<ModelSpec> modelSupplier,
                  Supplier<LlmClient> clientSupplier,
                  Supplier<ReasoningEffort> effortSupplier,
                  Supplier<PermissionPolicy> permissionPolicySupplier,
                  Queue<String> steeringQueue,
                  Queue<String> followUpQueue,
                  AbortSignal signal,
                  Map<String, Object> inheritedAttributes,
                  Consumer<AgentEvent> emitter) {
        String runId = UUID.randomUUID().toString();
        Instant runStartedAt = Instant.now();
        emit(emitter, new AgentEvent.RunStarted(sessionId, runId, runStartedAt));

        TokenUsage totalUsage = TokenUsage.ZERO;
        Message.AssistantMessage lastAssistant = null;
        StopReason finalStopReason = StopReason.END_TURN;
        int turnsExecuted = 0;
        int totalSteps = 0;

        Message.UserMessage nextTurnMessage = initialUserMessage;
        try {
            while (nextTurnMessage != null) {
                signal.throwIfAborted();
                turnsExecuted++;
                int turnIndex = turnsExecuted;
                emit(emitter, new AgentEvent.TurnStarted(sessionId, runId, turnIndex, nextTurnMessage.plainText(), Instant.now()));
                appendMessage(nextTurnMessage);

                TokenUsage turnUsage = TokenUsage.ZERO;
                int stepInTurn = 0;
                boolean budgetExhausted = false;

                while (true) {
                    signal.throwIfAborted();
                    stepInTurn++;
                    boolean exhausted = isBudgetExhausted(totalUsage, runStartedAt);
                    if (stepInTurn > runtime.maxStepsPerTurn() || exhausted) {
                        finalStopReason = StopReason.MAX_TOKENS;
                        budgetExhausted = exhausted;
                        break;
                    }
                    totalSteps++;

                    emit(emitter, new AgentEvent.StepStarted(sessionId, runId, totalSteps, Instant.now()));

                    ChatResponse response = executeModelStep(
                            runId, totalSteps, modelSupplier.get(), clientSupplier.get(), effortSupplier.get(),
                            permissionPolicySupplier, signal, emitter);
                    lastAssistant = response.message();
                    turnUsage = turnUsage.plus(response.usage());
                    totalUsage = totalUsage.plus(response.usage());
                    finalStopReason = response.stopReason();
                    appendMessage(lastAssistant);

                    List<ContentBlock.ToolCallBlock> toolCalls = lastAssistant.toolCalls();
                    if (toolCalls.isEmpty()) {
                        String lateSteering = drainQueueMerged(steeringQueue);
                        if (lateSteering != null) {
                            emit(emitter, new AgentEvent.SteeringApplied(sessionId, runId, lateSteering, 0, Instant.now()));
                            appendMessage(Message.UserMessage.of(lateSteering, Map.of("steering", true)));
                            continue;
                        }
                        break;
                    }

                    ToolBatchOutcome batchOutcome = executeToolBatch(
                            runId, toolCalls, permissionPolicySupplier, steeringQueue, signal, inheritedAttributes, emitter);
                    appendMessage(Message.ToolMessage.of(batchOutcome.results()));

                    if (batchOutcome.steeringText() != null) {
                        emit(emitter, new AgentEvent.SteeringApplied(
                                sessionId, runId, batchOutcome.steeringText(), batchOutcome.skippedCount(), Instant.now()));
                        appendMessage(Message.UserMessage.of(batchOutcome.steeringText(), Map.of("steering", true)));
                    }
                }

                emit(emitter, new AgentEvent.TurnFinished(sessionId, runId, turnIndex, lastAssistant, turnUsage, Instant.now()));
                if (budgetExhausted) {
                    nextTurnMessage = null;
                } else {
                    String nextPrompt = followUpQueue.poll();
                    nextTurnMessage = nextPrompt != null ? Message.UserMessage.of(nextPrompt) : null;
                }
            }

            emit(emitter, new AgentEvent.RunFinished(sessionId, runId, finalStopReason, totalUsage, Instant.now()));
            return new RunResult(sessionId, runId, lastAssistant, finalStopReason, totalUsage, turnsExecuted, totalSteps);
        } catch (AbortSignal.AbortedException aborted) {
            emit(emitter, new AgentEvent.RunFinished(sessionId, runId, StopReason.ABORTED, totalUsage, Instant.now()));
            return new RunResult(sessionId, runId, lastAssistant, StopReason.ABORTED, totalUsage, turnsExecuted, totalSteps);
        } catch (Exception ex) {
            emit(emitter, new AgentEvent.RunError(sessionId, runId, ex.getMessage(), ex, Instant.now()));
            emit(emitter, new AgentEvent.RunFinished(sessionId, runId, StopReason.ERROR, totalUsage, Instant.now()));
            throw ex;
        }
    }

    private boolean isBudgetExhausted(TokenUsage totalUsage, Instant runStartedAt) {
        if (runtime.maxTotalTokensPerRun() > 0 && totalUsage.totalTokens() >= runtime.maxTotalTokensPerRun()) {
            return true;
        }
        Duration maxDuration = runtime.maxRunDuration();
        if (maxDuration != null && !maxDuration.isZero() && !maxDuration.isNegative()) {
            return Duration.between(runStartedAt, Instant.now()).compareTo(maxDuration) >= 0;
        }
        return false;
    }

    private ChatResponse executeModelStep(String runId,
                                          int stepIndex,
                                          ModelSpec model,
                                          LlmClient llmClient,
                                          ReasoningEffort effort,
                                          Supplier<PermissionPolicy> permissionPolicySupplier,
                                          AbortSignal signal,
                                          Consumer<AgentEvent> emitter) {
        SessionStore store = runtime.sessionStore();
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        SessionProjection projection = SessionProjector.project(branch);

        ContextPipeline.PreparedContext prepared = runtime.contextPipeline().prepareBranch(branch, model, false);
        recordCompactionIfApplied(runId, prepared, emitter);

        ChatRequest request = buildChatRequest(model, effort, permissionPolicySupplier, projection.state(), prepared.messages());
        try {
            return invokeStepChain(runId, stepIndex, llmClient, request, signal, emitter);
        } catch (ContextOverflowException overflow) {
            ContextPipeline.PreparedContext emergency = runtime.contextPipeline().prepareBranch(branch, model, true);
            if (!emergency.compacted()) {
                throw overflow;
            }
            recordCompactionIfApplied(runId, emergency, emitter);
            ChatRequest retriedRequest = buildChatRequest(model, effort, permissionPolicySupplier, projection.state(), emergency.messages());
            return invokeStepChain(runId, stepIndex, llmClient, retriedRequest, signal, emitter);
        }
    }

    private ChatRequest buildChatRequest(ModelSpec model,
                                         ReasoningEffort effort,
                                         Supplier<PermissionPolicy> permissionPolicySupplier,
                                         Map<String, Map<String, Object>> state,
                                         List<Message> messages) {
        PermissionPolicy policy = effectivePolicy(permissionPolicySupplier);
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
        java.util.concurrent.atomic.AtomicLong attemptStartNanos = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
        java.util.concurrent.atomic.AtomicLong firstOutputNanos = new java.util.concurrent.atomic.AtomicLong(0L);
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
        ChatResponse response = chain.proceed(new StepInterceptor.Context(sessionId, runId, stepIndex, request));
        long endNanos = System.nanoTime();
        long firstNanos = firstOutputNanos.get();
        long startNanos = attemptStartNanos.get();
        long generationMs = Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                endNanos - (firstNanos > 0L ? firstNanos : startNanos)));
        long totalMs = Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos));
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
                                              Supplier<PermissionPolicy> permissionPolicySupplier,
                                              Queue<String> steeringQueue,
                                              AbortSignal signal,
                                              Map<String, Object> inheritedAttributes,
                                              Consumer<AgentEvent> emitter) {
        List<ContentBlock.ToolResultBlock> results = new ArrayList<>(calls.size());

        PermissionPolicy batchPolicy = effectivePolicy(permissionPolicySupplier);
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

        if (!parallelSafe.isEmpty()) {
            try (ExecutorService vthreads = Executors.newVirtualThreadPerTaskExecutor()) {
                List<CompletableFuture<ContentBlock.ToolResultBlock>> futures = parallelSafe.stream()
                        .map(call -> CompletableFuture.supplyAsync(
                                () -> executeSingleTool(runId, call, permissionPolicySupplier, signal, inheritedAttributes, emitter), vthreads))
                        .toList();
                for (CompletableFuture<ContentBlock.ToolResultBlock> future : futures) {
                    try {
                        results.add(future.join());
                    } catch (CompletionException ce) {
                        if (ce.getCause() instanceof AbortSignal.AbortedException ae) {
                            throw ae;
                        }
                        if (ce.getCause() instanceof RuntimeException re) {
                            throw re;
                        }
                        throw ce;
                    }
                }
            }
        }

        String steering = drainQueueMerged(steeringQueue);
        int skipped = 0;
        if (steering != null && !sequential.isEmpty()) {
            for (ContentBlock.ToolCallBlock call : sequential) {
                results.add(skippedResult(call));
                skipped++;
            }
            return new ToolBatchOutcome(results, steering, skipped);
        }

        for (int i = 0; i < sequential.size(); i++) {
            signal.throwIfAborted();
            if (i > 0) {
                String midSteering = drainQueueMerged(steeringQueue);
                if (midSteering != null) {
                    for (int j = i; j < sequential.size(); j++) {
                        results.add(skippedResult(sequential.get(j)));
                        skipped++;
                    }
                    return new ToolBatchOutcome(results, midSteering, skipped);
                }
            }
            results.add(executeSingleTool(runId, sequential.get(i), permissionPolicySupplier, signal, inheritedAttributes, emitter));
        }

        if (steering == null) {
            steering = drainQueueMerged(steeringQueue);
        }
        return new ToolBatchOutcome(results, steering, skipped);
    }

    private ContentBlock.ToolResultBlock executeSingleTool(String runId,
                                                           ContentBlock.ToolCallBlock call,
                                                           Supplier<PermissionPolicy> permissionPolicySupplier,
                                                           AbortSignal signal,
                                                           Map<String, Object> inheritedAttributes,
                                                           Consumer<AgentEvent> emitter) {
        long startNanos = System.nanoTime();
        String toolName = call.name();
        emit(emitter, new AgentEvent.ToolCallStarted(sessionId, runId, call.id(), toolName, call.argumentsJson(), Instant.now()));

        AgentTool tool = runtime.tools().get(toolName);
        if (tool == null) {
            return finishTool(runId, call, ToolResult.error("Unknown tool: " + toolName), startNanos, emitter);
        }

        PermissionPolicy.Decision decision = effectivePolicy(permissionPolicySupplier).evaluate(tool);
        if (decision == PermissionPolicy.Decision.DENY) {
            return finishTool(runId, call, ToolResult.error("Permission denied for tool: " + toolName), startNanos, emitter);
        }

        final Map<String, Object> parsedArgs;
        try {
            parsedArgs = parseArgsStrict(call.argumentsJson());
        } catch (Exception ex) {
            return finishTool(runId, call,
                    ToolResult.error("Invalid JSON arguments for tool '" + toolName + "': " + ex.getMessage()),
                    startNanos, emitter);
        }

        if (decision == PermissionPolicy.Decision.REQUIRE_APPROVAL && !sessionApprovedTools.contains(toolName)) {
            ApprovalDecision.Handler handler = runtime.approvalHandler();
            if (handler == null) {
                return finishTool(runId, call,
                        ToolResult.error("Tool '" + toolName + "' requires approval, but no ApprovalHandler is configured."),
                        startNanos, emitter);
            }
            String approvalId = UUID.randomUUID().toString();
            String reason = "Tool '" + toolName + "' requires user confirmation";
            emit(emitter, new AgentEvent.ApprovalRequested(
                    sessionId, runId, approvalId, call.id(), toolName, call.argumentsJson(), reason, Instant.now()));

            ApprovalDecision approval = handler.requestApproval(new ApprovalDecision.Request(
                    approvalId, sessionId, runId, call.id(), toolName, parsedArgs, reason));
            boolean approved = approval != null && approval.isApproved();
            if (approval != null && approval.kind() == ApprovalDecision.Kind.APPROVE_SESSION) {
                sessionApprovedTools.add(toolName);
            }
            emit(emitter, new AgentEvent.ApprovalResolved(
                    sessionId, runId, approvalId, toolName, approved,
                    approval != null ? approval.reason() : null, Instant.now()));

            if (!approved) {
                String rejectMsg = approval != null && approval.reason() != null ? approval.reason() : "Rejected by user";
                return finishTool(runId, call, ToolResult.error("Approval rejected: " + rejectMsg), startNanos, emitter);
            }
        }

        Map<String, Map<String, Object>> projectedState =
                SessionProjector.project(runtime.sessionStore().getActiveBranch(sessionId)).state();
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

            ToolResult result = invokeWithOptionalTimeout(tool, toolContext, parsedArgs, effectiveTimeout, toolAbort, signal);
            if (result == null) {
                result = ToolResult.ok("");
            }
            if (result.hasStateDelta()) {
                String ns = result.stateNamespace() != null ? result.stateNamespace() : "default";
                appendStatePatch(ns, result.stateDelta());
                emit(emitter, new AgentEvent.StateDelta(sessionId, runId, ns, result.stateDelta(), Instant.now()));
            }
            return finishTool(runId, call, result, startNanos, emitter);
        } catch (AbortSignal.AbortedException aborted) {
            if (signal.isAborted()) {
                throw aborted;
            }
            return finishTool(runId, call,
                    ToolResult.error("Tool '" + toolName + "' aborted: " + aborted.getMessage()),
                    startNanos, emitter);
        } catch (Exception ex) {
            return finishTool(runId, call, ToolResult.error("Tool execution failed: " + ex.getMessage()), startNanos, emitter);
        }
    }

    private ToolResult invokeWithOptionalTimeout(AgentTool tool,
                                                 ToolContext toolContext,
                                                 Map<String, Object> parsedArgs,
                                                 Duration effectiveTimeout,
                                                 AbortSignal.Controller toolAbort,
                                                 AbortSignal parentSignal) {
        if (effectiveTimeout == null || effectiveTimeout.isZero() || effectiveTimeout.isNegative()) {
            return invokeToolChain(new ToolInterceptor.Invocation(tool, toolContext, parsedArgs));
        }

        String toolName = tool.spec().name();
        Future<ToolResult> future = TOOL_EXECUTOR.submit(() ->
                invokeToolChain(new ToolInterceptor.Invocation(tool, toolContext, parsedArgs)));
        try {
            return future.get(effectiveTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException te) {
            toolAbort.abort("Tool '" + toolName + "' timed out after " + effectiveTimeout);
            future.cancel(true);
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return ToolResult.error("Tool '" + toolName + "' timed out after " + effectiveTimeout);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof AbortSignal.AbortedException aborted) {
                throw aborted;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return ToolResult.error("Tool '" + toolName + "' interrupted");
        }
    }

    private ToolResult invokeToolChain(ToolInterceptor.Invocation invocation) {
        ToolInterceptor.Chain terminal = inv -> inv.tool().execute(inv.context(), inv.arguments());
        List<ToolInterceptor> interceptors = runtime.toolInterceptors();
        ToolInterceptor.Chain chain = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            ToolInterceptor.Chain next = chain;
            chain = inv -> interceptor.intercept(inv, next);
        }
        return chain.proceed(invocation);
    }

    private ContentBlock.ToolResultBlock finishTool(String runId,
                                                    ContentBlock.ToolCallBlock call,
                                                    ToolResult result,
                                                    long startNanos,
                                                    Consumer<AgentEvent> emitter) {
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
        String preview = truncate(result.plainText(), 240);
        emit(emitter, new AgentEvent.ToolCallFinished(
                sessionId, runId, call.id(), call.name(), preview, result.isError(), durationMs, result.details(), Instant.now()));
        return new ContentBlock.ToolResultBlock(call.id(), call.name(), result.content(), result.isError());
    }

    private ContentBlock.ToolResultBlock skippedResult(ContentBlock.ToolCallBlock call) {
        return ContentBlock.ToolResultBlock.text(
                call.id(),
                call.name(),
                "Skipped because user sent a steering instruction mid-turn.",
                true
        );
    }

    private void recordCompactionIfApplied(String runId, ContextPipeline.PreparedContext prepared, Consumer<AgentEvent> emitter) {
        if (!prepared.compacted()) {
            return;
        }
        SessionStore store = runtime.sessionStore();
        String parentId = store.currentLeafId(sessionId).orElse(null);
        store.append(sessionId, new SessionEntry.CompactionEntry(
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
        SessionStore store = runtime.sessionStore();
        String parentId = store.currentLeafId(sessionId).orElse(null);
        store.append(sessionId, new SessionEntry.MessageEntry(
                UUID.randomUUID().toString(), parentId, Instant.now(), message));
    }

    private void appendStatePatch(String namespace, Map<String, Object> patch) {
        SessionStore store = runtime.sessionStore();
        String parentId = store.currentLeafId(sessionId).orElse(null);
        store.append(sessionId, new SessionEntry.StatePatchEntry(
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
            emitter.accept(event);
        }
    }

    private PermissionPolicy effectivePolicy(Supplier<PermissionPolicy> permissionPolicySupplier) {
        PermissionPolicy policy = permissionPolicySupplier != null ? permissionPolicySupplier.get() : null;
        return policy != null ? policy : runtime.permissionPolicy();
    }

    private record ToolBatchOutcome(List<ContentBlock.ToolResultBlock> results, String steeringText, int skippedCount) {}
}
