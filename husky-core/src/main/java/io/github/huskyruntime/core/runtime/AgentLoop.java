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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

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
            ContextPipeline.PreparedContext emergency = runtime.contextPipeline()
                    .prepareBranch(branch, model, llmClient, ContextPipeline.CompactionMode.EMERGENCY, signal);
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
        Map<String, ContentBlock.ToolResultBlock> resultsByCallId = new ConcurrentHashMap<>();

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

        try {
            if (!parallelSafe.isEmpty()) {
                List<Future<ContentBlock.ToolResultBlock>> futures = new ArrayList<>(parallelSafe.size());
                try (AutoCloseable batchAbortReg = signal.onAbort(() -> {
                    for (Future<?> f : futures) {
                        f.cancel(true);
                    }
                })) {
                    for (ContentBlock.ToolCallBlock call : parallelSafe) {
                        Future<ContentBlock.ToolResultBlock> f = runtime.toolExecutor().submit(() -> {
                            ContentBlock.ToolResultBlock res = executeSingleTool(
                                    runId, call, policyStateSupplier, signal, inheritedAttributes, emitter);
                            resultsByCallId.put(call.id(), res);
                            return res;
                        });
                        futures.add(f);
                    }
                    if (signal.isAborted()) {
                        for (Future<?> f : futures) {
                            f.cancel(true);
                        }
                        throw new AbortSignal.AbortedException(signal.reason());
                    }

                    for (int i = 0; i < futures.size(); i++) {
                        Future<ContentBlock.ToolResultBlock> future = futures.get(i);
                        try {
                            ContentBlock.ToolResultBlock res = future.get();
                            resultsByCallId.put(parallelSafe.get(i).id(), res);
                        } catch (CancellationException ce) {
                            for (Future<?> f : futures) {
                                f.cancel(true);
                            }
                            if (signal.isAborted()) {
                                throw new AbortSignal.AbortedException(signal.reason());
                            }
                            throw ce;
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            for (Future<?> f : futures) {
                                f.cancel(true);
                            }
                            if (signal.isAborted()) {
                                throw new AbortSignal.AbortedException(signal.reason());
                            }
                            throw new RuntimeException("Interrupted while awaiting parallel tool execution", ie);
                        } catch (ExecutionException ee) {
                            Throwable cause = ee.getCause();
                            if (cause instanceof AbortSignal.AbortedException ae) {
                                for (Future<?> f : futures) {
                                    f.cancel(true);
                                }
                                throw ae;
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
                }
            }

            String steering = drainQueueMerged(steeringQueue);
            int skipped = 0;
            if (steering != null && !sequential.isEmpty()) {
                for (ContentBlock.ToolCallBlock call : sequential) {
                    resultsByCallId.put(call.id(), skippedResult(call));
                    skipped++;
                }
                return new ToolBatchOutcome(orderResults(calls, resultsByCallId), steering, skipped);
            }

            for (int i = 0; i < sequential.size(); i++) {
                signal.throwIfAborted();
                if (i > 0) {
                    String midSteering = drainQueueMerged(steeringQueue);
                    if (midSteering != null) {
                        for (int j = i; j < sequential.size(); j++) {
                            resultsByCallId.put(sequential.get(j).id(), skippedResult(sequential.get(j)));
                            skipped++;
                        }
                        return new ToolBatchOutcome(orderResults(calls, resultsByCallId), midSteering, skipped);
                    }
                }
                ContentBlock.ToolCallBlock call = sequential.get(i);
                ContentBlock.ToolResultBlock res = executeSingleTool(
                        runId, call, policyStateSupplier, signal, inheritedAttributes, emitter);
                resultsByCallId.put(call.id(), res);
            }

            if (steering == null) {
                steering = drainQueueMerged(steeringQueue);
            }
            return new ToolBatchOutcome(orderResults(calls, resultsByCallId), steering, skipped);
        } catch (AbortSignal.AbortedException aborted) {
            // Preserve real results for any tools that already completed before cancellation,
            // and explicitly mark uncompleted calls as aborted so the next turn never re-runs completed side effects.
            persistPartialAbortedBatch(calls, resultsByCallId);
            throw aborted;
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
                                                           Consumer<AgentEvent> emitter) {
        signal.throwIfAborted();
        long startNanos = System.nanoTime();
        String toolName = call.name();
        emit(emitter, new AgentEvent.ToolCallStarted(sessionId, runId, call.id(), toolName, call.argumentsJson(), Instant.now()));

        AgentTool tool = runtime.tools().get(toolName);
        if (tool == null) {
            return finishTool(runId, call, ToolResult.error("Unknown tool: " + toolName), startNanos, emitter);
        }

        AgentSession.PolicyState beforePolicy = effectivePolicyState(policyStateSupplier);
        PermissionPolicy.Decision decision = beforePolicy.policy().evaluate(tool);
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

        boolean approvedForCurrentPolicy = Objects.equals(beforePolicy.generation(), sessionApprovedToolGenerations.get(toolName));
        if (decision == PermissionPolicy.Decision.REQUIRE_APPROVAL && !approvedForCurrentPolicy) {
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
                return finishTool(runId, call, ToolResult.error(policyMsg), startNanos, emitter);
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
                    return finishTool(runId, call, ToolResult.error(policyMsg), startNanos, emitter);
                }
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
            signal.throwIfAborted();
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
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            return finishTool(runId, call, ToolResult.error("Tool execution failed: " + ex.getMessage()), startNanos, emitter);
        }
    }

    private ApprovalDecision invokeApprovalWithTimeout(ApprovalDecision.Handler handler,
                                                       ApprovalDecision.Request request,
                                                       AbortSignal parentSignal) {
        parentSignal.throwIfAborted();
        Duration timeout = runtime.approvalTimeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            Thread caller = Thread.currentThread();
            try (AutoCloseable reg = parentSignal.onAbort(caller::interrupt)) {
                ApprovalDecision decision = handler.requestApproval(request, parentSignal);
                parentSignal.throwIfAborted();
                return decision;
            } catch (AbortSignal.AbortedException ae) {
                throw ae;
            } catch (Exception ex) {
                if (parentSignal.isAborted()) {
                    Thread.interrupted(); // clear interrupt flag before throwing AbortedException
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval handler failed: " + ex.getMessage());
            }
        }

        try (AbortSignal.Controller approvalAbort = AbortSignal.createLinked(parentSignal)) {
            Future<ApprovalDecision> future = runtime.toolExecutor().submit(
                    () -> handler.requestApproval(request, approvalAbort.signal()));
            try (AutoCloseable abortReg = parentSignal.onAbort(() -> {
                approvalAbort.abort(parentSignal.reason());
                future.cancel(true);
            })) {
                if (parentSignal.isAborted()) {
                    future.cancel(true);
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException te) {
                approvalAbort.abort("Approval timed out after " + timeout);
                future.cancel(true);
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval timed out after " + timeout);
            } catch (CancellationException ce) {
                if (parentSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                return ApprovalDecision.reject("Approval cancelled");
            } catch (InterruptedException ie) {
                future.cancel(true);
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
                                                 AbortSignal parentSignal) {
        parentSignal.throwIfAborted();
        if (effectiveTimeout == null || effectiveTimeout.isZero() || effectiveTimeout.isNegative()) {
            Thread caller = Thread.currentThread();
            try (AutoCloseable reg = parentSignal.onAbort(caller::interrupt)) {
                ToolResult result = invokeToolChain(new ToolInterceptor.Invocation(tool, toolContext, parsedArgs));
                parentSignal.throwIfAborted();
                return result;
            } catch (AbortSignal.AbortedException ae) {
                throw ae;
            } catch (RuntimeException re) {
                if (parentSignal.isAborted()) {
                    Thread.interrupted();
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                throw re;
            } catch (Exception ex) {
                if (parentSignal.isAborted()) {
                    Thread.interrupted();
                    throw new AbortSignal.AbortedException(parentSignal.reason());
                }
                throw new RuntimeException(ex);
            }
        }

        String toolName = tool.spec().name();
        Future<ToolResult> future = runtime.toolExecutor().submit(() ->
                invokeToolChain(new ToolInterceptor.Invocation(tool, toolContext, parsedArgs)));
        try (AutoCloseable abortReg = parentSignal.onAbort(() -> {
            toolAbort.abort(parentSignal.reason());
            future.cancel(true);
        })) {
            if (parentSignal.isAborted()) {
                future.cancel(true);
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return future.get(effectiveTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException te) {
            toolAbort.abort("Tool '" + toolName + "' timed out after " + effectiveTimeout);
            future.cancel(true);
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return ToolResult.error("Tool '" + toolName + "' timed out after " + effectiveTimeout);
        } catch (CancellationException ce) {
            if (parentSignal.isAborted()) {
                throw new AbortSignal.AbortedException(parentSignal.reason());
            }
            return ToolResult.error("Tool '" + toolName + "' cancelled");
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
            future.cancel(true);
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
