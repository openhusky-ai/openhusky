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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Thin Spring MVC {@link RestController} bridging {@link AgUiRunner} to {@link SseEmitter}
 * via {@link SpringMvcSseBridge} and {@link AgUiHttpProtocol} with virtual-thread dispatch,
 * fail-closed authentication via {@link SpringAgUiPrincipalResolver}, and full RFC-014
 * stateless multi-pod endpoint parity ({@code /run}, {@code /steer}, {@code /follow-up},
 * {@code /abort}, {@code /approve}, {@code /runs/{runId}/stream}, {@code /threads/{threadId}/status}).
 */
@RestController
@RequestMapping("${openhusky.agui.mvc.base-path:/agui}")
public class OpenHuskyAgUiMvcController {

    private static final Logger log = LoggerFactory.getLogger(OpenHuskyAgUiMvcController.class);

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
        final AgUiRunInput input;
        final RunOptions runOptions;
        try {
            principal = authenticate(request);
            input = AgUiRunInput.fromJson(rawBody);
            if (input.extractLatestUserMessage().isEmpty()) {
                writeJsonError(response, HttpStatus.BAD_REQUEST, "Request must contain at least one user message");
                return null;
            }
            runOptions = resolveRunOptions(request, input, principal);
        } catch (RuntimeException ex) {
            if (writeMappedError(response, ex)) {
                return null;
            }
            throw ex;
        }

        SpringMvcSseBridge bridge = newAgUiBridge(input.effectiveThreadId(), disconnectPolicy, true);
        bridge.startHeartbeat();

        HuskyExecutors.startThread("openhusky-mvc-agui-" + input.effectiveThreadId(), () -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                RunResult result = runner.runSequenced(
                        input, principal, runOptions, controller.signal(), sequencedSink(bridge));
                if (result != null
                        && result.terminationReason() == RunTerminationReason.QUEUED
                        && !bridge.firstEventSeen()) {
                    ConcurrentRunPolicy effectivePolicy = runOptions.concurrentRunPolicy() != null
                            ? runOptions.concurrentRunPolicy()
                            : runner.runtime().concurrentRunPolicy();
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
    public ResponseEntity<Map<String, Object>> steer(
            HttpServletRequest request,
            @RequestBody(required = false) String rawBody
    ) {
        try {
            Principal principal = authenticate(request);
            AgUiHttpProtocol.SteerRequest req = AgUiHttpProtocol.parseSteerRequest(
                    AgUiHttpProtocol.parseJsonObject(rawBody));
            boolean accepted = principal != null
                    ? runner.steer(req.threadId(), principal, req.instruction())
                    : runner.steer(req.threadId(), req.instruction());
            return ResponseEntity.ok(Map.of("accepted", accepted));
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return error;
            }
            throw ex;
        }
    }

    @PostMapping("/follow-up")
    public ResponseEntity<Map<String, Object>> followUp(
            HttpServletRequest request,
            @RequestBody(required = false) String rawBody
    ) {
        try {
            Principal principal = authenticate(request);
            AgUiHttpProtocol.FollowUpRequest req = AgUiHttpProtocol.parseFollowUpRequest(
                    AgUiHttpProtocol.parseJsonObject(rawBody));
            RunOptions runOptions = resolveSyntheticRunOptions(
                    request,
                    req.threadId(),
                    List.of(new AgUiRunInput.InputMessage(null, "user", req.message())),
                    principal);
            boolean accepted = runner.followUp(req.threadId(), principal, req.message(), runOptions);
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(AgUiHttpProtocol.buildFollowUpPayload(req.threadId(), accepted));
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return error;
            }
            throw ex;
        }
    }

    @PostMapping("/abort")
    public ResponseEntity<Map<String, Object>> abort(
            HttpServletRequest request,
            @RequestBody(required = false) String rawBody
    ) {
        try {
            Principal principal = authenticate(request);
            AgUiHttpProtocol.AbortRequest req = AgUiHttpProtocol.parseAbortRequest(
                    AgUiHttpProtocol.parseJsonObject(rawBody));
            boolean aborted = runner.abort(req.threadId(), req.runId(), principal, req.reason());
            return ResponseEntity.ok(Map.of("aborted", aborted));
        } catch (RuntimeException ex) {
            ResponseEntity<Map<String, Object>> error = mappedErrorEntity(ex);
            if (error != null) {
                return error;
            }
            throw ex;
        }
    }

