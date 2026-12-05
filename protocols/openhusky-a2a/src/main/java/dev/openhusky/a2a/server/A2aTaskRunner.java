package dev.openhusky.a2a.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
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
import dev.openhusky.a2a.model.AgentInterface;
import dev.openhusky.a2a.model.AgentProvider;
import dev.openhusky.a2a.model.AgentSkill;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.PendingApprovalInfo;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.RuntimeShuttingDownException;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionCorruptionException;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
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

    private record ResolvedApproval(
            String approvalId,
            ApprovalDecision decision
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
        this.agentCard = builder.agentCard != null ? builder.agentCard : buildDefaultAgentCard(builder, runtime);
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
        if (agentCard.capabilities() != null && !agentCard.capabilities().streaming()) {
            throw A2aException.unsupportedOperation("Streaming is disabled on agent '" + agentCard.name() + "'");
        }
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
        return taskStore.updateStatus(taskId, canceledStatus).orElse(
                new A2aTask(task.id(), task.contextId(), canceledStatus, task.artifacts(), task.history(), task.metadata())
        );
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
        A2aMessage rawMessage = params.message();
        Principal effectivePrincipal = authenticatedPrincipal != null
                ? authenticatedPrincipal
                : principalResolver.apply(params);
        if (effectivePrincipal == null) {
            effectivePrincipal = Principal.anonymous();
        }
        RunOptions effectiveRunOptions = runOptions != null ? runOptions : RunOptions.empty();
        AbortSignal effectiveCallerSignal = callerSignal != null ? callerSignal : AbortSignal.none();

        // 1. Resolve existing task & contextId
        A2aTask existingTask = null;
        if (rawMessage.taskId() != null && !rawMessage.taskId().isBlank()) {
            existingTask = taskStore.get(rawMessage.taskId())
                    .orElseThrow(() -> A2aException.taskNotFound(rawMessage.taskId()));
            verifyTaskAccess(existingTask, effectivePrincipal);
        }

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

        // Enforce SessionAccessPolicy against any pre-existing session in SessionStore
        Optional<SessionHeader> existingHeader = runtime.sessionStore().getHeader(contextId);
        if (existingHeader.isPresent()
                && !runtime.sessionAccessPolicy().permits(existingHeader.get(), effectivePrincipal)) {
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
        Optional<SessionEntry.PendingApprovalEntry> activePending = findActivePendingApproval(contextId);
        ResolvedApproval resolvedApproval = extractApprovalDecision(rawMessage, activePending.orElse(null), existingTask);

        final String taskId;
        final boolean resumingExistingTask;
        if (resolvedApproval != null && existingTask != null && !existingTask.status().state().isTerminal()) {
            taskId = existingTask.id();
            resumingExistingTask = true;
        } else if (rawMessage.taskId() != null && !rawMessage.taskId().isBlank()) {
            if (existingTask != null && existingTask.status().state().isTerminal()) {
                throw A2aException.invalidParams(
                        "Task '" + existingTask.id() + "' is already in terminal state '"
                                + existingTask.status().state().wireValue() + "'");
            }
            taskId = existingTask.id();
            resumingExistingTask = true;
        } else {
            taskId = UUID.randomUUID().toString();
            resumingExistingTask = false;
        }

        A2aMessage normalizedIncoming = rawMessage.withContextAndTask(contextId, taskId);

        if (resumingExistingTask) {
            taskStore.appendHistory(taskId, normalizedIncoming);
        } else {
            A2aTask submitted = new A2aTask(
                    taskId,
                    contextId,
                    A2aTaskStatus.of(A2aTaskState.SUBMITTED),
                    List.of(),
                    List.of(normalizedIncoming),
                    params.metadata()
            );
            taskStore.save(submitted, effectivePrincipal);
        }

        // Open session (re-verifies SessionAccessPolicy)
        AgentSession session = runtime.openSession(contextId, effectivePrincipal);

        // Link caller signal into a per-task AbortSignal.Controller so cancelTask() and caller abort both work
        String streamArtifactId = "artifact-" + taskId;
        StringBuilder streamedText = new StringBuilder();
        AtomicBoolean emittedWorking = new AtomicBoolean(false);
        Integer historyLength = params.configuration() != null ? params.configuration().historyLength() : null;

        try (AbortSignal.Controller taskAbort = AbortSignal.createLinked(effectiveCallerSignal)) {
            ActiveTaskRun activeRun = new ActiveTaskRun(taskId, contextId, session, taskAbort);
            activeTasks.put(taskId, activeRun);

            try (AutoCloseable abortReg = taskAbort.signal().onAbort(() -> session.abort(taskAbort.signal().reason()))) {
                // Transition to WORKING and emit initial status update
                A2aTaskStatus workingStatus = A2aTaskStatus.of(
                        A2aTaskState.WORKING,
                        resolvedApproval != null
                                ? A2aMessage.agentText("Resuming approval " + resolvedApproval.approvalId(), contextId, taskId)
                                : null
                );
                taskStore.updateStatus(taskId, workingStatus);
                emittedWorking.set(true);
                emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                        taskId, contextId, workingStatus, false, Map.of()));

                Consumer<AgentEvent> eventHandler = event -> handleAgentEvent(
                        taskId, contextId, streamArtifactId, streamedText, event, listener);

                final RunResult runResult;
                if (resolvedApproval != null) {
                    runResult = session.resumeApproval(
                            resolvedApproval.approvalId(),
                            resolvedApproval.decision(),
                            effectiveRunOptions,
                            taskAbort.signal(),
                            eventHandler
                    );
                } else {
                    Message.UserMessage userMessage = toUserMessage(normalizedIncoming);
                    Map<String, Object> inheritedAttributes = new LinkedHashMap<>();
                    inheritedAttributes.put("a2a.taskId", taskId);
                    inheritedAttributes.put("a2a.contextId", contextId);
                    runResult = session.promptWithParentSignal(
                            userMessage,
                            effectiveRunOptions,
                            taskAbort.signal(),
                            inheritedAttributes,
                            eventHandler
                    );
                }

                A2aTask finalTask = finalizeFromRunResult(
                        taskId, contextId, streamArtifactId, streamedText, runResult, listener);
                return finalTask.withHistoryLength(historyLength);
            } catch (AbortSignal.AbortedException aborted) {
                A2aTask canceled = markCanceled(taskId, contextId, aborted.getMessage(), listener);
                return canceled.withHistoryLength(historyLength);
            } catch (SessionAccessDeniedException | A2aException ex) {
                throw ex;
            } catch (SessionBusyException busy) {
                A2aTask failed = markFailed(taskId, contextId, busy.getMessage(), listener);
                return failed.withHistoryLength(historyLength);
            } catch (RuntimeShuttingDownException shuttingDown) {
                A2aTask failed = markFailed(taskId, contextId, shuttingDown.getMessage(), listener);
                return failed.withHistoryLength(historyLength);
            } catch (Exception ex) {
                log.debug("A2A task '{}' execution failed: {}", taskId, ex.getMessage(), ex);
                String msg = (ex.getMessage() != null && !ex.getMessage().isBlank())
                        ? ex.getMessage()
                        : ex.getClass().getSimpleName();
                A2aTask failed = markFailed(taskId, contextId, msg, listener);
                return failed.withHistoryLength(historyLength);
            } finally {
                activeTasks.remove(taskId, activeRun);
            }
        }
    }

    private void handleAgentEvent(
            String taskId,
            String contextId,
            String streamArtifactId,
            StringBuilder streamedText,
            AgentEvent event,
            Consumer<A2aStreamEvent> listener
    ) {
        if (event instanceof AgentEvent.TextDelta td) {
            if (td.delta() != null && !td.delta().isEmpty()) {
                streamedText.append(td.delta());
                A2aArtifact chunk = A2aArtifact.text(streamArtifactId, "response", td.delta());
                emit(listener, new A2aStreamEvent.TaskArtifactUpdateEvent(
                        taskId, contextId, chunk, true, false, Map.of()));
            }
        } else if (event instanceof AgentEvent.ToolCallStarted tcs) {
            A2aTaskStatus status = A2aTaskStatus.of(
                    A2aTaskState.WORKING,
                    A2aMessage.agentText("Calling tool: " + tcs.toolName(), contextId, taskId)
            );
            emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                    taskId, contextId, status, false, Map.of("toolName", tcs.toolName(), "toolCallId", tcs.toolCallId())));
        } else if (event instanceof AgentEvent.ToolCallProgress tcp) {
            if (tcp.message() != null && !tcp.message().isBlank()) {
                A2aTaskStatus status = A2aTaskStatus.of(
                        A2aTaskState.WORKING,
                        A2aMessage.agentText(tcp.message(), contextId, taskId)
                );
                emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                        taskId, contextId, status, false, Map.of("toolName", tcp.toolName())));
            }
        } else if (event instanceof AgentEvent.StepStarted ss) {
            if (ss.stepIndex() > 1) {
                A2aTaskStatus status = A2aTaskStatus.of(
                        A2aTaskState.WORKING,
                        A2aMessage.agentText("Step " + ss.stepIndex(), contextId, taskId)
                );
                emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                        taskId, contextId, status, false, Map.of("stepIndex", ss.stepIndex())));
            }
        }
    }

    private A2aTask finalizeFromRunResult(
            String taskId,
            String contextId,
            String streamArtifactId,
            StringBuilder streamedText,
            RunResult result,
            Consumer<A2aStreamEvent> listener
    ) {
        // Respect prior cancelTask() transition if it raced ahead of completion
        Optional<A2aTask> currentOpt = taskStore.get(taskId);
        if (currentOpt.isPresent() && currentOpt.get().status().state() == A2aTaskState.CANCELED) {
            emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                    taskId, contextId, currentOpt.get().status(), true, Map.of()));
            return currentOpt.get();
        }

        RunTerminationReason reason = result.terminationReason();
        if (reason == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
            PendingApprovalInfo info = result.pendingApproval()
                    .orElseThrow(() -> new IllegalStateException(
                            "Run suspended waiting for approval without PendingApprovalInfo"));
            Map<String, Object> approvalData = new LinkedHashMap<>();
            approvalData.put("approvalId", info.approvalId());
            if (info.runId() != null) {
                approvalData.put("runId", info.runId());
            }
            approvalData.put("toolCallId", info.toolCallId());
            approvalData.put("toolName", info.toolName());
            approvalData.put("arguments", parseArgumentsObjectOrRaw(info.argumentsJson()));
            if (info.argumentsJson() != null) {
                approvalData.put("argumentsJson", info.argumentsJson());
            }
            if (info.reason() != null) {
                approvalData.put("reason", info.reason());
            }

            String promptText = "Approval required for tool '" + info.toolName() + "'"
                    + (info.reason() != null && !info.reason().isBlank() ? ": " + info.reason() : "");
            A2aMessage statusMsg = A2aMessage.agent(
                    List.of(A2aPart.text(promptText), A2aPart.data(approvalData)),
                    contextId,
                    taskId
            );
            A2aTaskStatus inputRequired = A2aTaskStatus.of(A2aTaskState.INPUT_REQUIRED, statusMsg);
            taskStore.mergeMetadata(taskId, Map.of("pendingApprovalId", info.approvalId()));
            A2aTask updated = taskStore.updateStatus(taskId, inputRequired).orElseThrow();
            emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                    taskId, contextId, inputRequired, true, Map.of("approvalId", info.approvalId())));
            return updated;
        }

        if (reason == RunTerminationReason.ABORTED) {
            return markCanceled(taskId, contextId, "Run aborted", listener);
        }

        if (reason == RunTerminationReason.ERROR) {
            String errText = !result.finalText().isBlank() ? result.finalText() : "Run terminated with error";
            return markFailed(taskId, contextId, errText, listener);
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
        emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                taskId, contextId, completedStatus, true, Map.of()));
        return updated;
    }

    private A2aTask markCanceled(
            String taskId,
            String contextId,
            String reason,
            Consumer<A2aStreamEvent> listener
    ) {
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason : "Task canceled";
        A2aTaskStatus status = A2aTaskStatus.of(
                A2aTaskState.CANCELED,
                A2aMessage.agentText(effectiveReason, contextId, taskId)
        );
        A2aTask updated = taskStore.updateStatus(taskId, status)
                .orElseGet(() -> new A2aTask(taskId, contextId, status, List.of(), List.of(), Map.of()));
        emit(listener, new A2aStreamEvent.TaskStatusUpdateEvent(
                taskId, contextId, updated.status(), true, Map.of()));
        return updated;
    }

    private A2aTask markFailed(
            String taskId,
            String contextId,
            String message,
            Consumer<A2aStreamEvent> listener
    ) {
        String effectiveMsg = (message != null && !message.isBlank()) ? message : "Task failed";
        A2aTaskStatus status = A2aTaskStatus.of(
                A2aTaskState.FAILED,
                A2aMessage.agentText(effectiveMsg, contextId, taskId)
        );
        A2aTask updated = taskStore.updateStatus(taskId, status)
                .orElseGet(() -> new A2aTask(taskId, contextId, status, List.of(), List.of(), Map.of()));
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

    private Optional<SessionEntry.PendingApprovalEntry> findActivePendingApproval(String contextId) {
        if (runtime.sessionStore().getHeader(contextId).isEmpty()) {
            return Optional.empty();
        }
        List<SessionEntry> branch = runtime.sessionStore().getActiveBranch(contextId);
        SessionProjection projection = SessionProjector.project(branch);
        return projection.activePendingApproval();
    }

    private ResolvedApproval extractApprovalDecision(
            A2aMessage message,
            SessionEntry.PendingApprovalEntry pending,
            A2aTask existingTask
    ) {
        // 1. Structured DataPart approval decision
        for (A2aPart.DataPart dataPart : message.dataParts()) {
            Map<String, Object> data = dataPart.data();
            Object kindRawObj = data.containsKey("kind") ? data.get("kind") : data.get("decision");
            Object approvalIdObj = data.get("approvalId");
            if (kindRawObj == null && approvalIdObj == null) {
                continue;
            }
            if (kindRawObj == null) {
                throw A2aException.invalidParams("Approval DataPart requires 'kind' (APPROVE_ONCE | APPROVE_SESSION | REJECT)");
            }
            String requestedApprovalId = approvalIdObj != null ? String.valueOf(approvalIdObj).trim() : null;
            if (pending == null) {
                throw A2aException.invalidParams(
                        "No active pending approval found for context"
                                + (requestedApprovalId != null ? " (approvalId=" + requestedApprovalId + ")" : ""));
            }
            if (requestedApprovalId != null && !requestedApprovalId.isBlank()
                    && !requestedApprovalId.equals(pending.approvalId())) {
                throw A2aException.invalidParams(
                        "Approval id '" + requestedApprovalId + "' does not match active pending approval '"
                                + pending.approvalId() + "'");
            }
            ApprovalDecision decision = parseApprovalDecisionFromMap(String.valueOf(kindRawObj), data);
            return new ResolvedApproval(pending.approvalId(), decision);
        }

        // 2. Plain-text shorthand approval when the task is explicitly waiting in INPUT_REQUIRED
        if (pending != null
                && existingTask != null
                && existingTask.status().state() == A2aTaskState.INPUT_REQUIRED) {
            String text = message.plainText().trim();
            if (!text.isEmpty()) {
                ApprovalDecision parsed = tryParsePlainTextDecision(text);
                if (parsed != null) {
                    return new ResolvedApproval(pending.approvalId(), parsed);
                }
            }
        }
        return null;
    }

    private static ApprovalDecision parseApprovalDecisionFromMap(String kindRaw, Map<String, Object> data) {
        String normalized = kindRaw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        String reason = data.get("reason") != null ? String.valueOf(data.get("reason")) : null;
        String modifiedJson = extractModifiedArgumentsJson(data);

        if ("APPROVE".equals(normalized) || "APPROVE_ONCE".equals(normalized) || "APPROVED".equals(normalized)) {
            return modifiedJson != null
                    ? ApprovalDecision.approveOnceWithModifiedArgs(modifiedJson)
                    : ApprovalDecision.approveOnce();
        }
        if ("APPROVE_SESSION".equals(normalized) || "APPROVE_FOR_SESSION".equals(normalized)) {
            if (modifiedJson != null) {
                throw A2aException.invalidParams("modifiedArguments is only supported with APPROVE_ONCE");
            }
            return ApprovalDecision.approveForSession();
        }
        if ("REJECT".equals(normalized) || "REJECTED".equals(normalized) || "DENY".equals(normalized)) {
            if (modifiedJson != null) {
                throw A2aException.invalidParams("modifiedArguments is only supported with APPROVE_ONCE");
            }
            return ApprovalDecision.reject(reason);
        }
        throw A2aException.invalidParams("Invalid approval decision kind: " + kindRaw);
    }

    private static String extractModifiedArgumentsJson(Map<String, Object> data) {
        Object modObj = data.get("modifiedArguments");
        Object modStr = data.get("modifiedArgumentsJson");
        if (modObj != null && modStr != null) {
            throw A2aException.invalidParams("Specify either 'modifiedArguments' or 'modifiedArgumentsJson', not both");
        }
        if (modObj != null) {
            if (!(modObj instanceof Map<?, ?>)) {
                throw A2aException.invalidParams("Field 'modifiedArguments' must be a JSON object");
            }
            return A2aJsonRpcCodec.toJson(modObj);
        }
        if (modStr != null) {
            String raw = String.valueOf(modStr).trim();
            if (raw.isEmpty()) {
                throw A2aException.invalidParams("Field 'modifiedArgumentsJson' must not be blank");
            }
            try {
                JsonNode parsed = A2aJsonRpcCodec.objectMapper().readTree(raw);
                if (parsed == null || !parsed.isObject()) {
                    throw A2aException.invalidParams("Field 'modifiedArgumentsJson' must encode a JSON object");
                }
                return A2aJsonRpcCodec.toJson(parsed);
            } catch (JsonProcessingException e) {
                throw A2aException.invalidParams("Invalid 'modifiedArgumentsJson': " + e.getOriginalMessage());
            }
        }
        return null;
    }

    private static ApprovalDecision tryParsePlainTextDecision(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if ("approve".equals(lower) || "approved".equals(lower) || "yes".equals(lower)
                || "approve_once".equals(lower) || "approve once".equals(lower)) {
            return ApprovalDecision.approveOnce();
        }
        if ("approve_session".equals(lower) || "approve session".equals(lower) || "always".equals(lower)) {
            return ApprovalDecision.approveForSession();
        }
        if ("reject".equals(lower) || "rejected".equals(lower) || "deny".equals(lower)
                || "denied".equals(lower) || "no".equals(lower)) {
            return ApprovalDecision.reject("Rejected by caller");
        }
        if (lower.startsWith("reject:") || lower.startsWith("reject ")) {
            String reason = text.substring(7).trim();
            return ApprovalDecision.reject(reason.isEmpty() ? "Rejected by caller" : reason);
        }
        if (lower.startsWith("deny:") || lower.startsWith("deny ")) {
            String reason = text.substring(5).trim();
            return ApprovalDecision.reject(reason.isEmpty() ? "Denied by caller" : reason);
        }
        return null;
    }

    private static Message.UserMessage toUserMessage(A2aMessage incoming) {
        List<ContentBlock> blocks = new ArrayList<>();
        for (A2aPart part : incoming.parts()) {
            if (part instanceof A2aPart.TextPart tp) {
                if (tp.text() != null && !tp.text().isEmpty()) {
                    blocks.add(new ContentBlock.TextBlock(tp.text()));
                }
            } else if (part instanceof A2aPart.DataPart dp) {
                if (!dp.data().isEmpty()) {
                    blocks.add(new ContentBlock.TextBlock(A2aJsonRpcCodec.toJson(dp.data())));
                }
            } else if (part instanceof A2aPart.FilePart fp) {
                A2aPart.FileContent fc = fp.file();
                if (fc.bytes() != null && fc.mimeType() != null
                        && fc.mimeType().toLowerCase(Locale.ROOT).startsWith("image/")) {
                    blocks.add(ContentBlock.ImageBlock.fromBase64(fc.mimeType(), fc.bytes()));
                } else {
                    String label = fc.name() != null ? fc.name() : (fc.uri() != null ? fc.uri() : "attachment");
                    String mime = fc.mimeType() != null ? fc.mimeType() : "application/octet-stream";
                    String ref = fc.uri() != null ? " (" + fc.uri() + ")" : "";
                    blocks.add(new ContentBlock.TextBlock("[File: " + label + " (" + mime + ")" + ref + "]"));
                }
            } else {
                throw new IllegalStateException("Unhandled A2aPart: " + part);
            }
        }
        if (blocks.isEmpty()) {
            throw A2aException.invalidParams("Message must contain at least one non-empty part");
        }
        return new Message.UserMessage(blocks, Map.of());
    }

    @SuppressWarnings("unchecked")
    private static Object parseArgumentsObjectOrRaw(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = A2aJsonRpcCodec.objectMapper().readTree(argumentsJson);
            if (node != null && node.isObject()) {
                return Collections.unmodifiableMap(
                        new LinkedHashMap<>(A2aJsonRpcCodec.objectMapper().convertValue(node, Map.class)));
            }
        } catch (JsonProcessingException ignored) {
            // Fall back to raw string.
        }
        return argumentsJson;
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

    private static AgentCard buildDefaultAgentCard(Builder builder, AgentRuntime runtime) {
        String name = (builder.name != null && !builder.name.isBlank()) ? builder.name : "openhusky-agent";
        String description = builder.description != null ? builder.description : "OpenHusky A2A Agent";
        String version = (builder.version != null && !builder.version.isBlank()) ? builder.version : "1.0.0";
        AgentCapabilities capabilities = builder.capabilities != null
                ? builder.capabilities
                : AgentCapabilities.withStreaming(builder.streaming);

        List<AgentSkill> skills = new ArrayList<>(builder.skills);
        if (skills.isEmpty() && !runtime.tools().isEmpty()) {
            for (AgentTool tool : runtime.tools().values()) {
                skills.add(AgentSkill.of(
                        tool.spec().name(),
                        tool.spec().name(),
                        tool.spec().description()
                ));
            }
        }

        AgentCard.Builder cardBuilder = AgentCard.builder(name)
                .description(description)
                .version(version)
                .capabilities(capabilities)
                .skills(skills)
                .provider(builder.provider);
        if (builder.url != null && !builder.url.isBlank()) {
            cardBuilder.url(builder.url);
            cardBuilder.addInterface(AgentInterface.jsonRpc(builder.url));
        }
        return cardBuilder.build();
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
