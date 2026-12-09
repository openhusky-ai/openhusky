package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Optional, capability-gated {@link ToolProvider} exposing read-only MCP resource discovery
 * ({@code mcp__list_resources}) and reading ({@code mcp__read_resource}) tools with strict
 * context-window protection ceilings and multi-tenant {@link McpRequestContext} propagation.
 */
public final class McpResourceToolkit implements ToolProvider {

    public static final String TOOL_LIST_RESOURCES = "mcp__list_resources";
    public static final String TOOL_READ_RESOURCE = "mcp__read_resource";
    public static final int DEFAULT_MAX_CHARS = 32_000;
    public static final int DEFAULT_MAX_BYTES = 64 * 1024;
    public static final int DEFAULT_LIST_LIMIT = 50;
    public static final int DEFAULT_MAX_LIST_LIMIT = 200;

    private final Map<String, McpClient> capableClients;
    private final int maxChars;
    private final int maxBytes;
    private final int defaultListLimit;
    private final int maxListLimit;
    private final boolean includeTemplates;
    private final boolean allowInlineBinaryDocuments;
    private final List<AgentTool> exposedTools;

    private McpResourceToolkit(Builder builder) {
        this.maxChars = builder.maxChars;
        this.maxBytes = builder.maxBytes;
        this.defaultListLimit = builder.defaultListLimit;
        this.maxListLimit = builder.maxListLimit;
        this.includeTemplates = builder.includeTemplates;
        this.allowInlineBinaryDocuments = builder.allowInlineBinaryDocuments;

        Map<String, McpClient> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, McpClient> entry : builder.clients.entrySet()) {
            String serverName = entry.getKey();
            McpClient client = entry.getValue();
            if (client == null) {
                continue;
            }
            if (builder.serverFilter != null && !builder.serverFilter.test(serverName)) {
                continue;
            }
            McpModels.ServerInfo info = client.serverInfo();
            if (info != null && info.capabilities().resources()) {
                filtered.put(serverName, client);
            }
        }
        this.capableClients = filtered.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(filtered));
        this.exposedTools = this.capableClients.isEmpty()
                ? List.of()
                : List.of(new ListResourcesTool(), new ReadResourceTool());
    }

    public static McpResourceToolkit of(McpToolkit toolkit) {
        return builder(toolkit).build();
    }

    public static Builder builder(McpToolkit toolkit) {
        Objects.requireNonNull(toolkit, "toolkit");
        return new Builder().clients(toolkit.clients());
    }

    public static Builder builder() {
        return new Builder();
    }

    public boolean hasCapableServers() {
        return !capableClients.isEmpty();
    }

    public List<String> capableServerNames() {
        return capableClients.isEmpty() ? List.of() : List.copyOf(capableClients.keySet());
    }

    public List<AgentTool> tools() {
        return exposedTools;
    }

    @Override
    public List<AgentTool> resolve(ToolResolutionContext context) {
        return exposedTools;
    }

    private final class ListResourcesTool implements AgentTool {

        private final ToolSpec spec;

        private ListResourcesTool() {
            ObjectNode schema = McpProtocol.objectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");

            String serverHint = capableClients.isEmpty()
                    ? ""
                    : " Available resource servers: " + String.join(", ", capableClients.keySet()) + ".";
            props.putObject("server")
                    .put("type", "string")
                    .put("description", "Optional MCP server name filter." + serverHint);
            props.putObject("cursor")
                    .put("type", "string")
                    .put("description", "Opaque pagination cursor returned by a previous call (valid when targeting a single server).");
            ObjectNode limitNode = props.putObject("limit");
            limitNode.put("type", "integer");
            limitNode.put("minimum", 1);
            limitNode.put("maximum", maxListLimit);
            limitNode.put("default", defaultListLimit);
            limitNode.put("description", "Maximum number of resource entries to return (1-" + maxListLimit + ").");
            ObjectNode templatesNode = props.putObject("include_templates");
            templatesNode.put("type", "boolean");
            templatesNode.put("default", includeTemplates);
            templatesNode.put("description", "Whether to include URI templates from resources/templates/list.");

            this.spec = new ToolSpec(
                    TOOL_LIST_RESOURCES,
                    "Discover available read-only MCP resources and URI templates across connected MCP servers.",
                    schema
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
            if (capableClients.isEmpty()) {
                return ToolResult.error("No connected MCP servers advertise resources capability.");
            }
            String requestedServer = optionalTrimmedString(arguments, "server");
            String cursor = optionalTrimmedString(arguments, "cursor");
            int limit = clampLimit(optionalInt(arguments, "limit", defaultListLimit));
            boolean fetchTemplates = optionalBoolean(arguments, "include_templates", includeTemplates);

            List<String> targetServers;
            if (requestedServer != null) {
                if (!capableClients.containsKey(requestedServer)) {
                    return ToolResult.error("Unknown or non-resource MCP server '" + requestedServer
                            + "'. Available resource servers: " + capableServerNames());
                }
                targetServers = List.of(requestedServer);
            } else {
                targetServers = capableServerNames();
            }

            if (cursor != null && targetServers.size() > 1) {
                return ToolResult.error("Specify 'server' when passing 'cursor' with multiple MCP resource servers: "
                        + targetServers);
            }

            AbortSignal signal = context != null ? context.abortSignal() : AbortSignal.none();
            signal.throwIfAborted();

            List<ServerResourceEntry> entries = new ArrayList<>();
            List<ServerTemplateEntry> templateEntries = new ArrayList<>();
            Map<String, String> errors = new LinkedHashMap<>();
            String nextCursor = null;
            boolean truncated = false;
            int succeededServers = 0;

            for (String serverName : targetServers) {
                int remaining = limit - entries.size();
                if (remaining <= 0) {
                    truncated = true;
                    break;
                }

                McpClient client = capableClients.get(serverName);
                McpRequestContext reqCtx = McpRequestContext.fromToolContext(serverName, context);

                try {
                    if (cursor != null) {
                        McpModels.ResourceListPage page = client.listResourcesPage(cursor, signal, reqCtx);
                        List<McpModels.ResourceInfo> pageItems = page.resources();
                        if (pageItems.size() > remaining) {
                            for (int i = 0; i < remaining; i++) {
                                entries.add(new ServerResourceEntry(serverName, pageItems.get(i)));
                            }
                            truncated = true;
                        } else {
                            for (McpModels.ResourceInfo info : pageItems) {
                                entries.add(new ServerResourceEntry(serverName, info));
                            }
                        }
                        if (page.nextCursor() != null) {
                            nextCursor = page.nextCursor();
                            truncated = true;
                        }
                    } else {
                        String pageCursor = null;
                        while (true) {
                            int needed = limit - entries.size();
                            if (needed <= 0) {
                                truncated = true;
                                break;
                            }
                            McpModels.ResourceListPage page = client.listResourcesPage(pageCursor, signal, reqCtx);
                            List<McpModels.ResourceInfo> pageItems = page.resources();
                            if (pageItems.size() > needed) {
                                for (int i = 0; i < needed; i++) {
                                    entries.add(new ServerResourceEntry(serverName, pageItems.get(i)));
                                }
                                truncated = true;
                                if (targetServers.size() == 1 && page.nextCursor() != null) {
                                    nextCursor = page.nextCursor();
                                }
                                break;
                            }
                            for (McpModels.ResourceInfo info : pageItems) {
                                entries.add(new ServerResourceEntry(serverName, info));
                            }
                            pageCursor = page.nextCursor();
                            if (pageCursor == null) {
                                break;
                            }
                            if (entries.size() >= limit) {
                                truncated = true;
                                if (targetServers.size() == 1) {
                                    nextCursor = pageCursor;
                                }
                                break;
                            }
                        }
                    }

                    if (fetchTemplates && cursor == null) {
                        try {
                            List<McpModels.ResourceTemplate> templates = client.listResourceTemplates(signal, reqCtx);
                            for (McpModels.ResourceTemplate template : templates) {
                                templateEntries.add(new ServerTemplateEntry(serverName, template));
                            }
                        } catch (McpException templateEx) {
                            if (!Integer.valueOf(McpProtocol.JSONRPC_METHOD_NOT_FOUND).equals(templateEx.jsonRpcCode())) {
                                errors.put(serverName + " (templates)", templateEx.getMessage());
                            }
                        }
                    }
                    succeededServers++;
                } catch (AbortSignal.AbortedException aborted) {
                    throw aborted;
                } catch (McpException ex) {
                    errors.put(serverName, ex.getMessage());
                }
            }

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("servers", targetServers);
            details.put("resourceCount", entries.size());
            details.put("templateCount", templateEntries.size());
            details.put("nextCursor", nextCursor);
            details.put("truncated", truncated);
            if (!errors.isEmpty()) {
                details.put("errors", Collections.unmodifiableMap(new LinkedHashMap<>(errors)));
            }

            if (succeededServers == 0 && !errors.isEmpty()) {
                return ToolResult.error("Failed to list MCP resources: " + errors, details);
            }

            StringBuilder out = new StringBuilder();
            if (entries.isEmpty() && templateEntries.isEmpty()) {
                out.append("No MCP resources available.");
            } else {
                for (ServerResourceEntry entry : entries) {
                    appendResourceLine(out, entry.serverName(), entry.info());
                }
                for (ServerTemplateEntry entry : templateEntries) {
                    appendTemplateLine(out, entry.serverName(), entry.template());
                }
            }
            if (nextCursor != null) {
                out.append("\nnextCursor: ").append(nextCursor);
            }
            if (!errors.isEmpty()) {
                out.append("\nWarnings: ").append(errors);
            }
            return ToolResult.okWithDetails(out.toString().trim(), details);
        }
    }

    private final class ReadResourceTool implements AgentTool {

        private final ToolSpec spec;

        private ReadResourceTool() {
            ObjectNode schema = McpProtocol.objectNode();
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");

            props.putObject("uri")
                    .put("type", "string")
                    .put("description", "Exact MCP resource URI to read.");

            String serverHint = capableClients.isEmpty()
                    ? ""
                    : " Available resource servers: " + String.join(", ", capableClients.keySet()) + ".";
            props.putObject("server")
                    .put("type", "string")
                    .put("description", "Target MCP server name (optional when only 1 resource server exists; required otherwise)." + serverHint);

            ObjectNode maxCharsNode = props.putObject("max_chars");
            maxCharsNode.put("type", "integer");
            maxCharsNode.put("minimum", 1);
            maxCharsNode.put("maximum", maxChars);
            maxCharsNode.put("description", "Optional tighter per-call character limit (clamped to " + maxChars + ").");

            ArrayNode required = schema.putArray("required");
            required.add("uri");

            this.spec = new ToolSpec(
                    TOOL_READ_RESOURCE,
                    "Read a read-only MCP resource by URI with context-size safety ceilings.",
                    schema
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
            if (capableClients.isEmpty()) {
                return ToolResult.error("No connected MCP servers advertise resources capability.");
            }
            String uri = optionalTrimmedString(arguments, "uri");
            if (uri == null) {
                return ToolResult.error("Missing required argument: uri");
            }

            String requestedServer = optionalTrimmedString(arguments, "server");
            String targetServer;
            if (requestedServer == null) {
                if (capableClients.size() == 1) {
                    targetServer = capableClients.keySet().iterator().next();
                } else {
                    return ToolResult.error("Specify 'server' when multiple MCP resource servers are available: "
                            + capableServerNames());
                }
            } else if (!capableClients.containsKey(requestedServer)) {
                return ToolResult.error("Unknown or non-resource MCP server '" + requestedServer
                        + "'. Available resource servers: " + capableServerNames());
            } else {
                targetServer = requestedServer;
            }

            int requestedMaxChars = optionalInt(arguments, "max_chars", maxChars);
            int effectiveMaxChars = requestedMaxChars > 0 ? Math.min(requestedMaxChars, maxChars) : maxChars;

            AbortSignal signal = context != null ? context.abortSignal() : AbortSignal.none();
            signal.throwIfAborted();
            McpRequestContext reqCtx = McpRequestContext.fromToolContext(targetServer, context);
            McpClient client = capableClients.get(targetServer);

            final List<McpModels.ResourceContent> contents;
            try {
                contents = client.readResource(uri, signal, reqCtx);
            } catch (AbortSignal.AbortedException aborted) {
                throw aborted;
            } catch (McpException ex) {
                Map<String, Object> errDetails = new LinkedHashMap<>();
                errDetails.put("mcpServer", targetServer);
                errDetails.put("uri", uri);
                return ToolResult.error(
                        "Failed to read MCP resource '" + uri + "' from server '" + targetServer + "': " + ex.getMessage(),
                        errDetails
                );
            }

            List<ContentBlock> blocks = new ArrayList<>();
            int charsEmitted = 0;
            long utf8BytesEmitted = 0L;
            int totalTextChars = 0;
            boolean truncated = false;

            for (McpModels.ResourceContent item : contents) {
                String itemUri = (item.uri() != null && !item.uri().isBlank()) ? item.uri() : uri;
                String itemMime = (item.mimeType() != null && !item.mimeType().isBlank())
                        ? item.mimeType()
                        : "application/octet-stream";

                if (item.text() != null) {
                    String text = item.text();
                    totalTextChars += text.length();
                    if (!truncated) {
                        int remainingChars = effectiveMaxChars - charsEmitted;
                        long remainingBytes = (long) maxBytes - utf8BytesEmitted;
                        if (remainingChars <= 0 || remainingBytes <= 0L) {
                            truncated = true;
                        } else {
                            TruncationResult slice = truncateUtf16AndUtf8(text, remainingChars, remainingBytes);
                            charsEmitted += slice.charsTaken();
                            utf8BytesEmitted += slice.utf8BytesTaken();
                            if (slice.truncated()) {
                                truncated = true;
                                if (!slice.text().isEmpty()) {
                                    blocks.add(new ContentBlock.TextBlock(slice.text()));
                                }
                            } else {
                                blocks.add(new ContentBlock.TextBlock(slice.text()));
                            }
                        }
                    }
                } else if (item.blob() != null) {
                    String blob = item.blob();
                    long approxBytes = estimateBase64DecodedBytes(blob);
                    long remainingBytes = Math.max(0L, (long) maxBytes - utf8BytesEmitted);
                    if (allowInlineBinaryDocuments && !blob.isBlank() && approxBytes <= remainingBytes) {
                        String lowerMime = itemMime.toLowerCase(Locale.ROOT);
                        if (lowerMime.startsWith("image/")) {
                            blocks.add(ContentBlock.ImageBlock.fromBase64(itemMime, blob));
                            utf8BytesEmitted += approxBytes;
                        } else if (isSupportedDocumentMime(lowerMime)) {
                            blocks.add(ContentBlock.DocumentBlock.fromBase64(
                                    itemMime, extractFilename(itemUri), blob));
                            utf8BytesEmitted += approxBytes;
                        } else {
                            blocks.add(new ContentBlock.TextBlock(formatBinaryOmittedNotice(
                                    itemUri, itemMime, approxBytes, maxBytes)));
                        }
                    } else {
                        blocks.add(new ContentBlock.TextBlock(formatBinaryOmittedNotice(
                                itemUri, itemMime, approxBytes, maxBytes)));
                    }
                }
            }

            if (truncated) {
                String notice = "\n\n[Truncated: returned " + charsEmitted + " of " + totalTextChars
                        + " chars (limit: " + effectiveMaxChars + " chars / " + maxBytes
                        + " bytes). Request a narrower resource URI or raise McpResourceToolkit limits if needed.]";
                if (!blocks.isEmpty() && blocks.get(blocks.size() - 1) instanceof ContentBlock.TextBlock lastText) {
                    blocks.set(blocks.size() - 1, new ContentBlock.TextBlock(lastText.text() + notice));
                } else {
                    blocks.add(new ContentBlock.TextBlock(notice.stripLeading()));
                }
            }

            if (blocks.isEmpty()) {
                blocks.add(new ContentBlock.TextBlock("[Empty MCP resource: " + uri + "]"));
            }

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("mcpServer", targetServer);
            details.put("uri", uri);
            details.put("contentCount", contents.size());
            details.put("truncated", truncated);
            details.put("charsReturned", charsEmitted);
            details.put("bytesReturned", utf8BytesEmitted);
            return ToolResult.ok(blocks, details);
        }
    }

    private record ServerResourceEntry(String serverName, McpModels.ResourceInfo info) {}

    private record ServerTemplateEntry(String serverName, McpModels.ResourceTemplate template) {}

    private record TruncationResult(String text, int charsTaken, long utf8BytesTaken, boolean truncated) {}

    private int clampLimit(int limit) {
        if (limit < 1) {
            return 1;
        }
        return Math.min(limit, maxListLimit);
    }

    private static void appendResourceLine(StringBuilder out, String serverName, McpModels.ResourceInfo info) {
        if (!out.isEmpty()) {
            out.append('\n');
        }
        out.append('[').append(serverName).append("] ").append(info.uri() != null ? info.uri() : "");
        if (info.name() != null && !info.name().isBlank()) {
            out.append(" — ").append(info.name());
        }
        if (info.mimeType() != null && !info.mimeType().isBlank()) {
            out.append(" (").append(info.mimeType()).append(')');
        }
        if (info.description() != null && !info.description().isBlank()) {
            out.append(": ").append(info.description());
        }
    }

    private static void appendTemplateLine(StringBuilder out, String serverName, McpModels.ResourceTemplate template) {
        if (!out.isEmpty()) {
            out.append('\n');
        }
        out.append('[').append(serverName).append("] template: ")
                .append(template.uriTemplate() != null ? template.uriTemplate() : "");
        if (template.name() != null && !template.name().isBlank()) {
            out.append(" — ").append(template.name());
        }
        if (template.mimeType() != null && !template.mimeType().isBlank()) {
            out.append(" (").append(template.mimeType()).append(')');
        }
        if (template.description() != null && !template.description().isBlank()) {
            out.append(": ").append(template.description());
        }
    }

    private static TruncationResult truncateUtf16AndUtf8(String text, int maxChars, long maxBytes) {
        int len = text.length();
        int idx = 0;
        long bytes = 0L;
        while (idx < len) {
            int cp = text.codePointAt(idx);
            int charCount = Character.charCount(cp);
            int cpBytes = utf8ByteLength(cp);
            if (idx + charCount > maxChars || bytes + cpBytes > maxBytes) {
                return new TruncationResult(text.substring(0, idx), idx, bytes, true);
            }
            idx += charCount;
            bytes += cpBytes;
        }
        return new TruncationResult(text, len, bytes, false);
    }

    private static int utf8ByteLength(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }

    static long estimateBase64DecodedBytes(String base64) {
        if (base64 == null) {
            return 0L;
        }
        int end = base64.length();
        while (end > 0 && Character.isWhitespace(base64.charAt(end - 1))) {
            end--;
        }
        if (end == 0) {
            return 0L;
        }
        int padding = 0;
        if (base64.charAt(end - 1) == '=') {
            padding++;
            if (end >= 2 && base64.charAt(end - 2) == '=') {
                padding++;
            }
        }
        long estimate = ((long) end * 3L) / 4L - padding;
        return Math.max(0L, estimate);
    }

    static boolean isSupportedDocumentMime(String lowerMime) {
        if (lowerMime == null) {
            return false;
        }
        int semi = lowerMime.indexOf(';');
        String base = semi >= 0 ? lowerMime.substring(0, semi).trim() : lowerMime.trim();
        return "application/pdf".equals(base)
                || base.startsWith("text/")
                || "application/json".equals(base)
                || "application/xml".equals(base)
                || "application/csv".equals(base);
    }

    static String extractFilename(String uri) {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        int query = uri.indexOf('?');
        String clean = query >= 0 ? uri.substring(0, query) : uri;
        int slash = clean.lastIndexOf('/');
        String candidate = slash >= 0 ? clean.substring(slash + 1) : clean;
        return candidate.isBlank() ? null : candidate;
    }

    private static String formatBinaryOmittedNotice(String uri, String mimeType, long approxBytes, int maxBytes) {
        return "[Binary resource omitted to protect context window: uri=" + uri
                + ", mimeType=" + mimeType
                + ", approxBytes=" + approxBytes
                + ", maxBytes=" + maxBytes + "]";
    }

    private static String optionalTrimmedString(Map<String, Object> arguments, String key) {
        if (arguments == null) {
            return null;
        }
        Object raw = arguments.get(key);
        if (raw == null) {
            return null;
        }
        String s = String.valueOf(raw).trim();
        return s.isEmpty() ? null : s;
    }

    private static int optionalInt(Map<String, Object> arguments, String key, int defaultValue) {
        if (arguments == null) {
            return defaultValue;
        }
        Object raw = arguments.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static boolean optionalBoolean(Map<String, Object> arguments, String key, boolean defaultValue) {
        if (arguments == null) {
            return defaultValue;
        }
        Object raw = arguments.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s)) {
            return true;
        }
        if ("false".equals(s)) {
            return false;
        }
        return defaultValue;
    }

    public static final class Builder {
        private final Map<String, McpClient> clients = new LinkedHashMap<>();
        private int maxChars = DEFAULT_MAX_CHARS;
        private int maxBytes = DEFAULT_MAX_BYTES;
        private int defaultListLimit = DEFAULT_LIST_LIMIT;
        private int maxListLimit = DEFAULT_MAX_LIST_LIMIT;
        private boolean includeTemplates = true;
        private boolean allowInlineBinaryDocuments = false;
        private Predicate<String> serverFilter;

        public Builder client(McpClient client) {
            Objects.requireNonNull(client, "client");
            this.clients.put(client.serverName(), client);
            return this;
        }

        public Builder clients(Map<String, McpClient> clients) {
            if (clients != null) {
                for (Map.Entry<String, McpClient> entry : clients.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        this.clients.put(entry.getKey(), entry.getValue());
                    }
                }
            }
            return this;
        }

        public Builder maxChars(int maxChars) {
            if (maxChars <= 0) {
                throw new IllegalArgumentException("maxChars must be positive: " + maxChars);
            }
            this.maxChars = maxChars;
            return this;
        }

        public Builder maxBytes(int maxBytes) {
            if (maxBytes <= 0) {
                throw new IllegalArgumentException("maxBytes must be positive: " + maxBytes);
            }
            this.maxBytes = maxBytes;
            return this;
        }

        public Builder defaultListLimit(int defaultListLimit) {
            if (defaultListLimit <= 0) {
                throw new IllegalArgumentException("defaultListLimit must be positive: " + defaultListLimit);
            }
            this.defaultListLimit = defaultListLimit;
            return this;
        }

        public Builder maxListLimit(int maxListLimit) {
            if (maxListLimit <= 0) {
                throw new IllegalArgumentException("maxListLimit must be positive: " + maxListLimit);
            }
            this.maxListLimit = maxListLimit;
            return this;
        }

        public Builder includeTemplates(boolean includeTemplates) {
            this.includeTemplates = includeTemplates;
            return this;
        }

        public Builder allowInlineBinaryDocuments(boolean allow) {
            this.allowInlineBinaryDocuments = allow;
            return this;
        }

        public Builder serverFilter(Predicate<String> serverFilter) {
            this.serverFilter = serverFilter;
            return this;
        }

        public McpResourceToolkit build() {
            if (maxListLimit < defaultListLimit) {
                throw new IllegalArgumentException(
                        "maxListLimit (" + maxListLimit + ") must be >= defaultListLimit (" + defaultListLimit + ")");
            }
            return new McpResourceToolkit(this);
        }
    }
}
