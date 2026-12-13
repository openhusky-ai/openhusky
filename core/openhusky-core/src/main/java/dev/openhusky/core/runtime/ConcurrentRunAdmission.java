package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Package-private collaborator enforcing {@link ConcurrentRunPolicy} admission when a session lease
 * is already held ({@code REJECT}, {@code STEER}, {@code FOLLOW_UP} with handoff re-acquire, and
 * {@code INTERRUPT} with grace-period backoff) as well as RFC-014 tail follow-up handoff after a
 * completed leased run.
 */
final class ConcurrentRunAdmission {

    private final AgentRuntime runtime;
    private final String sessionId;
    private final Principal principal;
    private final AgentLoop loop;
    private final SessionLeaseRunner leaseRunner;
    private final Consumer<String> abortAction;

    ConcurrentRunAdmission(AgentRuntime runtime,
                           String sessionId,
                           Principal principal,
                           AgentLoop loop,
                           SessionLeaseRunner leaseRunner,
                           Consumer<String> abortAction) {
        this.runtime = runtime;
        this.sessionId = sessionId;
        this.principal = principal;
        this.loop = loop;
        this.leaseRunner = leaseRunner;
        this.abortAction = abortAction;
    }

    RunResult executeOrAdmitPrompt(Message.UserMessage userMessage,
                                   EffectiveRunConfig runConfig,
                                   AbortSignal effectiveParent,
                                   Map<String, Object> inheritedAttributes,
                                   Consumer<AgentEvent> perRunListener) {
        Optional<SessionLease> acquired = leaseRunner.tryAcquireLease("prompt");
        if (acquired.isPresent()) {
            try {
                runtime.rejectIfDurableOrQuarantined(sessionId);
            } catch (RuntimeException ex) {
                acquired.get().close();
                throw ex;
            }
            return executePromptUnderLease(acquired.get(), userMessage, runConfig, effectiveParent,
                    inheritedAttributes, perRunListener);
        }
        runtime.rejectIfDurableOrQuarantined(sessionId);

        ConcurrentRunPolicy policy = runConfig.concurrentRunPolicy();
        if (policy == ConcurrentRunPolicy.REJECT) {
            throw new SessionBusyException(
                    sessionId, "prompt",
                    "Session '" + sessionId + "' already has an active operation; cannot start 'prompt' concurrently");
        }
        if (policy == ConcurrentRunPolicy.STEER) {
            return admitSteer(userMessage, runConfig, effectiveParent, inheritedAttributes, perRunListener);
        }
        if (policy == ConcurrentRunPolicy.FOLLOW_UP) {
            return admitFollowUp(userMessage, runConfig, effectiveParent, inheritedAttributes, perRunListener);
        }
        if (policy == ConcurrentRunPolicy.INTERRUPT) {
            return admitInterrupt(userMessage, runConfig, effectiveParent, inheritedAttributes, perRunListener);
        }
        throw new IllegalStateException("Unhandled ConcurrentRunPolicy: " + policy);
    }

