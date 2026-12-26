package dev.openhusky.core.policy;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.AgentTool;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;

/**
 * Fail-closed tool permission policy.
 * By default nothing is allowed unless explicitly permitted via {@link Builder#allow(String...)},
 * {@link Builder#requireApproval(String...)}, or read-only/write default rules.
 * Supports exact names, prefix wildcards (e.g. "mcp:inventory/*"), and optional synchronous
 * argument-level rules ({@link Builder#argumentPolicy(String, String, ToolArgumentPolicy)}).
 */
public final class PermissionPolicy {

    private static final Pattern RULE_ID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    public enum Decision {
        ALLOW,
        REQUIRE_APPROVAL,
        DENY
    }

    /**
     * Outcome of evaluating a tool call with argument-level rules (RFC-034 §2).
     */
    public record ArgumentEvaluation(
            Decision decision,
            boolean controlled,
            String ruleId,
            boolean policyError,
            String reason,
            long durationNanos
    ) {
        public ArgumentEvaluation {
            decision = Objects.requireNonNull(decision, "decision");
        }
    }

    private record ArgumentRule(String pattern, String ruleId, ToolArgumentPolicy policy) {
        boolean matches(String toolName) {
            return matchesPattern(pattern, toolName);
        }
    }

    private final Set<String> allowPatterns;
    private final Set<String> approvalPatterns;
    private final Set<String> denyPatterns;
    private final Decision readOnlyDefault;
    private final Decision writeDefault;
    private final List<ArgumentRule> argumentRules;
    private final PermissionPolicy compositeFirst;
    private final PermissionPolicy compositeSecond;
    private final boolean hasArgumentPolicies;
    private final String fingerprint;

    private PermissionPolicy(Set<String> allowPatterns,
                             Set<String> approvalPatterns,
                             Set<String> denyPatterns,
                             Decision readOnlyDefault,
                             Decision writeDefault,
                             List<ArgumentRule> argumentRules) {
        this.allowPatterns = Set.copyOf(allowPatterns);
        this.approvalPatterns = Set.copyOf(approvalPatterns);
        this.denyPatterns = Set.copyOf(denyPatterns);
        this.readOnlyDefault = readOnlyDefault != null ? readOnlyDefault : Decision.DENY;
        this.writeDefault = writeDefault != null ? writeDefault : Decision.DENY;
        if (argumentRules == null || argumentRules.isEmpty()) {
            this.argumentRules = List.of();
        } else {
            List<ArgumentRule> sorted = new ArrayList<>(argumentRules);
            sorted.sort(Comparator.comparing(ArgumentRule::ruleId).thenComparing(ArgumentRule::pattern));
            this.argumentRules = List.copyOf(sorted);
        }
        this.compositeFirst = null;
        this.compositeSecond = null;
        this.hasArgumentPolicies = !this.argumentRules.isEmpty();
        this.fingerprint = computeFingerprint(
                this.allowPatterns, this.approvalPatterns, this.denyPatterns,
                this.readOnlyDefault, this.writeDefault, this.argumentRules);
    }

    private PermissionPolicy(PermissionPolicy compositeFirst, PermissionPolicy compositeSecond) {
        this.allowPatterns = Set.of();
        this.approvalPatterns = Set.of();
        this.denyPatterns = Set.of();
        this.readOnlyDefault = Decision.DENY;
        this.writeDefault = Decision.DENY;
        this.argumentRules = List.of();
        this.compositeFirst = Objects.requireNonNull(compositeFirst, "compositeFirst");
        this.compositeSecond = Objects.requireNonNull(compositeSecond, "compositeSecond");
        this.hasArgumentPolicies = compositeFirst.hasArgumentPolicies || compositeSecond.hasArgumentPolicies;
        this.fingerprint = computeCompositeFingerprint(compositeFirst.fingerprint(), compositeSecond.fingerprint());
    }

    /**
     * Deterministic SHA-256 fingerprint across all policy rules and default decisions.
     * Independent pods constructing identical {@link PermissionPolicy} instances compute
     * identical fingerprints, while distinct policy configurations produce distinct fingerprints.
     * When no argument rules are registered, the fingerprint is byte-for-byte unchanged.
     */
    public String fingerprint() {
        return fingerprint;
    }

    /** Returns {@code true} if this policy (or either side of a composite) defines any argument rule. */
    public boolean hasArgumentPolicies() {
        return hasArgumentPolicies;
    }

