package io.github.huskyruntime.core.policy;

import io.github.huskyruntime.core.tool.AgentTool;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Fail-closed tool permission policy.
 * By default nothing is allowed unless explicitly permitted via {@link Builder#allow(String...)},
 * {@link Builder#requireApproval(String...)}, or read-only/write default rules.
 * Supports exact names and prefix wildcards (e.g. "mcp:inventory/*").
 */
public final class PermissionPolicy {

    public enum Decision {
        ALLOW,
        REQUIRE_APPROVAL,
        DENY
    }

    private final Set<String> allowPatterns;
    private final Set<String> approvalPatterns;
    private final Set<String> denyPatterns;
    private final Decision readOnlyDefault;
    private final Decision writeDefault;

    private PermissionPolicy(Set<String> allowPatterns,
                             Set<String> approvalPatterns,
                             Set<String> denyPatterns,
                             Decision readOnlyDefault,
                             Decision writeDefault) {
        this.allowPatterns = Set.copyOf(allowPatterns);
        this.approvalPatterns = Set.copyOf(approvalPatterns);
        this.denyPatterns = Set.copyOf(denyPatterns);
        this.readOnlyDefault = readOnlyDefault != null ? readOnlyDefault : Decision.DENY;
        this.writeDefault = writeDefault != null ? writeDefault : Decision.DENY;
    }

    public static Builder failClosed() {
        return new Builder();
    }

    public static PermissionPolicy allowAll() {
        return failClosed().allow("*").build();
    }

    /**
     * Preset allowing tools with {@link AgentTool#readOnly()} {@code == true} and denying all other tools.
     */
    public static PermissionPolicy readOnly() {
        return failClosed().allowReadOnlyTools().build();
    }

    /**
     * Preset allowing tools with {@link AgentTool#readOnly()} {@code == true} and requiring approval for writes.
     */
    public static PermissionPolicy requireApprovalForWrites() {
        return failClosed().allowReadOnlyTools().requireApprovalForWrites().build();
    }

    public Decision evaluate(AgentTool tool) {
        if (tool == null) {
            return Decision.DENY;
        }
        return evaluate(tool.spec().name(), tool.readOnly());
    }

    public Decision evaluate(String toolName) {
        return evaluate(toolName, false);
    }

    private Decision evaluate(String toolName, boolean isReadOnly) {
        if (toolName == null || toolName.isBlank()) {
            return Decision.DENY;
        }
        if (matchesAny(denyPatterns, toolName)) {
            return Decision.DENY;
        }
        if (matchesAny(approvalPatterns, toolName)) {
            return Decision.REQUIRE_APPROVAL;
        }
        if (matchesAny(allowPatterns, toolName)) {
            return Decision.ALLOW;
        }
        return isReadOnly ? readOnlyDefault : writeDefault;
    }

    private static boolean matchesAny(Set<String> patterns, String toolName) {
        for (String pattern : patterns) {
            if ("*".equals(pattern) || pattern.equals(toolName)) {
                return true;
            }
            if (pattern.endsWith("*") && toolName.startsWith(pattern.substring(0, pattern.length() - 1))) {
                return true;
            }
        }
        return false;
    }

    public static final class Builder {
        private final Set<String> allowPatterns = new LinkedHashSet<>();
        private final Set<String> approvalPatterns = new LinkedHashSet<>();
        private final Set<String> denyPatterns = new LinkedHashSet<>();
        private Decision readOnlyDefault = Decision.DENY;
        private Decision writeDefault = Decision.DENY;

        public Builder allow(String... patterns) {
            if (patterns != null) {
                for (String p : patterns) {
                    if (p != null && !p.isBlank()) {
                        allowPatterns.add(p.trim());
                    }
                }
            }
            return this;
        }

        public Builder requireApproval(String... patterns) {
            if (patterns != null) {
                for (String p : patterns) {
                    if (p != null && !p.isBlank()) {
                        approvalPatterns.add(p.trim());
                    }
                }
            }
            return this;
        }

        public Builder deny(String... patterns) {
            if (patterns != null) {
                for (String p : patterns) {
                    if (p != null && !p.isBlank()) {
                        denyPatterns.add(p.trim());
                    }
                }
            }
            return this;
        }

        public Builder allowReadOnlyTools() {
            this.readOnlyDefault = Decision.ALLOW;
            return this;
        }

        public Builder requireApprovalForWrites() {
            this.writeDefault = Decision.REQUIRE_APPROVAL;
            return this;
        }

        public Builder defaultReadOnlyDecision(Decision decision) {
            this.readOnlyDefault = Objects.requireNonNull(decision, "decision");
            return this;
        }

        public Builder defaultWriteDecision(Decision decision) {
            this.writeDefault = Objects.requireNonNull(decision, "decision");
            return this;
        }

        public PermissionPolicy build() {
            return new PermissionPolicy(allowPatterns, approvalPatterns, denyPatterns, readOnlyDefault, writeDefault);
        }
    }
}
