package io.github.huskyruntime.ai.transport;

import io.github.huskyruntime.ai.provider.AbortSignal;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SseReaderTest {

    @Test
    void handlesCrlfSplitAcrossChunksMultilineDataCommentsAndTrailingFlush() throws Exception {
        String payload = ""
                + ": keep-alive comment\r\n"
                + "event: message_start\r"
                + "data: line1\r\n"
                + "data: line2\n\n"
                + "data: こんにちは世界"; // multi-byte UTF-8 without trailing blank line!

        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        SseReader decoder = new SseReader();
        List<SseReader.SseEvent> events = new ArrayList<>();

        // Feed 1 byte at a time to stress-test split CRLF and split multi-byte UTF-8 sequences!
        for (int i = 0; i < bytes.length; i++) {
            decoder.push(bytes, i, 1, events::add);
        }
        decoder.end(events::add);

        assertEquals(2, events.size());
        assertEquals("message_start", events.get(0).event());
        assertEquals("line1\nline2", events.get(0).data());
        assertNull(events.get(1).event());
        assertEquals("こんにちは世界", events.get(1).data());

        // Also verify InputStream static helper
        List<SseReader.SseEvent> streamEvents = new ArrayList<>();
        SseReader.read(new ByteArrayInputStream(bytes), AbortSignal.none(), streamEvents::add);
        assertEquals(events, streamEvents);
    }
}
