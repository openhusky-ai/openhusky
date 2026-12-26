package dev.openhusky.agui;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.durable.DurableApprovalRecord;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.ReconciliationOutcome;
import dev.openhusky.core.durable.ReconciliationResolution;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.durable.TurnView;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RuntimeShuttingDownException;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Container-agnostic execution bridge connecting {@link AgUiRunInput}, {@link AgentRuntime},
 * {@link AgUiEventMapper}, {@link AgUiApprovalBroker}, and {@link EventStreamLog}.
 *
 * <p>Supports stateless multi-pod deployments via {@link dev.openhusky.core.cluster.SessionLeaseManager},
 * {@link RunControlPlane}, {@link EventStreamLog}, and Archetype B suspended HITL approvals.</p>
 */
public final class AgUiRunner implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AgUiRunner.class);

    private record ActiveRunEntry(String runId, AgentSession session) {}

    private static final class WakeupStreamState {
        final String threadId;
        final String runId;
        final AgUiEventMapper mapper;
        final ReentrantLock lock = new ReentrantLock();
        volatile boolean terminal;

        WakeupStreamState(String threadId, String runId) {
            this.threadId = threadId;
            this.runId = runId;
            this.mapper = new AgUiEventMapper(threadId, runId);
        }
    }

    @FunctionalInterface
    private interface TrackedRunExecutor {
        RunResult execute(Consumer<AgentEvent> eventConsumer);
    }

    private final AgentRuntime runtime;
    private final boolean emitInitialStateSnapshot;
    private final Function<AgUiRunInput, Principal> principalResolver;
    private final BiFunction<AgUiRunInput, Principal, AgentSession> sessionResolver;
    private final boolean customSessionResolver;
    private final AgUiApprovalBroker approvalBroker;
    private final EventStreamLog eventStreamLog;
    private final DurableTurnRuntime durableTurnRuntime;
    private final DurableAgUiStreamBridge durableStreamBridge;
    private final boolean ownsDurableStreamBridge;
    private final ConcurrentHashMap<String, ActiveRunEntry> activeRuns = new ConcurrentHashMap<>();
    private final Set<String> locallyTrackedRunIds = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, WakeupStreamState> wakeupStreams = new ConcurrentHashMap<>();
    private final AgUiRunStreamTailer streamTailer;
    private final AutoCloseable runtimeEventSubscription;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private AgUiRunner(Builder builder) {
        this.runtime = Objects.requireNonNull(builder.runtime, "runtime");
        this.emitInitialStateSnapshot = builder.emitInitialStateSnapshot;
        this.principalResolver = builder.principalResolver != null
                ? builder.principalResolver
                : ignored -> Principal.anonymous();
        this.customSessionResolver = builder.sessionResolver != null;
        this.sessionResolver = builder.sessionResolver != null
                ? builder.sessionResolver
                : (input, principal) -> this.runtime.openSession(input.effectiveThreadId(), principal);
        this.approvalBroker = builder.approvalBroker;
        this.eventStreamLog = builder.eventStreamLog != null
                ? builder.eventStreamLog
                : new InMemoryEventStreamLog();
        this.durableTurnRuntime = builder.durableTurnRuntime;
        if (builder.durableStreamBridge != null) {
            this.durableStreamBridge = builder.durableStreamBridge;
            this.ownsDurableStreamBridge = false;
        } else if (this.durableTurnRuntime != null) {
            this.durableStreamBridge = DurableAgUiStreamBridge.attach(
                    this.durableTurnRuntime, this.eventStreamLog, this.emitInitialStateSnapshot);
            this.ownsDurableStreamBridge = true;
        } else {
            this.durableStreamBridge = null;
            this.ownsDurableStreamBridge = false;
        }
        this.streamTailer = new AgUiRunStreamTailer(this);
        this.runtimeEventSubscription = this.runtime.addEventListener(this::onRuntimeEvent);
    }

    public static Builder builder(AgentRuntime runtime) {
        return new Builder(runtime);
    }

    public AgentRuntime runtime() {
        return runtime;
    }

    public AgUiApprovalBroker approvalBroker() {
        return approvalBroker;
    }

    public EventStreamLog eventStreamLog() {
        return eventStreamLog;
    }

    public DurableTurnRuntime durableTurnRuntime() {
        return durableTurnRuntime;
    }

    public DurableAgUiStreamBridge durableStreamBridge() {
        return durableStreamBridge;
    }

    /**
     * Unregisters this runner's runtime event bridge listener cleanly. Idempotent.
     */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                runtimeEventSubscription.close();
            } catch (Exception ex) {
                log.warn("Failed to unregister AgUiRunner runtime event listener: {}", ex.getMessage(), ex);
            }
            if (ownsDurableStreamBridge && durableStreamBridge != null) {
                try {
                    durableStreamBridge.close();
                } catch (Exception ex) {
                    log.warn("Failed to close DurableAgUiStreamBridge: {}", ex.getMessage(), ex);
                }
            }
            wakeupStreams.clear();
        }
    }

    // =========================================================================
    // Durable Turn Facade (Opt-in when DurableTurnRuntime is wired — RFC-028 §7.2)
    // =========================================================================

    public TurnView submitTurn(Principal principal, TurnSubmission submission) {
        DurableTurnRuntime dtr = requireDurableTurnRuntime();
        Principal effective = principal != null ? principal : Principal.anonymous();
        return dtr.submit(effective, submission).toView();
    }

    public Optional<TurnView> getTurn(Principal principal, String turnId) {
        DurableTurnRuntime dtr = requireDurableTurnRuntime();
        Principal effective = principal != null ? principal : Principal.anonymous();
        return dtr.getTurnView(effective, turnId);
    }

    public List<TurnView> listTurns(Principal principal, String sessionId, int limit) {
        DurableTurnRuntime dtr = requireDurableTurnRuntime();
        Principal effective = principal != null ? principal : Principal.anonymous();
        return dtr.listTurns(effective, sessionId, limit).stream()
                .map(TurnRecord::toView)
                .toList();
    }

    public TurnView cancelTurn(Principal principal, String turnId, String reason) {
        DurableTurnRuntime dtr = requireDurableTurnRuntime();
        Principal effective = principal != null ? principal : Principal.anonymous();
        return dtr.cancelTurn(effective, turnId, reason).toView();
    }

    public ReconciliationOutcome reconcileTurn(Principal operator,
                                               String turnId,
                                               ToolInvocationId invocationId,
                                               ReconciliationResolution resolution) {
        DurableTurnRuntime dtr = requireDurableTurnRuntime();
        Principal effective = operator != null ? operator : Principal.anonymous();
        return dtr.reconcileUnknownEffect(effective, turnId, invocationId, resolution);
    }

    public TurnView resumeDurableApproval(Principal principal,
                                          String turnId,
                                          String approvalId,
                                          ApprovalDecision decision) {
        DurableTurnRuntime dtr = requireDurableTurnRuntime();
        Principal effective = principal != null ? principal : Principal.anonymous();
        return dtr.resumeApproval(effective, turnId, approvalId, decision).toView();
    }

    public void streamTurn(String turnId,
                           Principal principal,
                           long afterSequenceId,
                           AbortSignal signal,
                           Consumer<EventStreamLog.SequencedEvent> sink) {
        DurableTurnRuntime dtr = requireDurableTurnRuntime();
        Principal effective = principal != null ? principal : Principal.anonymous();
        TurnRecord turn = dtr.getTurn(effective, turnId)
                .orElseThrow(() -> new DurableException(
                        "TURN_NOT_FOUND", "Turn not found: " + turnId));
        var expected = authorizeStream(turnId, turn.sessionId(), effective, dtr.turnStore(), Optional.of(turn));
        streamTailer.streamAuthorized(turnId, expected, effective, afterSequenceId, signal, sink);
    }

    /**
     * Resolves the durable {@code turnId} owning {@code approvalId} when {@link DurableTurnRuntime}
     * is wired, enabling {@code POST /approve} to route durable approvals transparently.
     */
    public Optional<String> findDurableTurnIdForApproval(String threadId, String approvalId) {
        if (durableTurnRuntime == null || approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        Optional<DurableApprovalRecord> existingDecision = durableTurnRuntime.approvalStore().getDecision(approvalId);
        if (existingDecision.isPresent() && existingDecision.get().turnId() != null
                && !existingDecision.get().turnId().isBlank()) {
            return Optional.of(existingDecision.get().turnId());
        }
        String resolvedThreadId = (threadId != null && !threadId.isBlank())
                ? threadId
                : findThreadIdForApproval(approvalId).orElse(null);
        if (resolvedThreadId != null) {
            Optional<SessionHead> headOpt = runtime.sessionStore().loadHead(resolvedThreadId);
            if (headOpt.isPresent()) {
                Optional<SessionEntry.PendingApprovalEntry> paOpt = headOpt.get().snapshot().activePendingApproval();
                if (paOpt.isPresent() && approvalId.equals(paOpt.get().approvalId())) {
                    String candidateTurnId = paOpt.get().runId();
                    if (candidateTurnId != null && durableTurnRuntime.turnStore().getTurn(candidateTurnId).isPresent()) {
                        return Optional.of(candidateTurnId);
                    }
                }
            }
            List<TurnRecord> recent = durableTurnRuntime.turnStore().listTurnsBySession(resolvedThreadId, 20);
            for (int i = recent.size() - 1; i >= 0; i--) {
                TurnRecord turn = recent.get(i);
                if (approvalId.equals(turn.checkpoint().activeApprovalId())) {
                    return Optional.of(turn.turnId());
                }
            }
        }
        return Optional.empty();
    }

    Optional<TurnRecord> durableTurn(String runId, EventStreamLog.StreamIdentity expected) {
        if (durableTurnRuntime == null || expected == null || expected.incarnation() == null) {
            return Optional.empty();
        }
        return durableTurnRuntime.turnStore().getTurn(runId)
                .filter(t -> expected.incarnation().equals(t.executionIncarnation())
                        && t.sessionId().equals(expected.sessionId()));
    }

    boolean reverifyDurableStreamAccess(String runId, EventStreamLog.StreamIdentity expected, Principal principal) {
        if (durableTurnRuntime == null || expected == null || expected.incarnation() == null) {
            return false;
        }
        try {
            Optional<TurnRecord> turn = durableTurn(runId, expected);
            if (turn.isEmpty()) {
                return false;
            }
            authorizeStream(runId, expected.sessionId(), principal, durableTurnRuntime.turnStore(), turn);
            return true;
        } catch (SessionAccessDeniedException denied) {
            return false;
        }
    }

    boolean reconcileDurableStream(String runId, EventStreamLog.StreamIdentity expected) {
        if (durableTurnRuntime == null || expected.incarnation() == null) {
            return false;
        }
        var turn = durableTurnRuntime.turnStore().getTurn(runId)
                .filter(t -> expected.incarnation().equals(t.executionIncarnation()) && t.sessionId().equals(expected.sessionId()));
        if (turn.isEmpty()) return false;
        if (!turn.get().status().isTerminal()) {
            return durableStreamBridge.registerCurrentTurn(turn.get());
        }
        durableStreamBridge.reconcileTerminal(turn.get());
        return !eventStreamLog.isTerminal(runId);
    }

    private DurableTurnRuntime requireDurableTurnRuntime() {
        if (durableTurnRuntime == null) {
            throw new IllegalStateException("DurableTurnRuntime is not configured on AgUiRunner");
        }
        return durableTurnRuntime;
    }

    /**
     * Executes a single AG-UI run synchronously on the calling thread (designed for JDK 21 virtual threads),
     * streaming mapped {@link AgUiEvent}s to {@code sink}.
     */
    public RunResult run(AgUiRunInput input, AbortSignal signal, Consumer<AgUiEvent> sink) {
        return run(input, null, signal, sink);
    }

    /**
     * Executes a single AG-UI run using an explicitly authenticated {@link Principal}
     * (bypassing {@code Builder.principalResolver} when non-null), streaming mapped {@link AgUiEvent}s to {@code sink}.
     */
    public RunResult run(
            AgUiRunInput input,
            Principal authenticatedPrincipal,
            AbortSignal signal,
            Consumer<AgUiEvent> sink
    ) {
        return run(input, authenticatedPrincipal, RunOptions.empty(), signal, sink);
    }

    /**
     * Executes a single AG-UI run using an explicitly authenticated {@link Principal} and per-run
     * {@link RunOptions}, auto-injecting {@link AgUiContextKeys} into {@code ToolContext.attributes()},
     * and streaming mapped {@link AgUiEvent}s to {@code sink}.
     *
     * @throws ConcurrentRunException if {@code input.effectiveThreadId()} already has an active run
     *                                under {@link dev.openhusky.core.runtime.ConcurrentRunPolicy#REJECT}
     */
    public RunResult run(
            AgUiRunInput input,
            Principal authenticatedPrincipal,
            RunOptions runOptions,
            AbortSignal signal,
            Consumer<AgUiEvent> sink
    ) {
        Objects.requireNonNull(sink, "sink");
        return runSequenced(input, authenticatedPrincipal, runOptions, signal, se -> sink.accept(se.event()));
    }

    /**
     * Executes a single AG-UI run, recording every emitted {@link AgUiEvent} into {@link #eventStreamLog()}
     * and delivering {@link EventStreamLog.SequencedEvent} frames (with monotonic sequence IDs) to {@code sink}.
     */
    public RunResult runSequenced(
            AgUiRunInput input,
            Principal authenticatedPrincipal,
            RunOptions runOptions,
            AbortSignal signal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(sink, "sink");
        RunOptions effectiveRunOptions = runOptions != null ? runOptions : RunOptions.empty();
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        Message.UserMessage userMessage = input.extractLatestUserMessage()
                .orElseThrow(() -> new IllegalArgumentException("AgUiRunInput must contain a user message"));
        String threadId = input.effectiveThreadId();
        String runId = input.effectiveRunId();

        Principal principal = authenticatedPrincipal != null
                ? authenticatedPrincipal
                : principalResolver.apply(input);
        if (principal == null) {
            principal = Principal.anonymous();
        }

        ActiveRunEntry existingLocal = activeRuns.get(threadId);
        if (existingLocal != null
                && !runtime.sessionAccessPolicy().permits(existingLocal.session().principal(), principal)) {
            throw new SessionAccessDeniedException(threadId, runtime.sessionAccessPolicy());
        }

        AgentSession session = Objects.requireNonNull(
                sessionResolver.apply(input, principal),
                "sessionResolver returned null session");
        if (!runtime.sessionAccessPolicy().permits(session.principal(), principal)) {
            throw new SessionAccessDeniedException(threadId, runtime.sessionAccessPolicy());
        }

        Map<String, Object> inheritedAttributes = new LinkedHashMap<>();
        inheritedAttributes.put(AgUiContextKeys.THREAD_ID, threadId);
        inheritedAttributes.put(AgUiContextKeys.RUN_ID, runId);
        inheritedAttributes.put(AgUiContextKeys.STATE, input.state());
        inheritedAttributes.put(AgUiContextKeys.CONTEXT, input.context());

        return executeTrackedRun(
                threadId,
                runId,
                session,
                effectiveSignal,
                sink,
                "Failed during AG-UI run execution",
                eventConsumer -> session.promptWithParentSignal(
                        userMessage, effectiveRunOptions, effectiveSignal, inheritedAttributes, eventConsumer));
    }

    /**
     * Resumes a suspended HITL approval checkpoint on any pod, recording emitted events into
     * {@link #eventStreamLog()} and streaming {@link AgUiEvent}s to {@code sink}.
     */
    public RunResult resumeApproval(
            String threadId,
            String approvalId,
            ApprovalDecision decision,
            Principal principal,
            RunOptions runOptions,
            AbortSignal signal,
            Consumer<AgUiEvent> sink
    ) {
        Objects.requireNonNull(sink, "sink");
        return resumeApprovalSequenced(threadId, approvalId, decision, principal, runOptions, signal,
                se -> sink.accept(se.event()));
    }

    /**
     * Resumes a suspended HITL approval checkpoint on any pod, recording emitted events into
     * {@link #eventStreamLog()} and delivering {@link EventStreamLog.SequencedEvent} frames to {@code sink}.
     */
    public RunResult resumeApprovalSequenced(
            String threadId,
            String approvalId,
            ApprovalDecision decision,
            Principal principal,
            RunOptions runOptions,
            AbortSignal signal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        if (threadId == null || threadId.isBlank()) {
            throw new IllegalArgumentException("threadId must not be blank");
        }
        if (approvalId == null || approvalId.isBlank()) {
            throw new IllegalArgumentException("approvalId must not be blank");
        }
        Objects.requireNonNull(decision, "decision");
        Objects.requireNonNull(sink, "sink");

        RunOptions effectiveRunOptions = runOptions != null ? runOptions : RunOptions.empty();
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        Principal effectivePrincipal = principal != null ? principal : Principal.anonymous();

        Optional<SessionHeader> headerOpt = runtime.sessionStore().getHeader(threadId);
        if (headerOpt.isEmpty()) {
            throw new ApprovalNotFoundException("Thread '" + threadId + "' not found");
        }
        if (!runtime.sessionAccessPolicy().permits(headerOpt.get(), effectivePrincipal)) {
            throw new SessionAccessDeniedException(threadId, runtime.sessionAccessPolicy());
        }

        String resumeRunId = UUID.randomUUID().toString();
        AgentSession session = openSessionForResume(threadId, resumeRunId, effectivePrincipal);
        if (!runtime.sessionAccessPolicy().permits(session.principal(), effectivePrincipal)) {
            throw new SessionAccessDeniedException(threadId, runtime.sessionAccessPolicy());
        }

        try {
            return executeTrackedRun(
                    threadId,
                    resumeRunId,
                    session,
                    effectiveSignal,
                    sink,
                    "Failed during AG-UI approval resume",
                    eventConsumer -> session.resumeApproval(
                            approvalId, decision, effectiveRunOptions, effectiveSignal, eventConsumer));
        } catch (RuntimeShuttingDownException | SessionAccessDeniedException | ConcurrentRunException
                 | ApprovalConflictException | ApprovalNotFoundException ex) {
            throw ex;
        } catch (IllegalStateException ex) {
            throw translateResumeIllegalState(threadId, approvalId, ex);
        }
    }

    /**
     * Returns {@code true} when {@code threadId} currently has an active run in progress
     * (either locally on this pod or leased cluster-wide via {@link AgentRuntime#leaseManager()}).
     */
    public boolean isRunning(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return false;
        }
        return activeRuns.containsKey(threadId) || runtime.leaseManager().isLeased(threadId);
    }

    /**
     * Sends a mid-run steering instruction to an active {@code threadId} (works locally or cross-pod).
     */
    public boolean steer(String threadId, String instruction) {
        return steer(threadId, null, instruction);
    }

    /**
     * Sends a mid-run steering instruction to an active {@code threadId} across pods,
     * verifying {@code principal} against {@link AgentRuntime#sessionAccessPolicy()}.
     */
    public boolean steer(String threadId, Principal principal, String instruction) {
        if (threadId == null || threadId.isBlank() || instruction == null || instruction.isBlank()) {
            return false;
        }
        verifyThreadAccess(threadId, principal);
        ActiveRunEntry local = activeRuns.get(threadId);
        if (local != null) {
            local.session().steer(instruction);
            return true;
        }
        if (runtime.leaseManager().isLeased(threadId)) {
            String actorId = principal != null ? principal.id() : null;
            var target = activeDurableTurn(threadId);
            runtime.controlPlane().publish(new RunControlPlane.Command.Steer(
                    UUID.randomUUID().toString(), threadId, instruction, actorId, Instant.now(),
                    target.map(TurnRecord::turnId).orElse(null), target.map(TurnRecord::executionIncarnation).orElse(null)));
            return true;
        }
        return false;
    }

    /**
     * Publishes a durable follow-up message for {@code threadId}. If no pod currently holds the
     * session lease (closing the lease-release evaporation race), starts the follow-up turn
     * asynchronously when model configuration is available.
     */
    public boolean followUp(String threadId, String text) {
        return followUp(threadId, null, text, RunOptions.empty());
    }

    /**
     * Publishes a durable follow-up message for {@code threadId} after enforcing {@link AgentRuntime#sessionAccessPolicy()}.
     */
    public boolean followUp(String threadId, Principal principal, String text) {
        return followUp(threadId, principal, text, RunOptions.empty());
    }

    /**
     * Publishes a durable follow-up message for {@code threadId} with optional per-run {@link RunOptions}
     * used if this pod immediately claims and executes the follow-up turn.
     */
    public boolean followUp(String threadId, Principal principal, String text, RunOptions runOptions) {
        if (threadId == null || threadId.isBlank() || text == null || text.isBlank()) {
            return false;
        }
        verifyThreadAccess(threadId, principal);
        if (runtime.isShuttingDown()) {
            throw new RuntimeShuttingDownException(
                    "AgentRuntime '" + runtime.instanceId() + "' is shutting down and not accepting follow-up requests");
        }
        String actorId = principal != null ? principal.id() : null;
        RunControlPlane.Command.FollowUp command = new RunControlPlane.Command.FollowUp(
                UUID.randomUUID().toString(), threadId, text, actorId, Instant.now());
        runtime.controlPlane().publish(command);

        // Close the evaporation race window: if no pod holds the lease right after publishing,
        // try to atomically claim the follow-up and launch a turn asynchronously.
        if (!isRunning(threadId) && canExecuteTurn(threadId, runOptions)) {
            Optional<SessionLease> probe = runtime.leaseManager().tryAcquire(
                    threadId, runtime.instanceId(), "follow-up-handoff", runtime.leaseTtl());
            if (probe.isPresent()) {
                Optional<RunControlPlane.Command.FollowUp> claimed;
                try {
                    claimed = runtime.controlPlane().pollFollowUp(threadId);
                } finally {
                    probe.get().close();
                }
                if (claimed.isPresent()) {
                    RunControlPlane.Command.FollowUp claimedCmd = claimed.get();
                    RunOptions effectiveOpts = runOptions != null ? runOptions : RunOptions.empty();
                    HuskyExecutors.startThread("openhusky-agui-followup-" + threadId, () -> {
                        AgUiRunInput followUpInput = new AgUiRunInput(
                                threadId,
                                null,
                                Map.of(),
                                List.of(new AgUiRunInput.InputMessage(null, "user", claimedCmd.text())),
                                List.of(),
                                List.of(),
                                Map.of());
                        try {
                            runSequenced(followUpInput, principal, effectiveOpts, AbortSignal.none(), ignored -> {});
                        } catch (ConcurrentRunException busy) {
                            // Another pod acquired the lease right after our probe closed; re-enqueue durably with a fresh commandId.
                            runtime.controlPlane().publish(new RunControlPlane.Command.FollowUp(
                                    UUID.randomUUID().toString(),
                                    claimedCmd.sessionId(),
                                    claimedCmd.text(),
                                    claimedCmd.actorId(),
                                    Instant.now()));
                        } catch (RuntimeException ex) {
                            log.warn("Background follow-up execution failed for threadId={}: {}",
                                    threadId, ex.getMessage(), ex);
                        }
                    });
                }
            }
        }
        return true;
    }

    /**
     * Cooperatively aborts an active {@code threadId} (locally or cross-pod).
     */
    public boolean abort(String threadId, String reason) {
        return abort(threadId, null, null, reason);
    }

    /**
     * Cooperatively aborts an active run on {@code threadId} (optionally scoped to {@code runId})
     * locally and/or across pods via {@link RunControlPlane}.
     */
    public boolean abort(String threadId, String runId, Principal principal, String reason) {
        if (threadId == null || threadId.isBlank()) {
            return false;
        }
        verifyThreadAccess(threadId, principal);
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason : "Aborted by client";

        ActiveRunEntry local = activeRuns.get(threadId);
        if (runId != null && !runId.isBlank()) {
            String knownActiveRunId = local != null
                    ? local.runId()
                    : eventStreamLog.activeRunIdForThread(threadId).orElse(null);
            if (knownActiveRunId != null && !knownActiveRunId.equals(runId)) {
                return false;
            }
        }

        if (local != null) {
            local.session().abort(effectiveReason);
            if (approvalBroker != null) {
                approvalBroker.cancelForSession(threadId, effectiveReason);
            }
            return true;
        }
        if (runtime.leaseManager().isLeased(threadId)) {
            String actorId = principal != null ? principal.id() : null;
            var target = activeDurableTurn(threadId);
            if (target.isPresent() && runId != null && !runId.isBlank() && !runId.equals(target.get().turnId())) {
                return false;
            }
            // 内联执行使用独立的内部 runId，只有持久化回合可以按外部 ID 定向。
            runtime.controlPlane().publish(new RunControlPlane.Command.Abort(
                    UUID.randomUUID().toString(), threadId, target.map(TurnRecord::turnId).orElse(null),
                    effectiveReason, actorId, Instant.now(), target.map(TurnRecord::executionIncarnation).orElse(null)));
            if (approvalBroker != null) {
                approvalBroker.cancelForSession(threadId, effectiveReason);
            }
            return true;
        }
        return false;
    }

    /**
     * Cooperatively aborts all active runs on this pod and cancels any pending local HITL approvals.
     */
    public int abortAll(String reason) {
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason : "Server shutting down";
        int aborted = 0;
        for (Map.Entry<String, ActiveRunEntry> entry : activeRuns.entrySet()) {
            entry.getValue().session().abort(effectiveReason);
            aborted++;
        }
        if (approvalBroker != null) {
            approvalBroker.cancelAll(effectiveReason);
        }
        return aborted;
    }

    /**
     * Resolves a pending blocking HITL approval request via the configured {@link AgUiApprovalBroker}.
     */
    public boolean approve(String approvalId, ApprovalDecision decision) {
        if (approvalBroker == null || approvalId == null || approvalId.isBlank() || decision == null) {
            return false;
        }
        return approvalBroker.resolve(approvalId, decision);
    }

    /**
     * Resolves a pending blocking HITL approval request after verifying {@code principal} is permitted
     * to access the owning session under {@link AgentRuntime#sessionAccessPolicy()}.
     */
    public boolean approve(String approvalId, ApprovalDecision decision, Principal principal) {
        if (approvalBroker == null || approvalId == null || approvalId.isBlank() || decision == null) {
            return false;
        }
        Optional<String> sessionIdOpt = approvalBroker.sessionIdFor(approvalId);
        if (sessionIdOpt.isEmpty()) {
            return false;
        }
        String sessionId = sessionIdOpt.get();
        verifyThreadAccess(sessionId, principal);
        return approvalBroker.resolve(approvalId, decision);
    }

    /**
     * Returns the current execution status of {@code threadId} for an anonymous caller.
     */
    public ThreadStatus getThreadStatus(String threadId) {
        return getThreadStatus(threadId, null);
    }

    /**
     * Returns the current execution status of {@code threadId} ({@code IDLE}, {@code RUNNING}, or
     * {@code SUSPENDED_WAITING_APPROVAL}) using {@link AgentRuntime#leaseManager()} and O(1)
     * {@link dev.openhusky.session.SessionStore#loadHead(String)}.
     */
    public ThreadStatus getThreadStatus(String threadId, Principal principal) {
        if (threadId == null || threadId.isBlank()) {
            throw new IllegalArgumentException("threadId must not be blank");
        }

        verifyThreadAccess(threadId, principal);
        ActiveRunEntry local = activeRuns.get(threadId);
        if (local != null) {
            return new ThreadStatus(threadId, ThreadStatus.State.RUNNING, local.runId(), null);
        }

        Optional<TurnRecord> activeDurable = activeDurableTurn(threadId);
        if (activeDurable.isPresent()) {
            TurnRecord dt = activeDurable.get();
            if (dt.status() == dev.openhusky.core.durable.TurnStatus.SUSPENDED_WAITING_INTERACTION) {
                if (durableTurnRuntime == null || durableTurnRuntime.pendingInteraction(principal, dt.turnId()).isEmpty()) {
                    throw new dev.openhusky.core.durable.DurableException(
                            dev.openhusky.core.interaction.InteractionErrorCodes.NOT_FOUND, "Interaction not found");
                }
                return new ThreadStatus(threadId, ThreadStatus.State.SUSPENDED_WAITING_INTERACTION, dt.turnId(), null);
            }
            if (dt.status() == dev.openhusky.core.durable.TurnStatus.RUNNING
                    || dt.status() == dev.openhusky.core.durable.TurnStatus.QUEUED) {
                return new ThreadStatus(threadId, ThreadStatus.State.RUNNING, dt.turnId(), null);
            }
        }

        Optional<SessionHead> headOpt = runtime.sessionStore().loadHead(threadId);
        if (runtime.leaseManager().isLeased(threadId)) {
            String activeRunId = eventStreamLog.activeRunIdForThread(threadId).orElse(null);
            return new ThreadStatus(threadId, ThreadStatus.State.RUNNING, activeRunId, null);
        }

        if (headOpt.isPresent()) {
            Optional<SessionEntry.PendingApprovalEntry> pendingOpt = headOpt.get().snapshot().activePendingApproval();
            if (pendingOpt.isPresent()) {
                SessionEntry.PendingApprovalEntry pa = pendingOpt.get();
                ThreadStatus.PendingApprovalSummary summary = new ThreadStatus.PendingApprovalSummary(
                        pa.approvalId(),
                        pa.runId(),
                        pa.pendingToolCallId(),
                        pa.pendingToolName(),
                        pa.pendingToolArgumentsJson(),
                        pa.reason()
                );
                return new ThreadStatus(threadId, ThreadStatus.State.SUSPENDED_WAITING_APPROVAL, null, summary);
            }
        }

        return new ThreadStatus(threadId, ThreadStatus.State.IDLE, null, null);
    }

    /**
     * Returns the redacted pending interaction for {@code turnId} (RFC-033 §6.2).
     */
    public Optional<dev.openhusky.core.durable.PendingInteraction> getPendingInteraction(
            String turnId, Principal principal) {
        if (durableTurnRuntime == null) {
            throw new dev.openhusky.core.durable.DurableException(
                    dev.openhusky.core.interaction.InteractionErrorCodes.NOT_FOUND, "Interaction not found");
        }
        return durableTurnRuntime.pendingInteraction(principal, turnId);
    }

    /**
     * Submits a validated answer for an open {@code USER} interaction on {@code turnId} (RFC-033 §6.2).
     */
    public dev.openhusky.core.durable.InteractionReceipt answerInteraction(
            String turnId,
            String interactionId,
            String requestId,
            com.fasterxml.jackson.databind.JsonNode answerNode,
            Principal principal
    ) {
        if (durableTurnRuntime == null) {
            throw new dev.openhusky.core.durable.DurableException(
                    dev.openhusky.core.interaction.InteractionErrorCodes.NOT_FOUND, "Interaction not found");
        }
        return durableTurnRuntime.answer(principal, turnId, interactionId, requestId, answerNode);
    }

    /**
     * Implements RFC-014 §3.3.1 gap-free subscribe-before-replay streaming for {@code runId}.
     *
     * <p>If {@link EventStreamLog#hasCursor(String, long)} returns {@code false} (trimmed/expired/unknown)
     * and {@code threadId} is available (explicitly or via {@link EventStreamLog#threadIdForRun(String)}),
     * emits reconstructed {@link AgUiEvent.StateSnapshot} and {@link AgUiEvent.MessagesSnapshot}
     * (with {@code sequenceId == 0}) from {@link dev.openhusky.session.SessionStore} before switching
     * to live tailing or exiting cleanly when terminal.</p>
     */
    public void streamRun(
            String runId,
            String threadId,
            Principal principal,
            long afterSequenceId,
            AbortSignal signal,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        streamTailer.streamRun(runId, threadId, principal, afterSequenceId, signal, sink);
    }

    String verifyStreamAccess(String runId, String threadId, Principal principal) {
        return authorizeStream(runId, threadId, principal).sessionId();
    }

    EventStreamLog.StreamIdentity authorizeStream(String runId, String threadId, Principal principal) {
        TurnStore store = durableTurnRuntime == null ? runtime.turnStore() : durableTurnRuntime.turnStore();
        return authorizeStream(runId, threadId, principal, store, store == null ? Optional.empty() : store.getTurn(runId));
    }

    private EventStreamLog.StreamIdentity authorizeStream(String runId, String threadId, Principal principal,
                                                          TurnStore store, Optional<TurnRecord> turn) {
        Principal caller = principal != null ? principal : Principal.anonymous();
        SessionAccessPolicy policy = runtime.sessionAccessPolicy();
        if (turn.isPresent()) {
            // Durable authorization MUST rely strictly on JDBC Turn/Session/caller BEFORE touching EventStreamLog.
            TurnRecord record = turn.get();
            String sessionId = record.sessionId();
            String incarnation = record.executionIncarnation();
            if (threadId != null && !threadId.isBlank() && !threadId.equals(sessionId)) {
                throw new SessionAccessDeniedException(runId, policy);
            }
            if (policy != SessionAccessPolicy.UNRESTRICTED) {
                verifyControlAccess(sessionId, Principal.of(record.principalId(), record.tenantId()), caller);
                Optional<Principal> owner = store == null ? Optional.empty() : store.getSessionOwner(sessionId);
                Optional<SessionHeader> header = runtime.sessionStore().getHeader(sessionId);
                if ((owner.isPresent() && !policy.permits(owner.get(), caller))
                        || (header.isPresent() && !policy.permits(header.get(), caller))) {
                    throw new SessionAccessDeniedException(sessionId, policy);
                }
            }
            return new EventStreamLog.StreamIdentity(sessionId, incarnation);
        }
        var metadata = eventStreamLog.streamMetadata(runId);
        String bound = metadata.map(EventStreamLog.StreamMetadata::sessionId).filter(id -> !id.isBlank()).orElse(null);
        String incarnation = metadata.map(EventStreamLog.StreamMetadata::incarnation).orElse(null);
        if (bound == null) {
            // Even under UNRESTRICTED policy, never treat request-supplied threadId as confirmed Direct stream ownership.
            if (policy == SessionAccessPolicy.UNRESTRICTED) {
                return new EventStreamLog.StreamIdentity(null, incarnation);
            }
            if (metadata.isEmpty() && threadId == null) {
                throw new DurableException("RUN_NOT_FOUND", "Run stream not found: " + runId);
            }
            throw new SessionAccessDeniedException(runId, policy);
        }
        if (threadId != null && !threadId.isBlank() && !threadId.equals(bound)) {
            throw new SessionAccessDeniedException(runId, policy);
        }
        if (policy == SessionAccessPolicy.UNRESTRICTED) {
            return new EventStreamLog.StreamIdentity(bound, incarnation);
        }
        Optional<Principal> owner = store == null ? Optional.empty() : store.getSessionOwner(bound);
        Optional<SessionHeader> header = runtime.sessionStore().getHeader(bound);
        if ((owner.isEmpty() && header.isEmpty())
                || (owner.isPresent() && !policy.permits(owner.get(), caller))
                || (header.isPresent() && !policy.permits(header.get(), caller))) {
            throw new SessionAccessDeniedException(bound, policy);
        }
        return new EventStreamLog.StreamIdentity(bound, incarnation);
    }

    /**
     * Returns {@code true} if {@code threadId} contains any {@link SessionEntry.PendingApprovalEntry}
     * matching {@code approvalId} (regardless of status).
     */
    boolean hasSuspendedApprovalRecord(String threadId, String approvalId) {
        if (threadId == null || threadId.isBlank() || approvalId == null || approvalId.isBlank()) {
            return false;
        }
        Optional<String> indexedOwner = runtime.sessionStore().findSessionIdByApprovalId(approvalId);
        if (indexedOwner.isEmpty()) {
            return false;
        }
        if (threadId.equals(indexedOwner.get())) {
            return true;
        }
        // Rare forked-session fallback: approvalId exists on another session; inspect threadId's head/window.
        Optional<SessionHead> headOpt = runtime.sessionStore().loadHead(threadId);
        if (headOpt.isEmpty()) {
            return false;
        }
        if (headOpt.get().snapshot().activePendingApproval()
                .filter(pa -> approvalId.equals(pa.approvalId()))
                .isPresent()) {
            return true;
        }
        Optional<ActiveSessionWindow> windowOpt = runtime.sessionStore().loadActiveWindow(threadId);
        if (windowOpt.isEmpty()) {
            return false;
        }
        List<SessionEntry> entries = windowOpt.get().entries();
        for (int i = entries.size() - 1; i >= 0; i--) {
            SessionEntry entry = entries.get(i);
            if (entry instanceof SessionEntry.PendingApprovalEntry pa && approvalId.equals(pa.approvalId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * O(1) lookup of {@code threadId} owning a suspended {@code approvalId} when the caller
     * omitted {@code threadId} from {@code POST /approve}.
     */
    Optional<String> findThreadIdForApproval(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        return runtime.sessionStore().findSessionIdByApprovalId(approvalId);
    }

    private RunResult executeTrackedRun(
            String threadId,
            String runId,
            AgentSession session,
            AbortSignal effectiveSignal,
            Consumer<EventStreamLog.SequencedEvent> sink,
            String failureMessage,
            TrackedRunExecutor executor
    ) {
        var turnStore = durableTurnRuntime != null ? durableTurnRuntime.turnStore() : runtime.turnStore();
        if (turnStore != null && turnStore.getTurn(runId).isPresent()) {
            throw new SecurityException("Run ID already belongs to a durable turn");
        }
        eventStreamLog.registerRunThread(runId, threadId);
        AgUiEventMapper mapper = new AgUiEventMapper(threadId, runId);
        ActiveRunEntry runEntry = new ActiveRunEntry(runId, session);
        AtomicBoolean runStarted = new AtomicBoolean(false);
        Set<String> trackedInternalRunIds = ConcurrentHashMap.newKeySet();
        locallyTrackedRunIds.add(runId);

        try (AutoCloseable abortRegistration = effectiveSignal.onAbort(() -> {
            session.abort(effectiveSignal.reason());
            if (approvalBroker != null) {
                approvalBroker.cancelForSession(threadId, effectiveSignal.reason());
            }
        })) {
            return executor.execute(agentEvent -> dispatchMappedEvents(
                    threadId, runId, runEntry, runStarted, trackedInternalRunIds, mapper, agentEvent, sink));
        } catch (SessionBusyException ex) {
            throw new ConcurrentRunException(ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException(failureMessage, ex);
        } finally {
            activeRuns.remove(threadId, runEntry);
            locallyTrackedRunIds.remove(runId);
            locallyTrackedRunIds.removeAll(trackedInternalRunIds);
            if (runStarted.get()) {
                eventStreamLog.markTerminal(runId, threadId);
            }
        }
    }

    private IllegalStateException translateResumeIllegalState(
            String threadId,
            String approvalId,
            IllegalStateException ex
    ) {
        String msg = ex.getMessage() != null ? ex.getMessage() : "";
        if (msg.contains("already been claimed")) {
            return new ApprovalConflictException(msg, ex);
        }
        if (msg.contains("No active pending approval found")) {
            if (hasSuspendedApprovalRecord(threadId, approvalId)) {
                return new ApprovalConflictException(
                        "Approval '" + approvalId + "' has already been resolved or superseded", ex);
            }
            return new ApprovalNotFoundException(
                    "No pending approval '" + approvalId + "' found for thread '" + threadId + "'", ex);
        }
        if (msg.contains("Session not found")) {
            return new ApprovalNotFoundException(msg, ex);
        }
        return ex;
    }

    private void dispatchMappedEvents(
            String threadId,
            String runId,
            ActiveRunEntry runEntry,
            AtomicBoolean runStarted,
            Set<String> trackedInternalRunIds,
            AgUiEventMapper mapper,
            AgentEvent agentEvent,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        if (agentEvent instanceof AgentEvent.RunStarted rs) {
            if (rs.runId() != null && !rs.runId().isBlank()) {
                locallyTrackedRunIds.add(rs.runId());
                trackedInternalRunIds.add(rs.runId());
            }
            if (runStarted.compareAndSet(false, true)) {
                activeRuns.put(threadId, runEntry);
            }
        }
        List<AgUiEvent> events = mapper.map(agentEvent);
        for (AgUiEvent agUiEvent : events) {
            long seq = eventStreamLog.append(runId, threadId, agUiEvent);
            sink.accept(new EventStreamLog.SequencedEvent(seq, agUiEvent));
            if (emitInitialStateSnapshot && agUiEvent instanceof AgUiEvent.RunStarted) {
                Map<String, Map<String, Object>> projected = ((AgentEvent.RunStarted) agentEvent).initialState();
                if (!projected.isEmpty()) {
                    Map<String, Object> snapshot = new LinkedHashMap<>(projected);
                    AgUiEvent.StateSnapshot snapEvent = new AgUiEvent.StateSnapshot(
                            snapshot, agUiEvent.timestamp(), Map.of());
                    long snapSeq = eventStreamLog.append(runId, threadId, snapEvent);
                    sink.accept(new EventStreamLog.SequencedEvent(snapSeq, snapEvent));
                }
            }
        }
    }

    /**
     * Bridges background / scheduled IDLE wakeup runs (started outside HTTP {@code /run} or {@code /approve})
     * into {@link #eventStreamLog} so reconnecting clients polling thread status or tailing run streams
     * observe wakeup execution cleanly (RFC-019 §6.1).
     */
    private void onRuntimeEvent(EventContext context, AgentEvent event) {
        if (closed.get() || event == null) {
            return;
        }
        if (event instanceof AgentEvent.RunStarted rs) {
            String runId = rs.runId();
            if (runId == null || runId.isBlank() || locallyTrackedRunIds.contains(runId)) {
                return;
            }
            if (isOwnedByDurableStreamBridge(runId)) {
                return;
            }
            String threadId = (rs.sessionId() != null && !rs.sessionId().isBlank())
                    ? rs.sessionId()
                    : (context != null ? context.sessionId() : null);
            if (threadId == null || threadId.isBlank()) {
                return;
            }
            eventStreamLog.registerRunThread(runId, threadId);
            WakeupStreamState state = new WakeupStreamState(threadId, runId);
            if (wakeupStreams.putIfAbsent(runId, state) != null) {
                return;
            }
            state.lock.lock();
            try {
                if (state.terminal) {
                    return;
                }
                appendMappedWakeupEvents(state, rs);
            } finally {
                state.lock.unlock();
            }
            return;
        }

        String runId = extractRunId(event);
        if (runId == null || runId.isBlank() || isOwnedByDurableStreamBridge(runId)) {
            return;
        }
        WakeupStreamState state = wakeupStreams.get(runId);
        if (state == null) {
            return;
        }
        boolean isTerminal = (event instanceof AgentEvent.RunFinished || event instanceof AgentEvent.RunError);
        state.lock.lock();
        try {
            if (state.terminal) {
                return;
            }
            try {
                appendMappedWakeupEvents(state, event);
            } finally {
                if (isTerminal) {
                    state.terminal = true;
                    wakeupStreams.remove(runId, state);
                    eventStreamLog.markTerminal(runId, state.threadId);
                }
            }
        } finally {
            state.lock.unlock();
        }
    }

    private void appendMappedWakeupEvents(WakeupStreamState state, AgentEvent agentEvent) {
        List<AgUiEvent> events = state.mapper.map(agentEvent);
        for (AgUiEvent agUiEvent : events) {
            eventStreamLog.append(state.runId, state.threadId, agUiEvent);
            if (emitInitialStateSnapshot && agUiEvent instanceof AgUiEvent.RunStarted) {
                Map<String, Map<String, Object>> projected = ((AgentEvent.RunStarted) agentEvent).initialState();
                if (!projected.isEmpty()) {
                    Map<String, Object> snapshot = new LinkedHashMap<>(projected);
                    AgUiEvent.StateSnapshot snapEvent = new AgUiEvent.StateSnapshot(
                            snapshot, agUiEvent.timestamp(), Map.of());
                    eventStreamLog.append(state.runId, state.threadId, snapEvent);
                }
            }
        }
    }

    private boolean isOwnedByDurableStreamBridge(String runId) {
        if (durableStreamBridge != null && durableStreamBridge.ownsRunId(runId)) {
            return true;
        }
        return durableTurnRuntime != null && durableTurnRuntime.turnStore().getTurn(runId).isPresent();
    }

    private static String extractRunId(AgentEvent event) {
        if (event instanceof AgentEvent.RunStarted e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.TurnStarted e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.StepStarted e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.StepFinished e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.TextDelta e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.ThinkingDelta e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.ToolCallDelta e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.ToolCallStarted e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.ToolCallProgress e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.ToolCallFinished e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.ApprovalRequested e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.ApprovalResolved e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.StateDelta e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.SteeringApplied e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.ContextInjected e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.CompactionApplied e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.GuardrailTriggered e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.QuotaExceeded e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.TurnRecovered e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.TurnSuspendedUnknownEffect e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.ModelChanged e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.AgentHandoff e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.PermissionPolicyChanged e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.DoomLoopDetected e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.ModelRetryScheduled e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.TurnFinished e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.RunFinished e) {
            return e.runId();
        }
        if (event instanceof AgentEvent.RunError e) {
            return e.runId();
        }
        return null;
    }

    private AgentSession openSessionForResume(String threadId, String runId, Principal principal) {
        if (customSessionResolver) {
            AgUiRunInput synthetic = new AgUiRunInput(
                    threadId, runId, Map.of(), List.of(), List.of(), List.of(), Map.of());
            return Objects.requireNonNull(
                    sessionResolver.apply(synthetic, principal),
                    "sessionResolver returned null session");
        }
        return runtime.openSession(threadId, principal);
    }

    private boolean canExecuteTurn(String threadId, RunOptions runOptions) {
        if (runOptions != null && runOptions.llmClient() != null && runOptions.model() != null) {
            return true;
        }
        if (runtime.llmClient() != null && runtime.modelSpec() != null) {
            return true;
        }
        return runtime.modelBindingResolver() != null && runtime.sessionStore().getHeader(threadId).isPresent();
    }

    private Optional<TurnRecord> activeDurableTurn(String sessionId) {
        TurnStore store = durableTurnRuntime == null ? runtime.turnStore() : durableTurnRuntime.turnStore();
        return store == null ? Optional.empty() : store.findActiveTurn(sessionId);
    }

    private void verifyThreadAccess(String sessionId, Principal caller) {
        if (runtime.sessionAccessPolicy() == SessionAccessPolicy.UNRESTRICTED) {
            return;
        }
        ActiveRunEntry active = activeRuns.get(sessionId);
        if (active != null) {
            verifyControlAccess(sessionId, active.session().principal(), caller);
        }
        TurnStore store = durableTurnRuntime == null ? runtime.turnStore() : durableTurnRuntime.turnStore();
        if (store != null) {
            store.getSessionOwner(sessionId).ifPresent(owner -> verifyControlAccess(sessionId, owner, caller));
            store.findActiveTurn(sessionId).ifPresent(turn ->
                    verifyControlAccess(sessionId, Principal.of(turn.principalId(), turn.tenantId()), caller));
        }
        Optional<SessionHeader> header = runtime.sessionStore().getHeader(sessionId);
        if (header.isPresent() && !runtime.sessionAccessPolicy().permits(header.get(), caller)) {
            throw new SessionAccessDeniedException(sessionId, runtime.sessionAccessPolicy());
        }
    }

    private void verifyControlAccess(String sessionId, Principal owner, Principal caller) {
        if (!runtime.sessionAccessPolicy().permits(owner, caller)) {
            throw new SessionAccessDeniedException(sessionId, runtime.sessionAccessPolicy());
        }
    }

    public static final class Builder {
        private final AgentRuntime runtime;
        private boolean emitInitialStateSnapshot = true;
        private Function<AgUiRunInput, Principal> principalResolver;
        private BiFunction<AgUiRunInput, Principal, AgentSession> sessionResolver;
        private AgUiApprovalBroker approvalBroker;
        private EventStreamLog eventStreamLog;
        private DurableTurnRuntime durableTurnRuntime;
        private DurableAgUiStreamBridge durableStreamBridge;

        private Builder(AgentRuntime runtime) {
            this.runtime = Objects.requireNonNull(runtime, "runtime");
        }

        public Builder emitInitialStateSnapshot(boolean emitInitialStateSnapshot) {
            this.emitInitialStateSnapshot = emitInitialStateSnapshot;
            return this;
        }

        public Builder principalResolver(Function<AgUiRunInput, Principal> principalResolver) {
            this.principalResolver = principalResolver;
            return this;
        }

        public Builder sessionResolver(BiFunction<AgUiRunInput, Principal, AgentSession> sessionResolver) {
            this.sessionResolver = sessionResolver;
            return this;
        }

        public Builder approvalBroker(AgUiApprovalBroker approvalBroker) {
            this.approvalBroker = approvalBroker;
            return this;
        }

        public Builder eventStreamLog(EventStreamLog eventStreamLog) {
            this.eventStreamLog = eventStreamLog;
            return this;
        }

        /**
         * Opt-in durable turn runtime backing native logical single-stream {@code /turns}
         * endpoints and durable HITL approval routing (RFC-028 §7.2).
         */
        public Builder durableTurnRuntime(DurableTurnRuntime durableTurnRuntime) {
            this.durableTurnRuntime = durableTurnRuntime;
            return this;
        }

        /**
         * Optional pre-configured {@link DurableAgUiStreamBridge}; when omitted and
         * {@link #durableTurnRuntime(DurableTurnRuntime)} is set, a bridge is created and
         * attached automatically.
         */
        public Builder durableStreamBridge(DurableAgUiStreamBridge durableStreamBridge) {
            this.durableStreamBridge = durableStreamBridge;
            return this;
        }

        public AgUiRunner build() {
            return new AgUiRunner(this);
        }
    }
}
