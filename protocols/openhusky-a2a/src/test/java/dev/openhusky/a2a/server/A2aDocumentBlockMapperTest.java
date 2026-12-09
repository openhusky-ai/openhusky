package dev.openhusky.a2a.server;

import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class A2aDocumentBlockMapperTest {

    @Test
    void bidirectionalMappingBetweenA2aFilePartAndDocumentBlock() {
        A2aMessage incoming = A2aMessage.user(List.<A2aPart>of(
                A2aPart.text("Review these files"),
                A2aPart.file(A2aPart.FileContent.fromBytes("img.png", "image/png", "AQID")),
                A2aPart.file(A2aPart.FileContent.fromUri("pic.jpg", "image/jpeg", "https://example.com/pic.jpg")),
                A2aPart.file(A2aPart.FileContent.fromBytes("contract.pdf", "application/pdf", "JVBERi0=")),
                A2aPart.file(A2aPart.FileContent.fromUri("guide.md", "text/markdown", "https://example.com/guide.md"))
        ), "ctx-1", "task-1");

        Message.UserMessage userMsg = A2aMessageMapper.toUserMessage(incoming);
        assertEquals(5, userMsg.content().size());
        assertInstanceOf(ContentBlock.TextBlock.class, userMsg.content().get(0));
        assertInstanceOf(ContentBlock.ImageBlock.class, userMsg.content().get(1));
        assertEquals("https://example.com/pic.jpg", ((ContentBlock.ImageBlock) userMsg.content().get(2)).url());

        ContentBlock.DocumentBlock pdfDoc = assertInstanceOf(ContentBlock.DocumentBlock.class, userMsg.content().get(3));
        assertEquals("application/pdf", pdfDoc.mediaType());
        assertEquals("contract.pdf", pdfDoc.filename());
        assertEquals("JVBERi0=", pdfDoc.base64Data());

        ContentBlock.DocumentBlock mdDoc = assertInstanceOf(ContentBlock.DocumentBlock.class, userMsg.content().get(4));
        assertEquals("text/markdown", mdDoc.mediaType());
        assertEquals("guide.md", mdDoc.filename());
        assertEquals("https://example.com/guide.md", mdDoc.url());

        // Outbound mapping including opaque fileId fallback
        List<A2aPart> outbound = A2aMessageMapper.toA2aParts(List.of(
                new ContentBlock.TextBlock("Summary"),
                pdfDoc,
                mdDoc,
                ContentBlock.DocumentBlock.fromFileId("application/pdf", "stored.pdf", "file_99")
        ));
        assertEquals(4, outbound.size());
        assertInstanceOf(A2aPart.TextPart.class, outbound.get(0));
        A2aPart.FilePart outPdf = assertInstanceOf(A2aPart.FilePart.class, outbound.get(1));
        assertEquals("contract.pdf", outPdf.file().name());
        assertEquals("JVBERi0=", outPdf.file().bytes());

        A2aPart.FilePart outMd = assertInstanceOf(A2aPart.FilePart.class, outbound.get(2));
        assertEquals("https://example.com/guide.md", outMd.file().uri());

        A2aPart.TextPart outFileId = assertInstanceOf(A2aPart.TextPart.class, outbound.get(3));
        assertTrue(outFileId.text().contains("file_99"));
        assertEquals("file_99", outFileId.metadata().get("fileId"));
    }
}
