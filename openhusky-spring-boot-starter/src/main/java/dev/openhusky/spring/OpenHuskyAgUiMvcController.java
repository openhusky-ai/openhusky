package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiRunInput;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionCorruptionException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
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
import java.util.function.Consumer;

/**
 * Thin Spring MVC {@link RestController} bridging {@link AgUiRunner} to {@link SseEmitter}
 * on JDK 21 virtual threads with {@link ReentrantLock}-guarded writes/heartbeats and
 * fail-closed authentication via {@link SpringAgUiPrincipalResolver}.
 */
@RestController
@RequestMapping("${openhusky.agui.mvc.base-path:/agui}")
public class OpenHuskyAgUiMvcController {

    private static final Logger log = LoggerFactory.getLogger(OpenHuskyAgUiMvcController.class);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ScheduledExecutorService HEARTBEAT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "openhusky-spring-agui-heartbeat");
                thread.setDaemon(true);
                return thread;
            });

    private final AgUiRunner runner;
    private final SpringAgUiPrincipalResolver principalResolver;
    private final SpringAgUiRunOptionsResolver runOptionsResolver;
    private final boolean allowAnonymous;
    private final Duration heartbeatInterval;
    private final OpenHuskyProperties.Agui.Mvc.DisconnectPolicy disconnectPolicy;

    public OpenHuskyAgUiMvcController(
            AgUiRunner runner,
            SpringAgUiPrincipalResolver principalResolver,
            OpenHuskyProperties properties
    ) {
        this(runner, principalResolver, properties, null);
    }

    public OpenHuskyAgUiMvcController(
            AgUiRunner runner,
            SpringAgUiPrincipalResolver principalResolver,
            OpenHuskyProperties properties,
            SpringAgUiRunOptionsResolver runOptionsResolver
    ) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.principalResolver = principalResolver;
        this.runOptionsResolver = runOptionsResolver;
        OpenHuskyProperties.Agui.Mvc mvc = Objects.requireNonNull(properties, "properties").getAgui().getMvc();
        this.allowAnonymous = mvc.isAllowAnonymous();
        this.heartbeatInterval = mvc.getHeartbeatInterval();
        this.disconnectPolicy = mvc.getDisconnectPolicy();
    }

    @PostMapping(path = {"", "/", "/run"})
    public SseEmitter run(
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestBody(required = false) String rawBody
    ) throws IOException {
        final Principal principal;
        try {
            principal = authenticate(request);
        } catch (AgUiAuthException ex) {
            writeJsonError(response, HttpStatus.valueOf(ex.statusCode()), messageOrDefault(ex, "Unauthorized"));
            return null;
        }

        final AgUiRunInput input;
        try {
            input = AgUiRunInput.fromJson(rawBody);
            if (input.extractLatestUserMessage().isEmpty()) {
                writeJsonError(response, HttpStatus.BAD_REQUEST, "Request must contain at least one user message");
                return null;
            }
        } catch (IllegalArgumentException ex) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, messageOrDefault(ex, "Bad Request"));
            return null;
        }

        final RunOptions runOptions;
        try {
            RunOptions resolved = runOptionsResolver != null
                    ? runOptionsResolver.resolve(request, input, principal)
                    : RunOptions.empty();
            runOptions = resolved != null ? resolved : RunOptions.empty();
        } catch (AgUiAuthException ex) {
            writeJsonError(response, HttpStatus.valueOf(ex.statusCode()), messageOrDefault(ex, "Unauthorized"));
            return null;
        } catch (SessionAccessDeniedException ex) {
            writeJsonError(response, HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
            return null;
        } catch (IllegalArgumentException ex) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, messageOrDefault(ex, "Bad Request"));
            return null;
        }

        SseEmitter emitter = new SseEmitter(0L);
        ReentrantLock writeLock = new ReentrantLock();
        AtomicBoolean firstEventSeen = new AtomicBoolean(false);
        AtomicBoolean runErrorEmitted = new AtomicBoolean(false);
        AtomicBoolean streamBroken = new AtomicBoolean(false);
        AtomicBoolean runCompleted = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
        CompletableFuture<EarlyError> startupOutcome = new CompletableFuture<>();
        AbortSignal.Controller signalController = AbortSignal.create();

        Runnable cancelHeartbeat = () -> {
            ScheduledFuture<?> future = heartbeatFutureRef.getAndSet(null);
            if (future != null) {
                future.cancel(false);
            }
        };

        Consumer<String> handleDisconnect = reason -> {
            streamBroken.set(true);
            cancelHeartbeat.run();
            if (disconnectPolicy == OpenHuskyProperties.Agui.Mvc.DisconnectPolicy.ABORT) {
                signalController.abort(reason);
            } else {
                log.debug("SSE client disconnected for threadId={} ({}); detaching while run continues",
                        input.threadId(), reason);
            }
        };

        emitter.onTimeout(() -> handleDisconnect.accept("SSE timeout"));
        emitter.onError(ex -> handleDisconnect.accept("SSE client disconnected: " + messageOrDefault(ex, "error")));
        emitter.onCompletion(() -> {
            writeLock.lock();
            try {
                runCompleted.set(true);
                cancelHeartbeat.run();
            } finally {
                writeLock.unlock();
            }
        });

        Consumer<AgUiEvent> sink = event -> {
            if (streamBroken.get()) {
                return;
            }
            if (event instanceof AgUiEvent.RunError) {
                runErrorEmitted.set(true);
            }
            String json = AgUiSseCodec.encodeJson(event);
            writeLock.lock();
            try {
                if (streamBroken.get() || runCompleted.get()) {
                    return;
                }
                emitter.send(SseEmitter.event().data(json));
                firstEventSeen.set(true);
                startupOutcome.complete(null);
            } catch (IOException | IllegalStateException ioe) {
                firstEventSeen.set(true);
                startupOutcome.complete(null);
                handleDisconnect.accept("Client disconnected: " + ioe.getMessage());
            } finally {
                writeLock.unlock();
            }
        };

        if (heartbeatInterval != null && !heartbeatInterval.isZero() && !heartbeatInterval.isNegative()) {
            long intervalNanos = heartbeatInterval.toNanos();
            ScheduledFuture<?> future = HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
                if (streamBroken.get() || runCompleted.get()) {
                    cancelHeartbeat.run();
                    return;
                }
                if (!writeLock.tryLock()) {
                    return;
                }
                try {
                    if (streamBroken.get() || runCompleted.get() || !firstEventSeen.get()) {
                        return;
                    }
                    emitter.send(SseEmitter.event().comment("keepalive"));
                } catch (IOException | IllegalStateException ioe) {
                    handleDisconnect.accept("Heartbeat failed: " + ioe.getMessage());
                } finally {
                    writeLock.unlock();
                }
            }, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
            heartbeatFutureRef.set(future);
        }

        HuskyExecutors.startThread("openhusky-mvc-agui-" + input.effectiveThreadId(), () -> {
                    try (signalController) {
                        runner.run(input, principal, runOptions, signalController.signal(), sink);
                    } catch (SessionAccessDeniedException ex) {
                        log.debug("AG-UI access denied for threadId={}", input.threadId(), ex);
                        if (!firstEventSeen.get()) {
                            startupOutcome.complete(new EarlyError(HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden")));
                            return;
                        }
                        emitRunErrorIfNeeded(sink, streamBroken, runErrorEmitted, ex);
                    } catch (AgUiAuthException ex) {
                        log.debug("AG-UI auth failed for threadId={}", input.threadId(), ex);
                        if (!firstEventSeen.get()) {
                            startupOutcome.complete(new EarlyError(
                                    HttpStatus.valueOf(ex.statusCode()), messageOrDefault(ex, "Unauthorized")));
                            return;
                        }
                        emitRunErrorIfNeeded(sink, streamBroken, runErrorEmitted, ex);
                    } catch (SessionCorruptionException | IllegalArgumentException ex) {
                        log.debug("AG-UI invalid request for threadId={}", input.threadId(), ex);
                        if (!firstEventSeen.get()) {
                            startupOutcome.complete(new EarlyError(HttpStatus.BAD_REQUEST, messageOrDefault(ex, "Bad Request")));
                            return;
                        }
                        emitRunErrorIfNeeded(sink, streamBroken, runErrorEmitted, ex);
                    } catch (IllegalStateException ex) {
                        log.debug("AG-UI conflict for threadId={}", input.threadId(), ex);
                        if (!firstEventSeen.get()) {
                            startupOutcome.complete(new EarlyError(HttpStatus.CONFLICT, messageOrDefault(ex, "Conflict")));
                            return;
                        }
                        emitRunErrorIfNeeded(sink, streamBroken, runErrorEmitted, ex);
                    } catch (Exception ex) {
                        log.debug("AG-UI run failed for threadId={}", input.threadId(), ex);
                        emitRunErrorIfNeeded(sink, streamBroken, runErrorEmitted, ex);
                        startupOutcome.complete(null);
                    } finally {
                        writeLock.lock();
                        try {
                            runCompleted.set(true);
                            cancelHeartbeat.run();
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
                });

        try {
            EarlyError earlyError = startupOutcome.get();
            if (earlyError != null) {
                writeJsonError(response, earlyError.status(), earlyError.message());
                return null;
            }
            response.setHeader("X-Accel-Buffering", "no");
            return emitter;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelHeartbeat.run();
            signalController.abort("Servlet thread interrupted");
            writeJsonError(response, HttpStatus.INTERNAL_SERVER_ERROR, "Interrupted while starting AG-UI run");
            return null;
        } catch (ExecutionException e) {
            cancelHeartbeat.run();
            signalController.abort("Startup failure");
            writeJsonError(response, HttpStatus.INTERNAL_SERVER_ERROR, "Failed to start AG-UI run");
            return null;
        }
    }

    @PostMapping("/steer")
    public ResponseEntity<Map<String, Object>> steer(
            HttpServletRequest request,
            @RequestBody(required = false) String rawBody
    ) {
        final Principal principal;
        try {
            principal = authenticate(request);
        } catch (AgUiAuthException ex) {
            return jsonError(HttpStatus.valueOf(ex.statusCode()), messageOrDefault(ex, "Unauthorized"));
        }
        JsonNode node = parseJsonObject(rawBody);
        if (node == null) {
            return jsonError(HttpStatus.BAD_REQUEST, "Request body must be a valid JSON object");
        }
        String threadId = textOrNull(node, "threadId");
        String instruction = textOrNull(node, "instruction");
        if (threadId == null || threadId.isBlank() || instruction == null || instruction.isBlank()) {
            return jsonError(HttpStatus.BAD_REQUEST, "Fields 'threadId' and 'instruction' are required");
        }
        try {
            boolean accepted = principal != null
                    ? runner.steer(threadId, instruction, principal)
                    : runner.steer(threadId, instruction);
            return ResponseEntity.ok(Map.of("accepted", accepted));
        } catch (SessionAccessDeniedException ex) {
            return jsonError(HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
        }
    }

    @PostMapping("/abort")
    public ResponseEntity<Map<String, Object>> abort(
            HttpServletRequest request,
            @RequestBody(required = false) String rawBody
    ) {
        final Principal principal;
        try {
            principal = authenticate(request);
        } catch (AgUiAuthException ex) {
            return jsonError(HttpStatus.valueOf(ex.statusCode()), messageOrDefault(ex, "Unauthorized"));
        }
        JsonNode node = parseJsonObject(rawBody);
        if (node == null) {
            return jsonError(HttpStatus.BAD_REQUEST, "Request body must be a valid JSON object");
        }
        String threadId = textOrNull(node, "threadId");
        if (threadId == null || threadId.isBlank()) {
            return jsonError(HttpStatus.BAD_REQUEST, "Field 'threadId' is required");
        }
        String reason = textOrNull(node, "reason");
        String effectiveReason = (reason == null || reason.isBlank()) ? "Aborted by client" : reason;
        try {
            boolean aborted = principal != null
                    ? runner.abort(threadId, effectiveReason, principal)
                    : runner.abort(threadId, effectiveReason);
            return ResponseEntity.ok(Map.of("aborted", aborted));
        } catch (SessionAccessDeniedException ex) {
            return jsonError(HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
        }
    }

    @PostMapping("/approve")
    public ResponseEntity<Map<String, Object>> approve(
            HttpServletRequest request,
            @RequestBody(required = false) String rawBody
    ) {
        final Principal principal;
        try {
            principal = authenticate(request);
        } catch (AgUiAuthException ex) {
            return jsonError(HttpStatus.valueOf(ex.statusCode()), messageOrDefault(ex, "Unauthorized"));
        }
        JsonNode node = parseJsonObject(rawBody);
        if (node == null) {
            return jsonError(HttpStatus.BAD_REQUEST, "Request body must be a valid JSON object");
        }
        String approvalId = textOrNull(node, "approvalId");
        String decisionRaw = textOrNull(node, "decision");
        if (approvalId == null || approvalId.isBlank() || decisionRaw == null || decisionRaw.isBlank()) {
            return jsonError(HttpStatus.BAD_REQUEST, "Fields 'approvalId' and 'decision' are required");
        }
        String reason = textOrNull(node, "reason");
        String modifiedJson;
        try {
            modifiedJson = extractModifiedArgumentsJson(node);
        } catch (IllegalArgumentException ex) {
            return jsonError(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
        final ApprovalDecision decision;
        switch (decisionRaw.trim().toUpperCase(Locale.ROOT)) {
            case "APPROVE_ONCE" -> decision = modifiedJson != null
                    ? ApprovalDecision.approveOnceWithModifiedArgs(modifiedJson)
                    : ApprovalDecision.approveOnce();
            case "APPROVE_SESSION" -> {
                if (modifiedJson != null) {
                    return jsonError(HttpStatus.BAD_REQUEST, "Modified arguments are only supported with APPROVE_ONCE");
                }
                decision = ApprovalDecision.approveForSession();
            }
            case "REJECT" -> {
                if (modifiedJson != null) {
                    return jsonError(HttpStatus.BAD_REQUEST, "Modified arguments are only supported with APPROVE_ONCE");
                }
                decision = ApprovalDecision.reject(reason);
            }
            default -> {
                return jsonError(HttpStatus.BAD_REQUEST, "Invalid decision: " + decisionRaw);
            }
        }
        try {
            boolean resolved = principal != null
                    ? runner.approve(approvalId, decision, principal)
                    : runner.approve(approvalId, decision);
            return ResponseEntity.ok(Map.of("resolved", resolved));
        } catch (SessionAccessDeniedException ex) {
            return jsonError(HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
        }
    }

    private Principal authenticate(HttpServletRequest request) {
        if (principalResolver == null) {
            if (!allowAnonymous) {
                throw AgUiAuthException.unauthorized("Authentication required");
            }
            return null;
        }
        Principal resolved = principalResolver.resolve(request);
        if (resolved == null) {
            throw AgUiAuthException.unauthorized("Unauthorized");
        }
        return resolved;
    }

    private static void emitRunErrorIfNeeded(
            Consumer<AgUiEvent> sink,
            AtomicBoolean streamBroken,
            AtomicBoolean runErrorEmitted,
            Exception ex
    ) {
        if (!streamBroken.get() && !runErrorEmitted.get()) {
            sink.accept(new AgUiEvent.RunError(
                    messageOrDefault(ex, "Run failed"),
                    ex.getClass().getName(),
                    System.currentTimeMillis(),
                    Map.of()
            ));
        }
    }

    private static JsonNode parseJsonObject(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(rawBody);
            return (node != null && node.isObject()) ? node : null;
        } catch (IOException e) {
            return null;
        }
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
                return MAPPER.writeValueAsString(modNode);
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
                JsonNode parsed = MAPPER.readTree(raw);
                if (parsed == null || !parsed.isObject()) {
                    throw new IllegalArgumentException("Field 'modifiedArgumentsJson' must encode a JSON object");
                }
                return MAPPER.writeValueAsString(parsed);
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

    private record EarlyError(HttpStatus status, String message) {}

    private static void writeJsonError(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        byte[] bytes = MAPPER.writeValueAsBytes(Map.of("error", message));
        response.getOutputStream().write(bytes);
        response.flushBuffer();
    }

    private static ResponseEntity<Map<String, Object>> jsonError(HttpStatus status, String message) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", message));
    }

    private static String messageOrDefault(Throwable ex, String fallback) {
        if (ex == null) {
            return fallback;
        }
        String msg = ex.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }
}
