package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.PendingApprovalConflictException;
import dev.openhusky.core.runtime.PendingApprovalInfo;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.RuntimeShuttingDownException;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionCorruptionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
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
    private static final byte[] HEARTBEAT_FRAME = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
    private static final ScheduledExecutorService HEARTBEAT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "openhusky-agui-sse-heartbeat");
                thread.setDaemon(true);
                return thread;
            });

    private final AgUiRunner runner;
    private final String corsAllowOrigin;
    private final String corsAllowHeaders;
    private final Duration heartbeatInterval;
    private final DisconnectPolicy disconnectPolicy;
    private final AgUiHttpPrincipalResolver httpPrincipalResolver;
    private final AgUiRunOptionsResolver runOptionsResolver;
    private final AgUiInputTransformer inputTransformer;
    private final int maxRequestBodyBytes;

    private AgUiJdkHttpHandler(Builder builder) {
        this.runner = Objects.requireNonNull(builder.runner, "runner");
        this.corsAllowOrigin = builder.corsAllowOrigin;
        this.corsAllowHeaders = builder.corsAllowHeaders;
        this.heartbeatInterval = builder.heartbeatInterval;
        this.disconnectPolicy = builder.disconnectPolicy;
        this.httpPrincipalResolver = builder.httpPrincipalResolver;
        this.runOptionsResolver = builder.runOptionsResolver;
        this.inputTransformer = builder.inputTransformer;
        this.maxRequestBodyBytes = builder.maxRequestBodyBytes;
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
        String relPath = relativePath(exchange);

        if ("OPTIONS".equals(method)) {
            applyCorsHeaders(exchange.getResponseHeaders());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }

        // Check GET parameterized routes first
        String streamRunId = matchSegmentRoute(relPath, "/runs/", "/stream");
        if (streamRunId != null) {
            if (!"GET".equals(method)) {
                sendMethodNotAllowed(exchange, method, "GET, OPTIONS");
                return;
            }
            handleStreamRun(exchange, streamRunId);
            return;
        }

        String statusThreadId = matchSegmentRoute(relPath, "/threads/", "/status");
        if (statusThreadId != null) {
            if (!"GET".equals(method)) {
                sendMethodNotAllowed(exchange, method, "GET, OPTIONS");
                return;
            }
            handleThreadStatus(exchange, statusThreadId);
            return;
        }

        if (!isKnownPostRoute(relPath)) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, 404, Map.of("error", "Not Found: " + relPath));
            return;
        }

        if (!"POST".equals(method)) {
            sendMethodNotAllowed(exchange, method, "POST, OPTIONS");
            return;
        }

        switch (relPath) {
            case "", "/", "/run" -> handleRun(exchange);
            case "/steer" -> handleSteer(exchange);
            case "/follow-up" -> handleFollowUp(exchange);
            case "/abort" -> handleAbort(exchange);
            case "/approve" -> handleApprove(exchange);
            default -> sendJson(exchange, 404, Map.of("error", "Not Found: " + relPath));
        }
    }

    private void sendMethodNotAllowed(HttpExchange exchange, String method, String allow) throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        exchange.getResponseHeaders().set("Connection", "close");
        sendJson(exchange, 405, Map.of("error", "Method Not Allowed: " + method));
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
                sendJson(exchange, 401, Map.of("error", "Unauthorized"));
                return new AuthOutcome(false, null);
            }
            return new AuthOutcome(true, resolved);
        } catch (AgUiAuthException ex) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, ex.statusCode(), Map.of("error", messageOrDefault(ex, "Unauthorized")));
            return new AuthOutcome(false, null);
        }
    }

    private void handleRun(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        String body = readRequestBodyUtf8(exchange);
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
                    sendJson(exchange, 400, Map.of("error", "Input transformer returned null AgUiRunInput"));
                    return;
                }
            }
            if (parsed.extractLatestUserMessage().isEmpty()) {
                sendJson(exchange, 400, Map.of("error", "Request must contain at least one user message"));
                return;
            }
            input = parsed;
            RunOptions resolvedOptions = runOptionsResolver != null
                    ? runOptionsResolver.resolve(exchange, input, auth.principal())
                    : RunOptions.empty();
            runOptions = resolvedOptions != null ? resolvedOptions : RunOptions.empty();
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
            return;
        } catch (AgUiAuthException ex) {
            sendJson(exchange, ex.statusCode(), Map.of("error", messageOrDefault(ex, "Unauthorized")));
            return;
        } catch (IllegalArgumentException ex) {
            sendJson(exchange, 400, Map.of("error", messageOrDefault(ex, "Bad Request")));
            return;
        }

        SseSession sse = new SseSession(exchange, input.effectiveThreadId(), disconnectPolicy);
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
                    String mode = effectivePolicy == ConcurrentRunPolicy.FOLLOW_UP ? "follow_up" : "steer";
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("status", "queued");
                    payload.put("threadId", input.effectiveThreadId());
                    payload.put("mode", mode);
                    sse.markCompleted();
                    sendJson(exchange, 202, payload);
                    return;
                }
            } catch (RuntimeShuttingDownException ex) {
                log.debug("AG-UI runtime shutting down for threadId={}", input.threadId(), ex);
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendJson(exchange, 503, Map.of("error", messageOrDefault(ex, "Service Unavailable")));
                    return;
                }
                sse.emitRunErrorIfNeeded(controller, ex);
            } catch (ConcurrentRunException | PendingApprovalConflictException ex) {
                log.debug("AG-UI run conflict for threadId={}", input.threadId(), ex);
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendJson(exchange, 409, Map.of("error", messageOrDefault(ex, "Conflict")));
                    return;
                }
                sse.emitRunErrorIfNeeded(controller, ex);
            } catch (SessionAccessDeniedException ex) {
                log.debug("AG-UI access denied for threadId={}", input.threadId(), ex);
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
                    return;
                }
                sse.emitRunErrorIfNeeded(controller, ex);
            } catch (AgUiAuthException ex) {
                log.debug("AG-UI auth failed for threadId={}", input.threadId(), ex);
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendJson(exchange, ex.statusCode(), Map.of("error", messageOrDefault(ex, "Unauthorized")));
                    return;
                }
                sse.emitRunErrorIfNeeded(controller, ex);
            } catch (SessionCorruptionException | IllegalArgumentException ex) {
                log.debug("AG-UI invalid request for threadId={}", input.threadId(), ex);
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendJson(exchange, 400, Map.of("error", messageOrDefault(ex, "Bad Request")));
                    return;
                }
                sse.emitRunErrorIfNeeded(controller, ex);
            } catch (Exception ex) {
                log.debug("AG-UI run failed for threadId={}", input.threadId(), ex);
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
        JsonNode node = parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        String threadId = textOrNull(node, "threadId");
        String instruction = firstNonBlank(
                textOrNull(node, "instruction"),
                textOrNull(node, "message"),
                textOrNull(node, "text"));
        if (threadId == null || threadId.isBlank() || instruction == null || instruction.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Fields 'threadId' and 'instruction' are required"));
            return;
        }
        try {
            boolean accepted = auth.principal() != null
                    ? runner.steer(threadId, auth.principal(), instruction)
                    : runner.steer(threadId, instruction);
            sendJson(exchange, 200, Map.of("accepted", accepted));
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
        }
    }

    private void handleFollowUp(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        String threadId = textOrNull(node, "threadId");
        String message = firstNonBlank(
                textOrNull(node, "message"),
                textOrNull(node, "text"),
                textOrNull(node, "instruction"));
        if (threadId == null || threadId.isBlank() || message == null || message.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Fields 'threadId' and 'message' are required"));
            return;
        }
        RunOptions runOptions = RunOptions.empty();
        if (runOptionsResolver != null) {
            try {
                AgUiRunInput syntheticInput = new AgUiRunInput(
                        threadId,
                        null,
                        Map.of(),
                        List.of(new AgUiRunInput.InputMessage(null, "user", message)),
                        List.of(),
                        List.of(),
                        Map.of());
                RunOptions resolved = runOptionsResolver.resolve(exchange, syntheticInput, auth.principal());
                if (resolved != null) {
                    runOptions = resolved;
                }
            } catch (SessionAccessDeniedException ex) {
                sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
                return;
            } catch (AgUiAuthException ex) {
                sendJson(exchange, ex.statusCode(), Map.of("error", messageOrDefault(ex, "Unauthorized")));
                return;
            } catch (IllegalArgumentException ex) {
                sendJson(exchange, 400, Map.of("error", messageOrDefault(ex, "Bad Request")));
                return;
            }
        }
        try {
            boolean accepted = runner.followUp(threadId, auth.principal(), message, runOptions);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("status", "queued");
            payload.put("threadId", threadId);
            payload.put("accepted", accepted);
            sendJson(exchange, 202, payload);
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
        } catch (RuntimeShuttingDownException ex) {
            sendJson(exchange, 503, Map.of("error", messageOrDefault(ex, "Service Unavailable")));
        }
    }

    private void handleAbort(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        String threadId = textOrNull(node, "threadId");
        if (threadId == null || threadId.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Field 'threadId' is required"));
            return;
        }
        String runId = textOrNull(node, "runId");
        String reason = textOrNull(node, "reason");
        String effectiveReason = (reason == null || reason.isBlank()) ? "Aborted by client" : reason;
        try {
            boolean aborted = runner.abort(threadId, runId, auth.principal(), effectiveReason);
            sendJson(exchange, 200, Map.of("aborted", aborted));
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
        }
    }

    private void handleApprove(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        String approvalId = textOrNull(node, "approvalId");
        String decisionRaw = textOrNull(node, "decision");
        if (approvalId == null || approvalId.isBlank() || decisionRaw == null || decisionRaw.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Fields 'approvalId' and 'decision' are required"));
            return;
        }
        String reason = textOrNull(node, "reason");
        String modifiedJson;
        try {
            modifiedJson = extractModifiedArgumentsJson(node);
        } catch (IllegalArgumentException ex) {
            sendJson(exchange, 400, Map.of("error", ex.getMessage()));
            return;
        }
        final ApprovalDecision decision;
        switch (decisionRaw.trim().toUpperCase(Locale.ROOT)) {
            case "APPROVE_ONCE" -> decision = modifiedJson != null
                    ? ApprovalDecision.approveOnceWithModifiedArgs(modifiedJson)
                    : ApprovalDecision.approveOnce();
            case "APPROVE_SESSION" -> {
                if (modifiedJson != null) {
                    sendJson(exchange, 400, Map.of("error", "Modified arguments are only supported with APPROVE_ONCE"));
                    return;
                }
                decision = ApprovalDecision.approveForSession();
            }
            case "REJECT" -> {
                if (modifiedJson != null) {
                    sendJson(exchange, 400, Map.of("error", "Modified arguments are only supported with APPROVE_ONCE"));
                    return;
                }
                decision = ApprovalDecision.reject(reason);
            }
            default -> {
                sendJson(exchange, 400, Map.of("error", "Invalid decision: " + decisionRaw));
                return;
            }
        }

        // 1. Active local blocking approval takes precedence when present.
        if (runner.approvalBroker() != null && runner.approvalBroker().hasPending(approvalId)) {
            try {
                boolean resolved = auth.principal() != null
                        ? runner.approve(approvalId, decision, auth.principal())
                        : runner.approve(approvalId, decision);
                sendJson(exchange, 200, Map.of("resolved", resolved));
            } catch (SessionAccessDeniedException ex) {
                sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
            }
            return;
        }

        // 2. Archetype B Suspend/Resume HITL path (when ApprovalMode.SUSPEND or matching checkpoint exists).
        String threadId = textOrNull(node, "threadId");
        boolean suspendMode = runner.runtime().approvalMode() == ApprovalMode.SUSPEND
                || (threadId != null && !threadId.isBlank()
                && runner.hasSuspendedApprovalRecord(threadId, approvalId));
        if (!suspendMode) {
            // Legacy blocking mode fallback when approvalId is unknown.
            sendJson(exchange, 200, Map.of("resolved", false));
            return;
        }

        String resolvedThreadId = threadId;
        if (resolvedThreadId == null || resolvedThreadId.isBlank()) {
            Optional<String> found = runner.findThreadIdForApproval(approvalId);
            if (found.isEmpty()) {
                sendJson(exchange, 404, Map.of("error", "Pending approval not found: " + approvalId));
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
                RunOptions resolved = runOptionsResolver.resolve(exchange, syntheticInput, auth.principal());
                runOptions = resolved != null ? resolved : RunOptions.empty();
            } else {
                runOptions = RunOptions.empty();
            }
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
            return;
        } catch (AgUiAuthException ex) {
            sendJson(exchange, ex.statusCode(), Map.of("error", messageOrDefault(ex, "Unauthorized")));
            return;
        } catch (IllegalArgumentException ex) {
            sendJson(exchange, 400, Map.of("error", messageOrDefault(ex, "Bad Request")));
            return;
        }

        if (wantsJsonOnly(exchange)) {
            handleSuspendApproveJson(exchange, resolvedThreadId, approvalId, decision, auth.principal(), runOptions);
        } else {
            handleSuspendApproveSse(exchange, resolvedThreadId, approvalId, decision, auth.principal(), runOptions);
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
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("resolved", true);
            payload.put("threadId", threadId);
            payload.put("runId", result.runId());
            payload.put("terminationReason", result.terminationReason().name());
            payload.put("finalText", result.finalText());
            Optional<PendingApprovalInfo> nextPending = result.pendingApproval();
            if (nextPending.isPresent()) {
                PendingApprovalInfo info = nextPending.get();
                Map<String, Object> pendingMap = new LinkedHashMap<>();
                pendingMap.put("approvalId", info.approvalId());
                pendingMap.put("runId", info.runId());
                pendingMap.put("toolCallId", info.toolCallId());
                pendingMap.put("toolName", info.toolName());
                pendingMap.put("argumentsJson", info.argumentsJson());
                pendingMap.put("reason", info.reason());
                payload.put("pendingApproval", pendingMap);
            }
            sendJson(exchange, 200, payload);
        } catch (ApprovalConflictException | ConcurrentRunException ex) {
            sendJson(exchange, 409, Map.of("error", messageOrDefault(ex, "Conflict")));
        } catch (ApprovalNotFoundException ex) {
            sendJson(exchange, 404, Map.of("error", messageOrDefault(ex, "Not Found")));
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
        } catch (RuntimeShuttingDownException ex) {
            sendJson(exchange, 503, Map.of("error", messageOrDefault(ex, "Service Unavailable")));
        } catch (IllegalArgumentException ex) {
            sendJson(exchange, 400, Map.of("error", messageOrDefault(ex, "Bad Request")));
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
        SseSession sse = new SseSession(exchange, threadId, disconnectPolicy);
        try (AbortSignal.Controller controller = AbortSignal.create()) {
            sse.startHeartbeat(controller);
            Consumer<EventStreamLog.SequencedEvent> sink = sse.sequencedSink(controller);

            try {
                runner.resumeApprovalSequenced(
                        threadId, approvalId, decision, principal, runOptions, controller.signal(), sink);
            } catch (ApprovalConflictException | ConcurrentRunException ex) {
                log.debug("AG-UI approval conflict for threadId={} approvalId={}", threadId, approvalId, ex);
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendJson(exchange, 409, Map.of("error", messageOrDefault(ex, "Conflict")));
                    return;
                }
                sse.emitRunErrorIfNeeded(controller, ex);
            } catch (ApprovalNotFoundException ex) {
                log.debug("AG-UI approval not found for threadId={} approvalId={}", threadId, approvalId, ex);
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendJson(exchange, 404, Map.of("error", messageOrDefault(ex, "Not Found")));
                    return;
                }
                sse.emitRunErrorIfNeeded(controller, ex);
            } catch (SessionAccessDeniedException ex) {
                log.debug("AG-UI approval access denied for threadId={}", threadId, ex);
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
                    return;
                }
                sse.emitRunErrorIfNeeded(controller, ex);
            } catch (RuntimeShuttingDownException ex) {
                log.debug("AG-UI runtime shutting down during approval resume for threadId={}", threadId, ex);
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendJson(exchange, 503, Map.of("error", messageOrDefault(ex, "Service Unavailable")));
                    return;
                }
                sse.emitRunErrorIfNeeded(controller, ex);
            } catch (IllegalArgumentException ex) {
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendJson(exchange, 400, Map.of("error", messageOrDefault(ex, "Bad Request")));
                    return;
                }
                sse.emitRunErrorIfNeeded(controller, ex);
            } catch (Exception ex) {
                log.debug("AG-UI approval resume failed for threadId={}", threadId, ex);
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
        Map<String, String> query = parseQueryParams(exchange.getRequestURI().getRawQuery());
        String threadIdParam = query.get("threadId");
        long afterSeq;
        try {
            afterSeq = parseAfterSequenceId(exchange.getRequestHeaders().getFirst("Last-Event-ID"), query.get("afterSeq"));
        } catch (IllegalArgumentException ex) {
            sendJson(exchange, 400, Map.of("error", ex.getMessage()));
            return;
        }

        String resolvedThreadId;
        try {
            resolvedThreadId = runner.verifyStreamAccess(runId, threadIdParam, auth.principal());
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
            return;
        }

        if (!runner.eventStreamLog().hasCursor(runId, afterSeq)
                && !runner.eventStreamLog().isTerminal(runId)
                && resolvedThreadId == null) {
            sendJson(exchange, 404, Map.of("error", "Run stream not found: " + runId));
            return;
        }

        // For stream tailers, a client disconnect aborts only the tailer's local signal, never the active agent run.
        SseSession sse = new SseSession(exchange, resolvedThreadId != null ? resolvedThreadId : runId, DisconnectPolicy.ABORT);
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

    private void handleThreadStatus(HttpExchange exchange, String threadId) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        try {
            ThreadStatus status = auth.principal() != null
                    ? runner.getThreadStatus(threadId, auth.principal())
                    : runner.getThreadStatus(threadId);
            sendJsonObject(exchange, 200, status);
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
        } catch (IllegalArgumentException ex) {
            sendJson(exchange, 400, Map.of("error", messageOrDefault(ex, "Bad Request")));
        }
    }

    private final class SseSession {
        private final HttpExchange exchange;
        private final String logId;
        private final DisconnectPolicy effectiveDisconnectPolicy;
        private final ReentrantLock writeLock = new ReentrantLock();
        private final AtomicBoolean headersSent = new AtomicBoolean(false);
        private final AtomicBoolean runErrorEmitted = new AtomicBoolean(false);
        private final AtomicBoolean streamBroken = new AtomicBoolean(false);
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
        private final AtomicReference<OutputStream> outRef = new AtomicReference<>();

        SseSession(HttpExchange exchange, String logId, DisconnectPolicy effectiveDisconnectPolicy) {
            this.exchange = exchange;
            this.logId = logId;
            this.effectiveDisconnectPolicy = effectiveDisconnectPolicy;
        }

        boolean headersSent() {
            return headersSent.get();
        }

        void commitHeadersNow() throws IOException {
            writeLock.lock();
            try {
                if (headersSent.compareAndSet(false, true)) {
                    commitSseHeaders(exchange, outRef);
                }
            } finally {
                writeLock.unlock();
            }
        }

        void cancelHeartbeat() {
            ScheduledFuture<?> future = heartbeatFutureRef.getAndSet(null);
            if (future != null) {
                future.cancel(false);
            }
        }

        void handleWriteFailure(AbortSignal.Controller controller, IOException ioe) {
            streamBroken.set(true);
            cancelHeartbeat();
            if (effectiveDisconnectPolicy == DisconnectPolicy.ABORT) {
                controller.abort("Client disconnected: " + ioe.getMessage());
            } else {
                log.debug("Client disconnected for id={} ({}: {}); detaching SSE stream while run continues",
                        logId, ioe.getClass().getSimpleName(), ioe.getMessage());
            }
        }

        Consumer<EventStreamLog.SequencedEvent> sequencedSink(AbortSignal.Controller controller) {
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
                        commitSseHeaders(exchange, outRef);
                    }
                    OutputStream out = outRef.get();
                    out.write(bytes);
                    out.flush();
                } catch (IOException ioe) {
                    handleWriteFailure(controller, ioe);
                } finally {
                    writeLock.unlock();
                }
            };
        }

        void startHeartbeat(AbortSignal.Controller controller) {
            boolean hasHeartbeat = heartbeatInterval != null
                    && !heartbeatInterval.isZero()
                    && !heartbeatInterval.isNegative();
            if (!hasHeartbeat) {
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
                    if (streamBroken.get() || completed.get()) {
                        cancelHeartbeat();
                        return;
                    }
                    if (!headersSent.get()) {
                        return;
                    }
                    OutputStream out = outRef.get();
                    if (out != null) {
                        out.write(HEARTBEAT_FRAME);
                        out.flush();
                    }
                } catch (IOException ioe) {
                    handleWriteFailure(controller, ioe);
                } finally {
                    writeLock.unlock();
                }
            }, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
            heartbeatFutureRef.set(future);
            if (streamBroken.get() || completed.get()) {
                cancelHeartbeat();
            }
        }

        void emitRunErrorIfNeeded(AbortSignal.Controller controller, Exception ex) {
            if (!streamBroken.get() && !runErrorEmitted.get()) {
                AgUiEvent.RunError err = new AgUiEvent.RunError(
                        messageOrDefault(ex, "Run failed"),
                        ex.getClass().getName(),
                        System.currentTimeMillis(),
                        Map.of());
                sequencedSink(controller).accept(new EventStreamLog.SequencedEvent(0L, err));
            }
        }

        void markCompleted() {
            writeLock.lock();
            try {
                completed.set(true);
                cancelHeartbeat();
            } finally {
                writeLock.unlock();
            }
        }

        void close() {
            OutputStream out = outRef.get();
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // Client may have already disconnected.
                }
            }
            exchange.close();
        }
    }

    private void commitSseHeaders(HttpExchange exchange, AtomicReference<OutputStream> outRef) throws IOException {
        Headers headers = exchange.getResponseHeaders();
        applyCorsHeaders(headers);
        headers.set("Content-Type", "text/event-stream; charset=utf-8");
        headers.set("Cache-Control", "no-cache");
        headers.set("Connection", "keep-alive");
        headers.set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);
        outRef.set(exchange.getResponseBody());
    }

    private static String messageOrDefault(Throwable ex, String fallback) {
        String msg = ex.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }

    private String readRequestBodyUtf8(HttpExchange exchange) throws IOException {
        String contentLengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLengthHeader != null) {
            try {
                long declaredLength = Long.parseLong(contentLengthHeader.trim());
                if (declaredLength > maxRequestBodyBytes) {
                    exchange.getResponseHeaders().set("Connection", "close");
                    sendJson(exchange, 413, Map.of(
                            "error", "Request body exceeds maximum size of " + maxRequestBodyBytes + " bytes"));
                    return null;
                }
            } catch (NumberFormatException ignored) {
                // Fall through to bounded stream read.
            }
        }
        int readLimit = maxRequestBodyBytes == Integer.MAX_VALUE ? Integer.MAX_VALUE : maxRequestBodyBytes + 1;
        byte[] bytes = exchange.getRequestBody().readNBytes(readLimit);
        if (bytes.length > maxRequestBodyBytes) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, 413, Map.of(
                    "error", "Request body exceeds maximum size of " + maxRequestBodyBytes + " bytes"));
            return null;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private JsonNode parseJsonObject(HttpExchange exchange) throws IOException {
        String body = readRequestBodyUtf8(exchange);
        if (body == null) {
            return null;
        }
        if (body.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Request body must not be empty"));
            return null;
        }
        try {
            JsonNode node = AgUiSseCodec.objectMapper().readTree(body);
            if (node == null || !node.isObject()) {
                sendJson(exchange, 400, Map.of("error", "Request body must be a JSON object"));
                return null;
            }
            return node;
        } catch (IOException e) {
            sendJson(exchange, 400, Map.of("error", "Invalid JSON body: " + e.getMessage()));
            return null;
        }
    }

    private void sendJson(HttpExchange exchange, int status, Map<String, Object> payload) throws IOException {
        sendJsonObject(exchange, status, new LinkedHashMap<>(payload));
    }

    private void sendJsonObject(HttpExchange exchange, int status, Object payload) throws IOException {
        applyCorsHeaders(exchange.getResponseHeaders());
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = AgUiSseCodec.objectMapper().writeValueAsBytes(payload);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }

    private void applyCorsHeaders(Headers headers) {
        if (corsAllowOrigin != null && !corsAllowOrigin.isBlank()) {
            headers.set("Access-Control-Allow-Origin", corsAllowOrigin);
        }
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", corsAllowHeaders);
    }

    private static String relativePath(HttpExchange exchange) {
        String contextPath = exchange.getHttpContext().getPath();
        String fullPath = exchange.getRequestURI().getPath();
        if (fullPath == null) {
            return "";
        }
        if (contextPath == null || contextPath.isEmpty() || "/".equals(contextPath)) {
            return fullPath;
        }
        String normalizedContext = contextPath.endsWith("/")
                ? contextPath.substring(0, contextPath.length() - 1)
                : contextPath;
        if (fullPath.startsWith(normalizedContext)) {
            return fullPath.substring(normalizedContext.length());
        }
        return fullPath;
    }

    private static boolean isKnownPostRoute(String relPath) {
        return switch (relPath) {
            case "", "/", "/run", "/steer", "/follow-up", "/abort", "/approve" -> true;
            default -> false;
        };
    }

    private static String matchSegmentRoute(String relPath, String prefix, String suffix) {
        if (relPath == null || !relPath.startsWith(prefix) || !relPath.endsWith(suffix)) {
            return null;
        }
        int start = prefix.length();
        int end = relPath.length() - suffix.length();
        if (end <= start) {
            return null;
        }
        String segment = relPath.substring(start, end);
        if (segment.indexOf('/') >= 0 || segment.isBlank()) {
            return null;
        }
        return URLDecoder.decode(segment, StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseQueryParams(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return Map.of();
        }
        Map<String, String> params = new LinkedHashMap<>();
        String[] pairs = rawQuery.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String val = eq >= 0 ? pair.substring(eq + 1) : "";
            params.put(
                    URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(val, StandardCharsets.UTF_8));
        }
        return params;
    }

    private static long parseAfterSequenceId(String lastEventIdHeader, String afterSeqQuery) {
        String raw = (lastEventIdHeader != null && !lastEventIdHeader.isBlank())
                ? lastEventIdHeader.trim()
                : (afterSeqQuery != null && !afterSeqQuery.isBlank() ? afterSeqQuery.trim() : null);
        if (raw == null) {
            return 0L;
        }
        try {
            long parsed = Long.parseLong(raw);
            if (parsed < 0L) {
                throw new IllegalArgumentException("Sequence cursor must be >= 0: " + raw);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid numeric sequence cursor: " + raw, ex);
        }
    }

    private static boolean wantsJsonOnly(HttpExchange exchange) {
        String accept = exchange.getRequestHeaders().getFirst("Accept");
        if (accept == null || accept.isBlank()) {
            return false;
        }
        String lower = accept.toLowerCase(Locale.ROOT);
        return lower.contains("application/json")
                && !lower.contains("text/event-stream")
                && !lower.contains("*/*");
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static String extractModifiedArgumentsJson(JsonNode node) {
        boolean hasModObj = node.has("modifiedArguments") && !node.get("modifiedArguments").isNull();
        boolean hasModStr = node.has("modifiedArgumentsJson") && !node.get("modifiedArgumentsJson").isNull();
        if (hasModObj && hasModStr) {
            throw new IllegalArgumentException("Specify either 'modifiedArguments' or 'modifiedArgumentsJson', not both");
        }
        if (hasModObj) {
            JsonNode modNode = node.get("modifiedArguments");
            if (!modNode.isObject()) {
                throw new IllegalArgumentException("Field 'modifiedArguments' must be a JSON object");
            }
            try {
                return AgUiSseCodec.objectMapper().writeValueAsString(modNode);
            } catch (IOException e) {
                throw new IllegalArgumentException("Invalid 'modifiedArguments': " + e.getMessage(), e);
            }
        }
        if (hasModStr) {
            JsonNode strNode = node.get("modifiedArgumentsJson");
            if (!strNode.isTextual()) {
                throw new IllegalArgumentException("Field 'modifiedArgumentsJson' must be a JSON string");
            }
            String raw = strNode.asText();
            if (raw.isBlank()) {
                throw new IllegalArgumentException("Field 'modifiedArgumentsJson' must not be blank");
            }
            try {
                JsonNode parsed = AgUiSseCodec.objectMapper().readTree(raw);
                if (parsed == null || !parsed.isObject()) {
                    throw new IllegalArgumentException("Field 'modifiedArgumentsJson' must encode a JSON object");
                }
                return AgUiSseCodec.objectMapper().writeValueAsString(parsed);
            } catch (IOException e) {
                throw new IllegalArgumentException("Invalid 'modifiedArgumentsJson': " + e.getMessage(), e);
            }
        }
        return null;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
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
