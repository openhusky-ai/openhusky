package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.codec.A2aJsonRpcError;
import dev.openhusky.a2a.codec.A2aJsonRpcRequest;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.model.AgentInterface;
import dev.openhusky.a2a.server.A2aAuthException;
import dev.openhusky.a2a.server.A2aRpcProtocol;
import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.Principal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;

/**
 * Thin Spring MVC {@link RestController} exposing the A2A AgentCard discovery endpoints
 * ({@code GET /.well-known/agent-card.json}, {@code GET /.well-known/agent.json}) and
 * JSON-RPC 2.0 + SSE endpoint ({@code POST ${openhusky.a2a.rpc-path:/a2a}}) backed by
 * {@link A2aTaskRunner}, {@link A2aRpcProtocol}, {@link SpringMvcSseBridge},
 * virtual-thread dispatch via {@link HuskyExecutors}, bounded request body protection (HTTP 413),
 * async Servlet thread release ({@link DeferredResult} for {@code message/send}), and
 * fail-closed authentication via {@link SpringA2aPrincipalResolver}.
 */
@RestController
public class OpenHuskyA2aMvcController {

    private static final Logger log = LoggerFactory.getLogger(OpenHuskyA2aMvcController.class);
    private static final ExecutorService ASYNC_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mvc-a2a-async-");

    private final OpenHuskyA2aRunnerRegistry runnerRegistry;
    private final SpringA2aPrincipalResolver principalResolver;
    private final SpringA2aRunOptionsResolver runOptionsResolver;
    private final String rpcPath;
    private final boolean publicAgentCard;
    private final boolean allowAnonymous;
    private final Duration heartbeatInterval;
    private final Duration startupTimeout;
    private final long sseTimeoutMillis;
    private final int maxRequestBodyBytes;

    public OpenHuskyA2aMvcController(
            A2aTaskRunner runner,
            SpringA2aPrincipalResolver principalResolver,
            OpenHuskyProperties properties,
            SpringA2aRunOptionsResolver runOptionsResolver
    ) {
        this(
                OpenHuskyA2aRunnerRegistry.single(
                        "default",
                        Objects.requireNonNull(runner, "runner").agentCard(),
                        runner),
                principalResolver,
                properties,
                runOptionsResolver
        );
    }

    public OpenHuskyA2aMvcController(
            OpenHuskyA2aRunnerRegistry runnerRegistry,
            SpringA2aPrincipalResolver principalResolver,
            OpenHuskyProperties properties,
            SpringA2aRunOptionsResolver runOptionsResolver
    ) {
        this.runnerRegistry = Objects.requireNonNull(runnerRegistry, "runnerRegistry");
        this.principalResolver = principalResolver;
        this.runOptionsResolver = runOptionsResolver;
        OpenHuskyProperties.A2a a2a = Objects.requireNonNull(properties, "properties").getA2a();
        this.rpcPath = A2aRpcProtocol.normalizePath(a2a.getRpcPath());
        this.publicAgentCard = a2a.isPublicAgentCard();
        this.allowAnonymous = a2a.isAllowAnonymous();
        this.heartbeatInterval = a2a.getHeartbeatInterval();
        this.startupTimeout = a2a.getStartupTimeout();
        this.sseTimeoutMillis = SpringMvcSseBridge.resolveSseTimeoutMillis(a2a.getSseTimeout());
        this.maxRequestBodyBytes = a2a.getMaxRequestBodyBytes();
    }

