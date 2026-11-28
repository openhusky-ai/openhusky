package io.github.huskyruntime.session;

import io.github.huskyruntime.ai.model.Message;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable append-only session tree node (inspired by pi's JSONL tree and dsh's SessionEvent log).
 * Every entry points to its {@code parentId}, enabling non-destructive compaction, fork, and rewind.
 */
public sealed interface SessionEntry permits
        SessionEntry.MessageEntry,
        SessionEntry.CompactionEntry,
        SessionEntry.StatePatchEntry,
        SessionEntry.ModelChangeEntry,
        SessionEntry.SessionInfoEntry,
        SessionEntry.CustomEntry {

    String id();

    String parentId();

    Instant timestamp();

    private static Map<String, Object> unmodifiableMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    record MessageEntry(
            String id,
            String parentId,
            Instant timestamp,
            Message message
    ) implements SessionEntry {
        public MessageEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            message = Objects.requireNonNull(message, "message");
        }
    }

    /**
     * Non-destructive compaction anchor: historical entries before {@code firstKeptEntryId} remain intact
     * for audit/replay/fork, while {@link SessionProjector} starts model history from this summary.
     */
    record CompactionEntry(
            String id,
            String parentId,
            Instant timestamp,
            String summary,
            String firstKeptEntryId,
            int tokensBefore,
            Map<String, Object> metadata
    ) implements SessionEntry {
        public CompactionEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            summary = Objects.requireNonNull(summary, "summary");
            metadata = unmodifiableMap(metadata);
        }
    }

    /**
     * Durable shared domain/UI state patch (aligned with AG-UI STATE_DELTA, e.g. shopping cart updates).
     * A {@code null} value for a key deletes that key during state folding.
     */
    record StatePatchEntry(
            String id,
            String parentId,
            Instant timestamp,
            String namespace,
            Map<String, Object> patch
    ) implements SessionEntry {
        public StatePatchEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            namespace = (namespace == null || namespace.isBlank()) ? "default" : namespace;
            patch = unmodifiableMap(patch);
        }
    }

    /**
     * Records an active model or reasoning effort change on the branch so restarts restore it cleanly.
     */
    record ModelChangeEntry(
            String id,
            String parentId,
            Instant timestamp,
            String providerId,
            String modelId,
            String reasoningEffort
    ) implements SessionEntry {
        public ModelChangeEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            modelId = Objects.requireNonNull(modelId, "modelId");
        }
    }

    /**
     * Append-only update to session display title and metadata (latest entry on branch wins).
     */
    record SessionInfoEntry(
            String id,
            String parentId,
            Instant timestamp,
            String title,
            Map<String, Object> metadata
    ) implements SessionEntry {
        public SessionInfoEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            metadata = unmodifiableMap(metadata);
        }
    }

    /**
     * Extension/plugin entry or branch summary. When {@code modelVisible == true},
     * {@link SessionProjector} projects it into a {@link Message.UserMessage} in the model context.
     */
    record CustomEntry(
            String id,
            String parentId,
            Instant timestamp,
            String type,
            Map<String, Object> payload,
            boolean modelVisible
    ) implements SessionEntry {
        public CustomEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            type = Objects.requireNonNull(type, "type");
            payload = unmodifiableMap(payload);
        }

        public CustomEntry(
                String id,
                String parentId,
                Instant timestamp,
                String type,
                Map<String, Object> payload
        ) {
            this(id, parentId, timestamp, type, payload, false);
        }
    }
}
