package dev.openhusky.mcp.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.mcp.McpProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure-JDK newline-delimited JSON-RPC 2.0 stdio server transport over arbitrary
 * {@link InputStream}/{@link OutputStream} pairs with {@link ReentrantLock}-serialized
 * frame writes, virtual-thread request dispatch, inline {@code notifications/cancelled}
 * handling, bounded line size, and strict stdout purity.
 */
public final class StdioMcpServerTransport implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(StdioMcpServerTransport.class);
    public static final int DEFAULT_MAX_LINE_BYTES = 4 * 1024 * 1024;
    private static final String STDIO_SCOPE = "stdio";

    private final McpServer server;
    private final InputStream input;
    private final OutputStream output;
    private final Principal principal;
    private final Map<String, Object> attributes;
    private final int maxLineBytes;

    private final ReentrantLock writeLock = new ReentrantLock();
    private final ReentrantLock activeLock = new ReentrantLock();
    private final Condition noActiveTasks = activeLock.newCondition();
    private final AtomicInteger activeTasks = new AtomicInteger(0);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AbortSignal.Controller transportAbort = AbortSignal.create();
    private final ExecutorService workerExecutor =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mcp-stdio-worker-");

    private StdioMcpServerTransport(Builder builder) {
        this.server = Objects.requireNonNull(builder.server, "server");
        this.input = builder.input != null ? builder.input : System.in;
        this.output = builder.output != null ? builder.output : System.out;
        this.principal = builder.principal != null ? builder.principal : Principal.anonymous();
        this.attributes = (builder.attributes == null || builder.attributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.attributes));
        this.maxLineBytes = builder.maxLineBytes;
    }

    public static Builder builder(McpServer server) {
        return new Builder(server);
    }

    public void start() {
        if (closed.get()) {
            throw new IllegalStateException("StdioMcpServerTransport is closed");
        }
        if (started.compareAndSet(false, true)) {
            HuskyExecutors.startThread("openhusky-mcp-stdio-server-reader", this::readLoop);
        }
    }

    public void runBlocking() {
        if (closed.get()) {
            return;
        }
        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException("StdioMcpServerTransport is already started");
        }
        readLoop();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        transportAbort.abort("StdioMcpServerTransport closed");
        try {
            input.close();
        } catch (IOException ignored) {
            // Best-effort reader wakeup on close.
        }
        HuskyExecutors.close(workerExecutor);
    }

    private void readLoop() {
        BufferedInputStream buffered = new BufferedInputStream(input, 8192);
        ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream(256);
        try {
            while (!closed.get()) {
                LineReadOutcome outcome = readBoundedLine(buffered, lineBuffer, maxLineBytes);
                if (outcome.eof() && outcome.line() == null) {
                    break;
                }
                if (outcome.overflowed()) {
                    writeFrame(McpProtocol.responseError(
                            NullNode.getInstance(),
                            McpProtocol.JSONRPC_INVALID_REQUEST,
                            "Line exceeds maximum size of " + maxLineBytes + " bytes"));
                    if (outcome.eof()) {
                        break;
                    }
                    continue;
                }
                String line = outcome.line();
                if (line != null && !line.isBlank()) {
                    handleLine(line);
                }
                if (outcome.eof()) {
                    break;
                }
            }
        } catch (IOException e) {
            if (!closed.get()) {
                log.debug("MCP stdio server reader terminated: {}", e.getMessage());
            }
        } finally {
            awaitInFlightRequests(Duration.ofSeconds(5));
            close();
        }
    }

    private void handleLine(String line) {
        final JsonNode node;
        try {
            node = McpProtocol.mapper().readTree(line);
        } catch (JsonProcessingException e) {
            writeFrame(McpProtocol.responseError(
                    NullNode.getInstance(), McpProtocol.JSONRPC_PARSE_ERROR, "Parse error"));
            return;
        }
        if (node == null || !node.isObject()) {
            writeFrame(McpProtocol.responseError(
                    NullNode.getInstance(), McpProtocol.JSONRPC_INVALID_REQUEST,
                    "JSON-RPC message must be a JSON object"));
            return;
        }

        String method = node.path("method").asText("");
        JsonNode idNode = node.get("id");
        boolean hasId = idNode != null && !idNode.isNull() && !idNode.isMissingNode();

        // Handle cancellation inline so in-flight virtual threads abort immediately.
        if (!hasId && "notifications/cancelled".equals(method)) {
            JsonNode params = node.get("params");
            if (params != null && params.isObject()) {
                JsonNode reqId = params.get("requestId");
                String reason = params.hasNonNull("reason") ? params.get("reason").asText() : null;
                server.cancelRequest(STDIO_SCOPE, reqId, reason);
            }
            return;
        }

        if (!hasId && "notifications/initialized".equals(method)) {
            McpServer.DispatchContext ctx = new McpServer.DispatchContext(
                    STDIO_SCOPE, STDIO_SCOPE, principal, transportAbort.signal(), null, attributes);
            server.dispatch(node, ctx);
            return;
        }

        activeTasks.incrementAndGet();
        try {
            workerExecutor.execute(() -> {
                try {
                    if (closed.get()) {
                        return;
                    }
                    McpServer.DispatchContext ctx = new McpServer.DispatchContext(
                            STDIO_SCOPE,
                            STDIO_SCOPE,
                            principal,
                            transportAbort.signal(),
                            this::writeFrame,
                            attributes
                    );
                    McpServer.DispatchResult result = server.dispatch(node, ctx);
                    if (result.response() != null) {
                        writeFrame(result.response());
                    }
                } catch (Exception ex) {
                    log.debug("Unexpected error dispatching stdio MCP request '{}': {}",
                            method, ex.getMessage(), ex);
                    if (hasId) {
                        writeFrame(McpProtocol.responseError(
                                idNode, McpProtocol.JSONRPC_INTERNAL_ERROR, "Internal server error"));
                    }
                } finally {
                    markTaskComplete();
                }
            });
        } catch (RuntimeException rejected) {
            markTaskComplete();
            log.debug("Rejected stdio MCP request '{}' during shutdown: {}", method, rejected.getMessage());
        }
    }

    private void markTaskComplete() {
        if (activeTasks.decrementAndGet() == 0) {
            activeLock.lock();
            try {
                noActiveTasks.signalAll();
            } finally {
                activeLock.unlock();
            }
        }
    }

    private void awaitInFlightRequests(Duration timeout) {
        if (activeTasks.get() == 0) {
            return;
        }
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        activeLock.lock();
        try {
            while (activeTasks.get() > 0 && !closed.get()) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0L) {
                    break;
                }
                noActiveTasks.awaitNanos(remaining);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            activeLock.unlock();
        }
    }

    private void writeFrame(ObjectNode payload) {
        if (closed.get() || payload == null) {
            return;
        }
        final byte[] bytes;
        try {
            String json = McpProtocol.mapper().writeValueAsString(payload);
            bytes = (json + "\n").getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException e) {
            log.debug("Failed serializing stdio MCP frame: {}", e.getMessage());
            return;
        }

        writeLock.lock();
        try {
            if (closed.get()) {
                return;
            }
            output.write(bytes);
            output.flush();
        } catch (IOException e) {
            if (!closed.get()) {
                log.debug("Failed writing stdio MCP frame: {}", e.getMessage());
            }
        } finally {
            writeLock.unlock();
        }
    }

    private record LineReadOutcome(String line, boolean overflowed, boolean eof) {}

    private static LineReadOutcome readBoundedLine(BufferedInputStream in,
                                                   ByteArrayOutputStream buffer,
                                                   int maxLineBytes) throws IOException {
        buffer.reset();
        boolean overflowed = false;
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                if (overflowed) {
                    return new LineReadOutcome(null, true, false);
                }
                byte[] raw = buffer.toByteArray();
                int len = raw.length;
                if (len > 0 && raw[len - 1] == '\r') {
                    len--;
                }
                return new LineReadOutcome(new String(raw, 0, len, StandardCharsets.UTF_8), false, false);
            }
            if (!overflowed) {
                if (buffer.size() >= maxLineBytes) {
                    overflowed = true;
                    buffer.reset();
                } else {
                    buffer.write(b);
                }
            }
        }
        if (overflowed) {
            return new LineReadOutcome(null, true, true);
        }
        if (buffer.size() == 0) {
            return new LineReadOutcome(null, false, true);
        }
        byte[] raw = buffer.toByteArray();
        int len = raw.length;
        if (len > 0 && raw[len - 1] == '\r') {
            len--;
        }
        return new LineReadOutcome(new String(raw, 0, len, StandardCharsets.UTF_8), false, true);
    }

    public static final class Builder {
        private final McpServer server;
        private InputStream input;
        private OutputStream output;
        private Principal principal;
        private Map<String, Object> attributes;
        private int maxLineBytes = DEFAULT_MAX_LINE_BYTES;

        private Builder(McpServer server) {
            this.server = Objects.requireNonNull(server, "server");
        }

        public Builder input(InputStream input) {
            this.input = input;
            return this;
        }

        public Builder output(OutputStream output) {
            this.output = output;
            return this;
        }

        public Builder principal(Principal principal) {
            this.principal = principal;
            return this;
        }

        public Builder attributes(Map<String, Object> attributes) {
            this.attributes = attributes;
            return this;
        }

        public Builder maxLineBytes(int maxLineBytes) {
            if (maxLineBytes <= 0) {
                throw new IllegalArgumentException("maxLineBytes must be positive: " + maxLineBytes);
            }
            this.maxLineBytes = maxLineBytes;
            return this;
        }

        public StdioMcpServerTransport build() {
            return new StdioMcpServerTransport(this);
        }
    }
}
