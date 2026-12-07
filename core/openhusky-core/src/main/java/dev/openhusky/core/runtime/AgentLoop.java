package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Pure Java 17+ / Virtual-Thread Agent Loop.
 *
 * <p>Combines pi-agent-core's Steering &amp; Follow-up queues with dsh's append-only session log,
 * typed waterfall interceptors, fenced cluster writes, and Archetype B suspended HITL checkpoints.</p>
 */
final class AgentLoop {

    private static final Logger LOG = LoggerFactory.getLogger(AgentLoop.class);

    private final AgentRuntime runtime;
    private final String sessionId;
    private final ToolInvocationRunner toolRunner;
    private final ToolBatchExecutor toolBatchExecutor;
    private final ControlPlaneBridge controlPlane;
    private final ModelStepExecutor modelStepExecutor;
    private final ApprovalCheckpointRecovery approvalRecovery;

    AgentLoop(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.toolRunner = new ToolInvocationRunner(runtime, sessionId, principal);
        this.toolBatchExecutor = new ToolBatchExecutor(runtime, sessionId, principal, toolRunner);
        this.controlPlane = new ControlPlaneBridge(runtime, sessionId);
        this.modelStepExecutor = new ModelStepExecutor(runtime, sessionId, principal, toolRunner);
        this.approvalRecovery = new ApprovalCheckpointRecovery(
                runtime, sessionId, toolRunner, toolBatchExecutor, controlPlane);
    }

    void clearSessionApprovedTools() {
        toolRunner.clearSessionApprovedTools();
    }

    record StructuredOutputTask<T>(
            StructuredOutputCodec<T> codec,
            int maxValidationRetries
    ) {
        ResponseFormat responseFormat() {
            return codec.responseFormat();
        }

        T decode(String rawText) {
            return codec.decode(rawText);
        }
    }

    record StructuredLoopOutcome<T>(
            RunResult runResult,
            T value,
            boolean hasValue,
            Throwable validationError
    ) {}

    RunResult run(Message.UserMessage initialUserMessage,
                  EffectiveRunConfig runConfig,
                  AbortSignal.Controller controller,
                  AtomicReference<String> activeRunIdRef,
                  AtomicBoolean nudgedSinceLastFollowUpPoll,
                  BooleanSupplier drainRequested,
                  long fencingToken,
                  Map<String, Object> inheritedAttributes,
                  Consumer<AgentEvent> emitter) {
        return runInternal(initialUserMessage, runConfig, controller, activeRunIdRef,
                nudgedSinceLastFollowUpPoll, drainRequested, fencingToken,
                inheritedAttributes, emitter, null).runResult();
    }

    <T> StructuredLoopOutcome<T> runStructured(Message.UserMessage initialUserMessage,
                                               EffectiveRunConfig runConfig,
                                               AbortSignal.Controller controller,
                                               AtomicReference<String> activeRunIdRef,
                                               AtomicBoolean nudgedSinceLastFollowUpPoll,
                                               BooleanSupplier drainRequested,
                                               long fencingToken,
                                               Map<String, Object> inheritedAttributes,
                                               Consumer<AgentEvent> emitter,
                                               StructuredOutputTask<T> structuredTask) {
        return runInternal(initialUserMessage, runConfig, controller, activeRunIdRef,
                nudgedSinceLastFollowUpPoll, drainRequested, fencingToken,
                inheritedAttributes, emitter, structuredTask);
    }

