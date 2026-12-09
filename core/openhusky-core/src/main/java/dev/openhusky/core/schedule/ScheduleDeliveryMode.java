package dev.openhusky.core.schedule;

import java.util.Locale;

/**
 * Delivery policy when a scheduled wakeup fires (RFC-018 §3.3).
 */
public enum ScheduleDeliveryMode {
    /**
     * Publishes {@code Command.Inject} and wakes the session if idle (and not suspended on HITL).
     */
    WAKEUP,
    /**
     * Publishes {@code Command.Inject} with {@code wakeOnIdle = false} so it is consumed on the
     * next active step or user-initiated turn without waking an idle session.
     */
    QUIET;

    public static ScheduleDeliveryMode parse(String raw, ScheduleDeliveryMode defaultMode) {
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
        throw new IllegalArgumentException("Unsupported schedule delivery_mode: '" + raw + "' (expected 'wakeup' or 'quiet')");
    }
}
