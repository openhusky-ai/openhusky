package dev.openhusky.core.schedule;

import java.util.Locale;

/**
 * Policy controlling behavior when a scheduled wakeup tick fires while the target session is
 * already leased (busy) or suspended awaiting HITL approval (RFC-019 §4.2).
 */
public enum OverlapPolicy {
    /**
     * Publish {@code Command.Inject} into {@code RunControlPlane}; consumed at the next step
     * boundary if busy (0 skipped tools) or after {@code resumeApproval} if suspended.
     */
    INJECT_AT_STEP,

    /**
     * Checked before publishing {@code Command.Inject}: if the session is currently leased or
     * suspended awaiting HITL approval, skip this tick cleanly and advance {@code nextRunAt}.
     */
    SKIP_IF_BUSY;

    public static OverlapPolicy parse(String raw, OverlapPolicy defaultPolicy) {
        if (raw == null || raw.isBlank()) {
            return defaultPolicy;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("INJECT_AT_STEP".equals(normalized) || "INJECT".equals(normalized)) {
            return INJECT_AT_STEP;
        }
        if ("SKIP_IF_BUSY".equals(normalized) || "SKIP".equals(normalized)) {
            return SKIP_IF_BUSY;
        }
        throw new IllegalArgumentException(
                "Unsupported overlap_policy: '" + raw + "' (expected 'skip_if_busy' or 'inject_at_step')");
    }
}
