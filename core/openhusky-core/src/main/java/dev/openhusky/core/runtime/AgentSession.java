package dev.openhusky.core.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.StaleSessionWriteException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
    private final AtomicLong externalMutationVersion = new AtomicLong(0L);
    private final AtomicReference<PolicyState> policyState;
    private final SessionLeaseRunner leaseRunner;
    private final ConcurrentRunAdmission runAdmission;
    private volatile boolean sessionVerifiedExists;

    AgentSession(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.sessionId = SessionHeader.requireSafeSessionId(sessionId);
        this.principal = principal == null ? Principal.anonymous() : principal;
        Optional<SessionHead> existingHead = runtime.sessionStore().loadHead(this.sessionId);
        if (existingHead.isPresent()) {
            verifyAccess(existingHead.get().header());
            this.sessionVerifiedExists = true;
        }

        ModelBinding initialBinding = new ModelBinding(
                runtime.modelSpec(),
                runtime.llmClient(),
                runtime.reasoningEffort()
        );
        if (existingHead.isPresent() && runtime.modelBindingResolver() != null) {
            SessionEntry.ModelChangeEntry activeModel = existingHead.get().snapshot().activeModel();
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
        this.loop = new AgentLoop(runtime, this.sessionId, this.principal, this.externalMutationVersion::get);
        this.leaseRunner = new SessionLeaseRunner(
                runtime, this.sessionId, this.principal, this.subscribers, this.activeAbort);
        this.runAdmission = new ConcurrentRunAdmission(
                runtime, this.sessionId, this.principal, this.loop, this.leaseRunner, this::abort);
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
        executeGuardedConfigMutation("setModel", () -> {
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
        });
    }

    /**
     * Atomically switches both {@link ModelSpec} and {@link LlmClient}, preserving the current
     * {@link ReasoningEffort}.
     */
    public void setModel(ModelSpec model, LlmClient client) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(client, "client");
        executeGuardedConfigMutation("setModel", () -> {
            ensureSessionAuthorizedAndCreated();
            BindingState updated = bindingState.updateAndGet(current -> new BindingState(
                    new ModelBinding(model, client, current.binding().reasoningEffort()),
                    new EventContext(sessionId, principal, model)
            ));
            persistAndEmitModelChange(updated.binding().model(), updated.binding().reasoningEffort());
        });
    }

    /**
     * Atomically switches {@link ModelSpec}, {@link LlmClient}, and {@link ReasoningEffort} together
     * in a single update and persists a single {@link SessionEntry.ModelChangeEntry}.
     */
    public void setModel(ModelSpec model, LlmClient client, ReasoningEffort effort) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(client, "client");
        executeGuardedConfigMutation("setModel", () -> {
            ensureSessionAuthorizedAndCreated();
            ReasoningEffort effectiveEffort = effort != null ? effort : ReasoningEffort.NONE;
            ModelBinding updated = new ModelBinding(model, client, effectiveEffort);
            bindingState.set(new BindingState(updated, new EventContext(sessionId, principal, model)));
            persistAndEmitModelChange(updated.model(), updated.reasoningEffort());
        });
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
        executeGuardedConfigMutation("setReasoningEffort", () -> {
            ensureSessionAuthorizedAndCreated();
            ReasoningEffort effectiveEffort = effort != null ? effort : ReasoningEffort.NONE;
            BindingState updated = bindingState.updateAndGet(current -> new BindingState(
                    new ModelBinding(current.binding().model(), current.binding().client(), effectiveEffort),
                    current.eventContext()
            ));
            if (updated.binding().model() != null) {
                persistAndEmitModelChange(updated.binding().model(), updated.binding().reasoningEffort());
            } else {
                externalMutationVersion.incrementAndGet();
            }
        });
    }

    public PermissionPolicy activePermissionPolicy() {
        return policyState.get().policy();
    }

    public Optional<String> activeProfileId() {
        if (runtime.profiles().isEmpty()) {
            return Optional.empty();
        }
        Optional<SessionHead> head = runtime.sessionStore().loadHead(sessionId);
        if (head.isPresent()) {
            verifyAccess(head.get().header());
            return Optional.ofNullable(ProfileResolver.resolveActiveProfileId(
                    runtime, head.get().snapshot().activeProfile()));
        }
        return Optional.ofNullable(runtime.defaultProfileId());
    }

    public void setActiveProfile(String profileId) {
        String normalized = (profileId == null || profileId.isBlank()) ? null : profileId.trim();
        if (normalized == null) {
            if (runtime.defaultProfileId() != null) {
                throw new IllegalArgumentException(
                        "Cannot set activeProfile to null when runtime.defaultProfileId() is '"
                                + runtime.defaultProfileId() + "'");
            }
        } else if (runtime.profile(normalized).isEmpty()) {
            throw new IllegalArgumentException("Unknown AgentProfile id: " + normalized);
        }
        executeGuardedConfigMutation("setActiveProfile", () -> {
            ensureSessionAuthorizedAndCreated();
            String previousProfileId = activeProfileId().orElse(null);
            boolean sticky = normalized == null
                    || runtime.profile(normalized).map(AgentProfile::sticky).orElse(true);
            runtime.sessionStore().appendToLeaf(sessionId, parentId -> new SessionEntry.ProfileChangeEntry(
                    UUID.randomUUID().toString(),
                    parentId,
                    Instant.now(),
                    normalized,
                    previousProfileId,
                    "manual",
                    sticky
            ));
            externalMutationVersion.incrementAndGet();
            AgentEvent.AgentHandoff event = new AgentEvent.AgentHandoff(
                    sessionId, null, previousProfileId, normalized, "manual", sticky, 0, Instant.now());
            broadcastToSubscribers(event);
        });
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
        executeGuardedConfigMutation("setPermissionPolicy", () -> {
            policyState.updateAndGet(
                    prev -> new PolicyState(policyGenerationSeq.incrementAndGet(), policy, false));
            this.loop.clearSessionApprovedTools();
            SessionStore store = runtime.sessionStore();
            Optional<SessionHead> headOpt = store.loadHead(sessionId);
            if (headOpt.isPresent() && !headOpt.get().snapshot().approvedToolsByPolicy().isEmpty()) {
                store.appendToLeaf(sessionId, parentId -> new SessionEntry.ApprovalGrantEntry(
                        UUID.randomUUID().toString(), parentId, Instant.now(), null, "", true));
                // Must bump externalMutationVersion BEFORE advancing policyState so any concurrent step
                // observing the new policyGeneration is guaranteed by happens-before to reload RunWindowState.
                externalMutationVersion.incrementAndGet();
                // 落盘后再无条件推高一次代际（保留最新 policy），避免并发 setPermissionPolicy 时 CAS 失败导致旧快照漏失效
                policyState.updateAndGet(prev -> new PolicyState(
                        policyGenerationSeq.incrementAndGet(), prev.policy(), prev.perRunOverride()));
                this.loop.clearSessionApprovedTools();
            } else {
                externalMutationVersion.incrementAndGet();
            }
            AgentEvent.PermissionPolicyChanged event = new AgentEvent.PermissionPolicyChanged(
                    sessionId, null, effectiveModeName, Instant.now());
            broadcastToSubscribers(event);
        });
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
        leaseRunner.ensureRuntimeAcceptingWork();
        runtime.rejectIfDurableOrQuarantined(sessionId);

        if (!sessionVerifiedExists) {
            SessionHead head = runtime.sessionStore().loadHead(sessionId)
                    .orElseThrow(() -> new IllegalStateException("Session not found: " + sessionId));
            verifyAccess(head.header());
            sessionVerifiedExists = true;
        }

        EffectiveRunConfig runConfig = resolveEffectiveRunConfig(runOptions);
        SessionLease lease = leaseRunner.acquireLeaseOrThrow("resumeApproval");
        try {
            runtime.rejectIfDurableOrQuarantined(sessionId);
        } catch (RuntimeException ex) {
            lease.close();
            throw ex;
        }
        AbortSignal parentSignal = externalSignal != null ? externalSignal : AbortSignal.none();

        AtomicBoolean hadUncancelledPending = new AtomicBoolean(false);
        try {
            return runAdmission.runWithTailFollowUpHandoff(lease, parentSignal, runConfig, perRunListener,
                    (controller, activeRunId, nudged, drainRequested, fencingToken, broadcast) -> {
                        try {
                            long policyGen = AgentLoop.effectivePolicyState(runtime, runConfig.policyStateSupplier()).generation();
                            long versionBeforeLoad = externalMutationVersion.get();
                            ActiveSessionWindow window = runtime.sessionStore().loadActiveWindow(sessionId)
                                    .orElseThrow(() -> new IllegalStateException("Session not found: " + sessionId));
                            verifyAccess(window.header());
                            RunWindowState windowState = RunWindowState.fromLoaded(
                                    runtime.sessionStore(), sessionId, externalMutationVersion::get, window, versionBeforeLoad);
                            RunWindowState.Snapshot snap = windowState.snapshotBranchAndProjection();
                            List<SessionEntry> branch = snap.branch();
                            SessionProjection projection = snap.projection();
                            StepProjectionSnapshot stepSnapshot = StepProjectionSnapshot.from(projection, policyGen);
                            SessionEntry.PendingApprovalEntry pending = projection.activePendingApproval()
                                    .filter(pa -> approvalId.equals(pa.approvalId()))
                                    .orElseThrow(() -> new IllegalStateException(
                                            "No active pending approval found with id '" + approvalId
                                                    + "' for session '" + sessionId + "'"));
                            // RFC-034 §4: Direct cross-principal resume must fail BEFORE consuming the approval
                            // so the original user can still resume and decide it.
                            if (ArgPolicyMetadata.isControlled(pending.metadata())
                                    && !ArgPolicyMetadata.matchesPrincipal(pending.metadata(), principal)) {
                                throw new SessionAccessDeniedException(
                                        sessionId, SessionAccessPolicy.PRINCIPAL_ISOLATED);
                            }
                            return loop.resumeApproval(
                                    windowState,
                                    branch,
                                    stepSnapshot,
                                    pending,
                                    decision,
                                    runConfig,
                                    controller,
                                    activeRunId,
                                    nudged,
                                    drainRequested,
                                    fencingToken,
                                    Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, "RESUME_APPROVAL"),
                                    broadcast
                            );
                        } finally {
                            if (finalizeDeferredApprovalCancellationUnderLease(fencingToken)) {
                                hadUncancelledPending.set(true);
                            }
                        }
                    });
        } finally {
            if (hadUncancelledPending.get()) {
                finalizeDeferredApprovalCancellationAfterLeaseRelease();
            }
        }
    }

    /**
     * Durably cancels an active suspended HITL approval checkpoint (for example, when an upstream
     * A2A task is canceled while {@code input-required}), appending a fenced {@code CANCELLED}
     * checkpoint transition and closing the dangling tool batch with an error {@link Message.ToolMessage}.
     *
     * <p>If another operation (such as {@link #compactNow()}) currently holds the session lease,
     * cancellation intent is durably recorded in {@link RunControlPlane#markApprovalCancelled} so
     * the active lease holder finalizes {@code STATUS_CANCELLED} before releasing its lease (and
     * {@link ApprovalCheckpointRecovery} self-heals on the next prompt if the holder crashes).</p>
     *
     * @return {@code true} if the specified {@code approvalId} was active and canceled (immediately
     *         or durably deferred); {@code false} if no session or no matching active pending approval exists.
     */
    public boolean cancelPendingApproval(String approvalId, String reason) {
        if (approvalId == null || approvalId.isBlank()) {
            throw new IllegalArgumentException("approvalId must not be blank");
        }
        leaseRunner.ensureRuntimeAcceptingWork();
        runtime.rejectIfDurableOrQuarantined(sessionId);
        verifyAccessIfExists();
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason.trim() : "Approval cancelled";

        Optional<SessionHead> headOpt = runtime.sessionStore().loadHead(sessionId);
        if (headOpt.isEmpty()) {
            return false;
        }
        verifyAccess(headOpt.get().header());
        sessionVerifiedExists = true;
        Optional<SessionEntry.PendingApprovalEntry> headPending = headOpt.get().snapshot().activePendingApproval();
        if (headPending.isEmpty() || !approvalId.equals(headPending.get().approvalId())) {
            return false;
        }

        boolean marked = runtime.controlPlane().markApprovalCancelled(sessionId, approvalId, runtime.instanceId());
        if (runtime.approvalStore() != null) {
            boolean storeMarked = runtime.approvalStore().markCancelledIfNotDecided(
                    sessionId, approvalId, null, principal.id(), null);
            if (!storeMarked) {
                return false;
            }
            marked = true;
        }

        Optional<SessionLease> leaseOpt = leaseRunner.tryAcquireLease("cancelPendingApproval");
        if (leaseOpt.isPresent()) {
            try (SessionLease lease = leaseOpt.get()) {
                try {
                    runtime.rejectIfDurableOrQuarantined(sessionId);
                    boolean applied = applyPendingApprovalCancellationUnderLease(
                            lease.fencingToken(), approvalId, effectiveReason);
                    if (applied && !marked) {
                        runtime.controlPlane().tryClaimApproval(sessionId, approvalId, runtime.instanceId());
                    }
                    return applied;
                } finally {
                    drainTrailingSessionAborts();
                }
            }
        }

        if (marked) {
            return true;
        }
        throw new SessionBusyException(
                sessionId,
                "cancelPendingApproval",
                "Session '" + sessionId + "' already has an active operation; cannot start 'cancelPendingApproval' concurrently");
    }

    private boolean applyPendingApprovalCancellationUnderLease(long fencingToken,
                                                               String approvalId,
                                                               String reason) {
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason.trim() : "Approval cancelled";
        Optional<ActiveSessionWindow> windowOpt = runtime.sessionStore().loadActiveWindow(sessionId);
        if (windowOpt.isEmpty()) {
            return false;
        }
        ActiveSessionWindow window = windowOpt.get();
        verifyAccess(window.header());
        sessionVerifiedExists = true;
        List<SessionEntry> branch = window.entries();
        SessionProjection projection = window.project();
        Optional<SessionEntry.PendingApprovalEntry> pendingOpt = projection.activePendingApproval();
        if (pendingOpt.isEmpty() || !approvalId.equals(pendingOpt.get().approvalId())) {
            return false;
        }
        SessionEntry.PendingApprovalEntry pending = pendingOpt.get();
        SessionStore store = runtime.sessionStore();
        store.appendToLeafFenced(sessionId, fencingToken, parentId ->
                new SessionEntry.PendingApprovalEntry(
                        UUID.randomUUID().toString(),
                        parentId,
                        Instant.now(),
                        pending.approvalId(),
                        pending.runId(),
                        pending.turnIndex(),
                        pending.stepIndex(),
                        pending.stepInTurn(),
                        SessionEntry.PendingApprovalEntry.STATUS_CANCELLED,
                        pending.assistantMessageEntryId(),
                        pending.pendingToolCallId(),
                        pending.pendingToolName(),
                        pending.pendingToolArgumentsJson(),
                        effectiveReason,
                        pending.remainingToolCalls(),
                        pending.completedResults(),
                        pending.completedToolDetails(),
                        pending.completedApprovalModifications(),
                        pending.modelId(),
                        pending.providerId(),
                        pending.policyFingerprint(),
                        pending.metadata()
                ));
        if (ApprovalCheckpointRecovery.hasUnclosedAssistantToolCallMessage(branch)) {
            List<ContentBlock.ToolCallBlock> allCalls =
                    ApprovalCheckpointRecovery.resolveOriginalToolCalls(branch, pending);
            Map<String, ContentBlock.ToolResultBlock> completedById = new LinkedHashMap<>();
            for (ContentBlock.ToolResultBlock rb : pending.completedResults()) {
                completedById.put(rb.toolCallId(), rb);
            }
            List<ContentBlock.ToolResultBlock> ordered = new ArrayList<>(allCalls.size());
            for (ContentBlock.ToolCallBlock call : allCalls) {
                ContentBlock.ToolResultBlock existing = completedById.get(call.id());
                if (existing != null) {
                    ordered.add(existing);
                } else {
                    ordered.add(ContentBlock.ToolResultBlock.text(
                            call.id(), call.name(), "Approval cancelled: " + effectiveReason, true));
                }
            }
            Map<String, Object> metadata = ApprovalCheckpointRecovery.buildToolMessageMetadata(
                    pending.completedToolDetails(), pending.completedApprovalModifications());
            store.appendToLeafFenced(sessionId, fencingToken, parentId ->
                    new SessionEntry.MessageEntry(
                            UUID.randomUUID().toString(),
                            parentId,
                            Instant.now(),
                            new Message.ToolMessage(List.copyOf(ordered), metadata)));
        }
        externalMutationVersion.incrementAndGet();
        AgentEvent.ApprovalResolved resolvedEvent = new AgentEvent.ApprovalResolved(
                sessionId, pending.runId(), pending.approvalId(), pending.pendingToolName(),
                false, effectiveReason, false, null, Instant.now());
        broadcastToSubscribers(resolvedEvent);
        return true;
    }

    private boolean finalizeDeferredApprovalCancellationUnderLease(SessionLease lease) {
        if (lease == null) {
            return false;
        }
        return finalizeDeferredApprovalCancellationUnderLease(lease.fencingToken());
    }

    private boolean finalizeDeferredApprovalCancellationUnderLease(long fencingToken) {
        try {
            Optional<SessionEntry.PendingApprovalEntry> pendingOpt = runtime.sessionStore().loadHead(sessionId)
                    .flatMap(head -> head.snapshot().activePendingApproval());
            if (pendingOpt.isEmpty()) {
                return false;
            }
            String pendingApprovalId = pendingOpt.get().approvalId();
            if (runtime.controlPlane().isApprovalCancelled(sessionId, pendingApprovalId)) {
                applyPendingApprovalCancellationUnderLease(fencingToken, pendingApprovalId, "Approval cancelled");
                return false;
            }
            return true;
        } catch (RuntimeException ex) {
            LOG.warn("Failed to finalize deferred approval cancellation for session '{}': {}",
                    sessionId, ex.getMessage(), ex);
            return false;
        }
    }

    private void finalizeDeferredApprovalCancellationAfterLeaseRelease() {
        try {
            Optional<SessionEntry.PendingApprovalEntry> pendingOpt = runtime.sessionStore().loadHead(sessionId)
                    .flatMap(head -> head.snapshot().activePendingApproval());
            if (pendingOpt.isEmpty()) {
                return;
            }
            finalizeDeferredApprovalCancellationForApprovalAfterLeaseRelease(pendingOpt.get().approvalId());
        } catch (RuntimeException ex) {
            LOG.warn("Failed to finalize post-release deferred approval cancellation for session '{}': {}",
                    sessionId, ex.getMessage(), ex);
        }
    }

    private void finalizeDeferredApprovalCancellationForApprovalAfterLeaseRelease(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return;
        }
        try {
            if (!runtime.controlPlane().isApprovalCancelled(sessionId, approvalId)) {
                return;
            }
            Optional<SessionLease> leaseOpt = leaseRunner.tryAcquireLease("cancelPendingApproval");
            if (leaseOpt.isEmpty()) {
                return;
            }
            try (SessionLease lease = leaseOpt.get()) {
                try {
                    applyPendingApprovalCancellationUnderLease(
                            lease.fencingToken(), approvalId, "Approval cancelled");
                } finally {
                    drainTrailingSessionAborts();
                }
            }
        } catch (RuntimeException ex) {
            LOG.warn("Failed to finalize post-release deferred approval cancellation for session '{}': {}",
                    sessionId, ex.getMessage(), ex);
        }
    }

    private void drainTrailingSessionAborts() {
        try {
            while (runtime.controlPlane().pollAbort(sessionId, null).isPresent()) {
                // Drain session-wide aborts targeting a non-loop leased operation before releasing its lease.
            }
        } catch (RuntimeException ex) {
            LOG.warn("Failed to drain trailing session aborts for session '{}': {}",
                    sessionId, ex.getMessage(), ex);
        }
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
        leaseRunner.ensureRuntimeAcceptingWork();
        runtime.rejectIfDurableOrQuarantined(sessionId);
        ensureSessionAuthorizedAndCreated();
        EffectiveRunConfig runConfig = resolveEffectiveRunConfig(runOptions);
        StructuredOutputOptions effectiveOptions = options != null ? options : StructuredOutputOptions.defaults();
        StructuredOutputCodec<T> codec = StructuredOutputCodec.forType(targetType, effectiveOptions);
        AgentLoop.StructuredOutputTask<T> task = new AgentLoop.StructuredOutputTask<>(
                codec, effectiveOptions.maxValidationRetries());

        SessionLease lease = leaseRunner.acquireLeaseOrThrow("prompt");
        try {
            runtime.rejectIfDurableOrQuarantined(sessionId);
        } catch (RuntimeException ex) {
            lease.close();
            throw ex;
        }
        AtomicBoolean hadUncancelledPending = new AtomicBoolean(false);
        AgentLoop.StructuredLoopOutcome<T> outcome;
        try {
            outcome = leaseRunner.executeUnderLease(
                    lease,
                    AbortSignal.none(),
                    runConfig,
                    perRunListener,
                    (controller, activeRunId, nudged, drainRequested, fencingToken, broadcast) -> {
                        try {
                            return loop.runStructured(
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
                            );
                        } finally {
                            if (finalizeDeferredApprovalCancellationUnderLease(fencingToken)) {
                                hadUncancelledPending.set(true);
                            }
                        }
                    });
        } finally {
            if (hadUncancelledPending.get()) {
                finalizeDeferredApprovalCancellationAfterLeaseRelease();
            }
        }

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
        leaseRunner.ensureRuntimeAcceptingWork();
        runtime.rejectIfDurableOrQuarantined(sessionId);
        EffectiveRunConfig runConfig = resolveEffectiveRunConfig(runOptions);
        ensureSessionAuthorizedAndCreated();

        AbortSignal effectiveParent = parentSignal != null ? parentSignal : AbortSignal.none();
        RunResult result = null;
        Throwable failure = null;
        try {
            result = runAdmission.executeOrAdmitPrompt(
                    userMessage, runConfig, effectiveParent, inheritedAttributes, perRunListener);
            return result;
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            if (result != null && result.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
                result.pendingApproval().ifPresent(info ->
                        finalizeDeferredApprovalCancellationForApprovalAfterLeaseRelease(info.approvalId()));
            } else if (failure != null && !(failure instanceof StaleSessionWriteException)) {
                finalizeDeferredApprovalCancellationAfterLeaseRelease();
            }
        }
    }

    RunResult executeUnderAcquiredLease(SessionLease lease,
                                        Message.UserMessage userMessage,
                                        RunOptions runOptions,
                                        Consumer<AgentEvent> perRunListener) {
        return executeUnderAcquiredLease(lease, userMessage, runOptions, Map.of(), perRunListener);
    }

    RunResult executeUnderAcquiredLease(SessionLease lease,
                                        Message.UserMessage userMessage,
                                        RunOptions runOptions,
                                        Map<String, Object> inheritedAttributes,
                                        Consumer<AgentEvent> perRunListener) {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(userMessage, "userMessage");
        EffectiveRunConfig runConfig;
        try {
            leaseRunner.ensureRuntimeAcceptingWork();
            runConfig = resolveEffectiveRunConfig(runOptions);
            ensureSessionAuthorizedAndCreated();
        } catch (Throwable t) {
            boolean hadUncancelled = false;
            try {
                hadUncancelled = finalizeDeferredApprovalCancellationUnderLease(lease);
                drainTrailingSessionAborts();
            } finally {
                lease.close();
            }
            if (hadUncancelled) {
                finalizeDeferredApprovalCancellationAfterLeaseRelease();
            }
            throw t;
        }
        RunResult result = null;
        Throwable failure = null;
        try {
            result = runAdmission.executePromptUnderLease(
                    lease, userMessage, runConfig, AbortSignal.none(),
                    inheritedAttributes != null ? inheritedAttributes : Map.of(), perRunListener);
            return result;
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            if (result != null && result.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
                result.pendingApproval().ifPresent(info ->
                        finalizeDeferredApprovalCancellationForApprovalAfterLeaseRelease(info.approvalId()));
            } else if (failure != null && !(failure instanceof StaleSessionWriteException)) {
                finalizeDeferredApprovalCancellationAfterLeaseRelease();
            }
        }
    }

    /**
     * Manually triggers context compaction on the active branch, persisting a non-destructive
     * {@link SessionEntry.CompactionEntry} with its exact {@code firstKeptEntryId}.
     *
     * @return {@code true} if compaction ran and persisted a summary, {@code false} otherwise.
     */
    public boolean compactNow() {
        return compactNow(RunOptions.empty(), AbortSignal.none());
    }

    /**
     * Manually triggers context compaction on the active branch with cooperative cancellation.
     */
    public boolean compactNow(AbortSignal signal) {
        return compactNow(RunOptions.empty(), signal);
    }

    /**
     * Manually triggers context compaction on the active branch with per-run {@link RunOptions}
     * (for accurate dynamic tool schema token estimation) and cooperative cancellation.
     */
    public boolean compactNow(RunOptions runOptions, AbortSignal signal) {
        leaseRunner.ensureRuntimeAcceptingWork();
        runtime.rejectIfDurableOrQuarantined(sessionId);
        RunOptions opts = runOptions != null ? runOptions : RunOptions.empty();
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        ModelBinding preflight = resolveEffectiveModelBinding(opts);
        if (preflight.model() == null || preflight.client() == null) {
            throw new IllegalStateException(
                    "Both LlmClient and ModelSpec must be bound before calling compactNow()");
        }
        verifyAccessIfExists();
        SessionLease lease = leaseRunner.acquireLeaseOrThrow("compact");
        try {
            runtime.rejectIfDurableOrQuarantined(sessionId);
        } catch (RuntimeException ex) {
            lease.close();
            throw ex;
        }
        String observedPendingApprovalId = null;
        boolean hadUncancelledPending = false;
        boolean fencingLost = false;
        try (AbortSignal.Controller compactCtrl = AbortSignal.createLinked(effectiveSignal);
             SessionLeaseRunner.LeaseHeartbeat heartbeat = leaseRunner.startLeaseHeartbeat(lease, compactCtrl)) {
            verifyAccessIfExists();
            ModelBinding binding = resolveEffectiveModelBinding(opts);
            if (binding.model() == null || binding.client() == null) {
                throw new IllegalStateException(
                        "Both LlmClient and ModelSpec must be bound before calling compactNow()");
            }
            SessionStore store = runtime.sessionStore();
            Optional<ActiveSessionWindow> windowOpt = store.loadActiveWindow(sessionId);
            if (windowOpt.isPresent()) {
                verifyAccess(windowOpt.get().header());
            }
            List<SessionEntry> branch = windowOpt.map(ActiveSessionWindow::entries).orElse(List.of());
            SessionProjection projection = windowOpt.map(ActiveSessionWindow::project)
                    .orElseGet(() -> SessionProjector.project(List.of()));
            observedPendingApprovalId = projection.activePendingApproval()
                    .map(SessionEntry.PendingApprovalEntry::approvalId)
                    .orElse(null);
            EffectiveRunConfig compactConfig = resolveEffectiveRunConfig(opts);
            AgentProfile activeProfile = runtime.profiles().isEmpty()
                    ? null
                    : ProfileResolver.resolveActiveProfile(
                            runtime,
                            ProfileResolver.resolveActiveProfileId(runtime, projection.activeProfile()));
            ModelBinding compactBinding = activeProfile != null
                    ? ProfileResolver.resolveModelBinding(runtime, activeProfile, compactConfig, principal, binding)
                    : binding;
            PermissionPolicy policy = ProfileResolver.resolvePolicyStateSupplier(activeProfile, compactConfig)
                    .get().policy();
            ResolvedToolCatalog catalog;
            try {
                Map<String, Object> resolutionAttrs = ToolInvocationRunner.buildResolutionAttributes(
                        Map.of(), compactConfig.toolAttributes());
                ToolResolutionContext resolutionContext = new ToolResolutionContext(
                        sessionId, principal, compactBinding.model(), projection.state(), resolutionAttrs);
                catalog = ResolvedToolCatalog.resolve(runtime, activeProfile, compactConfig, resolutionContext, false);
            } catch (RuntimeException ex) {
                if (runtime.toolDiscovery() != null) {
                    throw ex;
                }
                LOG.warn("ToolProvider resolution failed during manual compactNow for session '{}'; "
                        + "falling back to static tools: {}", sessionId, ex.getMessage(), ex);
                catalog = runtime.staticToolCatalog(false);
            }
            List<ToolSpec> visibleTools = catalog.visibleSpecs(policy);
            String systemPrompt = ResolvedToolCatalog.appendCatalogAppendix(
                    ProfileResolver.resolveSystemPrompt(
                            runtime, activeProfile, compactConfig,
                            new AgentRuntime.SessionContext(sessionId, principal, compactBinding.model(), projection.state())),
                    catalog.catalogAppendix(policy));
            ContextStrategy strategy = compactConfig.contextStrategy();
            ContextPipeline.PreparedContext prepared = strategy.prepare(new ContextStrategy.Request(
                    sessionId,
                    principal,
                    branch,
                    projection,
                    compactBinding.model(),
                    compactBinding.client(),
                    systemPrompt,
                    visibleTools,
                    ContextPipeline.CompactionMode.MANUAL,
                    compactConfig.maxRecentTurnsOverride(),
                    compactCtrl.signal()
            ));
            if (prepared == null) {
                throw new IllegalStateException(
                        "ContextStrategy.prepare() returned null for session '" + sessionId
                                + "' (mode=MANUAL, strategy=" + strategy.getClass().getName() + ")");
            }
            compactCtrl.signal().throwIfAborted();
            if (!prepared.compacted()) {
                return false;
            }
            ModelStepExecutor.persistCompactionEntry(store, sessionId, lease.fencingToken(), branch, prepared);
            externalMutationVersion.incrementAndGet();
            AgentEvent.CompactionApplied event = new AgentEvent.CompactionApplied(
                    sessionId, null, prepared.messagesBefore(), prepared.messagesAfter(), Instant.now());
            broadcastToSubscribers(event);
            return true;
        } catch (StaleSessionWriteException stale) {
            fencingLost = true;
            throw stale;
        } finally {
            try {
                if (!fencingLost && observedPendingApprovalId != null) {
                    if (runtime.controlPlane().isApprovalCancelled(sessionId, observedPendingApprovalId)) {
                        applyPendingApprovalCancellationUnderLease(
                                lease.fencingToken(), observedPendingApprovalId, "Approval cancelled");
                    } else {
                        hadUncancelledPending = true;
                    }
                }
                if (!fencingLost) {
                    drainTrailingSessionAborts();
                }
            } catch (RuntimeException ex) {
                LOG.warn("Failed to finalize deferred approval cancellation after compactNow for session '{}': {}",
                        sessionId, ex.getMessage(), ex);
            } finally {
                lease.close();
            }
            if (hadUncancelledPending) {
                finalizeDeferredApprovalCancellationForApprovalAfterLeaseRelease(observedPendingApprovalId);
            }
        }
    }

    private ModelBinding resolveEffectiveModelBinding(RunOptions opts) {
        ModelBinding base = bindingState.get().binding();
        ModelBinding effective = base;
        if (opts != null && (opts.model() != null || opts.llmClient() != null || opts.reasoningEffort() != null)) {
            effective = new ModelBinding(
                    opts.model() != null ? opts.model() : base.model(),
                    opts.llmClient() != null ? opts.llmClient() : base.client(),
                    opts.reasoningEffort() != null ? opts.reasoningEffort() : base.reasoningEffort()
            );
        }
        if ((effective.model() == null || effective.client() == null) && !runtime.profiles().isEmpty()) {
            AgentProfile active = activeProfileId().flatMap(runtime::profile).orElse(null);
            if (active != null && active.modelSpec() != null) {
                ModelSpec m = opts != null && opts.model() != null ? opts.model() : active.modelSpec();
                ReasoningEffort e = opts != null && opts.reasoningEffort() != null
                        ? opts.reasoningEffort()
                        : (active.reasoningEffort() != null ? active.reasoningEffort() : effective.reasoningEffort());
                LlmClient c = opts != null && opts.llmClient() != null ? opts.llmClient() : active.llmClient();
                if (c == null && runtime.modelBindingResolver() != null) {
                    c = runtime.modelBindingResolver().resolve(m.provider(), m.id(), e, principal)
                            .map(ModelBinding::client)
                            .orElse(null);
                }
                if (m != null && c != null) {
                    effective = new ModelBinding(m, c, e);
                }
            }
        }
        return effective;
    }

    /**
     * Mid-run course correction: published durably to {@link RunControlPlane}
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
     * Non-destructive step-boundary context injection (RFC-018): delivers {@code text} after
     * the active tool batch commits (if busy) or wakes the session (if idle and not suspended).
     */
    public boolean inject(String text) {
        return inject(text, "EXTERNAL", Map.of(), false, true);
    }

    /**
     * Non-destructive step-boundary context injection with full control over {@code source},
     * {@code metadata}, {@code discardOnAbort}, and {@code wakeOnIdle}.
     */
    public boolean inject(String text,
                          String source,
                          Map<String, Object> metadata,
                          boolean discardOnAbort,
                          boolean wakeOnIdle) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return runtime.deliverInject(
                sessionId,
                principal,
                new RunControlPlane.Command.Inject(
                        UUID.randomUUID().toString(),
                        sessionId,
                        text,
                        source,
                        metadata,
                        discardOnAbort,
                        principal.id(),
                        Instant.now()
                ),
                wakeOnIdle
        );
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
        leaseRunner.ensureRuntimeAcceptingWork();
        runtime.rejectIfDurableOrQuarantined(sessionId);
        verifyAccessIfExists();
        SessionLease lease = leaseRunner.acquireLeaseOrThrow("rewind");
        boolean hadUncancelledPending = false;
        try {
            runtime.rejectIfDurableOrQuarantined(sessionId);
            verifyAccessIfExists();
            runtime.sessionStore().setLeaf(sessionId, entryId);
            externalMutationVersion.incrementAndGet();
        } finally {
            try {
                hadUncancelledPending = finalizeDeferredApprovalCancellationUnderLease(lease);
                drainTrailingSessionAborts();
            } finally {
                lease.close();
            }
            if (hadUncancelledPending) {
                finalizeDeferredApprovalCancellationAfterLeaseRelease();
            }
        }
    }

    public Map<String, Map<String, Object>> projectedState() {
        Optional<SessionHead> head = runtime.sessionStore().loadHead(sessionId);
        if (head.isEmpty()) {
            return Map.of();
        }
        verifyAccess(head.get().header());
        return head.get().snapshot().state();
    }

    public AgentSession fork(String fromEntryId, String newSessionId) {
        verifyAccessIfExists();
        String forkedId = runtime.sessionStore().fork(sessionId, fromEntryId, newSessionId);
        return runtime.openSession(forkedId, principal);
    }

    private EffectiveRunConfig resolveEffectiveRunConfig(RunOptions runOptions) {
        RunOptions opts = runOptions != null ? runOptions : RunOptions.empty();
        ModelBinding sessionBinding = bindingState.get().binding();
        ModelSpec initialModel = opts.model() != null ? opts.model() : sessionBinding.model();
        LlmClient initialClient = opts.llmClient() != null ? opts.llmClient() : sessionBinding.client();
        if ((initialModel == null || initialClient == null) && !runtime.profiles().isEmpty()) {
            AgentProfile initialProfile = activeProfileId().flatMap(runtime::profile).orElse(null);
            if (initialProfile != null) {
                if (initialModel == null) {
                    initialModel = initialProfile.modelSpec();
                }
                if (initialClient == null) {
                    initialClient = initialProfile.llmClient();
                }
                if (initialClient == null && initialModel != null && runtime.modelBindingResolver() != null) {
                    ReasoningEffort effort = opts.reasoningEffort() != null
                            ? opts.reasoningEffort()
                            : (initialProfile.reasoningEffort() != null
                                    ? initialProfile.reasoningEffort()
                                    : sessionBinding.reasoningEffort());
                    initialClient = runtime.modelBindingResolver()
                            .resolve(initialModel.provider(), initialModel.id(), effort, principal)
                            .map(ModelBinding::client)
                            .orElse(null);
                }
            }
        }
        if (initialModel == null || initialClient == null) {
            throw new IllegalStateException(
                    "Both LlmClient and ModelSpec must be configured on AgentRuntime, bound via AgentSession.setModel(), or supplied via RunOptions");
        }
        Supplier<ModelBinding> sessionBindingSupplier = () -> bindingState.get().binding();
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
        return EffectiveRunConfig.resolve(
                runtime, opts, bindingSupplier, policySupplier, sessionBindingSupplier, this::currentPolicyState);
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
        if (sessionVerifiedExists) {
            return;
        }
        SessionStore store = runtime.sessionStore();
        SessionHeader header = SessionHeader.builder(sessionId)
                .agentId(runtime.agentId())
                .tenantId(principal.tenantId())
                .principalId(principal.id())
                .build();
        try {
            store.create(header);
            sessionVerifiedExists = true;
        } catch (SessionException ex) {
            Optional<SessionHeader> raced = store.getHeader(sessionId);
            if (raced.isPresent()) {
                verifyAccess(raced.get());
                sessionVerifiedExists = true;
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
        externalMutationVersion.incrementAndGet();
        AgentEvent.ModelChanged event = new AgentEvent.ModelChanged(
                sessionId, null, model.provider(), model.id(), effort.name(), Instant.now());
        broadcastToSubscribers(event);
    }

    private void executeGuardedConfigMutation(String operation, Runnable action) {
        if (runtime.turnStore() == null) {
            action.run();
            return;
        }
        runtime.rejectIfDurableOrQuarantined(sessionId);
        SessionLease lease = leaseRunner.acquireLeaseOrThrow(operation);
        try {
            runtime.rejectIfDurableOrQuarantined(sessionId);
            action.run();
        } finally {
            lease.close();
        }
    }

    private void broadcastToSubscribers(AgentEvent event) {
        leaseRunner.broadcastToSubscribers(bindingState.get().eventContext(), event);
    }
}
