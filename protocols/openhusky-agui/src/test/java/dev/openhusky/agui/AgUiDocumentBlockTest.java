package dev.openhusky.agui;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgUiDocumentBlockTest {

    @Test
    void runInputParsesDocumentBinaryAndPreservesImageBinaryBackwardCompatibility() {
        List<Map<String, Object>> parts = List.of(
                Map.of("type", "text", "text", "Analyze"),
                Map.of("type", "binary", "mimeType", "application/pdf", "filename", "a.pdf", "data", "JVBERi0="),
                Map.of("type", "document", "mimeType", "text/plain", "name", "b.txt", "url", "https://example.com/b.txt"),
                Map.of("type", "input_file", "file_id", "file_123", "filename", "c.pdf"),
                Map.of("type", "binary", "mimeType", "image/png", "data", "AQID"),
                Map.of("type", "binary", "data", "BAUG")
        );
        AgUiRunInput input = new AgUiRunInput(
                "t1", "r1",
                Map.of(),
                List.of(new AgUiRunInput.InputMessage("m1", "user", parts)),
                List.of(), List.of(), Map.of());

        Message.UserMessage um = input.extractLatestUserMessage().orElseThrow();
        assertEquals(6, um.content().size());
        assertInstanceOf(ContentBlock.TextBlock.class, um.content().get(0));

        ContentBlock.DocumentBlock d1 = assertInstanceOf(ContentBlock.DocumentBlock.class, um.content().get(1));
        assertEquals("application/pdf", d1.mediaType());
        assertEquals("a.pdf", d1.filename());
        assertEquals("JVBERi0=", d1.base64Data());

        ContentBlock.DocumentBlock d2 = assertInstanceOf(ContentBlock.DocumentBlock.class, um.content().get(2));
        assertEquals("https://example.com/b.txt", d2.url());
        assertEquals("b.txt", d2.filename());

        ContentBlock.DocumentBlock d3 = assertInstanceOf(ContentBlock.DocumentBlock.class, um.content().get(3));
        assertEquals("file_123", d3.fileId());
        assertEquals("c.pdf", d3.filename());

        // Backward compat: binary with image/* or omitted mimeType still maps to ImageBlock
        assertInstanceOf(ContentBlock.ImageBlock.class, um.content().get(4));
        assertInstanceOf(ContentBlock.ImageBlock.class, um.content().get(5));
    }

    @Test
    void sessionProjectorProjectsDocumentBlockAsBinaryPart() {
        Message.UserMessage um = new Message.UserMessage(List.of(
                new ContentBlock.TextBlock("See PDF"),
                ContentBlock.DocumentBlock.fromUrl("application/pdf", "report.pdf", "https://example.com/report.pdf")
        ), Map.of());
        List<SessionEntry> branch = List.of(
                new SessionEntry.MessageEntry("e1", null, Instant.now(), um));

        List<Map<String, Object>> projected = AgUiSessionProjector.toMessages(branch);
        assertEquals(1, projected.size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) projected.get(0).get("content");
        assertEquals(2, content.size());
        assertEquals("binary", content.get(1).get("type"));
        assertEquals("application/pdf", content.get(1).get("mimeType"));
        assertEquals("report.pdf", content.get(1).get("filename"));
        assertEquals("https://example.com/report.pdf", content.get(1).get("url"));
    }
}