    private <T> StructuredLoopOutcome<T> runInternal(Message.UserMessage initialUserMessage,
                                                     EffectiveRunConfig runConfig,
                                                     AbortSignal.Controller controller,
                                                     AtomicReference<String> activeRunIdRef,
                                                     AtomicBoolean nudgedSinceLastFollowUpPoll,
                                                     BooleanSupplier drainRequested,
                                                     long fencingToken,
                                                     Map<String, Object> inheritedAttributes,
                                                     Consumer<AgentEvent> emitter,
                                                     StructuredOutputTask<T> structuredTask) {
        // Resolve dangling approvals (may throw PendingApprovalConflictException before starting)
        // and self-heal any unclosed AssistantMessage(tool_calls) left by a crashed worker.
        approvalRecovery.handleDanglingApprovalAndCrashRecovery(runConfig, fencingToken);

        return executeRunEnvelope(controller, activeRunIdRef, emitter, structuredTask, (state, signal) ->
                drainFollowUpTurns(
                        state, initialUserMessage, runConfig, controller, nudgedSinceLastFollowUpPoll,
                        drainRequested, fencingToken, inheritedAttributes, emitter));
    }

    RunResult resumeApproval(SessionEntry.PendingApprovalEntry pending,
                             ApprovalDecision decision,
                             EffectiveRunConfig runConfig,
                             AbortSignal.Controller controller,
                             AtomicReference<String> activeRunIdRef,
                             AtomicBoolean nudgedSinceLastFollowUpPoll,
                             BooleanSupplier drainRequested,
                             long fencingToken,
                             Map<String, Object> inheritedAttributes,
                             Consumer<AgentEvent> emitter) {
        return executeRunEnvelope(controller, activeRunIdRef, emitter, (StructuredOutputTask<Void>) null,
                (state, signal) -> {
                    state.turnsExecuted = 1;
                    int turnIndex = Math.max(1, pending.turnIndex());
                    controlPlane.pollAbort(state.runId, controller);
                    signal.throwIfAborted();

                    ApprovalCheckpointRecovery.ResumedPendingContext resumed =
                            approvalRecovery.executeResumedPendingTool(
                                    state.runId, pending, decision, runConfig, controller,
                                    fencingToken, inheritedAttributes, emitter);

                    ToolBatchExecutor.ToolBatchOutcome remainingOutcome = toolBatchExecutor.continueRemainingBatch(
                            state.runId, turnIndex, pending.stepIndex(), pending.assistantMessageEntryId(),
                            resumed.allOriginalCalls(), pending.remainingToolCalls(), resumed.ledger(),
                            runConfig, resumed.binding(), controlPlane::drainSteeringMerged,
                            signal, inheritedAttributes, emitter, fencingToken);

                    if (remainingOutcome.suspendedApproval() != null) {
                        state.finalStopReason = StopReason.TOOL_USE;
                        state.terminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
                        state.pendingApprovalInfo = remainingOutcome.suspendedApproval();
                        return;
                    }

                    appendMessage(new Message.ToolMessage(
                            List.copyOf(remainingOutcome.results()), remainingOutcome.metadata()), fencingToken);
                    controlPlane.pollAbort(state.runId, controller);
                    signal.throwIfAborted();

                    if (remainingOutcome.steeringText() != null) {
                        emit(emitter, new AgentEvent.SteeringApplied(
                                sessionId, state.runId, remainingOutcome.steeringText(),
                                remainingOutcome.skippedCount(), Instant.now()));
                        appendMessage(
                                Message.UserMessage.of(remainingOutcome.steeringText(), Map.of("steering", true)),
                                fencingToken);
                    }

                    // Re-enter the step loop to finish this turn, then handle any follow-ups
                    TurnOutcome resumedTurnOutcome = executeStepsForTurn(
                            state, turnIndex, runConfig, controller, drainRequested,
                            fencingToken, inheritedAttributes, emitter);
                    emit(emitter, new AgentEvent.TurnFinished(
                            sessionId, state.runId, turnIndex, state.lastAssistant,
                            resumedTurnOutcome.turnUsage, Instant.now()));

                    Message.UserMessage nextTurnMessage =
                            (resumedTurnOutcome.stopOuterLoop || drainRequested.getAsBoolean())
                                    ? null
                                    : controlPlane.pollNextFollowUp(nudgedSinceLastFollowUpPoll);
                    drainFollowUpTurns(
                            state, nextTurnMessage, runConfig, controller, nudgedSinceLastFollowUpPoll,
                            drainRequested, fencingToken, inheritedAttributes, emitter);
                }).runResult();
    }

