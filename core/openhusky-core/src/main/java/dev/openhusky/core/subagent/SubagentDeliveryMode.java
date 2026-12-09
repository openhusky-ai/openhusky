package dev.openhusky.core.subagent;

import java.util.Locale;

/**
 * Delivery policy for background subagent completion reports (RFC-018 §3.2).
 */
public enum SubagentDeliveryMode {
    /**
     * Default: publish a non-destructive {@code Command.Inject} to the parent session and wake it
     * if idle (subject to HITL suspend guard and manager wakeup settings).
     */
    WAKEUP,
    /**
     * Store the result in {@link BackgroundTaskStore} only; do not inject or wake the parent.
     * The parent retrieves results on demand via {@code get_subagent_result}.
     */
    QUIET;

    public static SubagentDeliveryMode parse(String raw, SubagentDeliveryMode defaultMode) {
        if (raw == null || raw.isBlank()) {
            return defaultMode != null ? defaultMode : WAKEUP;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("WAKEUP".equals(normalized)) {
            return WAKEUP;
        }
        if ("QUIET".equals(normalized)) {
            return QUIET;
        }
        throw new IllegalArgumentException(
                "Unsupported report_delivery mode: '" + raw + "' (expected 'wakeup' or 'quiet')");
    }
}
