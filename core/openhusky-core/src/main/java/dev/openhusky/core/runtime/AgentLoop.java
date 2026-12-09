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
import dev.openhusky.core.tool.AgentTool;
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
 * <p>Combines live steering &amp; follow-up queues with an append-only session log,
 * typed waterfall interceptors, fenced cluster writes, and Archetype B suspended HITL checkpoints.</p>
 */
final class AgentLoop {

    private static final Logger LOG = LoggerFactory.getLogger(AgentLoop.class);

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Supplier<Long> externalMutationVersionSupplier;
    private final ToolInvocationRunner toolRunner;
    private final ToolBatchExecutor toolBatchExecutor;
    private final ControlPlaneBridge controlPlane;
    private final ModelStepExecutor modelStepExecutor;
    private final ApprovalCheckpointRecovery approvalRecovery;

    AgentLoop(AgentRuntime runtime,
              String sessionId,
              Principal principal,
              Supplier<Long> externalMutationVersionSupplier) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.externalMutationVersionSupplier = externalMutationVersionSupplier != null
                ? externalMutationVersionSupplier
                : () -> 0L;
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
        RunWindowState windowState = RunWindowState.load(
                runtime.sessionStore(), sessionId, externalMutationVersionSupplier);
        // Resolve dangling approvals (may throw PendingApprovalConflictException before starting)
        // and self-heal any unclosed AssistantMessage(tool_calls) left by a crashed worker.
        approvalRecovery.handleDanglingApprovalAndCrashRecovery(windowState, runConfig, fencingToken);

