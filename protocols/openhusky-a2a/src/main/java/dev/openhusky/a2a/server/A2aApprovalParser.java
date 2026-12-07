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

/**
 * Package-private parser for A2A HITL {@code input-required} approval resume payloads,
 * supporting both structured {@link A2aPart.DataPart} decisions (including {@code modifiedArguments})
 * and plain-text shorthand replies.
 */
final class A2aApprovalParser {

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
            Object kindRawObj = data.containsKey("kind") ? data.get("kind") : data.get("decision");
            Object approvalIdObj = data.get("approvalId");
            if (kindRawObj == null && approvalIdObj == null) {
                continue;
            }
            if (kindRawObj == null) {
                throw A2aException.invalidParams("Approval DataPart requires 'kind' (APPROVE_ONCE | APPROVE_SESSION | REJECT)");
            }
            String requestedApprovalId = approvalIdObj != null ? String.valueOf(approvalIdObj).trim() : null;
            if (pending == null) {
                throw A2aException.invalidParams(
                        "No active pending approval found for context"
                                + (requestedApprovalId != null ? " (approvalId=" + requestedApprovalId + ")" : ""));
            }
            if (requestedApprovalId != null && !requestedApprovalId.isBlank()
                    && !requestedApprovalId.equals(pending.approvalId())) {
                throw A2aException.invalidParams(
                        "Approval id '" + requestedApprovalId + "' does not match active pending approval '"
                                + pending.approvalId() + "'");
            }
            ApprovalDecision decision = parseApprovalDecisionFromMap(String.valueOf(kindRawObj), data);
            return new ResolvedApproval(pending.approvalId(), decision);
        }

        // 2. Plain-text shorthand approval when the task is explicitly waiting in INPUT_REQUIRED
        if (pending != null
                && existingTask != null
                && existingTask.status().state() == A2aTaskState.INPUT_REQUIRED) {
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
