package dev.openhusky.core.runtime;

import dev.openhusky.ai.error.AuthException;
import dev.openhusky.ai.error.LlmException;
import dev.openhusky.ai.error.RateLimitException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.session.SessionHead;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

final class WakeupDispatcher {

    private static final Logger LOG = LoggerFactory.getLogger(AgentRuntime.class);

    private final AgentRuntime runtime;
    private final RuntimeEvents events;
    private final RunControlPlane controlPlane;

    WakeupDispatcher(AgentRuntime runtime, RuntimeEvents events) {
        this.runtime = runtime;
        this.events = events;
        this.controlPlane = runtime.controlPlane();
    }

    DeliverySubmission submitInject(String sessionId,
                                    Principal principal,
                                    RunControlPlane.Command.Inject inject,
                                    boolean wakeOnIdle) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(inject, "inject");
        if (!sessionId.equals(inject.sessionId())) {
            throw new IllegalArgumentException(
                    "Inject command sessionId '" + inject.sessionId() + "' does not match target '" + sessionId + "'");
        }
        if (runtime.sessionStore().getHeader(sessionId).isEmpty()) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(WakeupOutcome.skippedSessionDeleted()));
        }
        if (wakeOnIdle) {
            runtime.rejectIfDurableOrQuarantined(sessionId);
        }
        if (wakeOnIdle && runtime.isShuttingDown()) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(
                    WakeupOutcome.failedTransient("AgentRuntime is shutting down")));
        }

        Principal effectivePrincipal = principal != null ? principal : Principal.anonymous();
        boolean inserted;
        try {
            inserted = controlPlane.publishIdempotent(inject);
        } catch (RuntimeException ex) {
            LOG.error("Failed to publish inject " + inject.commandId() + " for session " + sessionId, ex);
            return new DeliverySubmission(false, CompletableFuture.completedFuture(
                    classifyWakeupFailure(ex, false)));
        }
        if (!inserted) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(WakeupOutcome.duplicateIgnored()));
        }
        events.notifyInjectListeners(inject);

        if (!wakeOnIdle) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(WakeupOutcome.deliveredToActive()));
        }
        if (runtime.isShuttingDown()) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(
                    WakeupOutcome.failedTransient("AgentRuntime is shutting down")));
        }
        if (runtime.leaseManager().isLeased(sessionId)) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(WakeupOutcome.deliveredToActive()));
        }
        // 保留待审批会话的输入，等审批恢复后再消费。
        Optional<SessionHead> headOpt = runtime.sessionStore().loadHead(sessionId);
        if (headOpt.isPresent() && headOpt.get().snapshot().activePendingApproval().isPresent()) {
            return new DeliverySubmission(false, CompletableFuture.completedFuture(WakeupOutcome.deferredSuspendedHitl()));
        }

        CompletableFuture<WakeupOutcome> future = new CompletableFuture<>();
        try {
            runtime.toolExecutor().execute(() -> {
                try {
                    future.complete(executeIdleWakeup(sessionId, effectivePrincipal, inject));
                } catch (Throwable t) {
                    LOG.error("Idle wakeup task failed for session " + sessionId, t);
                    future.complete(classifyWakeupFailure(t, false));
                }
            });
            return new DeliverySubmission(true, future);
        } catch (RuntimeException ex) {
            LOG.error("Failed to submit idle wakeup task for session " + sessionId, ex);
            return new DeliverySubmission(false, CompletableFuture.completedFuture(
                    WakeupOutcome.failedTransient(errorMessageOf(ex))));
        }
    }

    private WakeupOutcome executeIdleWakeup(String sessionId,
                                            Principal principal,
                                            RunControlPlane.Command.Inject triggeringInject) {
        String triggerCommandId = triggeringInject.commandId();
        if (runtime.isShuttingDown()) {
            return WakeupOutcome.failedTransient("AgentRuntime is shutting down");
        }
        if (runtime.sessionStore().getHeader(sessionId).isEmpty()) {
            return WakeupOutcome.skippedSessionDeleted();
        }
        Optional<SessionLease> leaseOpt = runtime.leaseManager().tryAcquire(
                sessionId, runtime.instanceId(), "wakeup", runtime.leaseTtl());
        if (leaseOpt.isEmpty()) {
            return WakeupOutcome.deliveredToActive();
        }
        SessionLease lease = leaseOpt.get();
        long leaseEpoch = Math.max(1L, lease.fencingToken());
        boolean leaseTransferred = false;
        String claimedTriggerId = null;
        List<RunControlPlane.Command.Inject> piggybackedInjects = List.of();
        List<String> claimedInjectIds = List.of();
        AtomicBoolean stepStarted = new AtomicBoolean(false);
        try {
            // 预检与取得租约之间可能发生模式切换、删除或审批挂起，在租约内复查。
            runtime.rejectIfDurableOrQuarantined(sessionId);
            if (runtime.sessionStore().getHeader(sessionId).isEmpty()) {
                return WakeupOutcome.skippedSessionDeleted();
            }
            Optional<SessionHead> headOpt = runtime.sessionStore().loadHead(sessionId);
            if (headOpt.isPresent() && headOpt.get().snapshot().activePendingApproval().isPresent()) {
                return WakeupOutcome.deferredSuspendedHitl();
            }
            // 先用已提交记录恢复旧租约遗留的命令，避免重新消费已落盘的输入。
            Set<String> committedCmdIds = runtime.sessionStore().loadActiveWindow(sessionId)
                    .map(w -> ControlPlaneBridge.collectCommittedCommandIds(w.entries()))
                    .orElse(Set.of());
            controlPlane.releaseInFlightForStaleGeneration(sessionId, null, leaseEpoch, committedCmdIds);

            List<RunControlPlane.Command.Inject> drainedInjects =
                    controlPlane.claimInjectInFlight(sessionId, null, leaseEpoch);
            if (drainedInjects != null && !drainedInjects.isEmpty()) {
                List<RunControlPlane.Command.Inject> others = new ArrayList<>();
                List<String> ids = new ArrayList<>(drainedInjects.size());
                for (RunControlPlane.Command.Inject cmd : drainedInjects) {
                    if (cmd == null) {
                        continue;
                    }
                    if (cmd.commandId() != null) {
                        ids.add(cmd.commandId());
                    }
                    if (triggerCommandId != null && triggerCommandId.equals(cmd.commandId())) {
                        claimedTriggerId = triggerCommandId;
                    } else {
                        others.add(cmd);
                    }
                }
                piggybackedInjects = others;
                claimedInjectIds = List.copyOf(ids);
            }
            Set<String> committedSchedules = ControlPlaneBridge.containsScheduleInject(drainedInjects)
                    ? ControlPlaneBridge.collectCommittedScheduleOccurrences(
                            runtime.sessionStore().getActiveBranch(sessionId))
                    : Set.of();
            ControlPlaneBridge.InjectedBatch batch = ControlPlaneBridge.mergeInjects(drainedInjects, committedSchedules);
            if (batch == null) {
                if (!claimedInjectIds.isEmpty()) {
                    controlPlane.commitInFlightCommands(sessionId, claimedInjectIds, leaseEpoch);
                }
                return WakeupOutcome.deliveredToActive();
            }
            RunOptions runOptions = RunOptions.empty();
            RunOptionsResolver effectiveResolver = runtime.runOptionsResolver();
            if (effectiveResolver != null) {
                try {
                    RunOptions resolved = effectiveResolver.resolve(RunOptionsResolver.ResolveContext.forWakeup(
                            sessionId, principal, batch.primarySource(), batch.metadata()));
                    if (resolved != null) {
                        runOptions = resolved;
                    }
                } catch (Throwable ex) {
                    LOG.error("RunOptionsResolver failed for session " + sessionId, ex);
                    return finishBeforeFirstStep(sessionId, leaseEpoch, claimedTriggerId, piggybackedInjects,
                            classifyWakeupFailure(ex, true));
                }
            }
            AgentSession session = runtime.openSession(sessionId, principal);
            String triggerSource = ScheduleDispatcher.SOURCE_SCHEDULE.equals(batch.primarySource())
                    ? "SCHEDULE"
                    : "INJECT_WAKEUP";
            leaseTransferred = true;
            RunResult result = session.executeUnderAcquiredLease(
                    lease,
                    batch.toUserMessage(),
                    runOptions,
                    Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, triggerSource),
                    event -> {
                        if (event instanceof AgentEvent.StepStarted) {
                            stepStarted.set(true);
                        }
                    });
            if (result != null && result.stepsExecuted() == 0) {
                RunTerminationReason reason = result.terminationReason();
                if (reason == RunTerminationReason.QUOTA_EXCEEDED
                        || reason == RunTerminationReason.ABORTED
                        || reason == RunTerminationReason.DURATION_BUDGET_EXHAUSTED) {
                    return finishBeforeFirstStep(sessionId, leaseEpoch, claimedTriggerId, piggybackedInjects,
                            WakeupOutcome.failedTransient("Idle wakeup terminated before step 1: " + reason));
                }
            } else if (result != null && result.terminationReason() == RunTerminationReason.QUOTA_EXCEEDED) {
                LOG.error("Idle wakeup hit QUOTA_EXCEEDED after {} step(s) on session '{}'; "
                        + "skipping retry to avoid duplicate side effects",
                        result.stepsExecuted(), sessionId);
            }
            if (!claimedInjectIds.isEmpty()) {
                controlPlane.commitInFlightCommands(sessionId, claimedInjectIds, leaseEpoch);
            }
            boolean quietOnNoAction = Boolean.TRUE.equals(batch.metadata().get("quietOnNoAction"))
                    || Boolean.TRUE.equals(triggeringInject.metadata().get("quietOnNoAction"));
            boolean suppressed = quietOnNoAction && isNoActionSentinel(result != null ? result.finalText() : null);
            return WakeupOutcome.wokenAndCompleted(suppressed);
        } catch (Throwable ex) {
            LOG.error("Idle wakeup execution failed for session " + sessionId, ex);
            WakeupOutcome outcome = classifyWakeupFailure(ex, false);
            return stepStarted.get() ? outcome
                    : finishBeforeFirstStep(sessionId, leaseEpoch, claimedTriggerId, piggybackedInjects, outcome);
        } finally {
            if (!leaseTransferred) {
                lease.close();
            }
        }
    }

    private WakeupOutcome finishBeforeFirstStep(String sessionId,
                                                long leaseEpoch,
                                                String claimedTriggerId,
                                                List<RunControlPlane.Command.Inject> piggybackedInjects,
                                                WakeupOutcome failure) {
        // 只有本次触发命令受失败分类影响，顺带领取的其他输入始终退回队列。
        if (claimedTriggerId != null) {
            if (failure.status() == WakeupOutcome.Status.FAILED_TRANSIENT) {
                releaseConsumedInjectQuietly(sessionId, claimedTriggerId);
            } else {
                controlPlane.commitInFlightCommands(sessionId, List.of(claimedTriggerId), leaseEpoch);
            }
        }
        if (!piggybackedInjects.isEmpty()) {
            releaseOrUnclaimPiggybackedInjects(sessionId, leaseEpoch, piggybackedInjects);
        }
        return failure;
    }

    private void releaseOrUnclaimPiggybackedInjects(String sessionId,
                                                    long leaseEpoch,
                                                    List<RunControlPlane.Command.Inject> piggybackedInjects) {
        try {
            int released = controlPlane.releaseInFlightForStaleGeneration(
                    sessionId, null, leaseEpoch + 1L, Set.of());
            if (released > 0) {
                return;
            }
        } catch (RuntimeException ex) {
            // 控制面错误可能含凭据，只记录脱敏后的上下文，不附带原始异常。
            LOG.error("Failed to release IN_FLIGHT piggybacked inject(s) for session '{}': {}",
                    sessionId, DurableErrorSanitizer.sanitizeMessage(ex.getMessage()));
        }
        unclaimInjectsQuietly(sessionId, piggybackedInjects);
    }

    private void releaseConsumedInjectQuietly(String sessionId, String commandId) {
        try {
            controlPlane.releaseConsumedInject(sessionId, commandId);
        } catch (RuntimeException ex) {
            LOG.error("Failed to release consumed inject " + commandId + " for session " + sessionId, ex);
        }
    }

    private void unclaimInjectsQuietly(String sessionId, List<RunControlPlane.Command.Inject> injects) {
        try {
            controlPlane.unclaimInjects(sessionId, injects);
        } catch (RuntimeException ex) {
            LOG.error("Failed to unclaim " + injects.size() + " piggybacked inject(s) for session " + sessionId, ex);
        }
    }

    private static WakeupOutcome classifyWakeupFailure(Throwable ex, boolean fromResolver) {
        String msg = errorMessageOf(ex);
        Throwable current = ex;
        int depth = 0;
        while (current != null && depth++ < 16) {
            if (current instanceof TransientLlmException
                    || current instanceof RateLimitException
                    || current instanceof QuotaExceededException) {
                return WakeupOutcome.failedTransient(msg);
            }
            if (current instanceof SessionAccessDeniedException || current instanceof AuthException) {
                return WakeupOutcome.failedPermanent(msg);
            }
            if (current instanceof LlmException llmEx
                    && (llmEx.statusCode() == 401 || llmEx.statusCode() == 403)) {
                return WakeupOutcome.failedPermanent(msg);
            }
            current = current.getCause();
        }
        if (fromResolver) {
            return WakeupOutcome.failedPermanent(msg);
        }
        return WakeupOutcome.failedTransient(msg);
    }

    static boolean isNoActionSentinel(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        return endsWithSentinel(trimmed, "NO_ACTION") || endsWithSentinel(trimmed, "HEARTBEAT_OK");
    }

    private static boolean endsWithSentinel(String trimmed, String sentinel) {
        if (trimmed.equals(sentinel)) {
            return true;
        }
        if (trimmed.length() > sentinel.length() && trimmed.endsWith(sentinel)) {
            char prev = trimmed.charAt(trimmed.length() - sentinel.length() - 1);
            return Character.isWhitespace(prev) || prev == ':' || prev == '-' || prev == '.';
        }
        return false;
    }

    private static String errorMessageOf(Throwable ex) {
        if (ex == null) {
            return "Unknown wakeup error";
        }
        return (ex.getMessage() != null && !ex.getMessage().isBlank())
                ? ex.getMessage()
                : ex.getClass().getSimpleName();
    }

    record DeliverySubmission(boolean wakeupSubmitted, CompletableFuture<WakeupOutcome> outcome) {}
}
