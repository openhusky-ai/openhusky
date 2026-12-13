package dev.openhusky.core.durable;

import dev.openhusky.ai.error.AuthException;
import dev.openhusky.ai.error.LlmException;
import dev.openhusky.ai.error.RateLimitException;
import dev.openhusky.ai.error.TransientLlmException;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.runtime.SessionAccessDeniedException;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Central error classifier and secret redactor for durable turn storage, events, logs, and
 * external {@link TurnView} projections (RFC-028 hardening P1-15).
 *
 * <p>Guarantees that credentials (Bearer/Basic tokens, Authorization headers, API keys, JWTs,
 * password-bearing URLs, and JDBC connection strings) never reach persisted turn rows or HTTP
 * responses, and that unclassified internal exceptions never leak raw untrusted messages.</p>
 */
public final class DurableErrorSanitizer {

    private static final int MAX_DETAIL_DEPTH = 16;
    public static final int MAX_SANITIZED_ERROR_LENGTH = 512;

    private static final Pattern SECRET_FIELD = Pattern.compile(
            "(?i)(?:authorization|api[-_]?key|token|password|passwd|pwd|secret|(?:private|secret)[-_]?key|jdbc[-_]?url)$");
    private static final Pattern AUTH_HEADER_PATTERN = Pattern.compile(
            "(?i)(authorization[\"']?\\s*[:=]\\s*[\"']?)(?:bearer|basic|token|apikey|api-key)?\\s*[^\\s,;\"'}\\]]+");
    private static final Pattern BEARER_TOKEN_PATTERN = Pattern.compile(
            "(?i)\\b(bearer\\s+)[A-Za-z0-9._~+/=-]{6,}");
    private static final Pattern BASIC_TOKEN_PATTERN = Pattern.compile(
            "(?i)\\b(basic\\s+)[A-Za-z0-9+/=]{6,}");
    private static final Pattern URL_CREDENTIALS_PATTERN = Pattern.compile(
            "(://)[^/\\s:@]+:[^/\\s@]+@");
    private static final Pattern JDBC_URL_PATTERN = Pattern.compile(
            "(?i)\\bjdbc:[a-zA-Z0-9_+-]+:[^\\s,)'\"\\]}]+");
    private static final Pattern SECRET_KV_PATTERN = Pattern.compile(
            "(?i)\\b(api[_-]?key|apikey|x-api-key|access[_-]?token|refresh[_-]?token|auth[_-]?token"
                    + "|secret[_-]?key|client[_-]?secret|private[_-]?key|password|passwd|pwd|token|secret)"
                    + "([\"']?\\s*[=:]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s,;\\]}\"']+)");
    private static final Pattern OPENAI_OR_ANTHROPIC_KEY_PATTERN = Pattern.compile(
            "\\bsk-(?:proj-|ant-|live-|test-)?[A-Za-z0-9_-]{10,}\\b");
    private static final Pattern GITHUB_TOKEN_PATTERN = Pattern.compile(
            "\\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9_]{12,}\\b");
    private static final Pattern GOOGLE_KEY_PATTERN = Pattern.compile(
            "\\bAIza[0-9A-Za-z_-]{16,}\\b");
    private static final Pattern AWS_KEY_PATTERN = Pattern.compile(
            "\\bAKIA[0-9A-Z]{16}\\b");
    private static final Pattern JWT_PATTERN = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\b");

    private DurableErrorSanitizer() {}

    public record SanitizedError(String errorCode, String errorMessage) {}

    /**
     * Classifies and sanitizes a turn execution failure into an allowlisted error code and
     * credential-free public message safe for durable persistence and HTTP exposure.
     */
    public static SanitizedError sanitize(Throwable ex) {
        return sanitize(ex, "EXECUTION_ERROR", "Turn execution failed due to an internal error");
    }

    /**
     * Classifies and sanitizes a {@code RunOptionsResolver} failure.
     */
    public static SanitizedError sanitizeResolverFailure(Throwable ex) {
        return sanitize(ex, "RESOLVER_ERROR", "Failed to resolve execution options for turn");
    }

    /**
     * Classifies and sanitizes an outer worker failure.
     */
    public static SanitizedError sanitizeWorkerFailure(Throwable ex) {
        return sanitize(ex, "WORKER_ERROR", "Turn worker encountered an internal error");
    }

