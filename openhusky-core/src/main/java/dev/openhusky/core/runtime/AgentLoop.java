package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.ContextOverflowException;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final ToolInvocationRunner toolRunner;
    private final ToolBatchExecutor toolBatchExecutor;

    AgentLoop(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
        this.toolRunner = new ToolInvocationRunner(runtime, sessionId, principal);
        this.toolBatchExecutor = new ToolBatchExecutor(
                runtime, sessionId, principal, toolRunner, this::appendMessage, this::appendStatePatch);
    }

    void clearSessionApprovedTools() {
        toolRunner.clearSessionApprovedTools();
    }

    record StructuredOutputTask<T>(
            StructuredOutputCodec<T> codec,
            int maxValidationRetries
    ) {
        ResponseFormat responseFormat() {
            return codec.responseFormat();
        }

        T decode(String rawText) {
            return codec.decode(rawText);
        }
    }

    record StructuredLoopOutcome<T>(
            RunResult runResult,
            T value,
            boolean hasValue,
            Throwable validationError
    ) {}

    RunResult run(Message.UserMessage initialUserMessage,
                  EffectiveRunConfig runConfig,
                  Queue<String> steeringQueue,
                  Queue<String> followUpQueue,
                  AbortSignal signal,
                  Map<String, Object> inheritedAttributes,
                  Consumer<AgentEvent> emitter) {
        return runInternal(initialUserMessage, runConfig,
                steeringQueue, followUpQueue, signal, inheritedAttributes, emitter, null).runResult();
    }

    <T> StructuredLoopOutcome<T> runStructured(Message.UserMessage initialUserMessage,
                                               EffectiveRunConfig runConfig,
                                               Queue<String> steeringQueue,
                                               Queue<String> followUpQueue,
                                               AbortSignal signal,
                                               Map<String, Object> inheritedAttributes,
                                               Consumer<AgentEvent> emitter,
                                               StructuredOutputTask<T> structuredTask) {
        return runInternal(initialUserMessage, runConfig,
                steeringQueue, followUpQueue, signal, inheritedAttributes, emitter, structuredTask);
    }

    private <T> StructuredLoopOutcome<T> runInternal(Message.UserMessage initialUserMessage,
                                                     EffectiveRunConfig runConfig,
                                                     Queue<String> steeringQueue,
                                                     Queue<String> followUpQueue,
                                                     AbortSignal signal,
                                                     Map<String, Object> inheritedAttributes,
                                                     Consumer<AgentEvent> emitter,
                                                     StructuredOutputTask<T> structuredTask) {
        String runId = UUID.randomUUID().toString();
        Instant runStartedAt = Instant.now();
        long runStartedNanos = System.nanoTime();

        TokenUsage totalUsage = TokenUsage.ZERO;
        Message.AssistantMessage lastAssistant = null;
        StopReason finalStopReason = StopReason.END_TURN;
        RunTerminationReason terminationReason = RunTerminationReason.COMPLETED;
        int turnsExecuted = 0;
        int totalSteps = 0;
        int validationRetriesUsed = 0;
        T structuredValue = null;
        boolean hasStructuredValue = false;
        Throwable structuredError = null;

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
                boolean forceFinalizationNoTools = false;

                while (true) {
                    signal.throwIfAborted();
                    stepInTurn++;
                    RunTerminationReason budgetStop = checkBudgetExhausted(totalUsage, runStartedAt, runConfig);
                    if (budgetStop != null) {
                        finalStopReason = StopReason.MAX_TOKENS;
                        terminationReason = budgetStop;
                        stopRunForBudget = true;
                        break;
                    }
                    if (stepInTurn > runConfig.maxStepsPerTurn()) {
                        finalStopReason = StopReason.MAX_TOKENS;
                        terminationReason = RunTerminationReason.MAX_STEPS;
                        break;
                    }
                    totalSteps++;

                    emit(emitter, new AgentEvent.StepStarted(sessionId, runId, totalSteps, Instant.now()));

                    // Snapshot (model, client, effort) atomically once for the entire step.
                    AgentSession.ModelBinding binding = runConfig.modelBindingSupplier().get();
                    ResponseFormat responseFormat = structuredTask != null ? structuredTask.responseFormat() : null;
                    ChatResponse response = executeModelStep(
                            runId, totalSteps, binding, runConfig,
                            forceFinalizationNoTools, responseFormat, signal, emitter);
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
                        if (structuredTask != null && followUpQueue.isEmpty()) {
                            try {
                                structuredValue = structuredTask.decode(lastAssistant.plainText());
                                hasStructuredValue = true;
                                structuredError = null;
                                break;
                            } catch (RuntimeException validationEx) {
                                structuredError = validationEx;
                                if (finalStopReason != StopReason.MAX_TOKENS
                                        && validationRetriesUsed < structuredTask.maxValidationRetries()) {
                                    validationRetriesUsed++;
                                    forceFinalizationNoTools = true;
                                    appendMessage(Message.UserMessage.of(
                                            buildStructuredRetryPrompt(validationEx),
                                            Map.of("structuredOutputRetry", true)));
                                    continue;
                                }
                            }
                        }
                        break;
                    }

                    ToolBatchExecutor.ToolBatchOutcome batchOutcome = toolBatchExecutor.executeToolBatch(
                            runId, toolCalls, runConfig, steeringQueue, signal, inheritedAttributes, emitter);
                    appendMessage(new Message.ToolMessage(List.copyOf(batchOutcome.results()), batchOutcome.metadata()));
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

            long durationMs = elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, finalStopReason, terminationReason, totalUsage, durationMs, Instant.now()));
            RunResult runResult = new RunResult(
                    sessionId, runId, lastAssistant, finalStopReason, terminationReason,
                    totalUsage, turnsExecuted, totalSteps, durationMs);
            return new StructuredLoopOutcome<>(runResult, structuredValue, hasStructuredValue, structuredError);
        } catch (AbortSignal.AbortedException aborted) {
            long durationMs = elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ABORTED, RunTerminationReason.ABORTED, totalUsage, durationMs, Instant.now()));
            RunResult abortedResult = new RunResult(
                    sessionId, runId, lastAssistant, StopReason.ABORTED, RunTerminationReason.ABORTED,
                    totalUsage, turnsExecuted, totalSteps, durationMs);
            return new StructuredLoopOutcome<>(abortedResult, null, false, aborted);
        } catch (Exception ex) {
            long durationMs = elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunError(sessionId, runId, ex.getMessage(), ex, Instant.now()));
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ERROR, RunTerminationReason.ERROR, totalUsage, durationMs, Instant.now()));
            throw ex;
        }
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    private static String buildStructuredRetryPrompt(RuntimeException validationEx) {
        String reason = validationEx.getMessage() != null ? validationEx.getMessage() : validationEx.getClass().getSimpleName();
        if (reason.length() > 500) {
            reason = reason.substring(0, 500);
        }
        return "Your previous response did not match the required JSON schema: " + reason
                + "\nRespond ONLY with valid JSON matching the schema. Do not include markdown fences or commentary.";
    }

    private static RunTerminationReason checkBudgetExhausted(TokenUsage totalUsage,
                                                             Instant runStartedAt,
                                                             EffectiveRunConfig runConfig) {
        if (runConfig.maxTotalTokensPerRun() > 0 && totalUsage.totalTokens() >= runConfig.maxTotalTokensPerRun()) {
            return RunTerminationReason.TOKEN_BUDGET_EXHAUSTED;
        }
        Duration maxDuration = runConfig.maxRunDuration();
        if (maxDuration != null && !maxDuration.isZero() && !maxDuration.isNegative()
                && Duration.between(runStartedAt, Instant.now()).compareTo(maxDuration) >= 0) {
            return RunTerminationReason.DURATION_BUDGET_EXHAUSTED;
        }
        return null;
    }

    private ChatResponse executeModelStep(String runId,
                                          int stepIndex,
                                          AgentSession.ModelBinding binding,
                                          EffectiveRunConfig runConfig,
                                          boolean forceNoTools,
                                          ResponseFormat responseFormat,
                                          AbortSignal signal,
                                          Consumer<AgentEvent> emitter) {
        signal.throwIfAborted();
        SessionStore store = runtime.sessionStore();
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        SessionProjection projection = SessionProjector.project(branch);

        ModelSpec model = binding.model();
        LlmClient llmClient = binding.client();
        ReasoningEffort effort = binding.reasoningEffort();
        ContextPipeline pipeline = runConfig.contextPipeline();

        ContextPipeline.PreparedContext prepared = pipeline
                .prepareBranch(branch, model, llmClient, ContextPipeline.CompactionMode.PROACTIVE, signal);
        signal.throwIfAborted();
        recordCompactionIfApplied(runId, prepared, signal, emitter);

        ChatRequest request = buildChatRequest(
                model, effort, runConfig, projection.state(), prepared.messages(), forceNoTools, responseFormat);
        try {
            return invokeStepChain(runId, stepIndex, llmClient, request, signal, emitter);
        } catch (ContextOverflowException overflow) {
            signal.throwIfAborted();
            List<SessionEntry> emergencyBranch = prepared.compacted() ? store.getActiveBranch(sessionId) : branch;
            ContextPipeline.PreparedContext emergency = pipeline
                    .prepareBranch(emergencyBranch, model, llmClient, ContextPipeline.CompactionMode.EMERGENCY, signal);
            signal.throwIfAborted();
            if (!emergency.compacted()) {
                throw overflow;
            }
            recordCompactionIfApplied(runId, emergency, signal, emitter);
            ChatRequest retriedRequest = buildChatRequest(
                    model, effort, runConfig, projection.state(), emergency.messages(), forceNoTools, responseFormat);
            return invokeStepChain(runId, stepIndex, llmClient, retriedRequest, signal, emitter);
        }
    }

    private ChatRequest buildChatRequest(ModelSpec model,
                                         ReasoningEffort effort,
                                         EffectiveRunConfig runConfig,
                                         Map<String, Map<String, Object>> state,
                                         List<Message> messages,
                                         boolean forceNoTools,
                                         ResponseFormat responseFormat) {
        PermissionPolicy policy = effectivePolicyState(runtime, runConfig.policyStateSupplier()).policy();
        List<ToolSpec> visibleTools = forceNoTools
                ? List.of()
                : runtime.tools().values().stream()
                        .filter(tool -> policy.evaluate(tool) != PermissionPolicy.Decision.DENY)
                        .map(AgentTool::spec)
                        .toList();

        String systemPrompt = runConfig.resolveSystemPrompt(
                runtime,
                new AgentRuntime.SessionContext(sessionId, principal, model, state));

        return ChatRequest.builder(model)
                .systemPrompt(systemPrompt)
                .messages(messages)
                .tools(visibleTools)
                .temperature(runConfig.temperature())
                .maxOutputTokens(runConfig.maxOutputTokens())
                .reasoningEffort(effort)
                .cacheRetention(runtime.cacheRetention())
                .cacheKey(runtime.cacheKey())
                .responseFormat(responseFormat)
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

    static String drainQueueMerged(Queue<String> queue) {
        List<String> items = new ArrayList<>();
        String item;
        while ((item = queue.poll()) != null) {
            if (!item.isBlank()) {
                items.add(item);
            }
        }
        return items.isEmpty() ? null : String.join("\n", items);
    }

    static void emit(Consumer<AgentEvent> emitter, AgentEvent event) {
        if (emitter != null) {
            try {
                emitter.accept(event);
            } catch (RuntimeException ex) {
                LOG.warn("Event emitter threw exception while handling {}: {}",
                        event.getClass().getSimpleName(), ex.getMessage(), ex);
            }
        }
    }

    static AgentSession.PolicyState effectivePolicyState(AgentRuntime runtime,
                                                         Supplier<AgentSession.PolicyState> policyStateSupplier) {
        AgentSession.PolicyState state = policyStateSupplier != null ? policyStateSupplier.get() : null;
        return state != null ? state : new AgentSession.PolicyState(0L, runtime.permissionPolicy());
    }
}
