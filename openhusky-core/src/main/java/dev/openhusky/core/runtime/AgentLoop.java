package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.ContextOverflowException;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
    private final Principal principal;
    private final ToolInvocationRunner toolRunner;
    private final ToolBatchExecutor toolBatchExecutor;

    AgentLoop(AgentRuntime runtime, String sessionId, Principal principal) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
        this.toolRunner = new ToolInvocationRunner(runtime, sessionId, principal);
        this.toolBatchExecutor = new ToolBatchExecutor(runtime, sessionId, principal, toolRunner);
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
        handleDanglingApprovalAndCrashRecovery(runConfig, fencingToken);

        String runId = UUID.randomUUID().toString();
        activeRunIdRef.set(runId);
        AbortSignal signal = controller.signal();
        Instant runStartedAt = Instant.now();
        long runStartedNanos = System.nanoTime();

        RunLoopState<T> state = new RunLoopState<>(runId, runStartedAt, structuredTask);
        Message.UserMessage nextTurnMessage = initialUserMessage;

        try {
            emit(emitter, new AgentEvent.RunStarted(sessionId, runId, runStartedAt));

            while (nextTurnMessage != null) {
                pollControlPlaneAbort(runId, controller);
                signal.throwIfAborted();
                if (drainRequested.getAsBoolean()) {
                    if (state.turnsExecuted == 0) {
                        state.finalStopReason = StopReason.ABORTED;
                        state.terminationReason = RunTerminationReason.ABORTED;
                    }
                    break;
                }
                state.turnsExecuted++;
                int turnIndex = state.turnsExecuted;
                emit(emitter, new AgentEvent.TurnStarted(sessionId, runId, turnIndex, nextTurnMessage.plainText(), Instant.now()));
                appendMessage(nextTurnMessage, fencingToken);

                TurnOutcome turnOutcome = executeStepsForTurn(
                        state, turnIndex, runConfig, controller, drainRequested,
                        fencingToken, inheritedAttributes, emitter);

                emit(emitter, new AgentEvent.TurnFinished(
                        sessionId, runId, turnIndex, state.lastAssistant, turnOutcome.turnUsage, Instant.now()));

                if (turnOutcome.stopOuterLoop || drainRequested.getAsBoolean()) {
                    nextTurnMessage = null;
                } else if (turnOutcome.prefetchedFollowUp != null) {
                    nextTurnMessage = Message.UserMessage.of(turnOutcome.prefetchedFollowUp);
                } else {
                    nextTurnMessage = pollNextFollowUp(nudgedSinceLastFollowUpPoll);
                }
            }

            drainTrailingAborts(runId);
            long durationMs = elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, state.finalStopReason, state.terminationReason,
                    state.totalUsage, durationMs, Instant.now()));
            RunResult runResult = new RunResult(
                    sessionId, runId, state.lastAssistant, state.finalStopReason, state.terminationReason,
                    state.totalUsage, state.turnsExecuted, state.totalSteps, durationMs, state.pendingApprovalInfo);
            return new StructuredLoopOutcome<>(runResult, state.structuredValue, state.hasStructuredValue, state.structuredError);
        } catch (AbortSignal.AbortedException aborted) {
            clearQueuedCommandsOnAbort(runId);
            long durationMs = elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ABORTED, RunTerminationReason.ABORTED, state.totalUsage, durationMs, Instant.now()));
            RunResult abortedResult = new RunResult(
                    sessionId, runId, state.lastAssistant, StopReason.ABORTED, RunTerminationReason.ABORTED,
                    state.totalUsage, state.turnsExecuted, state.totalSteps, durationMs, null);
            return new StructuredLoopOutcome<>(abortedResult, null, false, aborted);
        } catch (Exception ex) {
            drainTrailingAborts(runId);
            long durationMs = elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunError(sessionId, runId, ex.getMessage(), ex, Instant.now()));
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ERROR, RunTerminationReason.ERROR, state.totalUsage, durationMs, Instant.now()));
            throw ex;
        } finally {
            activeRunIdRef.compareAndSet(runId, null);
        }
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
        String runId = UUID.randomUUID().toString();
        activeRunIdRef.set(runId);
        AbortSignal signal = controller.signal();
        Instant runStartedAt = Instant.now();
        long runStartedNanos = System.nanoTime();

        RunLoopState<Void> state = new RunLoopState<>(runId, runStartedAt, null);
        state.turnsExecuted = 1;
        int turnIndex = Math.max(1, pending.turnIndex());

        try {
            emit(emitter, new AgentEvent.RunStarted(sessionId, runId, runStartedAt));
            pollControlPlaneAbort(runId, controller);
            signal.throwIfAborted();

            List<SessionEntry> branch = runtime.sessionStore().getActiveBranch(sessionId);
            List<ContentBlock.ToolCallBlock> allOriginalCalls = resolveOriginalToolCalls(branch, pending);
            ContentBlock.ToolCallBlock pendingCall = findToolCall(allOriginalCalls, pending);

            BatchResultLedger ledger = toolBatchExecutor.newLedger(fencingToken);
            ledger.seedFromCheckpoint(
                    pending.completedResults(),
                    pending.completedToolDetails(),
                    pending.completedApprovalModifications());

            AgentSession.ModelBinding binding = runConfig.modelBindingSupplier().get();
            AgentSession.PolicyState currentPolicy = effectivePolicyState(runtime, runConfig.policyStateSupplier());
            AgentTool tool = runtime.tools().get(pending.pendingToolName());
            PermissionPolicy.Decision permDecision = tool != null
                    ? currentPolicy.policy().evaluate(tool)
                    : PermissionPolicy.Decision.DENY;

            long toolStartNanos = System.nanoTime();
            try {
                if (tool == null) {
                    String msg = "Unknown tool: " + pending.pendingToolName();
                    appendPendingApprovalTransition(pending, SessionEntry.PendingApprovalEntry.STATUS_RESOLVED, fencingToken);
                    emit(emitter, new AgentEvent.ApprovalResolved(
                            sessionId, runId, pending.approvalId(), pending.pendingToolName(),
                            false, msg, false, null, Instant.now()));
                    ledger.commitAndEmit(runId, pendingCall, ToolResult.error(msg), toolStartNanos, emitter);
                } else if (permDecision == PermissionPolicy.Decision.DENY) {
                    String denyMsg = "Permission denied for tool '" + pending.pendingToolName() + "' under current policy.";
                    appendPendingApprovalTransition(pending, SessionEntry.PendingApprovalEntry.STATUS_RESOLVED, fencingToken);
                    emit(emitter, new AgentEvent.ApprovalResolved(
                            sessionId, runId, pending.approvalId(), pending.pendingToolName(),
                            false, denyMsg, false, null, Instant.now()));
                    ledger.commitAndEmit(runId, pendingCall, ToolResult.error(denyMsg), toolStartNanos, emitter);
                } else if (!decision.isApproved()) {
                    String rejectMsg = decision.reason() != null ? decision.reason() : "Rejected by user";
                    appendPendingApprovalTransition(pending, SessionEntry.PendingApprovalEntry.STATUS_RESOLVED, fencingToken);
                    emit(emitter, new AgentEvent.ApprovalResolved(
                            sessionId, runId, pending.approvalId(), pending.pendingToolName(),
                            false, rejectMsg, false, null, Instant.now()));
                    ledger.commitAndEmit(runId, pendingCall, ToolResult.error("Approval rejected: " + rejectMsg), toolStartNanos, emitter);
                } else {
                    Map<String, Object> effectiveArgs = null;
                    String modifiedCanonicalJson = null;
                    String parseError = null;
                    if (decision.hasModifiedArguments()) {
                        try {
                            effectiveArgs = ToolInvocationRunner.parseArgsStrict(decision.modifiedArgumentsJson());
                            modifiedCanonicalJson = ToolInvocationRunner.serializeCanonicalArgs(effectiveArgs);
                        } catch (Exception ex) {
                            parseError = "Invalid modified JSON arguments for tool '"
                                    + pending.pendingToolName() + "': " + ex.getMessage();
                        }
                    } else {
                        try {
                            effectiveArgs = ToolInvocationRunner.parseArgsStrict(pending.pendingToolArgumentsJson());
                        } catch (Exception ex) {
                            parseError = "Invalid JSON arguments for tool '"
                                    + pending.pendingToolName() + "': " + ex.getMessage();
                        }
                    }

                    if (parseError != null) {
                        appendPendingApprovalTransition(pending, SessionEntry.PendingApprovalEntry.STATUS_RESOLVED, fencingToken);
                        emit(emitter, new AgentEvent.ApprovalResolved(
                                sessionId, runId, pending.approvalId(), pending.pendingToolName(),
                                false, parseError, false, null, Instant.now()));
                        ledger.commitAndEmit(runId, pendingCall, ToolResult.error(parseError), toolStartNanos, emitter);
                    } else {
                        appendPendingApprovalTransition(pending, SessionEntry.PendingApprovalEntry.STATUS_RESOLVED, fencingToken);
                        if (decision.kind() == ApprovalDecision.Kind.APPROVE_SESSION) {
                            toolRunner.recordLocalSessionApproval(pending.pendingToolName(), currentPolicy.generation());
                            if (!currentPolicy.perRunOverride()) {
                                String fp = currentPolicy.policy().fingerprint();
                                runtime.sessionStore().appendToLeafFenced(sessionId, fencingToken, parentId ->
                                        new SessionEntry.ApprovalGrantEntry(
                                                UUID.randomUUID().toString(), parentId, Instant.now(),
                                                pending.pendingToolName(), fp, false));
                            }
                        }
                        boolean modified = modifiedCanonicalJson != null;
                        emit(emitter, new AgentEvent.ApprovalResolved(
                                sessionId, runId, pending.approvalId(), pending.pendingToolName(),
                                true, decision.reason(), modified, modifiedCanonicalJson, Instant.now()));
                        if (modified) {
                            ledger.recordApprovalModification(pendingCall.id(), modifiedCanonicalJson);
                        }
                        pollControlPlaneAbort(runId, controller);
                        signal.throwIfAborted();
                        toolRunner.executeValidatedTool(
                                runId, pendingCall, tool, effectiveArgs, modifiedCanonicalJson,
                                currentPolicy, true, runConfig, signal, inheritedAttributes,
                                emitter, ledger, toolStartNanos);
                    }
                }
            } catch (AbortSignal.AbortedException aborted) {
                ledger.closeAndPersistAborted(allOriginalCalls);
                throw aborted;
            } catch (Throwable ex) {
                if (!(ex instanceof dev.openhusky.session.StaleSessionWriteException)) {
                    ledger.closeAndPersistAborted(allOriginalCalls);
                } else {
                    ledger.closeWithoutPersisting();
                }
                throw ex;
            }

            ToolBatchExecutor.ToolBatchOutcome remainingOutcome = toolBatchExecutor.continueRemainingBatch(
                    runId, turnIndex, pending.stepIndex(), pending.assistantMessageEntryId(),
                    allOriginalCalls, pending.remainingToolCalls(), ledger, runConfig, binding,
                    this::drainSteeringMerged, signal, inheritedAttributes, emitter, fencingToken);

            if (remainingOutcome.suspendedApproval() != null) {
                state.finalStopReason = StopReason.TOOL_USE;
                state.terminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
                state.pendingApprovalInfo = remainingOutcome.suspendedApproval();
                drainTrailingAborts(runId);
                long durationMs = elapsedMillis(runStartedNanos);
                emit(emitter, new AgentEvent.RunFinished(
                        sessionId, runId, state.finalStopReason, state.terminationReason,
                        state.totalUsage, durationMs, Instant.now()));
                return new RunResult(
                        sessionId, runId, state.lastAssistant, state.finalStopReason, state.terminationReason,
                        state.totalUsage, state.turnsExecuted, state.totalSteps, durationMs, state.pendingApprovalInfo);
            }

            appendMessage(new Message.ToolMessage(
                    List.copyOf(remainingOutcome.results()), remainingOutcome.metadata()), fencingToken);
            pollControlPlaneAbort(runId, controller);
            signal.throwIfAborted();

            if (remainingOutcome.steeringText() != null) {
                emit(emitter, new AgentEvent.SteeringApplied(
                        sessionId, runId, remainingOutcome.steeringText(), remainingOutcome.skippedCount(), Instant.now()));
                appendMessage(Message.UserMessage.of(remainingOutcome.steeringText(), Map.of("steering", true)), fencingToken);
            }

            // Re-enter the step loop to finish this turn, then handle any follow-ups
            TurnOutcome resumedTurnOutcome = executeStepsForTurn(
                    state, turnIndex, runConfig, controller, drainRequested,
                    fencingToken, inheritedAttributes, emitter);
            emit(emitter, new AgentEvent.TurnFinished(
                    sessionId, runId, turnIndex, state.lastAssistant, resumedTurnOutcome.turnUsage, Instant.now()));

            Message.UserMessage nextTurnMessage = (resumedTurnOutcome.stopOuterLoop || drainRequested.getAsBoolean())
                    ? null
                    : pollNextFollowUp(nudgedSinceLastFollowUpPoll);

            while (nextTurnMessage != null) {
                pollControlPlaneAbort(runId, controller);
                signal.throwIfAborted();
                if (drainRequested.getAsBoolean()) {
                    break;
                }
                state.turnsExecuted++;
                int nextTurnIdx = state.turnsExecuted;
                emit(emitter, new AgentEvent.TurnStarted(sessionId, runId, nextTurnIdx, nextTurnMessage.plainText(), Instant.now()));
                appendMessage(nextTurnMessage, fencingToken);

                TurnOutcome nextOutcome = executeStepsForTurn(
                        state, nextTurnIdx, runConfig, controller, drainRequested,
                        fencingToken, inheritedAttributes, emitter);
                emit(emitter, new AgentEvent.TurnFinished(
                        sessionId, runId, nextTurnIdx, state.lastAssistant, nextOutcome.turnUsage, Instant.now()));

                if (nextOutcome.stopOuterLoop || drainRequested.getAsBoolean()) {
                    nextTurnMessage = null;
                } else {
                    nextTurnMessage = pollNextFollowUp(nudgedSinceLastFollowUpPoll);
                }
            }

            drainTrailingAborts(runId);
            long durationMs = elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, state.finalStopReason, state.terminationReason,
                    state.totalUsage, durationMs, Instant.now()));
            return new RunResult(
                    sessionId, runId, state.lastAssistant, state.finalStopReason, state.terminationReason,
                    state.totalUsage, state.turnsExecuted, state.totalSteps, durationMs, state.pendingApprovalInfo);
        } catch (AbortSignal.AbortedException aborted) {
            clearQueuedCommandsOnAbort(runId);
            long durationMs = elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ABORTED, RunTerminationReason.ABORTED, state.totalUsage, durationMs, Instant.now()));
            return new RunResult(
                    sessionId, runId, state.lastAssistant, StopReason.ABORTED, RunTerminationReason.ABORTED,
                    state.totalUsage, state.turnsExecuted, state.totalSteps, durationMs, null);
        } catch (Exception ex) {
            drainTrailingAborts(runId);
            long durationMs = elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunError(sessionId, runId, ex.getMessage(), ex, Instant.now()));
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ERROR, RunTerminationReason.ERROR, state.totalUsage, durationMs, Instant.now()));
            throw ex;
        } finally {
            activeRunIdRef.compareAndSet(runId, null);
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
            pollControlPlaneAbort(state.runId, controller);
            signal.throwIfAborted();
            if (drainRequested.getAsBoolean()) {
                state.finalStopReason = StopReason.ABORTED;
                state.terminationReason = RunTerminationReason.ABORTED;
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
            ChatResponse response = executeModelStep(
                    state.runId, state.totalSteps, binding, runConfig,
                    forceFinalizationNoTools, responseFormat, signal, emitter, fencingToken);
            pollControlPlaneAbort(state.runId, controller);
            signal.throwIfAborted();

            state.lastAssistant = response.message();
            turnUsage = turnUsage.plus(response.usage());
            state.totalUsage = state.totalUsage.plus(response.usage());
            state.finalStopReason = response.stopReason();
            state.terminationReason = state.finalStopReason == StopReason.MAX_TOKENS
                    ? RunTerminationReason.MODEL_MAX_TOKENS
                    : RunTerminationReason.COMPLETED;
            SessionEntry assistantEntry = appendMessage(state.lastAssistant, fencingToken);
            emit(emitter, new AgentEvent.StepFinished(
                    sessionId, state.runId, state.totalSteps, response.usage(), Instant.now()));

            List<ContentBlock.ToolCallBlock> toolCalls = state.lastAssistant.toolCalls();
            if (toolCalls.isEmpty()) {
                pollControlPlaneAbort(state.runId, controller);
                signal.throwIfAborted();
                String lateSteering = drainSteeringMerged();
                if (lateSteering != null) {
                    emit(emitter, new AgentEvent.SteeringApplied(sessionId, state.runId, lateSteering, 0, Instant.now()));
                    appendMessage(Message.UserMessage.of(lateSteering, Map.of("steering", true)), fencingToken);
                    continue;
                }
                if (state.structuredTask != null) {
                    Optional<RunControlPlane.Command.FollowUp> fu = runtime.controlPlane().pollFollowUp(sessionId);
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
                    runConfig, binding, this::drainSteeringMerged, signal,
                    inheritedAttributes, emitter, fencingToken);

            if (batchOutcome.suspendedApproval() != null) {
                state.finalStopReason = StopReason.TOOL_USE;
                state.terminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
                state.pendingApprovalInfo = batchOutcome.suspendedApproval();
                stopOuterLoop = true;
                break;
            }

            appendMessage(new Message.ToolMessage(List.copyOf(batchOutcome.results()), batchOutcome.metadata()), fencingToken);
            pollControlPlaneAbort(state.runId, controller);
            signal.throwIfAborted();

            if (batchOutcome.steeringText() != null) {
                emit(emitter, new AgentEvent.SteeringApplied(
                        sessionId, state.runId, batchOutcome.steeringText(), batchOutcome.skippedCount(), Instant.now()));
                appendMessage(Message.UserMessage.of(batchOutcome.steeringText(), Map.of("steering", true)), fencingToken);
            }
        }

        return new TurnOutcome(turnUsage, stopOuterLoop, prefetchedFollowUp);
    }

    private void handleDanglingApprovalAndCrashRecovery(EffectiveRunConfig runConfig, long fencingToken) {
        SessionStore store = runtime.sessionStore();
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        if (branch.isEmpty()) {
            return;
        }
        SessionProjection projection = SessionProjector.project(branch);
        Optional<SessionEntry.PendingApprovalEntry> pendingOpt = projection.activePendingApproval();
        if (pendingOpt.isPresent()) {
            SessionEntry.PendingApprovalEntry pending = pendingOpt.get();
            if (runConfig.pendingApprovalPolicy() == PendingApprovalPolicy.REJECT_UNTIL_RESOLVED) {
                throw new PendingApprovalConflictException(
                        sessionId,
                        pending.approvalId(),
                        "Session '" + sessionId + "' has unresolved pending approval '" + pending.approvalId() + "'");
            }
            appendPendingApprovalTransition(pending, SessionEntry.PendingApprovalEntry.STATUS_SUPERSEDED, fencingToken);
            List<ContentBlock.ToolCallBlock> allCalls = resolveOriginalToolCalls(branch, pending);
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
                            call.id(), call.name(), "Superseded by new user message", true));
                }
            }
            Map<String, Object> metadata = buildToolMessageMetadata(
                    pending.completedToolDetails(), pending.completedApprovalModifications());
            appendMessage(new Message.ToolMessage(List.copyOf(ordered), metadata), fencingToken);
            return;
        }

        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.MessageEntry me) {
                if (me.message() instanceof Message.AssistantMessage am && !am.toolCalls().isEmpty()) {
                    LOG.warn("Self-healing unclosed AssistantMessage with {} tool call(s) on session '{}'",
                            am.toolCalls().size(), sessionId);
                    List<ContentBlock.ToolResultBlock> recovery = new ArrayList<>(am.toolCalls().size());
                    for (ContentBlock.ToolCallBlock call : am.toolCalls()) {
                        recovery.add(ContentBlock.ToolResultBlock.text(
                                call.id(), call.name(), "Interrupted by worker failure before completion", true));
                    }
                    appendMessage(new Message.ToolMessage(List.copyOf(recovery), Map.of("recoveredFromCrash", true)), fencingToken);
                }
                break;
            }
        }
    }

    private static List<ContentBlock.ToolCallBlock> resolveOriginalToolCalls(List<SessionEntry> branch,
                                                                             SessionEntry.PendingApprovalEntry pending) {
        if (pending.assistantMessageEntryId() != null) {
            for (int i = branch.size() - 1; i >= 0; i--) {
                SessionEntry entry = branch.get(i);
                if (pending.assistantMessageEntryId().equals(entry.id())
                        && entry instanceof SessionEntry.MessageEntry me
                        && me.message() instanceof Message.AssistantMessage am
                        && !am.toolCalls().isEmpty()) {
                    return am.toolCalls();
                }
            }
        }
        List<ContentBlock.ToolCallBlock> fallback = new ArrayList<>();
        for (ContentBlock.ToolResultBlock rb : pending.completedResults()) {
            fallback.add(new ContentBlock.ToolCallBlock(rb.toolCallId(), rb.toolName(), "{}"));
        }
        fallback.add(new ContentBlock.ToolCallBlock(
                pending.pendingToolCallId(), pending.pendingToolName(), pending.pendingToolArgumentsJson()));
        fallback.addAll(pending.remainingToolCalls());
        return List.copyOf(fallback);
    }

    private static ContentBlock.ToolCallBlock findToolCall(List<ContentBlock.ToolCallBlock> allCalls,
                                                           SessionEntry.PendingApprovalEntry pending) {
        for (ContentBlock.ToolCallBlock call : allCalls) {
            if (pending.pendingToolCallId().equals(call.id())) {
                return call;
            }
        }
        return new ContentBlock.ToolCallBlock(
                pending.pendingToolCallId(), pending.pendingToolName(), pending.pendingToolArgumentsJson());
    }

    private static Map<String, Object> buildToolMessageMetadata(Map<String, Map<String, Object>> details,
                                                                Map<String, String> modifications) {
        if ((details == null || details.isEmpty()) && (modifications == null || modifications.isEmpty())) {
            return Map.of();
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        if (details != null && !details.isEmpty()) {
            meta.put("toolDetails", Collections.unmodifiableMap(new LinkedHashMap<>(details)));
        }
        if (modifications != null && !modifications.isEmpty()) {
            meta.put("approvalModifications", Collections.unmodifiableMap(new LinkedHashMap<>(modifications)));
        }
        return Collections.unmodifiableMap(meta);
    }

    private void appendPendingApprovalTransition(SessionEntry.PendingApprovalEntry source,
                                                 String newStatus,
                                                 long fencingToken) {
        runtime.sessionStore().appendToLeafFenced(sessionId, fencingToken, parentId ->
                new SessionEntry.PendingApprovalEntry(
                        UUID.randomUUID().toString(),
                        parentId,
                        Instant.now(),
                        source.approvalId(),
                        source.runId(),
                        source.turnIndex(),
                        source.stepIndex(),
                        newStatus,
                        source.assistantMessageEntryId(),
                        source.pendingToolCallId(),
                        source.pendingToolName(),
                        source.pendingToolArgumentsJson(),
                        source.reason(),
                        source.remainingToolCalls(),
                        source.completedResults(),
                        source.completedToolDetails(),
                        source.completedApprovalModifications(),
                        source.modelId(),
                        source.providerId(),
                        source.policyFingerprint(),
                        source.metadata()
                ));
    }

    private void pollControlPlaneAbort(String runId, AbortSignal.Controller controller) {
        runtime.controlPlane().pollAbort(sessionId, runId).ifPresent(cmd ->
                controller.abort(cmd.reason() != null ? cmd.reason() : "Aborted"));
    }

    private void drainTrailingAborts(String runId) {
        while (runtime.controlPlane().pollAbort(sessionId, runId).isPresent()) {
            // Drain any redundant abort commands targeted at this finished run
        }
    }

    private void clearQueuedCommandsOnAbort(String runId) {
        runtime.controlPlane().drainSteer(sessionId);
        while (runtime.controlPlane().pollFollowUp(sessionId).isPresent()) {
            // Discard stale follow-ups queued before abort so they never leak into the next run
        }
        drainTrailingAborts(runId);
    }

    private Message.UserMessage pollNextFollowUp(AtomicBoolean nudgedSinceLastFollowUpPoll) {
        nudgedSinceLastFollowUpPoll.set(false);
        Optional<RunControlPlane.Command.FollowUp> next = runtime.controlPlane().pollFollowUp(sessionId);
        if (next.isEmpty()) {
            return null;
        }
        String text = next.get().text();
        return (text == null || text.isBlank()) ? pollNextFollowUp(nudgedSinceLastFollowUpPoll) : Message.UserMessage.of(text);
    }

    private String drainSteeringMerged() {
        List<RunControlPlane.Command.Steer> drained = runtime.controlPlane().drainSteer(sessionId);
        if (drained.isEmpty()) {
            return null;
        }
        List<String> texts = new ArrayList<>(drained.size());
        for (RunControlPlane.Command.Steer cmd : drained) {
            if (cmd.text() != null && !cmd.text().isBlank()) {
                texts.add(cmd.text());
            }
        }
        return texts.isEmpty() ? null : String.join("\n", texts);
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    private static String buildStructuredRetryPrompt(RuntimeException validationEx) {
        String reason = validationEx.getMessage() != null ? validationEx.getMessage() : validationEx.getClass().getSimpleName();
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

    private ChatResponse executeModelStep(String runId,
                                          int stepIndex,
                                          AgentSession.ModelBinding binding,
                                          EffectiveRunConfig runConfig,
                                          boolean forceNoTools,
                                          ResponseFormat responseFormat,
                                          AbortSignal signal,
                                          Consumer<AgentEvent> emitter,
                                          long fencingToken) {
        signal.throwIfAborted();
        SessionStore store = runtime.sessionStore();
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        SessionProjection projection = SessionProjector.project(branch);

        ModelSpec model = binding.model();
        LlmClient llmClient = binding.client();
        ReasoningEffort effort = binding.reasoningEffort();
        ContextPipeline pipeline = runConfig.contextPipeline();

        ContextPipeline.PreparedContext prepared = pipeline
                .prepareBranch(branch, model, llmClient, ContextPipeline.CompactionMode.PROACTIVE, signal);
        signal.throwIfAborted();
        recordCompactionIfApplied(runId, prepared, signal, emitter, fencingToken);

        ChatRequest request = buildChatRequest(
                model, effort, runConfig, projection.state(), prepared.messages(), forceNoTools, responseFormat);
        try {
            return invokeStepChain(runId, stepIndex, llmClient, request, signal, emitter);
        } catch (ContextOverflowException overflow) {
            signal.throwIfAborted();
            List<SessionEntry> emergencyBranch = prepared.compacted() ? store.getActiveBranch(sessionId) : branch;
            ContextPipeline.PreparedContext emergency = pipeline
                    .prepareBranch(emergencyBranch, model, llmClient, ContextPipeline.CompactionMode.EMERGENCY, signal);
            signal.throwIfAborted();
            if (!emergency.compacted()) {
                throw overflow;
            }
            recordCompactionIfApplied(runId, emergency, signal, emitter, fencingToken);
            ChatRequest retriedRequest = buildChatRequest(
                    model, effort, runConfig, projection.state(), emergency.messages(), forceNoTools, responseFormat);
            return invokeStepChain(runId, stepIndex, llmClient, retriedRequest, signal, emitter);
        }
    }

    private ChatRequest buildChatRequest(ModelSpec model,
                                         ReasoningEffort effort,
                                         EffectiveRunConfig runConfig,
                                         Map<String, Map<String, Object>> state,
                                         List<Message> messages,
                                         boolean forceNoTools,
                                         ResponseFormat responseFormat) {
        PermissionPolicy policy = effectivePolicyState(runtime, runConfig.policyStateSupplier()).policy();
        List<ToolSpec> visibleTools = forceNoTools
                ? List.of()
                : runtime.tools().values().stream()
                        .filter(tool -> policy.evaluate(tool) != PermissionPolicy.Decision.DENY)
                        .map(AgentTool::spec)
                        .toList();

        String systemPrompt = runConfig.resolveSystemPrompt(
                runtime,
                new AgentRuntime.SessionContext(sessionId, principal, model, state));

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

    private ChatResponse invokeStepChain(String runId,
                                         int stepIndex,
                                         LlmClient llmClient,
                                         ChatRequest request,
                                         AbortSignal signal,
                                         Consumer<AgentEvent> emitter) {
        Map<String, String> activeToolNames = new ConcurrentHashMap<>();
        AtomicLong attemptStartNanos = new AtomicLong(System.nanoTime());
        AtomicLong firstOutputNanos = new AtomicLong(0L);
        StepInterceptor.Chain terminal = ctx -> llmClient.stream(ctx.request(), signal, streamEvent -> {
            if (streamEvent instanceof StreamEvent.TextDelta td) {
                firstOutputNanos.compareAndSet(0L, System.nanoTime());
                emit(emitter, new AgentEvent.TextDelta(sessionId, runId, td.delta(), Instant.now()));
            } else if (streamEvent instanceof StreamEvent.ThinkingDelta th) {
                firstOutputNanos.compareAndSet(0L, System.nanoTime());
                emit(emitter, new AgentEvent.ThinkingDelta(sessionId, runId, th.delta(), Instant.now()));
            } else if (streamEvent instanceof StreamEvent.ToolCallStart tcs) {
                firstOutputNanos.compareAndSet(0L, System.nanoTime());
                activeToolNames.put(tcs.id(), tcs.name());
                emit(emitter, new AgentEvent.ToolCallDelta(
                        sessionId, runId, tcs.id(), tcs.name(), "", Instant.now()));
            } else if (streamEvent instanceof StreamEvent.ToolCallDelta tcd) {
                firstOutputNanos.compareAndSet(0L, System.nanoTime());
                String toolName = activeToolNames.getOrDefault(tcd.id(), "");
                String delta = tcd.argumentsDelta() != null ? tcd.argumentsDelta() : "";
                emit(emitter, new AgentEvent.ToolCallDelta(
                        sessionId, runId, tcd.id(), toolName, delta, Instant.now()));
            } else if (streamEvent instanceof StreamEvent.RetryScheduled rs) {
                firstOutputNanos.set(0L);
                attemptStartNanos.set(System.nanoTime());
                emit(emitter, new AgentEvent.ModelRetryScheduled(
                        sessionId, runId, rs.attempt(), rs.maxRetries(), rs.delayMs(), rs.reason(), Instant.now()));
            }
        });

        List<StepInterceptor> interceptors = runtime.stepInterceptors();
        StepInterceptor.Chain chain = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            StepInterceptor interceptor = interceptors.get(i);
            StepInterceptor.Chain next = chain;
            chain = ctx -> interceptor.intercept(ctx, next);
        }
        Consumer<AgentEvent> safeEmitter = event -> emit(emitter, event);
        ChatResponse response = chain.proceed(new StepInterceptor.Context(sessionId, runId, stepIndex, request, safeEmitter));
        long endNanos = System.nanoTime();
        long firstNanos = firstOutputNanos.get();
        long startNanos = attemptStartNanos.get();
        long generationMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(
                endNanos - (firstNanos > 0L ? firstNanos : startNanos)));
        long totalMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos));
        return withTimingMetadata(response, generationMs, totalMs);
    }

    private static ChatResponse withTimingMetadata(ChatResponse response, long generationMs, long durationMs) {
        if (response == null || response.message() == null) {
            return response;
        }
        Message.AssistantMessage orig = response.message();
        Map<String, Object> merged = new LinkedHashMap<>(orig.metadata());
        merged.put("generationMs", generationMs);
        merged.put("durationMs", durationMs);
        Message.AssistantMessage enriched = new Message.AssistantMessage(
                orig.content(), orig.stopReason(), orig.usage(), merged);
        return new ChatResponse(enriched, response.stopReason(), response.usage(), response.modelId());
    }

    private void recordCompactionIfApplied(String runId,
                                           ContextPipeline.PreparedContext prepared,
                                           AbortSignal signal,
                                           Consumer<AgentEvent> emitter,
                                           long fencingToken) {
        if (!prepared.compacted()) {
            return;
        }
        signal.throwIfAborted();
        SessionStore store = runtime.sessionStore();
        store.appendToLeafFenced(sessionId, fencingToken, parentId -> new SessionEntry.CompactionEntry(
                UUID.randomUUID().toString(),
                parentId,
                Instant.now(),
                prepared.compactionSummary() != null ? prepared.compactionSummary() : "",
                prepared.firstKeptEntryId(),
                prepared.messagesBefore(),
                Map.of("messagesAfter", prepared.messagesAfter())
        ));
        emit(emitter, new AgentEvent.CompactionApplied(
                sessionId, runId, prepared.messagesBefore(), prepared.messagesAfter(), Instant.now()));
    }

    private SessionEntry appendMessage(Message message, long fencingToken) {
        return runtime.sessionStore().appendToLeafFenced(sessionId, fencingToken, parentId ->
                new SessionEntry.MessageEntry(UUID.randomUUID().toString(), parentId, Instant.now(), message));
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

        RunLoopState(String runId, Instant runStartedAt, StructuredOutputTask<T> structuredTask) {
            this.runId = runId;
            this.runStartedAt = runStartedAt;
            this.structuredTask = structuredTask;
        }
    }

    private record TurnOutcome(TokenUsage turnUsage, boolean stopOuterLoop, String prefetchedFollowUp) {}
}
