package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.session.SessionEntry;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Package-private bridge between {@link AgentLoop} and {@link RunControlPlane} that owns the
 * per-run {@code pendingSteeringBuffer} and coordinates abort polling, follow-up polling,
 * mid-turn steering draining, and non-destructive step-boundary {@code Command.Inject} draining.
 */
final class ControlPlaneBridge {

    static final String META_INJECTED = "openhusky.injected";
    static final String META_INJECT_SOURCE = "openhusky.injectSource";
    static final String META_INJECT_COUNT = "openhusky.injectCount";
    static final String META_CONSUMED_COMMAND_IDS = TurnMessageMetadata.META_CONSUMED_COMMAND_IDS;

    private static final String COMMITTED_SCHEDULES = "openhusky.committedSchedules";
    private static final String TRUNCATED = "openhusky.committedSchedulesTruncated";
    private static final int MAX_SCHEDULES = 512;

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
    private final List<String> pendingSteerCommandIds = Collections.synchronizedList(new ArrayList<>());
    private volatile long activeGeneration = 0L;

    ControlPlaneBridge(AgentRuntime runtime, String sessionId) {
        this.runtime = runtime;
        this.sessionId = sessionId;
    }

    void bindGeneration(long generation) {
        this.activeGeneration = Math.max(1L, generation);
    }

    long activeGeneration() {
        return activeGeneration;
    }

    void releaseStaleInFlight(RunWindowState windowState, long generation) {
        long effectiveGen = Math.max(1L, generation);
        Set<String> committedIds = collectCommittedCommandIds(windowState.snapshotBranchAndProjection().branch());
        runtime.controlPlane().releaseInFlightForStaleGeneration(sessionId, null, effectiveGen, committedIds);
    }

    static Set<String> collectCommittedCommandIds(List<SessionEntry> branch) {
        if (branch == null || branch.isEmpty()) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (SessionEntry entry : branch) {
            if (entry instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.UserMessage um) {
                addConsumedCommandIds(um.metadata(), ids);
            }
        }
        return ids;
    }

    private record Occurrence(String scheduleId, long fireCount) {}

    static void foldCommittedSchedules(List<SessionEntry> branch, Map<String, Object> metadata) {
        metadata.remove(COMMITTED_SCHEDULES);
        metadata.remove(TRUNCATED);
        Map<String, Long> maxima = new LinkedHashMap<>();
        if (!scanSchedules(branch, new LinkedHashSet<>(), maxima)) {
            return;
        }
        // 逆序扫描，保留最近出现的调度。截断后仍可证明命中，但不能据此排除旧记录。
        if (maxima.size() > MAX_SCHEDULES) {
            metadata.put(TRUNCATED, true);
            var ids = maxima.keySet().iterator();
            for (int i = 0; ids.hasNext(); i++) {
                ids.next();
                if (i >= MAX_SCHEDULES) ids.remove();
            }
        }
        metadata.put(COMMITTED_SCHEDULES, Collections.unmodifiableMap(maxima));
    }