    @GetMapping(
            path = {
                    A2aRpcProtocol.WELL_KNOWN_AGENT_CARD_PATH,
                    A2aRpcProtocol.WELL_KNOWN_LEGACY_AGENT_CARD_PATH
            },
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<String> agentCard(HttpServletRequest request) {
        return handleAgentCard(null, request);
    }

    @GetMapping(
            path = {
                    "${openhusky.a2a.rpc-path:/a2a}/{agentName}/.well-known/agent-card.json",
                    "${openhusky.a2a.rpc-path:/a2a}/{agentName}/.well-known/agent.json"
            },
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<String> namedAgentCard(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request
    ) {
        return handleAgentCard(agentName, request);
    }

    private ResponseEntity<String> handleAgentCard(String agentName, HttpServletRequest request) {
        if (!publicAgentCard) {
            try {
                authenticate(request);
            } catch (A2aAuthException ex) {
                return ResponseEntity.status(ex.statusCode())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(A2aJsonRpcCodec.toJson(Map.of(
                                "error", A2aRpcProtocol.messageOrDefault(ex, "Unauthorized"))));
            }
        }
        OpenHuskyA2aRunnerRegistry.RegisteredA2aAgent entry = (agentName != null
                ? runnerRegistry.find(agentName)
                : runnerRegistry.defaultAgent()).orElse(null);
        if (entry == null) {
            return unknownAgentResponse(agentName);
        }
        AgentCard effectiveCard = resolveAgentCardForRequest(request, entry);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(A2aJsonRpcCodec.toJson(effectiveCard));
    }

    @PostMapping("${openhusky.a2a.rpc-path:/a2a}")
    public Object rpc(
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        return handleRpc(null, request, response);
    }

    @PostMapping("${openhusky.a2a.rpc-path:/a2a}/{agentName}")
    public Object namedRpc(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        return handleRpc(agentName, request, response);
    }

    private Object handleRpc(
            String agentName,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        final Principal principal;
        try {
            principal = authenticate(request);
        } catch (A2aAuthException ex) {
            return jsonResponse(HttpStatus.valueOf(ex.statusCode()),
                    A2aJsonRpcCodec.toJson(Map.of("error", A2aRpcProtocol.messageOrDefault(ex, "Unauthorized"))));
        }

        OpenHuskyA2aRunnerRegistry.RegisteredA2aAgent entry = (agentName != null
                ? runnerRegistry.find(agentName)
                : runnerRegistry.defaultAgent()).orElse(null);
        if (entry == null) {
            return unknownAgentResponse(agentName);
        }
        A2aTaskRunner runner = entry.taskRunner();

        final String rawBody;
        try {
            rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return jsonResponse(HttpStatus.PAYLOAD_TOO_LARGE,
                    A2aJsonRpcCodec.toJson(Map.of("error", ex.getMessage())));
        }

        final A2aJsonRpcRequest rpcRequest;
        try {
            rpcRequest = A2aRpcProtocol.parseRequest(rawBody);
        } catch (A2aException ex) {
            return jsonResponse(HttpStatus.OK,
                    A2aJsonRpcCodec.writeErrorResponse(NullNode.getInstance(), ex.toJsonRpcError()));
        }

        String rpcMethod = rpcRequest.method();
        if (A2aJsonRpcCodec.METHOD_MESSAGE_SEND.equals(rpcMethod)) {
            return handleMessageSend(runner, request, rpcRequest, principal);
        }
        if (A2aJsonRpcCodec.METHOD_MESSAGE_STREAM.equals(rpcMethod)) {
            return handleMessageStream(runner, request, response, rpcRequest, principal);
        }
        if (A2aJsonRpcCodec.METHOD_TASKS_GET.equals(rpcMethod)) {
            return handleTasksGet(runner, rpcRequest, principal);
        }
        if (A2aJsonRpcCodec.METHOD_TASKS_CANCEL.equals(rpcMethod)) {
            return handleTasksCancel(runner, rpcRequest, principal);
        }

        return jsonResponse(HttpStatus.OK,
                A2aJsonRpcCodec.writeErrorResponse(rpcRequest.id(), A2aJsonRpcError.methodNotFound(rpcMethod)));
    }

    private static ResponseEntity<String> unknownAgentResponse(String agentName) {
        String message = (agentName == null || agentName.isBlank())
                ? "No default A2A agent configured"
                : "Unknown A2A agent '" + agentName + "'";
        return jsonResponse(HttpStatus.NOT_FOUND, A2aJsonRpcCodec.toJson(Map.of("error", message)));
    }

    private Object handleMessageSend(
            A2aTaskRunner runner,
            HttpServletRequest request,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) {
        final A2aSendParams params;
        final RunOptions runOptions;
        try {
            params = A2aRpcProtocol.parseSendParams(rpcRequest.params());
            runOptions = resolveRunOptions(request, params, principal);
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_MESSAGE_SEND, ex);
            return mappedRpcErrorResponse(rpcRequest.id(), ex);
        }

        DeferredResult<ResponseEntity<String>> deferred = new DeferredResult<>(sseTimeoutMillis);
        AbortSignal.Controller controller = AbortSignal.create();

        deferred.onTimeout(() -> {
            try {
                deferred.setResult(jsonResponse(
                        HttpStatus.GATEWAY_TIMEOUT,
                        A2aJsonRpcCodec.writeErrorResponse(
                                rpcRequest.id(), A2aJsonRpcError.internalError("Request timed out"))));
            } finally {
                controller.abort("A2A message/send request timed out");
            }
        });
        deferred.onError(ex -> controller.abort("A2A message/send client disconnected"));

        ASYNC_EXECUTOR.execute(() -> {
            try (AbortSignal.Controller ctrl = controller) {
                A2aTask task = runner.sendMessage(params, principal, runOptions, ctrl.signal());
                deferred.setResult(jsonResponse(
                        HttpStatus.OK, A2aJsonRpcCodec.writeSuccessResponse(rpcRequest.id(), task)));
            } catch (Exception ex) {
                logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_MESSAGE_SEND, ex);
                deferred.setResult(mappedRpcErrorResponse(rpcRequest.id(), ex));
            } catch (Throwable t) {
                deferred.setErrorResult(t);
            }
        });
        return deferred;
    }

