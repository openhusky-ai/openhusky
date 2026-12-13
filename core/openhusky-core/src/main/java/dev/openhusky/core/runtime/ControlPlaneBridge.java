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

    static Set<String> collectCommittedScheduleOccurrences(List<SessionEntry> branch) {
        if (branch == null || branch.isEmpty()) {
            return Set.of();
        }
        Set<String> occurrences = new LinkedHashSet<>();
        boolean answeredByAssistant = false;
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.MessageEntry me) {
                if (me.message() instanceof Message.AssistantMessage am) {
                    if (!Boolean.TRUE.equals(am.metadata().get("guardrailBlocked"))) {
                        answeredByAssistant = true;
                    }
                } else if (me.message() instanceof Message.UserMessage um) {
                    if (answeredByAssistant) {
                        addCommittedScheduleOccurrences(um.metadata(), occurrences);
                    }
                    answeredByAssistant = false;
                }
            }
        }
        return occurrences;
    }

    private static void addCommittedScheduleOccurrences(Map<String, Object> meta, Set<String> target) {
        if (meta == null || meta.isEmpty()) {
            return;
        }
        Object scheduleId = meta.get("scheduleId");
        Object fireCount = meta.get("fireCount");
        if (scheduleId != null && fireCount != null) {
            target.add(scheduleId + "\u0000" + fireCount);
        }
        Object rawIds = meta.get(META_CONSUMED_COMMAND_IDS);
        if (rawIds instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null) {
                    String parsed = parseScheduleOccurrenceFromCommandId(String.valueOf(item));
                    if (parsed != null) {
                        target.add(parsed);
                    }
                }
            }
        }
    }

    private static String parseScheduleOccurrenceFromCommandId(String commandId) {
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
        String fireCount = commandId.substring(fireSep + 1, attemptSep);
        return scheduleId + "\u0000" + fireCount;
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

    InjectedBatch drainInjectMerged() {
        long gen = activeGeneration;
        List<RunControlPlane.Command.Inject> claimed = gen > 0L
                ? runtime.controlPlane().claimInjectInFlight(sessionId, null, gen)
                : runtime.controlPlane().drainInject(sessionId);
        Set<String> committedSchedules = containsScheduleInject(claimed)
                ? collectCommittedScheduleOccurrences(runtime.sessionStore().getActiveBranch(sessionId))
                : Set.of();
        InjectedBatch batch = mergeInjects(claimed, committedSchedules);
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

    static InjectedBatch mergeInjects(List<RunControlPlane.Command.Inject> drained) {
        return mergeInjects(drained, Set.of());
    }

    static InjectedBatch mergeInjects(List<RunControlPlane.Command.Inject> drained,
                                      Set<String> committedScheduleOccurrences) {
        if (drained == null || drained.isEmpty()) {
            return null;
        }
        List<String> allCommandIds = new ArrayList<>(drained.size());
        for (RunControlPlane.Command.Inject cmd : drained) {
            if (cmd != null && cmd.commandId() != null) {
                allCommandIds.add(cmd.commandId());
            }
        }
        List<RunControlPlane.Command.Inject> uncommitted = filterCommittedScheduleRetries(
                drained, committedScheduleOccurrences);
        List<RunControlPlane.Command.Inject> effective = deduplicateScheduleRetries(uncommitted);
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

    static boolean containsScheduleInject(List<RunControlPlane.Command.Inject> drained) {
        if (drained == null || drained.isEmpty()) {
            return false;
        }
        for (RunControlPlane.Command.Inject cmd : drained) {
            if (scheduleOccurrenceKey(cmd) != null) {
                return true;
            }
        }
        return false;
    }

    private static List<RunControlPlane.Command.Inject> filterCommittedScheduleRetries(
            List<RunControlPlane.Command.Inject> drained,
            Set<String> committedScheduleOccurrences) {
        if (committedScheduleOccurrences == null || committedScheduleOccurrences.isEmpty()) {
            return drained;
        }
        List<RunControlPlane.Command.Inject> filtered = null;
        for (int i = 0; i < drained.size(); i++) {
            RunControlPlane.Command.Inject cmd = drained.get(i);
            String key = scheduleOccurrenceKey(cmd);
            if (key != null && committedScheduleOccurrences.contains(key)) {
                if (filtered == null) {
                    filtered = new ArrayList<>(drained.size() - 1);
                    for (int j = 0; j < i; j++) {
                        filtered.add(drained.get(j));
                    }
                }
            } else if (filtered != null) {
                filtered.add(cmd);
            }
        }
        return filtered != null ? filtered : drained;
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
