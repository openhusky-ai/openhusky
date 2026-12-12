package dev.openhusky.sandbox;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Pure JDK 21 subprocess execution engine shared by {@link LocalHostSandbox},
 * {@link LocalOsSandbox}, and {@link DockerSandbox}.
 */
final class ProcessRunner {

    static final int MAX_OUTPUT_LINE_BYTES = 16 * 1024;
    private static final String LINE_TRUNCATED_SUFFIX = "... [truncated]";
    private static final Duration STREAM_JOIN_TIMEOUT = Duration.ofSeconds(2);

    private ProcessRunner() {}

    record RawResult(
            int exitCode,
            byte[] stdoutBytes,
            byte[] stderrBytes,
            long durationMs,
            boolean timedOut,
            boolean truncated
    ) {
        String stdoutString() {
            return new String(stdoutBytes, StandardCharsets.UTF_8);
        }

        String stderrString() {
            return new String(stderrBytes, StandardCharsets.UTF_8);
        }
    }

    static ExecResult run(
            List<String> command,
            Path workingDirectory,
            Map<String, String> env,
            Duration timeout,
            AbortSignal abortSignal,
            int maxOutputBytes,
            Consumer<String> onOutputLine,
            byte[] stdinBytes
    ) {
        RawResult raw = runRaw(command, workingDirectory, env, timeout, abortSignal, maxOutputBytes, onOutputLine, stdinBytes, true);
        return new ExecResult(
                raw.exitCode(),
                raw.stdoutString(),
                raw.stderrString(),
                raw.durationMs(),
                raw.timedOut(),
                raw.truncated()
        );
    }

    static RawResult runRaw(
            List<String> command,
            Path workingDirectory,
            Map<String, String> env,
            Duration timeout,
            AbortSignal abortSignal,
            int maxOutputBytes,
            Consumer<String> onOutputLine,
            byte[] stdinBytes
    ) {
        return runRaw(command, workingDirectory, env, timeout, abortSignal, maxOutputBytes, onOutputLine, stdinBytes, true);
    }

    static RawResult runRaw(
            List<String> command,
            Path workingDirectory,
            Map<String, String> env,
            Duration timeout,
            AbortSignal abortSignal,
            int maxOutputBytes,
            Consumer<String> onOutputLine,
            byte[] stdinBytes,
            boolean keepTail
    ) {
        AbortSignal effectiveSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
        effectiveSignal.throwIfAborted();

        Duration effectiveTimeout = timeout == null ? ExecRequest.DEFAULT_TIMEOUT : timeout;
        int effectiveMaxOutput = maxOutputBytes > 0 ? maxOutputBytes : ExecRequest.DEFAULT_MAX_OUTPUT_BYTES;

        ProcessBuilder pb = new ProcessBuilder(command);
        if (workingDirectory != null) {
            pb.directory(workingDirectory.toFile());
        }
        if (env != null && !env.isEmpty()) {
            pb.environment().putAll(env);
        }

        long startNanos = System.nanoTime();
        final Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new SandboxException("Failed to start process " + command.get(0) + ": " + e.getMessage(), e);
        }

        Thread stdinThread = startStdinWriter(process.getOutputStream(), stdinBytes);

        StreamSink stdoutSink = keepTail ? new TailStreamSink(effectiveMaxOutput) : new HeadStreamSink(effectiveMaxOutput);
        StreamSink stderrSink = keepTail ? new TailStreamSink(effectiveMaxOutput) : new HeadStreamSink(effectiveMaxOutput);
        AtomicBoolean truncated = new AtomicBoolean(false);

        Thread stdoutThread = HuskyExecutors.startThread(
                () -> drainStream(process.getInputStream(), stdoutSink, truncated, onOutputLine));
        Thread stderrThread = HuskyExecutors.startThread(
                () -> drainStream(process.getErrorStream(), stderrSink, truncated, onOutputLine));

        AtomicBoolean abortedBySignal = new AtomicBoolean(false);
        AutoCloseable abortRegistration = effectiveSignal.onAbort(() -> {
            abortedBySignal.set(true);
            killProcessTree(process);
        });

        boolean timedOut = false;
        int exitCode = -1;
        try {
            boolean finished = process.waitFor(effectiveTimeout.toNanos(), TimeUnit.NANOSECONDS);
            if (!finished) {
                timedOut = true;
                killProcessTree(process);
                process.waitFor(STREAM_JOIN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } else {
                exitCode = process.exitValue();
            }
        } catch (InterruptedException e) {
            killProcessTree(process);
            Thread.currentThread().interrupt();
            if (abortedBySignal.get() || effectiveSignal.isAborted()) {
                throw new AbortSignal.AbortedException(effectiveSignal.reason() != null ? effectiveSignal.reason() : "Aborted");
            }
            throw new AbortSignal.AbortedException("Command execution interrupted");
        } finally {
            closeQuietly(abortRegistration);
        }

        if (abortedBySignal.get() || effectiveSignal.isAborted()) {
            joinQuietly(stdinThread);
            joinQuietly(stdoutThread);
            joinQuietly(stderrThread);
            throw new AbortSignal.AbortedException(effectiveSignal.reason() != null ? effectiveSignal.reason() : "Aborted");
        }

        joinQuietly(stdinThread);
        joinQuietly(stdoutThread);
        joinQuietly(stderrThread);

        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        return new RawResult(
                exitCode,
                stdoutSink.toByteArray(),
                stderrSink.toByteArray(),
                durationMs,
                timedOut,
                truncated.get()
        );
    }

