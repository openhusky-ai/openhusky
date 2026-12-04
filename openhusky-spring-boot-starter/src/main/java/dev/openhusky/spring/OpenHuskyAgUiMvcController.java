package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiRunInput;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.agui.ApprovalConflictException;
import dev.openhusky.agui.ApprovalNotFoundException;
import dev.openhusky.agui.ConcurrentRunException;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.ThreadStatus;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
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
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionSummary;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 * on JDK 21 virtual threads with {@link ReentrantLock}-guarded writes/heartbeats,
 * fail-closed authentication via {@link SpringAgUiPrincipalResolver}, and full RFC-014
 * stateless multi-pod endpoint parity ({@code /run}, {@code /steer}, {@code /follow-up},
 * {@code /abort}, {@code /approve}, {@code /runs/{runId}/stream}, {@code /threads/{threadId}/status}).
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

        CompletableFuture<EarlyJsonResponse> startupOutcome = new CompletableFuture<>();
        MvcSseBridge bridge = new MvcSseBridge(
                input.effectiveThreadId(), disconnectPolicy, true, startupOutcome);
        bridge.startHeartbeat();

        HuskyExecutors.startThread("openhusky-mvc-agui-" + input.effectiveThreadId(), () -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                RunResult result = runner.runSequenced(
                        input, principal, runOptions, controller.signal(), bridge.sequencedSink());
                if (result != null
                        && result.terminationReason() == RunTerminationReason.QUEUED
                        && !bridge.firstEventSeen()) {
                    ConcurrentRunPolicy effectivePolicy = runOptions.concurrentRunPolicy() != null
                            ? runOptions.concurrentRunPolicy()
                            : runner.runtime().concurrentRunPolicy();
                    String mode = effectivePolicy == ConcurrentRunPolicy.FOLLOW_UP ? "follow_up" : "steer";
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("status", "queued");
                    payload.put("threadId", input.effectiveThreadId());
                    payload.put("mode", mode);
                    startupOutcome.complete(new EarlyJsonResponse(HttpStatus.ACCEPTED, payload));
                    return;
                }
            } catch (RuntimeShuttingDownException ex) {
                log.debug("AG-UI runtime shutting down for threadId={}", input.threadId(), ex);
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.SERVICE_UNAVAILABLE, messageOrDefault(ex, "Service Unavailable")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (ConcurrentRunException | PendingApprovalConflictException ex) {
                log.debug("AG-UI run conflict for threadId={}", input.threadId(), ex);
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.CONFLICT, messageOrDefault(ex, "Conflict")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (SessionAccessDeniedException ex) {
                log.debug("AG-UI access denied for threadId={}", input.threadId(), ex);
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (AgUiAuthException ex) {
                log.debug("AG-UI auth failed for threadId={}", input.threadId(), ex);
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.valueOf(ex.statusCode()), messageOrDefault(ex, "Unauthorized")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (SessionCorruptionException | IllegalArgumentException ex) {
                log.debug("AG-UI invalid request for threadId={}", input.threadId(), ex);
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.BAD_REQUEST, messageOrDefault(ex, "Bad Request")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (IllegalStateException ex) {
                log.debug("AG-UI conflict for threadId={}", input.threadId(), ex);
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.CONFLICT, messageOrDefault(ex, "Conflict")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (Exception ex) {
                log.debug("AG-UI run failed for threadId={}", input.threadId(), ex);
                bridge.emitRunErrorIfNeeded(ex);
                startupOutcome.complete(null);
            } finally {
                bridge.finish();
            }
        });

        return awaitStartupOutcome(response, bridge, startupOutcome);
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
        String instruction = firstNonBlank(
                textOrNull(node, "instruction"),
                textOrNull(node, "message"),
                textOrNull(node, "text"));
        if (threadId == null || threadId.isBlank() || instruction == null || instruction.isBlank()) {
            return jsonError(HttpStatus.BAD_REQUEST, "Fields 'threadId' and 'instruction' are required");
        }
        try {
            boolean accepted = principal != null
                    ? runner.steer(threadId, principal, instruction)
                    : runner.steer(threadId, instruction);
            return ResponseEntity.ok(Map.of("accepted", accepted));
        } catch (SessionAccessDeniedException ex) {
            return jsonError(HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
        }
    }

    @PostMapping("/follow-up")
    public ResponseEntity<Map<String, Object>> followUp(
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
        String message = firstNonBlank(
                textOrNull(node, "message"),
                textOrNull(node, "text"),
                textOrNull(node, "instruction"));
        if (threadId == null || threadId.isBlank() || message == null || message.isBlank()) {
            return jsonError(HttpStatus.BAD_REQUEST, "Fields 'threadId' and 'message' are required");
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
                RunOptions resolved = runOptionsResolver.resolve(request, syntheticInput, principal);
                if (resolved != null) {
                    runOptions = resolved;
                }
            } catch (AgUiAuthException ex) {
                return jsonError(HttpStatus.valueOf(ex.statusCode()), messageOrDefault(ex, "Unauthorized"));
            } catch (SessionAccessDeniedException ex) {
                return jsonError(HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
            } catch (IllegalArgumentException ex) {
                return jsonError(HttpStatus.BAD_REQUEST, messageOrDefault(ex, "Bad Request"));
            }
        }
        try {
            boolean accepted = runner.followUp(threadId, principal, message, runOptions);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("status", "queued");
            payload.put("threadId", threadId);
            payload.put("accepted", accepted);
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload);
        } catch (SessionAccessDeniedException ex) {
            return jsonError(HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
        } catch (RuntimeShuttingDownException ex) {
            return jsonError(HttpStatus.SERVICE_UNAVAILABLE, messageOrDefault(ex, "Service Unavailable"));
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
        String runId = textOrNull(node, "runId");
        String reason = textOrNull(node, "reason");
        String effectiveReason = (reason == null || reason.isBlank()) ? "Aborted by client" : reason;
        try {
            boolean aborted = runner.abort(threadId, runId, principal, effectiveReason);
            return ResponseEntity.ok(Map.of("aborted", aborted));
        } catch (SessionAccessDeniedException ex) {
            return jsonError(HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
        }
    }

    @PostMapping("/approve")
    public SseEmitter approve(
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
        JsonNode node = parseJsonObject(rawBody);
        if (node == null) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, "Request body must be a valid JSON object");
            return null;
        }
        String approvalId = textOrNull(node, "approvalId");
        String decisionRaw = textOrNull(node, "decision");
        if (approvalId == null || approvalId.isBlank() || decisionRaw == null || decisionRaw.isBlank()) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, "Fields 'approvalId' and 'decision' are required");
            return null;
        }
        String reason = textOrNull(node, "reason");
        String modifiedJson;
        try {
            modifiedJson = extractModifiedArgumentsJson(node);
        } catch (IllegalArgumentException ex) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, ex.getMessage());
            return null;
        }
        final ApprovalDecision decision;
        switch (decisionRaw.trim().toUpperCase(Locale.ROOT)) {
            case "APPROVE_ONCE" -> decision = modifiedJson != null
                    ? ApprovalDecision.approveOnceWithModifiedArgs(modifiedJson)
                    : ApprovalDecision.approveOnce();
            case "APPROVE_SESSION" -> {
                if (modifiedJson != null) {
                    writeJsonError(response, HttpStatus.BAD_REQUEST,
                            "Modified arguments are only supported with APPROVE_ONCE");
                    return null;
                }
                decision = ApprovalDecision.approveForSession();
            }
            case "REJECT" -> {
                if (modifiedJson != null) {
                    writeJsonError(response, HttpStatus.BAD_REQUEST,
                            "Modified arguments are only supported with APPROVE_ONCE");
                    return null;
                }
                decision = ApprovalDecision.reject(reason);
            }
            default -> {
                writeJsonError(response, HttpStatus.BAD_REQUEST, "Invalid decision: " + decisionRaw);
                return null;
            }
        }

        // 1. Active local blocking approval takes precedence when present.
        if (runner.approvalBroker() != null && runner.approvalBroker().hasPending(approvalId)) {
            try {
                boolean resolved = principal != null
                        ? runner.approve(approvalId, decision, principal)
                        : runner.approve(approvalId, decision);
                writeJson(response, HttpStatus.OK, Map.of("resolved", resolved));
            } catch (SessionAccessDeniedException ex) {
                writeJsonError(response, HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
            }
            return null;
        }

        // 2. Archetype B Suspend/Resume HITL path.
        String threadId = textOrNull(node, "threadId");
        boolean suspendMode = runner.runtime().approvalMode() == ApprovalMode.SUSPEND
                || (threadId != null && !threadId.isBlank() && hasSuspendedApprovalRecord(threadId, approvalId));
        if (!suspendMode) {
            writeJson(response, HttpStatus.OK, Map.of("resolved", false));
            return null;
        }

        String resolvedThreadId = threadId;
        if (resolvedThreadId == null || resolvedThreadId.isBlank()) {
            Optional<String> found = findThreadIdForApproval(approvalId);
            if (found.isEmpty()) {
                writeJsonError(response, HttpStatus.NOT_FOUND, "Pending approval not found: " + approvalId);
                return null;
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
                RunOptions resolved = runOptionsResolver.resolve(request, syntheticInput, principal);
                runOptions = resolved != null ? resolved : RunOptions.empty();
            } else {
                runOptions = RunOptions.empty();
            }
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

        if (wantsJsonOnly(request)) {
            handleSuspendApproveJson(response, resolvedThreadId, approvalId, decision, principal, runOptions);
            return null;
        }
        return handleSuspendApproveSse(response, resolvedThreadId, approvalId, decision, principal, runOptions);
    }

    @GetMapping("/runs/{runId}/stream")
    public SseEmitter streamRun(
            HttpServletRequest request,
            HttpServletResponse response,
            @PathVariable("runId") String runId,
            @RequestParam(name = "threadId", required = false) String threadIdParam,
            @RequestParam(name = "afterSeq", required = false) String afterSeqParam,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventIdHeader
    ) throws IOException {
        final Principal principal;
        try {
            principal = authenticate(request);
        } catch (AgUiAuthException ex) {
            writeJsonError(response, HttpStatus.valueOf(ex.statusCode()), messageOrDefault(ex, "Unauthorized"));
            return null;
        }

        final long afterSeq;
        try {
            afterSeq = parseAfterSequenceId(lastEventIdHeader, afterSeqParam);
        } catch (IllegalArgumentException ex) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, ex.getMessage());
            return null;
        }

        String effectiveThreadId = (threadIdParam != null && !threadIdParam.isBlank())
                ? threadIdParam
                : runner.eventStreamLog().threadIdForRun(runId).orElse(null);

        if (principal != null && effectiveThreadId != null) {
            try {
                runner.getThreadStatus(effectiveThreadId, principal);
            } catch (SessionAccessDeniedException ex) {
                writeJsonError(response, HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
                return null;
            }
        }

        if (!runner.eventStreamLog().hasCursor(runId, afterSeq)
                && !runner.eventStreamLog().isTerminal(runId)
                && effectiveThreadId == null) {
            writeJsonError(response, HttpStatus.NOT_FOUND, "Run stream not found: " + runId);
            return null;
        }

        response.setHeader("X-Accel-Buffering", "no");

        // For stream tailers, a client disconnect aborts only the tailer's local signal, never the active run.
        MvcSseBridge bridge = new MvcSseBridge(
                effectiveThreadId != null ? effectiveThreadId : runId,
                OpenHuskyProperties.Agui.Mvc.DisconnectPolicy.ABORT,
                false,
                null);
        bridge.startHeartbeat();

        String resolvedThreadId = effectiveThreadId;
        HuskyExecutors.startThread("openhusky-mvc-agui-stream-" + runId, () -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                runner.streamRun(
                        runId, resolvedThreadId, principal, afterSeq, controller.signal(), bridge.sequencedSink());
            } catch (Exception ex) {
                log.debug("AG-UI stream tail failed for runId={}", runId, ex);
                bridge.emitRunErrorIfNeeded(ex);
            } finally {
                bridge.finish();
            }
        });

        return bridge.emitter();
    }

    @GetMapping("/threads/{threadId}/status")
    public ResponseEntity<Object> threadStatus(
            HttpServletRequest request,
            @PathVariable("threadId") String threadId
    ) {
        final Principal principal;
        try {
            principal = authenticate(request);
        } catch (AgUiAuthException ex) {
            return ResponseEntity.status(HttpStatus.valueOf(ex.statusCode()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", messageOrDefault(ex, "Unauthorized")));
        }
        try {
            ThreadStatus status = principal != null
                    ? runner.getThreadStatus(threadId, principal)
                    : runner.getThreadStatus(threadId);
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(status);
        } catch (SessionAccessDeniedException ex) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", messageOrDefault(ex, "Forbidden")));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", messageOrDefault(ex, "Bad Request")));
        }
    }

    private void handleSuspendApproveJson(
            HttpServletResponse response,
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
            writeJson(response, HttpStatus.OK, payload);
        } catch (ApprovalConflictException | ConcurrentRunException ex) {
            writeJsonError(response, HttpStatus.CONFLICT, messageOrDefault(ex, "Conflict"));
        } catch (ApprovalNotFoundException ex) {
            writeJsonError(response, HttpStatus.NOT_FOUND, messageOrDefault(ex, "Not Found"));
        } catch (SessionAccessDeniedException ex) {
            writeJsonError(response, HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden"));
        } catch (RuntimeShuttingDownException ex) {
            writeJsonError(response, HttpStatus.SERVICE_UNAVAILABLE, messageOrDefault(ex, "Service Unavailable"));
        } catch (IllegalArgumentException ex) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, messageOrDefault(ex, "Bad Request"));
        }
    }

    private SseEmitter handleSuspendApproveSse(
            HttpServletResponse response,
            String threadId,
            String approvalId,
            ApprovalDecision decision,
            Principal principal,
            RunOptions runOptions
    ) throws IOException {
        CompletableFuture<EarlyJsonResponse> startupOutcome = new CompletableFuture<>();
        MvcSseBridge bridge = new MvcSseBridge(threadId, disconnectPolicy, true, startupOutcome);
        bridge.startHeartbeat();

        HuskyExecutors.startThread("openhusky-mvc-agui-approve-" + threadId, () -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                runner.resumeApprovalSequenced(
                        threadId, approvalId, decision, principal, runOptions, controller.signal(),
                        bridge.sequencedSink());
            } catch (ApprovalConflictException | ConcurrentRunException ex) {
                log.debug("AG-UI approval conflict for threadId={} approvalId={}", threadId, approvalId, ex);
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.CONFLICT, messageOrDefault(ex, "Conflict")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (ApprovalNotFoundException ex) {
                log.debug("AG-UI approval not found for threadId={} approvalId={}", threadId, approvalId, ex);
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.NOT_FOUND, messageOrDefault(ex, "Not Found")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (SessionAccessDeniedException ex) {
                log.debug("AG-UI approval access denied for threadId={}", threadId, ex);
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.FORBIDDEN, messageOrDefault(ex, "Forbidden")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (RuntimeShuttingDownException ex) {
                log.debug("AG-UI runtime shutting down during approval resume for threadId={}", threadId, ex);
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.SERVICE_UNAVAILABLE, messageOrDefault(ex, "Service Unavailable")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (IllegalArgumentException ex) {
                if (!bridge.firstEventSeen()) {
                    startupOutcome.complete(EarlyJsonResponse.error(
                            HttpStatus.BAD_REQUEST, messageOrDefault(ex, "Bad Request")));
                    return;
                }
                bridge.emitRunErrorIfNeeded(ex);
            } catch (Exception ex) {
                log.debug("AG-UI approval resume failed for threadId={}", threadId, ex);
                bridge.emitRunErrorIfNeeded(ex);
                startupOutcome.complete(null);
            } finally {
                bridge.finish();
            }
        });

        return awaitStartupOutcome(response, bridge, startupOutcome);
    }

    private SseEmitter awaitStartupOutcome(
            HttpServletResponse response,
            MvcSseBridge bridge,
            CompletableFuture<EarlyJsonResponse> startupOutcome
    ) throws IOException {
        try {
            EarlyJsonResponse early = startupOutcome.get();
            if (early != null) {
                writeJson(response, early.status(), early.body());
                return null;
            }
            response.setHeader("X-Accel-Buffering", "no");
            return bridge.emitter();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            bridge.cancelHeartbeat();
            bridge.signalController().abort("Servlet thread interrupted");
            writeJsonError(response, HttpStatus.INTERNAL_SERVER_ERROR, "Interrupted while starting AG-UI run");
            return null;
        } catch (ExecutionException e) {
            bridge.cancelHeartbeat();
            bridge.signalController().abort("Startup failure");
            writeJsonError(response, HttpStatus.INTERNAL_SERVER_ERROR, "Failed to start AG-UI run");
            return null;
        }
    }

    private boolean hasSuspendedApprovalRecord(String threadId, String approvalId) {
        if (threadId == null || threadId.isBlank() || approvalId == null || approvalId.isBlank()) {
            return false;
        }
        if (runner.runtime().sessionStore().getHeader(threadId).isEmpty()) {
            return false;
        }
        List<SessionEntry> branch = runner.runtime().sessionStore().getActiveBranch(threadId);
        for (int i = branch.size() - 1; i >= 0; i--) {
            SessionEntry entry = branch.get(i);
            if (entry instanceof SessionEntry.PendingApprovalEntry pa && approvalId.equals(pa.approvalId())) {
                return true;
            }
        }
        return false;
    }

    private Optional<String> findThreadIdForApproval(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        List<SessionSummary> sessions = runner.runtime().sessionStore()
                .list(SessionQuery.builder().limit(500).build());
        for (SessionSummary summary : sessions) {
            if (hasSuspendedApprovalRecord(summary.id(), approvalId)) {
                return Optional.of(summary.id());
            }
        }
        return Optional.empty();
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

    private final class MvcSseBridge {
        private final String logId;
        private final OpenHuskyProperties.Agui.Mvc.DisconnectPolicy effectiveDisconnectPolicy;
        private final boolean heartbeatRequiresFirstEvent;
        private final CompletableFuture<EarlyJsonResponse> startupOutcome;
        private final SseEmitter emitter = new SseEmitter(0L);
        private final ReentrantLock writeLock = new ReentrantLock();
        private final AtomicBoolean firstEventSeen = new AtomicBoolean(false);
        private final AtomicBoolean runErrorEmitted = new AtomicBoolean(false);
        private final AtomicBoolean streamBroken = new AtomicBoolean(false);
        private final AtomicBoolean runCompleted = new AtomicBoolean(false);
        private final AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
        private final AbortSignal.Controller signalController = AbortSignal.create();

        MvcSseBridge(
                String logId,
                OpenHuskyProperties.Agui.Mvc.DisconnectPolicy effectiveDisconnectPolicy,
                boolean heartbeatRequiresFirstEvent,
                CompletableFuture<EarlyJsonResponse> startupOutcome
        ) {
            this.logId = logId;
            this.effectiveDisconnectPolicy = effectiveDisconnectPolicy;
            this.heartbeatRequiresFirstEvent = heartbeatRequiresFirstEvent;
            this.startupOutcome = startupOutcome;

            this.emitter.onTimeout(() -> handleDisconnect("SSE timeout"));
            this.emitter.onError(ex -> handleDisconnect("SSE client disconnected: " + messageOrDefault(ex, "error")));
            this.emitter.onCompletion(() -> {
                writeLock.lock();
                try {
                    runCompleted.set(true);
                    cancelHeartbeat();
                } finally {
                    writeLock.unlock();
                }
            });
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

        void cancelHeartbeat() {
            ScheduledFuture<?> future = heartbeatFutureRef.getAndSet(null);
            if (future != null) {
                future.cancel(false);
            }
        }

        private void handleDisconnect(String reason) {
            streamBroken.set(true);
            cancelHeartbeat();
            if (effectiveDisconnectPolicy == OpenHuskyProperties.Agui.Mvc.DisconnectPolicy.ABORT) {
                signalController.abort(reason);
            } else {
                log.debug("SSE client disconnected for id={} ({}); detaching while run continues", logId, reason);
            }
        }

        Consumer<EventStreamLog.SequencedEvent> sequencedSink() {
            return se -> {
                if (streamBroken.get()) {
                    return;
                }
                if (se.event() instanceof AgUiEvent.RunError) {
                    runErrorEmitted.set(true);
                }
                String json = AgUiSseCodec.encodeJson(se.event());
                SseEmitter.SseEventBuilder eventBuilder = SseEmitter.event().data(json);
                if (se.sequenceId() > 0L) {
                    eventBuilder.id(Long.toString(se.sequenceId()));
                }
                writeLock.lock();
                try {
                    if (streamBroken.get() || runCompleted.get()) {
                        return;
                    }
                    emitter.send(eventBuilder);
                    firstEventSeen.set(true);
                    if (startupOutcome != null) {
                        startupOutcome.complete(null);
                    }
                } catch (IOException | IllegalStateException ioe) {
                    firstEventSeen.set(true);
                    if (startupOutcome != null) {
                        startupOutcome.complete(null);
                    }
                    handleDisconnect("Client disconnected: " + ioe.getMessage());
                } finally {
                    writeLock.unlock();
                }
            };
        }

        void startHeartbeat() {
            if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
                return;
            }
            long intervalNanos = heartbeatInterval.toNanos();
            ScheduledFuture<?> future = HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
                if (streamBroken.get() || runCompleted.get()) {
                    cancelHeartbeat();
                    return;
                }
                if (!writeLock.tryLock()) {
                    return;
                }
                try {
                    if (streamBroken.get() || runCompleted.get()) {
                        return;
                    }
                    if (heartbeatRequiresFirstEvent && !firstEventSeen.get()) {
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
            if (streamBroken.get() || runCompleted.get()) {
                cancelHeartbeat();
            }
        }

        void emitRunErrorIfNeeded(Exception ex) {
            if (!streamBroken.get() && !runErrorEmitted.get()) {
                sequencedSink().accept(new EventStreamLog.SequencedEvent(
                        0L,
                        new AgUiEvent.RunError(
                                messageOrDefault(ex, "Run failed"),
                                ex.getClass().getName(),
                                System.currentTimeMillis(),
                                Map.of()
                        )));
            }
        }

        void finish() {
            writeLock.lock();
            try {
                runCompleted.set(true);
                cancelHeartbeat();
            } finally {
                writeLock.unlock();
            }
            if (startupOutcome != null) {
                if (!startupOutcome.isDone()) {
                    startupOutcome.complete(null);
                }
                if (startupOutcome.getNow(null) == null) {
                    emitter.complete();
                }
            } else {
                emitter.complete();
            }
        }
    }

    private record EarlyJsonResponse(HttpStatus status, Map<String, Object> body) {
        static EarlyJsonResponse error(HttpStatus status, String message) {
            return new EarlyJsonResponse(status, Map.of("error", message));
        }
    }

    private static boolean wantsJsonOnly(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        if (accept == null || accept.isBlank()) {
            return false;
        }
        String lower = accept.toLowerCase(Locale.ROOT);
        return lower.contains("application/json")
                && !lower.contains("text/event-stream")
                && !lower.contains("*/*");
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

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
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

    private static void writeJsonError(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        writeJson(response, status, Map.of("error", message));
    }

    private static void writeJson(HttpServletResponse response, HttpStatus status, Map<String, Object> body) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        byte[] bytes = MAPPER.writeValueAsBytes(body);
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