        RunExecutionContext ctx = new RunExecutionContext(
                windowState, runConfig, controller, activeRunIdRef, nudgedSinceLastFollowUpPoll,
                drainRequested, fencingToken, inheritedAttributes, emitter);
        return executeRunEnvelope(ctx, structuredTask, (state, signal) ->
                drainFollowUpTurns(state, initialUserMessage, ctx));
    }

    RunResult resumeApproval(RunWindowState windowState,
                             List<SessionEntry> branch,
                             StepProjectionSnapshot stepSnapshot,
                             SessionEntry.PendingApprovalEntry pending,
                             ApprovalDecision decision,
                             EffectiveRunConfig runConfig,
                             AbortSignal.Controller controller,
                             AtomicReference<String> activeRunIdRef,
                             AtomicBoolean nudgedSinceLastFollowUpPoll,
                             BooleanSupplier drainRequested,
                             long fencingToken,
                             Map<String, Object> inheritedAttributes,
                             Consumer<AgentEvent> emitter) {
        RunExecutionContext ctx = new RunExecutionContext(
                windowState, runConfig, controller, activeRunIdRef, nudgedSinceLastFollowUpPoll,
                drainRequested, fencingToken, inheritedAttributes, emitter);
        return executeRunEnvelope(ctx, (StructuredOutputTask<Void>) null, (state, signal) -> {
            state.turnsExecuted = 1;
            int turnIndex = Math.max(1, pending.turnIndex());
            controlPlane.pollAbort(state.runId, ctx.controller());
            signal.throwIfAborted();

            ApprovalCheckpointRecovery.ResumedPendingContext resumed =
                    approvalRecovery.executeResumedPendingTool(
                            state.runId, ctx.windowState(), branch, stepSnapshot, pending, decision,
                            ctx.runConfig(), ctx.controller(), ctx.fencingToken(), ctx.inheritedAttributes(), ctx.emitter());

            ToolBatchExecutor.ToolBatchOutcome remainingOutcome = toolBatchExecutor.continueRemainingBatch(
                    state.runId, ctx.windowState(), turnIndex, pending.stepIndex(), pending.assistantMessageEntryId(),
                    resumed.allOriginalCalls(), pending.remainingToolCalls(), resumed.ledger(), stepSnapshot,
                    ctx.runConfig(), resumed.binding(), controlPlane::drainSteeringMerged,
                    signal, ctx.inheritedAttributes(), ctx.emitter(), ctx.fencingToken());

            BatchCommitDecision commitDecision = commitToolBatchOutcome(
                    state, resumed.allOriginalCalls(), remainingOutcome, 0, ctx);
            if (commitDecision == BatchCommitDecision.STOP_OUTER_LOOP) {
                return;
            }

            if (commitDecision == BatchCommitDecision.END_TURN) {
                emit(ctx.emitter(), new AgentEvent.TurnFinished(
                        sessionId, state.runId, turnIndex, state.lastAssistant, TokenUsage.ZERO, Instant.now()));
                Message.UserMessage nextTurnMessage = ctx.drainRequested().getAsBoolean()
                        ? null
                        : pollNextFollowUpOrInject(state, ctx);
                drainFollowUpTurns(state, nextTurnMessage, ctx);
                return;
            }

            // Re-enter the step loop to finish this turn, then handle any follow-ups
            TurnOutcome resumedTurnOutcome = executeStepsForTurn(state, turnIndex, ctx);
            emit(ctx.emitter(), new AgentEvent.TurnFinished(
                    sessionId, state.runId, turnIndex, state.lastAssistant,
                    resumedTurnOutcome.turnUsage, Instant.now()));

            Message.UserMessage nextTurnMessage =
                    (resumedTurnOutcome.stopOuterLoop || ctx.drainRequested().getAsBoolean())
                            ? null
                            : pollNextFollowUpOrInject(state, ctx);
            drainFollowUpTurns(state, nextTurnMessage, ctx);
        }).runResult();
    }

    @FunctionalInterface
    private interface RunEnvelopeBody<T> {
        void execute(RunLoopState<T> state, AbortSignal signal);
    }

    private <T> StructuredLoopOutcome<T> executeRunEnvelope(RunExecutionContext ctx,
                                                            StructuredOutputTask<T> structuredTask,
                                                            RunEnvelopeBody<T> body) {
        String runId = UUID.randomUUID().toString();
        ctx.activeRunIdRef().set(runId);
        AbortSignal signal = ctx.signal();
        Consumer<AgentEvent> emitter = ctx.emitter();
        Instant runStartedAt = Instant.now();
        long runStartedNanos = System.nanoTime();

        RunLoopState<T> state = new RunLoopState<>(runId, runStartedAt, structuredTask);
        controlPlane.resetSteeringBuffer();

        try {
            Map<String, Map<String, Object>> initialState = ctx.windowState().projection().state();
            emit(emitter, new AgentEvent.RunStarted(sessionId, runId, runStartedAt, initialState));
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
            ctx.activeRunIdRef().compareAndSet(runId, null);
        }
    }

    private <T> void drainFollowUpTurns(RunLoopState<T> state,
                                        Message.UserMessage initialMessage,
                                        RunExecutionContext ctx) {
        AbortSignal signal = ctx.signal();
        Message.UserMessage nextTurnMessage = initialMessage;
        while (nextTurnMessage != null) {
            controlPlane.pollAbort(state.runId, ctx.controller());
            signal.throwIfAborted();
            if (ctx.drainRequested().getAsBoolean()) {
                if (state.turnsExecuted == 0) {
                    state.finalStopReason = StopReason.ABORTED;
                    state.terminationReason = RunTerminationReason.ABORTED;
                    state.abortOutputStoppedAt = Instant.now();
                }
                break;
            }
            state.turnsExecuted++;
            int turnIndex = state.turnsExecuted;
            if (isGenuineHumanUserTurn(nextTurnMessage)) {
                runtime.recordHumanUserTurn(sessionId);
            }
            emit(ctx.emitter(), new AgentEvent.TurnStarted(
                    sessionId, state.runId, turnIndex, nextTurnMessage.plainText(), Instant.now()));
            emitContextInjectedIfApplicable(state, nextTurnMessage, ctx);
            appendMessage(nextTurnMessage, ctx);

            TurnOutcome turnOutcome = executeStepsForTurn(state, turnIndex, ctx);

            emit(ctx.emitter(), new AgentEvent.TurnFinished(
                    sessionId, state.runId, turnIndex, state.lastAssistant, turnOutcome.turnUsage, Instant.now()));

            if (turnOutcome.stopOuterLoop || ctx.drainRequested().getAsBoolean()) {
                nextTurnMessage = null;
            } else if (turnOutcome.prefetchedFollowUp != null) {
                nextTurnMessage = Message.UserMessage.of(turnOutcome.prefetchedFollowUp);
            } else {
                nextTurnMessage = pollNextFollowUpOrInject(state, ctx);
            }
        }
    }

    private <T> TurnOutcome executeStepsForTurn(RunLoopState<T> state,
                                                int turnIndex,
                                                RunExecutionContext ctx) {
        TokenUsage turnUsage = TokenUsage.ZERO;
        int stepInTurn = 0;
        boolean stopOuterLoop = false;
        boolean forceFinalizationNoTools = false;
        String prefetchedFollowUp = null;

        while (true) {
            PreStepDecision preStep = checkPreStepStop(state, ++stepInTurn, ctx);
            if (preStep != PreStepDecision.CONTINUE) {
                stopOuterLoop = preStep == PreStepDecision.STOP_OUTER_LOOP;
                break;
            }
            state.totalSteps++;
            emit(ctx.emitter(), new AgentEvent.StepStarted(sessionId, state.runId, state.totalSteps, Instant.now()));

            // Snapshot (model, client, effort) atomically once for the entire step.
            AgentSession.ModelBinding binding = ctx.runConfig().modelBindingSupplier().get();
            ResponseFormat responseFormat = state.structuredTask != null ? state.structuredTask.responseFormat() : null;
            ModelStepExecutor.ModelStepResult stepResult = modelStepExecutor.executeModelStep(
                    state.runId, state.totalSteps, ctx.windowState(), binding, ctx.runConfig(),
                    forceFinalizationNoTools, responseFormat, ctx.signal(), controlPlane::hasPendingSteering,
                    ctx.inheritedAttributes(), ctx.emitter(), ctx.fencingToken());
            EagerToolDispatcher eagerDispatcher = stepResult.eagerDispatcher();
            try {
                controlPlane.pollAbort(state.runId, ctx.controller());
                ctx.signal().throwIfAborted();
                SessionEntry assistantEntry = recordModelStepOutcome(state, stepResult, eagerDispatcher, ctx);
                if (state.finalStopReason == StopReason.ERROR) {
                    eagerDispatcher = null;
                }
                turnUsage = turnUsage.plus(stepResult.response().usage());

                List<ContentBlock.ToolCallBlock> toolCalls = state.lastAssistant.toolCalls();
                if (toolCalls.isEmpty()) {
                    NoToolCallsDecision decision = handleNoToolCallsBranch(state, eagerDispatcher, stepInTurn, ctx);
                    eagerDispatcher = null;
                    if (decision.continueLoop()) {
                        forceFinalizationNoTools |= decision.forceFinalizationNoTools();
                        continue;
                    }
                    prefetchedFollowUp = decision.prefetchedFollowUp();
                    break;
                }

                ToolBatchExecutor.ToolBatchOutcome batchOutcome = toolBatchExecutor.executeToolBatch(
                        state.runId, ctx.windowState(), turnIndex, state.totalSteps, assistantEntry.id(), toolCalls,
                        stepResult.projectionSnapshot(), ctx.runConfig(), binding, controlPlane::drainSteeringMerged,
                        ctx.signal(), ctx.inheritedAttributes(), ctx.emitter(), ctx.fencingToken(), eagerDispatcher);
                eagerDispatcher = null;
                BatchCommitDecision commitDecision = commitToolBatchOutcome(state, toolCalls, batchOutcome, stepInTurn, ctx);
                if (commitDecision == BatchCommitDecision.STOP_OUTER_LOOP) {
                    stopOuterLoop = true;
                    break;
                }
                if (commitDecision == BatchCommitDecision.END_TURN) {
                    break;
                }
            } finally {
                if (eagerDispatcher != null) {
                    eagerDispatcher.cancelAndDiscard();
                }
            }
        }

        return new TurnOutcome(turnUsage, stopOuterLoop, prefetchedFollowUp);
    }

    private PreStepDecision checkPreStepStop(RunLoopState<?> state,
                                             int stepInTurn,
                                             RunExecutionContext ctx) {
        controlPlane.pollAbort(state.runId, ctx.controller());
        ctx.signal().throwIfAborted();
        if (ctx.drainRequested().getAsBoolean()) {
            state.finalStopReason = StopReason.ABORTED;
            state.terminationReason = RunTerminationReason.ABORTED;
            state.abortOutputStoppedAt = Instant.now();
            return PreStepDecision.STOP_OUTER_LOOP;
        }
        RunTerminationReason budgetStop = checkBudgetExhausted(state.totalUsage, state.runStartedAt, ctx.runConfig());
        if (budgetStop != null) {
            state.finalStopReason = StopReason.MAX_TOKENS;
            state.terminationReason = budgetStop;
            return PreStepDecision.STOP_OUTER_LOOP;
        }
        if (stepInTurn > ctx.runConfig().maxStepsPerTurn()) {
            state.finalStopReason = StopReason.MAX_TOKENS;
            state.terminationReason = RunTerminationReason.MAX_STEPS;
            return PreStepDecision.STOP_TURN;
        }
        return PreStepDecision.CONTINUE;
    }

    private SessionEntry recordModelStepOutcome(RunLoopState<?> state,
                                                ModelStepExecutor.ModelStepResult stepResult,
                                                EagerToolDispatcher eagerDispatcher,
                                                RunExecutionContext ctx) {
        ChatResponse response = stepResult.response();
        state.lastAssistant = response.message();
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
        }
        SessionEntry assistantEntry = appendMessage(state.lastAssistant, ctx);
        emit(ctx.emitter(), new AgentEvent.StepFinished(
                sessionId, state.runId, state.totalSteps, response.usage(),
                stepResult.ttftMs(), stepResult.generationMs(), stepResult.totalMs(), Instant.now()));
        return assistantEntry;
    }

    private <T> NoToolCallsDecision handleNoToolCallsBranch(RunLoopState<T> state,
                                                            EagerToolDispatcher eagerDispatcher,
                                                            int stepInTurn,
                                                            RunExecutionContext ctx) {
        if (eagerDispatcher != null) {
            eagerDispatcher.cancelAndDiscard();
        }
        controlPlane.pollAbort(state.runId, ctx.controller());
        ctx.signal().throwIfAborted();
        String lateSteering = controlPlane.drainSteeringMerged();
        if (lateSteering != null) {
            emit(ctx.emitter(), new AgentEvent.SteeringApplied(
                    sessionId, state.runId, lateSteering, 0, Instant.now()));
            appendMessage(Message.UserMessage.of(lateSteering, Map.of("steering", true)), ctx);
            return NoToolCallsDecision.CONTINUE;
        }
        if (state.structuredTask != null) {
            return tryDecodeOrRetryStructuredOutput(state, ctx);
        }
        if (canDrainMidTurnInject(state, stepInTurn, ctx)) {
            ControlPlaneBridge.InjectedBatch batch = controlPlane.drainInjectMerged();
            if (batch != null) {
                emit(ctx.emitter(), new AgentEvent.ContextInjected(
                        sessionId, state.runId, batch.primarySource(), batch.preview(), batch.count(), Instant.now()));
                appendMessage(batch.toUserMessage(), ctx);
                return NoToolCallsDecision.CONTINUE;
            }
        }
        return NoToolCallsDecision.BREAK;
    }

    private <T> NoToolCallsDecision tryDecodeOrRetryStructuredOutput(RunLoopState<T> state,
                                                                     RunExecutionContext ctx) {
        Optional<RunControlPlane.Command.FollowUp> fu = controlPlane.pollFollowUp();
        if (fu.isPresent()) {
            return new NoToolCallsDecision(false, false, fu.get().text());
        }
        try {
            state.structuredValue = state.structuredTask.decode(state.lastAssistant.plainText());
            state.hasStructuredValue = true;
            state.structuredError = null;
            return NoToolCallsDecision.BREAK;
        } catch (RuntimeException validationEx) {
            state.structuredError = validationEx;
            if (state.finalStopReason != StopReason.MAX_TOKENS
                    && state.validationRetriesUsed < state.structuredTask.maxValidationRetries()) {
                state.validationRetriesUsed++;
                appendMessage(Message.UserMessage.of(
                        buildStructuredRetryPrompt(validationEx),
                        Map.of("structuredOutputRetry", true)), ctx);
                return NoToolCallsDecision.RETRY_FINALIZATION;
            }
            return NoToolCallsDecision.BREAK;
        }
    }

    private BatchCommitDecision commitToolBatchOutcome(RunLoopState<?> state,
                                                       List<ContentBlock.ToolCallBlock> allCalls,
                                                       ToolBatchExecutor.ToolBatchOutcome batchOutcome,
                                                       int stepInTurn,
                                                       RunExecutionContext ctx) {
        if (batchOutcome.suspendedApproval() != null) {
            state.finalStopReason = StopReason.TOOL_USE;
            state.terminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
            state.pendingApprovalInfo = batchOutcome.suspendedApproval();
            return BatchCommitDecision.STOP_OUTER_LOOP;
        }
        appendMessage(
                new Message.ToolMessage(List.copyOf(batchOutcome.results()), batchOutcome.metadata()),
                ctx);
        controlPlane.pollAbort(state.runId, ctx.controller());
        ctx.signal().throwIfAborted();

        if (batchOutcome.steeringText() != null) {
            emit(ctx.emitter(), new AgentEvent.SteeringApplied(
                    sessionId, state.runId, batchOutcome.steeringText(),
                    batchOutcome.skippedCount(), Instant.now()));
            appendMessage(
                    Message.UserMessage.of(batchOutcome.steeringText(), Map.of("steering", true)),
                    ctx);
            return BatchCommitDecision.CONTINUE;
        }
        if (shouldEndTurnAfterBatch(state, allCalls, batchOutcome)) {
            state.finalStopReason = StopReason.END_TURN;
            state.terminationReason = RunTerminationReason.COMPLETED;
            return BatchCommitDecision.END_TURN;
        }
        if (canDrainMidTurnInject(state, stepInTurn, ctx)) {
            ControlPlaneBridge.InjectedBatch batch = controlPlane.drainInjectMerged();
            if (batch != null) {
                emit(ctx.emitter(), new AgentEvent.ContextInjected(
                        sessionId, state.runId, batch.primarySource(), batch.preview(), batch.count(), Instant.now()));
                appendMessage(batch.toUserMessage(), ctx);
                return BatchCommitDecision.CONTINUE;
            }
        }
        return BatchCommitDecision.CONTINUE;
    }

    private boolean canDrainMidTurnInject(RunLoopState<?> state, int stepInTurn, RunExecutionContext ctx) {
        if (state.structuredTask != null || ctx.drainRequested().getAsBoolean()) {
            return false;
        }
        if (checkBudgetExhausted(state.totalUsage, state.runStartedAt, ctx.runConfig()) != null) {
            return false;
        }
        return stepInTurn < ctx.runConfig().maxStepsPerTurn();
    }

    private Message.UserMessage pollNextFollowUpOrInject(RunLoopState<?> state, RunExecutionContext ctx) {
        Message.UserMessage followUp = controlPlane.pollNextFollowUp(ctx.nudgedSinceLastFollowUpPoll());
        if (followUp != null) {
            return followUp;
        }
        if (state.structuredTask == null) {
            ControlPlaneBridge.InjectedBatch batch = controlPlane.drainInjectMerged();
            if (batch != null) {
                return batch.toUserMessage();
            }
        }
        return null;
    }

    private static boolean isGenuineHumanUserTurn(Message.UserMessage userMessage) {
        if (userMessage == null) {
            return false;
        }
        Map<String, Object> meta = userMessage.metadata();
        if (meta == null || meta.isEmpty()) {
            return true;
        }
        return !Boolean.TRUE.equals(meta.get(ControlPlaneBridge.META_INJECTED))
                && !Boolean.TRUE.equals(meta.get("steering"))
                && !Boolean.TRUE.equals(meta.get("structuredOutputRetry"));
    }

    private void emitContextInjectedIfApplicable(RunLoopState<?> state,
                                                 Message.UserMessage userMessage,
                                                 RunExecutionContext ctx) {
        if (userMessage == null || userMessage.metadata().isEmpty()) {
            return;
        }
        if (!Boolean.TRUE.equals(userMessage.metadata().get(ControlPlaneBridge.META_INJECTED))) {
            return;
        }
        Object srcObj = userMessage.metadata().get(ControlPlaneBridge.META_INJECT_SOURCE);
        String source = srcObj != null ? String.valueOf(srcObj) : "EXTERNAL";
        int count = 1;
        Object countObj = userMessage.metadata().get(ControlPlaneBridge.META_INJECT_COUNT);
        if (countObj instanceof Number num) {
            count = Math.max(1, num.intValue());
        }
        emit(ctx.emitter(), new AgentEvent.ContextInjected(
                sessionId, state.runId, source, ControlPlaneBridge.textPreview(userMessage.plainText()), count, Instant.now()));
    }

    private boolean shouldEndTurnAfterBatch(RunLoopState<?> state,
                                            List<ContentBlock.ToolCallBlock> allCalls,
                                            ToolBatchExecutor.ToolBatchOutcome batchOutcome) {
        if (state.structuredTask != null || batchOutcome.skippedCount() > 0) {
            return false;
        }
        if (allCalls == null || allCalls.isEmpty()
                || batchOutcome.results() == null
                || batchOutcome.results().size() != allCalls.size()) {
            return false;
        }
        for (ContentBlock.ToolResultBlock result : batchOutcome.results()) {
            if (result == null || result.isError()) {
                return false;
            }
        }
        for (ContentBlock.ToolCallBlock call : allCalls) {
            AgentTool tool = runtime.tools().get(call.name());
            if (tool == null || !tool.endsTurnOnSuccess()) {
                return false;
            }
        }
        return true;
    }

    private SessionEntry appendMessage(Message message, RunExecutionContext ctx) {
        return ctx.windowState().appendFenced(ctx.fencingToken(), parentId ->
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

    private record RunExecutionContext(
            RunWindowState windowState,
            EffectiveRunConfig runConfig,
            AbortSignal.Controller controller,
            AtomicReference<String> activeRunIdRef,
            AtomicBoolean nudgedSinceLastFollowUpPoll,
            BooleanSupplier drainRequested,
            long fencingToken,
            Map<String, Object> inheritedAttributes,
            Consumer<AgentEvent> emitter
    ) {
        AbortSignal signal() {
            return controller.signal();
        }
    }

    private enum PreStepDecision {
        CONTINUE,
        STOP_TURN,
        STOP_OUTER_LOOP
    }

    private enum BatchCommitDecision {
        CONTINUE,
        END_TURN,
        STOP_OUTER_LOOP
    }

    private record NoToolCallsDecision(
            boolean continueLoop,
            boolean forceFinalizationNoTools,
            String prefetchedFollowUp
    ) {
        static final NoToolCallsDecision BREAK = new NoToolCallsDecision(false, false, null);
        static final NoToolCallsDecision CONTINUE = new NoToolCallsDecision(true, false, null);
        static final NoToolCallsDecision RETRY_FINALIZATION = new NoToolCallsDecision(true, true, null);
    }

    private record TurnOutcome(TokenUsage turnUsage, boolean stopOuterLoop, String prefetchedFollowUp) {}
}