    @PostMapping("/approve")
    public SseEmitter approve(
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestBody(required = false) String rawBody
    ) throws IOException {
        final Principal principal;
        final AgUiHttpProtocol.ApproveRequest req;
        try {
            principal = authenticate(request);
            req = AgUiHttpProtocol.parseApproveRequest(AgUiHttpProtocol.parseJsonObject(rawBody));
        } catch (RuntimeException ex) {
            if (writeMappedError(response, ex)) {
                return null;
            }
            throw ex;
        }

        // 1. Active local blocking approval takes precedence when present.
        if (runner.approvalBroker() != null && runner.approvalBroker().hasPending(req.approvalId())) {
            try {
                boolean resolved = principal != null
                        ? runner.approve(req.approvalId(), req.decision(), principal)
                        : runner.approve(req.approvalId(), req.decision());
                SpringMvcSseBridge.writeJson(response, HttpStatus.OK, Map.of("resolved", resolved));
            } catch (RuntimeException ex) {
                if (!writeMappedError(response, ex)) {
                    throw ex;
                }
            }
            return null;
        }

        // 2. Archetype B Suspend/Resume HITL path.
        boolean suspendMode = runner.runtime().approvalMode() == ApprovalMode.SUSPEND
                || (req.threadId() != null && !req.threadId().isBlank()
                && AgUiHttpProtocol.hasSuspendedApprovalRecord(runner, req.threadId(), req.approvalId()));
        if (!suspendMode) {
            SpringMvcSseBridge.writeJson(response, HttpStatus.OK, Map.of("resolved", false));
            return null;
        }

        String resolvedThreadId = req.threadId();
        if (resolvedThreadId == null || resolvedThreadId.isBlank()) {
            Optional<String> found = AgUiHttpProtocol.findThreadIdForApproval(runner, req.approvalId());
            if (found.isEmpty()) {
                writeJsonError(response, HttpStatus.NOT_FOUND, "Pending approval not found: " + req.approvalId());
                return null;
            }
            resolvedThreadId = found.get();
        }

        final RunOptions runOptions;
        try {
            runOptions = resolveSyntheticRunOptions(request, resolvedThreadId, List.of(), principal);
        } catch (RuntimeException ex) {
            if (writeMappedError(response, ex)) {
                return null;
            }
            throw ex;
        }

        if (AgUiHttpProtocol.wantsJsonOnly(request.getHeader("Accept"))) {
            handleSuspendApproveJson(response, resolvedThreadId, req.approvalId(), req.decision(), principal, runOptions);
            return null;
        }
        return handleSuspendApproveSse(response, resolvedThreadId, req.approvalId(), req.decision(), principal, runOptions);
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
        final long afterSeq;
        final String resolvedThreadId;
        try {
            principal = authenticate(request);
            afterSeq = AgUiHttpProtocol.parseAfterSequenceId(lastEventIdHeader, afterSeqParam);
            resolvedThreadId = AgUiHttpProtocol.verifyStreamAccess(runner, runId, threadIdParam, principal);
        } catch (RuntimeException ex) {
            if (writeMappedError(response, ex)) {
                return null;
            }
            throw ex;
        }

        if (!runner.eventStreamLog().hasCursor(runId, afterSeq)
                && !runner.eventStreamLog().isTerminal(runId)
                && resolvedThreadId == null) {
            writeJsonError(response, HttpStatus.NOT_FOUND, "Run stream not found: " + runId);
            return null;
        }

        response.setHeader("X-Accel-Buffering", "no");

        // For stream tailers, a client disconnect aborts only the tailer's local signal, never the active run.
        SpringMvcSseBridge bridge = newAgUiBridge(
                resolvedThreadId != null ? resolvedThreadId : runId,
                OpenHuskyProperties.Agui.Mvc.DisconnectPolicy.ABORT,
                false);
        bridge.startHeartbeat();

        HuskyExecutors.startThread("openhusky-mvc-agui-stream-" + runId, () -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                runner.streamRun(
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
        try {
            Principal principal = authenticate(request);
            ThreadStatus status = principal != null
                    ? runner.getThreadStatus(threadId, principal)
                    : runner.getThreadStatus(threadId);
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(status);
        } catch (RuntimeException ex) {
            AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
            if (httpError != null) {
                return ResponseEntity.status(httpError.statusCode())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", httpError.message()));
            }
            throw ex;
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
            SpringMvcSseBridge.writeJson(
                    response, HttpStatus.OK, AgUiHttpProtocol.buildSuspendApprovePayload(threadId, result));
        } catch (RuntimeException ex) {
            if (!writeMappedError(response, ex)) {
                throw ex;
            }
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
        SpringMvcSseBridge bridge = newAgUiBridge(threadId, disconnectPolicy, true);
        bridge.startHeartbeat();

        HuskyExecutors.startThread("openhusky-mvc-agui-approve-" + threadId, () -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                runner.resumeApprovalSequenced(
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
                ? SpringMvcSseBridge.withStartupHandshake(logId, "SSE", 0L, heartbeatInterval, abortOnDisconnect)
                : SpringMvcSseBridge.immediate(logId, "SSE", 0L, heartbeatInterval, abortOnDisconnect);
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

    private static SseEmitter awaitAgUiStartupOutcome(
            HttpServletResponse response,
            SpringMvcSseBridge bridge
    ) throws IOException {
        return bridge.awaitStartupOutcome(response, false, prefix ->
                SpringMvcSseBridge.EarlyJsonResponse.error(
                        HttpStatus.INTERNAL_SERVER_ERROR, prefix + " AG-UI run"));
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
                HttpStatus.valueOf(error.statusCode()), error.message());
    }

    private static boolean writeMappedError(HttpServletResponse response, Throwable ex) throws IOException {
        AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
        if (httpError != null) {
            writeJsonError(response, HttpStatus.valueOf(httpError.statusCode()), httpError.message());
            return true;
        }
        return false;
    }

    private static ResponseEntity<Map<String, Object>> mappedErrorEntity(Throwable ex) {
        AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
        if (httpError == null) {
            return null;
        }
        return ResponseEntity.status(httpError.statusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", httpError.message()));
    }

    private static void writeJsonError(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        SpringMvcSseBridge.writeJson(response, status, Map.of("error", message));
    }
}
