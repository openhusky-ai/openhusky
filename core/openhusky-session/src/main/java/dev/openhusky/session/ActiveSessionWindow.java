package dev.openhusky.session;

import java.util.List;
import java.util.Objects;

/**
 * Self-contained active window of a session starting from the latest self-contained
 * {@link SessionEntry.CompactionEntry} boundary (or root when uncompacted) through {@code activeLeafId}.
 */
public record ActiveSessionWindow(
        SessionHeader header,
        String activeLeafId,
        long fencingEpoch,
        List<SessionEntry> entries
) {
    public ActiveSessionWindow {
        header = Objects.requireNonNull(header, "header");
        entries = entries == null ? List.of() : List.copyOf(entries);
    }

    public SessionProjection project() {
        return SessionProjector.project(entries);
    }
}
