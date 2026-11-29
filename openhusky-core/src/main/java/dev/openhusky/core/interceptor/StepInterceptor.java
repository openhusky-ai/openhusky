package dev.openhusky.core.interceptor;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.core.event.AgentEvent;

import java.util.function.Consumer;

/**
 * Strongly-typed waterfall interceptor around each reasoning step (inspired by dsh's agent/pre-step & agent/request).
 */
@FunctionalInterface
public interface StepInterceptor {

    ChatResponse intercept(Context context, Chain next);

    record Context(
            String sessionId,
            String runId,
            int stepIndex,
            ChatRequest request,
            Consumer<AgentEvent> eventEmitter
    ) {
        public Context withRequest(ChatRequest updated) {
            return new Context(sessionId, runId, stepIndex, updated, eventEmitter);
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
