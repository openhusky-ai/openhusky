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
        String jsonBody = InstaBoxWireClient.writeJson(payload);
        Duration httpHeaderTimeout = effectiveTimeout.plusSeconds(15L);

        for (int attempt = 0; attempt < 2; attempt++) {
            effectiveSignal.throwIfAborted();
            long startNanos = System.nanoTime();

            HttpRequest req = wireClient.newRequest("/v1/machines/" + encodedMachineId + "/exec", httpHeaderTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();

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

            HttpResponse<InputStream> resp = null;
            InputStream tracked = null;
            try {
                try {
                    resp = future.get(httpHeaderTimeout.toMillis(), TimeUnit.MILLISECONDS);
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
                    long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    return new ExecResult(124, "", "Exec timed out waiting for InstaBox response", durationMs, true, false);
                } catch (ExecutionException e) {
                    if (abortedBySignal.get() || effectiveSignal.isAborted()) {
                        throw abortedException(effectiveSignal);
                    }
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    throw new SandboxException("InstaBox exec HTTP request failed: " + cause.getMessage(), cause);
                }

                tracked = streamTracker.apply(resp.body());
                activeBodyStream.set(tracked);
                if (abortedBySignal.get() || effectiveSignal.isAborted()) {
                    InstaBoxWireClient.closeQuietly(tracked);
                    throw abortedException(effectiveSignal);
                }

                int status = resp.statusCode();
                if (status != 200) {
                    String errBody = InstaBoxWireClient.readAndCloseStream(tracked);
                    tracked = null;
                    activeBodyStream.set(null);
                    if (attempt == 0 && lifecycle.shouldAutoWake(status, errBody)) {
                        lifecycle.ensureRunning(null);
                        continue;
                    }
                    throw InstaBoxWireClient.apiException("exec command", status, errBody);
                }

                String contentType = resp.headers().firstValue("Content-Type").orElse("");
                if (contentType.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
                    return readSseExecResponse(
                            tracked,
                            startNanos,
                            effectiveMaxBytes,
                            onOutputLine,
                            effectiveSignal,
                            abortedBySignal
                    );
                } else {
                    String jsonResp = InstaBoxWireClient.readAndCloseStream(tracked);
                    tracked = null;
                    activeBodyStream.set(null);
                    return parseJsonExecResponse(jsonResp, startNanos, effectiveMaxBytes, onOutputLine);
                }
            } finally {
                InstaBoxWireClient.closeQuietly(abortReg);
                InputStream remaining = activeBodyStream.getAndSet(null);
                InstaBoxWireClient.closeQuietly(remaining);
                if (tracked != null && tracked != remaining) {
                    InstaBoxWireClient.closeQuietly(tracked);
                }
            }
        }
        throw new SandboxException("InstaBox exec failed after auto-wake retry");
    }

    private ExecResult readSseExecResponse(
            InputStream stream,
            long startNanos,
            int maxOutputBytes,
            Consumer<String> onOutputLine,
            AbortSignal abortSignal,
            AtomicBoolean abortedBySignal
    ) {
        InstaBoxOutputBuffers.BoundedTailBuffer stdoutBuf = new InstaBoxOutputBuffers.BoundedTailBuffer(maxOutputBytes);
        InstaBoxOutputBuffers.BoundedTailBuffer stderrBuf = new InstaBoxOutputBuffers.BoundedTailBuffer(maxOutputBytes);
        InstaBoxOutputBuffers.LineEmitter stdoutLines =
                onOutputLine != null ? new InstaBoxOutputBuffers.LineEmitter(onOutputLine) : null;
        InstaBoxOutputBuffers.LineEmitter stderrLines =
                onOutputLine != null ? new InstaBoxOutputBuffers.LineEmitter(onOutputLine) : null;

        int exitCode = 0;
        boolean timedOut = false;
        boolean serverTruncated = false;
        boolean sawExit = false;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String currentEvent = "";
            StringBuilder dataBuf = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (abortedBySignal.get() || abortSignal.isAborted()) {
                    throw abortedException(abortSignal);
                }
                if (line.isEmpty()) {
                    if (!currentEvent.isEmpty() || dataBuf.length() > 0) {
                        SseExit exit = dispatchSseEvent(
                                currentEvent,
                                dataBuf.toString(),
                                stdoutBuf,
                                stderrBuf,
                                stdoutLines,
                                stderrLines
                        );
                        if (exit != null) {
                            exitCode = exit.exitCode();
                            timedOut = exit.timedOut();
                            serverTruncated = exit.truncated();
                            sawExit = true;
                        }
                        currentEvent = "";
                        dataBuf.setLength(0);
                    }
                    continue;
                }
                if (line.charAt(0) == ':') {
                    // SSE comment (e.g. ": ping")
                    continue;
                }
                if (line.startsWith("event:")) {
                    currentEvent = stripSingleLeadingSpace(line.substring(6)).trim();
                } else if (line.startsWith("data:")) {
                    if (dataBuf.length() > 0) {
                        dataBuf.append('\n');
                    }
                    dataBuf.append(stripSingleLeadingSpace(line.substring(5)));
                }
            }
            if (!currentEvent.isEmpty() || dataBuf.length() > 0) {
                SseExit exit = dispatchSseEvent(
                        currentEvent,
                        dataBuf.toString(),
                        stdoutBuf,
                        stderrBuf,
                        stdoutLines,
                        stderrLines
                );
                if (exit != null) {
                    exitCode = exit.exitCode();
                    timedOut = exit.timedOut();
                    serverTruncated = exit.truncated();
                    sawExit = true;
                }
            }
        } catch (IOException e) {
            if (abortedBySignal.get() || abortSignal.isAborted()) {
                throw abortedException(abortSignal);
            }
            throw new SandboxException("InstaBox exec SSE stream failed: " + e.getMessage(), e);
        }

        if (abortedBySignal.get() || abortSignal.isAborted()) {
            throw abortedException(abortSignal);
        }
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

    private SseExit dispatchSseEvent(
            String eventName,
            String payload,
            InstaBoxOutputBuffers.BoundedTailBuffer stdoutBuf,
            InstaBoxOutputBuffers.BoundedTailBuffer stderrBuf,
            InstaBoxOutputBuffers.LineEmitter stdoutLines,
            InstaBoxOutputBuffers.LineEmitter stderrLines
    ) {
        if ("stdout".equals(eventName)) {
            String chunk = extractStreamChunk(payload);
            if (!chunk.isEmpty()) {
                stdoutBuf.append(chunk);
                if (stdoutLines != null) {
                    stdoutLines.accept(chunk);
                }
            }
            return null;
        }
        if ("stderr".equals(eventName)) {
            String chunk = extractStreamChunk(payload);
            if (!chunk.isEmpty()) {
                stderrBuf.append(chunk);
                if (stderrLines != null) {
                    stderrLines.accept(chunk);
                }
            }
            return null;
        }
        if ("exit".equals(eventName)) {
            JsonNode node = InstaBoxWireClient.parseJson(payload, "SSE exit event");
            String fallbackStdout = node.path("stdout").asText("");
            String fallbackStderr = node.path("stderr").asText("");
            if (stdoutBuf.isEmpty() && !fallbackStdout.isEmpty()) {
                stdoutBuf.append(fallbackStdout);
                if (stdoutLines != null) {
                    stdoutLines.accept(fallbackStdout);
                }
            }
            if (stderrBuf.isEmpty() && !fallbackStderr.isEmpty()) {
                stderrBuf.append(fallbackStderr);
                if (stderrLines != null) {
                    stderrLines.accept(fallbackStderr);
                }
            }
            return new SseExit(
                    node.path("exitCode").asInt(0),
                    node.path("timedOut").asBoolean(false),
                    node.path("truncated").asBoolean(false)
            );
        }
        if ("error".equals(eventName)) {
            InstaBoxWireClient.ApiError err = InstaBoxWireClient.parseError(payload);
            String msg = !err.code().isEmpty()
                    ? "[" + err.code() + "] " + err.message()
                    : (err.message().isEmpty() ? payload : err.message());
            throw new SandboxException("InstaBox exec stream error: " + msg);
        }
        return null;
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

    private record SseExit(int exitCode, boolean timedOut, boolean truncated) {}
}
