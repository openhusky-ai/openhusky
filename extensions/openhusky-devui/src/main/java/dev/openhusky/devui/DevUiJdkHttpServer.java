package dev.openhusky.devui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiHttpPrincipalResolver;
import dev.openhusky.agui.AgUiHttpProtocol;
import dev.openhusky.agui.AgUiRunInput;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Pure JDK {@link HttpServer} hosting for {@link OpenHuskyDevUi} using {@code com.sun.net.httpserver}
 * and {@link HuskyExecutors} virtual/daemon threads with zero Servlet/Netty dependencies.
 */
final class DevUiJdkHttpServer {

    private static final Logger log = LoggerFactory.getLogger(DevUiJdkHttpServer.class);
    private static final int DEFAULT_MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024;
    private static final byte[] HEARTBEAT_FRAME = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);

    private static final ScheduledExecutorService HEARTBEAT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "openhusky-devui-sse-heartbeat");
                t.setDaemon(true);
                return t;
            });

    private static final ExecutorService HEARTBEAT_WRITER =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-devui-sse-hb-writer-");

    private final HttpServer server;
    private final ExecutorService httpExecutor;
    private final String host;
    private final int port;
    private final String basePath;

    DevUiJdkHttpServer(
            String host,
            int port,
            String basePath,
            DevUiApiService apiService,
            DevUiStaticAssets staticAssets,
            AgUiHttpPrincipalResolver principalResolver,
            Duration heartbeatInterval
    ) throws IOException {
        this.host = host;
        this.basePath = basePath;
        this.server = HttpServer.create(new InetSocketAddress(host, port), 0);
        this.port = this.server.getAddress().getPort();
        this.httpExecutor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-devui-http-");
        this.server.setExecutor(this.httpExecutor);

        String contextPath = basePath.isEmpty() ? "/" : basePath;
        this.server.createContext(contextPath, new RouterHandler(
                basePath,
                apiService,
                staticAssets,
                principalResolver,
                heartbeatInterval != null ? heartbeatInterval : Duration.ofSeconds(15)
        ));
    }

    void start() {
        server.start();
    }

    int port() {
        return port;
    }

    String host() {
        return host;
    }

    void stop() {
        try {
            server.stop(0);
        } finally {
            HuskyExecutors.close(httpExecutor);
        }
    }

    private record AuthOutcome(boolean ok, Principal principal) {}

    private static final class RouterHandler implements HttpHandler {

        private final String basePath;
        private final DevUiApiService apiService;
        private final DevUiStaticAssets staticAssets;
        private final AgUiHttpPrincipalResolver principalResolver;
        private final Duration heartbeatInterval;

        RouterHandler(
                String basePath,
                DevUiApiService apiService,
                DevUiStaticAssets staticAssets,
                AgUiHttpPrincipalResolver principalResolver,
                Duration heartbeatInterval
        ) {
            this.basePath = basePath;
            this.apiService = apiService;
            this.staticAssets = staticAssets;
            this.principalResolver = principalResolver;
            this.heartbeatInterval = heartbeatInterval;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            String fullPath = exchange.getRequestURI().getRawPath();
            if (fullPath == null) {
                fullPath = "/";
            }

            if (!basePath.isEmpty() && fullPath.equals(basePath)) {
                String location = fullPath + "/";
                String query = exchange.getRequestURI().getRawQuery();
                if (query != null && !query.isEmpty()) {
                    location += "?" + query;
                }
                exchange.getResponseHeaders().set("Location", location);
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }

            String relPath = toRelativePath(fullPath, basePath);

            AuthOutcome auth = authenticate(exchange);
            if (!auth.ok()) {
                return;
            }
            Principal principal = auth.principal();

            try {
                if ("/api/meta".equals(relPath)) {
                    if (!"GET".equals(method)) {
                        sendMethodNotAllowed(exchange, method, "GET");
                        return;
                    }
                    sendJson(exchange, 200, apiService.getMeta());
                    return;
                }

                if (relPath.startsWith("/api/agents/")) {
                    handleAgentRoute(exchange, method, relPath, principal);
                    return;
                }

                if (relPath.startsWith("/api/")) {
                    sendError(exchange, 404, "Not Found: " + relPath);
                    return;
                }

                if (!"GET".equals(method) && !"HEAD".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "GET, HEAD");
                    return;
                }
                serveStatic(exchange, method, relPath);
            } catch (RuntimeException ex) {
                handleException(exchange, ex);
            }
        }

        private void handleAgentRoute(
                HttpExchange exchange,
                String method,
                String relPath,
                Principal principal
        ) throws IOException {
            // /api/agents/{agent}/...
            String rest = relPath.substring("/api/agents/".length());
            int slash = rest.indexOf('/');
            if (slash <= 0) {
                sendError(exchange, 404, "Not Found: " + relPath);
                return;
            }
            String agentName = urlDecode(rest.substring(0, slash));
            String sub = rest.substring(slash);

            if ("/sessions".equals(sub)) {
                if ("GET".equals(method)) {
                    Map<String, String> query = parseQueryParams(exchange.getRequestURI().getRawQuery());
                    String q = query.get("q");
                    int limit = parseInt(query.get("limit"), 50);
                    int offset = parseInt(query.get("offset"), 0);
                    sendJson(exchange, 200, apiService.listSessions(agentName, principal, q, limit, offset));
                    return;
                }
                if ("POST".equals(method)) {
                    String rawBody = readRequestBodyUtf8(exchange);
                    if (rawBody == null) return;
                    String title = null;
                    if (!rawBody.isBlank()) {
                        JsonNode node = AgUiHttpProtocol.parseJsonObject(rawBody);
                        if (node.has("title") && node.get("title").isTextual()) {
                            title = node.get("title").asText();
                        }
                    }
                    sendJson(exchange, 201, apiService.createSession(agentName, principal, title));
                    return;
                }
                sendMethodNotAllowed(exchange, method, "GET, POST");
                return;
            }

            if ("/agui/run".equals(sub)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "POST");
                    return;
                }
                apiService.requireWritable("aguiRun");
                DevUiApiService.AgentRegistration reg = apiService.requireAgent(agentName);
                handleAgUiRun(exchange, reg.runner(), principal);
                return;
            }

            if ("/agui/steer".equals(sub)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "POST");
                    return;
                }
                apiService.requireWritable("aguiSteer");
                DevUiApiService.AgentRegistration reg = apiService.requireAgent(agentName);
                String body = readRequestBodyUtf8(exchange);
                if (body == null) return;
                AgUiHttpProtocol.SteerRequest req = AgUiHttpProtocol.parseSteerRequest(
                        AgUiHttpProtocol.parseJsonObject(body));
                boolean accepted = reg.runner().steer(req.threadId(), principal, req.instruction());
                sendJson(exchange, 200, Map.of("accepted", accepted));
                return;
            }

            if ("/agui/follow-up".equals(sub)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "POST");
                    return;
                }
                apiService.requireWritable("aguiFollowUp");
                DevUiApiService.AgentRegistration reg = apiService.requireAgent(agentName);
                String body = readRequestBodyUtf8(exchange);
                if (body == null) return;
                AgUiHttpProtocol.FollowUpRequest req = AgUiHttpProtocol.parseFollowUpRequest(
                        AgUiHttpProtocol.parseJsonObject(body));
                boolean accepted = reg.runner().followUp(req.threadId(), principal, req.message());
                sendJson(exchange, 202, AgUiHttpProtocol.buildFollowUpPayload(req.threadId(), accepted));
                return;
            }

            if ("/agui/abort".equals(sub)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "POST");
                    return;
                }
                apiService.requireWritable("aguiAbort");
                DevUiApiService.AgentRegistration reg = apiService.requireAgent(agentName);
                String body = readRequestBodyUtf8(exchange);
                if (body == null) return;
                AgUiHttpProtocol.AbortRequest req = AgUiHttpProtocol.parseAbortRequest(
                        AgUiHttpProtocol.parseJsonObject(body));
                boolean aborted = reg.runner().abort(req.threadId(), req.runId(), principal, req.reason());
                sendJson(exchange, 200, Map.of("aborted", aborted));
                return;
            }

            if (sub.startsWith("/sessions/")) {
                handleSessionRoute(exchange, method, agentName, sub.substring("/sessions/".length()), principal);
                return;
            }

            sendError(exchange, 404, "Not Found: " + relPath);
        }

        private void handleSessionRoute(
                HttpExchange exchange,
                String method,
                String agentName,
                String sessionRest,
                Principal principal
        ) throws IOException {
            int slash = sessionRest.indexOf('/');
            if (slash < 0) {
                String sessionId = urlDecode(sessionRest);
                if ("GET".equals(method)) {
                    sendJson(exchange, 200, apiService.getSessionDetail(agentName, sessionId, principal));
                    return;
                }
                if ("DELETE".equals(method)) {
                    boolean deleted = apiService.deleteSession(agentName, sessionId, principal);
                    sendJson(exchange, 200, Map.of("deleted", deleted, "sessionId", sessionId));
                    return;
                }
                sendMethodNotAllowed(exchange, method, "GET, DELETE");
                return;
            }

            String sessionId = urlDecode(sessionRest.substring(0, slash));
            String action = sessionRest.substring(slash);

            if ("/rewind".equals(action)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "POST");
                    return;
                }
                String body = readRequestBodyUtf8(exchange);
                if (body == null) return;
                JsonNode node = AgUiHttpProtocol.parseJsonObject(body);
                String entryId = node.has("entryId") && node.get("entryId").isTextual()
                        ? node.get("entryId").asText() : null;
                sendJson(exchange, 200, apiService.rewind(agentName, sessionId, principal, entryId));
                return;
            }

            if ("/fork".equals(action)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "POST");
                    return;
                }
                String body = readRequestBodyUtf8(exchange);
                if (body == null) return;
                JsonNode node = AgUiHttpProtocol.parseJsonObject(body);
                String fromEntryId = node.has("fromEntryId") && node.get("fromEntryId").isTextual()
                        ? node.get("fromEntryId").asText() : null;
                String title = node.has("title") && node.get("title").isTextual()
                        ? node.get("title").asText() : null;
                sendJson(exchange, 201, apiService.fork(agentName, sessionId, principal, fromEntryId, title));
                return;
            }

            if ("/compact".equals(action)) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "POST");
                    return;
                }
                sendJson(exchange, 200, apiService.compact(agentName, sessionId, principal));
                return;
            }

            if ("/export/evalset".equals(action)) {
                if (!"GET".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "GET");
                    return;
                }
                DevUiDtos.ExportPayload payload = apiService.exportEvalSet(agentName, sessionId, principal);
                sendExport(exchange, payload);
                return;
            }

            if ("/export/cassette".equals(action)) {
                if (!"GET".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "GET");
                    return;
                }
                DevUiDtos.ExportPayload payload = apiService.exportCassette(agentName, sessionId, principal);
                sendExport(exchange, payload);
                return;
            }

            if (action.startsWith("/approvals/")) {
                if (!"POST".equals(method)) {
                    sendMethodNotAllowed(exchange, method, "POST");
                    return;
                }
                String approvalId = urlDecode(action.substring("/approvals/".length()));
                if (approvalId.isBlank() || approvalId.indexOf('/') >= 0) {
                    sendError(exchange, 404, "Invalid approvalId");
                    return;
                }
                apiService.requireWritable("approve");
                DevUiApiService.AgentRegistration reg = apiService.requireAgent(agentName);
                handleApproval(exchange, reg.runner(), sessionId, approvalId, principal);
                return;
            }

            sendError(exchange, 404, "Not Found: /sessions/" + sessionRest);
        }

        private void handleAgUiRun(HttpExchange exchange, AgUiRunner runner, Principal principal) throws IOException {
            String body = readRequestBodyUtf8(exchange);
            if (body == null) return;
            AgUiRunInput input = AgUiRunInput.fromJson(body);
            if (input.extractLatestUserMessage().isEmpty()) {
                sendError(exchange, 400, "Request must contain at least one user message");
                return;
            }

            JdkSseWriter sse = new JdkSseWriter(exchange, heartbeatInterval);
            try (AbortSignal.Controller controller = AbortSignal.create()) {
                sse.startHeartbeat(controller);
                try {
                    RunResult result = runner.runSequenced(
                            input, principal, RunOptions.empty(), controller.signal(), sse.sink(controller));
                    if (result != null
                            && result.terminationReason() == RunTerminationReason.QUEUED
                            && !sse.headersSent()) {
                        ConcurrentRunPolicy policy = runner.runtime().concurrentRunPolicy();
                        Map<String, Object> payload = AgUiHttpProtocol.buildQueuedRunPayload(
                                input.effectiveThreadId(), policy);
                        sse.markCompleted();
                        sendJson(exchange, 202, payload);
                        return;
                    }
                } catch (Exception ex) {
                    AgUiHttpProtocol.HttpError mapped = AgUiHttpProtocol.mapException(ex);
                    if (mapped != null && !sse.headersSent()) {
                        sse.markCompleted();
                        sendHttpError(exchange, mapped);
                        return;
                    }
                    sse.emitRunErrorIfNeeded(controller, ex);
                } finally {
                    sse.markCompleted();
                }
            } finally {
                sse.close();
            }
        }

        private void handleApproval(
                HttpExchange exchange,
                AgUiRunner runner,
                String sessionId,
                String approvalId,
                Principal principal
        ) throws IOException {
            String body = readRequestBodyUtf8(exchange);
            if (body == null) return;
            JsonNode rawNode = AgUiHttpProtocol.parseJsonObject(body);
            ObjectNode patched = rawNode.deepCopy();
            if (!patched.has("approvalId") || patched.get("approvalId").asText("").isBlank()) {
                patched.put("approvalId", approvalId);
            }
            if (!patched.has("threadId") || patched.get("threadId").asText("").isBlank()) {
                patched.put("threadId", sessionId);
            }
            AgUiHttpProtocol.ApproveRequest req = AgUiHttpProtocol.parseApproveRequest(patched);

            // 1. Mode A: BLOCKING broker
            if (runner.approvalBroker() != null && runner.approvalBroker().hasPending(req.approvalId())) {
                boolean resolved = principal != null
                        ? runner.approve(req.approvalId(), req.decision(), principal)
                        : runner.approve(req.approvalId(), req.decision());
                sendJson(exchange, 200, Map.of("resolved", resolved));
                return;
            }

            // 2. Mode B: SUSPEND checkpoint
            boolean suspendMode = runner.runtime().approvalMode() == ApprovalMode.SUSPEND
                    || AgUiHttpProtocol.hasSuspendedApprovalRecord(runner, sessionId, req.approvalId());
            if (!suspendMode) {
                sendJson(exchange, 200, Map.of("resolved", false));
                return;
            }

            String accept = exchange.getRequestHeaders().getFirst("Accept");
            if (AgUiHttpProtocol.wantsJsonOnly(accept)) {
                try (AbortSignal.Controller controller = AbortSignal.create()) {
                    RunResult result = runner.resumeApprovalSequenced(
                            sessionId, req.approvalId(), req.decision(), principal,
                            RunOptions.empty(), controller.signal(), ignored -> {});
                    sendJson(exchange, 200, AgUiHttpProtocol.buildSuspendApprovePayload(sessionId, result));
                }
                return;
            }

            JdkSseWriter sse = new JdkSseWriter(exchange, heartbeatInterval);
            try (AbortSignal.Controller controller = AbortSignal.create()) {
                sse.startHeartbeat(controller);
                try {
                    runner.resumeApprovalSequenced(
                            sessionId, req.approvalId(), req.decision(), principal,
                            RunOptions.empty(), controller.signal(), sse.sink(controller));
                } catch (Exception ex) {
                    AgUiHttpProtocol.HttpError mapped = AgUiHttpProtocol.mapException(ex);
                    if (mapped != null && !sse.headersSent()) {
                        sse.markCompleted();
                        sendHttpError(exchange, mapped);
                        return;
                    }
                    sse.emitRunErrorIfNeeded(controller, ex);
                } finally {
                    sse.markCompleted();
                }
            } finally {
                sse.close();
            }
        }

        private void serveStatic(HttpExchange exchange, String method, String relPath) throws IOException {
            Optional<DevUiStaticAssets.StaticAsset> assetOpt;
            try {
                assetOpt = staticAssets.load(relPath);
            } catch (IllegalArgumentException ex) {
                sendError(exchange, 400, ex.getMessage());
                return;
            }
            if (assetOpt.isEmpty()) {
                sendError(exchange, 404, "Not Found: " + relPath);
                return;
            }
            DevUiStaticAssets.StaticAsset asset = assetOpt.get();
            exchange.getResponseHeaders().set("Content-Type", asset.contentType());
            exchange.getResponseHeaders().set("Cache-Control",
                    asset.cacheable() ? "public, max-age=3600" : "no-cache");
            if ("HEAD".equals(method)) {
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(asset.bytes().length));
                exchange.sendResponseHeaders(200, -1);
            } else {
                exchange.sendResponseHeaders(200, asset.bytes().length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(asset.bytes());
                }
            }
            exchange.close();
        }

        private AuthOutcome authenticate(HttpExchange exchange) throws IOException {
            if (principalResolver == null) {
                return new AuthOutcome(true, Principal.anonymous());
            }
            try {
                Principal resolved = principalResolver.resolve(exchange);
                if (resolved == null) {
                    sendError(exchange, 401, "Unauthorized");
                    return new AuthOutcome(false, null);
                }
                return new AuthOutcome(true, resolved);
            } catch (AgUiAuthException ex) {
                sendError(exchange, ex.statusCode(), ex.getMessage() != null ? ex.getMessage() : "Unauthorized");
                return new AuthOutcome(false, null);
            }
        }

        private void handleException(HttpExchange exchange, RuntimeException ex) throws IOException {
            if (ex instanceof DevUiExceptions.DevUiNotFoundException) {
                sendError(exchange, 404, ex.getMessage());
                return;
            }
            if (ex instanceof DevUiExceptions.DevUiReadOnlyException) {
                sendError(exchange, 403, ex.getMessage());
                return;
            }
            if (ex instanceof DevUiExceptions.DevUiCapabilityUnavailableException) {
                sendError(exchange, 501, ex.getMessage());
                return;
            }
            AgUiHttpProtocol.HttpError mapped = AgUiHttpProtocol.mapException(ex);
            if (mapped != null) {
                sendHttpError(exchange, mapped);
                return;
            }
            log.warn("Unhandled DevUI request error: {}", ex.getMessage(), ex);
            sendError(exchange, 500, ex.getMessage() != null ? ex.getMessage() : "Internal Server Error");
        }

        private String readRequestBodyUtf8(HttpExchange exchange) throws IOException {
            String lenHeader = exchange.getRequestHeaders().getFirst("Content-Length");
            if (lenHeader != null) {
                try {
                    long declared = Long.parseLong(lenHeader.trim());
                    if (declared > DEFAULT_MAX_REQUEST_BODY_BYTES) {
                        sendError(exchange, 413, "Request body exceeds maximum size");
                        return null;
                    }
                } catch (NumberFormatException ignored) {}
            }
            byte[] bytes = exchange.getRequestBody().readNBytes(DEFAULT_MAX_REQUEST_BODY_BYTES + 1);
            if (bytes.length > DEFAULT_MAX_REQUEST_BODY_BYTES) {
                sendError(exchange, 413, "Request body exceeds maximum size");
                return null;
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static final class JdkSseWriter implements AutoCloseable {
        private final HttpExchange exchange;
        private final Duration heartbeatInterval;
        private final ReentrantLock writeLock = new ReentrantLock();
        private final AtomicBoolean headersSent = new AtomicBoolean(false);
        private final AtomicBoolean runErrorEmitted = new AtomicBoolean(false);
        private final AtomicBoolean streamBroken = new AtomicBoolean(false);
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final AtomicBoolean heartbeatInFlight = new AtomicBoolean(false);
        private final AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
        private final AtomicReference<ScheduledFuture<?>> heartbeatFuture = new AtomicReference<>();
        private final AtomicReference<OutputStream> outRef = new AtomicReference<>();

        JdkSseWriter(HttpExchange exchange, Duration heartbeatInterval) {
            this.exchange = exchange;
            this.heartbeatInterval = heartbeatInterval;
        }

        boolean headersSent() {
            return headersSent.get();
        }

        Consumer<EventStreamLog.SequencedEvent> sink(AbortSignal.Controller controller) {
            return se -> {
                if (streamBroken.get()) {
                    return;
                }
                if (se.event() instanceof AgUiEvent.RunError) {
                    runErrorEmitted.set(true);
                }
                byte[] bytes = AgUiSseCodec.encodeSseFrame(se.sequenceId(), se.event())
                        .getBytes(StandardCharsets.UTF_8);
                writeLock.lock();
                try {
                    if (streamBroken.get()) {
                        return;
                    }
                    if (headersSent.compareAndSet(false, true)) {
                        commitHeaders();
                    }
                    OutputStream out = outRef.get();
                    out.write(bytes);
                    out.flush();
                    lastActivityNanos.lazySet(System.nanoTime());
                } catch (IOException ioe) {
                    streamBroken.set(true);
                    cancelHeartbeat();
                    controller.abort("DevUI SSE client disconnected: " + ioe.getMessage());
                } finally {
                    writeLock.unlock();
                }
            };
        }

        void startHeartbeat(AbortSignal.Controller controller) {
            if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
                return;
            }
            long periodNanos = heartbeatInterval.toNanos();
            ScheduledFuture<?> future = HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
                if (completed.get() || streamBroken.get() || !headersSent.get()) {
                    return;
                }
                if (System.nanoTime() - lastActivityNanos.get() < periodNanos) {
                    return;
                }
                if (!heartbeatInFlight.compareAndSet(false, true)) {
                    return;
                }
                HEARTBEAT_WRITER.execute(() -> {
                    try {
                        writeLock.lock();
                        try {
                            if (completed.get() || streamBroken.get() || !headersSent.get()) {
                                return;
                            }
                            if (System.nanoTime() - lastActivityNanos.get() < periodNanos) {
                                return;
                            }
                            OutputStream out = outRef.get();
                            if (out != null) {
                                out.write(HEARTBEAT_FRAME);
                                out.flush();
                                lastActivityNanos.lazySet(System.nanoTime());
                            }
                        } catch (IOException ioe) {
                            streamBroken.set(true);
                            cancelHeartbeat();
                            controller.abort("DevUI SSE heartbeat failed: " + ioe.getMessage());
                        } finally {
                            writeLock.unlock();
                        }
                    } finally {
                        heartbeatInFlight.set(false);
                    }
                });
            }, periodNanos, periodNanos, TimeUnit.NANOSECONDS);
            heartbeatFuture.set(future);
        }

        void emitRunErrorIfNeeded(AbortSignal.Controller controller, Exception ex) {
            if (streamBroken.get() || runErrorEmitted.get()) {
                return;
            }
            AgUiEvent.RunError errorEvent = new AgUiEvent.RunError(
                    AgUiHttpProtocol.messageOrDefault(ex, "Run failed"),
                    ex.getClass().getName(),
                    System.currentTimeMillis(),
                    Map.of()
            );
            byte[] bytes = AgUiSseCodec.encodeSseFrame(errorEvent).getBytes(StandardCharsets.UTF_8);
            writeLock.lock();
            try {
                if (streamBroken.get()) {
                    return;
                }
                if (headersSent.compareAndSet(false, true)) {
                    commitHeaders();
                }
                OutputStream out = outRef.get();
                if (out != null) {
                    out.write(bytes);
                    out.flush();
                }
                runErrorEmitted.set(true);
            } catch (IOException ioe) {
                streamBroken.set(true);
                controller.abort("DevUI SSE write error: " + ioe.getMessage());
            } finally {
                writeLock.unlock();
            }
        }

        void markCompleted() {
            completed.set(true);
            cancelHeartbeat();
        }

        @Override
        public void close() {
            markCompleted();
            writeLock.lock();
            try {
                OutputStream out = outRef.getAndSet(null);
                if (out != null) {
                    try {
                        out.close();
                    } catch (IOException ignored) {}
                }
            } finally {
                writeLock.unlock();
                exchange.close();
            }
        }

        private void commitHeaders() throws IOException {
            Headers headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "text/event-stream; charset=utf-8");
            headers.set("Cache-Control", "no-cache");
            headers.set("X-Accel-Buffering", "no");
            exchange.sendResponseHeaders(200, 0L);
            outRef.set(exchange.getResponseBody());
        }

        private void cancelHeartbeat() {
            ScheduledFuture<?> f = heartbeatFuture.getAndSet(null);
            if (f != null) {
                f.cancel(false);
            }
        }
    }

    private static void sendJson(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] bytes = DevUiApiService.jsonMapper().writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }

    private static void sendExport(HttpExchange exchange, DevUiDtos.ExportPayload payload) throws IOException {
        byte[] bytes = payload.content().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", payload.contentType());
        exchange.getResponseHeaders().set("Content-Disposition",
                "attachment; filename=\"" + payload.filename().replace("\"", "_") + "\"");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }

    private static void sendError(HttpExchange exchange, int status, String message) throws IOException {
        sendJson(exchange, status, Map.of("error", message != null ? message : "Error"));
    }

    private static void sendHttpError(HttpExchange exchange, AgUiHttpProtocol.HttpError error) throws IOException {
        for (Map.Entry<String, String> e : error.headers().entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                exchange.getResponseHeaders().set(e.getKey(), e.getValue());
            }
        }
        sendError(exchange, error.statusCode(), error.message());
    }

    private static void sendMethodNotAllowed(HttpExchange exchange, String method, String allow) throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        sendError(exchange, 405, "Method Not Allowed: " + method);
    }

    private static String toRelativePath(String fullPath, String basePath) {
        if (basePath.isEmpty()) {
            return fullPath;
        }
        if (fullPath.startsWith(basePath)) {
            String rest = fullPath.substring(basePath.length());
            return rest.isEmpty() ? "/" : rest;
        }
        return fullPath;
    }

    private static String urlDecode(String raw) {
        return URLDecoder.decode(raw, StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseQueryParams(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = urlDecode(pair.substring(0, eq));
                String v = urlDecode(pair.substring(eq + 1));
                map.put(k, v);
            } else if (!pair.isEmpty()) {
                map.put(urlDecode(pair), "");
            }
        }
        return map;
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
