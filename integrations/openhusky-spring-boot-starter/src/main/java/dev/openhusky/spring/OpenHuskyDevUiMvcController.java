package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiHttpProtocol;
import dev.openhusky.agui.AgUiRunInput;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.devui.DevUiApiService;
import dev.openhusky.devui.DevUiDtos;
import dev.openhusky.devui.DevUiExceptions;
import dev.openhusky.devui.DevUiStaticAssets;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/**
 * Optional Fail-Closed Spring MVC controller mounting {@link DevUiApiService} and
 * {@link DevUiStaticAssets} under {@code openhusky.devui.path} (default {@code /openhusky-ui}).
 */
@RestController
@RequestMapping("${openhusky.devui.path:/openhusky-ui}")
public class OpenHuskyDevUiMvcController {

    private static final Logger log = LoggerFactory.getLogger(OpenHuskyDevUiMvcController.class);
    private static final ExecutorService ASYNC_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mvc-devui-async-");
    private static final List<String> PROXY_FORWARD_HEADERS =
            List.of("X-Forwarded-For", "Forwarded", "X-Real-IP");

    private final DevUiApiService apiService;
    private final DevUiStaticAssets staticAssets;
    private final SpringDevUiPrincipalResolver principalResolver;
    private final SpringAgUiRunOptionsResolver runOptionsResolver;
    private final String mountPath;
    private final boolean allowRemote;
    private final boolean allowAnonymousRemote;
    private final Duration heartbeatInterval;
    private final Duration startupTimeout;
    private final long sseTimeoutMillis;
    private final int maxRequestBodyBytes;

    public OpenHuskyDevUiMvcController(
            DevUiApiService apiService,
            DevUiStaticAssets staticAssets,
            SpringDevUiPrincipalResolver principalResolver,
            SpringAgUiRunOptionsResolver runOptionsResolver,
            OpenHuskyProperties properties
    ) {
        this.apiService = Objects.requireNonNull(apiService, "apiService");
        this.staticAssets = Objects.requireNonNull(staticAssets, "staticAssets");
        this.principalResolver = principalResolver;
        this.runOptionsResolver = runOptionsResolver;
        OpenHuskyProperties.DevUi devUi = Objects.requireNonNull(properties, "properties").getDevui();
        this.mountPath = normalizeMountPath(devUi.getPath());
        this.allowRemote = devUi.isAllowRemote();
        this.allowAnonymousRemote = devUi.isAllowAnonymousRemote();
        this.heartbeatInterval = devUi.getHeartbeatInterval();
        this.startupTimeout = devUi.getStartupTimeout();
        this.sseTimeoutMillis = SpringMvcSseBridge.resolveSseTimeoutMillis(devUi.getSseTimeout());
        this.maxRequestBodyBytes = devUi.getMaxRequestBodyBytes();
    }

    @GetMapping({"", "/"})
    public ResponseEntity<byte[]> indexOrRedirect(
            HttpServletRequest request
    ) throws IOException {
        try {
            authenticate(request);
            String uri = request.getRequestURI();
            if (uri != null && !uri.endsWith("/")) {
                String location = uri + "/";
                String qs = request.getQueryString();
                if (qs != null && !qs.isBlank()) {
                    location += "?" + qs;
                }
                return ResponseEntity.status(HttpStatus.FOUND)
                        .header(HttpHeaders.LOCATION, location)
                        .build();
            }
            return serveAsset("index.html");
        } catch (RuntimeException ex) {
            return mappedBinaryError(ex);
        }
    }

