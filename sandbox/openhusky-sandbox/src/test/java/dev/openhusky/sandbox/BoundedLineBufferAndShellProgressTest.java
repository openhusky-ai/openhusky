package dev.openhusky.sandbox;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java offline unit tests for R09: {@link ProcessRunner.BoundedLineBuffer} memory cap,
 * UTF-8-safe truncation, O(1) discard until newline, and {@link SandboxShellRunner} progress gating.
 */
class BoundedLineBufferAndShellProgressTest {

    @Test
    void giantSingleLineWithoutNewlineEmitsOnceAndCapsBufferCapacity() {
        int cap = 64;
        List<String> lines = new ArrayList<>();
        ProcessRunner.BoundedLineBuffer buf = new ProcessRunner.BoundedLineBuffer(cap, lines::add);

        byte[] chunk = new byte[1024];
        Arrays.fill(chunk, (byte) 'A');
        for (int i = 0; i < 128; i++) {
            buf.accept(chunk, 0, chunk.length);
            assertTrue(buf.capacity() <= cap, "Buffer capacity must never exceed cap: " + buf.capacity());
        }
        buf.flush();

        assertEquals(1, lines.size(), "Oversized single line must be emitted exactly once");
        assertEquals("A".repeat(cap) + "... [truncated]", lines.get(0));
    }

    @Test
    void multiByteUtf8AcrossByteBoundaryNeverProducesReplacementChar() {
        // Test 4-byte emoji (😀 = F0 9F 98 80), 3-byte CJK (中 = E4 B8 AD), and 2-byte Latin (é = C3 A9)
        // at every byte split offset across the cap.
        String[] samples = {
                "a😀trailing",
                "ab😀trailing",
                "abc😀trailing",
                "abcd😀trailing",
                "a中trailing",
                "ab中trailing",
                "abc中trailing",
                "aétrailing",
                "abétrailing",
                "😀😀😀😀trailing"
        };
        for (int cap = 2; cap <= 8; cap++) {
            for (String sample : samples) {
                List<String> lines = new ArrayList<>();
                ProcessRunner.BoundedLineBuffer buf = new ProcessRunner.BoundedLineBuffer(cap, lines::add);
                byte[] bytes = (sample + "\nok\r\n").getBytes(StandardCharsets.UTF_8);
                // Feed byte-by-byte to stress chunk boundaries as well.
                for (int i = 0; i < bytes.length; i++) {
                    buf.accept(bytes, i, 1);
                }
                buf.flush();

                assertEquals(2, lines.size(), "Expected truncated line + subsequent short line for cap=" + cap + ", sample=" + sample);
                String first = lines.get(0);
                assertTrue(first.endsWith("... [truncated]"), "Expected truncation suffix: " + first);
                assertFalse(first.contains("\uFFFD"), "Must never emit U+FFFD replacement char: " + first);
                String prefix = first.substring(0, first.length() - "... [truncated]".length());
                assertTrue(sample.startsWith(prefix), "Prefix '" + prefix + "' must be exact prefix of '" + sample + "'");
                assertTrue(prefix.getBytes(StandardCharsets.UTF_8).length <= cap);
                assertEquals("ok", lines.get(1));
                assertTrue(buf.capacity() <= cap);
            }
        }
    }

    @Test
    void exactCapLineIsNotTruncatedAndSubsequentShortLineEmitsNormally() {
        int cap = 16;
        List<String> lines = new ArrayList<>();
        ProcessRunner.BoundedLineBuffer buf = new ProcessRunner.BoundedLineBuffer(cap, lines::add);

        String payload = "0123456789abcdef\n"          // exact 16 bytes -> NOT truncated
                + "0123456789abcdefXYZ\n"              // 19 bytes -> truncated once
                + "short-after\r\n"                    // normal short line with CRLF
                + "tail-eof";                          // trailing line without newline
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        buf.accept(bytes, 0, bytes.length);
        buf.flush();

        assertEquals(List.of(
                "0123456789abcdef",
                "0123456789abcdef... [truncated]",
                "short-after",
                "tail-eof"
        ), lines);
        assertTrue(buf.capacity() <= cap);
    }

