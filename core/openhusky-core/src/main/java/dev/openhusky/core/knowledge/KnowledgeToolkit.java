package dev.openhusky.core.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** {@link AgentTool} wrapper for {@link KnowledgeRetriever} with Fail-Closed filters and {@link Citation} details. */
public final class KnowledgeToolkit implements AgentTool {

    public static final String DEFAULT_TOOL_NAME = "search_knowledge";
    public static final String DEFAULT_DESCRIPTION =
            "Search the organization's knowledge base for authoritative documents and facts. Cite sources using [1], [2], etc.";

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final KnowledgeRetriever retriever;
    private final int defaultTopK;
    private final int maxTopK;
    private final int maxSnippetChars;
    private final int maxChunkChars;
    private final Set<String> allowedFilterKeys;
    private final ToolSpec spec;

    private KnowledgeToolkit(Builder b) {
        this.retriever = b.retriever;
        this.defaultTopK = b.defaultTopK;
        this.maxTopK = b.maxTopK;
        this.maxSnippetChars = b.maxSnippetChars;
        this.maxChunkChars = b.maxChunkChars;
        this.allowedFilterKeys = Set.copyOf(b.allowedFilterKeys);
        this.spec = buildSpec(b.toolName, b.description);
    }

    public static AgentTool tool(KnowledgeRetriever retriever) { return builder(retriever).build(); }
    public static Builder builder(KnowledgeRetriever retriever) { return new Builder(retriever); }

    private ToolSpec buildSpec(String toolName, String description) {
        ObjectNode root = MAPPER.createObjectNode().put("type", "object");
        ObjectNode props = root.putObject("properties");
        props.putObject("query").put("type", "string").put("description", "Search query.");
        props.putObject("top_k").put("type", "integer").put("minimum", 1).put("maximum", maxTopK)
                .put("description", "Maximum chunks to retrieve (default " + defaultTopK + ").");
        if (!allowedFilterKeys.isEmpty()) {
            props.putObject("filters").put("type", "object")
                    .put("description", "Optional metadata filters (allowed keys: " + String.join(", ", allowedFilterKeys) + ").");
        }
        root.putArray("required").add("query");
        return new ToolSpec(toolName, description, root);
    }

    @Override public ToolSpec spec() { return spec; }
    @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
    @Override public boolean readOnly() { return true; }

    @Override
    public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
        String query = arguments == null || arguments.get("query") == null ? null : String.valueOf(arguments.get("query")).trim();
        if (query == null || query.isEmpty()) return ToolResult.error("Missing required argument: query");
        if (context.abortSignal().isAborted()) return ToolResult.error("Knowledge retrieval aborted");

        int topK = parseTopK(arguments.get("top_k"));
        Map<String, Object> safeFilters = filterAllowed(arguments.get("filters"));
        List<KnowledgeChunk> chunks = retriever.retrieve(new KnowledgeRequest(
                query, context.principal(), context.sessionId(), topK, safeFilters, context.abortSignal()));
        if (context.abortSignal().isAborted()) return ToolResult.error("Knowledge retrieval aborted");
        if (chunks == null) chunks = List.of();

        List<Map<String, Object>> citationMaps = new ArrayList<>(chunks.size());
        StringBuilder sb = new StringBuilder();
        if (chunks.isEmpty()) {
            sb.append("No relevant knowledge chunks found for query: ").append(query);
        } else {
            for (int i = 0; i < chunks.size(); i++) {
                KnowledgeChunk chunk = chunks.get(i);
                citationMaps.add(Citation.fromChunk(chunk, maxSnippetChars).toMap());
                if (i > 0) sb.append("\n\n");
                sb.append('[').append(i + 1).append("] ")
                        .append(chunk.title() != null && !chunk.title().isBlank() ? chunk.title() : chunk.id());
                if (chunk.sourceUri() != null && !chunk.sourceUri().isBlank()) sb.append(" (").append(chunk.sourceUri()).append(')');
                if (chunk.score() != null) sb.append(String.format(Locale.ROOT, " [score: %.2f]", chunk.score()));
                sb.append('\n').append(Citation.truncateSafe(chunk.content().trim(), maxChunkChars));
            }
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("query", query);
        details.put("resultCount", chunks.size());
        details.put(Citation.DETAILS_KEY, List.copyOf(citationMaps));
        return ToolResult.okWithDetails(sb.toString(), details);
    }

    private int parseTopK(Object raw) {
        if (raw instanceof Number n) return Math.max(1, Math.min(n.intValue(), maxTopK));
        if (raw instanceof String s && !s.isBlank()) {
            try { return Math.max(1, Math.min(Integer.parseInt(s.trim()), maxTopK)); } catch (NumberFormatException ignored) {}
        }
        return defaultTopK;
    }

    private Map<String, Object> filterAllowed(Object raw) {
        if (allowedFilterKeys.isEmpty() || !(raw instanceof Map<?, ?> rf)) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        rf.forEach((k, v) -> {
            if (k != null && v != null && allowedFilterKeys.contains(String.valueOf(k))) out.put(String.valueOf(k), v);
        });
        return out;
    }

    public static final class Builder {
        private final KnowledgeRetriever retriever;
        private String toolName = DEFAULT_TOOL_NAME;
        private String description = DEFAULT_DESCRIPTION;
        private int defaultTopK = KnowledgeRequest.DEFAULT_TOP_K, maxTopK = 20, maxSnippetChars = 300, maxChunkChars = 2_000;
        private Set<String> allowedFilterKeys = Set.of();

        private Builder(KnowledgeRetriever retriever) { this.retriever = Objects.requireNonNull(retriever, "retriever"); }
        public Builder toolName(String v) { this.toolName = Objects.requireNonNull(v, "toolName").trim(); return this; }
        public Builder description(String v) { this.description = Objects.requireNonNull(v, "description"); return this; }
        public Builder defaultTopK(int v) { this.defaultTopK = v; return this; }
        public Builder maxTopK(int v) { this.maxTopK = v; return this; }
        public Builder maxSnippetChars(int v) { this.maxSnippetChars = v; return this; }
        public Builder maxChunkChars(int v) { this.maxChunkChars = v; return this; }
        public Builder allowedFilterKeys(Set<String> v) { this.allowedFilterKeys = v == null ? Set.of() : Set.copyOf(v); return this; }
        public KnowledgeToolkit build() {
            if (toolName.isEmpty() || defaultTopK <= 0 || maxTopK < defaultTopK || maxSnippetChars <= 0 || maxChunkChars <= 0) {
                throw new IllegalArgumentException("Invalid KnowledgeToolkit configuration");
            }
            return new KnowledgeToolkit(this);
        }
    }
}