    private static Thread startStdinWriter(OutputStream stdin, byte[] stdinBytes) {
        if (stdinBytes == null || stdinBytes.length == 0) {
            try {
                stdin.close();
            } catch (IOException ignored) {
                // Best-effort close.
            }
            return null;
        }
        return HuskyExecutors.startThread(() -> {
            try (OutputStream out = stdin) {
                out.write(stdinBytes);
                out.flush();
            } catch (IOException ignored) {
                // Child may exit early without reading all of stdin.
            }
        });
    }

    private static void drainStream(
            InputStream stream,
            StreamSink sink,
            AtomicBoolean truncated,
            Consumer<String> onOutputLine
    ) {
        byte[] buffer = new byte[4096];
        BoundedLineBuffer lineBuf = onOutputLine != null ? new BoundedLineBuffer(onOutputLine) : null;
        try (InputStream in = stream) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (sink.write(buffer, 0, read)) {
                    truncated.set(true);
                }
                if (lineBuf != null) {
                    lineBuf.accept(buffer, 0, read);
                }
            }
            if (lineBuf != null) {
                lineBuf.flush();
            }
        } catch (IOException ignored) {
            // Stream closed on process termination.
        }
    }

    private interface StreamSink {
        boolean write(byte[] src, int off, int len);

        byte[] toByteArray();
    }

    private static final class HeadStreamSink implements StreamSink {
        private final int maxBytes;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        HeadStreamSink(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public boolean write(byte[] src, int off, int len) {
            int remaining = maxBytes - out.size();
            if (remaining > 0) {
                int toWrite = Math.min(len, remaining);
                out.write(src, off, toWrite);
                return len > remaining;
            }
            return len > 0;
        }

        @Override
        public byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    /**
     * Bounded circular tail byte buffer preserving the LAST {@code maxBytes} bytes
     * while stripping any leading UTF-8 continuation bytes at the truncated cut seam.
     */
    private static final class TailStreamSink implements StreamSink {
        private final int maxBytes;
        private byte[] ring;
        private int writePos = 0;
        private int count = 0;
        private long totalBytes = 0;

        TailStreamSink(int maxBytes) {
            this.maxBytes = maxBytes;
            this.ring = new byte[Math.min(maxBytes, 4096)];
        }

        @Override
        public boolean write(byte[] src, int off, int len) {
            if (len <= 0) {
                return false;
            }
            totalBytes += len;
            if (len >= maxBytes) {
                if (ring.length < maxBytes) {
                    ring = new byte[maxBytes];
                }
                System.arraycopy(src, off + (len - maxBytes), ring, 0, maxBytes);
                writePos = 0;
                count = maxBytes;
                return totalBytes > maxBytes;
            }
            if (count + len > ring.length && ring.length < maxBytes) {
                int newCap = Math.min(maxBytes, Math.max(ring.length * 2, count + len));
                byte[] grown = new byte[newCap];
                System.arraycopy(ring, 0, grown, 0, count);
                ring = grown;
                writePos = count;
            }
            int remaining = ring.length - writePos;
            if (len <= remaining) {
                System.arraycopy(src, off, ring, writePos, len);
                writePos = (writePos + len) % ring.length;
            } else {
                System.arraycopy(src, off, ring, writePos, remaining);
                int second = len - remaining;
                System.arraycopy(src, off + remaining, ring, 0, second);
                writePos = second % ring.length;
            }
            count = Math.min(ring.length, count + len);
            return totalBytes > maxBytes;
        }

        @Override
        public byte[] toByteArray() {
            if (count == 0) {
                return new byte[0];
            }
            byte[] out = new byte[count];
            int start = (writePos - count + ring.length) % ring.length;
            int first = Math.min(count, ring.length - start);
            System.arraycopy(ring, start, out, 0, first);
            if (first < count) {
                System.arraycopy(ring, 0, out, first, count - first);
            }
            if (totalBytes > maxBytes) {
                int utf8Start = 0;
                while (utf8Start < out.length && (out[utf8Start] & 0xC0) == 0x80) {
                    utf8Start++;
                }
                if (utf8Start > 0) {
                    byte[] trimmed = new byte[out.length - utf8Start];
                    System.arraycopy(out, utf8Start, trimmed, 0, trimmed.length);
                    return trimmed;
                }
            }
            return out;
        }
    }

    /**
     * Bounded UTF-8-safe line buffer for streaming {@code onOutputLine} callbacks.
     * Caps per-line memory at {@code maxLineBytes}, emits a truncated prefix once per oversized line,
     * and drains remaining bytes in O(1) memory until the next newline.
     */
    static final class BoundedLineBuffer {
        private final int maxLineBytes;
        private final Consumer<String> onOutputLine;
        private byte[] buf;
        private int len = 0;
        private boolean pendingCarriageReturn = false;
        private boolean discardingLine = false;

        BoundedLineBuffer(Consumer<String> onOutputLine) {
            this(MAX_OUTPUT_LINE_BYTES, onOutputLine);
        }

        BoundedLineBuffer(int maxLineBytes, Consumer<String> onOutputLine) {
            if (maxLineBytes <= 0) {
                throw new IllegalArgumentException("maxLineBytes must be > 0");
            }
            this.maxLineBytes = maxLineBytes;
            this.onOutputLine = Objects.requireNonNull(onOutputLine, "onOutputLine");
            this.buf = new byte[Math.min(maxLineBytes, 256)];
        }

        int capacity() {
            return buf.length;
        }

        void accept(byte[] chunk, int offset, int length) {
            int end = offset + length;
            int pos = offset;
            while (pos < end) {
                if (discardingLine) {
                    while (pos < end && chunk[pos] != '\n') {
                        pos++;
                    }
                    if (pos < end) {
                        discardingLine = false;
                        pos++;
                    }
                    continue;
                }
                if (pendingCarriageReturn) {
                    pendingCarriageReturn = false;
                    if (chunk[pos] == '\n') {
                        emitNormalLine();
                        pos++;
                        continue;
                    }
                    emitTruncatedLine();
                    discardingLine = true;
                    continue;
                }

                int nl = pos;
                while (nl < end && chunk[nl] != '\n') {
                    nl++;
                }
                int segLen = nl - pos;
                boolean foundNewline = nl < end;
                int remaining = maxLineBytes - len;

                if (segLen <= remaining) {
                    if (segLen > 0) {
                        ensureCapacity(len + segLen);
                        System.arraycopy(chunk, pos, buf, len, segLen);
                        len += segLen;
                    }
                    if (foundNewline) {
                        emitNormalLine();
                        pos = nl + 1;
                    } else {
                        pos = end;
                    }
                } else {
                    if (remaining > 0) {
                        ensureCapacity(maxLineBytes);
                        System.arraycopy(chunk, pos, buf, len, remaining);
                        len = maxLineBytes;
                        pos += remaining;
                    }
                    if (pos < end && chunk[pos] == '\r') {
                        pendingCarriageReturn = true;
                        pos++;
                        continue;
                    }
                    emitTruncatedLine();
                    discardingLine = true;
                }
            }
        }

        void flush() {
            if (!discardingLine && (len > 0 || pendingCarriageReturn)) {
                pendingCarriageReturn = false;
                emitNormalLine();
            }
        }

        private void ensureCapacity(int needed) {
            if (needed <= buf.length) {
                return;
            }
            int newCap = Math.min(maxLineBytes, Math.max(needed, buf.length * 2));
            buf = Arrays.copyOf(buf, newCap);
        }

        private void emitNormalLine() {
            int effectiveLen = (len > 0 && buf[len - 1] == '\r') ? len - 1 : len;
            String line = new String(buf, 0, effectiveLen, StandardCharsets.UTF_8);
            len = 0;
            deliver(line);
        }

        private void emitTruncatedLine() {
            int safeLen = utf8SafePrefixLength(buf, len);
            String line = new String(buf, 0, safeLen, StandardCharsets.UTF_8) + LINE_TRUNCATED_SUFFIX;
            len = 0;
            deliver(line);
        }

        private void deliver(String line) {
            try {
                onOutputLine.accept(line);
            } catch (Exception ignored) {
                // Callback exceptions must not break stream draining.
            }
        }

        static int utf8SafePrefixLength(byte[] bytes, int length) {
            if (length <= 0) {
                return 0;
            }
            int last = bytes[length - 1] & 0xFF;
            if ((last & 0x80) == 0) {
                return length;
            }
            int i = length - 1;
            int contBytes = 0;
            while (i > 0 && (bytes[i] & 0xC0) == 0x80 && contBytes < 3) {
                i--;
                contBytes++;
            }
            int lead = bytes[i] & 0xFF;
            int expectedLen;
            if ((lead & 0xE0) == 0xC0) {
                expectedLen = 2;
            } else if ((lead & 0xF0) == 0xE0) {
                expectedLen = 3;
            } else if ((lead & 0xF8) == 0xF0) {
                expectedLen = 4;
            } else {
                return length;
            }
            int available = length - i;
            return available < expectedLen ? i : length;
        }
    }

    private static void killProcessTree(Process process) {
        try {
            process.descendants().forEach(handle -> {
                try {
                    handle.destroyForcibly();
                } catch (Exception ignored) {
                    // Best-effort descendant cleanup.
                }
            });
        } catch (Exception ignored) {
            // Best-effort descendant enumeration.
        }
        try {
            process.destroyForcibly();
        } catch (Exception ignored) {
            // Best-effort root process kill.
        }
    }

    private static void joinQuietly(Thread thread) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(STREAM_JOIN_TIMEOUT.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Best-effort listener detachment.
        }
    }
}
