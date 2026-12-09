package dev.openhusky.mcp.server;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.AnnotatedToolScanner;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.mcp.McpModels;
import dev.openhusky.mcp.McpProtocol;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.SessionHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Transport-agnostic, Stateless-first pure-JDK MCP 2025-11-25 server dispatcher exposing
 * {@link AgentTool}s, {@code @Tool} beans, dynamic {@link ToolProvider}s, {@link AgentRuntime}s,
 * read-only resources/templates, and prompts with Fail-Closed {@link PermissionPolicy},
 * {@link ToolInterceptor} chains, cooperative {@link AbortSignal} cancellation, and
 * {@code notifications/progress}.
 */
public final class McpServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(McpServer.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final ScheduledThreadPoolExecutor TIMEOUT_SCHEDULER = createTimeoutScheduler();

    private static ScheduledThreadPoolExecutor createTimeoutScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "openhusky-mcp-server-timeout");
            t.setDaemon(true);
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    record DispatchContext(
            String sessionId,
            String cancellationScope,
            Principal principal,
            AbortSignal transportAbortSignal,
            Consumer<ObjectNode> notificationSink,
            Map<String, Object> attributes
    ) {
        DispatchContext {
            sessionId = sessionId == null ? "" : sessionId;
            cancellationScope = cancellationScope == null ? "" : cancellationScope;
            principal = principal == null ? Principal.anonymous() : principal;
            transportAbortSignal = transportAbortSignal == null ? AbortSignal.none() : transportAbortSignal;
            attributes = attributes == null ? Map.of() : attributes;
        }
    }

    record DispatchResult(
            ObjectNode response,
            String createdSessionId,
            String negotiatedProtocolVersion
    ) {
        static final DispatchResult EMPTY = new DispatchResult(null, null, null);
    }

    private final String serverName;
    private final String serverVersion;
    private final String instructions;
    private final Map<String, AgentTool> staticTools;
    private final List<ToolProvider> toolProviders;
    private final Map<String, McpServerResource> resources;
    private final List<McpServerResourceTemplate> resourceTemplates;
    private final Map<String, McpServerPrompt> prompts;
    private final PermissionPolicy permissionPolicy;
    private final Function<Principal, PermissionPolicy> permissionPolicyResolver;
    private final boolean hideDeniedToolsFromList;
    private final List<ToolInterceptor> toolInterceptors;
    private final Duration toolTimeout;
    private final boolean stateless;
    private final int maxPageSize;
    private final McpServerSessionRegistry sessionRegistry;

    private final AbortSignal.Controller serverAbortController = AbortSignal.create();
    private final ConcurrentHashMap<String, AbortSignal.Controller> inFlightRequests = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private McpServer(Builder builder) {
        this.serverName = builder.serverName;
        this.serverVersion = builder.serverVersion;
        this.instructions = builder.instructions;
        this.staticTools = builder.staticTools.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.staticTools));
        this.toolProviders = List.copyOf(builder.toolProviders);
        this.resources = builder.resources.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.resources));
        this.resourceTemplates = List.copyOf(builder.resourceTemplates);
        this.prompts = builder.prompts.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.prompts));
        this.permissionPolicy = builder.permissionPolicy != null
                ? builder.permissionPolicy
                : PermissionPolicy.failClosed().build();
        this.permissionPolicyResolver = builder.permissionPolicyResolver;
        this.hideDeniedToolsFromList = builder.hideDeniedToolsFromList;
        this.toolInterceptors = List.copyOf(builder.toolInterceptors);
        this.toolTimeout = builder.toolTimeout;
        this.stateless = builder.stateless;
        this.maxPageSize = Math.max(0, builder.maxPageSize);
        this.sessionRegistry = builder.stateless
                ? null
                : new McpServerSessionRegistry(builder.maxSessions, builder.sessionIdleTtl);
    }

    public static Builder builder() {
        return new Builder();
    }

    public boolean isStateless() {
        return stateless;
    }

    public String serverName() {
        return serverName;
    }

    public String serverVersion() {
        return serverVersion;
    }

    public String instructions() {
        return instructions;
    }

    McpServerSessionRegistry sessionRegistry() {
        return sessionRegistry;
    }

    AbortSignal serverAbortSignal() {
        return serverAbortController.signal();
    }

    boolean hasTools() {
        return !staticTools.isEmpty() || !toolProviders.isEmpty();
    }

    boolean hasResources() {
        return !resources.isEmpty() || !resourceTemplates.isEmpty();
    }

    boolean hasPrompts() {
        return !prompts.isEmpty();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        serverAbortController.abort("McpServer closed");
        for (AbortSignal.Controller controller : inFlightRequests.values()) {
            controller.abort("McpServer closed");
        }
        inFlightRequests.clear();
    }

    void cancelRequest(String cancellationScope, JsonNode requestIdNode, String reason) {
        if (requestIdNode == null || requestIdNode.isNull() || requestIdNode.isMissingNode()) {
            return;
        }
        String key = cancellationKey(cancellationScope, requestIdNode);
        AbortSignal.Controller controller = inFlightRequests.get(key);
        if (controller != null) {
            controller.abort(reason != null && !reason.isBlank() ? reason : "Cancelled by client");
        }
    }

    void cancelScopeRequests(String cancellationScope) {
        if (cancellationScope == null || cancellationScope.isEmpty()) {
            return;
        }
        String prefix = cancellationScope + "\0";
        for (Map.Entry<String, AbortSignal.Controller> entry : inFlightRequests.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                entry.getValue().abort("MCP session terminated");
            }
        }
    }

    DispatchResult dispatch(JsonNode messageNode, DispatchContext context) {
        if (messageNode == null || !messageNode.isObject()) {
            return new DispatchResult(
                    McpProtocol.responseError(NullNode.getInstance(), McpProtocol.JSONRPC_INVALID_REQUEST,
                            "JSON-RPC message must be a JSON object"),
                    null, null);
        }

        JsonNode idNode = messageNode.get("id");
        boolean hasId = idNode != null && !idNode.isNull() && !idNode.isMissingNode();
        if (hasId && !idNode.isNumber() && !idNode.isTextual()) {
            return new DispatchResult(
                    McpProtocol.responseError(NullNode.getInstance(), McpProtocol.JSONRPC_INVALID_REQUEST,
                            "JSON-RPC id must be a string or number"),
                    null, null);
        }

        String jsonrpc = textOrNull(messageNode.get("jsonrpc"));
        if (jsonrpc != null && !McpProtocol.JSONRPC_VERSION.equals(jsonrpc)) {
            JsonNode errId = hasId ? idNode : NullNode.getInstance();
            return new DispatchResult(
                    McpProtocol.responseError(errId, McpProtocol.JSONRPC_INVALID_REQUEST,
                            "Unsupported jsonrpc version: " + jsonrpc),
                    null, null);
        }

        JsonNode methodNode = messageNode.get("method");
        if (methodNode == null || !methodNode.isTextual() || methodNode.asText().isBlank()) {
            JsonNode errId = hasId ? idNode : NullNode.getInstance();
            return new DispatchResult(
                    McpProtocol.responseError(errId, McpProtocol.JSONRPC_INVALID_REQUEST,
                            "Missing or invalid JSON-RPC method"),
                    null, null);
        }

        String method = methodNode.asText();
        JsonNode params = messageNode.get("params");
        if (params != null && !params.isNull() && !params.isMissingNode() && !params.isObject()) {
            if (!hasId) {
                return DispatchResult.EMPTY;
            }
            return new DispatchResult(
                    McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS,
                            "JSON-RPC params must be a JSON object"),
                    null, null);
        }

        if ("notifications/initialized".equals(method)) {
            if (!stateless && sessionRegistry != null && !context.sessionId().isEmpty()) {
                sessionRegistry.markInitialized(context.sessionId(), tenantScopeKey(context.principal()));
            }
            return DispatchResult.EMPTY;
        }

        if ("notifications/cancelled".equals(method)) {
            if (params != null) {
                JsonNode reqId = params.get("requestId");
                String reason = textOrNull(params.get("reason"));
                cancelRequest(context.cancellationScope(), reqId, reason);
            }
            return DispatchResult.EMPTY;
        }

        if (!hasId) {
            // Unknown notifications are silently ignored per JSON-RPC 2.0.
            return DispatchResult.EMPTY;
        }

        if ("initialize".equals(method)) {
            return handleInitialize(idNode, params, context);
        }
        if ("ping".equals(method)) {
            return new DispatchResult(McpProtocol.responseResult(idNode, McpProtocol.objectNode()), null, null);
        }
        if ("tools/list".equals(method)) {
            return new DispatchResult(handleToolsList(idNode, params, context), null, null);
        }
        if ("tools/call".equals(method)) {
            return new DispatchResult(handleToolsCall(idNode, params, context), null, null);
        }
        if ("resources/list".equals(method)) {
            return new DispatchResult(handleResourcesList(idNode, params), null, null);
        }
        if ("resources/templates/list".equals(method)) {
            return new DispatchResult(handleResourceTemplatesList(idNode, params), null, null);
        }
        if ("resources/read".equals(method)) {
            return new DispatchResult(handleResourcesRead(idNode, params, context), null, null);
        }
        if ("prompts/list".equals(method)) {
            return new DispatchResult(handlePromptsList(idNode, params), null, null);
        }
        if ("prompts/get".equals(method)) {
            return new DispatchResult(handlePromptsGet(idNode, params, context), null, null);
        }

        return new DispatchResult(
                McpProtocol.responseError(idNode, McpProtocol.JSONRPC_METHOD_NOT_FOUND,
                        "Method not found: " + method),
                null, null);
    }

    private DispatchResult handleInitialize(JsonNode idNode, JsonNode params, DispatchContext context) {
        String requestedVersion = params != null ? textOrNull(params.get("protocolVersion")) : null;
        String negotiatedVersion = McpProtocol.negotiateProtocolVersion(requestedVersion);

        ObjectNode result = McpProtocol.objectNode();
        result.put("protocolVersion", negotiatedVersion);

        ObjectNode capabilities = result.putObject("capabilities");
        if (hasTools()) {
            capabilities.putObject("tools");
        }
        if (hasResources()) {
            capabilities.putObject("resources");
        }
        if (hasPrompts()) {
            capabilities.putObject("prompts");
        }

        ObjectNode info = result.putObject("serverInfo");
        info.put("name", serverName);
        info.put("version", serverVersion);

        if (instructions != null && !instructions.isBlank()) {
            result.put("instructions", instructions);
        }

        String createdSessionId = null;
        if (!stateless && sessionRegistry != null) {
            McpServerSessionRegistry.SessionRecord record = sessionRegistry.create(
                    tenantScopeKey(context.principal()), negotiatedVersion);
            createdSessionId = record.sessionId();
        }
        return new DispatchResult(McpProtocol.responseResult(idNode, result), createdSessionId, negotiatedVersion);
    }

    private ObjectNode handleToolsList(JsonNode idNode, JsonNode params, DispatchContext context) {
        if (!hasTools()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_METHOD_NOT_FOUND,
                    "Method not found: tools/list");
        }
        Map<String, AgentTool> catalog = resolveToolCatalog(context);
        List<AgentTool> visible = new ArrayList<>(catalog.size());
        if (hideDeniedToolsFromList) {
            PermissionPolicy policy = effectivePermissionPolicy(context.principal());
            for (AgentTool tool : catalog.values()) {
                if (policy.evaluate(tool) == PermissionPolicy.Decision.ALLOW) {
                    visible.add(tool);
                }
            }
        } else {
            visible.addAll(catalog.values());
        }

        final PageSlice<AgentTool> page;
        try {
            page = paginateList(visible, params);
        } catch (IllegalArgumentException ex) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS, ex.getMessage());
        }

        ObjectNode result = McpProtocol.objectNode();
        ArrayNode toolsArray = result.putArray("tools");
        for (AgentTool tool : page.items()) {
            ToolSpec spec = tool.spec();
            ObjectNode toolNode = toolsArray.addObject();
            toolNode.put("name", spec.name());
            toolNode.put("description", spec.description());
            JsonNode schema = spec.inputSchema();
            toolNode.set("inputSchema", (schema == null || schema.isNull() || schema.isMissingNode())
                    ? McpProtocol.objectNode().put("type", "object")
                    : schema);
            if (tool.readOnly()) {
                toolNode.putObject("annotations").put("readOnlyHint", true);
            }
        }
        if (page.nextCursor() != null) {
            result.put("nextCursor", page.nextCursor());
        }
        return McpProtocol.responseResult(idNode, result);
    }

    private ObjectNode handleToolsCall(JsonNode idNode, JsonNode params, DispatchContext context) {
        if (!hasTools()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_METHOD_NOT_FOUND,
                    "Method not found: tools/call");
        }
        if (params == null) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS,
                    "Missing params for tools/call");
        }
        String toolName = textOrNull(params.get("name"));
        if (toolName == null || toolName.isBlank()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS,
                    "Missing or blank tool name");
        }

        JsonNode argsNode = params.get("arguments");
        final Map<String, Object> arguments;
        if (argsNode == null || argsNode.isNull() || argsNode.isMissingNode()) {
            arguments = Map.of();
        } else if (argsNode.isObject()) {
            Map<String, Object> converted = McpProtocol.mapper().convertValue(argsNode, MAP_TYPE);
            arguments = converted == null ? Map.of() : converted;
        } else {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS,
                    "Tool arguments must be a JSON object");
        }

        Map<String, AgentTool> catalog = resolveToolCatalog(context);
        AgentTool tool = catalog.get(toolName);
        if (tool == null) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS,
                    "Unknown tool: " + toolName);
        }

        PermissionPolicy policy = effectivePermissionPolicy(context.principal());
        PermissionPolicy.Decision decision = policy.evaluate(tool);
        if (decision == PermissionPolicy.Decision.DENY) {
            return McpProtocol.responseResult(idNode, callToolError("Permission denied for tool: " + toolName));
        }
        if (decision == PermissionPolicy.Decision.REQUIRE_APPROVAL) {
            return McpProtocol.responseResult(idNode, callToolError(
                    "Tool '" + toolName + "' requires interactive approval, which is not supported over MCP; execution denied."));
        }

        JsonNode progressToken = extractProgressToken(params);
        AbortSignal.Controller requestAbort = AbortSignal.createLinked(context.transportAbortSignal());
        AutoCloseable serverLink = serverAbortController.signal().onAbort(() ->
                requestAbort.abort(serverAbortController.signal().reason()));
        String cancelKey = cancellationKey(context.cancellationScope(), idNode);
        inFlightRequests.put(cancelKey, requestAbort);

        AtomicBoolean timedOut = new AtomicBoolean(false);
        Duration effectiveTimeout = tool.timeout() != null ? tool.timeout() : toolTimeout;
        ScheduledFuture<?> timeoutFuture = null;
        if (effectiveTimeout != null && !effectiveTimeout.isZero() && !effectiveTimeout.isNegative()) {
            timeoutFuture = TIMEOUT_SCHEDULER.schedule(() -> {
                timedOut.set(true);
                requestAbort.abort("Tool '" + toolName + "' timed out after " + effectiveTimeout);
            }, effectiveTimeout.toNanos(), TimeUnit.NANOSECONDS);
        }

        try {
            requestAbort.signal().throwIfAborted();
            AtomicLong progressSeq = new AtomicLong(0);
            Consumer<String> progressEmitter = (progressToken != null && context.notificationSink() != null)
                    ? statusMessage -> emitProgress(context.notificationSink(), progressToken,
                            progressSeq.incrementAndGet(), statusMessage)
                    : ignored -> {};

            String effectiveSessionId = context.sessionId().isEmpty() ? "stateless" : context.sessionId();
            ToolContext toolContext = new ToolContext(
                    effectiveSessionId,
                    "mcp-" + UUID.randomUUID(),
                    canonicalIdString(idNode),
                    context.principal(),
                    requestAbort.signal(),
                    progressEmitter,
                    filterReservedAttributes(context.attributes()),
                    Map.of()
            );

            ToolResult result = invokeInterceptorChain(
                    new ToolInterceptor.Invocation(tool, toolContext, arguments), 0);
            if (result == null) {
                result = ToolResult.ok("");
            }
            return McpProtocol.responseResult(idNode, toCallToolResultNode(result));
        } catch (AbortSignal.AbortedException aborted) {
            if (timedOut.get()) {
                return McpProtocol.responseResult(idNode,
                        callToolError("Tool '" + toolName + "' timed out after " + effectiveTimeout));
            }
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_REQUEST_CANCELLED, "Request cancelled");
        } catch (RuntimeException ex) {
            if (requestAbort.signal().isAborted()) {
                if (timedOut.get()) {
                    return McpProtocol.responseResult(idNode,
                            callToolError("Tool '" + toolName + "' timed out after " + effectiveTimeout));
                }
                return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_REQUEST_CANCELLED, "Request cancelled");
            }
            log.debug("MCP tool '{}' threw exception: {}", toolName, ex.getMessage(), ex);
            String safeMessage = ex.getMessage() != null && !ex.getMessage().isBlank()
                    ? ex.getMessage()
                    : ex.getClass().getSimpleName();
            return McpProtocol.responseResult(idNode,
                    callToolError("Tool '" + toolName + "' failed: " + safeMessage));
        } finally {
            if (timeoutFuture != null) {
                timeoutFuture.cancel(false);
            }
            inFlightRequests.remove(cancelKey, requestAbort);
            closeQuietly(serverLink);
            requestAbort.close();
        }
    }

    private ObjectNode handleResourcesList(JsonNode idNode, JsonNode params) {
        if (!hasResources()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_METHOD_NOT_FOUND,
                    "Method not found: resources/list");
        }
        List<McpServerResource> list = new ArrayList<>(resources.values());
        final PageSlice<McpServerResource> page;
        try {
            page = paginateList(list, params);
        } catch (IllegalArgumentException ex) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS, ex.getMessage());
        }

        ObjectNode result = McpProtocol.objectNode();
        ArrayNode arr = result.putArray("resources");
        for (McpServerResource resource : page.items()) {
            McpModels.ResourceInfo info = resource.info();
            ObjectNode item = arr.addObject();
            item.put("uri", info.uri());
            if (info.name() != null) {
                item.put("name", info.name());
            }
            if (info.description() != null) {
                item.put("description", info.description());
            }
            if (info.mimeType() != null) {
                item.put("mimeType", info.mimeType());
            }
        }
        if (page.nextCursor() != null) {
            result.put("nextCursor", page.nextCursor());
        }
        return McpProtocol.responseResult(idNode, result);
    }

    private ObjectNode handleResourceTemplatesList(JsonNode idNode, JsonNode params) {
        if (!hasResources()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_METHOD_NOT_FOUND,
                    "Method not found: resources/templates/list");
        }
        final PageSlice<McpServerResourceTemplate> page;
        try {
            page = paginateList(resourceTemplates, params);
        } catch (IllegalArgumentException ex) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS, ex.getMessage());
        }

        ObjectNode result = McpProtocol.objectNode();
        ArrayNode arr = result.putArray("resourceTemplates");
        for (McpServerResourceTemplate tpl : page.items()) {
            McpModels.ResourceTemplate info = tpl.template();
            ObjectNode item = arr.addObject();
            item.put("uriTemplate", info.uriTemplate());
            if (info.name() != null) {
                item.put("name", info.name());
            }
            if (info.description() != null) {
                item.put("description", info.description());
            }
            if (info.mimeType() != null) {
                item.put("mimeType", info.mimeType());
            }
        }
        if (page.nextCursor() != null) {
            result.put("nextCursor", page.nextCursor());
        }
        return McpProtocol.responseResult(idNode, result);
    }

    private ObjectNode handleResourcesRead(JsonNode idNode, JsonNode params, DispatchContext context) {
        if (!hasResources()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_METHOD_NOT_FOUND,
                    "Method not found: resources/read");
        }
        String uri = params != null ? textOrNull(params.get("uri")) : null;
        if (uri == null || uri.isBlank()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS,
                    "Missing or blank resource uri");
        }

        AbortSignal.Controller requestAbort = AbortSignal.createLinked(context.transportAbortSignal());
        AutoCloseable serverLink = serverAbortController.signal().onAbort(() ->
                requestAbort.abort(serverAbortController.signal().reason()));
        String cancelKey = cancellationKey(context.cancellationScope(), idNode);
        inFlightRequests.put(cancelKey, requestAbort);

        try {
            requestAbort.signal().throwIfAborted();
            McpServerContext serverContext = new McpServerContext(
                    context.sessionId(),
                    canonicalIdString(idNode),
                    context.principal(),
                    requestAbort.signal(),
                    context.attributes()
            );

            List<McpModels.ResourceContent> contents = null;
            McpServerResource exact = resources.get(uri);
            if (exact != null) {
                contents = exact.read(serverContext);
            } else {
                for (McpServerResourceTemplate template : resourceTemplates) {
                    Optional<Map<String, String>> matched = template.match(uri);
                    if (matched.isPresent()) {
                        contents = template.read(uri, matched.get(), serverContext);
                        break;
                    }
                }
            }

            if (contents == null) {
                return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_RESOURCE_NOT_FOUND,
                        "Resource not found: " + uri);
            }

            ObjectNode result = McpProtocol.objectNode();
            ArrayNode arr = result.putArray("contents");
            for (McpModels.ResourceContent content : contents) {
                ObjectNode item = arr.addObject();
                item.put("uri", (content.uri() != null && !content.uri().isBlank()) ? content.uri() : uri);
                if (content.mimeType() != null) {
                    item.put("mimeType", content.mimeType());
                }
                if (content.text() != null) {
                    item.put("text", content.text());
                }
                if (content.blob() != null) {
                    item.put("blob", content.blob());
                }
            }
            return McpProtocol.responseResult(idNode, result);
        } catch (AbortSignal.AbortedException aborted) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_REQUEST_CANCELLED, "Request cancelled");
        } catch (IllegalArgumentException ex) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS, ex.getMessage());
        } catch (RuntimeException ex) {
            log.debug("MCP resources/read failed for '{}': {}", uri, ex.getMessage(), ex);
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INTERNAL_ERROR,
                    "Failed to read resource: " + (ex.getMessage() != null ? ex.getMessage() : "internal error"));
        } finally {
            inFlightRequests.remove(cancelKey, requestAbort);
            closeQuietly(serverLink);
            requestAbort.close();
        }
    }

    private ObjectNode handlePromptsList(JsonNode idNode, JsonNode params) {
        if (!hasPrompts()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_METHOD_NOT_FOUND,
                    "Method not found: prompts/list");
        }
        List<McpServerPrompt> list = new ArrayList<>(prompts.values());
        final PageSlice<McpServerPrompt> page;
        try {
            page = paginateList(list, params);
        } catch (IllegalArgumentException ex) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS, ex.getMessage());
        }

        ObjectNode result = McpProtocol.objectNode();
        ArrayNode arr = result.putArray("prompts");
        for (McpServerPrompt prompt : page.items()) {
            McpModels.PromptInfo info = prompt.info();
            ObjectNode item = arr.addObject();
            item.put("name", info.name());
            if (info.description() != null) {
                item.put("description", info.description());
            }
            if (!info.arguments().isEmpty()) {
                ArrayNode argsArr = item.putArray("arguments");
                for (McpModels.PromptArgument arg : info.arguments()) {
                    ObjectNode argNode = argsArr.addObject();
                    argNode.put("name", arg.name());
                    if (arg.description() != null) {
                        argNode.put("description", arg.description());
                    }
                    argNode.put("required", arg.required());
                }
            }
        }
        if (page.nextCursor() != null) {
            result.put("nextCursor", page.nextCursor());
        }
        return McpProtocol.responseResult(idNode, result);
    }

    private ObjectNode handlePromptsGet(JsonNode idNode, JsonNode params, DispatchContext context) {
        if (!hasPrompts()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_METHOD_NOT_FOUND,
                    "Method not found: prompts/get");
        }
        String name = params != null ? textOrNull(params.get("name")) : null;
        if (name == null || name.isBlank()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS,
                    "Missing or blank prompt name");
        }
        McpServerPrompt prompt = prompts.get(name);
        if (prompt == null) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS,
                    "Unknown prompt: " + name);
        }

        Map<String, String> arguments = new LinkedHashMap<>();
        JsonNode argsNode = params.get("arguments");
        if (argsNode != null && !argsNode.isNull() && !argsNode.isMissingNode()) {
            if (!argsNode.isObject()) {
                return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS,
                        "Prompt arguments must be a JSON object");
            }
            var fields = argsNode.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                JsonNode val = entry.getValue();
                if (val != null && !val.isNull()) {
                    arguments.put(entry.getKey(), val.asText());
                }
            }
        }

        List<String> missing = new ArrayList<>();
        for (McpModels.PromptArgument arg : prompt.info().arguments()) {
            if (arg.required()) {
                String value = arguments.get(arg.name());
                if (value == null || value.isBlank()) {
                    missing.add(arg.name());
                }
            }
        }
        if (!missing.isEmpty()) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS,
                    "Missing required prompt argument(s): " + String.join(", ", missing));
        }

        AbortSignal.Controller requestAbort = AbortSignal.createLinked(context.transportAbortSignal());
        AutoCloseable serverLink = serverAbortController.signal().onAbort(() ->
                requestAbort.abort(serverAbortController.signal().reason()));
        String cancelKey = cancellationKey(context.cancellationScope(), idNode);
        inFlightRequests.put(cancelKey, requestAbort);

        try {
            requestAbort.signal().throwIfAborted();
            McpServerContext serverContext = new McpServerContext(
                    context.sessionId(),
                    canonicalIdString(idNode),
                    context.principal(),
                    requestAbort.signal(),
                    context.attributes()
            );
            McpModels.PromptResult rendered = prompt.render(
                    arguments.isEmpty() ? Map.of() : Collections.unmodifiableMap(arguments),
                    serverContext);

            ObjectNode result = McpProtocol.objectNode();
            if (rendered.description() != null && !rendered.description().isBlank()) {
                result.put("description", rendered.description());
            }
            ArrayNode msgArr = result.putArray("messages");
            for (McpModels.PromptMessage msg : rendered.messages()) {
                ObjectNode msgNode = msgArr.addObject();
                msgNode.put("role", msg.role() != null ? msg.role() : "user");
                msgNode.set("content", serializeContentItem(msg.content()));
            }
            return McpProtocol.responseResult(idNode, result);
        } catch (AbortSignal.AbortedException aborted) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_REQUEST_CANCELLED, "Request cancelled");
        } catch (IllegalArgumentException ex) {
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INVALID_PARAMS, ex.getMessage());
        } catch (RuntimeException ex) {
            log.debug("MCP prompts/get failed for '{}': {}", name, ex.getMessage(), ex);
            return McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INTERNAL_ERROR,
                    "Failed to render prompt: " + (ex.getMessage() != null ? ex.getMessage() : "internal error"));
        } finally {
            inFlightRequests.remove(cancelKey, requestAbort);
            closeQuietly(serverLink);
            requestAbort.close();
        }
    }

    private Map<String, AgentTool> resolveToolCatalog(DispatchContext context) {
        if (toolProviders.isEmpty()) {
            return staticTools;
        }
        Map<String, AgentTool> merged = new LinkedHashMap<>(staticTools);
        String effectiveSessionId = context.sessionId().isEmpty() ? "stateless" : context.sessionId();
        ToolResolutionContext resolutionContext = new ToolResolutionContext(
                effectiveSessionId,
                context.principal(),
                null,
                Map.of(),
                filterReservedAttributes(context.attributes())
        );
        for (ToolProvider provider : toolProviders) {
            List<AgentTool> dynamicTools = provider.resolve(resolutionContext);
            if (dynamicTools == null) {
                continue;
            }
            for (AgentTool tool : dynamicTools) {
                if (tool == null) {
                    continue;
                }
                String name = tool.spec().name();
                if (merged.containsKey(name)) {
                    log.debug("Ignoring duplicate dynamic MCP tool '{}' (static/earlier tool preserved)", name);
                    continue;
                }
                merged.put(name, tool);
            }
        }
        return merged;
    }

    private PermissionPolicy effectivePermissionPolicy(Principal principal) {
        if (permissionPolicyResolver != null) {
            PermissionPolicy resolved = permissionPolicyResolver.apply(principal);
            return resolved != null ? resolved : PermissionPolicy.failClosed().build();
        }
        return permissionPolicy;
    }

    private ToolResult invokeInterceptorChain(ToolInterceptor.Invocation invocation, int index) {
        if (index >= toolInterceptors.size()) {
            return invocation.tool().execute(invocation.context(), invocation.arguments());
        }
        ToolInterceptor current = toolInterceptors.get(index);
        return current.intercept(invocation, nextInv -> invokeInterceptorChain(nextInv, index + 1));
    }

    private record PageSlice<T>(List<T> items, String nextCursor) {}

    private <T> PageSlice<T> paginateList(List<T> all, JsonNode params) {
        if (maxPageSize <= 0) {
            if (params != null && params.hasNonNull("cursor")) {
                String rawCursor = textOrNull(params.get("cursor"));
                if (rawCursor != null && !rawCursor.isBlank()) {
                    throw new IllegalArgumentException("Pagination is not enabled on this server");
                }
            }
            return new PageSlice<>(all, null);
        }
        int offset = 0;
        if (params != null && params.hasNonNull("cursor")) {
            String cursor = textOrNull(params.get("cursor"));
            if (cursor != null && !cursor.isBlank()) {
                offset = decodeCursor(cursor);
            }
        }
        if (offset > all.size()) {
            throw new IllegalArgumentException("Invalid pagination cursor offset");
        }
        int end = Math.min(all.size(), offset + maxPageSize);
        List<T> slice = all.subList(offset, end);
        String nextCursor = end < all.size() ? encodeCursor(end) : null;
        return new PageSlice<>(slice, nextCursor);
    }

    private static String encodeCursor(int offset) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("offset:" + offset).getBytes(StandardCharsets.UTF_8));
    }

    private static int decodeCursor(String cursor) {
        final String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Malformed pagination cursor");
        }
        if (!decoded.startsWith("offset:")) {
            throw new IllegalArgumentException("Invalid pagination cursor");
        }
        try {
            int offset = Integer.parseInt(decoded.substring("offset:".length()));
            if (offset < 0) {
                throw new IllegalArgumentException("Negative pagination cursor");
            }
            return offset;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid pagination cursor offset");
        }
    }

    private static ObjectNode callToolError(String message) {
        ObjectNode result = McpProtocol.objectNode();
        ArrayNode content = result.putArray("content");
        content.addObject().put("type", "text").put("text", message);
        result.put("isError", true);
        return result;
    }

    private static ObjectNode toCallToolResultNode(ToolResult result) {
        ObjectNode node = McpProtocol.objectNode();
        ArrayNode content = node.putArray("content");
        for (ContentBlock block : result.content()) {
            if (block instanceof ContentBlock.TextBlock tb) {
                content.addObject().put("type", "text").put("text", tb.text());
            } else if (block instanceof ContentBlock.ImageBlock img) {
                if (img.base64Data() != null) {
                    ObjectNode item = content.addObject();
                    item.put("type", "image");
                    item.put("data", img.base64Data());
                    item.put("mimeType", img.mediaType() != null ? img.mediaType() : "image/png");
                } else if (img.url() != null) {
                    ObjectNode item = content.addObject();
                    item.put("type", "resource_link");
                    item.put("uri", img.url());
                    item.put("name", "image");
                    if (img.mediaType() != null) {
                        item.put("mimeType", img.mediaType());
                    }
                }
            } else if (block instanceof ContentBlock.DocumentBlock doc) {
                String safeName = (doc.filename() != null && !doc.filename().isBlank())
                        ? doc.filename()
                        : "document";
                if (doc.base64Data() != null) {
                    ObjectNode item = content.addObject();
                    item.put("type", "resource");
                    ObjectNode res = item.putObject("resource");
                    res.put("uri", "openhusky://document/" + safeName);
                    res.put("mimeType", doc.mediaType() != null ? doc.mediaType() : "application/octet-stream");
                    res.put("blob", doc.base64Data());
                } else if (doc.url() != null) {
                    ObjectNode item = content.addObject();
                    item.put("type", "resource_link");
                    item.put("uri", doc.url());
                    item.put("name", safeName);
                    if (doc.mediaType() != null) {
                        item.put("mimeType", doc.mediaType());
                    }
                } else if (doc.fileId() != null) {
                    content.addObject().put("type", "text").put("text", "[Document: " + doc.fileId() + "]");
                }
            }
        }
        if (content.isEmpty()) {
            content.addObject().put("type", "text").put("text", "");
        }
        if (result.isError()) {
            node.put("isError", true);
        }
        return node;
    }

    private static ObjectNode serializeContentItem(McpModels.ContentItem item) {
        if (item == null) {
            return McpProtocol.objectNode().put("type", "text").put("text", "");
        }
        if (item instanceof McpModels.TextItem text) {
            return McpProtocol.objectNode().put("type", "text").put("text", text.text());
        }
        if (item instanceof McpModels.ImageItem img) {
            return McpProtocol.objectNode()
                    .put("type", "image")
                    .put("data", img.data())
                    .put("mimeType", img.mimeType());
        }
        if (item instanceof McpModels.AudioItem audio) {
            return McpProtocol.objectNode()
                    .put("type", "audio")
                    .put("data", audio.data())
                    .put("mimeType", audio.mimeType());
        }
        if (item instanceof McpModels.EmbeddedResourceItem res) {
            ObjectNode node = McpProtocol.objectNode().put("type", "resource");
            ObjectNode inner = node.putObject("resource");
            if (res.uri() != null) {
                inner.put("uri", res.uri());
            }
            if (res.mimeType() != null) {
                inner.put("mimeType", res.mimeType());
            }
            if (res.text() != null) {
                inner.put("text", res.text());
            }
            if (res.blob() != null) {
                inner.put("blob", res.blob());
            }
            return node;
        }
        if (item instanceof McpModels.ResourceLinkItem link) {
            ObjectNode node = McpProtocol.objectNode().put("type", "resource_link");
            if (link.uri() != null) {
                node.put("uri", link.uri());
            }
            if (link.name() != null) {
                node.put("name", link.name());
            }
            if (link.description() != null) {
                node.put("description", link.description());
            }
            if (link.mimeType() != null) {
                node.put("mimeType", link.mimeType());
            }
            return node;
        }
        throw new IllegalStateException("Unhandled McpModels.ContentItem: " + item);
    }

    private static void emitProgress(Consumer<ObjectNode> sink,
                                     JsonNode progressToken,
                                     long progress,
                                     String message) {
        if (sink == null || progressToken == null) {
            return;
        }
        ObjectNode params = McpProtocol.objectNode();
        params.set("progressToken", progressToken);
        params.put("progress", progress);
        if (message != null && !message.isBlank()) {
            params.put("message", message);
        }
        sink.accept(McpProtocol.notification("notifications/progress", params));
    }

    private static JsonNode extractProgressToken(JsonNode params) {
        if (params == null) {
            return null;
        }
        JsonNode meta = params.get("_meta");
        if (meta == null || !meta.isObject()) {
            return null;
        }
        JsonNode token = meta.get("progressToken");
        if (token == null || token.isNull() || token.isMissingNode()) {
            return null;
        }
        if (token.isTextual() && token.asText().isBlank()) {
            return null;
        }
        return token;
    }

    private static Map<String, Object> filterReservedAttributes(Map<String, Object> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : attributes.entrySet()) {
            String key = entry.getKey();
            if (key != null && !ToolContext.isReservedAttributeKey(key)) {
                safe.put(key, entry.getValue());
            }
        }
        return safe.isEmpty() ? Map.of() : Collections.unmodifiableMap(safe);
    }

    static String tenantScopeKey(Principal principal) {
        Principal p = principal == null ? Principal.anonymous() : principal;
        return p.tenantId() + "\0" + p.id();
    }

    private static String cancellationKey(String scope, JsonNode idNode) {
        String safeScope = scope == null ? "" : scope;
        if (idNode.isNumber()) {
            return safeScope + "\0n:" + idNode.asText();
        }
        if (idNode.isTextual()) {
            return safeScope + "\0s:" + idNode.asText();
        }
        return safeScope + "\0o:" + idNode.toString();
    }

    private static String canonicalIdString(JsonNode idNode) {
        return idNode.isTextual() ? idNode.asText() : idNode.toString();
    }

    private static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() ? node.asText() : null;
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

    private static AgentTool createAgentTool(String toolName,
                                             String description,
                                             AgentRuntime runtime,
                                             McpAgentToolOptions options) {
        if (toolName == null || toolName.isBlank()) {
            throw new IllegalArgumentException("agentTool toolName must not be blank");
        }
        Objects.requireNonNull(runtime, "runtime");
        McpAgentToolOptions opts = options != null ? options : McpAgentToolOptions.defaults();
        String effectiveDesc = (description == null || description.isBlank()) ? toolName : description;

        ObjectNode schema = McpProtocol.objectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("prompt")
                .put("type", "string")
                .put("description", "Instruction or question for the OpenHusky agent.");
        if (opts.allowSessionResume()) {
            props.putObject("session_id")
                    .put("type", "string")
                    .put("description", "Optional prior session ID to continue a multi-turn conversation.");
        }
        schema.putArray("required").add("prompt");
        ToolSpec spec = new ToolSpec(toolName.trim(), effectiveDesc, schema);

        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public boolean readOnly() {
                return opts.readOnly();
            }

            @Override
            public Duration timeout() {
                return opts.timeout();
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                Object rawPrompt = arguments != null ? arguments.get("prompt") : null;
                String prompt = rawPrompt == null ? null : String.valueOf(rawPrompt);
                if (prompt == null || prompt.isBlank()) {
                    return ToolResult.error("Missing required argument: prompt");
                }

                String sessionId = null;
                if (opts.allowSessionResume() && arguments != null && arguments.get("session_id") != null) {
                    String rawSessionId = String.valueOf(arguments.get("session_id")).trim();
                    if (!rawSessionId.isEmpty()) {
                        try {
                            sessionId = SessionHeader.requireSafeSessionId(rawSessionId);
                        } catch (SessionException | IllegalArgumentException ex) {
                            return ToolResult.error("Invalid session_id: " + ex.getMessage());
                        }
                    }
                }
                if (sessionId == null) {
                    sessionId = "mcp-" + UUID.randomUUID();
                }

                final AgentSession session;
                try {
                    session = runtime.openSession(sessionId, context.principal());
                } catch (RuntimeException ex) {
                    return ToolResult.error("Failed to open agent session '" + sessionId + "': " + ex.getMessage());
                }

                RunResult runResult = session.promptWithParentSignal(
                        Message.UserMessage.of(prompt),
                        context.abortSignal(),
                        Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, "MCP_SERVER"),
                        event -> {
                            if (!opts.forwardProgressEvents()) {
                                return;
                            }
                            if (event instanceof AgentEvent.ToolCallStarted tcs) {
                                context.emitProgress("Calling tool: " + tcs.toolName());
                            } else if (event instanceof AgentEvent.ToolCallProgress tp) {
                                context.emitProgress(tp.message());
                            } else if (event instanceof AgentEvent.AgentHandoff h) {
                                context.emitProgress("Handoff: " + h.fromProfileId() + " -> " + h.toProfileId());
                            } else if (event instanceof AgentEvent.TurnFinished tf) {
                                context.emitProgress("Completed turn " + tf.turnIndex());
                            }
                        }
                );

                if (runResult.terminationReason() == RunTerminationReason.ABORTED
                        || runResult.stopReason() == StopReason.ABORTED) {
                    String reason = context.abortSignal().isAborted()
                            ? context.abortSignal().reason()
                            : "Agent run aborted";
                    throw new AbortSignal.AbortedException(reason != null ? reason : "Aborted");
                }
                if (runResult.terminationReason() == RunTerminationReason.SUSPENDED_WAITING_APPROVAL) {
                    return ToolResult.error(
                            "Agent run suspended awaiting out-of-band human approval (session_id="
                                    + sessionId + ").");
                }
                if (runResult.terminationReason() == RunTerminationReason.ERROR
                        || runResult.terminationReason() == RunTerminationReason.GUARDRAIL_BLOCKED
                        || runResult.terminationReason() == RunTerminationReason.QUOTA_EXCEEDED
                        || runResult.stopReason() == StopReason.ERROR) {
                    String msg = runResult.finalText();
                    if (msg == null || msg.isBlank()) {
                        msg = "Agent run terminated with " + runResult.terminationReason();
                    }
                    return ToolResult.error(msg);
                }

                String finalText = runResult.finalText() != null ? runResult.finalText() : "";
                if (opts.allowSessionResume() && opts.includeSessionIdInOutput()) {
                    String footer = "[session_id: " + sessionId + "]";
                    finalText = finalText.isEmpty() ? footer : finalText + "\n\n" + footer;
                }
                return ToolResult.ok(finalText);
            }
        };
    }

    public static final class Builder {
        private String serverName = "openhusky-mcp-server";
        private String serverVersion = "0.1.0";
        private String instructions;
        private final Map<String, AgentTool> staticTools = new LinkedHashMap<>();
        private final List<ToolProvider> toolProviders = new ArrayList<>();
        private final Map<String, McpServerResource> resources = new LinkedHashMap<>();
        private final List<McpServerResourceTemplate> resourceTemplates = new ArrayList<>();
        private final Map<String, McpServerPrompt> prompts = new LinkedHashMap<>();
        private PermissionPolicy permissionPolicy;
        private Function<Principal, PermissionPolicy> permissionPolicyResolver;
        private boolean hideDeniedToolsFromList = false;
        private final List<ToolInterceptor> toolInterceptors = new ArrayList<>();
        private Duration toolTimeout;
        private boolean stateless = true;
        private int maxSessions = 1024;
        private Duration sessionIdleTtl = Duration.ofMinutes(30);
        private int maxPageSize = 0;

        public Builder serverInfo(String name, String version) {
            this.serverName = (name == null || name.isBlank()) ? "openhusky-mcp-server" : name;
            this.serverVersion = (version == null || version.isBlank()) ? "0.1.0" : version;
            return this;
        }

        public Builder instructions(String instructions) {
            this.instructions = instructions;
            return this;
        }

        public Builder tool(AgentTool tool) {
            Objects.requireNonNull(tool, "tool");
            String name = tool.spec().name();
            if (staticTools.putIfAbsent(name, tool) != null) {
                throw new IllegalArgumentException("Duplicate static MCP tool name: " + name);
            }
            return this;
        }

        public Builder tools(Collection<? extends AgentTool> tools) {
            if (tools != null) {
                tools.forEach(this::tool);
            }
            return this;
        }

        public Builder toolsFrom(Object... annotatedInstances) {
            if (annotatedInstances != null && annotatedInstances.length > 0) {
                tools(AnnotatedToolScanner.scan(annotatedInstances));
            }
            return this;
        }

        public Builder toolProvider(ToolProvider provider) {
            this.toolProviders.add(Objects.requireNonNull(provider, "provider"));
            return this;
        }

        public Builder agentTool(String toolName, String description, AgentRuntime runtime) {
            return agentTool(toolName, description, runtime, McpAgentToolOptions.defaults());
        }

        public Builder agentTool(String toolName,
                                 String description,
                                 AgentRuntime runtime,
                                 McpAgentToolOptions options) {
            return tool(createAgentTool(toolName, description, runtime, options));
        }

        public Builder resource(McpServerResource resource) {
            Objects.requireNonNull(resource, "resource");
            String uri = resource.info().uri();
            if (resources.putIfAbsent(uri, resource) != null) {
                throw new IllegalArgumentException("Duplicate MCP resource URI: " + uri);
            }
            return this;
        }

        public Builder resourceTemplate(McpServerResourceTemplate template) {
            this.resourceTemplates.add(Objects.requireNonNull(template, "template"));
            return this;
        }

        public Builder prompt(McpServerPrompt prompt) {
            Objects.requireNonNull(prompt, "prompt");
            String name = prompt.info().name();
            if (prompts.putIfAbsent(name, prompt) != null) {
                throw new IllegalArgumentException("Duplicate MCP prompt name: " + name);
            }
            return this;
        }

        public Builder permissionPolicy(PermissionPolicy policy) {
            this.permissionPolicy = policy;
            return this;
        }

        public Builder permissionPolicyResolver(Function<Principal, PermissionPolicy> resolver) {
            this.permissionPolicyResolver = resolver;
            return this;
        }

        public Builder hideDeniedToolsFromList(boolean hideDenied) {
            this.hideDeniedToolsFromList = hideDenied;
            return this;
        }

        public Builder toolInterceptor(ToolInterceptor interceptor) {
            this.toolInterceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
            return this;
        }

        public Builder toolTimeout(Duration toolTimeout) {
            this.toolTimeout = toolTimeout;
            return this;
        }

        public Builder stateless(boolean stateless) {
            this.stateless = stateless;
            return this;
        }

        public Builder maxSessions(int maxSessions) {
            if (maxSessions <= 0) {
                throw new IllegalArgumentException("maxSessions must be positive: " + maxSessions);
            }
            this.maxSessions = maxSessions;
            return this;
        }

        public Builder sessionIdleTtl(Duration sessionIdleTtl) {
            if (sessionIdleTtl == null || sessionIdleTtl.isZero() || sessionIdleTtl.isNegative()) {
                throw new IllegalArgumentException("sessionIdleTtl must be positive: " + sessionIdleTtl);
            }
            this.sessionIdleTtl = sessionIdleTtl;
            return this;
        }

        public Builder maxPageSize(int maxPageSize) {
            this.maxPageSize = Math.max(0, maxPageSize);
            return this;
        }

        public McpServer build() {
            return new McpServer(this);
        }
    }
}
