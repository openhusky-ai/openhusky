package io.github.huskyruntime.core.interceptor;

import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;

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
            ChatRequest request
    ) {
        public Context withRequest(ChatRequest updated) {
            return new Context(sessionId, runId, stepIndex, updated);
        }
    }

    @FunctionalInterface
    interface Chain {
        ChatResponse proceed(Context context);
    }
}
