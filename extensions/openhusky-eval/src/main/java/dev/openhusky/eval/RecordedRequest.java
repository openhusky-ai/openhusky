package dev.openhusky.eval;

import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ResponseFormat;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.model.ToolSpec;

import java.util.List;
import java.util.Map;

/**
 * Lossless snapshot of the exact rendered {@link ChatRequest} dispatched at a reasoning step
 * (post dynamic {@code systemPrompt}, post {@code ContextPipeline} compaction, post tool-visibility filtering).
 */
public record RecordedRequest(
        ModelSpec model,
        String systemPrompt,
        List<Message> messages,
        List<ToolSpec> tools,
        Double temperature,
        Integer maxOutputTokens,
        ReasoningEffort reasoningEffort,
        ResponseFormat responseFormat,
        CacheRetention cacheRetention,
        String cacheKey,
        List<ServerTool> serverTools
) {
    public RecordedRequest {
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
        reasoningEffort = reasoningEffort == null ? ReasoningEffort.NONE : reasoningEffort;
        cacheRetention = cacheRetention == null ? CacheRetention.SHORT : cacheRetention;
        serverTools = serverTools == null ? List.of() : List.copyOf(serverTools);
    }

    /** Backward-compatible 10-argument constructor delegating with {@code serverTools = List.of()}. */
    public RecordedRequest(
            ModelSpec model,
            String systemPrompt,
            List<Message> messages,
            List<ToolSpec> tools,
            Double temperature,
            Integer maxOutputTokens,
            ReasoningEffort reasoningEffort,
            ResponseFormat responseFormat,
            CacheRetention cacheRetention,
            String cacheKey
    ) {
        this(model, systemPrompt, messages, tools, temperature, maxOutputTokens,
                reasoningEffort, responseFormat, cacheRetention, cacheKey, List.of());
    }

    public static RecordedRequest from(ChatRequest request) {
        if (request == null) {
            return null;
        }
        return new RecordedRequest(
                request.model(),
                request.systemPrompt(),
                request.messages(),
                request.tools(),
                request.temperature(),
                request.maxOutputTokens(),
                request.reasoningEffort(),
                request.responseFormat(),
                request.cacheRetention(),
                request.cacheKey(),
                request.serverTools()
        );
    }

    public ChatRequest toChatRequest() {
        ModelSpec effectiveModel = model != null ? model : ModelSpec.custom("unknown", 128_000, 4_096);
        return new ChatRequest(
                effectiveModel,
                systemPrompt,
                messages,
                tools,
                temperature,
                maxOutputTokens,
                reasoningEffort,
                cacheRetention,
                cacheKey,
                Map.of(),
                Map.of(),
                responseFormat,
                serverTools
        );
    }
}
