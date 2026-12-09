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
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.context.HeuristicTokenEstimator;
import dev.openhusky.core.context.TokenEstimator;
import dev.openhusky.core.context.ToolPairSanitizer;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Stateless collaborator executing a single LLM step: proactive context compaction,
 * {@link ChatRequest} assembly, {@link StepInterceptor} waterfall execution with TTFT/generation
 * telemetry and {@link StreamEvent} translation, {@link EagerToolDispatcher} lifecycle cleanup on
 * failure, and single-retry emergency compaction on {@link ContextOverflowException}.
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

    record ModelStepResult(
            ChatResponse response,
            long ttftMs,
            long generationMs,
            long totalMs,
            boolean doomLoopBroken,
            EagerToolDispatcher eagerDispatcher,
            StepProjectionSnapshot projectionSnapshot
    ) {}

    ModelStepResult executeModelStep(String runId,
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
                                     long fencingToken) {
        signal.throwIfAborted();
        long policyGen = AgentLoop.effectivePolicyState(runtime, runConfig.policyStateSupplier()).generation();
        RunWindowState.Snapshot windowSnapshot = windowState.snapshotBranchAndProjection();
        List<SessionEntry> branch = windowSnapshot.branch();
        SessionProjection projection = windowSnapshot.projection();
        StepProjectionSnapshot stepSnapshot = StepProjectionSnapshot.from(projection, policyGen);

        ModelSpec model = binding.model();
        LlmClient llmClient = binding.client();
        ReasoningEffort effort = binding.reasoningEffort();
        ContextStrategy strategy = runConfig.contextStrategy();
        TokenEstimator stepEstimator = strategy instanceof ContextPipeline cp
                ? cp.tokenEstimator()
                : HeuristicTokenEstimator.DEFAULT;

        List<ToolSpec> visibleTools = resolveVisibleTools(runConfig, forceNoTools);
        String systemPrompt = resolveSystemPrompt(model, runConfig, projection.state());

        ContextStrategy.Request contextRequest = new ContextStrategy.Request(
                sessionId, principal, branch, projection, model, llmClient,
                systemPrompt, visibleTools, ContextPipeline.CompactionMode.PROACTIVE,
                runConfig.maxRecentTurnsOverride(), signal);
        ContextPipeline.PreparedContext prepared = strategy.prepare(contextRequest);
        if (prepared == null) {
            throw new IllegalStateException(
                    "ContextStrategy.prepare() returned null for session '" + sessionId
                            + "' (mode=PROACTIVE, strategy=" + strategy.getClass().getName() + ")");
        }
        signal.throwIfAborted();
        recordCompactionIfApplied(runId, windowState, branch, prepared, signal, emitter, fencingToken);

        List<Message> safeMessages = ToolPairSanitizer.sanitize(prepared.messages());
        ChatRequest request = assembleChatRequest(
                model, effort, runConfig, systemPrompt, visibleTools, safeMessages, responseFormat);
        EagerToolDispatcher eagerDispatcher = (runConfig.eagerToolExecution() && !forceNoTools)
                ? new EagerToolDispatcher(runtime, sessionId, runId, principal, toolRunner, runConfig,
                        projection.state(), signal, steeringPending, inheritedAttributes)
                : null;
        try {
            return invokeStepChain(
                    runId, stepIndex, llmClient, request, signal, emitter, eagerDispatcher, stepEstimator, stepSnapshot);
        } catch (ContextOverflowException overflow) {
            if (eagerDispatcher != null) {
                eagerDispatcher.cancelAndDiscard();
            }
            signal.throwIfAborted();
            final List<SessionEntry> emergencyBranch;
            final SessionProjection retryProjection;
            final StepProjectionSnapshot retrySnapshot;
            if (prepared.compacted()) {
                long retryPolicyGen = AgentLoop.effectivePolicyState(runtime, runConfig.policyStateSupplier()).generation();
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
                    ? resolveSystemPrompt(model, runConfig, retryState)
                    : systemPrompt;
            ContextStrategy.Request emergencyRequest = new ContextStrategy.Request(
                    sessionId, principal, emergencyBranch, retryProjection, model, llmClient,
                    retrySystemPrompt, visibleTools, ContextPipeline.CompactionMode.EMERGENCY,
                    runConfig.maxRecentTurnsOverride(), signal);
            ContextPipeline.PreparedContext emergency = strategy.prepare(emergencyRequest);
            if (emergency == null) {
                throw new IllegalStateException(
                        "ContextStrategy.prepare() returned null for session '" + sessionId
                                + "' (mode=EMERGENCY, strategy=" + strategy.getClass().getName() + ")");
            }
            signal.throwIfAborted();
            List<Message> emergencySafeMessages = ToolPairSanitizer.sanitize(emergency.messages());
            boolean reducedContext = !emergencySafeMessages.isEmpty()
                    && (emergencySafeMessages.size() < safeMessages.size()
                            || stepEstimator.estimateMessages(emergencySafeMessages)
                                    < stepEstimator.estimateMessages(safeMessages));
            if (!emergency.compacted() && !reducedContext) {
                throw overflow;
            }
            recordCompactionIfApplied(runId, windowState, emergencyBranch, emergency, signal, emitter, fencingToken);
            ChatRequest retriedRequest = assembleChatRequest(
                    model, effort, runConfig, retrySystemPrompt, visibleTools, emergencySafeMessages, responseFormat);
            EagerToolDispatcher retryEager = (runConfig.eagerToolExecution() && !forceNoTools)
                    ? new EagerToolDispatcher(runtime, sessionId, runId, principal, toolRunner, runConfig,
                            retryState, signal, steeringPending, inheritedAttributes)
                    : null;
            try {
                return invokeStepChain(
                        runId, stepIndex, llmClient, retriedRequest, signal, emitter, retryEager, stepEstimator, retrySnapshot);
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
                                    EagerToolDispatcher eagerDispatcher,
                                    TokenEstimator estimator,
                                    StepProjectionSnapshot projectionSnapshot) {
        TokenEstimator effectiveEstimator = estimator == null ? HeuristicTokenEstimator.DEFAULT : estimator;
        Map<String, String> activeToolNames = new ConcurrentHashMap<>();
        AtomicLong attemptStartNanos = new AtomicLong(System.nanoTime());
        AtomicLong firstOutputNanos = new AtomicLong(0L);
        AtomicBoolean doomLoopBroken = new AtomicBoolean(false);
        AtomicReference<ChatRequest> sentRequestRef = new AtomicReference<>();
        StepInterceptor.Chain terminal = ctx -> {
            if (eagerDispatcher != null) {
                eagerDispatcher.resetForRetry();
            }
            firstOutputNanos.set(0L);
            attemptStartNanos.set(System.nanoTime());
            activeToolNames.clear();
            sentRequestRef.set(ctx.request());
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
        ChatRequest sentRequest = sentRequestRef.get();
        Integer sentRequestTokens = null;
        String sentEstimatorId = null;
        if (sentRequest != null
                && response != null
                && response.message() != null
                && response.message().usage() != null
                && response.message().usage().totalInputTokens() > 0) {
            sentRequestTokens = ContextPipeline.estimateRequestTokens(
                    sentRequest.systemPrompt(), sentRequest.tools(), sentRequest.messages(), effectiveEstimator);
            sentEstimatorId = ContextPipeline.estimatorFingerprint(effectiveEstimator);
        }
        ChatResponse enriched = withStepMetadata(
                response, ttftMs, generationMs, Math.max(1L, totalMs), sentRequestTokens, sentEstimatorId);
        return new ModelStepResult(
                enriched, ttftMs, generationMs, totalMs, doomLoopBroken.get(), eagerDispatcher, projectionSnapshot);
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
