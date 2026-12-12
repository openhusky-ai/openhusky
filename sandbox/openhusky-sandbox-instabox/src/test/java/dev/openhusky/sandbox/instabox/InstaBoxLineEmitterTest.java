package dev.openhusky.sandbox.instabox;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java offline unit tests for R09 bounded UTF-8-safe {@link InstaBoxOutputBuffers.LineEmitter}.
 */
class InstaBoxLineEmitterTest {

    @Test
    void giantSingleLineWithoutNewlineEmitsOnceAndCapsBufferCapacity() {
        int cap = 64;
        List<String> lines = new ArrayList<>();
        InstaBoxOutputBuffers.LineEmitter emitter = new InstaBoxOutputBuffers.LineEmitter(cap, lines::add);

        String chunk = "B".repeat(1024);
        for (int i = 0; i < 100; i++) {
            emitter.accept(chunk);
            assertTrue(emitter.capacity() <= cap, "LineEmitter capacity must stay <= cap: " + emitter.capacity());
        }
        emitter.flush();

        assertEquals(1, lines.size(), "Oversized single line must be emitted exactly once");
        assertEquals("B".repeat(cap) + "... [truncated]", lines.get(0));
    }

    @Test
    void multiByteUtf8AcrossByteBoundaryNeverProducesReplacementChar() {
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
                InstaBoxOutputBuffers.LineEmitter emitter = new InstaBoxOutputBuffers.LineEmitter(cap, lines::add);
                emitter.accept(sample);
                emitter.accept("\nok\r\n");
                emitter.flush();

                assertEquals(2, lines.size(), "Expected truncated line + subsequent short line for cap=" + cap + ", sample=" + sample);
                String first = lines.get(0);
                assertTrue(first.endsWith("... [truncated]"), "Expected truncation suffix: " + first);
                assertFalse(first.contains("\uFFFD"), "Must never emit U+FFFD replacement char: " + first);
                String prefix = first.substring(0, first.length() - "... [truncated]".length());
                assertTrue(sample.startsWith(prefix), "Prefix '" + prefix + "' must be exact prefix of '" + sample + "'");
                assertTrue(prefix.getBytes(StandardCharsets.UTF_8).length <= cap);
                assertEquals("ok", lines.get(1));
                assertTrue(emitter.capacity() <= cap);
            }
        }
    }

    @Test
    void exactCapLineSubsequentShortLineAndTailBufferTruncationMarkerWorkTogether() {
        int cap = 16;
        List<String> lines = new ArrayList<>();
        InstaBoxOutputBuffers.LineEmitter emitter = new InstaBoxOutputBuffers.LineEmitter(cap, lines::add);
        InstaBoxOutputBuffers.BoundedTailBuffer tail = new InstaBoxOutputBuffers.BoundedTailBuffer(32);

        String part1 = "0123456789abcdef\n";
        String part2 = "0123456789abcdef" + "Z".repeat(200) + "\n";
        String part3 = "short-ok\r\n";

        for (String chunk : List.of(part1, part2, part3)) {
            tail.append(chunk);
            emitter.accept(chunk);
        }
        emitter.flush();

        assertEquals(List.of(
                "0123456789abcdef",
                "0123456789abcdef... [truncated]",
                "short-ok"
        ), lines);
        assertTrue(emitter.capacity() <= cap);
        assertTrue(tail.truncated(), "BoundedTailBuffer must preserve truncation marker");
        assertTrue(tail.toUtf8String().endsWith("short-ok\r\n"));
    }
}
