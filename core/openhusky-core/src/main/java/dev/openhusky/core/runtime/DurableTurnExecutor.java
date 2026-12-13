package dev.openhusky.core.runtime;

import dev.openhusky.ai.error.AuthException;
import dev.openhusky.ai.error.LlmException;
import dev.openhusky.ai.error.RateLimitException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.HeuristicTokenEstimator;
import dev.openhusky.core.context.TokenEstimator;
import dev.openhusky.core.durable.ApprovalDecisionKind;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.ContinuationPhase;
import dev.openhusky.core.durable.DurableApprovalRecord;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableJsonCodec;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.GuardrailDecision;
import dev.openhusky.core.durable.JournalEntry;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.UnknownEffectInfo;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.guardrail.GuardrailAction;
import dev.openhusky.core.guardrail.GuardrailDirection;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.handoff.HandoffTool;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.StaleSessionWriteException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Package-private 11-phase {@link ContinuationCheckpoint} durable turn execution engine
 * driven through {@link DurableExecutionBridge} (RFC-028 §5.2, §5.3, §6).
 */
final class DurableTurnExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(DurableTurnExecutor.class);

    static final String META_TURN_ID = "openhusky.durable.turnId";
    static final String META_EXECUTION_INCARNATION = "openhusky.durable.executionIncarnation";
    static final String META_STEP = "openhusky.durable.step";
    static final String META_KIND = "openhusky.durable.kind";
    static final String META_CONSUMED_COMMAND_IDS = "openhusky.durable.consumedCommandIds";
    static final String META_DOOM_LOOP_BROKEN = "openhusky.durable.doomLoopBroken";

    static final String KIND_INITIAL_USER = "INITIAL_USER";
    static final String KIND_GUARDRAIL_REDACTED_USER = "GUARDRAIL_REDACTED_USER";
    static final String KIND_GUARDRAIL_REFUSAL = "GUARDRAIL_REFUSAL";
    static final String KIND_ASSISTANT = "ASSISTANT";
    static final String KIND_TOOL_BATCH = "TOOL_BATCH";
    static final String KIND_CLEANUP_TOOL_BATCH = "CLEANUP_TOOL_BATCH";
    static final String KIND_STEER = "STEER";
    static final String KIND_INJECT = "INJECT";

    private static final int MAX_THROTTLE_ITERATIONS = 16;

    private final AgentRuntime runtime;

    DurableTurnExecutor(AgentRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    DurableExecutionBridge.ExecutionOutcome execute(DurableExecutionBridge.ExecutionRequest req) {
        TurnRecord turn = req.turn();
        String turnId = turn.turnId();
        String incarnation = turn.executionIncarnation();
        String sessionId = turn.sessionId();
        DurableOwnership ownership = req.ownership();
        long fencingToken = ownership.leaseFencingToken();
        Principal principal = req.principal();
        TurnStore turnStore = req.turnStore();
        ToolExecutionJournal journal = req.journal();
        ApprovalStore approvalStore = req.approvalStore();

        long startedNanos = System.nanoTime();
        ContinuationCheckpoint cp = turn.checkpoint();
        AtomicReference<ContinuationCheckpoint> latestCp = new AtomicReference<>(cp);

        // 1. Session existence & branch integrity verification (RFC-028 §5.2 #1)
        Optional<String> branchDivergenceReason = verifyOrCreateSessionAndBranchIntegrity(
                sessionId, principal, cp.lastCommittedEntryId(), turnStore);
        if (branchDivergenceReason.isPresent()) {
            String reason = branchDivergenceReason.get();
            LOG.error("Session branch diverged for durable turn '{}' on session '{}': {}", turnId, sessionId, reason);
            return DurableExecutionBridge.ExecutionOutcome.sessionQuarantined(
                    cp, reason, "SESSION_BRANCH_DIVERGED", reason);
        }

        RunWindowState windowState = RunWindowState.load(runtime.sessionStore(), sessionId, () -> 0L);

        // 2. Build EffectiveRunConfig & broadcaster (P1-9: cleanup/terminal phases MUST NOT require model/client!)
        boolean cleanupOrTerminalOnEntry = cp.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                || cp.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING
                || cp.phase() == ContinuationPhase.FINALIZATION_PENDING
                || cp.phase() == ContinuationPhase.TERMINAL;
        EffectiveRunConfig runConfig = cleanupOrTerminalOnEntry
                ? null
                : buildEffectiveRunConfig(sessionId, principal, turn, cp, req.runOptions(), windowState);
        Consumer<AgentEvent> emitter = createEmitter(sessionId, principal, runConfig, req.eventListener());

        // 3. Emit RunStarted (and TurnRecovered if executionGeneration > 1)
        Instant nowInstant = effectiveInstant(req);
        Map<String, Map<String, Object>> initialState = windowState.projection().state();
        AgentLoop.emit(emitter, new AgentEvent.RunStarted(sessionId, turnId, nowInstant, initialState));
        if (turn.executionGeneration() > 1L) {
            AgentLoop.emit(emitter, new AgentEvent.TurnRecovered(
                    sessionId, turnId, turn.executionGeneration(), turn.recoveryAttempts(),
                    cp.phase().name(), nowInstant));
        }

        // 4. Release stale IN_FLIGHT two-phase STEER/INJECT commands from dead generations (RFC-028 §6.3)
        Set<String> alreadyCommittedCmdIds = collectCommittedCommandIds(windowState, turnId, incarnation);
        alreadyCommittedCmdIds.addAll(cp.blockedCommandIds());
        runtime.controlPlane().releaseInFlightForStaleGeneration(
                sessionId, turnId, incarnation, ownership.executionGeneration(), alreadyCommittedCmdIds);

        // 5. Collaborators scoped to this execution
        ToolInvocationRunner toolRunner = new ToolInvocationRunner(runtime, sessionId, principal);
        ToolBatchExecutor toolBatchExecutor = new ToolBatchExecutor(runtime, sessionId, principal, toolRunner);
        ControlPlaneBridge controlPlaneBridge = new ControlPlaneBridge(runtime, sessionId);
        ModelStepExecutor modelStepExecutor = new ModelStepExecutor(runtime, sessionId, principal, toolRunner);
        ApprovalCheckpointRecovery approvalRecovery = new ApprovalCheckpointRecovery(
                runtime, sessionId, principal, toolRunner, toolBatchExecutor, controlPlaneBridge);

        QuotaPolicy quotaPolicy = runtime.quotaPolicy();
        QuotaPolicy.QuotaLease quotaLease = null;
        RunTerminationReason quotaTerminationReason = RunTerminationReason.COMPLETED;

        try (AbortSignal.Controller loopController = AbortSignal.createLinked(req.abortSignal())) {
            // Initialize deadlineAt once on first start if maxRunDuration is configured
            if (runConfig != null && cp.deadlineAt() == null && runConfig.maxRunDuration() != null
                    && !runConfig.maxRunDuration().isZero() && !runConfig.maxRunDuration().isNegative()) {
                cp = cp.toBuilder().deadlineAt(effectiveInstant(req).plus(runConfig.maxRunDuration())).build();
                cp = persistCheckpoint(req, cp, latestCp);
            }

            // Initialize activeProfileId if unset and profiles are configured
            if (cp.activeProfileId() == null && !runtime.profiles().isEmpty()) {
                String resolvedProfile = ProfileResolver.resolveActiveProfileId(
                        runtime, windowState.projection().activeProfile());
                if (resolvedProfile != null) {
                    cp = cp.toBuilder().activeProfileId(resolvedProfile).build();
                }
            }

            // Acquire QuotaPolicy run lease if configured (unless entering cleanup/terminal directly)
            if (quotaPolicy != null && runConfig != null
                    && cp.phase() != ContinuationPhase.CANCEL_CLEANUP_PENDING
                    && cp.phase() != ContinuationPhase.FAILURE_CLEANUP_PENDING
                    && cp.phase() != ContinuationPhase.FINALIZATION_PENDING
                    && cp.phase() != ContinuationPhase.TERMINAL) {
                try {
                    quotaLease = acquireQuotaLease(quotaPolicy, sessionId, turnId, principal, turn.source(), runConfig);
                } catch (QuotaExceededException qee) {
                    DurableErrorSanitizer.SanitizedError sanitizedQuota = DurableErrorSanitizer.sanitize(qee);
                    AgentLoop.emit(emitter, new AgentEvent.QuotaExceeded(
                            sessionId, turnId, qee.quotaType(), sanitizedQuota.errorMessage(), qee.retryAfter(), Instant.now()));
                    quotaTerminationReason = RunTerminationReason.QUOTA_EXCEEDED;
                    if (qee.retryAfter() != null) {
                        return DurableExecutionBridge.ExecutionOutcome.failedTransient(
                                cp, sanitizedQuota.errorCode(), sanitizedQuota.errorMessage(), qee.retryAfter());
                    }
                    cp = cp.toBuilder()
                            .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                            .pendingErrorCode(sanitizedQuota.errorCode())
                            .pendingErrorMessage(sanitizedQuota.errorMessage())
                            .build();
                    cp = persistCheckpoint(req, cp, latestCp);
                }
            }

            // Main 11-phase continuation state machine
            while (cp.phase() != ContinuationPhase.TERMINAL) {
                // Check lease loss / forced shutdown first
                DurableExecutionBridge.ExecutionOutcome abortEarly = checkNonCancelAbortOrYield(req, cp);
                if (abortEarly != null) {
                    quotaTerminationReason = RunTerminationReason.ABORTED;
                    return abortEarly;
                }

                // Cancel precedence (RFC-028 §5.2 #2)
                if (cp.phase() != ContinuationPhase.CANCEL_CLEANUP_PENDING
                        && cp.phase() != ContinuationPhase.FAILURE_CLEANUP_PENDING
                        && isCancelRequested(req, turn)) {
                    cp = cp.toBuilder().phase(ContinuationPhase.CANCEL_CLEANUP_PENDING).build();
                    cp = persistCheckpoint(req, cp, latestCp);
                }

                if (cp.pendingTerminationReason() == RunTerminationReason.GUARDRAIL_BLOCKED
                        && (cp.phase() == ContinuationPhase.MODEL_STEP_PENDING
                        || cp.phase() == ContinuationPhase.TOOL_BATCH_PENDING
                        || cp.phase() == ContinuationPhase.POST_BATCH_PENDING)) {
                    cp = persistCheckpoint(req, cp.toBuilder().activeStepInProgress(false)
                            .activeAssistantEntryId(null).activeHandoffTargetProfileId(null)
                            .phase(ContinuationPhase.FINALIZATION_PENDING).build(), latestCp);
                }
                ContinuationPhase phase = cp.phase();
                if (phase == ContinuationPhase.INITIAL_INPUT_PENDING) {
                    cp = executeInitialInputPending(req, turn, cp, latestCp, windowState, runConfig,
                            fencingToken, loopController.signal(), emitter);
                } else if (phase == ContinuationPhase.MODEL_STEP_PENDING) {
                    PhaseStepResult stepRes = executeModelStepPending(
                            req, turn, cp, latestCp, windowState, runConfig, fencingToken,
                            loopController, modelStepExecutor, quotaLease, emitter);
                    if (stepRes.immediateOutcome != null) {
                        quotaTerminationReason = stepRes.immediateOutcome.terminationReason() != null
                                ? stepRes.immediateOutcome.terminationReason()
                                : RunTerminationReason.COMPLETED;
                        return stepRes.immediateOutcome;
                    }
                    cp = stepRes.nextCheckpoint;
                } else if (phase == ContinuationPhase.TOOL_BATCH_PENDING) {
                    PhaseStepResult batchRes = executeToolBatchPending(
                            req, turn, cp, latestCp, windowState, runConfig, fencingToken,
                            loopController, toolBatchExecutor, emitter);
                    if (batchRes.immediateOutcome != null) {
                        quotaTerminationReason = batchRes.immediateOutcome.terminationReason() != null
                                ? batchRes.immediateOutcome.terminationReason()
                                : RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
                        return batchRes.immediateOutcome;
                    }
                    cp = batchRes.nextCheckpoint;
                } else if (phase == ContinuationPhase.APPROVAL_PENDING) {
                    PhaseStepResult apprRes = executeApprovalPending(req, turn, cp, latestCp, approvalStore);
                    if (apprRes.immediateOutcome != null) {
                        quotaTerminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
                        return apprRes.immediateOutcome;
                    }
                    cp = apprRes.nextCheckpoint;
                } else if (phase == ContinuationPhase.APPROVAL_DECISION_READY) {
                    PhaseStepResult readyRes = executeApprovalDecisionReady(
                            req, turn, cp, latestCp, windowState, runConfig, fencingToken,
                            loopController, approvalRecovery, approvalStore, journal, emitter);
                    if (readyRes.immediateOutcome != null) {
                        quotaTerminationReason = readyRes.immediateOutcome.terminationReason() != null
                                ? readyRes.immediateOutcome.terminationReason()
                                : RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
                        return readyRes.immediateOutcome;
                    }
                    cp = readyRes.nextCheckpoint;
                } else if (phase == ContinuationPhase.UNKNOWN_EFFECT_PENDING) {
                    PhaseStepResult unkRes = executeUnknownEffectPending(req, turn, cp, latestCp, journal);
                    if (unkRes.immediateOutcome != null) {
                        return unkRes.immediateOutcome;
                    }
                    cp = unkRes.nextCheckpoint;
                } else if (phase == ContinuationPhase.POST_BATCH_PENDING) {
                    cp = executePostBatchPending(req, turn, cp, latestCp, windowState, runConfig,
                            fencingToken, loopController.signal(), emitter);
                } else if (phase == ContinuationPhase.FINALIZATION_PENDING) {
                    return executeFinalizationPending(req, turn, cp, windowState, startedNanos, emitter);
                } else if (phase == ContinuationPhase.CANCEL_CLEANUP_PENDING) {
                    quotaTerminationReason = RunTerminationReason.ABORTED;
                    return executeCleanupWithBoundedRetryOrQuarantine(
                            req, turn, cp, latestCp, windowState, fencingToken, journal, approvalStore,
                            startedNanos, true, emitter);
                } else if (phase == ContinuationPhase.FAILURE_CLEANUP_PENDING) {
                    quotaTerminationReason = RunTerminationReason.ERROR;
                    return executeCleanupWithBoundedRetryOrQuarantine(
                            req, turn, cp, latestCp, windowState, fencingToken, journal, approvalStore,
                            startedNanos, false, emitter);
                } else {
                    break;
                }
            }

            // Already TERMINAL
            return DurableExecutionBridge.ExecutionOutcome.completed(
                    cp,
                    cp.pendingTerminationReason() != null ? cp.pendingTerminationReason() : RunTerminationReason.COMPLETED,
                    cp.pendingFinalOutputText());
        } catch (StaleTurnOwnershipException | StaleSessionWriteException lost) {
            quotaTerminationReason = RunTerminationReason.ABORTED;
            LOG.info("Durable turn '{}' on session '{}' lost ownership/fencing: {}", turnId, sessionId, lost.getMessage());
            return DurableExecutionBridge.ExecutionOutcome.leaseLost(lost.getMessage());
        } catch (AbortSignal.AbortedException aborted) {
            quotaTerminationReason = RunTerminationReason.ABORTED;
            AbortCause cause = req.abortCauseSupplier().get();
            if (cause == AbortCause.LEASE_LOST) {
                return DurableExecutionBridge.ExecutionOutcome.leaseLost(aborted.getMessage());
            }
            if (cause == AbortCause.FORCED_SHUTDOWN) {
                return DurableExecutionBridge.ExecutionOutcome.forcedShutdown(aborted.getMessage());
            }
            if (cause == AbortCause.COOPERATIVE_YIELD || req.yieldRequested().getAsBoolean()) {
                return DurableExecutionBridge.ExecutionOutcome.yielded(latestCp.get());
            }
            // User cancellation — run idempotent CANCEL_CLEANUP_PENDING under active lease (P0-5 safe)
            ContinuationCheckpoint cancelCp = latestCp.get().toBuilder()
                    .phase(ContinuationPhase.CANCEL_CLEANUP_PENDING)
                    .build();
            try {
                cancelCp = persistCheckpoint(req, cancelCp, latestCp);
            } catch (StaleTurnOwnershipException | StaleSessionWriteException lost) {
                return DurableExecutionBridge.ExecutionOutcome.leaseLost(lost.getMessage());
            } catch (Throwable persistEx) {
                return handleCleanupFailure(req, turn, cancelCp, persistEx, true);
            }
            return executeCleanupWithBoundedRetryOrQuarantine(
                    req, turn, cancelCp, latestCp, windowState, fencingToken, journal, approvalStore,
                    startedNanos, true, emitter);
        } catch (Throwable ex) {
            quotaTerminationReason = RunTerminationReason.ERROR;
            DurableErrorSanitizer.SanitizedError sanitized = DurableErrorSanitizer.sanitize(ex);
            ContinuationCheckpoint curCp = turnStore.getTurn(turnId)
                    .filter(current -> current.executionIncarnation().equals(incarnation))
                    .map(TurnRecord::checkpoint).orElse(latestCp.get());
            if (curCp.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                    || curCp.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING) {
                return handleCleanupFailure(
                        req, turn, curCp, ex, curCp.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING);
            }
            if (isTransientFailure(ex) || (curCp.phase() == ContinuationPhase.FINALIZATION_PENDING
                    && curCp.pendingTerminationReason() == RunTerminationReason.GUARDRAIL_BLOCKED)) {
                Duration retryAfter = extractRetryAfter(ex);
                LOG.warn("Transient failure on durable turn '{}' (session '{}'): {} ({})",
                        turnId, sessionId, sanitized.errorCode(), sanitized.errorMessage());
                return DurableExecutionBridge.ExecutionOutcome.failedTransient(
                        curCp, sanitized.errorCode(), sanitized.errorMessage(), retryAfter);
            }
            LOG.warn("Permanent failure on durable turn '{}' (session '{}'): {} ({})",
                    turnId, sessionId, sanitized.errorCode(), sanitized.errorMessage());
            String errorCode = sanitized.errorCode();
            String errorMsg = sanitized.errorMessage();
            ContinuationCheckpoint failCp = curCp.toBuilder()
                    .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                    .pendingErrorCode(errorCode)
                    .pendingErrorMessage(errorMsg)
                    .build();
            try {
                failCp = persistCheckpoint(req, failCp, latestCp);
            } catch (StaleTurnOwnershipException | StaleSessionWriteException lost) {
                return DurableExecutionBridge.ExecutionOutcome.leaseLost(lost.getMessage());
            } catch (Throwable persistEx) {
                return handleCleanupFailure(req, turn, failCp, persistEx, false);
            }
            return executeCleanupWithBoundedRetryOrQuarantine(
                    req, turn, failCp, latestCp, windowState, fencingToken, journal, approvalStore,
                    startedNanos, false, emitter);
        } finally {
            releaseQuotaLeaseQuietly(quotaPolicy, quotaLease, turnId, quotaTerminationReason, latestCp.get(),
                    AbortableTaskExecutor.elapsedMillis(startedNanos));
        }
    }

    private DurableExecutionBridge.ExecutionOutcome executeCleanupWithBoundedRetryOrQuarantine(
            DurableExecutionBridge.ExecutionRequest req,
            TurnRecord turn,
            ContinuationCheckpoint cp,
            AtomicReference<ContinuationCheckpoint> latestCp,
            RunWindowState windowState,
            long fencingToken,
            ToolExecutionJournal journal,
            ApprovalStore approvalStore,
            long startedNanos,
            boolean isCancel,
            Consumer<AgentEvent> emitter) {
        try {
            return executeCleanupPending(req, turn, cp, latestCp, windowState, fencingToken,
                    journal, approvalStore, startedNanos, isCancel, emitter);
        } catch (StaleTurnOwnershipException | StaleSessionWriteException lost) {
            return DurableExecutionBridge.ExecutionOutcome.leaseLost(lost.getMessage());
        } catch (Throwable cleanupEx) {
            return handleCleanupFailure(req, turn, latestCp.get(), cleanupEx, isCancel);
        }
    }

    private DurableExecutionBridge.ExecutionOutcome handleCleanupFailure(
            DurableExecutionBridge.ExecutionRequest req,
            TurnRecord turn,
            ContinuationCheckpoint cp,
            Throwable cleanupEx,
            boolean isCancel) {
        DurableErrorSanitizer.SanitizedError sanitized = DurableErrorSanitizer.sanitize(cleanupEx);
        ContinuationPhase cleanupPhase = isCancel
                ? ContinuationPhase.CANCEL_CLEANUP_PENDING
                : ContinuationPhase.FAILURE_CLEANUP_PENDING;
        int nextCleanupAttempt = cp.cleanupAttempts() + 1;
        ContinuationCheckpoint updatedCp = cp.toBuilder()
                .phase(cleanupPhase)
                .cleanupAttempts(nextCleanupAttempt)
                .pendingErrorCode(nonBlank(cp.pendingErrorCode(), sanitized.errorCode()))
                .pendingErrorMessage(nonBlank(cp.pendingErrorMessage(), sanitized.errorMessage()))
                .build();

        if (nextCleanupAttempt < req.maxCleanupAttempts()) {
            LOG.warn("Durable turn '{}' cleanup attempt {}/{} failed ({}): preserving {} and requeueing under reserved head",
                    turn.turnId(), nextCleanupAttempt, req.maxCleanupAttempts(),
                    sanitized.errorCode(), cleanupPhase);
            return DurableExecutionBridge.ExecutionOutcome.failedTransient(
                    updatedCp,
                    updatedCp.pendingErrorCode(),
                    updatedCp.pendingErrorMessage(),
                    extractRetryAfter(cleanupEx));
        }

        String quarantineReason = "Durable turn '" + turn.turnId() + "' failed cleanup ("
                + cleanupPhase + ") after " + nextCleanupAttempt + " attempt(s): " + sanitized.errorCode();
        LOG.error("Quarantining session '{}' after durable turn '{}' exhausted cleanup retries ({}/{}): {}",
                turn.sessionId(), turn.turnId(), nextCleanupAttempt, req.maxCleanupAttempts(), sanitized.errorCode());
        return DurableExecutionBridge.ExecutionOutcome.sessionQuarantined(
                updatedCp,
                quarantineReason,
                "CLEANUP_FAILED_QUARANTINED",
                sanitized.errorMessage());
    }

    // =========================================================================
    // Phase 1: INITIAL_INPUT_PENDING
    // =========================================================================

    private ContinuationCheckpoint executeInitialInputPending(DurableExecutionBridge.ExecutionRequest req,
                                                              TurnRecord turn,
                                                              ContinuationCheckpoint cp,
                                                              AtomicReference<ContinuationCheckpoint> latestCp,
                                                              RunWindowState windowState,
                                                              EffectiveRunConfig runConfig,
                                                              long fencingToken,
                                                              AbortSignal signal,
                                                              Consumer<AgentEvent> emitter) {
        String turnId = turn.turnId();
        String incarnation = turn.executionIncarnation();
        String sessionId = turn.sessionId();
        List<SessionEntry> afterLast = entriesAfter(windowState.snapshotBranchAndProjection().branch(), cp.lastCommittedEntryId());

        SessionEntry.MessageEntry existingInitialUser = findTaggedMessage(afterLast, turnId, incarnation, KIND_INITIAL_USER);
        if (cp.guardrailDecision() != GuardrailDecision.NONE && cp.guardrailDecision() != GuardrailDecision.ALLOW) {
            return persistCheckpoint(req, cp.toBuilder().phase(ContinuationPhase.FINALIZATION_PENDING)
                    .pendingTerminationReason(RunTerminationReason.GUARDRAIL_BLOCKED).build(), latestCp);
        }

        // If INITIAL_USER already exists after lastCommittedEntryId (crash after user msg append, before checkpoint)
        if (existingInitialUser != null) {
            ContinuationCheckpoint next = cp.toBuilder()
                    .guardrailDecision(GuardrailDecision.ALLOW)
                    .lastCommittedEntryId(existingInitialUser.id())
                    .phase(ContinuationPhase.MODEL_STEP_PENDING)
                    .build();
            return persistCheckpoint(req, next, latestCp);
        }

        // Decode input and evaluate input guardrails
        List<ContentBlock> inputBlocks = DurableJsonCodec.decodeContentBlocks(turn.inputJson());
        Map<String, Object> userMeta = new LinkedHashMap<>(DurableJsonCodec.stripReservedMetadataKeys(turn.metadata()));
        Message.UserMessage rawUser = new Message.UserMessage(inputBlocks, userMeta);
        InputGuardrail.Source inputSource = resolveInputGuardrailSource(turn.source());

        Message.UserMessage effectiveUser = rawUser;
        List<InputGuardrail> guardrails = runConfig.inputGuardrails();
        if (!guardrails.isEmpty()) {
            Map<String, Map<String, Object>> sessionState = windowState.projection().state();
            Map<String, Object> attrs = ToolInvocationRunner.buildResolutionAttributes(Map.of(), runConfig.toolAttributes());
            for (InputGuardrail guardrail : guardrails) {
                InputGuardrail.Context gCtx = new InputGuardrail.Context(
                        sessionId, turnId, cp.turnIndex(), req.principal(), inputSource,
                        effectiveUser, sessionState, attrs, signal);
                InputGuardrail.Result result = guardrail.evaluate(gCtx);
                if (result == null) {
                    throw new IllegalStateException("InputGuardrail '" + guardrail.name() + "' returned null");
                }
                if (result instanceof InputGuardrail.Result.Allow) {
                    continue;
                }
                if (result instanceof InputGuardrail.Result.Modify mod) {
                    effectiveUser = mod.sanitizedMessage();
                    AgentLoop.emit(emitter, new AgentEvent.GuardrailTriggered(
                            sessionId, turnId, GuardrailDirection.INPUT, guardrail.name(),
                            mod.code(), mod.reason(), GuardrailAction.MODIFY, false, Instant.now()));
                } else if (result instanceof InputGuardrail.Result.Block block) {
                    AgentLoop.emit(emitter, new AgentEvent.GuardrailTriggered(
                            sessionId, turnId, GuardrailDirection.INPUT, guardrail.name(),
                            block.code(), block.reason(), GuardrailAction.BLOCK, false, Instant.now()));
                    return checkpointInputBlock(req, cp, latestCp, block, List.of(), emitter);
                } else {
                    throw new IllegalStateException("Unhandled InputGuardrail.Result: " + result);
                }
            }
        }

        // Non-sticky profile reset for new user prompt turns
        String activeProfileId = cp.activeProfileId();
        if (!runtime.profiles().isEmpty()) {
            SessionEntry.ProfileChangeEntry latest = windowState.projection().activeProfile();
            if (inputSource == InputGuardrail.Source.USER_PROMPT && latest != null && !latest.sticky()) {
                String resetTarget = runtime.defaultProfileId();
                if (!Objects.equals(latest.profileId(), resetTarget)) {
                    boolean resetSticky = resetTarget == null
                            || runtime.profile(resetTarget).map(AgentProfile::sticky).orElse(true);
                    windowState.appendFenced(fencingToken, parentId ->
                            new SessionEntry.ProfileChangeEntry(
                                    UUID.randomUUID().toString(), parentId, Instant.now(),
                                    resetTarget, latest.profileId(), "non_sticky_turn_reset", resetSticky));
                    activeProfileId = resetTarget;
                    AgentLoop.emit(emitter, new AgentEvent.AgentHandoff(
                            sessionId, turnId, latest.profileId(), resetTarget,
                            "non_sticky_turn_reset", resetSticky, 0, Instant.now()));
                } else {
                    activeProfileId = ProfileResolver.resolveActiveProfileId(runtime, latest);
                }
            } else {
                activeProfileId = ProfileResolver.resolveActiveProfileId(runtime, latest);
            }
        }

        if ("USER_PROMPT".equalsIgnoreCase(turn.source())) {
            runtime.recordHumanUserTurn(sessionId);
        }
        AgentLoop.emit(emitter, new AgentEvent.TurnStarted(
                sessionId, turnId, cp.turnIndex(), effectiveUser.plainText(), Instant.now()));

        // Tag INITIAL_USER with reserved durable metadata and append
        Map<String, Object> taggedMeta = new LinkedHashMap<>(effectiveUser.metadata());
        taggedMeta.put(META_TURN_ID, turnId);
        taggedMeta.put(META_EXECUTION_INCARNATION, incarnation);
        taggedMeta.put(META_KIND, KIND_INITIAL_USER);
        Message.UserMessage taggedUser = new Message.UserMessage(effectiveUser.content(), taggedMeta);
        SessionEntry userEntry = appendFencedMessage(windowState, fencingToken, taggedUser);

        ContinuationCheckpoint next = cp.toBuilder()
                .guardrailDecision(GuardrailDecision.ALLOW)
                .activeProfileId(activeProfileId)
                .lastCommittedEntryId(userEntry.id())
                .phase(ContinuationPhase.MODEL_STEP_PENDING)
                .build();
        return persistCheckpoint(req, next, latestCp);
    }

    // =========================================================================
    // Phase 2: MODEL_STEP_PENDING
    // =========================================================================

    private PhaseStepResult executeModelStepPending(DurableExecutionBridge.ExecutionRequest req,
                                                    TurnRecord turn,
                                                    ContinuationCheckpoint cp,
                                                    AtomicReference<ContinuationCheckpoint> latestCp,
                                                    RunWindowState windowState,
                                                    EffectiveRunConfig runConfig,
                                                    long fencingToken,
                                                    AbortSignal.Controller loopController,
                                                    ModelStepExecutor modelStepExecutor,
                                                    QuotaPolicy.QuotaLease quotaLease,
                                                    Consumer<AgentEvent> emitter) {
        String turnId = turn.turnId();
        String incarnation = turn.executionIncarnation();
        String sessionId = turn.sessionId();
        DurableOwnership ownership = req.ownership();

        // 1. Reconcile any committed ASSISTANT entry after lastCommittedEntryId (W1 crash recovery!)
        List<SessionEntry> afterLast = entriesAfter(windowState.snapshotBranchAndProjection().branch(), cp.lastCommittedEntryId());
        SessionEntry.MessageEntry existingAssistant = findTaggedMessage(afterLast, turnId, incarnation, KIND_ASSISTANT);
        // 旧版本可能先写入输出拒绝消息，再提交终态检查点。
        if (existingAssistant == null) {
            existingAssistant = findTaggedMessage(afterLast, turnId, incarnation, KIND_GUARDRAIL_REFUSAL);
        }
        if (existingAssistant != null && existingAssistant.message() instanceof Message.AssistantMessage am) {
            int msgStep = extractStepNumber(am.metadata(), cp.stepInTurn() + 1);
            int newStepInTurn = Math.max(cp.stepInTurn(), msgStep);
            int stepDelta = Math.max(0, newStepInTurn - cp.stepInTurn());
            int newTotalSteps = cp.totalSteps() + stepDelta;
            TokenUsage usage = (stepDelta > 0 && am.usage() != null) ? am.usage() : TokenUsage.ZERO;

            ContinuationCheckpoint.Builder b = cp.toBuilder()
                    .stepInTurn(newStepInTurn)
                    .totalSteps(newTotalSteps)
                    .inputTokens(cp.inputTokens() + usage.inputTokens())
                    .outputTokens(cp.outputTokens() + usage.outputTokens())
                    .totalTokens(cp.totalTokens() + usage.totalTokens())
                    .lastCommittedEntryId(existingAssistant.id());

            if (KIND_GUARDRAIL_REFUSAL.equals(am.metadata().get(META_KIND))) {
                var blocked = committedGuardrailBlock(afterLast, turn, b.guardrailDecision(GuardrailDecision.BLOCK_REFUSAL));
                return PhaseStepResult.next(persistCheckpoint(req, blocked, latestCp));
            }

            if (!am.toolCalls().isEmpty()) {
                b.activeStepInProgress(true)
                        .activeAssistantEntryId(existingAssistant.id())
                        .phase(ContinuationPhase.TOOL_BATCH_PENDING);
                return PhaseStepResult.next(persistCheckpoint(req, b.build(), latestCp));
            }

            // P1-11: Check if a late STEER/INJECT (or guardrail block) was already committed AFTER existingAssistant
            // before the continuation checkpoint was persisted!
            List<SessionEntry> afterAsst = entriesAfter(afterLast, existingAssistant.id());
            ContinuationCheckpoint blocked = committedGuardrailBlock(afterAsst, turn, b);
            if (blocked != null) {
                return PhaseStepResult.next(persistCheckpoint(req, blocked, latestCp));
            }

            SessionEntry.MessageEntry latestLateInput = findLatestTaggedSteerOrInject(afterAsst, turnId, incarnation);
            if (latestLateInput != null) {
                Set<String> committedIds = extractConsumedCommandIds(latestLateInput);
                if (!committedIds.isEmpty()) {
                    runtime.controlPlane().commitInFlightCommands(sessionId, committedIds, ownership.executionGeneration());
                }
                b.activeStepInProgress(false)
                        .activeAssistantEntryId(null)
                        .lastCommittedEntryId(latestLateInput.id())
                        .phase(ContinuationPhase.MODEL_STEP_PENDING);
                return PhaseStepResult.next(persistCheckpoint(req, b.build(), latestCp));
            }

            ContinuationCheckpoint afterAsstCp = b.activeStepInProgress(false).activeAssistantEntryId(null).build();
            MidTurnInputResult lateResult = tryConsumeLateSteerOrInject(
                    req, turn, afterAsstCp, latestCp, windowState, runConfig, fencingToken, loopController.signal(), emitter);
            if (lateResult.blockedCheckpoint() != null) {
                return PhaseStepResult.next(lateResult.blockedCheckpoint());
            }
            if (lateResult.appendedEntry() != null) {
                ContinuationCheckpoint continueCp = afterAsstCp.toBuilder()
                        .lastCommittedEntryId(lateResult.appendedEntry().id())
                        .phase(ContinuationPhase.MODEL_STEP_PENDING)
                        .build();
                return PhaseStepResult.next(persistCheckpoint(req, continueCp, latestCp));
            }

            boolean doomBroken = Boolean.TRUE.equals(am.metadata().get(META_DOOM_LOOP_BROKEN));
            RunTerminationReason termReason = doomBroken
                    ? RunTerminationReason.NO_PROGRESS
                    : (am.stopReason() == StopReason.MAX_TOKENS
                            ? RunTerminationReason.MODEL_MAX_TOKENS
                            : RunTerminationReason.COMPLETED);
            ContinuationCheckpoint finalCp = afterAsstCp.toBuilder()
                    .pendingTerminationReason(termReason)
                    .pendingFinalOutputText(am.plainText())
                    .phase(ContinuationPhase.FINALIZATION_PENDING)
                    .build();
            return PhaseStepResult.next(persistCheckpoint(req, finalCp, latestCp));
        }

        // 2. Re-enter enclosing budget & step-limit checks BEFORE calling LLM (NEVER double-charge step!)
        if (runConfig.maxTotalTokensPerRun() > 0 && cp.totalTokens() >= runConfig.maxTotalTokensPerRun()) {
            ContinuationCheckpoint next = cp.toBuilder()
                    .phase(ContinuationPhase.FINALIZATION_PENDING)
                    .pendingTerminationReason(RunTerminationReason.TOKEN_BUDGET_EXHAUSTED)
                    .build();
            return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
        }
        if (cp.deadlineAt() != null && !effectiveInstant(req).isBefore(cp.deadlineAt())) {
            ContinuationCheckpoint next = cp.toBuilder()
                    .phase(ContinuationPhase.FINALIZATION_PENDING)
                    .pendingTerminationReason(RunTerminationReason.DURATION_BUDGET_EXHAUSTED)
                    .build();
            return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
        }
        if (cp.stepInTurn() >= runConfig.maxStepsPerTurn()) {
            ContinuationCheckpoint next = cp.toBuilder()
                    .phase(ContinuationPhase.FINALIZATION_PENDING)
                    .pendingTerminationReason(RunTerminationReason.MAX_STEPS)
                    .build();
            return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
        }

        // 3. Resolve profile & binding
        AgentProfile activeProfile = ProfileResolver.resolveActiveProfile(runtime, cp.activeProfileId());
        AgentSession.ModelBinding binding = activeProfile != null
                ? ProfileResolver.resolveModelBinding(
                        runtime, activeProfile, runConfig, req.principal(),
                        runConfig.sessionModelBindingSupplier().get())
                : runConfig.modelBindingSupplier().get();

        // 4. Per-step QuotaPolicy check
        if (quotaLease != null && runtime.quotaPolicy() != null) {
            PhaseStepResult quotaRes = enforceStepQuota(req, turn, cp, latestCp, windowState, runConfig,
                    binding, quotaLease, loopController.signal(), emitter);
            if (quotaRes != null) {
                return quotaRes;
            }
        }

        int nextStepInTurn = cp.stepInTurn() + 1;
        int nextTotalSteps = cp.totalSteps() + 1;
        AgentLoop.emit(emitter, new AgentEvent.StepStarted(sessionId, turnId, nextTotalSteps, Instant.now()));

        double[] stepCostHolder = new double[]{0.0d};
        ModelStepExecutor.StepUsageRecorder usageRecorder = quotaLease != null
                ? report -> {
                    stepCostHolder[0] += report.costUsd();
                    runtime.quotaPolicy().recordStepUsage(quotaLease, report);
                }
                : null;

        // 5. Invoke LLM step with EagerToolDispatcher DISABLED in durable mode (RFC-028 §2, §5.2)
        ModelStepExecutor.ModelStepResult stepResult = modelStepExecutor.executeModelStep(
                turnId,
                cp.turnIndex(),
                nextTotalSteps,
                windowState,
                binding,
                runConfig,
                false,
                null,
                loopController.signal(),
                () -> false,
                Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, turn.source()),
                emitter,
                fencingToken,
                null,
                usageRecorder,
                cp.activeProfileId(),
                true
        );

        loopController.signal().throwIfAborted();

        // 6. Output guardrail block handling
        if (stepResult.outputGuardrailBlocked()) {
            ChatResponse resp = stepResult.response();
            Message.AssistantMessage refusalMsg = resp.message();
            TokenUsage stepUsage = resp.usage() != null ? resp.usage() : TokenUsage.ZERO;
            ContinuationCheckpoint next = cp.toBuilder()
                    .stepInTurn(nextStepInTurn)
                    .totalSteps(nextTotalSteps)
                    .activeStepInProgress(false)
                    .activeAssistantEntryId(null)
                    .guardrailDecision(GuardrailDecision.BLOCK_REFUSAL)
                    .pendingErrorCode((String) refusalMsg.metadata().get("guardrailCode"))
                    .pendingErrorMessage((String) refusalMsg.metadata().get("guardrailReason"))
                    .inputTokens(cp.inputTokens() + stepUsage.inputTokens())
                    .outputTokens(cp.outputTokens() + stepUsage.outputTokens())
                    .totalTokens(cp.totalTokens() + stepUsage.totalTokens())
                    .totalCostUsd(cp.totalCostUsd() + stepCostHolder[0])
                    .pendingTerminationReason(RunTerminationReason.GUARDRAIL_BLOCKED)
                    .pendingFinalOutputText(refusalMsg.content().isEmpty() ? null : refusalMsg.plainText())
                    .phase(ContinuationPhase.FINALIZATION_PENDING)
                    .build();
            var saved = persistCheckpoint(req, next, latestCp);
            if (!refusalMsg.content().isEmpty()) {
                Map<String, Object> refusalMeta = new LinkedHashMap<>(refusalMsg.metadata());
                refusalMeta.put(META_TURN_ID, turnId);
                refusalMeta.put(META_EXECUTION_INCARNATION, incarnation);
                refusalMeta.put(META_STEP, nextStepInTurn);
                refusalMeta.put(META_KIND, KIND_GUARDRAIL_REFUSAL);
                Message.AssistantMessage taggedRefusal = new Message.AssistantMessage(
                        refusalMsg.content(), refusalMsg.stopReason(), refusalMsg.usage(), refusalMeta);
                appendFencedMessage(windowState, fencingToken, taggedRefusal);
            }
            AgentLoop.emit(emitter, new AgentEvent.StepFinished(
                    sessionId, turnId, nextTotalSteps, stepUsage,
                    stepResult.ttftMs(), stepResult.generationMs(), stepResult.totalMs(), Instant.now()));
            return PhaseStepResult.next(saved);
        }

        // 7. Tag AssistantMessage and append to SessionStore using pre-allocated assistantMessageEntryId
        ChatResponse response = stepResult.response();
        Message.AssistantMessage rawAssistant = response.message();
        TokenUsage stepUsage = response.usage() != null ? response.usage() : TokenUsage.ZERO;
        Map<String, Object> asstMeta = new LinkedHashMap<>(rawAssistant.metadata());
        asstMeta.put(META_TURN_ID, turnId);
        asstMeta.put(META_EXECUTION_INCARNATION, incarnation);
        asstMeta.put(META_STEP, nextStepInTurn);
        asstMeta.put(META_KIND, KIND_ASSISTANT);
        if (stepResult.doomLoopBroken()) {
            asstMeta.put(META_DOOM_LOOP_BROKEN, Boolean.TRUE);
        }
        Message.AssistantMessage taggedAssistant = new Message.AssistantMessage(
                rawAssistant.content(), rawAssistant.stopReason(), rawAssistant.usage(), asstMeta);

        String asstEntryId = (stepResult.assistantMessageEntryId() != null && !stepResult.assistantMessageEntryId().isBlank())
                ? stepResult.assistantMessageEntryId()
                : UUID.randomUUID().toString();
        SessionEntry assistantEntry = windowState.appendFenced(fencingToken, parentId ->
                new SessionEntry.MessageEntry(asstEntryId, parentId, Instant.now(), taggedAssistant));

        AgentLoop.emit(emitter, new AgentEvent.StepFinished(
                sessionId, turnId, nextTotalSteps, stepUsage,
                stepResult.ttftMs(), stepResult.generationMs(), stepResult.totalMs(), Instant.now()));

        String effModelId = stepResult.effectiveBinding() != null && stepResult.effectiveBinding().model() != null
                ? stepResult.effectiveBinding().model().id() : cp.effectiveModelId();
        String effProviderId = stepResult.effectiveBinding() != null && stepResult.effectiveBinding().model() != null
                ? stepResult.effectiveBinding().model().provider() : cp.effectiveProviderId();

        ContinuationCheckpoint.Builder nextCpBuilder = cp.toBuilder()
                .stepInTurn(nextStepInTurn)
                .totalSteps(nextTotalSteps)
                .lastCommittedEntryId(assistantEntry.id())
                .effectiveModelId(effModelId)
                .effectiveProviderId(effProviderId)
                .inputTokens(cp.inputTokens() + stepUsage.inputTokens())
                .outputTokens(cp.outputTokens() + stepUsage.outputTokens())
                .totalTokens(cp.totalTokens() + stepUsage.totalTokens())
                .totalCostUsd(cp.totalCostUsd() + stepCostHolder[0]);

        if (!taggedAssistant.toolCalls().isEmpty()) {
            nextCpBuilder.activeStepInProgress(true)
                    .activeAssistantEntryId(assistantEntry.id())
                    .phase(ContinuationPhase.TOOL_BATCH_PENDING);
            return PhaseStepResult.next(persistCheckpoint(req, nextCpBuilder.build(), latestCp));
        }

        // No tool calls: check late two-phase STEER / INJECT before finalizing (with InputGuardrail evaluation)
        ContinuationCheckpoint afterAsst = nextCpBuilder.activeStepInProgress(false).activeAssistantEntryId(null).build();
        MidTurnInputResult consumedMidTurn = tryConsumeLateSteerOrInject(
                req, turn, afterAsst, latestCp, windowState, runConfig, fencingToken, loopController.signal(), emitter);
        if (consumedMidTurn.blockedCheckpoint() != null) {
            return PhaseStepResult.next(consumedMidTurn.blockedCheckpoint());
        }
        if (consumedMidTurn.appendedEntry() != null) {
            ContinuationCheckpoint continueCp = afterAsst.toBuilder()
                    .lastCommittedEntryId(consumedMidTurn.appendedEntry().id())
                    .phase(ContinuationPhase.MODEL_STEP_PENDING)
                    .build();
            return PhaseStepResult.next(persistCheckpoint(req, continueCp, latestCp));
        }

        RunTerminationReason termReason = stepResult.doomLoopBroken()
                ? RunTerminationReason.NO_PROGRESS
                : (response.stopReason() == StopReason.MAX_TOKENS
                        ? RunTerminationReason.MODEL_MAX_TOKENS
                        : RunTerminationReason.COMPLETED);
        ContinuationCheckpoint finalCp = afterAsst.toBuilder()
                .pendingTerminationReason(termReason)
                .pendingFinalOutputText(taggedAssistant.plainText())
                .phase(ContinuationPhase.FINALIZATION_PENDING)
                .build();
        return PhaseStepResult.next(persistCheckpoint(req, finalCp, latestCp));
    }

    // =========================================================================
    // Phase 3: TOOL_BATCH_PENDING
    // =========================================================================

    private static ContinuationCheckpoint committedGuardrailBlock(List<SessionEntry> afterAssistant, TurnRecord turn,
                                                                   ContinuationCheckpoint.Builder builder) {
        String id = turn.turnId();
        String incarnation = turn.executionIncarnation();
        var entry = findLatestTaggedMessage(afterAssistant, id, incarnation, KIND_GUARDRAIL_REFUSAL);
        if (entry == null) {
            entry = findLatestTaggedMessage(afterAssistant, id, incarnation, KIND_GUARDRAIL_REDACTED_USER);
        }
        if (entry == null) return null;
        var metadata = entry.message().metadata();
        return builder.activeStepInProgress(false)
                .activeAssistantEntryId(null)
                .activeHandoffTargetProfileId(null)
                .lastCommittedEntryId(entry.id())
                .pendingTerminationReason(RunTerminationReason.GUARDRAIL_BLOCKED)
                .pendingFinalOutputText(entry.message() instanceof Message.AssistantMessage refusal ? refusal.plainText() : null)
                .pendingErrorCode((String) metadata.get("guardrailCode"))
                .pendingErrorMessage((String) metadata.get("guardrailReason"))
                .phase(ContinuationPhase.FINALIZATION_PENDING)
                .build();
    }

    private PhaseStepResult executeToolBatchPending(DurableExecutionBridge.ExecutionRequest req,
                                                    TurnRecord turn,
                                                    ContinuationCheckpoint cp,
                                                    AtomicReference<ContinuationCheckpoint> latestCp,
                                                    RunWindowState windowState,
                                                    EffectiveRunConfig runConfig,
                                                    long fencingToken,
                                                    AbortSignal.Controller loopController,
                                                    ToolBatchExecutor toolBatchExecutor,
                                                    Consumer<AgentEvent> emitter) {
        String turnId = turn.turnId();
        String incarnation = turn.executionIncarnation();
        String sessionId = turn.sessionId();
        DurableOwnership ownership = req.ownership();
        ToolExecutionJournal journal = req.journal();
        ApprovalStore approvalStore = req.approvalStore();

        RunWindowState.Snapshot snap = windowState.snapshotBranchAndProjection();
        List<SessionEntry> branch = snap.branch();
        SessionProjection projection = snap.projection();

        // 1. Resolve active AssistantMessage entry
        SessionEntry.MessageEntry asstEntry = findAssistantEntry(branch, cp.activeAssistantEntryId(), turnId, incarnation);
        if (asstEntry == null || !(asstEntry.message() instanceof Message.AssistantMessage am) || am.toolCalls().isEmpty()) {
            // No unclosed tool batch exists — advance cleanly to POST_BATCH_PENDING
            ContinuationCheckpoint next = cp.toBuilder()
                    .phase(ContinuationPhase.POST_BATCH_PENDING)
                    .build();
            return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
        }
        String activeAsstId = asstEntry.id();
        List<ContentBlock.ToolCallBlock> allCalls = am.toolCalls();

        // 2. Check if tagged TOOL_BATCH ToolMessage already exists AFTER activeAsstId (W4 crash!)
        List<SessionEntry> afterAsst = entriesAfter(branch, activeAsstId);
        SessionEntry.MessageEntry existingToolBatch = findTaggedMessage(afterAsst, turnId, incarnation, KIND_TOOL_BATCH);
        ContinuationCheckpoint blocked = committedGuardrailBlock(afterAsst, turn, cp.toBuilder());
        if (blocked != null) {
            return PhaseStepResult.next(persistCheckpoint(req, blocked, latestCp));
        }
        if (existingToolBatch != null) {
            // 工具结果可能已提交，但同批 STEER 的拒绝检查点尚未写入。
            var steer = tryConsumeSteer(req, turn, cp, latestCp, windowState, runConfig,
                    fencingToken, loopController.signal(), emitter);
            if (steer.blockedCheckpoint() != null) return PhaseStepResult.next(steer.blockedCheckpoint());
            ContinuationCheckpoint next = cp.toBuilder()
                    .activeAssistantEntryId(activeAsstId)
                    .lastCommittedEntryId(steer.appendedEntry() == null ? existingToolBatch.id() : steer.appendedEntry().id())
                    .phase(ContinuationPhase.POST_BATCH_PENDING)
                    .build();
            return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
        }

        // 3. Check if an active PendingApprovalEntry matches this turn + executionIncarnation
        Optional<SessionEntry.PendingApprovalEntry> pendingOpt = projection.activePendingApproval()
                .filter(p -> matchesPendingApprovalForTurn(p, turnId, incarnation));
        if (pendingOpt.isPresent()) {
            SessionEntry.PendingApprovalEntry pending = pendingOpt.get();
            Optional<DurableApprovalRecord> decOpt = approvalStore.getDecision(sessionId, pending.approvalId());
            if (decOpt.isPresent()) {
                if (decOpt.get().decisionKind() == ApprovalDecisionKind.CANCELLED) {
                    ContinuationCheckpoint next = cp.toBuilder()
                            .activeAssistantEntryId(activeAsstId)
                            .activeApprovalId(pending.approvalId())
                            .phase(ContinuationPhase.CANCEL_CLEANUP_PENDING)
                            .build();
                    return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
                }
                ContinuationCheckpoint next = cp.toBuilder()
                        .activeAssistantEntryId(activeAsstId)
                        .activeApprovalId(pending.approvalId())
                        .lastCommittedEntryId(pending.id())
                        .phase(ContinuationPhase.APPROVAL_DECISION_READY)
                        .build();
                return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
            }
            ContinuationCheckpoint suspCp = cp.toBuilder()
                    .activeAssistantEntryId(activeAsstId)
                    .activeApprovalId(pending.approvalId())
                    .lastCommittedEntryId(pending.id())
                    .phase(ContinuationPhase.APPROVAL_PENDING)
                    .build();
            PendingApprovalInfo info = new PendingApprovalInfo(
                    pending.approvalId(), turnId, pending.pendingToolCallId(),
                    pending.pendingToolName(), pending.pendingToolArgumentsJson(), pending.reason());
            return PhaseStepResult.outcome(DurableExecutionBridge.ExecutionOutcome.suspendedApproval(suspCp, info));
        }

        // 4. Flush pending RECONCILED state patches atomically under lease (RFC-028 §5.2, §6.2)
        List<SessionEntry.StatePatchEntry> flushedPatches = journal.flushPendingReconciledStatePatches(
                sessionId, ownership, turnId, activeAsstId, req.nowSupplier().get());
        if (!flushedPatches.isEmpty()) {
            for (SessionEntry.StatePatchEntry patch : flushedPatches) {
                windowState.recordExternallyCommittedEntry(patch);
                AgentLoop.emit(emitter, new AgentEvent.StateDelta(
                        sessionId, turnId, patch.namespace(), patch.patch(), Instant.now()));
            }
            snap = windowState.snapshotBranchAndProjection();
            projection = snap.projection();
        }

        // 5. Inspect ToolExecutionJournal for (turnId, activeAsstId)
        List<JournalEntry> journalEntries = journal.listByAssistantEntry(turnId, activeAsstId);
        Map<String, JournalEntry> journalByCallId = new LinkedHashMap<>();
        for (JournalEntry je : journalEntries) {
            journalByCallId.put(je.invocationId().toolCallId(), je);
        }

        AgentProfile activeProfile = ProfileResolver.resolveActiveProfile(runtime, cp.activeProfileId());
        EffectiveRunConfig batchRunConfig = activeProfile != null
                ? runConfig.withOverrides(
                        runConfig.modelBindingSupplier(),
                        ProfileResolver.resolvePolicyStateSupplier(activeProfile, runConfig))
                : runConfig;
        AgentSession.ModelBinding binding = activeProfile != null
                ? ProfileResolver.resolveModelBinding(
                        runtime, activeProfile, batchRunConfig, req.principal(),
                        batchRunConfig.sessionModelBindingSupplier().get())
                : batchRunConfig.modelBindingSupplier().get();
        long policyGen = AgentLoop.effectivePolicyState(runtime, batchRunConfig.policyStateSupplier()).generation();
        StepProjectionSnapshot stepSnapshot = StepProjectionSnapshot.from(projection, policyGen);
        Map<String, Object> resolutionAttrs = ToolInvocationRunner.buildResolutionAttributes(
                Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, turn.source()), batchRunConfig.toolAttributes());
        ToolResolutionContext resolutionContext = new ToolResolutionContext(
                sessionId, req.principal(), binding.model(), projection.state(), resolutionAttrs);
        ResolvedToolCatalog toolCatalog = ResolvedToolCatalog.resolve(
                runtime, activeProfile, batchRunConfig, resolutionContext);

        BatchResultLedger ledger = toolBatchExecutor.newLedger(windowState, fencingToken, projection.state());
        List<ContentBlock.ToolCallBlock> callsToExecute = new ArrayList<>();
        Set<String> retryApprovedCallIds = new HashSet<>();
        UnknownEffectInfo firstBlockingUnknown = null;
        String committedHandoffTarget = null;
        int effectiveHandoffCount = cp.handoffCount();

        for (ContentBlock.ToolCallBlock call : allCalls) {
            JournalEntry entry = journalByCallId.get(call.id());
            if (entry == null) {
                callsToExecute.add(call);
                continue;
            }
            JournalEntryStatus st = entry.status();
            if (st == JournalEntryStatus.COMPLETED
                    || st == JournalEntryStatus.FAILED
                    || st == JournalEntryStatus.RECONCILED
                    || st == JournalEntryStatus.SKIPPED) {
                JournalResultPayload payload = entry.resultPayload() != null
                        ? entry.resultPayload()
                        : (st == JournalEntryStatus.FAILED
                                ? JournalResultPayload.errorText("Tool failed")
                                : JournalResultPayload.okText(""));
                ledger.seedMemoizedResult(call, payload);
                if (st == JournalEntryStatus.COMPLETED && !payload.isError()) {
                    AgentTool tool = toolCatalog.get(call.name());
                    if (tool instanceof HandoffTool ht) {
                        committedHandoffTarget = ht.targetProfileId();
                        Object hcObj = payload.details().get("handoffCount");
                        if (hcObj instanceof Number num) {
                            effectiveHandoffCount = Math.max(effectiveHandoffCount, num.intValue());
                        } else {
                            effectiveHandoffCount = Math.max(effectiveHandoffCount, cp.handoffCount() + 1);
                        }
                    }
                }
            } else if (st == JournalEntryStatus.RETRY_APPROVED) {
                callsToExecute.add(call);
                retryApprovedCallIds.add(call.id());
            } else if (st == JournalEntryStatus.DISPATCHED || st == JournalEntryStatus.UNKNOWN) {
                ToolRecoveryPolicy snapshotPolicy = entry.recoveryPolicySnapshot();
                if (snapshotPolicy == ToolRecoveryPolicy.AUTO_RETRY) {
                    callsToExecute.add(call);
                } else if (snapshotPolicy == ToolRecoveryPolicy.FAIL_TO_MODEL) {
                    if (st == JournalEntryStatus.DISPATCHED) {
                        journal.markUnknown(sessionId, ownership, entry.invocationId(), req.nowSupplier().get());
                    }
                    Map<String, Object> details = new LinkedHashMap<>();
                    details.put("openhusky.uncertainEffect", Boolean.TRUE);
                    details.put("durableIdempotencyKey", entry.durableIdempotencyKey());
                    ToolResult uncertainErr = ToolResult.error(
                            "Tool '" + call.name() + "' was interrupted with uncertain external effect "
                                    + "(idempotencyKey=" + entry.durableIdempotencyKey() + ")",
                            details);
                    ledger.seedMemoizedResult(call, JournalResultPayload.fromToolResult(uncertainErr, null));
                } else {
                    // SUSPEND_FOR_RECONCILIATION (fail-closed default)
                    if (st == JournalEntryStatus.DISPATCHED) {
                        journal.markUnknown(sessionId, ownership, entry.invocationId(), req.nowSupplier().get());
                    }
                    if (firstBlockingUnknown == null) {
                        JournalEntry refreshed = journal.get(entry.invocationId()).orElse(entry);
                        firstBlockingUnknown = UnknownEffectInfo.fromJournalEntry(sessionId, refreshed);
                    }
                }
            }
        }

        // If any blocking unknown effect was detected on recovery, suspend fail-closed!
        if (firstBlockingUnknown != null) {
            AgentLoop.emit(emitter, new AgentEvent.TurnSuspendedUnknownEffect(
                    sessionId, turnId, activeAsstId,
                    firstBlockingUnknown.invocationId().toolCallId(),
                    firstBlockingUnknown.toolName(),
                    firstBlockingUnknown.durableIdempotencyKey(),
                    Instant.now()));
            ContinuationCheckpoint suspCp = cp.toBuilder()
                    .activeAssistantEntryId(activeAsstId)
                    .unknownToolCallId(firstBlockingUnknown.invocationId().toolCallId())
                    .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                    .build();
            return PhaseStepResult.outcome(
                    DurableExecutionBridge.ExecutionOutcome.suspendedUnknownEffect(suspCp, firstBlockingUnknown));
        }

        // 6. Execute untouched / AUTO_RETRY / RETRY_APPROVED calls (if any)
        ToolBatchExecutor.ToolBatchOutcome batchOutcome;
        List<String> claimedSteerIds = new ArrayList<>();
        if (callsToExecute.isEmpty()) {
            batchOutcome = new ToolBatchExecutor.ToolBatchOutcome(
                    ledger.snapshotOrdered(allCalls),
                    ledger.snapshotMetadata(),
                    null,
                    0,
                    null,
                    null,
                    committedHandoffTarget,
                    effectiveHandoffCount,
                    null);
        } else {
            DurableToolContext durableCtx = new DurableToolContext(
                    turnId, sessionId, activeAsstId, cp.totalSteps(), ownership,
                    journal, retryApprovedCallIds, allCalls, null, incarnation);
            Supplier<String> twoPhaseSteerDrainer = () -> {
                List<RunControlPlane.Command.Steer> steers = runtime.controlPlane().claimSteerInFlight(
                        sessionId, turnId, incarnation, ownership.executionGeneration());
                if (steers == null || steers.isEmpty()) {
                    return null;
                }
                List<String> texts = new ArrayList<>(steers.size());
                for (RunControlPlane.Command.Steer s : steers) {
                    if (s.commandId() != null) {
                        claimedSteerIds.add(s.commandId());
                    }
                    if (s.text() != null && !s.text().isBlank()) {
                        texts.add(s.text());
                    }
                }
                return texts.isEmpty() ? null : String.join("\n", texts);
            };
            batchOutcome = toolBatchExecutor.executeDurableToolBatch(
                    turnId,
                    windowState,
                    cp.turnIndex(),
                    cp.totalSteps(),
                    Math.max(1, cp.stepInTurn()),
                    activeAsstId,
                    allCalls,
                    callsToExecute,
                    ledger,
                    stepSnapshot,
                    toolCatalog,
                    batchRunConfig,
                    binding,
                    twoPhaseSteerDrainer,
                    loopController.signal(),
                    Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, turn.source()),
                    emitter,
                    fencingToken,
                    cp.activeProfileId(),
                    cp.handoffCount(),
                    durableCtx
            );
        }

        // 7. Handle approval suspension
        if (batchOutcome.suspendedApproval() != null) {
            PendingApprovalInfo info = batchOutcome.suspendedApproval();
            ContinuationCheckpoint suspCp = cp.toBuilder()
                    .activeAssistantEntryId(activeAsstId)
                    .activeApprovalId(info.approvalId())
                    .lastCommittedEntryId(batchOutcome.suspendedApprovalEntryId() != null
                            ? batchOutcome.suspendedApprovalEntryId() : cp.lastCommittedEntryId())
                    .phase(ContinuationPhase.APPROVAL_PENDING)
                    .build();
            return PhaseStepResult.outcome(DurableExecutionBridge.ExecutionOutcome.suspendedApproval(suspCp, info));
        }

        // 8. Handle unknown-effect suspension (e.g. dispatched mutating tool timed out)
        if (batchOutcome.suspendedUnknownEffect() != null) {
            UnknownEffectInfo uei = batchOutcome.suspendedUnknownEffect();
            AgentLoop.emit(emitter, new AgentEvent.TurnSuspendedUnknownEffect(
                    sessionId, turnId, activeAsstId,
                    uei.invocationId().toolCallId(),
                    uei.toolName(),
                    uei.durableIdempotencyKey(),
                    Instant.now()));
            ContinuationCheckpoint suspCp = cp.toBuilder()
                    .activeAssistantEntryId(activeAsstId)
                    .unknownToolCallId(uei.invocationId().toolCallId())
                    .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                    .build();
            return PhaseStepResult.outcome(
                    DurableExecutionBridge.ExecutionOutcome.suspendedUnknownEffect(suspCp, uei));
        }

        // 9. Append closing ToolMessage tagged with openhusky.durable.kind = TOOL_BATCH
        Map<String, Object> toolMsgMeta = new LinkedHashMap<>(batchOutcome.metadata());
        toolMsgMeta.put(META_TURN_ID, turnId);
        toolMsgMeta.put(META_EXECUTION_INCARNATION, incarnation);
        toolMsgMeta.put(META_STEP, Math.max(1, cp.stepInTurn()));
        toolMsgMeta.put(META_KIND, KIND_TOOL_BATCH);
        SessionEntry toolMsgEntry = appendFencedMessage(
                windowState, fencingToken,
                new Message.ToolMessage(List.copyOf(batchOutcome.results()), toolMsgMeta));
        String latestEntryId = toolMsgEntry.id();

        // 10. If steering arrived mid-batch, evaluate InputGuardrails, append tagged STEER UserMessage & commit two-phase commands
        if (batchOutcome.steeringText() != null && !batchOutcome.steeringText().isBlank()) {
            Map<String, Object> steerMeta = new LinkedHashMap<>();
            steerMeta.put("steering", Boolean.TRUE);
            steerMeta.put(META_TURN_ID, turnId);
            steerMeta.put(META_EXECUTION_INCARNATION, incarnation);
            steerMeta.put(META_KIND, KIND_STEER);
            if (!claimedSteerIds.isEmpty()) {
                steerMeta.put(META_CONSUMED_COMMAND_IDS, List.copyOf(claimedSteerIds));
            }
            Message.UserMessage rawSteer = Message.UserMessage.of(batchOutcome.steeringText(), steerMeta);
            MidTurnInputResult guardResult = evaluateAndPersistMidTurnInput(
                    req, turn, cp, latestCp, windowState, runConfig, fencingToken, InputGuardrail.Source.STEERING,
                    rawSteer, claimedSteerIds, loopController.signal(), emitter);
            if (guardResult.blockedCheckpoint() != null) {
                return PhaseStepResult.next(guardResult.blockedCheckpoint());
            }
            if (guardResult.appendedEntry() != null) {
                latestEntryId = guardResult.appendedEntry().id();
                String appliedText = (guardResult.appendedEntry() instanceof SessionEntry.MessageEntry me
                        && me.message() instanceof Message.UserMessage um)
                        ? um.plainText() : batchOutcome.steeringText();
                AgentLoop.emit(emitter, new AgentEvent.SteeringApplied(
                        sessionId, turnId, appliedText, batchOutcome.skippedCount(), Instant.now()));
            }
        }

        String finalHandoffTarget = batchOutcome.handoffTargetProfileId() != null
                ? batchOutcome.handoffTargetProfileId() : committedHandoffTarget;
        int finalHandoffCount = batchOutcome.handoffTargetProfileId() != null
                ? batchOutcome.handoffCount() : effectiveHandoffCount;

        ContinuationCheckpoint.Builder nextCp = cp.toBuilder()
                .activeAssistantEntryId(activeAsstId)
                .lastCommittedEntryId(latestEntryId)
                .phase(ContinuationPhase.POST_BATCH_PENDING);
        if (finalHandoffTarget != null) {
            nextCp.activeProfileId(finalHandoffTarget)
                    .handoffCount(finalHandoffCount)
                    .activeHandoffTargetProfileId(finalHandoffTarget);
        }
        return PhaseStepResult.next(persistCheckpoint(req, nextCp.build(), latestCp));
    }

    // =========================================================================
    // Phase 4: APPROVAL_PENDING
    // =========================================================================

    private PhaseStepResult executeApprovalPending(DurableExecutionBridge.ExecutionRequest req,
                                                   TurnRecord turn,
                                                   ContinuationCheckpoint cp,
                                                   AtomicReference<ContinuationCheckpoint> latestCp,
                                                   ApprovalStore approvalStore) {
        String sessionId = turn.sessionId();
        String approvalId = cp.activeApprovalId();
        if (approvalId != null) {
            Optional<DurableApprovalRecord> decOpt = approvalStore.getDecision(sessionId, approvalId);
            if (decOpt.isPresent()) {
                if (decOpt.get().decisionKind() == ApprovalDecisionKind.CANCELLED) {
                    ContinuationCheckpoint next = cp.toBuilder()
                            .phase(ContinuationPhase.CANCEL_CLEANUP_PENDING)
                            .build();
                    return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
                }
                ContinuationCheckpoint next = cp.toBuilder()
                        .phase(ContinuationPhase.APPROVAL_DECISION_READY)
                        .build();
                return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
            }
        }
        // Not yet decided -> re-park in SUSPENDED_WAITING_APPROVAL
        return PhaseStepResult.outcome(DurableExecutionBridge.ExecutionOutcome.suspendedApproval(cp, null));
    }

    // =========================================================================
    // Phase 5: APPROVAL_DECISION_READY (Solving P0-3 + Chained 2nd Approval)
    // =========================================================================

    private PhaseStepResult executeApprovalDecisionReady(DurableExecutionBridge.ExecutionRequest req,
                                                         TurnRecord turn,
                                                         ContinuationCheckpoint cp,
                                                         AtomicReference<ContinuationCheckpoint> latestCp,
                                                         RunWindowState windowState,
                                                         EffectiveRunConfig runConfig,
                                                         long fencingToken,
                                                         AbortSignal.Controller loopController,
                                                         ApprovalCheckpointRecovery approvalRecovery,
                                                         ApprovalStore approvalStore,
                                                         ToolExecutionJournal journal,
                                                         Consumer<AgentEvent> emitter) {
        String turnId = turn.turnId();
        String incarnation = turn.executionIncarnation();
        String sessionId = turn.sessionId();
        DurableOwnership ownership = req.ownership();

        RunWindowState.Snapshot snap = windowState.snapshotBranchAndProjection();
        List<SessionEntry> branch = snap.branch();
        SessionProjection projection = snap.projection();
        Optional<SessionEntry.PendingApprovalEntry> pendingOpt = projection.activePendingApproval()
                .filter(p -> matchesPendingApprovalForTurn(p, turnId, incarnation));

        // P1-10: If no active PENDING entry remains on branch, recover the RESOLVED PendingApprovalEntry
        // by checkpoint.activeApprovalId() so a crash in the RESOLVED-to-dispatch/reject window NEVER
        // discards the user's modified args or rejection decision!
        SessionEntry.PendingApprovalEntry pending;
        if (pendingOpt.isPresent()) {
            pending = pendingOpt.get();
        } else if (cp.activeApprovalId() != null) {
            SessionEntry.PendingApprovalEntry recovered = findPendingApprovalById(
                    branch, cp.activeApprovalId(), turnId, incarnation);
            if (recovered == null) {
                ContinuationCheckpoint next = cp.toBuilder()
                        .activeApprovalId(null)
                        .phase(ContinuationPhase.TOOL_BATCH_PENDING)
                        .build();
                return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
            }
            pending = recovered;
        } else {
            ContinuationCheckpoint next = cp.toBuilder()
                    .activeApprovalId(null)
                    .phase(ContinuationPhase.TOOL_BATCH_PENDING)
                    .build();
            return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
        }

        // Case A: Chained 2nd approval in the same batch!
        if (cp.activeApprovalId() != null && !cp.activeApprovalId().equals(pending.approvalId())) {
            Optional<DurableApprovalRecord> dec2 = approvalStore.getDecision(sessionId, pending.approvalId());
            if (dec2.isEmpty()) {
                ContinuationCheckpoint suspCp = cp.toBuilder()
                        .activeApprovalId(pending.approvalId())
                        .lastCommittedEntryId(pending.id())
                        .phase(ContinuationPhase.APPROVAL_PENDING)
                        .build();
                PendingApprovalInfo info = new PendingApprovalInfo(
                        pending.approvalId(), turnId, pending.pendingToolCallId(),
                        pending.pendingToolName(), pending.pendingToolArgumentsJson(), pending.reason());
                return PhaseStepResult.outcome(DurableExecutionBridge.ExecutionOutcome.suspendedApproval(suspCp, info));
            }
            if (dec2.get().decisionKind() == ApprovalDecisionKind.CANCELLED) {
                ContinuationCheckpoint next = cp.toBuilder()
                        .activeApprovalId(pending.approvalId())
                        .phase(ContinuationPhase.CANCEL_CLEANUP_PENDING)
                        .build();
                return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
            }
            // Update activeApprovalId to approvalId_2 and proceed to execute it
            cp = cp.toBuilder().activeApprovalId(pending.approvalId()).build();
            cp = persistCheckpoint(req, cp, latestCp);
        }

        Optional<DurableApprovalRecord> decOpt = approvalStore.getDecision(sessionId, pending.approvalId());
        if (decOpt.isEmpty()) {
            ContinuationCheckpoint suspCp = cp.toBuilder()
                    .activeApprovalId(pending.approvalId())
                    .phase(ContinuationPhase.APPROVAL_PENDING)
                    .build();
            return PhaseStepResult.outcome(DurableExecutionBridge.ExecutionOutcome.suspendedApproval(suspCp, null));
        }
        DurableApprovalRecord approvalRecord = decOpt.get();
        if (approvalRecord.decisionKind() == ApprovalDecisionKind.CANCELLED) {
            ContinuationCheckpoint next = cp.toBuilder()
                    .phase(ContinuationPhase.CANCEL_CLEANUP_PENDING)
                    .build();
            return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
        }

        ApprovalDecision decision = approvalRecord.toApprovalDecision().orElseThrow();
        String asstEntryId = pending.assistantMessageEntryId() != null
                ? pending.assistantMessageEntryId()
                : cp.activeAssistantEntryId();
        ToolInvocationId approvedInvId = new ToolInvocationId(turnId, asstEntryId, pending.pendingToolCallId());

        // CRITICAL (RFC-028 §5.2 P0-3): ALWAYS inspect ToolExecutionJournal BEFORE any dispatch!
        Optional<JournalEntry> existingJournalOpt = journal.get(approvedInvId);
        if (existingJournalOpt.isPresent()) {
            JournalEntry existing = existingJournalOpt.get();
            JournalEntryStatus st = existing.status();

            // Subcase C1: Already completed/failed/reconciled/skipped before crash
            if (st == JournalEntryStatus.COMPLETED
                    || st == JournalEntryStatus.FAILED
                    || st == JournalEntryStatus.RECONCILED
                    || st == JournalEntryStatus.SKIPPED) {
                String lastId = ensureApprovalResolvedIdempotently(
                        windowState, pending, approvalRecord, approvalRecovery, approvalStore, runConfig, fencingToken);
                ContinuationCheckpoint next = cp.toBuilder()
                        .activeApprovalId(null)
                        .lastCommittedEntryId(lastId != null ? lastId : cp.lastCommittedEntryId())
                        .phase(ContinuationPhase.TOOL_BATCH_PENDING)
                        .build();
                return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
            }

            // Subcase C2: Crashed AFTER approved tool reached DISPATCHED or UNKNOWN!
            if (st == JournalEntryStatus.DISPATCHED || st == JournalEntryStatus.UNKNOWN) {
                String lastId = ensureApprovalResolvedIdempotently(
                        windowState, pending, approvalRecord, approvalRecovery, approvalStore, runConfig, fencingToken);
                ToolRecoveryPolicy policySnapshot = existing.recoveryPolicySnapshot();
                if (policySnapshot == ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION) {
                    if (st == JournalEntryStatus.DISPATCHED) {
                        journal.markUnknown(sessionId, ownership, approvedInvId, req.nowSupplier().get());
                    }
                    JournalEntry refreshed = journal.get(approvedInvId).orElse(existing);
                    UnknownEffectInfo uei = UnknownEffectInfo.fromJournalEntry(sessionId, refreshed);
                    AgentLoop.emit(emitter, new AgentEvent.TurnSuspendedUnknownEffect(
                            sessionId, turnId, asstEntryId,
                            approvedInvId.toolCallId(), refreshed.toolName(), refreshed.durableIdempotencyKey(),
                            Instant.now()));
                    ContinuationCheckpoint suspCp = cp.toBuilder()
                            .activeApprovalId(null)
                            .activeAssistantEntryId(asstEntryId)
                            .unknownToolCallId(approvedInvId.toolCallId())
                            .lastCommittedEntryId(lastId != null ? lastId : cp.lastCommittedEntryId())
                            .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                            .build();
                    return PhaseStepResult.outcome(
                            DurableExecutionBridge.ExecutionOutcome.suspendedUnknownEffect(suspCp, uei));
                }
                if (policySnapshot == ToolRecoveryPolicy.FAIL_TO_MODEL) {
                    if (st == JournalEntryStatus.DISPATCHED) {
                        journal.markUnknown(sessionId, ownership, approvedInvId, req.nowSupplier().get());
                    }
                    ContinuationCheckpoint next = cp.toBuilder()
                            .activeApprovalId(null)
                            .activeAssistantEntryId(asstEntryId)
                            .lastCommittedEntryId(lastId != null ? lastId : cp.lastCommittedEntryId())
                            .phase(ContinuationPhase.TOOL_BATCH_PENDING)
                            .build();
                    return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
                }
                // AUTO_RETRY: fall through to re-execute with identical ToolInvocationId & persisted decision!
            }
        }

        // Subcase C3 (RETRY_APPROVED) or C4 (Absent) or C2-AUTO_RETRY: execute approved/rejected tool through journal
        boolean isRetryApproved = existingJournalOpt.isPresent()
                && existingJournalOpt.get().status() == JournalEntryStatus.RETRY_APPROVED;
        List<ContentBlock.ToolCallBlock> allOriginalCalls = ApprovalCheckpointRecovery.resolveOriginalToolCalls(branch, pending);
        DurableToolContext durableCtx = new DurableToolContext(
                turnId,
                sessionId,
                asstEntryId,
                cp.totalSteps(),
                ownership,
                journal,
                isRetryApproved ? Set.of(pending.pendingToolCallId()) : Set.of(),
                allOriginalCalls,
                pending.approvalId(),
                incarnation
        );

        long policyGen = AgentLoop.effectivePolicyState(runtime, runConfig.policyStateSupplier()).generation();
        StepProjectionSnapshot stepSnapshot = StepProjectionSnapshot.from(projection, policyGen);

        try {
            ApprovalCheckpointRecovery.ResumedPendingContext resumed = approvalRecovery.executeResumedPendingTool(
                    turnId,
                    windowState,
                    branch,
                    stepSnapshot,
                    pending,
                    decision,
                    runConfig,
                    loopController,
                    fencingToken,
                    Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, turn.source()),
                    emitter,
                    cp.activeProfileId(),
                    cp.handoffCount(),
                    durableCtx,
                    approvalStore
            );
            String latestLeaf = windowState.snapshotBranchAndProjection().branch().isEmpty()
                    ? cp.lastCommittedEntryId()
                    : windowState.snapshotBranchAndProjection().branch()
                            .get(windowState.snapshotBranchAndProjection().branch().size() - 1).id();

            ContinuationCheckpoint.Builder nextCp = cp.toBuilder()
                    .activeApprovalId(null)
                    .activeAssistantEntryId(asstEntryId)
                    .lastCommittedEntryId(latestLeaf)
                    .phase(ContinuationPhase.TOOL_BATCH_PENDING);
            if (resumed.handoffTargetProfileId() != null) {
                nextCp.activeProfileId(resumed.handoffTargetProfileId())
                        .handoffCount(resumed.handoffCount())
                        .activeHandoffTargetProfileId(resumed.handoffTargetProfileId());
            }
            return PhaseStepResult.next(persistCheckpoint(req, nextCp.build(), latestCp));
        } catch (ToolUnknownEffectException uee) {
            UnknownEffectInfo uei = uee.unknownEffect();
            AgentLoop.emit(emitter, new AgentEvent.TurnSuspendedUnknownEffect(
                    sessionId, turnId, asstEntryId,
                    uei.invocationId().toolCallId(), uei.toolName(), uei.durableIdempotencyKey(),
                    Instant.now()));
            ContinuationCheckpoint suspCp = cp.toBuilder()
                    .activeApprovalId(null)
                    .activeAssistantEntryId(asstEntryId)
                    .unknownToolCallId(uei.invocationId().toolCallId())
                    .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                    .build();
            return PhaseStepResult.outcome(
                    DurableExecutionBridge.ExecutionOutcome.suspendedUnknownEffect(suspCp, uei));
        }
    }

    private String ensureApprovalResolvedIdempotently(RunWindowState windowState,
                                                      SessionEntry.PendingApprovalEntry pending,
                                                      DurableApprovalRecord approvalRecord,
                                                      ApprovalCheckpointRecovery approvalRecovery,
                                                      ApprovalStore approvalStore,
                                                      EffectiveRunConfig runConfig,
                                                      long fencingToken) {
        SessionProjection proj = windowState.projection();
        Optional<SessionEntry.PendingApprovalEntry> active = proj.activePendingApproval();
        if (active.isEmpty() || !pending.approvalId().equals(active.get().approvalId())) {
            return null;
        }
        SessionEntry resolvedEntry = approvalRecovery.appendPendingApprovalTransition(
                windowState, pending, SessionEntry.PendingApprovalEntry.STATUS_RESOLVED, fencingToken);
        approvalStore.markApplied(pending.approvalId(), resolvedEntry.id());
        if (DurableApprovalRecord.GRANT_SESSION.equalsIgnoreCase(approvalRecord.grantScope())
                && approvalRecord.decisionKind() == ApprovalDecisionKind.APPROVED) {
            AgentSession.PolicyState policyState = AgentLoop.effectivePolicyState(runtime, runConfig.policyStateSupplier());
            if (!policyState.perRunOverride()) {
                SessionEntry grantEntry = windowState.appendFenced(fencingToken, parentId ->
                        new SessionEntry.ApprovalGrantEntry(
                                UUID.randomUUID().toString(), parentId, Instant.now(),
                                pending.pendingToolName(), policyState.policy().fingerprint(), false));
                return grantEntry.id();
            }
        }
        return resolvedEntry.id();
    }

    // =========================================================================
    // Phase 6: UNKNOWN_EFFECT_PENDING
    // =========================================================================

    private PhaseStepResult executeUnknownEffectPending(DurableExecutionBridge.ExecutionRequest req,
                                                        TurnRecord turn,
                                                        ContinuationCheckpoint cp,
                                                        AtomicReference<ContinuationCheckpoint> latestCp,
                                                        ToolExecutionJournal journal) {
        String turnId = turn.turnId();
        String asstId = cp.activeAssistantEntryId();
        if (asstId != null) {
            List<JournalEntry> rows = journal.listByAssistantEntry(turnId, asstId);
            for (JournalEntry row : rows) {
                if (row.status().isBlockingUnknown()
                        && row.recoveryPolicySnapshot() == ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION) {
                    UnknownEffectInfo uei = UnknownEffectInfo.fromJournalEntry(turn.sessionId(), row);
                    ContinuationCheckpoint parked = cp.toBuilder()
                            .unknownToolCallId(row.invocationId().toolCallId())
                            .build();
                    return PhaseStepResult.outcome(
                            DurableExecutionBridge.ExecutionOutcome.suspendedUnknownEffect(parked, uei));
                }
            }
        }
        ContinuationCheckpoint next = cp.toBuilder()
                .unknownToolCallId(null)
                .phase(ContinuationPhase.TOOL_BATCH_PENDING)
                .build();
        return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
    }

    // =========================================================================
    // Phase 7: POST_BATCH_PENDING
    // =========================================================================

    private ContinuationCheckpoint executePostBatchPending(DurableExecutionBridge.ExecutionRequest req,
                                                           TurnRecord turn,
                                                           ContinuationCheckpoint cp,
                                                           AtomicReference<ContinuationCheckpoint> latestCp,
                                                           RunWindowState windowState,
                                                           EffectiveRunConfig runConfig,
                                                           long fencingToken,
                                                           AbortSignal signal,
                                                           Consumer<AgentEvent> emitter) {
        String turnId = turn.turnId();
        String incarnation = turn.executionIncarnation();
        String sessionId = turn.sessionId();
        DurableOwnership ownership = req.ownership();

        // 1. Commit any IN_FLIGHT commands whose messages already landed on active branch
        Set<String> committedIds = collectCommittedCommandIds(windowState, turnId, incarnation);
        if (!committedIds.isEmpty()) {
            runtime.controlPlane().commitInFlightCommands(sessionId, committedIds, ownership.executionGeneration());
        }

        // 2. Evaluate endsTurnOnSuccess() when no handoff and no post-batch steering occurred
        RunWindowState.Snapshot snap = windowState.snapshotBranchAndProjection();
        List<SessionEntry> branch = snap.branch();
        SessionEntry.MessageEntry asstEntry = findAssistantEntry(branch, cp.activeAssistantEntryId(), turnId, incarnation);
        List<SessionEntry> afterAsst = entriesAfter(branch, asstEntry != null ? asstEntry.id() : cp.lastCommittedEntryId());
        ContinuationCheckpoint blocked = committedGuardrailBlock(afterAsst, turn, cp.toBuilder());
        if (blocked != null) {
            return persistCheckpoint(req, blocked, latestCp);
        }
        if (asstEntry != null && asstEntry.message() instanceof Message.AssistantMessage am
                && cp.activeHandoffTargetProfileId() == null) {
            SessionEntry.MessageEntry toolBatchEntry = findTaggedMessage(afterAsst, turnId, incarnation, KIND_TOOL_BATCH);
            boolean hasSteerAfter = findTaggedMessage(afterAsst, turnId, incarnation, KIND_STEER) != null;
            if (toolBatchEntry != null && !hasSteerAfter
                    && toolBatchEntry.message() instanceof Message.ToolMessage tm
                    && shouldEndTurnAfterBatch(sessionId, am.toolCalls(), tm, cp, runConfig, snap.projection(), turn.source(), req.principal())) {
                ContinuationCheckpoint next = cp.toBuilder()
                        .activeStepInProgress(false)
                        .activeAssistantEntryId(null)
                        .activeHandoffTargetProfileId(null)
                        .pendingTerminationReason(RunTerminationReason.COMPLETED)
                        .pendingFinalOutputText(am.plainText())
                        .phase(ContinuationPhase.FINALIZATION_PENDING)
                        .build();
                return persistCheckpoint(req, next, latestCp);
            }
        }

        // 3. Drain mid-turn two-phase INJECT commands if within budget & step limits (evaluating InputGuardrails)
        String lastId = cp.lastCommittedEntryId();
        if (cp.stepInTurn() < runConfig.maxStepsPerTurn()
                && (runConfig.maxTotalTokensPerRun() <= 0 || cp.totalTokens() < runConfig.maxTotalTokensPerRun())
                && (cp.deadlineAt() == null || effectiveInstant(req).isBefore(cp.deadlineAt()))) {
            MidTurnInputResult injected = tryConsumeTwoPhaseInject(
                    req, turn, cp, latestCp, windowState, runConfig, fencingToken, signal, emitter);
            if (injected.blockedCheckpoint() != null) {
                return injected.blockedCheckpoint();
            }
            if (injected.appendedEntry() != null) {
                lastId = injected.appendedEntry().id();
            }
        }

        // 4. Advance cleanly to next MODEL_STEP_PENDING
        ContinuationCheckpoint next = cp.toBuilder()
                .activeStepInProgress(false)
                .activeAssistantEntryId(null)
                .activeHandoffTargetProfileId(null)
                .lastCommittedEntryId(lastId)
                .phase(ContinuationPhase.MODEL_STEP_PENDING)
                .build();
        return persistCheckpoint(req, next, latestCp);
    }

    // =========================================================================
    // Phase 8: FINALIZATION_PENDING
    // =========================================================================

    private ContinuationCheckpoint checkpointInputBlock(DurableExecutionBridge.ExecutionRequest req,
                                                         ContinuationCheckpoint cp,
                                                         AtomicReference<ContinuationCheckpoint> latestCp,
                                                         InputGuardrail.Result.Block block,
                                                         List<String> commandIds,
                                                         Consumer<AgentEvent> emitter) {
        GuardrailDecision decision = switch (block.historyPolicy()) {
            case OMIT -> GuardrailDecision.BLOCK_OMITTED;
            case PERSIST_REDACTED -> GuardrailDecision.BLOCK_REDACTED;
            case PERSIST_REFUSAL_ONLY -> GuardrailDecision.BLOCK_REFUSAL;
        };
        String fallback = block.fallbackMessage();
        var saved = persistCheckpoint(req, cp.toBuilder()
                .phase(ContinuationPhase.FINALIZATION_PENDING)
                .activeStepInProgress(false).activeAssistantEntryId(null).activeHandoffTargetProfileId(null)
                .guardrailDecision(decision).blockedCommandIds(commandIds)
                .pendingTerminationReason(RunTerminationReason.GUARDRAIL_BLOCKED)
                .pendingFinalOutputText(fallback == null || fallback.isEmpty() ? null : fallback)
                .pendingErrorCode(block.code()).pendingErrorMessage(block.reason()).build(), latestCp);
        var turn = req.turn();
        if (!commandIds.isEmpty()) {
            runtime.controlPlane().commitInFlightCommands(turn.sessionId(), commandIds, req.ownership().executionGeneration());
        }
        if (saved.pendingFinalOutputText() != null) {
            AgentLoop.emit(emitter, new AgentEvent.TextDelta(turn.sessionId(), turn.turnId(), fallback, Instant.now()));
        }
        return saved;
    }

    private ContinuationCheckpoint ensureBlockedHistory(TurnRecord turn, ContinuationCheckpoint cp,
                                                          RunWindowState windowState, long fencingToken) {
        var branch = windowState.snapshotBranchAndProjection().branch();
        String id = turn.turnId();
        String incarnation = turn.executionIncarnation();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(META_TURN_ID, id);
        metadata.put(META_EXECUTION_INCARNATION, incarnation);
        if (!cp.blockedCommandIds().isEmpty()) metadata.put(META_CONSUMED_COMMAND_IDS, cp.blockedCommandIds());
        String lastId = cp.lastCommittedEntryId();
        if (cp.guardrailDecision() == GuardrailDecision.BLOCK_REDACTED) {
            SessionEntry redacted = findTaggedMessage(branch, id, incarnation, KIND_GUARDRAIL_REDACTED_USER);
            if (redacted == null) {
                String code = cp.pendingErrorCode() == null ? "BLOCKED" : cp.pendingErrorCode();
                var tags = new LinkedHashMap<>(metadata);
                tags.put(META_KIND, KIND_GUARDRAIL_REDACTED_USER);
                tags.put("guardrailRedacted", true);
                tags.put("guardrailCode", code);
                redacted = appendFencedMessage(windowState, fencingToken,
                        Message.UserMessage.of("[REDACTED BY INPUT GUARDRAIL: " + code + "]", tags));
            }
            lastId = redacted.id();
        }
        if (cp.pendingFinalOutputText() != null && !cp.pendingFinalOutputText().isEmpty()) {
            SessionEntry refusal = findTaggedMessage(branch, id, incarnation, KIND_GUARDRAIL_REFUSAL);
            if (refusal == null) {
                metadata.put(META_KIND, KIND_GUARDRAIL_REFUSAL);
                metadata.put("guardrailBlocked", true);
                if (cp.pendingErrorCode() != null) metadata.put("guardrailCode", cp.pendingErrorCode());
                if (cp.pendingErrorMessage() != null) metadata.put("guardrailReason", cp.pendingErrorMessage());
                refusal = appendFencedMessage(windowState, fencingToken, new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock(cp.pendingFinalOutputText())),
                        StopReason.END_TURN, TokenUsage.ZERO, metadata));
            }
            lastId = refusal.id();
        }
        return cp.toBuilder().lastCommittedEntryId(lastId).build();
    }

    private DurableExecutionBridge.ExecutionOutcome executeFinalizationPending(
            DurableExecutionBridge.ExecutionRequest req,
            TurnRecord turn,
            ContinuationCheckpoint cp,
            RunWindowState windowState,
            long startedNanos,
            Consumer<AgentEvent> emitter) {
        String turnId = turn.turnId();
        String sessionId = turn.sessionId();

        if (cp.guardrailDecision() == GuardrailDecision.BLOCK_REDACTED
                || cp.guardrailDecision() == GuardrailDecision.BLOCK_REFUSAL) {
            cp = ensureBlockedHistory(turn, cp, windowState, req.ownership().leaseFencingToken());
        }

        // Close unconsumed turn-targeted control commands while preserving session-scoped discardOnAbort=false injects
        runtime.controlPlane().cancelTargetedForTurn(sessionId, turnId, turn.executionIncarnation());

        RunTerminationReason termReason = cp.pendingTerminationReason() != null
                ? cp.pendingTerminationReason() : RunTerminationReason.COMPLETED;
        String finalText = cp.pendingFinalOutputText();
        Message.AssistantMessage lastAssistant = findLatestAssistantMessageForTurn(
                windowState, turnId, turn.executionIncarnation());
        if (finalText == null && lastAssistant != null && termReason != RunTerminationReason.GUARDRAIL_BLOCKED) {
            finalText = lastAssistant.plainText();
        }
        TokenUsage totalUsage = new TokenUsage((int) Math.min(Integer.MAX_VALUE, cp.inputTokens()),
                (int) Math.min(Integer.MAX_VALUE, cp.outputTokens()), 0, 0);
        StopReason stopReason = termReason == RunTerminationReason.MODEL_MAX_TOKENS
                || termReason == RunTerminationReason.MAX_STEPS
                || termReason == RunTerminationReason.TOKEN_BUDGET_EXHAUSTED
                || termReason == RunTerminationReason.DURATION_BUDGET_EXHAUSTED
                ? StopReason.MAX_TOKENS
                : StopReason.END_TURN;

        long durationMs = AbortableTaskExecutor.elapsedMillis(startedNanos);
        if (termReason != RunTerminationReason.GUARDRAIL_BLOCKED || cp.stepInTurn() > 0) {
            AgentLoop.emit(emitter, new AgentEvent.TurnFinished(
                    sessionId, turnId, cp.turnIndex(), lastAssistant, totalUsage, Instant.now()));
        }
        AgentLoop.emit(emitter, new AgentEvent.RunFinished(
                sessionId, turnId, stopReason, termReason, totalUsage, durationMs, null, Instant.now()));

        ContinuationCheckpoint terminalCp = cp.toBuilder()
                .phase(ContinuationPhase.TERMINAL)
                .activeStepInProgress(false)
                .activeAssistantEntryId(null)
                .activeApprovalId(null)
                .unknownToolCallId(null)
                .build();
        return DurableExecutionBridge.ExecutionOutcome.completed(terminalCp, termReason, finalText);
    }

    // =========================================================================
    // Phase 9 & 10: Idempotent CANCEL_CLEANUP_PENDING & FAILURE_CLEANUP_PENDING
    // =========================================================================

    private DurableExecutionBridge.ExecutionOutcome executeCleanupPending(
            DurableExecutionBridge.ExecutionRequest req,
            TurnRecord turn,
            ContinuationCheckpoint cp,
            AtomicReference<ContinuationCheckpoint> latestCp,
            RunWindowState windowState,
            long fencingToken,
            ToolExecutionJournal journal,
            ApprovalStore approvalStore,
            long startedNanos,
            boolean isCancel,
            Consumer<AgentEvent> emitter) {
        String turnId = turn.turnId();
        String incarnation = turn.executionIncarnation();
        String sessionId = turn.sessionId();
        DurableOwnership ownership = req.ownership();
        String cleanupLabel = isCancel ? "cancelled" : "failed";

        RunWindowState.Snapshot snap = windowState.snapshotBranchAndProjection();
        List<SessionEntry> branch = snap.branch();
        SessionProjection projection = snap.projection();

        // Step A: Close active pending approval matching (turnId, executionIncarnation) idempotently (RFC-028 §5.3)
        Optional<SessionEntry.PendingApprovalEntry> pendingOpt = projection.activePendingApproval()
                .filter(p -> matchesPendingApprovalForTurn(p, turnId, incarnation));
        if (pendingOpt.isPresent()) {
            SessionEntry.PendingApprovalEntry pending = pendingOpt.get();
            final String cancelApprovalReason = isCancel
                    ? nonBlank(turn.cancelReason(), "Turn cancelled")
                    : nonBlank(cp.pendingErrorMessage(), "Turn failed");
            approvalStore.markCancelledIfNotDecided(
                    sessionId, pending.approvalId(), turnId, req.principal().id(), req.nowSupplier().get());
            SessionEntry cancelledApprovalEntry = windowState.appendFenced(fencingToken, parentId ->
                    new SessionEntry.PendingApprovalEntry(
                            UUID.randomUUID().toString(),
                            parentId,
                            Instant.now(),
                            pending.approvalId(),
                            pending.runId(),
                            pending.turnIndex(),
                            pending.stepIndex(),
                            pending.stepInTurn(),
                            SessionEntry.PendingApprovalEntry.STATUS_CANCELLED,
                            pending.assistantMessageEntryId(),
                            pending.pendingToolCallId(),
                            pending.pendingToolName(),
                            pending.pendingToolArgumentsJson(),
                            cancelApprovalReason,
                            pending.remainingToolCalls(),
                            pending.completedResults(),
                            pending.completedToolDetails(),
                            pending.completedApprovalModifications(),
                            pending.modelId(),
                            pending.providerId(),
                            pending.policyFingerprint(),
                            pending.metadata()
                    ));
            cp = cp.toBuilder().lastCommittedEntryId(cancelledApprovalEntry.id()).build();
            latestCp.set(cp);
            AgentLoop.emit(emitter, new AgentEvent.ApprovalResolved(
                    sessionId, turnId, pending.approvalId(), pending.pendingToolName(),
                    false, "Turn " + cleanupLabel, false, null, Instant.now()));
            snap = windowState.snapshotBranchAndProjection();
            branch = snap.branch();
        }

        // Step B: ALWAYS scan SessionStore active branch for ANY unclosed AssistantMessage(tool_calls)
        // belonging to this (turnId, executionIncarnation) (even if active_assistant_entry_id == null due to W1 crash!)
        SessionEntry.MessageEntry unclosedAsst = findUnclosedAssistantToolCallForTurn(
                branch, turnId, incarnation, cp.activeAssistantEntryId());
        if (unclosedAsst != null && unclosedAsst.message() instanceof Message.AssistantMessage am) {
            String discoveredAsstId = unclosedAsst.id();

            // Flush pending RECONCILED state patches atomically under lease BEFORE closing ToolMessage!
            List<SessionEntry.StatePatchEntry> flushed = journal.flushPendingReconciledStatePatches(
                    sessionId, ownership, turnId, discoveredAsstId, req.nowSupplier().get());
            for (SessionEntry.StatePatchEntry patch : flushed) {
                windowState.recordExternallyCommittedEntry(patch);
                cp = cp.toBuilder().lastCommittedEntryId(patch.id()).build();
                latestCp.set(cp);
                AgentLoop.emit(emitter, new AgentEvent.StateDelta(
                        sessionId, turnId, patch.namespace(), patch.patch(), Instant.now()));
            }

            List<JournalEntry> journalEntries = journal.listByAssistantEntry(turnId, discoveredAsstId);
            Map<String, JournalEntry> byCallId = new LinkedHashMap<>();
            for (JournalEntry je : journalEntries) {
                byCallId.put(je.invocationId().toolCallId(), je);
            }

            List<ContentBlock.ToolCallBlock> allCalls = am.toolCalls();
            List<ContentBlock.ToolResultBlock> orderedResults = new ArrayList<>(allCalls.size());
            Map<String, Map<String, Object>> detailsByCallId = new LinkedHashMap<>();
            Map<String, String> approvalModsByCallId = new LinkedHashMap<>();

            for (ContentBlock.ToolCallBlock call : allCalls) {
                JournalEntry entry = byCallId.get(call.id());
                if (entry == null) {
                    orderedResults.add(ContentBlock.ToolResultBlock.text(
                            call.id(), call.name(),
                            "Turn " + cleanupLabel + " before execution", true));
                    continue;
                }
                JournalEntryStatus st = entry.status();
                if (st == JournalEntryStatus.COMPLETED
                        || st == JournalEntryStatus.FAILED
                        || st == JournalEntryStatus.RECONCILED
                        || st == JournalEntryStatus.SKIPPED) {
                    JournalResultPayload payload = entry.resultPayload() != null
                            ? entry.resultPayload()
                            : (st == JournalEntryStatus.FAILED
                                    ? JournalResultPayload.errorText("Tool failed")
                                    : JournalResultPayload.okText(""));
                    orderedResults.add(new ContentBlock.ToolResultBlock(
                            call.id(), call.name(), payload.content(), payload.isError()));
                    if (!payload.details().isEmpty()) {
                        detailsByCallId.put(call.id(), payload.details());
                    }
                    if (payload.approvalModification() != null) {
                        approvalModsByCallId.put(call.id(), payload.approvalModification());
                    }
                } else if (st == JournalEntryStatus.DISPATCHED || st == JournalEntryStatus.UNKNOWN) {
                    if (st == JournalEntryStatus.DISPATCHED) {
                        journal.markUnknown(sessionId, ownership, entry.invocationId(), req.nowSupplier().get());
                    }
                    Map<String, Object> det = new LinkedHashMap<>();
                    det.put("openhusky.uncertainEffect", Boolean.TRUE);
                    det.put("durableIdempotencyKey", entry.durableIdempotencyKey());
                    detailsByCallId.put(call.id(), Collections.unmodifiableMap(det));
                    orderedResults.add(ContentBlock.ToolResultBlock.text(
                            call.id(), call.name(),
                            "Tool invocation was already dispatched before turn was " + cleanupLabel
                                    + "; external side effect is uncertain (idempotencyKey="
                                    + entry.durableIdempotencyKey() + ").",
                            true));
                } else if (st == JournalEntryStatus.RETRY_APPROVED) {
                    // RFC-028 §5.3: NEVER execute RETRY_APPROVED during cleanup; transition to UNKNOWN!
                    journal.markUnknown(sessionId, ownership, entry.invocationId(), req.nowSupplier().get());
                    Map<String, Object> det = new LinkedHashMap<>();
                    det.put("openhusky.uncertainEffect", Boolean.TRUE);
                    det.put("durableIdempotencyKey", entry.durableIdempotencyKey());
                    det.put("retrySuperseded", Boolean.TRUE);
                    detailsByCallId.put(call.id(), Collections.unmodifiableMap(det));
                    orderedResults.add(ContentBlock.ToolResultBlock.text(
                            call.id(), call.name(),
                            "Operator-authorized retry was superseded because turn was " + cleanupLabel
                                    + "; external side effect remains uncertain (idempotencyKey="
                                    + entry.durableIdempotencyKey() + ").",
                            true));
                }
            }

            Map<String, Object> cleanupMeta = new LinkedHashMap<>(
                    ApprovalCheckpointRecovery.buildToolMessageMetadata(detailsByCallId, approvalModsByCallId));
            cleanupMeta.put(META_TURN_ID, turnId);
            cleanupMeta.put(META_EXECUTION_INCARNATION, incarnation);
            cleanupMeta.put(META_KIND, KIND_CLEANUP_TOOL_BATCH);
            SessionEntry cleanupToolEntry = appendFencedMessage(windowState, fencingToken,
                    new Message.ToolMessage(List.copyOf(orderedResults), cleanupMeta));
            cp = cp.toBuilder().lastCommittedEntryId(cleanupToolEntry.id()).build();
            latestCp.set(cp);
        }

        // Step C: Close turn-targeted control commands (preserving session-scoped discardOnAbort=false injects)
        runtime.controlPlane().cancelTargetedForTurn(sessionId, turnId, turn.executionIncarnation());

        TokenUsage totalUsage = new TokenUsage((int) Math.min(Integer.MAX_VALUE, cp.inputTokens()),
                (int) Math.min(Integer.MAX_VALUE, cp.outputTokens()), 0, 0);
        long durationMs = AbortableTaskExecutor.elapsedMillis(startedNanos);

        ContinuationCheckpoint terminalCp = cp.toBuilder()
                .phase(ContinuationPhase.TERMINAL)
                .activeStepInProgress(false)
                .activeAssistantEntryId(null)
                .activeApprovalId(null)
                .unknownToolCallId(null)
                .build();

        if (isCancel) {
            AgentLoop.emit(emitter, new AgentEvent.RunFinished(
                    sessionId, turnId, StopReason.ABORTED, RunTerminationReason.ABORTED,
                    totalUsage, durationMs, null, Instant.now()));
            return DurableExecutionBridge.ExecutionOutcome.cancelled(
                    terminalCp, nonBlank(turn.cancelReason(), "Cancelled"));
        }

        String errorCode = nonBlank(cp.pendingErrorCode(), "DURABLE_TURN_FAILED");
        String sanitizedPending = DurableErrorSanitizer.sanitizeMessage(cp.pendingErrorMessage());
        String errorMessage = nonBlank(sanitizedPending, "Durable turn failed");
        AgentLoop.emit(emitter, new AgentEvent.RunError(sessionId, turnId, errorMessage, null, Instant.now()));
        AgentLoop.emit(emitter, new AgentEvent.RunFinished(
                sessionId, turnId, StopReason.ERROR, RunTerminationReason.ERROR,
                totalUsage, durationMs, null, Instant.now()));
        return DurableExecutionBridge.ExecutionOutcome.failedPermanent(terminalCp, errorCode, errorMessage);
    }

    // =========================================================================
    // Helper Methods
    // =========================================================================

    private Optional<String> verifyOrCreateSessionAndBranchIntegrity(String sessionId,
                                                                     Principal principal,
                                                                     String lastCommittedEntryId,
                                                                     TurnStore turnStore) {
        SessionStore store = runtime.sessionStore();
        if (lastCommittedEntryId == null) {
            Optional<SessionHeader> existing = store.getHeader(sessionId);
            if (existing.isPresent()) {
                if (!runtime.sessionAccessPolicy().permits(existing.get(), principal)) {
                    throw new SessionAccessDeniedException(sessionId, runtime.sessionAccessPolicy());
                }
                return Optional.empty();
            }
            Principal owner = turnStore.getSessionOwner(sessionId).orElse(principal);
            SessionHeader header = SessionHeader.builder(sessionId)
                    .tenantId(owner.tenantId())
                    .principalId(owner.id())
                    .build();
            try {
                store.create(header);
            } catch (SessionException raced) {
                Optional<SessionHeader> reloaded = store.getHeader(sessionId);
                if (reloaded.isEmpty()) {
                    throw raced;
                }
                if (!runtime.sessionAccessPolicy().permits(reloaded.get(), principal)) {
                    throw new SessionAccessDeniedException(sessionId, runtime.sessionAccessPolicy());
                }
            }
            return Optional.empty();
        }

        Optional<ActiveSessionWindow> winOpt = store.loadActiveWindow(sessionId);
        if (winOpt.isEmpty()) {
            return Optional.of("Session '" + sessionId + "' was deleted while durable turn had committed entry '"
                    + lastCommittedEntryId + "'");
        }
        ActiveSessionWindow window = winOpt.get();
        if (!runtime.sessionAccessPolicy().permits(window.header(), principal)) {
            throw new SessionAccessDeniedException(sessionId, runtime.sessionAccessPolicy());
        }
        for (SessionEntry entry : window.entries()) {
            if (lastCommittedEntryId.equals(entry.id())) {
                return Optional.empty();
            }
        }
        // Fallback for compacted sessions: verify ancestry via full getBranch(sessionId, activeLeafId)
        String activeLeafId = window.activeLeafId();
        if (activeLeafId != null) {
            List<SessionEntry> fullBranch = store.getBranch(sessionId, activeLeafId);
            for (SessionEntry entry : fullBranch) {
                if (lastCommittedEntryId.equals(entry.id())) {
                    return Optional.empty();
                }
            }
        }
        return Optional.of("Session branch diverged: lastCommittedEntryId '" + lastCommittedEntryId
                + "' is not an ancestor of active leaf '" + activeLeafId + "'");
    }

    private EffectiveRunConfig buildEffectiveRunConfig(String sessionId,
                                                       Principal principal,
                                                       TurnRecord turn,
                                                       ContinuationCheckpoint cp,
                                                       RunOptions runOptions,
                                                       RunWindowState windowState) {
        RunOptions opts = runOptions != null ? runOptions : RunOptions.empty();
        AgentSession.ModelBinding base = new AgentSession.ModelBinding(
                runtime.modelSpec(), runtime.llmClient(), runtime.reasoningEffort());

        SessionProjection proj = windowState.projection();
        if (runtime.modelBindingResolver() != null) {
            SessionEntry.ModelChangeEntry activeModel = proj.activeModel();
            if (activeModel != null) {
                ReasoningEffort effort = parseReasoningEffort(activeModel.reasoningEffort());
                Optional<AgentSession.ModelBinding> rehydrated = runtime.modelBindingResolver().resolve(
                        activeModel.providerId(), activeModel.modelId(), effort, principal);
                if (rehydrated != null && rehydrated.isPresent()) {
                    base = rehydrated.get();
                }
            } else if (opts.model() == null && (turn.modelId() != null || cp.effectiveModelId() != null)) {
                String mId = cp.effectiveModelId() != null ? cp.effectiveModelId() : turn.modelId();
                String pId = cp.effectiveProviderId() != null ? cp.effectiveProviderId() : turn.providerId();
                Optional<AgentSession.ModelBinding> rehydrated = runtime.modelBindingResolver().resolve(
                        pId, mId, runtime.reasoningEffort(), principal);
                if (rehydrated != null && rehydrated.isPresent()) {
                    base = rehydrated.get();
                }
            }
        }

        final AgentSession.ModelBinding sessionBinding = base;
        ModelSpec resolvedModel = opts.model() != null ? opts.model() : sessionBinding.model();
        LlmClient resolvedClient = opts.llmClient() != null ? opts.llmClient() : sessionBinding.client();
        ReasoningEffort resolvedEffort = opts.reasoningEffort() != null ? opts.reasoningEffort() : sessionBinding.reasoningEffort();
        if ((resolvedModel == null || resolvedClient == null) && !runtime.profiles().isEmpty()) {
            String profId = cp.activeProfileId() != null
                    ? cp.activeProfileId()
                    : ProfileResolver.resolveActiveProfileId(runtime, proj.activeProfile());
            AgentProfile profile = ProfileResolver.resolveActiveProfile(runtime, profId);
            if (profile != null) {
                if (resolvedModel == null) {
                    resolvedModel = profile.modelSpec();
                }
                if (resolvedClient == null) {
                    resolvedClient = profile.llmClient();
                }
                if (resolvedClient == null && resolvedModel != null && runtime.modelBindingResolver() != null) {
                    resolvedClient = runtime.modelBindingResolver()
                            .resolve(resolvedModel.provider(), resolvedModel.id(), resolvedEffort, principal)
                            .map(AgentSession.ModelBinding::client)
                            .orElse(null);
                }
            }
        }
        if (resolvedModel == null || resolvedClient == null) {
            throw new IllegalStateException(
                    "Both LlmClient and ModelSpec must be configured on AgentRuntime or resolved via RunOptionsResolver for durable turn '"
                            + turn.turnId() + "'");
        }
        AgentSession.ModelBinding effectiveBinding = new AgentSession.ModelBinding(
                resolvedModel, resolvedClient, resolvedEffort);
        AgentSession.PolicyState policyState = opts.permissionPolicy() != null
                ? new AgentSession.PolicyState(1L, opts.permissionPolicy(), true)
                : new AgentSession.PolicyState(0L, runtime.permissionPolicy(), false);

        return EffectiveRunConfig.resolve(
                runtime,
                opts,
                () -> effectiveBinding,
                () -> policyState,
                () -> sessionBinding,
                () -> new AgentSession.PolicyState(0L, runtime.permissionPolicy(), false)
        );
    }

    private Consumer<AgentEvent> createEmitter(String sessionId,
                                               Principal principal,
                                               EffectiveRunConfig runConfig,
                                               Consumer<AgentEvent> perTurnListener) {
        ModelSpec model = (runConfig != null && runConfig.modelBindingSupplier().get() != null)
                ? runConfig.modelBindingSupplier().get().model()
                : runtime.modelSpec();
        EventContext eventContext = new EventContext(sessionId, principal, model);
        return event -> {
            if (perTurnListener != null) {
                AgentLoop.emit(perTurnListener, event);
            }
            if (runtime.hasEventListeners()) {
                runtime.notifyEventListeners(eventContext, event);
            }
        };
    }

    private ContinuationCheckpoint persistCheckpoint(DurableExecutionBridge.ExecutionRequest req,
                                                     ContinuationCheckpoint next,
                                                     AtomicReference<ContinuationCheckpoint> latestCp) {
        TurnRecord updated = req.turnStore().updateCheckpoint(
                req.turn().turnId(), req.ownership(), next, req.nowSupplier().get());
        ContinuationCheckpoint saved = updated.checkpoint();
        latestCp.set(saved);
        if (req.onCheckpointUpdated() != null) {
            req.onCheckpointUpdated().accept(updated);
        }
        return saved;
    }

    private DurableExecutionBridge.ExecutionOutcome checkNonCancelAbortOrYield(
            DurableExecutionBridge.ExecutionRequest req,
            ContinuationCheckpoint cp) {
        AbortCause cause = req.abortCauseSupplier().get();
        if (cause == AbortCause.LEASE_LOST) {
            return DurableExecutionBridge.ExecutionOutcome.leaseLost("Session lease lost");
        }
        if (cause == AbortCause.FORCED_SHUTDOWN) {
            return DurableExecutionBridge.ExecutionOutcome.forcedShutdown("Runtime forced shutdown");
        }
        if ((cause == AbortCause.COOPERATIVE_YIELD || req.yieldRequested().getAsBoolean())
                && cp.phase() != ContinuationPhase.CANCEL_CLEANUP_PENDING
                && cp.phase() != ContinuationPhase.FAILURE_CLEANUP_PENDING
                && cp.phase() != ContinuationPhase.FINALIZATION_PENDING) {
            return DurableExecutionBridge.ExecutionOutcome.yielded(cp);
        }
        return null;
    }

    private boolean isCancelRequested(DurableExecutionBridge.ExecutionRequest req, TurnRecord initialTurn) {
        if (req.abortCauseSupplier().get() == AbortCause.USER_CANCEL) {
            return true;
        }
        if (initialTurn.cancelRequested()) {
            return true;
        }
        if (runtime.controlPlane().pollAbort(initialTurn.sessionId(), initialTurn.turnId(), initialTurn.executionIncarnation()).isPresent()) {
            return true;
        }
        return req.turnStore().getTurn(initialTurn.turnId())
                .map(TurnRecord::cancelRequested)
                .orElse(false);
    }

    private PhaseStepResult enforceStepQuota(DurableExecutionBridge.ExecutionRequest req,
                                             TurnRecord turn,
                                             ContinuationCheckpoint cp,
                                             AtomicReference<ContinuationCheckpoint> latestCp,
                                             RunWindowState windowState,
                                             EffectiveRunConfig runConfig,
                                             AgentSession.ModelBinding binding,
                                             QuotaPolicy.QuotaLease quotaLease,
                                             AbortSignal signal,
                                             Consumer<AgentEvent> emitter) {
        QuotaPolicy policy = runtime.quotaPolicy();
        ModelSpec model = binding != null ? binding.model() : null;
        TokenEstimator estimator = runConfig.contextStrategy() instanceof ContextPipeline cpl
                ? cpl.tokenEstimator()
                : HeuristicTokenEstimator.DEFAULT;
        int estInputTokens = Math.max(0, estimator.estimateMessages(windowState.projection().messages()));
        int maxOutputTokens = runConfig.maxOutputTokens() != null
                ? runConfig.maxOutputTokens()
                : (model != null ? model.maxOutputTokens() : 0);
        TokenUsage currentUsage = new TokenUsage(
                (int) Math.min(Integer.MAX_VALUE, cp.inputTokens()),
                (int) Math.min(Integer.MAX_VALUE, cp.outputTokens()), 0, 0);

        for (int attempt = 0; ; attempt++) {
            QuotaPolicy.StepQuotaRequest stepReq = new QuotaPolicy.StepQuotaRequest(
                    cp.turnIndex(), cp.totalSteps() + 1, model, estInputTokens, maxOutputTokens,
                    currentUsage, cp.totalCostUsd());
            QuotaPolicy.StepQuotaDecision dec = policy.checkBeforeStep(quotaLease, stepReq);
            if (dec == null) {
                throw new IllegalStateException("QuotaPolicy.checkBeforeStep returned null");
            }
            if (dec instanceof QuotaPolicy.StepQuotaDecision.Allow) {
                return null;
            }
            if (dec instanceof QuotaPolicy.StepQuotaDecision.Deny deny) {
                AgentLoop.emit(emitter, new AgentEvent.QuotaExceeded(
                        turn.sessionId(), turn.turnId(), deny.quotaType(), deny.reason(), deny.retryAfter(), Instant.now()));
                if (deny.retryAfter() != null) {
                    return PhaseStepResult.outcome(DurableExecutionBridge.ExecutionOutcome.failedTransient(
                            cp, "QUOTA_EXCEEDED", deny.reason(), deny.retryAfter()));
                }
                ContinuationCheckpoint failCp = cp.toBuilder()
                        .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                        .pendingErrorCode("QUOTA_EXCEEDED")
                        .pendingErrorMessage(deny.reason())
                        .build();
                return PhaseStepResult.next(persistCheckpoint(req, failCp, latestCp));
            }
            if (dec instanceof QuotaPolicy.StepQuotaDecision.Throttle throttle) {
                if (attempt >= MAX_THROTTLE_ITERATIONS) {
                    AgentLoop.emit(emitter, new AgentEvent.QuotaExceeded(
                            turn.sessionId(), turn.turnId(), "THROTTLE_EXHAUSTED",
                            "Step quota throttle limit exceeded", throttle.delay(), Instant.now()));
                    return PhaseStepResult.outcome(DurableExecutionBridge.ExecutionOutcome.failedTransient(
                            cp, "QUOTA_EXCEEDED", "Step quota throttle limit exceeded", throttle.delay()));
                }
                Duration delay = throttle.delay();
                if (cp.deadlineAt() != null) {
                    Duration rem = Duration.between(effectiveInstant(req), cp.deadlineAt());
                    if (rem.isZero() || rem.isNegative()) {
                        ContinuationCheckpoint next = cp.toBuilder()
                                .phase(ContinuationPhase.FINALIZATION_PENDING)
                                .pendingTerminationReason(RunTerminationReason.DURATION_BUDGET_EXHAUSTED)
                                .build();
                        return PhaseStepResult.next(persistCheckpoint(req, next, latestCp));
                    }
                    if (delay.compareTo(rem) > 0) {
                        delay = rem;
                    }
                }
                awaitAbortableDelay(delay, signal);
                DurableExecutionBridge.ExecutionOutcome early = checkNonCancelAbortOrYield(req, cp);
                if (early != null) {
                    return PhaseStepResult.outcome(early);
                }
                continue;
            }
            throw new IllegalStateException("Unhandled StepQuotaDecision: " + dec);
        }
    }

    private MidTurnInputResult tryConsumeLateSteerOrInject(DurableExecutionBridge.ExecutionRequest req,
                                                           TurnRecord turn,
                                                           ContinuationCheckpoint cp,
                                                           AtomicReference<ContinuationCheckpoint> latestCp,
                                                           RunWindowState windowState,
                                                           EffectiveRunConfig runConfig,
                                                           long fencingToken,
                                                           AbortSignal signal,
                                                           Consumer<AgentEvent> emitter) {
        var steering = tryConsumeSteer(req, turn, cp, latestCp, windowState, runConfig, fencingToken, signal, emitter);
        if (steering != MidTurnInputResult.NONE) return steering;
        if (cp.stepInTurn() < runConfig.maxStepsPerTurn()
                && (runConfig.maxTotalTokensPerRun() <= 0 || cp.totalTokens() < runConfig.maxTotalTokensPerRun())
                && (cp.deadlineAt() == null || effectiveInstant(req).isBefore(cp.deadlineAt()))) {
            return tryConsumeTwoPhaseInject(req, turn, cp, latestCp, windowState, runConfig, fencingToken, signal, emitter);
        }
        return MidTurnInputResult.NONE;
    }

    private MidTurnInputResult tryConsumeSteer(DurableExecutionBridge.ExecutionRequest req,
                                              TurnRecord turn,
                                              ContinuationCheckpoint cp,
                                              AtomicReference<ContinuationCheckpoint> latestCp,
                                              RunWindowState windowState,
                                              EffectiveRunConfig runConfig,
                                              long fencingToken,
                                              AbortSignal signal,
                                              Consumer<AgentEvent> emitter) {
        String sessionId = turn.sessionId();
        String turnId = turn.turnId();
        String incarnation = turn.executionIncarnation();
        DurableOwnership ownership = req.ownership();

        List<RunControlPlane.Command.Steer> steers = runtime.controlPlane().claimSteerInFlight(
                sessionId, turnId, incarnation, ownership.executionGeneration());
        if (steers != null && !steers.isEmpty()) {
            List<String> cmdIds = new ArrayList<>(steers.size());
            List<String> texts = new ArrayList<>(steers.size());
            for (RunControlPlane.Command.Steer s : steers) {
                if (s.commandId() != null) {
                    cmdIds.add(s.commandId());
                }
                if (s.text() != null && !s.text().isBlank()) {
                    texts.add(s.text());
                }
            }
            if (!texts.isEmpty()) {
                String merged = String.join("\n", texts);
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("steering", Boolean.TRUE);
                meta.put(META_TURN_ID, turnId);
                meta.put(META_EXECUTION_INCARNATION, incarnation);
                meta.put(META_KIND, KIND_STEER);
                meta.put(META_CONSUMED_COMMAND_IDS, List.copyOf(cmdIds));
                Message.UserMessage rawSteer = Message.UserMessage.of(merged, meta);
                MidTurnInputResult res = evaluateAndPersistMidTurnInput(
                        req, turn, cp, latestCp, windowState, runConfig, fencingToken,
                        InputGuardrail.Source.STEERING, rawSteer, cmdIds, signal, emitter);
                if (res.appendedEntry() != null) {
                    String appliedText = (res.appendedEntry() instanceof SessionEntry.MessageEntry me
                            && me.message() instanceof Message.UserMessage um)
                            ? um.plainText() : merged;
                    AgentLoop.emit(emitter, new AgentEvent.SteeringApplied(
                            sessionId, turnId, appliedText, 0, Instant.now()));
                }
                return res;
            }
            if (!cmdIds.isEmpty()) {
                runtime.controlPlane().commitInFlightCommands(sessionId, cmdIds, ownership.executionGeneration());
            }
        }

        return MidTurnInputResult.NONE;
    }

    private MidTurnInputResult tryConsumeTwoPhaseInject(DurableExecutionBridge.ExecutionRequest req,
                                                        TurnRecord turn,
                                                        ContinuationCheckpoint cp,
                                                        AtomicReference<ContinuationCheckpoint> latestCp,
                                                        RunWindowState windowState,
                                                        EffectiveRunConfig runConfig,
                                                        long fencingToken,
                                                        AbortSignal signal,
                                                        Consumer<AgentEvent> emitter) {
        String sessionId = turn.sessionId();
        String turnId = turn.turnId();
        String incarnation = turn.executionIncarnation();
        DurableOwnership ownership = req.ownership();

        List<RunControlPlane.Command.Inject> injects = runtime.controlPlane().claimInjectInFlight(
                sessionId, turnId, incarnation, ownership.executionGeneration());
        if (injects == null || injects.isEmpty()) {
            return MidTurnInputResult.NONE;
        }
        List<String> cmdIds = new ArrayList<>(injects.size());
        for (RunControlPlane.Command.Inject inj : injects) {
            if (inj != null && inj.commandId() != null) {
                cmdIds.add(inj.commandId());
            }
        }
        ControlPlaneBridge.InjectedBatch batch = ControlPlaneBridge.mergeInjects(injects);
        if (batch == null) {
            if (!cmdIds.isEmpty()) {
                runtime.controlPlane().commitInFlightCommands(sessionId, cmdIds, ownership.executionGeneration());
            }
            return MidTurnInputResult.NONE;
        }
        Map<String, Object> meta = new LinkedHashMap<>(batch.metadata());
        meta.put(META_TURN_ID, turnId);
        meta.put(META_EXECUTION_INCARNATION, incarnation);
        meta.put(META_KIND, KIND_INJECT);
        if (!cmdIds.isEmpty()) {
            meta.put(META_CONSUMED_COMMAND_IDS, List.copyOf(cmdIds));
        }
        Message.UserMessage rawInject = Message.UserMessage.of(batch.mergedText(), meta);
        MidTurnInputResult res = evaluateAndPersistMidTurnInput(
                req, turn, cp, latestCp, windowState, runConfig, fencingToken,
                InputGuardrail.Source.CONTEXT_INJECT, rawInject, cmdIds, signal, emitter);
        if (res.appendedEntry() != null) {
            String appliedText = (res.appendedEntry() instanceof SessionEntry.MessageEntry me
                    && me.message() instanceof Message.UserMessage um)
                    ? um.plainText() : batch.mergedText();
            AgentLoop.emit(emitter, new AgentEvent.ContextInjected(
                    sessionId, turnId, batch.primarySource(),
                    ControlPlaneBridge.textPreview(appliedText), batch.count(), Instant.now()));
        }
        return res;
    }

    /**
     * Evaluates configured {@link InputGuardrail}s on durable {@code STEER} and {@code INJECT}
     * messages before appending to {@code SessionStore} and committing the two-phase control-plane
     * commands (P1-11).
     */
    private MidTurnInputResult evaluateAndPersistMidTurnInput(DurableExecutionBridge.ExecutionRequest req,
                                                              TurnRecord turn,
                                                              ContinuationCheckpoint cp,
                                                              AtomicReference<ContinuationCheckpoint> latestCp,
                                                              RunWindowState windowState,
                                                              EffectiveRunConfig runConfig,
                                                              long fencingToken,
                                                              InputGuardrail.Source source,
                                                              Message.UserMessage rawMessage,
                                                              List<String> claimedCmdIds,
                                                              AbortSignal signal,
                                                              Consumer<AgentEvent> emitter) {
        String sessionId = turn.sessionId();
        String turnId = turn.turnId();
        DurableOwnership ownership = req.ownership();

        Message.UserMessage effectiveMsg = rawMessage;
        List<InputGuardrail> guardrails = runConfig != null ? runConfig.inputGuardrails() : List.of();
        if (!guardrails.isEmpty()) {
            Map<String, Map<String, Object>> sessionState = windowState.projection().state();
            Map<String, Object> attrs = ToolInvocationRunner.buildResolutionAttributes(Map.of(), runConfig.toolAttributes());
            for (InputGuardrail guardrail : guardrails) {
                InputGuardrail.Context gCtx = new InputGuardrail.Context(
                        sessionId, turnId, cp.turnIndex(), req.principal(), source,
                        effectiveMsg, sessionState, attrs, signal);
                InputGuardrail.Result result = guardrail.evaluate(gCtx);
                if (result == null) {
                    throw new IllegalStateException("InputGuardrail '" + guardrail.name() + "' returned null");
                }
                if (result instanceof InputGuardrail.Result.Allow) {
                    continue;
                }
                if (result instanceof InputGuardrail.Result.Modify mod) {
                    Message.UserMessage sanitized = mod.sanitizedMessage();
                    // Preserve durable provenance metadata across guardrail modification
                    Map<String, Object> mergedMeta = new LinkedHashMap<>(sanitized.metadata());
                    for (Map.Entry<String, Object> e : rawMessage.metadata().entrySet()) {
                        if (e.getKey() != null && e.getKey().startsWith(DurableJsonCodec.RESERVED_METADATA_PREFIX)) {
                            mergedMeta.put(e.getKey(), e.getValue());
                        }
                    }
                    if (Boolean.TRUE.equals(rawMessage.metadata().get("steering"))) {
                        mergedMeta.putIfAbsent("steering", Boolean.TRUE);
                    }
                    effectiveMsg = new Message.UserMessage(sanitized.content(), mergedMeta);
                    AgentLoop.emit(emitter, new AgentEvent.GuardrailTriggered(
                            sessionId, turnId, GuardrailDirection.INPUT, guardrail.name(),
                            mod.code(), mod.reason(), GuardrailAction.MODIFY, false, Instant.now()));
                } else if (result instanceof InputGuardrail.Result.Block block) {
                    AgentLoop.emit(emitter, new AgentEvent.GuardrailTriggered(
                            sessionId, turnId, GuardrailDirection.INPUT, guardrail.name(),
                            block.code(), block.reason(), GuardrailAction.BLOCK, false, Instant.now()));
                    var blocked = checkpointInputBlock(req, cp, latestCp, block, claimedCmdIds, emitter);
                    return new MidTurnInputResult(null, blocked);
                } else {
                    throw new IllegalStateException("Unhandled InputGuardrail.Result: " + result);
                }
            }
        }

        SessionEntry appended = appendFencedMessage(windowState, fencingToken, effectiveMsg);
        if (claimedCmdIds != null && !claimedCmdIds.isEmpty()) {
            runtime.controlPlane().commitInFlightCommands(sessionId, claimedCmdIds, ownership.executionGeneration());
        }
        return MidTurnInputResult.appended(appended);
    }

    private boolean shouldEndTurnAfterBatch(String sessionId,
                                            List<ContentBlock.ToolCallBlock> allCalls,
                                            Message.ToolMessage toolMessage,
                                            ContinuationCheckpoint cp,
                                            EffectiveRunConfig runConfig,
                                            SessionProjection projection,
                                            String source,
                                            Principal principal) {
        if (allCalls == null || allCalls.isEmpty() || toolMessage == null
                || toolMessage.toolResults().size() != allCalls.size()) {
            return false;
        }
        for (ContentBlock.ToolResultBlock res : toolMessage.toolResults()) {
            if (res == null || res.isError()) {
                return false;
            }
        }
        AgentProfile activeProfile = ProfileResolver.resolveActiveProfile(runtime, cp.activeProfileId());
        AgentSession.ModelBinding binding = activeProfile != null
                ? ProfileResolver.resolveModelBinding(
                        runtime, activeProfile, runConfig, principal,
                        runConfig.sessionModelBindingSupplier().get())
                : runConfig.modelBindingSupplier().get();
        Map<String, Object> attrs = ToolInvocationRunner.buildResolutionAttributes(
                Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, source), runConfig.toolAttributes());
        ResolvedToolCatalog catalog = ResolvedToolCatalog.resolve(
                runtime, activeProfile, runConfig,
                new ToolResolutionContext(sessionId, principal,
                        binding != null ? binding.model() : null, projection.state(), attrs));
        for (ContentBlock.ToolCallBlock call : allCalls) {
            AgentTool tool = catalog.get(call.name());
            if (tool == null || !tool.endsTurnOnSuccess()) {
                return false;
            }
        }
        return true;
    }

    private QuotaPolicy.QuotaLease acquireQuotaLease(QuotaPolicy quotaPolicy,
                                                     String sessionId,
                                                     String turnId,
                                                     Principal principal,
                                                     String source,
                                                     EffectiveRunConfig runConfig) {
        AgentSession.ModelBinding binding = runConfig.modelBindingSupplier().get();
        ModelSpec model = binding != null ? binding.model() : null;
        Map<String, Object> safeAttrs = ToolInvocationRunner.buildResolutionAttributes(Map.of(), runConfig.toolAttributes());
        QuotaPolicy.RunQuotaRequest request = new QuotaPolicy.RunQuotaRequest(
                sessionId, turnId, principal, model, false, null, null, source, safeAttrs);
        QuotaPolicy.QuotaLease lease = quotaPolicy.acquireRun(request);
        if (lease == null) {
            throw new IllegalStateException("QuotaPolicy.acquireRun returned null");
        }
        return lease;
    }

    private void releaseQuotaLeaseQuietly(QuotaPolicy quotaPolicy,
                                          QuotaPolicy.QuotaLease quotaLease,
                                          String turnId,
                                          RunTerminationReason reason,
                                          ContinuationCheckpoint cp,
                                          long durationMs) {
        if (quotaPolicy == null || quotaLease == null) {
            return;
        }
        TokenUsage usage = cp != null
                ? new TokenUsage((int) Math.min(Integer.MAX_VALUE, cp.inputTokens()),
                        (int) Math.min(Integer.MAX_VALUE, cp.outputTokens()), 0, 0)
                : TokenUsage.ZERO;
        QuotaPolicy.RunUsageSummary summary = new QuotaPolicy.RunUsageSummary(
                reason, usage, cp != null ? cp.totalCostUsd() : 0.0d,
                cp != null ? cp.turnIndex() : 1, cp != null ? cp.totalSteps() : 0, durationMs);
        try {
            quotaPolicy.releaseRun(quotaLease, summary);
        } catch (Throwable t) {
            LOG.warn("QuotaPolicy.releaseRun threw for durable turn '{}': {}", turnId, t.getMessage(), t);
        }
    }

    private static SessionEntry appendFencedMessage(RunWindowState windowState, long fencingToken, Message msg) {
        return windowState.appendFenced(fencingToken, parentId ->
                new SessionEntry.MessageEntry(UUID.randomUUID().toString(), parentId, Instant.now(), msg));
    }

    private static List<SessionEntry> entriesAfter(List<SessionEntry> branch, String anchorEntryId) {
        if (branch == null || branch.isEmpty()) {
            return List.of();
        }
        if (anchorEntryId == null) {
            return branch;
        }
        for (int i = 0; i < branch.size(); i++) {
            if (anchorEntryId.equals(branch.get(i).id())) {
                return i + 1 < branch.size() ? branch.subList(i + 1, branch.size()) : List.of();
            }
        }
        // Anchor was compacted away; all entries in the active window are strictly after it
        return branch;
    }

    private static boolean matchesTurnIncarnation(Map<String, Object> meta,
                                                  String turnId,
                                                  String incarnation) {
        if (meta == null || !turnId.equals(meta.get(META_TURN_ID))) {
            return false;
        }
        if (incarnation == null) {
            return true;
        }
        return incarnation.equals(meta.get(META_EXECUTION_INCARNATION));
    }

    private static boolean matchesPendingApprovalForTurn(SessionEntry.PendingApprovalEntry pending,
                                                         String turnId,
                                                         String incarnation) {
        if (pending == null || !turnId.equals(pending.runId())) {
            return false;
        }
        if (incarnation == null) {
            return true;
        }
        Object metaInc = pending.metadata() != null ? pending.metadata().get(META_EXECUTION_INCARNATION) : null;
        return incarnation.equals(metaInc);
    }

    private static SessionEntry.PendingApprovalEntry findPendingApprovalById(List<SessionEntry> branch,
                                                                             String approvalId,
                                                                             String turnId,
                                                                             String incarnation) {
        if (branch == null || approvalId == null) {
            return null;
        }
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.PendingApprovalEntry pae
                    && approvalId.equals(pae.approvalId())
                    && matchesPendingApprovalForTurn(pae, turnId, incarnation)) {
                return pae;
            }
        }
        return null;
    }

    private static SessionEntry.MessageEntry findTaggedMessage(List<SessionEntry> entries,
                                                               String turnId,
                                                               String incarnation,
                                                               String expectedKind) {
        for (SessionEntry entry : entries) {
            if (entry instanceof SessionEntry.MessageEntry me) {
                Map<String, Object> meta = messageMetadata(me.message());
                if (matchesTurnIncarnation(meta, turnId, incarnation) && expectedKind.equals(meta.get(META_KIND))) {
                    return me;
                }
            }
        }
        return null;
    }

    private static SessionEntry.MessageEntry findLatestTaggedMessage(List<SessionEntry> entries,
                                                                     String turnId,
                                                                     String incarnation,
                                                                     String expectedKind) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            SessionEntry entry = entries.get(i);
            if (entry instanceof SessionEntry.MessageEntry me) {
                Map<String, Object> meta = messageMetadata(me.message());
                if (matchesTurnIncarnation(meta, turnId, incarnation) && expectedKind.equals(meta.get(META_KIND))) {
                    return me;
                }
            }
        }
        return null;
    }

    private static SessionEntry.MessageEntry findLatestTaggedSteerOrInject(List<SessionEntry> entries,
                                                                           String turnId,
                                                                           String incarnation) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            SessionEntry entry = entries.get(i);
            if (entry instanceof SessionEntry.MessageEntry me) {
                Map<String, Object> meta = messageMetadata(me.message());
                if (matchesTurnIncarnation(meta, turnId, incarnation)) {
                    Object kind = meta.get(META_KIND);
                    if (KIND_STEER.equals(kind) || KIND_INJECT.equals(kind)) {
                        return me;
                    }
                }
            }
        }
        return null;
    }

    private static Set<String> extractConsumedCommandIds(SessionEntry.MessageEntry me) {
        if (me == null) {
            return Set.of();
        }
        Object raw = messageMetadata(me.message()).get(META_CONSUMED_COMMAND_IDS);
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (Object item : col) {
            if (item != null) {
                ids.add(String.valueOf(item));
            }
        }
        return ids;
    }

    private static SessionEntry.MessageEntry findAssistantEntry(List<SessionEntry> branch,
                                                                String activeAssistantEntryId,
                                                                String turnId,
                                                                String incarnation) {
        if (activeAssistantEntryId != null) {
            for (int i = branch.size() - 1; i >= 0; i--) {
                SessionEntry e = branch.get(i);
                if (activeAssistantEntryId.equals(e.id()) && e instanceof SessionEntry.MessageEntry me) {
                    return me;
                }
            }
        }
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry e = branch.get(i);
            if (e instanceof SessionEntry.MessageEntry me
                    && me.message() instanceof Message.AssistantMessage am
                    && !am.toolCalls().isEmpty()
                    && matchesTurnIncarnation(am.metadata(), turnId, incarnation)) {
                return me;
            }
        }
        return null;
    }

    private static SessionEntry.MessageEntry findUnclosedAssistantToolCallForTurn(List<SessionEntry> branch,
                                                                                  String turnId,
                                                                                  String incarnation,
                                                                                  String activeAssistantEntryId) {
        SessionEntry.MessageEntry latestAsst = null;
        int latestAsstIdx = -1;
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.AssistantMessage am) {
                boolean matches = (activeAssistantEntryId != null && activeAssistantEntryId.equals(me.id()))
                        || matchesTurnIncarnation(am.metadata(), turnId, incarnation);
                if (matches && !am.toolCalls().isEmpty()) {
                    latestAsst = me;
                    latestAsstIdx = i;
                    break;
                }
            }
        }
        if (latestAsst == null) {
            return null;
        }
        for (int i = latestAsstIdx + 1; i < branch.size(); i++) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.ToolMessage) {
                return null; // Already closed!
            }
        }
        return latestAsst;
    }

    private static Message.AssistantMessage findLatestAssistantMessageForTurn(RunWindowState windowState,
                                                                              String turnId,
                                                                              String incarnation) {
        List<SessionEntry> branch = windowState.snapshotBranchAndProjection().branch();
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.MessageEntry me
                    && me.message() instanceof Message.AssistantMessage am
                    && matchesTurnIncarnation(am.metadata(), turnId, incarnation)) {
                return am;
            }
        }
        return null;
    }

    private static Set<String> collectCommittedCommandIds(RunWindowState windowState,
                                                          String turnId,
                                                          String incarnation) {
        Set<String> ids = new LinkedHashSet<>();
        for (SessionEntry entry : windowState.snapshotBranchAndProjection().branch()) {
            if (entry instanceof SessionEntry.MessageEntry me) {
                Map<String, Object> meta = messageMetadata(me.message());
                if (matchesTurnIncarnation(meta, turnId, incarnation)) {
                    Object raw = meta.get(META_CONSUMED_COMMAND_IDS);
                    if (raw instanceof Collection<?> col) {
                        for (Object item : col) {
                            if (item != null) {
                                ids.add(String.valueOf(item));
                            }
                        }
                    }
                }
            }
        }
        return ids;
    }

    private static Map<String, Object> messageMetadata(Message message) {
        if (message instanceof Message.UserMessage um) {
            return um.metadata();
        }
        if (message instanceof Message.AssistantMessage am) {
            return am.metadata();
        }
        if (message instanceof Message.ToolMessage tm) {
            return tm.metadata();
        }
        return Map.of();
    }

    private static int extractStepNumber(Map<String, Object> metadata, int fallback) {
        if (metadata != null) {
            Object raw = metadata.get(META_STEP);
            if (raw instanceof Number num && num.intValue() > 0) {
                return num.intValue();
            }
        }
        return fallback;
    }

    private static InputGuardrail.Source resolveInputGuardrailSource(String source) {
        if (source == null) {
            return InputGuardrail.Source.USER_PROMPT;
        }
        String upper = source.trim().toUpperCase(Locale.ROOT);
        if ("FOLLOW_UP".equals(upper)) {
            return InputGuardrail.Source.FOLLOW_UP;
        }
        if ("STEERING".equals(upper)) {
            return InputGuardrail.Source.STEERING;
        }
        if ("SCHEDULE".equals(upper) || "SUBAGENT".equals(upper) || "INJECT".equals(upper) || "CONTEXT_INJECT".equals(upper)) {
            return InputGuardrail.Source.CONTEXT_INJECT;
        }
        return InputGuardrail.Source.USER_PROMPT;
    }

    private static ReasoningEffort parseReasoningEffort(String raw) {
        if (raw == null || raw.isBlank()) {
            return ReasoningEffort.NONE;
        }
        try {
            return ReasoningEffort.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return ReasoningEffort.NONE;
        }
    }

    private static Instant effectiveInstant(DurableExecutionBridge.ExecutionRequest req) {
        Instant override = req.nowSupplier().get();
        return override != null ? override : Instant.now();
    }

    private static boolean isTransientFailure(Throwable ex) {
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth++ < 16) {
            if (cur instanceof TransientLlmException
                    || cur instanceof RateLimitException
                    || cur instanceof DurableInfrastructureException) {
                return true;
            }
            if (cur instanceof QuotaExceededException qee) {
                return qee.retryAfter() != null;
            }
            if (cur instanceof AuthException
                    || cur instanceof SessionAccessDeniedException
                    || cur instanceof IllegalArgumentException
                    || cur instanceof IllegalStateException) {
                return false;
            }
            if (cur instanceof LlmException llmEx) {
                int status = llmEx.statusCode();
                return status == 429 || status >= 500 || status == 408;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static Duration extractRetryAfter(Throwable ex) {
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth++ < 16) {
            if (cur instanceof QuotaExceededException qee && qee.retryAfter() != null) {
                return qee.retryAfter();
            }
            if (cur instanceof RateLimitException rle && rle.retryAfter() != null && rle.retryAfter().isPresent()) {
                return rle.retryAfter().get();
            }
            cur = cur.getCause();
        }
        return null;
    }

    private static String nonBlank(String value, String fallback) {
        return (value != null && !value.isBlank()) ? value : fallback;
    }

    private record MidTurnInputResult(SessionEntry appendedEntry, ContinuationCheckpoint blockedCheckpoint) {
        static final MidTurnInputResult NONE = new MidTurnInputResult(null, null);

        static MidTurnInputResult appended(SessionEntry entry) {
            return new MidTurnInputResult(entry, null);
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

    private record PhaseStepResult(
            ContinuationCheckpoint nextCheckpoint,
            DurableExecutionBridge.ExecutionOutcome immediateOutcome
    ) {
        static PhaseStepResult next(ContinuationCheckpoint cp) {
            return new PhaseStepResult(cp, null);
        }

        static PhaseStepResult outcome(DurableExecutionBridge.ExecutionOutcome outcome) {
            return new PhaseStepResult(null, outcome);
        }
    }
}
