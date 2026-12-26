package dev.openhusky.ai.model;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable model invocation request.
 */
public record ChatRequest(
        ModelSpec model,
        String systemPrompt,
        List<Message> messages,
        List<ToolSpec> tools,
        Double temperature,
        Integer maxOutputTokens,
        ReasoningEffort reasoningEffort,
        CacheRetention cacheRetention,
        String cacheKey,
        Map<String, String> extraHeaders,
        Map<String, Object> extraOptions,
        ResponseFormat responseFormat,
        List<ServerTool> serverTools,
        NativeToolDiscovery nativeToolDiscovery
) {
    public ChatRequest {
        model = Objects.requireNonNull(model, "model");
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
        reasoningEffort = reasoningEffort == null ? ReasoningEffort.NONE : reasoningEffort;
        cacheRetention = cacheRetention == null ? CacheRetention.SHORT : cacheRetention;
        extraHeaders = extraHeaders == null ? Map.of() : Map.copyOf(extraHeaders);
        extraOptions = extraOptions == null ? Map.of() : Map.copyOf(extraOptions);
        serverTools = serverTools == null ? List.of() : List.copyOf(serverTools);
    }

    /** Backward-compatible 13-argument constructor delegating with {@code nativeToolDiscovery = null}. */
    public ChatRequest(
            ModelSpec model,
            String systemPrompt,
            List<Message> messages,
            List<ToolSpec> tools,
            Double temperature,
            Integer maxOutputTokens,
            ReasoningEffort reasoningEffort,
            CacheRetention cacheRetention,
            String cacheKey,
            Map<String, String> extraHeaders,
            Map<String, Object> extraOptions,
            ResponseFormat responseFormat,
            List<ServerTool> serverTools
    ) {
        this(model, systemPrompt, messages, tools, temperature, maxOutputTokens,
                reasoningEffort, cacheRetention, cacheKey, extraHeaders, extraOptions,
                responseFormat, serverTools, null);
    }

    /** Backward-compatible 12-argument constructor delegating with {@code serverTools = List.of()}. */
    public ChatRequest(
            ModelSpec model,
            String systemPrompt,
            List<Message> messages,
            List<ToolSpec> tools,
            Double temperature,
            Integer maxOutputTokens,
            ReasoningEffort reasoningEffort,
            CacheRetention cacheRetention,
            String cacheKey,
            Map<String, String> extraHeaders,
            Map<String, Object> extraOptions,
            ResponseFormat responseFormat
    ) {
        this(model, systemPrompt, messages, tools, temperature, maxOutputTokens,
                reasoningEffort, cacheRetention, cacheKey, extraHeaders, extraOptions,
                responseFormat, List.of(), null);
    }

    public static Builder builder(ModelSpec model) {
        return new Builder(model);
    }

    public ChatRequest withModel(ModelSpec newModel) {
        NativeToolDiscovery keptNative = (nativeToolDiscovery != null
                && Objects.equals(nativeToolDiscovery.boundModel(), newModel))
                ? nativeToolDiscovery
                : null;
        return new ChatRequest(newModel, systemPrompt, messages, tools, temperature, maxOutputTokens,
                reasoningEffort, cacheRetention, cacheKey, extraHeaders, extraOptions,
                responseFormat, serverTools, keptNative);
    }

    public Builder toBuilder() {
        return new Builder(model)
                .systemPrompt(systemPrompt)
                .messages(messages)
                .tools(tools)
                .temperature(temperature)
                .maxOutputTokens(maxOutputTokens)
                .reasoningEffort(reasoningEffort)
                .cacheRetention(cacheRetention)
                .cacheKey(cacheKey)
                .extraHeaders(extraHeaders)
                .extraOptions(extraOptions)
                .responseFormat(responseFormat)
                .serverTools(serverTools)
                .nativeToolDiscovery(nativeToolDiscovery);
    }

    public static final class Builder {
        private final ModelSpec model;
        private String systemPrompt = "";
        private List<Message> messages = List.of();
        private List<ToolSpec> tools = List.of();
        private Double temperature;
        private Integer maxOutputTokens;
        private ReasoningEffort reasoningEffort = ReasoningEffort.NONE;
        private CacheRetention cacheRetention = CacheRetention.SHORT;
        private String cacheKey;
        private Map<String, String> extraHeaders = Map.of();
        private Map<String, Object> extraOptions = Map.of();
        private ResponseFormat responseFormat;
        private List<ServerTool> serverTools = List.of();
        private NativeToolDiscovery nativeToolDiscovery;

        private Builder(ModelSpec model) {
            this.model = Objects.requireNonNull(model, "model");
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder messages(List<Message> messages) {
            this.messages = messages;
            return this;
        }

        public Builder tools(List<ToolSpec> tools) {
            this.tools = tools;
            return this;
        }

        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder maxOutputTokens(Integer maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
            return this;
        }

        public Builder reasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
            return this;
        }

        public Builder cacheRetention(CacheRetention cacheRetention) {
            this.cacheRetention = cacheRetention;
            return this;
        }

        public Builder cacheKey(String cacheKey) {
            this.cacheKey = cacheKey;
            return this;
        }

        public Builder extraHeaders(Map<String, String> extraHeaders) {
            this.extraHeaders = extraHeaders;
            return this;
        }

        public Builder extraOptions(Map<String, Object> extraOptions) {
            this.extraOptions = extraOptions;
            return this;
        }

        public Builder responseFormat(ResponseFormat responseFormat) {
            this.responseFormat = responseFormat;
            return this;
        }

        public Builder serverTools(List<ServerTool> serverTools) {
            this.serverTools = serverTools == null ? List.of() : List.copyOf(serverTools);
            return this;
        }

        public Builder serverTools(ServerTool... serverTools) {
            this.serverTools = serverTools == null ? List.of() : List.of(serverTools);
            return this;
        }

        public Builder nativeToolDiscovery(NativeToolDiscovery nativeToolDiscovery) {
            this.nativeToolDiscovery = nativeToolDiscovery;
            return this;
        }

        public ChatRequest build() {
            return new ChatRequest(model, systemPrompt, messages, tools, temperature, maxOutputTokens,
                    reasoningEffort, cacheRetention, cacheKey, extraHeaders, extraOptions,
                    responseFormat, serverTools, nativeToolDiscovery);
        }
    }
}
