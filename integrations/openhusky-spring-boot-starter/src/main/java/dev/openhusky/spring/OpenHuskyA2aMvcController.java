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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Thin Spring MVC {@link RestController} exposing the A2A AgentCard discovery endpoints
 * ({@code GET /.well-known/agent-card.json}, {@code GET /.well-known/agent.json}) and
 * JSON-RPC 2.0 + SSE endpoint ({@code POST ${openhusky.a2a.rpc-path:/a2a}}) backed by
 * {@link A2aTaskRunner}, {@link A2aRpcProtocol}, {@link SpringMvcSseBridge},
 * virtual-thread dispatch via {@link HuskyExecutors}, and fail-closed authentication
 * via {@link SpringA2aPrincipalResolver}.
 */
@RestController
public class OpenHuskyA2aMvcController {

    private static final Logger log = LoggerFactory.getLogger(OpenHuskyA2aMvcController.class);

    private final A2aTaskRunner runner;
    private final SpringA2aPrincipalResolver principalResolver;
    private final SpringA2aRunOptionsResolver runOptionsResolver;
    private final String rpcPath;
    private final boolean publicAgentCard;
    private final boolean allowAnonymous;
    private final Duration heartbeatInterval;
    private final long sseTimeoutMillis;

    public OpenHuskyA2aMvcController(
            A2aTaskRunner runner,
            SpringA2aPrincipalResolver principalResolver,
            OpenHuskyProperties properties
    ) {
        this(runner, principalResolver, properties, null);
    }

    public OpenHuskyA2aMvcController(
            A2aTaskRunner runner,
            SpringA2aPrincipalResolver principalResolver,
            OpenHuskyProperties properties,
            SpringA2aRunOptionsResolver runOptionsResolver
    ) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.principalResolver = principalResolver;
        this.runOptionsResolver = runOptionsResolver;
        OpenHuskyProperties.A2a a2a = Objects.requireNonNull(properties, "properties").getA2a();
        this.rpcPath = A2aRpcProtocol.normalizePath(a2a.getRpcPath());
        this.publicAgentCard = a2a.isPublicAgentCard();
        this.allowAnonymous = a2a.isAllowAnonymous();
        this.heartbeatInterval = a2a.getHeartbeatInterval();
        Duration timeout = a2a.getSseTimeout();
        this.sseTimeoutMillis = (timeout != null && timeout.toMillis() > 0L) ? timeout.toMillis() : 0L;
    }

    @GetMapping(
            path = {
                    A2aRpcProtocol.WELL_KNOWN_AGENT_CARD_PATH,
                    A2aRpcProtocol.WELL_KNOWN_LEGACY_AGENT_CARD_PATH
            },
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<String> agentCard(HttpServletRequest request) {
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
        AgentCard effectiveCard = resolveAgentCardForRequest(request);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(A2aJsonRpcCodec.toJson(effectiveCard));
    }

    @PostMapping("${openhusky.a2a.rpc-path:/a2a}")
    public SseEmitter rpc(
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestBody(required = false) String rawBody
    ) throws IOException {
        final Principal principal;
        try {
            principal = authenticate(request);
        } catch (A2aAuthException ex) {
            SpringMvcSseBridge.writeRawJson(response, HttpStatus.valueOf(ex.statusCode()),
                    A2aJsonRpcCodec.toJson(Map.of("error", A2aRpcProtocol.messageOrDefault(ex, "Unauthorized"))));
            return null;
        }

        final A2aJsonRpcRequest rpcRequest;
        try {
            rpcRequest = A2aRpcProtocol.parseRequest(rawBody);
        } catch (A2aException ex) {
            SpringMvcSseBridge.writeRawJson(response, HttpStatus.OK,
                    A2aJsonRpcCodec.writeErrorResponse(NullNode.getInstance(), ex.toJsonRpcError()));
            return null;
        }

        String rpcMethod = rpcRequest.method();
        if (A2aJsonRpcCodec.METHOD_MESSAGE_SEND.equals(rpcMethod)) {
            handleMessageSend(request, response, rpcRequest, principal);
            return null;
        }
        if (A2aJsonRpcCodec.METHOD_MESSAGE_STREAM.equals(rpcMethod)) {
            return handleMessageStream(request, response, rpcRequest, principal);
        }
        if (A2aJsonRpcCodec.METHOD_TASKS_GET.equals(rpcMethod)) {
            handleTasksGet(response, rpcRequest, principal);
            return null;
        }
        if (A2aJsonRpcCodec.METHOD_TASKS_CANCEL.equals(rpcMethod)) {
            handleTasksCancel(response, rpcRequest, principal);
            return null;
        }

        SpringMvcSseBridge.writeRawJson(response, HttpStatus.OK,
                A2aJsonRpcCodec.writeErrorResponse(rpcRequest.id(), A2aJsonRpcError.methodNotFound(rpcMethod)));
        return null;
    }

    private void handleMessageSend(
            HttpServletRequest request,
            HttpServletResponse response,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) throws IOException {
        try {
            A2aSendParams params = A2aRpcProtocol.parseSendParams(rpcRequest.params());
            RunOptions runOptions = resolveRunOptions(request, params, principal);
            A2aTask task = runner.sendMessage(params, principal, runOptions, AbortSignal.none());
            SpringMvcSseBridge.writeRawJson(
                    response, HttpStatus.OK, A2aJsonRpcCodec.writeSuccessResponse(rpcRequest.id(), task));
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_MESSAGE_SEND, ex);
            writeMappedRpcError(response, rpcRequest.id(), ex);
        }
    }

    private SseEmitter handleMessageStream(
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

        HuskyExecutors.startThread("openhusky-mvc-a2a-" + threadLabel, () -> {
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

        return bridge.awaitStartupOutcome(response, true, prefix ->
                SpringMvcSseBridge.EarlyJsonResponse.fromJson(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        A2aJsonRpcCodec.writeErrorResponse(
                                rpcRequest.id(),
                                A2aJsonRpcError.internalError(prefix + " A2A stream"))));
    }

    private void handleTasksGet(
            HttpServletResponse response,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) throws IOException {
        try {
            A2aRpcProtocol.TasksGetParams params = A2aRpcProtocol.parseTasksGetParams(rpcRequest.params());
            A2aTask task = runner.getTask(params.taskId(), params.historyLength(), principal);
            SpringMvcSseBridge.writeRawJson(
                    response, HttpStatus.OK, A2aJsonRpcCodec.writeSuccessResponse(rpcRequest.id(), task));
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_TASKS_GET, ex);
            writeMappedRpcError(response, rpcRequest.id(), ex);
        }
    }

    private void handleTasksCancel(
            HttpServletResponse response,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) throws IOException {
        try {
            A2aRpcProtocol.TasksCancelParams params = A2aRpcProtocol.parseTasksCancelParams(rpcRequest.params());
            A2aTask task = runner.cancelTask(params.taskId(), principal, params.reason());
            SpringMvcSseBridge.writeRawJson(
                    response, HttpStatus.OK, A2aJsonRpcCodec.writeSuccessResponse(rpcRequest.id(), task));
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_TASKS_CANCEL, ex);
            writeMappedRpcError(response, rpcRequest.id(), ex);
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

    private AgentCard resolveAgentCardForRequest(HttpServletRequest request) {
        AgentCard card = runner.agentCard();
        String advertisedUrl = card.url();
        boolean isBlank = advertisedUrl == null || advertisedUrl.isBlank();
        boolean isRelative = !isBlank && advertisedUrl.startsWith("/");
        if (!isBlank && !isRelative) {
            return card;
        }
        String path = isRelative ? advertisedUrl : rpcPath;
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
