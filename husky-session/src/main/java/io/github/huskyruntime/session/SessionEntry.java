package io.github.huskyruntime.session;

import io.github.huskyruntime.ai.model.Message;

import java.time.Instant;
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
        SessionEntry.CustomEntry {

    String id();

    String parentId();

    Instant timestamp();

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
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }

    /**
     * Durable shared domain/UI state patch (aligned with AG-UI STATE_DELTA, e.g. shopping cart updates).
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
            namespace = namespace == null ? "default" : namespace;
            patch = patch == null ? Map.of() : Map.copyOf(patch);
        }
    }

    record CustomEntry(
            String id,
            String parentId,
            Instant timestamp,
            String type,
            Map<String, Object> payload
    ) implements SessionEntry {
        public CustomEntry {
            id = Objects.requireNonNull(id, "id");
            timestamp = timestamp == null ? Instant.now() : timestamp;
            type = Objects.requireNonNull(type, "type");
            payload = payload == null ? Map.of() : Map.copyOf(payload);
        }
    }
}
