package dev.openhusky.ai.provider;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.StreamEvent;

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