    @GetMapping("/api/meta")
    public ResponseEntity<?> meta(HttpServletRequest request) {
        try {
            authenticate(request);
            return jsonOk(apiService.getMeta());
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @GetMapping("/api/agents/{agent}/sessions")
    public ResponseEntity<?> listSessions(
            @PathVariable("agent") String agent,
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "limit", defaultValue = "50") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            HttpServletRequest request
    ) {
        try {
            Principal principal = authenticate(request);
            return jsonOk(apiService.listSessions(agent, principal, q, limit, offset));
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @PostMapping("/api/agents/{agent}/sessions")
    public ResponseEntity<?> createSession(
            @PathVariable("agent") String agent,
            HttpServletRequest request
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            String title = null;
            if (rawBody != null && !rawBody.isBlank()) {
                JsonNode node = AgUiHttpProtocol.parseJsonObject(rawBody);
                if (node.has("title") && node.get("title").isTextual()) {
                    title = node.get("title").asText();
                }
            }
            DevUiDtos.SessionSummaryDto created = apiService.createSession(agent, principal, title);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(DevUiApiService.jsonMapper().writeValueAsString(created));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLarge(ex);
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @GetMapping("/api/agents/{agent}/sessions/{sessionId}")
    public ResponseEntity<?> sessionDetail(
            @PathVariable("agent") String agent,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request
    ) {
        try {
            Principal principal = authenticate(request);
            return jsonOk(apiService.getSessionDetail(agent, sessionId, principal));
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @DeleteMapping("/api/agents/{agent}/sessions/{sessionId}")
    public ResponseEntity<?> deleteSession(
            @PathVariable("agent") String agent,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request
    ) {
        try {
            Principal principal = authenticate(request);
            boolean deleted = apiService.deleteSession(agent, sessionId, principal);
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("deleted", deleted, "sessionId", sessionId));
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @PostMapping("/api/agents/{agent}/agui/run")
    public SseEmitter aguiRun(
            @PathVariable("agent") String agent,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        final Principal principal;
        final AgUiRunner targetRunner;
        final AgUiRunInput input;
        final RunOptions runOptions;
        try {
            principal = authenticate(request);
            apiService.requireWritable("aguiRun");
            targetRunner = apiService.requireAgent(agent).runner();
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            input = AgUiRunInput.fromJson(rawBody);
            if (input.extractLatestUserMessage().isEmpty()) {
                SpringMvcSseBridge.writeJson(response, HttpStatus.BAD_REQUEST,
                        Map.of("error", "Request must contain at least one user message"));
                return null;
            }
            runOptions = resolveRunOptions(request, input, principal);
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            SpringMvcSseBridge.writeJson(response, HttpStatus.PAYLOAD_TOO_LARGE, Map.of("error", ex.getMessage()));
            return null;
        } catch (RuntimeException ex) {
            writeMappedResponseError(response, ex);
            return null;
        }

        SpringMvcSseBridge bridge = SpringMvcSseBridge.withStartupHandshake(
                input.effectiveThreadId(), "SSE", sseTimeoutMillis, heartbeatInterval, false);
        bridge.startHeartbeat();

        ASYNC_EXECUTOR.execute(() -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                RunResult result = targetRunner.runSequenced(
                        input, principal, runOptions, controller.signal(), sequencedSink(bridge));
                if (result != null
                        && result.terminationReason() == RunTerminationReason.QUEUED
                        && !bridge.firstEventSeen()) {
                    ConcurrentRunPolicy policy = runOptions.concurrentRunPolicy() != null
                            ? runOptions.concurrentRunPolicy()
                            : targetRunner.runtime().concurrentRunPolicy();
                    Map<String, Object> payload = AgUiHttpProtocol.buildQueuedRunPayload(
                            input.effectiveThreadId(), policy);
                    bridge.completeEarlyIfNoEvent(
                            SpringMvcSseBridge.EarlyJsonResponse.fromObject(HttpStatus.ACCEPTED, payload));
                    return;
                }
            } catch (Exception ex) {
                log.debug("DevUI AG-UI run failed for threadId={}", input.threadId(), ex);
                AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
                if (httpError != null && bridge.completeEarlyIfNoEvent(
                        SpringMvcSseBridge.EarlyJsonResponse.error(
                                HttpStatus.valueOf(httpError.statusCode()), httpError.message(), httpError.headers()))) {
                    return;
                }
                emitRunErrorIfNeeded(bridge, ex);
                bridge.completeStartupAsStream();
            } finally {
                bridge.finish();
            }
        });

        return bridge.awaitStartupOutcome(
                response,
                false,
                startupTimeout,
                prefix -> SpringMvcSseBridge.EarlyJsonResponse.error(
                        HttpStatus.INTERNAL_SERVER_ERROR, prefix + " DevUI run"),
                timeoutMsg -> SpringMvcSseBridge.EarlyJsonResponse.error(
                        HttpStatus.GATEWAY_TIMEOUT, timeoutMsg));
    }

    @PostMapping("/api/agents/{agent}/agui/steer")
    public ResponseEntity<?> aguiSteer(
            @PathVariable("agent") String agent,
            HttpServletRequest request
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            apiService.requireWritable("aguiSteer");
            AgUiRunner runner = apiService.requireAgent(agent).runner();
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            AgUiHttpProtocol.SteerRequest req = AgUiHttpProtocol.parseSteerRequest(
                    AgUiHttpProtocol.parseJsonObject(rawBody));
            boolean accepted = runner.steer(req.threadId(), principal, req.instruction());
            return ResponseEntity.ok(Map.of("accepted", accepted));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLarge(ex);
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @PostMapping("/api/agents/{agent}/agui/follow-up")
    public ResponseEntity<?> aguiFollowUp(
            @PathVariable("agent") String agent,
            HttpServletRequest request
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            apiService.requireWritable("aguiFollowUp");
            AgUiRunner runner = apiService.requireAgent(agent).runner();
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            AgUiHttpProtocol.FollowUpRequest req = AgUiHttpProtocol.parseFollowUpRequest(
                    AgUiHttpProtocol.parseJsonObject(rawBody));
            boolean accepted = runner.followUp(req.threadId(), principal, req.message());
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(AgUiHttpProtocol.buildFollowUpPayload(req.threadId(), accepted));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLarge(ex);
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @PostMapping("/api/agents/{agent}/agui/abort")
    public ResponseEntity<?> aguiAbort(
            @PathVariable("agent") String agent,
            HttpServletRequest request
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            apiService.requireWritable("aguiAbort");
            AgUiRunner runner = apiService.requireAgent(agent).runner();
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            AgUiHttpProtocol.AbortRequest req = AgUiHttpProtocol.parseAbortRequest(
                    AgUiHttpProtocol.parseJsonObject(rawBody));
            boolean aborted = runner.abort(req.threadId(), req.runId(), principal, req.reason());
            return ResponseEntity.ok(Map.of("aborted", aborted));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLarge(ex);
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @PostMapping("/api/agents/{agent}/sessions/{sessionId}/approvals/{approvalId}")
    public Object approve(
            @PathVariable("agent") String agent,
            @PathVariable("sessionId") String sessionId,
            @PathVariable("approvalId") String approvalId,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        final Principal principal;
        final AgUiRunner targetRunner;
        final AgUiHttpProtocol.ApproveRequest req;
        try {
            principal = authenticate(request);
            apiService.requireWritable("approve");
            targetRunner = apiService.requireAgent(agent).runner();
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            ObjectNode patched = AgUiHttpProtocol.parseJsonObject(rawBody).deepCopy();
            if (!patched.has("approvalId") || patched.get("approvalId").asText("").isBlank()) {
                patched.put("approvalId", approvalId);
            }
            if (!patched.has("threadId") || patched.get("threadId").asText("").isBlank()) {
                patched.put("threadId", sessionId);
            }
            req = AgUiHttpProtocol.parseApproveRequest(patched);
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLarge(ex);
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }

        // 1. Mode A: BLOCKING
        if (targetRunner.approvalBroker() != null && targetRunner.approvalBroker().hasPending(req.approvalId())) {
            try {
                boolean resolved = principal != null
                        ? targetRunner.approve(req.approvalId(), req.decision(), principal)
                        : targetRunner.approve(req.approvalId(), req.decision());
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(Map.of("resolved", resolved));
            } catch (RuntimeException ex) {
                return mappedJsonError(ex);
            }
        }

        // 2. Mode B: SUSPEND
        boolean suspendMode = targetRunner.runtime().approvalMode() == ApprovalMode.SUSPEND
                || AgUiHttpProtocol.hasSuspendedApprovalRecord(targetRunner, sessionId, req.approvalId());
        if (!suspendMode) {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(Map.of("resolved", false));
        }

        final RunOptions runOptions;
        try {
            runOptions = resolveSyntheticRunOptions(request, sessionId, principal);
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }

        if (AgUiHttpProtocol.wantsJsonOnly(request.getHeader("Accept"))) {
            return handleSuspendApproveJson(targetRunner, sessionId, req.approvalId(), req.decision(), principal, runOptions);
        }
        return handleSuspendApproveSse(targetRunner, response, sessionId, req.approvalId(), req.decision(), principal, runOptions);
    }

    @PostMapping("/api/agents/{agent}/sessions/{sessionId}/rewind")
    public ResponseEntity<?> rewind(
            @PathVariable("agent") String agent,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            JsonNode node = AgUiHttpProtocol.parseJsonObject(rawBody);
            String entryId = node.has("entryId") && node.get("entryId").isTextual()
                    ? node.get("entryId").asText() : null;
            return jsonOk(apiService.rewind(agent, sessionId, principal, entryId));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLarge(ex);
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @PostMapping("/api/agents/{agent}/sessions/{sessionId}/fork")
    public ResponseEntity<?> fork(
            @PathVariable("agent") String agent,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request
    ) throws IOException {
        try {
            Principal principal = authenticate(request);
            String rawBody = SpringMvcSseBridge.readRequestBodyUtf8(request, maxRequestBodyBytes);
            JsonNode node = AgUiHttpProtocol.parseJsonObject(rawBody);
            String fromEntryId = node.has("fromEntryId") && node.get("fromEntryId").isTextual()
                    ? node.get("fromEntryId").asText() : null;
            String title = node.has("title") && node.get("title").isTextual()
                    ? node.get("title").asText() : null;
            DevUiDtos.SessionSummaryDto forked = apiService.fork(agent, sessionId, principal, fromEntryId, title);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(DevUiApiService.jsonMapper().writeValueAsString(forked));
        } catch (SpringMvcSseBridge.RequestBodyTooLargeException ex) {
            return payloadTooLarge(ex);
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @PostMapping("/api/agents/{agent}/sessions/{sessionId}/compact")
    public ResponseEntity<?> compact(
            @PathVariable("agent") String agent,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request
    ) {
        try {
            Principal principal = authenticate(request);
            return jsonOk(apiService.compact(agent, sessionId, principal));
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @GetMapping("/api/agents/{agent}/sessions/{sessionId}/export/evalset")
    public ResponseEntity<?> exportEvalSet(
            @PathVariable("agent") String agent,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request
    ) {
        try {
            Principal principal = authenticate(request);
            return exportResponse(apiService.exportEvalSet(agent, sessionId, principal));
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @GetMapping("/api/agents/{agent}/sessions/{sessionId}/export/cassette")
    public ResponseEntity<?> exportCassette(
            @PathVariable("agent") String agent,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest request
    ) {
        try {
            Principal principal = authenticate(request);
            return exportResponse(apiService.exportCassette(agent, sessionId, principal));
        } catch (RuntimeException ex) {
            return mappedJsonError(ex);
        }
    }

    @GetMapping("/**")
    public ResponseEntity<byte[]> staticAsset(HttpServletRequest request) throws IOException {
        try {
            authenticate(request);
            String relPath = extractRelativeAssetPath(request);
            if (relPath.startsWith("/api/") || "/api".equals(relPath)) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":\"Not Found\"}".getBytes(StandardCharsets.UTF_8));
            }
            return serveAsset(relPath);
        } catch (RuntimeException ex) {
            return mappedBinaryError(ex);
        }
    }

    private ResponseEntity<byte[]> serveAsset(String relPath) throws IOException {
        final Optional<DevUiStaticAssets.StaticAsset> assetOpt;
        try {
            assetOpt = staticAssets.load(relPath);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(DevUiApiService.jsonMapper().writeValueAsBytes(Map.of("error", ex.getMessage())));
        }
        if (assetOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"error\":\"Asset not found\"}".getBytes(StandardCharsets.UTF_8));
        }
        DevUiStaticAssets.StaticAsset asset = assetOpt.get();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, asset.contentType())
                .header(HttpHeaders.CACHE_CONTROL, asset.cacheable() ? "public, max-age=3600" : "no-cache")
                .body(asset.bytes());
    }

    private String extractRelativeAssetPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return "index.html";
        }
        String ctx = request.getContextPath();
        String path = (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx))
                ? uri.substring(ctx.length())
                : uri;
        if (!mountPath.isEmpty() && path.startsWith(mountPath)) {
            path = path.substring(mountPath.length());
        }
        return path.isEmpty() ? "/" : path;
    }

    private Principal authenticate(HttpServletRequest request) {
        if (!allowRemote) {
            for (String header : PROXY_FORWARD_HEADERS) {
                if (request.getHeader(header) != null) {
                    throw AgUiAuthException.forbidden(
                            "Proxy forwarding header '" + header + "' rejected while openhusky.devui.allow-remote=false");
                }
            }
            if (!isLoopbackAddress(request.getRemoteAddr())) {
                throw AgUiAuthException.forbidden(
                        "Remote DevUI access rejected while openhusky.devui.allow-remote=false");
            }
        }

        if (principalResolver != null) {
            Principal resolved = principalResolver.resolve(request);
            if (resolved == null) {
                throw AgUiAuthException.unauthorized("Unauthorized");
            }
            return resolved;
        }
        if (allowRemote && !allowAnonymousRemote) {
            throw AgUiAuthException.forbidden("Remote anonymous DevUI access is disabled");
        }
        return Principal.anonymous();
    }

    private static boolean isLoopbackAddress(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return false;
        }
        String trimmed = remoteAddr.trim();
        if ("127.0.0.1".equals(trimmed)
                || "0:0:0:0:0:0:0:1".equals(trimmed)
                || "::1".equals(trimmed)
                || "localhost".equalsIgnoreCase(trimmed)) {
            return true;
        }
        try {
            return InetAddress.getByName(trimmed).isLoopbackAddress();
        } catch (UnknownHostException ignored) {
            return false;
        }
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
        deferred.onTimeout(() -> {
            try {
                deferred.setResult(ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Approval resume timed out")));
            } finally {
                controller.abort("DevUI JSON approval resume timed out");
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
                deferred.setResult(mappedJsonError(ex));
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
        SpringMvcSseBridge bridge = SpringMvcSseBridge.withStartupHandshake(
                threadId, "SSE", sseTimeoutMillis, heartbeatInterval, false);
        bridge.startHeartbeat();
        ASYNC_EXECUTOR.execute(() -> {
            try (AbortSignal.Controller controller = bridge.signalController()) {
                targetRunner.resumeApprovalSequenced(
                        threadId, approvalId, decision, principal, runOptions, controller.signal(),
                        sequencedSink(bridge));
            } catch (Exception ex) {
                log.debug("DevUI approval resume failed for threadId={} approvalId={}", threadId, approvalId, ex);
                AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
                if (httpError != null && bridge.completeEarlyIfNoEvent(
                        SpringMvcSseBridge.EarlyJsonResponse.error(
                                HttpStatus.valueOf(httpError.statusCode()), httpError.message(), httpError.headers()))) {
                    return;
                }
                emitRunErrorIfNeeded(bridge, ex);
                bridge.completeStartupAsStream();
            } finally {
                bridge.finish();
            }
        });

        return bridge.awaitStartupOutcome(
                response,
                false,
                startupTimeout,
                prefix -> SpringMvcSseBridge.EarlyJsonResponse.error(
                        HttpStatus.INTERNAL_SERVER_ERROR, prefix + " DevUI approval resume"),
                timeoutMsg -> SpringMvcSseBridge.EarlyJsonResponse.error(
                        HttpStatus.GATEWAY_TIMEOUT, timeoutMsg));
    }

    private RunOptions resolveRunOptions(HttpServletRequest request, AgUiRunInput input, Principal principal) {
        if (runOptionsResolver == null) {
            return RunOptions.empty();
        }
        RunOptions resolved = runOptionsResolver.resolve(request, input, principal);
        return resolved != null ? resolved : RunOptions.empty();
    }

    private RunOptions resolveSyntheticRunOptions(HttpServletRequest request, String threadId, Principal principal) {
        if (runOptionsResolver == null) {
            return RunOptions.empty();
        }
        AgUiRunInput synthetic = new AgUiRunInput(threadId, null, Map.of(), List.of(), List.of(), List.of(), Map.of());
        return resolveRunOptions(request, synthetic, principal);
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

    private static ResponseEntity<String> jsonOk(Object payload) {
        try {
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(DevUiApiService.jsonMapper().writeValueAsString(payload));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize DevUI JSON response", e);
        }
    }

    private static ResponseEntity<byte[]> exportResponse(DevUiDtos.ExportPayload payload) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, payload.contentType())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + payload.filename().replace("\"", "_") + "\"")
                .body(payload.content().getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseEntity<Map<String, Object>> payloadTooLarge(
            SpringMvcSseBridge.RequestBodyTooLargeException ex
    ) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", ex.getMessage()));
    }

    private static ResponseEntity<?> mappedJsonError(RuntimeException ex) {
        ErrorSpec spec = classifyError(ex);
        if (spec == null) {
            throw ex;
        }
        ResponseEntity.BodyBuilder b = ResponseEntity.status(spec.status()).contentType(MediaType.APPLICATION_JSON);
        for (Map.Entry<String, String> h : spec.headers().entrySet()) {
            b.header(h.getKey(), h.getValue());
        }
        return b.body(Map.of("error", spec.message()));
    }

    private static ResponseEntity<byte[]> mappedBinaryError(RuntimeException ex) {
        ErrorSpec spec = classifyError(ex);
        if (spec == null) {
            throw ex;
        }
        try {
            byte[] bytes = DevUiApiService.jsonMapper().writeValueAsBytes(Map.of("error", spec.message()));
            return ResponseEntity.status(spec.status()).contentType(MediaType.APPLICATION_JSON).body(bytes);
        } catch (IOException e) {
            return ResponseEntity.status(spec.status()).build();
        }
    }

    private static void writeMappedResponseError(HttpServletResponse response, RuntimeException ex) throws IOException {
        ErrorSpec spec = classifyError(ex);
        if (spec == null) {
            throw ex;
        }
        SpringMvcSseBridge.applyEarlyHeaders(response, spec.headers());
        SpringMvcSseBridge.writeJson(response, HttpStatus.valueOf(spec.status()), Map.of("error", spec.message()));
    }

    private record ErrorSpec(int status, String message, Map<String, String> headers) {}

    private static ErrorSpec classifyError(RuntimeException ex) {
        if (ex instanceof DevUiExceptions.DevUiNotFoundException) {
            return new ErrorSpec(404, ex.getMessage(), Map.of());
        }
        if (ex instanceof DevUiExceptions.DevUiReadOnlyException) {
            return new ErrorSpec(403, ex.getMessage(), Map.of());
        }
        if (ex instanceof DevUiExceptions.DevUiCapabilityUnavailableException) {
            return new ErrorSpec(501, ex.getMessage(), Map.of());
        }
        AgUiHttpProtocol.HttpError httpError = AgUiHttpProtocol.mapException(ex);
        if (httpError != null) {
            return new ErrorSpec(httpError.statusCode(), httpError.message(), httpError.headers());
        }
        return null;
    }

    private static String normalizeMountPath(String raw) {
        if (raw == null || raw.isBlank() || "/".equals(raw.trim())) {
            return "";
        }
        String p = raw.trim();
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        while (p.endsWith("/") && p.length() > 1) {
            p = p.substring(0, p.length() - 1);
        }
        return "/".equals(p) ? "" : p;
    }
}
