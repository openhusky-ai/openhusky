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
import dev.openhusky.core.durable.ApprovalDecisionKind;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.ContinuationPhase;
import dev.openhusky.core.durable.DurableApprovalRecord;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableJsonCodec;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.ExternalJobResult;
import dev.openhusky.core.durable.GuardrailDecision;
import dev.openhusky.core.durable.InteractionParkSpec;
import dev.openhusky.core.durable.InteractionRecord;
import dev.openhusky.core.durable.InteractionState;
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
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.handoff.HandoffTool;
import dev.openhusky.core.interaction.InteractionCodec;
import dev.openhusky.core.interaction.InteractionErrorCodes;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionTool;
import dev.openhusky.core.interaction.InteractionResultDisclosurePolicy;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.policy.ToolArgumentPolicyObserver;
import dev.openhusky.core.policy.ToolArgumentRequest;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.DurableExecutionBridge.ExecutionOutcome;
import dev.openhusky.core.runtime.DurableExecutionBridge.ExecutionRequest;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionException;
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
import java.util.function.Consumer;
import java.util.function.Supplier;

import static dev.openhusky.core.runtime.TurnMessageMetadata.*;

final class DurableTurnHost implements TurnExecutionHost {
    record AttemptExit(ExecutionOutcome outcome) implements Exit {}

    private static final Logger LOG = LoggerFactory.getLogger(DurableTurnHost.class);
    private final AgentRuntime runtime;
    private ExecutionRequest req;
    private TurnRecord turn;
    private String turnId;
    private String sessionId;
    private String incarnation;
    private DurableOwnership ownership;
    private long fencingToken;
    private ToolExecutionJournal journal;
    private ApprovalStore approvalStore;
    private AgentLoop loop;
    private RunWindowState windowState;
    private EffectiveRunConfig runConfig;
    private Consumer<AgentEvent> emitter;
    private long startedNanos;
    private RunTerminationReason quotaTerminationReason = RunTerminationReason.COMPLETED;
    private ContinuationCheckpoint cp;
    private ContinuationCheckpoint latestCp;
    private double stepCost;

    DurableTurnHost(AgentRuntime runtime) {
        this.runtime = runtime;
    }

    ExecutionOutcome execute(ExecutionRequest request) {
        req = request;
        turn = req.turn();
        turnId = turn.turnId();
        incarnation = turn.executionIncarnation();
        sessionId = turn.sessionId();
        ownership = req.ownership();
        fencingToken = ownership.leaseFencingToken();
        Principal principal = req.principal();
        TurnStore turnStore = req.turnStore();
        journal = req.journal();
        approvalStore = req.approvalStore();

        startedNanos = System.nanoTime();
        cp = turn.checkpoint();
        latestCp = cp;

        Optional<String> branchDivergenceReason = verifyOrCreateSessionAndBranchIntegrity(
                sessionId, principal, cp.lastCommittedEntryId(), turnStore);
        if (branchDivergenceReason.isPresent()) {
            String reason = branchDivergenceReason.get();
            LOG.error("Session branch diverged for durable turn '{}' on session '{}': {}", turnId, sessionId, reason);
            return ExecutionOutcome.sessionQuarantined(
                    cp, reason, "SESSION_BRANCH_DIVERGED", reason);
        }

        windowState = RunWindowState.load(runtime.sessionStore(), sessionId, () -> 0L);

        boolean cleanupOrTerminalOnEntry = cp.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                || cp.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING
                || cp.phase() == ContinuationPhase.FINALIZATION_PENDING
                || cp.phase() == ContinuationPhase.TERMINAL;
        runConfig = cleanupOrTerminalOnEntry
                ? null
                : buildEffectiveRunConfig(sessionId, principal, turn, cp, req.runOptions(), windowState);
        emitter = createEmitter(sessionId, principal, runConfig, req.eventListener());

        Instant nowInstant = effectiveInstant();
        Map<String, Map<String, Object>> initialState = windowState.projection().state();
        AgentLoop.emit(emitter, new AgentEvent.RunStarted(sessionId, turnId, nowInstant, initialState));
        if (turn.executionGeneration() > 1L) {
            AgentLoop.emit(emitter, new AgentEvent.TurnRecovered(
                    sessionId, turnId, turn.executionGeneration(), turn.recoveryAttempts(),
                    cp.phase().name(), nowInstant));
        }

        Set<String> alreadyCommittedCmdIds = collectCommittedCommandIds();
        alreadyCommittedCmdIds.addAll(cp.blockedCommandIds());
        runtime.controlPlane().releaseInFlightForStaleGeneration(
                sessionId, turnId, incarnation, ownership.executionGeneration(), alreadyCommittedCmdIds);

        loop = new AgentLoop(runtime, sessionId, principal, () -> 0L);
        QuotaPolicy quotaPolicy = runtime.quotaPolicy();
        QuotaPolicy.QuotaLease quotaLease = null;
        try (AbortSignal.Controller loopController = AbortSignal.createLinked(req.abortSignal())) {
            if (runConfig != null && cp.deadlineAt() == null && runConfig.maxRunDuration() != null
                    && !runConfig.maxRunDuration().isZero() && !runConfig.maxRunDuration().isNegative()) {
                persistCheckpoint(cp.toBuilder().deadlineAt(effectiveInstant().plus(runConfig.maxRunDuration())).build());
            }

            if (runConfig != null && cp.activeProfileId() == null && !runtime.profiles().isEmpty()) {
                String resolvedProfile = ProfileResolver.resolveActiveProfileId(
                        runtime, windowState.projection().activeProfile());
                if (resolvedProfile != null) {
                    cp = cp.toBuilder().activeProfileId(resolvedProfile).build();
                }
            }

            if (quotaPolicy != null && runConfig != null) {
                try {
                    quotaLease = TurnDecisions.acquire(quotaPolicy, sessionId, turnId, principal,
                            turn.source(), runConfig, Map.of());
                } catch (QuotaExceededException qee) {
                    DurableErrorSanitizer.SanitizedError sanitizedQuota = DurableErrorSanitizer.sanitize(qee);
                    AgentLoop.emit(emitter, new AgentEvent.QuotaExceeded(
                            sessionId, turnId, qee.quotaType(), sanitizedQuota.errorMessage(), qee.retryAfter(), Instant.now()));
                    quotaTerminationReason = RunTerminationReason.QUOTA_EXCEEDED;
                    if (qee.retryAfter() != null) {
                        return ExecutionOutcome.failedTransient(
                                cp, sanitizedQuota.errorCode(), sanitizedQuota.errorMessage(), qee.retryAfter());
                    }
                    persistCheckpoint(cp.toBuilder()
                            .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                            .pendingErrorCode(sanitizedQuota.errorCode())
                            .pendingErrorMessage(sanitizedQuota.errorMessage())
                            .build());
                }
            }

            TurnFrame frame = new TurnFrame(turnId, windowState, runConfig, loopController, emitter,
                    fencingToken, quotaLease, cp.deadlineAt(), this::effectiveInstant);
            Exit exit = switch (cp.phase()) {
                case PROCESS_INPUT_PENDING -> loop.runTurn(frame, Phase.PROCESS_INPUT, this);
                case CALL_MODEL_PENDING -> loop.runTurn(frame, Phase.CALL_MODEL, this);
                case EXECUTE_TOOLS_PENDING -> loop.runTurn(frame, Phase.EXECUTE_TOOLS, this);
                case ROUTE_AFTER_TOOLS_PENDING -> loop.runTurn(frame, Phase.ROUTE_AFTER_TOOLS, this);
                case APPROVAL_PENDING, APPROVAL_DECISION_READY, UNKNOWN_EFFECT_PENDING -> {
                    Exit early = checkBoundary();
                    if (early != null) yield early;
                    Exit pause = cp.phase() == ContinuationPhase.UNKNOWN_EFFECT_PENDING
                            ? recoverUnknown() : recoverApproval(frame);
                    yield pause != null ? pause : loop.runTurn(frame, Phase.EXECUTE_TOOLS, this);
                }
                case FINALIZATION_PENDING -> finish();
                case CANCEL_CLEANUP_PENDING, FAILURE_CLEANUP_PENDING -> cleanup();
                case TERMINAL -> new AttemptExit(ExecutionOutcome.completed(cp,
                        cp.pendingTerminationReason() != null ? cp.pendingTerminationReason() : RunTerminationReason.COMPLETED,
                        cp.pendingFinalOutputText()));
            };
            return outcome(exit, frame);
        } catch (StaleTurnOwnershipException | StaleSessionWriteException lost) {
            quotaTerminationReason = RunTerminationReason.ABORTED;
            return ExecutionOutcome.leaseLost(lost.getMessage());
        } catch (AbortSignal.AbortedException aborted) {
            quotaTerminationReason = RunTerminationReason.ABORTED;
            AbortCause cause = req.abortCauseSupplier().get();
            if (cause == AbortCause.LEASE_LOST) {
                return ExecutionOutcome.leaseLost(aborted.getMessage());
            }
            if (cause == AbortCause.FORCED_SHUTDOWN) {
                return ExecutionOutcome.forcedShutdown(aborted.getMessage());
            }
            if (cause == AbortCause.COOPERATIVE_YIELD || req.yieldRequested().getAsBoolean()) {
                return ExecutionOutcome.yielded(latestCp);
            }
            return startCleanup(latestCp.toBuilder().phase(ContinuationPhase.CANCEL_CLEANUP_PENDING).build());
        } catch (Throwable ex) {
            quotaTerminationReason = RunTerminationReason.ERROR;
            DurableErrorSanitizer.SanitizedError sanitized = DurableErrorSanitizer.sanitize(ex);
            ContinuationCheckpoint curCp = turnStore.getTurn(turnId)
                    .filter(current -> current.executionIncarnation().equals(incarnation))
                    .map(TurnRecord::checkpoint).orElse(latestCp);
            latestCp = curCp;
            if (isInconsistentInteraction(ex)) return quarantineInteraction(curCp);
            if (curCp.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                    || curCp.phase() == ContinuationPhase.FAILURE_CLEANUP_PENDING) {
                return handleCleanupFailure(curCp, ex, curCp.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING);
            }
            LOG.debug("Durable turn {} failed at {} ({})", turnId, curCp.phase(), sanitized.errorCode());
            if (isTransientFailure(ex) || (curCp.phase() == ContinuationPhase.FINALIZATION_PENDING
                    && curCp.pendingTerminationReason() == RunTerminationReason.GUARDRAIL_BLOCKED)) {
                Duration retryAfter = extractRetryAfter(ex);
                return ExecutionOutcome.failedTransient(
                        curCp, sanitized.errorCode(), sanitized.errorMessage(), retryAfter);
            }
            ContinuationCheckpoint failCp = curCp.toBuilder()
                    .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                    .pendingErrorCode(sanitized.errorCode())
                    .pendingErrorMessage(sanitized.errorMessage())
                    .build();
            return startCleanup(failCp);
        } finally {
            if (quotaLease != null) {
                TurnDecisions.release(quotaPolicy, quotaLease, new QuotaPolicy.RunUsageSummary(
                        quotaTerminationReason, checkpointUsage(latestCp), latestCp.totalCostUsd(),
                        latestCp.turnIndex(), latestCp.totalSteps(), AbortableTaskExecutor.elapsedMillis(startedNanos)));
            }
        }
    }

