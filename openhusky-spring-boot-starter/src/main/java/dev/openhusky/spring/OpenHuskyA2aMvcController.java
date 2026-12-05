package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.codec.A2aJsonRpcError;
import dev.openhusky.a2a.codec.A2aJsonRpcRequest;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.model.AgentInterface;
import dev.openhusky.a2a.server.A2aAuthException;
import dev.openhusky.a2a.server.A2aJdkHttpHandler;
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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thin Spring MVC {@link RestController} exposing the A2A AgentCard discovery endpoints
 * ({@code GET /.well-known/agent-card.json}, {@code GET /.well-known/agent.json}) and
 * JSON-RPC 2.0 + SSE endpoint ({@code POST ${openhusky.a2a.rpc-path:/a2a}}) backed by
 * {@link A2aTaskRunner}, virtual-thread dispatch via {@link HuskyExecutors},
 * {@link ReentrantLock}-guarded {@link SseEmitter} writes/heartbeats, and fail-closed
 * authentication via {@link SpringA2aPrincipalResolver}.
 */
@RestController
public class OpenHuskyA2aMvcController {

    private static final Logger log = LoggerFactory.getLogger(OpenHuskyA2aMvcController.class);
    private static final ScheduledExecutorService HEARTBEAT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "openhusky-spring-a2a-heartbeat");
                thread.setDaemon(true);
                return thread;
            });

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
        this.rpcPath = normalizePath(a2a.getRpcPath());
        this.publicAgentCard = a2a.isPublicAgentCard();
        this.allowAnonymous = a2a.isAllowAnonymous();
        this.heartbeatInterval = a2a.getHeartbeatInterval();
        Duration timeout = a2a.getSseTimeout();
        this.sseTimeoutMillis = (timeout != null && timeout.toMillis() > 0L) ? timeout.toMillis() : 0L;
    }

    @GetMapping(
            path = {
                    A2aJdkHttpHandler.WELL_KNOWN_AGENT_CARD_PATH,
                    A2aJdkHttpHandler.WELL_KNOWN_LEGACY_AGENT_CARD_PATH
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
                        .body(A2aJsonRpcCodec.toJson(Map.of("error", messageOrDefault(ex, "Unauthorized"))));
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
            writeRawJson(response, HttpStatus.valueOf(ex.statusCode()),
                    A2aJsonRpcCodec.toJson(Map.of("error", messageOrDefault(ex, "Unauthorized"))));
            return null;
        }

        final A2aJsonRpcRequest rpcRequest;
        try {
            rpcRequest = A2aJsonRpcCodec.parseRequest(rawBody);
        } catch (A2aException ex) {
            writeRawJson(response, HttpStatus.OK,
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

        writeRawJson(response, HttpStatus.OK,
                A2aJsonRpcCodec.writeErrorResponse(rpcRequest.id(), A2aJsonRpcError.methodNotFound(rpcMethod)));
        return null;
    }

    private void handleMessageSend(
            HttpServletRequest request,
            HttpServletResponse response,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) throws IOException {
        final A2aSendParams params;
        final RunOptions runOptions;
        try {
            params = parseSendParams(rpcRequest.params());
            runOptions = resolveRunOptions(request, params, principal);
        } catch (SessionAccessDeniedException ex) {
            writeRpcError(response, HttpStatus.FORBIDDEN, rpcRequest.id(),
                    A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
            return;
        } catch (A2aAuthException ex) {
            writeRpcError(response, HttpStatus.valueOf(ex.statusCode()), rpcRequest.id(),
                    A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Unauthorized")));
            return;
        } catch (A2aException ex) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(), ex.toJsonRpcError());
            return;
        } catch (IllegalArgumentException ex) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(),
                    A2aJsonRpcError.invalidParams(messageOrDefault(ex, "Invalid params")));
            return;
        }

        try {
            A2aTask task = runner.sendMessage(params, principal, runOptions, AbortSignal.none());
            writeRawJson(response, HttpStatus.OK, A2aJsonRpcCodec.writeSuccessResponse(rpcRequest.id(), task));
        } catch (SessionAccessDeniedException ex) {
            writeRpcError(response, HttpStatus.FORBIDDEN, rpcRequest.id(),
                    A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
        } catch (A2aException ex) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(), ex.toJsonRpcError());
        } catch (Exception ex) {
            log.debug("A2A message/send failed: {}", ex.getMessage(), ex);
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(),
                    A2aJsonRpcError.internalError(messageOrDefault(ex, "Internal error")));
        }
    }

    private SseEmitter handleMessageStream(
            HttpServletRequest request,
            HttpServletResponse response,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) throws IOException {
        if (runner.agentCard().capabilities() != null && !runner.agentCard().capabilities().streaming()) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(),
                    A2aJsonRpcError.unsupportedOperation(
                            "Streaming is disabled on agent '" + runner.agentCard().name() + "'"));
            return null;
        }

        final A2aSendParams params;
        final RunOptions runOptions;
        try {
            params = parseSendParams(rpcRequest.params());
            runOptions = resolveRunOptions(request, params, principal);
        } catch (SessionAccessDeniedException ex) {
            writeRpcError(response, HttpStatus.FORBIDDEN, rpcRequest.id(),
                    A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
            return null;
        } catch (A2aAuthException ex) {
            writeRpcError(response, HttpStatus.valueOf(ex.statusCode()), rpcRequest.id(),
                    A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Unauthorized")));
            return null;
        } catch (A2aException ex) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(), ex.toJsonRpcError());
            return null;
        } catch (IllegalArgumentException ex) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(),
                    A2aJsonRpcError.invalidParams(messageOrDefault(ex, "Invalid params")));
            return null;
        }

        CompletableFuture<EarlyJsonResponse> startupOutcome = new CompletableFuture<>();
        MvcA2aSseBridge bridge = new MvcA2aSseBridge(rpcRequest.id(), sseTimeoutMillis, startupOutcome);
        bridge.startHeartbeat();

        String threadLabel = (params.message().taskId() != null && !params.message().taskId().isBlank())
                ? params.message().taskId()
                : (params.message().contextId() != null && !params.message().contextId().isBlank()
                        ? params.message().contextId()
                        : "stream");

        HuskyExecutors.startThread("openhusky-mvc-a2a-" + threadLabel, () -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                runner.streamMessage(params, principal, runOptions, controller.signal(), bridge::sendEvent);
            } catch (SessionAccessDeniedException ex) {
                log.debug("A2A stream access denied: {}", ex.getMessage(), ex);
                A2aJsonRpcError err = A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden"));
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.rpcError(HttpStatus.FORBIDDEN, rpcRequest.id(), err));
                    return;
                }
                bridge.sendError(err);
            } catch (A2aException ex) {
                log.debug("A2A stream error: {}", ex.getMessage(), ex);
                A2aJsonRpcError err = ex.toJsonRpcError();
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.rpcError(HttpStatus.OK, rpcRequest.id(), err));
                    return;
                }
                bridge.sendError(err);
            } catch (Exception ex) {
                log.debug("A2A stream failed: {}", ex.getMessage(), ex);
                A2aJsonRpcError err = A2aJsonRpcError.internalError(messageOrDefault(ex, "Internal error"));
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.rpcError(HttpStatus.OK, rpcRequest.id(), err));
                    return;
                }
                bridge.sendError(err);
            } finally {
                bridge.finish();
            }
        });

        return awaitStartupOutcome(response, bridge, startupOutcome);
    }

    private void handleTasksGet(
            HttpServletResponse response,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) throws IOException {
        JsonNode paramsNode = rpcRequest.params();
        if (paramsNode == null || !paramsNode.isObject()) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(),
                    A2aJsonRpcError.invalidParams("Field 'params' is required"));
            return;
        }
        String taskId = textOrNull(paramsNode, "id");
        if (taskId == null || taskId.isBlank()) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(),
                    A2aJsonRpcError.invalidParams("Field 'id' is required"));
            return;
        }
        Integer historyLength = null;
        if (paramsNode.has("historyLength") && !paramsNode.get("historyLength").isNull()) {
            if (!paramsNode.get("historyLength").isIntegralNumber()) {
                writeRpcError(response, HttpStatus.OK, rpcRequest.id(),
                        A2aJsonRpcError.invalidParams("Field 'historyLength' must be an integer"));
                return;
            }
            historyLength = paramsNode.get("historyLength").asInt();
        }

        try {
            A2aTask task = runner.getTask(taskId, historyLength, principal);
            writeRawJson(response, HttpStatus.OK, A2aJsonRpcCodec.writeSuccessResponse(rpcRequest.id(), task));
        } catch (SessionAccessDeniedException ex) {
            writeRpcError(response, HttpStatus.FORBIDDEN, rpcRequest.id(),
                    A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
        } catch (A2aException ex) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(), ex.toJsonRpcError());
        }
    }

    private void handleTasksCancel(
            HttpServletResponse response,
            A2aJsonRpcRequest rpcRequest,
            Principal principal
    ) throws IOException {
        JsonNode paramsNode = rpcRequest.params();
        if (paramsNode == null || !paramsNode.isObject()) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(),
                    A2aJsonRpcError.invalidParams("Field 'params' is required"));
            return;
        }
        String taskId = textOrNull(paramsNode, "id");
        if (taskId == null || taskId.isBlank()) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(),
                    A2aJsonRpcError.invalidParams("Field 'id' is required"));
            return;
        }
        String reason = textOrNull(paramsNode, "reason");
        if ((reason == null || reason.isBlank()) && paramsNode.has("metadata") && paramsNode.get("metadata").isObject()) {
            reason = textOrNull(paramsNode.get("metadata"), "reason");
        }

        try {
            A2aTask task = runner.cancelTask(taskId, principal, reason);
            writeRawJson(response, HttpStatus.OK, A2aJsonRpcCodec.writeSuccessResponse(rpcRequest.id(), task));
        } catch (SessionAccessDeniedException ex) {
            writeRpcError(response, HttpStatus.FORBIDDEN, rpcRequest.id(),
                    A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
        } catch (A2aException ex) {
            writeRpcError(response, HttpStatus.OK, rpcRequest.id(), ex.toJsonRpcError());
        }
    }

    private SseEmitter awaitStartupOutcome(
            HttpServletResponse response,
            MvcA2aSseBridge bridge,
            CompletableFuture<EarlyJsonResponse> startupOutcome
    ) throws IOException {
        try {
            EarlyJsonResponse early = startupOutcome.get();
            if (early != null) {
                writeRawJson(response, early.status(), early.rawJson());
                return null;
            }
            response.setHeader("X-Accel-Buffering", "no");
            response.setHeader("Cache-Control", "no-cache");
            return bridge.emitter();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            bridge.cancelHeartbeat();
            bridge.signalController().abort("Servlet thread interrupted");
            writeRpcError(response, HttpStatus.INTERNAL_SERVER_ERROR, bridge.requestId(),
                    A2aJsonRpcError.internalError("Interrupted while starting A2A stream"));
            return null;
        } catch (ExecutionException e) {
            bridge.cancelHeartbeat();
            bridge.signalController().abort("Startup failure");
            writeRpcError(response, HttpStatus.INTERNAL_SERVER_ERROR, bridge.requestId(),
                    A2aJsonRpcError.internalError("Failed to start A2A stream"));
            return null;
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

    private A2aSendParams parseSendParams(JsonNode paramsNode) {
        if (paramsNode == null || !paramsNode.isObject()) {
            throw A2aException.invalidParams("Field 'params' must be a JSON object");
        }
        if (!paramsNode.has("message") || !paramsNode.get("message").isObject()) {
            throw A2aException.invalidParams("Field 'params.message' is required");
        }
        return A2aJsonRpcCodec.treeToValue(paramsNode, A2aSendParams.class);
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

    private final class MvcA2aSseBridge {
        private final JsonNode requestId;
        private final CompletableFuture<EarlyJsonResponse> startupOutcome;
        private final SseEmitter emitter;
        private final ReentrantLock writeLock = new ReentrantLock();
        private final AtomicBoolean firstEventSeen = new AtomicBoolean(false);
        private final AtomicBoolean streamBroken = new AtomicBoolean(false);
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
        private final AbortSignal.Controller signalController = AbortSignal.create();

        MvcA2aSseBridge(
                JsonNode requestId,
                long timeoutMillis,
                CompletableFuture<EarlyJsonResponse> startupOutcome
        ) {
            this.requestId = requestId;
            this.startupOutcome = startupOutcome;
            this.emitter = new SseEmitter(timeoutMillis);

            this.emitter.onTimeout(() -> handleDisconnect("A2A SSE timeout"));
            this.emitter.onError(ex -> handleDisconnect("A2A SSE client disconnected: " + messageOrDefault(ex, "error")));
            this.emitter.onCompletion(() -> {
                writeLock.lock();
                try {
                    completed.set(true);
                    cancelHeartbeat();
                } finally {
                    writeLock.unlock();
                }
            });
        }

        JsonNode requestId() {
            return requestId;
        }

        SseEmitter emitter() {
            return emitter;
        }

        AbortSignal.Controller signalController() {
            return signalController;
        }

        boolean firstEventSeen() {
            return firstEventSeen.get();
        }

        void sendEvent(A2aStreamEvent event) {
            if (streamBroken.get()) {
                return;
            }
            sendJsonPayload(A2aJsonRpcCodec.writeSuccessResponse(requestId, event));
        }

        void sendError(A2aJsonRpcError error) {
            if (streamBroken.get()) {
                return;
            }
            sendJsonPayload(A2aJsonRpcCodec.writeErrorResponse(requestId, error));
        }

        private void sendJsonPayload(String jsonPayload) {
            writeLock.lock();
            try {
                if (streamBroken.get() || completed.get()) {
                    return;
                }
                emitter.send(SseEmitter.event().data(jsonPayload));
                firstEventSeen.set(true);
                startupOutcome.complete(null);
            } catch (IOException | IllegalStateException ioe) {
                firstEventSeen.set(true);
                startupOutcome.complete(null);
                handleDisconnect("Client disconnected: " + ioe.getMessage());
            } finally {
                writeLock.unlock();
            }
        }

        void startHeartbeat() {
            if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
                return;
            }
            long intervalNanos = heartbeatInterval.toNanos();
            ScheduledFuture<?> future = HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
                if (streamBroken.get() || completed.get()) {
                    cancelHeartbeat();
                    return;
                }
                if (!writeLock.tryLock()) {
                    return;
                }
                try {
                    if (streamBroken.get() || completed.get() || !firstEventSeen.get()) {
                        return;
                    }
                    emitter.send(SseEmitter.event().comment("keepalive"));
                } catch (IOException | IllegalStateException ioe) {
                    handleDisconnect("Heartbeat failed: " + ioe.getMessage());
                } finally {
                    writeLock.unlock();
                }
            }, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
            heartbeatFutureRef.set(future);
            if (streamBroken.get() || completed.get()) {
                cancelHeartbeat();
            }
        }

        void cancelHeartbeat() {
            ScheduledFuture<?> future = heartbeatFutureRef.getAndSet(null);
            if (future != null) {
                future.cancel(false);
            }
        }

        private void handleDisconnect(String reason) {
            streamBroken.set(true);
            cancelHeartbeat();
            signalController.abort(reason);
        }

        void finish() {
            writeLock.lock();
            try {
                completed.set(true);
                cancelHeartbeat();
            } finally {
                writeLock.unlock();
            }
            if (!startupOutcome.isDone()) {
                startupOutcome.complete(null);
            }
            if (startupOutcome.getNow(null) == null) {
                emitter.complete();
            }
        }
    }

    private record EarlyJsonResponse(HttpStatus status, String rawJson) {
        static EarlyJsonResponse rpcError(HttpStatus status, JsonNode id, A2aJsonRpcError error) {
            return new EarlyJsonResponse(status, A2aJsonRpcCodec.writeErrorResponse(id, error));
        }
    }

    private static void writeRpcError(
            HttpServletResponse response,
            HttpStatus status,
            JsonNode id,
            A2aJsonRpcError error
    ) throws IOException {
        writeRawJson(response, status, A2aJsonRpcCodec.writeErrorResponse(id, error));
    }

    private static void writeRawJson(
            HttpServletResponse response,
            HttpStatus status,
            String json
    ) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        response.getOutputStream().write(bytes);
        response.flushBuffer();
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

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return A2aJdkHttpHandler.DEFAULT_RPC_PATH;
        }
        String trimmed = path.trim();
        if (!trimmed.startsWith("/")) {
            trimmed = "/" + trimmed;
        }
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    private static String messageOrDefault(Throwable ex, String fallback) {
        if (ex == null) {
            return fallback;
        }
        String msg = ex.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }
}
