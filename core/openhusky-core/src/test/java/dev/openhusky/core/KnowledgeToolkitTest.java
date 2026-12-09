package dev.openhusky.core;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.knowledge.Citation;
import dev.openhusky.core.knowledge.KnowledgeChunk;
import dev.openhusky.core.knowledge.KnowledgeRequest;
import dev.openhusky.core.knowledge.KnowledgeToolkit;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionJsonCodec;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeToolkitTest {

    @Test
    void propagatesPrincipalAndAbortSignalFiltersDisallowedKeysAndRoundTripsCitations() {
        AtomicReference<KnowledgeRequest> captured = new AtomicReference<>();
        AgentTool kbTool = KnowledgeToolkit.builder(req -> {
                    captured.set(req);
                    return List.of(
                            new KnowledgeChunk(
                                    "doc-1#p2",
                                    "Customers may request a full refund within 30 days of purchase.",
                                    "https://docs.example.com/refunds",
                                    "Refund Policy",
                                    0.92,
                                    Map.of("section", "billing", "apiKey", "secret-token")
                            )
                    );
                })
                .allowedFilterKeys(Set.of("category"))
                .maxSnippetChars(24)
                .build();

        assertEquals("search_knowledge", kbTool.spec().name());
        assertEquals(ToolExecutionMode.PARALLEL_SAFE, kbTool.executionMode());
        assertTrue(kbTool.readOnly());

        Principal caller = Principal.of("user-9", "tenant-x");
        AbortSignal.Controller controller = AbortSignal.create();
        AbortSignal signal = controller.signal();
        ToolContext ctx = new ToolContext("sess-42", "run-7", "call-3", caller, signal, null, Map.of());

        ToolResult result = kbTool.execute(ctx, Map.of(
                "query", "refund policy",
                "top_k", 3,
                "filters", Map.of(
                        "category", "billing",
                        "tenant_id", "tenant-evil",
                        "acl", "bypass"
                )
        ));

        assertFalse(result.isError());
        KnowledgeRequest req = captured.get();
        assertNotNull(req);
        assertEquals(caller, req.principal());
        assertEquals("sess-42", req.sessionId());
        assertSame(signal, req.abortSignal());
        assertEquals(3, req.topK());
        // Fail-closed: disallowed keys stripped, only allowlisted key passed
        assertEquals(Map.of("category", "billing"), req.filters());

        // Formatted numbered [1] excerpt
        assertTrue(result.plainText().contains("[1] Refund Policy (https://docs.example.com/refunds) [score: 0.92]"));
        assertTrue(result.plainText().contains("full refund within 30 days"));

        // Citation extraction directly and after SessionJsonCodec JSON roundtrip
        List<Citation> liveCitations = Citation.extractFromDetails(result.details());
        assertEquals(1, liveCitations.size());
        assertEquals("doc-1#p2", liveCitations.get(0).id());
        assertTrue(liveCitations.get(0).snippet().endsWith("..."));
        assertTrue(liveCitations.get(0).snippet().length() <= 24);

        SessionEntry.MessageEntry entry = new SessionEntry.MessageEntry(
                "e-tool",
                null,
                Instant.parse("2026-06-01T10:00:00Z"),
                new Message.ToolMessage(
                        List.of(ContentBlock.ToolResultBlock.text("call-3", "search_knowledge", result.plainText(), false)),
                        Map.of("toolDetails", Map.of("call-3", result.details()))
                )
        );
        String json = SessionJsonCodec.encodeEntry(entry);
        SessionEntry.MessageEntry decoded = (SessionEntry.MessageEntry) SessionJsonCodec.decodeEntry(json);
        Message.ToolMessage decodedToolMsg = (Message.ToolMessage) decoded.message();
        @SuppressWarnings("unchecked")
        Map<String, Object> toolDetails = (Map<String, Object>) decodedToolMsg.metadata().get("toolDetails");
        @SuppressWarnings("unchecked")
        Map<String, Object> callDetails = (Map<String, Object>) toolDetails.get("call-3");
        List<Citation> roundTripped = Citation.extractFromDetails(callDetails);
        assertEquals(liveCitations, roundTripped);

        // Pre-aborted signal returns error immediately
        controller.abort();
        ToolResult aborted = kbTool.execute(ctx, Map.of("query", "refund"));
        assertTrue(aborted.isError());
        controller.close();
    }
}
