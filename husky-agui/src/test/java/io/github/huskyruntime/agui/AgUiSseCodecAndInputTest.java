package io.github.huskyruntime.agui;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.transport.ProviderConfig;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgUiSseCodecAndInputTest {

    @Test
    void codecSerializesTypeDiscriminatorOmitsNullsAndRoundTripsViaSseReader() throws Exception {
        AgUiEvent.RunStarted start = new AgUiEvent.RunStarted("t-1", "r-1", 1000L, Map.of());
        AgUiEvent.StateDelta delta = new AgUiEvent.StateDelta(
                List.of(
                        JsonPatchOp.add("/cart/count", 2),
                        JsonPatchOp.remove("/cart/oldItem")
                ),
                1001L,
                Map.of()
        );
        AgUiEvent.RunFinished finish = new AgUiEvent.RunFinished(
                "t-1", "r-1", null, null, Map.of(), 1002L, Map.of());

        String startJson = AgUiSseCodec.encodeJson(start);
        assertTrue(startJson.contains("\"type\":\"RUN_STARTED\""));
        assertFalse(startJson.contains("\"metadata\""), "Empty metadata should be omitted");

        String deltaJson = AgUiSseCodec.encodeJson(delta);
        assertTrue(deltaJson.contains("\"op\":\"remove\",\"path\":\"/cart/oldItem\""));
        assertFalse(deltaJson.contains("\"value\":null"), "remove op must omit null value");

        String finishJson = AgUiSseCodec.encodeJson(finish);
        assertTrue(finishJson.contains("\"outcome\":\"success\""));
        assertFalse(finishJson.contains("\"result\""));
        assertFalse(finishJson.contains("\"usage\""));

        // Ensure ProviderConfig.sharedObjectMapper() was NOT mutated to NON_NULL
        String sharedProbe = ProviderConfig.sharedObjectMapper()
                .writeValueAsString(new AgUiEvent.RunError("err", null, 1L, Map.of()));
        assertTrue(sharedProbe.contains("\"code\":null"), "Shared mapper must remain untouched");

        String ssePayload = AgUiSseCodec.encodeSseFrame(start)
                + ": keepalive\n\n"
                + AgUiSseCodec.encodeSseFrame(delta)
                + AgUiSseCodec.encodeSseFrame(finish);

        List<JsonNode> decoded = new ArrayList<>();
        AgUiSseCodec.readSseStream(
                new ByteArrayInputStream(ssePayload.getBytes(StandardCharsets.UTF_8)),
                AbortSignal.none(),
                decoded::add
        );
        assertEquals(3, decoded.size());
        assertEquals("RUN_STARTED", decoded.get(0).get("type").asText());
        assertEquals("STATE_DELTA", decoded.get(1).get("type").asText());
        assertEquals("RUN_FINISHED", decoded.get(2).get("type").asText());
    }

    @Test
    void runInputParsesPlainAndMultimodalMessages() {
        String plainJson = """
                {
                  "threadId": "thread-abc",
                  "runId": "run-xyz",
                  "messages": [
                    {"id": "m1", "role": "user", "content": "first"},
                    {"id": "m2", "role": "assistant", "content": "reply"},
                    {"id": "m3", "role": "user", "content": "latest prompt"}
                  ],
                  "forwardedProps": {"principalId": "user-7"}
                }
                """;
        AgUiRunInput input = AgUiRunInput.fromJson(plainJson);
        assertEquals("thread-abc", input.effectiveThreadId());
        assertEquals("run-xyz", input.effectiveRunId());
        Message.UserMessage userMsg = input.extractLatestUserMessage().orElseThrow();
        assertEquals("latest prompt", userMsg.plainText());

        String multimodalJson = """
                {
                  "messages": [
                    {
                      "id": "m1",
                      "role": "user",
                      "content": [
                        {"type": "text", "text": "What is in these images?"},
                        {"type": "binary", "mimeType": "image/png", "data": "iVBORw0KGgo="},
                        {"type": "image", "mimeType": "image/webp", "data": "UklGRg=="},
                        {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64,/9j/4AAQSkZJRg=="}},
                        {"type": "image_url", "image_url": {"url": "https://example.com/a.png"}}
                      ]
                    }
                  ]
                }
                """;
        AgUiRunInput mmInput = AgUiRunInput.fromJson(multimodalJson);
        assertFalse(mmInput.effectiveThreadId().isBlank());
        assertFalse(mmInput.effectiveRunId().isBlank());
        Message.UserMessage mmUser = mmInput.extractLatestUserMessage().orElseThrow();
        assertEquals(5, mmUser.content().size());
        assertEquals(new ContentBlock.TextBlock("What is in these images?"), mmUser.content().get(0));
        assertEquals(ContentBlock.ImageBlock.fromBase64("image/png", "iVBORw0KGgo="), mmUser.content().get(1));
        assertEquals(ContentBlock.ImageBlock.fromBase64("image/webp", "UklGRg=="), mmUser.content().get(2));
        assertEquals(ContentBlock.ImageBlock.fromBase64("image/jpeg", "/9j/4AAQSkZJRg=="), mmUser.content().get(3));
        assertEquals(ContentBlock.ImageBlock.fromUrl("https://example.com/a.png"), mmUser.content().get(4));

        // Image-only user message (no text block)
        String imageOnlyJson = """
                {
                  "messages": [
                    {
                      "role": "user",
                      "content": [
                        {"type": "image", "mimeType": "image/png", "data": "AAAA"}
                      ]
                    }
                  ]
                }
                """;
        Message.UserMessage imageOnlyUser = AgUiRunInput.fromJson(imageOnlyJson).extractLatestUserMessage().orElseThrow();
        assertEquals(1, imageOnlyUser.content().size());
        assertEquals(ContentBlock.ImageBlock.fromBase64("image/png", "AAAA"), imageOnlyUser.content().get(0));
        assertEquals("", imageOnlyUser.plainText());

        assertThrows(IllegalArgumentException.class, () -> AgUiRunInput.fromJson("{not-valid"));
        assertTrue(AgUiRunInput.fromJson("{\"messages\":[]}").extractLatestUserMessage().isEmpty());
    }
}
