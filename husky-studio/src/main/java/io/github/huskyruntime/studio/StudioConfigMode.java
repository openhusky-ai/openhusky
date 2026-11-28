package io.github.huskyruntime.studio;

import java.util.Locale;

/**
 * Controls whether Husky Studio configuration endpoints allow mutations or operate in read-only demo mode.
 */
public enum StudioConfigMode {
    EDITABLE("editable"),
    READONLY("readonly");

    private final String id;

    StudioConfigMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static StudioConfigMode fromString(String raw) {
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
