package dev.openhusky.a2a.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.session.SessionEntry;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Package-private parser for A2A HITL {@code input-required} approval resume payloads,
 * supporting both structured {@link A2aPart.DataPart} decisions (including {@code modifiedArguments})
 * and plain-text shorthand replies.
 */
final class A2aApprovalParser {

    private static final Set<String> ALLOWED_APPROVAL_KEYS = Set.of(
            "approvalId", "kind", "decision", "reason",
            "modifiedArguments", "modifiedArgumentsJson", "type"
    );

    record ResolvedApproval(
            String approvalId,
            ApprovalDecision decision
    ) {}

    private A2aApprovalParser() {}

    static ResolvedApproval extractApprovalDecision(
            A2aMessage message,
            SessionEntry.PendingApprovalEntry pending,
            A2aTask existingTask
    ) {
        // 1. Structured DataPart approval decision
        for (A2aPart.DataPart dataPart : message.dataParts()) {
            Map<String, Object> data = dataPart.data();
            if (data == null || data.isEmpty()) {
                continue;
            }
            Object kindRawObj = data.get("kind") != null ? data.get("kind") : data.get("decision");
            Object approvalIdObj = data.get("approvalId");
            Object typeObj = data.get("type");
            boolean explicitApprovalType = typeObj != null
                    && ("approval".equalsIgnoreCase(String.valueOf(typeObj).trim())
                            || "approval_decision".equalsIgnoreCase(String.valueOf(typeObj).trim()));
            boolean explicitMarker = approvalIdObj != null
                    || data.get("modifiedArguments") != null
                    || data.get("modifiedArgumentsJson") != null
                    || explicitApprovalType;

            if (explicitMarker) {
                if (kindRawObj == null || String.valueOf(kindRawObj).isBlank()) {
                    throw A2aException.invalidParams(
                            "Approval DataPart requires 'kind' (APPROVE_ONCE | APPROVE_SESSION | REJECT)");
                }
                String requestedApprovalId = approvalIdObj != null ? String.valueOf(approvalIdObj).trim() : null;
                if (pending == null) {
                    throw A2aException.invalidParams(
                            "No active pending approval found for context"
                                    + (requestedApprovalId != null && !requestedApprovalId.isEmpty()
                                            ? " (approvalId=" + requestedApprovalId + ")"
                                            : ""));
                }
                if (existingTask == null || existingTask.status().state() != A2aTaskState.INPUT_REQUIRED) {
                    throw A2aException.invalidParams(
                            "Approval cannot be resumed because task is not in 'input-required' state");
                }
                verifyTaskApprovalBinding(existingTask, pending);
                if (requestedApprovalId != null && !requestedApprovalId.isBlank()
                        && !requestedApprovalId.equals(pending.approvalId())) {
                    throw A2aException.invalidParams(
                            "Approval id '" + requestedApprovalId + "' does not match active pending approval '"
                                    + pending.approvalId() + "'");
                }
                ApprovalDecision decision = parseApprovalDecisionFromMap(String.valueOf(kindRawObj), data);
                return new ResolvedApproval(pending.approvalId(), decision);
            }

            // Unmarked legacy shorthand: only match when waiting in INPUT_REQUIRED, keys are strictly
            // approval keys, and the action value is a recognized approval decision.
            if (kindRawObj != null
                    && pending != null
                    && existingTask != null
                    && existingTask.status().state() == A2aTaskState.INPUT_REQUIRED
                    && isTaskBoundToPending(existingTask, pending)
                    && ALLOWED_APPROVAL_KEYS.containsAll(data.keySet())
                    && isRecognizedApprovalKind(String.valueOf(kindRawObj))) {
                ApprovalDecision decision = parseApprovalDecisionFromMap(String.valueOf(kindRawObj), data);
                return new ResolvedApproval(pending.approvalId(), decision);
            }
        }

        // 2. Plain-text shorthand approval when the task is explicitly waiting in INPUT_REQUIRED
        if (pending != null
                && existingTask != null
                && existingTask.status().state() == A2aTaskState.INPUT_REQUIRED
                && isTaskBoundToPending(existingTask, pending)) {
            String text = message.plainText().trim();
            if (!text.isEmpty()) {
                ApprovalDecision parsed = tryParsePlainTextDecision(text);
                if (parsed != null) {
                    return new ResolvedApproval(pending.approvalId(), parsed);
                }
            }
        }
        return null;
    }

    private static void verifyTaskApprovalBinding(A2aTask existingTask, SessionEntry.PendingApprovalEntry pending) {
        Object boundObj = existingTask.metadata().get("pendingApprovalId");
        if (boundObj instanceof String bound && !bound.isBlank() && !bound.equals(pending.approvalId())) {
            throw A2aException.invalidParams(
                    "Task '" + existingTask.id() + "' pendingApprovalId '" + bound
                            + "' does not match active pending approval '" + pending.approvalId() + "'");
        }
    }

