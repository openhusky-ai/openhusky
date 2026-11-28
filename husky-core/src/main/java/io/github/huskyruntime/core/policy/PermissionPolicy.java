package io.github.huskyruntime.core.policy;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Fail-closed tool permission policy.
 * By default nothing is allowed unless explicitly permitted via {@link Builder#allow(String...)}
 * or {@link Builder#requireApproval(String...)}. Supports exact names and prefix wildcards (e.g. "mcp:inventory/*").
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

    private PermissionPolicy(Set<String> allowPatterns, Set<String> approvalPatterns, Set<String> denyPatterns) {
        this.allowPatterns = Set.copyOf(allowPatterns);
        this.approvalPatterns = Set.copyOf(approvalPatterns);
        this.denyPatterns = Set.copyOf(denyPatterns);
    }

    public static Builder failClosed() {
        return new Builder();
    }

    public static PermissionPolicy allowAll() {
        return failClosed().allow("*").build();
    }

    public Decision evaluate(String toolName) {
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
        return Decision.DENY;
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

        public PermissionPolicy build() {
            return new PermissionPolicy(allowPatterns, approvalPatterns, denyPatterns);
        }
    }
}
