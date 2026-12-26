package dev.openhusky.core.guardrail;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.Principal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Kernel-level input safety guardrail evaluated before new external input is persisted to
 * {@code SessionStore} and before it can trigger model or tool side effects.
 *
 * <p>Covers all input channels uniformly: {@link Source#USER_PROMPT}, {@link Source#FOLLOW_UP},
 * {@link Source#STEERING}, and {@link Source#CONTEXT_INJECT}.</p>
 */
@FunctionalInterface
public interface InputGuardrail {

    Result evaluate(Context context);

    /** Stable identifier used in {@code AgentEvent.GuardrailTriggered} and OTel span events. */
    default String name() {
        String simple = getClass().getSimpleName();
        return simple.isBlank() ? getClass().getName() : simple;
    }

    /** Execution strategy: {@link ExecutionMode#BLOCKING} (default) or {@link ExecutionMode#PARALLEL_TRIPWIRE}. */
    default ExecutionMode executionMode() {
        return ExecutionMode.BLOCKING;
    }

    enum ExecutionMode {
        /** Runs sequentially before UserMessage persistence and before calling the LLM; supports Allow, Modify, Block. */
        BLOCKING,
        /**
         * Runs concurrently with the primary LLM call via {@code HuskyExecutors};
         * uses Staged Commit + EagerToolDispatcher gate + optional output buffer gate.
         * Supports Allow and Block ONLY (returning Modify fails closed with IllegalStateException).
         */
        PARALLEL_TRIPWIRE
    }

    enum Source {
        USER_PROMPT,
        FOLLOW_UP,
        STEERING,
        CONTEXT_INJECT,
        INTERACTION_ANSWER
    }

    enum HistoryPolicy {
        /** Persist neither the blocked UserMessage nor the refusal AssistantMessage (default). */
        OMIT,
        /** Persist a redacted placeholder UserMessage + refusal AssistantMessage (for compliance audit). */
        PERSIST_REDACTED,
        /** Omit the blocked UserMessage; persist only the refusal AssistantMessage (if non-empty). */
        PERSIST_REFUSAL_ONLY
    }

    record Context(
            String sessionId,
            String runId,
            int turnIndex,
            Principal principal,
            Source source,
            Message.UserMessage message,
            Map<String, Map<String, Object>> sessionState,
            Map<String, Object> attributes,
            AbortSignal abortSignal
    ) {
        public Context {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            runId = Objects.requireNonNull(runId, "runId");
            turnIndex = Math.max(0, turnIndex);
            principal = principal != null ? principal : Principal.anonymous();
            source = Objects.requireNonNull(source, "source");
            message = Objects.requireNonNull(message, "message");
            sessionState = sessionState == null ? Map.of() : sessionState;
            attributes = attributes == null ? Map.of() : attributes;
            abortSignal = abortSignal != null ? abortSignal : AbortSignal.none();
        }

        /** Convenience accessor for the concatenated plain text of {@code message}. */
        public String plainText() {
            return message.plainText();
        }
    }

    sealed interface Result permits Result.Allow, Result.Modify, Result.Block {

        Allow ALLOW_SINGLETON = new Allow();

        record Allow() implements Result {}

        record Modify(
                Message.UserMessage sanitizedMessage,
                String code,
                String reason
        ) implements Result {
            public Modify {
                sanitizedMessage = Objects.requireNonNull(sanitizedMessage, "sanitizedMessage");
                code = (code == null || code.isBlank()) ? "INPUT_MODIFIED" : code.trim();
                reason = reason != null ? reason : "";
            }
        }

        record Block(
                String code,
                String reason,
                String fallbackMessage,
                HistoryPolicy historyPolicy
        ) implements Result {
            public Block {
                code = (code == null || code.isBlank()) ? "INPUT_BLOCKED" : code.trim();
                reason = reason != null ? reason : "";
                fallbackMessage = fallbackMessage != null ? fallbackMessage : "";
                historyPolicy = historyPolicy != null ? historyPolicy : HistoryPolicy.OMIT;
            }
        }

        static Allow allow() {
            return ALLOW_SINGLETON;
        }

        static Modify modify(Message.UserMessage sanitizedMessage, String code, String reason) {
            return new Modify(sanitizedMessage, code, reason);
        }

        static Block block(String code, String reason, String fallbackMessage) {
            return new Block(code, reason, fallbackMessage, HistoryPolicy.OMIT);
        }

        static Block block(String code, String reason, String fallbackMessage, HistoryPolicy historyPolicy) {
            return new Block(code, reason, fallbackMessage, historyPolicy);
        }
    }

    /**
     * Multimodal-safe helper that transforms every {@link ContentBlock.TextBlock} inside {@code original}
     * while preserving {@code ImageBlock}, {@code DocumentBlock}, and {@code original.metadata()}.
     * Returns {@code original} unchanged if no text block was modified.
     */
    static Message.UserMessage mapTextBlocks(Message.UserMessage original, UnaryOperator<String> textTransform) {
        Objects.requireNonNull(original, "original");
        Objects.requireNonNull(textTransform, "textTransform");
        List<ContentBlock> blocks = original.content();
        List<ContentBlock> updated = null;
        for (int i = 0; i < blocks.size(); i++) {
            ContentBlock block = blocks.get(i);
            if (block instanceof ContentBlock.TextBlock tb) {
                String rewritten = textTransform.apply(tb.text());
                if (!Objects.equals(rewritten, tb.text())) {
                    if (updated == null) {
                        updated = new ArrayList<>(blocks);
                    }
                    updated.set(i, new ContentBlock.TextBlock(rewritten != null ? rewritten : ""));
                }
            }
        }
        return updated == null ? original : new Message.UserMessage(updated, original.metadata());
    }
}
