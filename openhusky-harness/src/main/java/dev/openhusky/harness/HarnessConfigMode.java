package dev.openhusky.harness;

import java.util.Locale;

/**
 * Controls whether OpenHusky Harness configuration endpoints allow mutations or operate in read-only demo mode.
 */
public enum HarnessConfigMode {
    EDITABLE("editable"),
    READONLY("readonly");

    private final String id;

    HarnessConfigMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static HarnessConfigMode fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            return EDITABLE;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "editable", "readwrite", "rw" -> EDITABLE;
            case "readonly", "read-only", "ro", "locked" -> READONLY;
            default -> throw new IllegalArgumentException(
                    "Invalid config mode '" + raw + "' (expected 'editable' or 'readonly')");
        };
    }
}
