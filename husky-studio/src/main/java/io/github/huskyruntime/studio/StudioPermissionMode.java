package io.github.huskyruntime.studio;

import io.github.huskyruntime.core.policy.PermissionPolicy;

import java.util.Locale;

/**
 * Standard live-switchable permission modes exposed by Husky Studio.
 */
public enum StudioPermissionMode {
    READ_ONLY(
            "read-only",
            "Read-Only",
            "Allows read-only inspection tools; denies writes and shell execution.",
            PermissionPolicy.readOnly()
    ),
    APPROVAL_REQUIRED(
            "approval-required",
            "Approval",
            "Allows read-only tools; requires HITL approval for writes and shell execution.",
            PermissionPolicy.requireApprovalForWrites()
    ),
    AUTO_ACCEPT_EDITS(
            "auto-accept-edits",
            "Auto-Edits",
            "Auto-approves write_file and edit_file; requires HITL approval for shell_exec and transactional actions.",
            PermissionPolicy.failClosed()
                    .allowReadOnlyTools()
                    .allow("write_file", "edit_file")
                    .requireApproval("shell_exec", "add_to_cart", "issue_refund")
                    .defaultWriteDecision(PermissionPolicy.Decision.REQUIRE_APPROVAL)
                    .build()
    ),
    FULL_ACCESS(
            "full-access",
            "Full Access",
            "Allows all enabled tools without interactive approval prompts.",
            PermissionPolicy.allowAll()
    );

    private final String id;
    private final String label;
    private final String description;
    private final PermissionPolicy policy;

    StudioPermissionMode(String id, String label, String description, PermissionPolicy policy) {
        this.id = id;
        this.label = label;
        this.description = description;
        this.policy = policy;
    }

    public String id() {
        return id;
    }

    public String label() {
        return label;
    }

    public String description() {
        return description;
    }

    public PermissionPolicy policy() {
        return policy;
    }

    public static StudioPermissionMode fromId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Permission mode must not be blank");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        for (StudioPermissionMode mode : values()) {
            if (mode.id.equals(norm)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("Unknown permission mode: " + raw);
    }
}
