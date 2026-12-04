package dev.openhusky.agui;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RuntimeShuttingDownException;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
public final class AgUiRunner {

    private static final Logger log = LoggerFactory.getLogger(AgUiRunner.class);
    private static final int REPLAY_BATCH_SIZE = 500;
    private static final Object STREAM_TERMINAL_SENTINEL = new Object();
    private static final Object STREAM_ABORT_SENTINEL = new Object();

    private record ActiveRunEntry(String runId, AgentSession session) {}

    private final AgentRuntime runtime;
    private final boolean emitInitialStateSnapshot;
    private final Function<AgUiRunInput, Principal> principalResolver;
    private final BiFunction<AgUiRunInput, Principal, AgentSession> sessionResolver;
    private final boolean customSessionResolver;
    private final AgUiApprovalBroker approvalBroker;
    private final EventStreamLog eventStreamLog;
    private final ConcurrentHashMap<String, ActiveRunEntry> activeRuns = new ConcurrentHashMap<>();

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

        AgUiEventMapper mapper = new AgUiEventMapper(threadId, runId);
        ActiveRunEntry runEntry = new ActiveRunEntry(runId, session);
        AtomicBoolean runStarted = new AtomicBoolean(false);

        try (AutoCloseable abortRegistration = effectiveSignal.onAbort(() -> {
            session.abort(effectiveSignal.reason());
            if (approvalBroker != null) {
                approvalBroker.cancelForSession(threadId, effectiveSignal.reason());
            }
        })) {
            return session.promptWithParentSignal(
                    userMessage,
                    effectiveRunOptions,
                    effectiveSignal,
                    inheritedAttributes,
                    agentEvent -> dispatchMappedEvents(
                            threadId, runId, session, runEntry, runStarted, mapper, agentEvent, sink));
        } catch (SessionBusyException ex) {
            throw new ConcurrentRunException(ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed during AG-UI run execution", ex);
        } finally {
            activeRuns.remove(threadId, runEntry);
            if (runStarted.get()) {
                eventStreamLog.markTerminal(runId);
            }
        }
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

        AgUiEventMapper mapper = new AgUiEventMapper(threadId, resumeRunId);
        ActiveRunEntry runEntry = new ActiveRunEntry(resumeRunId, session);
        AtomicBoolean runStarted = new AtomicBoolean(false);

        try (AutoCloseable abortRegistration = effectiveSignal.onAbort(() -> {
            session.abort(effectiveSignal.reason());
            if (approvalBroker != null) {
                approvalBroker.cancelForSession(threadId, effectiveSignal.reason());
            }
        })) {
            return session.resumeApproval(
                    approvalId,
                    decision,
                    effectiveRunOptions,
                    effectiveSignal,
                    agentEvent -> dispatchMappedEvents(
                            threadId, resumeRunId, session, runEntry, runStarted, mapper, agentEvent, sink));
        } catch (SessionBusyException ex) {
            throw new ConcurrentRunException(ex.getMessage(), ex);
        } catch (RuntimeShuttingDownException | SessionAccessDeniedException | ConcurrentRunException
                 | ApprovalConflictException | ApprovalNotFoundException ex) {
            throw ex;
        } catch (IllegalStateException ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : "";
            if (msg.contains("already been claimed")) {
                throw new ApprovalConflictException(msg, ex);
            }
            if (msg.contains("No active pending approval found")) {
                if (hasSuspendedApprovalRecord(threadId, approvalId)) {
                    throw new ApprovalConflictException(
                            "Approval '" + approvalId + "' has already been resolved or superseded", ex);
                }
                throw new ApprovalNotFoundException(
                        "No pending approval '" + approvalId + "' found for thread '" + threadId + "'", ex);
            }
            if (msg.contains("Session not found")) {
                throw new ApprovalNotFoundException(msg, ex);
            }
            throw ex;
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed during AG-UI approval resume", ex);
        } finally {
            activeRuns.remove(threadId, runEntry);
            if (runStarted.get()) {
                eventStreamLog.markTerminal(resumeRunId);
            }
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
        return steerInternal(threadId, instruction, null, false);
    }

    /**
     * Sends a mid-run steering instruction to an active {@code threadId} after verifying
     * {@code principal} is permitted by {@link AgentRuntime#sessionAccessPolicy()}.
     */
    public boolean steer(String threadId, String instruction, Principal principal) {
        return steerInternal(threadId, instruction, principal, true);
    }

    /**
     * Sends a mid-run steering instruction to an active {@code threadId} across pods,
     * verifying {@code principal} against {@link AgentRuntime#sessionAccessPolicy()}.
     */
    public boolean steer(String threadId, Principal principal, String text) {
        return steerInternal(threadId, text, principal, principal != null);
    }

    private boolean steerInternal(String threadId, String instruction, Principal principal, boolean enforceAccess) {
        if (threadId == null || threadId.isBlank() || instruction == null || instruction.isBlank()) {
            return false;
        }
        if (enforceAccess) {
            verifyThreadAccess(threadId, principal);
        }
        ActiveRunEntry local = activeRuns.get(threadId);
        if (local != null) {
            local.session().steer(instruction);
            return true;
        }
        if (runtime.leaseManager().isLeased(threadId)) {
            String actorId = principal != null ? principal.id() : null;
            runtime.controlPlane().publish(new RunControlPlane.Command.Steer(
                    UUID.randomUUID().toString(), threadId, instruction, actorId, Instant.now()));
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
        if (principal != null) {
            verifyThreadAccess(threadId, principal);
        }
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
                            // Another pod acquired the lease right after our probe closed; re-enqueue durably.
                            runtime.controlPlane().publish(claimedCmd);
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
        return abortInternal(threadId, null, null, reason, false);
    }

    /**
     * Cooperatively aborts an active {@code threadId} after verifying {@code principal}
     * is permitted by {@link AgentRuntime#sessionAccessPolicy()}.
     */
    public boolean abort(String threadId, String reason, Principal principal) {
        return abortInternal(threadId, null, principal, reason, true);
    }

    /**
     * Cooperatively aborts an active run on {@code threadId} (optionally scoped to {@code runId})
     * locally and/or across pods via {@link RunControlPlane}.
     */
    public boolean abort(String threadId, String runId, Principal principal, String reason) {
        return abortInternal(threadId, runId, principal, reason, principal != null);
    }

    private boolean abortInternal(
            String threadId,
            String runId,
            Principal principal,
            String reason,
            boolean enforceAccess
    ) {
        if (threadId == null || threadId.isBlank()) {
            return false;
        }
        if (enforceAccess) {
            verifyThreadAccess(threadId, principal);
        }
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
            // AgentLoop uses an internal runId, so pass null runId in the control-plane command
            // (single-writer lease guarantees at most one active run per sessionId).
            runtime.controlPlane().publish(new RunControlPlane.Command.Abort(
                    UUID.randomUUID().toString(), threadId, null, effectiveReason, actorId, Instant.now()));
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
     * Returns the current execution status of {@code threadId} without enforcing principal checks
     * (for single-tenant direct Java callers).
     */
    public ThreadStatus getThreadStatus(String threadId) {
        return getThreadStatus(threadId, null);
    }

    /**
     * Returns the current execution status of {@code threadId} ({@code IDLE}, {@code RUNNING}, or
     * {@code SUSPENDED_WAITING_APPROVAL}) using {@link AgentRuntime#leaseManager()} and
     * {@link SessionProjector#project(List)}.
     */
    public ThreadStatus getThreadStatus(String threadId, Principal principal) {
        if (threadId == null || threadId.isBlank()) {
            throw new IllegalArgumentException("threadId must not be blank");
        }
        if (principal != null) {
            verifyThreadAccess(threadId, principal);
        }

        ActiveRunEntry local = activeRuns.get(threadId);
        if (local != null || runtime.leaseManager().isLeased(threadId)) {
            String activeRunId = local != null
                    ? local.runId()
                    : eventStreamLog.activeRunIdForThread(threadId).orElse(null);
            return new ThreadStatus(threadId, ThreadStatus.State.RUNNING, activeRunId, null);
        }

        Optional<SessionHeader> header = runtime.sessionStore().getHeader(threadId);
        if (header.isPresent()) {
            List<SessionEntry> branch = runtime.sessionStore().getActiveBranch(threadId);
            SessionProjection projection = SessionProjector.project(branch);
            Optional<SessionEntry.PendingApprovalEntry> pendingOpt = projection.activePendingApproval();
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
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }
        Objects.requireNonNull(sink, "sink");
        long effectiveAfterSeq = Math.max(0L, afterSequenceId);
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;

        String effectiveThreadId = verifyStreamAccess(runId, threadId, principal);

        BlockingQueue<Object> liveQueue = new LinkedBlockingQueue<>();

        try (AutoCloseable eventSub = eventStreamLog.subscribe(runId, liveQueue::offer);
             AutoCloseable termSub = eventStreamLog.onTerminal(runId, () -> liveQueue.offer(STREAM_TERMINAL_SENTINEL));
             AutoCloseable abortReg = effectiveSignal.onAbort(() -> liveQueue.offer(STREAM_ABORT_SENTINEL))) {

            boolean cursorValid = eventStreamLog.hasCursor(runId, effectiveAfterSeq);
            long highWaterSeq = effectiveAfterSeq;

            if (!cursorValid) {
                emitReconstructedSnapshots(effectiveThreadId, sink);
                boolean hasLiveRun = !eventStreamLog.isTerminal(runId)
                        && (!eventStreamLog.readAfter(runId, 0L, 1).isEmpty()
                        || (effectiveThreadId != null && isRunning(effectiveThreadId)));
                if (!hasLiveRun) {
                    return;
                }
                highWaterSeq = 0L;
            } else {
                boolean sawTerminalEvent = false;
                while (true) {
                    effectiveSignal.throwIfAborted();
                    List<EventStreamLog.SequencedEvent> batch =
                            eventStreamLog.readAfter(runId, highWaterSeq, REPLAY_BATCH_SIZE);
                    if (batch.isEmpty()) {
                        break;
                    }
                    for (EventStreamLog.SequencedEvent se : batch) {
                        effectiveSignal.throwIfAborted();
                        if (se.sequenceId() > highWaterSeq) {
                            sink.accept(se);
                            highWaterSeq = se.sequenceId();
                            if (se.event() instanceof AgUiEvent.RunFinished) {
                                sawTerminalEvent = true;
                            }
                        }
                    }
                    if (batch.size() < REPLAY_BATCH_SIZE) {
                        break;
                    }
                }
                if (sawTerminalEvent) {
                    return;
                }
                if (eventStreamLog.isTerminal(runId)) {
                    drainLiveQueue(liveQueue, highWaterSeq, sink);
                    return;
                }
            }

            // Drain buffered live events deduplicating <= highWaterSeq, then tail live until terminal or abort.
            while (!effectiveSignal.isAborted()) {
                Object item;
                try {
                    item = liveQueue.poll(100L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (item == null) {
                    if (eventStreamLog.isTerminal(runId)) {
                        drainLiveQueue(liveQueue, highWaterSeq, sink);
                        return;
                    }
                    continue;
                }
                if (item == STREAM_ABORT_SENTINEL) {
                    return;
                }
                if (item == STREAM_TERMINAL_SENTINEL) {
                    drainLiveQueue(liveQueue, highWaterSeq, sink);
                    return;
                }
                if (item instanceof EventStreamLog.SequencedEvent se) {
                    if (se.sequenceId() <= highWaterSeq) {
                        continue;
                    }
                    sink.accept(se);
                    highWaterSeq = se.sequenceId();
                    if (se.event() instanceof AgUiEvent.RunFinished) {
                        return;
                    }
                }
            }
        } catch (AbortSignal.AbortedException ignored) {
            // Normal tailer cancellation / client disconnect.
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed while streaming AG-UI run '" + runId + "'", ex);
        }
    }

    /**
     * Resolves {@code threadId} for {@code runId} and enforces {@link AgentRuntime#sessionAccessPolicy()}
     * when {@code principal} is non-null. Package-private helper for HTTP handlers.
     */
    String verifyStreamAccess(String runId, String threadId, Principal principal) {
        String effectiveThreadId = (threadId != null && !threadId.isBlank())
                ? threadId
                : eventStreamLog.threadIdForRun(runId).orElse(null);
        if (principal != null && effectiveThreadId != null) {
            verifyThreadAccess(effectiveThreadId, principal);
        }
        return effectiveThreadId;
    }

    /**
     * Returns {@code true} if {@code threadId}'s active branch contains any {@link SessionEntry.PendingApprovalEntry}
     * matching {@code approvalId} (regardless of status).
     */
    boolean hasSuspendedApprovalRecord(String threadId, String approvalId) {
        if (threadId == null || threadId.isBlank() || approvalId == null || approvalId.isBlank()) {
            return false;
        }
        if (runtime.sessionStore().getHeader(threadId).isEmpty()) {
            return false;
        }
        List<SessionEntry> branch = runtime.sessionStore().getActiveBranch(threadId);
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.PendingApprovalEntry pa && approvalId.equals(pa.approvalId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Best-effort lookup of {@code threadId} owning a suspended {@code approvalId} when the caller
     * omitted {@code threadId} from {@code POST /approve}.
     */
    Optional<String> findThreadIdForApproval(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        List<SessionSummary> sessions = runtime.sessionStore().list(SessionQuery.builder().limit(500).build());
        for (SessionSummary summary : sessions) {
            if (hasSuspendedApprovalRecord(summary.id(), approvalId)) {
                return Optional.of(summary.id());
            }
        }
        return Optional.empty();
    }

    private void dispatchMappedEvents(
            String threadId,
            String runId,
            AgentSession session,
            ActiveRunEntry runEntry,
            AtomicBoolean runStarted,
            AgUiEventMapper mapper,
            AgentEvent agentEvent,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        if (agentEvent instanceof AgentEvent.RunStarted && runStarted.compareAndSet(false, true)) {
            activeRuns.put(threadId, runEntry);
            eventStreamLog.registerRunThread(runId, threadId);
        }
        List<AgUiEvent> events = mapper.map(agentEvent);
        for (AgUiEvent agUiEvent : events) {
            long seq = eventStreamLog.append(runId, agUiEvent);
            sink.accept(new EventStreamLog.SequencedEvent(seq, agUiEvent));
            if (emitInitialStateSnapshot && agUiEvent instanceof AgUiEvent.RunStarted) {
                Map<String, Map<String, Object>> projected = session.projectedState();
                if (projected != null && !projected.isEmpty()) {
                    Map<String, Object> snapshot = new LinkedHashMap<>(projected);
                    AgUiEvent.StateSnapshot snapEvent = new AgUiEvent.StateSnapshot(
                            snapshot, agUiEvent.timestamp(), Map.of());
                    long snapSeq = eventStreamLog.append(runId, snapEvent);
                    sink.accept(new EventStreamLog.SequencedEvent(snapSeq, snapEvent));
                }
            }
        }
    }

    private void emitReconstructedSnapshots(
            String threadId,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        if (threadId == null || threadId.isBlank()) {
            return;
        }
        if (runtime.sessionStore().getHeader(threadId).isEmpty()) {
            return;
        }
        List<SessionEntry> branch = runtime.sessionStore().getActiveBranch(threadId);
        SessionProjection projection = SessionProjector.project(branch);
        Map<String, Object> stateMap = new LinkedHashMap<>(projection.state());
        sink.accept(new EventStreamLog.SequencedEvent(
                0L, new AgUiEvent.StateSnapshot(stateMap, System.currentTimeMillis(), Map.of())));
        sink.accept(new EventStreamLog.SequencedEvent(
                0L, AgUiSessionProjector.toMessagesSnapshot(branch)));
    }

    private static long drainLiveQueue(
            BlockingQueue<Object> liveQueue,
            long highWaterSeq,
            Consumer<EventStreamLog.SequencedEvent> sink
    ) {
        long current = highWaterSeq;
        Object tail;
        while ((tail = liveQueue.poll()) != null) {
            if (tail instanceof EventStreamLog.SequencedEvent se && se.sequenceId() > current) {
                sink.accept(se);
                current = se.sequenceId();
            }
        }
        return current;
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

    private void verifyThreadAccess(String sessionId, Principal caller) {
        ActiveRunEntry active = activeRuns.get(sessionId);
        if (active != null) {
            verifyControlAccess(sessionId, active.session().principal(), caller);
            return;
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

        public AgUiRunner build() {
            return new AgUiRunner(this);
        }
    }
}
