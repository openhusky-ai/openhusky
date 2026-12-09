package dev.openhusky.session;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DocumentBlockSessionTest {

    @Test
    void sessionJsonCodecRoundTripsAllDocumentBlockSources() {
        Message.UserMessage user = new Message.UserMessage(List.of(
                new ContentBlock.TextBlock("Review attachments"),
                ContentBlock.DocumentBlock.fromBase64("application/pdf", "invoice-2026.pdf", "JVBERi0="),
                ContentBlock.DocumentBlock.fromUrl("text/markdown", "readme.md", "https://example.com/readme.md"),
                ContentBlock.DocumentBlock.fromFileId("application/pdf", "uploaded.pdf", "file_01XYZ")
        ), Map.of());
        SessionEntry.MessageEntry entry = new SessionEntry.MessageEntry(
                "e1", null, Instant.parse("2026-06-01T00:00:00Z"), user);

        String json = SessionJsonCodec.encodeEntry(entry);
        assertTrue(json.contains("\"type\":\"document\""));

        SessionEntry decoded = SessionJsonCodec.decodeEntry(json);
        assertInstanceOf(SessionEntry.MessageEntry.class, decoded);
        Message.UserMessage decodedUser = (Message.UserMessage) ((SessionEntry.MessageEntry) decoded).message();
        assertEquals(user.content(), decodedUser.content());
    }

    @Test
    void sessionProjectorIndexesDocumentFilenameForSearchWithoutScanningBase64() {
        InMemorySessionStore store = new InMemorySessionStore();
        Message.UserMessage user = new Message.UserMessage(List.of(
                ContentBlock.DocumentBlock.fromBase64("application/pdf", "quarterly-earnings-report.pdf", "SECRETBASE64TOKEN")
        ), Map.of());
        store.appendToLeaf("s-doc", parent -> new SessionEntry.MessageEntry(
                "e1", parent, Instant.now(), user));

        List<SessionSummary> byFilename = store.list(
                SessionQuery.builder().textQuery("quarterly-earnings-report").build());
        assertEquals(1, byFilename.size());
        assertEquals("s-doc", byFilename.get(0).id());

        List<SessionSummary> byBase64 = store.list(
                SessionQuery.builder().textQuery("SECRETBASE64TOKEN").build());
        assertTrue(byBase64.isEmpty());
    }
}
