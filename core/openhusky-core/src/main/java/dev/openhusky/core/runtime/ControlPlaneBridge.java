package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.RunControlPlane;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Package-private bridge between {@link AgentLoop} and {@link RunControlPlane} that owns the
 * per-run {@code pendingSteeringBuffer} and coordinates abort polling, follow-up polling, and
 * mid-turn steering draining.
 */
final class ControlPlaneBridge {

    private final AgentRuntime runtime;
    private final String sessionId;
    private final AtomicReference<String> pendingSteeringBuffer = new AtomicReference<>();

    ControlPlaneBridge(AgentRuntime runtime, String sessionId) {
        this.runtime = runtime;
        this.sessionId = sessionId;
    }

    void resetSteeringBuffer() {
        pendingSteeringBuffer.set(null);
    }

    void pollAbort(String runId, AbortSignal.Controller controller) {
        runtime.controlPlane().pollAbort(sessionId, runId).ifPresent(cmd ->
                controller.abort(cmd.reason() != null ? cmd.reason() : "Aborted"));
    }

    void drainTrailingAborts(String runId) {
        while (runtime.controlPlane().pollAbort(sessionId, runId).isPresent()) {
            // Drain any redundant abort commands targeted at this finished run
        }
    }

    void clearQueuedCommandsOnAbort(String runId) {
        pendingSteeringBuffer.set(null);
        runtime.controlPlane().drainSteer(sessionId);
        while (runtime.controlPlane().pollFollowUp(sessionId).isPresent()) {
            // Discard stale follow-ups queued before abort so they never leak into the next run
        }
        drainTrailingAborts(runId);
    }

    Optional<RunControlPlane.Command.FollowUp> pollFollowUp() {
        return runtime.controlPlane().pollFollowUp(sessionId);
    }

    Message.UserMessage pollNextFollowUp(AtomicBoolean nudgedSinceLastFollowUpPoll) {
        nudgedSinceLastFollowUpPoll.set(false);
        Optional<RunControlPlane.Command.FollowUp> next = runtime.controlPlane().pollFollowUp(sessionId);
        if (next.isEmpty()) {
            return null;
        }
        String text = next.get().text();
        return (text == null || text.isBlank())
                ? pollNextFollowUp(nudgedSinceLastFollowUpPoll)
                : Message.UserMessage.of(text);
    }

    boolean hasPendingSteering() {
        if (pendingSteeringBuffer.get() != null) {
            return true;
        }
        String drained = drainControlPlaneSteeringOnly();
        if (drained != null) {
            pendingSteeringBuffer.accumulateAndGet(drained, (prev, next) -> prev == null ? next : prev + "\n" + next);
            return true;
        }
        return false;
    }

    String drainSteeringMerged() {
        String buffered = pendingSteeringBuffer.getAndSet(null);
        String fresh = drainControlPlaneSteeringOnly();
        if (buffered == null) {
            return fresh;
        }
        if (fresh == null) {
            return buffered;
        }
        return buffered + "\n" + fresh;
    }

    private String drainControlPlaneSteeringOnly() {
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
}
