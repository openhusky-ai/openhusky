package io.github.huskyruntime.ai.provider;

import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.StreamEvent;

import java.util.function.Consumer;

/**
 * Protocol-agnostic LLM provider seam (analogous to pi-ai providers).
 */
@FunctionalInterface
public interface LlmProvider {

    default String id() {
        return getClass().getSimpleName();
    }

    ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent);

    default ChatResponse complete(ChatRequest request, AbortSignal signal) {
        return stream(request, signal, ignored -> {});
    }
}