    private static boolean isTaskBoundToPending(A2aTask existingTask, SessionEntry.PendingApprovalEntry pending) {
        if (existingTask == null || pending == null) {
            return false;
        }
        Object boundObj = existingTask.metadata().get("pendingApprovalId");
        if (boundObj instanceof String bound && !bound.isBlank()) {
            return bound.equals(pending.approvalId());
        }
        return true;
    }

    private static boolean isRecognizedApprovalKind(String kindRaw) {
        if (kindRaw == null || kindRaw.isBlank()) {
            return false;
        }
        String normalized = kindRaw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return "APPROVE".equals(normalized)
                || "APPROVE_ONCE".equals(normalized)
                || "APPROVED".equals(normalized)
                || "APPROVE_SESSION".equals(normalized)
                || "APPROVE_FOR_SESSION".equals(normalized)
                || "REJECT".equals(normalized)
                || "REJECTED".equals(normalized)
                || "DENY".equals(normalized);
    }

    private static ApprovalDecision parseApprovalDecisionFromMap(String kindRaw, Map<String, Object> data) {
        String normalized = kindRaw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        String reason = data.get("reason") != null ? String.valueOf(data.get("reason")) : null;
        String modifiedJson = extractModifiedArgumentsJson(data);

        if ("APPROVE".equals(normalized) || "APPROVE_ONCE".equals(normalized) || "APPROVED".equals(normalized)) {
            return modifiedJson != null
                    ? ApprovalDecision.approveOnceWithModifiedArgs(modifiedJson)
                    : ApprovalDecision.approveOnce();
        }
        if ("APPROVE_SESSION".equals(normalized) || "APPROVE_FOR_SESSION".equals(normalized)) {
            if (modifiedJson != null) {
                throw A2aException.invalidParams("modifiedArguments is only supported with APPROVE_ONCE");
            }
            return ApprovalDecision.approveForSession();
        }
        if ("REJECT".equals(normalized) || "REJECTED".equals(normalized) || "DENY".equals(normalized)) {
            if (modifiedJson != null) {
                throw A2aException.invalidParams("modifiedArguments is only supported with APPROVE_ONCE");
            }
            return ApprovalDecision.reject(reason);
        }
        throw A2aException.invalidParams("Invalid approval decision kind: " + kindRaw);
    }

    private static String extractModifiedArgumentsJson(Map<String, Object> data) {
        Object modObj = data.get("modifiedArguments");
        Object modStr = data.get("modifiedArgumentsJson");
        if (modObj != null && modStr != null) {
            throw A2aException.invalidParams("Specify either 'modifiedArguments' or 'modifiedArgumentsJson', not both");
        }
        if (modObj != null) {
            if (!(modObj instanceof Map<?, ?>)) {
                throw A2aException.invalidParams("Field 'modifiedArguments' must be a JSON object");
            }
            return A2aJsonRpcCodec.toJson(modObj);
        }
        if (modStr != null) {
            String raw = String.valueOf(modStr).trim();
            if (raw.isEmpty()) {
                throw A2aException.invalidParams("Field 'modifiedArgumentsJson' must not be blank");
            }
            try {
                JsonNode parsed = A2aJsonRpcCodec.objectMapper().readTree(raw);
                if (parsed == null || !parsed.isObject()) {
                    throw A2aException.invalidParams("Field 'modifiedArgumentsJson' must encode a JSON object");
                }
                return A2aJsonRpcCodec.toJson(parsed);
            } catch (JsonProcessingException e) {
                throw A2aException.invalidParams("Invalid 'modifiedArgumentsJson': " + e.getOriginalMessage());
            }
        }
        return null;
    }

    private static ApprovalDecision tryParsePlainTextDecision(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if ("approve".equals(lower) || "approved".equals(lower) || "yes".equals(lower)
                || "approve_once".equals(lower) || "approve once".equals(lower)) {
            return ApprovalDecision.approveOnce();
        }
        if ("approve_session".equals(lower) || "approve session".equals(lower) || "always".equals(lower)) {
            return ApprovalDecision.approveForSession();
        }
        if ("reject".equals(lower) || "rejected".equals(lower) || "deny".equals(lower)
                || "denied".equals(lower) || "no".equals(lower)) {
            return ApprovalDecision.reject("Rejected by caller");
        }
        if (lower.startsWith("reject:") || lower.startsWith("reject ")) {
            String reason = text.substring(7).trim();
            return ApprovalDecision.reject(reason.isEmpty() ? "Rejected by caller" : reason);
        }
        if (lower.startsWith("deny:") || lower.startsWith("deny ")) {
            String reason = text.substring(5).trim();
            return ApprovalDecision.reject(reason.isEmpty() ? "Denied by caller" : reason);
        }
        return null;
    }
}
