package dev.openhusky.core.runtime;

import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.NativeToolDiscovery;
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
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.context.HeuristicTokenEstimator;
import dev.openhusky.core.context.TokenEstimator;
import dev.openhusky.core.context.ToolPairSanitizer;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.GuardrailAction;
import dev.openhusky.core.guardrail.GuardrailDirection;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.StaleSessionWriteException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Stateless collaborator executing a single LLM step: proactive context compaction,
 * {@link ChatRequest} assembly, {@link StepInterceptor} waterfall execution with TTFT/generation
 * telemetry and {@link StreamEvent} translation, {@link OutputGuardrailPipeline} streaming
 * enforcement, {@link ParallelGuardrailGate} Staged Commit &amp; gating, {@link EagerToolDispatcher}
 * lifecycle cleanup, {@link QuotaPolicy} step usage accounting, and single-retry emergency
 * compaction on {@link ContextOverflowException}.
 */
final class ModelStepExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(ModelStepExecutor.class);
    private static final int MAX_COMPACTION_CAS_RETRIES = 8;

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

    @FunctionalInterface
    interface StepUsageRecorder {
        void record(QuotaPolicy.StepUsageReport report);
    }

    record ModelStepResult(
            ChatResponse response,
            String assistantMessageEntryId,
            long ttftMs,
            long generationMs,
            long totalMs,
            boolean doomLoopBroken,
            boolean outputGuardrailBlocked,
            ParallelGuardrailGate.BlockOutcome parallelInputBlock,
            EagerToolDispatcher eagerDispatcher,
            StepProjectionSnapshot projectionSnapshot,
            ResolvedToolCatalog toolCatalog,
            EffectiveRunConfig effectiveRunConfig,
            AgentSession.ModelBinding effectiveBinding
    ) {
        boolean isGuardrailBlocked() {
            return outputGuardrailBlocked || parallelInputBlock != null;
        }
    }

    ModelStepResult executeModelStep(String runId,
                                     int turnIndex,
                                     int stepIndex,
                                     RunWindowState windowState,
                                     AgentSession.ModelBinding binding,
                                     EffectiveRunConfig runConfig,
                                     boolean forceNoTools,
                                     ResponseFormat responseFormat,
                                     AbortSignal signal,
                                     BooleanSupplier steeringPending,
                                     Map<String, Object> inheritedAttributes,
                                     Consumer<AgentEvent> emitter,
                                     long fencingToken,
                                     ParallelGuardrailGate parallelGate,
                                     StepUsageRecorder stepUsageRecorder) {
        return executeModelStep(runId, turnIndex, stepIndex, windowState, binding, runConfig,
                forceNoTools, responseFormat, signal, steeringPending, inheritedAttributes,
                emitter, fencingToken, parallelGate, stepUsageRecorder, null);
    }

    ModelStepResult executeModelStep(String runId,
                                     int turnIndex,
                                     int stepIndex,
                                     RunWindowState windowState,
                                     AgentSession.ModelBinding binding,
                                     EffectiveRunConfig runConfig,
                                     boolean forceNoTools,
                                     ResponseFormat responseFormat,
                                     AbortSignal signal,
                                     BooleanSupplier steeringPending,
                                     Map<String, Object> inheritedAttributes,
                                     Consumer<AgentEvent> emitter,
                                     long fencingToken,
                                     ParallelGuardrailGate parallelGate,
                                     StepUsageRecorder stepUsageRecorder,
                                     String activeProfileId) {
        return executeModelStep(runId, turnIndex, stepIndex, windowState, binding, runConfig,
                forceNoTools, responseFormat, signal, steeringPending, inheritedAttributes,
                emitter, fencingToken, parallelGate, stepUsageRecorder, activeProfileId, false);
    }

    ModelStepResult executeModelStep(String runId,
                                     int turnIndex,
                                     int stepIndex,
                                     RunWindowState windowState,
                                     AgentSession.ModelBinding binding,
                                     EffectiveRunConfig runConfig,
                                     boolean forceNoTools,
                                     ResponseFormat responseFormat,
                                     AbortSignal signal,
                                     BooleanSupplier steeringPending,
                                     Map<String, Object> inheritedAttributes,
                                     Consumer<AgentEvent> emitter,
                                     long fencingToken,
                                     ParallelGuardrailGate parallelGate,
                                     StepUsageRecorder stepUsageRecorder,
                                     String activeProfileId,
                                     boolean disableEagerExecution) {
        signal.throwIfAborted();
        AgentProfile activeProfile = ProfileResolver.resolveActiveProfile(runtime, activeProfileId);
        EffectiveRunConfig stepRunConfig;
        AgentSession.ModelBinding stepBinding;
        if (activeProfile != null) {
            Supplier<AgentSession.PolicyState> stepPolicySupplier =
                    ProfileResolver.resolvePolicyStateSupplier(activeProfile, runConfig);
            stepBinding = ProfileResolver.resolveModelBinding(
                    runtime, activeProfile, runConfig, principal,
                    runConfig.sessionModelBindingSupplier().get());
            stepRunConfig = runConfig.withOverrides(() -> stepBinding, stepPolicySupplier);
        } else {
            stepRunConfig = runConfig;
            stepBinding = binding;
        }

        long policyGen = AgentLoop.effectivePolicyState(runtime, stepRunConfig.policyStateSupplier()).generation();
        RunWindowState.Snapshot windowSnapshot = windowState.snapshotBranchAndProjection();
        List<SessionEntry> branch = windowSnapshot.branch();
        SessionProjection projection = windowSnapshot.projection();
        StepProjectionSnapshot stepSnapshot = StepProjectionSnapshot.from(projection, policyGen);

        ModelSpec model = stepBinding.model();
        LlmClient llmClient = stepBinding.client();
        ReasoningEffort effort = stepBinding.reasoningEffort();
        ContextStrategy strategy = stepRunConfig.contextStrategy();
        TokenEstimator stepEstimator = strategy instanceof ContextPipeline cp
                ? cp.tokenEstimator()
                : HeuristicTokenEstimator.DEFAULT;

        Map<String, Object> resolutionAttrs = ToolInvocationRunner.buildResolutionAttributes(
                inheritedAttributes, stepRunConfig.toolAttributes());
        ToolResolutionContext resolutionContext = new ToolResolutionContext(
                sessionId, principal, model, projection.state(), resolutionAttrs);
        boolean allowInteractions = disableEagerExecution
                && runtime.interactionConfig().enabled()
                && !dev.openhusky.core.interaction.InteractionCodec.isAnonymous(principal);
        ResolvedToolCatalog toolCatalog = ResolvedToolCatalog.resolve(
                runtime, activeProfile, stepRunConfig, resolutionContext, allowInteractions);
        PermissionPolicy stepPolicy = AgentLoop.effectivePolicyState(runtime, stepRunConfig.policyStateSupplier()).policy();
        List<ToolSpec> visibleTools = forceNoTools ? List.of() : toolCatalog.visibleSpecs(stepPolicy);
        String catalogAppendix = forceNoTools ? "" : toolCatalog.catalogAppendix(stepPolicy);
        NativeToolDiscovery nativeDiscovery = forceNoTools ? null : toolCatalog.nativeToolDiscovery(model, stepPolicy);
        String systemPrompt = ResolvedToolCatalog.appendCatalogAppendix(
                ProfileResolver.resolveSystemPrompt(
                        runtime, activeProfile, stepRunConfig,
                        new AgentRuntime.SessionContext(sessionId, principal, model, projection.state())),
                catalogAppendix);

        ContextStrategy.Request contextRequest = new ContextStrategy.Request(
                sessionId, principal, branch, projection, model, llmClient,
                systemPrompt, visibleTools, ContextPipeline.CompactionMode.PROACTIVE,
                stepRunConfig.maxRecentTurnsOverride(), signal);
        ContextPipeline.PreparedContext prepared = strategy.prepare(contextRequest);
        if (prepared == null) {
            throw new IllegalStateException(
                    "ContextStrategy.prepare() returned null for session '" + sessionId
                            + "' (mode=PROACTIVE, strategy=" + strategy.getClass().getName() + ")");
        }
        signal.throwIfAborted();
        recordCompactionIfApplied(runId, windowState, branch, prepared, signal, emitter, fencingToken);

        List<Message> sanitized = ProfileResolver.applyHistoryFilter(
                activeProfile, ToolPairSanitizer.sanitize(prepared.messages()));
        List<Message> safeMessages = appendStagedMessageIfPresent(sanitized, parallelGate);
        ChatRequest request = assembleChatRequest(
                model, effort, stepRunConfig, systemPrompt, visibleTools, nativeDiscovery, forceNoTools, safeMessages, responseFormat);
        try {
            return invokeStepChain(
                    runId, turnIndex, stepIndex, windowState, fencingToken, llmClient, model, request,
                    stepRunConfig, stepBinding, forceNoTools, disableEagerExecution, signal, steeringPending,
                    inheritedAttributes, resolutionAttrs, projection.state(), emitter, stepEstimator,
                    stepSnapshot, toolCatalog, parallelGate, stepUsageRecorder);
        } catch (ContextOverflowException overflow) {
            signal.throwIfAborted();
            if (parallelGate != null) {
                if (parallelGate.isBlocked()) {
                    return buildParallelBlockedResult(
                            parallelGate.currentBlockOutcome(), model, stepSnapshot, toolCatalog,
                            stepRunConfig, stepBinding);
                }
                if (parallelGate.isFailed()) {
                    throw wrapFailure(parallelGate.currentFailure());
                }
            }
            final List<SessionEntry> emergencyBranch;
            final SessionProjection retryProjection;
            final StepProjectionSnapshot retrySnapshot;
            if (prepared.compacted()) {
                long retryPolicyGen = AgentLoop.effectivePolicyState(runtime, stepRunConfig.policyStateSupplier()).generation();
                RunWindowState.Snapshot retryWindowSnap = windowState.snapshotBranchAndProjection();
                emergencyBranch = retryWindowSnap.branch();
                retryProjection = retryWindowSnap.projection();
                retrySnapshot = StepProjectionSnapshot.from(retryProjection, retryPolicyGen);
            } else {
                emergencyBranch = branch;
                retryProjection = projection;
                retrySnapshot = stepSnapshot;
            }
            Map<String, Map<String, Object>> retryState = retryProjection.state();
            String retrySystemPrompt = prepared.compacted()
                    ? ResolvedToolCatalog.appendCatalogAppendix(
                            ProfileResolver.resolveSystemPrompt(
                                    runtime, activeProfile, stepRunConfig,
                                    new AgentRuntime.SessionContext(sessionId, principal, model, retryState)),
                            catalogAppendix)
                    : systemPrompt;
            ContextStrategy.Request emergencyRequest = new ContextStrategy.Request(
                    sessionId, principal, emergencyBranch, retryProjection, model, llmClient,
                    retrySystemPrompt, visibleTools, ContextPipeline.CompactionMode.EMERGENCY,
                    stepRunConfig.maxRecentTurnsOverride(), signal);
            ContextPipeline.PreparedContext emergency = strategy.prepare(emergencyRequest);
            if (emergency == null) {
                throw new IllegalStateException(
                        "ContextStrategy.prepare() returned null for session '" + sessionId
                                + "' (mode=EMERGENCY, strategy=" + strategy.getClass().getName() + ")");
            }
            signal.throwIfAborted();
            List<Message> emergencySanitized = ProfileResolver.applyHistoryFilter(
                    activeProfile, ToolPairSanitizer.sanitize(emergency.messages()));
            List<Message> emergencySafeMessages = appendStagedMessageIfPresent(emergencySanitized, parallelGate);
            boolean reducedContext = !emergencySafeMessages.isEmpty()
                    && (emergencySafeMessages.size() < safeMessages.size()
                            || stepEstimator.estimateMessages(emergencySafeMessages)
                                    < stepEstimator.estimateMessages(safeMessages));
            if (!emergency.compacted() && !reducedContext) {
                throw overflow;
            }
            recordCompactionIfApplied(runId, windowState, emergencyBranch, emergency, signal, emitter, fencingToken);
            ChatRequest retriedRequest = assembleChatRequest(
                    model, effort, stepRunConfig, retrySystemPrompt, visibleTools, nativeDiscovery, forceNoTools, emergencySafeMessages, responseFormat);
            return invokeStepChain(
                    runId, turnIndex, stepIndex, windowState, fencingToken, llmClient, model, retriedRequest,
                    stepRunConfig, stepBinding, forceNoTools, disableEagerExecution, signal, steeringPending,
                    inheritedAttributes, resolutionAttrs, retryState, emitter, stepEstimator, retrySnapshot,
                    toolCatalog, parallelGate, stepUsageRecorder);
        }
    }

    ChatRequest buildChatRequest(ModelSpec model,
                                 ReasoningEffort effort,
                                 EffectiveRunConfig runConfig,
                                 Map<String, Map<String, Object>> state,
                                 List<Message> messages,
                                 boolean forceNoTools,
                                 ResponseFormat responseFormat) {
        Map<String, Object> resolutionAttrs = ToolInvocationRunner.buildResolutionAttributes(
                Map.of(), runConfig.toolAttributes());
        ResolvedToolCatalog catalog = ResolvedToolCatalog.resolve(
                runtime, null, runConfig,
                new ToolResolutionContext(sessionId, principal, model, state, resolutionAttrs), false);
        PermissionPolicy policy = AgentLoop.effectivePolicyState(runtime, runConfig.policyStateSupplier()).policy();
        List<ToolSpec> visibleTools = forceNoTools ? List.of() : catalog.visibleSpecs(policy);
        String catalogAppendix = forceNoTools ? "" : catalog.catalogAppendix(policy);
        NativeToolDiscovery nativeDiscovery = forceNoTools ? null : catalog.nativeToolDiscovery(model, policy);
        String systemPrompt = ResolvedToolCatalog.appendCatalogAppendix(
                resolveSystemPrompt(model, runConfig, state), catalogAppendix);
        return assembleChatRequest(model, effort, runConfig, systemPrompt, visibleTools, nativeDiscovery, forceNoTools, messages, responseFormat);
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
                                            NativeToolDiscovery nativeDiscovery,
                                            boolean forceNoTools,
                                            List<Message> messages,
                                            ResponseFormat responseFormat) {
        return ChatRequest.builder(model)
                .systemPrompt(systemPrompt)
                .messages(messages)
                .tools(visibleTools)
                .nativeToolDiscovery(nativeDiscovery)
                .serverTools(forceNoTools ? List.of() : runConfig.serverTools())
                .temperature(runConfig.temperature())
                .maxOutputTokens(runConfig.maxOutputTokens())
                .reasoningEffort(effort)
                .cacheRetention(runtime.cacheRetention())
                .cacheKey(runtime.cacheKey())
                .responseFormat(responseFormat)
                .build();
    }

    ModelStepResult invokeStepChain(String runId,
                                    int turnIndex,
                                    int stepIndex,
                                    RunWindowState windowState,
                                    long fencingToken,
                                    LlmClient llmClient,
                                    ModelSpec model,
                                    ChatRequest request,
                                    EffectiveRunConfig runConfig,
                                    AgentSession.ModelBinding binding,
                                    boolean forceNoTools,
                                    boolean disableEagerExecution,
                                    AbortSignal runSignal,
                                    BooleanSupplier steeringPending,
                                    Map<String, Object> inheritedAttributes,
                                    Map<String, Object> guardrailAttributes,
                                    Map<String, Map<String, Object>> projectedState,
                                    Consumer<AgentEvent> emitter,
                                    TokenEstimator estimator,
                                    StepProjectionSnapshot projectionSnapshot,
                                    ResolvedToolCatalog toolCatalog,
                                    ParallelGuardrailGate parallelGate,
                                    StepUsageRecorder stepUsageRecorder) {
        TokenEstimator effectiveEstimator = estimator == null ? HeuristicTokenEstimator.DEFAULT : estimator;
        List<OutputStreamGuardrail> outputGuardrails = runConfig.outputStreamGuardrails();
        boolean hasOutputGuardrails = !outputGuardrails.isEmpty();
        // Pre-allocate assistantMessageEntryId BEFORE streaming begins so inline EagerToolDispatcher
        // and the later-persisted MessageEntry(AssistantMessage) share the exact same ID (RFC-028 §3.1).
        String assistantMessageEntryId = UUID.randomUUID().toString();

        Map<String, String> activeToolNames = new ConcurrentHashMap<>();
        AtomicLong attemptStartNanos = new AtomicLong(System.nanoTime());
        AtomicLong firstOutputNanos = new AtomicLong(0L);
        AtomicBoolean doomLoopBroken = new AtomicBoolean(false);
        AtomicReference<ChatRequest> sentRequestRef = new AtomicReference<>();
        AtomicInteger attemptSeq = new AtomicInteger(0);
        AtomicReference<OutputGuardrailPipeline> pipelineRef = new AtomicReference<>();
        AtomicBoolean emittedDeltaDirectlyToClient = new AtomicBoolean(false);
        StringBuilder rawTextFallback = stepUsageRecorder != null && !hasOutputGuardrails ? new StringBuilder() : null;
        StringBuilder rawThinkingFallback = stepUsageRecorder != null && !hasOutputGuardrails ? new StringBuilder() : null;

        try (AbortSignal.Controller stepAbortCtrl = AbortSignal.createLinked(runSignal)) {
            AbortSignal stepSignal = stepAbortCtrl.signal();
            EagerToolDispatcher eagerDispatcher = (!disableEagerExecution && runConfig.eagerToolExecution() && !forceNoTools)
                    ? new EagerToolDispatcher(runtime, sessionId, runId, assistantMessageEntryId, principal,
                            toolRunner, toolCatalog, runConfig, projectedState, stepSignal, steeringPending,
                            inheritedAttributes)
                    : null;

            if (parallelGate != null) {
                parallelGate.attachStep(stepAbortCtrl, eagerDispatcher, emitter);
            }

            Consumer<AgentEvent> streamSink = event -> {
                if (parallelGate != null) {
                    parallelGate.emitStreamEvent(event);
                } else {
                    if (event instanceof AgentEvent.TextDelta
                            || event instanceof AgentEvent.ThinkingDelta
                            || event instanceof AgentEvent.ToolCallDelta) {
                        emittedDeltaDirectlyToClient.set(true);
                    }
                    AgentLoop.emit(emitter, event);
                }
            };

            Supplier<OutputGuardrailPipeline> openFreshPipeline = () -> {
                OutputGuardrailPipeline prev = pipelineRef.getAndSet(null);
                if (prev != null) {
                    prev.close();
                }
                if (!hasOutputGuardrails) {
                    return null;
                }
                int attempt = attemptSeq.incrementAndGet();
                OutputStreamGuardrail.Context gCtx = new OutputStreamGuardrail.Context(
                        sessionId, runId, turnIndex, stepIndex, attempt,
                        principal, model, projectedState, guardrailAttributes, stepSignal);
                OutputGuardrailPipeline opened = OutputGuardrailPipeline.open(
                        outputGuardrails,
                        gCtx,
                        textChunk -> {
                            firstOutputNanos.compareAndSet(0L, System.nanoTime());
                            streamSink.accept(new AgentEvent.TextDelta(sessionId, runId, textChunk, Instant.now()));
                        },
                        thinkingChunk -> {
                            firstOutputNanos.compareAndSet(0L, System.nanoTime());
                            streamSink.accept(new AgentEvent.ThinkingDelta(sessionId, runId, thinkingChunk, Instant.now()));
                        },
                        decision -> {
                            stepAbortCtrl.abort("Output guardrail blocked: " + decision.code());
                            if (eagerDispatcher != null) {
                                eagerDispatcher.cancelAndDiscard();
                            }
                            if (parallelGate != null) {
                                parallelGate.cancelBecauseOutputBlocked();
                            }
                        }
                );
                pipelineRef.set(opened);
                return opened;
            };

            StepInterceptor.Chain terminal = ctx -> {
                if (eagerDispatcher != null) {
                    eagerDispatcher.resetForRetry();
                }
                if (parallelGate != null) {
                    parallelGate.resetForRetry();
                }
                firstOutputNanos.set(0L);
                attemptStartNanos.set(System.nanoTime());
                activeToolNames.clear();
                if (rawTextFallback != null) {
                    rawTextFallback.setLength(0);
                }
                if (rawThinkingFallback != null) {
                    rawThinkingFallback.setLength(0);
                }
                sentRequestRef.set(ctx.request());
                openFreshPipeline.get();

                return llmClient.stream(ctx.request(), stepSignal, streamEvent -> {
                    OutputGuardrailPipeline activePipeline = pipelineRef.get();
                    if (activePipeline != null && activePipeline.isBlocked()) {
                        return;
                    }
                    if (streamEvent instanceof StreamEvent.TextDelta td) {
                        if (activePipeline != null) {
                            activePipeline.onStreamChunk(OutputStreamGuardrail.Channel.TEXT, td.delta());
                        } else {
                            if (rawTextFallback != null && td.delta() != null) {
                                rawTextFallback.append(td.delta());
                            }
                            firstOutputNanos.compareAndSet(0L, System.nanoTime());
                            streamSink.accept(new AgentEvent.TextDelta(sessionId, runId, td.delta(), Instant.now()));
                        }
                    } else if (streamEvent instanceof StreamEvent.ThinkingDelta th) {
                        if (activePipeline != null) {
                            activePipeline.onStreamChunk(OutputStreamGuardrail.Channel.THINKING, th.delta());
                        } else {
                            if (rawThinkingFallback != null && th.delta() != null) {
                                rawThinkingFallback.append(th.delta());
                            }
                            firstOutputNanos.compareAndSet(0L, System.nanoTime());
                            streamSink.accept(new AgentEvent.ThinkingDelta(sessionId, runId, th.delta(), Instant.now()));
                        }
                    } else if (streamEvent instanceof StreamEvent.ToolCallStart tcs) {
                        firstOutputNanos.compareAndSet(0L, System.nanoTime());
                        activeToolNames.put(tcs.id(), tcs.name());
                        streamSink.accept(new AgentEvent.ToolCallDelta(
                                sessionId, runId, tcs.id(), tcs.name(), "", Instant.now()));
                    } else if (streamEvent instanceof StreamEvent.ToolCallDelta tcd) {
                        firstOutputNanos.compareAndSet(0L, System.nanoTime());
                        String toolName = activeToolNames.getOrDefault(tcd.id(), "");
                        if (toolCatalog.get(toolName) instanceof dev.openhusky.core.interaction.InteractionTool) return;
                        String delta = tcd.argumentsDelta() != null ? tcd.argumentsDelta() : "";
                        streamSink.accept(new AgentEvent.ToolCallDelta(
                                sessionId, runId, tcd.id(), toolName, delta, Instant.now()));
                    } else if (streamEvent instanceof StreamEvent.ToolCallEnd tce) {
                        firstOutputNanos.compareAndSet(0L, System.nanoTime());
                        if (tce.toolCall() != null) {
                            if (parallelGate != null) {
                                parallelGate.onToolCallEnd(tce.toolCall());
                            } else if (eagerDispatcher != null) {
                                eagerDispatcher.onToolCallEnd(tce.toolCall());
                            }
                        }
                    } else if (streamEvent instanceof StreamEvent.RetryScheduled rs) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.resetForRetry();
                        }
                        if (parallelGate != null) {
                            parallelGate.resetForRetry();
                        }
                        firstOutputNanos.set(0L);
                        attemptStartNanos.set(System.nanoTime());
                        activeToolNames.clear();
                        if (rawTextFallback != null) {
                            rawTextFallback.setLength(0);
                        }
                        if (rawThinkingFallback != null) {
                            rawThinkingFallback.setLength(0);
                        }
                        openFreshPipeline.get();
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

            ChatResponse rawResponse = null;
            boolean stepAttemptRecorded = false;
            try {
                try {
                    rawResponse = chain.proceed(new StepInterceptor.Context(
                            sessionId, runId, stepIndex, request, safeEmitter,
                            principal, stepSignal, turnIndex));
                } catch (AbortSignal.AbortedException aborted) {
                    if (runSignal.isAborted()) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                        }
                        recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model, null, null,
                                sentRequestRef.get(), effectiveEstimator,
                                rawGeneratedText(pipelineRef.get(), rawTextFallback),
                                rawGeneratedThinking(pipelineRef.get(), rawThinkingFallback), true);
                        stepAttemptRecorded = true;
                        throw new AbortSignal.AbortedException(runSignal.reason());
                    }
                    // Check if parallel input guardrail or output stream guardrail aborted stepSignal
                    if (parallelGate != null && parallelGate.isBlocked()) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                        }
                        TokenUsage estUsage = recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model, null, null,
                                sentRequestRef.get(), effectiveEstimator,
                                rawGeneratedText(pipelineRef.get(), rawTextFallback),
                                rawGeneratedThinking(pipelineRef.get(), rawThinkingFallback), true);
                        stepAttemptRecorded = true;
                        return buildParallelBlockedResult(
                                parallelGate.currentBlockOutcome(), model, estUsage, stepSnapshotFrom(projectionSnapshot),
                                toolCatalog, runConfig, binding);
                    }
                    if (parallelGate != null && parallelGate.isFailed()) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                        }
                        recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model, null, null,
                                sentRequestRef.get(), effectiveEstimator,
                                rawGeneratedText(pipelineRef.get(), rawTextFallback),
                                rawGeneratedThinking(pipelineRef.get(), rawThinkingFallback), true);
                        stepAttemptRecorded = true;
                        throw wrapFailure(parallelGate.currentFailure());
                    }
                    OutputGuardrailPipeline activePipeline = pipelineRef.get();
                    if (activePipeline != null && activePipeline.isBlocked()) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                        }
                        TokenUsage estUsage = recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model, null, null,
                                sentRequestRef.get(), effectiveEstimator,
                                activePipeline.rawGeneratedText(), activePipeline.rawGeneratedThinking(), true);
                        stepAttemptRecorded = true;
                        return finalizeOutputBlockedStep(
                                runId, windowState, fencingToken, model, null, estUsage,
                                activePipeline.blockDecision(),
                                hasEmittedDeltaToClient(parallelGate, emittedDeltaDirectlyToClient),
                                parallelGate, emitter, projectionSnapshot, toolCatalog,
                                attemptStartNanos.get(), firstOutputNanos.get(), runConfig, binding);
                    }
                    if (eagerDispatcher != null) {
                        eagerDispatcher.cancelAndDiscard();
                    }
                    recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model, null, null,
                            sentRequestRef.get(), effectiveEstimator,
                            rawGeneratedText(pipelineRef.get(), rawTextFallback),
                            rawGeneratedThinking(pipelineRef.get(), rawThinkingFallback), true);
                    stepAttemptRecorded = true;
                    throw aborted;
                }

                // Stream completed normally (or returned partial response). Check external abort first.
                if (runSignal.isAborted()) {
                    if (eagerDispatcher != null) {
                        eagerDispatcher.cancelAndDiscard();
                    }
                    recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model,
                            rawResponse != null ? rawResponse.modelId() : null,
                            rawResponse != null ? rawResponse.usage() : null,
                            sentRequestRef.get(), effectiveEstimator,
                            rawGeneratedText(pipelineRef.get(), rawTextFallback),
                            rawGeneratedThinking(pipelineRef.get(), rawThinkingFallback), true);
                    stepAttemptRecorded = true;
                    throw new AbortSignal.AbortedException(runSignal.reason());
                }

                // Finish output guardrail pipeline (non-streaming fallback + onComplete flush + reconstruction).
                ChatResponse effectiveResponse = rawResponse;
                OutputGuardrailPipeline activePipeline = pipelineRef.get();
                if (activePipeline != null) {
                    if (!activePipeline.isBlocked()) {
                        effectiveResponse = activePipeline.finishAndReconstruct(rawResponse);
                    }
                    if (runSignal.isAborted()) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                        }
                        recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model,
                                rawResponse != null ? rawResponse.modelId() : null,
                                rawResponse != null ? rawResponse.usage() : null,
                                sentRequestRef.get(), effectiveEstimator,
                                activePipeline.rawGeneratedText(), activePipeline.rawGeneratedThinking(), true);
                        stepAttemptRecorded = true;
                        throw new AbortSignal.AbortedException(runSignal.reason());
                    }
                    // If parallel input gate blocked first during finishAndReconstruct, let parallel block win.
                    if (parallelGate != null && parallelGate.isBlocked()) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                        }
                        TokenUsage used = recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model,
                                rawResponse != null ? rawResponse.modelId() : null,
                                rawResponse != null ? rawResponse.usage() : null,
                                sentRequestRef.get(), effectiveEstimator,
                                activePipeline.rawGeneratedText(), activePipeline.rawGeneratedThinking(), true);
                        stepAttemptRecorded = true;
                        return buildParallelBlockedResult(
                                parallelGate.currentBlockOutcome(), model, used, projectionSnapshot, toolCatalog,
                                runConfig, binding);
                    }
                    if (activePipeline.isBlocked()) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                        }
                        TokenUsage used = recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model,
                                rawResponse != null ? rawResponse.modelId() : null,
                                rawResponse != null ? rawResponse.usage() : null,
                                sentRequestRef.get(), effectiveEstimator,
                                activePipeline.rawGeneratedText(), activePipeline.rawGeneratedThinking(), true);
                        stepAttemptRecorded = true;
                        return finalizeOutputBlockedStep(
                                runId, windowState, fencingToken, model,
                                rawResponse != null ? rawResponse.modelId() : null,
                                used, activePipeline.blockDecision(),
                                hasEmittedDeltaToClient(parallelGate, emittedDeltaDirectlyToClient),
                                parallelGate, emitter, projectionSnapshot, toolCatalog,
                                attemptStartNanos.get(), firstOutputNanos.get(), runConfig, binding);
                    }
                }

                // End-of-step settlement barrier for PARALLEL_TRIPWIRE input guardrails.
                if (parallelGate != null) {
                    ParallelGuardrailGate.Settlement settlement = parallelGate.awaitSettled(runSignal);
                    if (settlement.blocked()) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                        }
                        TokenUsage used = recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model,
                                rawResponse != null ? rawResponse.modelId() : null,
                                rawResponse != null ? rawResponse.usage() : null,
                                sentRequestRef.get(), effectiveEstimator,
                                rawGeneratedText(activePipeline, rawTextFallback),
                                rawGeneratedThinking(activePipeline, rawThinkingFallback), true);
                        stepAttemptRecorded = true;
                        return buildParallelBlockedResult(
                                settlement.blockOutcome(), model, used, projectionSnapshot, toolCatalog,
                                runConfig, binding);
                    }
                    if (settlement.failed()) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                        }
                        recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model,
                                rawResponse != null ? rawResponse.modelId() : null,
                                rawResponse != null ? rawResponse.usage() : null,
                                sentRequestRef.get(), effectiveEstimator,
                                rawGeneratedText(activePipeline, rawTextFallback),
                                rawGeneratedThinking(activePipeline, rawThinkingFallback), true);
                        stepAttemptRecorded = true;
                        throw wrapFailure(settlement.failure());
                    }
                    if (settlement.passed()) {
                        commitStagedUserMessageIfNeeded(parallelGate, windowState, fencingToken);
                    }
                }

                // Emit GuardrailTriggered(OUTPUT, MODIFY) for any output guardrail that rewrote text.
                if (activePipeline != null) {
                    for (String modName : activePipeline.modifyingGuardrailNames()) {
                        AgentLoop.emit(emitter, new AgentEvent.GuardrailTriggered(
                                sessionId, runId, GuardrailDirection.OUTPUT, modName,
                                "OUTPUT_MODIFIED", "Output modified by guardrail",
                                GuardrailAction.MODIFY, false, Instant.now()));
                    }
                }

                // Record normal step usage into QuotaPolicy.
                recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model,
                        effectiveResponse != null ? effectiveResponse.modelId() : null,
                        effectiveResponse != null ? effectiveResponse.usage() : null,
                        sentRequestRef.get(), effectiveEstimator,
                        rawGeneratedText(activePipeline, rawTextFallback),
                        rawGeneratedThinking(activePipeline, rawThinkingFallback), false);
                stepAttemptRecorded = true;

                long endNanos = System.nanoTime();
                long firstNanos = firstOutputNanos.get();
                long startNanos = attemptStartNanos.get();
                long totalMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos));
                long ttftMs = firstNanos > 0L
                        ? Math.max(0L, Math.min(totalMs, TimeUnit.NANOSECONDS.toMillis(firstNanos - startNanos)))
                        : totalMs;
                long generationMs = Math.max(0L, totalMs - ttftMs);
                ChatRequest sentRequest = sentRequestRef.get();
                Integer sentRequestTokens = null;
                String sentEstimatorId = null;
                if (sentRequest != null
                        && effectiveResponse != null
                        && effectiveResponse.message() != null
                        && effectiveResponse.message().usage() != null
                        && effectiveResponse.message().usage().totalInputTokens() > 0) {
                    sentRequestTokens = ContextPipeline.estimateRequestTokens(
                            sentRequest.systemPrompt(), sentRequest.tools(), sentRequest.messages(), effectiveEstimator);
                    sentEstimatorId = ContextPipeline.estimatorFingerprint(effectiveEstimator);
                }
                ChatResponse enriched = withStepMetadata(
                        effectiveResponse, ttftMs, generationMs, Math.max(1L, totalMs), sentRequestTokens, sentEstimatorId);
                return new ModelStepResult(
                        enriched, assistantMessageEntryId, ttftMs, generationMs, totalMs, doomLoopBroken.get(),
                        false, null, eagerDispatcher, projectionSnapshot, toolCatalog, runConfig, binding);
            } catch (ContextOverflowException overflow) {
                if (eagerDispatcher != null) {
                    eagerDispatcher.cancelAndDiscard();
                }
                throw overflow;
            } catch (Throwable t) {
                if (eagerDispatcher != null) {
                    eagerDispatcher.cancelAndDiscard();
                }
                if (!stepAttemptRecorded && sentRequestRef.get() != null) {
                    recordUsageIfConfigured(stepUsageRecorder, turnIndex, stepIndex, model, null, null,
                            sentRequestRef.get(), effectiveEstimator,
                            rawGeneratedText(pipelineRef.get(), rawTextFallback),
                            rawGeneratedThinking(pipelineRef.get(), rawThinkingFallback), true);
                }
                throw t;
            } finally {
                OutputGuardrailPipeline remaining = pipelineRef.getAndSet(null);
                if (remaining != null) {
                    remaining.close();
                }
            }
        }
    }

    private ModelStepResult finalizeOutputBlockedStep(String runId,
                                                      RunWindowState windowState,
                                                      long fencingToken,
                                                      ModelSpec model,
                                                      String responseModelId,
                                                      TokenUsage effectiveUsage,
                                                      OutputGuardrailPipeline.BlockDecision decision,
                                                      boolean hasEmittedDeltaToClient,
                                                      ParallelGuardrailGate parallelGate,
                                                      Consumer<AgentEvent> emitter,
                                                      StepProjectionSnapshot projectionSnapshot,
                                                      ResolvedToolCatalog toolCatalog,
                                                      long startNanos,
                                                      long firstNanos,
                                                      EffectiveRunConfig runConfig,
                                                      AgentSession.ModelBinding binding) {
        if (parallelGate != null) {
            parallelGate.cancelBecauseOutputBlocked();
            // If parallel input guardrail already PASSED before output tripped, commit staged user msg
            // so a refusal AssistantMessage has its corresponding UserMessage in SessionStore.
            commitStagedUserMessageIfNeeded(parallelGate, windowState, fencingToken);
        }

        boolean effectiveRetract = decision.retractPreviousRequested() && hasEmittedDeltaToClient;
        AgentLoop.emit(emitter, new AgentEvent.GuardrailTriggered(
                sessionId, runId, GuardrailDirection.OUTPUT, decision.guardrailName(),
                decision.code(), decision.reason(), GuardrailAction.BLOCK, effectiveRetract, Instant.now()));

        String replacement = decision.replacementText() != null ? decision.replacementText() : "";
        List<ContentBlock> content;
        if (!replacement.isEmpty()) {
            // Always emit replacement on Channel.TEXT (even if blocked during Channel.THINKING).
            AgentLoop.emit(emitter, new AgentEvent.TextDelta(sessionId, runId, replacement, Instant.now()));
            content = List.of(new ContentBlock.TextBlock(replacement));
        } else {
            content = List.of();
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("guardrailBlocked", Boolean.TRUE);
        meta.put("guardrailName", decision.guardrailName());
        meta.put("guardrailCode", decision.code());
        meta.put("guardrailReason", decision.reason());

        TokenUsage safeUsage = effectiveUsage != null ? effectiveUsage : TokenUsage.ZERO;
        Message.AssistantMessage refusal = new Message.AssistantMessage(content, StopReason.END_TURN, safeUsage, meta);
        String effectiveModelId = responseModelId != null ? responseModelId : (model != null ? model.id() : null);
        ChatResponse response = new ChatResponse(refusal, StopReason.END_TURN, safeUsage, effectiveModelId);

        long endNanos = System.nanoTime();
        long totalMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos));
        long ttftMs = firstNanos > 0L
                ? Math.max(0L, Math.min(totalMs, TimeUnit.NANOSECONDS.toMillis(firstNanos - startNanos)))
                : totalMs;
        long generationMs = Math.max(0L, totalMs - ttftMs);

        return new ModelStepResult(
                response, UUID.randomUUID().toString(), ttftMs, generationMs, totalMs, false,
                true, null, null, projectionSnapshot, toolCatalog, runConfig, binding);
    }

    private static ModelStepResult buildParallelBlockedResult(ParallelGuardrailGate.BlockOutcome blockOutcome,
                                                              ModelSpec model,
                                                              StepProjectionSnapshot projectionSnapshot,
                                                              ResolvedToolCatalog toolCatalog,
                                                              EffectiveRunConfig runConfig,
                                                              AgentSession.ModelBinding binding) {
        return buildParallelBlockedResult(blockOutcome, model, TokenUsage.ZERO, projectionSnapshot, toolCatalog,
                runConfig, binding);
    }

    private static ModelStepResult buildParallelBlockedResult(ParallelGuardrailGate.BlockOutcome blockOutcome,
                                                              ModelSpec model,
                                                              TokenUsage usage,
                                                              StepProjectionSnapshot projectionSnapshot,
                                                              ResolvedToolCatalog toolCatalog,
                                                              EffectiveRunConfig runConfig,
                                                              AgentSession.ModelBinding binding) {
        TokenUsage safeUsage = usage != null ? usage : TokenUsage.ZERO;
        Message.AssistantMessage empty = new Message.AssistantMessage(List.of(), StopReason.END_TURN, safeUsage, Map.of());
        ChatResponse resp = new ChatResponse(empty, StopReason.END_TURN, safeUsage, model != null ? model.id() : null);
        return new ModelStepResult(resp, UUID.randomUUID().toString(), 0L, 0L, 0L, false, false, blockOutcome, null,
                projectionSnapshot, toolCatalog, runConfig, binding);
    }

    private static StepProjectionSnapshot stepSnapshotFrom(StepProjectionSnapshot snap) {
        return snap;
    }

    private static void commitStagedUserMessageIfNeeded(ParallelGuardrailGate parallelGate,
                                                        RunWindowState windowState,
                                                        long fencingToken) {
        if (parallelGate != null && parallelGate.markCommittedAndRunSideEffect()) {
            windowState.appendFenced(fencingToken, parentId ->
                    new SessionEntry.MessageEntry(UUID.randomUUID().toString(), parentId, Instant.now(),
                            parallelGate.stagedMessage()));
        }
    }

    private static List<Message> appendStagedMessageIfPresent(List<Message> messages,
                                                              ParallelGuardrailGate parallelGate) {
        if (parallelGate == null) {
            return messages;
        }
        List<Message> combined = new ArrayList<>(messages.size() + 1);
        combined.addAll(messages);
        combined.add(parallelGate.stagedMessage());
        return List.copyOf(combined);
    }

    private static boolean hasEmittedDeltaToClient(ParallelGuardrailGate parallelGate,
                                                   AtomicBoolean emittedDirectly) {
        if (parallelGate != null) {
            return parallelGate.hasEmittedAnyDeltaToClient();
        }
        return emittedDirectly.get();
    }

    private static String rawGeneratedText(OutputGuardrailPipeline pipeline, StringBuilder fallback) {
        if (pipeline != null) {
            return pipeline.rawGeneratedText();
        }
        return fallback != null ? fallback.toString() : "";
    }

    private static String rawGeneratedThinking(OutputGuardrailPipeline pipeline, StringBuilder fallback) {
        if (pipeline != null) {
            return pipeline.rawGeneratedThinking();
        }
        return fallback != null ? fallback.toString() : "";
    }

    private static TokenUsage recordUsageIfConfigured(StepUsageRecorder recorder,
                                                      int turnIndex,
                                                      int stepIndex,
                                                      ModelSpec model,
                                                      String responseModelId,
                                                      TokenUsage providerUsage,
                                                      ChatRequest sentRequest,
                                                      TokenEstimator estimator,
                                                      String rawText,
                                                      String rawThinking,
                                                      boolean abortedOrBlocked) {
        TokenUsage effectiveUsage;
        boolean estimated = false;
        if (providerUsage != null && providerUsage.totalTokens() > 0) {
            effectiveUsage = providerUsage;
        } else if (abortedOrBlocked) {
            int estIn = sentRequest != null
                    ? ContextPipeline.estimateRequestTokens(
                            sentRequest.systemPrompt(), sentRequest.tools(), sentRequest.messages(), estimator)
                    : 0;
            String combinedOut = (rawText != null ? rawText : "") + (rawThinking != null ? rawThinking : "");
            int estOut = combinedOut.isEmpty() ? 0 : estimator.estimateText(combinedOut);
            effectiveUsage = new TokenUsage(estIn, estOut, 0, 0);
            estimated = true;
        } else {
            effectiveUsage = providerUsage != null ? providerUsage : TokenUsage.ZERO;
        }

        if (recorder != null) {
            double costUsd = calculateStepCostUsd(model, responseModelId, effectiveUsage);
            try {
                recorder.record(new QuotaPolicy.StepUsageReport(
                        turnIndex, stepIndex, model, responseModelId, effectiveUsage, costUsd, estimated, abortedOrBlocked));
            } catch (Throwable t) {
                LOG.warn("QuotaPolicy.recordStepUsage threw exception at step {}: {}", stepIndex, t.getMessage(), t);
            }
        }
        return effectiveUsage;
    }

    static double calculateStepCostUsd(ModelSpec model, String responseModelId, TokenUsage usage) {
        if (usage == null || usage.totalTokens() <= 0) {
            return 0.0;
        }
        ModelCatalog catalog = ModelCatalog.defaults();
        if (model != null && model.pricing() != null && !ModelSpec.Pricing.ZERO.equals(model.pricing())) {
            return catalog.calculateCost(model, usage).totalCostUsd().doubleValue();
        }
        if (responseModelId != null && !responseModelId.isBlank()) {
            double byResp = catalog.calculateCost(responseModelId, usage).totalCostUsd().doubleValue();
            if (byResp > 0.0) {
                return byResp;
            }
        }
        if (model != null && model.id() != null && !model.id().isBlank()) {
            return catalog.calculateCost(model.id(), usage).totalCostUsd().doubleValue();
        }
        return 0.0;
    }

    private static RuntimeException wrapFailure(Throwable failure) {
        if (failure instanceof RuntimeException re) {
            return re;
        }
        if (failure instanceof Error err) {
            throw err;
        }
        return new IllegalStateException("Parallel input guardrail failed: "
                + (failure != null ? failure.getMessage() : "unknown"), failure);
    }

    static void persistCompactionEntry(SessionStore store,
                                       String sessionId,
                                       long fencingToken,
                                       List<SessionEntry> branch,
                                       ContextPipeline.PreparedContext prepared) {
        CompactionPayload payload = buildCompactionPayload(sessionId, branch, prepared);
        persistCompactionPayload(
                sessionId,
                payload,
                factory -> store.appendToLeafFenced(sessionId, fencingToken, factory),
                () -> store.loadHead(sessionId));
    }

    static void persistCompactionEntry(RunWindowState windowState,
                                       String sessionId,
                                       long fencingToken,
                                       List<SessionEntry> branch,
                                       ContextPipeline.PreparedContext prepared) {
        CompactionPayload payload = buildCompactionPayload(sessionId, branch, prepared);
        persistCompactionPayload(
                sessionId,
                payload,
                factory -> windowState.appendFenced(fencingToken, factory),
                windowState::loadHead);
    }

    private static void persistCompactionPayload(
            String sessionId,
            CompactionPayload initialPayload,
            Function<Function<String, SessionEntry>, SessionEntry> fencedAppender,
            Supplier<Optional<SessionHead>> headLoader
    ) {
        if (initialPayload.firstKeptEntryId() != null) {
            fencedAppender.apply(parentId -> initialPayload.toEntry(parentId, initialPayload.baseSnapshot()));
            return;
        }
        String expectedLeafId = initialPayload.expectedLeafId();
        BranchSnapshot baseSnapshot = initialPayload.baseSnapshot();
        for (int attempt = 0; ; attempt++) {
            final String attemptExpectedLeaf = expectedLeafId;
            final BranchSnapshot attemptBaseSnapshot = baseSnapshot;
            try {
                fencedAppender.apply(parentId -> {
                    if (!Objects.equals(parentId, attemptExpectedLeaf)) {
                        throw new StaleSessionWriteException(
                                sessionId,
                                attemptExpectedLeaf,
                                null,
                                "Active leaf advanced concurrently during full compaction");
                    }
                    return initialPayload.toEntry(parentId, attemptBaseSnapshot);
                });
                return;
            } catch (StaleSessionWriteException ex) {
                if (ex.expectedEpoch() != null || attempt >= MAX_COMPACTION_CAS_RETRIES) {
                    throw ex;
                }
                Optional<SessionHead> headOpt = headLoader.get();
                expectedLeafId = headOpt.map(SessionHead::activeLeafId).orElse(null);
                baseSnapshot = headOpt.map(SessionHead::snapshot).orElse(BranchSnapshot.EMPTY);
            }
        }
    }

    private static CompactionPayload buildCompactionPayload(String sessionId,
                                                            List<SessionEntry> branch,
                                                            ContextPipeline.PreparedContext prepared) {
        String firstKeptEntryId = prepared.firstKeptEntryId();
        String effectiveFirstKeptId = (firstKeptEntryId == null || firstKeptEntryId.isBlank()) ? null : firstKeptEntryId;
        if (effectiveFirstKeptId != null) {
            boolean found = false;
            if (branch != null) {
                for (SessionEntry entry : branch) {
                    if (effectiveFirstKeptId.equals(entry.id())) {
                        found = true;
                        break;
                    }
                }
            }
            if (!found) {
                LOG.warn("Compaction firstKeptEntryId '{}' was not found in active branch of session '{}' ({} entries); "
                                + "normalizing to full compaction, check custom ContextStrategy / CutPointSelector configuration.",
                        effectiveFirstKeptId, sessionId, branch == null ? 0 : branch.size());
                effectiveFirstKeptId = null;
            }
        }
        String expectedLeafId = (branch == null || branch.isEmpty()) ? null : branch.get(branch.size() - 1).id();
        BranchSnapshot baseSnapshot = SessionProjector.computeBaseSnapshot(branch, effectiveFirstKeptId);
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (prepared.compactionMetadata() != null && !prepared.compactionMetadata().isEmpty()) {
            metadata.putAll(prepared.compactionMetadata());
        }
        ControlPlaneBridge.foldCommittedSchedules(branch, metadata);
        metadata.put("messagesBefore", prepared.messagesBefore());
        metadata.put("messagesAfter", prepared.messagesAfter());
        return new CompactionPayload(
                prepared.compactionSummary() != null ? prepared.compactionSummary() : "",
                effectiveFirstKeptId,
                expectedLeafId,
                prepared.tokensBefore(),
                metadata,
                baseSnapshot
        );
    }

    private record CompactionPayload(
            String summary,
            String firstKeptEntryId,
            String expectedLeafId,
            int tokensBefore,
            Map<String, Object> metadata,
            BranchSnapshot baseSnapshot
    ) {
        SessionEntry.CompactionEntry toEntry(String parentId, BranchSnapshot effectiveBaseSnapshot) {
            return new SessionEntry.CompactionEntry(
                    UUID.randomUUID().toString(),
                    parentId,
                    Instant.now(),
                    summary,
                    firstKeptEntryId,
                    tokensBefore,
                    metadata,
                    effectiveBaseSnapshot
            );
        }
    }

    void recordCompactionIfApplied(String runId,
                                   RunWindowState windowState,
                                   List<SessionEntry> branch,
                                   ContextPipeline.PreparedContext prepared,
                                   AbortSignal signal,
                                   Consumer<AgentEvent> emitter,
                                   long fencingToken) {
        if (!prepared.compacted()) {
            return;
        }
        signal.throwIfAborted();
        persistCompactionEntry(windowState, sessionId, fencingToken, branch, prepared);
        AgentLoop.emit(emitter, new AgentEvent.CompactionApplied(
                sessionId, runId, prepared.messagesBefore(), prepared.messagesAfter(), Instant.now()));
    }

    private static ChatResponse withStepMetadata(ChatResponse response,
                                                 long ttftMs,
                                                 long generationMs,
                                                 long durationMs,
                                                 Integer sentRequestTokens,
                                                 String sentEstimatorId) {
        if (response == null || response.message() == null) {
            return response;
        }
        Message.AssistantMessage orig = response.message();
        Map<String, Object> merged = new LinkedHashMap<>(orig.metadata());
        merged.put("ttftMs", ttftMs);
        merged.put("generationMs", generationMs);
        merged.put("durationMs", durationMs);
        if (sentRequestTokens != null) {
            merged.put(ContextPipeline.META_SENT_REQUEST_TOKENS, sentRequestTokens);
        }
        if (sentEstimatorId != null) {
            merged.put(ContextPipeline.META_SENT_ESTIMATOR_ID, sentEstimatorId);
        }
        Message.AssistantMessage enriched = new Message.AssistantMessage(
                orig.content(), orig.stopReason(), orig.usage(), merged);
        return new ChatResponse(enriched, response.stopReason(), response.usage(), response.modelId());
    }
}
