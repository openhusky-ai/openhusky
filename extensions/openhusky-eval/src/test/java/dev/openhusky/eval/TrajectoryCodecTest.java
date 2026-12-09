package dev.openhusky.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TrajectoryCodecTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void roundTripsServerToolsAndDocumentBlocksAndSupportsLegacyTenArgRecordedRequest() throws Exception {
        ModelSpec model = ModelSpec.custom("gpt-4.1", 128_000, 8_192);
        ServerTool rawTool = ServerTool.raw(MAPPER.readTree("{\"type\":\"web_search\",\"search_context_size\":\"low\"}"));
        Message.UserMessage userMsg = new Message.UserMessage(List.of(
                ContentBlock.DocumentBlock.fromBase64("application/pdf", "audit.pdf", "JVBERi0=")
        ), Map.of());

        ChatRequest chatReq = ChatRequest.builder(model)
                .systemPrompt("Be accurate")
                .messages(List.of(userMsg))
                .serverTools(ServerTool.webSearch(), ServerTool.codeExecution(), ServerTool.urlContext(), rawTool)
                .build();

        RecordedRequest recordedReq = RecordedRequest.from(chatReq);
        assertEquals(4, recordedReq.serverTools().size());
        assertEquals(chatReq.serverTools(), recordedReq.toChatRequest().serverTools());

        // Legacy 10-arg constructor compiles and defaults serverTools to empty
        RecordedRequest legacyReq = new RecordedRequest(
                model, "sys", List.of(userMsg), List.of(), null, null,
                ReasoningEffort.NONE, null, CacheRetention.SHORT, null);
        assertTrue(legacyReq.serverTools().isEmpty());

        Instant t0 = Instant.parse("2026-06-01T00:00:00Z");
        ChatResponse resp = new ChatResponse(
                Message.AssistantMessage.text("Audited."), StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), model.id());
        TrajectoryCassette cassette = TrajectoryCassette.builder("traj-1", "sess-1")
                .model(model.id())
                .steps(List.of(new RecordedStep(1, t0, 10, 40, 50,
                        recordedReq, resp, null, null)))
                .build();

        String json = TrajectoryCodec.encode(cassette);
        TrajectoryCassette decoded = TrajectoryCodec.decode(json);

        RecordedRequest decodedReq = decoded.steps().get(0).request();
        assertEquals(4, decodedReq.serverTools().size());
        assertInstanceOf(ServerTool.WebSearch.class, decodedReq.serverTools().get(0));
        assertInstanceOf(ServerTool.CodeExecution.class, decodedReq.serverTools().get(1));
        assertInstanceOf(ServerTool.UrlContext.class, decodedReq.serverTools().get(2));
        ServerTool.Raw decodedRaw = assertInstanceOf(ServerTool.Raw.class, decodedReq.serverTools().get(3));
        assertEquals("low", decodedRaw.spec().path("search_context_size").asText());

        ContentBlock.DocumentBlock decodedDoc = assertInstanceOf(
                ContentBlock.DocumentBlock.class, decodedReq.messages().get(0).content().get(0));
        assertEquals("audit.pdf", decodedDoc.filename());

        // Exporters retain document visibility instead of emitting empty string
        JsonNode atif = new AtifTrajectoryExporter().toJsonNode(decoded);
        String atifUserMsg = atif.path("steps").get(1).path("message").asText();
        assertTrue(atifUserMsg.contains("[document: audit.pdf]"), "ATIF user msg: " + atifUserMsg);

        List<String> openAiLines = new OpenAiJsonlTrajectoryExporter()
                .toJsonlLines(decoded, OpenAiJsonlTrajectoryExporter.ExportMode.FINAL_TURN);
        JsonNode openAiRecord = MAPPER.readTree(openAiLines.get(0));
        String openAiUserContent = openAiRecord.path("messages").get(1).path("content").asText();
        assertTrue(openAiUserContent.contains("[document: audit.pdf]"), "OpenAI JSONL user msg: " + openAiUserContent);
    }
}
