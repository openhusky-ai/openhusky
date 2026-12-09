package dev.openhusky.core.artifact;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
import java.util.Optional;
import java.util.Set;

/**
 * Built-in read-only toolkit exposing paginated artifact inspection ({@code read_artifact} and
 * {@code list_artifacts}) with Fail-Closed scope derivation strictly from {@link ToolContext}.
 */
public final class ArtifactToolkit {

    public static final String TOOL_READ_ARTIFACT = "read_artifact";
    public static final String TOOL_LIST_ARTIFACTS = "list_artifacts";
    public static final int DEFAULT_MAX_CHARS = 8_000;
    public static final int DEFAULT_MAX_CHARS_CAP = 32_000;

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final Set<String> TEXT_APPLICATION_TYPES = Set.of(
            "application/json",
            "application/xml",
            "application/javascript",
            "application/csv",
            "application/x-ndjson",
            "application/yaml",
            "application/x-yaml"
    );

    private final ArtifactStore store;
    private final int defaultMaxChars;
    private final int maxCharsCap;
    private final boolean allowUserScope;
    private final boolean allowTenantScope;

    private ArtifactToolkit(Builder builder) {
        this.store = builder.store;
        this.defaultMaxChars = builder.defaultMaxChars;
        this.maxCharsCap = builder.maxCharsCap;
        this.allowUserScope = builder.allowUserScope;
        this.allowTenantScope = builder.allowTenantScope;
    }

    public static Builder builder(ArtifactStore store) {
        return new Builder(store);
    }

    public static List<AgentTool> tools(ArtifactStore store) {
        return builder(store).build().tools();
    }

    public List<AgentTool> tools() {
        return List.of(new ReadArtifactTool(), new ListArtifactsTool());
    }

