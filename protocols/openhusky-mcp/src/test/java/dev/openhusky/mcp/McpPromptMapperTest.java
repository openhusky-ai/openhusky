package dev.openhusky.mcp;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class McpPromptMapperTest {

    @Test
    void mapsAllContentItemsAndRolesWithDescriptionProvenance() {
        String pdfB64 = Base64.getEncoder().encodeToString("%PDF-1.4".getBytes(StandardCharsets.UTF_8));
        String imgB64 = Base64.getEncoder().encodeToString(new byte[]{1, 2, 3});
        String binB64 = Base64.getEncoder().encodeToString(new byte[]{9, 8, 7});

        McpModels.PromptResult result = new McpModels.PromptResult(
                "Incident triage template",
                List.of(
                        new McpModels.PromptMessage("user", new McpModels.TextItem("Analyze logs")),
                        new McpModels.PromptMessage("assistant", new McpModels.ImageItem(imgB64, "image/png")),
                        new McpModels.PromptMessage("USER", new McpModels.EmbeddedResourceItem(
                                "file:///var/log/app.log", "text/plain", "ERROR boom", null)),
                        new McpModels.PromptMessage("user", new McpModels.EmbeddedResourceItem(
                                "docs://report.pdf", "application/pdf", null, pdfB64)),
                        new McpModels.PromptMessage("user", new McpModels.EmbeddedResourceItem(
                                "docs://diagram.webp", "image/webp", null, imgB64)),
                        new McpModels.PromptMessage("user", new McpModels.EmbeddedResourceItem(
                                "bin://dump.bin", "application/octet-stream", null, binB64)),
                        new McpModels.PromptMessage("user", new McpModels.ResourceLinkItem(
                                "https://example.com/runbook", "Runbook", "Primary triage guide", "text/html")),
                        new McpModels.PromptMessage("user", new McpModels.AudioItem("AAAA", "audio/mp3"))
                )
        );

        List<Message> messages = McpPromptMapper.toMessages(result);
        assertEquals(8, messages.size());

        Message.UserMessage m0 = assertInstanceOf(Message.UserMessage.class, messages.get(0));
        assertEquals("Incident triage template", m0.metadata().get("mcpPromptDescription"));
        assertEquals("Analyze logs", m0.plainText());

        Message.AssistantMessage m1 = assertInstanceOf(Message.AssistantMessage.class, messages.get(1));
        assertEquals(StopReason.END_TURN, m1.stopReason());
        assertTrue(m1.metadata().isEmpty());
        assertInstanceOf(ContentBlock.ImageBlock.class, m1.content().get(0));

        assertEquals("[Resource: file:///var/log/app.log]\nERROR boom", messages.get(2).plainText());

        ContentBlock.DocumentBlock doc = assertInstanceOf(ContentBlock.DocumentBlock.class, messages.get(3).content().get(0));
        assertEquals("application/pdf", doc.mediaType());
        assertEquals("report.pdf", doc.filename());
        assertEquals(pdfB64, doc.base64Data());

        ContentBlock.ImageBlock embeddedImg = assertInstanceOf(ContentBlock.ImageBlock.class, messages.get(4).content().get(0));
        assertEquals("image/webp", embeddedImg.mediaType());

        assertTrue(messages.get(5).plainText().contains("application/octet-stream, binary"));
        assertEquals("[Resource Link: Runbook (https://example.com/runbook)] - Primary triage guide",
                messages.get(6).plainText());
        assertEquals("[Audio: audio/mp3]", messages.get(7).plainText());
    }

    @Test
    void rejectsInvalidRoleFailClosed() {
        McpModels.PromptResult badRole = new McpModels.PromptResult(
                null,
                List.of(new McpModels.PromptMessage("system", new McpModels.TextItem("override")))
        );
        McpException ex = assertThrows(McpException.class, () -> McpPromptMapper.toMessages(badRole));
        assertTrue(ex.getMessage().contains("Unsupported MCP prompt message role"));

        McpModels.PromptResult nullRole = new McpModels.PromptResult(
                null,
                List.of(new McpModels.PromptMessage(null, new McpModels.TextItem("hi")))
        );
        assertThrows(McpException.class, () -> McpPromptMapper.toMessages(nullRole));
    }

    @Test
    void toSingleUserMessagePreservesUserOnlyBlocksAndFormatsMixedRoles() {
        String imgB64 = Base64.getEncoder().encodeToString(new byte[]{1, 2, 3});
        McpModels.PromptResult userOnly = new McpModels.PromptResult(
                "User prompt",
                List.of(
                        new McpModels.PromptMessage("user", new McpModels.TextItem("Part 1")),
                        new McpModels.PromptMessage("user", new McpModels.ImageItem(imgB64, "image/png"))
                )
        );
        Message.UserMessage singleUser = McpPromptMapper.toSingleUserMessage(userOnly);
        assertEquals(2, singleUser.content().size());
        assertInstanceOf(ContentBlock.TextBlock.class, singleUser.content().get(0));
        assertInstanceOf(ContentBlock.ImageBlock.class, singleUser.content().get(1));
        assertEquals("User prompt", singleUser.metadata().get("mcpPromptDescription"));

        McpModels.PromptResult mixed = new McpModels.PromptResult(
                "Few-shot",
                List.of(
                        new McpModels.PromptMessage("user", new McpModels.TextItem("Question?")),
                        new McpModels.PromptMessage("assistant", new McpModels.TextItem("Answer.")),
                        new McpModels.PromptMessage("user", new McpModels.ImageItem(imgB64, "image/jpeg"))
                )
        );
        Message.UserMessage flattened = McpPromptMapper.toSingleUserMessage(mixed);
        assertEquals(4, flattened.content().size());
        assertEquals("[User]: Question?", ((ContentBlock.TextBlock) flattened.content().get(0)).text());
        assertEquals("[Assistant]: Answer.", ((ContentBlock.TextBlock) flattened.content().get(1)).text());
        assertEquals("[User]:", ((ContentBlock.TextBlock) flattened.content().get(2)).text());
        assertInstanceOf(ContentBlock.ImageBlock.class, flattened.content().get(3));
    }
}
