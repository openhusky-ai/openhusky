package dev.openhusky.harness;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HarnessDocumentBlockTest {

    @Test
    void viewMapperEncodesDocumentBlockWithoutInlineBase64AndRecorderDerivesAutoTitle() {
        ContentBlock.DocumentBlock inlineDoc = ContentBlock.DocumentBlock.fromBase64(
                "application/pdf", "architecture-spec.pdf", "HUGE_BASE64_SHOULD_NOT_APPEAR");
        Map<String, Object> encodedInline = HarnessSessionViewMapper.encodeContentBlock(inlineDoc);
        assertEquals("document", encodedInline.get("type"));
        assertEquals("application/pdf", encodedInline.get("mediaType"));
        assertEquals("architecture-spec.pdf", encodedInline.get("filename"));
        assertEquals(Boolean.TRUE, encodedInline.get("hasInlineData"));
        assertFalse(encodedInline.containsKey("base64Data"));

        ContentBlock.DocumentBlock urlDoc = ContentBlock.DocumentBlock.fromUrl(
                "text/markdown", "README.md", "https://example.com/README.md");
        Map<String, Object> encodedUrl = HarnessSessionViewMapper.encodeContentBlock(urlDoc);
        assertEquals("https://example.com/README.md", encodedUrl.get("url"));
        assertEquals(Boolean.FALSE, encodedUrl.get("hasInlineData"));

        // HarnessSessionEventRecorder derives "[Document: <filename>]" auto-title when user sends only a DocumentBlock
        List<SessionEntry> branchWithNamedDoc = List.of(new SessionEntry.MessageEntry(
                "e1", null, Instant.now(), new Message.UserMessage(List.of(inlineDoc), Map.of())));
        assertEquals("[Document: architecture-spec.pdf]",
                HarnessSessionEventRecorder.deriveAutoTitle("", branchWithNamedDoc));

        ContentBlock.DocumentBlock unnamedDoc = ContentBlock.DocumentBlock.fromUrl("https://example.com/file");
        List<SessionEntry> branchWithUnnamedDoc = List.of(new SessionEntry.MessageEntry(
                "e2", null, Instant.now(), new Message.UserMessage(List.of(unnamedDoc), Map.of())));
        assertEquals("[Document]", HarnessSessionEventRecorder.deriveAutoTitle("", branchWithUnnamedDoc));
    }
}
