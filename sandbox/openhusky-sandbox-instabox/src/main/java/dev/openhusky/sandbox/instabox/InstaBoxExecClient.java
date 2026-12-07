package dev.openhusky.sandbox.instabox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.sandbox.ExecRequest;
import dev.openhusky.sandbox.ExecResult;
import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.sandbox.SandboxPaths;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Package-private collaborator for remote command execution over InstaBox SSE streaming and JSON
 * fallback endpoints, including cooperative {@link AbortSignal} stream cancellation and 409 auto-wake retry.
 */
final class InstaBoxExecClient {

    private static final int MAX_INSTABOX_EXEC_TIMEOUT_SECONDS = 600;

    private final InstaBoxWireClient wireClient;
    private final InstaBoxMachineLifecycle lifecycle;
    private final String encodedMachineId;
    private final String workspaceRoot;
    private final UnaryOperator<InputStream> streamTracker;

    InstaBoxExecClient(
            InstaBoxWireClient wireClient,
            InstaBoxMachineLifecycle lifecycle,
            String encodedMachineId,
            String workspaceRoot,
            UnaryOperator<InputStream> streamTracker
    ) {
        this.wireClient = Objects.requireNonNull(wireClient, "wireClient");
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
        this.encodedMachineId = Objects.requireNonNull(encodedMachineId, "encodedMachineId");
        this.workspaceRoot = Objects.requireNonNull(workspaceRoot, "workspaceRoot");
        this.streamTracker = Objects.requireNonNull(streamTracker, "streamTracker");
    }

