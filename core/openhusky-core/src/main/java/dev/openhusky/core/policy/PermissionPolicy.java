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
import java.util.Optional;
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
    private final PermissionPolicy compositeFirst;
    private final PermissionPolicy compositeSecond;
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
        this.compositeFirst = null;
        this.compositeSecond = null;
        this.fingerprint = computeFingerprint(
                this.allowPatterns, this.approvalPatterns, this.denyPatterns,
                this.readOnlyDefault, this.writeDefault);
    }

    private PermissionPolicy(PermissionPolicy compositeFirst, PermissionPolicy compositeSecond) {
        this.allowPatterns = Set.of();
        this.approvalPatterns = Set.of();
        this.denyPatterns = Set.of();
        this.readOnlyDefault = Decision.DENY;
        this.writeDefault = Decision.DENY;
        this.compositeFirst = Objects.requireNonNull(compositeFirst, "compositeFirst");
        this.compositeSecond = Objects.requireNonNull(compositeSecond, "compositeSecond");
        this.fingerprint = computeCompositeFingerprint(compositeFirst.fingerprint(), compositeSecond.fingerprint());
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

    private static String computeCompositeFingerprint(String fp1, String fp2) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            updateToken(md, "strictest:2");
            if (fp1.compareTo(fp2) <= 0) {
                updateToken(md, fp1);
                updateToken(md, fp2);
            } else {
                updateToken(md, fp2);
                updateToken(md, fp1);
            }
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

    /**
     * Composes two {@link PermissionPolicy} instances using strictest-wins semantics
     * ({@code DENY > REQUIRE_APPROVAL > ALLOW}).
     */
    public static PermissionPolicy strictest(PermissionPolicy first, PermissionPolicy second) {
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        if (first == second || first.fingerprint().equals(second.fingerprint())) {
            return first;
        }
        return new PermissionPolicy(first, second);
    }

    /**
     * Evaluates only explicit {@code deny}, {@code requireApproval}, and {@code allow} rules
     * in strict precedence order without applying {@code readOnlyDefault} or {@code writeDefault}.
     */
    public Optional<Decision> evaluateExplicitRule(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return Optional.of(Decision.DENY);
        }
        if (compositeFirst != null && compositeSecond != null) {
            Optional<Decision> d1 = compositeFirst.evaluateExplicitRule(toolName);
            Optional<Decision> d2 = compositeSecond.evaluateExplicitRule(toolName);
            if (d1.isPresent() && d2.isPresent()) {
                return Optional.of(stricterDecision(d1.get(), d2.get()));
            }
            return d1.isPresent() ? d1 : d2;
        }
        if (matchesAny(denyPatterns, toolName)) {
            return Optional.of(Decision.DENY);
        }
        if (matchesAny(approvalPatterns, toolName)) {
            return Optional.of(Decision.REQUIRE_APPROVAL);
        }
        if (matchesAny(allowPatterns, toolName)) {
            return Optional.of(Decision.ALLOW);
        }
        return Optional.empty();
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
        if (compositeFirst != null && compositeSecond != null) {
            return stricterDecision(
                    compositeFirst.evaluate(toolName, isReadOnly),
                    compositeSecond.evaluate(toolName, isReadOnly));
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

    private static Decision stricterDecision(Decision a, Decision b) {
        if (a == Decision.DENY || b == Decision.DENY) {
            return Decision.DENY;
        }
        if (a == Decision.REQUIRE_APPROVAL || b == Decision.REQUIRE_APPROVAL) {
            return Decision.REQUIRE_APPROVAL;
        }
        return Decision.ALLOW;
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
