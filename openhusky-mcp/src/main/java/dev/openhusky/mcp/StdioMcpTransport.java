package dev.openhusky.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Virtual-thread-safe stdio {@link McpTransport} spawning a child MCP server process
 * and framing newline-delimited JSON-RPC 2.0 messages over {@code stdin}/{@code stdout}.
 */
public final class StdioMcpTransport implements McpTransport {

    private static final Logger log = LoggerFactory.getLogger(StdioMcpTransport.class);
    private static final int STDERR_RING_CAPACITY = 64;

    private record PendingRequest(
            CompletableFuture<Response> future,
            String progressToken,
            Consumer<JsonNode> onNotification
    ) {}

    private final List<String> command;
    private final Map<String, String> environment;
    private final Path workingDirectory;
    private final Duration shutdownGracePeriod;

    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final ReentrantLock writeLock = new ReentrantLock();
    private final ReentrantLock stderrLock = new ReentrantLock();

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentMap<Long, PendingRequest> pendingRequests = new ConcurrentHashMap<>();
    private final Deque<String> stderrRing = new ArrayDeque<>(STDERR_RING_CAPACITY);

    private volatile Consumer<JsonNode> notificationHandler;
    private volatile Process process;
    private volatile BufferedWriter stdinWriter;
    private volatile Thread stdoutThread;
    private volatile Thread stderrThread;
    private volatile McpException terminalFailure;

    private StdioMcpTransport(Builder builder) {
        this.command = List.copyOf(builder.command);
        this.environment = Map.copyOf(builder.environment);
        this.workingDirectory = builder.workingDirectory;
        this.shutdownGracePeriod = builder.shutdownGracePeriod;
    }

    public static Builder builder(List<String> command) {
        return new Builder(command);
    }

    @Override
    public void start() {
        if (closed.get()) {
            throw new McpException("Stdio MCP transport is already closed");
        }
        if (started.get()) {
            return;
        }
        lifecycleLock.lock();
        try {
            if (closed.get()) {
                throw new McpException("Stdio MCP transport is already closed");
            }
            if (!started.compareAndSet(false, true)) {
                return;
            }
            ProcessBuilder pb = new ProcessBuilder(command);
            if (!environment.isEmpty()) {
                pb.environment().putAll(environment);
            }
            if (workingDirectory != null) {
                pb.directory(workingDirectory.toFile());
            }

            Process spawned = pb.start();
            this.process = spawned;
            this.stdinWriter = new BufferedWriter(new OutputStreamWriter(spawned.getOutputStream(), StandardCharsets.UTF_8));
            this.stderrThread = HuskyExecutors.startThread("mcp-stdio-stderr", () -> readStderrLoop(spawned));
            this.stdoutThread = HuskyExecutors.startThread("mcp-stdio-stdout", () -> readStdoutLoop(spawned));
        } catch (IOException e) {
            started.set(false);
            throw new McpException("Failed to start MCP stdio process: " + command, e);
        } finally {
            lifecycleLock.unlock();
        }
    }