    private ExecutionOutcome outcome(Exit exit, TurnFrame frame) {
        if (exit instanceof AttemptExit attempt) return attempt.outcome();
        if (exit instanceof Waiting waiting) {
            quotaTerminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
            var paused = cp.toBuilder().activeApprovalId(waiting.approval().approvalId())
                    .lastCommittedEntryId(waiting.entryId() != null ? waiting.entryId() : cp.lastCommittedEntryId())
                    .phase(ContinuationPhase.APPROVAL_PENDING).build();
            return ExecutionOutcome.suspendedApproval(paused, waiting.approval());
        }
        if (exit instanceof Denied denied) {
            AgentLoop.emit(emitter, new AgentEvent.QuotaExceeded(sessionId, turnId,
                    denied.type(), denied.reason(), denied.retryAfter(), Instant.now()));
            if (denied.retryAfter() != null) {
                quotaTerminationReason = RunTerminationReason.ERROR;
                return ExecutionOutcome.failedTransient(cp, "QUOTA_EXCEEDED", denied.reason(), denied.retryAfter());
            }
            persistCheckpoint(cp.toBuilder().phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                    .pendingErrorCode("QUOTA_EXCEEDED").pendingErrorMessage(denied.reason()).build());
            return cleanup().outcome();
        }
        if (!(exit instanceof End end)) throw new IllegalStateException("Unexpected durable exit: " + exit);
        if (cp.phase() != ContinuationPhase.FINALIZATION_PENDING) {
            var next = clearActiveStep().phase(ContinuationPhase.FINALIZATION_PENDING)
                    .pendingTerminationReason(end.reason());
            if (frame.reply != null) next.pendingFinalOutputText(frame.reply.message().plainText());
            persistCheckpoint(next.build());
        }
        return finish().outcome();
    }

    private void persistCheckpoint(ContinuationCheckpoint next) {
        TurnRecord updated = req.turnStore().updateCheckpoint(turnId, ownership, next, req.nowSupplier().get());
        cp = updated.checkpoint();
        latestCp = cp;
        if (req.onCheckpointUpdated() != null) req.onCheckpointUpdated().accept(updated);
    }

    private ContinuationCheckpoint.Builder clearActiveStep() {
        return cp.toBuilder().activeStepInProgress(false).activeAssistantEntryId(null)
                .activeHandoffTargetProfileId(null);
    }

    private AttemptExit checkBoundary() {
        AttemptExit stop = checkNonCancelAbortOrYield();
        if (stop != null) return stop;
        if (!isCancelRequested()) return null;
        persistCheckpoint(cp.toBuilder().phase(ContinuationPhase.CANCEL_CLEANUP_PENDING).build());
        return cleanup();
    }

    private AttemptExit checkNonCancelAbortOrYield() {
        AbortCause cause = req.abortCauseSupplier().get();
        if (cause == AbortCause.LEASE_LOST) {
            quotaTerminationReason = RunTerminationReason.ABORTED;
            return new AttemptExit(ExecutionOutcome.leaseLost("Session lease lost"));
        }
        if (cause == AbortCause.FORCED_SHUTDOWN) {
            quotaTerminationReason = RunTerminationReason.ABORTED;
            return new AttemptExit(ExecutionOutcome.forcedShutdown("Runtime forced shutdown"));
        }
        if ((cause == AbortCause.COOPERATIVE_YIELD || req.yieldRequested().getAsBoolean())
                && cp.phase() != ContinuationPhase.CANCEL_CLEANUP_PENDING
                && cp.phase() != ContinuationPhase.FAILURE_CLEANUP_PENDING
                && cp.phase() != ContinuationPhase.FINALIZATION_PENDING) {
            quotaTerminationReason = RunTerminationReason.ABORTED;
            return new AttemptExit(ExecutionOutcome.yielded(cp));
        }
        return null;
    }

    private boolean isCancelRequested() {
        if (req.abortCauseSupplier().get() == AbortCause.USER_CANCEL || turn.cancelRequested()) return true;
        if (runtime.controlPlane().pollAbort(sessionId, turnId, incarnation).isPresent()) return true;
        return req.turnStore().getTurn(turnId)
                .filter(current -> incarnation.equals(current.executionIncarnation()))
                .map(TurnRecord::cancelRequested).orElse(false);
    }

    @Override
    public Exit afterThrottle(TurnFrame frame) {
        frame.controller.signal().throwIfAborted();
        return checkNonCancelAbortOrYield();
    }

    @Override
    public Exit enter(Phase phase, TurnFrame frame) {
        AttemptExit early = checkBoundary();
        if (early != null) return early;
        if (cp.pendingTerminationReason() == RunTerminationReason.GUARDRAIL_BLOCKED
                || (phase == Phase.PROCESS_INPUT && cp.guardrailDecision() != GuardrailDecision.NONE
                && cp.guardrailDecision() != GuardrailDecision.ALLOW)) {
            return blocked(clearActiveStep().pendingTerminationReason(RunTerminationReason.GUARDRAIL_BLOCKED)
                    .phase(ContinuationPhase.FINALIZATION_PENDING).build());
        }
        project(frame);
        return switch (phase) {
            case PROCESS_INPUT -> {
                var suffix = entriesAfter(windowState.snapshotBranchAndProjection().branch(), cp.lastCommittedEntryId());
                var initial = findTaggedMessage(suffix, turnId, incarnation, KIND_INITIAL_USER);
                if (initial != null) {
                    cp = cp.toBuilder().guardrailDecision(GuardrailDecision.ALLOW).lastCommittedEntryId(initial.id()).build();
                } else {
                    var user = new Message.UserMessage(DurableJsonCodec.decodeContentBlocks(turn.inputJson()),
                            DurableJsonCodec.stripReservedMetadataKeys(turn.metadata()));
                    frame.initial = new TurnInput(user, resolveInputGuardrailSource(turn.source()));
                }
                yield null;
            }
            case CALL_MODEL -> recoverReply(frame);
            case EXECUTE_TOOLS -> null;
            case ROUTE_AFTER_TOOLS -> recoverToolRouting(frame);
        };
    }

    private void project(TurnFrame frame) {
        frame.turnIndex = cp.turnIndex();
        frame.totalSteps = cp.totalSteps();
        frame.stepInTurn = cp.stepInTurn();
        frame.totalTokens = cp.totalTokens();
        frame.usage = checkpointUsage(cp);
        frame.totalCostUsd = cp.totalCostUsd();
        frame.activeProfileId = cp.activeProfileId();
        frame.handoffCount = cp.handoffCount();
    }

    @Override
    public void commitNext(TurnFrame frame, Phase next) {
        persistCheckpoint(switch (next) {
            case CALL_MODEL -> clearActiveStep().phase(ContinuationPhase.CALL_MODEL_PENDING).build();
            case EXECUTE_TOOLS -> cp.toBuilder().phase(ContinuationPhase.EXECUTE_TOOLS_PENDING)
                    .activeAssistantEntryId(frame.reply.entryId()).activeStepInProgress(true).build();
            case ROUTE_AFTER_TOOLS -> cp.toBuilder().phase(ContinuationPhase.ROUTE_AFTER_TOOLS_PENDING).build();
            case PROCESS_INPUT -> throw new IllegalStateException("Durable input is an entry phase");
        });
    }

    @Override
    public TurnInput claim(InputGuardrail.Source source, TurnFrame frame) {
        if (source == InputGuardrail.Source.STEERING) {
            var commands = runtime.controlPlane().claimSteerInFlight(
                    sessionId, turnId, incarnation, ownership.executionGeneration());
            if (commands == null || commands.isEmpty()) return null;
            List<String> ids = new ArrayList<>();
            List<String> texts = new ArrayList<>();
            for (var steer : commands) {
                if (steer.commandId() != null) ids.add(steer.commandId());
                if (steer.text() != null && !steer.text().isBlank()) texts.add(steer.text());
            }
            if (texts.isEmpty()) {
                acknowledge(ids);
                return null;
            }
            var metadata = new LinkedHashMap<String, Object>();
            metadata.put("steering", true);
            metadata.put(META_TURN_ID, turnId);
            metadata.put(META_EXECUTION_INCARNATION, incarnation);
            metadata.put(META_KIND, KIND_STEER);
            metadata.put(META_CONSUMED_COMMAND_IDS, List.copyOf(ids));
            return new TurnInput(Message.UserMessage.of(String.join("\n", texts), metadata), source, ids, 0);
        }
        var commands = runtime.controlPlane().claimInjectInFlight(
                sessionId, turnId, incarnation, ownership.executionGeneration());
        if (commands == null || commands.isEmpty()) return null;
        var batch = ControlPlaneBridge.mergeInjects(commands, runtime, sessionId,
                () -> windowState.snapshotBranchAndProjection().branch());
        if (batch == null) {
            acknowledge(commands.stream().filter(Objects::nonNull).map(RunControlPlane.Command.Inject::commandId)
                    .filter(Objects::nonNull).toList());
            return null;
        }
        var metadata = new LinkedHashMap<>(batch.metadata());
        metadata.put(META_TURN_ID, turnId);
        metadata.put(META_EXECUTION_INCARNATION, incarnation);
        metadata.put(META_KIND, KIND_INJECT);
        return new TurnInput(Message.UserMessage.of(batch.mergedText(), metadata), source);
    }

