package dev.openhusky.core.guardrail;

import dev.openhusky.ai.model.Message;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-dependency, ReDoS-safe built-in PII &amp; secret detector implementing both
 * {@link InputGuardrail} ({@link ExecutionMode#BLOCKING}) and {@link OutputStreamGuardrail}.
 *
 * <p>Supports built-in detectors for Chinese mobile numbers, GB 11643-1999 checksum-validated
 * Chinese resident ID cards, email addresses, Luhn-validated bank card numbers, and common API keys
 * / Bearer tokens, plus custom regex rules and cross-chunk streaming holdback to prevent split-token
 * leakage.</p>
 */
public final class RegexPiiGuardrail implements InputGuardrail, OutputStreamGuardrail {

    public enum PiiType {
        CN_ID_CARD(
                "CN_ID_CARD",
                Pattern.compile("(?<!\\d)[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx](?!\\d)"),
                "[REDACTED:ID_CARD]"
        ),
        BANK_CARD(
                "BANK_CARD",
                Pattern.compile("(?<!\\d)[3-6]\\d{12,18}(?!\\d)"),
                "[REDACTED:BANK_CARD]"
        ),
        CN_MOBILE(
                "CN_MOBILE",
                Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)"),
                "[REDACTED:PHONE]"
        ),
        EMAIL(
                "EMAIL",
                Pattern.compile("(?i)[a-z0-9._%+\\-]{1,64}@[a-z0-9.\\-]{1,253}\\.[a-z]{2,24}"),
                "[REDACTED:EMAIL]"
        ),
        API_KEY(
                "API_KEY",
                Pattern.compile("(?:\\b(?:sk-proj-[a-zA-Z0-9_\\-]{16,128}|sk-[a-zA-Z0-9_\\-]{16,128}|AIza[0-9A-Za-z_\\-]{30,64}|AKIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]{30,64}|xox[baprs]-[A-Za-z0-9\\-]{10,64})\\b|(?i)\\bBearer\\s+[A-Za-z0-9\\-._~+/]{20,256}=*)"),
                "[REDACTED:API_KEY]"
        );

        private final String ruleName;
        private final Pattern pattern;
        private final String defaultReplacement;

        PiiType(String ruleName, Pattern pattern, String defaultReplacement) {
            this.ruleName = ruleName;
            this.pattern = pattern;
            this.defaultReplacement = defaultReplacement;
        }

        public String ruleName() { return ruleName; }
        public Pattern pattern() { return pattern; }
        public String defaultReplacement() { return defaultReplacement; }
    }

    public enum Mode {
        REDACT,
        BLOCK
    }

    private record Rule(
            String name,
            Pattern pattern,
            String replacement,
            Predicate<String> validator
    ) {}

    private static final int[] CN_ID_WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final char[] CN_ID_CHECK_CHARS = {'1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'};

    private final String name;
    private final Mode mode;
    private final List<Rule> rules;
    private final boolean scanThinking;
    private final int holdbackChars;
    private final int maxHoldbackChars;
    private final String fallbackMessage;
    private final String replacementText;
    private final HistoryPolicy historyPolicy;
    private final boolean retractPreviousOnBlock;

    private RegexPiiGuardrail(Builder builder) {
        this.name = builder.name;
        this.mode = builder.mode;
        this.scanThinking = builder.scanThinking;
        this.holdbackChars = builder.holdbackChars;
        this.maxHoldbackChars = builder.maxHoldbackChars;
        this.fallbackMessage = builder.fallbackMessage;
        this.replacementText = builder.replacementText;
        this.historyPolicy = builder.historyPolicy;
        this.retractPreviousOnBlock = builder.retractPreviousOnBlock;

        List<Rule> compiled = new ArrayList<>();
        // Ordered carefully so longer numeric identifiers (CN_ID_CARD, BANK_CARD) run before CN_MOBILE.
        for (PiiType type : PiiType.values()) {
            if (!builder.enabledTypes.contains(type)) {
                continue;
            }
            Predicate<String> validator = null;
            if (type == PiiType.CN_ID_CARD && builder.validateCnIdChecksum) {
                validator = RegexPiiGuardrail::isValidChineseIdCard;
            } else if (type == PiiType.BANK_CARD && builder.validateBankCardLuhn) {
                validator = RegexPiiGuardrail::isValidLuhn;
            }
            compiled.add(new Rule(type.ruleName(), type.pattern(), type.defaultReplacement(), validator));
        }
        compiled.addAll(builder.customRules);
        this.rules = List.copyOf(compiled);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static RegexPiiGuardrail defaults() {
        return builder().build();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public ExecutionMode executionMode() {
        return ExecutionMode.BLOCKING;
    }

    @Override
    public Result evaluate(InputGuardrail.Context context) {
        Objects.requireNonNull(context, "context");
        if (rules.isEmpty()) {
            return Result.allow();
        }
        if (mode == Mode.BLOCK) {
            String matchedRule = findFirstMatchedRule(context.plainText());
            if (matchedRule != null) {
                return Result.block(
                        "PII_DETECTED",
                        "Detected sensitive content matching rule " + matchedRule,
                        fallbackMessage,
                        historyPolicy
                );
            }
            return Result.allow();
        }

        Message.UserMessage sanitized = InputGuardrail.mapTextBlocks(context.message(), this::redactText);
        if (sanitized == context.message()) {
            return Result.allow();
        }
        return Result.modify(sanitized, "PII_REDACTED", "Redacted PII/secret content from user input");
    }

    @Override
    public Session openSession(OutputStreamGuardrail.Context context) {
        Objects.requireNonNull(context, "context");
        return new StreamingPiiSession();
    }

    /** Redacts all enabled rules in {@code text}, returning {@code text} unchanged if nothing matched. */
    public String redactText(String text) {
        if (text == null || text.isEmpty() || rules.isEmpty()) {
            return text;
        }
        String current = text;
        for (Rule rule : rules) {
            current = applyRuleRedaction(current, rule);
        }
        return current;
    }

    private String findFirstMatchedRule(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        for (Rule rule : rules) {
            Matcher m = rule.pattern.matcher(text);
            while (m.find()) {
                String match = m.group();
                if (rule.validator == null || rule.validator.test(match)) {
                    return rule.name;
                }
            }
        }
        return null;
    }

    private static String applyRuleRedaction(String text, Rule rule) {
        Matcher m = rule.pattern.matcher(text);
        if (!m.find()) {
            return text;
        }
        StringBuilder sb = null;
        int lastEnd = 0;
        do {
            String matched = m.group();
            if (rule.validator == null || rule.validator.test(matched)) {
                if (sb == null) {
                    sb = new StringBuilder(text.length());
                }
                sb.append(text, lastEnd, m.start());
                sb.append(rule.replacement);
                lastEnd = m.end();
            }
        } while (m.find());
        if (sb == null) {
            return text;
        }
        sb.append(text, lastEnd, text.length());
        return sb.toString();
    }

    /** Validates GB 11643-1999 18-digit Chinese Resident Identity Card check digit. */
    public static boolean isValidChineseIdCard(String id) {
        if (id == null || id.length() != 18) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            char c = id.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            sum += (c - '0') * CN_ID_WEIGHTS[i];
        }
        char expected = CN_ID_CHECK_CHARS[sum % 11];
        return Character.toUpperCase(id.charAt(17)) == expected;
    }

    /** Validates Luhn mod-10 checksum for payment / bank card numbers. */
    public static boolean isValidLuhn(String digits) {
        if (digits == null || digits.length() < 13 || digits.length() > 19) {
            return false;
        }
        int sum = 0;
        boolean doubleDigit = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            int d = c - '0';
            if (doubleDigit) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            doubleDigit = !doubleDigit;
        }
        return sum % 10 == 0;
    }

    private final class StreamingPiiSession implements Session {
        private final StringBuilder textBuffer = new StringBuilder();
        private final StringBuilder thinkingBuffer = new StringBuilder();

        @Override
        public ChunkAction onChunk(Channel channel, String delta) {
            if (delta == null || delta.isEmpty()) {
                return ChunkAction.hold();
            }
            if (rules.isEmpty() || (channel == Channel.THINKING && !scanThinking)) {
                return ChunkAction.emit(delta);
            }
            StringBuilder buf = bufferFor(channel);
            buf.append(delta);

            if (mode == Mode.BLOCK) {
                String matchedRule = findFirstMatchedRule(buf.toString());
                if (matchedRule != null) {
                    buf.setLength(0);
                    return ChunkAction.block(
                            "PII_DETECTED",
                            "Detected sensitive content matching rule " + matchedRule,
                            replacementText,
                            retractPreviousOnBlock
                    );
                }
                int safeEnd = computeSafeEmitEnd(buf);
                if (safeEnd <= 0) {
                    return ChunkAction.hold();
                }
                String safe = buf.substring(0, safeEnd);
                buf.delete(0, safeEnd);
                return ChunkAction.emit(safe);
            }

            // Mode.REDACT: compute boundary-safe prefix strictly outside any active token tail
            int safeEnd = computeSafeEmitEnd(buf);
            if (safeEnd <= 0) {
                return ChunkAction.hold();
            }
            String safePrefix = buf.substring(0, safeEnd);
            buf.delete(0, safeEnd);
            String redacted = redactText(safePrefix);
            return redacted.isEmpty() ? ChunkAction.hold() : ChunkAction.emit(redacted);
        }

        @Override
        public FinalAction onComplete(Channel channel) {
            if (rules.isEmpty() || (channel == Channel.THINKING && !scanThinking)) {
                return FinalAction.pass();
            }
            StringBuilder buf = bufferFor(channel);
            if (buf.length() == 0) {
                return FinalAction.pass();
            }
            String remaining = buf.toString();
            buf.setLength(0);
            if (mode == Mode.BLOCK) {
                String matchedRule = findFirstMatchedRule(remaining);
                if (matchedRule != null) {
                    return FinalAction.block(
                            "PII_DETECTED",
                            "Detected sensitive content matching rule " + matchedRule,
                            replacementText,
                            retractPreviousOnBlock
                    );
                }
                return FinalAction.pass(remaining);
            }
            return FinalAction.pass(redactText(remaining));
        }

        private StringBuilder bufferFor(Channel channel) {
            return channel == Channel.THINKING ? thinkingBuffer : textBuffer;
        }

        /**
         * Computes a safe emission boundary leaving at least {@code holdbackChars} buffered,
         * and extending holdback up to {@code maxHoldbackChars} when the cut falls inside a
         * potentially incomplete token (digits, email address, API key, or {@code Bearer <token>}).
         */
        private int computeSafeEmitEnd(StringBuilder buf) {
            int len = buf.length();
            if (len <= holdbackChars) {
                return 0;
            }
            int minSafeEnd = Math.max(0, len - maxHoldbackChars);
            int candidate = len - holdbackChars;
            // Walk backwards out of any contiguous token characters so we never split a PII token.
            while (candidate > minSafeEnd && isTokenChar(buf.charAt(candidate - 1))) {
                candidate--;
            }
            // If immediately preceded by "Bearer " (case-insensitive), keep "Bearer" inside the holdback window.
            candidate = backOffIfEndsWithBearerSpace(buf, candidate, minSafeEnd);
            return Math.max(0, candidate);
        }

        private int backOffIfEndsWithBearerSpace(StringBuilder buf, int candidate, int minSafeEnd) {
            int p = candidate;
            while (p > minSafeEnd && Character.isWhitespace(buf.charAt(p - 1))) {
                p--;
            }
            if (p >= 6) {
                String maybeBearer = buf.substring(p - 6, p);
                if ("bearer".equalsIgnoreCase(maybeBearer) && (p - 6) >= minSafeEnd) {
                    return p - 6;
                }
            }
            return candidate;
        }
    }

    private static boolean isTokenChar(char c) {
        return (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || c == '@' || c == '.' || c == '_' || c == '-' || c == '+' || c == '%' || c == '/' || c == '~' || c == '=';
    }

    public static final class Builder {
        private String name = "RegexPiiGuardrail";
        private Mode mode = Mode.REDACT;
        private final EnumSet<PiiType> enabledTypes = EnumSet.allOf(PiiType.class);
        private boolean validateCnIdChecksum = true;
        private boolean validateBankCardLuhn = true;
        private final List<Rule> customRules = new ArrayList<>();
        private boolean scanThinking = false;
        private int holdbackChars = 64;
        private int maxHoldbackChars = 256;
        private String fallbackMessage = "Your request contains sensitive information and cannot be processed.";
        private String replacementText = "The response was blocked because it contained sensitive information.";
        private HistoryPolicy historyPolicy = HistoryPolicy.OMIT;
        private boolean retractPreviousOnBlock = true;

        private Builder() {}

        public Builder name(String name) {
            if (name != null && !name.isBlank()) {
                this.name = name.trim();
            }
            return this;
        }

        public Builder mode(Mode mode) {
            this.mode = Objects.requireNonNull(mode, "mode");
            return this;
        }

        public Builder enabledTypes(Collection<PiiType> types) {
            this.enabledTypes.clear();
            if (types != null) {
                this.enabledTypes.addAll(types);
            }
            return this;
        }

        public Builder enable(PiiType... types) {
            if (types != null) {
                for (PiiType t : types) {
                    if (t != null) {
                        this.enabledTypes.add(t);
                    }
                }
            }
            return this;
        }

        public Builder disable(PiiType... types) {
            if (types != null) {
                for (PiiType t : types) {
                    if (t != null) {
                        this.enabledTypes.remove(t);
                    }
                }
            }
            return this;
        }

        public Builder validateCnIdChecksum(boolean validate) {
            this.validateCnIdChecksum = validate;
            return this;
        }

        public Builder validateBankCardLuhn(boolean validate) {
            this.validateBankCardLuhn = validate;
            return this;
        }

        public Builder addCustomRule(String ruleName, Pattern pattern, String replacement) {
            Objects.requireNonNull(pattern, "pattern");
            String effectiveName = (ruleName == null || ruleName.isBlank()) ? "CUSTOM_RULE" : ruleName.trim();
            String effectiveReplacement = replacement != null ? replacement : "[REDACTED]";
            this.customRules.add(new Rule(effectiveName, pattern, effectiveReplacement, null));
            return this;
        }

        public Builder scanThinking(boolean scanThinking) {
            this.scanThinking = scanThinking;
            return this;
        }

        public Builder holdbackChars(int holdbackChars) {
            if (holdbackChars < 0) {
                throw new IllegalArgumentException("holdbackChars must be >= 0");
            }
            this.holdbackChars = holdbackChars;
            return this;
        }

        public Builder maxHoldbackChars(int maxHoldbackChars) {
            if (maxHoldbackChars < 0) {
                throw new IllegalArgumentException("maxHoldbackChars must be >= 0");
            }
            this.maxHoldbackChars = maxHoldbackChars;
            return this;
        }

        public Builder fallbackMessage(String fallbackMessage) {
            this.fallbackMessage = fallbackMessage != null ? fallbackMessage : "";
            return this;
        }

        public Builder replacementText(String replacementText) {
            this.replacementText = replacementText != null ? replacementText : "";
            return this;
        }

        public Builder historyPolicy(HistoryPolicy historyPolicy) {
            this.historyPolicy = historyPolicy != null ? historyPolicy : HistoryPolicy.OMIT;
            return this;
        }

        public Builder retractPreviousOnBlock(boolean retractPreviousOnBlock) {
            this.retractPreviousOnBlock = retractPreviousOnBlock;
            return this;
        }

        public RegexPiiGuardrail build() {
            if (this.maxHoldbackChars < this.holdbackChars) {
                this.maxHoldbackChars = this.holdbackChars;
            }
            return new RegexPiiGuardrail(this);
        }
    }
}
