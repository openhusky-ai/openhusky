package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.HeuristicTokenEstimator;
import dev.openhusky.core.context.TokenEstimator;
import dev.openhusky.core.durable.ApprovalDecisionKind;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.DurableApprovalRecord;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.GuardrailAction;
import dev.openhusky.core.guardrail.GuardrailDirection;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.session.SessionEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Pure Java 17+ / Virtual-Thread Agent Loop.
 *
 * <p>Combines live steering &amp; follow-up queues with an append-only session log,
 * typed waterfall interceptors, fenced cluster writes, Archetype B suspended HITL checkpoints,
 * non-bypassable {@link InputGuardrail}/{@code OutputStreamGuardrail} enforcement, and
 * cross-run {@link QuotaPolicy} governance.</p>
 */
final class AgentLoop {

    private static final Logger LOG = LoggerFactory.getLogger(AgentLoop.class);
    private static final int MAX_THROTTLE_ITERATIONS = 16;

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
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
        this.principal = principal != null ? principal : Principal.anonymous();
        this.externalMutationVersionSupplier = externalMutationVersionSupplier != null
                ? externalMutationVersionSupplier
                : () -> 0L;
        this.toolRunner = new ToolInvocationRunner(runtime, sessionId, this.principal);
        this.toolBatchExecutor = new ToolBatchExecutor(runtime, sessionId, this.principal, toolRunner);
        this.controlPlane = new ControlPlaneBridge(runtime, sessionId);
        this.modelStepExecutor = new ModelStepExecutor(runtime, sessionId, this.principal, toolRunner);
        this.approvalRecovery = new ApprovalCheckpointRecovery(
                runtime, sessionId, this.principal, toolRunner, toolBatchExecutor, controlPlane);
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
        // P1-11: Bind inline control-plane two-phase commands to this lease epoch and recover stale IN_FLIGHT commands.
        long leaseEpoch = Math.max(1L, fencingToken);
        controlPlane.bindGeneration(leaseEpoch);
        controlPlane.releaseStaleInFlight(windowState, leaseEpoch);
        // Resolve dangling approvals (may throw PendingApprovalConflictException before starting)
        // and self-heal any unclosed AssistantMessage(tool_calls) left by a crashed worker.
        approvalRecovery.handleDanglingApprovalAndCrashRecovery(windowState, runConfig, fencingToken);