    private static SanitizedError sanitize(Throwable ex, String defaultCode, String defaultMessage) {
        if (ex == null) {
            return new SanitizedError(defaultCode, defaultMessage);
        }
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth++ < 16) {
            if (cur instanceof QuotaExceededException qee) {
                return new SanitizedError("QUOTA_EXCEEDED",
                        sanitizeOrFallback(qee.getMessage(), "Quota limit exceeded"));
            }
            if (cur instanceof RateLimitException) {
                return new SanitizedError("RATE_LIMITED", "Upstream model provider rate limit exceeded");
            }
            if (cur instanceof TransientLlmException) {
                return new SanitizedError("TRANSIENT_LLM_ERROR", "Transient upstream model provider error");
            }
            if (cur instanceof AuthException) {
                return new SanitizedError("AUTH_ERROR", "Upstream model provider authentication failed");
            }
            if (cur instanceof SessionAccessDeniedException) {
                return new SanitizedError("ACCESS_DENIED", "Access denied for session");
            }
            if (cur instanceof SessionQuarantinedException) {
                return new SanitizedError("SESSION_QUARANTINED",
                        "Session is quarantined and requires operator intervention");
            }
            if (cur instanceof DurableInfrastructureException) {
                return new SanitizedError("DURABLE_INFRASTRUCTURE_ERROR",
                        "Durable persistence infrastructure error");
            }
            if (cur instanceof DurableSessionConflictException dsc) {
                return new SanitizedError("DURABLE_SESSION_CONFLICT",
                        sanitizeOrFallback(dsc.getMessage(), "Durable session state conflict"));
            }
            if (cur instanceof DurableException de) {
                String code = (de.errorCode() != null && !de.errorCode().isBlank())
                        ? de.errorCode() : "DURABLE_ERROR";
                return new SanitizedError(code, sanitizeOrFallback(de.getMessage(), "Durable runtime error"));
            }
            if (cur instanceof LlmException llmEx) {
                int status = llmEx.statusCode();
                if (status == 401 || status == 403) {
                    return new SanitizedError("AUTH_ERROR", "Upstream model provider authentication failed");
                }
                if (status == 429) {
                    return new SanitizedError("RATE_LIMITED", "Upstream model provider rate limit exceeded");
                }
                String code = status > 0 ? "LLM_ERROR_" + status : "LLM_ERROR";
                String msg = status > 0
                        ? "Upstream model provider request failed (HTTP " + status + ")"
                        : "Upstream model provider request failed";
                return new SanitizedError(code, msg);
            }
            cur = cur.getCause();
        }
        return new SanitizedError(defaultCode, defaultMessage);
    }

    /**
     * Redacts sensitive credentials, headers, keys, tokens, and JDBC URLs from an arbitrary message
     * string, normalizes whitespace to a single line, and bounds length to {@value #MAX_SANITIZED_ERROR_LENGTH}.
     */
    public static String sanitizeMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = redactCredentials(raw.replace('\r', ' ').replace('\n', ' ').trim());
        if (clean.length() > MAX_SANITIZED_ERROR_LENGTH) {
            return clean.substring(0, MAX_SANITIZED_ERROR_LENGTH) + "...";
        }
        return clean;
    }

    public static String redactCredentials(String clean) {
        clean = AUTH_HEADER_PATTERN.matcher(clean).replaceAll("$1[REDACTED]");
        clean = BEARER_TOKEN_PATTERN.matcher(clean).replaceAll("$1[REDACTED]");
        clean = BASIC_TOKEN_PATTERN.matcher(clean).replaceAll("$1[REDACTED]");
        clean = JDBC_URL_PATTERN.matcher(clean).replaceAll("jdbc:[REDACTED]");
        clean = URL_CREDENTIALS_PATTERN.matcher(clean).replaceAll("$1[REDACTED]@");
        clean = SECRET_KV_PATTERN.matcher(clean).replaceAll("$1$2[REDACTED]");
        clean = OPENAI_OR_ANTHROPIC_KEY_PATTERN.matcher(clean).replaceAll("[REDACTED_KEY]");
        clean = GITHUB_TOKEN_PATTERN.matcher(clean).replaceAll("[REDACTED_KEY]");
        clean = GOOGLE_KEY_PATTERN.matcher(clean).replaceAll("[REDACTED_KEY]");
        clean = AWS_KEY_PATTERN.matcher(clean).replaceAll("[REDACTED_KEY]");
        clean = JWT_PATTERN.matcher(clean).replaceAll("[REDACTED_JWT]");
        return clean;
    }

    public static Map<String, Object> sanitizeDetails(Map<String, Object> details) {
        if (details == null || details.isEmpty()) return Map.of();
        Map<String, Object> clean = new LinkedHashMap<>();
        details.forEach((key, value) -> clean.put(key, sanitizeValue(key, value, 0)));
        return clean;
    }

    private static Object sanitizeValue(String key, Object value, int depth) {
        if (depth >= MAX_DETAIL_DEPTH || SECRET_FIELD.matcher(key).find()) return "[REDACTED]";
        if (value instanceof String text) return redactCredentials(text);
        if (value instanceof Collection<?> items) {
            return items.stream().map(item -> sanitizeValue("", item, depth + 1)).toList();
        }
        if (value != null && value.getClass().isArray()) {
            int length = Array.getLength(value);
            var clean = new ArrayList<>(length);
            for (int i = 0; i < length; i++) {
                clean.add(sanitizeValue("", Array.get(value, i), depth + 1));
            }
            return clean;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> clean = new LinkedHashMap<>();
            map.forEach((k, v) -> clean.put(String.valueOf(k), sanitizeValue(String.valueOf(k), v, depth + 1)));
            return clean;
        }
        return value;
    }

    public static String toolFailureMessage(Throwable failure) {
        return sanitizeOrFallback(failure.getMessage(), "Tool failed");
    }

    public static String sanitizeOrFallback(String raw, String fallback) {
        String sanitized = sanitizeMessage(raw);
        return (sanitized == null || sanitized.isBlank()) ? fallback : sanitized;
    }
}
