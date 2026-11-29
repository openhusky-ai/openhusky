package dev.openhusky.ai.provider;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.StreamEvent;

import java.util.function.Consumer;

/**
 * OkHttp-style waterfall middleware for LLM calls: retry, fallback routing,
 * rate limiting, cost tracking, prompt cache marking, and telemetry.
 */
@FunctionalInterface
public interface LlmInterceptor {

    ChatResponse intercept(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent, Chain next);

    @FunctionalInterface
    interface Chain {
        ChatResponse proceed(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent);
    }
}
