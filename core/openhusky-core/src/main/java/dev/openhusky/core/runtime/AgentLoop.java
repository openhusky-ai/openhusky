package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.durable.ApprovalDecisionKind;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.DurableApprovalRecord;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.quota.QuotaPolicy;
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

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final Supplier<Long> externalMutationVersionSupplier;
    private final ToolInvocationRunner toolRunner;
    final ToolBatchExecutor toolBatchExecutor;
    private final ControlPlaneBridge controlPlane;
    final ModelStepExecutor modelStepExecutor;
    final ApprovalCheckpointRecovery approvalRecovery;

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
        return executeRunEnvelope(ctx, structuredTask, "USER_PROMPT", null, state -> {
            state.frame.activeProfileId = ProfileResolver.resolveActiveProfileId(
                    runtime, ctx.windowState().projection().activeProfile());
            state.frame.initial = initialTurn;
            drainFollowUpTurns(state, Phase.PROCESS_INPUT);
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
        return executeRunEnvelope(ctx, (StructuredOutputTask<Void>) null, "RESUME_APPROVAL", claimApproval, state -> {
            state.turnsExecuted = 1;
            TurnFrame frame = state.frame;
            frame.turnIndex = Math.max(1, pending.turnIndex());
            frame.stepInTurn = Math.max(1, pending.stepInTurn());
            frame.activeProfileId = ProfileResolver.resolveActiveProfileId(runtime, frame.window.projection().activeProfile());
            Object hc = pending.metadata().get("handoffCount");
            frame.handoffCount = (hc instanceof Number num) ? Math.max(0, num.intValue()) : 0;

            state.pollAbort(frame);
            var resumed = approvalRecovery.executeResumedPendingTool(
                    frame.runId, frame.window, branch, stepSnapshot, pending, decision,
                    frame.config, frame.controller, frame.fencingToken, ctx.inheritedAttributes(),
                    frame.emitter, frame.activeProfileId, frame.handoffCount);
            state.resumed = new ResumedBatch(pending, stepSnapshot, resumed);
            drainFollowUpTurns(state, Phase.EXECUTE_TOOLS);
        }).runResult();
    }

    @FunctionalInterface
    private interface RunEnvelopeBody<T> {
        void execute(DirectTurnHost<T> state);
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
        Duration duration = ctx.runConfig().maxRunDuration();
        Instant deadline = duration == null || duration.isNegative() || duration.isZero()
                ? null : runStartedAt.plus(duration);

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
                quotaLease = TurnDecisions.acquire(quotaPolicy, sessionId, runId, principal,
                        defaultTriggerSource, ctx.runConfig(), ctx.inheritedAttributes());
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
                releaseQuotaLeaseQuietly(quotaPolicy, quotaLease, RunTerminationReason.ERROR,
                        TokenUsage.ZERO, 0.0, 0, 0, AbortableTaskExecutor.elapsedMillis(runStartedNanos));
                controlPlane.drainTrailingAborts(runId);
                controlPlane.resetSteeringBuffer();
                ctx.activeRunIdRef().compareAndSet(runId, null);
                throw ex;
            }
        }

        DirectTurnHost<T> state = new DirectTurnHost<>(ctx, runId, deadline, structuredTask, quotaLease);
        RunTerminationReason finalReasonForQuota = RunTerminationReason.COMPLETED;

        try {
            Map<String, Map<String, Object>> initialState = ctx.windowState().projection().state();
            emit(emitter, new AgentEvent.RunStarted(sessionId, runId, runStartedAt, initialState));
            body.execute(state);

            controlPlane.drainTrailingAborts(runId);
            finalReasonForQuota = state.terminationReason;
            CancelTiming cancelTiming = state.terminationReason == RunTerminationReason.ABORTED
                    ? buildCancelTiming(signal, state.abortOutputStoppedAt)
                    : null;
            long durationMs = AbortableTaskExecutor.elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, state.finalStopReason, state.terminationReason,
                    state.frame.usage, durationMs, cancelTiming, Instant.now()));
            RunResult runResult = new RunResult(
                    sessionId, runId, state.lastAssistant, state.finalStopReason, state.terminationReason,
                    state.frame.usage, state.turnsExecuted, state.frame.totalSteps, durationMs,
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
                    state.frame.usage, durationMs, cancelTiming, Instant.now()));
            RunResult abortedResult = new RunResult(
                    sessionId, runId, state.lastAssistant, StopReason.ABORTED, RunTerminationReason.ABORTED,
                    state.frame.usage, state.turnsExecuted, state.frame.totalSteps, durationMs, null, cancelTiming);
            return new StructuredLoopOutcome<>(abortedResult, null, false, aborted);
        } catch (Exception ex) {
            finalReasonForQuota = RunTerminationReason.ERROR;
            controlPlane.drainTrailingAborts(runId);
            long durationMs = AbortableTaskExecutor.elapsedMillis(runStartedNanos);
            emit(emitter, new AgentEvent.RunError(sessionId, runId, ex.getMessage(), ex, Instant.now()));
            emit(emitter, new AgentEvent.RunFinished(
                    sessionId, runId, StopReason.ERROR, RunTerminationReason.ERROR,
                    state.frame.usage, durationMs, null, Instant.now()));
            throw ex;
        } finally {
            releaseQuotaLeaseQuietly(quotaPolicy, quotaLease, finalReasonForQuota,
                    state.frame.usage, state.frame.totalCostUsd, state.turnsExecuted, state.frame.totalSteps,
                    AbortableTaskExecutor.elapsedMillis(runStartedNanos));
            controlPlane.resetSteeringBuffer();
            ctx.activeRunIdRef().compareAndSet(runId, null);
        }
    }

    private void releaseQuotaLeaseQuietly(QuotaPolicy quotaPolicy,
                                          QuotaPolicy.QuotaLease quotaLease,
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
        TurnDecisions.release(quotaPolicy, quotaLease, summary);
    }

    Exit runTurn(TurnFrame frame, Phase entry, TurnExecutionHost host) {
        Phase phase = entry;
        try {
            while (true) {
                Exit early = host.enter(phase, frame);
                if (early != null) return early;
                Route route = switch (phase) {
                    case PROCESS_INPUT -> processInput(frame, host);
                    case CALL_MODEL -> callModel(frame, host);
                    case EXECUTE_TOOLS -> executeTools(frame, host);
                    case ROUTE_AFTER_TOOLS -> routeAfterTools(frame, host);
                };
                if (route instanceof Exit exit) return exit;
                if (!(route instanceof Phase next)) throw new IllegalStateException("Missing turn transition");
                host.commitNext(frame, next);
                if (next == Phase.CALL_MODEL) frame.clearStepState();
                phase = next;
            }
        } finally {
            frame.fresh = null;
            try {
                frame.discardEager();
            } finally {
                if (frame.gate != null) frame.gate.close();
            }
        }
    }

    private Route processInput(TurnFrame frame, TurnExecutionHost host) {
        if (frame.initial == null) return Phase.CALL_MODEL;
        return acceptForModel(frame.initial, frame, host);
    }

    private Route callModel(TurnFrame frame, TurnExecutionHost host) {
        if (frame.reply == null) {
            Exit exit = invokeModel(frame, host);
            if (exit != null) return exit;
        }
        Reply reply = frame.reply;
        if (reply.message().hasToolCalls()) return Phase.EXECUTE_TOOLS;
        frame.discardEager();
        if (frame.lateInputCommitted) return Phase.CALL_MODEL;

        TurnInput steering = host.claim(InputGuardrail.Source.STEERING, frame);
        if (steering != null) return acceptForModel(steering, frame, host);
        Route text = host.onText(frame);
        if (text != null) return text;
        TurnInput inject = claimInjection(frame, host);
        if (inject != null) return acceptForModel(inject, frame, host);
        return new End(TurnDecisions.textReason(reply.doomLoopBroken(), reply.stop()), reply.stop());
    }

    private Exit invokeModel(TurnFrame frame, TurnExecutionHost host) {
        EffectiveRunConfig config = frame.config;
        RunTerminationReason stop = TurnDecisions.stepStop(frame.totalTokens, config.maxTotalTokensPerRun(),
                frame.deadlineAt, frame.now, frame.stepInTurn, config.maxStepsPerTurn());
        if (stop != null) return new End(stop, StopReason.MAX_TOKENS);

        AgentProfile profile = ProfileResolver.resolveActiveProfile(runtime, frame.activeProfileId);
        AgentSession.ModelBinding binding = profile != null
                ? ProfileResolver.resolveModelBinding(runtime, profile, config, principal,
                        config.sessionModelBindingSupplier().get())
                : config.modelBindingSupplier().get();
        if (frame.quotaLease != null) {
            var staged = frame.gate == null ? frame.stagedInput : frame.gate.stagedMessage();
            var request = TurnDecisions.stepRequest(config, frame.window, binding, staged,
                    frame.turnIndex, frame.totalSteps + 1, frame.usage, frame.totalCostUsd);
            Exit exit = TurnDecisions.checkQuota(runtime.quotaPolicy(), frame.quotaLease, request,
                    frame.deadlineAt, frame.now, frame.controller.signal(), () -> host.afterThrottle(frame),
                    () -> new End(RunTerminationReason.DURATION_BUDGET_EXHAUSTED, StopReason.MAX_TOKENS),
                    deny -> new Denied(deny.quotaType(), deny.reason(), deny.retryAfter()));
            if (exit != null) return exit;
        }

        var result = host.invoke(frame, binding);
        frame.fresh = result;
        frame.eager = result.eagerDispatcher();
        ModelDisposition disposition = result.parallelInputBlock() != null ? ModelDisposition.INPUT_BLOCK
                : result.outputGuardrailBlocked() ? ModelDisposition.OUTPUT_BLOCK : ModelDisposition.ANSWER;
        return host.recordModel(frame, result, disposition);
    }

    private Route executeTools(TurnFrame frame, TurnExecutionHost host) {
        Exit exit = host.executeBatch(frame);
        frame.fresh = null;
        frame.eager = null;
        if (exit != null) return exit;
        if (frame.steering != null) {
            Exit blocked = host.accept(frame.steering, frame);
            if (blocked != null) return blocked;
        }
        return Phase.ROUTE_AFTER_TOOLS;
    }

    private Route routeAfterTools(TurnFrame frame, TurnExecutionHost host) {
        BatchFacts facts = frame.batch;
        if (!frame.structured && !facts.steered() && facts.skippedCount() == 0
                && facts.handoffTargetProfileId() == null
                && TurnDecisions.allSuccessful(facts.calls(), facts.message().toolResults())
                && TurnDecisions.allEndTurn(facts.calls(), host.endTurnCatalog(frame))) {
            return new End(RunTerminationReason.COMPLETED, StopReason.END_TURN);
        }
        TurnInput inject = claimInjection(frame, host);
        return inject == null ? Phase.CALL_MODEL : acceptForModel(inject, frame, host);
    }

    private TurnInput claimInjection(TurnFrame frame, TurnExecutionHost host) {
        if (frame.structured || !TurnDecisions.canInject(frame.totalTokens, frame.config,
                frame.deadlineAt, frame.now, frame.stepInTurn)) return null;
        return host.claim(InputGuardrail.Source.CONTEXT_INJECT, frame);
    }

    private Route acceptForModel(TurnInput input, TurnFrame frame, TurnExecutionHost host) {
        Exit exit = host.accept(input, frame);
        return exit == null ? Phase.CALL_MODEL : exit;
    }

    private void drainFollowUpTurns(DirectTurnHost<?> host, Phase entry) {
        while (true) {
            TurnFrame frame = host.frame;
            Exit exit = runTurn(frame, entry, host);
            host.finish(exit);
            // 未通过初始准入或恢复中的原批次再次中止时，沿用原有的事件边界。
            if (entry == Phase.PROCESS_INPUT && host.turnsExecuted < frame.turnIndex) return;
            if (host.resumed != null) return;
            emit(frame.emitter, new AgentEvent.TurnFinished(sessionId, frame.runId, frame.turnIndex,
                    host.lastAssistant, frame.turnUsage, Instant.now()));
            if (host.stopsRun() || host.ctx.drainRequested().getAsBoolean()) return;
            TurnInput next = host.pollNextFollowUpOrInject();
            if (next == null) return;
            host.nextTurn(next);
            entry = Phase.PROCESS_INPUT;
        }
    }

    private record ResumedBatch(SessionEntry.PendingApprovalEntry pending, StepProjectionSnapshot snapshot,
                                ApprovalCheckpointRecovery.ResumedPendingContext context) {}

    private final class DirectTurnHost<T> implements TurnExecutionHost {
        final RunExecutionContext ctx;
        final StructuredOutputTask<T> structuredTask;
        TurnFrame frame;
        ResumedBatch resumed;
        ResolvedToolCatalog batchCatalog;
        Message.AssistantMessage lastAssistant;
        StopReason finalStopReason = StopReason.END_TURN;
        RunTerminationReason terminationReason = RunTerminationReason.COMPLETED;
        int turnsExecuted;
        int validationRetriesUsed;
        T structuredValue;
        boolean hasStructuredValue;
        Throwable structuredError;
        TurnInput prefetchedFollowUp;
        PendingApprovalInfo pendingApprovalInfo;
        Instant abortOutputStoppedAt;

        DirectTurnHost(RunExecutionContext ctx, String runId, Instant deadline, StructuredOutputTask<T> structuredTask,
                       QuotaPolicy.QuotaLease quotaLease) {
            this.ctx = ctx;
            this.structuredTask = structuredTask;
            frame = new TurnFrame(runId, ctx.windowState(), ctx.runConfig(), ctx.controller(), ctx.emitter(),
                    ctx.fencingToken(), quotaLease, deadline, Instant::now);
            frame.structured = structuredTask != null;
        }

        void nextTurn(TurnInput initial) {
            TurnFrame previous = frame;
            frame = new TurnFrame(previous.runId, previous.window, previous.config, previous.controller,
                    previous.emitter, previous.fencingToken, previous.quotaLease, previous.deadlineAt, previous.now);
            frame.initial = initial;
            frame.turnIndex = turnsExecuted + 1;
            frame.totalSteps = previous.totalSteps;
            frame.totalTokens = previous.totalTokens;
            frame.usage = previous.usage;
            frame.totalCostUsd = previous.totalCostUsd;
            frame.activeProfileId = previous.activeProfileId;
            frame.handoffCount = previous.handoffCount;
            frame.structured = previous.structured;
        }

        void finish(Exit exit) {
            if (exit instanceof End end) {
                terminationReason = end.reason();
                finalStopReason = end.stop();
                if (terminationReason == RunTerminationReason.ABORTED) abortOutputStoppedAt = Instant.now();
            } else if (exit instanceof Waiting waiting) {
                finalStopReason = StopReason.TOOL_USE;
                terminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
                pendingApprovalInfo = waiting.approval();
            } else if (exit instanceof Denied denied) {
                emit(frame.emitter, new AgentEvent.QuotaExceeded(sessionId, frame.runId,
                        denied.type(), denied.reason(), denied.retryAfter(), Instant.now()));
                finalStopReason = StopReason.MAX_TOKENS;
                terminationReason = RunTerminationReason.QUOTA_EXCEEDED;
            } else {
                throw new IllegalStateException("Unexpected Direct exit: " + exit);
            }
        }

        boolean stopsRun() {
            return switch (terminationReason) {
                case COMPLETED, MODEL_MAX_TOKENS, NO_PROGRESS, MAX_STEPS -> false;
                default -> true;
            };
        }

        TurnInput pollNextFollowUpOrInject() {
            if (prefetchedFollowUp != null) {
                TurnInput next = prefetchedFollowUp;
                prefetchedFollowUp = null;
                return next;
            }
            Message.UserMessage followUp = controlPlane.pollNextFollowUp(ctx.nudgedSinceLastFollowUpPoll());
            if (followUp != null) return new TurnInput(followUp, InputGuardrail.Source.FOLLOW_UP);
            return frame.structured ? null : drainInjection();
        }

        @Override
        public Exit enter(Phase phase, TurnFrame f) {
            if (phase != Phase.PROCESS_INPUT && phase != Phase.CALL_MODEL) return null;
            pollAbort(f);
            if (!ctx.drainRequested().getAsBoolean()) return null;
            if (phase == Phase.PROCESS_INPUT && turnsExecuted > 0) return new End(terminationReason, finalStopReason);
            return new End(RunTerminationReason.ABORTED, StopReason.ABORTED);
        }

        private void pollAbort(TurnFrame f) {
            controlPlane.pollAbort(f.runId, f.controller);
            f.controller.signal().throwIfAborted();
        }

        @Override
        public Exit afterThrottle(TurnFrame f) {
            Exit exit = enter(Phase.CALL_MODEL, f);
            if (exit != null) return exit;
            var stop = TurnDecisions.budgetStop(f.totalTokens, f.config.maxTotalTokensPerRun(), f.deadlineAt, f.now);
            return stop == null ? null : new End(stop, StopReason.MAX_TOKENS);
        }

        @Override
        public TurnInput claim(InputGuardrail.Source source, TurnFrame f) {
            if (source == InputGuardrail.Source.STEERING) {
                pollAbort(f);
                return steering(controlPlane.drainSteeringMerged(), 0);
            }
            if (source != InputGuardrail.Source.CONTEXT_INJECT) {
                throw new IllegalStateException("Unexpected command source: " + source);
            }
            if ((f.batch != null && f.batch.steered()) || ctx.drainRequested().getAsBoolean()) {
                return null;
            }
            return drainInjection();
        }

        private TurnInput drainInjection() {
            var batch = controlPlane.drainInjectMerged(frame.window);
            return batch == null ? null : new TurnInput(batch.toUserMessage(), InputGuardrail.Source.CONTEXT_INJECT);
        }

        private TurnInput steering(String text, int skippedCount) {
            if (text == null) return null;
            var ids = controlPlane.consumeClaimedSteerCommandIds();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("steering", true);
            if (!ids.isEmpty()) metadata.put(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS, ids);
            return new TurnInput(Message.UserMessage.of(text, metadata), InputGuardrail.Source.STEERING,
                    ids, skippedCount);
        }

        @Override
        public Exit accept(TurnInput input, TurnFrame f) {
            var outcome = TurnDecisions.evaluateInput(sessionId, f.runId, f.turnIndex, principal, input.source(),
                    input.message(), f.config, f.window, ctx.inheritedAttributes(), ctx.signal(), f.emitter,
                    true, AgentLoop::preserveCommandIds);
            if (outcome.blocked()) {
                applyInputBlock(outcome.guardrailName(), outcome.block());
                controlPlane.commitClaimedCommands(input.commandIds());
                return new End(RunTerminationReason.GUARDRAIL_BLOCKED, StopReason.END_TURN);
            }

            Message.UserMessage message = outcome.message();
            boolean initial = input == f.initial;
            if (initial) {
                boolean reset = input.source() == InputGuardrail.Source.USER_PROMPT
                        || input.source() == InputGuardrail.Source.FOLLOW_UP;
                startTurn(f, message, reset, isGenuineHumanUserTurn(message));
                turnsExecuted++;
            }
            Runnable onCommit = input.source() == InputGuardrail.Source.STEERING
                    ? () -> emit(f.emitter, new AgentEvent.SteeringApplied(
                            sessionId, f.runId, message.plainText(), input.skippedCount(), Instant.now()))
                    : () -> emitContextInjectedIfApplicable(f, initial ? message : input.message(), message);
            f.gate = launchParallelGateIfNeeded(f, input.source(), message, onCommit, ctx);
            if (f.gate != null) return null;
            if (initial) {
                f.stagedInput = message;
                return null;
            }
            onCommit.run();
            appendMessage(message, ctx);
            return null;
        }

        private void applyInputBlock(String guardrailName, InputGuardrail.Result.Block block) {
            var history = TurnDecisions.blockHistory(block);
            String fallback = history.fallback();
            Message.AssistantMessage refusal = null;
            if (fallback != null) {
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

            if (history.redact()) {
                Map<String, Object> redactedMeta = new LinkedHashMap<>();
                redactedMeta.put("guardrailRedacted", Boolean.TRUE);
                redactedMeta.put("guardrailName", guardrailName != null ? guardrailName : "");
                redactedMeta.put("guardrailCode", block.code());
                appendMessage(Message.UserMessage.of("[REDACTED BY INPUT GUARDRAIL: " + block.code() + "]", redactedMeta), ctx);
            }
            if (history.persistRefusal() && refusal != null) appendMessage(refusal, ctx);

            lastAssistant = refusal;
            if (refusal != null) {
                emit(frame.emitter, new AgentEvent.TextDelta(sessionId, frame.runId, fallback, Instant.now()));
            }
        }

        @Override
        public ModelStepExecutor.ModelStepResult invoke(TurnFrame f, AgentSession.ModelBinding binding) {
            if (f.stagedInput != null) {
                emitContextInjectedIfApplicable(f, f.stagedInput, f.stagedInput);
                appendMessage(f.stagedInput, ctx);
                f.stagedInput = null;
            }
            f.totalSteps++;
            emit(f.emitter, new AgentEvent.StepStarted(sessionId, f.runId, f.totalSteps, Instant.now()));
            ResponseFormat format = structuredTask == null ? null : structuredTask.responseFormat();
            ModelStepExecutor.StepUsageRecorder recorder = f.quotaLease == null ? null : report -> {
                f.totalCostUsd += report.costUsd();
                runtime.quotaPolicy().recordStepUsage(f.quotaLease, report);
            };
            ParallelGuardrailGate gate = f.gate;
            f.gate = null;
            try {
                return modelStepExecutor.executeModelStep(f.runId, f.turnIndex, f.totalSteps, f.window,
                        binding, f.config, f.forceNoTools, format, ctx.signal(), controlPlane::hasPendingSteering,
                        ctx.inheritedAttributes(), f.emitter, f.fencingToken, gate, recorder, f.activeProfileId);
            } finally {
                if (gate != null) gate.close();
            }
        }

        @Override
        public Exit recordModel(TurnFrame f, ModelStepExecutor.ModelStepResult result, ModelDisposition disposition) {
            pollAbort(f);
            ChatResponse response = result.response();
            if (disposition != ModelDisposition.ANSWER || response.stopReason() == StopReason.ERROR) {
                f.discardEager();
            }
            TokenUsage usage = response == null ? TokenUsage.ZERO : response.usage();
            f.usage = f.usage.plus(usage);
            f.totalTokens = f.usage.totalTokens();
            f.turnUsage = f.turnUsage.plus(usage);
            f.stepInTurn++;
            switch (disposition) {
                case INPUT_BLOCK -> {
                    var block = result.parallelInputBlock();
                    TurnDecisions.emitBlock(sessionId, f.runId, f.emitter, block.guardrailName(), block.block(),
                            block.retractPrevious());
                    applyInputBlock(block.guardrailName(), block.block());
                }
                case OUTPUT_BLOCK -> {
                    lastAssistant = response.message().content().isEmpty() ? null : response.message();
                    if (lastAssistant != null) appendMessage(lastAssistant, ctx);
                }
                case ANSWER -> {
                    lastAssistant = response.message();
                    String id = result.assistantMessageEntryId();
                    if (id == null || id.isBlank()) id = UUID.randomUUID().toString();
                    SessionEntry entry = appendMessageWithId(id, lastAssistant, ctx);
                    f.reply = new Reply(entry.id(), lastAssistant, response.stopReason(), result.doomLoopBroken());
                }
            }
            emit(f.emitter, new AgentEvent.StepFinished(sessionId, f.runId, f.totalSteps, usage,
                    result.ttftMs(), result.generationMs(), result.totalMs(), Instant.now()));
            return disposition == ModelDisposition.ANSWER ? null
                    : new End(RunTerminationReason.GUARDRAIL_BLOCKED, StopReason.END_TURN);
        }

        @Override
        public Route onText(TurnFrame f) {
            if (structuredTask == null) return null;
            Optional<RunControlPlane.Command.FollowUp> followUp = controlPlane.pollFollowUp();
            if (followUp.isPresent()) {
                prefetchedFollowUp = new TurnInput(Message.UserMessage.of(followUp.get().text()),
                        InputGuardrail.Source.FOLLOW_UP);
                return null;
            }
            try {
                structuredValue = structuredTask.decode(lastAssistant.plainText());
                hasStructuredValue = true;
                structuredError = null;
            } catch (RuntimeException validationEx) {
                structuredError = validationEx;
                if (f.reply.stop() == StopReason.MAX_TOKENS
                        || validationRetriesUsed >= structuredTask.maxValidationRetries()) return null;
                validationRetriesUsed++;
                // 内部纠错消息不再进入输入守卫，后续步骤仅用于生成结构化结果。
                appendMessage(Message.UserMessage.of(buildStructuredRetryPrompt(validationEx),
                        Map.of("structuredOutputRetry", true)), ctx);
                f.forceNoTools = true;
                return Phase.CALL_MODEL;
            }
            return null;
        }

        @Override
        public Exit executeBatch(TurnFrame f) {
            List<ContentBlock.ToolCallBlock> calls;
            ToolBatchExecutor.ToolBatchOutcome outcome;
            if (resumed != null) {
                calls = resumed.context().allOriginalCalls();
                batchCatalog = resumed.context().toolCatalog();
                outcome = continueResumedBatch(f, resumed);
            } else {
                calls = f.reply.message().toolCalls();
                batchCatalog = f.fresh.toolCatalog();
                outcome = toolBatchExecutor.executeToolBatch(f.runId, f.window, f.turnIndex, f.totalSteps,
                        f.stepInTurn, f.reply.entryId(), calls, f.fresh.projectionSnapshot(), batchCatalog,
                        f.fresh.effectiveRunConfig(), f.fresh.effectiveBinding(), controlPlane::drainSteeringMerged,
                        ctx.signal(), ctx.inheritedAttributes(), f.emitter, f.fencingToken, f.eager,
                        f.activeProfileId, f.handoffCount);
            }
            if (outcome.suspendedApproval() != null) {
                return new Waiting(outcome.suspendedApproval(), outcome.suspendedApprovalEntryId());
            }
            var message = new Message.ToolMessage(List.copyOf(outcome.results()), outcome.metadata());
            appendMessage(message, ctx);
            if (outcome.handoffTargetProfileId() != null) {
                f.activeProfileId = outcome.handoffTargetProfileId();
                f.handoffCount = outcome.handoffCount();
            }
            pollAbort(f);
            f.steering = steering(outcome.steeringText(), outcome.skippedCount());
            f.batch = new BatchFacts(calls, message, outcome.skippedCount(), f.steering != null,
                    outcome.handoffTargetProfileId());
            return null;
        }

        private ToolBatchExecutor.ToolBatchOutcome continueResumedBatch(TurnFrame f, ResumedBatch batch) {
            var pending = batch.pending();
            var context = batch.context();
            var remaining = pending.remainingToolCalls();
            String target = context.handoffTargetProfileId();
            if (target != null) {
                for (var call : remaining) context.ledger().recordHandoffSkipped(call, target);
                return new ToolBatchExecutor.ToolBatchOutcome(
                        context.ledger().snapshotOrdered(context.allOriginalCalls()), context.ledger().snapshotMetadata(),
                        null, remaining.size(), null, target, context.handoffCount());
            }
            return toolBatchExecutor.continueRemainingBatch(f.runId, f.window, f.turnIndex, pending.stepIndex(),
                    f.stepInTurn, pending.assistantMessageEntryId(), context.allOriginalCalls(), remaining,
                    context.ledger(), batch.snapshot(), context.toolCatalog(), context.effectiveRunConfig(),
                    context.binding(), controlPlane::drainSteeringMerged, ctx.signal(), ctx.inheritedAttributes(),
                    f.emitter, f.fencingToken, f.activeProfileId, f.handoffCount);
        }

        @Override
        public ResolvedToolCatalog endTurnCatalog(TurnFrame f) {
            return batchCatalog;
        }

        @Override
        public void commitNext(TurnFrame f, Phase next) {
            if (next == Phase.ROUTE_AFTER_TOOLS) resumed = null;
            if (next == Phase.CALL_MODEL) batchCatalog = null;
        }
    }

    private static Message.UserMessage preserveCommandIds(Message.UserMessage previous, Message.UserMessage sanitized) {
        Object ids = previous.metadata().get(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS);
        if (ids == null || sanitized.metadata().containsKey(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS)) {
            return sanitized;
        }
        Map<String, Object> metadata = new LinkedHashMap<>(sanitized.metadata());
        metadata.put(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS, ids);
        return new Message.UserMessage(sanitized.content(), metadata);
    }

    private ParallelGuardrailGate launchParallelGateIfNeeded(TurnFrame frame,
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
                frame.runId,
                frame.turnIndex,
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

    void startTurn(TurnFrame f, Message.UserMessage message, boolean resetProfile, boolean humanTurn) {
        if (!runtime.profiles().isEmpty()) {
            SessionEntry.ProfileChangeEntry latest = f.window.projection().activeProfile();
            String target = runtime.defaultProfileId();
            if (resetProfile && latest != null && !latest.sticky() && !Objects.equals(latest.profileId(), target)) {
                boolean sticky = target == null || runtime.profile(target).map(AgentProfile::sticky).orElse(true);
                f.window.appendFenced(f.fencingToken, parentId -> new SessionEntry.ProfileChangeEntry(
                        UUID.randomUUID().toString(), parentId, Instant.now(), target, latest.profileId(),
                        "non_sticky_turn_reset", sticky));
                f.activeProfileId = target;
                emit(f.emitter, new AgentEvent.AgentHandoff(sessionId, f.runId, latest.profileId(), target,
                        "non_sticky_turn_reset", sticky, 0, Instant.now()));
            } else {
                f.activeProfileId = ProfileResolver.resolveActiveProfileId(runtime, latest);
            }
        }
        if (humanTurn) runtime.recordHumanUserTurn(sessionId);
        emit(f.emitter, new AgentEvent.TurnStarted(sessionId, f.runId, f.turnIndex, message.plainText(), Instant.now()));
    }

    void emitContextInjectedIfApplicable(TurnFrame frame, Message.UserMessage original,
                                         Message.UserMessage effective) {
        if (!Boolean.TRUE.equals(original.metadata().get(ControlPlaneBridge.META_INJECTED))) {
            return;
        }
        Object srcObj = original.metadata().get(ControlPlaneBridge.META_INJECT_SOURCE);
        String source = srcObj != null ? String.valueOf(srcObj) : "EXTERNAL";
        int count = 1;
        Object countObj = original.metadata().get(ControlPlaneBridge.META_INJECT_COUNT);
        if (countObj instanceof Number num) {
            count = Math.max(1, num.intValue());
        }
        emit(frame.emitter, new AgentEvent.ContextInjected(
                sessionId, frame.runId, source, ControlPlaneBridge.textPreview(effective.plainText()), count, Instant.now()));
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
}
