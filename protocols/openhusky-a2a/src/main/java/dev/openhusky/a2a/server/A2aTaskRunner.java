package dev.openhusky.a2a.server;

import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.model.A2aArtifact;
import dev.openhusky.a2a.model.A2aMessage;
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
import dev.openhusky.core.event.AgentEvent;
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

    private final AgentRuntime runtime;
    private final AgentCard agentCard;
    private final A2aTaskStore taskStore;
    private final Function<A2aSendParams, Principal> principalResolver;
    private final ConcurrentHashMap<String, ActiveTaskRun> activeTasks = new ConcurrentHashMap<>();

    private A2aTaskRunner(Builder builder) {
        this.runtime = Objects.requireNonNull(builder.runtime, "runtime");
        this.taskStore = builder.taskStore != null ? builder.taskStore : new InMemoryA2aTaskStore();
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

        public Builder principalResolver(Function<A2aSendParams, Principal> principalResolver) {
            this.principalResolver = principalResolver;
            return this;
        }

        public A2aTaskRunner build() {
            return new A2aTaskRunner(this);
        }
    }
}
