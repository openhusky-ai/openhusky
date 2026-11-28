package io.github.huskyruntime.sandbox;

import io.github.huskyruntime.ai.provider.AbortSignal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Pure JDK 21 subprocess execution engine shared by {@link LocalHostSandbox},
 * {@link LocalOsSandbox}, and {@link DockerSandbox}.
 */
final class ProcessRunner {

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
        RawResult raw = runRaw(command, workingDirectory, env, timeout, abortSignal, maxOutputBytes, onOutputLine, stdinBytes);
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
            throw new SandboxException("Failed to start process " + command.getFirst() + ": " + e.getMessage(), e);
        }

        Thread stdinThread = startStdinWriter(process.getOutputStream(), stdinBytes);

        ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
        AtomicBoolean truncated = new AtomicBoolean(false);

        Thread stdoutThread = Thread.startVirtualThread(
                () -> drainStream(process.getInputStream(), stdoutBuf, effectiveMaxOutput, truncated, onOutputLine));
        Thread stderrThread = Thread.startVirtualThread(
                () -> drainStream(process.getErrorStream(), stderrBuf, effectiveMaxOutput, truncated, onOutputLine));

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
                stdoutBuf.toByteArray(),
                stderrBuf.toByteArray(),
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
        return Thread.startVirtualThread(() -> {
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
            ByteArrayOutputStream sink,
            int maxBytes,
            AtomicBoolean truncated,
            Consumer<String> onOutputLine
    ) {
        byte[] buffer = new byte[4096];
        ByteArrayOutputStream lineBuf = onOutputLine != null ? new ByteArrayOutputStream() : null;
        try (InputStream in = stream) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                int remaining = maxBytes - sink.size();
                if (remaining > 0) {
                    int toWrite = Math.min(read, remaining);
                    sink.write(buffer, 0, toWrite);
                    if (read > remaining) {
                        truncated.set(true);
                    }
                } else {
                    truncated.set(true);
                }

                if (lineBuf != null) {
                    emitLines(buffer, read, lineBuf, onOutputLine);
                }
            }
            if (lineBuf != null && lineBuf.size() > 0) {
                emitLineBuffer(lineBuf, onOutputLine);
            }
        } catch (IOException ignored) {
            // Stream closed on process termination.
        }
    }

    private static void emitLines(byte[] chunk, int len, ByteArrayOutputStream lineBuf, Consumer<String> onOutputLine) {
        for (int i = 0; i < len; i++) {
            byte b = chunk[i];
            if (b == '\n') {
                emitLineBuffer(lineBuf, onOutputLine);
            } else {
                lineBuf.write(b);
            }
        }
    }

    private static void emitLineBuffer(ByteArrayOutputStream lineBuf, Consumer<String> onOutputLine) {
        byte[] raw = lineBuf.toByteArray();
        lineBuf.reset();
        int effectiveLen = (raw.length > 0 && raw[raw.length - 1] == '\r') ? raw.length - 1 : raw.length;
        String line = new String(raw, 0, effectiveLen, StandardCharsets.UTF_8);
        try {
            onOutputLine.accept(line);
        } catch (Exception ignored) {
            // Callback exceptions must not break stream draining.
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
            thread.join(STREAM_JOIN_TIMEOUT);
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
