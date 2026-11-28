package io.github.huskyruntime.session;

import java.time.Instant;
import java.util.Objects;

/**
 * Single JSONL record representation used by {@link JsonlSessionStore}.
 */
sealed interface JsonlLine permits JsonlLine.HeaderLine, JsonlLine.EntryLine, JsonlLine.LeafLine {

    record HeaderLine(SessionHeader header) implements JsonlLine {
        public HeaderLine {
            header = Objects.requireNonNull(header, "header");
        }
    }

    record EntryLine(SessionEntry entry) implements JsonlLine {
        public EntryLine {
            entry = Objects.requireNonNull(entry, "entry");
        }
    }

    record LeafLine(String leafId, Instant timestamp) implements JsonlLine {
        public LeafLine {
            leafId = Objects.requireNonNull(leafId, "leafId");
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }
    }
}