    RunResult runWithTailFollowUpHandoff(SessionLease initialLease,
                                         AbortSignal parentSignal,
                                         EffectiveRunConfig runConfig,
                                         Consumer<AgentEvent> perRunListener,
                                         SessionLeaseRunner.LeasedLoopInvocation<RunResult> initialInvocation) {
        SessionLease currentLease = initialLease;
        SessionLeaseRunner.LeasedLoopInvocation<RunResult> currentInvocation = initialInvocation;
        while (true) {
            AtomicBoolean tailNudged = new AtomicBoolean(false);
            RunResult result = leaseRunner.executeUnderLease(
                    currentLease, parentSignal, runConfig, perRunListener, tailNudged, currentInvocation);

            // Close the follow-up evaporation race window between final pollFollowUp and lease.close():
            // If a nudge arrived right before lease release during a normal completed exit, attempt
            // an immediate re-acquire after lease.close() and process any remaining follow-up turn.
            if (!tailNudged.get()
                    || result == null
                    || result.terminationReason() != RunTerminationReason.COMPLETED
                    || parentSignal.isAborted()
                    || runtime.isShuttingDown()) {
                return result;
            }
            Optional<SessionLease> reacquired = leaseRunner.tryAcquireLease("prompt");
            if (reacquired.isEmpty()) {
                return result;
            }
            Message.UserMessage handoffMessage = null;
            String handoffTriggerSource = "HANDOFF_FOLLOW_UP";
            try {
                Optional<RunControlPlane.Command.FollowUp> lateFollowUp = runtime.controlPlane().pollFollowUp(sessionId);
                if (lateFollowUp.isPresent() && lateFollowUp.get().text() != null && !lateFollowUp.get().text().isBlank()) {
                    handoffMessage = Message.UserMessage.of(lateFollowUp.get().text());
                    handoffTriggerSource = "HANDOFF_FOLLOW_UP";
                } else {
                    long leaseEpoch = Math.max(1L, reacquired.get().fencingToken());
                    List<RunControlPlane.Command.Inject> claimed =
                            runtime.controlPlane().claimInjectInFlight(sessionId, null, leaseEpoch);
                    Set<String> committedSchedules = ControlPlaneBridge.containsScheduleInject(claimed)
                            ? ControlPlaneBridge.collectCommittedScheduleOccurrences(
                                    runtime.sessionStore().getActiveBranch(sessionId))
                            : Set.of();
                    ControlPlaneBridge.InjectedBatch lateInject =
                            ControlPlaneBridge.mergeInjects(claimed, committedSchedules);
                    if (lateInject != null) {
                        handoffMessage = lateInject.toUserMessage();
                        handoffTriggerSource = "INJECT_WAKEUP";
                    } else if (claimed != null && !claimed.isEmpty()) {
                        List<String> blankIds = new ArrayList<>(claimed.size());
                        for (RunControlPlane.Command.Inject c : claimed) {
                            if (c != null && c.commandId() != null) {
                                blankIds.add(c.commandId());
                            }
                        }
                        runtime.controlPlane().commitInFlightCommands(sessionId, blankIds, leaseEpoch);
                    }
                }
            } catch (Throwable ex) {
                reacquired.get().close();
                throw ex;
            }
            if (handoffMessage == null) {
                reacquired.get().close();
                return result;
            }
            final Message.UserMessage nextMessage = handoffMessage;
            final Map<String, Object> handoffAttrs = Map.of(
                    ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, handoffTriggerSource);
            currentLease = reacquired.get();
            currentInvocation = (controller, activeRunId, nudged, drainRequested, fencingToken, broadcast) ->
                    loop.run(
                            nextMessage,
                            runConfig,
                            controller,
                            activeRunId,
                            nudged,
                            drainRequested,
                            fencingToken,
                            handoffAttrs,
                            broadcast);
        }
    }

    private RunResult admitSteer(Message.UserMessage userMessage,
                                 EffectiveRunConfig runConfig,
                                 AbortSignal effectiveParent,
                                 Map<String, Object> inheritedAttributes,
                                 Consumer<AgentEvent> perRunListener) {
        String cmdId = UUID.randomUUID().toString();
        String text = userMessage.plainText();
        runtime.controlPlane().publish(new RunControlPlane.Command.Steer(
                cmdId, sessionId, text, principal.id(), Instant.now()));
        if (!runtime.leaseManager().isLeased(sessionId)) {
            Optional<SessionLease> handedOff = leaseRunner.tryAcquireLease("prompt");
            if (handedOff.isPresent()) {
                long leaseEpoch = Math.max(1L, handedOff.get().fencingToken());
                List<RunControlPlane.Command.Steer> drained =
                        runtime.controlPlane().claimSteerInFlight(sessionId, null, leaseEpoch);
                String merged = mergeSteerTexts(drained);
                if (merged != null) {
                    List<String> steerCmdIds = new ArrayList<>();
                    for (RunControlPlane.Command.Steer s : drained) {
                        if (s != null && s.commandId() != null) {
                            steerCmdIds.add(s.commandId());
                        }
                    }
                    Map<String, Object> steerMeta = steerCmdIds.isEmpty()
                            ? Map.of("steering", Boolean.TRUE)
                            : Map.of("steering", Boolean.TRUE,
                                    ControlPlaneBridge.META_CONSUMED_COMMAND_IDS, List.copyOf(steerCmdIds));
                    return executePromptUnderLease(handedOff.get(), Message.UserMessage.of(merged, steerMeta),
                            runConfig, effectiveParent, inheritedAttributes, perRunListener);
                }
                handedOff.get().close();
            }
        }
        return queuedResult();
    }

