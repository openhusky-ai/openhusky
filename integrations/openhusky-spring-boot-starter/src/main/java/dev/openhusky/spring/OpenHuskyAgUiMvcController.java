package dev.openhusky.spring;

import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiHttpProtocol;
import dev.openhusky.agui.AgUiRunInput;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.ThreadStatus;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.durable.ReconciliationOutcome;
import dev.openhusky.core.durable.TurnView;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/**
 * Thin Spring MVC {@link RestController} bridging {@link AgUiRunner} to {@link SseEmitter}
 * via {@link SpringMvcSseBridge} and {@link AgUiHttpProtocol} with virtual-thread dispatch,
 * fail-closed authentication via {@link SpringAgUiPrincipalResolver}, bounded request body
 * protection (HTTP 413), async Servlet thread release ({@link DeferredResult}), and full RFC-014
 * stateless multi-pod endpoint parity ({@code /run}, {@code /steer}, {@code /follow-up},
 * {@code /abort}, {@code /approve}, {@code /runs/{runId}/stream}, {@code /threads/{threadId}/status}).
 */
@RestController
@RequestMapping("${openhusky.agui.mvc.base-path:/agui}")
public class OpenHuskyAgUiMvcController {

    private static final Logger log = LoggerFactory.getLogger(OpenHuskyAgUiMvcController.class);
    private static final ExecutorService ASYNC_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mvc-agui-async-");

    private final OpenHuskyAgUiRunnerRegistry runnerRegistry;
    private final SpringAgUiPrincipalResolver principalResolver;
    private final SpringAgUiRunOptionsResolver runOptionsResolver;
    private final boolean allowAnonymous;
    private final Duration heartbeatInterval;
    private final OpenHuskyProperties.Agui.Mvc.DisconnectPolicy disconnectPolicy;
    private final Duration startupTimeout;
    private final long sseTimeoutMillis;
    private final int maxRequestBodyBytes;

    public OpenHuskyAgUiMvcController(
            AgUiRunner runner,
            SpringAgUiPrincipalResolver principalResolver,
            OpenHuskyProperties properties,
            SpringAgUiRunOptionsResolver runOptionsResolver
    ) {
        this(
                OpenHuskyAgUiRunnerRegistry.single(
                        "default", Objects.requireNonNull(runner, "runner"), false),
                principalResolver,
                properties,
                runOptionsResolver
        );
    }

    public OpenHuskyAgUiMvcController(
            OpenHuskyAgUiRunnerRegistry runnerRegistry,
            SpringAgUiPrincipalResolver principalResolver,
            OpenHuskyProperties properties,
            SpringAgUiRunOptionsResolver runOptionsResolver
    ) {
        this.runnerRegistry = Objects.requireNonNull(runnerRegistry, "runnerRegistry");
        this.principalResolver = principalResolver;
        this.runOptionsResolver = runOptionsResolver;
        OpenHuskyProperties.Agui.Mvc mvc = Objects.requireNonNull(properties, "properties").getAgui().getMvc();
        this.allowAnonymous = mvc.isAllowAnonymous();
        this.heartbeatInterval = mvc.getHeartbeatInterval();
        this.disconnectPolicy = mvc.getDisconnectPolicy();
        this.startupTimeout = mvc.getStartupTimeout();
        this.sseTimeoutMillis = SpringMvcSseBridge.resolveSseTimeoutMillis(mvc.getSseTimeout());
        this.maxRequestBodyBytes = mvc.getMaxRequestBodyBytes();
    }

    @PostMapping(path = {"", "/", "/run"})
    public SseEmitter run(
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        return runInternal(null, request, response);
    }

