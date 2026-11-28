package io.github.huskyruntime.session;

import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic single-pass projector over an ordered session branch.
 * Computes model-visible {@link Message}s (starting from the latest {@link SessionEntry.CompactionEntry}),
 * folded shared state ({@link SessionEntry.StatePatchEntry}), latest title ({@link SessionEntry.SessionInfoEntry}),
 * and active model ({@link SessionEntry.ModelChangeEntry}).
 */
public final class SessionProjector {

    private SessionProjector() {}

    public static List<Message> deriveMessages(List<SessionEntry> branch) {
        return project(branch).messages();
    }

    public static SessionProjection project(List<SessionEntry> branch) {
        if (branch == null || branch.isEmpty()) {
            return new SessionProjection(List.of(), Map.of(), null, null);
        }

        int lastCompactionIdx = -1;
        Map<String, Map<String, Object>> state = new LinkedHashMap<>();
        String title = null;
        SessionEntry.ModelChangeEntry activeModel = null;

        for (int i = 0; i < branch.size(); i++) {
            SessionEntry entry = branch.get(i);
            switch (entry) {
                case SessionEntry.CompactionEntry ignored -> lastCompactionIdx = i;
                case SessionEntry.StatePatchEntry sp -> applyStatePatch(state, sp);
                case SessionEntry.SessionInfoEntry si -> {
                    if (si.title() != null) {
                        title = si.title();
                    }
                }
                case SessionEntry.ModelChangeEntry mc -> activeModel = mc;
                case SessionEntry.MessageEntry ignored -> {}
                case SessionEntry.CustomEntry ignored -> {}
            }
        }

        List<Message> messages = new ArrayList<>();
        int startIdx = 0;

        if (lastCompactionIdx >= 0) {
            SessionEntry.CompactionEntry compaction = (SessionEntry.CompactionEntry) branch.get(lastCompactionIdx);
            messages.add(Message.UserMessage.of(
                    "<compacted_history>\n" + compaction.summary() + "\n</compacted_history>",
                    Map.of("compactionEntryId", compaction.id())
            ));

            int firstKeptIdx = findEntryIndex(branch, compaction.firstKeptEntryId(), lastCompactionIdx);
            if (firstKeptIdx >= 0) {
                for (int i = firstKeptIdx; i < lastCompactionIdx; i++) {
                    appendModelVisibleMessage(messages, branch.get(i));
                }
            }
            startIdx = lastCompactionIdx + 1;
        }

        for (int i = startIdx; i < branch.size(); i++) {
            appendModelVisibleMessage(messages, branch.get(i));
        }

        return new SessionProjection(messages, state, title, activeModel);
    }

    /**
     * Extracts plain searchable text from any {@link SessionEntry} for text-query matching and FTS indexing.
     */
    public static String searchableText(SessionEntry entry) {
        if (entry == null) {
            return "";
        }
        return switch (entry) {
            case SessionEntry.MessageEntry me -> extractMessageText(me.message());
            case SessionEntry.CompactionEntry ce -> ce.summary();
            case SessionEntry.StatePatchEntry sp -> {
                StringBuilder sb = new StringBuilder(sp.namespace());
                for (Map.Entry<String, Object> kv : sp.patch().entrySet()) {
                    sb.append(' ').append(kv.getKey());
                    if (kv.getValue() != null) {
                        sb.append(' ').append(kv.getValue());
                    }
                }
                yield sb.toString();
            }
            case SessionEntry.ModelChangeEntry mc -> {
                StringBuilder sb = new StringBuilder();
                if (mc.providerId() != null) {
                    sb.append(mc.providerId()).append(' ');
                }
                sb.append(mc.modelId());
                if (mc.reasoningEffort() != null) {
                    sb.append(' ').append(mc.reasoningEffort());
                }
                yield sb.toString();
            }
            case SessionEntry.SessionInfoEntry si -> si.title() != null ? si.title() : "";
            case SessionEntry.CustomEntry ce -> {
                StringBuilder sb = new StringBuilder(ce.type());
                if (!ce.payload().isEmpty()) {
                    sb.append(' ').append(SessionJsonCodec.writeValueAsString(ce.payload()));
                }
                yield sb.toString();
            }
        };
    }

    private static void applyStatePatch(Map<String, Map<String, Object>> state, SessionEntry.StatePatchEntry sp) {
        Map<String, Object> nsMap = state.computeIfAbsent(sp.namespace(), ignored -> new LinkedHashMap<>());
        for (Map.Entry<String, Object> kv : sp.patch().entrySet()) {
            if (kv.getValue() == null) {
                nsMap.remove(kv.getKey());
            } else {
                nsMap.put(kv.getKey(), kv.getValue());
            }
        }
    }

    private static void appendModelVisibleMessage(List<Message> messages, SessionEntry entry) {
        switch (entry) {
            case SessionEntry.MessageEntry me -> messages.add(me.message());
            case SessionEntry.CustomEntry ce -> {
                if (ce.modelVisible()) {
                    messages.add(projectCustomEntry(ce));
                }
            }
            default -> {}
        }
    }

    private static Message projectCustomEntry(SessionEntry.CustomEntry ce) {
        String body;
        if (ce.payload().isEmpty()) {
            body = "";
        } else if (ce.payload().size() == 1 && ce.payload().get("summary") instanceof String s) {
            body = s;
        } else if (ce.payload().size() == 1 && ce.payload().get("text") instanceof String s) {
            body = s;
        } else {
            body = SessionJsonCodec.writeValueAsString(ce.payload());
        }
        String formatted = body.isEmpty()
                ? "<" + ce.type() + "/>"
                : "<" + ce.type() + ">\n" + body + "\n</" + ce.type() + ">";
        return Message.UserMessage.of(
                formatted,
                Map.of("customEntryId", ce.id(), "customEntryType", ce.type())
        );
    }

    private static String extractMessageText(Message message) {
        if (message == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : message.content()) {
            switch (block) {
                case ContentBlock.TextBlock tb -> appendToken(sb, tb.text());
                case ContentBlock.ThinkingBlock th -> appendToken(sb, th.thinking());
                case ContentBlock.ToolCallBlock tc -> {
                    appendToken(sb, tc.name());
                    appendToken(sb, tc.argumentsJson());
                }
                case ContentBlock.ToolResultBlock tr -> {
                    appendToken(sb, tr.toolName());
                    appendToken(sb, tr.plainText());
                }
                case ContentBlock.ImageBlock ignored -> {}
            }
        }
        return sb.toString();
    }

    private static void appendToken(StringBuilder sb, String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        if (!sb.isEmpty()) {
            sb.append(' ');
        }
        sb.append(token);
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