    private RunResult admitFollowUp(Message.UserMessage userMessage,
                                    EffectiveRunConfig runConfig,
                                    AbortSignal effectiveParent,
                                    Map<String, Object> inheritedAttributes,
                                    Consumer<AgentEvent> perRunListener) {
        String cmdId = UUID.randomUUID().toString();
        String text = userMessage.plainText();
        runtime.controlPlane().publish(new RunControlPlane.Command.FollowUp(
                cmdId, sessionId, text, principal.id(), Instant.now()));
        if (!runtime.leaseManager().isLeased(sessionId)) {
            Optional<SessionLease> handedOff = leaseRunner.tryAcquireLease("prompt");
            if (handedOff.isPresent()) {
                Optional<RunControlPlane.Command.FollowUp> polled = runtime.controlPlane().pollFollowUp(sessionId);
                if (polled.isPresent()) {
                    return executePromptUnderLease(handedOff.get(), Message.UserMessage.of(polled.get().text()),
                            runConfig, effectiveParent, inheritedAttributes, perRunListener);
                }
                handedOff.get().close();
            }
        }
        return queuedResult();
    }

    private RunResult admitInterrupt(Message.UserMessage userMessage,
                                     EffectiveRunConfig runConfig,
                                     AbortSignal effectiveParent,
                                     Map<String, Object> inheritedAttributes,
                                     Consumer<AgentEvent> perRunListener) {
        abortAction.accept("Interrupted by new run");
        long deadlineNanos = System.nanoTime() + runtime.interruptGracePeriod().toNanos();
        long sleepMs = 15L;
        while (System.nanoTime() < deadlineNanos) {
            effectiveParent.throwIfAborted();
            leaseRunner.ensureRuntimeAcceptingWork();
            Optional<SessionLease> retried = leaseRunner.tryAcquireLease("prompt");
            if (retried.isPresent()) {
                return executePromptUnderLease(retried.get(), userMessage, runConfig, effectiveParent,
                        inheritedAttributes, perRunListener);
            }
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new SessionBusyException(sessionId, "prompt",
                        "Interrupted while waiting for active run on session '" + sessionId + "' to stop");
            }
            sleepMs = Math.min(50L, sleepMs + 5L);
        }
        Optional<SessionLease> lastTry = leaseRunner.tryAcquireLease("prompt");
        if (lastTry.isPresent()) {
            return executePromptUnderLease(lastTry.get(), userMessage, runConfig, effectiveParent,
                    inheritedAttributes, perRunListener);
        }
        throw new SessionBusyException(
                sessionId, "prompt",
                "Timed out waiting for active run on session '" + sessionId + "' to abort under INTERRUPT policy");
    }

    RunResult executePromptUnderLease(SessionLease lease,
                                      Message.UserMessage userMessage,
                                      EffectiveRunConfig runConfig,
                                      AbortSignal parentSignal,
                                      Map<String, Object> inheritedAttributes,
                                      Consumer<AgentEvent> perRunListener) {
        try {
            runtime.rejectIfDurableOrQuarantined(sessionId);
        } catch (RuntimeException ex) {
            lease.close();
            throw ex;
        }
        return runWithTailFollowUpHandoff(lease, parentSignal, runConfig, perRunListener,
                (controller, activeRunId, nudged, drainRequested, fencingToken, broadcast) -> loop.run(
                        userMessage,
                        runConfig,
                        controller,
                        activeRunId,
                        nudged,
                        drainRequested,
                        fencingToken,
                        inheritedAttributes,
                        broadcast
                ));
    }

    private RunResult queuedResult() {
        return new RunResult(
                sessionId,
                UUID.randomUUID().toString(),
                null,
                StopReason.END_TURN,
                RunTerminationReason.QUEUED,
                TokenUsage.ZERO,
                0,
                0,
                0L,
                null,
                null
        );
    }

    private static String mergeSteerTexts(List<RunControlPlane.Command.Steer> steers) {
        if (steers == null || steers.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (RunControlPlane.Command.Steer s : steers) {
            if (s.text() != null && !s.text().isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(s.text());
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }
}
