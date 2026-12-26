package dev.openhusky.core.interaction;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.provider.AbortSignal;

import java.time.Instant;
import java.util.Objects;

/**
 * Host-provided adapter that dispatches an already-persisted {@link InteractionPlan.ExternalJob}
 * to an idempotent external service (RFC-033 §3.1, §5.1).
 *
 * <p>Implementations MUST forward {@link DispatchRequest#durableIdempotencyKey()} so upstream
 * retries never create duplicate business side effects, and MUST NOT block waiting for final
 * business completion (the final result arrives via {@code DurableTurnRuntime.completeExternal}).</p>
 */
@FunctionalInterface
public interface ExternalJobAdapter {

    DispatchOutcome submit(DispatchRequest request, AbortSignal signal);

    record DispatchRequest(
            String interactionId,
            String turnId,
            String executionIncarnation,
            String sessionId,
            String toolCallId,
            String adapterId,
            String durableIdempotencyKey,
            Instant expiresAt,
            String tenantId,
            String principalId,
            JsonNode payload
    ) {
        public DispatchRequest {
            interactionId = Objects.requireNonNull(interactionId, "interactionId");
            turnId = Objects.requireNonNull(turnId, "turnId");
            executionIncarnation = Objects.requireNonNull(executionIncarnation, "executionIncarnation");
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            adapterId = Objects.requireNonNull(adapterId, "adapterId");
            durableIdempotencyKey = Objects.requireNonNull(durableIdempotencyKey, "durableIdempotencyKey");
            expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
            payload = payload == null ? null : payload.deepCopy();
        }

        @Override
        public JsonNode payload() {
            return payload == null ? null : payload.deepCopy();
        }
    }

    sealed interface DispatchOutcome permits DispatchOutcome.Accepted, DispatchOutcome.Rejected, DispatchOutcome.Uncertain {

        Accepted ACCEPTED_SINGLETON = new Accepted();

        /** External service definitively accepted the job for asynchronous execution. */
        record Accepted() implements DispatchOutcome {}

        /** External service definitively rejected the job with NO external side effect occurred. */
        record Rejected(String code, String message) implements DispatchOutcome {
            public Rejected {
                code = (code == null || code.isBlank()) ? "EXTERNAL_REJECTED" : code.trim();
                message = message != null ? message : "External job rejected";
            }
        }

        /** Dispatch outcome is ambiguous (timeout, connection reset, lost response); MUST NOT be treated as rejection. */
        record Uncertain(String code, String message) implements DispatchOutcome {
            public Uncertain {
                code = (code == null || code.isBlank()) ? "DISPATCH_UNCERTAIN" : code.trim();
                message = message != null ? message : "External job dispatch outcome is uncertain";
            }
        }

        static Accepted accepted() {
            return ACCEPTED_SINGLETON;
        }

        static Rejected rejected(String code, String message) {
            return new Rejected(code, message);
        }

        static Uncertain uncertain(String code, String message) {
            return new Uncertain(code, message);
        }
    }
}
