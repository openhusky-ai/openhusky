package dev.openhusky.core.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.durable.DurableErrorSanitizer;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Prompt-cache-friendly on-demand long-term memory toolkit ({@code memory_remember},
 * {@code memory_recall}, {@code memory_forget}) deriving {@link MemoryScope} strictly from
 * {@link ToolContext#principal()} and host-configured {@code agentId}/{@code namespace}.
 */
public final class MemoryToolkit {

    public static final String TOOL_REMEMBER = "memory_remember";
    public static final String TOOL_RECALL = "memory_recall";
    public static final String TOOL_FORGET = "memory_forget";
    public static final int DEFAULT_RECALL_LIMIT = 10;
    public static final int DEFAULT_MAX_CONTENT_CHARS = 4_096;

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final MemoryStore store;
    private final String agentId;
    private final String namespace;
    private final int defaultRecallLimit;
    private final int maxContentChars;
    private final Duration defaultTtl;
    private final Clock clock;

    private MemoryToolkit(Builder builder) {
        this.store = builder.store;
        this.agentId = builder.agentId;
        this.namespace = builder.namespace;
        this.defaultRecallLimit = builder.defaultRecallLimit;
        this.maxContentChars = builder.maxContentChars;
        this.defaultTtl = builder.defaultTtl;
        this.clock = builder.clock;
    }

    public static Builder builder(MemoryStore store) {
        return new Builder(store);
    }

    public static List<AgentTool> tools(MemoryStore store) {
        return builder(store).build().tools();
    }

    public List<AgentTool> tools() {
        return List.of(new RememberTool(), new RecallTool(), new ForgetTool());
    }

    private MemoryScope scopeFor(ToolContext context) {
        return MemoryScope.forPrincipal(context.principal(), agentId, namespace);
    }

    private static String readString(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = String.valueOf(raw).trim();
        return s.isEmpty() ? null : s;
    }

    private static Integer readInt(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number num) {
            return num.intValue();
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static List<String> readStringList(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof List<?> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) {
                        out.add(s);
                    }
                }
            }
            return out;
        }
        return List.of();
    }

    private final class RememberTool implements AgentTool {

        private final ToolSpec spec = buildSpec();

        private ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("key")
                    .put("type", "string")
                    .put("description", "Stable memory key (e.g. 'user.language', 'pref.theme'). Idempotent on upsert.");
            props.putObject("content")
                    .put("type", "string")
                    .put("description", "Concise factual memory content to store (max " + maxContentChars + " chars).");
            ObjectNode tags = props.putObject("tags");
            tags.put("type", "array");
            tags.putObject("items").put("type", "string");
            tags.put("description", "Optional short lowercase tags for filtering.");
            props.putObject("ttl_seconds")
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("description", "Optional expiration TTL in seconds.");
            root.putArray("required").add("key").add("content");
            return new ToolSpec(
                    TOOL_REMEMBER,
                    "Save or update a durable key-idempotent user preference or fact across sessions.",
                    root
            );
        }

        @Override
        public ToolSpec spec() {
            return spec;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.SEQUENTIAL;
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            if (arguments == null) {
                return ToolResult.error("Missing required arguments: key, content");
            }
            String key = readString(arguments.get("key"));
            if (key == null) {
                return ToolResult.error("Missing required argument: key");
            }
            String content = readString(arguments.get("content"));
            if (content == null) {
                return ToolResult.error("Missing required argument: content");
            }
            if (content.length() > maxContentChars) {
                return ToolResult.error("Memory content exceeds maxContentChars limit (" + maxContentChars + " chars)");
            }

            List<String> tags = readStringList(arguments.get("tags"));
            Integer ttlSeconds = readInt(arguments.get("ttl_seconds"));
            if (ttlSeconds != null && ttlSeconds <= 0) {
                return ToolResult.error("Argument 'ttl_seconds' must be > 0");
            }
            Instant expiresAt = null;
            if (ttlSeconds != null) {
                expiresAt = clock.instant().plusSeconds(ttlSeconds.longValue());
            } else if (defaultTtl != null) {
                expiresAt = clock.instant().plus(defaultTtl);
            }

            try {
                MemoryPutRequest req = MemoryPutRequest.builder(key, content)
                        .tags(tags)
                        .expiresAt(expiresAt)
                        .build();
                MemoryRecord saved = store.upsert(scopeFor(context), req);
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("id", saved.id());
                details.put("key", saved.key());
                details.put("tags", saved.tags());
                details.put("updatedAt", saved.updatedAt().toString());
                if (saved.expiresAt() != null) {
                    details.put("expiresAt", saved.expiresAt().toString());
                }
                return ToolResult.okWithDetails("Remembered memory '" + saved.key() + "' (id=" + saved.id() + ").", details);
            } catch (IllegalArgumentException e) {
                return ToolResult.error("Invalid memory entry: " + DurableErrorSanitizer.toolFailureMessage(e));
            }
        }
    }

    private final class RecallTool implements AgentTool {

        private final ToolSpec spec = buildSpec();

        private ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("query")
                    .put("type", "string")
                    .put("description", "Optional keyword or phrase to search memories.");
            ObjectNode tags = props.putObject("tags");
            tags.put("type", "array");
            tags.putObject("items").put("type", "string");
            tags.put("description", "Optional tags (AND-filtered) to narrow recalled memories.");
            props.putObject("limit")
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", 50)
                    .put("description", "Maximum memories to recall (default " + defaultRecallLimit + ", max 50).");
            return new ToolSpec(
                    TOOL_RECALL,
                    "Recall relevant long-term memories for the current user across sessions.",
                    root
            );
        }

        @Override
        public ToolSpec spec() {
            return spec;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.PARALLEL_SAFE;
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            Map<String, Object> args = arguments != null ? arguments : Map.of();
            String query = readString(args.get("query"));
            List<String> tags = readStringList(args.get("tags"));
            Integer limitVal = readInt(args.get("limit"));
            int limit = limitVal != null ? Math.max(1, Math.min(limitVal, 50)) : defaultRecallLimit;

            MemoryScope scope = scopeFor(context);
            List<MemoryRecord> records = (query == null && tags.isEmpty())
                    ? store.list(scope, limit)
                    : store.search(scope, MemoryQuery.builder()
                    .query(query)
                    .tags(tags)
                    .limit(limit)
                    .now(clock.instant())
                    .build());

            List<String> keys = new ArrayList<>(records.size());
            StringBuilder sb = new StringBuilder();
            if (records.isEmpty()) {
                sb.append("No matching memories found.");
            } else {
                sb.append("Recalled ").append(records.size()).append(" memory record(s):\n");
                for (MemoryRecord rec : records) {
                    keys.add(rec.key());
                    sb.append("- [").append(rec.key()).append("] ").append(rec.content());
                    if (!rec.tags().isEmpty()) {
                        sb.append(" (tags: ").append(String.join(", ", rec.tags())).append(')');
                    }
                    sb.append('\n');
                }
            }

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("count", records.size());
            details.put("keys", List.copyOf(keys));
            return ToolResult.okWithDetails(sb.toString().trim(), details);
        }
    }

    private final class ForgetTool implements AgentTool {

        private final ToolSpec spec = buildSpec();

        private ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("key")
                    .put("type", "string")
                    .put("description", "Memory key or record id to forget.");
            root.putArray("required").add("key");
            return new ToolSpec(
                    TOOL_FORGET,
                    "Delete a stored long-term memory by key or record id.",
                    root
            );
        }

        @Override
        public ToolSpec spec() {
            return spec;
        }

        @Override
        public ToolExecutionMode executionMode() {
            return ToolExecutionMode.SEQUENTIAL;
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
            if (arguments == null) {
                return ToolResult.error("Missing required argument: key");
            }
            String key = readString(arguments.get("key"));
            if (key == null) {
                return ToolResult.error("Missing required argument: key");
            }
            boolean deleted = store.delete(scopeFor(context), key);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("deleted", deleted);
            details.put("key", key);
            String text = deleted
                    ? "Deleted memory '" + key + "'."
                    : "Memory '" + key + "' was not found.";
            return ToolResult.okWithDetails(text, details);
        }
    }

    public static final class Builder {
        private final MemoryStore store;
        private String agentId = MemoryScope.DEFAULT_AGENT_ID;
        private String namespace = MemoryScope.DEFAULT_NAMESPACE;
        private int defaultRecallLimit = DEFAULT_RECALL_LIMIT;
        private int maxContentChars = DEFAULT_MAX_CONTENT_CHARS;
        private Duration defaultTtl;
        private Clock clock = Clock.systemUTC();

        private Builder(MemoryStore store) {
            this.store = Objects.requireNonNull(store, "store");
        }

        public Builder agentId(String agentId) {
            this.agentId = (agentId == null || agentId.isBlank()) ? MemoryScope.DEFAULT_AGENT_ID : agentId.trim();
            return this;
        }

        public Builder namespace(String namespace) {
            this.namespace = (namespace == null || namespace.isBlank()) ? MemoryScope.DEFAULT_NAMESPACE : namespace.trim();
            return this;
        }

        public Builder defaultRecallLimit(int defaultRecallLimit) {
            if (defaultRecallLimit <= 0 || defaultRecallLimit > 50) {
                throw new IllegalArgumentException("defaultRecallLimit must be in [1, 50]: " + defaultRecallLimit);
            }
            this.defaultRecallLimit = defaultRecallLimit;
            return this;
        }

        public Builder maxContentChars(int maxContentChars) {
            if (maxContentChars <= 0) {
                throw new IllegalArgumentException("maxContentChars must be > 0: " + maxContentChars);
            }
            this.maxContentChars = maxContentChars;
            return this;
        }

        public Builder defaultTtl(Duration defaultTtl) {
            if (defaultTtl != null && (defaultTtl.isNegative() || defaultTtl.isZero())) {
                throw new IllegalArgumentException("defaultTtl must be positive: " + defaultTtl);
            }
            this.defaultTtl = defaultTtl;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public MemoryToolkit build() {
            return new MemoryToolkit(this);
        }
    }
}
