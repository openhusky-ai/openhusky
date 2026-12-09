package dev.openhusky.core.subagent;

import java.util.Locale;

/**
 * Policy controlling what happens to a running background subagent when its parent session aborts
 * (RFC-018 §3.2).
 */
public enum ParentClosePolicy {
    /**
     * Default: cancel the background subagent when the parent run aborts.
     */
    CANCEL_ON_PARENT_ABORT,
    /**
     * Allow the background subagent to continue running even if the parent run aborts.
     */
    DETACH;

    public static ParentClosePolicy parse(String raw, ParentClosePolicy defaultPolicy) {
        if (raw == null || raw.isBlank()) {
            return defaultPolicy != null ? defaultPolicy : CANCEL_ON_PARENT_ABORT;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("CANCEL_ON_PARENT_ABORT".equals(normalized) || "CANCEL".equals(normalized)) {
            return CANCEL_ON_PARENT_ABORT;
        }
        if ("DETACH".equals(normalized)) {
            return DETACH;
        }
        throw new IllegalArgumentException(
                "Unsupported parent_close_policy: '" + raw + "' (expected 'cancel_on_parent_abort' or 'detach')");
    }
}