    private void acknowledge(Collection<String> ids) {
        if (!ids.isEmpty()) runtime.controlPlane().commitInFlightCommands(sessionId, ids, ownership.executionGeneration());
    }

    @Override
    public Exit accept(TurnInput input, TurnFrame frame) {
        boolean initial = input == frame.initial;
        var evaluated = TurnDecisions.evaluateInput(sessionId, turnId, cp.turnIndex(), req.principal(), input.source(),
                input.message(), runConfig, windowState, Map.of(), frame.controller.signal(), emitter, false,
                (previous, sanitized) -> initial ? sanitized : preserveCommandMetadata(input.message(), sanitized));
        if (evaluated.blocked()) return checkpointInputBlock(evaluated.block(), input.commandIds());
        Message.UserMessage user = evaluated.message();
        if (initial) {
            loop.startTurn(frame, user, input.source() == InputGuardrail.Source.USER_PROMPT,
                    "USER_PROMPT".equalsIgnoreCase(turn.source()));
            var metadata = new LinkedHashMap<>(user.metadata());
            metadata.put(META_TURN_ID, turnId);
            metadata.put(META_EXECUTION_INCARNATION, incarnation);
            metadata.put(META_KIND, KIND_INITIAL_USER);
            var entry = appendFencedMessage(new Message.UserMessage(user.content(), metadata));
            cp = cp.toBuilder().guardrailDecision(GuardrailDecision.ALLOW).activeProfileId(frame.activeProfileId)
                    .lastCommittedEntryId(entry.id()).build();
            return null;
        }
        var entry = appendFencedMessage(user);
        acknowledge(input.commandIds());
        cp = cp.toBuilder().lastCommittedEntryId(entry.id()).build();
        if (input.source() == InputGuardrail.Source.STEERING) {
            AgentLoop.emit(emitter, new AgentEvent.SteeringApplied(
                    sessionId, turnId, user.plainText(), input.skippedCount(), Instant.now()));
        } else {
            loop.emitContextInjectedIfApplicable(frame, input.message(), user);
        }
        return null;
    }

    private static Message.UserMessage preserveCommandMetadata(Message.UserMessage raw, Message.UserMessage sanitized) {
        Map<String, Object> metadata = new LinkedHashMap<>(sanitized.metadata());
        raw.metadata().forEach((key, value) -> {
            if (key.startsWith(DurableJsonCodec.RESERVED_METADATA_PREFIX)) metadata.put(key, value);
        });
        if (Boolean.TRUE.equals(raw.metadata().get("steering"))) metadata.put("steering", Boolean.TRUE);
        return new Message.UserMessage(sanitized.content(), metadata);
    }

    private Exit checkpointInputBlock(InputGuardrail.Result.Block block, List<String> commandIds) {
        var history = TurnDecisions.blockHistory(block);
        GuardrailDecision decision = history.redact() ? GuardrailDecision.BLOCK_REDACTED
                : history.persistRefusal() ? GuardrailDecision.BLOCK_REFUSAL : GuardrailDecision.BLOCK_OMITTED;
        String fallback = history.fallback();
        persistCheckpoint(clearActiveStep()
                .phase(ContinuationPhase.FINALIZATION_PENDING)
                .guardrailDecision(decision).blockedCommandIds(commandIds)
                .pendingTerminationReason(RunTerminationReason.GUARDRAIL_BLOCKED)
                .pendingFinalOutputText(fallback)
                .pendingErrorCode(block.code()).pendingErrorMessage(block.reason()).build());
        acknowledge(commandIds);
        if (cp.pendingFinalOutputText() != null) {
            AgentLoop.emit(emitter, new AgentEvent.TextDelta(sessionId, turnId, fallback, Instant.now()));
        }
        return new End(RunTerminationReason.GUARDRAIL_BLOCKED, StopReason.END_TURN);
    }

    private Exit blocked(ContinuationCheckpoint decision) {
        persistCheckpoint(decision);
        return new End(RunTerminationReason.GUARDRAIL_BLOCKED, StopReason.END_TURN);
    }

    private Exit recoverReply(TurnFrame frame) {
        List<SessionEntry> afterLast = entriesAfter(windowState.snapshotBranchAndProjection().branch(), cp.lastCommittedEntryId());
        SessionEntry.MessageEntry existingAssistant = findTaggedMessage(afterLast, turnId, incarnation, KIND_ASSISTANT);
        // 旧版本可能先写入输出拒绝消息，再提交终态检查点。
        if (existingAssistant == null) {
            existingAssistant = findTaggedMessage(afterLast, turnId, incarnation, KIND_GUARDRAIL_REFUSAL);
        }
        if (existingAssistant == null || !(existingAssistant.message() instanceof Message.AssistantMessage am)) {
            return null;
        }
        int step = Math.max(cp.stepInTurn(), extractStepNumber(am.metadata(), cp.stepInTurn() + 1));
        int delta = step - cp.stepInTurn();
        var usage = delta > 0 && am.usage() != null ? am.usage() : TokenUsage.ZERO;
        var next = chargeStep(delta, usage).lastCommittedEntryId(existingAssistant.id());
        if (KIND_GUARDRAIL_REFUSAL.equals(am.metadata().get(META_KIND))) {
            return blocked(committedGuardrailBlock(afterLast, turn, next.guardrailDecision(GuardrailDecision.BLOCK_REFUSAL)));
        }
        frame.reply = new Reply(existingAssistant.id(), am, am.stopReason(),
                Boolean.TRUE.equals(am.metadata().get(META_DOOM_LOOP_BROKEN)));
        if (!am.hasToolCalls()) {
            var suffix = entriesAfter(afterLast, existingAssistant.id());
            var decision = committedGuardrailBlock(suffix, turn, next);
            if (decision != null) return blocked(decision);
            var late = findLatestTaggedSteerOrInject(suffix, turnId, incarnation);
            if (late != null) {
                acknowledge(ControlPlaneBridge.extractConsumedCommandIds(late.message()));
                next.lastCommittedEntryId(late.id());
                frame.lateInputCommitted = true;
            }
        }
        cp = next.build();
        project(frame);
        return null;
    }

    private ContinuationCheckpoint.Builder chargeStep(int delta, TokenUsage usage) {
        return cp.toBuilder().stepInTurn(cp.stepInTurn() + delta).totalSteps(cp.totalSteps() + delta)
                .inputTokens(cp.inputTokens() + usage.inputTokens())
                .outputTokens(cp.outputTokens() + usage.outputTokens())
                .totalTokens(cp.totalTokens() + usage.totalTokens());
    }