    @Test
    void processRunnerCapsGiantSingleLineAndPreservesOutputTruncationMarker() {
        String javaBin = Path.of(
                System.getProperty("java.home"),
                "bin",
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java"
        ).toString();
        String classpath = System.getProperty("java.class.path");

        List<String> emittedLines = new CopyOnWriteArrayList<>();
        ExecResult result = ProcessRunner.run(
                List.of(javaBin, "-cp", classpath, GiantLineChild.class.getName()),
                null,
                Map.of(),
                Duration.ofSeconds(10),
                AbortSignal.none(),
                4096,
                emittedLines::add,
                null
        );

        assertEquals(0, result.exitCode());
        assertFalse(result.timedOut());
        assertTrue(result.truncated(), "Final ExecResult.truncated() must remain true on giant output");
        assertTrue(result.stdout().endsWith("after-giant\n"),
                "Tail retention must preserve trailing short line, got tail: " + result.stdout());

        assertEquals(2, emittedLines.size(), "Expected 1 truncated giant line + 1 short line");
        assertTrue(emittedLines.get(0).endsWith("... [truncated]"));
        assertFalse(emittedLines.get(0).contains("\uFFFD"));
        assertTrue(emittedLines.get(0).length() <= ProcessRunner.MAX_OUTPUT_LINE_BYTES + "... [truncated]".length());
        assertEquals("after-giant", emittedLines.get(1));
    }

    @Test
    void sandboxShellRunnerPassesNullOnOutputLineWithoutProgressEmitterAndPreservesTruncationMarker() {
        AtomicReference<ExecRequest> capturedReq = new AtomicReference<>();
        AgentSandbox stubSandbox = new CapturingStubSandbox(capturedReq);
        SandboxShellRunner runner = new SandboxShellRunner(
                stubSandbox,
                1024,
                Duration.ofSeconds(10),
                Duration.ofSeconds(30)
        );

        // 1. Context without progress emitter -> hasProgressEmitter() == false -> onOutputLine MUST be null
        ToolContext noProgressCtx = new ToolContext(
                "s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());
        assertFalse(noProgressCtx.hasProgressEmitter());
        ToolResult res1 = runner.execute(noProgressCtx, Map.of("command", "echo big"));
        assertFalse(res1.isError());
        assertNotNull(capturedReq.get());
        assertNull(capturedReq.get().onOutputLine(),
                "SandboxShellRunner must pass null onOutputLine when ToolContext has no progress emitter");
        assertTrue(res1.plainText().contains("[OUTPUT TRUNCATED]"),
                "Final output truncation marker must remain intact");

        // 2. Context with progress emitter -> onOutputLine MUST be non-null and emit progress
        List<String> progress = new ArrayList<>();
        ToolContext withProgressCtx = new ToolContext(
                "s1", "r1", "tc2", Principal.anonymous(), AbortSignal.none(), progress::add, Map.of());
        assertTrue(withProgressCtx.hasProgressEmitter());
        ToolResult res2 = runner.execute(withProgressCtx, Map.of("command", "echo progress"));
        assertFalse(res2.isError());
        assertNotNull(capturedReq.get().onOutputLine(),
                "SandboxShellRunner must pass non-null onOutputLine when ToolContext has a progress emitter");
        assertEquals(List.of("line-from-stub"), progress);
    }

    public static final class GiantLineChild {
        public static void main(String[] args) {
            // Emit > 40 KiB on a single line with multi-byte UTF-8 right around the 16 KiB boundary, then a short line.
            StringBuilder sb = new StringBuilder(42 * 1024);
            sb.append("x".repeat(ProcessRunner.MAX_OUTPUT_LINE_BYTES - 2));
            sb.append("\uD83D\uDE00"); // 4-byte emoji split across 16 KiB boundary
            sb.append("y".repeat(24 * 1024));
            sb.append('\n');
            sb.append("after-giant\n");
            System.out.print(sb);
            System.out.flush();
        }
    }

    private static final class CapturingStubSandbox implements AgentSandbox {
        private final AtomicReference<ExecRequest> capturedReq;

        CapturingStubSandbox(AtomicReference<ExecRequest> capturedReq) {
            this.capturedReq = capturedReq;
        }

        @Override
        public String id() {
            return "stub";
        }

        @Override
        public String backendType() {
            return "stub";
        }

        @Override
        public String workspaceRoot() {
            return ".";
        }

        @Override
        public boolean supportsExec() {
            return true;
        }

        @Override
        public byte[] readBytes(String relativePath, int maxBytes) {
            return new byte[0];
        }

        @Override
        public void writeBytes(String relativePath, byte[] content) {}

        @Override
        public boolean exists(String relativePath) {
            return false;
        }

        @Override
        public boolean delete(String relativePath) {
            return false;
        }

        @Override
        public List<FileEntry> list(String relativeDir, boolean recursive, int maxEntries) {
            return List.of();
        }

        @Override
        public ExecResult exec(ExecRequest request) {
            capturedReq.set(request);
            if (request.onOutputLine() != null) {
                request.onOutputLine().accept("line-from-stub");
            }
            return new ExecResult(0, "tail-output", "", 5L, false, true);
        }

        @Override
        public void close() {}
    }
}
