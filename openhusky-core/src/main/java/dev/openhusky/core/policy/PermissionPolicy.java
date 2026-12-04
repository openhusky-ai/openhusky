package dev.openhusky.core.policy;

import dev.openhusky.core.tool.AgentTool;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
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
    private final String fingerprint;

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
        this.fingerprint = computeFingerprint(
                this.allowPatterns, this.approvalPatterns, this.denyPatterns,
                this.readOnlyDefault, this.writeDefault);
    }

    /**
     * Deterministic SHA-256 fingerprint across all policy rules and default decisions.
     * Independent pods constructing identical {@link PermissionPolicy} instances compute
     * identical fingerprints, while distinct policy configurations produce distinct fingerprints.
     */
    public String fingerprint() {
        return fingerprint;
    }

    private static String computeFingerprint(Set<String> allowPatterns,
                                             Set<String> approvalPatterns,
                                             Set<String> denyPatterns,
                                             Decision readOnlyDefault,
                                             Decision writeDefault) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            updatePatternSection(md, "allow", allowPatterns);
            updatePatternSection(md, "approval", approvalPatterns);
            updatePatternSection(md, "deny", denyPatterns);
            updateToken(md, "readOnlyDefault:" + readOnlyDefault.name());
            updateToken(md, "writeDefault:" + writeDefault.name());
            byte[] digest = md.digest();
            char[] hex = new char[digest.length * 2];
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0x0F];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void updatePatternSection(MessageDigest md, String section, Set<String> patterns) {
        List<String> sorted = new ArrayList<>(patterns);
        Collections.sort(sorted);
        updateToken(md, section + ":" + sorted.size());
        for (String p : sorted) {
            updateToken(md, p);
        }
    }

    private static void updateToken(MessageDigest md, String token) {
        byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
        md.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
        md.update(bytes);
        md.update((byte) '\n');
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