    @Override
    public ModelStepExecutor.ModelStepResult invoke(TurnFrame frame, AgentSession.ModelBinding binding) {
        // 仅标记本次尝试，收到模型结果后才提交步数。
        cp = cp.toBuilder().activeStepInProgress(true).build();
        int step = cp.totalSteps() + 1;
        AgentLoop.emit(emitter, new AgentEvent.StepStarted(sessionId, turnId, step, Instant.now()));
        stepCost = 0;
        ModelStepExecutor.StepUsageRecorder recorder = frame.quotaLease == null ? null : report -> {
            stepCost += report.costUsd();
            runtime.quotaPolicy().recordStepUsage(frame.quotaLease, report);
        };
        return loop.modelStepExecutor.executeModelStep(turnId, cp.turnIndex(), step, windowState, binding,
                runConfig, false, null, frame.controller.signal(), () -> false,
                Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, turn.source()), emitter,
                fencingToken, null, recorder, cp.activeProfileId(), true);
    }

    @Override
    public Exit recordModel(TurnFrame frame, ModelStepExecutor.ModelStepResult result, ModelDisposition disposition) {
        frame.controller.signal().throwIfAborted();
        if (disposition == ModelDisposition.INPUT_BLOCK) {
            throw new IllegalStateException("Durable input guardrails must run synchronously");
        }
        ChatResponse response = result.response();
        Message.AssistantMessage raw = response.message();
        TokenUsage usage = response.usage() != null ? response.usage() : TokenUsage.ZERO;
        boolean refusal = disposition == ModelDisposition.OUTPUT_BLOCK;
        var meta = new LinkedHashMap<>(raw.metadata());
        meta.put(META_TURN_ID, turnId);
        meta.put(META_EXECUTION_INCARNATION, incarnation);
        meta.put(META_STEP, cp.stepInTurn() + 1);
        meta.put(META_KIND, refusal ? KIND_GUARDRAIL_REFUSAL : KIND_ASSISTANT);
        if (!refusal && result.doomLoopBroken()) meta.put(META_DOOM_LOOP_BROKEN, true);
        var message = new Message.AssistantMessage(raw.content(), raw.stopReason(), raw.usage(), meta);
        var next = chargeStep(1, usage).totalCostUsd(cp.totalCostUsd() + stepCost);
        if (refusal) {
            persistCheckpoint(next.activeStepInProgress(false).activeAssistantEntryId(null)
                    .activeHandoffTargetProfileId(null).guardrailDecision(GuardrailDecision.BLOCK_REFUSAL)
                    .pendingErrorCode((String) meta.get("guardrailCode"))
                    .pendingErrorMessage((String) meta.get("guardrailReason"))
                    .pendingTerminationReason(RunTerminationReason.GUARDRAIL_BLOCKED)
                    .pendingFinalOutputText(raw.content().isEmpty() ? null : raw.plainText())
                    .phase(ContinuationPhase.FINALIZATION_PENDING).build());
            if (!raw.content().isEmpty()) appendFencedMessage(message);
        } else {
            String id = result.assistantMessageEntryId();
            var entry = windowState.appendFenced(fencingToken, parent ->
                    new SessionEntry.MessageEntry(id, parent, Instant.now(), message));
            if (result.effectiveBinding() != null && result.effectiveBinding().model() != null) {
                var model = result.effectiveBinding().model();
                next.effectiveModelId(model.id()).effectiveProviderId(model.provider());
            }
            cp = next.lastCommittedEntryId(entry.id()).build();
            frame.reply = new Reply(entry.id(), message, response.stopReason(), result.doomLoopBroken());
        }
        project(frame);
        AgentLoop.emit(emitter, new AgentEvent.StepFinished(sessionId, turnId, cp.totalSteps(), usage,
                result.ttftMs(), result.generationMs(), result.totalMs(), Instant.now()));
        return refusal ? new End(RunTerminationReason.GUARDRAIL_BLOCKED, StopReason.END_TURN) : null;
    }

    @Override
    public Route onText(TurnFrame frame) {
        return null;
    }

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

    @Override
    public Exit executeBatch(TurnFrame frame) {
        var snap = windowState.snapshotBranchAndProjection();
        var branch = snap.branch();
        var asstEntry = findAssistantEntry(branch, cp.activeAssistantEntryId(), turnId, incarnation);
        if (asstEntry == null || !(asstEntry.message() instanceof Message.AssistantMessage am) || !am.hasToolCalls()) {
            frame.batch = emptyBatch();
            return null;
        }
        String activeAsstId = asstEntry.id();
        cp = cp.toBuilder().activeAssistantEntryId(activeAsstId).build();
        frame.reply = new Reply(activeAsstId, am, am.stopReason(), false);
        var afterAsst = entriesAfter(branch, activeAsstId);
        var existing = findTaggedMessage(afterAsst, turnId, incarnation, KIND_TOOL_BATCH);
        Message.ToolMessage batch = existing != null && existing.message() instanceof Message.ToolMessage tm ? tm : null;
        if (batch != null) cp = restoreCommittedHandoff(cp, afterAsst, snap.projection().activeProfile(), batch);
        var decision = committedGuardrailBlock(afterAsst, turn, cp.toBuilder());
        if (decision != null) return blocked(decision);
        if (batch != null) {
            var landed = findLatestTaggedSteerOrInject(afterAsst, turnId, incarnation);
            cp = cp.toBuilder().lastCommittedEntryId(landed == null ? existing.id() : landed.id()).build();
            frame.steering = claim(InputGuardrail.Source.STEERING, frame);
            frame.batch = new BatchFacts(am.toolCalls(), batch, 0, landed != null || frame.steering != null,
                    cp.activeHandoffTargetProfileId());
            return null;
        }
        if (snap.projection().activePendingApproval()
                .filter(p -> matchesPendingApprovalForTurn(p, turnId, incarnation)).isPresent()) {
            Exit pause = recoverApproval(frame);
            if (pause != null) return pause;
            AttemptExit early = checkBoundary();
            if (early != null) return early;
            snap = windowState.snapshotBranchAndProjection();
        }
        return runJournaledBatch(frame, activeAsstId, am.toolCalls(), snap);
    }

    private Exit runJournaledBatch(TurnFrame frame, String activeAsstId, List<ContentBlock.ToolCallBlock> allCalls,
                                   RunWindowState.Snapshot snap) {
        SessionProjection projection = snap.projection();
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
        boolean interactionsAllowed = interactionsAllowed();
        ResolvedToolCatalog toolCatalog = ResolvedToolCatalog.resolve(
                runtime, activeProfile, batchRunConfig, resolutionContext, interactionsAllowed);

        BatchResultLedger ledger = loop.toolBatchExecutor.newLedger(windowState, fencingToken, projection.state());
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
            if (st.isMemoizedResult()) {
                JournalResultPayload payload = entry.resultPayload() != null
                        ? entry.resultPayload()
                        : (st == JournalEntryStatus.FAILED
                                ? JournalResultPayload.errorText("Tool failed")
                                : JournalResultPayload.okText(""));
                if (interactionsAllowed && req.turnStore().supportsInteractions()) {
                    Optional<InteractionRecord> maybeInteraction =
                            req.turnStore().findInteractionByInvocation(entry.invocationId());
                    if (maybeInteraction.isPresent()) {
                        payload = applyDisclosureAndApprovalNote(
                                maybeInteraction.get(), entry, payload, toolCatalog, batchRunConfig);
                    }
                }
                ledger.seedMemoizedResult(call, payload);
                if (st == JournalEntryStatus.COMPLETED && !payload.isError()) {
                    AgentTool tool = toolCatalog.get(call.name());
                    if (tool instanceof HandoffTool ht) {
                        committedHandoffTarget = ht.targetProfileId();
                        Object hcObj = payload.details().get("handoffCount");
                        if (hcObj instanceof Number num) {
                            effectiveHandoffCount = Math.max(effectiveHandoffCount, num.intValue());
                        } else if (!ht.targetProfileId().equals(cp.activeHandoffTargetProfileId())) {
                            effectiveHandoffCount = Math.max(effectiveHandoffCount, cp.handoffCount() + 1);
                        }
                    }
                }
            } else if (st == JournalEntryStatus.WAITING) {
                if (!req.turnStore().supportsInteractions() || !journal.supportsInteractions()) {
                    throw new dev.openhusky.core.durable.DurableException(
                            InteractionErrorCodes.STORAGE_INCONSISTENT,
                            "Store/journal cannot complete WAITING invocation " + entry.invocationId());
                }
                InteractionRecord interaction = req.turnStore()
                        .findInteractionByInvocation(entry.invocationId())
                        .filter(r -> incarnation.equals(r.executionIncarnation()))
                        .orElseThrow(() -> new dev.openhusky.core.durable.DurableException(
                                InteractionErrorCodes.STORAGE_INCONSISTENT,
                                "Missing interaction row for WAITING invocation " + entry.invocationId()));
                if (interaction.state() == InteractionState.UNCERTAIN) {
                    journal.markWaitingUnknown(sessionId, ownership, entry.invocationId(), req.nowSupplier().get());
                    if (firstBlockingUnknown == null) {
                        JournalEntry refreshed = journal.get(entry.invocationId()).orElse(entry);
                        firstBlockingUnknown = UnknownEffectInfo.fromJournalEntry(sessionId, refreshed);
                    }
                    continue;
                }
                if (!interaction.state().isResolved()) {
                    throw new dev.openhusky.core.durable.DurableException(
                            InteractionErrorCodes.STORAGE_INCONSISTENT,
                            "Interaction row is still OPEN for resumed WAITING invocation " + entry.invocationId());
                }
                JournalResultPayload payload = buildAndGuardWaitingResultPayload(
                        interaction, entry, toolCatalog, batchRunConfig);
                JournalEntryStatus termStatus = payload.isError()
                        ? JournalEntryStatus.FAILED : JournalEntryStatus.COMPLETED;
                journal.completeWaitingAtomic(
                        sessionId, ownership, entry.invocationId(), termStatus, payload, req.nowSupplier().get());
                AgentLoop.emit(emitter, new AgentEvent.ToolCallFinished(sessionId, turnId, call.id(), call.name(),
                        "", payload.isError(), 0L, Map.of(), 0L, 0L, false, Instant.now()));
                if (req.onInteractionResolved() != null) req.onInteractionResolved().accept(interaction);
                ledger.seedMemoizedResult(call, payload);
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

        if (firstBlockingUnknown != null) return suspendUnknown(firstBlockingUnknown);

        // RFC-033 §5.2: Re-check absolute deadline AFTER recovering WAITING/reconciled rows and BEFORE scheduling remaining calls!
        boolean deadlineExhausted = cp.deadlineAt() != null && !effectiveInstant().isBefore(cp.deadlineAt());
        if (deadlineExhausted && !callsToExecute.isEmpty()) {
            for (ContentBlock.ToolCallBlock rem : callsToExecute) {
                ledger.seedMemoizedResult(rem, JournalResultPayload.skipped(
                        "Skipped because run deadline budget was exhausted"));
            }
            callsToExecute.clear();
        }

        ToolBatchExecutor.ToolBatchOutcome batchOutcome;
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
                    journal, retryApprovedCallIds, allCalls, null, incarnation,
                    interactionsAllowed, cp.activeProfileId());
            Supplier<String> twoPhaseSteerDrainer = () -> {
                frame.steering = claim(InputGuardrail.Source.STEERING, frame);
                return frame.steering == null ? null : frame.steering.message().plainText();
            };
            batchOutcome = loop.toolBatchExecutor.executeDurableToolBatch(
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
                    frame.controller.signal(),
                    Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, turn.source()),
                    emitter,
                    fencingToken,
                    cp.activeProfileId(),
                    cp.handoffCount(),
                    durableCtx
            );
        }

        if (batchOutcome.suspendedApproval() != null) {
            return new Waiting(batchOutcome.suspendedApproval(), batchOutcome.suspendedApprovalEntryId());
        }
        if (batchOutcome.suspendedInteraction() != null) {
            return suspendInteraction(activeAsstId, batchOutcome.suspendedInteraction());
        }
        if (batchOutcome.suspendedUnknownEffect() != null) return suspendUnknown(batchOutcome.suspendedUnknownEffect());

        Map<String, Object> toolMsgMeta = new LinkedHashMap<>(batchOutcome.metadata());
        toolMsgMeta.put(META_TURN_ID, turnId);
        toolMsgMeta.put(META_EXECUTION_INCARNATION, incarnation);
        toolMsgMeta.put(META_STEP, Math.max(1, cp.stepInTurn()));
        toolMsgMeta.put(META_KIND, KIND_TOOL_BATCH);
        var message = new Message.ToolMessage(List.copyOf(batchOutcome.results()), toolMsgMeta);
        var entry = appendFencedMessage(message);
        if (frame.steering != null) {
            frame.steering = new TurnInput(frame.steering.message(), InputGuardrail.Source.STEERING,
                    frame.steering.commandIds(), batchOutcome.skippedCount());
        }
        String target = batchOutcome.handoffTargetProfileId() != null
                ? batchOutcome.handoffTargetProfileId() : committedHandoffTarget;
        int count = batchOutcome.handoffTargetProfileId() != null ? batchOutcome.handoffCount() : effectiveHandoffCount;
        var next = cp.toBuilder().lastCommittedEntryId(entry.id());
        if (target != null) next.activeProfileId(target).handoffCount(count).activeHandoffTargetProfileId(target);
        cp = next.build();
        frame.batch = new BatchFacts(allCalls, message, batchOutcome.skippedCount(),
                frame.steering != null, cp.activeHandoffTargetProfileId());
        if (deadlineExhausted) {
            return new End(RunTerminationReason.DURATION_BUDGET_EXHAUSTED, StopReason.MAX_TOKENS);
        }
        return null;
    }

    private AttemptExit suspendInteraction(String activeAsstId,
                                           ToolInvocationRunner.InteractionSuspendRequest sr) {
        quotaTerminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
        Instant now = req.turnStore().interactionNow(req.nowSupplier().get());
        Duration ttl = runtime.interactionConfig().clampTtl(sr.plan().ttl());
        Instant expiresAt = now.plus(ttl);
        if (cp.deadlineAt() != null && cp.deadlineAt().isBefore(expiresAt)) {
            expiresAt = cp.deadlineAt();
        }
        String interactionId = UUID.randomUUID().toString();
        ToolInvocationId invId = new ToolInvocationId(turnId, activeAsstId, sr.call().id());
        String adapterId = sr.tool().kind() == InteractionKind.EXTERNAL ? sr.tool().adapterId().trim() : null;
        InteractionParkSpec spec = new InteractionParkSpec(
                interactionId,
                invId,
                cp.totalSteps(),
                sr.call().name(),
                sr.approvalId(),
                sr.effectiveArgsJson(),
                sr.effectiveArgsDigest(),
                sr.tool().kind() == InteractionKind.EXTERNAL ? ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION : sr.tool().recoveryPolicy(),
                sr.tool().kind(),
                sr.planJson(),
                adapterId,
                sr.policyFingerprint(),
                sr.activeProfileId() != null ? sr.activeProfileId() : cp.activeProfileId(),
                expiresAt
        );
        ContinuationCheckpoint parked = cp.toBuilder()
                .activeAssistantEntryId(activeAsstId)
                .activeApprovalId(null)
                .unknownToolCallId(null)
                .phase(ContinuationPhase.EXECUTE_TOOLS_PENDING)
                .build();
        return new AttemptExit(ExecutionOutcome.suspendedInteraction(parked, spec));
    }

    private boolean interactionsAllowed() {
        return runtime.interactionConfig().enabled()
                && !InteractionCodec.isAnonymous(req.principal())
                && req.turnStore().supportsInteractions()
                && journal.supportsInteractions();
    }

    private JournalResultPayload guardedCleanupPayload(InteractionRecord row, JournalEntry entry,
                                                       JournalResultPayload prior) {
        try {
            return prior == null ? buildAndGuardWaitingResultPayload(row, entry, null, null)
                    : applyDisclosureAndApprovalNote(row, entry, prior, null, null);
        } catch (RuntimeException unavailable) {
            // 清理时无法重建权限，仍须闭合原调用且不能披露内容。
            return JournalResultPayload.errorText(InteractionErrorCodes.DISCLOSURE_DENIED);
        }
    }

    private JournalResultPayload buildAndGuardWaitingResultPayload(
            InteractionRecord interaction,
            JournalEntry entry,
            ResolvedToolCatalog toolCatalog,
            EffectiveRunConfig batchRunConfig
    ) {
        ToolResult raw;
        if (interaction.state() == InteractionState.ANSWERED) {
            if (interaction.kind() == InteractionKind.USER) {
                raw = ToolResult.ok(interaction.resultJson() != null ? interaction.resultJson() : "{}");
            } else {
                InteractionCodec.DecodedExternalResult decoded =
                        InteractionCodec.decodeExternalResult(interaction.resultJson());
                raw = decoded.isError() ? ToolResult.error(decoded.content()) : ToolResult.ok(decoded.content());
            }
        } else if (interaction.state() == InteractionState.EXPIRED) {
            raw = ToolResult.error(InteractionErrorCodes.TIMEOUT
                    + ": Interaction expired before a response was received");
        } else if (interaction.state() == InteractionState.FAILED) {
            if (interaction.resultJson() != null && !interaction.resultJson().isBlank()) {
                try {
                    InteractionCodec.DecodedExternalResult decoded =
                            InteractionCodec.decodeExternalResult(interaction.resultJson());
                    raw = ToolResult.error(decoded.content());
                } catch (Exception ignored) {
                    raw = ToolResult.error(nonBlank(interaction.reasonCode(), "Interaction failed"));
                }
            } else {
                raw = ToolResult.error(nonBlank(interaction.reasonCode(), "Interaction failed"));
            }
        } else {
            raw = ToolResult.error("Interaction cancelled");
        }
        JournalResultPayload payload = JournalResultPayload.fromToolResult(raw, null);
        return applyDisclosureAndApprovalNote(interaction, entry, payload, toolCatalog, batchRunConfig);
    }

    boolean permitsInteraction(TurnRecord record, Principal owner, RunOptions options,
                               InteractionRecord row, JournalEntry entry, ApprovalStore approvals,
                               ToolArgumentPolicyObserver.Stage stage) {
        String id = record.sessionId();
        if (row.activeProfileId() != null && runtime.profile(row.activeProfileId()).isEmpty()) return false;
        RunWindowState window = RunWindowState.load(runtime.sessionStore(), id, () -> 0L);
        EffectiveRunConfig config = buildEffectiveRunConfig(id, owner, record, record.checkpoint(), options, window);
        AgentProfile profile = ProfileResolver.resolveActiveProfile(runtime, row.activeProfileId());
        if (profile != null) config = config.withOverrides(config.modelBindingSupplier(),
                ProfileResolver.resolvePolicyStateSupplier(profile, config));
        var binding = profile == null ? config.modelBindingSupplier().get()
                : ProfileResolver.resolveModelBinding(runtime, profile, config, owner, config.sessionModelBindingSupplier().get());
        var attrs = ToolInvocationRunner.buildResolutionAttributes(
                Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, record.source()), config.toolAttributes());
        var state = window.projection().state();
        var context = new ToolResolutionContext(id, owner, binding.model(), state, attrs);
        return permitted(record, owner, row, entry, approvals,
                ResolvedToolCatalog.resolve(runtime, profile, config, context, true), config, state, stage);
    }

    private boolean permitted(TurnRecord record, Principal owner, InteractionRecord row, JournalEntry entry,
                              ApprovalStore approvals, ResolvedToolCatalog catalog, EffectiveRunConfig config,
                              Map<String, Map<String, Object>> state,
                              ToolArgumentPolicyObserver.Stage stage) {
        String id = record.sessionId();
        if (!runtime.sessionStore().getHeader(id).map(h -> runtime.sessionAccessPolicy().permits(h, owner)).orElse(false)
                || !row.executionIncarnation().equals(record.executionIncarnation())
                || !(catalog.get(entry.toolName()) instanceof InteractionTool it)
                || it.kind() != row.kind() || !Objects.equals(row.adapterId(), it.adapterId() == null ? null : it.adapterId().trim())) {
            return false;
        }
        PermissionPolicy policy = AgentLoop.effectivePolicyState(runtime, config.policyStateSupplier()).policy();
        boolean controlled = policy.matchesArgumentPolicy(entry.toolName());
        if (!controlled) {
            var decision = ToolInvocationRunner.evaluatePermission(policy, it);
            if (decision != PermissionPolicy.Decision.REQUIRE_APPROVAL) return decision == PermissionPolicy.Decision.ALLOW;
            String fingerprint = policy.fingerprint();
            if (entry.approvalId() != null && fingerprint.equals(row.policyFingerprint())
                    && approvals.getDecision(id, entry.approvalId()).filter(a ->
                    a.decisionKind() == ApprovalDecisionKind.APPROVED && a.appliedEntryId() != null
                            && record.turnId().equals(a.turnId())).isPresent()) return true;
            return runtime.sessionStore().loadHead(id).map(h -> h.snapshot().approvedToolsByPolicy().get(fingerprint))
                    .map(g -> g.contains(entry.toolName()) || g.contains("*")).orElse(false);
        }

        // RFC-034 §4: Controlled interactions strictly re-verify canonical args + digest, policy fingerprint,
        // and one-shot applied approval matching this exact invocation. No session grant fallback.
        ArgPolicyMetadata.FrozenArgsSnapshot snapshot;
        try {
            if (entry.effectiveArgumentsJson() == null || entry.effectiveArgumentsJson().isBlank()) {
                throw new IllegalArgumentException("Missing effectiveArgumentsJson");
            }
            snapshot = ArgPolicyMetadata.canonicalizeAndSnapshotFromJson(entry.effectiveArgumentsJson());
        } catch (Exception ex) {
            runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY, stage,
                    ToolArgumentPolicyObserver.Reason.NON_SERIALIZABLE_ARGS, null, 0L);
            return false;
        }
        if (!snapshot.digest().equals(entry.effectiveArgsDigest())) {
            runtime.observeArgumentPolicy(PermissionPolicy.Decision.DENY, stage,
                    ToolArgumentPolicyObserver.Reason.CONTEXT_MISMATCH, null, 0L);
            return false;
        }
        ToolArgumentRequest req = new ToolArgumentRequest(
                entry.toolName(), snapshot.frozenArgs(), owner, id, record.turnId(),
                row.activeProfileId(), it.readOnly(), state);
        PermissionPolicy.ArgumentEvaluation eval =
                ToolInvocationRunner.evaluatePermissionWithArguments(policy, it, req);
        runtime.observeArgumentPolicy(eval.decision(), stage,
                ToolInvocationRunner.reasonFor(eval), eval.ruleId(), eval.durationNanos());
        if (eval.decision() == PermissionPolicy.Decision.DENY) {
            return false;
        }
        if (eval.decision() == PermissionPolicy.Decision.ALLOW) {
            return true;
        }
        String fingerprint = policy.fingerprint();
        if (entry.approvalId() == null || !fingerprint.equals(row.policyFingerprint())) {
            return false;
        }
        Optional<DurableApprovalRecord> approvalOpt = approvals.getDecision(id, entry.approvalId());
        if (approvalOpt.isEmpty()) {
            return false;
        }
        DurableApprovalRecord a = approvalOpt.get();
        if (a.decisionKind() != ApprovalDecisionKind.APPROVED
                || a.appliedEntryId() == null
                || !record.turnId().equals(a.turnId())
                || !fingerprint.equals(a.policyFingerprint())) {
            return false;
        }
        if (a.modifiedArgumentsJson() != null) {
            try {
                ArgPolicyMetadata.FrozenArgsSnapshot modSnap =
                        ArgPolicyMetadata.canonicalizeAndSnapshotFromJson(a.modifiedArgumentsJson());
                if (!modSnap.digest().equals(entry.effectiveArgsDigest())) {
                    return false;
                }
            } catch (Exception ex) {
                return false;
            }
        }
        return true;
    }

    private JournalResultPayload applyDisclosureAndApprovalNote(
            InteractionRecord interaction,
            JournalEntry entry,
            JournalResultPayload basePayload,
            ResolvedToolCatalog toolCatalog,
            EffectiveRunConfig batchRunConfig
    ) {
        JournalResultPayload effective = basePayload;
        boolean allowed = toolCatalog == null
                ? permitsInteraction(turn, req.principal(), req.cleanupOptions() == null ? req.runOptions() : req.cleanupOptions().get(),
                        interaction, entry, approvalStore, ToolArgumentPolicyObserver.Stage.INTERACTION_DISCLOSURE)
                : permitted(turn, req.principal(), interaction, entry, approvalStore, toolCatalog, batchRunConfig,
                        windowState.projection().state(), ToolArgumentPolicyObserver.Stage.INTERACTION_DISCLOSURE);
        if (!allowed) return JournalResultPayload.errorText(InteractionErrorCodes.DISCLOSURE_DENIED);
        var decision = runtime.interactionConfig().resultDisclosurePolicy().evaluate(req.principal(),
                new InteractionResultDisclosurePolicy.DisclosureContext(sessionId, turnId, interaction.interactionId(),
                        interaction.kind(), entry.toolName(), interaction.adapterId(), effective.isError()));
        if (decision == null || !decision.allowed()) {
            return JournalResultPayload.errorText(InteractionErrorCodes.DISCLOSURE_DENIED);
        }
        // RFC-033 §3.2: Enforce 64 KiB compact text bound before W3 (no auto offload)
        int totalBytes = 0;
        for (ContentBlock block : effective.content()) {
            if (block instanceof ContentBlock.TextBlock tb && tb.text() != null) {
                totalBytes += tb.text().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            }
        }
        if (totalBytes > InteractionCodec.MAX_ANSWER_BYTES) {
            effective = JournalResultPayload.errorText(
                    InteractionErrorCodes.PAYLOAD_TOO_LARGE + ": Interaction result exceeded 64 KiB limit");
        }
        // RFC-033 §4.3: Restore approval modifiedArgumentsJson note & approvalModification from ApprovalStore!
        String modNote = effective.approvalModification();
        if (modNote == null && entry.approvalId() != null) {
            Optional<DurableApprovalRecord> ar = approvalStore.getDecision(sessionId, entry.approvalId());
            if (ar.isPresent() && ar.get().modifiedArgumentsJson() != null
                    && !ar.get().modifiedArgumentsJson().isBlank()) {
                modNote = ar.get().modifiedArgumentsJson();
            }
        }
        if (modNote != null && effective.approvalModification() == null) {
            List<ContentBlock> updatedBlocks = new ArrayList<>(effective.content().size() + 1);
            updatedBlocks.add(new ContentBlock.TextBlock("[Approved with user-modified arguments: " + modNote + "]"));
            updatedBlocks.addAll(effective.content());
            effective = new JournalResultPayload(
                    effective.version(), updatedBlocks, effective.isError(), effective.stateNamespace(),
                    effective.stateDelta(), effective.details(), modNote, effective.skippedReason());
        }
        return effective;
    }

    private AttemptExit suspendUnknown(UnknownEffectInfo info) {
        // V5 的批次与审批退出共用暂停配额摘要，实际暂停类型由 outcome 区分。
        quotaTerminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
        var id = info.invocationId();
        AgentLoop.emit(emitter, new AgentEvent.TurnSuspendedUnknownEffect(sessionId, turnId,
                id.assistantMessageEntryId(), id.toolCallId(), info.toolName(), info.durableIdempotencyKey(), Instant.now()));
        var paused = cp.toBuilder().activeAssistantEntryId(id.assistantMessageEntryId()).activeApprovalId(null)
                .unknownToolCallId(id.toolCallId()).phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING).build();
        return new AttemptExit(ExecutionOutcome.suspendedUnknownEffect(paused, info));
    }

    private static ContinuationCheckpoint restoreCommittedHandoff(ContinuationCheckpoint cp,
                                                                   List<SessionEntry> afterAssistant,
                                                                   SessionEntry.ProfileChangeEntry change,
                                                                   Message.ToolMessage batch) {
        if (change == null || change.profileId() == null || !afterAssistant.contains(change)) {
            return cp;
        }
        String target = change.profileId();
        Integer recordedCount = null;
        if (batch.metadata().get("toolDetails") instanceof Map<?, ?> details) {
            for (var result : batch.toolResults()) {
                if (!result.isError() && details.get(result.toolCallId()) instanceof Map<?, ?> handoff
                        && target.equals(handoff.get("toProfile"))
                        && handoff.get("handoffCount") instanceof Number count) {
                    recordedCount = count.intValue();
                    break;
                }
            }
        }
        int nextCount;
        if (recordedCount != null) {
            nextCount = Math.max(cp.handoffCount(), recordedCount);
        } else if (target.equals(cp.activeHandoffTargetProfileId())) {
            nextCount = cp.handoffCount();
        } else {
            nextCount = cp.handoffCount() + 1;
        }
        return cp.toBuilder()
                .activeProfileId(target)
                .activeHandoffTargetProfileId(target)
                .handoffCount(nextCount)
                .build();
    }

    private static BatchFacts emptyBatch() {
        return new BatchFacts(List.of(), new Message.ToolMessage(List.of(), Map.of()), 0, false, null);
    }

    private Exit recoverToolRouting(TurnFrame frame) {
        acknowledge(collectCommittedCommandIds());
        if (frame.batch != null) return null;

        var snap = windowState.snapshotBranchAndProjection();
        var assistant = findAssistantEntry(snap.branch(), cp.activeAssistantEntryId(), turnId, incarnation);
        var suffix = entriesAfter(snap.branch(), assistant != null ? assistant.id() : cp.lastCommittedEntryId());
        var decision = committedGuardrailBlock(suffix, turn, cp.toBuilder());
        if (decision != null) return blocked(decision);
        var entry = findTaggedMessage(suffix, turnId, incarnation, KIND_TOOL_BATCH);
        if (assistant == null || !(assistant.message() instanceof Message.AssistantMessage am)
                || entry == null || !(entry.message() instanceof Message.ToolMessage batch)) {
            frame.batch = emptyBatch();
            return null;
        }
        cp = restoreCommittedHandoff(cp, suffix, snap.projection().activeProfile(), batch);
        frame.reply = new Reply(assistant.id(), am, am.stopReason(), false);
        frame.batch = new BatchFacts(am.toolCalls(), batch, 0,
                findTaggedMessage(suffix, turnId, incarnation, KIND_STEER) != null, cp.activeHandoffTargetProfileId());
        return null;
    }

    @Override
    public ResolvedToolCatalog endTurnCatalog(TurnFrame frame) {
        Principal principal = req.principal();
        SessionProjection projection = frame.window.projection();
        AgentProfile activeProfile = ProfileResolver.resolveActiveProfile(runtime, cp.activeProfileId());
        AgentSession.ModelBinding binding = activeProfile != null
                ? ProfileResolver.resolveModelBinding(
                        runtime, activeProfile, runConfig, principal,
                        runConfig.sessionModelBindingSupplier().get())
                : runConfig.modelBindingSupplier().get();
        Map<String, Object> attrs = ToolInvocationRunner.buildResolutionAttributes(
                Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, turn.source()), runConfig.toolAttributes());
        return ResolvedToolCatalog.resolve(
                runtime, activeProfile, runConfig,
                new ToolResolutionContext(sessionId, principal,
                        binding != null ? binding.model() : null, projection.state(), attrs),
                interactionsAllowed());
    }

    private Exit recoverApproval(TurnFrame frame) {
        var snap = windowState.snapshotBranchAndProjection();
        var branch = snap.branch();
        var pending = snap.projection().activePendingApproval()
                .filter(p -> matchesPendingApprovalForTurn(p, turnId, incarnation))
                .orElseGet(() -> findPendingApprovalById(branch, cp.activeApprovalId(), turnId, incarnation));
        if (pending == null && cp.phase() == ContinuationPhase.APPROVAL_DECISION_READY) {
            return clearStaleApproval();
        }
        String id = pending != null ? pending.approvalId() : cp.activeApprovalId();
        var record = id == null ? null : approvalStore.getDecision(sessionId, id)
                .filter(d -> turnId.equals(d.turnId())).orElse(null);
        if (record == null) {
            if (pending == null || id.equals(cp.activeApprovalId())) {
                quotaTerminationReason = RunTerminationReason.SUSPENDED_WAITING_APPROVAL;
                return new AttemptExit(ExecutionOutcome.suspendedApproval(
                        cp.toBuilder().phase(ContinuationPhase.APPROVAL_PENDING).build(), null));
            }
            return new Waiting(new PendingApprovalInfo(id, turnId, pending.pendingToolCallId(),
                    pending.pendingToolName(), pending.pendingToolArgumentsJson(), pending.reason()), pending.id());
        }
        if (record.decisionKind() == ApprovalDecisionKind.CANCELLED) {
            persistCheckpoint(cp.toBuilder().activeApprovalId(id).phase(ContinuationPhase.CANCEL_CLEANUP_PENDING).build());
            return cleanup();
        }
        if (cp.phase() != ContinuationPhase.APPROVAL_DECISION_READY || !id.equals(cp.activeApprovalId())) {
            persistCheckpoint(cp.toBuilder().activeApprovalId(id)
                    .lastCommittedEntryId(pending == null ? cp.lastCommittedEntryId() : pending.id())
                    .phase(ContinuationPhase.APPROVAL_DECISION_READY).build());
            AttemptExit early = checkBoundary();
            if (early != null) return early;
        }
        return pending == null ? clearStaleApproval() : applyDecision(frame, snap, pending, record);
    }

    private Exit clearStaleApproval() {
        persistCheckpoint(cp.toBuilder().activeApprovalId(null).phase(ContinuationPhase.EXECUTE_TOOLS_PENDING).build());
        return null;
    }

    private Exit applyDecision(TurnFrame frame, RunWindowState.Snapshot snap,
                               SessionEntry.PendingApprovalEntry pending, DurableApprovalRecord approvalRecord) {
        var branch = snap.branch();
        var projection = snap.projection();
        ApprovalDecision decision = approvalRecord.toApprovalDecision().orElseThrow();
        String asstEntryId = pending.assistantMessageEntryId() != null
                ? pending.assistantMessageEntryId()
                : cp.activeAssistantEntryId();
        ToolInvocationId approvedInvId = new ToolInvocationId(turnId, asstEntryId, pending.pendingToolCallId());

        var existing = journal.get(approvedInvId).orElse(null);
        if (existing != null && (existing.status().isMemoizedResult() || existing.status().isBlockingUnknown())) {
            String lastId = ensureApprovalResolvedIdempotently(pending, approvalRecord);
            var policy = existing.recoveryPolicySnapshot();
            if (existing.status().isMemoizedResult() || policy != ToolRecoveryPolicy.AUTO_RETRY) {
                if (existing.status() == JournalEntryStatus.DISPATCHED) {
                    journal.markUnknown(sessionId, ownership, approvedInvId, req.nowSupplier().get());
                }
                var next = cp.toBuilder().activeApprovalId(null).activeAssistantEntryId(asstEntryId);
                if (lastId != null) next.lastCommittedEntryId(lastId);
                if (existing.status().isBlockingUnknown() && policy == ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION) {
                    cp = next.build();
                    return suspendUnknown(UnknownEffectInfo.fromJournalEntry(sessionId, journal.get(approvedInvId).orElse(existing)));
                }
                persistCheckpoint(next.phase(ContinuationPhase.EXECUTE_TOOLS_PENDING).build());
                return null;
            }
        }

        boolean isRetryApproved = existing != null && existing.status() == JournalEntryStatus.RETRY_APPROVED;
        List<ContentBlock.ToolCallBlock> allOriginalCalls = ApprovalCheckpointRecovery.resolveOriginalToolCalls(branch, pending);
        boolean interactionsAllowed = interactionsAllowed();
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
                incarnation,
                interactionsAllowed,
                cp.activeProfileId()
        );

        long policyGen = AgentLoop.effectivePolicyState(runtime, runConfig.policyStateSupplier()).generation();
        StepProjectionSnapshot stepSnapshot = StepProjectionSnapshot.from(projection, policyGen);

        try {
            ApprovalCheckpointRecovery.ResumedPendingContext resumed = loop.approvalRecovery.executeResumedPendingTool(
                    turnId,
                    windowState,
                    branch,
                    stepSnapshot,
                    pending,
                    decision,
                    runConfig,
                    frame.controller,
                    fencingToken,
                    Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, turn.source()),
                    emitter,
                    cp.activeProfileId(),
                    cp.handoffCount(),
                    durableCtx,
                    approvalStore
            );
            var updated = windowState.snapshotBranchAndProjection().branch();
            String latestLeaf = updated.isEmpty() ? cp.lastCommittedEntryId() : updated.get(updated.size() - 1).id();

            if (resumed.suspendedInteraction() != null) {
                cp = cp.toBuilder()
                        .activeApprovalId(null)
                        .activeAssistantEntryId(asstEntryId)
                        .lastCommittedEntryId(latestLeaf)
                        .phase(ContinuationPhase.EXECUTE_TOOLS_PENDING)
                        .build();
                return suspendInteraction(asstEntryId, resumed.suspendedInteraction());
            }

            ContinuationCheckpoint.Builder nextCp = cp.toBuilder()
                    .activeApprovalId(null)
                    .activeAssistantEntryId(asstEntryId)
                    .lastCommittedEntryId(latestLeaf)
                    .phase(ContinuationPhase.EXECUTE_TOOLS_PENDING);
            if (resumed.handoffTargetProfileId() != null) {
                nextCp.activeProfileId(resumed.handoffTargetProfileId())
                        .handoffCount(resumed.handoffCount())
                        .activeHandoffTargetProfileId(resumed.handoffTargetProfileId());
            }
            persistCheckpoint(nextCp.build());
            return null;
        } catch (ToolUnknownEffectException unknown) {
            return suspendUnknown(unknown.unknownEffect());
        }
    }

    private String ensureApprovalResolvedIdempotently(SessionEntry.PendingApprovalEntry pending,
                                                      DurableApprovalRecord approvalRecord) {
        SessionProjection proj = windowState.projection();
        Optional<SessionEntry.PendingApprovalEntry> active = proj.activePendingApproval();
        if (active.isEmpty() || !pending.approvalId().equals(active.get().approvalId())) {
            return null;
        }
        SessionEntry resolvedEntry = loop.approvalRecovery.appendPendingApprovalTransition(
                windowState, pending, SessionEntry.PendingApprovalEntry.STATUS_RESOLVED, fencingToken);
        approvalStore.markApplied(pending.approvalId(), resolvedEntry.id());
        if (!ArgPolicyMetadata.isControlled(pending.metadata())
                && DurableApprovalRecord.GRANT_SESSION.equalsIgnoreCase(approvalRecord.grantScope())
                && approvalRecord.decisionKind() == ApprovalDecisionKind.APPROVED) {
            AgentProfile profile = ProfileResolver.resolveActiveProfile(runtime, cp.activeProfileId());
            AgentSession.PolicyState policyState = AgentLoop.effectivePolicyState(runtime,
                    ProfileResolver.resolvePolicyStateSupplier(profile, runConfig));
            if (!policyState.perRunOverride() && !policyState.policy().matchesArgumentPolicy(pending.pendingToolName())) {
                SessionEntry grantEntry = windowState.appendFenced(fencingToken, parentId ->
                        new SessionEntry.ApprovalGrantEntry(
                                UUID.randomUUID().toString(), parentId, Instant.now(),
                                pending.pendingToolName(), policyState.policy().fingerprint(), false));
                return grantEntry.id();
            }
        }
        return resolvedEntry.id();
    }

    private Exit recoverUnknown() {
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
                    return new AttemptExit(ExecutionOutcome.suspendedUnknownEffect(parked, uei));
                }
            }
        }
        persistCheckpoint(cp.toBuilder().unknownToolCallId(null).phase(ContinuationPhase.EXECUTE_TOOLS_PENDING).build());
        return null;
    }

    private ContinuationCheckpoint ensureBlockedHistory() {
        var branch = windowState.snapshotBranchAndProjection().branch();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(META_TURN_ID, turnId);
        metadata.put(META_EXECUTION_INCARNATION, incarnation);
        if (!cp.blockedCommandIds().isEmpty()) metadata.put(META_CONSUMED_COMMAND_IDS, cp.blockedCommandIds());
        String lastId = cp.lastCommittedEntryId();
        if (cp.guardrailDecision() == GuardrailDecision.BLOCK_REDACTED) {
            SessionEntry redacted = findTaggedMessage(branch, turnId, incarnation, KIND_GUARDRAIL_REDACTED_USER);
            if (redacted == null) {
                String code = cp.pendingErrorCode() == null ? "BLOCKED" : cp.pendingErrorCode();
                var tags = new LinkedHashMap<>(metadata);
                tags.put(META_KIND, KIND_GUARDRAIL_REDACTED_USER);
                tags.put("guardrailRedacted", true);
                tags.put("guardrailCode", code);
                redacted = appendFencedMessage(Message.UserMessage.of("[REDACTED BY INPUT GUARDRAIL: " + code + "]", tags));
            }
            lastId = redacted.id();
        }
        if (cp.pendingFinalOutputText() != null && !cp.pendingFinalOutputText().isEmpty()) {
            SessionEntry refusal = findTaggedMessage(branch, turnId, incarnation, KIND_GUARDRAIL_REFUSAL);
            if (refusal == null) {
                metadata.put(META_KIND, KIND_GUARDRAIL_REFUSAL);
                metadata.put("guardrailBlocked", true);
                if (cp.pendingErrorCode() != null) metadata.put("guardrailCode", cp.pendingErrorCode());
                if (cp.pendingErrorMessage() != null) metadata.put("guardrailReason", cp.pendingErrorMessage());
                refusal = appendFencedMessage(new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock(cp.pendingFinalOutputText())),
                        StopReason.END_TURN, TokenUsage.ZERO, metadata));
            }
            lastId = refusal.id();
        }
        return cp.toBuilder().lastCommittedEntryId(lastId).build();
    }

    private AttemptExit finish() {
        AttemptExit early = checkBoundary();
        if (early != null) return early;
        if (cp.guardrailDecision() == GuardrailDecision.BLOCK_REDACTED
                || cp.guardrailDecision() == GuardrailDecision.BLOCK_REFUSAL) {
            cp = ensureBlockedHistory();
        }

        runtime.controlPlane().cancelTargetedForTurn(sessionId, turnId, turn.executionIncarnation());

        RunTerminationReason termReason = cp.pendingTerminationReason() != null
                ? cp.pendingTerminationReason() : RunTerminationReason.COMPLETED;
        String finalText = cp.pendingFinalOutputText();
        Message.AssistantMessage lastAssistant = findLatestAssistantMessageForTurn(
                windowState, turnId, turn.executionIncarnation());
        if (finalText == null && lastAssistant != null && termReason != RunTerminationReason.GUARDRAIL_BLOCKED) {
            finalText = lastAssistant.plainText();
        }
        TokenUsage totalUsage = checkpointUsage(cp);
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
        return new AttemptExit(ExecutionOutcome.completed(terminalCp, termReason, finalText));
    }

    private ExecutionOutcome startCleanup(ContinuationCheckpoint next) {
        try {
            persistCheckpoint(next);
        } catch (StaleTurnOwnershipException | StaleSessionWriteException lost) {
            return ExecutionOutcome.leaseLost(lost.getMessage());
        } catch (Throwable failure) {
            return handleCleanupFailure(next, failure, next.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING);
        }
        return cleanup().outcome();
    }

    private AttemptExit cleanup() {
        AttemptExit stop = checkNonCancelAbortOrYield();
        if (stop != null) return stop;
        boolean isCancel = cp.phase() == ContinuationPhase.CANCEL_CLEANUP_PENDING;
        quotaTerminationReason = isCancel ? RunTerminationReason.ABORTED : RunTerminationReason.ERROR;
        try {
            return new AttemptExit(executeCleanupPending(isCancel));
        } catch (StaleTurnOwnershipException | StaleSessionWriteException lost) {
            return new AttemptExit(ExecutionOutcome.leaseLost(lost.getMessage()));
        } catch (Throwable failure) {
            return new AttemptExit(handleCleanupFailure(cp, failure, isCancel));
        }
    }

    private static boolean isInconsistentInteraction(Throwable failure) {
        return failure instanceof dev.openhusky.core.durable.DurableException e
                && InteractionErrorCodes.STORAGE_INCONSISTENT.equals(e.errorCode());
    }

    private static ExecutionOutcome quarantineInteraction(ContinuationCheckpoint cp) {
        String reason = "WAITING invocation has no matching resolved interaction";
        return ExecutionOutcome.sessionQuarantined(cp, reason, InteractionErrorCodes.STORAGE_INCONSISTENT, reason);
    }

    private ExecutionOutcome handleCleanupFailure(ContinuationCheckpoint cp, Throwable cleanupEx, boolean isCancel) {
        if (isInconsistentInteraction(cleanupEx)) return quarantineInteraction(cp);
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
            LOG.debug("Durable turn '{}' cleanup attempt {}/{} failed ({}): preserving {} and requeueing under reserved head",
                    turn.turnId(), nextCleanupAttempt, req.maxCleanupAttempts(),
                    sanitized.errorCode(), cleanupPhase);
            return ExecutionOutcome.failedTransient(
                    updatedCp,
                    updatedCp.pendingErrorCode(),
                    updatedCp.pendingErrorMessage(),
                    extractRetryAfter(cleanupEx));
        }

        String quarantineReason = "Durable turn '" + turn.turnId() + "' failed cleanup ("
                + cleanupPhase + ") after " + nextCleanupAttempt + " attempt(s): " + sanitized.errorCode();
        LOG.error("Quarantining session '{}' after durable turn '{}' exhausted cleanup retries ({}/{}): {}",
                turn.sessionId(), turn.turnId(), nextCleanupAttempt, req.maxCleanupAttempts(), sanitized.errorCode());
        return ExecutionOutcome.sessionQuarantined(
                updatedCp,
                quarantineReason,
                "CLEANUP_FAILED_QUARANTINED",
                sanitized.errorMessage());
    }

    private ExecutionOutcome executeCleanupPending(boolean isCancel) {
        String cleanupLabel = isCancel ? "cancelled" : "failed";

        RunWindowState.Snapshot snap = windowState.snapshotBranchAndProjection();
        List<SessionEntry> branch = snap.branch();
        SessionProjection projection = snap.projection();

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
            AgentLoop.emit(emitter, new AgentEvent.ApprovalResolved(
                    sessionId, turnId, pending.approvalId(), pending.pendingToolName(),
                    false, "Turn " + cleanupLabel, false, null, Instant.now()));
            snap = windowState.snapshotBranchAndProjection();
            branch = snap.branch();
        }

        SessionEntry.MessageEntry unclosedAsst = findUnclosedAssistantToolCallForTurn(
                branch, turnId, incarnation, cp.activeAssistantEntryId());
        if (unclosedAsst != null && unclosedAsst.message() instanceof Message.AssistantMessage am) {
            String discoveredAsstId = unclosedAsst.id();

            List<SessionEntry.StatePatchEntry> flushed = journal.flushPendingReconciledStatePatches(
                    sessionId, ownership, turnId, discoveredAsstId, req.nowSupplier().get());
            for (SessionEntry.StatePatchEntry patch : flushed) {
                windowState.recordExternallyCommittedEntry(patch);
                cp = cp.toBuilder().lastCommittedEntryId(patch.id()).build();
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
                if (st.isMemoizedResult()) {
                    JournalResultPayload payload = entry.resultPayload() != null
                            ? entry.resultPayload()
                            : (st == JournalEntryStatus.FAILED
                                    ? JournalResultPayload.errorText("Tool failed")
                                    : JournalResultPayload.okText(""));
                    if (interactionsAllowed()) {
                        var row = req.turnStore().findInteractionByInvocation(entry.invocationId());
                        if (row.isPresent()) payload = guardedCleanupPayload(row.get(), entry, payload);
                    }
                    orderedResults.add(new ContentBlock.ToolResultBlock(
                            call.id(), call.name(), payload.content(), payload.isError()));
                    if (!payload.details().isEmpty()) {
                        detailsByCallId.put(call.id(), payload.details());
                    }
                    if (payload.approvalModification() != null) {
                        approvalModsByCallId.put(call.id(), payload.approvalModification());
                    }
                } else if (st == JournalEntryStatus.WAITING) {
                    if (req.turnStore().supportsInteractions() && journal.supportsInteractions()) {
                        Optional<InteractionRecord> interOpt =
                                req.turnStore().findInteractionByInvocation(entry.invocationId());
                        if (interOpt.isPresent() && incarnation.equals(interOpt.get().executionIncarnation())) {
                            InteractionRecord inter = interOpt.get();
                            if (inter.state() == InteractionState.UNCERTAIN) {
                                journal.markWaitingUnknown(sessionId, ownership, entry.invocationId(), req.nowSupplier().get());
                                Map<String, Object> det = new LinkedHashMap<>();
                                det.put("openhusky.uncertainEffect", Boolean.TRUE);
                                det.put("durableIdempotencyKey", entry.durableIdempotencyKey());
                                detailsByCallId.put(call.id(), Collections.unmodifiableMap(det));
                                orderedResults.add(ContentBlock.ToolResultBlock.text(
                                        call.id(), call.name(),
                                        "External interaction expired with uncertain side effect before turn was "
                                                + cleanupLabel + " (idempotencyKey=" + entry.durableIdempotencyKey() + ").",
                                        true));
                                continue;
                            }
                            if (inter.state() == InteractionState.ANSWERED || inter.state() == InteractionState.FAILED) {
                                JournalResultPayload payload = guardedCleanupPayload(inter, entry, null);
                                JournalEntryStatus termSt = payload.isError()
                                        ? JournalEntryStatus.FAILED : JournalEntryStatus.COMPLETED;
                                journal.completeWaitingAtomic(sessionId, ownership, entry.invocationId(),
                                        termSt, payload, req.nowSupplier().get());
                                orderedResults.add(new ContentBlock.ToolResultBlock(
                                        call.id(), call.name(), payload.content(), payload.isError()));
                                if (!payload.details().isEmpty()) {
                                    detailsByCallId.put(call.id(), payload.details());
                                }
                                continue;
                            }
                            boolean mayContinue = inter.kind() == InteractionKind.EXTERNAL && inter.hasAttemptedDispatch();
                            String msg = mayContinue
                                    ? "Turn " + cleanupLabel + " while external job was in flight; external action may continue (idempotencyKey="
                                            + entry.durableIdempotencyKey() + ")."
                                    : "Turn " + cleanupLabel + " while waiting for interaction response.";
                            Map<String, Object> det = new LinkedHashMap<>();
                            if (mayContinue) {
                                det.put("openhusky.externalMayContinue", Boolean.TRUE);
                                det.put("durableIdempotencyKey", entry.durableIdempotencyKey());
                                detailsByCallId.put(call.id(), Collections.unmodifiableMap(det));
                            }
                            JournalResultPayload errPayload = JournalResultPayload.fromToolResult(
                                    ToolResult.error(msg, det), null);
                            if (inter.state().isResolved()) {
                                journal.completeWaitingAtomic(sessionId, ownership, entry.invocationId(),
                                        JournalEntryStatus.FAILED, errPayload, req.nowSupplier().get());
                            }
                            orderedResults.add(ContentBlock.ToolResultBlock.text(call.id(), call.name(), msg, true));
                            continue;
                        }
                    }
                    throw new dev.openhusky.core.durable.DurableException(
                            InteractionErrorCodes.STORAGE_INCONSISTENT, "Missing interaction during cleanup");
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
            SessionEntry cleanupToolEntry = appendFencedMessage(new Message.ToolMessage(List.copyOf(orderedResults), cleanupMeta));
            cp = cp.toBuilder().lastCommittedEntryId(cleanupToolEntry.id()).build();
        }

        runtime.controlPlane().cancelTargetedForTurn(sessionId, turnId, turn.executionIncarnation());

        TokenUsage totalUsage = checkpointUsage(cp);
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
            return ExecutionOutcome.cancelled(
                    terminalCp, nonBlank(turn.cancelReason(), "Cancelled"));
        }

        String errorCode = nonBlank(cp.pendingErrorCode(), "DURABLE_TURN_FAILED");
        String sanitizedPending = DurableErrorSanitizer.sanitizeMessage(cp.pendingErrorMessage());
        String errorMessage = nonBlank(sanitizedPending, "Durable turn failed");
        AgentLoop.emit(emitter, new AgentEvent.RunError(sessionId, turnId, errorMessage, null, Instant.now()));
        AgentLoop.emit(emitter, new AgentEvent.RunFinished(
                sessionId, turnId, StopReason.ERROR, RunTerminationReason.ERROR,
                totalUsage, durationMs, null, Instant.now()));
        return ExecutionOutcome.failedPermanent(terminalCp, errorCode, errorMessage);
    }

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
                    .agentId(runtime.agentId())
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

    private static TokenUsage checkpointUsage(ContinuationCheckpoint cp) {
        return new TokenUsage((int) Math.min(Integer.MAX_VALUE, cp.inputTokens()),
                (int) Math.min(Integer.MAX_VALUE, cp.outputTokens()), 0, 0);
    }

    private SessionEntry appendFencedMessage(Message msg) {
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
        if (!turnId.equals(pending.runId())) {
            return false;
        }
        return incarnation.equals(pending.metadata().get(META_EXECUTION_INCARNATION));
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
                Map<String, Object> meta = me.message().metadata();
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
                Map<String, Object> meta = me.message().metadata();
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
                Map<String, Object> meta = me.message().metadata();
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

    // 已保存的助手锚点可指向缺少实例标签的旧消息。无锚点时必须同时匹配轮次和实例。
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
                return null;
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

    private Set<String> collectCommittedCommandIds() {
        Set<String> ids = new LinkedHashSet<>();
        for (var entry : windowState.snapshotBranchAndProjection().branch()) {
            if (entry instanceof SessionEntry.MessageEntry me
                    && matchesTurnIncarnation(me.message().metadata(), turnId, incarnation)) {
                ControlPlaneBridge.addConsumedCommandIds(me.message().metadata(), ids);
            }
        }
        return ids;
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

    private Instant effectiveInstant() {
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

}
