package dev.openhusky.core.context;

import dev.openhusky.ai.model.Message;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjector;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Pure cut-point selector over {@link SessionEntry} branches.
 * Guarantees that compaction never splits an {@link Message.AssistantMessage} tool-call turn
 * from its following {@link Message.ToolMessage} results.
 */
public final class CompactionCutPoint {

    public record CutResult(
            List<SessionEntry> entriesToCompact,
            List<SessionEntry> keptEntries,
            String firstKeptEntryId,
            String previousSummary
    ) {}

    private CompactionCutPoint() {}

    public static Optional<CutResult> findCutPoint(List<SessionEntry> activeBranch,
                                                   int keepRecentTokens,
                                                   int protectedTailMessages) {
        return findCutPoint(activeBranch, keepRecentTokens, protectedTailMessages, HeuristicTokenEstimator.DEFAULT);
    }

    public static Optional<CutResult> findCutPoint(List<SessionEntry> activeBranch,
                                                   int keepRecentTokens,
                                                   int protectedTailMessages,
                                                   TokenEstimator estimator) {
        if (activeBranch == null || activeBranch.isEmpty()) {
            return Optional.empty();
        }

        TokenEstimator effectiveEstimator = estimator == null ? HeuristicTokenEstimator.DEFAULT : estimator;
        int effectiveKeepTokens = Math.max(0, keepRecentTokens);
        int effectiveProtectedMessages = Math.max(1, protectedTailMessages);

        int lastCompactionIdx = findLastCompactionIndex(activeBranch);
        String previousSummary = lastCompactionIdx >= 0
                ? ((SessionEntry.CompactionEntry) activeBranch.get(lastCompactionIdx)).summary()
                : null;

        List<SessionEntry> windowEntries = collectActiveWindow(activeBranch, lastCompactionIdx);

        if (windowEntries.size() <= effectiveProtectedMessages) {
            return Optional.empty();
        }

        int keptMessages = 0;
        long keptTokens = 0L;
        int cutIdx = windowEntries.size();

        for (int i = windowEntries.size() - 1; i >= 0; i--) {
            cutIdx = i;
            keptMessages++;
            keptTokens += estimateEntryTokens(windowEntries.get(i), effectiveEstimator);
            if (keptMessages >= effectiveProtectedMessages && keptTokens >= effectiveKeepTokens) {
                break;
            }
        }

        if (cutIdx <= 0) {
            return Optional.empty();
        }

        // Tool-pair safety invariant: never split a ToolMessage from its preceding AssistantMessage.
        while (cutIdx > 0 && isToolMessage(windowEntries.get(cutIdx))) {
            cutIdx--;
        }

        if (cutIdx <= 0) {
            return Optional.empty();
        }

        List<SessionEntry> toCompact = List.copyOf(windowEntries.subList(0, cutIdx));
        List<SessionEntry> kept = List.copyOf(windowEntries.subList(cutIdx, windowEntries.size()));
        String firstKeptEntryId = kept.get(0).id();
        return Optional.of(new CutResult(toCompact, kept, firstKeptEntryId, previousSummary));
    }

    static int activeWindowSize(List<SessionEntry> activeBranch) {
        if (activeBranch == null || activeBranch.isEmpty()) {
            return 0;
        }
        return collectActiveWindow(activeBranch, findLastCompactionIndex(activeBranch)).size();
    }

    private static int findLastCompactionIndex(List<SessionEntry> activeBranch) {
        int lastIdx = -1;
        for (int i = 0; i < activeBranch.size(); i++) {
            if (activeBranch.get(i) instanceof SessionEntry.CompactionEntry) {
                lastIdx = i;
            }
        }
        return lastIdx;
    }

    private static List<SessionEntry> collectActiveWindow(List<SessionEntry> activeBranch, int lastCompactionIdx) {
        List<SessionEntry> windowEntries = new ArrayList<>();
        if (lastCompactionIdx >= 0) {
            SessionEntry.CompactionEntry latest = (SessionEntry.CompactionEntry) activeBranch.get(lastCompactionIdx);
            int firstKeptIdx = findEntryIndex(activeBranch, latest.firstKeptEntryId(), lastCompactionIdx);
            if (firstKeptIdx >= 0) {
                for (int i = firstKeptIdx; i < lastCompactionIdx; i++) {
                    collectIfMessageBearing(windowEntries, activeBranch.get(i));
                }
            }
            for (int i = lastCompactionIdx + 1; i < activeBranch.size(); i++) {
                collectIfMessageBearing(windowEntries, activeBranch.get(i));
            }
        } else {
            for (SessionEntry entry : activeBranch) {
                collectIfMessageBearing(windowEntries, entry);
            }
        }
        return windowEntries;
    }

    private static void collectIfMessageBearing(List<SessionEntry> out, SessionEntry entry) {
        if (entry instanceof SessionEntry.MessageEntry) {
            out.add(entry);
        } else if (entry instanceof SessionEntry.CustomEntry ce && ce.modelVisible()) {
            out.add(entry);
        }
    }

    private static boolean isToolMessage(SessionEntry entry) {
        return entry instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.ToolMessage;
    }

    private static int estimateEntryTokens(SessionEntry entry, TokenEstimator estimator) {
        if (entry instanceof SessionEntry.MessageEntry me) {
            return Math.max(0, estimator.estimateMessage(me.message()));
        }
        return Math.max(0, estimator.estimateMessages(SessionProjector.project(List.of(entry)).messages()));
    }

    private static int findEntryIndex(List<SessionEntry> branch, String entryId, int limitExclusive) {
        if (entryId == null || entryId.isBlank()) {
            return -1;
        }
        for (int i = 0; i < limitExclusive; i++) {
            if (entryId.equals(branch.get(i).id())) {
                return i;
            }
        }
        return -1;
    }
}
