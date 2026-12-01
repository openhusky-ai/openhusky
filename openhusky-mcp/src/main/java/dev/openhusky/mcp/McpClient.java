package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.tool.AgentTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * High-level MCP 2025-11-25 client managing lifecycle initialization, pagination,
 * progress &amp; cancellation notifications, and {@link AgentTool} conversion.
 */
public final class McpClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(McpClient.class);
    private static final int MAX_PAGINATION_PAGES = 100;

    private final String serverName;
    private final McpTransport transport;
    private final String clientName;
    private final String clientVersion;
    private final Duration defaultTimeout;
    private final Runnable onToolsChanged;
    private final boolean trustReadOnlyHint;

    private final AtomicLong nextRequestId = new AtomicLong(1);
    private final ReentrantLock initLock = new ReentrantLock();

    private volatile boolean initialized;
    private volatile McpModels.ServerInfo serverInfo;

    private McpClient(Builder builder) {
        this.serverName = Objects.requireNonNull(builder.serverName, "serverName");
        this.transport = Objects.requireNonNull(builder.transport, "transport");
        this.clientName = builder.clientName;
        this.clientVersion = builder.clientVersion;
        this.defaultTimeout = builder.defaultTimeout;
        this.onToolsChanged = builder.onToolsChanged;
        this.trustReadOnlyHint = builder.trustReadOnlyHint;
        this.transport.setNotificationHandler(this::handleGlobalNotification);
    }

    public static McpClient stdio(String serverName, List<String> command) {
        return builder(serverName, StdioMcpTransport.builder(command).build()).build();
    }

    public static McpClient streamableHttp(String serverName, String endpointUrl) {
        return builder(serverName, StreamableHttpMcpTransport.builder(endpointUrl).build()).build();
    }

    public static McpClient streamableHttp(String serverName, String endpointUrl, Map<String, String> headers) {
        return builder(serverName, StreamableHttpMcpTransport.builder(endpointUrl).headers(headers).build()).build();
    }

    public static Builder builder(String serverName, McpTransport transport) {
        return new Builder(serverName, transport);
    }

    public McpModels.ServerInfo initialize() {
        if (initialized) {
            return serverInfo;
        }
        initLock.lock();
        try {
            if (initialized) {
                return serverInfo;
            }
            transport.start();
            performInitialize();
            transport.setSessionExpiredHandler(this::reinitialize);
            initialized = true;
            return serverInfo;
        } finally {
            initLock.unlock();
        }
    }

    public String serverName() {
        return serverName;
    }

    public McpModels.ServerInfo serverInfo() {
        return serverInfo;
    }

    public void ping() {
        ensureInitialized();
        executeRequest("ping", null, defaultTimeout, AbortSignal.none(), null);
    }

    public List<McpModels.ToolDefinition> listTools() {
        ensureInitialized();
        List<McpModels.ToolDefinition> all = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_PAGINATION_PAGES; page++) {
            ObjectNode params = cursor == null ? null : McpProtocol.objectNode().put("cursor", cursor);
            JsonNode result = executeRequest("tools/list", params, defaultTimeout, AbortSignal.none(), null);
            JsonNode toolsNode = result.path("tools");
            if (toolsNode.isArray()) {
                for (JsonNode item : toolsNode) {
                    all.add(parseToolDefinition(item));
                }
            }
            cursor = nonBlankText(result.get("nextCursor"));
            if (cursor == null) {
                return List.copyOf(all);
            }
        }
        throw new McpException("MCP tools/list pagination exceeded max pages (" + MAX_PAGINATION_PAGES + ")");
    }

    public McpModels.CallToolResult callTool(String toolName, Map<String, Object> arguments) {
        return callTool(toolName, arguments, defaultTimeout, AbortSignal.none(), null);
    }

    public McpModels.CallToolResult callTool(String toolName,
                                             Map<String, Object> arguments,
                                             Duration timeout,
                                             AbortSignal signal,
                                             Consumer<McpModels.ProgressNotification> onProgress) {
        Objects.requireNonNull(toolName, "toolName");
        ensureInitialized();

        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();

        long requestId = nextRequestId.getAndIncrement();
        ObjectNode params = McpProtocol.objectNode();
        params.put("name", toolName);
        params.set("arguments", arguments == null
                ? McpProtocol.objectNode()
                : McpProtocol.mapper().valueToTree(arguments));

        if (onProgress != null) {
            ObjectNode meta = params.putObject("_meta");
            meta.put("progressToken", "req-" + requestId);
        }

        Duration effectiveTimeout = timeout != null ? timeout : defaultTimeout;
        Consumer<JsonNode> notifConsumer = onProgress == null ? null : notif -> {
            if ("notifications/progress".equals(notif.path("method").asText())) {
                onProgress.accept(parseProgressNotification(notif.path("params")));
            }
        };

        AutoCloseable abortReg = effectiveSignal.onAbort(() ->
                HuskyExecutors.startThread(() -> sendCancelledBestEffort(requestId, effectiveSignal.reason())));
        try {
            McpTransport.Response response = transport.sendRequest(
                    requestId, "tools/call", params, effectiveTimeout, effectiveSignal, notifConsumer);
            JsonNode result = unwrapResponse("tools/call", response);
            return parseCallToolResult(result);
        } finally {
            closeQuietly(abortReg);
        }
    }

    public List<McpModels.ResourceInfo> listResources() {
        ensureInitialized();
        List<McpModels.ResourceInfo> all = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_PAGINATION_PAGES; page++) {
            ObjectNode params = cursor == null ? null : McpProtocol.objectNode().put("cursor", cursor);
            JsonNode result = executeRequest("resources/list", params, defaultTimeout, AbortSignal.none(), null);
            JsonNode arr = result.path("resources");
            if (arr.isArray()) {
                for (JsonNode item : arr) {
                    all.add(new McpModels.ResourceInfo(
                            textOrNull(item.get("uri")),
                            textOrNull(item.get("name")),
                            textOrNull(item.get("description")),
                            textOrNull(item.get("mimeType"))
                    ));
                }
            }
            cursor = nonBlankText(result.get("nextCursor"));
            if (cursor == null) {
                return List.copyOf(all);
            }
        }
        throw new McpException("MCP resources/list pagination exceeded max pages (" + MAX_PAGINATION_PAGES + ")");
    }

    public List<McpModels.ResourceTemplate> listResourceTemplates() {
        ensureInitialized();
        List<McpModels.ResourceTemplate> all = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_PAGINATION_PAGES; page++) {
            ObjectNode params = cursor == null ? null : McpProtocol.objectNode().put("cursor", cursor);
            JsonNode result = executeRequest("resources/templates/list", params, defaultTimeout, AbortSignal.none(), null);
            JsonNode arr = result.path("resourceTemplates");
            if (arr.isArray()) {
                for (JsonNode item : arr) {
                    all.add(new McpModels.ResourceTemplate(
                            textOrNull(item.get("uriTemplate")),
                            textOrNull(item.get("name")),
                            textOrNull(item.get("description")),
                            textOrNull(item.get("mimeType"))
                    ));
                }
            }
            cursor = nonBlankText(result.get("nextCursor"));
            if (cursor == null) {
                return List.copyOf(all);
            }
        }
        throw new McpException("MCP resources/templates/list pagination exceeded max pages (" + MAX_PAGINATION_PAGES + ")");
    }

    public List<McpModels.ResourceContent> readResource(String uri) {
        Objects.requireNonNull(uri, "uri");
        ensureInitialized();
        ObjectNode params = McpProtocol.objectNode().put("uri", uri);
        JsonNode result = executeRequest("resources/read", params, defaultTimeout, AbortSignal.none(), null);
        JsonNode contents = result.path("contents");
        List<McpModels.ResourceContent> items = new ArrayList<>();
        if (contents.isArray()) {
            for (JsonNode item : contents) {
                items.add(new McpModels.ResourceContent(
                        textOrNull(item.get("uri")),
                        textOrNull(item.get("mimeType")),
                        textOrNull(item.get("text")),
                        textOrNull(item.get("blob"))
                ));
            }
        }
        return List.copyOf(items);
    }

    public List<McpModels.PromptInfo> listPrompts() {
        ensureInitialized();
        List<McpModels.PromptInfo> all = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_PAGINATION_PAGES; page++) {
            ObjectNode params = cursor == null ? null : McpProtocol.objectNode().put("cursor", cursor);
            JsonNode result = executeRequest("prompts/list", params, defaultTimeout, AbortSignal.none(), null);
            JsonNode arr = result.path("prompts");
            if (arr.isArray()) {
                for (JsonNode item : arr) {
                    List<McpModels.PromptArgument> args = new ArrayList<>();
                    JsonNode argsNode = item.path("arguments");
                    if (argsNode.isArray()) {
                        for (JsonNode arg : argsNode) {
                            args.add(new McpModels.PromptArgument(
                                    textOrNull(arg.get("name")),
                                    textOrNull(arg.get("description")),
                                    arg.path("required").asBoolean(false)
                            ));
                        }
                    }
                    all.add(new McpModels.PromptInfo(
                            textOrNull(item.get("name")),
                            textOrNull(item.get("description")),
                            args
                    ));
                }
            }
            cursor = nonBlankText(result.get("nextCursor"));
            if (cursor == null) {
                return List.copyOf(all);
            }
        }
        throw new McpException("MCP prompts/list pagination exceeded max pages (" + MAX_PAGINATION_PAGES + ")");
    }

    public McpModels.PromptResult getPrompt(String name, Map<String, String> arguments) {
        Objects.requireNonNull(name, "name");
        ensureInitialized();
        ObjectNode params = McpProtocol.objectNode().put("name", name);
        if (arguments != null && !arguments.isEmpty()) {
            params.set("arguments", McpProtocol.mapper().valueToTree(arguments));
        }
        JsonNode result = executeRequest("prompts/get", params, defaultTimeout, AbortSignal.none(), null);
        String description = textOrNull(result.get("description"));
        List<McpModels.PromptMessage> messages = new ArrayList<>();
        JsonNode msgArr = result.path("messages");
        if (msgArr.isArray()) {
            for (JsonNode msg : msgArr) {
                String role = textOrNull(msg.get("role"));
                McpModels.ContentItem content = parseContentItem(msg.get("content"));
                messages.add(new McpModels.PromptMessage(role, content));
            }
        }
        return new McpModels.PromptResult(description, messages);
    }

    public List<AgentTool> toAgentTools() {
        return toAgentTools(McpToolNaming.MCP_PREFIXED);
    }

    public List<AgentTool> toAgentTools(McpToolNaming naming) {
        McpToolNaming strategy = naming == null ? McpToolNaming.MCP_PREFIXED : naming;
        List<McpModels.ToolDefinition> defs = listTools();
        List<AgentTool> tools = new ArrayList<>(defs.size());
        for (McpModels.ToolDefinition def : defs) {
            String exposedName = strategy.format(serverName, def.name());
            tools.add(new McpToolAdapter(this, def, exposedName, null, trustReadOnlyHint));
        }
        return List.copyOf(tools);
    }

    @Override
    public void close() {
        transport.close();
    }

    private void ensureInitialized() {
        if (!initialized) {
            initialize();
        }
    }

    private void reinitialize() {
        initLock.lock();
        try {
            performInitialize();
            initialized = true;
        } finally {
            initLock.unlock();
        }
    }

    private void performInitialize() {
        ObjectNode params = McpProtocol.objectNode();
        params.put("protocolVersion", McpProtocol.LATEST_PROTOCOL_VERSION);
        params.putObject("capabilities");
        ObjectNode clientInfo = params.putObject("clientInfo");
        clientInfo.put("name", clientName);
        clientInfo.put("version", clientVersion);

        JsonNode result = executeRequest("initialize", params, defaultTimeout, AbortSignal.none(), null);
        String negotiatedVersion = result.path("protocolVersion").asText(McpProtocol.LATEST_PROTOCOL_VERSION);
        JsonNode infoNode = result.path("serverInfo");
        String remoteName = infoNode.path("name").asText(serverName);
        String remoteVersion = infoNode.path("version").asText("");
        String instructions = textOrNull(result.get("instructions"));
        McpModels.ServerCapabilities caps = parseCapabilities(result.path("capabilities"));

        this.serverInfo = new McpModels.ServerInfo(remoteName, remoteVersion, negotiatedVersion, instructions, caps);
        transport.setProtocolVersion(negotiatedVersion);
        transport.sendNotification("notifications/initialized", null);
    }

    private JsonNode executeRequest(String method,
                                    JsonNode params,
                                    Duration timeout,
                                    AbortSignal signal,
                                    Consumer<JsonNode> onNotification) {
        long requestId = nextRequestId.getAndIncrement();
        McpTransport.Response response = transport.sendRequest(requestId, method, params, timeout, signal, onNotification);
        return unwrapResponse(method, response);
    }

    private static JsonNode unwrapResponse(String method, McpTransport.Response response) {
        if (response == null) {
            throw new McpException("Null MCP response for method '" + method + "'");
        }
        if (response.isError()) {
            JsonNode err = response.error();
            Integer code = err.has("code") && err.get("code").canConvertToInt() ? err.get("code").asInt() : null;
            String msg = err.path("message").asText("MCP JSON-RPC error");
            throw new McpException("MCP '" + method + "' failed: " + msg, code, null, null);
        }
        return response.result() == null ? McpProtocol.objectNode() : response.result();
    }

    private void sendCancelledBestEffort(long requestId, String reason) {
        try {
            ObjectNode params = McpProtocol.objectNode();
            params.put("requestId", requestId);
            if (reason != null && !reason.isBlank()) {
                params.put("reason", reason);
            }
            transport.sendNotification("notifications/cancelled", params);
        } catch (Exception e) {
            log.debug("Best-effort notifications/cancelled failed for requestId={}: {}", requestId, e.getMessage());
        }
    }

    private void handleGlobalNotification(JsonNode notification) {
        String method = notification.path("method").asText("");
        if ("notifications/tools/list_changed".equals(method) && onToolsChanged != null) {
            try {
                onToolsChanged.run();
            } catch (Exception e) {
                log.warn("onToolsChanged listener threw exception for server '{}': {}", serverName, e.getMessage());
            }
        }
    }

    private static McpModels.ServerCapabilities parseCapabilities(JsonNode caps) {
        if (caps == null || caps.isMissingNode() || caps.isNull()) {
            return McpModels.ServerCapabilities.EMPTY;
        }
        JsonNode tools = caps.get("tools");
        JsonNode resources = caps.get("resources");
        JsonNode prompts = caps.get("prompts");
        return new McpModels.ServerCapabilities(
                tools != null && !tools.isNull(),
                tools != null && tools.path("listChanged").asBoolean(false),
                resources != null && !resources.isNull(),
                resources != null && resources.path("listChanged").asBoolean(false),
                prompts != null && !prompts.isNull(),
                prompts != null && prompts.path("listChanged").asBoolean(false)
        );
    }

    private static McpModels.ToolDefinition parseToolDefinition(JsonNode item) {
        String name = item.path("name").asText();
        String description = item.path("description").asText("");
        JsonNode inputSchema = item.get("inputSchema");
        McpModels.ToolAnnotations annotations = parseAnnotations(item.get("annotations"));
        return new McpModels.ToolDefinition(name, description, inputSchema, annotations);
    }

    private static McpModels.ToolAnnotations parseAnnotations(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        return new McpModels.ToolAnnotations(
                textOrNull(node.get("title")),
                boolOrNull(node.get("readOnlyHint")),
                boolOrNull(node.get("destructiveHint")),
                boolOrNull(node.get("idempotentHint")),
                boolOrNull(node.get("openWorldHint"))
        );
    }

    private static McpModels.CallToolResult parseCallToolResult(JsonNode result) {
        List<McpModels.ContentItem> content = new ArrayList<>();
        JsonNode contentArr = result.path("content");
        if (contentArr.isArray()) {
            for (JsonNode item : contentArr) {
                McpModels.ContentItem parsed = parseContentItem(item);
                if (parsed != null) {
                    content.add(parsed);
                }
            }
        }
        JsonNode structured = result.get("structuredContent");
        if (structured != null && (structured.isNull() || structured.isMissingNode())) {
            structured = null;
        }
        boolean isError = result.path("isError").asBoolean(false);
        return new McpModels.CallToolResult(content, structured, isError);
    }

    private static McpModels.ContentItem parseContentItem(JsonNode item) {
        if (item == null || item.isNull() || item.isMissingNode()) {
            return null;
        }
        String type = item.path("type").asText("text");
        return switch (type) {
            case "text" -> new McpModels.TextItem(item.path("text").asText(""));
            case "image" -> new McpModels.ImageItem(
                    item.path("data").asText(""),
                    item.path("mimeType").asText("image/png")
            );
            case "audio" -> new McpModels.AudioItem(
                    item.path("data").asText(""),
                    item.path("mimeType").asText("audio/wav")
            );
            case "resource" -> {
                JsonNode res = item.path("resource");
                yield new McpModels.EmbeddedResourceItem(
                        textOrNull(res.get("uri")),
                        textOrNull(res.get("mimeType")),
                        textOrNull(res.get("text")),
                        textOrNull(res.get("blob"))
                );
            }
            case "resource_link" -> new McpModels.ResourceLinkItem(
                    textOrNull(item.get("uri")),
                    textOrNull(item.get("name")),
                    textOrNull(item.get("description")),
                    textOrNull(item.get("mimeType"))
            );
            default -> new McpModels.TextItem(item.toString());
        };
    }

    private static McpModels.ProgressNotification parseProgressNotification(JsonNode params) {
        String token = nonBlankText(params.get("progressToken"));
        double progress = params.path("progress").asDouble(0.0);
        Double total = params.hasNonNull("total") ? params.get("total").asDouble() : null;
        String message = textOrNull(params.get("message"));
        return new McpModels.ProgressNotification(token, progress, total, message);
    }

    private static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() ? node.asText() : null;
    }

    private static String nonBlankText(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        String text = node.asText();
        return text == null || text.isBlank() ? null : text;
    }

    private static Boolean boolOrNull(JsonNode node) {
        return node != null && node.isBoolean() ? node.asBoolean() : null;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
    }

    public static final class Builder {
        private final String serverName;
        private final McpTransport transport;
        private String clientName = "openhusky-runtime";
        private String clientVersion = "0.1.0";
        private Duration defaultTimeout = Duration.ofSeconds(60);
        private Runnable onToolsChanged;
        private boolean trustReadOnlyHint = false;

        private Builder(String serverName, McpTransport transport) {
            this.serverName = Objects.requireNonNull(serverName, "serverName");
            this.transport = Objects.requireNonNull(transport, "transport");
        }

        public Builder clientInfo(String name, String version) {
            this.clientName = Objects.requireNonNull(name, "name");
            this.clientVersion = Objects.requireNonNull(version, "version");
            return this;
        }

        public Builder defaultTimeout(Duration defaultTimeout) {
            this.defaultTimeout = defaultTimeout == null ? Duration.ofSeconds(60) : defaultTimeout;
            return this;
        }

        public Builder onToolsChanged(Runnable onToolsChanged) {
            this.onToolsChanged = onToolsChanged;
            return this;
        }

        public Builder trustReadOnlyHint(boolean trustReadOnlyHint) {
            this.trustReadOnlyHint = trustReadOnlyHint;
            return this;
        }

        public McpClient build() {
            return new McpClient(this);
        }
    }
}
