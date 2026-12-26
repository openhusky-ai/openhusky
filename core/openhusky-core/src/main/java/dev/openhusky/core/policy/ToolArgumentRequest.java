package dev.openhusky.core.policy;

import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.StateSnapshotFreezer;

import java.math.BigInteger;
import java.util.Map;
import java.util.Objects;

/**
 * Deep read-only request snapshot passed to {@link ToolArgumentPolicy#evaluate(ToolArgumentRequest)}
 * (RFC-034 §2.1).
 *
 * <p>Both {@link #arguments()} (preserving JSON {@code null} values and elements) and
 * {@link #state()} are isolated immutable projections; policies cannot mutate runtime state or
 * tool arguments through this request.</p>
 */
public record ToolArgumentRequest(
        String toolName,
        Map<String, Object> arguments,
        Principal principal,
        String sessionId,
        String runId,
        String profileId,
        boolean readOnly,
        Map<String, Map<String, Object>> state
) {
    public ToolArgumentRequest {
        toolName = Objects.requireNonNull(toolName, "toolName");
        if (toolName.isBlank()) {
            throw new IllegalArgumentException("toolName must not be blank");
        }
        arguments = freezeArguments(arguments);
        principal = principal == null ? Principal.anonymous() : principal;
        sessionId = sessionId == null ? "" : sessionId;
        runId = runId == null ? "" : runId;
        profileId = (profileId == null || profileId.isBlank()) ? null : profileId;
        state = StateSnapshotFreezer.freezeState(state);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> freezeArguments(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return Map.of();
        }
        return (Map<String, Object>) StateSnapshotFreezer.deepFreeze(arguments);
    }

    /**
     * Reads an exact JSON integer argument as a {@code long}.
     *
     * <p>Accepts only exact integer types ({@link Byte}, {@link Short}, {@link Integer},
     * {@link Long}, and in-range {@link BigInteger}). Rejects missing keys, {@code null},
     * floating-point numbers (including integral-valued floats), {@link java.math.BigDecimal},
     * strings, booleans, containers, and integer overflow with {@link IllegalArgumentException}.</p>
     */
    public long requireLong(String key) {
        if (key == null || !arguments.containsKey(key)) {
            throw new IllegalArgumentException("Missing required integer argument");
        }
        Object value = arguments.get(key);
        if (value == null) {
            throw new IllegalArgumentException("Required integer argument is null");
        }
        if (value instanceof Long l) {
            return l;
        }
        if (value instanceof Integer i) {
            return i.longValue();
        }
        if (value instanceof Short s) {
            return s.longValue();
        }
        if (value instanceof Byte b) {
            return b.longValue();
        }
        if (value instanceof BigInteger bi) {
            try {
                return bi.longValueExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("Integer argument overflows long range", ex);
            }
        }
        throw new IllegalArgumentException("Argument must be an exact JSON integer");
    }
}
