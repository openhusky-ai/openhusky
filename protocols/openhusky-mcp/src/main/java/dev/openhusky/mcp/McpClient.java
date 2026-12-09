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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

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
    private final CopyOnWriteArrayList<Runnable> toolsChangedListeners = new CopyOnWriteArrayList<>();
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
        if (builder.onToolsChanged != null) {
            this.toolsChangedListeners.add(builder.onToolsChanged);
        }
        this.trustReadOnlyHint = builder.trustReadOnlyHint;
        this.transport.setNotificationHandler(this::handleGlobalNotification);
    }

    /**
     * Registers an additional listener notified whenever the server emits
     * {@code notifications/tools/list_changed}. Close the returned handle to unregister.
     */
    public AutoCloseable addOnToolsChangedListener(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        toolsChangedListeners.add(listener);
        return () -> toolsChangedListeners.remove(listener);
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
            performInitialize(McpRequestContext.forServer(serverName));
            transport.setSessionExpiredHandler((Consumer<McpRequestContext>) this::reinitialize);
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
        ping(McpRequestContext.forServer(serverName));
    }

    public void ping(McpRequestContext requestContext) {
        ensureInitialized();
        executeRequest("ping", null, defaultTimeout, AbortSignal.none(), null, effectiveContext(requestContext));
    }

    public List<McpModels.ToolDefinition> listTools() {
        return listTools(McpRequestContext.forServer(serverName));
    }

    public List<McpModels.ToolDefinition> listTools(McpRequestContext requestContext) {
        return paginate("tools/list", "tools", McpClient::parseToolDefinition, AbortSignal.none(), effectiveContext(requestContext));
    }

    public McpModels.CallToolResult callTool(String toolName, Map<String, Object> arguments) {
        return callTool(toolName, arguments, defaultTimeout, AbortSignal.none(), null, McpRequestContext.forServer(serverName));
    }

    public McpModels.CallToolResult callTool(String toolName,
                                             Map<String, Object> arguments,
                                             Duration timeout,
                                             AbortSignal signal,
                                             Consumer<McpModels.ProgressNotification> onProgress) {
        return callTool(toolName, arguments, timeout, signal, onProgress, McpRequestContext.forServer(serverName));
    }

    public McpModels.CallToolResult callTool(String toolName,
                                             Map<String, Object> arguments,
                                             Duration timeout,
                                             AbortSignal signal,
                                             Consumer<McpModels.ProgressNotification> onProgress,
                                             McpRequestContext requestContext) {
        Objects.requireNonNull(toolName, "toolName");
        ensureInitialized();

        McpRequestContext effectiveCtx = effectiveContext(requestContext);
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
                HuskyExecutors.startThread(() -> sendCancelledBestEffort(requestId, effectiveSignal.reason(), effectiveCtx)));
        try {
            McpTransport.Response response = transport.sendRequest(
                    requestId, "tools/call", params, effectiveTimeout, effectiveSignal, notifConsumer, effectiveCtx);
            JsonNode result = unwrapResponse("tools/call", response);
            return parseCallToolResult(result);
        } finally {
            closeQuietly(abortReg);
        }
    }

    public List<McpModels.ResourceInfo> listResources() {
        return listResources(AbortSignal.none(), McpRequestContext.forServer(serverName));
    }

    public List<McpModels.ResourceInfo> listResources(McpRequestContext requestContext) {
        return listResources(AbortSignal.none(), requestContext);
    }

    public List<McpModels.ResourceInfo> listResources(AbortSignal signal, McpRequestContext requestContext) {
        return paginate("resources/list", "resources", McpClient::parseResourceInfo, signal, effectiveContext(requestContext));
    }

    /** Fetches a single page from {@code resources/list} using an optional opaque cursor. */
    public McpModels.ResourceListPage listResourcesPage(String cursor,
                                                        AbortSignal signal,
                                                        McpRequestContext requestContext) {
        ensureInitialized();
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();
        McpRequestContext effectiveCtx = effectiveContext(requestContext);
        ObjectNode params = (cursor == null || cursor.isBlank())
                ? null
                : McpProtocol.objectNode().put("cursor", cursor);
        JsonNode result = executeRequest("resources/list", params, defaultTimeout, effectiveSignal, null, effectiveCtx);
        List<McpModels.ResourceInfo> resources = new ArrayList<>();
        JsonNode arr = result.path("resources");
        if (arr.isArray()) {
            for (JsonNode item : arr) {
                resources.add(parseResourceInfo(item));
            }
        }
        String nextCursor = nonBlankText(result.get("nextCursor"));
        return new McpModels.ResourceListPage(resources, nextCursor);
    }

    public List<McpModels.ResourceTemplate> listResourceTemplates() {
        return listResourceTemplates(AbortSignal.none(), McpRequestContext.forServer(serverName));
    }

    public List<McpModels.ResourceTemplate> listResourceTemplates(McpRequestContext requestContext) {
        return listResourceTemplates(AbortSignal.none(), requestContext);
    }

    public List<McpModels.ResourceTemplate> listResourceTemplates(AbortSignal signal, McpRequestContext requestContext) {
        return paginate("resources/templates/list", "resourceTemplates",
                McpClient::parseResourceTemplate, signal, effectiveContext(requestContext));
    }

    public List<McpModels.ResourceContent> readResource(String uri) {
        return readResource(uri, AbortSignal.none(), McpRequestContext.forServer(serverName));
    }

    public List<McpModels.ResourceContent> readResource(String uri, McpRequestContext requestContext) {
        return readResource(uri, AbortSignal.none(), requestContext);
    }

    public List<McpModels.ResourceContent> readResource(String uri,
                                                        AbortSignal signal,
                                                        McpRequestContext requestContext) {
        Objects.requireNonNull(uri, "uri");
        ensureInitialized();
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();
        McpRequestContext effectiveCtx = effectiveContext(requestContext);
        ObjectNode params = McpProtocol.objectNode().put("uri", uri);
        JsonNode result = executeRequest("resources/read", params, defaultTimeout, effectiveSignal, null, effectiveCtx);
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
        return listPrompts(AbortSignal.none(), McpRequestContext.forServer(serverName));
    }

    public List<McpModels.PromptInfo> listPrompts(McpRequestContext requestContext) {
        return listPrompts(AbortSignal.none(), requestContext);
    }

    public List<McpModels.PromptInfo> listPrompts(AbortSignal signal, McpRequestContext requestContext) {
        return paginate("prompts/list", "prompts", McpClient::parsePromptInfo, signal, effectiveContext(requestContext));
    }

    public McpModels.PromptResult getPrompt(String name, Map<String, String> arguments) {
        return getPrompt(name, arguments, AbortSignal.none(), McpRequestContext.forServer(serverName));
    }

    public McpModels.PromptResult getPrompt(String name,
                                            Map<String, String> arguments,
                                            McpRequestContext requestContext) {
        return getPrompt(name, arguments, AbortSignal.none(), requestContext);
    }

    public McpModels.PromptResult getPrompt(String name,
                                            Map<String, String> arguments,
                                            AbortSignal signal,
                                            McpRequestContext requestContext) {
        Objects.requireNonNull(name, "name");
        ensureInitialized();
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();
        McpRequestContext effectiveCtx = effectiveContext(requestContext);
        ObjectNode params = McpProtocol.objectNode().put("name", name);
        if (arguments != null && !arguments.isEmpty()) {
            params.set("arguments", McpProtocol.mapper().valueToTree(arguments));
        }
        JsonNode result = executeRequest("prompts/get", params, defaultTimeout, effectiveSignal, null, effectiveCtx);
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

    private void reinitialize(McpRequestContext requestContext) {
        // Transport already serializes re-initialization per session scope (global reinitLock in
        // SHARED_STATEFUL, or 64-way striped scopeInitLocks in TENANT_SCOPED_STATEFUL), so we MUST
        // NOT take a global McpClient lock here — otherwise independent tenants would stall each other.
        performInitialize(effectiveContext(requestContext));
        initialized = true;
    }

    private void performInitialize(McpRequestContext requestContext) {
        ObjectNode params = McpProtocol.objectNode();
        params.put("protocolVersion", McpProtocol.LATEST_PROTOCOL_VERSION);
        params.putObject("capabilities");
        ObjectNode clientInfo = params.putObject("clientInfo");
        clientInfo.put("name", clientName);
        clientInfo.put("version", clientVersion);

        JsonNode result = executeRequest("initialize", params, defaultTimeout, AbortSignal.none(), null, requestContext);
        String negotiatedVersion = result.path("protocolVersion").asText(McpProtocol.LATEST_PROTOCOL_VERSION);
        JsonNode infoNode = result.path("serverInfo");
        String remoteName = infoNode.path("name").asText(serverName);
        String remoteVersion = infoNode.path("version").asText("");
        String instructions = textOrNull(result.get("instructions"));
        McpModels.ServerCapabilities caps = parseCapabilities(result.path("capabilities"));

        this.serverInfo = new McpModels.ServerInfo(remoteName, remoteVersion, negotiatedVersion, instructions, caps);
        transport.setProtocolVersion(negotiatedVersion);
        transport.sendNotification("notifications/initialized", null, requestContext);
    }

    private <T> List<T> paginate(String method,
                                 String arrayField,
                                 Function<JsonNode, T> itemMapper,
                                 AbortSignal signal,
                                 McpRequestContext requestContext) {
        ensureInitialized();
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        McpRequestContext effectiveCtx = effectiveContext(requestContext);
        List<T> all = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_PAGINATION_PAGES; page++) {
            effectiveSignal.throwIfAborted();
            ObjectNode params = cursor == null ? null : McpProtocol.objectNode().put("cursor", cursor);
            JsonNode result = executeRequest(method, params, defaultTimeout, effectiveSignal, null, effectiveCtx);
            JsonNode arr = result.path(arrayField);
            if (arr.isArray()) {
                for (JsonNode item : arr) {
                    all.add(itemMapper.apply(item));
                }
            }
            cursor = nonBlankText(result.get("nextCursor"));
            if (cursor == null) {
                return List.copyOf(all);
            }
        }
        throw new McpException("MCP " + method + " pagination exceeded max pages (" + MAX_PAGINATION_PAGES + ")");
    }

    private JsonNode executeRequest(String method,
                                    JsonNode params,
                                    Duration timeout,
                                    AbortSignal signal,
                                    Consumer<JsonNode> onNotification,
                                    McpRequestContext requestContext) {
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        McpRequestContext effectiveCtx = effectiveContext(requestContext);
        long requestId = nextRequestId.getAndIncrement();
        AutoCloseable abortReg = effectiveSignal == AbortSignal.none()
                ? null
                : effectiveSignal.onAbort(() ->
                        HuskyExecutors.startThread(() -> sendCancelledBestEffort(requestId, effectiveSignal.reason(), effectiveCtx)));
        try {
            McpTransport.Response response = transport.sendRequest(
                    requestId, method, params, timeout, effectiveSignal, onNotification, effectiveCtx);
            return unwrapResponse(method, response);
        } finally {
            closeQuietly(abortReg);
        }
    }

    private McpRequestContext effectiveContext(McpRequestContext requestContext) {
        if (requestContext == null) {
            return McpRequestContext.forServer(serverName);
        }
        if (requestContext.serverName().isEmpty() && !serverName.isEmpty()) {
            return new McpRequestContext(serverName, requestContext.principal(), requestContext.toolAttributes());
        }
        return requestContext;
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

    private void sendCancelledBestEffort(long requestId, String reason, McpRequestContext requestContext) {
        try {
            ObjectNode params = McpProtocol.objectNode();
            params.put("requestId", requestId);
            if (reason != null && !reason.isBlank()) {
                params.put("reason", reason);
            }
            transport.sendNotification("notifications/cancelled", params, requestContext);
        } catch (Exception e) {
            log.debug("Best-effort notifications/cancelled failed for requestId={}: {}", requestId, e.getMessage());
        }
    }

    private void handleGlobalNotification(JsonNode notification) {
        String method = notification.path("method").asText("");
        if ("notifications/tools/list_changed".equals(method)) {
            for (Runnable listener : toolsChangedListeners) {
                try {
                    listener.run();
                } catch (Exception e) {
                    log.warn("onToolsChanged listener threw exception for server '{}': {}", serverName, e.getMessage());
                }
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

    private static McpModels.ResourceInfo parseResourceInfo(JsonNode item) {
        return new McpModels.ResourceInfo(
                textOrNull(item.get("uri")),
                textOrNull(item.get("name")),
                textOrNull(item.get("description")),
                textOrNull(item.get("mimeType"))
        );
    }

    private static McpModels.ResourceTemplate parseResourceTemplate(JsonNode item) {
        return new McpModels.ResourceTemplate(
                textOrNull(item.get("uriTemplate")),
                textOrNull(item.get("name")),
                textOrNull(item.get("description")),
                textOrNull(item.get("mimeType"))
        );
    }

    private static McpModels.PromptInfo parsePromptInfo(JsonNode item) {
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
        return new McpModels.PromptInfo(
                textOrNull(item.get("name")),
                textOrNull(item.get("description")),
                args
        );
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