    @Override
    public Response sendRequest(long requestId,
                                String method,
                                JsonNode params,
                                Duration timeout,
                                AbortSignal signal,
                                Consumer<JsonNode> onNotification) {
        if (closed.get()) {
            throw new McpException("Stdio MCP transport is closed");
        }
        if (!started.get()) {
            throw new McpException("Stdio MCP transport has not been started");
        }
        McpException existingFailure = this.terminalFailure;
        if (existingFailure != null) {
            throw existingFailure;
        }

        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();

        String progressToken = extractProgressToken(params);
        CompletableFuture<Response> future = new CompletableFuture<>();
        PendingRequest pending = new PendingRequest(future, progressToken, onNotification);
        pendingRequests.put(requestId, pending);

        AutoCloseable abortReg = effectiveSignal.onAbort(() ->
                future.completeExceptionally(new AbortSignal.AbortedException(effectiveSignal.reason())));
        try {
            McpException failure = this.terminalFailure;
            if (failure != null) {
                throw failure;
            }
            String jsonLine = McpProtocol.mapper().writeValueAsString(McpProtocol.request(requestId, method, params));
            writeLine(jsonLine);

            if (timeout != null && !timeout.isZero() && !timeout.isNegative()) {
                return future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            }
            return future.get();
        } catch (JsonProcessingException e) {
            throw new McpException("Failed to serialize MCP request '" + method + "'", e);
        } catch (TimeoutException e) {
            throw new McpException("MCP stdio request '" + method + "' timed out after " + timeout, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (effectiveSignal.isAborted()) {
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }
            throw new McpException("Interrupted waiting for MCP response to '" + method + "'", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof AbortSignal.AbortedException aborted) {
                throw aborted;
            }
            if (cause instanceof McpException mcpEx) {
                throw mcpEx;
            }
            throw new McpException("MCP stdio request '" + method + "' failed: " + cause.getMessage(), cause);
        } finally {
            pendingRequests.remove(requestId);
            closeQuietly(abortReg);
        }
    }

    @Override
    public void sendNotification(String method, JsonNode params) {
        if (closed.get()) {
            return;
        }
        if (!started.get()) {
            throw new McpException("Stdio MCP transport has not been started");
        }
        try {
            String jsonLine = McpProtocol.mapper().writeValueAsString(McpProtocol.notification(method, params));
            writeLine(jsonLine);
        } catch (JsonProcessingException e) {
            throw new McpException("Failed to serialize MCP notification '" + method + "'", e);
        }
    }

    @Override
    public void setNotificationHandler(Consumer<JsonNode> handler) {
        this.notificationHandler = handler;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        failAllPending(new McpException("MCP stdio transport closed"));

        BufferedWriter writer = this.stdinWriter;
        if (writer != null) {
            writeLock.lock();
            try {
                writer.close();
            } catch (IOException ignored) {
                // Best-effort stdin close to signal EOF to child process.
            } finally {
                writeLock.unlock();
            }
        }

        Process proc = this.process;
        if (proc != null && proc.isAlive()) {
            try {
                long graceMs = Math.max(0L, shutdownGracePeriod.toMillis());
                if (!proc.waitFor(graceMs, TimeUnit.MILLISECONDS)) {
                    proc.destroy();
                    if (!proc.waitFor(200, TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                proc.destroyForcibly();
            }
        }
    }

    private void writeLine(String jsonLine) {
        BufferedWriter writer = this.stdinWriter;
        if (writer == null || closed.get()) {
            throw new McpException("MCP stdio stdin stream is closed");
        }
        IOException writeError = null;
        writeLock.lock();
        try {
            if (closed.get()) {
                throw new McpException("MCP stdio stdin stream is closed");
            }
            writer.write(jsonLine);
            writer.write('\n');
            writer.flush();
        } catch (IOException e) {
            writeError = e;
        } finally {
            writeLock.unlock();
        }
        if (writeError != null) {
            McpException failure = awaitTerminalFailureIfExited();
            if (failure != null) {
                throw failure;
            }
            throw new McpException("Failed writing to MCP stdio process stdin", writeError);
        }
    }

    private McpException awaitTerminalFailureIfExited() {
        McpException failure = this.terminalFailure;
        if (failure != null || closed.get()) {
            return failure;
        }
        Thread outThread = this.stdoutThread;
        if (outThread != null && Thread.currentThread() != outThread) {
            try {
                outThread.join(2_500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return this.terminalFailure;
    }

    private void readStdoutLoop(Process proc) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!closed.get() && (line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                handleStdoutLine(line);
            }
        } catch (IOException e) {
            if (!closed.get()) {
                log.debug("MCP stdio stdout reader terminated with error: {}", e.getMessage());
            }
        } finally {
            if (!closed.get()) {
                handleUnexpectedExit(proc);
            }
        }
    }

    private void readStderrLoop(Process proc) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                recordStderr(line);
                log.debug("[mcp-stderr] {}", line);
            }
        } catch (IOException ignored) {
            // Stream closed on process exit.
        }
    }

    private void handleStdoutLine(String line) {
        final JsonNode node;
        try {
            node = McpProtocol.mapper().readTree(line);
        } catch (JsonProcessingException e) {
            log.debug("Ignoring non-JSON stdout line from MCP server: {}", line);
            return;
        }
        if (node == null || !node.isObject()) {
            log.debug("Ignoring non-object JSON stdout line from MCP server: {}", line);
            return;
        }

        boolean hasMethod = node.hasNonNull("method");
        JsonNode idNode = node.get("id");
        boolean hasId = idNode != null && !idNode.isNull();

        if (hasId && !hasMethod) {
            Long id = parseNumericId(idNode);
            if (id != null) {
                PendingRequest pending = pendingRequests.get(id);
                if (pending != null) {
                    pending.future().complete(new Response(node.get("result"), node.get("error")));
                }
            }
            return;
        }

        if (hasMethod && hasId) {
            String method = node.get("method").asText("");
            HuskyExecutors.startThread(() -> respondToServerRequest(idNode, method));
            return;
        }

        if (hasMethod) {
            dispatchNotification(node);
        }
    }

    private void respondToServerRequest(JsonNode idNode, String method) {
        if (closed.get()) {
            return;
        }
        try {
            JsonNode payload = "ping".equals(method)
                    ? McpProtocol.responseResult(idNode, McpProtocol.objectNode())
                    : McpProtocol.responseError(idNode, McpProtocol.JSONRPC_METHOD_NOT_FOUND, "Method not found: " + method);
            writeLine(McpProtocol.mapper().writeValueAsString(payload));
        } catch (Exception e) {
            log.debug("Failed responding to MCP server request '{}': {}", method, e.getMessage());
        }
    }

    private void dispatchNotification(JsonNode notification) {
        String method = notification.path("method").asText("");
        if ("notifications/progress".equals(method)) {
            JsonNode tokenNode = notification.path("params").path("progressToken");
            String token = tokenNode.isMissingNode() || tokenNode.isNull() ? null : tokenNode.asText();
            if (token != null) {
                for (PendingRequest pending : pendingRequests.values()) {
                    if (token.equals(pending.progressToken()) && pending.onNotification() != null) {
                        try {
                            pending.onNotification().accept(notification);
                        } catch (Exception e) {
                            log.debug("Progress notification listener error: {}", e.getMessage());
                        }
                    }
                }
            }
        }

        Consumer<JsonNode> globalHandler = this.notificationHandler;
        if (globalHandler != null) {
            try {
                globalHandler.accept(notification);
            } catch (Exception e) {
                log.debug("Global MCP notification handler error: {}", e.getMessage());
            }
        }
    }

    private void handleUnexpectedExit(Process proc) {
        try {
            // Wait first for the process to finish JVM/OS teardown after stdout EOF (returns immediately
            // once exited; avoids racing process reaping on busy CI runners), then drain stderr.
            proc.waitFor(2_000, TimeUnit.MILLISECONDS);
            Thread errThread = this.stderrThread;
            if (errThread != null) {
                errThread.join(500);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String exitInfo = proc.isAlive() ? "still running (stdout EOF)" : ("exitCode=" + proc.exitValue());
        String stderrSummary = recentStderr();
        String message = stderrSummary.isEmpty()
                ? "MCP stdio process exited unexpectedly (" + exitInfo + ")"
                : "MCP stdio process exited unexpectedly (" + exitInfo + "), stderr:\n" + stderrSummary;
        McpException failure = new McpException(message);
        this.terminalFailure = failure;
        failAllPending(failure);
    }

    private void failAllPending(McpException failure) {
        for (Map.Entry<Long, PendingRequest> entry : pendingRequests.entrySet()) {
            entry.getValue().future().completeExceptionally(failure);
        }
    }

    private void recordStderr(String line) {
        stderrLock.lock();
        try {
            if (stderrRing.size() >= STDERR_RING_CAPACITY) {
                stderrRing.removeFirst();
            }
            stderrRing.addLast(line);
        } finally {
            stderrLock.unlock();
        }
    }

    private String recentStderr() {
        stderrLock.lock();
        try {
            return String.join("\n", stderrRing);
        } finally {
            stderrLock.unlock();
        }
    }

    private static String extractProgressToken(JsonNode params) {
        if (params == null) {
            return null;
        }
        JsonNode tokenNode = params.path("_meta").path("progressToken");
        return tokenNode.isMissingNode() || tokenNode.isNull() ? null : tokenNode.asText();
    }

    private static Long parseNumericId(JsonNode idNode) {
        if (idNode.isIntegralNumber()) {
            return idNode.asLong();
        }
        if (idNode.isTextual()) {
            try {
                return Long.parseLong(idNode.asText());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
    }

    public static final class Builder {
        private final List<String> command;
        private Map<String, String> environment = new LinkedHashMap<>();
        private Path workingDirectory;
        private Duration shutdownGracePeriod = Duration.ofSeconds(2);

        private Builder(List<String> command) {
            Objects.requireNonNull(command, "command");
            if (command.isEmpty()) {
                throw new IllegalArgumentException("command must not be empty");
            }
            this.command = List.copyOf(command);
        }

        public Builder environment(Map<String, String> environment) {
            this.environment = environment == null ? Map.of() : new LinkedHashMap<>(environment);
            return this;
        }

        public Builder workingDirectory(Path workingDirectory) {
            this.workingDirectory = workingDirectory;
            return this;
        }

        public Builder shutdownGracePeriod(Duration shutdownGracePeriod) {
            this.shutdownGracePeriod = shutdownGracePeriod == null ? Duration.ofSeconds(2) : shutdownGracePeriod;
            return this;
        }

        public StdioMcpTransport build() {
            return new StdioMcpTransport(this);
        }
    }
}