        RunExecutionContext ctx = new RunExecutionContext(
                windowState, runConfig, controller, activeRunIdRef, nudgedSinceLastFollowUpPoll,
                drainRequested, fencingToken, inheritedAttributes, emitter);
        InputGuardrail.Source initialSource = resolveInitialInputSource(initialUserMessage, inheritedAttributes);
        TurnInput initialTurn = new TurnInput(initialUserMessage, initialSource);
        return executeRunEnvelope(ctx, structuredTask, "USER_PROMPT", null, (state, signal) -> {
            state.activeProfileId = ProfileResolver.resolveActiveProfileId(
                    runtime, ctx.windowState().projection().activeProfile());
            drainFollowUpTurns(state, initialTurn, ctx);
        });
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
        long leaseEpoch = Math.max(1L, fencingToken);
        controlPlane.bindGeneration(leaseEpoch);
        controlPlane.releaseStaleInFlight(windowState, leaseEpoch);
        RunExecutionContext ctx = new RunExecutionContext(
                windowState, runConfig, controller, activeRunIdRef, nudgedSinceLastFollowUpPoll,
                drainRequested, fencingToken, inheritedAttributes, emitter);
        Runnable claimApproval = () -> {
            ApprovalStore approvalStore = runtime.approvalStore();
            if (approvalStore != null) {
                DurableApprovalRecord incoming = DurableApprovalRecord.fromDecision(
                        pending.approvalId(), sessionId, null, decision,
                        principal.id(), pending.policyFingerprint(), Instant.now());
                Optional<DurableApprovalRecord> existing = approvalStore.getDecision(sessionId, pending.approvalId());
                if (existing.isPresent()) {
                    DurableApprovalRecord prev = existing.get();
                    if (prev.decisionKind() == ApprovalDecisionKind.CANCELLED) {
                        throw new IllegalStateException(
                                "Approval '" + pending.approvalId() + "' has already been cancelled");
                    }
                    if (!prev.matchesDecision(incoming)) {
                        throw new DurableSessionConflictException(sessionId,
                                "Approval '" + pending.approvalId() + "' already finalized with a conflicting decision");
                    }
                    // Idempotent inline recovery: previous pod persisted openhusky_approvals and crashed
                    // before appending PendingApprovalEntry(RESOLVED); proceed without duplicate-claim failure.
                    return;
                }
                approvalStore.recordDecision(incoming);
                return;
            }
            if (!runtime.controlPlane().tryClaimApproval(sessionId, pending.approvalId(), runtime.instanceId())) {
                throw new IllegalStateException(
                        "Approval '" + pending.approvalId() + "' has already been claimed or resolved");
            }
        };
        return executeRunEnvelope(ctx, (StructuredOutputTask<Void>) null, "RESUME_APPROVAL", claimApproval, (state, signal) -> {
            state.turnsExecuted = 1;
            int turnIndex = Math.max(1, pending.turnIndex());
            int resumedStepInTurn = Math.max(1, pending.stepInTurn());
            state.activeProfileId = ProfileResolver.resolveActiveProfileId(
                    runtime, ctx.windowState().projection().activeProfile());
            Object hc = pending.metadata().get("handoffCount");
            state.handoffCount = (hc instanceof Number num) ? Math.max(0, num.intValue()) : 0;

            controlPlane.pollAbort(state.runId, ctx.controller());
            signal.throwIfAborted();

            ApprovalCheckpointRecovery.ResumedPendingContext resumed =
                    approvalRecovery.executeResumedPendingTool(
                            state.runId, ctx.windowState(), branch, stepSnapshot, pending, decision,
                            ctx.runConfig(), ctx.controller(), ctx.fencingToken(), ctx.inheritedAttributes(),
                            ctx.emitter(), state.activeProfileId, state.handoffCount);

            ToolBatchExecutor.ToolBatchOutcome remainingOutcome;
            if (resumed.handoffTargetProfileId() != null) {
                List<ContentBlock.ToolCallBlock> remaining = pending.remainingToolCalls();
                for (ContentBlock.ToolCallBlock rem : remaining) {
                    resumed.ledger().recordHandoffSkipped(rem, resumed.handoffTargetProfileId());
                }
                remainingOutcome = new ToolBatchExecutor.ToolBatchOutcome(
                        resumed.ledger().snapshotOrdered(resumed.allOriginalCalls()),
                        resumed.ledger().snapshotMetadata(),
                        null,
                        remaining.size(),
                        null,
                        resumed.handoffTargetProfileId(),
                        resumed.handoffCount());
            } else {
                remainingOutcome = toolBatchExecutor.continueRemainingBatch(
                        state.runId, ctx.windowState(), turnIndex, pending.stepIndex(), resumedStepInTurn,
                        pending.assistantMessageEntryId(), resumed.allOriginalCalls(), pending.remainingToolCalls(),
                        resumed.ledger(), stepSnapshot, resumed.toolCatalog(), resumed.effectiveRunConfig(),
                        resumed.binding(), controlPlane::drainSteeringMerged, signal, ctx.inheritedAttributes(),
                        ctx.emitter(), ctx.fencingToken(), state.activeProfileId, state.handoffCount);
            }

            BatchCommitOutcome commitOutcome = commitToolBatchOutcome(
                    state, turnIndex, resumed.allOriginalCalls(), remainingOutcome, resumed.toolCatalog(),
                    resumedStepInTurn, ctx);
            if (commitOutcome.decision() == BatchCommitDecision.STOP_OUTER_LOOP) {
                return;
            }

            if (commitOutcome.decision() == BatchCommitDecision.END_TURN) {
                emit(ctx.emitter(), new AgentEvent.TurnFinished(
                        sessionId, state.runId, turnIndex, state.lastAssistant, TokenUsage.ZERO, Instant.now()));
                TurnInput nextTurn = ctx.drainRequested().getAsBoolean()
                        ? null
                        : pollNextFollowUpOrInject(state, ctx);
                drainFollowUpTurns(state, nextTurn, ctx);
                return;
            }

            // Re-enter the step loop to finish this turn, then handle any follow-ups
            TurnOutcome resumedTurnOutcome = executeStepsForTurn(
                    state, turnIndex, resumedStepInTurn, commitOutcome.pendingGate(), null, ctx);
            emit(ctx.emitter(), new AgentEvent.TurnFinished(
                    sessionId, state.runId, turnIndex, state.lastAssistant,
                    resumedTurnOutcome.turnUsage, Instant.now()));

            TurnInput nextTurn =
                    (resumedTurnOutcome.stopOuterLoop || ctx.drainRequested().getAsBoolean())
                            ? null
                            : pollNextFollowUpOrInject(state, ctx);
            drainFollowUpTurns(state, nextTurn, ctx);
        }).runResult();
    }

    @FunctionalInterface
    private interface RunEnvelopeBody<T> {
        void execute(RunLoopState<T> state, AbortSignal signal);
    }

    private <T> StructuredLoopOutcome<T> executeRunEnvelope(RunExecutionContext ctx,
                                                            StructuredOutputTask<T> structuredTask,
                                                            String defaultTriggerSource,
                                                            Runnable preStartCommit,
                                                            RunEnvelopeBody<T> body) {
        String runId = UUID.randomUUID().toString();
        ctx.activeRunIdRef().set(runId);
        AbortSignal signal = ctx.signal();
        Consumer<AgentEvent> emitter = ctx.emitter();
        Instant runStartedAt = Instant.now();
        long runStartedNanos = System.nanoTime();

        controlPlane.resetSteeringBuffer();

        // Check pre-start abort before acquiring quota or running preStartCommit (e.g., approval claim).
        if (preStartCommit != null) {
            controlPlane.pollAbort(runId, ctx.controller());
            if (signal.isAborted()) {
                controlPlane.drainTrailingAborts(runId);
                controlPlane.resetSteeringBuffer();
                ctx.activeRunIdRef().compareAndSet(runId, null);
                CancelTiming cancelTiming = buildCancelTiming(signal, Instant.now());
                long durationMs = AbortableTaskExecutor.elapsedMillis(runStartedNanos);
                RunResult abortedResult = new RunResult(
                        sessionId, runId, null, StopReason.ABORTED, RunTerminationReason.ABORTED,
                        TokenUsage.ZERO, 0, 0, durationMs, null, cancelTiming);
                return new StructuredLoopOutcome<>(
                        abortedResult, null, false, new AbortSignal.AbortedException(signal.reason()));
            }
        }

        // 1. Pre-run Quota Admission — STRICTLY BEFORE preStartCommit and AgentEvent.RunStarted!
        // Any QuotaExceededException propagates directly without emitting RunStarted/RunError/RunFinished,
        // without running preStartCommit (leaving approvals unclaimed), and without calling releaseRun
        // (enabling AG-UI HTTP 429 + Retry-After).
        QuotaPolicy quotaPolicy = runtime.quotaPolicy();
        QuotaPolicy.QuotaLease quotaLease = null;
        if (quotaPolicy != null) {
            try {
                quotaLease = acquireQuotaLease(quotaPolicy, runId, defaultTriggerSource, ctx);
            } catch (Throwable ex) {
                controlPlane.drainTrailingAborts(runId);
                controlPlane.resetSteeringBuffer();
                ctx.activeRunIdRef().compareAndSet(runId, null);
                throw ex;
            }
        }

        // 2. Pre-start atomic commit (e.g., exactly-once approval claim) AFTER quota admission and
        // BEFORE AgentEvent.RunStarted. On failure, release the acquired QuotaLease cleanly.
        if (preStartCommit != null) {
            try {
                preStartCommit.run();
            } catch (Throwable ex) {
                releaseQuotaLeaseQuietly(quotaPolicy, quotaLease, runId, RunTerminationReason.ERROR,
                        TokenUsage.ZERO, 0.0, 0, 0, AbortableTaskExecutor.elapsedMillis(runStartedNanos));
                controlPlane.drainTrailingAborts(runId);
                controlPlane.resetSteeringBuffer();
                ctx.activeRunIdRef().compareAndSet(runId, null);
                throw ex;
            }
        }

        RunLoopState<T> state = new RunLoopState<>(runId, runStartedAt, structuredTask, quotaLease);
        RunTerminationReason finalReasonForQuota = RunTerminationReason.COMPLETED;

        try {
            Map<String, Map<String, Object>> initialState = ctx.windowState().projection().state();
            emit(emitter, new AgentEvent.RunStarted(sessionId, runId, runStartedAt, initialState));
            body.execute(state, signal);

            controlPlane.drainTrailingAborts(runId);
            finalReasonForQuota = state.terminationReason;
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
            finalReasonForQuota = RunTerminationReason.ABORTED;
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
            finalReasonForQuota = RunTerminationReason.ERROR;
            controlPlane.drainTrailingAborts(runId);
            long durationMs = AbortableTaskExecutor.elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunError(sessionId, runId, ex.getMessage(), ex, Instant.now()));
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ERROR, RunTerminationReason.ERROR,
                    state.totalUsage, durationMs, null, Instant.now()));
            throw ex;
        } finally {
            releaseQuotaLeaseQuietly(quotaPolicy, quotaLease, runId, finalReasonForQuota,
                    state.totalUsage, state.totalCostUsd, state.turnsExecuted, state.totalSteps,
                    AbortableTaskExecutor.elapsedMillis(runStartedNanos));
            controlPlane.resetSteeringBuffer();
            ctx.activeRunIdRef().compareAndSet(runId, null);
        }
    }

    private void releaseQuotaLeaseQuietly(QuotaPolicy quotaPolicy,
                                          QuotaPolicy.QuotaLease quotaLease,
                                          String runId,
                                          RunTerminationReason terminationReason,
                                          TokenUsage totalUsage,
                                          double totalCostUsd,
                                          int turnsExecuted,
                                          int stepsExecuted,
                                          long durationMs) {
        if (quotaPolicy == null || quotaLease == null) {
            return;
        }
        QuotaPolicy.RunUsageSummary summary = new QuotaPolicy.RunUsageSummary(
                terminationReason,
                totalUsage,
                totalCostUsd,
                turnsExecuted,
                stepsExecuted,
                durationMs);
        try {
            quotaPolicy.releaseRun(quotaLease, summary);
        } catch (Throwable t) {
            LOG.warn("QuotaPolicy.releaseRun threw exception for run '{}': {}", runId, t.getMessage(), t);
        }
    }

    private QuotaPolicy.QuotaLease acquireQuotaLease(QuotaPolicy quotaPolicy,
                                                     String runId,
                                                     String defaultTriggerSource,
                                                     RunExecutionContext ctx) {
        Map<String, Object> inherited = ctx.inheritedAttributes() != null ? ctx.inheritedAttributes() : Map.of();
        boolean isSubagent = Boolean.TRUE.equals(inherited.get(ToolContext.ATTR_INTERNAL_IS_SUBAGENT));
        String parentSessionId = inherited.get(ToolContext.ATTR_INTERNAL_PARENT_SESSION_ID) instanceof String s && !s.isBlank()
                ? s : null;
        String parentRunId = inherited.get(ToolContext.ATTR_INTERNAL_PARENT_RUN_ID) instanceof String s && !s.isBlank()
                ? s : null;
        String triggerSource = inherited.get(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE) instanceof String s && !s.isBlank()
                ? s : defaultTriggerSource;
        AgentSession.ModelBinding initialBinding = ctx.runConfig().modelBindingSupplier().get();
        ModelSpec initialModel = initialBinding != null ? initialBinding.model() : null;
        Map<String, Object> safeAttrs = ToolInvocationRunner.buildResolutionAttributes(
                inherited, ctx.runConfig().toolAttributes());
        QuotaPolicy.RunQuotaRequest request = new QuotaPolicy.RunQuotaRequest(
                sessionId, runId, principal, initialModel, isSubagent,
                parentSessionId, parentRunId, triggerSource, safeAttrs);
        QuotaPolicy.QuotaLease lease = quotaPolicy.acquireRun(request);
        if (lease == null) {
            throw new IllegalStateException("QuotaPolicy.acquireRun returned null");
        }
        return lease;
    }

    private <T> void drainFollowUpTurns(RunLoopState<T> state,
                                        TurnInput initialTurn,
                                        RunExecutionContext ctx) {
        AbortSignal signal = ctx.signal();
        TurnInput nextTurn = initialTurn;
        while (nextTurn != null) {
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

            // Phase A: Evaluate BLOCKING InputGuardrails BEFORE TurnStarted & SessionStore write!
            int upcomingTurnIndex = state.turnsExecuted + 1;
            BlockingEvalOutcome blockingOutcome = evaluateBlockingInputGuardrails(
                    state, upcomingTurnIndex, nextTurn.source(), nextTurn.message(), ctx);
            if (blockingOutcome.blocked()) {
                controlPlane.commitConsumedIdsFromMessage(nextTurn.message());
                // Omit TurnStarted & TurnFinished on pre-turn BLOCKING rejection (RFC-022 §4.3 #3).
                break;
            }
            Message.UserMessage effectiveMessage = blockingOutcome.message();

            if (!runtime.profiles().isEmpty()) {
                SessionEntry.ProfileChangeEntry latest = ctx.windowState().projection().activeProfile();
                if ((nextTurn.source() == InputGuardrail.Source.USER_PROMPT
                        || nextTurn.source() == InputGuardrail.Source.FOLLOW_UP)
                        && latest != null && !latest.sticky()) {
                    String resetTarget = runtime.defaultProfileId();
                    if (!Objects.equals(latest.profileId(), resetTarget)) {
                        boolean resetSticky = resetTarget == null
                                || runtime.profile(resetTarget).map(AgentProfile::sticky).orElse(true);
                        ctx.windowState().appendFenced(ctx.fencingToken(), parentId ->
                                new SessionEntry.ProfileChangeEntry(
                                        UUID.randomUUID().toString(),
                                        parentId,
                                        Instant.now(),
                                        resetTarget,
                                        latest.profileId(),
                                        "non_sticky_turn_reset",
                                        resetSticky));
                        state.activeProfileId = resetTarget;
                        emit(ctx.emitter(), new AgentEvent.AgentHandoff(
                                sessionId, state.runId, latest.profileId(), resetTarget,
                                "non_sticky_turn_reset", resetSticky, 0, Instant.now()));
                    } else {
                        state.activeProfileId = ProfileResolver.resolveActiveProfileId(runtime, latest);
                    }
                } else {
                    state.activeProfileId = ProfileResolver.resolveActiveProfileId(runtime, latest);
                }
            }

            state.turnsExecuted++;
            int turnIndex = state.turnsExecuted;
            if (isGenuineHumanUserTurn(effectiveMessage)) {
                runtime.recordHumanUserTurn(sessionId);
            }
            emit(ctx.emitter(), new AgentEvent.TurnStarted(
                    sessionId, state.runId, turnIndex, effectiveMessage.plainText(), Instant.now()));

            // Phase B: Launch PARALLEL_TRIPWIRE InputGuardrails (Staged Commit) or stage until step-1 admission passes.
            ParallelGuardrailGate initialGate = launchParallelGateIfNeeded(
                    state, turnIndex, nextTurn.source(), effectiveMessage,
                    () -> emitContextInjectedIfApplicable(state, effectiveMessage, ctx),
                    ctx);
            Message.UserMessage stagedInitialMessage = initialGate == null ? effectiveMessage : null;

            TurnOutcome turnOutcome = executeStepsForTurn(
                    state, turnIndex, 0, initialGate, stagedInitialMessage, ctx);

            emit(ctx.emitter(), new AgentEvent.TurnFinished(
                    sessionId, state.runId, turnIndex, state.lastAssistant, turnOutcome.turnUsage, Instant.now()));

            if (turnOutcome.stopOuterLoop || ctx.drainRequested().getAsBoolean()) {
                nextTurn = null;
            } else if (turnOutcome.prefetchedFollowUp != null) {
                nextTurn = new TurnInput(Message.UserMessage.of(turnOutcome.prefetchedFollowUp), InputGuardrail.Source.FOLLOW_UP);
            } else {
                nextTurn = pollNextFollowUpOrInject(state, ctx);
            }
        }
    }

    private <T> TurnOutcome executeStepsForTurn(RunLoopState<T> state,
                                                int turnIndex,
                                                int initialStepsInTurn,
                                                ParallelGuardrailGate initialGate,
                                                Message.UserMessage initialStagedMessage,
                                                RunExecutionContext ctx) {
        TokenUsage turnUsage = TokenUsage.ZERO;
        int stepInTurn = Math.max(0, initialStepsInTurn);
        boolean stopOuterLoop = false;
        boolean forceFinalizationNoTools = false;
        String prefetchedFollowUp = null;
        ParallelGuardrailGate pendingGate = initialGate;
        Message.UserMessage stagedInitialMessage = initialStagedMessage;

        try {
            while (true) {
                PreStepDecision preStep = checkPreStepStop(state, ++stepInTurn, ctx);
                if (preStep != PreStepDecision.CONTINUE) {
                    stopOuterLoop = preStep == PreStepDecision.STOP_OUTER_LOOP;
                    break;
                }

                // Snapshot (model, client, effort) atomically once for the entire step.
                AgentProfile activeProfile = ProfileResolver.resolveActiveProfile(runtime, state.activeProfileId);
                AgentSession.ModelBinding binding = activeProfile != null
                        ? ProfileResolver.resolveModelBinding(
                                runtime, activeProfile, ctx.runConfig(), principal,
                                ctx.runConfig().sessionModelBindingSupplier().get())
                        : ctx.runConfig().modelBindingSupplier().get();

                // Per-step QuotaPolicy check (Allow / Abortable Throttle / Deny) BEFORE StepStarted
                // and before committing a staged initial user message.
                if (state.quotaLease != null) {
                    PreStepDecision quotaDecision = enforceStepQuota(state, turnIndex, state.totalSteps + 1,
                            binding, pendingGate, stagedInitialMessage, ctx);
                    if (quotaDecision != PreStepDecision.CONTINUE) {
                        stopOuterLoop = quotaDecision == PreStepDecision.STOP_OUTER_LOOP;
                        break;
                    }
                }

                if (stagedInitialMessage != null) {
                    emitContextInjectedIfApplicable(state, stagedInitialMessage, ctx);
                    appendMessage(stagedInitialMessage, ctx);
                    stagedInitialMessage = null;
                }

                state.totalSteps++;
                int currentStepIndex = state.totalSteps;
                emit(ctx.emitter(), new AgentEvent.StepStarted(sessionId, state.runId, currentStepIndex, Instant.now()));

                ResponseFormat responseFormat = state.structuredTask != null ? state.structuredTask.responseFormat() : null;
                ParallelGuardrailGate stepGate = pendingGate;
                pendingGate = null;

                ModelStepExecutor.StepUsageRecorder usageRecorder = state.quotaLease != null
                        ? report -> {
                            state.totalCostUsd += report.costUsd();
                            runtime.quotaPolicy().recordStepUsage(state.quotaLease, report);
                        }
                        : null;

                ModelStepExecutor.ModelStepResult stepResult;
                try {
                    stepResult = modelStepExecutor.executeModelStep(
                            state.runId, turnIndex, currentStepIndex, ctx.windowState(), binding, ctx.runConfig(),
                            forceFinalizationNoTools, responseFormat, ctx.signal(), controlPlane::hasPendingSteering,
                            ctx.inheritedAttributes(), ctx.emitter(), ctx.fencingToken(), stepGate, usageRecorder,
                            state.activeProfileId);
                } finally {
                    if (stepGate != null) {
                        stepGate.close();
                    }
                }

                EagerToolDispatcher eagerDispatcher = stepResult.eagerDispatcher();
                try {
                    controlPlane.pollAbort(state.runId, ctx.controller());
                    ctx.signal().throwIfAborted();

                    if (stepResult.parallelInputBlock() != null) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                            eagerDispatcher = null;
                        }
                        ParallelGuardrailGate.BlockOutcome pb = stepResult.parallelInputBlock();
                        TokenUsage stepUsage = stepResult.response() != null ? stepResult.response().usage() : TokenUsage.ZERO;
                        state.totalUsage = state.totalUsage.plus(stepUsage);
                        turnUsage = turnUsage.plus(stepUsage);
                        applyInputBlock(state, pb.guardrailName(), pb.block(), pb.retractPrevious(), ctx);
                        emit(ctx.emitter(), new AgentEvent.StepFinished(
                                sessionId, state.runId, currentStepIndex, stepUsage,
                                stepResult.ttftMs(), stepResult.generationMs(), stepResult.totalMs(), Instant.now()));
                        stopOuterLoop = true;
                        break;
                    }

                    if (stepResult.outputGuardrailBlocked()) {
                        if (eagerDispatcher != null) {
                            eagerDispatcher.cancelAndDiscard();
                            eagerDispatcher = null;
                        }
                        ChatResponse response = stepResult.response();
                        Message.AssistantMessage refusalMsg = response.message();
                        state.totalUsage = state.totalUsage.plus(response.usage());
                        turnUsage = turnUsage.plus(response.usage());
                        state.finalStopReason = StopReason.END_TURN;
                        state.terminationReason = RunTerminationReason.GUARDRAIL_BLOCKED;
                        if (!refusalMsg.content().isEmpty()) {
                            state.lastAssistant = refusalMsg;
                            appendMessage(refusalMsg, ctx);
                        } else {
                            // Never persist a 0-block empty AssistantMessage (RFC-022 §5.3 #4).
                            state.lastAssistant = null;
                        }
                        emit(ctx.emitter(), new AgentEvent.StepFinished(
                                sessionId, state.runId, currentStepIndex, response.usage(),
                                stepResult.ttftMs(), stepResult.generationMs(), stepResult.totalMs(), Instant.now()));
                        stopOuterLoop = true;
                        break;
                    }

                    SessionEntry assistantEntry = recordModelStepOutcome(state, stepResult, eagerDispatcher, ctx);
                    if (state.finalStopReason == StopReason.ERROR) {
                        eagerDispatcher = null;
                    }
                    turnUsage = turnUsage.plus(stepResult.response().usage());

                    List<ContentBlock.ToolCallBlock> toolCalls = state.lastAssistant.toolCalls();
                    if (toolCalls.isEmpty()) {
                        NoToolCallsDecision decision = handleNoToolCallsBranch(
                                state, turnIndex, eagerDispatcher, stepInTurn, ctx);
                        eagerDispatcher = null;
                        if (decision.stopOuterLoop()) {
                            stopOuterLoop = true;
                            break;
                        }
                        if (decision.continueLoop()) {
                            pendingGate = decision.pendingGate();
                            forceFinalizationNoTools |= decision.forceFinalizationNoTools();
                            continue;
                        }
                        prefetchedFollowUp = decision.prefetchedFollowUp();
                        break;
                    }

                    ToolBatchExecutor.ToolBatchOutcome batchOutcome = toolBatchExecutor.executeToolBatch(
                            state.runId, ctx.windowState(), turnIndex, currentStepIndex, stepInTurn,
                            assistantEntry.id(), toolCalls,
                            stepResult.projectionSnapshot(), stepResult.toolCatalog(),
                            stepResult.effectiveRunConfig(), stepResult.effectiveBinding(),
                            controlPlane::drainSteeringMerged, ctx.signal(), ctx.inheritedAttributes(),
                            ctx.emitter(), ctx.fencingToken(), eagerDispatcher,
                            state.activeProfileId, state.handoffCount);
                    eagerDispatcher = null;
                    BatchCommitOutcome commitOutcome = commitToolBatchOutcome(
                            state, turnIndex, toolCalls, batchOutcome, stepResult.toolCatalog(), stepInTurn, ctx);
                    if (commitOutcome.decision() == BatchCommitDecision.STOP_OUTER_LOOP) {
                        stopOuterLoop = true;
                        break;
                    }
                    if (commitOutcome.decision() == BatchCommitDecision.END_TURN) {
                        break;
                    }
                    pendingGate = commitOutcome.pendingGate();
                } finally {
                    if (eagerDispatcher != null) {
                        eagerDispatcher.cancelAndDiscard();
                    }
                }
            }
        } finally {
            if (pendingGate != null) {
                pendingGate.close();
            }
        }

        return new TurnOutcome(turnUsage, stopOuterLoop, prefetchedFollowUp);
    }

    private PreStepDecision enforceStepQuota(RunLoopState<?> state,
                                             int turnIndex,
                                             int nextStepIndex,
                                             AgentSession.ModelBinding binding,
                                             ParallelGuardrailGate pendingGate,
                                             Message.UserMessage stagedInitialMessage,
                                             RunExecutionContext ctx) {
        QuotaPolicy policy = runtime.quotaPolicy();
        if (policy == null || state.quotaLease == null) {
            return PreStepDecision.CONTINUE;
        }
        ModelSpec model = binding != null ? binding.model() : null;
        int estInputTokens = estimateStepInputTokens(ctx, pendingGate, stagedInitialMessage);
        int maxOutputTokens = ctx.runConfig().maxOutputTokens() != null
                ? ctx.runConfig().maxOutputTokens()
                : (model != null ? model.maxOutputTokens() : 0);

        for (int throttleAttempt = 0; ; throttleAttempt++) {
            QuotaPolicy.StepQuotaRequest stepRequest = new QuotaPolicy.StepQuotaRequest(
                    turnIndex,
                    nextStepIndex,
                    model,
                    estInputTokens,
                    maxOutputTokens,
                    state.totalUsage,
                    state.totalCostUsd
            );
            QuotaPolicy.StepQuotaDecision decision = policy.checkBeforeStep(state.quotaLease, stepRequest);
            if (decision == null) {
                throw new IllegalStateException("QuotaPolicy.checkBeforeStep returned null");
            }
            if (decision instanceof QuotaPolicy.StepQuotaDecision.Allow) {
                return PreStepDecision.CONTINUE;
            }
            if (decision instanceof QuotaPolicy.StepQuotaDecision.Deny deny) {
                emit(ctx.emitter(), new AgentEvent.QuotaExceeded(
                        sessionId, state.runId, deny.quotaType(), deny.reason(), deny.retryAfter(), Instant.now()));
                state.finalStopReason = StopReason.MAX_TOKENS;
                state.terminationReason = RunTerminationReason.QUOTA_EXCEEDED;
                return PreStepDecision.STOP_OUTER_LOOP;
            }
            if (decision instanceof QuotaPolicy.StepQuotaDecision.Throttle throttle) {
                if (throttleAttempt >= MAX_THROTTLE_ITERATIONS) {
                    emit(ctx.emitter(), new AgentEvent.QuotaExceeded(
                            sessionId, state.runId, "THROTTLE_EXHAUSTED",
                            "Step quota throttle limit exceeded", throttle.delay(), Instant.now()));
                    state.finalStopReason = StopReason.MAX_TOKENS;
                    state.terminationReason = RunTerminationReason.QUOTA_EXCEEDED;
                    return PreStepDecision.STOP_OUTER_LOOP;
                }
                Duration delay = throttle.delay();
                Duration maxRunDuration = ctx.runConfig().maxRunDuration();
                if (maxRunDuration != null && !maxRunDuration.isZero() && !maxRunDuration.isNegative()) {
                    Duration elapsed = Duration.between(state.runStartedAt, Instant.now());
                    Duration remaining = maxRunDuration.minus(elapsed);
                    if (remaining.isZero() || remaining.isNegative()) {
                        state.finalStopReason = StopReason.MAX_TOKENS;
                        state.terminationReason = RunTerminationReason.DURATION_BUDGET_EXHAUSTED;
                        return PreStepDecision.STOP_OUTER_LOOP;
                    }
                    if (delay.compareTo(remaining) > 0) {
                        delay = remaining;
                    }
                }
                if (!delay.isZero() && !delay.isNegative()) {
                    awaitAbortableDelay(delay, ctx.signal());
                }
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
                continue;
            }
            throw new IllegalStateException("Unhandled StepQuotaDecision: " + decision);
        }
    }

    private static void awaitAbortableDelay(Duration delay, AbortSignal signal) {
        signal.throwIfAborted();
        long nanos = delay.toNanos();
        if (nanos <= 0L) {
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        AutoCloseable hook = signal.onAbort(latch::countDown);
        try {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            latch.await(nanos, TimeUnit.NANOSECONDS);
            signal.throwIfAborted();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new AbortSignal.AbortedException("Interrupted during quota throttle wait");
        } finally {
            try {
                hook.close();
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
        }
    }

    private int estimateStepInputTokens(RunExecutionContext ctx,
                                        ParallelGuardrailGate pendingGate,
                                        Message.UserMessage stagedInitialMessage) {
        TokenEstimator estimator = ctx.runConfig().contextStrategy() instanceof ContextPipeline cp
                ? cp.tokenEstimator()
                : HeuristicTokenEstimator.DEFAULT;
        List<Message> projected = ctx.windowState().projection().messages();
        int tokens = estimator.estimateMessages(projected);
        if (pendingGate != null) {
            tokens += estimator.estimateMessage(pendingGate.stagedMessage());
        }
        if (stagedInitialMessage != null) {
            tokens += estimator.estimateMessage(stagedInitialMessage);
        }
        return Math.max(0, tokens);
    }

    private BlockingEvalOutcome evaluateBlockingInputGuardrails(RunLoopState<?> state,
                                                                int turnIndex,
                                                                InputGuardrail.Source source,
                                                                Message.UserMessage message,
                                                                RunExecutionContext ctx) {
        List<InputGuardrail> all = ctx.runConfig().inputGuardrails();
        if (all.isEmpty()) {
            return BlockingEvalOutcome.allowed(message);
        }
        Message.UserMessage effective = message;
        Map<String, Map<String, Object>> sessionState = null;
        Map<String, Object> attrs = null;
        for (InputGuardrail guardrail : all) {
            if (guardrail.executionMode() != InputGuardrail.ExecutionMode.BLOCKING) {
                continue;
            }
            if (sessionState == null) {
                sessionState = ctx.windowState().projection().state();
                attrs = ToolInvocationRunner.buildResolutionAttributes(
                        ctx.inheritedAttributes(), ctx.runConfig().toolAttributes());
            }
            InputGuardrail.Context gCtx = new InputGuardrail.Context(
                    sessionId, state.runId, turnIndex, principal, source,
                    effective, sessionState, attrs, ctx.signal());
            InputGuardrail.Result result = guardrail.evaluate(gCtx);
            if (result == null) {
                throw new IllegalStateException("InputGuardrail '" + guardrail.name() + "' returned null");
            }
            if (result instanceof InputGuardrail.Result.Allow) {
                continue;
            }
            if (result instanceof InputGuardrail.Result.Modify mod) {
                Message.UserMessage sanitized = mod.sanitizedMessage();
                Object consumedIds = effective.metadata().get(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS);
                if (consumedIds != null && !sanitized.metadata().containsKey(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS)) {
                    Map<String, Object> mergedMeta = new LinkedHashMap<>(sanitized.metadata());
                    mergedMeta.put(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS, consumedIds);
                    sanitized = new Message.UserMessage(sanitized.content(), mergedMeta);
                }
                effective = sanitized;
                emit(ctx.emitter(), new AgentEvent.GuardrailTriggered(
                        sessionId, state.runId, GuardrailDirection.INPUT, guardrail.name(),
                        mod.code(), mod.reason(), GuardrailAction.MODIFY, false, Instant.now()));
            } else if (result instanceof InputGuardrail.Result.Block block) {
                applyInputBlock(state, guardrail.name(), block, false, ctx);
                return BlockingEvalOutcome.BLOCKED;
            } else {
                throw new IllegalStateException("Unhandled InputGuardrail.Result: " + result);
            }
        }
        return BlockingEvalOutcome.allowed(effective);
    }

    private ParallelGuardrailGate launchParallelGateIfNeeded(RunLoopState<?> state,
                                                             int turnIndex,
                                                             InputGuardrail.Source source,
                                                             Message.UserMessage effectiveMessage,
                                                             Runnable onCommitSideEffect,
                                                             RunExecutionContext ctx) {
        List<InputGuardrail> all = ctx.runConfig().inputGuardrails();
        if (all.isEmpty()) {
            return null;
        }
        List<InputGuardrail> parallel = null;
        for (InputGuardrail g : all) {
            if (g.executionMode() == InputGuardrail.ExecutionMode.PARALLEL_TRIPWIRE) {
                if (parallel == null) {
                    parallel = new ArrayList<>();
                }
                parallel.add(g);
            }
        }
        if (parallel == null) {
            return null;
        }
        Map<String, Map<String, Object>> sessionState = ctx.windowState().projection().state();
        Map<String, Object> attrs = ToolInvocationRunner.buildResolutionAttributes(
                ctx.inheritedAttributes(), ctx.runConfig().toolAttributes());
        return ParallelGuardrailGate.launch(
                runtime.toolExecutor(),
                parallel,
                sessionId,
                state.runId,
                turnIndex,
                principal,
                source,
                effectiveMessage,
                sessionState,
                attrs,
                runtime.bufferOutputUntilParallelGuardrailsPass(),
                onCommitSideEffect,
                ctx.signal()
        );
    }

    private void applyInputBlock(RunLoopState<?> state,
                                 String guardrailName,
                                 InputGuardrail.Result.Block block,
                                 boolean retractPrevious,
                                 RunExecutionContext ctx) {
        emit(ctx.emitter(), new AgentEvent.GuardrailTriggered(
                sessionId, state.runId, GuardrailDirection.INPUT, guardrailName,
                block.code(), block.reason(), GuardrailAction.BLOCK, retractPrevious, Instant.now()));

        String fallback = block.fallbackMessage() != null ? block.fallbackMessage() : "";
        Message.AssistantMessage refusal = null;
        if (!fallback.isEmpty()) {
            Map<String, Object> refusalMeta = new LinkedHashMap<>();
            refusalMeta.put("guardrailBlocked", Boolean.TRUE);
            refusalMeta.put("guardrailName", guardrailName != null ? guardrailName : "");
            refusalMeta.put("guardrailCode", block.code());
            refusalMeta.put("guardrailReason", block.reason());
            refusal = new Message.AssistantMessage(
                    List.of(new ContentBlock.TextBlock(fallback)),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    refusalMeta);
        }

        InputGuardrail.HistoryPolicy policy = block.historyPolicy();
        if (policy == InputGuardrail.HistoryPolicy.PERSIST_REDACTED) {
            Map<String, Object> redactedMeta = new LinkedHashMap<>();
            redactedMeta.put("guardrailRedacted", Boolean.TRUE);
            redactedMeta.put("guardrailName", guardrailName != null ? guardrailName : "");
            redactedMeta.put("guardrailCode", block.code());
            appendMessage(Message.UserMessage.of("[REDACTED BY INPUT GUARDRAIL: " + block.code() + "]", redactedMeta), ctx);
            if (refusal != null) {
                appendMessage(refusal, ctx);
            }
        } else if (policy == InputGuardrail.HistoryPolicy.PERSIST_REFUSAL_ONLY) {
            if (refusal != null) {
                appendMessage(refusal, ctx);
            }
        }
        // HistoryPolicy.OMIT persists nothing.

        if (refusal != null) {
            emit(ctx.emitter(), new AgentEvent.TextDelta(sessionId, state.runId, fallback, Instant.now()));
            state.lastAssistant = refusal;
        } else {
            state.lastAssistant = null;
        }
        state.finalStopReason = StopReason.END_TURN;
        state.terminationReason = RunTerminationReason.GUARDRAIL_BLOCKED;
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
        String assistantEntryId = (stepResult.assistantMessageEntryId() != null && !stepResult.assistantMessageEntryId().isBlank())
                ? stepResult.assistantMessageEntryId()
                : UUID.randomUUID().toString();
        SessionEntry assistantEntry = appendMessageWithId(assistantEntryId, state.lastAssistant, ctx);
        emit(ctx.emitter(), new AgentEvent.StepFinished(
                sessionId, state.runId, state.totalSteps, response.usage(),
                stepResult.ttftMs(), stepResult.generationMs(), stepResult.totalMs(), Instant.now()));
        return assistantEntry;
    }

    private <T> NoToolCallsDecision handleNoToolCallsBranch(RunLoopState<T> state,
                                                            int turnIndex,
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
            List<String> steerCmdIds = controlPlane.consumeClaimedSteerCommandIds();
            Map<String, Object> steerMeta = new LinkedHashMap<>();
            steerMeta.put("steering", true);
            if (!steerCmdIds.isEmpty()) {
                steerMeta.put(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS, steerCmdIds);
            }
            Message.UserMessage rawSteer = Message.UserMessage.of(lateSteering, steerMeta);
            BlockingEvalOutcome outcome = evaluateBlockingInputGuardrails(
                    state, turnIndex, InputGuardrail.Source.STEERING, rawSteer, ctx);
            if (outcome.blocked()) {
                controlPlane.commitClaimedCommands(steerCmdIds);
                return NoToolCallsDecision.STOP_OUTER_LOOP;
            }
            Message.UserMessage steerMsg = outcome.message();
            Runnable emitSteering = () -> emit(ctx.emitter(), new AgentEvent.SteeringApplied(
                    sessionId, state.runId, steerMsg.plainText(), 0, Instant.now()));
            ParallelGuardrailGate gate = launchParallelGateIfNeeded(
                    state, turnIndex, InputGuardrail.Source.STEERING, steerMsg, emitSteering, ctx);
            if (gate != null) {
                return NoToolCallsDecision.continueWithGate(gate);
            }
            emitSteering.run();
            appendMessage(steerMsg, ctx);
            return NoToolCallsDecision.CONTINUE;
        }
        if (state.structuredTask != null) {
            return tryDecodeOrRetryStructuredOutput(state, ctx);
        }
        if (canDrainMidTurnInject(state, stepInTurn, ctx)) {
            ControlPlaneBridge.InjectedBatch batch = controlPlane.drainInjectMerged();
            if (batch != null) {
                Message.UserMessage rawInject = batch.toUserMessage();
                BlockingEvalOutcome outcome = evaluateBlockingInputGuardrails(
                        state, turnIndex, InputGuardrail.Source.CONTEXT_INJECT, rawInject, ctx);
                if (outcome.blocked()) {
                    controlPlane.commitConsumedIdsFromMessage(rawInject);
                    return NoToolCallsDecision.STOP_OUTER_LOOP;
                }
                Message.UserMessage injectMsg = outcome.message();
                Runnable emitInject = () -> emit(ctx.emitter(), new AgentEvent.ContextInjected(
                        sessionId, state.runId, batch.primarySource(),
                        ControlPlaneBridge.textPreview(injectMsg.plainText()), batch.count(), Instant.now()));
                ParallelGuardrailGate gate = launchParallelGateIfNeeded(
                        state, turnIndex, InputGuardrail.Source.CONTEXT_INJECT, injectMsg, emitInject, ctx);
                if (gate != null) {
                    return NoToolCallsDecision.continueWithGate(gate);
                }
                emitInject.run();
                appendMessage(injectMsg, ctx);
                return NoToolCallsDecision.CONTINUE;
            }
        }
        return NoToolCallsDecision.BREAK;
    }

    private <T> NoToolCallsDecision tryDecodeOrRetryStructuredOutput(RunLoopState<T> state,
                                                                     RunExecutionContext ctx) {
        Optional<RunControlPlane.Command.FollowUp> fu = controlPlane.pollFollowUp();
        if (fu.isPresent()) {
            return new NoToolCallsDecision(false, false, false, fu.get().text(), null);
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
                // Internal structuredOutputRetry prompts are intentionally skipped by InputGuardrail (RFC-022 §4.5).
                appendMessage(Message.UserMessage.of(
                        buildStructuredRetryPrompt(validationEx),
                        Map.of("structuredOutputRetry", true)), ctx);
                return NoToolCallsDecision.RETRY_FINALIZATION;
            }
            return NoToolCallsDecision.BREAK;
        }
    }

    private BatchCommitOutcome commitToolBatchOutcome(RunLoopState<?> state,
                                                      int turnIndex,
                                                      List<ContentBlock.ToolCallBlock> allCalls,
                                                      ToolBatchExecutor.ToolBatchOutcome batchOutcome,
                                                      ResolvedToolCatalog toolCatalog,
                                                      int stepInTurn,
                                                      RunExecutionContext ctx) {
        if (batchOutcome.suspendedApproval() != null) {
            state.finalStopReason = StopReason.TOOL_USE;
            state.terminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
            state.pendingApprovalInfo = batchOutcome.suspendedApproval();
            return BatchCommitOutcome.STOP_OUTER_LOOP;
        }
        appendMessage(
                new Message.ToolMessage(List.copyOf(batchOutcome.results()), batchOutcome.metadata()),
                ctx);
        if (batchOutcome.handoffTargetProfileId() != null) {
            state.activeProfileId = batchOutcome.handoffTargetProfileId();
            state.handoffCount = batchOutcome.handoffCount();
        }
        controlPlane.pollAbort(state.runId, ctx.controller());
        ctx.signal().throwIfAborted();

        if (batchOutcome.steeringText() != null) {
            List<String> steerCmdIds = controlPlane.consumeClaimedSteerCommandIds();
            Map<String, Object> steerMeta = new LinkedHashMap<>();
            steerMeta.put("steering", true);
            if (!steerCmdIds.isEmpty()) {
                steerMeta.put(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS, steerCmdIds);
            }
            Message.UserMessage rawSteer = Message.UserMessage.of(batchOutcome.steeringText(), steerMeta);
            BlockingEvalOutcome outcome = evaluateBlockingInputGuardrails(
                    state, turnIndex, InputGuardrail.Source.STEERING, rawSteer, ctx);
            if (outcome.blocked()) {
                controlPlane.commitClaimedCommands(steerCmdIds);
                return BatchCommitOutcome.STOP_OUTER_LOOP;
            }
            Message.UserMessage steerMsg = outcome.message();
            int skippedCount = batchOutcome.skippedCount();
            Runnable emitSteering = () -> emit(ctx.emitter(), new AgentEvent.SteeringApplied(
                    sessionId, state.runId, steerMsg.plainText(), skippedCount, Instant.now()));
            ParallelGuardrailGate gate = launchParallelGateIfNeeded(
                    state, turnIndex, InputGuardrail.Source.STEERING, steerMsg, emitSteering, ctx);
            if (gate != null) {
                return BatchCommitOutcome.continueWithGate(gate);
            }
            emitSteering.run();
            appendMessage(steerMsg, ctx);
            return BatchCommitOutcome.CONTINUE;
        }
        if (shouldEndTurnAfterBatch(state, allCalls, batchOutcome, toolCatalog)) {
            state.finalStopReason = StopReason.END_TURN;
            state.terminationReason = RunTerminationReason.COMPLETED;
            return BatchCommitOutcome.END_TURN;
        }
        if (canDrainMidTurnInject(state, stepInTurn, ctx)) {
            ControlPlaneBridge.InjectedBatch batch = controlPlane.drainInjectMerged();
            if (batch != null) {
                Message.UserMessage rawInject = batch.toUserMessage();
                BlockingEvalOutcome outcome = evaluateBlockingInputGuardrails(
                        state, turnIndex, InputGuardrail.Source.CONTEXT_INJECT, rawInject, ctx);
                if (outcome.blocked()) {
                    controlPlane.commitConsumedIdsFromMessage(rawInject);
                    return BatchCommitOutcome.STOP_OUTER_LOOP;
                }
                Message.UserMessage injectMsg = outcome.message();
                Runnable emitInject = () -> emit(ctx.emitter(), new AgentEvent.ContextInjected(
                        sessionId, state.runId, batch.primarySource(),
                        ControlPlaneBridge.textPreview(injectMsg.plainText()), batch.count(), Instant.now()));
                ParallelGuardrailGate gate = launchParallelGateIfNeeded(
                        state, turnIndex, InputGuardrail.Source.CONTEXT_INJECT, injectMsg, emitInject, ctx);
                if (gate != null) {
                    return BatchCommitOutcome.continueWithGate(gate);
                }
                emitInject.run();
                appendMessage(injectMsg, ctx);
                return BatchCommitOutcome.CONTINUE;
            }
        }
        return BatchCommitOutcome.CONTINUE;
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

    private TurnInput pollNextFollowUpOrInject(RunLoopState<?> state, RunExecutionContext ctx) {
        Message.UserMessage followUp = controlPlane.pollNextFollowUp(ctx.nudgedSinceLastFollowUpPoll());
        if (followUp != null) {
            return new TurnInput(followUp, InputGuardrail.Source.FOLLOW_UP);
        }
        if (state.structuredTask == null) {
            ControlPlaneBridge.InjectedBatch batch = controlPlane.drainInjectMerged();
            if (batch != null) {
                return new TurnInput(batch.toUserMessage(), InputGuardrail.Source.CONTEXT_INJECT);
            }
        }
        return null;
    }

    private static InputGuardrail.Source resolveInitialInputSource(Message.UserMessage message,
                                                                   Map<String, Object> inheritedAttributes) {
        if (message != null && Boolean.TRUE.equals(message.metadata().get(ControlPlaneBridge.META_INJECTED))) {
            return InputGuardrail.Source.CONTEXT_INJECT;
        }
        if (inheritedAttributes != null) {
            Object trigger = inheritedAttributes.get(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE);
            if ("HANDOFF_FOLLOW_UP".equals(trigger)) {
                return InputGuardrail.Source.FOLLOW_UP;
            }
        }
        return InputGuardrail.Source.USER_PROMPT;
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
                                            ToolBatchExecutor.ToolBatchOutcome batchOutcome,
                                            ResolvedToolCatalog toolCatalog) {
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
            AgentTool tool = toolCatalog.get(call.name());
            if (tool == null || !tool.endsTurnOnSuccess()) {
                return false;
            }
        }
        return true;
    }

    private SessionEntry appendMessage(Message message, RunExecutionContext ctx) {
        return appendMessageWithId(UUID.randomUUID().toString(), message, ctx);
    }

    private SessionEntry appendMessageWithId(String entryId, Message message, RunExecutionContext ctx) {
        SessionEntry appended = ctx.windowState().appendFenced(ctx.fencingToken(), parentId ->
                new SessionEntry.MessageEntry(entryId, parentId, Instant.now(), message));
        controlPlane.commitConsumedIdsFromMessage(message);
        return appended;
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

    private record TurnInput(Message.UserMessage message, InputGuardrail.Source source) {}

    private record BlockingEvalOutcome(boolean blocked, Message.UserMessage message) {
        static final BlockingEvalOutcome BLOCKED = new BlockingEvalOutcome(true, null);

        static BlockingEvalOutcome allowed(Message.UserMessage message) {
            return new BlockingEvalOutcome(false, message);
        }
    }

    private static final class RunLoopState<T> {
        final String runId;
        final Instant runStartedAt;
        final StructuredOutputTask<T> structuredTask;
        final QuotaPolicy.QuotaLease quotaLease;
        TokenUsage totalUsage = TokenUsage.ZERO;
        double totalCostUsd;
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
        String activeProfileId;
        int handoffCount;

        RunLoopState(String runId,
                     Instant runStartedAt,
                     StructuredOutputTask<T> structuredTask,
                     QuotaPolicy.QuotaLease quotaLease) {
            this.runId = runId;
            this.runStartedAt = runStartedAt;
            this.structuredTask = structuredTask;
            this.quotaLease = quotaLease;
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

    private record BatchCommitOutcome(BatchCommitDecision decision, ParallelGuardrailGate pendingGate) {
        static final BatchCommitOutcome CONTINUE = new BatchCommitOutcome(BatchCommitDecision.CONTINUE, null);
        static final BatchCommitOutcome END_TURN = new BatchCommitOutcome(BatchCommitDecision.END_TURN, null);
        static final BatchCommitOutcome STOP_OUTER_LOOP = new BatchCommitOutcome(BatchCommitDecision.STOP_OUTER_LOOP, null);

        static BatchCommitOutcome continueWithGate(ParallelGuardrailGate gate) {
            return new BatchCommitOutcome(BatchCommitDecision.CONTINUE, gate);
        }
    }

    private record NoToolCallsDecision(
            boolean continueLoop,
            boolean forceFinalizationNoTools,
            boolean stopOuterLoop,
            String prefetchedFollowUp,
            ParallelGuardrailGate pendingGate
    ) {
        static final NoToolCallsDecision BREAK = new NoToolCallsDecision(false, false, false, null, null);
        static final NoToolCallsDecision CONTINUE = new NoToolCallsDecision(true, false, false, null, null);
        static final NoToolCallsDecision RETRY_FINALIZATION = new NoToolCallsDecision(true, true, false, null, null);
        static final NoToolCallsDecision STOP_OUTER_LOOP = new NoToolCallsDecision(false, false, true, null, null);

        static NoToolCallsDecision continueWithGate(ParallelGuardrailGate gate) {
            return new NoToolCallsDecision(true, false, false, null, gate);
        }
    }

    private record TurnOutcome(TokenUsage turnUsage, boolean stopOuterLoop, String prefetchedFollowUp) {}
}
