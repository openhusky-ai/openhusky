package dev.openhusky.core.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Stateful session handle exposing the Control Track ({@code prompt}, {@code resumeApproval},
 * {@code steer}, {@code followUp}, {@code abort}, {@code fork}, {@code setModel},
 * {@code setReasoningEffort}, {@code compactNow}) and subscribing to the unified
 * {@link AgentEvent} stream.
 */
public final class AgentSession {

    private static final Logger LOG = LoggerFactory.getLogger(AgentSession.class);

    /**
     * Atomic snapshot coupling {@code (model, client, reasoningEffort)} so step execution
     * never observes a torn pair during live model hot-switches.
     */
    public record ModelBinding(
            ModelSpec model,
            LlmClient client,
            ReasoningEffort reasoningEffort
    ) {
        public ModelBinding {
            reasoningEffort = reasoningEffort != null ? reasoningEffort : ReasoningEffort.NONE;
        }
    }

    private record BindingState(ModelBinding binding, EventContext eventContext) {}

    /**
     * Monotonically versioned permission policy snapshot used to detect mid-approval policy switches
     * and isolate per-run {@link RunOptions#permissionPolicy()} overrides.
     */
    record PolicyState(long generation, PermissionPolicy policy, boolean perRunOverride) {
        PolicyState {
            Objects.requireNonNull(policy, "policy");
        }

        PolicyState(long generation, PermissionPolicy policy) {
            this(generation, policy, false);
        }
    }

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final AgentLoop loop;
    private final List<Consumer<AgentEvent>> subscribers = new CopyOnWriteArrayList<>();
    private final AtomicReference<AbortSignal.Controller> activeAbort = new AtomicReference<>();
    private final AtomicReference<BindingState> bindingState;
    private final AtomicLong policyGenerationSeq = new AtomicLong(0L);
    private final AtomicReference<PolicyState> policyState;

    AgentSession(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.sessionId = SessionHeader.requireSafeSessionId(sessionId);
        this.principal = principal == null ? Principal.anonymous() : principal;
        Optional<SessionHeader> existingHeader = runtime.sessionStore().getHeader(this.sessionId);
        existingHeader.ifPresent(this::verifyAccess);

        ModelBinding initialBinding = new ModelBinding(
                runtime.modelSpec(),
                runtime.llmClient(),
                runtime.reasoningEffort()
        );
        if (existingHeader.isPresent() && runtime.modelBindingResolver() != null) {
            List<SessionEntry> branch = runtime.sessionStore().getActiveBranch(this.sessionId);
            SessionEntry.ModelChangeEntry activeModel = SessionProjector.project(branch).activeModel();
            if (activeModel != null) {
                ReasoningEffort effort = parseReasoningEffort(activeModel.reasoningEffort());
                Optional<ModelBinding> rehydrated = runtime.modelBindingResolver().resolve(
                        activeModel.providerId(), activeModel.modelId(), effort, this.principal);
                if (rehydrated != null && rehydrated.isPresent()) {
                    initialBinding = rehydrated.get();
                }
            }
        }
        this.bindingState = new AtomicReference<>(new BindingState(
                initialBinding,
                new EventContext(this.sessionId, this.principal, initialBinding.model())
        ));
        this.policyState = new AtomicReference<>(new PolicyState(0L, runtime.permissionPolicy(), false));
        this.loop = new AgentLoop(runtime, sessionId, this.principal);
    }

    public String sessionId() {
        return sessionId;
    }

    public Principal principal() {
        return principal;
    }

    public ModelBinding modelBinding() {
        return bindingState.get().binding();
    }

    public ModelSpec activeModel() {
        return bindingState.get().binding().model();
    }

    public ReasoningEffort activeReasoningEffort() {
        return bindingState.get().binding().reasoningEffort();
    }

    LlmClient activeLlmClient() {
        return bindingState.get().binding().client();
    }

    /**
     * Switches to another model on the SAME provider and wire protocol, retaining the current
     * {@link LlmClient} and {@link ReasoningEffort}. Throws {@link IllegalArgumentException} if
     * either the provider or wire protocol differs (use {@link #setModel(ModelSpec, LlmClient)}
     * or {@link #setModel(ModelSpec, LlmClient, ReasoningEffort)} instead).
     */
    public void setModel(ModelSpec model) {
        Objects.requireNonNull(model, "model");
        ensureSessionAuthorizedAndCreated();
        BindingState updated = bindingState.updateAndGet(current -> {
            ModelBinding prev = current.binding();
            if (prev.client() == null || prev.model() == null) {
                throw new IllegalStateException(
                        "Cannot switch model on an unbound BYOK session without an LlmClient; use setModel(model, client) or RunOptions");
            }
            if (prev.model().protocol() != model.protocol()
                    || !Objects.equals(prev.model().provider(), model.provider())) {
                throw new IllegalArgumentException(
                        "Cannot switch model from provider '" + prev.model().provider()
                                + "' (" + prev.model().protocol() + ") to provider '"
                                + model.provider() + "' (" + model.protocol()
                                + ") without supplying a matching LlmClient via setModel(model, client) or setModel(model, client, effort)");
            }
            return new BindingState(
                    new ModelBinding(model, prev.client(), prev.reasoningEffort()),
                    new EventContext(sessionId, principal, model)
            );
        });
        persistAndEmitModelChange(updated.binding().model(), updated.binding().reasoningEffort());
    }

