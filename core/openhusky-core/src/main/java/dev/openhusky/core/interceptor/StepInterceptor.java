package dev.openhusky.core.interceptor;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.tool.Principal;

import java.util.function.Consumer;

/**
 * Strongly-typed waterfall interceptor around each reasoning step.
 */
@FunctionalInterface
public interface StepInterceptor {

    ChatResponse intercept(Context context, Chain next);

    record Context(
            String sessionId,
            String runId,
            int stepIndex,
            ChatRequest request,
            Consumer<AgentEvent> eventEmitter,
            Principal principal,
            AbortSignal abortSignal,
            int turnIndex
    ) {
        public Context {
            principal = principal != null ? principal : Principal.anonymous();
            abortSignal = abortSignal != null ? abortSignal : AbortSignal.none();
            turnIndex = Math.max(0, turnIndex);
        }

        /** Backward-compatible 5-arg constructor (RFC-006). */
        public Context(
                String sessionId,
                String runId,
                int stepIndex,
                ChatRequest request,
                Consumer<AgentEvent> eventEmitter
        ) {
            this(sessionId, runId, stepIndex, request, eventEmitter,
                    Principal.anonymous(), AbortSignal.none(), 0);
        }

        public Context withRequest(ChatRequest updated) {
            return new Context(sessionId, runId, stepIndex, updated, eventEmitter,
                    principal, abortSignal, turnIndex);
        }

        public void emitEvent(AgentEvent event) {
            if (eventEmitter != null && event != null) {
                eventEmitter.accept(event);
            }
        }
    }

    @FunctionalInterface
    interface Chain {
        ChatResponse proceed(Context context);
    }
}
