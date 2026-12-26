package dev.openhusky.agui;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.InteractionReceipt;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.PendingInteraction;
import dev.openhusky.core.durable.ReconciliationDeniedException;
import dev.openhusky.core.durable.ReconciliationOutcome;
import dev.openhusky.core.durable.ReconciliationResolution;
import dev.openhusky.core.durable.ReconciliationResolutionType;
import dev.openhusky.core.durable.SessionQuarantinedException;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.TurnIdempotencyConflictException;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.durable.TurnView;
import dev.openhusky.core.interaction.InteractionCodec;
import dev.openhusky.core.interaction.InteractionErrorCodes;
import dev.openhusky.core.interaction.InteractionKind;
import dev.openhusky.core.interaction.InteractionPlan;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Container-agnostic AG-UI HTTP protocol helpers shared across standalone JDK HTTP handlers
 * and external adapters (such as Spring MVC controllers).
 *
 * <p>Pure JDK + Jackson: never depends on {@code jakarta.servlet} or {@code com.sun.net.httpserver}.</p>
 */
public final class AgUiHttpProtocol {

    private static final Set<String> PUBLIC_TURN_SOURCES = Set.of(
            TurnSubmission.DEFAULT_SOURCE, "EXTERNAL", "FOLLOW_UP", "AG_UI");

    private AgUiHttpProtocol() {}

    public record SteerRequest(String threadId, String instruction) {}

    public record FollowUpRequest(String threadId, String message) {}

    public record AbortRequest(String threadId, String runId, String reason) {}

    public record ApproveRequest(String approvalId, String threadId, String turnId, ApprovalDecision decision) {
        public ApproveRequest(String approvalId, String threadId, ApprovalDecision decision) {
            this(approvalId, threadId, null, decision);
        }
    }

    public record SubmitTurnRequest(TurnSubmission submission) {}

    public record CancelTurnRequest(String reason) {}

    public record ReconcileTurnRequest(ToolInvocationId invocationId, ReconciliationResolution resolution) {}

    public record AnswerInteractionRequest(String interactionId, String requestId, JsonNode answer) {}

    private static final Set<String> ANSWER_REQUEST_KEYS = Set.of("interactionId", "requestId", "answer");

    /**
     * Strictly parses an interaction HTTP JSON body rejecting duplicate keys and trailing tokens
     * using {@link InteractionCodec#strictObjectMapper()} (RFC-033 §6.2).
     */
    public static JsonNode parseStrictInteractionJsonObject(String rawBody) {
        JsonNode node = InteractionCodec.parseStrictJson(
                rawBody, InteractionCodec.MAX_HTTP_BODY_BYTES, "interaction request body");
        if (node == null || !node.isObject()) {
            throw new DurableException(InteractionErrorCodes.INVALID, "Request body must be a JSON object");
        }
        return node;
    }