    /**
     * Atomically switches both {@link ModelSpec} and {@link LlmClient}, preserving the current
     * {@link ReasoningEffort}.
     */
    public void setModel(ModelSpec model, LlmClient client) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(client, "client");
        ensureSessionAuthorizedAndCreated();
        BindingState updated = bindingState.updateAndGet(current -> new BindingState(
                new ModelBinding(model, client, current.binding().reasoningEffort()),
                new EventContext(sessionId, principal, model)
        ));
        persistAndEmitModelChange(updated.binding().model(), updated.binding().reasoningEffort());
    }

    /**
     * Atomically switches {@link ModelSpec}, {@link LlmClient}, and {@link ReasoningEffort} together
     * in a single update and persists a single {@link SessionEntry.ModelChangeEntry}.
     */
    public void setModel(ModelSpec model, LlmClient client, ReasoningEffort effort) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(client, "client");
        ensureSessionAuthorizedAndCreated();
        ReasoningEffort effectiveEffort = effort != null ? effort : ReasoningEffort.NONE;
        ModelBinding updated = new ModelBinding(model, client, effectiveEffort);
        bindingState.set(new BindingState(updated, new EventContext(sessionId, principal, model)));
        persistAndEmitModelChange(updated.model(), updated.reasoningEffort());
    }

    /**
     * Restores the in-memory {@link ModelSpec}, {@link LlmClient}, and {@link ReasoningEffort}
     * binding when rehydrating an existing persisted session handle (e.g., after a server restart
     * or branch rewind) without appending a duplicate {@link SessionEntry.ModelChangeEntry} to
     * {@link SessionStore} or emitting a {@link AgentEvent.ModelChanged} event.
     */
    public void restoreModelBinding(ModelSpec model, LlmClient client, ReasoningEffort effort) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(client, "client");
        verifyAccessIfExists();
        ReasoningEffort effectiveEffort = effort != null ? effort : ReasoningEffort.NONE;
        ModelBinding restored = new ModelBinding(model, client, effectiveEffort);
        bindingState.set(new BindingState(restored, new EventContext(sessionId, principal, model)));
    }

    public void setReasoningEffort(ReasoningEffort effort) {
        ensureSessionAuthorizedAndCreated();
        ReasoningEffort effectiveEffort = effort != null ? effort : ReasoningEffort.NONE;
        BindingState updated = bindingState.updateAndGet(current -> new BindingState(
                new ModelBinding(current.binding().model(), current.binding().client(), effectiveEffort),
                current.eventContext()
        ));
        if (updated.binding().model() != null) {
            persistAndEmitModelChange(updated.binding().model(), updated.binding().reasoningEffort());
        }
    }

    public PermissionPolicy activePermissionPolicy() {
        return policyState.get().policy();
    }

    PolicyState currentPolicyState() {
        return policyState.get();
    }

    public void setPermissionPolicy(PermissionPolicy policy) {
        setPermissionPolicy(policy, "custom");
    }

    public void setPermissionPolicy(PermissionPolicy policy, String modeName) {
        Objects.requireNonNull(policy, "policy");
        String effectiveModeName = (modeName == null || modeName.isBlank()) ? "custom" : modeName.trim();
        policyState.updateAndGet(prev -> new PolicyState(policyGenerationSeq.incrementAndGet(), policy, false));
        this.loop.clearSessionApprovedTools();
        SessionStore store = runtime.sessionStore();
        if (store.getHeader(sessionId).isPresent()
                && !SessionProjector.project(store.getActiveBranch(sessionId)).approvedToolsByPolicy().isEmpty()) {
            store.appendToLeaf(sessionId, parentId -> new SessionEntry.ApprovalGrantEntry(
                    UUID.randomUUID().toString(), parentId, Instant.now(), null, "", true));
        }
        AgentEvent.PermissionPolicyChanged event = new AgentEvent.PermissionPolicyChanged(
                sessionId, null, effectiveModeName, Instant.now());
        broadcastToSubscribers(event);
    }

    public AutoCloseable subscribe(Consumer<AgentEvent> listener) {
        Objects.requireNonNull(listener, "listener");
        subscribers.add(listener);
        return () -> subscribers.remove(listener);
    }

    public RunResult prompt(String userPrompt) {
        return prompt(userPrompt, RunOptions.empty(), null);
    }

    public RunResult prompt(String userPrompt, Consumer<AgentEvent> perRunListener) {
        return prompt(userPrompt, RunOptions.empty(), perRunListener);
    }

    public RunResult prompt(String userPrompt, RunOptions runOptions, Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(userPrompt, "userPrompt");
        return prompt(Message.UserMessage.of(userPrompt), runOptions, perRunListener);
    }

    public RunResult prompt(Message.UserMessage userMessage) {
        return prompt(userMessage, RunOptions.empty(), null);
    }

    public RunResult prompt(Message.UserMessage userMessage, Consumer<AgentEvent> perRunListener) {
        return prompt(userMessage, RunOptions.empty(), perRunListener);
    }

    public RunResult prompt(Message.UserMessage userMessage,
                            RunOptions runOptions,
                            Consumer<AgentEvent> perRunListener) {
        return promptWithParentSignal(userMessage, runOptions, AbortSignal.none(), Map.of(), perRunListener);
    }

    /**
     * Resumes a suspended HITL tool approval checkpoint on any pod.
     */
    public RunResult resumeApproval(String approvalId, ApprovalDecision decision) {
        return resumeApproval(approvalId, decision, RunOptions.empty(), AbortSignal.none(), null);
    }

    public RunResult resumeApproval(String approvalId,
                                    ApprovalDecision decision,
                                    Consumer<AgentEvent> perRunListener) {
        return resumeApproval(approvalId, decision, RunOptions.empty(), AbortSignal.none(), perRunListener);
    }

    public RunResult resumeApproval(String approvalId,
                                    ApprovalDecision decision,
                                    RunOptions runOptions,
                                    Consumer<AgentEvent> perRunListener) {
        return resumeApproval(approvalId, decision, runOptions, AbortSignal.none(), perRunListener);
    }

    public RunResult resumeApproval(String approvalId,
                                    ApprovalDecision decision,
                                    RunOptions runOptions,
                                    AbortSignal externalSignal,
                                    Consumer<AgentEvent> perRunListener) {
        if (approvalId == null || approvalId.isBlank()) {
            throw new IllegalArgumentException("approvalId must not be blank");
        }
        Objects.requireNonNull(decision, "decision");
        ensureRuntimeAcceptingWork();

        SessionHeader header = runtime.sessionStore().getHeader(sessionId)
                .orElseThrow(() -> new IllegalStateException("Session not found: " + sessionId));
        verifyAccess(header);

        EffectiveRunConfig runConfig = resolveEffectiveRunConfig(runOptions);
        SessionLease lease = acquireLeaseOrThrow("resumeApproval");
        AbortSignal parentSignal = externalSignal != null ? externalSignal : AbortSignal.none();

        return runUnderAcquiredLease(lease, parentSignal, runConfig, perRunListener, true,
                (controller, activeRunId, nudged, drainRequested, fencingToken, broadcast) -> {
                    List<SessionEntry> branch = runtime.sessionStore().getActiveBranch(sessionId);
                    SessionProjection projection = SessionProjector.project(branch);
                    SessionEntry.PendingApprovalEntry pending = projection.activePendingApproval()
                            .filter(pa -> approvalId.equals(pa.approvalId()))
                            .orElseThrow(() -> new IllegalStateException(
                                    "No active pending approval found with id '" + approvalId
                                            + "' for session '" + sessionId + "'"));
                    if (!runtime.controlPlane().tryClaimApproval(sessionId, approvalId, runtime.instanceId())) {
                        throw new IllegalStateException(
                                "Approval '" + approvalId + "' has already been claimed or resolved");
                    }
                    return loop.resumeApproval(
                            pending,
                            decision,
                            runConfig,
                            controller,
                            activeRunId,
                            nudged,
                            drainRequested,
                            fencingToken,
                            Map.of(),
                            broadcast
                    );
                });
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt, Class<T> responseType) {
        return promptStructured(userPrompt, responseType, RunOptions.empty(), StructuredOutputOptions.defaults(), null);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         Class<T> responseType,
                                                         RunOptions runOptions) {
        return promptStructured(userPrompt, responseType, runOptions, StructuredOutputOptions.defaults(), null);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         Class<T> responseType,
                                                         StructuredOutputOptions options) {
        return promptStructured(userPrompt, responseType, RunOptions.empty(), options, null);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         Class<T> responseType,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        return promptStructured(userPrompt, responseType, RunOptions.empty(), options, perRunListener);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         Class<T> responseType,
                                                         RunOptions runOptions,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(userPrompt, "userPrompt");
        return promptStructured(Message.UserMessage.of(userPrompt), responseType, runOptions, options, perRunListener);
    }

    public <T> StructuredRunResult<T> promptStructured(Message.UserMessage userMessage,
                                                         Class<T> responseType,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        return promptStructured(userMessage, responseType, RunOptions.empty(), options, perRunListener);
    }

    public <T> StructuredRunResult<T> promptStructured(Message.UserMessage userMessage,
                                                         Class<T> responseType,
                                                         RunOptions runOptions,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(responseType, "responseType");
        return promptStructuredInternal(userMessage, responseType, runOptions, options, perRunListener);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt, TypeReference<T> responseType) {
        return promptStructured(userPrompt, responseType, RunOptions.empty(), StructuredOutputOptions.defaults(), null);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         TypeReference<T> responseType,
                                                         RunOptions runOptions) {
        return promptStructured(userPrompt, responseType, runOptions, StructuredOutputOptions.defaults(), null);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         TypeReference<T> responseType,
                                                         StructuredOutputOptions options) {
        return promptStructured(userPrompt, responseType, RunOptions.empty(), options, null);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         TypeReference<T> responseType,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        return promptStructured(userPrompt, responseType, RunOptions.empty(), options, perRunListener);
    }

    public <T> StructuredRunResult<T> promptStructured(String userPrompt,
                                                         TypeReference<T> responseType,
                                                         RunOptions runOptions,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(userPrompt, "userPrompt");
        return promptStructured(Message.UserMessage.of(userPrompt), responseType, runOptions, options, perRunListener);
    }

    public <T> StructuredRunResult<T> promptStructured(Message.UserMessage userMessage,
                                                         TypeReference<T> responseType,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        return promptStructured(userMessage, responseType, RunOptions.empty(), options, perRunListener);
    }

    public <T> StructuredRunResult<T> promptStructured(Message.UserMessage userMessage,
                                                         TypeReference<T> responseType,
                                                         RunOptions runOptions,
                                                         StructuredOutputOptions options,
                                                         Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(responseType, "responseType");
        return promptStructuredInternal(userMessage, responseType.getType(), runOptions, options, perRunListener);
    }

    private <T> StructuredRunResult<T> promptStructuredInternal(Message.UserMessage userMessage,
                                                                 Type targetType,
                                                                 RunOptions runOptions,
                                                                 StructuredOutputOptions options,
                                                                 Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(userMessage, "userMessage");
        ensureRuntimeAcceptingWork();
        ensureSessionAuthorizedAndCreated();
        EffectiveRunConfig runConfig = resolveEffectiveRunConfig(runOptions);
        StructuredOutputOptions effectiveOptions = options != null ? options : StructuredOutputOptions.defaults();
        StructuredOutputCodec<T> codec = StructuredOutputCodec.forType(targetType, effectiveOptions);
        AgentLoop.StructuredOutputTask<T> task = new AgentLoop.StructuredOutputTask<>(
                codec, effectiveOptions.maxValidationRetries());

        SessionLease lease = acquireLeaseOrThrow("prompt");
        AgentLoop.StructuredLoopOutcome<T> outcome = executeUnderAcquiredLeaseGeneric(
                lease,
                AbortSignal.none(),
                runConfig,
                perRunListener,
                (controller, activeRunId, nudged, drainRequested, fencingToken, broadcast) -> loop.runStructured(
                        userMessage,
                        runConfig,
                        controller,
                        activeRunId,
                        nudged,
                        drainRequested,
                        fencingToken,
                        Map.of(),
                        broadcast,
                        task
                ));

        RunResult runResult = outcome.runResult();
        if (outcome.hasValue()) {
            return new StructuredRunResult<>(outcome.value(), runResult);
        }
        String rawText = runResult.finalText();
        Throwable cause = outcome.validationError();
        if (runResult.terminationReason() != RunTerminationReason.COMPLETED) {
            String msg = "Structured output run terminated early (" + runResult.terminationReason() + ")"
                    + (cause != null && cause.getMessage() != null ? ": " + cause.getMessage() : "");
            throw new StructuredOutputException(msg, rawText, runResult, cause);
        }
        String detail = cause != null && cause.getMessage() != null ? cause.getMessage() : "unknown validation error";
        throw new StructuredOutputException(
                "Failed to produce valid structured output after "
                        + (effectiveOptions.maxValidationRetries() + 1) + " attempt(s): " + detail,
                rawText, runResult, cause);
    }

    /**
     * Hierarchical delegation entry point used by {@code SubagentTool}: links the session's
     * active {@link AbortSignal} to {@code parentSignal} and propagates {@code inheritedAttributes}
     * into child {@code ToolContext.attributes()}.
     */
    public RunResult promptWithParentSignal(Message.UserMessage userMessage,
                                            AbortSignal parentSignal,
                                            Map<String, Object> inheritedAttributes,
                                            Consumer<AgentEvent> perRunListener) {
        return promptWithParentSignal(userMessage, RunOptions.empty(), parentSignal, inheritedAttributes, perRunListener);
    }

    /**
     * Hierarchical delegation and multi-tenant entry point accepting per-run {@link RunOptions}.
     */
    public RunResult promptWithParentSignal(Message.UserMessage userMessage,
                                            RunOptions runOptions,
                                            AbortSignal parentSignal,
                                            Map<String, Object> inheritedAttributes,
                                            Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(userMessage, "userMessage");
        ensureRuntimeAcceptingWork();
        EffectiveRunConfig runConfig = resolveEffectiveRunConfig(runOptions);
        ensureSessionAuthorizedAndCreated();

        AbortSignal effectiveParent = parentSignal != null ? parentSignal : AbortSignal.none();
        Optional<SessionLease> acquired = runtime.leaseManager().tryAcquire(
                sessionId, runtime.instanceId(), "prompt", runtime.leaseTtl());
        if (acquired.isPresent()) {
            return executePromptUnderLease(acquired.get(), userMessage, runConfig, effectiveParent,
                    inheritedAttributes, perRunListener);
        }

        ConcurrentRunPolicy policy = runConfig.concurrentRunPolicy();
        if (policy == ConcurrentRunPolicy.REJECT) {
            throw new SessionBusyException(
                    sessionId, "prompt",
                    "Session '" + sessionId + "' already has an active operation; cannot start 'prompt' concurrently");
        }
        if (policy == ConcurrentRunPolicy.STEER) {
            String cmdId = UUID.randomUUID().toString();
            String text = userMessage.plainText();
            runtime.controlPlane().publish(new RunControlPlane.Command.Steer(
                    cmdId, sessionId, text, principal.id(), Instant.now()));
            if (!runtime.leaseManager().isLeased(sessionId)) {
                Optional<SessionLease> handedOff = runtime.leaseManager().tryAcquire(
                        sessionId, runtime.instanceId(), "prompt", runtime.leaseTtl());
                if (handedOff.isPresent()) {
                    List<RunControlPlane.Command.Steer> drained = runtime.controlPlane().drainSteer(sessionId);
                    String merged = mergeSteerTexts(drained);
                    if (merged != null) {
                        return executePromptUnderLease(handedOff.get(), Message.UserMessage.of(merged),
                                runConfig, effectiveParent, inheritedAttributes, perRunListener);
                    }
                    handedOff.get().close();
                }
            }
            return queuedResult();
        }
        if (policy == ConcurrentRunPolicy.FOLLOW_UP) {
            String cmdId = UUID.randomUUID().toString();
            String text = userMessage.plainText();
            runtime.controlPlane().publish(new RunControlPlane.Command.FollowUp(
                    cmdId, sessionId, text, principal.id(), Instant.now()));
            if (!runtime.leaseManager().isLeased(sessionId)) {
                Optional<SessionLease> handedOff = runtime.leaseManager().tryAcquire(
                        sessionId, runtime.instanceId(), "prompt", runtime.leaseTtl());
                if (handedOff.isPresent()) {
                    Optional<RunControlPlane.Command.FollowUp> polled = runtime.controlPlane().pollFollowUp(sessionId);
                    if (polled.isPresent()) {
                        return executePromptUnderLease(handedOff.get(), Message.UserMessage.of(polled.get().text()),
                                runConfig, effectiveParent, inheritedAttributes, perRunListener);
                    }
                    handedOff.get().close();
                }
            }
            return queuedResult();
        }
        if (policy == ConcurrentRunPolicy.INTERRUPT) {
            abort("Interrupted by new run");
            long deadlineNanos = System.nanoTime() + runtime.interruptGracePeriod().toNanos();
            long sleepMs = 15L;
            while (System.nanoTime() < deadlineNanos) {
                effectiveParent.throwIfAborted();
                ensureRuntimeAcceptingWork();
                Optional<SessionLease> retried = runtime.leaseManager().tryAcquire(
                        sessionId, runtime.instanceId(), "prompt", runtime.leaseTtl());
                if (retried.isPresent()) {
                    return executePromptUnderLease(retried.get(), userMessage, runConfig, effectiveParent,
                            inheritedAttributes, perRunListener);
                }
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new SessionBusyException(sessionId, "prompt",
                            "Interrupted while waiting for active run on session '" + sessionId + "' to stop");
                }
                sleepMs = Math.min(50L, sleepMs + 5L);
            }
            Optional<SessionLease> lastTry = runtime.leaseManager().tryAcquire(
                    sessionId, runtime.instanceId(), "prompt", runtime.leaseTtl());
            if (lastTry.isPresent()) {
                return executePromptUnderLease(lastTry.get(), userMessage, runConfig, effectiveParent,
                        inheritedAttributes, perRunListener);
            }
            throw new SessionBusyException(
                    sessionId, "prompt",
                    "Timed out waiting for active run on session '" + sessionId + "' to abort under INTERRUPT policy");
        }
        throw new IllegalStateException("Unhandled ConcurrentRunPolicy: " + policy);
    }

    private RunResult executePromptUnderLease(SessionLease lease,
                                              Message.UserMessage userMessage,
                                              EffectiveRunConfig runConfig,
                                              AbortSignal parentSignal,
                                              Map<String, Object> inheritedAttributes,
                                              Consumer<AgentEvent> perRunListener) {
        return runUnderAcquiredLease(lease, parentSignal, runConfig, perRunListener, true,
                (controller, activeRunId, nudged, drainRequested, fencingToken, broadcast) -> loop.run(
                        userMessage,
                        runConfig,
                        controller,
                        activeRunId,
                        nudged,
                        drainRequested,
                        fencingToken,
                        inheritedAttributes,
                        broadcast
                ));
    }

    private RunResult queuedResult() {
        return new RunResult(
                sessionId,
                UUID.randomUUID().toString(),
                null,
                StopReason.END_TURN,
                RunTerminationReason.QUEUED,
                TokenUsage.ZERO,
                0,
                0,
                0L,
                null
        );
    }

    private static String mergeSteerTexts(List<RunControlPlane.Command.Steer> steers) {
        if (steers == null || steers.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (RunControlPlane.Command.Steer s : steers) {
            if (s.text() != null && !s.text().isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(s.text());
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private EffectiveRunConfig resolveEffectiveRunConfig(RunOptions runOptions) {
        RunOptions opts = runOptions != null ? runOptions : RunOptions.empty();
        ModelBinding sessionBinding = bindingState.get().binding();
        ModelSpec initialModel = opts.model() != null ? opts.model() : sessionBinding.model();
        LlmClient initialClient = opts.llmClient() != null ? opts.llmClient() : sessionBinding.client();
        if (initialModel == null || initialClient == null) {
            throw new IllegalStateException(
                    "Both LlmClient and ModelSpec must be configured on AgentRuntime, bound via AgentSession.setModel(), or supplied via RunOptions");
        }
        Supplier<ModelBinding> bindingSupplier = () -> {
            ModelBinding current = bindingState.get().binding();
            ModelSpec m = opts.model() != null ? opts.model() : current.model();
            LlmClient c = opts.llmClient() != null ? opts.llmClient() : current.client();
            ReasoningEffort e = opts.reasoningEffort() != null ? opts.reasoningEffort() : current.reasoningEffort();
            if (m == null || c == null) {
                throw new IllegalStateException(
                        "Both LlmClient and ModelSpec must remain non-null during run execution");
            }
            return new ModelBinding(m, c, e);
        };
        Supplier<PolicyState> policySupplier;
        if (opts.permissionPolicy() != null) {
            PolicyState runPolicy = new PolicyState(policyGenerationSeq.incrementAndGet(), opts.permissionPolicy(), true);
            policySupplier = () -> runPolicy;
        } else {
            policySupplier = this::currentPolicyState;
        }
        return EffectiveRunConfig.resolve(runtime, opts, bindingSupplier, policySupplier);
    }

    @FunctionalInterface
    private interface LeasedLoopInvocation<R> {
        R run(AbortSignal.Controller controller,
              AtomicReference<String> activeRunId,
              AtomicBoolean nudgedSinceLastFollowUpPoll,
              BooleanSupplier drainRequested,
              long fencingToken,
              Consumer<AgentEvent> broadcast);
    }

    private RunResult runUnderAcquiredLease(SessionLease initialLease,
                                            AbortSignal parentSignal,
                                            EffectiveRunConfig runConfig,
                                            Consumer<AgentEvent> perRunListener,
                                            boolean checkTailFollowUpHandoff,
                                            LeasedLoopInvocation<RunResult> invocation) {
        AtomicBoolean tailNudged = new AtomicBoolean(false);
        RunResult result = executeUnderAcquiredLeaseWithNudgeFlag(
                initialLease, parentSignal, runConfig, perRunListener, tailNudged, invocation);

        // Close the follow-up evaporation race window between final pollFollowUp and lease.close():
        // If a nudge arrived right before lease release during a normal completed exit, attempt
        // one immediate re-acquire and process any remaining follow-up turn.
        if (checkTailFollowUpHandoff
                && tailNudged.get()
                && result != null
                && result.terminationReason() == RunTerminationReason.COMPLETED
                && !parentSignal.isAborted()
                && !runtime.isShuttingDown()) {
            Optional<SessionLease> reacquired = runtime.leaseManager().tryAcquire(
                    sessionId, runtime.instanceId(), "prompt", runtime.leaseTtl());
            if (reacquired.isPresent()) {
                Optional<RunControlPlane.Command.FollowUp> lateFollowUp = runtime.controlPlane().pollFollowUp(sessionId);
                if (lateFollowUp.isPresent()) {
                    return executePromptUnderLease(
                            reacquired.get(),
                            Message.UserMessage.of(lateFollowUp.get().text()),
                            runConfig,
                            parentSignal,
                            Map.of(),
                            perRunListener);
                }
                reacquired.get().close();
            }
        }
        return result;
    }

    private <R> R executeUnderAcquiredLeaseGeneric(SessionLease lease,
                                                   AbortSignal parentSignal,
                                                   EffectiveRunConfig runConfig,
                                                   Consumer<AgentEvent> perRunListener,
                                                   LeasedLoopInvocation<R> invocation) {
        return executeUnderAcquiredLeaseWithNudgeFlag(
                lease, parentSignal, runConfig, perRunListener, new AtomicBoolean(false), invocation);
    }

    private <R> R executeUnderAcquiredLeaseWithNudgeFlag(SessionLease lease,
                                                         AbortSignal parentSignal,
                                                         EffectiveRunConfig runConfig,
                                                         Consumer<AgentEvent> perRunListener,
                                                         AtomicBoolean nudgedSinceLastFollowUpPoll,
                                                         LeasedLoopInvocation<R> invocation) {
        AbortSignal.Controller controller = null;
        AgentRuntime.ActiveRunHandle runHandle = null;
        ScheduledFuture<?> heartbeat = null;
        AutoCloseable nudgeSubscription = null;
        try {
            controller = AbortSignal.createLinked(parentSignal);
            runHandle = runtime.registerActiveRun(sessionId, controller);
            activeAbort.set(controller);

            final AbortSignal.Controller activeCtrl = controller;
            AtomicReference<String> activeRunId = new AtomicReference<>();
            heartbeat = startLeaseHeartbeat(lease, activeCtrl);

            nudgeSubscription = runtime.controlPlane().subscribeNudge(sessionId, () -> {
                nudgedSinceLastFollowUpPoll.set(true);
                String runId = activeRunId.get();
                runtime.controlPlane().pollAbort(sessionId, runId).ifPresent(cmd ->
                        activeCtrl.abort(cmd.reason() != null ? cmd.reason() : "Aborted"));
            });

            Consumer<AgentEvent> broadcast = event -> {
                if (perRunListener != null) {
                    notifyListener(perRunListener, event);
                }
                for (Consumer<AgentEvent> subscriber : subscribers) {
                    notifyListener(subscriber, event);
                }
                List<BiConsumer<EventContext, AgentEvent>> runtimeListeners = runtime.eventListeners();
                if (!runtimeListeners.isEmpty()) {
                    EventContext runEventContext = new EventContext(
                            sessionId, principal, runConfig.modelBindingSupplier().get().model());
                    for (int i = 0, n = runtimeListeners.size(); i < n; i++) {
                        notifyRuntimeListener(runtimeListeners.get(i), runEventContext, event);
                    }
                }
            };

            final AgentRuntime.ActiveRunHandle handleRef = runHandle;
            BooleanSupplier drainRequested = () -> handleRef.stopAtNextStepBoundary.get() || runtime.isShuttingDown();
            return invocation.run(activeCtrl, activeRunId, nudgedSinceLastFollowUpPoll, drainRequested,
                    lease.fencingToken(), broadcast);
        } finally {
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
            if (controller != null) {
                activeAbort.compareAndSet(controller, null);
            }
            try {
                lease.close();
            } finally {
                if (nudgeSubscription != null) {
                    try {
                        nudgeSubscription.close();
                    } catch (Exception ignored) {
                        // Best-effort unsubscribe
                    }
                }
                if (controller != null) {
                    controller.close();
                }
                runtime.unregisterActiveRun(runHandle);
            }
        }
    }

    private ScheduledFuture<?> startLeaseHeartbeat(SessionLease lease, AbortSignal.Controller controller) {
        Duration ttl = runtime.leaseTtl();
        long periodMs = Math.max(20L, ttl.toMillis() / 3L);
        AtomicBoolean renewInFlight = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> selfRef = new AtomicReference<>();
        ScheduledFuture<?> future = AgentRuntime.scheduleHeartbeat(() -> {
            if (!renewInFlight.compareAndSet(false, true)) {
                return;
            }
            HuskyExecutors.startThread("openhusky-lease-renew", () -> {
                try {
                    boolean renewed = lease.renew(ttl);
                    if (!renewed) {
                        LOG.warn("Session lease lost for session '{}' (owner='{}', token={}); aborting active run",
                                sessionId, lease.ownerId(), lease.fencingToken());
                        controller.abort("Session lease lost");
                        ScheduledFuture<?> f = selfRef.get();
                        if (f != null) {
                            f.cancel(false);
                        }
                    }
                } catch (RuntimeException ex) {
                    LOG.warn("Session lease renewal failed for session '{}': {}", sessionId, ex.getMessage(), ex);
                    controller.abort("Session lease lost");
                    ScheduledFuture<?> f = selfRef.get();
                    if (f != null) {
                        f.cancel(false);
                    }
                } finally {
                    renewInFlight.set(false);
                }
            });
        }, periodMs);
        selfRef.set(future);
        return future;
    }

    private SessionLease acquireLeaseOrThrow(String operation) {
        return runtime.leaseManager()
                .tryAcquire(sessionId, runtime.instanceId(), operation, runtime.leaseTtl())
                .orElseThrow(() -> new SessionBusyException(
                        sessionId,
                        operation,
                        "Session '" + sessionId + "' already has an active operation; cannot start '"
                                + operation + "' concurrently"));
    }

    private void ensureRuntimeAcceptingWork() {
        if (runtime.isShuttingDown()) {
            throw new RuntimeShuttingDownException(
                    "AgentRuntime '" + runtime.instanceId() + "' is shutting down and not accepting new operations");
        }
    }

    /**
     * Manually triggers context compaction on the active branch, persisting a non-destructive
     * {@link SessionEntry.CompactionEntry} with its exact {@code firstKeptEntryId}.
     *
     * @return {@code true} if compaction ran and persisted a summary, {@code false} otherwise.
     */
    public boolean compactNow() {
        return compactNow(AbortSignal.none());
    }

    /**
     * Manually triggers context compaction on the active branch with cooperative cancellation.
     */
    public boolean compactNow(AbortSignal signal) {
        ensureRuntimeAcceptingWork();
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        ModelBinding preflight = bindingState.get().binding();
        if (preflight.model() == null || preflight.client() == null) {
            throw new IllegalStateException(
                    "Both LlmClient and ModelSpec must be bound before calling compactNow()");
        }
        verifyAccessIfExists();
        SessionLease lease = acquireLeaseOrThrow("compact");
        ScheduledFuture<?> heartbeat = null;
        try (AbortSignal.Controller compactCtrl = AbortSignal.createLinked(effectiveSignal)) {
            heartbeat = startLeaseHeartbeat(lease, compactCtrl);
            verifyAccessIfExists();
            ModelBinding binding = bindingState.get().binding();
            if (binding.model() == null || binding.client() == null) {
                throw new IllegalStateException(
                        "Both LlmClient and ModelSpec must be bound before calling compactNow()");
            }
            SessionStore store = runtime.sessionStore();
            List<SessionEntry> branch = store.getActiveBranch(sessionId);
            ContextPipeline.PreparedContext prepared = runtime.contextPipeline()
                    .prepareBranch(branch, binding.model(), binding.client(),
                            ContextPipeline.CompactionMode.MANUAL, compactCtrl.signal());
            compactCtrl.signal().throwIfAborted();
            if (!prepared.compacted()) {
                return false;
            }
            store.appendToLeafFenced(sessionId, lease.fencingToken(), parentId -> new SessionEntry.CompactionEntry(
                    UUID.randomUUID().toString(),
                    parentId,
                    Instant.now(),
                    prepared.compactionSummary() != null ? prepared.compactionSummary() : "",
                    prepared.firstKeptEntryId(),
                    prepared.messagesBefore(),
                    Map.of("messagesAfter", prepared.messagesAfter())
            ));
            AgentEvent.CompactionApplied event = new AgentEvent.CompactionApplied(
                    sessionId, null, prepared.messagesBefore(), prepared.messagesAfter(), Instant.now());
            broadcastToSubscribers(event);
            return true;
        } finally {
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
            lease.close();
        }
    }

    /**
     * Mid-run course correction (pi-agent-core style): published durably to {@link RunControlPlane}
     * and drained immediately at the next tool boundary, skipping remaining queued tools cleanly
     * without tearing down the session. Works across pods.
     */
    public void steer(String instruction) {
        if (instruction != null && !instruction.isBlank()) {
            runtime.controlPlane().publish(new RunControlPlane.Command.Steer(
                    UUID.randomUUID().toString(), sessionId, instruction, principal.id(), Instant.now()));
        }
    }

    /**
     * Queues a follow-up turn durably via {@link RunControlPlane} to execute automatically once
     * the current turn finishes. Works across pods.
     */
    public void followUp(String nextPrompt) {
        if (nextPrompt != null && !nextPrompt.isBlank()) {
            runtime.controlPlane().publish(new RunControlPlane.Command.FollowUp(
                    UUID.randomUUID().toString(), sessionId, nextPrompt, principal.id(), Instant.now()));
        }
    }

    /**
     * Cooperatively cancels the currently active run via {@link AbortSignal} (locally and/or
     * across pods via {@link RunControlPlane}).
     */
    public void abort(String reason) {
        AbortSignal.Controller controller = activeAbort.get();
        if (controller != null) {
            controller.abort(reason);
        } else if (runtime.leaseManager().isLeased(sessionId)) {
            runtime.controlPlane().publish(new RunControlPlane.Command.Abort(
                    UUID.randomUUID().toString(), sessionId, null, reason, principal.id(), Instant.now()));
        }
    }

    public List<SessionEntry> history() {
        Optional<SessionHeader> header = runtime.sessionStore().getHeader(sessionId);
        if (header.isEmpty()) {
            return List.of();
        }
        verifyAccess(header.get());
        return runtime.sessionStore().getActiveBranch(sessionId);
    }

    public void rewindTo(String entryId) {
        ensureRuntimeAcceptingWork();
        verifyAccessIfExists();
        try (SessionLease ignoredLease = acquireLeaseOrThrow("rewind")) {
            verifyAccessIfExists();
            runtime.sessionStore().setLeaf(sessionId, entryId);
        }
    }

    public Map<String, Map<String, Object>> projectedState() {
        Optional<SessionHeader> header = runtime.sessionStore().getHeader(sessionId);
        if (header.isEmpty()) {
            return Map.of();
        }
        verifyAccess(header.get());
        return SessionProjector.project(runtime.sessionStore().getActiveBranch(sessionId)).state();
    }

    public AgentSession fork(String fromEntryId, String newSessionId) {
        verifyAccessIfExists();
        String forkedId = runtime.sessionStore().fork(sessionId, fromEntryId, newSessionId);
        return runtime.openSession(forkedId, principal);
    }

    private static ReasoningEffort parseReasoningEffort(String raw) {
        if (raw == null || raw.isBlank()) {
            return ReasoningEffort.NONE;
        }
        try {
            return ReasoningEffort.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return ReasoningEffort.NONE;
        }
    }

    private void verifyAccess(SessionHeader header) {
        if (!runtime.sessionAccessPolicy().permits(header, principal)) {
            throw new SessionAccessDeniedException(sessionId, runtime.sessionAccessPolicy());
        }
    }

    private void verifyAccessIfExists() {
        runtime.sessionStore().getHeader(sessionId).ifPresent(this::verifyAccess);
    }

    private void ensureSessionAuthorizedAndCreated() {
        SessionStore store = runtime.sessionStore();
        Optional<SessionHeader> existing = store.getHeader(sessionId);
        if (existing.isPresent()) {
            verifyAccess(existing.get());
            return;
        }
        SessionHeader header = SessionHeader.builder(sessionId)
                .tenantId(principal.tenantId())
                .principalId(principal.id())
                .build();
        try {
            store.create(header);
        } catch (SessionException ex) {
            Optional<SessionHeader> raced = store.getHeader(sessionId);
            if (raced.isPresent()) {
                verifyAccess(raced.get());
                return;
            }
            throw ex;
        }
    }

    private void persistAndEmitModelChange(ModelSpec model, ReasoningEffort effort) {
        SessionStore store = runtime.sessionStore();
        store.appendToLeaf(sessionId, parentId -> new SessionEntry.ModelChangeEntry(
                UUID.randomUUID().toString(),
                parentId,
                Instant.now(),
                model.provider(),
                model.id(),
                effort.name()
        ));
        AgentEvent.ModelChanged event = new AgentEvent.ModelChanged(
                sessionId, null, model.provider(), model.id(), effort.name(), Instant.now());
        broadcastToSubscribers(event);
    }

    private void broadcastToSubscribers(AgentEvent event) {
        broadcastToSubscribers(bindingState.get().eventContext(), event);
    }

    private void broadcastToSubscribers(EventContext context, AgentEvent event) {
        for (Consumer<AgentEvent> subscriber : subscribers) {
            notifyListener(subscriber, event);
        }
        List<BiConsumer<EventContext, AgentEvent>> runtimeListeners = runtime.eventListeners();
        if (!runtimeListeners.isEmpty()) {
            for (int i = 0, n = runtimeListeners.size(); i < n; i++) {
                notifyRuntimeListener(runtimeListeners.get(i), context, event);
            }
        }
    }

    private void notifyListener(Consumer<AgentEvent> listener, AgentEvent event) {
        try {
            listener.accept(event);
        } catch (RuntimeException ex) {
            LOG.warn("Event listener threw exception while handling {} for session '{}': {}",
                    event.getClass().getSimpleName(), sessionId, ex.getMessage(), ex);
        }
    }

    private void notifyRuntimeListener(BiConsumer<EventContext, AgentEvent> listener,
                                       EventContext context,
                                       AgentEvent event) {
        try {
            listener.accept(context, event);
        } catch (RuntimeException ex) {
            LOG.warn("Runtime event listener threw exception while handling {} for session '{}': {}",
                    event.getClass().getSimpleName(), sessionId, ex.getMessage(), ex);
        }
    }
}
