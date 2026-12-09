package dev.openhusky.core.guardrail;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.Principal;

import java.util.Map;
import java.util.Objects;

/**
 * Kernel-level streaming output safety guardrail embedded in {@code ModelStepExecutor}'s
 * {@code StreamEvent -> AgentEvent} translation pipeline.
 *
 * <p>A fresh {@link Session} is opened for every LLM step attempt (including automatic recreation on
 * {@code StreamEvent.RetryScheduled} and emergency compaction retries) and unconditionally closed
 * in a {@code finally} block.</p>
 */
public interface OutputStreamGuardrail {

    Session openSession(Context context);

    default String name() {
        String simple = getClass().getSimpleName();
        return simple.isBlank() ? getClass().getName() : simple;
    }

    enum Channel {
        TEXT,
        THINKING
    }

    record Context(
            String sessionId,
            String runId,
            int turnIndex,
            int stepIndex,
            int attempt,
            Principal principal,
            ModelSpec model,
            Map<String, Map<String, Object>> sessionState,
            Map<String, Object> attributes,
            AbortSignal abortSignal
    ) {
        public Context {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            runId = Objects.requireNonNull(runId, "runId");
            turnIndex = Math.max(0, turnIndex);
            stepIndex = Math.max(0, stepIndex);
            attempt = Math.max(1, attempt);
            principal = principal != null ? principal : Principal.anonymous();
            sessionState = sessionState == null ? Map.of() : sessionState;
            attributes = attributes == null ? Map.of() : attributes;
            abortSignal = abortSignal != null ? abortSignal : AbortSignal.none();
        }
    }

    /**
     * Stateful per-attempt streaming inspection session.
     * Invoked sequentially per stream callback thread; implementations need not be re-entrant across
     * threads unless they spawn async workers internally (e.g., optimistic batch moderation).
     */
    interface Session extends AutoCloseable {

        /** Inspects an incremental delta on {@code channel}. */
        ChunkAction onChunk(Channel channel, String delta);

        /** Flushes any buffered tail at end-of-stream for {@code channel}. */
        FinalAction onComplete(Channel channel);

        @Override
        default void close() {}
    }

    sealed interface ChunkAction permits ChunkAction.Emit, ChunkAction.Hold, ChunkAction.Block {
        Hold HOLD_SINGLETON = new Hold();

        record Emit(String text) implements ChunkAction {
            public Emit {
                text = text != null ? text : "";
            }
        }

        record Hold() implements ChunkAction {}

        record Block(
                String code,
                String reason,
                String replacementText,
                boolean retractPrevious
        ) implements ChunkAction {
            public Block {
                code = (code == null || code.isBlank()) ? "OUTPUT_BLOCKED" : code.trim();
                reason = reason != null ? reason : "";
                replacementText = replacementText != null ? replacementText : "";
            }
        }

        static Emit emit(String text) { return new Emit(text); }
        static Hold hold() { return HOLD_SINGLETON; }
        static Block block(String code, String reason, String replacementText, boolean retractPrevious) {
            return new Block(code, reason, replacementText, retractPrevious);
        }
    }

    sealed interface FinalAction permits FinalAction.Pass, FinalAction.Rewrite, FinalAction.Block {
        Pass PASS_EMPTY = new Pass("");

        record Pass(String trailingText) implements FinalAction {
            public Pass {
                trailingText = trailingText != null ? trailingText : "";
            }
        }

        record Rewrite(
                String trailingText,
                String finalFullText,
                Map<String, Object> metadata
        ) implements FinalAction {
            public Rewrite {
                trailingText = trailingText != null ? trailingText : "";
                metadata = (metadata == null || metadata.isEmpty()) ? Map.of() : Map.copyOf(metadata);
            }
        }

        record Block(
                String code,
                String reason,
                String replacementText,
                boolean retractPrevious
        ) implements FinalAction {
            public Block {
                code = (code == null || code.isBlank()) ? "OUTPUT_BLOCKED" : code.trim();
                reason = reason != null ? reason : "";
                replacementText = replacementText != null ? replacementText : "";
            }
        }

        static Pass pass() { return PASS_EMPTY; }
        static Pass pass(String trailingText) { return new Pass(trailingText); }
        static Rewrite rewrite(String trailingText, String finalFullText) {
            return new Rewrite(trailingText, finalFullText, Map.of());
        }
        static Rewrite rewrite(String trailingText, String finalFullText, Map<String, Object> metadata) {
            return new Rewrite(trailingText, finalFullText, metadata);
        }
        static Block block(String code, String reason, String replacementText, boolean retractPrevious) {
            return new Block(code, reason, replacementText, retractPrevious);
        }
    }
}