    private SseEmitter handleMessageStream(
            A2aTaskRunner runner,
            HttpServletRequest request,
            HttpServletResponse response,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) throws IOException {
        final A2aSendParams params;
        final RunOptions runOptions;
        try {
            A2aRpcProtocol.requireStreamingEnabled(runner.agentCard());
            params = A2aRpcProtocol.parseSendParams(rpcRequest.params());
            runOptions = resolveRunOptions(request, params, principal);
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_MESSAGE_STREAM, ex);
            writeMappedRpcError(response, rpcRequest.id(), ex);
            return null;
        }

        String threadLabel = (params.message().taskId() != null && !params.message().taskId().isBlank())
                ? params.message().taskId()
                : (params.message().contextId() != null && !params.message().contextId().isBlank()
                        ? params.message().contextId()
                        : "stream");

        SpringMvcSseBridge bridge = SpringMvcSseBridge.withStartupHandshake(
                threadLabel, "A2A SSE", sseTimeoutMillis, heartbeatInterval, true);
        bridge.startHeartbeat();

        ASYNC_EXECUTOR.execute(() -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                runner.streamMessage(params, principal, runOptions, controller.signal(), event -> {
                    if (!bridge.isStreamBroken()) {
                        bridge.sendData(A2aJsonRpcCodec.writeSuccessResponse(rpcRequest.id(), event));
                    }
                });
            } catch (Exception ex) {
                log.debug("A2A stream error: {}", ex.getMessage(), ex);
                A2aRpcProtocol.RpcErrorResponse mapped = A2aRpcProtocol.mapException(ex);
                String errorJson = mapped.toJson(rpcRequest.id());
                if (bridge.completeEarlyIfNoEvent(SpringMvcSseBridge.EarlyJsonResponse.fromJson(
                        HttpStatus.valueOf(mapped.httpStatus()), errorJson))) {
                    return;
                }
                bridge.sendData(errorJson);
            } finally {
                bridge.finish();
            }
        });

        return bridge.awaitStartupOutcome(
                response,
                true,
                startupTimeout,
                prefix -> SpringMvcSseBridge.EarlyJsonResponse.fromJson(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        A2aJsonRpcCodec.writeErrorResponse(
                                rpcRequest.id(),
                                A2aJsonRpcError.internalError(prefix + " A2A stream"))),
                timeoutMsg -> SpringMvcSseBridge.EarlyJsonResponse.fromJson(
                        HttpStatus.GATEWAY_TIMEOUT,
                        A2aJsonRpcCodec.writeErrorResponse(
                                rpcRequest.id(),
                                A2aJsonRpcError.internalError(timeoutMsg))));
    }

    private ResponseEntity<String> handleTasksGet(
            A2aTaskRunner runner,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) {
        try {
            A2aRpcProtocol.TasksGetParams params = A2aRpcProtocol.parseTasksGetParams(rpcRequest.params());
            A2aTask task = runner.getTask(params.taskId(), params.historyLength(), principal);
            return jsonResponse(HttpStatus.OK, A2aJsonRpcCodec.writeSuccessResponse(rpcRequest.id(), task));
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_TASKS_GET, ex);
            return mappedRpcErrorResponse(rpcRequest.id(), ex);
        }
    }

    private ResponseEntity<String> handleTasksCancel(
            A2aTaskRunner runner,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) {
        try {
            A2aRpcProtocol.TasksCancelParams params = A2aRpcProtocol.parseTasksCancelParams(rpcRequest.params());
            A2aTask task = runner.cancelTask(params.taskId(), principal, params.reason());
            return jsonResponse(HttpStatus.OK, A2aJsonRpcCodec.writeSuccessResponse(rpcRequest.id(), task));
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_TASKS_CANCEL, ex);
            return mappedRpcErrorResponse(rpcRequest.id(), ex);
        }
    }

    private Principal authenticate(HttpServletRequest request) {
        if (principalResolver == null) {
            if (!allowAnonymous) {
                throw A2aAuthException.unauthorized("Authentication required");
            }
            return null;
        }
        Principal resolved = principalResolver.resolve(request);
        if (resolved == null) {
            throw A2aAuthException.unauthorized("Unauthorized");
        }
        return resolved;
    }

    private RunOptions resolveRunOptions(HttpServletRequest request, A2aSendParams params, Principal principal) {
        if (runOptionsResolver == null) {
            return RunOptions.empty();
        }
        RunOptions resolved = runOptionsResolver.resolve(request, params, principal);
        return resolved != null ? resolved : RunOptions.empty();
    }

    private AgentCard resolveAgentCardForRequest(
            HttpServletRequest request,
            OpenHuskyA2aRunnerRegistry.RegisteredA2aAgent entry
    ) {
        AgentCard card = entry.agentCard();
        String advertisedUrl = card.url();
        boolean isBlank = advertisedUrl == null || advertisedUrl.isBlank();
        boolean isRelative = !isBlank && advertisedUrl.startsWith("/");
        if (!isBlank && !isRelative) {
            return card;
        }
        String defaultPath = runnerRegistry.isMultiAgent() ? rpcPath + "/" + entry.name() : rpcPath;
        String path = isRelative ? advertisedUrl : defaultPath;
        String resolvedUrl = buildRequestBaseUrl(request) + path;
        List<AgentInterface> interfaces = new ArrayList<>();
        boolean updatedPrimary = false;
        for (AgentInterface iface : card.supportedInterfaces()) {
            if (iface != null
                    && AgentInterface.PROTOCOL_JSONRPC.equalsIgnoreCase(iface.protocolBinding())
                    && (iface.url() == null || iface.url().isBlank() || iface.url().startsWith("/"))) {
                interfaces.add(new AgentInterface(resolvedUrl, iface.protocolBinding(), iface.protocolVersion()));
                updatedPrimary = true;
            } else if (iface != null) {
                interfaces.add(iface);
            }
        }
        if (!updatedPrimary) {
            interfaces.add(AgentInterface.jsonRpc(resolvedUrl));
        }
        return new AgentCard(
                card.schemaVersion(),
                card.name(),
                card.description(),
                card.version(),
                resolvedUrl,
                interfaces,
                card.capabilities(),
                card.defaultInputModes(),
                card.defaultOutputModes(),
                card.skills(),
                card.provider(),
                card.metadata()
        );
    }

    private static ResponseEntity<String> jsonResponse(HttpStatus status, String json) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(json);
    }

    private static ResponseEntity<String> mappedRpcErrorResponse(JsonNode id, Throwable ex) {
        A2aRpcProtocol.RpcErrorResponse mapped = A2aRpcProtocol.mapException(ex);
        return jsonResponse(HttpStatus.valueOf(mapped.httpStatus()), mapped.toJson(id));
    }

    private static void writeMappedRpcError(
            HttpServletResponse response,
            JsonNode id,
            Throwable ex
    ) throws IOException {
        A2aRpcProtocol.RpcErrorResponse mapped = A2aRpcProtocol.mapException(ex);
        SpringMvcSseBridge.writeRawJson(response, HttpStatus.valueOf(mapped.httpStatus()), mapped.toJson(id));
    }

    private static void logUnexpectedRpcFailure(String rpcMethod, Throwable ex) {
        if (!(ex instanceof SessionAccessDeniedException)
                && !(ex instanceof A2aAuthException)
                && !(ex instanceof A2aException)
                && !(ex instanceof IllegalArgumentException)) {
            log.debug("A2A {} failed: {}", rpcMethod, ex.getMessage(), ex);
        }
    }

    private static String buildRequestBaseUrl(HttpServletRequest request) {
        String scheme = request.getScheme() != null ? request.getScheme() : "http";
        String host = request.getServerName() != null ? request.getServerName() : "localhost";
        int port = request.getServerPort();
        String contextPath = request.getContextPath();
        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://").append(host);
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443)
                || port <= 0;
        if (!defaultPort) {
            sb.append(':').append(port);
        }
        if (contextPath != null && !contextPath.isEmpty() && !"/".equals(contextPath)) {
            if (!contextPath.startsWith("/")) {
                sb.append('/');
            }
            sb.append(contextPath.endsWith("/") ? contextPath.substring(0, contextPath.length() - 1) : contextPath);
        }
        return sb.toString();
    }
}