    @PostMapping("/{agentName}/run")
    public SseEmitter runForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        return runInternal(agentName, request, response);
    }

    private SseEmitter runInternal(
            String agentName,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        final Principal principal;
        final AgUiRunner targetRunner;
        final AgUiRunInput input;
        final RunOptions runOptions;
        try {
            principal = authenticate(request);
            targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                writeJsonError(response, HttpStatus.NOT_FOUND, unknownAgentMessage(agentName));
                return null;
            }
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            input = AgUiRunInput.fromJson(rawBody);
            if (input.extractLatestUserMessage().isEmpty()) {
                writeJsonError(response, HttpStatus.BAD_REQUEST, "Request must contain at least one user message");
                return null;
            }
            runOptions = resolveRunOptions(request, input, principal);
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            writeJsonError(response, HttpStatus.PAYLOAD_TOO_LARGE, ex.getMessage());
            return null;
        } catch (RuntimeException ex) {
            if (writeMappedError(response, ex)) {
                return null;
            }
            throw ex;
        }

        SpringMvcSseBridge bridge = newAgUiBridge(input.effectiveThreadId(), disconnectPolicy, true);
        bridge.startHeartbeat();

        ASYNC_EXECUTOR.execute(() -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                RunResult result = targetRunner.runSequenced(
                        input, principal, runOptions, controller.signal(), sequencedSink(bridge));
                if (result != null
                        && result.terminationReason() == RunTerminationReason.QUEUED
                        && !bridge.firstEventSeen()) {
                    ConcurrentRunPolicy effectivePolicy = runOptions.concurrentRunPolicy() != null
                            ? runOptions.concurrentRunPolicy()
                            : targetRunner.runtime().concurrentRunPolicy();
                    Map<String, Object> payload = AgUiHttpProtocol.buildQueuedRunPayload(
                            input.effectiveThreadId(), effectivePolicy);
                    bridge.completeEarlyIfNoEvent(
                            SpringMvcSseBridge.EarlyJsonResponse.fromObject(HttpStatus.ACCEPTED, payload));
                    return;
                }
            } catch (Exception ex) {
                log.debug("AG-UI run failed for threadId={}", input.threadId(), ex);
                AgUiHttpProtocol.HttpError httpError = mapRunException(ex);
                if (httpError != null && bridge.completeEarlyIfNoEvent(toEarlyError(httpError))) {
                    return;
                }
                emitRunErrorIfNeeded(bridge, ex);
                bridge.completeStartupAsStream();
            } finally {
                bridge.finish();
            }
        });

        return awaitAgUiStartupOutcome(response, bridge);
    }

    @PostMapping("/steer")
    public ResponseEntity<Map<String, Object>> steer(HttpServletRequest request) throws IOException {
        return steerInternal(null, request);
    }

    @PostMapping("/{agentName}/steer")
    public ResponseEntity<Map<String, Object>> steerForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request
    ) throws IOException {
        return steerInternal(agentName, request);
    }

    private ResponseEntity<Map<String, Object>> steerInternal(
            String agentName,
            HttpServletRequest request
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            AgUiRunner targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                return notFoundEntity(agentName);
            }
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            AgUiHttpProtocol.SteerRequest req = AgUiHttpProtocol.parseSteerRequest(
                    AgUiHttpProtocol.parseJsonObject(rawBody));
            boolean accepted = targetRunner.steer(req.threadId(), principal, req.instruction());
            return ResponseEntity.ok(Map.of("accepted", accepted));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLargeEntity(ex);
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return error;
            }
            throw ex;
        }
    }

    @PostMapping("/follow-up")
    public ResponseEntity<Map<String, Object>> followUp(HttpServletRequest request) throws IOException {
        return followUpInternal(null, request);
    }

    @PostMapping("/{agentName}/follow-up")
    public ResponseEntity<Map<String, Object>> followUpForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request
    ) throws IOException {
        return followUpInternal(agentName, request);
    }

    private ResponseEntity<Map<String, Object>> followUpInternal(
            String agentName,
            HttpServletRequest request
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            AgUiRunner targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                return notFoundEntity(agentName);
            }
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            AgUiHttpProtocol.FollowUpRequest req = AgUiHttpProtocol.parseFollowUpRequest(
                    AgUiHttpProtocol.parseJsonObject(rawBody));
            RunOptions runOptions = resolveSyntheticRunOptions(
                    request,
                    req.threadId(),
                    List.of(new AgUiRunInput.InputMessage(null, "user", req.message())),
                    principal);
            boolean accepted = targetRunner.followUp(req.threadId(), principal, req.message(), runOptions);
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(AgUiHttpProtocol.buildFollowUpPayload(req.threadId(), accepted));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLargeEntity(ex);
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return error;
            }
            throw ex;
        }
    }

    @PostMapping("/abort")
    public ResponseEntity<Map<String, Object>> abort(HttpServletRequest request) throws IOException {
        return abortInternal(null, request);
    }

    @PostMapping("/{agentName}/abort")
    public ResponseEntity<Map<String, Object>> abortForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request
    ) throws IOException {
        return abortInternal(agentName, request);
    }

    private ResponseEntity<Map<String, Object>> abortInternal(
            String agentName,
            HttpServletRequest request
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            AgUiRunner targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                return notFoundEntity(agentName);
            }
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            AgUiHttpProtocol.AbortRequest req = AgUiHttpProtocol.parseAbortRequest(
                    AgUiHttpProtocol.parseJsonObject(rawBody));
            boolean aborted = targetRunner.abort(req.threadId(), req.runId(), principal, req.reason());
            return ResponseEntity.ok(Map.of("aborted", aborted));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLargeEntity(ex);
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return error;
            }
            throw ex;
        }
    }

    @PostMapping("/approve")
    public Object approve(
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        return approveInternal(null, request, response);
    }

    @PostMapping("/{agentName}/approve")
    public Object approveForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        return approveInternal(agentName, request, response);
    }

    private Object approveInternal(
            String agentName,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        final Principal principal;
        final AgUiRunner targetRunner;
        final AgUiHttpProtocol.ApproveRequest req;
        try {
            principal = authenticate(request);
            targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                return notFoundEntity(agentName);
            }
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            req = AgUiHttpProtocol.parseApproveRequest(AgUiHttpProtocol.parseJsonObject(rawBody));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLargeEntity(ex);
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return error;
            }
            throw ex;
        }

        // 1. Durable turn approval routing when DurableTurnRuntime is wired (RFC-028 §6.3, §7.2).
        if (targetRunner.durableTurnRuntime() != null) {
            String durableTurnId = (req.turnId() != null && !req.turnId().isBlank())
                    ? req.turnId()
                    : targetRunner.findDurableTurnIdForApproval(req.threadId(), req.approvalId()).orElse(null);
            if (durableTurnId != null) {
                return handleDurableApprove(targetRunner, request, response, durableTurnId, req, principal);
            }
        }

        // 2. Active local blocking approval takes precedence when present.
        if (targetRunner.approvalBroker() != null && targetRunner.approvalBroker().hasPending(req.approvalId())) {
            try {
                boolean resolved = principal != null
                        ? targetRunner.approve(req.approvalId(), req.decision(), principal)
                        : targetRunner.approve(req.approvalId(), req.decision());
                return ResponseEntity.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("resolved", resolved));
            } catch (RuntimeException ex) {
                ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
                if (error != null) {
                    return error;
                }
                throw ex;
            }
        }

        // 2. Archetype B Suspend/Resume HITL path.
        boolean suspendMode = targetRunner.runtime().approvalMode() == ApprovalMode.SUSPEND
                || (req.threadId() != null && !req.threadId().isBlank()
                && AgUiHttpProtocol.hasSuspendedApprovalRecord(targetRunner, req.threadId(), req.approvalId()));
        if (!suspendMode) {
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("resolved", false));
        }

        String resolvedThreadId = req.threadId();
        if (resolvedThreadId == null || resolvedThreadId.isBlank()) {
            Optional<String> found = AgUiHttpProtocol.findThreadIdForApproval(targetRunner, req.approvalId());
            if (found.isEmpty()) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Pending approval not found: " + req.approvalId()));
            }
            resolvedThreadId = found.get();
        }

        final RunOptions runOptions;
        try {
            runOptions = resolveSyntheticRunOptions(request, resolvedThreadId, List.of(), principal);
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return error;
            }
            throw ex;
        }

        if (AgUiHttpProtocol.wantsJsonOnly(request.getHeader("Accept"))) {
            return handleSuspendApproveJson(targetRunner, resolvedThreadId, req.approvalId(), req.decision(), principal, runOptions);
        }
        return handleSuspendApproveSse(targetRunner, response, resolvedThreadId, req.approvalId(), req.decision(), principal, runOptions);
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
        return streamRunInternal(null, request, response, runId, threadIdParam, afterSeqParam, lastEventIdHeader);
    }

    @GetMapping("/{agentName}/runs/{runId}/stream")
    public SseEmitter streamRunForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            HttpServletResponse response,
            @PathVariable("runId") String runId,
            @RequestParam(name = "threadId", required = false) String threadIdParam,
            @RequestParam(name = "afterSeq", required = false) String afterSeqParam,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventIdHeader
    ) throws IOException {
        return streamRunInternal(agentName, request, response, runId, threadIdParam, afterSeqParam, lastEventIdHeader);
    }

    private SseEmitter streamRunInternal(
            String agentName,
            HttpServletRequest request,
            HttpServletResponse response,
            String runId,
            String threadIdParam,
            String afterSeqParam,
            String lastEventIdHeader
    ) throws IOException {
        final Principal principal;
        final AgUiRunner targetRunner;
        final long afterSeq;
        final String resolvedThreadId;
        try {
            principal = authenticate(request);
            targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                writeJsonError(response, HttpStatus.NOT_FOUND, unknownAgentMessage(agentName));
                return null;
            }
            afterSeq = AgUiHttpProtocol.parseAfterSequenceId(lastEventIdHeader, afterSeqParam);
            resolvedThreadId = AgUiHttpProtocol.verifyStreamAccess(targetRunner, runId, threadIdParam, principal);
            if (resolvedThreadId == null
                    && !targetRunner.eventStreamLog().hasCursor(runId, afterSeq)
                    && !targetRunner.eventStreamLog().isTerminal(runId)) {
                writeJsonError(response, HttpStatus.NOT_FOUND, "Run stream not found: " + runId);
                return null;
            }
        } catch (RuntimeException ex) {
            if (writeMappedError(response, ex)) {
                return null;
            }
            throw ex;
        }

        response.setHeader("X-Accel-Buffering", "no");

        // For stream tailers, a client disconnect aborts only the tailer's local signal, never the active run.
        SpringMvcSseBridge bridge = newAgUiBridge(
                resolvedThreadId != null ? resolvedThreadId : runId,
                OpenHuskyProperties.Agui.Mvc.DisconnectPolicy.ABORT,
                false);
        bridge.startHeartbeat();

        ASYNC_EXECUTOR.execute(() -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                targetRunner.streamRun(
                        runId, resolvedThreadId, principal, afterSeq, controller.signal(), sequencedSink(bridge));
            } catch (Exception ex) {
                log.debug("AG-UI stream tail failed for runId={}", runId, ex);
                emitRunErrorIfNeeded(bridge, ex);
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
        return threadStatusInternal(null, request, threadId);
    }

    // =========================================================================
    // Durable Turn Endpoints (Opt-in when DurableTurnRuntime is wired — RFC-028 §7.2)
    // =========================================================================

    @PostMapping("/turns")
    public Object submitTurn(
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        return submitTurnInternal(null, request, response);
    }

    @PostMapping("/{agentName}/turns")
    public Object submitTurnForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        return submitTurnInternal(agentName, request, response);
    }

    private Object submitTurnInternal(
            String agentName,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        final Principal principal;
        final AgUiRunner targetRunner;
        final TurnView submitted;
        try {
            principal = authenticate(request);
            targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                return notFoundEntity(agentName);
            }
            if (targetRunner.durableTurnRuntime() == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Durable turn runtime is not enabled"));
            }
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            AgUiHttpProtocol.SubmitTurnRequest req = AgUiHttpProtocol.parseSubmitTurnRequest(
                    AgUiHttpProtocol.parseJsonObject(rawBody));
            submitted = targetRunner.submitTurn(principal, req.submission());
            if (AgUiHttpProtocol.wantsEventStream(request.getHeader("Accept"))) {
                AgUiHttpProtocol.verifyStreamAccess(targetRunner, submitted.turnId(), submitted.sessionId(), principal);
            }
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLargeEntity(ex);
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return error;
            }
            throw ex;
        }

        if (AgUiHttpProtocol.wantsEventStream(request.getHeader("Accept"))) {
            return streamTurnEventsEmitter(targetRunner, response, submitted.turnId(), submitted.sessionId(), principal, 0L);
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(submitted);
    }

    @GetMapping("/turns/{turnId}")
    public ResponseEntity<Object> getTurn(
            HttpServletRequest request,
            @PathVariable("turnId") String turnId
    ) {
        return getTurnInternal(null, request, turnId);
    }

    @GetMapping("/{agentName}/turns/{turnId}")
    public ResponseEntity<Object> getTurnForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            @PathVariable("turnId") String turnId
    ) {
        return getTurnInternal(agentName, request, turnId);
    }

    private ResponseEntity<Object> getTurnInternal(
            String agentName,
            HttpServletRequest request,
            String turnId
    ) {
        try {
            Principal principal = authenticate(request);
            AgUiRunner targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", unknownAgentMessage(agentName)));
            }
            if (targetRunner.durableTurnRuntime() == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Durable turn runtime is not enabled"));
            }
            Optional<TurnView> view = targetRunner.getTurn(principal, turnId);
            if (view.isEmpty()) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Turn not found: " + turnId));
            }
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(view.get());
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return ResponseEntity.status(error.getStatusCode())
                        .headers(error.getHeaders())
                        .body(error.getBody());
            }
            throw ex;
        }
    }

    @GetMapping({"/turns/{turnId}/events", "/turns/{turnId}/stream"})
    public SseEmitter streamTurnEvents(
            HttpServletRequest request,
            HttpServletResponse response,
            @PathVariable("turnId") String turnId,
            @RequestParam(name = "afterSeq", required = false) String afterSeqParam,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventIdHeader
    ) throws IOException {
        return streamTurnEventsInternal(null, request, response, turnId, afterSeqParam, lastEventIdHeader);
    }

    @GetMapping({"/{agentName}/turns/{turnId}/events", "/{agentName}/turns/{turnId}/stream"})
    public SseEmitter streamTurnEventsForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            HttpServletResponse response,
            @PathVariable("turnId") String turnId,
            @RequestParam(name = "afterSeq", required = false) String afterSeqParam,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventIdHeader
    ) throws IOException {
        return streamTurnEventsInternal(agentName, request, response, turnId, afterSeqParam, lastEventIdHeader);
    }

    private SseEmitter streamTurnEventsInternal(
            String agentName,
            HttpServletRequest request,
            HttpServletResponse response,
            String turnId,
            String afterSeqParam,
            String lastEventIdHeader
    ) throws IOException {
        final Principal principal;
        final AgUiRunner targetRunner;
        final long afterSeq;
        final TurnView view;
        try {
            principal = authenticate(request);
            targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                writeJsonError(response, HttpStatus.NOT_FOUND, unknownAgentMessage(agentName));
                return null;
            }
            if (targetRunner.durableTurnRuntime() == null) {
                writeJsonError(response, HttpStatus.NOT_FOUND, "Durable turn runtime is not enabled");
                return null;
            }
            afterSeq = AgUiHttpProtocol.parseAfterSequenceId(lastEventIdHeader, afterSeqParam);
            Optional<TurnView> found = targetRunner.getTurn(principal, turnId);
            if (found.isEmpty()) {
                writeJsonError(response, HttpStatus.NOT_FOUND, "Turn not found: " + turnId);
                return null;
            }
            view = found.get();
            AgUiHttpProtocol.verifyStreamAccess(targetRunner, turnId, request.getParameter("threadId"), principal);
        } catch (RuntimeException ex) {
            if (writeMappedError(response, ex)) {
                return null;
            }
            throw ex;
        }
        return streamTurnEventsEmitter(targetRunner, response, turnId, view.sessionId(), principal, afterSeq);
    }

    @PostMapping("/turns/{turnId}/cancel")
    public ResponseEntity<Object> cancelTurn(
            HttpServletRequest request,
            @PathVariable("turnId") String turnId
    ) throws IOException {
        return cancelTurnInternal(null, request, turnId);
    }

    @PostMapping("/{agentName}/turns/{turnId}/cancel")
    public ResponseEntity<Object> cancelTurnForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            @PathVariable("turnId") String turnId
    ) throws IOException {
        return cancelTurnInternal(agentName, request, turnId);
    }

    private ResponseEntity<Object> cancelTurnInternal(
            String agentName,
            HttpServletRequest request,
            String turnId
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            AgUiRunner targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", unknownAgentMessage(agentName)));
            }
            if (targetRunner.durableTurnRuntime() == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Durable turn runtime is not enabled"));
            }
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            AgUiHttpProtocol.CancelTurnRequest req = AgUiHttpProtocol.parseCancelTurnRequest(rawBody);
            TurnView cancelled = targetRunner.cancelTurn(principal, turnId, req.reason());
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(cancelled);
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", ex.getMessage()));
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return ResponseEntity.status(error.getStatusCode())
                        .headers(error.getHeaders())
                        .body(error.getBody());
            }
            throw ex;
        }
    }

    @GetMapping("/turns/{turnId}/interaction")
    public ResponseEntity<Object> getInteraction(
            HttpServletRequest request,
            @PathVariable("turnId") String turnId
    ) {
        return getInteractionInternal(null, request, turnId);
    }

    @GetMapping("/{agentName}/turns/{turnId}/interaction")
    public ResponseEntity<Object> getInteractionForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            @PathVariable("turnId") String turnId
    ) {
        return getInteractionInternal(agentName, request, turnId);
    }

    @PostMapping("/turns/{turnId}/interaction/answer")
    public ResponseEntity<Object> answerInteraction(
            HttpServletRequest request,
            @PathVariable("turnId") String turnId
    ) throws IOException {
        return answerInteractionInternal(null, request, turnId);
    }

    @PostMapping("/{agentName}/turns/{turnId}/interaction/answer")
    public ResponseEntity<Object> answerInteractionForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            @PathVariable("turnId") String turnId
    ) throws IOException {
        return answerInteractionInternal(agentName, request, turnId);
    }

    private ResponseEntity<Object> getInteractionInternal(
            String agentName,
            HttpServletRequest request,
            String turnId
    ) {
        try {
            Principal principal = authenticate(request);
            if (dev.openhusky.core.interaction.InteractionCodec.isAnonymous(principal)) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Unauthorized"));
            }
            AgUiRunner targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null || targetRunner.durableTurnRuntime() == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Interaction not found"));
            }
            Optional<dev.openhusky.core.durable.PendingInteraction> pending =
                    targetRunner.getPendingInteraction(turnId, principal);
            if (pending.isEmpty()) {
                return ResponseEntity.noContent().build();
            }
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(AgUiHttpProtocol.buildPendingInteractionPayload(pending.get()));
        } catch (RuntimeException ex) {
            AgUiHttpProtocol.HttpError mapped = AgUiHttpProtocol.mapInteractionException(ex);
            if (mapped != null) {
                return ResponseEntity.status(mapped.statusCode())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", mapped.message()));
            }
            throw ex;
        }
    }

    private ResponseEntity<Object> answerInteractionInternal(
            String agentName,
            HttpServletRequest request,
            String turnId
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            if (dev.openhusky.core.interaction.InteractionCodec.isAnonymous(principal)) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Unauthorized"));
            }
            AgUiRunner targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null || targetRunner.durableTurnRuntime() == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Interaction not found"));
            }
            int maxBytes = dev.openhusky.core.interaction.InteractionCodec.MAX_HTTP_BODY_BYTES;
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxBytes);
            com.fasterxml.jackson.databind.JsonNode node = AgUiHttpProtocol.parseStrictInteractionJsonObject(rawBody);
            AgUiHttpProtocol.AnswerInteractionRequest req = AgUiHttpProtocol.parseAnswerInteractionRequest(node);
            dev.openhusky.core.durable.InteractionReceipt receipt = targetRunner.answerInteraction(
                    turnId, req.interactionId(), req.requestId(), req.answer(), principal);
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(AgUiHttpProtocol.buildInteractionReceiptPayload(receipt));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", ex.getMessage()));
        } catch (RuntimeException ex) {
            AgUiHttpProtocol.HttpError mapped = AgUiHttpProtocol.mapInteractionException(ex);
            if (mapped != null) {
                return ResponseEntity.status(mapped.statusCode())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", mapped.message()));
            }
            throw ex;
        }
    }

    @PostMapping("/turns/{turnId}/reconcile")
    public ResponseEntity<Object> reconcileTurn(
            HttpServletRequest request,
            @PathVariable("turnId") String turnId
    ) throws IOException {
        return reconcileTurnInternal(null, request, turnId);
    }

    @PostMapping("/{agentName}/turns/{turnId}/reconcile")
    public ResponseEntity<Object> reconcileTurnForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            @PathVariable("turnId") String turnId
    ) throws IOException {
        return reconcileTurnInternal(agentName, request, turnId);
    }

    private ResponseEntity<Object> reconcileTurnInternal(
            String agentName,
            HttpServletRequest request,
            String turnId
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            AgUiRunner targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", unknownAgentMessage(agentName)));
            }
            if (targetRunner.durableTurnRuntime() == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Durable turn runtime is not enabled"));
            }
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            AgUiHttpProtocol.ReconcileTurnRequest req = AgUiHttpProtocol.parseReconcileTurnRequest(
                    turnId, AgUiHttpProtocol.parseJsonObject(rawBody));
            ReconciliationOutcome outcome = targetRunner.reconcileTurn(
                    principal, turnId, req.invocationId(), req.resolution());
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(AgUiHttpProtocol.buildReconcilePayload(outcome));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", ex.getMessage()));
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return ResponseEntity.status(error.getStatusCode())
                        .headers(error.getHeaders())
                        .body(error.getBody());
            }
            throw ex;
        }
    }

    private Object handleDurableApprove(
            AgUiRunner targetRunner,
            HttpServletRequest request,
            HttpServletResponse response,
            String turnId,
            AgUiHttpProtocol.ApproveRequest approval,
            Principal principal
    ) {
        final TurnView resumed;
        try {
            AgUiHttpProtocol.verifyStreamAccess(targetRunner, turnId, approval.threadId(), principal);
            resumed = targetRunner.resumeDurableApproval(principal, turnId, approval.approvalId(), approval.decision());
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return error;
            }
            throw ex;
        }
        if (AgUiHttpProtocol.wantsEventStream(request.getHeader("Accept"))) {
            return streamTurnEventsEmitter(targetRunner, response, resumed.turnId(), resumed.sessionId(), principal, 0L);
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(AgUiHttpProtocol.buildDurableApprovePayload(resumed));
    }

    private SseEmitter streamTurnEventsEmitter(
            AgUiRunner targetRunner,
            HttpServletResponse response,
            String turnId,
            String sessionId,
            Principal principal,
            long afterSeq
    ) {
        response.setHeader("X-Accel-Buffering", "no");
        SpringMvcSseBridge bridge = newAgUiBridge(
                sessionId != null ? sessionId : turnId,
                OpenHuskyProperties.Agui.Mvc.DisconnectPolicy.ABORT,
                false);
        bridge.startHeartbeat();

        ASYNC_EXECUTOR.execute(() -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                targetRunner.streamTurn(turnId, principal, afterSeq, controller.signal(), sequencedSink(bridge));
            } catch (Exception ex) {
                log.debug("AG-UI durable turn stream failed for turnId={}", turnId, ex);
                emitRunErrorIfNeeded(bridge, ex);
            } finally {
                bridge.finish();
            }
        });
        return bridge.emitter();
    }

    @GetMapping("/{agentName}/threads/{threadId}/status")
    public ResponseEntity<Object> threadStatusForAgent(
            @PathVariable("agentName") String agentName,
            HttpServletRequest request,
            @PathVariable("threadId") String threadId
    ) {
        return threadStatusInternal(agentName, request, threadId);
    }

    private ResponseEntity<Object> threadStatusInternal(
            String agentName,
            HttpServletRequest request,
            String threadId
    ) {
        try {
            Principal principal = authenticate(request);
            AgUiRunner targetRunner = resolveRunnerOrNull(agentName);
            if (targetRunner == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", unknownAgentMessage(agentName)));
            }
            ThreadStatus status = targetRunner.getThreadStatus(threadId, principal);
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(status);
        } catch (RuntimeException ex) {
            AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
            if (httpError != null) {
                ResponseEntity.BodyBuilder builder = ResponseEntity.status(httpError.statusCode())
                        .contentType(MediaType.APPLICATION_JSON);
                applyHeaders(builder, httpError.headers());
                return builder.body(Map.of("error", httpError.message()));
            }
            throw ex;
        }
    }

    private AgUiRunner resolveRunnerOrNull(String agentName) {
        if (agentName == null) {
            return runnerRegistry.defaultRunner().orElse(null);
        }
        if (!OpenHuskyAgentRegistry.isValidAgentNameFormat(agentName)) {
            return null;
        }
        return runnerRegistry.find(agentName).orElse(null);
    }

    private static String unknownAgentMessage(String agentName) {
        return agentName == null ? "No default agent configured" : "Unknown agent";
    }

    private static ResponseEntity<Map<String, Object>> notFoundEntity(String agentName) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", unknownAgentMessage(agentName)));
    }

    private DeferredResult<ResponseEntity<?>> handleSuspendApproveJson(
            AgUiRunner targetRunner,
            String threadId,
            String approvalId,
            ApprovalDecision decision,
            Principal principal,
            RunOptions runOptions
    ) {
        DeferredResult<ResponseEntity<?>> deferred = new DeferredResult<>(sseTimeoutMillis);
        AbortSignal.Controller controller = AbortSignal.create();
        boolean abortOnDisconnect = disconnectPolicy == OpenHuskyProperties.Agui.Mvc.DisconnectPolicy.ABORT;

        deferred.onTimeout(() -> {
            try {
                deferred.setResult(ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Approval resume timed out")));
            } finally {
                controller.abort("AG-UI JSON approval resume timed out");
            }
        });
        deferred.onError(ex -> {
            if (abortOnDisconnect) {
                controller.abort("AG-UI JSON approval resume client disconnected");
            }
        });

        ASYNC_EXECUTOR.execute(() -> {
            try (AbortSignal.Controller ctrl = controller) {
                RunResult result = targetRunner.resumeApprovalSequenced(
                        threadId, approvalId, decision, principal, runOptions, ctrl.signal(), ignored -> {});
                deferred.setResult(ResponseEntity.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(AgUiHttpProtocol.buildSuspendApprovePayload(threadId, result)));
            } catch (RuntimeException ex) {
                ResponseEntity<Map<String, Object>> mapped = mappedErrorEntity(ex);
                if (mapped != null) {
                    deferred.setResult(mapped);
                } else {
                    deferred.setErrorResult(ex);
                }
            } catch (Throwable t) {
                deferred.setErrorResult(t);
            }
        });
        return deferred;
    }

    private SseEmitter handleSuspendApproveSse(
            AgUiRunner targetRunner,
            HttpServletResponse response,
            String threadId,
            String approvalId,
            ApprovalDecision decision,
            Principal principal,
            RunOptions runOptions
    ) throws IOException {
        SpringMvcSseBridge bridge = newAgUiBridge(threadId, disconnectPolicy, true);
        bridge.startHeartbeat();

        ASYNC_EXECUTOR.execute(() -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                targetRunner.resumeApprovalSequenced(
                        threadId, approvalId, decision, principal, runOptions, controller.signal(),
                        sequencedSink(bridge));
            } catch (Exception ex) {
                log.debug("AG-UI approval resume failed for threadId={} approvalId={}", threadId, approvalId, ex);
                AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
                if (httpError != null && bridge.completeEarlyIfNoEvent(toEarlyError(httpError))) {
                    return;
                }
                emitRunErrorIfNeeded(bridge, ex);
                bridge.completeStartupAsStream();
            } finally {
                bridge.finish();
            }
        });

        return awaitAgUiStartupOutcome(response, bridge);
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

    private RunOptions resolveRunOptions(HttpServletRequest request, AgUiRunInput input, Principal principal) {
        if (runOptionsResolver == null) {
            return RunOptions.empty();
        }
        RunOptions resolved = runOptionsResolver.resolve(request, input, principal);
        return resolved != null ? resolved : RunOptions.empty();
    }

    private RunOptions resolveSyntheticRunOptions(
            HttpServletRequest request,
            String threadId,
            List<AgUiRunInput.InputMessage> messages,
            Principal principal
    ) {
        if (runOptionsResolver == null) {
            return RunOptions.empty();
        }
        AgUiRunInput syntheticInput = new AgUiRunInput(
                threadId, null, Map.of(), messages, List.of(), List.of(), Map.of());
        return resolveRunOptions(request, syntheticInput, principal);
    }

    private SpringMvcSseBridge newAgUiBridge(
            String logId,
            OpenHuskyProperties.Agui.Mvc.DisconnectPolicy effectiveDisconnectPolicy,
            boolean awaitStartupHandshake
    ) {
        boolean abortOnDisconnect = effectiveDisconnectPolicy == OpenHuskyProperties.Agui.Mvc.DisconnectPolicy.ABORT;
        return awaitStartupHandshake
                ? SpringMvcSseBridge.withStartupHandshake(logId, "SSE", sseTimeoutMillis, heartbeatInterval, abortOnDisconnect)
                : SpringMvcSseBridge.immediate(logId, "SSE", sseTimeoutMillis, heartbeatInterval, abortOnDisconnect);
    }

    private static Consumer<EventStreamLog.SequencedEvent> sequencedSink(SpringMvcSseBridge bridge) {
        return se -> {
            if (bridge.isStreamBroken()) {
                return;
            }
            if (se.event() instanceof AgUiEvent.RunError) {
                bridge.markTerminalErrorEmitted();
            }
            String eventId = se.sequenceId() > 0L ? Long.toString(se.sequenceId()) : null;
            bridge.sendData(eventId, AgUiSseCodec.encodeJson(se.event()));
        };
    }

    private static void emitRunErrorIfNeeded(SpringMvcSseBridge bridge, Exception ex) {
        bridge.sendTerminalErrorIfNeeded(() -> AgUiSseCodec.encodeJson(new AgUiEvent.RunError(
                AgUiHttpProtocol.messageOrDefault(ex, "Run failed"),
                ex.getClass().getName(),
                System.currentTimeMillis(),
                Map.of()
        )));
    }

    private SseEmitter awaitAgUiStartupOutcome(
            HttpServletResponse response,
            SpringMvcSseBridge bridge
    ) throws IOException {
        return bridge.awaitStartupOutcome(
                response,
                false,
                startupTimeout,
                prefix -> SpringMvcSseBridge.EarlyJsonResponse.error(
                        HttpStatus.INTERNAL_SERVER_ERROR, prefix + " AG-UI run"),
                timeoutMsg -> SpringMvcSseBridge.EarlyJsonResponse.error(
                        HttpStatus.GATEWAY_TIMEOUT, timeoutMsg));
    }

    private static AgUiHttpProtocol.HttpError mapRunException(Throwable ex) {
        AgUiHttpProtocol.HttpError mapped = AgUiHttpProtocol.mapException(ex);
        if (mapped != null) {
            return mapped;
        }
        if (ex instanceof IllegalStateException) {
            return new AgUiHttpProtocol.HttpError(
                    HttpStatus.CONFLICT.value(), AgUiHttpProtocol.messageOrDefault(ex, "Conflict"));
        }
        return null;
    }

    private static SpringMvcSseBridge.EarlyJsonResponse toEarlyError(AgUiHttpProtocol.HttpError error) {
        return SpringMvcSseBridge.EarlyJsonResponse.error(
                HttpStatus.valueOf(error.statusCode()), error.message(), error.headers());
    }

    private static boolean writeMappedError(HttpServletResponse response, Throwable ex) throws IOException {
        AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
        if (httpError != null) {
            SpringMvcSseBridge.applyEarlyHeaders(response, httpError.headers());
            writeJsonError(response, HttpStatus.valueOf(httpError.statusCode()), httpError.message());
            return true;
        }
        return false;
    }

    private static ResponseEntity<Map<String, Object>> payloadTooLargeEntity(
            SpringMvcSseBridge.RequestBodyTooLargeException ex
    ) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", ex.getMessage()));
    }

    private static ResponseEntity<Map<String, Object>> mappedErrorEntity(Throwable ex) {
        AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
        if (httpError == null) {
            return null;
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(httpError.statusCode())
                .contentType(MediaType.APPLICATION_JSON);
        applyHeaders(builder, httpError.headers());
        return builder.body(Map.of("error", httpError.message()));
    }

    private static void applyHeaders(ResponseEntity.BodyBuilder builder, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                builder.header(entry.getKey(), entry.getValue());
            }
        }
        if (headers.containsKey("Retry-After")) {
            builder.header("Access-Control-Expose-Headers", "Retry-After");
        }
    }

    private static void writeJsonError(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        SpringMvcSseBridge.writeJson(response, status, Map.of("error", message));
    }
}
