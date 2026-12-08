package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.StreamEvent;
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

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Stateless collaborator executing a single LLM step: proactive context compaction,
 * {@link ChatRequest} assembly, {@link StepInterceptor} waterfall execution with TTFT/generation
 * telemetry and {@link StreamEvent} translation, {@link EagerToolDispatcher} lifecycle cleanup on
 * failure, and single-retry emergency compaction on {@link ContextOverflowException}.
 */
final class ModelStepExecutor {

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final ToolInvocationRunner toolRunner;

    ModelStepExecutor(AgentRuntime runtime,
                      String sessionId,
                      Principal principal,
                      ToolInvocationRunner toolRunner) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
        this.toolRunner = toolRunner;
    }

    record ModelStepResult(
            ChatResponse response,
            long ttftMs,
            long generationMs,
            long totalMs,
            boolean doomLoopBroken,
            EagerToolDispatcher eagerDispatcher
    ) {}

    ModelStepResult executeModelStep(String runId,
                                     int stepIndex,
                                     AgentSession.ModelBinding binding,
                                     EffectiveRunConfig runConfig,
                                     boolean forceNoTools,
                                     ResponseFormat responseFormat,
                                     AbortSignal signal,
                                     BooleanSupplier steeringPending,
                                     Map<String, Object> inheritedAttributes,
                                     Consumer<AgentEvent> emitter,
                                     long fencingToken) {
        signal.throwIfAborted();
        SessionStore store = runtime.sessionStore();
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        SessionProjection projection = SessionProjector.project(branch);

        ModelSpec model = binding.model();
        LlmClient llmClient = binding.client();
        ReasoningEffort effort = binding.reasoningEffort();
        ContextPipeline pipeline = runConfig.contextPipeline();

        List<ToolSpec> visibleTools = resolveVisibleTools(runConfig, forceNoTools);
        String systemPrompt = resolveSystemPrompt(model, runConfig, projection.state());

        ContextPipeline.PreparedContext prepared = pipeline.prepareBranch(
                branch, model, llmClient, systemPrompt, visibleTools,
                ContextPipeline.CompactionMode.PROACTIVE, signal);
        signal.throwIfAborted();
        recordCompactionIfApplied(runId, prepared, signal, emitter, fencingToken);

        ChatRequest request = assembleChatRequest(
                model, effort, runConfig, systemPrompt, visibleTools, prepared.messages(), responseFormat);
        EagerToolDispatcher eagerDispatcher = (runConfig.eagerToolExecution() && !forceNoTools)
                ? new EagerToolDispatcher(runtime, sessionId, runId, principal, toolRunner, runConfig,
                        projection.state(), signal, steeringPending, inheritedAttributes)
                : null;
        try {
            return invokeStepChain(runId, stepIndex, llmClient, request, signal, emitter, eagerDispatcher);
        } catch (ContextOverflowException overflow) {
            if (eagerDispatcher != null) {
                eagerDispatcher.cancelAndDiscard();
            }
            signal.throwIfAborted();
            List<SessionEntry> emergencyBranch = prepared.compacted() ? store.getActiveBranch(sessionId) : branch;
            Map<String, Map<String, Object>> retryState = prepared.compacted()
                    ? SessionProjector.project(emergencyBranch).state()
                    : projection.state();
            String retrySystemPrompt = prepared.compacted()
                    ? resolveSystemPrompt(model, runConfig, retryState)
                    : systemPrompt;
            ContextPipeline.PreparedContext emergency = pipeline.prepareBranch(
                    emergencyBranch, model, llmClient, retrySystemPrompt, visibleTools,
                    ContextPipeline.CompactionMode.EMERGENCY, signal);
            signal.throwIfAborted();
            if (!emergency.compacted()) {
                throw overflow;
            }
            recordCompactionIfApplied(runId, emergency, signal, emitter, fencingToken);
            ChatRequest retriedRequest = assembleChatRequest(
                    model, effort, runConfig, retrySystemPrompt, visibleTools, emergency.messages(), responseFormat);
            EagerToolDispatcher retryEager = (runConfig.eagerToolExecution() && !forceNoTools)
                    ? new EagerToolDispatcher(runtime, sessionId, runId, principal, toolRunner, runConfig,
                            retryState, signal, steeringPending, inheritedAttributes)
                    : null;
            try {
                return invokeStepChain(runId, stepIndex, llmClient, retriedRequest, signal, emitter, retryEager);
            } catch (Throwable t) {
                if (retryEager != null) {
                    retryEager.cancelAndDiscard();
                }
                throw t;
            }
        } catch (Throwable t) {
            if (eagerDispatcher != null) {
                eagerDispatcher.cancelAndDiscard();
            }
            throw t;
        }
    }

    ChatRequest buildChatRequest(ModelSpec model,
                                 ReasoningEffort effort,
                                 EffectiveRunConfig runConfig,
                                 Map<String, Map<String, Object>> state,
                                 List<Message> messages,
                                 boolean forceNoTools,
                                 ResponseFormat responseFormat) {
        List<ToolSpec> visibleTools = resolveVisibleTools(runConfig, forceNoTools);
        String systemPrompt = resolveSystemPrompt(model, runConfig, state);
        return assembleChatRequest(model, effort, runConfig, systemPrompt, visibleTools, messages, responseFormat);
    }

    private List<ToolSpec> resolveVisibleTools(EffectiveRunConfig runConfig, boolean forceNoTools) {
        if (forceNoTools) {
            return List.of();
        }
        PermissionPolicy policy = AgentLoop.effectivePolicyState(runtime, runConfig.policyStateSupplier()).policy();
        return runtime.tools().values().stream()
                .filter(tool -> policy.evaluate(tool) != PermissionPolicy.Decision.DENY)
                .map(AgentTool::spec)
                .toList();
    }

    private String resolveSystemPrompt(ModelSpec model,
                                       EffectiveRunConfig runConfig,
                                       Map<String, Map<String, Object>> state) {
        return runConfig.resolveSystemPrompt(
                runtime,
                new AgentRuntime.SessionContext(sessionId, principal, model, state));
    }

    private ChatRequest assembleChatRequest(ModelSpec model,
                                            ReasoningEffort effort,
                                            EffectiveRunConfig runConfig,
                                            String systemPrompt,
                                            List<ToolSpec> visibleTools,
                                            List<Message> messages,
                                            ResponseFormat responseFormat) {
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

    ModelStepResult invokeStepChain(String runId,
                                    int stepIndex,
                                    LlmClient llmClient,
                                    ChatRequest request,
                                    AbortSignal signal,
                                    Consumer<AgentEvent> emitter,
                                    EagerToolDispatcher eagerDispatcher) {
        Map<String, String> activeToolNames = new ConcurrentHashMap<>();
        AtomicLong attemptStartNanos = new AtomicLong(System.nanoTime());
        AtomicLong firstOutputNanos = new AtomicLong(0L);
        AtomicBoolean doomLoopBroken = new AtomicBoolean(false);
        StepInterceptor.Chain terminal = ctx -> {
            if (eagerDispatcher != null) {
                eagerDispatcher.resetForRetry();
            }
            firstOutputNanos.set(0L);
            attemptStartNanos.set(System.nanoTime());
            activeToolNames.clear();
            return llmClient.stream(ctx.request(), signal, streamEvent -> {
                if (streamEvent instanceof StreamEvent.TextDelta td) {
                    firstOutputNanos.compareAndSet(0L, System.nanoTime());
                    AgentLoop.emit(emitter, new AgentEvent.TextDelta(sessionId, runId, td.delta(), Instant.now()));
                } else if (streamEvent instanceof StreamEvent.ThinkingDelta th) {
                    firstOutputNanos.compareAndSet(0L, System.nanoTime());
                    AgentLoop.emit(emitter, new AgentEvent.ThinkingDelta(sessionId, runId, th.delta(), Instant.now()));
                } else if (streamEvent instanceof StreamEvent.ToolCallStart tcs) {
                    firstOutputNanos.compareAndSet(0L, System.nanoTime());
                    activeToolNames.put(tcs.id(), tcs.name());
                    AgentLoop.emit(emitter, new AgentEvent.ToolCallDelta(
                            sessionId, runId, tcs.id(), tcs.name(), "", Instant.now()));
                } else if (streamEvent instanceof StreamEvent.ToolCallDelta tcd) {
                    firstOutputNanos.compareAndSet(0L, System.nanoTime());
                    String toolName = activeToolNames.getOrDefault(tcd.id(), "");
                    String delta = tcd.argumentsDelta() != null ? tcd.argumentsDelta() : "";
                    AgentLoop.emit(emitter, new AgentEvent.ToolCallDelta(
                            sessionId, runId, tcd.id(), toolName, delta, Instant.now()));
                } else if (streamEvent instanceof StreamEvent.ToolCallEnd tce) {
                    firstOutputNanos.compareAndSet(0L, System.nanoTime());
                    if (eagerDispatcher != null && tce.toolCall() != null) {
                        eagerDispatcher.onToolCallEnd(tce.toolCall());
                    }
                } else if (streamEvent instanceof StreamEvent.RetryScheduled rs) {
                    if (eagerDispatcher != null) {
                        eagerDispatcher.resetForRetry();
                    }
                    firstOutputNanos.set(0L);
                    attemptStartNanos.set(System.nanoTime());
                    activeToolNames.clear();
                    AgentLoop.emit(emitter, new AgentEvent.ModelRetryScheduled(
                            sessionId, runId, rs.attempt(), rs.maxRetries(), rs.delayMs(), rs.reason(), Instant.now()));
                }
            });
        };

        List<StepInterceptor> interceptors = runtime.stepInterceptors();
        StepInterceptor.Chain chain = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            StepInterceptor interceptor = interceptors.get(i);
            StepInterceptor.Chain next = chain;
            chain = ctx -> interceptor.intercept(ctx, next);
        }
        Consumer<AgentEvent> safeEmitter = event -> {
            if (event instanceof AgentEvent.DoomLoopDetected dld && "BREAK".equals(dld.action())) {
                doomLoopBroken.set(true);
            }
            AgentLoop.emit(emitter, event);
        };
        ChatResponse response = chain.proceed(new StepInterceptor.Context(sessionId, runId, stepIndex, request, safeEmitter));
        long endNanos = System.nanoTime();
        long firstNanos = firstOutputNanos.get();
        long startNanos = attemptStartNanos.get();
        long totalMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos));
        long ttftMs = firstNanos > 0L
                ? Math.max(0L, Math.min(totalMs, TimeUnit.NANOSECONDS.toMillis(firstNanos - startNanos)))
                : totalMs;
        long generationMs = Math.max(0L, totalMs - ttftMs);
        ChatResponse enriched = withTimingMetadata(response, ttftMs, generationMs, Math.max(1L, totalMs));
        return new ModelStepResult(enriched, ttftMs, generationMs, totalMs, doomLoopBroken.get(), eagerDispatcher);
    }

    void recordCompactionIfApplied(String runId,
                                   ContextPipeline.PreparedContext prepared,
                                   AbortSignal signal,
                                   Consumer<AgentEvent> emitter,
                                   long fencingToken) {
        if (!prepared.compacted()) {
            return;
        }
        signal.throwIfAborted();
        SessionStore store = runtime.sessionStore();
        store.appendToLeafFenced(sessionId, fencingToken, parentId -> new SessionEntry.CompactionEntry(
                UUID.randomUUID().toString(),
                parentId,
                Instant.now(),
                prepared.compactionSummary() != null ? prepared.compactionSummary() : "",
                prepared.firstKeptEntryId(),
                prepared.tokensBefore(),
                Map.of(
                        "messagesBefore", prepared.messagesBefore(),
                        "messagesAfter", prepared.messagesAfter()
                )
        ));
        AgentLoop.emit(emitter, new AgentEvent.CompactionApplied(
                sessionId, runId, prepared.messagesBefore(), prepared.messagesAfter(), Instant.now()));
    }

    private static ChatResponse withTimingMetadata(ChatResponse response, long ttftMs, long generationMs, long durationMs) {
        if (response == null || response.message() == null) {
            return response;
        }
        Message.AssistantMessage orig = response.message();
        Map<String, Object> merged = new LinkedHashMap<>(orig.metadata());
        merged.put("ttftMs", ttftMs);
        merged.put("generationMs", generationMs);
        merged.put("durationMs", durationMs);
        Message.AssistantMessage enriched = new Message.AssistantMessage(
                orig.content(), orig.stopReason(), orig.usage(), merged);
        return new ChatResponse(enriched, response.stopReason(), response.usage(), response.modelId());
    }
}