    ExecResult executeInternal(
            String cmd,
            List<String> argv,
            String relativeWorkingDir,
            Map<String, String> env,
            Duration timeout,
            AbortSignal abortSignal,
            int maxOutputBytes,
            Consumer<String> onOutputLine,
            boolean noHistory
    ) {
        AbortSignal effectiveSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
        effectiveSignal.throwIfAborted();

        Duration effectiveTimeout = timeout == null ? ExecRequest.DEFAULT_TIMEOUT : timeout;
        if (effectiveTimeout.isZero() || effectiveTimeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        int effectiveMaxBytes = maxOutputBytes > 0 ? maxOutputBytes : ExecRequest.DEFAULT_MAX_OUTPUT_BYTES;
        String absCwd = SandboxPaths.resolveRemoteDirPath(workspaceRoot, relativeWorkingDir);
        String jsonBody = buildExecRequestJson(cmd, argv, absCwd, env, effectiveTimeout, noHistory);
        Duration httpHeaderTimeout = effectiveTimeout.plusSeconds(15L);

        for (int attempt = 0; attempt < 2; attempt++) {
            effectiveSignal.throwIfAborted();
            ExecResult result = executeSingleAttempt(
                    jsonBody,
                    httpHeaderTimeout,
                    effectiveMaxBytes,
                    onOutputLine,
                    effectiveSignal,
                    attempt == 0
            );
            if (result != null) {
                return result;
            }
            lifecycle.ensureRunning(null);
        }
        throw new SandboxException("InstaBox exec failed after auto-wake retry");
    }

    private static String buildExecRequestJson(
            String cmd,
            List<String> argv,
            String absCwd,
            Map<String, String> env,
            Duration effectiveTimeout,
            boolean noHistory
    ) {
        int timeoutSec = (int) Math.max(
                1L,
                Math.min(MAX_INSTABOX_EXEC_TIMEOUT_SECONDS, (effectiveTimeout.toMillis() + 999L) / 1000L));

        ObjectNode payload = InstaBoxWireClient.mapper().createObjectNode();
        if (argv != null) {
            ArrayNode arr = payload.putArray("argv");
            for (String arg : argv) {
                arr.add(Objects.requireNonNull(arg, "argv element must not be null"));
            }
        } else {
            payload.put("cmd", cmd);
        }
        payload.put("cwd", absCwd);
        if (env != null && !env.isEmpty()) {
            ObjectNode envsNode = payload.putObject("envs");
            env.forEach(envsNode::put);
        }
        payload.put("timeoutSeconds", timeoutSec);
        if (noHistory) {
            payload.put("noHistory", true);
        }
        return InstaBoxWireClient.writeJson(payload);
    }

    private ExecResult executeSingleAttempt(
            String jsonBody,
            Duration httpHeaderTimeout,
            int effectiveMaxBytes,
            Consumer<String> onOutputLine,
            AbortSignal effectiveSignal,
            boolean allowAutoWakeRetry
    ) {
        long startNanos = System.nanoTime();
        HttpRequest req = wireClient.newRequest("/v1/machines/" + encodedMachineId + "/exec", httpHeaderTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();

        ExecHttpExchange exchange = awaitExecHttpResponse(req, httpHeaderTimeout, effectiveSignal);
        if (exchange == null) {
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new ExecResult(124, "", "Exec timed out waiting for InstaBox response", durationMs, true, false);
        }

        InputStream tracked = null;
        try {
            tracked = streamTracker.apply(exchange.response().body());
            exchange.activeBodyStream().set(tracked);
            if (exchange.abortedBySignal().get() || effectiveSignal.isAborted()) {
                InstaBoxWireClient.closeQuietly(tracked);
                throw abortedException(effectiveSignal);
            }

            int status = exchange.response().statusCode();
            if (status != 200) {
                String errBody = InstaBoxWireClient.readAndCloseStream(tracked);
                tracked = null;
                exchange.activeBodyStream().set(null);
                if (allowAutoWakeRetry && lifecycle.shouldAutoWake(status, errBody)) {
                    return null;
                }
                throw InstaBoxWireClient.apiException("exec command", status, errBody);
            }

            String contentType = exchange.response().headers().firstValue("Content-Type").orElse("");
            if (contentType.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
                return readSseExecResponse(
                        tracked,
                        startNanos,
                        effectiveMaxBytes,
                        onOutputLine,
                        effectiveSignal,
                        exchange.abortedBySignal()
                );
            }
            String jsonResp = InstaBoxWireClient.readAndCloseStream(tracked);
            tracked = null;
            exchange.activeBodyStream().set(null);
            return parseJsonExecResponse(jsonResp, startNanos, effectiveMaxBytes, onOutputLine);
        } finally {
            exchange.close(tracked);
        }
    }

    private ExecHttpExchange awaitExecHttpResponse(
            HttpRequest req,
            Duration httpHeaderTimeout,
            AbortSignal effectiveSignal
    ) {
        AtomicBoolean abortedBySignal = new AtomicBoolean(false);
        AtomicReference<InputStream> activeBodyStream = new AtomicReference<>();
        CompletableFuture<HttpResponse<InputStream>> future =
                wireClient.httpClient().sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());

        AutoCloseable abortReg = effectiveSignal.onAbort(() -> {
            abortedBySignal.set(true);
            future.cancel(true);
            InputStream s = activeBodyStream.getAndSet(null);
            InstaBoxWireClient.closeQuietly(s);
        });

        boolean handedOff = false;
        try {
            HttpResponse<InputStream> resp = future.get(httpHeaderTimeout.toMillis(), TimeUnit.MILLISECONDS);
            handedOff = true;
            return new ExecHttpExchange(resp, abortReg, abortedBySignal, activeBodyStream);
        } catch (CancellationException e) {
            if (abortedBySignal.get() || effectiveSignal.isAborted()) {
                throw abortedException(effectiveSignal);
            }
            throw new SandboxException("InstaBox exec request was cancelled", e);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            if (abortedBySignal.get() || effectiveSignal.isAborted()) {
                throw abortedException(effectiveSignal);
            }
            throw new AbortSignal.AbortedException("Exec interrupted");
        } catch (TimeoutException e) {
            future.cancel(true);
            return null;
        } catch (ExecutionException e) {
            if (abortedBySignal.get() || effectiveSignal.isAborted()) {
                throw abortedException(effectiveSignal);
            }
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new SandboxException("InstaBox exec HTTP request failed: " + cause.getMessage(), cause);
        } finally {
            if (!handedOff) {
                InstaBoxWireClient.closeQuietly(abortReg);
            }
        }
    }

    private ExecResult readSseExecResponse(
            InputStream stream,
            long startNanos,
            int maxOutputBytes,
            Consumer<String> onOutputLine,
            AbortSignal abortSignal,
            AtomicBoolean abortedBySignal
    ) {
        SseExecAccumulator accumulator = new SseExecAccumulator(maxOutputBytes, onOutputLine);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (abortedBySignal.get() || abortSignal.isAborted()) {
                    throw abortedException(abortSignal);
                }
                if (line.isEmpty()) {
                    accumulator.flushPendingEvent();
                    continue;
                }
                if (line.charAt(0) == ':') {
                    // SSE comment (e.g. ": ping")
                    continue;
                }
                if (line.startsWith("event:")) {
                    accumulator.setEvent(stripSingleLeadingSpace(line.substring(6)).trim());
                } else if (line.startsWith("data:")) {
                    accumulator.appendData(stripSingleLeadingSpace(line.substring(5)));
                }
            }
            accumulator.flushPendingEvent();
        } catch (IOException e) {
            if (abortedBySignal.get() || abortSignal.isAborted()) {
                throw abortedException(abortSignal);
            }
            throw new SandboxException("InstaBox exec SSE stream failed: " + e.getMessage(), e);
        }

