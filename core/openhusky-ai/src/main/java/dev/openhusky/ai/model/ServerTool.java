package dev.openhusky.ai.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * Provider-executed server-side built-in tools (Web Search, Code Execution, URL Context, or raw vendor spec)
 * that coexist safely alongside client-executed {@link ToolSpec} function tools on {@link ChatRequest}.
 */
public sealed interface ServerTool permits
        ServerTool.WebSearch,
        ServerTool.CodeExecution,
        ServerTool.UrlContext,
        ServerTool.Raw {

    record WebSearch() implements ServerTool {}

    record CodeExecution() implements ServerTool {}

    record UrlContext() implements ServerTool {}

    /**
     * Escape hatch for vendor-specific server tool configurations (e.g. OpenAI {@code web_search} with
     * {@code search_context_size}/{@code user_location}, Anthropic {@code web_search_20250305} with
     * {@code allowed_domains}/{@code max_uses}, or Gemini {@code googleSearchRetrieval}).
     */
    record Raw(JsonNode spec) implements ServerTool {
        public Raw {
            Objects.requireNonNull(spec, "spec");
            if (!spec.isObject()) {
                throw new IllegalArgumentException(
                        "ServerTool.Raw spec must be a JSON object, got: " + spec.getNodeType());
            }
            spec = spec.deepCopy();
        }
    }

    static WebSearch webSearch() {
        return new WebSearch();
    }

    static CodeExecution codeExecution() {
        return new CodeExecution();
    }

    static UrlContext urlContext() {
        return new UrlContext();
    }

    static Raw raw(JsonNode spec) {
        return new Raw(spec);
    }
}