    static boolean isTextReadableMime(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        int semicolon = contentType.indexOf(';');
        String base = (semicolon >= 0 ? contentType.substring(0, semicolon) : contentType)
                .trim()
                .toLowerCase(Locale.ROOT);
        if (base.startsWith("text/")) {
            return true;
        }
        if (TEXT_APPLICATION_TYPES.contains(base)) {
            return true;
        }
        return base.endsWith("+json") || base.endsWith("+xml");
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

    private final class ReadArtifactTool implements AgentTool {

        private final ToolSpec spec = buildSpec();

        private ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("artifact_id")
                    .put("type", "string")
                    .put("description", "Opaque artifact identifier (e.g. 'art_...').");
            props.putObject("offset")
                    .put("type", "integer")
                    .put("minimum", 0)
                    .put("description", "Character offset to start reading from (default 0).");
            props.putObject("max_chars")
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", maxCharsCap)
                    .put("description", "Maximum UTF-8 characters to return (default " + defaultMaxChars + ", max " + maxCharsCap + ").");
            root.putArray("required").add("artifact_id");
            return new ToolSpec(
                    TOOL_READ_ARTIFACT,
                    "Read a UTF-8 text artifact in paginated character slices by opaque artifact_id.",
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
            if (arguments == null) {
                return ToolResult.error("Missing required argument: artifact_id");
            }
            String artifactId = readString(arguments.get("artifact_id"));
            if (artifactId == null) {
                return ToolResult.error("Missing required argument: artifact_id");
            }

            Integer offsetVal = readInt(arguments.get("offset"));
            int offset = offsetVal != null ? offsetVal : 0;
            if (offset < 0) {
                return ToolResult.error("Argument 'offset' must be >= 0");
            }

            Integer maxCharsVal = readInt(arguments.get("max_chars"));
            int requestedMax = maxCharsVal != null ? maxCharsVal : defaultMaxChars;
            int maxChars = Math.max(1, Math.min(requestedMax, maxCharsCap));

            ArtifactScope caller = ArtifactScope.forSession(context.principal(), context.sessionId());
            Optional<ArtifactMetadata> metaOpt = store.getMetadata(caller, artifactId);
            if (metaOpt.isEmpty()) {
                return notFoundResult(artifactId);
            }
            ArtifactMetadata meta = metaOpt.get();
            ArtifactVisibility vis = meta.scope().visibility();
            if ((vis == ArtifactVisibility.USER && !allowUserScope)
                    || (vis == ArtifactVisibility.TENANT && !allowTenantScope)) {
                return notFoundResult(artifactId);
            }
            if (!isTextReadableMime(meta.contentType())) {
                return ToolResult.error("Artifact '" + artifactId + "' has binary content type '"
                        + meta.contentType() + "' and cannot be read as UTF-8 text (size: "
                        + meta.byteSize() + " bytes).");
            }

            Optional<ArtifactSlice> sliceOpt = store.readUtf8Slice(caller, artifactId, offset, maxChars);
            if (sliceOpt.isEmpty()) {
                return notFoundResult(artifactId);
            }
            ArtifactSlice slice = sliceOpt.get();

            StringBuilder sb = new StringBuilder();
            sb.append("[Artifact ").append(slice.artifactId())
                    .append(" | name=").append(slice.name())
                    .append(" | content_type=").append(slice.contentType())
                    .append(" | total_bytes=").append(slice.totalBytes())
                    .append(" | offset=").append(slice.charOffset())
                    .append(" | chars=").append(slice.charCount())
                    .append("]\n");
            sb.append(slice.text());
            if (slice.hasMore()) {
                sb.append("\n[has_more=true, next_offset=").append(slice.nextCharOffset()).append(']');
            } else {
                sb.append("\n[has_more=false]");
            }

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("artifactId", slice.artifactId());
            details.put("name", slice.name());
            details.put("contentType", slice.contentType());
            details.put("byteSize", slice.totalBytes());
            details.put("charOffset", slice.charOffset());
            details.put("charCount", slice.charCount());
            details.put("hasMore", slice.hasMore());
            details.put("nextCharOffset", slice.nextCharOffset());
            return ToolResult.okWithDetails(sb.toString(), details);
        }

        private ToolResult notFoundResult(String artifactId) {
            return ToolResult.error("Artifact '" + artifactId + "' not found or not accessible");
        }
    }

    private final class ListArtifactsTool implements AgentTool {

        private final ToolSpec spec = buildSpec();

        private ToolSpec buildSpec() {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "object");
            ObjectNode props = root.putObject("properties");
            ObjectNode scopeProp = props.putObject("scope");
            scopeProp.put("type", "string");
            ArrayNode enumNode = scopeProp.putArray("enum");
            enumNode.add("session");
            if (allowUserScope) {
                enumNode.add("user");
            }
            if (allowTenantScope) {
                enumNode.add("tenant");
            }
            scopeProp.put("description", "Visibility scope to list (default 'session').");
            props.putObject("name_prefix")
                    .put("type", "string")
                    .put("description", "Optional prefix filter on logical artifact name.");
            props.putObject("limit")
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", 100)
                    .put("description", "Maximum number of artifacts to return (default 20, max 100).");
            return new ToolSpec(
                    TOOL_LIST_ARTIFACTS,
                    "List non-expired artifacts accessible in the requested visibility scope.",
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
            String scopeStr = readString(args.get("scope"));
            String normalizedScope = scopeStr == null ? "session" : scopeStr.toLowerCase(Locale.ROOT);

            ArtifactScope targetScope;
            switch (normalizedScope) {
                case "session" -> targetScope = ArtifactScope.forSession(context.principal(), context.sessionId());
                case "user" -> {
                    if (!allowUserScope) {
                        return ToolResult.error("User-scoped artifact listing is disabled");
                    }
                    targetScope = ArtifactScope.forUser(context.principal());
                }
                case "tenant" -> {
                    if (!allowTenantScope) {
                        return ToolResult.error("Tenant-scoped artifact listing is disabled");
                    }
                    targetScope = ArtifactScope.forTenant(context.principal());
                }
                default -> {
                    return ToolResult.error("Invalid scope '" + scopeStr + "'. Expected 'session', 'user', or 'tenant'.");
                }
            }

            String namePrefix = readString(args.get("name_prefix"));
            Integer limitVal = readInt(args.get("limit"));
            int limit = limitVal != null ? Math.max(1, Math.min(limitVal, 100)) : 20;

            List<ArtifactMetadata> artifacts = store.list(targetScope, new ArtifactListQuery(namePrefix, limit));
            List<Map<String, Object>> artifactDetails = new ArrayList<>(artifacts.size());
            StringBuilder sb = new StringBuilder();
            if (artifacts.isEmpty()) {
                sb.append("No artifacts found in scope '").append(normalizedScope).append("'.");
            } else {
                sb.append("Artifacts in scope '").append(normalizedScope).append("' (").append(artifacts.size()).append("):\n");
                for (ArtifactMetadata meta : artifacts) {
                    sb.append("- ").append(meta.id())
                            .append(" | name=").append(meta.name())
                            .append(" | content_type=").append(meta.contentType())
                            .append(" | bytes=").append(meta.byteSize())
                            .append(" | created_at=").append(meta.createdAt());
                    if (meta.expiresAt() != null) {
                        sb.append(" | expires_at=").append(meta.expiresAt());
                    }
                    sb.append('\n');

                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", meta.id());
                    row.put("name", meta.name());
                    row.put("contentType", meta.contentType());
                    row.put("byteSize", meta.byteSize());
                    row.put("createdAt", meta.createdAt().toString());
                    if (meta.expiresAt() != null) {
                        row.put("expiresAt", meta.expiresAt().toString());
                    }
                    artifactDetails.add(row);
                }
            }

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("count", artifacts.size());
            details.put("scope", normalizedScope);
            details.put("artifacts", artifactDetails);
            return ToolResult.okWithDetails(sb.toString().trim(), details);
        }
    }

    public static final class Builder {
        private final ArtifactStore store;
        private int defaultMaxChars = DEFAULT_MAX_CHARS;
        private int maxCharsCap = DEFAULT_MAX_CHARS_CAP;
        private boolean allowUserScope = true;
        private boolean allowTenantScope = false;

        private Builder(ArtifactStore store) {
            this.store = Objects.requireNonNull(store, "store");
        }

        public Builder defaultMaxChars(int defaultMaxChars) {
            if (defaultMaxChars <= 0) {
                throw new IllegalArgumentException("defaultMaxChars must be > 0: " + defaultMaxChars);
            }
            this.defaultMaxChars = defaultMaxChars;
            return this;
        }

        public Builder maxCharsCap(int maxCharsCap) {
            if (maxCharsCap <= 0) {
                throw new IllegalArgumentException("maxCharsCap must be > 0: " + maxCharsCap);
            }
            this.maxCharsCap = maxCharsCap;
            return this;
        }

        public Builder allowUserScope(boolean allowUserScope) {
            this.allowUserScope = allowUserScope;
            return this;
        }

        public Builder allowTenantScope(boolean allowTenantScope) {
            this.allowTenantScope = allowTenantScope;
            return this;
        }

        public ArtifactToolkit build() {
            if (defaultMaxChars > maxCharsCap) {
                throw new IllegalArgumentException("defaultMaxChars (" + defaultMaxChars
                        + ") must be <= maxCharsCap (" + maxCharsCap + ")");
            }
            return new ArtifactToolkit(this);
        }
    }
}
