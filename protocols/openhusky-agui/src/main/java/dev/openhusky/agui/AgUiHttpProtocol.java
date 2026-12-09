package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.quota.QuotaExceededException;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.PendingApprovalConflictException;
import dev.openhusky.core.runtime.PendingApprovalInfo;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RuntimeShuttingDownException;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionCorruptionException;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Container-agnostic AG-UI HTTP protocol helpers shared across standalone JDK HTTP handlers
 * and external adapters (such as Spring MVC controllers).
 *
 * <p>Pure JDK + Jackson: never depends on {@code jakarta.servlet} or {@code com.sun.net.httpserver}.</p>
 */
public final class AgUiHttpProtocol {

    private AgUiHttpProtocol() {}

    public record SteerRequest(String threadId, String instruction) {}

    public record FollowUpRequest(String threadId, String message) {}

    public record AbortRequest(String threadId, String runId, String reason) {}

    public record ApproveRequest(String approvalId, String threadId, ApprovalDecision decision) {}

    public record HttpError(int statusCode, String message, Map<String, String> headers) {
        public HttpError {
            headers = (headers == null || headers.isEmpty()) ? Map.of() : Map.copyOf(headers);
        }

        /** Backward-compatible 2-arg constructor. */
        public HttpError(int statusCode, String message) {
            this(statusCode, message, Map.of());
        }
    }