    @FunctionalInterface
    private interface RunEnvelopeBody<T> {
        void execute(RunLoopState<T> state, AbortSignal signal);
    }

    private <T> StructuredLoopOutcome<T> executeRunEnvelope(AbortSignal.Controller controller,
                                                            AtomicReference<String> activeRunIdRef,
                                                            Consumer<AgentEvent> emitter,
                                                            StructuredOutputTask<T> structuredTask,
                                                            RunEnvelopeBody<T> body) {
        String runId = UUID.randomUUID().toString();
        activeRunIdRef.set(runId);
        AbortSignal signal = controller.signal();
        Instant runStartedAt = Instant.now();
        long runStartedNanos = System.nanoTime();

        RunLoopState<T> state = new RunLoopState<>(runId, runStartedAt, structuredTask);
        controlPlane.resetSteeringBuffer();

        try {
            emit(emitter, new AgentEvent.RunStarted(sessionId, runId, runStartedAt));
            body.execute(state, signal);

            controlPlane.drainTrailingAborts(runId);
            CancelTiming cancelTiming = state.terminationReason == RunTerminationReason.ABORTED
                    ? buildCancelTiming(signal, state.abortOutputStoppedAt)
                    : null;
            long durationMs = AbortableTaskExecutor.elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, state.finalStopReason, state.terminationReason,
                    state.totalUsage, durationMs, cancelTiming, Instant.now()));
            RunResult runResult = new RunResult(
                    sessionId, runId, state.lastAssistant, state.finalStopReason, state.terminationReason,
                    state.totalUsage, state.turnsExecuted, state.totalSteps, durationMs,
                    state.pendingApprovalInfo, cancelTiming);
            return new StructuredLoopOutcome<>(
                    runResult, state.structuredValue, state.hasStructuredValue, state.structuredError);
        } catch (AbortSignal.AbortedException aborted) {
            Instant outputStoppedAt = Instant.now();
            controlPlane.clearQueuedCommandsOnAbort(runId);
            CancelTiming cancelTiming = buildCancelTiming(signal, outputStoppedAt);
            long durationMs = AbortableTaskExecutor.elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ABORTED, RunTerminationReason.ABORTED,
                    state.totalUsage, durationMs, cancelTiming, Instant.now()));
            RunResult abortedResult = new RunResult(
                    sessionId, runId, state.lastAssistant, StopReason.ABORTED, RunTerminationReason.ABORTED,
                    state.totalUsage, state.turnsExecuted, state.totalSteps, durationMs, null, cancelTiming);
            return new StructuredLoopOutcome<>(abortedResult, null, false, aborted);
        } catch (Exception ex) {
            controlPlane.drainTrailingAborts(runId);
            long durationMs = AbortableTaskExecutor.elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunError(sessionId, runId, ex.getMessage(), ex, Instant.now()));
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ERROR, RunTerminationReason.ERROR,
                    state.totalUsage, durationMs, null, Instant.now()));
            throw ex;
        } finally {
            controlPlane.resetSteeringBuffer();
            activeRunIdRef.compareAndSet(runId, null);
        }
    }

    private <T> void drainFollowUpTurns(RunLoopState<T> state,
                                        Message.UserMessage initialMessage,
                                        EffectiveRunConfig runConfig,
                                        AbortSignal.Controller controller,
                                        AtomicBoolean nudgedSinceLastFollowUpPoll,
                                        BooleanSupplier drainRequested,
                                        long fencingToken,
                                        Map<String, Object> inheritedAttributes,
                                        Consumer<AgentEvent> emitter) {
        AbortSignal signal = controller.signal();
        Message.UserMessage nextTurnMessage = initialMessage;
        while (nextTurnMessage != null) {
            controlPlane.pollAbort(state.runId, controller);
            signal.throwIfAborted();
            if (drainRequested.getAsBoolean()) {
                if (state.turnsExecuted == 0) {
                    state.finalStopReason = StopReason.ABORTED;
                    state.terminationReason = RunTerminationReason.ABORTED;
                    state.abortOutputStoppedAt = Instant.now();
                }
                break;
            }
            state.turnsExecuted++;
            int turnIndex = state.turnsExecuted;
            emit(emitter, new AgentEvent.TurnStarted(
                    sessionId, state.runId, turnIndex, nextTurnMessage.plainText(), Instant.now()));
            appendMessage(nextTurnMessage, fencingToken);

            TurnOutcome turnOutcome = executeStepsForTurn(
                    state, turnIndex, runConfig, controller, drainRequested,
                    fencingToken, inheritedAttributes, emitter);

            emit(emitter, new AgentEvent.TurnFinished(
                    sessionId, state.runId, turnIndex, state.lastAssistant, turnOutcome.turnUsage, Instant.now()));

            if (turnOutcome.stopOuterLoop || drainRequested.getAsBoolean()) {
                nextTurnMessage = null;
            } else if (turnOutcome.prefetchedFollowUp != null) {
                nextTurnMessage = Message.UserMessage.of(turnOutcome.prefetchedFollowUp);
            } else {
                nextTurnMessage = controlPlane.pollNextFollowUp(nudgedSinceLastFollowUpPoll);
            }
        }
    }

    private <T> TurnOutcome executeStepsForTurn(RunLoopState<T> state,
                                                int turnIndex,
                                                EffectiveRunConfig runConfig,
                                                AbortSignal.Controller controller,
                                                BooleanSupplier drainRequested,
                                                long fencingToken,
                                                Map<String, Object> inheritedAttributes,
                                                Consumer<AgentEvent> emitter) {
        AbortSignal signal = controller.signal();
        TokenUsage turnUsage = TokenUsage.ZERO;
        int stepInTurn = 0;
        boolean stopOuterLoop = false;
        boolean forceFinalizationNoTools = false;
        String prefetchedFollowUp = null;

        while (true) {
            controlPlane.pollAbort(state.runId, controller);
            signal.throwIfAborted();
            if (drainRequested.getAsBoolean()) {
                state.finalStopReason = StopReason.ABORTED;
                state.terminationReason = RunTerminationReason.ABORTED;
                state.abortOutputStoppedAt = Instant.now();
                stopOuterLoop = true;
                break;
            }
            stepInTurn++;
            RunTerminationReason budgetStop = checkBudgetExhausted(state.totalUsage, state.runStartedAt, runConfig);
            if (budgetStop != null) {
                state.finalStopReason = StopReason.MAX_TOKENS;
                state.terminationReason = budgetStop;
                stopOuterLoop = true;
                break;
            }
            if (stepInTurn > runConfig.maxStepsPerTurn()) {
                state.finalStopReason = StopReason.MAX_TOKENS;
                state.terminationReason = RunTerminationReason.MAX_STEPS;
                break;
            }
            state.totalSteps++;

            emit(emitter, new AgentEvent.StepStarted(sessionId, state.runId, state.totalSteps, Instant.now()));

            // Snapshot (model, client, effort) atomically once for the entire step.
            AgentSession.ModelBinding binding = runConfig.modelBindingSupplier().get();
            ResponseFormat responseFormat = state.structuredTask != null ? state.structuredTask.responseFormat() : null;
            ModelStepExecutor.ModelStepResult stepResult = modelStepExecutor.executeModelStep(
                    state.runId, state.totalSteps, binding, runConfig,
                    forceFinalizationNoTools, responseFormat, signal,
                    controlPlane::hasPendingSteering, inheritedAttributes, emitter, fencingToken);
            EagerToolDispatcher eagerDispatcher = stepResult.eagerDispatcher();
            try {
                controlPlane.pollAbort(state.runId, controller);
                signal.throwIfAborted();

                ChatResponse response = stepResult.response();
                state.lastAssistant = response.message();
                turnUsage = turnUsage.plus(response.usage());
                state.totalUsage = state.totalUsage.plus(response.usage());
                state.finalStopReason = response.stopReason();
                if (stepResult.doomLoopBroken()) {
                    state.terminationReason = RunTerminationReason.NO_PROGRESS;
                } else {
                    state.terminationReason = state.finalStopReason == StopReason.MAX_TOKENS
                            ? RunTerminationReason.MODEL_MAX_TOKENS
                            : RunTerminationReason.COMPLETED;
                }
                if (state.finalStopReason == StopReason.ERROR && eagerDispatcher != null) {
                    eagerDispatcher.cancelAndDiscard();
                    eagerDispatcher = null;
                }
                SessionEntry assistantEntry = appendMessage(state.lastAssistant, fencingToken);
                emit(emitter, new AgentEvent.StepFinished(
                        sessionId, state.runId, state.totalSteps, response.usage(),
                        stepResult.ttftMs(), stepResult.generationMs(), stepResult.totalMs(), Instant.now()));

                List<ContentBlock.ToolCallBlock> toolCalls = state.lastAssistant.toolCalls();
                if (toolCalls.isEmpty()) {
                    if (eagerDispatcher != null) {
                        eagerDispatcher.cancelAndDiscard();
                        eagerDispatcher = null;
                    }
                    controlPlane.pollAbort(state.runId, controller);
                    signal.throwIfAborted();
                    String lateSteering = controlPlane.drainSteeringMerged();
                    if (lateSteering != null) {
                        emit(emitter, new AgentEvent.SteeringApplied(
                                sessionId, state.runId, lateSteering, 0, Instant.now()));
                        appendMessage(Message.UserMessage.of(lateSteering, Map.of("steering", true)), fencingToken);
                        continue;
                    }
                    if (state.structuredTask != null) {
                        Optional<RunControlPlane.Command.FollowUp> fu = controlPlane.pollFollowUp();
                        if (fu.isPresent()) {
                            prefetchedFollowUp = fu.get().text();
                            break;
                        }
                        try {
                            state.structuredValue = state.structuredTask.decode(state.lastAssistant.plainText());
                            state.hasStructuredValue = true;
                            state.structuredError = null;
                            break;
                        } catch (RuntimeException validationEx) {
                            state.structuredError = validationEx;
                            if (state.finalStopReason != StopReason.MAX_TOKENS
                                    && state.validationRetriesUsed < state.structuredTask.maxValidationRetries()) {
                                state.validationRetriesUsed++;
                                forceFinalizationNoTools = true;
                                appendMessage(Message.UserMessage.of(
                                        buildStructuredRetryPrompt(validationEx),
                                        Map.of("structuredOutputRetry", true)), fencingToken);
                                continue;
                            }
                        }
                    }
                    break;
                }

                ToolBatchExecutor.ToolBatchOutcome batchOutcome = toolBatchExecutor.executeToolBatch(
                        state.runId, turnIndex, state.totalSteps, assistantEntry.id(), toolCalls,
                        runConfig, binding, controlPlane::drainSteeringMerged, signal,
                        inheritedAttributes, emitter, fencingToken, eagerDispatcher);
                eagerDispatcher = null;

                if (batchOutcome.suspendedApproval() != null) {
                    state.finalStopReason = StopReason.TOOL_USE;
                    state.terminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
                    state.pendingApprovalInfo = batchOutcome.suspendedApproval();
                    stopOuterLoop = true;
                    break;
                }

                appendMessage(
                        new Message.ToolMessage(List.copyOf(batchOutcome.results()), batchOutcome.metadata()),
                        fencingToken);
                controlPlane.pollAbort(state.runId, controller);
                signal.throwIfAborted();

                if (batchOutcome.steeringText() != null) {
                    emit(emitter, new AgentEvent.SteeringApplied(
                            sessionId, state.runId, batchOutcome.steeringText(),
                            batchOutcome.skippedCount(), Instant.now()));
                    appendMessage(
                            Message.UserMessage.of(batchOutcome.steeringText(), Map.of("steering", true)),
                            fencingToken);
                }
            } finally {
                if (eagerDispatcher != null) {
                    eagerDispatcher.cancelAndDiscard();
                }
            }
        }

        return new TurnOutcome(turnUsage, stopOuterLoop, prefetchedFollowUp);
    }

    private SessionEntry appendMessage(Message message, long fencingToken) {
        return runtime.sessionStore().appendToLeafFenced(sessionId, fencingToken, parentId ->
                new SessionEntry.MessageEntry(UUID.randomUUID().toString(), parentId, Instant.now(), message));
    }

    private static CancelTiming buildCancelTiming(AbortSignal signal, Instant outputStoppedAt) {
        Instant stopped = outputStoppedAt != null ? outputStoppedAt : Instant.now();
        Instant accepted = signal.abortedAt().orElse(stopped);
        if (stopped.isBefore(accepted)) {
            stopped = accepted;
        }
        Instant cleanupCompleted = Instant.now();
        if (cleanupCompleted.isBefore(stopped)) {
            cleanupCompleted = stopped;
        }
        return new CancelTiming(accepted, stopped, cleanupCompleted);
    }

    private static String buildStructuredRetryPrompt(RuntimeException validationEx) {
        String reason = validationEx.getMessage() != null
                ? validationEx.getMessage()
                : validationEx.getClass().getSimpleName();
        if (reason.length() > 500) {
            reason = reason.substring(0, 500);
        }
        return "Your previous response did not match the required JSON schema: " + reason
                + "\nRespond ONLY with valid JSON matching the schema. Do not include markdown fences or commentary.";
    }

    private static RunTerminationReason checkBudgetExhausted(TokenUsage totalUsage,
                                                             Instant runStartedAt,
                                                             EffectiveRunConfig runConfig) {
        if (runConfig.maxTotalTokensPerRun() > 0 && totalUsage.totalTokens() >= runConfig.maxTotalTokensPerRun()) {
            return RunTerminationReason.TOKEN_BUDGET_EXHAUSTED;
        }
        Duration maxDuration = runConfig.maxRunDuration();
        if (maxDuration != null && !maxDuration.isZero() && !maxDuration.isNegative()
                && Duration.between(runStartedAt, Instant.now()).compareTo(maxDuration) >= 0) {
            return RunTerminationReason.DURATION_BUDGET_EXHAUSTED;
        }
        return null;
    }

    static void emit(Consumer<AgentEvent> emitter, AgentEvent event) {
        if (emitter != null) {
            try {
                emitter.accept(event);
            } catch (RuntimeException ex) {
                LOG.warn("Event emitter threw exception while handling {}: {}",
                        event.getClass().getSimpleName(), ex.getMessage(), ex);
            }
        }
    }

    static AgentSession.PolicyState effectivePolicyState(AgentRuntime runtime,
                                                         Supplier<AgentSession.PolicyState> policyStateSupplier) {
        AgentSession.PolicyState state = policyStateSupplier != null ? policyStateSupplier.get() : null;
        return state != null ? state : new AgentSession.PolicyState(0L, runtime.permissionPolicy(), false);
    }

    private static final class RunLoopState<T> {
        final String runId;
        final Instant runStartedAt;
        final StructuredOutputTask<T> structuredTask;
        TokenUsage totalUsage = TokenUsage.ZERO;
        Message.AssistantMessage lastAssistant;
        StopReason finalStopReason = StopReason.END_TURN;
        RunTerminationReason terminationReason = RunTerminationReason.COMPLETED;
        int turnsExecuted;
        int totalSteps;
        int validationRetriesUsed;
        T structuredValue;
        boolean hasStructuredValue;
        Throwable structuredError;
        PendingApprovalInfo pendingApprovalInfo;
        Instant abortOutputStoppedAt;

        RunLoopState(String runId, Instant runStartedAt, StructuredOutputTask<T> structuredTask) {
            this.runId = runId;
            this.runStartedAt = runStartedAt;
            this.structuredTask = structuredTask;
        }
    }

    private record TurnOutcome(TokenUsage turnUsage, boolean stopOuterLoop, String prefetchedFollowUp) {}
}
