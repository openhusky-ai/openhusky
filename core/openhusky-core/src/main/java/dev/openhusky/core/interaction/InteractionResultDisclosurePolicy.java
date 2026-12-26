package dev.openhusky.core.interaction;

import dev.openhusky.core.tool.Principal;

import java.util.Objects;

/**
 * Optional host policy checked immediately before disclosing a resolved interaction result (or
 * reconciled interaction result) to the model in W3 (RFC-033 §4.4).
 */
@FunctionalInterface
public interface InteractionResultDisclosurePolicy {

    DisclosureDecision evaluate(Principal principal, DisclosureContext context);

    static InteractionResultDisclosurePolicy allowAll() {
        return (principal, context) -> DisclosureDecision.allow();
    }

    record DisclosureContext(
            String sessionId,
            String turnId,
            String interactionId,
            InteractionKind kind,
            String toolName,
            String adapterId,
            boolean isError
    ) {
        public DisclosureContext {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            turnId = Objects.requireNonNull(turnId, "turnId");
            interactionId = Objects.requireNonNull(interactionId, "interactionId");
            kind = Objects.requireNonNull(kind, "kind");
            toolName = Objects.requireNonNull(toolName, "toolName");
        }
    }

    record DisclosureDecision(boolean allowed, String redactedErrorMessage) {
        private static final DisclosureDecision ALLOW = new DisclosureDecision(true, null);

        public static DisclosureDecision allow() {
            return ALLOW;
        }

        public static DisclosureDecision deny(String redactedErrorMessage) {
            String msg = (redactedErrorMessage == null || redactedErrorMessage.isBlank())
                    ? "Interaction result disclosure denied"
                    : redactedErrorMessage.trim();
            return new DisclosureDecision(false, msg);
        }
    }
}
