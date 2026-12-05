package dev.openhusky.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.IntNode;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.codec.A2aJsonRpcError;
import dev.openhusky.a2a.codec.A2aJsonRpcRequest;
import dev.openhusky.a2a.codec.A2aJsonRpcResponse;
import dev.openhusky.a2a.model.A2aArtifact;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.a2a.model.AgentCapabilities;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.model.AgentInterface;
import dev.openhusky.a2a.model.AgentProvider;
import dev.openhusky.a2a.model.AgentSkill;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class A2aJsonRpcCodecTest {

    @Test
    void agentCardRoundTripAndEffectiveRpcUrlFallback() {
        AgentCard card = AgentCard.builder("billing-agent", "https://billing.internal/a2a")
                .description("Handles invoices and refunds")
                .version("2.1.0")
                .capabilities(AgentCapabilities.defaults())
                .addSkill(AgentSkill.of("refund", "Process Refund", "Refunds an order"))
                .provider(new AgentProvider("OpenHusky", "https://openhusky.dev"))
                .putMetadata("region", "us-east-1")
                .build();

        String json = A2aJsonRpcCodec.toJson(card);
        AgentCard decoded = A2aJsonRpcCodec.fromJson(json, AgentCard.class);

        assertEquals("billing-agent", decoded.name());
        assertEquals("https://billing.internal/a2a", decoded.effectiveRpcUrl());
        assertEquals(1, decoded.skills().size());
        assertEquals("refund", decoded.skills().get(0).id());
        assertEquals("OpenHusky", decoded.provider().organization());
        assertTrue(decoded.capabilities().streaming());

        // Fallback to supportedInterfaces when top-level url is absent (A2A v1.0 style)
        AgentCard v1Card = A2aJsonRpcCodec.fromJson("""
                {
                  "schemaVersion": "1.0",
                  "name": "v1-agent",
                  "supportedInterfaces": [
                    {"url": "https://v1.internal/rpc", "protocolBinding": "JSONRPC", "protocolVersion": "1.0"}
                  ],
                  "unknownFutureField": true
                }
                """, AgentCard.class);
        assertEquals("https://v1.internal/rpc", v1Card.effectiveRpcUrl());
        assertEquals(1, v1Card.supportedInterfaces().size());
        assertEquals(AgentInterface.PROTOCOL_JSONRPC, v1Card.supportedInterfaces().get(0).protocolBinding());
    }

    @Test
    void taskStateKebabWireValuesAndTolerantParsing() {
        assertEquals("\"input-required\"", A2aJsonRpcCodec.toJson(A2aTaskState.INPUT_REQUIRED));
        assertEquals("\"completed\"", A2aJsonRpcCodec.toJson(A2aTaskState.COMPLETED));
        assertFalse(A2aTaskState.SUBMITTED.isTerminal());
        assertFalse(A2aTaskState.WORKING.isTerminal());
        assertFalse(A2aTaskState.INPUT_REQUIRED.isTerminal());
        assertFalse(A2aTaskState.AUTH_REQUIRED.isTerminal());
        assertTrue(A2aTaskState.COMPLETED.isTerminal());
        assertTrue(A2aTaskState.FAILED.isTerminal());
        assertTrue(A2aTaskState.CANCELED.isTerminal());
        assertTrue(A2aTaskState.REJECTED.isTerminal());

        assertEquals(A2aTaskState.INPUT_REQUIRED, A2aTaskState.fromWireValue("input-required"));
        assertEquals(A2aTaskState.INPUT_REQUIRED, A2aTaskState.fromWireValue("input_required"));
        assertEquals(A2aTaskState.INPUT_REQUIRED, A2aTaskState.fromWireValue("INPUT_REQUIRED"));
        assertEquals(A2aTaskState.INPUT_REQUIRED, A2aTaskState.fromWireValue("TASK_STATE_INPUT_REQUIRED"));
        assertEquals(A2aTaskState.CANCELED, A2aTaskState.fromWireValue("cancelled"));
    }

    @Test
    void tolerantPartDeserializationAcrossKindTypeAndImplicitFields() throws Exception {
        // 1. "kind" discriminator (A2A v0.3)
        A2aPart textByKind = A2aJsonRpcCodec.fromJson("{\"kind\":\"text\",\"text\":\"hello\"}", A2aPart.class);
        assertInstanceOf(A2aPart.TextPart.class, textByKind);
        assertEquals("hello", ((A2aPart.TextPart) textByKind).text());

        // 2. "type" discriminator (legacy v0.2)
        A2aPart dataByType = A2aJsonRpcCodec.fromJson(
                "{\"type\":\"data\",\"data\":{\"approvalId\":\"ap-1\",\"kind\":\"APPROVE_ONCE\"}}",
                A2aPart.class);
        assertInstanceOf(A2aPart.DataPart.class, dataByType);
        assertEquals("ap-1", ((A2aPart.DataPart) dataByType).data().get("approvalId"));

        // 3. Implicit field presence (A2A v1.0 / minimal)
        A2aPart implicitText = A2aJsonRpcCodec.fromJson("{\"text\":\"implicit\"}", A2aPart.class);
        assertEquals("implicit", ((A2aPart.TextPart) implicitText).text());

        A2aPart implicitData = A2aJsonRpcCodec.fromJson("{\"data\":{\"amount\":42}}", A2aPart.class);
        assertEquals(42, ((A2aPart.DataPart) implicitData).data().get("amount"));

        A2aPart implicitFile = A2aJsonRpcCodec.fromJson(
                "{\"file\":{\"name\":\"doc.pdf\",\"mimeType\":\"application/pdf\",\"uri\":\"https://example.com/doc.pdf\"}}",
                A2aPart.class);
        assertInstanceOf(A2aPart.FilePart.class, implicitFile);
        assertEquals("https://example.com/doc.pdf", ((A2aPart.FilePart) implicitFile).file().uri());

        // 4. Standard serialization emits "kind" + payload field
        JsonNode serializedText = A2aJsonRpcCodec.objectMapper().readTree(A2aJsonRpcCodec.toJson(A2aPart.text("clean")));
        assertEquals("text", serializedText.get("kind").asText());
        assertEquals("clean", serializedText.get("text").asText());
        assertFalse(serializedText.has("metadata"));

        JsonNode serializedData = A2aJsonRpcCodec.objectMapper()
                .readTree(A2aJsonRpcCodec.toJson(A2aPart.data(Map.of("k", "v"))));
        assertEquals("data", serializedData.get("kind").asText());
        assertEquals("v", serializedData.get("data").get("k").asText());
    }

    @Test
    void jsonRpcRequestValidationAndErrorCodes() {
        A2aJsonRpcRequest valid = A2aJsonRpcCodec.parseRequest("""
                {"jsonrpc":"2.0","id":7,"method":"tasks/get","params":{"id":"t-1"}}
                """);
        assertEquals("tasks/get", valid.method());
        assertEquals(7, valid.id().asInt());

        A2aException parseErr = assertThrows(A2aException.class,
                () -> A2aJsonRpcCodec.parseRequest("{not-valid-json"));
        assertEquals(A2aJsonRpcError.PARSE_ERROR, parseErr.errorCode());

        A2aException invalidVersion = assertThrows(A2aException.class,
                () -> A2aJsonRpcCodec.parseRequest("{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"tasks/get\"}"));
        assertEquals(A2aJsonRpcError.INVALID_REQUEST, invalidVersion.errorCode());

        A2aException invalidParams = assertThrows(A2aException.class,
                () -> A2aJsonRpcCodec.parseRequest("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tasks/get\",\"params\":[1,2]}"));
        assertEquals(A2aJsonRpcError.INVALID_PARAMS, invalidParams.errorCode());

        A2aJsonRpcResponse errResp = A2aJsonRpcCodec.parseResponse(
                A2aJsonRpcCodec.writeErrorResponse(IntNode.valueOf(3), A2aJsonRpcError.taskNotFound("t-missing")));
        assertTrue(errResp.isError());
        assertEquals(A2aJsonRpcError.TASK_NOT_FOUND, errResp.error().code());
    }

    @Test
    void sseFramingRoundTripForAllStreamEventsAndErrors() {
        JsonNode reqId = IntNode.valueOf(99);

        A2aStreamEvent.TaskStatusUpdateEvent statusEvent = new A2aStreamEvent.TaskStatusUpdateEvent(
                "task-1",
                "ctx-1",
                A2aTaskStatus.of(A2aTaskState.INPUT_REQUIRED, A2aMessage.agent(
                        List.of(A2aPart.text("Approve?"), A2aPart.data(Map.of("approvalId", "ap-9"))),
                        "ctx-1",
                        "task-1")),
                true,
                Map.of()
        );
        String statusFrame = A2aJsonRpcCodec.encodeSseFrame(reqId, statusEvent);
        assertTrue(statusFrame.startsWith("data: "));
        assertTrue(statusFrame.endsWith("\n\n"));
        A2aStreamEvent parsedStatus = A2aJsonRpcCodec.parseSseData(statusFrame.substring("data: ".length()).trim());
        assertInstanceOf(A2aStreamEvent.TaskStatusUpdateEvent.class, parsedStatus);
        A2aStreamEvent.TaskStatusUpdateEvent decodedStatus = (A2aStreamEvent.TaskStatusUpdateEvent) parsedStatus;
        assertTrue(decodedStatus.isFinal());
        assertEquals(A2aTaskState.INPUT_REQUIRED, decodedStatus.status().state());
        assertEquals("ap-9", decodedStatus.status().message().dataParts().get(0).data().get("approvalId"));

        A2aStreamEvent.TaskArtifactUpdateEvent artifactEvent = new A2aStreamEvent.TaskArtifactUpdateEvent(
                "task-1",
                "ctx-1",
                A2aArtifact.text("art-1", "response", "chunk-1"),
                true,
                false,
                Map.of()
        );
        String artifactFrame = A2aJsonRpcCodec.encodeSseFrame(reqId, artifactEvent);
        A2aStreamEvent parsedArtifact = A2aJsonRpcCodec.parseSseData(artifactFrame.substring("data: ".length()).trim());
        assertInstanceOf(A2aStreamEvent.TaskArtifactUpdateEvent.class, parsedArtifact);
        assertEquals("chunk-1", ((A2aStreamEvent.TaskArtifactUpdateEvent) parsedArtifact).artifact().plainText());

        A2aTask snapshotTask = new A2aTask(
                "task-1", "ctx-1", A2aTaskStatus.of(A2aTaskState.COMPLETED),
                List.of(A2aArtifact.text("art-1", "response", "done")), List.of(), Map.of());
        String snapshotFrame = A2aJsonRpcCodec.encodeSseFrame(reqId, new A2aStreamEvent.TaskSnapshotEvent(snapshotTask));
        A2aStreamEvent parsedSnapshot = A2aJsonRpcCodec.parseSseData(snapshotFrame.substring("data: ".length()).trim());
        assertInstanceOf(A2aStreamEvent.TaskSnapshotEvent.class, parsedSnapshot);
        assertEquals("done", ((A2aStreamEvent.TaskSnapshotEvent) parsedSnapshot).task().plainText());

        String errorFrame = A2aJsonRpcCodec.encodeSseErrorFrame(reqId, A2aJsonRpcError.unsupportedOperation("no stream"));
        A2aException thrown = assertThrows(A2aException.class,
                () -> A2aJsonRpcCodec.parseSseData(errorFrame.substring("data: ".length()).trim()));
        assertEquals(A2aJsonRpcError.UNSUPPORTED_OPERATION, thrown.errorCode());
    }
}
