package dev.openhusky.a2a.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * Canonical A2A task lifecycle states using kebab-case wire values.
 */
public enum A2aTaskState {
    SUBMITTED("submitted", false),
    WORKING("working", false),
    INPUT_REQUIRED("input-required", false),
    AUTH_REQUIRED("auth-required", false),
    COMPLETED("completed", true),
    FAILED("failed", true),
    CANCELED("canceled", true),
    REJECTED("rejected", true);

    private final String wireValue;
    private final boolean terminal;

    A2aTaskState(String wireValue, boolean terminal) {
        this.wireValue = wireValue;
        this.terminal = terminal;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    public boolean isTerminal() {
        return terminal;
    }

    /**
     * Tolerantly parses kebab-case ({@code "input-required"}), snake_case ({@code "input_required"}),
     * enum names ({@code "INPUT_REQUIRED"}), and A2A v1.0 proto enum prefixes ({@code "TASK_STATE_INPUT_REQUIRED"}).
     */
    @JsonCreator
    public static A2aTaskState fromWireValue(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("A2A task state must not be blank");
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("task_state_")) {
            normalized = normalized.substring("task_state_".length());
        }
        normalized = normalized.replace('_', '-');
        if ("cancelled".equals(normalized)) {
            return CANCELED;
        }
        for (A2aTaskState state : values()) {
            if (state.wireValue.equals(normalized)) {
                return state;
            }
        }
        throw new IllegalArgumentException("Unknown A2A task state: " + value);
    }
}