    /** Returns {@code true} if any argument rule pattern matches {@code toolName}. */
    public boolean matchesArgumentPolicy(String toolName) {
        if (!hasArgumentPolicies || toolName == null || toolName.isBlank()) {
            return false;
        }
        if (compositeFirst != null && compositeSecond != null) {
            return compositeFirst.matchesArgumentPolicy(toolName)
                    || compositeSecond.matchesArgumentPolicy(toolName);
        }
        for (ArgumentRule rule : argumentRules) {
            if (rule.matches(toolName)) {
                return true;
            }
        }
        return false;
    }

    private static String computeFingerprint(Set<String> allowPatterns,
                                             Set<String> approvalPatterns,
                                             Set<String> denyPatterns,
                                             Decision readOnlyDefault,
                                             Decision writeDefault,
                                             List<ArgumentRule> argumentRules) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            updatePatternSection(md, "allow", allowPatterns);
            updatePatternSection(md, "approval", approvalPatterns);
            updatePatternSection(md, "deny", denyPatterns);
            updateToken(md, "readOnlyDefault:" + readOnlyDefault.name());
            updateToken(md, "writeDefault:" + writeDefault.name());
            if (argumentRules != null && !argumentRules.isEmpty()) {
                updateToken(md, "argumentRules:" + argumentRules.size());
                for (ArgumentRule rule : argumentRules) {
                    updateToken(md, rule.ruleId());
                    updateToken(md, rule.pattern());
                }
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
     *
     * <p>When either policy contains argument-level rules, only the exact same object instance is
     * deduplicated; distinct instances with identical fingerprints are both retained and evaluated.</p>
     */
    public static PermissionPolicy strictest(PermissionPolicy first, PermissionPolicy second) {
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        if (first == second) {
            return first;
        }
        if (!first.hasArgumentPolicies && !second.hasArgumentPolicies
                && first.fingerprint().equals(second.fingerprint())) {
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

    /**
     * Evaluates base name/read-only permission followed by all matching argument-level rules
     * across both sides of any {@link #strictest} composition.
     */
    public ArgumentEvaluation evaluateWithArguments(AgentTool tool, ToolArgumentRequest request) {
        if (tool == null) {
            return new ArgumentEvaluation(Decision.DENY, false, null, false, "Unknown tool", 0L);
        }
        return evaluateWithArguments(tool.spec().name(), evaluate(tool), request);
    }

    /**
     * Evaluates all matching argument-level rules against an already-computed base decision
     * (used for {@code HandoffTool}, synthetic {@code search_tools}, and regular tools).
     * Base {@link Decision#DENY} short-circuits without invoking any argument policy lambdas.
     */
    public ArgumentEvaluation evaluateWithArguments(String toolName,
                                                    Decision baseDecision,
                                                    ToolArgumentRequest request) {
        long startNanos = System.nanoTime();
        Decision effectiveBase = baseDecision != null ? baseDecision : Decision.DENY;
        boolean controlled = matchesArgumentPolicy(toolName);
        if (toolName == null || toolName.isBlank()) {
            return new ArgumentEvaluation(Decision.DENY, false, null, false,
                    "Permission denied for invalid tool name", System.nanoTime() - startNanos);
        }
        if (effectiveBase == Decision.DENY) {
            return new ArgumentEvaluation(Decision.DENY, controlled, null, false,
                    "Permission denied for tool: " + toolName, System.nanoTime() - startNanos);
        }
        if (!controlled) {
            return new ArgumentEvaluation(effectiveBase, false, null, false,
                    effectiveBase == Decision.REQUIRE_APPROVAL
                            ? "Tool '" + toolName + "' requires user confirmation"
                            : null,
                    System.nanoTime() - startNanos);
        }
        if (request == null || !toolName.equals(request.toolName())) {
            return new ArgumentEvaluation(Decision.DENY, true, null, true,
                    "Permission denied for tool '" + toolName + "' due to invalid policy request.",
                    System.nanoTime() - startNanos);
        }

        List<ArgumentRule> matching = new ArrayList<>();
        collectMatchingRules(toolName, matching);
        matching.sort(Comparator.comparing(ArgumentRule::ruleId).thenComparing(ArgumentRule::pattern));

        Decision strictestRuleDecision = Decision.ALLOW;
        String chosenRuleId = null;
        boolean policyError = false;
        boolean anyRuleStricterOrEqual = false;

        for (ArgumentRule rule : matching) {
            Decision d;
            boolean errored = false;
            try {
                d = rule.policy().evaluate(request);
                if (d == null) {
                    d = Decision.DENY;
                    errored = true;
                }
            } catch (AbortSignal.AbortedException | CancellationException cancel) {
                throw cancel;
            } catch (RuntimeException ex) {
                d = Decision.DENY;
                errored = true;
            }
            if (!anyRuleStricterOrEqual || severity(d) > severity(strictestRuleDecision)) {
                strictestRuleDecision = d;
                chosenRuleId = rule.ruleId();
                policyError = errored;
                anyRuleStricterOrEqual = true;
            } else if (d == strictestRuleDecision) {
                if (errored && !policyError) {
                    chosenRuleId = rule.ruleId();
                    policyError = true;
                }
            }
        }

        Decision finalDecision = stricterDecision(effectiveBase, strictestRuleDecision);
        String reason = null;
        if (finalDecision == Decision.DENY) {
            if (policyError) {
                reason = chosenRuleId != null
                        ? "Permission denied for tool '" + toolName + "' due to argument policy error (rule=" + chosenRuleId + ")."
                        : "Permission denied for tool '" + toolName + "' due to argument policy error.";
            } else {
                reason = chosenRuleId != null
                        ? "Permission denied for tool '" + toolName + "' by argument policy (rule=" + chosenRuleId + ")."
                        : "Permission denied for tool: " + toolName;
            }
        } else if (finalDecision == Decision.REQUIRE_APPROVAL) {
            String ruleHint = chosenRuleId != null ? " (rule=" + chosenRuleId + ")" : "";
            reason = "Tool '" + toolName + "' requires one-time approval" + ruleHint
                    + ". Session approval is disabled; approval applies only to this call.";
        }
        return new ArgumentEvaluation(finalDecision, true, chosenRuleId, policyError, reason,
                System.nanoTime() - startNanos);
    }

    private void collectMatchingRules(String toolName, List<ArgumentRule> out) {
        if (!hasArgumentPolicies) {
            return;
        }
        if (compositeFirst != null && compositeSecond != null) {
            compositeFirst.collectMatchingRules(toolName, out);
            compositeSecond.collectMatchingRules(toolName, out);
            return;
        }
        for (ArgumentRule rule : argumentRules) {
            if (rule.matches(toolName)) {
                out.add(rule);
            }
        }
    }

    private static int severity(Decision d) {
        return switch (d) {
            case ALLOW -> 0;
            case REQUIRE_APPROVAL -> 1;
            case DENY -> 2;
        };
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
            if (matchesPattern(pattern, toolName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesPattern(String pattern, String toolName) {
        if ("*".equals(pattern) || pattern.equals(toolName)) {
            return true;
        }
        return pattern.endsWith("*")
                && toolName.startsWith(pattern.substring(0, pattern.length() - 1));
    }

    private static String validateArgumentPattern(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            throw new IllegalArgumentException("Argument policy pattern must not be blank");
        }
        String trimmed = pattern.trim();
        if ("*".equals(trimmed)) {
            return trimmed;
        }
        int starIdx = trimmed.indexOf('*');
        if (starIdx >= 0 && (starIdx != trimmed.length() - 1 || trimmed.length() == 1)) {
            throw new IllegalArgumentException("Invalid argument policy wildcard pattern: " + pattern);
        }
        return trimmed;
    }

    private static String validateRuleId(String ruleId) {
        if (ruleId == null || !RULE_ID_PATTERN.matcher(ruleId).matches()) {
            throw new IllegalArgumentException(
                    "Invalid argument policy ruleId: must match [A-Za-z0-9._-]{1,64}");
        }
        return ruleId;
    }

    public static final class Builder {
        private final Set<String> allowPatterns = new LinkedHashSet<>();
        private final Set<String> approvalPatterns = new LinkedHashSet<>();
        private final Set<String> denyPatterns = new LinkedHashSet<>();
        private final List<ArgumentRule> argumentRules = new ArrayList<>();
        private final Set<String> seenRuleIds = new LinkedHashSet<>();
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

        /**
         * Registers a synchronous argument-level policy rule matching {@code pattern} (exact name,
         * trailing {@code *} prefix wildcard, or {@code *}). {@code ruleId} must be unique within
         * this builder and match {@code [A-Za-z0-9._-]{1,64}}.
         */
        public Builder argumentPolicy(String pattern, String ruleId, ToolArgumentPolicy policy) {
            String validPattern = validateArgumentPattern(pattern);
            String validRuleId = validateRuleId(ruleId);
            Objects.requireNonNull(policy, "policy");
            if (!seenRuleIds.add(validRuleId)) {
                throw new IllegalArgumentException("Duplicate argument policy ruleId: " + validRuleId);
            }
            argumentRules.add(new ArgumentRule(validPattern, validRuleId, policy));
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
            return new PermissionPolicy(
                    allowPatterns, approvalPatterns, denyPatterns,
                    readOnlyDefault, writeDefault, argumentRules);
        }
    }
}
