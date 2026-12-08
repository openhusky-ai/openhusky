package dev.openhusky.session;

import java.util.Objects;

/**
 * O(1) metadata + folded {@link BranchSnapshot} view of a session's active head,
 * avoiding full-branch or active-window entry reads for control-plane &amp; status queries.
 */
public record SessionHead(
        SessionHeader header,
        String activeLeafId,
        long fencingEpoch,
        BranchSnapshot snapshot
) {
    public SessionHead {
        header = Objects.requireNonNull(header, "header");
        snapshot = snapshot == null ? BranchSnapshot.EMPTY : snapshot;
    }

    public static SessionHead fromWindow(ActiveSessionWindow window) {
        Objects.requireNonNull(window, "window");
        return new SessionHead(
                window.header(),
                window.activeLeafId(),
                window.fencingEpoch(),
                BranchSnapshot.fromProjection(window.project())
        );
    }
}