    private static boolean scanSchedules(List<SessionEntry> branch, Set<Occurrence> unresolved,
                                         Map<String, Long> maxima) {
        if (branch == null || branch.isEmpty()) {
            return true;
        }
        boolean complete = branch.get(0).parentId() == null;
        boolean answeredByAssistant = false;
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.CompactionEntry compact
                    && compact.metadata().get(COMMITTED_SCHEDULES) instanceof Map<?, ?> marks) {
                complete |= !Boolean.TRUE.equals(compact.metadata().get(TRUNCATED));
                unresolved.removeIf(key -> marks.get(key.scheduleId()) instanceof Number high
                        && key.fireCount() <= high.longValue());
                if (maxima != null) {
                    marks.forEach((id, high) -> {
                        if (id instanceof String s && high instanceof Number n) {
                            maxima.merge(s, n.longValue(), Math::max);
                        }
                    });
                }
                continue;
            }
            if (!(entry instanceof SessionEntry.MessageEntry me)) continue;
            if (me.message() instanceof Message.AssistantMessage am) {
                answeredByAssistant |= !Boolean.TRUE.equals(am.metadata().get("guardrailBlocked"));
            } else if (me.message() instanceof Message.UserMessage um) {
                if (!answeredByAssistant) continue;
                answeredByAssistant = false;
                Object raw = um.metadata().get(META_CONSUMED_COMMAND_IDS);
                if (!(raw instanceof Collection<?> ids)) continue;
                for (Object id : ids) {
                    Occurrence key = parseScheduleOccurrenceFromCommandId(String.valueOf(id));
                    if (key == null) continue;
                    unresolved.remove(key);
                    if (maxima != null) maxima.merge(key.scheduleId(), key.fireCount(), Math::max);
                }
            }
        }
        return complete;
    }

    private static Occurrence parseScheduleOccurrenceFromCommandId(String commandId) {
        if (commandId == null || !commandId.startsWith("sched:")) {
            return null;
        }
        int attemptSep = commandId.lastIndexOf(":a");
        if (attemptSep <= "sched:".length() || attemptSep + 2 >= commandId.length()) {
            return null;
        }
        if (!isAsciiDigits(commandId, attemptSep + 2, commandId.length())) {
            return null;
        }
        int fireSep = commandId.lastIndexOf(':', attemptSep - 1);
        if (fireSep <= "sched:".length() || fireSep + 1 >= attemptSep) {
            return null;
        }
        if (!isAsciiDigits(commandId, fireSep + 1, attemptSep)) {
            return null;
        }
        String scheduleId = commandId.substring("sched:".length(), fireSep);
        try {
            return new Occurrence(scheduleId, Long.parseLong(commandId, fireSep + 1, attemptSep, 10));
        } catch (NumberFormatException overflow) {
            return null;
        }
    }

    private static boolean isAsciiDigits(String text, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return start < end;
    }

    static List<String> extractConsumedCommandIds(Message message) {
        if (message instanceof Message.UserMessage um) {
            Set<String> ids = new LinkedHashSet<>();
            addConsumedCommandIds(um.metadata(), ids);
            return ids.isEmpty() ? List.of() : List.copyOf(ids);
        }
        return List.of();
    }

    static void addConsumedCommandIds(Map<String, Object> meta, Set<String> target) {
        if (meta == null || meta.isEmpty()) {
            return;
        }
        Object raw = meta.get(META_CONSUMED_COMMAND_IDS);
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null) {
                    target.add(String.valueOf(item));
                }
            }
        }
    }

    void commitClaimedCommands(Collection<String> commandIds) {
        long gen = activeGeneration;
        if (gen > 0L && commandIds != null && !commandIds.isEmpty()) {
            runtime.controlPlane().commitInFlightCommands(sessionId, commandIds, gen);
        }
    }

    void commitConsumedIdsFromMessage(Message message) {
        List<String> ids = extractConsumedCommandIds(message);
        if (!ids.isEmpty()) {
            commitClaimedCommands(ids);
        }
    }

    List<String> consumeClaimedSteerCommandIds() {
        synchronized (pendingSteerCommandIds) {
            if (pendingSteerCommandIds.isEmpty()) {
                return List.of();
            }
            List<String> copy = List.copyOf(pendingSteerCommandIds);
            pendingSteerCommandIds.clear();
            return copy;
        }
    }

    void resetSteeringBuffer() {
        pendingSteeringBuffer.set(null);
        pendingSteerCommandIds.clear();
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
        List<String> claimedSteers = consumeClaimedSteerCommandIds();
        if (!claimedSteers.isEmpty()) {
            commitClaimedCommands(claimedSteers);
        }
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

    InjectedBatch drainInjectMerged(RunWindowState window) {
        long gen = activeGeneration;
        List<RunControlPlane.Command.Inject> claimed = gen > 0L
                ? runtime.controlPlane().claimInjectInFlight(sessionId, null, gen)
                : runtime.controlPlane().drainInject(sessionId);
        InjectedBatch batch = mergeInjects(claimed, runtime, sessionId,
                () -> window.snapshotBranchAndProjection().branch());
        if (batch == null && gen > 0L && claimed != null && !claimed.isEmpty()) {
            List<String> blankIds = new ArrayList<>(claimed.size());
            for (RunControlPlane.Command.Inject cmd : claimed) {
                if (cmd != null && cmd.commandId() != null) {
                    blankIds.add(cmd.commandId());
                }
            }
            commitClaimedCommands(blankIds);
        }
        return batch;
    }

    static InjectedBatch mergeInjects(List<RunControlPlane.Command.Inject> drained, AgentRuntime runtime,
                                      String sessionId, Supplier<List<SessionEntry>> window) {
        if (drained == null || drained.isEmpty()) {
            return null;
        }
        Map<Occurrence, Integer> pending = new LinkedHashMap<>();
        List<String> allCommandIds = new ArrayList<>(drained.size());
        for (int i = 0; i < drained.size(); i++) {
            var cmd = drained.get(i);
            if (cmd == null) continue;
            allCommandIds.add(cmd.commandId());
            Occurrence key = scheduleOccurrenceKey(cmd);
            if (key != null) pending.put(key, i);
        }
        boolean hasSchedules = !pending.isEmpty();
        if (hasSchedules) {
            boolean complete = scanSchedules(window.get(), pending.keySet(), null);
            if (!complete && !pending.isEmpty()) {
                scanSchedules(runtime.sessionStore().getActiveBranch(sessionId), pending.keySet(), null);
            }
        }
        List<String> texts = new ArrayList<>(drained.size());
        String primarySource = null;
        Map<String, Object> mergedMeta = new LinkedHashMap<>();
        int count = 0;
        for (int i = 0; i < drained.size(); i++) {
            var cmd = drained.get(i);
            Occurrence key = scheduleOccurrenceKey(cmd);
            if (key != null && pending.getOrDefault(key, -1) != i) continue;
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
        if (!allCommandIds.isEmpty()) {
            mergedMeta.put(META_CONSUMED_COMMAND_IDS, List.copyOf(allCommandIds));
        }
        return new InjectedBatch(
                String.join("\n\n", texts),
                effectiveSource,
                count,
                Collections.unmodifiableMap(mergedMeta)
        );
    }

    private static Occurrence scheduleOccurrenceKey(RunControlPlane.Command.Inject cmd) {
        return cmd != null && "SCHEDULE".equalsIgnoreCase(cmd.source())
                ? parseScheduleOccurrenceFromCommandId(cmd.commandId()) : null;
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
        long gen = activeGeneration;
        List<RunControlPlane.Command.Steer> drained = gen > 0L
                ? runtime.controlPlane().claimSteerInFlight(sessionId, null, gen)
                : runtime.controlPlane().drainSteer(sessionId);
        if (drained == null || drained.isEmpty()) {
            return null;
        }
        List<String> texts = new ArrayList<>(drained.size());
        List<String> blankIds = null;
        for (RunControlPlane.Command.Steer cmd : drained) {
            if (cmd == null) {
                continue;
            }
            if (cmd.text() != null && !cmd.text().isBlank()) {
                texts.add(cmd.text());
                if (gen > 0L && cmd.commandId() != null) {
                    pendingSteerCommandIds.add(cmd.commandId());
                }
            } else if (gen > 0L && cmd.commandId() != null) {
                if (blankIds == null) {
                    blankIds = new ArrayList<>();
                }
                blankIds.add(cmd.commandId());
            }
        }
        if (blankIds != null) {
            commitClaimedCommands(blankIds);
        }
        return texts.isEmpty() ? null : String.join("\n", texts);
    }
}
