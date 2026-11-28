package io.github.huskyruntime.sandbox;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class OutputTruncatorTest {

    @Test
    void formatSizeMatchesPiConventions() {
        assertEquals("0B", OutputTruncator.formatSize(0));
        assertEquals("512B", OutputTruncator.formatSize(512));
        assertEquals("1023B", OutputTruncator.formatSize(1023));
        assertEquals("1.0KB", OutputTruncator.formatSize(1024));
        assertEquals("50.0KB", OutputTruncator.formatSize(50 * 1024L));
        assertEquals("1.0MB", OutputTruncator.formatSize(1024 * 1024L));
        assertEquals("2.5MB", OutputTruncator.formatSize((long) (2.5 * 1024 * 1024)));
    }

    @Test
    void truncateHeadHandlesNoOpLineLimitByteLimitAndFirstLineExceedsLimit() {
        OutputTruncator.TruncationResult ok = OutputTruncator.truncateHead("a\nb\n", 10, 100);
        assertFalse(ok.truncated());
        assertNull(ok.truncatedBy());
        assertEquals(2, ok.totalLines());
        assertEquals(2, ok.outputLines());
        assertFalse(ok.firstLineExceedsLimit());

        OutputTruncator.TruncationResult firstTooBig = OutputTruncator.truncateHead("0123456789abcdef\nsecond\n", 10, 8);
        assertTrue(firstTooBig.truncated());
        assertEquals("bytes", firstTooBig.truncatedBy());
        assertEquals("", firstTooBig.content());
        assertEquals(0, firstTooBig.outputLines());
        assertEquals(0, firstTooBig.outputBytes());
        assertTrue(firstTooBig.firstLineExceedsLimit());

        OutputTruncator.TruncationResult byLines = OutputTruncator.truncateHead("l1\nl2\nl3\nl4\n", 2, 1024);
        assertTrue(byLines.truncated());
        assertEquals("lines", byLines.truncatedBy());
        assertEquals(4, byLines.totalLines());
        assertEquals(2, byLines.outputLines());
        assertEquals("l1\nl2", byLines.content());

        OutputTruncator.TruncationResult byBytes = OutputTruncator.truncateHead("1234\n5678\n9012\n", 10, 9);
        assertTrue(byBytes.truncated());
        assertEquals("bytes", byBytes.truncatedBy());
        assertEquals("1234\n5678", byBytes.content());
        assertEquals(2, byBytes.outputLines());
    }

    @Test
    void truncateTailPreservesEndHandlesUtf8BoundaryAndTrailingBlankLines() {
        OutputTruncator.TruncationResult byLines = OutputTruncator.truncateTail("l1\nl2\nl3\nl4\n", 2, 1024);
        assertTrue(byLines.truncated());
        assertEquals("lines", byLines.truncatedBy());
        assertEquals("l3\nl4", byLines.content());
        assertFalse(byLines.lastLinePartial());

        // Multibyte UTF-8 (Chinese characters = 3 bytes each): "甲乙丙丁戊" = 15 bytes
        // Requesting maxBytes=10 from end cannot split a 3-byte char; must yield valid UTF-8 suffix ("丙丁戊" = 9 bytes)
        String chinese = "甲乙丙丁戊";
        OutputTruncator.TruncationResult partialUtf8 = OutputTruncator.truncateTail(chinese, 10, 10);
        assertTrue(partialUtf8.truncated());
        assertEquals("bytes", partialUtf8.truncatedBy());
        assertTrue(partialUtf8.lastLinePartial());
        assertEquals("丙丁戊", partialUtf8.content());
        assertTrue(partialUtf8.outputBytes() <= 10);
        assertFalse(partialUtf8.content().contains("\uFFFD"));

        // Over-long non-blank line followed only by blank lines keeps partial tail of the non-blank line
        String withTrailingBlanks = "header\n" + "x".repeat(40) + "\n\n";
        OutputTruncator.TruncationResult partialWithBlanks = OutputTruncator.truncateTail(withTrailingBlanks, 10, 12);
        assertTrue(partialWithBlanks.truncated());
        assertTrue(partialWithBlanks.lastLinePartial());
        assertTrue(partialWithBlanks.content().contains("xxxxxxxxxx"));
        assertTrue(partialWithBlanks.content().getBytes(StandardCharsets.UTF_8).length <= 12);
    }

    @Test
    void truncateLineIsSurrogatePairSafe() {
        String shortLine = "hello";
        OutputTruncator.LineTruncation unchanged = OutputTruncator.truncateLine(shortLine, 10);
        assertFalse(unchanged.wasTruncated());
        assertEquals("hello", unchanged.text());

        // Emoji 😀 is 2 UTF-16 code units (\uD83D\uDE00). Cutting at index 4 must not leave lone high surrogate.
        String withEmoji = "abc\uD83D\uDE00xyz";
        OutputTruncator.LineTruncation cutAtSurrogate = OutputTruncator.truncateLine(withEmoji, 4);
        assertTrue(cutAtSurrogate.wasTruncated());
        assertEquals("abc... [truncated]", cutAtSurrogate.text());
        assertFalse(Character.isHighSurrogate(cutAtSurrogate.text().charAt(2)));
    }
}
