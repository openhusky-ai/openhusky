package dev.openhusky.otel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OtelDocumentBlockMapperTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void mapsDocumentBlockUriFileAndBlobPartsWithDocumentModality() throws Exception {
        Message.UserMessage user = new Message.UserMessage(List.of(
                ContentBlock.DocumentBlock.fromUrl("application/pdf", "spec.pdf", "https://example.com/spec.pdf"),
                ContentBlock.DocumentBlock.fromFileId("application/pdf", "uploaded.pdf", "file_123"),
                ContentBlock.DocumentBlock.fromBase64("text/plain", "note.txt", "SGVsbG8=")
        ), Map.of());

        ChatRequest req = ChatRequest.builder(ModelSpec.custom("m", 128_000, 4_096))
                .messages(List.of(user))
                .build();
        String json = OtelGenAiContentMapper.inputMessages(req, 16_384).value();
        JsonNode root = MAPPER.readTree(json);
        JsonNode parts = root.get(0).path("parts");
        assertEquals(3, parts.size());

        assertEquals("uri", parts.get(0).path("type").asText());
        assertEquals("document", parts.get(0).path("modality").asText());
        assertEquals("https://example.com/spec.pdf", parts.get(0).path("uri").asText());
        assertEquals("application/pdf", parts.get(0).path("mime_type").asText());
        assertEquals("spec.pdf", parts.get(0).path("filename").asText());

        assertEquals("file", parts.get(1).path("type").asText());
        assertEquals("document", parts.get(1).path("modality").asText());
        assertEquals("file_123", parts.get(1).path("file_id").asText());
        assertEquals("uploaded.pdf", parts.get(1).path("filename").asText());

        assertEquals("blob", parts.get(2).path("type").asText());
        assertEquals("document", parts.get(2).path("modality").asText());
        assertEquals("text/plain", parts.get(2).path("mime_type").asText());
        assertEquals("SGVsbG8=", parts.get(2).path("content").asText());
    }
}
