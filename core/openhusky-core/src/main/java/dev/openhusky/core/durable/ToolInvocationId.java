package dev.openhusky.core.durable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

/**
 * Globally unique, step-scoped identity of a single tool invocation inside a durable turn
 * (RFC-028 §6.1).
 */
public record ToolInvocationId(
        String turnId,
        String assistantMessageEntryId,
        String toolCallId
) {
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public ToolInvocationId {
        if (turnId == null || turnId.isBlank()) {
            throw new IllegalArgumentException("turnId must not be blank");
        }
        if (assistantMessageEntryId == null || assistantMessageEntryId.isBlank()) {
            throw new IllegalArgumentException("assistantMessageEntryId must not be blank");
        }
        if (toolCallId == null || toolCallId.isBlank()) {
            throw new IllegalArgumentException("toolCallId must not be blank");
        }
        turnId = turnId.trim();
        assistantMessageEntryId = assistantMessageEntryId.trim();
        toolCallId = toolCallId.trim();
    }

    /**
     * Computes the canonical bounded 69-character UTF-8 idempotency key:
     * {@code "ohv1:" + lowerHex(SHA-256(utf8(sessionId + "\0" + turnId + "\0" + assistantMessageEntryId + "\0" + toolCallId)))}.
     */
    public String durableIdempotencyKey(String sessionId) {
        return computeIdempotencyKey(sessionId, turnId, assistantMessageEntryId, toolCallId);
    }

    /**
     * Canonical composite string suitable for {@code StatePatchEntry.invocationId} provenance and logging.
     */
    public String canonicalKey() {
        return turnId + ":" + assistantMessageEntryId + ":" + toolCallId;
    }

    /**
     * Computes the universal bounded 69-char downstream idempotency key (RFC-028 §1, §3.1, §6.1).
     */
    public static String computeIdempotencyKey(
            String sessionId,
            String logicalRunId,
            String assistantMessageEntryId,
            String toolCallId
    ) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(logicalRunId, "logicalRunId");
        Objects.requireNonNull(assistantMessageEntryId, "assistantMessageEntryId");
        Objects.requireNonNull(toolCallId, "toolCallId");
        String input = sessionId + '\0' + logicalRunId + '\0' + assistantMessageEntryId + '\0' + toolCallId;
        return "ohv1:" + sha256LowerHex(input);
    }

    /**
     * Computes the lowercase 64-character SHA-256 hex digest of UTF-8 {@code input}.
     */
    public static String sha256LowerHex(String input) {
        Objects.requireNonNull(input, "input");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
