package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.RunControlPlane;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Package-private bridge between {@link AgentLoop} and {@link RunControlPlane} that owns the
 * per-run {@code pendingSteeringBuffer} and coordinates abort polling, follow-up polling,
 * mid-turn steering draining, and non-destructive step-boundary {@code Command.Inject} draining.
 */
final class ControlPlaneBridge {

    static final String META_INJECTED = "openhusky.injected";
    static final String META_INJECT_SOURCE = "openhusky.injectSource";
    static final String META_INJECT_COUNT = "openhusky.injectCount";

    private static final int PREVIEW_MAX_CHARS = 240;

    record InjectedBatch(
            String mergedText,
            String primarySource,
            int count,
            Map<String, Object> metadata
    ) {
        Message.UserMessage toUserMessage() {
            return Message.UserMessage.of(mergedText, metadata);
        }

        String preview() {
            return textPreview(mergedText);
        }
    }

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
        // Discard only abortable injects; preserve durable notifications (e.g. SUBAGENT reports with discardOnAbort=false)
        runtime.controlPlane().discardAbortableInjects(sessionId);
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

    InjectedBatch drainInjectMerged() {
        return mergeInjects(runtime.controlPlane().drainInject(sessionId));
    }

    static InjectedBatch mergeInjects(List<RunControlPlane.Command.Inject> drained) {
        if (drained == null || drained.isEmpty()) {
            return null;
        }
        List<RunControlPlane.Command.Inject> effective = deduplicateScheduleRetries(drained);
        List<String> texts = new ArrayList<>(effective.size());
        String primarySource = null;
        Map<String, Object> mergedMeta = new LinkedHashMap<>();
        int count = 0;
        for (RunControlPlane.Command.Inject cmd : effective) {
            if (cmd == null || cmd.text() == null || cmd.text().isBlank()) {
                continue;
            }
            texts.add(cmd.text());
            count++;
            if (primarySource == null) {
                primarySource = cmd.source();
            }
            if (cmd.metadata() != null && !cmd.metadata().isEmpty()) {
                for (Map.Entry<String, Object> entry : cmd.metadata().entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        mergedMeta.put(entry.getKey(), entry.getValue());
                    }
                }
            }
        }
        if (texts.isEmpty()) {
            return null;
        }
        String effectiveSource = (primarySource == null || primarySource.isBlank()) ? "EXTERNAL" : primarySource;
        mergedMeta.put(META_INJECTED, Boolean.TRUE);
        mergedMeta.put(META_INJECT_SOURCE, effectiveSource);
        mergedMeta.put(META_INJECT_COUNT, count);
        return new InjectedBatch(
                String.join("\n\n", texts),
                effectiveSource,
                count,
                Collections.unmodifiableMap(mergedMeta)
        );
    }

    private static List<RunControlPlane.Command.Inject> deduplicateScheduleRetries(
            List<RunControlPlane.Command.Inject> drained) {
        if (drained.size() <= 1) {
            return drained;
        }
        Map<String, Integer> lastOccurrenceIndex = null;
        boolean hasDuplicate = false;
        for (int i = 0; i < drained.size(); i++) {
            String key = scheduleOccurrenceKey(drained.get(i));
            if (key != null) {
                if (lastOccurrenceIndex == null) {
                    lastOccurrenceIndex = new LinkedHashMap<>();
                }
                if (lastOccurrenceIndex.put(key, i) != null) {
                    hasDuplicate = true;
                }
            }
        }
        if (!hasDuplicate) {
            return drained;
        }
        List<RunControlPlane.Command.Inject> deduplicated = new ArrayList<>(drained.size());
        for (int i = 0; i < drained.size(); i++) {
            RunControlPlane.Command.Inject cmd = drained.get(i);
            String key = scheduleOccurrenceKey(cmd);
            if (key == null || lastOccurrenceIndex.get(key) == i) {
                deduplicated.add(cmd);
            }
        }
        return deduplicated;
    }

    private static String scheduleOccurrenceKey(RunControlPlane.Command.Inject cmd) {
        if (cmd == null || !"SCHEDULE".equalsIgnoreCase(cmd.source()) || cmd.metadata() == null) {
            return null;
        }
        Object scheduleId = cmd.metadata().get("scheduleId");
        Object fireCount = cmd.metadata().get("fireCount");
        if (scheduleId == null || fireCount == null) {
            return null;
        }
        return scheduleId + "\u0000" + fireCount;
    }

    static String textPreview(String text) {
        if (text == null) {
            return "";
        }
        String normalized = text.replace('\r', ' ').replace('\n', ' ').trim();
        if (normalized.length() <= PREVIEW_MAX_CHARS) {
            return normalized;
        }
        return normalized.substring(0, PREVIEW_MAX_CHARS) + "...";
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
