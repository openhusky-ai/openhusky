package dev.openhusky.a2a.server;

import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.model.A2aArtifact;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.a2a.model.AgentCapabilities;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.model.AgentProvider;
import dev.openhusky.a2a.model.AgentSkill;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.PendingInteraction;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interaction.InteractionCodec;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionPlan;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.ToolArgumentPolicy;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.PendingApprovalInfo;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.RuntimeShuttingDownException;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionCorruptionException;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Container-agnostic A2A execution bridge mapping {@code message/send}, {@code message/stream},
 * {@code tasks/get}, and {@code tasks/cancel} onto {@link AgentRuntime} and {@link AgentSession}.
 *
 * <p>Supports multi-turn {@code contextId} ↔ {@code sessionId} continuity, RFC-014
 * {@link dev.openhusky.core.runtime.ApprovalMode#SUSPEND} ↔ A2A {@code input-required} HITL
 * pause/resume, fail-closed {@link dev.openhusky.core.runtime.SessionAccessPolicy} checks,
 * and multi-pod cooperative cancellation via {@link RunControlPlane.Command.Abort}.</p>
 */
public final class A2aTaskRunner {

    private static final Logger log = LoggerFactory.getLogger(A2aTaskRunner.class);

    private record ActiveTaskRun(
            String taskId,
            String contextId,
            AgentSession session,
            AbortSignal.Controller abortController
    ) {}

    private record ResolvedTaskContext(
            String taskId,
            String contextId,
            Principal principal,
            A2aMessage normalizedIncoming,
            boolean resumingExistingTask,
            A2aApprovalParser.ResolvedApproval resolvedApproval
    ) {}

    private static final String DURABLE_SOURCE = "A2A";
    private static final java.util.Set<String> FORBIDDEN_CLIENT_METADATA_KEYS = java.util.Set.of(
            "durableIncarnation", "durable_incarnation", "durableTurnId", "source",
            "owner", "principalId", "tenantId");

    private final AgentRuntime runtime;
    private final AgentCard agentCard;
    private final A2aTaskStore taskStore;
    private final DurableTurnRuntime durableTurnRuntime;
    private final Function<A2aSendParams, Principal> principalResolver;
    private final ConcurrentHashMap<String, ActiveTaskRun> activeTasks = new ConcurrentHashMap<>();

    private A2aTaskRunner(Builder builder) {
        this.runtime = Objects.requireNonNull(builder.runtime, "runtime");
        this.taskStore = builder.taskStore != null ? builder.taskStore : new InMemoryA2aTaskStore();
        this.durableTurnRuntime = builder.durableTurnRuntime;
        if (this.durableTurnRuntime != null) {
            if (!this.taskStore.supportsDurableBinding()) {
                throw new IllegalStateException(
                        "A2A durable mode requires an A2aTaskStore with supportsDurableBinding() == true");
            }
            if (!runtime.interactionConfig().enabled() || !this.durableTurnRuntime.turnStore().supportsInteractions()) {
                throw new IllegalStateException(
                        "A2A durable mode requires a TurnStore supporting RFC-033 interactions");
            }
        }
        this.principalResolver = builder.principalResolver != null
                ? builder.principalResolver
                : ignored -> Principal.anonymous();
        this.agentCard = builder.agentCard != null
                ? builder.agentCard
                : A2aMessageMapper.buildDefaultAgentCard(
                        builder.name,
                        builder.description,
                        builder.version,
                        builder.url,
                        builder.streaming,
                        builder.capabilities,
                        builder.provider,
                        builder.skills,
                        runtime
                );
    }

    public static Builder builder(AgentRuntime runtime) {
        return new Builder(runtime);
    }

    public AgentRuntime runtime() {
        return runtime;
    }

    public AgentCard agentCard() {
        return agentCard;
    }

    public A2aTaskStore taskStore() {
        return taskStore;
    }

    public A2aTask sendMessage(A2aSendParams params) {
        return sendMessage(params, null, RunOptions.empty(), AbortSignal.none());
    }

    public A2aTask sendMessage(A2aSendParams params, Principal principal) {
        return sendMessage(params, principal, RunOptions.empty(), AbortSignal.none());
    }

    public A2aTask sendMessage(
            A2aSendParams params,
            Principal principal,
            RunOptions runOptions,
            AbortSignal signal
    ) {
        return executeTask(params, principal, runOptions, signal, null);
    }

    public A2aTask streamMessage(
            A2aSendParams params,
            Principal principal,
            RunOptions runOptions,
            AbortSignal signal,
            Consumer<A2aStreamEvent> listener
    ) {
        Objects.requireNonNull(listener, "listener");
        A2aRpcProtocol.requireStreamingEnabled(agentCard);
        return executeTask(params, principal, runOptions, signal, listener);
    }

    /**
     * Retrieves an existing task by {@code taskId}, enforcing {@link AgentRuntime#sessionAccessPolicy()}.
     */
    public A2aTask getTask(String taskId, Integer historyLength, Principal principal) {
        if (taskId == null || taskId.isBlank()) {
            throw A2aException.invalidParams("Field 'id' is required");
        }
        if (durableTurnRuntime != null) {
            return getDurableTask(taskId, historyLength, principal);
        }
        if (taskStore.getDurableIncarnation(taskId).isPresent()) {
            throw A2aException.taskNotFound(taskId);
        }
        A2aTask task = taskStore.get(taskId)
                .orElseThrow(() -> A2aException.taskNotFound(taskId));
        Principal effectivePrincipal = principal != null ? principal : Principal.anonymous();
        verifyTaskAccess(task, effectivePrincipal);
        return task.withHistoryLength(historyLength);
    }

    /**
     * Cooperatively cancels an active or suspended task, enforcing {@link AgentRuntime#sessionAccessPolicy()},
     * aborting both the local {@link AbortSignal} and publishing {@link RunControlPlane.Command.Abort}
     * for multi-pod safety.
     */
    public A2aTask cancelTask(String taskId, Principal principal, String reason) {
        if (taskId == null || taskId.isBlank()) {
            throw A2aException.invalidParams("Field 'id' is required");
        }
        if (durableTurnRuntime != null) {
            return cancelDurableTask(taskId, principal, reason);
        }
        if (taskStore.getDurableIncarnation(taskId).isPresent()) {
            throw A2aException.taskNotFound(taskId);
        }
        A2aTask task = taskStore.get(taskId)
                .orElseThrow(() -> A2aException.taskNotFound(taskId));
        Principal effectivePrincipal = principal != null ? principal : Principal.anonymous();
        verifyTaskAccess(task, effectivePrincipal);

        if (task.status().state().isTerminal()) {
            throw A2aException.taskNotCancelable(taskId, task.status().state());
        }

        String effectiveReason = (reason != null && !reason.isBlank()) ? reason : "Task canceled by client";

        ActiveTaskRun active = activeTasks.get(taskId);
        if (active != null) {
            active.abortController().abort(effectiveReason);
            active.session().abort(effectiveReason);
        }

        // Publish durable control-plane Abort for multi-pod safety whenever a session lease is active.
        if (runtime.leaseManager().isLeased(task.contextId()) || active != null) {
            runtime.controlPlane().publish(new RunControlPlane.Command.Abort(
                    UUID.randomUUID().toString(),
                    task.contextId(),
                    null,
                    effectiveReason,
                    effectivePrincipal.id(),
                    Instant.now()
            ));
        }

        A2aTaskStatus canceledStatus = A2aTaskStatus.of(
                A2aTaskState.CANCELED,
                A2aMessage.agentText(effectiveReason, task.contextId(), taskId)
        );
        A2aTask canceledTask = taskStore.updateStatus(taskId, canceledStatus).orElse(
                new A2aTask(task.id(), task.contextId(), canceledStatus, task.artifacts(), task.history(), task.metadata())
        );

        Object pendingApprovalIdObj = canceledTask.metadata().get("pendingApprovalId");
        if (pendingApprovalIdObj == null) {
            pendingApprovalIdObj = task.metadata().get("pendingApprovalId");
        }
        if (pendingApprovalIdObj instanceof String pendingApprovalId && !pendingApprovalId.isBlank()) {
            try {
                AgentSession session = runtime.openSession(task.contextId(), effectivePrincipal);
                session.cancelPendingApproval(pendingApprovalId, effectiveReason);
            } catch (SessionBusyException busy) {
                log.debug("Session '{}' busy during cancelTask('{}') approval cleanup; active run abort/guard will resolve it: {}",
                        task.contextId(), taskId, busy.getMessage());
            } catch (RuntimeException ex) {
                log.warn("Failed to cancel pending approval '{}' for canceled task '{}': {}",
                        pendingApprovalId, taskId, ex.getMessage(), ex);
            }
        }
        return canceledTask;
    }

    private A2aTask executeTask(
            A2aSendParams params,
            Principal authenticatedPrincipal,
            RunOptions runOptions,
            AbortSignal callerSignal,
            Consumer<A2aStreamEvent> listener
    ) {
        if (params == null || params.message() == null) {
            throw A2aException.invalidParams("Field 'message' is required");
        }
        if (durableTurnRuntime != null) {
            return executeDurableTask(params, authenticatedPrincipal, listener);
        }
        RunOptions effectiveRunOptions = runOptions != null ? runOptions : RunOptions.empty();
        AbortSignal effectiveCallerSignal = callerSignal != null ? callerSignal : AbortSignal.none();

        ResolvedTaskContext taskContext = resolveAndAuthorizeTask(params, authenticatedPrincipal);
        persistInitialTaskRecord(taskContext, params.metadata());

        // Open session (re-verifies SessionAccessPolicy)
        AgentSession session = runtime.openSession(taskContext.contextId(), taskContext.principal());
        Integer historyLength = params.configuration() != null ? params.configuration().historyLength() : null;
        A2aTask finalTask = executeSessionForTask(
                taskContext, session, effectiveRunOptions, effectiveCallerSignal, listener);
        return finalTask.withHistoryLength(historyLength);
    }

    private ResolvedTaskContext resolveAndAuthorizeTask(
            A2aSendParams params,
            Principal authenticatedPrincipal
    ) {
        A2aMessage rawMessage = params.message();
        Principal effectivePrincipal = resolveEffectivePrincipal(params, authenticatedPrincipal);

        // 1. Resolve existing task & contextId
        A2aTask existingTask = null;
        if (rawMessage.taskId() != null && !rawMessage.taskId().isBlank()) {
            existingTask = taskStore.get(rawMessage.taskId())
                    .orElseThrow(() -> A2aException.taskNotFound(rawMessage.taskId()));
            verifyTaskAccess(existingTask, effectivePrincipal);
            if (existingTask.status().state().isTerminal()) {
                throw A2aException.invalidParams(
                        "Task '" + existingTask.id() + "' is already in terminal state '"
                                + existingTask.status().state().wireValue() + "'");
            }
        }

        String contextId = resolveAndValidateContextId(rawMessage, existingTask);

        // Enforce SessionAccessPolicy against any pre-existing session in SessionStore and inspect pending approval in O(1)
        Optional<SessionHead> existingHead = runtime.sessionStore().loadHead(contextId);
        if (existingHead.isPresent()
                && !runtime.sessionAccessPolicy().permits(existingHead.get().header(), effectivePrincipal)) {
            throw new SessionAccessDeniedException(contextId, runtime.sessionAccessPolicy());
        }

        if (existingTask == null) {
            Optional<A2aTask> latestForContext = taskStore.findLatestByContextId(contextId);
            if (latestForContext.isPresent()
                    && latestForContext.get().status().state() == A2aTaskState.INPUT_REQUIRED) {
                verifyTaskAccess(latestForContext.get(), effectivePrincipal);
                existingTask = latestForContext.get();
            }
        }

        // 2. Detect HITL ApprovalMode.SUSPEND resume
        Optional<SessionEntry.PendingApprovalEntry> activePending = existingHead
                .flatMap(head -> head.snapshot().activePendingApproval());
        A2aApprovalParser.ResolvedApproval resolvedApproval =
                A2aApprovalParser.extractApprovalDecision(rawMessage, activePending.orElse(null), existingTask);

        final String taskId;
        final boolean resumingExistingTask;
        if (resolvedApproval != null) {
            if (existingTask == null || existingTask.status().state() != A2aTaskState.INPUT_REQUIRED) {
                throw A2aException.invalidParams(
                        "Approval '" + resolvedApproval.approvalId()
                                + "' cannot be resumed without an active task in state 'input-required'");
            }
            Object boundApprovalIdObj = existingTask.metadata().get("pendingApprovalId");
            if (boundApprovalIdObj instanceof String boundApprovalId
                    && !boundApprovalId.isBlank()
                    && !boundApprovalId.equals(resolvedApproval.approvalId())) {
                throw A2aException.invalidParams(
                        "Approval id '" + resolvedApproval.approvalId()
                                + "' does not match task '" + existingTask.id()
                                + "' pendingApprovalId '" + boundApprovalId + "'");
            }
            taskId = existingTask.id();
            resumingExistingTask = true;
        } else if (rawMessage.taskId() != null && !rawMessage.taskId().isBlank()) {
            taskId = existingTask.id();
            resumingExistingTask = true;
        } else {
            taskId = UUID.randomUUID().toString();
            resumingExistingTask = false;
        }

        A2aMessage normalizedIncoming = rawMessage.withContextAndTask(contextId, taskId);
        return new ResolvedTaskContext(
                taskId, contextId, effectivePrincipal, normalizedIncoming, resumingExistingTask, resolvedApproval);
    }

    private Principal resolveEffectivePrincipal(A2aSendParams params, Principal authenticatedPrincipal) {
        Principal effectivePrincipal = authenticatedPrincipal != null
                ? authenticatedPrincipal
                : principalResolver.apply(params);
        return effectivePrincipal != null ? effectivePrincipal : Principal.anonymous();
    }

    private static String resolveAndValidateContextId(A2aMessage rawMessage, A2aTask existingTask) {
        String contextId = firstNonBlank(
                rawMessage.contextId(),
                existingTask != null ? existingTask.contextId() : null,
                UUID.randomUUID().toString()
        );
        try {
            SessionHeader.requireSafeSessionId(contextId);
        } catch (SessionCorruptionException ex) {
            throw A2aException.invalidParams("Invalid contextId: " + ex.getMessage());
        }
        if (existingTask != null && !existingTask.contextId().equals(contextId)) {
            throw A2aException.invalidParams(
                    "Message contextId '" + contextId + "' does not match task '" + existingTask.id() + "' contextId");
        }
        return contextId;
    }

    private void persistInitialTaskRecord(ResolvedTaskContext taskContext, Map<String, Object> metadata) {
        if (taskContext.resumingExistingTask()) {
            taskStore.appendHistory(taskContext.taskId(), taskContext.normalizedIncoming());
        } else {
            A2aTask submitted = new A2aTask(
                    taskContext.taskId(),
                    taskContext.contextId(),
                    A2aTaskStatus.of(A2aTaskState.SUBMITTED),
                    List.of(),
                    List.of(taskContext.normalizedIncoming()),
                    metadata
            );
            taskStore.save(submitted, taskContext.principal());
        }
    }

    private A2aTask executeSessionForTask(
            ResolvedTaskContext taskContext,
            AgentSession session,
            RunOptions effectiveRunOptions,
            AbortSignal effectiveCallerSignal,
            Consumer<A2aStreamEvent> listener
    ) {
        String taskId = taskContext.taskId();
        String contextId = taskContext.contextId();
        // Link caller signal into a per-task AbortSignal.Controller so cancelTask() and caller abort both work
        String streamArtifactId = "artifact-" + taskId;
        StringBuilder streamedText = new StringBuilder();
        AtomicBoolean executionStarted = new AtomicBoolean(false);
        boolean isApprovalResume = taskContext.resumingExistingTask() && taskContext.resolvedApproval() != null;
        AtomicBoolean workingTransitioned = new AtomicBoolean(!isApprovalResume);
        AtomicReference<A2aTask> racedTerminalTask = new AtomicReference<>();

        try (AbortSignal.Controller taskAbort = AbortSignal.createLinked(effectiveCallerSignal)) {
            ActiveTaskRun activeRun = new ActiveTaskRun(taskId, contextId, session, taskAbort);
            activeTasks.put(taskId, activeRun);

            try (AutoCloseable abortReg = taskAbort.signal().onAbort(() -> session.abort(taskAbort.signal().reason()))) {
                if (!isApprovalResume) {
                    A2aTask terminalTask = transitionToWorking(taskContext, session, listener, false);
                    if (terminalTask != null) {
                        return terminalTask;
                    }
                }
                RunResult runResult = invokeSession(
                        taskContext, session, effectiveRunOptions, taskAbort,
                        streamArtifactId, streamedText, executionStarted,
                        workingTransitioned, racedTerminalTask, listener);
                A2aTask racedTerminal = racedTerminalTask.get();
                if (racedTerminal != null) {
                    return finalizeRacedTerminal(taskContext, session, racedTerminal, listener);
                }
                return finalizeFromRunResult(
                        taskContext, session, streamArtifactId, streamedText, runResult, listener);
            } catch (AbortSignal.AbortedException aborted) {
                A2aTask racedTerminal = racedTerminalTask.get();
                if (racedTerminal != null) {
                    return finalizeRacedTerminal(taskContext, session, racedTerminal, listener);
                }
                return markTerminalStatus(taskContext, session, A2aTaskState.CANCELED, aborted.getMessage(), listener);
            } catch (SessionAccessDeniedException | A2aException ex) {
                throw ex;
            } catch (QuotaExceededException | SessionBusyException | RuntimeShuttingDownException retryableEx) {
                A2aTask racedTerminal = racedTerminalTask.get();
                if (racedTerminal != null) {
                    return finalizeRacedTerminal(taskContext, session, racedTerminal, listener);
                }
                return handleRetryableFailure(
                        taskContext, session, executionStarted.get(), retryableEx.getMessage(), listener);
            } catch (Exception ex) {
                A2aTask racedTerminal = racedTerminalTask.get();
                if (racedTerminal != null) {
                    return finalizeRacedTerminal(taskContext, session, racedTerminal, listener);
                }
                log.debug("A2A task '{}' execution failed: {}", taskId, ex.getMessage(), ex);
                String msg = (ex.getMessage() != null && !ex.getMessage().isBlank())
                        ? ex.getMessage()
                        : ex.getClass().getSimpleName();
                return markTerminalStatus(taskContext, session, A2aTaskState.FAILED, msg, listener);
            } finally {
                activeTasks.remove(taskId, activeRun);
            }
        }
    }

    private A2aTask transitionToWorking(
            ResolvedTaskContext taskContext,
            AgentSession session,
            Consumer<A2aStreamEvent> listener,
            boolean deferTerminalNotification
    ) {
        String taskId = taskContext.taskId();
        String contextId = taskContext.contextId();
        A2aApprovalParser.ResolvedApproval resolvedApproval = taskContext.resolvedApproval();
        A2aTaskStatus workingStatus = A2aTaskStatus.of(
                A2aTaskState.WORKING,
                resolvedApproval != null
                        ? A2aMessage.agentText("Resuming approval " + resolvedApproval.approvalId(), contextId, taskId)
                        : null
        );
        Optional<A2aTask> updatedOpt = taskStore.updateStatus(taskId, workingStatus);
        if (updatedOpt.isPresent() && updatedOpt.get().status().state().isTerminal()) {
            A2aTask terminal = updatedOpt.get();
            if (!deferTerminalNotification) {
                ensureCanceledApprovalCleanedUp(taskContext, session, terminal);
                emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                        taskId, contextId, terminal.status(), true, Map.of()));
            }
            return terminal;
        }
        emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                taskId, contextId, workingStatus, false, Map.of()));
        return null;
    }

    private A2aTask finalizeRacedTerminal(
            ResolvedTaskContext taskContext,
            AgentSession session,
            A2aTask racedTerminal,
            Consumer<A2aStreamEvent> listener
    ) {
        ensureCanceledApprovalCleanedUp(taskContext, session, racedTerminal);
        emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                taskContext.taskId(), taskContext.contextId(), racedTerminal.status(), true, Map.of()));
        return racedTerminal;
    }

    private RunResult invokeSession(
            ResolvedTaskContext taskContext,
            AgentSession session,
            RunOptions effectiveRunOptions,
            AbortSignal.Controller taskAbort,
            String streamArtifactId,
            StringBuilder streamedText,
            AtomicBoolean executionStarted,
            AtomicBoolean workingTransitioned,
            AtomicReference<A2aTask> racedTerminalTask,
            Consumer<A2aStreamEvent> listener
    ) {
        String taskId = taskContext.taskId();
        String contextId = taskContext.contextId();
        Consumer<AgentEvent> eventHandler = event -> {
            if (event instanceof AgentEvent.RunStarted) {
                executionStarted.set(true);
                if (workingTransitioned.compareAndSet(false, true)) {
                    A2aTask terminalTask = transitionToWorking(taskContext, session, listener, true);
                    if (terminalTask != null) {
                        racedTerminalTask.compareAndSet(null, terminalTask);
                        taskAbort.abort("Task canceled");
                        return;
                    }
                }
            } else if (event instanceof AgentEvent.StepStarted
                    || event instanceof AgentEvent.ApprovalResolved
                    || event instanceof AgentEvent.ToolCallStarted) {
                executionStarted.set(true);
            }
            if (racedTerminalTask.get() != null) {
                return;
            }
            A2aStreamEvent mapped = A2aMessageMapper.mapAgentEvent(
                    taskId, contextId, streamArtifactId, streamedText, event);
            if (mapped != null) {
                emit(listener, mapped);
            }
        };

        A2aApprovalParser.ResolvedApproval resolvedApproval = taskContext.resolvedApproval();
        if (resolvedApproval != null) {
            return session.resumeApproval(
                    resolvedApproval.approvalId(),
                    resolvedApproval.decision(),
                    effectiveRunOptions,
                    taskAbort.signal(),
                    eventHandler
            );
        }
        Message.UserMessage userMessage = A2aMessageMapper.toUserMessage(taskContext.normalizedIncoming());
        Map<String, Object> inheritedAttributes = new LinkedHashMap<>();
        inheritedAttributes.put("a2a.taskId", taskId);
        inheritedAttributes.put("a2a.contextId", contextId);
        return session.promptWithParentSignal(
                userMessage,
                effectiveRunOptions,
                taskAbort.signal(),
                inheritedAttributes,
                eventHandler
        );
    }

    private A2aTask finalizeFromRunResult(
            ResolvedTaskContext taskContext,
            AgentSession session,
            String streamArtifactId,
            StringBuilder streamedText,
            RunResult result,
            Consumer<A2aStreamEvent> listener
    ) {
        String taskId = taskContext.taskId();
        String contextId = taskContext.contextId();
        // Respect prior cancelTask() transition if it raced ahead of completion
        Optional<A2aTask> currentOpt = taskStore.get(taskId);
        if (currentOpt.isPresent() && currentOpt.get().status().state() == A2aTaskState.CANCELED) {
            A2aTask canceled = currentOpt.get();
            if (result.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
                result.pendingApproval().ifPresent(info ->
                        cancelSuspendedApprovalQuietly(session, taskId, info.approvalId(), "Task canceled"));
            }
            ensureCanceledApprovalCleanedUp(taskContext, session, canceled);
            emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                    taskId, contextId, canceled.status(), true, Map.of()));
            return canceled;
        }

        RunTerminationReason reason = result.terminationReason();
        if (reason == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
            PendingApprovalInfo info = result.pendingApproval()
                    .orElseThrow(() -> new IllegalStateException(
                            "Run suspended waiting for approval without PendingApprovalInfo"));
            A2aMessage statusMsg = A2aMessageMapper.buildPendingApprovalMessage(info, contextId, taskId);
            A2aTaskStatus inputRequired = A2aTaskStatus.of(A2aTaskState.INPUT_REQUIRED, statusMsg);
            taskStore.mergeMetadata(taskId, Map.of("pendingApprovalId", info.approvalId()));
            A2aTask updated = taskStore.updateStatus(taskId, inputRequired).orElseThrow();
            if (updated.status().state() == A2aTaskState.CANCELED) {
                cancelSuspendedApprovalQuietly(session, taskId, info.approvalId(), "Task canceled");
                ensureCanceledApprovalCleanedUp(taskContext, session, updated);
                emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                        taskId, contextId, updated.status(), true, Map.of()));
                return updated;
            }
            emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                    taskId, contextId, inputRequired, true, Map.of("approvalId", info.approvalId())));
            return updated;
        }

        if (reason == RunTerminationReason.ABORTED) {
            return markTerminalStatus(taskContext, session, A2aTaskState.CANCELED, "Run aborted", listener);
        }

        if (reason == RunTerminationReason.GUARDRAIL_BLOCKED) {
            String refusal = !result.finalText().isBlank() ? result.finalText() : "Request rejected by guardrail";
            return markTerminalStatus(taskContext, session, A2aTaskState.REJECTED, refusal, listener);
        }

        if (reason == RunTerminationReason.QUOTA_EXCEEDED) {
            String quotaMsg = !result.finalText().isBlank() ? result.finalText() : "Tenant quota exceeded";
            return markTerminalStatus(taskContext, session, A2aTaskState.FAILED, quotaMsg, listener);
        }

        if (reason == RunTerminationReason.ERROR) {
            String errText = !result.finalText().isBlank() ? result.finalText() : "Run terminated with error";
            return markTerminalStatus(taskContext, session, A2aTaskState.FAILED, errText, listener);
        }

        // COMPLETED (or budget/max-steps completion with output)
        String finalText = result.finalText();
        if (finalText.isEmpty() && streamedText.length() > 0) {
            finalText = streamedText.toString();
        }

        if (!finalText.isEmpty()) {
            A2aArtifact completeArtifact = A2aArtifact.text(streamArtifactId, "response", finalText);
            taskStore.appendArtifact(taskId, completeArtifact, false);
            if (streamedText.length() == 0) {
                emit(listener, new A2aStreamEvent.TaskArtifactUpdateEvent(
                        taskId, contextId, completeArtifact, false, true, Map.of()));
            } else {
                // Signal lastChunk without duplicating already-streamed deltas
                A2aArtifact closingMarker = new A2aArtifact(streamArtifactId, "response", null, List.of(), Map.of());
                emit(listener, new A2aStreamEvent.TaskArtifactUpdateEvent(
                        taskId, contextId, closingMarker, true, true, Map.of()));
            }
        }

        A2aMessage finalAgentMsg = A2aMessage.agentText(finalText, contextId, taskId);
        A2aTaskStatus completedStatus = A2aTaskStatus.of(A2aTaskState.COMPLETED, finalAgentMsg);
        A2aTask updated = taskStore.updateStatus(taskId, completedStatus).orElseThrow();
        ensureCanceledApprovalCleanedUp(taskContext, session, updated);
        emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                taskId, contextId, updated.status(), true, Map.of()));
        return updated;
    }

    private void ensureCanceledApprovalCleanedUp(ResolvedTaskContext taskContext,
                                                 AgentSession session,
                                                 A2aTask task) {
        if (task == null || task.status().state() != A2aTaskState.CANCELED) {
            return;
        }
        String approvalId = null;
        if (taskContext.resolvedApproval() != null) {
            approvalId = taskContext.resolvedApproval().approvalId();
        } else if (task.metadata() != null) {
            Object pendingApprovalIdObj = task.metadata().get("pendingApprovalId");
            if (pendingApprovalIdObj instanceof String s) {
                approvalId = s;
            }
        }
        if (approvalId != null && !approvalId.isBlank()) {
            cancelSuspendedApprovalQuietly(session, taskContext.taskId(), approvalId, "Task canceled");
        }
    }

    private void cancelSuspendedApprovalQuietly(AgentSession session,
                                                String taskId,
                                                String approvalId,
                                                String reason) {
        try {
            session.cancelPendingApproval(approvalId, reason);
        } catch (SessionBusyException busy) {
            log.debug("Session busy while canceling raced suspended approval '{}' for task '{}': {}",
                    approvalId, taskId, busy.getMessage());
        } catch (RuntimeException ex) {
            log.warn("Failed to cancel raced suspended approval '{}' for canceled task '{}': {}",
                    approvalId, taskId, ex.getMessage(), ex);
        }
    }

    private A2aTask handleRetryableFailure(
            ResolvedTaskContext taskContext,
            AgentSession session,
            boolean executionStarted,
            String message,
            Consumer<A2aStreamEvent> listener
    ) {
        String taskId = taskContext.taskId();
        String contextId = taskContext.contextId();
        String effectiveMsg = (message != null && !message.isBlank()) ? message : "Task failed";
        A2aApprovalParser.ResolvedApproval resolvedApproval = taskContext.resolvedApproval();

        if (taskContext.resumingExistingTask() && resolvedApproval != null && !executionStarted) {
            Optional<A2aTask> currentOpt = taskStore.get(taskId);
            if (currentOpt.isPresent()) {
                A2aTask current = currentOpt.get();
                A2aTaskState currentState = current.status().state();
                if (currentState.isTerminal()) {
                    ensureCanceledApprovalCleanedUp(taskContext, session, current);
                    emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                            taskId, contextId, current.status(), true, Map.of()));
                    return current;
                }
                if (currentState == A2aTaskState.WORKING) {
                    // Another concurrent approval resume request already won the lease, emitted RunStarted,
                    // and transitioned this task to WORKING; do NOT overwrite WORKING.
                    emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                            taskId, contextId, current.status(), true, Map.of("retryable", true)));
                    return current;
                }
            }

            String approvalId = resolvedApproval.approvalId();
            boolean approvalStillActive = runtime.sessionStore().loadHead(contextId)
                    .flatMap(head -> head.snapshot().activePendingApproval())
                    .map(pending -> approvalId.equals(pending.approvalId()))
                    .orElse(false);
            if (approvalStillActive) {
                A2aTaskStatus inputRequired = A2aTaskStatus.of(
                        A2aTaskState.INPUT_REQUIRED,
                        A2aMessage.agentText(
                                "Approval could not be resumed yet (retryable): " + effectiveMsg,
                                contextId,
                                taskId)
                );
                Optional<A2aTask> updatedOpt = taskStore.updateStatus(taskId, inputRequired);
                if (updatedOpt.isPresent() && updatedOpt.get().status().state().isTerminal()) {
                    A2aTask terminal = updatedOpt.get();
                    ensureCanceledApprovalCleanedUp(taskContext, session, terminal);
                    emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                            taskId, contextId, terminal.status(), true, Map.of()));
                    return terminal;
                }
                A2aTask restored = updatedOpt.orElseGet(() -> new A2aTask(
                        taskId,
                        contextId,
                        inputRequired,
                        List.of(),
                        List.of(),
                        Map.of("pendingApprovalId", approvalId)));
                emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                        taskId,
                        contextId,
                        inputRequired,
                        true,
                        Map.of("approvalId", approvalId, "retryable", true)));
                return restored;
            }

            // Re-check task state in case a concurrent approval resume transitioned the task
            // and resolved the approval between our initial read and the SessionStore check.
            Optional<A2aTask> recheckedOpt = taskStore.get(taskId);
            if (recheckedOpt.isPresent()) {
                A2aTask rechecked = recheckedOpt.get();
                A2aTaskState recheckedState = rechecked.status().state();
                if (recheckedState.isTerminal()) {
                    ensureCanceledApprovalCleanedUp(taskContext, session, rechecked);
                    emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                            taskId, contextId, rechecked.status(), true, Map.of()));
                    return rechecked;
                }
                if (recheckedState == A2aTaskState.WORKING) {
                    emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                            taskId, contextId, rechecked.status(), true, Map.of("retryable", true)));
                    return rechecked;
                }
            }
        }
        return markTerminalStatus(taskContext, session, A2aTaskState.FAILED, effectiveMsg, listener);
    }

    private A2aTask markTerminalStatus(
            ResolvedTaskContext taskContext,
            AgentSession session,
            A2aTaskState state,
            String message,
            Consumer<A2aStreamEvent> listener
    ) {
        String taskId = taskContext.taskId();
        String contextId = taskContext.contextId();
        String defaultMessage = state == A2aTaskState.CANCELED
                ? "Task canceled"
                : (state == A2aTaskState.REJECTED ? "Task rejected" : "Task failed");
        String effectiveMessage = (message != null && !message.isBlank()) ? message : defaultMessage;
        A2aTaskStatus status = A2aTaskStatus.of(
                state,
                A2aMessage.agentText(effectiveMessage, contextId, taskId)
        );
        A2aTask updated = taskStore.updateStatus(taskId, status)
                .orElseGet(() -> new A2aTask(taskId, contextId, status, List.of(), List.of(), Map.of()));
        ensureCanceledApprovalCleanedUp(taskContext, session, updated);
        emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                taskId, contextId, updated.status(), true, Map.of()));
        return updated;
    }

    private void verifyTaskAccess(A2aTask task, Principal caller) {
        Optional<Principal> ownerOpt = taskStore.getOwner(task.id());
        if (ownerOpt.isPresent() && !runtime.sessionAccessPolicy().permits(ownerOpt.get(), caller)) {
            throw new SessionAccessDeniedException(task.contextId(), runtime.sessionAccessPolicy());
        }
        Optional<SessionHeader> headerOpt = runtime.sessionStore().getHeader(task.contextId());
        if (headerOpt.isPresent() && !runtime.sessionAccessPolicy().permits(headerOpt.get(), caller)) {
            throw new SessionAccessDeniedException(task.contextId(), runtime.sessionAccessPolicy());
        }
    }

    // =========================================================================
    // RFC-033 §6.3 Optional Durable A2A Mode (Never Mixes With Direct Tasks)
    // =========================================================================

    private A2aTask executeDurableTask(
            A2aSendParams params,
            Principal authenticatedPrincipal,
            Consumer<A2aStreamEvent> listener
    ) {
        Principal caller = resolveEffectivePrincipal(params, authenticatedPrincipal);
        if (InteractionCodec.isAnonymous(caller)) {
            throw new SessionAccessDeniedException("a2a", runtime.sessionAccessPolicy());
        }
        A2aMessage msg = params.message();
        // Validate contextId, messageId, and reject forged metadata BEFORE defaults!
        String contextId = msg.contextId();
        if (contextId == null || contextId.isBlank()) {
            throw A2aException.invalidParams("Durable A2A requires a non-blank 'contextId'");
        }
        String messageId = msg.messageId();
        if (messageId == null || messageId.isBlank() || messageId.length() > InteractionCodec.MAX_REQUEST_ID_LENGTH) {
            throw A2aException.invalidParams("Durable A2A requires a non-blank 'messageId' (max 128 chars)");
        }
        rejectForbiddenClientMetadata(params.metadata());
        rejectForbiddenClientMetadata(msg.metadata());

        String requestedTaskId = msg.taskId();
        if (requestedTaskId == null || requestedTaskId.isBlank()) {
            // New durable task: reject pre-existing Direct session (never implicitly migrate!)
            if (runtime.sessionStore().getHeader(contextId).isPresent()
                    && !durableTurnRuntime.turnStore().isDurableMode(contextId)) {
                throw A2aException.invalidParams(
                        "Session '" + contextId + "' already exists as a Direct session; implicit migration is forbidden");
            }
            String text = msg.plainText();
            if (text == null || text.isBlank()) {
                throw A2aException.invalidParams("Durable A2A initial message must contain text");
            }
            String proposedTurnId = UUID.randomUUID().toString();
            TurnSubmission submission = TurnSubmission.builder(contextId, text)
                    .turnId(proposedTurnId)
                    .idempotencyKey(messageId)
                    .source(DURABLE_SOURCE)
                    .build();
            TurnRecord turn = durableTurnRuntime.submit(caller, submission);
            if (!contextId.equals(turn.sessionId()) || !DURABLE_SOURCE.equals(turn.source())
                    || !caller.id().equals(turn.principalId()) || !caller.tenantId().equals(turn.tenantId())) {
                throw A2aException.taskNotFound(messageId);
            }
            A2aTask snapshot = projectDurableTask(turn, caller);
            taskStore.saveDurableBinding(snapshot, Principal.of(caller.id(), caller.tenantId()), turn.executionIncarnation());
            emitDurableSnapshotAndEnd(listener, snapshot);
            return snapshot;
        }

        // Existing durable task: answer USER interaction or approval via explicit DataPart ONLY
        TurnRecord turn = verifyDurableTaskBinding(requestedTaskId, caller, contextId);
        List<A2aPart> parts = msg.parts();
        if (parts == null || parts.size() != 1 || !(parts.get(0) instanceof A2aPart.DataPart dataPart)) {
            throw A2aException.invalidParams(
                    "Durable A2A reply on existing taskId requires exactly one explicit DataPart (interaction or approval)");
        }
        Map<String, Object> data = dataPart.data();
        Object typeObj = data.get("type");
        if (typeObj == null) {
            throw A2aException.invalidParams("DataPart requires explicit 'type' ('interaction' or 'approval')");
        }
        String type = String.valueOf(typeObj).trim().toLowerCase(java.util.Locale.ROOT);
        if ("interaction".equals(type)) {
            Object interIdObj = data.get("interactionId");
            Object answerObj = data.get("answer");
            if (!(interIdObj instanceof String interId) || interId.isBlank() || !(answerObj instanceof Map<?, ?>)) {
                throw A2aException.invalidParams(
                        "Interaction DataPart requires 'interactionId' (string) and 'answer' (object)");
            }
            com.fasterxml.jackson.databind.JsonNode answerNode =
                    InteractionCodec.strictObjectMapper().valueToTree(answerObj);
            try {
                durableTurnRuntime.answer(caller, turn.turnId(), interId, messageId, answerNode);
            } catch (DurableException de) {
                throw A2aException.invalidParams(de.getMessage());
            }
        } else if ("approval".equals(type)) {
            Object approvalIdObj = data.get("approvalId");
            Object decisionObj = data.get("decision") != null ? data.get("decision") : data.get("kind");
            if (!(approvalIdObj instanceof String approvalId) || approvalId.isBlank() || decisionObj == null) {
                throw A2aException.invalidParams(
                        "Approval DataPart requires 'approvalId' and 'decision'");
            }
            ApprovalDecision decision = parseDurableApprovalDecision(String.valueOf(decisionObj), data);
            try {
                durableTurnRuntime.resumeApproval(caller, turn.turnId(), approvalId, decision);
            } catch (DurableException de) {
                throw A2aException.invalidParams(de.getMessage());
            }
        } else {
            throw A2aException.invalidParams(
                    "Unsupported durable A2A DataPart type '" + type + "' (external results and reconciliation are forbidden)");
        }
        TurnRecord refreshed = durableTurnRuntime.getTurn(caller, turn.turnId())
                .orElseThrow(() -> A2aException.taskNotFound(requestedTaskId));
        A2aTask snapshot = projectDurableTask(refreshed, caller);
        taskStore.saveDurableBinding(snapshot, Principal.of(caller.id(), caller.tenantId()), refreshed.executionIncarnation());
        emitDurableSnapshotAndEnd(listener, snapshot);
        return snapshot;
    }

    private A2aTask getDurableTask(String taskId, Integer historyLength, Principal principal) {
        Principal caller = principal != null ? principal : Principal.anonymous();
        if (InteractionCodec.isAnonymous(caller)) {
            throw A2aException.taskNotFound(taskId);
        }
        TurnRecord turn = verifyDurableTaskBinding(taskId, caller, null);
        return projectDurableTask(turn, caller).withHistoryLength(historyLength);
    }

    private A2aTask cancelDurableTask(String taskId, Principal principal, String reason) {
        Principal caller = principal != null ? principal : Principal.anonymous();
        if (InteractionCodec.isAnonymous(caller)) {
            throw A2aException.taskNotFound(taskId);
        }
        TurnRecord turn = verifyDurableTaskBinding(taskId, caller, null);
        TurnRecord cancelled = durableTurnRuntime.cancelTurn(caller, turn.turnId(),
                reason != null && !reason.isBlank() ? reason : "Task canceled by client");
        A2aTask snapshot = projectDurableTask(cancelled, caller);
        taskStore.saveDurableBinding(snapshot, Principal.of(caller.id(), caller.tenantId()), cancelled.executionIncarnation());
        return snapshot;
    }

    private TurnRecord verifyDurableTaskBinding(String taskId, Principal caller, String expectedContextId) {
        Optional<String> boundIncOpt = taskStore.getDurableIncarnation(taskId);
        if (boundIncOpt.isEmpty()) {
            throw A2aException.taskNotFound(taskId);
        }
        String boundInc = boundIncOpt.get();
        Optional<Principal> ownerOpt = taskStore.getOwner(taskId);
        if (ownerOpt.isEmpty()
                || !Objects.equals(ownerOpt.get().tenantId(), caller.tenantId())
                || !Objects.equals(ownerOpt.get().id(), caller.id())) {
            throw A2aException.taskNotFound(taskId);
        }
        TurnRecord turn;
        try {
            turn = durableTurnRuntime.getTurn(caller, taskId).orElse(null);
        } catch (SessionAccessDeniedException | DurableException ignored) {
            throw A2aException.taskNotFound(taskId);
        }
        if (turn == null
                || !boundInc.equals(turn.executionIncarnation())
                || !DURABLE_SOURCE.equalsIgnoreCase(turn.source())
                || !Objects.equals(turn.tenantId(), caller.tenantId())
                || !Objects.equals(turn.principalId(), caller.id())
                || (expectedContextId != null && !expectedContextId.equals(turn.sessionId()))) {
            throw A2aException.taskNotFound(taskId);
        }
        return turn;
    }

    private A2aTask projectDurableTask(TurnRecord turn, Principal caller) {
        A2aTaskState state;
        A2aMessage statusMsg = null;
        List<A2aArtifact> artifacts = List.of();
        TurnStatus ts = turn.status();
        if (ts == TurnStatus.COMPLETED) {
            state = A2aTaskState.COMPLETED;
            if (turn.finalOutputText() != null && !turn.finalOutputText().isBlank()) {
                artifacts = List.of(A2aArtifact.text(turn.turnId() + "-output", "response", turn.finalOutputText()));
            }
        } else if (ts == TurnStatus.FAILED) {
            state = A2aTaskState.FAILED;
            statusMsg = A2aMessage.agentText(
                    turn.errorMessage() != null ? turn.errorMessage() : "Task failed",
                    turn.sessionId(), turn.turnId());
        } else if (ts == TurnStatus.CANCELLED) {
            state = A2aTaskState.CANCELED;
            statusMsg = A2aMessage.agentText(
                    turn.cancelReason() != null ? turn.cancelReason() : "Task canceled",
                    turn.sessionId(), turn.turnId());
        } else if (ts == TurnStatus.SUSPENDED_WAITING_APPROVAL) {
            state = A2aTaskState.INPUT_REQUIRED;
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("type", "approval");
            String activeApprovalId = turn.checkpoint().activeApprovalId();
            if (activeApprovalId != null) {
                data.put("approvalId", activeApprovalId);
                // RFC-034 §4: Expose optional safe reason for controlled requests matched strictly on
                // authorized turnId, executionIncarnation, and activeApprovalId. Never expose raw metadata.
                resolveControlledApprovalReason(turn, activeApprovalId)
                        .ifPresent(reason -> data.put("reason", reason));
            }
            statusMsg = new A2aMessage(UUID.randomUUID().toString(), A2aMessage.ROLE_AGENT,
                    List.of(A2aPart.data(data)), turn.sessionId(), turn.turnId(), Map.of());
        } else if (ts == TurnStatus.SUSPENDED_WAITING_INTERACTION) {
            Optional<PendingInteraction> pendingOpt = Optional.empty();
            try {
                pendingOpt = durableTurnRuntime.pendingInteraction(caller, turn.turnId());
            } catch (RuntimeException ignored) {
                // Keep WORKING if not readable
            }
            if (pendingOpt.isPresent() && pendingOpt.get().kind() == InteractionKind.USER
                    && pendingOpt.get().question() != null) {
                state = A2aTaskState.INPUT_REQUIRED;
                PendingInteraction pi = pendingOpt.get();
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("type", "interaction");
                data.put("interactionId", pi.interactionId());
                data.put("expiresAt", pi.expiresAt().toString());
                data.put("question", toQuestionMap(pi.question()));
                statusMsg = new A2aMessage(UUID.randomUUID().toString(), A2aMessage.ROLE_AGENT,
                        List.of(A2aPart.data(data)), turn.sessionId(), turn.turnId(), Map.of());
            } else {
                // EXTERNAL waiting maps strictly to WORKING without leaking external payloads
                state = A2aTaskState.WORKING;
            }
        } else {
            // QUEUED, RUNNING, SUSPENDED_UNKNOWN_EFFECT -> WORKING
            state = A2aTaskState.WORKING;
        }
        return new A2aTask(
                turn.turnId(),
                turn.sessionId(),
                A2aTaskStatus.of(state, statusMsg),
                artifacts,
                List.of(),
                Map.of()
        );
    }

    private Optional<String> resolveControlledApprovalReason(TurnRecord turn, String activeApprovalId) {
        return runtime.sessionStore().loadHead(turn.sessionId())
                .flatMap(head -> head.snapshot().activePendingApproval())
                .filter(pa -> activeApprovalId.equals(pa.approvalId()))
                .filter(pa -> turn.turnId().equals(pa.metadata().get("openhusky.durable.turnId")))
                .filter(pa -> turn.executionIncarnation().equals(pa.metadata().get("openhusky.durable.executionIncarnation")))
                .filter(pa -> pa.metadata().containsKey(ToolArgumentPolicy.METADATA_VERSION_KEY))
                .map(SessionEntry.PendingApprovalEntry::reason)
                .filter(r -> r != null && !r.isBlank());
    }

    private static Map<String, Object> toQuestionMap(InteractionPlan.Question q) {
        Map<String, Object> qMap = new LinkedHashMap<>();
        qMap.put("prompt", q.prompt());
        List<Map<String, Object>> fields = new ArrayList<>(q.fields().size());
        for (InteractionPlan.Field f : q.fields()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("id", f.id());
            fm.put("type", f.type().wireValue());
            fm.put("label", f.label());
            fm.put("required", f.required());
            if (!f.options().isEmpty()) {
                List<Map<String, String>> opts = new ArrayList<>(f.options().size());
                for (InteractionPlan.Option o : f.options()) {
                    opts.add(Map.of("value", o.value(), "label", o.label()));
                }
                fm.put("options", opts);
            }
            fields.add(fm);
        }
        qMap.put("fields", fields);
        return qMap;
    }

    private static void emitDurableSnapshotAndEnd(Consumer<A2aStreamEvent> listener, A2aTask snapshot) {
        if (listener == null) {
            return;
        }
        emit(listener, new A2aStreamEvent.TaskSnapshotEvent(snapshot));
        emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                snapshot.id(), snapshot.contextId(), snapshot.status(), true, Map.of()));
    }

    private static void rejectForbiddenClientMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return;
        }
        for (String key : metadata.keySet()) {
            if (key == null) continue;
            if (FORBIDDEN_CLIENT_METADATA_KEYS.contains(key) || key.startsWith("openhusky.")) {
                throw A2aException.invalidParams(
                        "Forbidden metadata key '" + key + "' in durable A2A request");
            }
        }
    }

    private static ApprovalDecision parseDurableApprovalDecision(String raw, Map<String, Object> data) {
        String upper = raw.trim().toUpperCase(java.util.Locale.ROOT);
        Object modObj = data.get("modifiedArguments");
        String modJson = modObj != null
                ? (modObj instanceof String s ? s : InteractionCodec.encodeCompactJson(modObj))
                : null;
        return switch (upper) {
            case "APPROVE_ONCE" -> modJson != null
                    ? ApprovalDecision.approveOnceWithModifiedArgs(modJson)
                    : ApprovalDecision.approveOnce();
            case "APPROVE_SESSION" -> {
                if (modJson != null) {
                    throw A2aException.invalidParams("modifiedArguments only allowed for APPROVE_ONCE");
                }
                yield ApprovalDecision.approveForSession();
            }
            case "REJECT" -> ApprovalDecision.reject(
                    data.get("reason") instanceof String r ? r : null);
            default -> throw A2aException.invalidParams("Invalid approval decision: " + raw);
        };
    }

    private static void emit(Consumer<A2aStreamEvent> listener, A2aStreamEvent event) {
        if (listener != null) {
            listener.accept(event);
        }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    public static final class Builder {
        private final AgentRuntime runtime;
        private AgentCard agentCard;
        private String name;
        private String description;
        private String version = "1.0.0";
        private String url;
        private boolean streaming = true;
        private AgentCapabilities capabilities;
        private AgentProvider provider;
        private final List<AgentSkill> skills = new ArrayList<>();
        private A2aTaskStore taskStore;
        private DurableTurnRuntime durableTurnRuntime;
        private Function<A2aSendParams, Principal> principalResolver;

        private Builder(AgentRuntime runtime) {
            this.runtime = Objects.requireNonNull(runtime, "runtime");
        }

        public Builder agentCard(AgentCard agentCard) {
            this.agentCard = Objects.requireNonNull(agentCard, "agentCard");
            return this;
        }

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder version(String version) {
            this.version = version;
            return this;
        }

        public Builder url(String url) {
            this.url = url;
            return this;
        }

        public Builder streaming(boolean streaming) {
            this.streaming = streaming;
            return this;
        }

        public Builder capabilities(AgentCapabilities capabilities) {
            this.capabilities = capabilities;
            return this;
        }

        public Builder provider(AgentProvider provider) {
            this.provider = provider;
            return this;
        }

        public Builder skill(AgentSkill skill) {
            if (skill != null) {
                this.skills.add(skill);
            }
            return this;
        }

        public Builder skills(List<AgentSkill> skills) {
            this.skills.clear();
            if (skills != null) {
                this.skills.addAll(skills);
            }
            return this;
        }

        public Builder taskStore(A2aTaskStore taskStore) {
            this.taskStore = taskStore;
            return this;
        }

        /**
         * Opt-in RFC-033 §6.3 durable task mode. Requires an {@link A2aTaskStore} with
         * {@link A2aTaskStore#supportsDurableBinding()} and a {@link DurableTurnRuntime} whose
         * store supports interactions.
         */
        public Builder durableTurnRuntime(DurableTurnRuntime durableTurnRuntime) {
            this.durableTurnRuntime = durableTurnRuntime;
            return this;
        }

        public Builder principalResolver(Function<A2aSendParams, Principal> principalResolver) {
            this.principalResolver = principalResolver;
            return this;
        }

        public A2aTaskRunner build() {
            return new A2aTaskRunner(this);
        }
    }
}
