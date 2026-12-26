package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.durable.ReconciliationOutcome;
import dev.openhusky.core.durable.TurnView;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Pure JDK {@link HttpHandler} serving the AG-UI v1.0 SSE endpoint and stateless multi-pod routes:
 * <ul>
 *   <li>{@code POST /run} (or {@code /})</li>
 *   <li>{@code POST /steer}</li>
 *   <li>{@code POST /follow-up}</li>
 *   <li>{@code POST /abort}</li>
 *   <li>{@code POST /approve} (supports both {@link ApprovalMode#BLOCKING} and {@link ApprovalMode#SUSPEND})</li>
 *   <li>{@code GET /runs/{runId}/stream} (resumable SSE via {@code Last-Event-ID} or {@code ?afterSeq=})</li>
 *   <li>{@code GET /threads/{threadId}/status}</li>
 * </ul>
 *
 * <p>When mounting on {@link com.sun.net.httpserver.HttpServer}, configure a virtual-thread
 * executor ({@link dev.openhusky.ai.util.HuskyExecutors#newVirtualOrCachedExecutor()}) so
 * concurrent control and stream requests do not block behind active SSE runs.</p>
 */
public final class AgUiJdkHttpHandler implements HttpHandler {

    /**
     * Policy controlling how the SSE handler reacts when writing to the client stream fails
     * due to a client disconnect.
     */
    public enum DisconnectPolicy {
        /** Stop writing to the broken SSE stream while letting the durable run finish and persist. */
        DETACH,
        /** Abort the active run when writing to the SSE stream fails due to client disconnect. */
        ABORT
    }

    /** Default maximum HTTP request body size accepted by this handler (4 MiB). */
    public static final int DEFAULT_MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024;

    private static final Logger log = LoggerFactory.getLogger(AgUiJdkHttpHandler.class);

    private final AgUiRunner runner;
    private final AgUiJdkHttpSupport httpSupport;
    private final Duration heartbeatInterval;
    private final DisconnectPolicy disconnectPolicy;
    private final AgUiHttpPrincipalResolver httpPrincipalResolver;
    private final AgUiRunOptionsResolver runOptionsResolver;
    private final AgUiInputTransformer inputTransformer;

    private AgUiJdkHttpHandler(Builder builder) {
        this.runner = Objects.requireNonNull(builder.runner, "runner");
        this.httpSupport = new AgUiJdkHttpSupport(
                builder.corsAllowOrigin,
                builder.corsAllowHeaders,
                builder.maxRequestBodyBytes);
        this.heartbeatInterval = builder.heartbeatInterval;
        this.disconnectPolicy = builder.disconnectPolicy;
        this.httpPrincipalResolver = builder.httpPrincipalResolver;
        this.runOptionsResolver = builder.runOptionsResolver;
        this.inputTransformer = builder.inputTransformer;
    }

    public static AgUiJdkHttpHandler of(AgUiRunner runner) {
        return builder(runner).build();
    }

    public static Builder builder(AgUiRunner runner) {
        return new Builder(runner);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        String relPath = AgUiJdkHttpSupport.relativePath(exchange);

        if ("OPTIONS".equals(method)) {
            httpSupport.applyCorsHeaders(exchange.getResponseHeaders());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }

        // Check GET parameterized routes first
        String streamRunId = AgUiJdkHttpSupport.matchSegmentRoute(relPath, "/runs/", "/stream");
        if (streamRunId != null) {
            if (!"GET".equals(method)) {
                httpSupport.sendMethodNotAllowed(exchange, method, "GET, OPTIONS");
                return;
            }
            handleStreamRun(exchange, streamRunId);
            return;
        }

        String statusThreadId = AgUiJdkHttpSupport.matchSegmentRoute(relPath, "/threads/", "/status");
        if (statusThreadId != null) {
            if (!"GET".equals(method)) {
                httpSupport.sendMethodNotAllowed(exchange, method, "GET, OPTIONS");
                return;
            }
            handleThreadStatus(exchange, statusThreadId);
            return;
        }

        // Durable turn routes (opt-in when DurableTurnRuntime is wired on AgUiRunner — RFC-028 §7.2)
        if (runner.durableTurnRuntime() != null) {
            String eventsTurnId = AgUiJdkHttpSupport.matchSegmentRoute(relPath, "/turns/", "/events");
            if (eventsTurnId == null) {
                eventsTurnId = AgUiJdkHttpSupport.matchSegmentRoute(relPath, "/turns/", "/stream");
            }
            if (eventsTurnId != null) {
                if (!"GET".equals(method)) {
                    httpSupport.sendMethodNotAllowed(exchange, method, "GET, OPTIONS");
                    return;
                }
                handleStreamTurn(exchange, eventsTurnId);
                return;
            }
            String cancelTurnId = AgUiJdkHttpSupport.matchSegmentRoute(relPath, "/turns/", "/cancel");
            if (cancelTurnId != null) {
                if (!"POST".equals(method)) {
                    httpSupport.sendMethodNotAllowed(exchange, method, "POST, OPTIONS");
                    return;
                }
                handleCancelTurn(exchange, cancelTurnId);
                return;
            }
            String reconcileTurnId = AgUiJdkHttpSupport.matchSegmentRoute(relPath, "/turns/", "/reconcile");
            if (reconcileTurnId != null) {
                if (!"POST".equals(method)) {
                    httpSupport.sendMethodNotAllowed(exchange, method, "POST, OPTIONS");
                    return;
                }
                handleReconcileTurn(exchange, reconcileTurnId);
                return;
            }
            String interactionAnswerTurnId = AgUiJdkHttpSupport.matchSegmentRoute(relPath, "/turns/", "/interaction/answer");
            if (interactionAnswerTurnId != null) {
                if (!"POST".equals(method)) {
                    httpSupport.sendMethodNotAllowed(exchange, method, "POST, OPTIONS");
                    return;
                }
                handleAnswerInteraction(exchange, interactionAnswerTurnId);
                return;
            }
            String interactionGetTurnId = AgUiJdkHttpSupport.matchSegmentRoute(relPath, "/turns/", "/interaction");
            if (interactionGetTurnId != null) {
                if (!"GET".equals(method)) {
                    httpSupport.sendMethodNotAllowed(exchange, method, "GET, OPTIONS");
                    return;
                }
                handleGetInteraction(exchange, interactionGetTurnId);
                return;
            }
            String getTurnId = AgUiJdkHttpSupport.matchSingleSegmentPrefix(relPath, "/turns/");
            if (getTurnId != null) {
                if (!"GET".equals(method)) {
                    httpSupport.sendMethodNotAllowed(exchange, method, "GET, OPTIONS");
                    return;
                }
                handleGetTurn(exchange, getTurnId);
                return;
            }
            if ("/turns".equals(relPath)) {
                if (!"POST".equals(method)) {
                    httpSupport.sendMethodNotAllowed(exchange, method, "POST, OPTIONS");
                    return;
                }
                handleSubmitTurn(exchange);
                return;
            }
        } else if ("/turns".equals(relPath) || relPath.startsWith("/turns/")) {
            exchange.getResponseHeaders().set("Connection", "close");
            httpSupport.sendJson(exchange, 404, Map.of("error", "Not Found: " + relPath));
            return;
        }

        if (!AgUiJdkHttpSupport.isKnownPostRoute(relPath)) {
            exchange.getResponseHeaders().set("Connection", "close");
            httpSupport.sendJson(exchange, 404, Map.of("error", "Not Found: " + relPath));
            return;
        }

        if (!"POST".equals(method)) {
            httpSupport.sendMethodNotAllowed(exchange, method, "POST, OPTIONS");
            return;
        }

        switch (relPath) {
            case "", "/", "/run" -> handleRun(exchange);
            case "/steer" -> handleSteer(exchange);
            case "/follow-up" -> handleFollowUp(exchange);
            case "/abort" -> handleAbort(exchange);
            case "/approve" -> handleApprove(exchange);
            default -> httpSupport.sendJson(exchange, 404, Map.of("error", "Not Found: " + relPath));
        }
    }

    private record AuthOutcome(boolean authenticated, Principal principal) {}

    private AuthOutcome authenticate(HttpExchange exchange) throws IOException {
        if (httpPrincipalResolver == null) {
            return new AuthOutcome(true, null);
        }
        try {
            Principal resolved = httpPrincipalResolver.resolve(exchange);
            if (resolved == null) {
                exchange.getResponseHeaders().set("Connection", "close");
                httpSupport.sendJson(exchange, 401, Map.of("error", "Unauthorized"));
                return new AuthOutcome(false, null);
            }
            return new AuthOutcome(true, resolved);
        } catch (AgUiAuthException ex) {
            exchange.getResponseHeaders().set("Connection", "close");
            httpSupport.sendError(exchange, AgUiHttpProtocol.mapException(ex));
            return new AuthOutcome(false, null);
        }
    }

    private void handleGetInteraction(HttpExchange exchange, String turnId) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        if (dev.openhusky.core.interaction.InteractionCodec.isAnonymous(auth.principal())) {
            exchange.getResponseHeaders().set("Connection", "close");
            httpSupport.sendJson(exchange, 401, Map.of("error", "Unauthorized"));
            return;
        }
        try {
            Optional<dev.openhusky.core.durable.PendingInteraction> pending =
                    runner.getPendingInteraction(turnId, auth.principal());
            if (pending.isEmpty()) {
                httpSupport.applyCorsHeaders(exchange.getResponseHeaders());
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            httpSupport.sendJson(exchange, 200, AgUiHttpProtocol.buildPendingInteractionPayload(pending.get()));
        } catch (RuntimeException ex) {
            AgUiHttpProtocol.HttpError mapped = AgUiHttpProtocol.mapInteractionException(ex);
            if (mapped != null) {
                httpSupport.sendError(exchange, mapped);
                return;
            }
            throw ex;
        }
    }

    private void handleAnswerInteraction(HttpExchange exchange, String turnId) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        if (dev.openhusky.core.interaction.InteractionCodec.isAnonymous(auth.principal())) {
            exchange.getResponseHeaders().set("Connection", "close");
            httpSupport.sendJson(exchange, 401, Map.of("error", "Unauthorized"));
            return;
        }
        int maxBytes = dev.openhusky.core.interaction.InteractionCodec.MAX_HTTP_BODY_BYTES;
        byte[] raw = exchange.getRequestBody().readNBytes(maxBytes + 1);
        if (raw.length > maxBytes) {
            exchange.getResponseHeaders().set("Connection", "close");
            httpSupport.sendJson(exchange, 413, Map.of(
                    "error", "Interaction request body exceeds " + maxBytes + " bytes"));
            return;
        }
        try {
            String body = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
            JsonNode node = AgUiHttpProtocol.parseStrictInteractionJsonObject(body);
            AgUiHttpProtocol.AnswerInteractionRequest req = AgUiHttpProtocol.parseAnswerInteractionRequest(node);
            dev.openhusky.core.durable.InteractionReceipt receipt = runner.answerInteraction(
                    turnId, req.interactionId(), req.requestId(), req.answer(), auth.principal());
            httpSupport.sendJson(exchange, 202, AgUiHttpProtocol.buildInteractionReceiptPayload(receipt));
        } catch (RuntimeException ex) {
            AgUiHttpProtocol.HttpError mapped = AgUiHttpProtocol.mapInteractionException(ex);
            if (mapped != null) {
                httpSupport.sendError(exchange, mapped);
                return;
            }
            throw ex;
        }
    }

    private void handleRun(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        String body = httpSupport.readRequestBodyUtf8(exchange);
        if (body == null) {
            return;
        }
        final AgUiRunInput input;
        final RunOptions runOptions;
        try {
            AgUiRunInput parsed = AgUiRunInput.fromJson(body);
            if (inputTransformer != null) {
                parsed = inputTransformer.transform(exchange, parsed, auth.principal());
                if (parsed == null) {
                    httpSupport.sendJson(exchange, 400, Map.of("error", "Input transformer returned null AgUiRunInput"));
                    return;
                }
            }
            if (parsed.extractLatestUserMessage().isEmpty()) {
                httpSupport.sendJson(exchange, 400, Map.of("error", "Request must contain at least one user message"));
                return;
            }
            input = parsed;
            runOptions = resolveRunOptions(exchange, input, auth.principal());
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }

        AgUiJdkSseSession sse = newSseSession(exchange, input.effectiveThreadId(), disconnectPolicy);
        try (AbortSignal.Controller controller = AbortSignal.create()) {
            sse.startHeartbeat(controller);
            Consumer<EventStreamLog.SequencedEvent> sink = sse.sequencedSink(controller);

            try {
                RunResult result = runner.runSequenced(input, auth.principal(), runOptions, controller.signal(), sink);
                if (result != null
                        && result.terminationReason() == RunTerminationReason.QUEUED
                        && !sse.headersSent()) {
                    ConcurrentRunPolicy effectivePolicy = runOptions.concurrentRunPolicy() != null
                            ? runOptions.concurrentRunPolicy()
                            : runner.runtime().concurrentRunPolicy();
                    Map<String, Object> payload = AgUiHttpProtocol.buildQueuedRunPayload(
                            input.effectiveThreadId(), effectivePolicy);
                    sse.markCompleted();
                    httpSupport.sendJson(exchange, 202, payload);
                    return;
                }
            } catch (Exception ex) {
                log.debug("AG-UI run failed for threadId={}", input.threadId(), ex);
                AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
                if (httpError != null && !sse.headersSent()) {
                    sse.markCompleted();
                    httpSupport.sendError(exchange, httpError);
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

    private void handleSteer(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = httpSupport.parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        try {
            AgUiHttpProtocol.SteerRequest req = AgUiHttpProtocol.parseSteerRequest(node);
            boolean accepted = runner.steer(req.threadId(), auth.principal(), req.instruction());
            httpSupport.sendJson(exchange, 200, Map.of("accepted", accepted));
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }
    }

    private void handleFollowUp(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = httpSupport.parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        try {
            AgUiHttpProtocol.FollowUpRequest req = AgUiHttpProtocol.parseFollowUpRequest(node);
            RunOptions runOptions = RunOptions.empty();
            if (runOptionsResolver != null) {
                AgUiRunInput syntheticInput = new AgUiRunInput(
                        req.threadId(),
                        null,
                        Map.of(),
                        List.of(new AgUiRunInput.InputMessage(null, "user", req.message())),
                        List.of(),
                        List.of(),
                        Map.of());
                runOptions = resolveRunOptions(exchange, syntheticInput, auth.principal());
            }
            boolean accepted = runner.followUp(req.threadId(), auth.principal(), req.message(), runOptions);
            httpSupport.sendJson(exchange, 202, AgUiHttpProtocol.buildFollowUpPayload(req.threadId(), accepted));
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }
    }

    private void handleAbort(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = httpSupport.parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        try {
            AgUiHttpProtocol.AbortRequest req = AgUiHttpProtocol.parseAbortRequest(node);
            boolean aborted = runner.abort(req.threadId(), req.runId(), auth.principal(), req.reason());
            httpSupport.sendJson(exchange, 200, Map.of("aborted", aborted));
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }
    }

    private void handleApprove(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = httpSupport.parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        final AgUiHttpProtocol.ApproveRequest req;
        try {
            req = AgUiHttpProtocol.parseApproveRequest(node);
        } catch (IllegalArgumentException ex) {
            httpSupport.sendError(exchange, AgUiHttpProtocol.mapException(ex));
            return;
        }

        // 1. Durable turn approval routing when DurableTurnRuntime is wired (RFC-028 §6.3, §7.2).
        if (runner.durableTurnRuntime() != null) {
            String durableTurnId = (req.turnId() != null && !req.turnId().isBlank())
                    ? req.turnId()
                    : runner.findDurableTurnIdForApproval(req.threadId(), req.approvalId()).orElse(null);
            if (durableTurnId != null) {
                handleDurableApprove(exchange, durableTurnId, req, auth.principal());
                return;
            }
        }

        // 2. Active local blocking approval takes precedence when present.
        if (runner.approvalBroker() != null && runner.approvalBroker().hasPending(req.approvalId())) {
            try {
                boolean resolved = auth.principal() != null
                        ? runner.approve(req.approvalId(), req.decision(), auth.principal())
                        : runner.approve(req.approvalId(), req.decision());
                httpSupport.sendJson(exchange, 200, Map.of("resolved", resolved));
            } catch (RuntimeException ex) {
                if (sendMappedError(exchange, ex)) {
                    return;
                }
                throw ex;
            }
            return;
        }

        // 2. Archetype B Suspend/Resume HITL path (when ApprovalMode.SUSPEND or matching checkpoint exists).
        boolean suspendMode = runner.runtime().approvalMode() == ApprovalMode.SUSPEND
                || (req.threadId() != null && !req.threadId().isBlank()
                && AgUiHttpProtocol.hasSuspendedApprovalRecord(runner, req.threadId(), req.approvalId()));
        if (!suspendMode) {
            // Legacy blocking mode fallback when approvalId is unknown.
            httpSupport.sendJson(exchange, 200, Map.of("resolved", false));
            return;
        }

        String resolvedThreadId = req.threadId();
        if (resolvedThreadId == null || resolvedThreadId.isBlank()) {
            Optional<String> found = AgUiHttpProtocol.findThreadIdForApproval(runner, req.approvalId());
            if (found.isEmpty()) {
                httpSupport.sendJson(exchange, 404, Map.of("error", "Pending approval not found: " + req.approvalId()));
                return;
            }
            resolvedThreadId = found.get();
        }

        final RunOptions runOptions;
        try {
            if (runOptionsResolver != null) {
                AgUiRunInput syntheticInput = new AgUiRunInput(
                        resolvedThreadId,
                        null,
                        Map.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        Map.of());
                runOptions = resolveRunOptions(exchange, syntheticInput, auth.principal());
            } else {
                runOptions = RunOptions.empty();
            }
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }

        if (AgUiHttpProtocol.wantsJsonOnly(exchange.getRequestHeaders().getFirst("Accept"))) {
            handleSuspendApproveJson(exchange, resolvedThreadId, req.approvalId(), req.decision(), auth.principal(), runOptions);
        } else {
            handleSuspendApproveSse(exchange, resolvedThreadId, req.approvalId(), req.decision(), auth.principal(), runOptions);
        }
    }

    private void handleSuspendApproveJson(
            HttpExchange exchange,
            String threadId,
            String approvalId,
            ApprovalDecision decision,
            Principal principal,
            RunOptions runOptions
    ) throws IOException {
        try {
            RunResult result = runner.resumeApprovalSequenced(
                    threadId, approvalId, decision, principal, runOptions, AbortSignal.none(), ignored -> {});
            httpSupport.sendJson(exchange, 200, AgUiHttpProtocol.buildSuspendApprovePayload(threadId, result));
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }
    }

    private void handleSuspendApproveSse(
            HttpExchange exchange,
            String threadId,
            String approvalId,
            ApprovalDecision decision,
            Principal principal,
            RunOptions runOptions
    ) throws IOException {
        AgUiJdkSseSession sse = newSseSession(exchange, threadId, disconnectPolicy);
        try (AbortSignal.Controller controller = AbortSignal.create()) {
            sse.startHeartbeat(controller);
            Consumer<EventStreamLog.SequencedEvent> sink = sse.sequencedSink(controller);

            try {
                runner.resumeApprovalSequenced(
                        threadId, approvalId, decision, principal, runOptions, controller.signal(), sink);
            } catch (Exception ex) {
                log.debug("AG-UI approval resume failed for threadId={} approvalId={}", threadId, approvalId, ex);
                AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
                if (httpError != null && !sse.headersSent()) {
                    sse.markCompleted();
                    httpSupport.sendError(exchange, httpError);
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

    private void handleStreamRun(HttpExchange exchange, String runId) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        Map<String, String> query = AgUiJdkHttpSupport.parseQueryParams(exchange.getRequestURI().getRawQuery());
        String threadIdParam = query.get("threadId");
        final long afterSeq;
        final String resolvedThreadId;
        try {
            afterSeq = AgUiHttpProtocol.parseAfterSequenceId(
                    exchange.getRequestHeaders().getFirst("Last-Event-ID"), query.get("afterSeq"));
            resolvedThreadId = AgUiHttpProtocol.verifyStreamAccess(runner, runId, threadIdParam, auth.principal());
            if (resolvedThreadId == null
                    && !runner.eventStreamLog().hasCursor(runId, afterSeq)
                    && !runner.eventStreamLog().isTerminal(runId)) {
                httpSupport.sendJson(exchange, 404, Map.of("error", "Run stream not found: " + runId));
                return;
            }
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }

        // For stream tailers, a client disconnect aborts only the tailer's local signal, never the active agent run.
        AgUiJdkSseSession sse = newSseSession(
                exchange, resolvedThreadId != null ? resolvedThreadId : runId, DisconnectPolicy.ABORT);
        try (AbortSignal.Controller controller = AbortSignal.create()) {
            sse.commitHeadersNow();
            sse.startHeartbeat(controller);
            Consumer<EventStreamLog.SequencedEvent> sink = sse.sequencedSink(controller);
            try {
                runner.streamRun(runId, resolvedThreadId, auth.principal(), afterSeq, controller.signal(), sink);
            } catch (Exception ex) {
                log.debug("AG-UI stream tail failed for runId={}", runId, ex);
                sse.emitRunErrorIfNeeded(controller, ex);
            } finally {
                sse.markCompleted();
            }
        } finally {
            sse.close();
        }
    }

    private void handleSubmitTurn(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = httpSupport.parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        final TurnView submitted;
        try {
            AgUiHttpProtocol.SubmitTurnRequest req = AgUiHttpProtocol.parseSubmitTurnRequest(node);
            submitted = runner.submitTurn(auth.principal(), req.submission());
            if (AgUiHttpProtocol.wantsEventStream(exchange.getRequestHeaders().getFirst("Accept"))) {
                AgUiHttpProtocol.verifyStreamAccess(runner, submitted.turnId(), submitted.sessionId(), auth.principal());
            }
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }

        if (AgUiHttpProtocol.wantsEventStream(exchange.getRequestHeaders().getFirst("Accept"))) {
            streamTurnEventsSse(exchange, submitted.turnId(), submitted.sessionId(), auth.principal(), 0L);
        } else {
            httpSupport.sendJsonObject(exchange, 202, submitted);
        }
    }

    private void handleGetTurn(HttpExchange exchange, String turnId) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        try {
            Optional<TurnView> view = runner.getTurn(auth.principal(), turnId);
            if (view.isEmpty()) {
                httpSupport.sendJson(exchange, 404, Map.of("error", "Turn not found: " + turnId));
                return;
            }
            httpSupport.sendJsonObject(exchange, 200, view.get());
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }
    }

    private void handleStreamTurn(HttpExchange exchange, String turnId) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        Map<String, String> query = AgUiJdkHttpSupport.parseQueryParams(exchange.getRequestURI().getRawQuery());
        final long afterSeq;
        final TurnView view;
        try {
            afterSeq = AgUiHttpProtocol.parseAfterSequenceId(
                    exchange.getRequestHeaders().getFirst("Last-Event-ID"), query.get("afterSeq"));
            Optional<TurnView> found = runner.getTurn(auth.principal(), turnId);
            if (found.isEmpty()) {
                httpSupport.sendJson(exchange, 404, Map.of("error", "Turn not found: " + turnId));
                return;
            }
            view = found.get();
            AgUiHttpProtocol.verifyStreamAccess(runner, turnId, query.get("threadId"), auth.principal());
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }

        streamTurnEventsSse(exchange, turnId, view.sessionId(), auth.principal(), afterSeq);
    }

    private void handleCancelTurn(HttpExchange exchange, String turnId) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        String body = httpSupport.readRequestBodyUtf8(exchange);
        if (body == null) {
            return;
        }
        try {
            AgUiHttpProtocol.CancelTurnRequest req = AgUiHttpProtocol.parseCancelTurnRequest(body);
            TurnView cancelled = runner.cancelTurn(auth.principal(), turnId, req.reason());
            httpSupport.sendJsonObject(exchange, 200, cancelled);
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }
    }

    private void handleReconcileTurn(HttpExchange exchange, String turnId) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = httpSupport.parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        try {
            AgUiHttpProtocol.ReconcileTurnRequest req = AgUiHttpProtocol.parseReconcileTurnRequest(turnId, node);
            ReconciliationOutcome outcome = runner.reconcileTurn(
                    auth.principal(), turnId, req.invocationId(), req.resolution());
            httpSupport.sendJsonObject(exchange, 200, AgUiHttpProtocol.buildReconcilePayload(outcome));
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }
    }

    private void handleDurableApprove(HttpExchange exchange,
                                      String turnId,
                                      AgUiHttpProtocol.ApproveRequest request,
                                      Principal principal) throws IOException {
        final TurnView resumed;
        try {
            AgUiHttpProtocol.verifyStreamAccess(runner, turnId, request.threadId(), principal);
            resumed = runner.resumeDurableApproval(principal, turnId, request.approvalId(), request.decision());
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }
        if (AgUiHttpProtocol.wantsEventStream(exchange.getRequestHeaders().getFirst("Accept"))) {
            streamTurnEventsSse(exchange, resumed.turnId(), resumed.sessionId(), principal, 0L);
        } else {
            httpSupport.sendJsonObject(exchange, 202, AgUiHttpProtocol.buildDurableApprovePayload(resumed));
        }
    }

    private void streamTurnEventsSse(HttpExchange exchange,
                                     String turnId,
                                     String sessionId,
                                     Principal principal,
                                     long afterSeq) throws IOException {
        AgUiJdkSseSession sse = newSseSession(
                exchange, sessionId != null ? sessionId : turnId, DisconnectPolicy.ABORT);
        try (AbortSignal.Controller controller = AbortSignal.create()) {
            sse.commitHeadersNow();
            sse.startHeartbeat(controller);
            Consumer<EventStreamLog.SequencedEvent> sink = sse.sequencedSink(controller);
            try {
                runner.streamTurn(turnId, principal, afterSeq, controller.signal(), sink);
            } catch (Exception ex) {
                log.debug("AG-UI durable turn stream failed for turnId={}", turnId, ex);
                sse.emitRunErrorIfNeeded(controller, ex);
            } finally {
                sse.markCompleted();
            }
        } finally {
            sse.close();
        }
    }

    private void handleThreadStatus(HttpExchange exchange, String threadId) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        try {
            ThreadStatus status = runner.getThreadStatus(threadId, auth.principal());
            httpSupport.sendJsonObject(exchange, 200, status);
        } catch (RuntimeException ex) {
            if (sendMappedError(exchange, ex)) {
                return;
            }
            throw ex;
        }
    }

    private RunOptions resolveRunOptions(HttpExchange exchange, AgUiRunInput input, Principal principal) {
        if (runOptionsResolver == null) {
            return RunOptions.empty();
        }
        RunOptions resolved = runOptionsResolver.resolve(exchange, input, principal);
        return resolved != null ? resolved : RunOptions.empty();
    }

    private boolean sendMappedError(HttpExchange exchange, Throwable ex) throws IOException {
        AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
        if (httpError != null) {
            httpSupport.sendError(exchange, httpError);
            return true;
        }
        return false;
    }

    private AgUiJdkSseSession newSseSession(HttpExchange exchange, String logId, DisconnectPolicy policy) {
        return new AgUiJdkSseSession(exchange, logId, policy, heartbeatInterval, httpSupport);
    }

    public static final class Builder {
        private final AgUiRunner runner;
        private String corsAllowOrigin = "*";
        private String corsAllowHeaders = "Content-Type, Authorization, Accept, Last-Event-ID";
        private Duration heartbeatInterval = Duration.ofSeconds(15);
        private DisconnectPolicy disconnectPolicy = DisconnectPolicy.DETACH;
        private AgUiHttpPrincipalResolver httpPrincipalResolver;
        private AgUiRunOptionsResolver runOptionsResolver;
        private AgUiInputTransformer inputTransformer;
        private int maxRequestBodyBytes = DEFAULT_MAX_REQUEST_BODY_BYTES;

        private Builder(AgUiRunner runner) {
            this.runner = Objects.requireNonNull(runner, "runner");
        }

        public Builder principalResolver(AgUiHttpPrincipalResolver httpPrincipalResolver) {
            this.httpPrincipalResolver = httpPrincipalResolver;
            return this;
        }

        /**
         * Configures a per-request {@link AgUiRunOptionsResolver} for BYOK model/client binding,
         * per-tenant permission policies, or per-request runtime overrides.
         */
        public Builder runOptionsResolver(AgUiRunOptionsResolver runOptionsResolver) {
            this.runOptionsResolver = runOptionsResolver;
            return this;
        }

        /**
         * Configures an {@link AgUiInputTransformer} invoked after JSON parsing and before
         * {@link AgUiRunOptionsResolver} and {@link AgUiRunner#run}.
         */
        public Builder inputTransformer(AgUiInputTransformer inputTransformer) {
            this.inputTransformer = inputTransformer;
            return this;
        }

        public Builder corsAllowOrigin(String corsAllowOrigin) {
            this.corsAllowOrigin = corsAllowOrigin;
            return this;
        }

        public Builder corsAllowHeaders(String corsAllowHeaders) {
            if (corsAllowHeaders != null && !corsAllowHeaders.isBlank()) {
                this.corsAllowHeaders = corsAllowHeaders;
            }
            return this;
        }

        /**
         * Sets the periodic SSE keepalive comment interval. Defaults to 15 seconds; passing
         * {@code null}, {@link Duration#ZERO}, or a negative duration disables heartbeats.
         */
        public Builder heartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
            return this;
        }

        /**
         * Configures how the handler reacts when writing to the SSE stream fails due to a
         * client disconnect. Defaults to {@link DisconnectPolicy#DETACH}.
         */
        public Builder disconnectPolicy(DisconnectPolicy disconnectPolicy) {
            this.disconnectPolicy = Objects.requireNonNull(disconnectPolicy, "disconnectPolicy");
            return this;
        }

        /**
         * Sets the maximum allowed HTTP request body size in bytes. Defaults to
         * {@link #DEFAULT_MAX_REQUEST_BODY_BYTES} (4 MiB). Requests exceeding this limit
         * are rejected with HTTP {@code 413 Payload Too Large}.
         */
        public Builder maxRequestBodyBytes(int maxRequestBodyBytes) {
            if (maxRequestBodyBytes <= 0) {
                throw new IllegalArgumentException("maxRequestBodyBytes must be positive: " + maxRequestBodyBytes);
            }
            this.maxRequestBodyBytes = maxRequestBodyBytes;
            return this;
        }

        public AgUiJdkHttpHandler build() {
            return new AgUiJdkHttpHandler(this);
        }
    }
}