    /**
     * Parses a raw JSON request body into a top-level JSON object {@link JsonNode}.
     *
     * @throws IllegalArgumentException if the body is blank, malformed JSON, or not a JSON object
     */
    public static JsonNode parseJsonObject(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new IllegalArgumentException("Request body must not be empty");
        }
        try {
            JsonNode node = AgUiSseCodec.objectMapper().readTree(rawBody);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("Request body must be a JSON object");
            }
            return node;
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid JSON body: " + e.getMessage(), e);
        }
    }

    /**
     * Parses and validates a {@code POST /steer} JSON payload.
     */
    public static SteerRequest parseSteerRequest(JsonNode node) {
        requireJsonObject(node);
        String threadId = textOrNull(node, "threadId");
        String instruction = firstNonBlank(
                textOrNull(node, "instruction"),
                textOrNull(node, "message"),
                textOrNull(node, "text"));
        if (threadId == null || threadId.isBlank() || instruction == null || instruction.isBlank()) {
            throw new IllegalArgumentException("Fields 'threadId' and 'instruction' are required");
        }
        return new SteerRequest(threadId, instruction);
    }

    /**
     * Parses and validates a {@code POST /follow-up} JSON payload.
     */
    public static FollowUpRequest parseFollowUpRequest(JsonNode node) {
        requireJsonObject(node);
        String threadId = textOrNull(node, "threadId");
        String message = firstNonBlank(
                textOrNull(node, "message"),
                textOrNull(node, "text"),
                textOrNull(node, "instruction"));
        if (threadId == null || threadId.isBlank() || message == null || message.isBlank()) {
            throw new IllegalArgumentException("Fields 'threadId' and 'message' are required");
        }
        return new FollowUpRequest(threadId, message);
    }

    /**
     * Parses and validates a {@code POST /abort} JSON payload.
     */
    public static AbortRequest parseAbortRequest(JsonNode node) {
        requireJsonObject(node);
        String threadId = textOrNull(node, "threadId");
        if (threadId == null || threadId.isBlank()) {
            throw new IllegalArgumentException("Field 'threadId' is required");
        }
        String runId = textOrNull(node, "runId");
        String reason = textOrNull(node, "reason");
        String effectiveReason = (reason == null || reason.isBlank()) ? "Aborted by client" : reason;
        return new AbortRequest(threadId, runId, effectiveReason);
    }

    /**
     * Parses and validates a {@code POST /approve} JSON payload, including optional modified arguments
     * and the three supported approval decisions ({@code APPROVE_ONCE}, {@code APPROVE_SESSION}, {@code REJECT}).
     */
    public static ApproveRequest parseApproveRequest(JsonNode node) {
        requireJsonObject(node);
        String approvalId = textOrNull(node, "approvalId");
        String decisionRaw = textOrNull(node, "decision");
        if (approvalId == null || approvalId.isBlank() || decisionRaw == null || decisionRaw.isBlank()) {
            throw new IllegalArgumentException("Fields 'approvalId' and 'decision' are required");
        }
        String reason = textOrNull(node, "reason");
        String modifiedJson = extractModifiedArgumentsJson(node);
        final ApprovalDecision decision;
        switch (decisionRaw.trim().toUpperCase(Locale.ROOT)) {
            case "APPROVE_ONCE" -> decision = modifiedJson != null
                    ? ApprovalDecision.approveOnceWithModifiedArgs(modifiedJson)
                    : ApprovalDecision.approveOnce();
            case "APPROVE_SESSION" -> {
                if (modifiedJson != null) {
                    throw new IllegalArgumentException("Modified arguments are only supported with APPROVE_ONCE");
                }
                decision = ApprovalDecision.approveForSession();
            }
            case "REJECT" -> {
                if (modifiedJson != null) {
                    throw new IllegalArgumentException("Modified arguments are only supported with APPROVE_ONCE");
                }
                decision = ApprovalDecision.reject(reason);
            }
            default -> throw new IllegalArgumentException("Invalid decision: " + decisionRaw);
        }
        String threadId = textOrNull(node, "threadId");
        return new ApproveRequest(approvalId, threadId, decision);
    }

    /**
     * Extracts and validates optional {@code modifiedArguments} (JSON object) or
     * {@code modifiedArgumentsJson} (JSON object string) from an approval request payload.
     */
    public static String extractModifiedArgumentsJson(JsonNode node) {
        requireJsonObject(node);
        boolean hasModObj = node.has("modifiedArguments") && !node.get("modifiedArguments").isNull();
        boolean hasModStr = node.has("modifiedArgumentsJson") && !node.get("modifiedArgumentsJson").isNull();
        if (hasModObj && hasModStr) {
            throw new IllegalArgumentException("Specify either 'modifiedArguments' or 'modifiedArgumentsJson', not both");
        }
        if (hasModObj) {
            JsonNode modNode = node.get("modifiedArguments");
            if (!modNode.isObject()) {
                throw new IllegalArgumentException("Field 'modifiedArguments' must be a JSON object");
            }
            try {
                return AgUiSseCodec.objectMapper().writeValueAsString(modNode);
            } catch (IOException e) {
                throw new IllegalArgumentException("Invalid 'modifiedArguments': " + e.getMessage(), e);
            }
        }
        if (hasModStr) {
            JsonNode strNode = node.get("modifiedArgumentsJson");
            if (!strNode.isTextual()) {
                throw new IllegalArgumentException("Field 'modifiedArgumentsJson' must be a JSON string");
            }
            String raw = strNode.asText();
            if (raw.isBlank()) {
                throw new IllegalArgumentException("Field 'modifiedArgumentsJson' must not be blank");
            }
            try {
                JsonNode parsed = AgUiSseCodec.objectMapper().readTree(raw);
                if (parsed == null || !parsed.isObject()) {
                    throw new IllegalArgumentException("Field 'modifiedArgumentsJson' must encode a JSON object");
                }
                return AgUiSseCodec.objectMapper().writeValueAsString(parsed);
            } catch (IOException e) {
                throw new IllegalArgumentException("Invalid 'modifiedArgumentsJson': " + e.getMessage(), e);
            }
        }
        return null;
    }

    /**
     * Parses a resumable SSE sequence cursor from {@code Last-Event-ID} header (preferred)
     * or {@code afterSeq} query parameter.
     */
    public static long parseAfterSequenceId(String lastEventId, String afterSeq) {
        String raw = (lastEventId != null && !lastEventId.isBlank())
                ? lastEventId.trim()
                : (afterSeq != null && !afterSeq.isBlank() ? afterSeq.trim() : null);
        if (raw == null) {
            return 0L;
        }
        try {
            long parsed = Long.parseLong(raw);
            if (parsed < 0L) {
                throw new IllegalArgumentException("Sequence cursor must be >= 0: " + raw);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid numeric sequence cursor: " + raw, ex);
        }
    }

    /**
     * Returns {@code true} when an HTTP {@code Accept} header requests strictly JSON
     * without accepting SSE or wildcard media types.
     */
    public static boolean wantsJsonOnly(String acceptHeader) {
        if (acceptHeader == null || acceptHeader.isBlank()) {
            return false;
        }
        String lower = acceptHeader.toLowerCase(Locale.ROOT);
        return lower.contains("application/json")
                && !lower.contains("text/event-stream")
                && !lower.contains("*/*");
    }

    /**
     * Builds the HTTP {@code 202 Accepted} JSON payload when a concurrent {@code POST /run}
     * is queued according to {@code effectivePolicy}.
     */
    public static Map<String, Object> buildQueuedRunPayload(
            String threadId,
            ConcurrentRunPolicy effectivePolicy
    ) {
        String mode = effectivePolicy == ConcurrentRunPolicy.FOLLOW_UP ? "follow_up" : "steer";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "queued");
        payload.put("threadId", threadId);
        payload.put("mode", mode);
        return payload;
    }

    /**
     * Builds the HTTP {@code 202 Accepted} JSON payload for {@code POST /follow-up}.
     */
    public static Map<String, Object> buildFollowUpPayload(String threadId, boolean accepted) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "queued");
        payload.put("threadId", threadId);
        payload.put("accepted", accepted);
        return payload;
    }

    /**
     * Builds the HTTP {@code 200 OK} JSON summary payload for {@code POST /approve}
     * when resuming a suspended HITL run with {@code Accept: application/json}.
     */
    public static Map<String, Object> buildSuspendApprovePayload(String threadId, RunResult result) {
        Objects.requireNonNull(result, "result");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("resolved", true);
        payload.put("threadId", threadId);
        payload.put("runId", result.runId());
        payload.put("terminationReason", result.terminationReason().name());
        payload.put("finalText", result.finalText());
        Optional<PendingApprovalInfo> nextPending = result.pendingApproval();
        if (nextPending.isPresent()) {
            PendingApprovalInfo info = nextPending.get();
            Map<String, Object> pendingMap = new LinkedHashMap<>();
            pendingMap.put("approvalId", info.approvalId());
            pendingMap.put("runId", info.runId());
            pendingMap.put("toolCallId", info.toolCallId());
            pendingMap.put("toolName", info.toolName());
            pendingMap.put("argumentsJson", info.argumentsJson());
            pendingMap.put("reason", info.reason());
            payload.put("pendingApproval", pendingMap);
        }
        return payload;
    }

    /**
     * Maps known AG-UI and runtime domain exceptions to their HTTP status code and error message.
     *
     * <p>Returns {@code null} for unmapped/unexpected exceptions so SSE handlers can emit a
     * {@code RUN_ERROR} frame and JSON handlers can handle or rethrow appropriately.</p>
     */
    public static HttpError mapException(Throwable ex) {
        if (ex == null) {
            return null;
        }
        if (ex instanceof QuotaExceededException quotaEx) {
            Map<String, String> headers = Map.of();
            Duration retryAfter = quotaEx.retryAfter();
            if (retryAfter != null && !retryAfter.isNegative()) {
                long seconds = retryAfter.toSeconds();
                if (seconds == 0L && retryAfter.toNanos() > 0L) {
                    seconds = 1L;
                }
                headers = Map.of("Retry-After", Long.toString(seconds));
            }
            return new HttpError(429, messageOrDefault(quotaEx, "Too Many Requests"), headers);
        }
        if (ex instanceof RuntimeShuttingDownException) {
            return new HttpError(503, messageOrDefault(ex, "Service Unavailable"));
        }
        if (ex instanceof ConcurrentRunException
                || ex instanceof PendingApprovalConflictException
                || ex instanceof ApprovalConflictException) {
            return new HttpError(409, messageOrDefault(ex, "Conflict"));
        }
        if (ex instanceof ApprovalNotFoundException) {
            return new HttpError(404, messageOrDefault(ex, "Not Found"));
        }
        if (ex instanceof SessionAccessDeniedException) {
            return new HttpError(403, messageOrDefault(ex, "Forbidden"));
        }
        if (ex instanceof AgUiAuthException authEx) {
            return new HttpError(authEx.statusCode(), messageOrDefault(authEx, "Unauthorized"));
        }
        if (ex instanceof SessionCorruptionException || ex instanceof IllegalArgumentException) {
            return new HttpError(400, messageOrDefault(ex, "Bad Request"));
        }
        return null;
    }

    /**
     * Returns {@code ex.getMessage()} when non-blank, otherwise {@code fallback}.
     */
    public static String messageOrDefault(Throwable ex, String fallback) {
        if (ex == null) {
            return fallback;
        }
        String msg = ex.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }

    /**
     * Returns {@code true} if {@code threadId}'s active branch contains any suspended approval
     * record matching {@code approvalId}.
     */
    public static boolean hasSuspendedApprovalRecord(AgUiRunner runner, String threadId, String approvalId) {
        Objects.requireNonNull(runner, "runner");
        return runner.hasSuspendedApprovalRecord(threadId, approvalId);
    }

    /**
     * Best-effort lookup of the {@code threadId} owning a suspended {@code approvalId}
     * when the caller omitted {@code threadId} from {@code POST /approve}.
     */
    public static Optional<String> findThreadIdForApproval(AgUiRunner runner, String approvalId) {
        Objects.requireNonNull(runner, "runner");
        return runner.findThreadIdForApproval(approvalId);
    }

    /**
     * Resolves {@code threadId} for {@code runId} and enforces session access policy when
     * {@code principal} is non-null.
     */
    public static String verifyStreamAccess(
            AgUiRunner runner,
            String runId,
            String threadId,
            Principal principal
    ) {
        Objects.requireNonNull(runner, "runner");
        return runner.verifyStreamAccess(runId, threadId, principal);
    }

    private static void requireJsonObject(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object");
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }
}