        if (abortedBySignal.get() || abortSignal.isAborted()) {
            throw abortedException(abortSignal);
        }
        return accumulator.toExecResult(startNanos);
    }

    private ExecResult parseJsonExecResponse(
            String jsonBody,
            long startNanos,
            int maxOutputBytes,
            Consumer<String> onOutputLine
    ) {
        JsonNode root = InstaBoxWireClient.parseJson(jsonBody, "exec JSON response");
        if (root.has("error") && !root.get("error").isNull()) {
            int status = root.path("status").asInt(500);
            throw InstaBoxWireClient.apiException("exec command", status, jsonBody);
        }
        String rawStdout = root.path("stdout").asText("");
        String rawStderr = root.path("stderr").asText("");
        int exitCode = root.path("exitCode").asInt(0);
        boolean timedOut = root.path("timedOut").asBoolean(false);
        boolean serverTruncated = root.path("truncated").asBoolean(false);

        InstaBoxOutputBuffers.BoundedTailBuffer stdoutBuf = new InstaBoxOutputBuffers.BoundedTailBuffer(maxOutputBytes);
        InstaBoxOutputBuffers.BoundedTailBuffer stderrBuf = new InstaBoxOutputBuffers.BoundedTailBuffer(maxOutputBytes);
        stdoutBuf.append(rawStdout);
        stderrBuf.append(rawStderr);

        if (onOutputLine != null) {
            InstaBoxOutputBuffers.LineEmitter outEmitter = new InstaBoxOutputBuffers.LineEmitter(onOutputLine);
            outEmitter.accept(rawStdout);
            outEmitter.flush();
            InstaBoxOutputBuffers.LineEmitter errEmitter = new InstaBoxOutputBuffers.LineEmitter(onOutputLine);
            errEmitter.accept(rawStderr);
            errEmitter.flush();
        }

        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        boolean truncated = serverTruncated || stdoutBuf.truncated() || stderrBuf.truncated();
        return new ExecResult(
                exitCode,
                stdoutBuf.toUtf8String(),
                stderrBuf.toUtf8String(),
                durationMs,
                timedOut,
                truncated
        );
    }

    private static String extractStreamChunk(String payload) {
        if (payload == null || payload.isEmpty()) {
            return "";
        }
        try {
            JsonNode node = InstaBoxWireClient.mapper().readTree(payload);
            if (node.isObject() && node.has("data")) {
                return node.path("data").asText("");
            }
            if (node.isTextual()) {
                return node.asText("");
            }
        } catch (Exception ignored) {
            // Fall back to raw text if payload is not JSON-wrapped.
        }
        return payload;
    }

    private static AbortSignal.AbortedException abortedException(AbortSignal signal) {
        String reason = signal != null && signal.reason() != null ? signal.reason() : "Aborted";
        return new AbortSignal.AbortedException(reason);
    }

    private static String stripSingleLeadingSpace(String s) {
        return !s.isEmpty() && s.charAt(0) == ' ' ? s.substring(1) : s;
    }

    private record ExecHttpExchange(
            HttpResponse<InputStream> response,
            AutoCloseable abortReg,
            AtomicBoolean abortedBySignal,
            AtomicReference<InputStream> activeBodyStream
    ) {
        void close(InputStream tracked) {
            InstaBoxWireClient.closeQuietly(abortReg);
            InputStream remaining = activeBodyStream.getAndSet(null);
            InstaBoxWireClient.closeQuietly(remaining);
            if (tracked != null && tracked != remaining) {
                InstaBoxWireClient.closeQuietly(tracked);
            }
        }
    }

    private static final class SseExecAccumulator {
        private final InstaBoxOutputBuffers.BoundedTailBuffer stdoutBuf;
        private final InstaBoxOutputBuffers.BoundedTailBuffer stderrBuf;
        private final InstaBoxOutputBuffers.LineEmitter stdoutLines;
        private final InstaBoxOutputBuffers.LineEmitter stderrLines;
        private final StringBuilder dataBuf = new StringBuilder();
        private String currentEvent = "";
        private int exitCode;
        private boolean timedOut;
        private boolean serverTruncated;
        private boolean sawExit;

        SseExecAccumulator(int maxOutputBytes, Consumer<String> onOutputLine) {
            this.stdoutBuf = new InstaBoxOutputBuffers.BoundedTailBuffer(maxOutputBytes);
            this.stderrBuf = new InstaBoxOutputBuffers.BoundedTailBuffer(maxOutputBytes);
            this.stdoutLines = onOutputLine != null ? new InstaBoxOutputBuffers.LineEmitter(onOutputLine) : null;
            this.stderrLines = onOutputLine != null ? new InstaBoxOutputBuffers.LineEmitter(onOutputLine) : null;
        }

        void setEvent(String eventName) {
            this.currentEvent = eventName;
        }

        void appendData(String dataLine) {
            if (dataBuf.length() > 0) {
                dataBuf.append('\n');
            }
            dataBuf.append(dataLine);
        }

        void flushPendingEvent() {
            if (currentEvent.isEmpty() && dataBuf.length() == 0) {
                return;
            }
            String eventName = currentEvent;
            String payload = dataBuf.toString();
            currentEvent = "";
            dataBuf.setLength(0);
            dispatchEvent(eventName, payload);
        }

        ExecResult toExecResult(long startNanos) {
            if (stdoutLines != null) {
                stdoutLines.flush();
            }
            if (stderrLines != null) {
                stderrLines.flush();
            }
            if (!sawExit) {
                throw new SandboxException("InstaBox exec SSE stream closed without an exit event");
            }
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            boolean truncated = serverTruncated || stdoutBuf.truncated() || stderrBuf.truncated();
            return new ExecResult(
                    exitCode,
                    stdoutBuf.toUtf8String(),
                    stderrBuf.toUtf8String(),
                    durationMs,
                    timedOut,
                    truncated
            );
        }

        private void dispatchEvent(String eventName, String payload) {
            if ("stdout".equals(eventName)) {
                appendChunk(extractStreamChunk(payload), stdoutBuf, stdoutLines);
                return;
            }
            if ("stderr".equals(eventName)) {
                appendChunk(extractStreamChunk(payload), stderrBuf, stderrLines);
                return;
            }
            if ("exit".equals(eventName)) {
                applyExitEvent(payload);
                return;
            }
            if ("error".equals(eventName)) {
                InstaBoxWireClient.ApiError err = InstaBoxWireClient.parseError(payload);
                String msg = !err.code().isEmpty()
                        ? "[" + err.code() + "] " + err.message()
                        : (err.message().isEmpty() ? payload : err.message());
                throw new SandboxException("InstaBox exec stream error: " + msg);
            }
        }

        private void applyExitEvent(String payload) {
            JsonNode node = InstaBoxWireClient.parseJson(payload, "SSE exit event");
            String fallbackStdout = node.path("stdout").asText("");
            String fallbackStderr = node.path("stderr").asText("");
            if (stdoutBuf.isEmpty()) {
                appendChunk(fallbackStdout, stdoutBuf, stdoutLines);
            }
            if (stderrBuf.isEmpty()) {
                appendChunk(fallbackStderr, stderrBuf, stderrLines);
            }
            this.exitCode = node.path("exitCode").asInt(0);
            this.timedOut = node.path("timedOut").asBoolean(false);
            this.serverTruncated = node.path("truncated").asBoolean(false);
            this.sawExit = true;
        }

        private static void appendChunk(
                String chunk,
                InstaBoxOutputBuffers.BoundedTailBuffer buf,
                InstaBoxOutputBuffers.LineEmitter emitter
        ) {
            if (!chunk.isEmpty()) {
                buf.append(chunk);
                if (emitter != null) {
                    emitter.accept(chunk);
                }
            }
        }
    }
}