    public static AnswerInteractionRequest parseAnswerInteractionRequest(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new DurableException(InteractionErrorCodes.INVALID, "Request body must be a JSON object");
        }
        var it = node.fieldNames();
        while (it.hasNext()) {
            String key = it.next();
            if (!ANSWER_REQUEST_KEYS.contains(key)) {
                throw new DurableException(InteractionErrorCodes.INVALID, "Unknown field: " + key);
            }
        }
        JsonNode interIdNode = node.get("interactionId");
        JsonNode reqIdNode = node.get("requestId");
        JsonNode answerNode = node.get("answer");
        if (interIdNode == null || !interIdNode.isTextual() || interIdNode.asText().isBlank()) {
            throw new DurableException(InteractionErrorCodes.INVALID, "Field 'interactionId' is required");
        }
        if (reqIdNode == null || !reqIdNode.isTextual() || reqIdNode.asText().isBlank()) {
            throw new DurableException(InteractionErrorCodes.INVALID, "Field 'requestId' is required");
        }
        if (answerNode == null || !answerNode.isObject()) {
            throw new DurableException(InteractionErrorCodes.INVALID, "Field 'answer' must be a JSON object");
        }
        InteractionCodec.validateRequestId(reqIdNode.asText());
        return new AnswerInteractionRequest(interIdNode.asText(), reqIdNode.asText(), answerNode);
    }

    public static Map<String, Object> buildPendingInteractionPayload(PendingInteraction pending) {
        Objects.requireNonNull(pending, "pending");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("interactionId", pending.interactionId());
        payload.put("turnId", pending.turnId());
        payload.put("kind", pending.kind().name());
        payload.put("status", pending.status());
        payload.put("expiresAt", pending.expiresAt().toString());
        if (pending.kind() == InteractionKind.USER && pending.question() != null) {
            InteractionPlan.Question q = pending.question();
            Map<String, Object> qMap = new LinkedHashMap<>();
            qMap.put("prompt", q.prompt());
            List<Map<String, Object>> fieldList = new java.util.ArrayList<>(q.fields().size());
            for (InteractionPlan.Field f : q.fields()) {
                Map<String, Object> fm = new LinkedHashMap<>();
                fm.put("id", f.id());
                fm.put("type", f.type().wireValue());
                fm.put("label", f.label());
                fm.put("required", f.required());
                if (!f.options().isEmpty()) {
                    List<Map<String, String>> optList = new java.util.ArrayList<>(f.options().size());
                    for (InteractionPlan.Option o : f.options()) {
                        Map<String, String> om = new LinkedHashMap<>();
                        om.put("value", o.value());
                        om.put("label", o.label());
                        optList.add(om);
                    }
                    fm.put("options", optList);
                }
                fieldList.add(fm);
            }
            qMap.put("fields", fieldList);
            payload.put("question", qMap);
        }
        return payload;
    }

    public static Map<String, Object> buildInteractionReceiptPayload(InteractionReceipt receipt) {
        Objects.requireNonNull(receipt, "receipt");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", receipt.requestId());
        payload.put("interactionId", receipt.interactionId());
        payload.put("acceptedAt", receipt.acceptedAt().toString());
        return payload;
    }

    /**
     * Maps exceptions on interaction endpoints, folding {@link SessionAccessDeniedException} and
     * missing interactions/turns into the exact same {@code 404} response without altering the
     * {@code 403} behavior of other AG-UI endpoints (RFC-033 §6.2).
     */
    public static HttpError mapInteractionException(Throwable ex) {
        if (ex instanceof SessionAccessDeniedException) {
            return new HttpError(404, "Interaction not found");
        }
        if (ex instanceof DurableException de) {
            String code = de.errorCode();
            if (InteractionErrorCodes.NOT_FOUND.equals(code) || "TURN_NOT_FOUND".equals(code)) {
                return new HttpError(404, "Interaction not found");
            }
            if (InteractionErrorCodes.UNAUTHENTICATED.equals(code)) {
                return new HttpError(401, "Unauthorized");
            }
            if (InteractionErrorCodes.EXPIRED.equals(code)) {
                return new HttpError(410, messageOrDefault(de, "Interaction expired"));
            }
            if (InteractionErrorCodes.PAYLOAD_TOO_LARGE.equals(code)) {
                return new HttpError(413, messageOrDefault(de, "Payload too large"));
            }
            if (InteractionErrorCodes.CONFLICT.equals(code)) {
                return new HttpError(409, messageOrDefault(de, "Interaction conflict"));
            }
            if (InteractionErrorCodes.UNAVAILABLE.equals(code)) {
                return new HttpError(503, messageOrDefault(de, "Service unavailable"));
            }
            if (InteractionErrorCodes.INVALID.equals(code) || InteractionErrorCodes.UNSUPPORTED.equals(code)) {
                return new HttpError(400, messageOrDefault(de, "Bad Request"));
            }
        }
        return mapException(ex);
    }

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
        String turnId = textOrNull(node, "turnId");
        return new ApproveRequest(approvalId, threadId, turnId, decision);
    }

    /**
     * Parses and validates a {@code POST /turns} durable turn submission JSON payload.
     */
    public static SubmitTurnRequest parseSubmitTurnRequest(JsonNode node) {
        requireJsonObject(node);
        String threadId = textOrNull(node, "threadId");
        String sessionId = firstNonBlank(textOrNull(node, "sessionId"), threadId);
        if (threadId != null && !threadId.isBlank() && !threadId.equals(sessionId)) {
            throw new IllegalArgumentException("Fields 'threadId' and 'sessionId' must match");
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("Field 'sessionId' (or 'threadId') is required");
        }
        String promptText = firstNonBlank(
                textOrNull(node, "prompt"),
                textOrNull(node, "message"),
                textOrNull(node, "text"),
                textOrNull(node, "input"));
        if ((promptText == null || promptText.isBlank()) && node.has("messages") && node.get("messages").isArray()) {
            JsonNode messages = node.get("messages");
            for (int i = messages.size() - 1; i >= 0; i--) {
                JsonNode msg = messages.get(i);
                if (msg != null && msg.isObject() && "user".equalsIgnoreCase(textOrNull(msg, "role"))) {
                    String content = textOrNull(msg, "content");
                    if (content != null && !content.isBlank()) {
                        promptText = content;
                        break;
                    }
                }
            }
        }
        if (promptText == null || promptText.isBlank()) {
            throw new IllegalArgumentException("Field 'prompt' (or 'message'/'messages') is required");
        }

        TurnSubmission.Builder builder = TurnSubmission.builder(sessionId, promptText);
        String turnId = textOrNull(node, "turnId");
        if (turnId != null && !turnId.isBlank()) {
            builder.turnId(turnId);
        }
        String idempotencyKey = textOrNull(node, "idempotencyKey");
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            builder.idempotencyKey(idempotencyKey);
        }
        if (node.hasNonNull("source") && !node.get("source").isTextual()) {
            throw new IllegalArgumentException("Field 'source' must be a string");
        }
        String source = textOrNull(node, "source");
        if (source != null && !source.isBlank()) {
            String trigger = source.trim().toUpperCase(Locale.ROOT);
            if (!PUBLIC_TURN_SOURCES.contains(trigger)) {
                throw new IllegalArgumentException("Unsupported public turn source");
            }
            builder.source(trigger);
        }
        String modelId = textOrNull(node, "modelId");
        if (modelId != null && !modelId.isBlank()) {
            builder.modelId(modelId);
        }
        String providerId = textOrNull(node, "providerId");
        if (providerId != null && !providerId.isBlank()) {
            builder.providerId(providerId);
        }
        String profileId = textOrNull(node, "profileId");
        if (profileId != null && !profileId.isBlank()) {
            builder.profileId(profileId);
        }
        if (node.has("maxAttempts") && node.get("maxAttempts").isIntegralNumber()) {
            builder.maxAttempts(node.get("maxAttempts").asInt());
        }
        if (node.has("maxYields") && node.get("maxYields").isIntegralNumber()) {
            builder.maxYields(node.get("maxYields").asInt());
        }
        if (node.has("metadata") && !node.get("metadata").isNull()) {
            if (!node.get("metadata").isObject()) {
                throw new IllegalArgumentException("Field 'metadata' must be a JSON object");
            }
            Map<String, Object> metadata = AgUiSseCodec.objectMapper().convertValue(
                    node.get("metadata"), new TypeReference<Map<String, Object>>() {});
            if (metadata.keySet().stream().anyMatch(key -> key.strip().toLowerCase(Locale.ROOT).startsWith("openhusky."))) {
                throw new IllegalArgumentException("The openhusky.* metadata namespace is reserved");
            }
            builder.metadata(metadata);
        }
        return new SubmitTurnRequest(builder.build());
    }

    /**
     * Parses an optional {@code POST /turns/{turnId}/cancel} JSON body.
     */
    public static CancelTurnRequest parseCancelTurnRequest(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return new CancelTurnRequest("Cancelled by client");
        }
        JsonNode node = parseJsonObject(rawBody);
        String reason = textOrNull(node, "reason");
        return new CancelTurnRequest((reason == null || reason.isBlank()) ? "Cancelled by client" : reason.trim());
    }

    /**
     * Parses and validates a {@code POST /turns/{turnId}/reconcile} JSON payload.
     */
    public static ReconcileTurnRequest parseReconcileTurnRequest(String turnId, JsonNode node) {
        requireJsonObject(node);
        String assistantMessageEntryId = textOrNull(node, "assistantMessageEntryId");
        String toolCallId = textOrNull(node, "toolCallId");
        String typeRaw = firstNonBlank(textOrNull(node, "resolutionType"), textOrNull(node, "type"));
        String auditReason = firstNonBlank(textOrNull(node, "auditReason"), textOrNull(node, "reason"));
        if (assistantMessageEntryId == null || assistantMessageEntryId.isBlank()) {
            throw new IllegalArgumentException("Field 'assistantMessageEntryId' is required");
        }
        if (toolCallId == null || toolCallId.isBlank()) {
            throw new IllegalArgumentException("Field 'toolCallId' is required");
        }
        if (typeRaw == null || typeRaw.isBlank()) {
            throw new IllegalArgumentException("Field 'resolutionType' is required");
        }
        if (auditReason == null || auditReason.isBlank()) {
            throw new IllegalArgumentException("Field 'auditReason' is required");
        }
        final ReconciliationResolutionType type;
        try {
            type = ReconciliationResolutionType.valueOf(typeRaw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid resolutionType: " + typeRaw, ex);
        }

        ToolInvocationId invocationId = new ToolInvocationId(turnId, assistantMessageEntryId.trim(), toolCallId.trim());
        final ReconciliationResolution resolution;
        if (type == ReconciliationResolutionType.SUPPLY_RESULT) {
            String resultText = firstNonBlank(textOrNull(node, "resultText"), textOrNull(node, "output"));
            boolean isError = node.has("isError") && node.get("isError").asBoolean(false);
            String stateNamespace = textOrNull(node, "stateNamespace");
            Map<String, Object> stateDelta = null;
            if (node.has("stateDelta") && !node.get("stateDelta").isNull()) {
                if (!node.get("stateDelta").isObject()) {
                    throw new IllegalArgumentException("Field 'stateDelta' must be a JSON object");
                }
                stateDelta = AgUiSseCodec.objectMapper().convertValue(
                        node.get("stateDelta"), new TypeReference<Map<String, Object>>() {});
            }
            Map<String, Object> details = null;
            if (node.has("details") && !node.get("details").isNull()) {
                if (!node.get("details").isObject()) {
                    throw new IllegalArgumentException("Field 'details' must be a JSON object");
                }
                details = AgUiSseCodec.objectMapper().convertValue(
                        node.get("details"), new TypeReference<Map<String, Object>>() {});
            }
            JournalResultPayload payload = new JournalResultPayload(
                    JournalResultPayload.CURRENT_VERSION,
                    List.of(new ContentBlock.TextBlock(resultText != null ? resultText : "")),
                    isError,
                    stateNamespace,
                    stateDelta,
                    details,
                    null,
                    null
            );
            resolution = ReconciliationResolution.supplyResult(payload, auditReason);
        } else if (type == ReconciliationResolutionType.ALLOW_RETRY) {
            resolution = ReconciliationResolution.allowRetry(auditReason);
        } else if (type == ReconciliationResolutionType.FAIL_TO_MODEL) {
            String failureMsg = firstNonBlank(textOrNull(node, "failureMessage"), textOrNull(node, "errorMessage"));
            resolution = ReconciliationResolution.failToModel(failureMsg, auditReason);
        } else {
            resolution = ReconciliationResolution.cancelTurn(auditReason);
        }
        return new ReconcileTurnRequest(invocationId, resolution);
    }

    /**
     * Builds the sanitized JSON response payload for {@code POST /turns/{turnId}/reconcile}.
     */
    public static Map<String, Object> buildReconcilePayload(ReconciliationOutcome outcome) {
        Objects.requireNonNull(outcome, "outcome");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("turn", TurnView.from(outcome.turn()));
        payload.put("turnResumed", outcome.turnResumed());
        payload.put("journalStatus", outcome.journalEntry().status().name());
        payload.put("auditId", outcome.auditEntry().auditId());
        return payload;
    }

    /**
     * Builds the sanitized JSON response payload for {@code POST /approve} routed to a durable turn.
     */
    public static Map<String, Object> buildDurableApprovePayload(TurnView turnView) {
        Objects.requireNonNull(turnView, "turnView");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("resolved", true);
        payload.put("turn", turnView);
        return payload;
    }

    /**
     * Returns {@code true} when an HTTP {@code Accept} header explicitly requests SSE ({@code text/event-stream}).
     */
    public static boolean wantsEventStream(String acceptHeader) {
        if (acceptHeader == null || acceptHeader.isBlank()) {
            return false;
        }
        return acceptHeader.toLowerCase(Locale.ROOT).contains("text/event-stream");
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
                || ex instanceof ApprovalConflictException
                || ex instanceof TurnIdempotencyConflictException
                || ex instanceof DurableSessionConflictException
                || ex instanceof SessionQuarantinedException
                || ex instanceof StaleTurnOwnershipException) {
            return new HttpError(409, messageOrDefault(ex, "Conflict"));
        }
        if (ex instanceof ApprovalNotFoundException) {
            return new HttpError(404, messageOrDefault(ex, "Not Found"));
        }
        if (ex instanceof SessionAccessDeniedException
                || ex instanceof ReconciliationDeniedException) {
            return new HttpError(403, messageOrDefault(ex, "Forbidden"));
        }
        if (ex instanceof DurableInfrastructureException) {
            return new HttpError(503, DurableErrorSanitizer.sanitize(ex).errorMessage());
        }
        if (ex instanceof DurableException durableEx) {
            String code = durableEx.errorCode();
            if ("TURN_NOT_FOUND".equals(code) || "RUN_NOT_FOUND".equals(code)
                    || "JOURNAL_ENTRY_NOT_FOUND".equals(code)
                    || InteractionErrorCodes.NOT_FOUND.equals(code)) {
                return new HttpError(404, messageOrDefault(durableEx, "Not Found"));
            }
            if (InteractionErrorCodes.UNAUTHENTICATED.equals(code)) {
                return new HttpError(401, messageOrDefault(durableEx, "Unauthorized"));
            }
            if (InteractionErrorCodes.EXPIRED.equals(code)) {
                return new HttpError(410, messageOrDefault(durableEx, "Gone"));
            }
            if (InteractionErrorCodes.PAYLOAD_TOO_LARGE.equals(code)) {
                return new HttpError(413, messageOrDefault(durableEx, "Payload Too Large"));
            }
            if (InteractionErrorCodes.UNAVAILABLE.equals(code)) {
                return new HttpError(503, messageOrDefault(durableEx, "Service Unavailable"));
            }
            if ("TURN_QUOTA_EXCEEDED".equals(code) || "SESSION_QUEUE_QUOTA_EXCEEDED".equals(code)
                    || "TENANT_QUEUE_QUOTA_EXCEEDED".equals(code)) {
                return new HttpError(429, messageOrDefault(durableEx, "Too Many Requests"));
            }
            if ("APPROVAL_CONFLICT".equals(code) || "INVALID_TURN_STATE".equals(code)
                    || InteractionErrorCodes.CONFLICT.equals(code)) {
                return new HttpError(409, messageOrDefault(durableEx, "Conflict"));
            }
            return new HttpError(400, messageOrDefault(durableEx, "Bad Request"));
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
     * Returns a redacted public message or the supplied fallback.
     */
    public static String messageOrDefault(Throwable ex, String fallback) {
        if (ex == null) {
            return fallback;
        }
        String msg = DurableErrorSanitizer.sanitizeMessage(ex.getMessage());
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
     * Resolves {@code threadId} for {@code runId} and enforces session access policy against persisted ownership.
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
