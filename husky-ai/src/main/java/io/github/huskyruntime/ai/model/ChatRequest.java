package io.github.huskyruntime.ai.model;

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
        Map<String, Object> extraOptions
) {
    public ChatRequest {
        model = Objects.requireNonNull(model, "model");
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
        extraOptions = extraOptions == null ? Map.of() : Map.copyOf(extraOptions);
    }

    public static Builder builder(ModelSpec model) {
        return new Builder(model);
    }

    public Builder toBuilder() {
        return new Builder(model)
                .systemPrompt(systemPrompt)
                .messages(messages)
                .tools(tools)
                .temperature(temperature)
                .maxOutputTokens(maxOutputTokens)
                .extraOptions(extraOptions);
    }

    public static final class Builder {
        private final ModelSpec model;
        private String systemPrompt = "";
        private List<Message> messages = List.of();
        private List<ToolSpec> tools = List.of();
        private Double temperature;
        private Integer maxOutputTokens;
        private Map<String, Object> extraOptions = Map.of();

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

        public Builder extraOptions(Map<String, Object> extraOptions) {
            this.extraOptions = extraOptions;
            return this;
        }

        public ChatRequest build() {
            return new ChatRequest(model, systemPrompt, messages, tools, temperature, maxOutputTokens, extraOptions);
        }
    }
}
