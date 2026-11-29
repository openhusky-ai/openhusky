package io.github.huskyruntime.core;

import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.core.context.CompactionCutPoint;
import io.github.huskyruntime.core.context.ContextPipeline;
import io.github.huskyruntime.core.context.StructuredCompactor;
import io.github.huskyruntime.core.event.AgentEvent;
import io.github.huskyruntime.core.runtime.AgentRuntime;
import io.github.huskyruntime.core.runtime.AgentSession;
import io.github.huskyruntime.session.InMemorySessionStore;
import io.github.huskyruntime.session.SessionEntry;
import io.github.huskyruntime.session.SessionProjector;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CompactionTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void cutPointNeverSplitsToolCallAndToolResultPair() {
        List<SessionEntry> branch = List.of(
                msgEntry("e1", null, Message.UserMessage.of("first prompt " + "x".repeat(60))),
                msgEntry("e2", "e1", Message.AssistantMessage.text("first answer " + "y".repeat(60))),
                msgEntry("e3", "e2", Message.UserMessage.of("run tool")),
                msgEntry("e4", "e3", new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "search", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of())),
                msgEntry("e5", "e4", Message.ToolMessage.of(
                        ContentBlock.ToolResultBlock.text("c1", "search", "tool-result-payload", false))),
                msgEntry("e6", "e5", Message.AssistantMessage.text("final answer"))
        );

        // protectedTailMessages=2 puts initial cut at e5 (a ToolMessage). CutPoint MUST walk back to e4!
        Optional<CompactionCutPoint.CutResult> cutOpt = CompactionCutPoint.findCutPoint(branch, 1, 2);
        assertTrue(cutOpt.isPresent());
        CompactionCutPoint.CutResult cut = cutOpt.get();

        assertEquals("e4", cut.firstKeptEntryId());
        assertEquals(List.of("e1", "e2", "e3"), cut.entriesToCompact().stream().map(SessionEntry::id).toList());
        assertEquals(List.of("e4", "e5", "e6"), cut.keptEntries().stream().map(SessionEntry::id).toList());

        // When walking back reaches index 0, findCutPoint returns empty rather than empty entriesToCompact
        List<SessionEntry> pairAtStart = List.of(
                msgEntry("p1", null, new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "search", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of())),
                msgEntry("p2", "p1", Message.ToolMessage.of(
                        ContentBlock.ToolResultBlock.text("c1", "search", "res", false))),
                msgEntry("p3", "p2", Message.AssistantMessage.text("done"))
        );
        assertTrue(CompactionCutPoint.findCutPoint(pairAtStart, 1, 2).isEmpty());
    }

    @Test
    void structuredCompactorMergesPreviousSummaryAndFallsBackOnError() {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> lastPrompt = new AtomicReference<>();

        LlmClient client = LlmClient.of((req, sig, ev) -> {
            lastPrompt.set(req.messages().get(0).plainText());
            int n = calls.incrementAndGet();
            if (n == 1) {
                return new ChatResponse(Message.AssistantMessage.text("""
                        ## Goal
                        Build husky-core v1.0
                        ## Constraints & Preferences
                        Pure Java 21
                        ## Progress
                        Step 1 done
                        ## Key Findings & Artifacts
                        AbortSignal updated
                        ## Next Steps
                        Add tests"""), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            if (n == 2) {
                return new ChatResponse(Message.AssistantMessage.text("## Goal\nMerged Goal\n## Next Steps\nShip"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            throw new RuntimeException("upstream 500");
        });

        StructuredCompactor compactor = StructuredCompactor.builder(client, MODEL)
                .customInstructions("Preserve file paths")
                .maxSummaryTokens(800)
                .build();

        List<Message> msgs = List.of(
                Message.UserMessage.of("Implement RFC-006"),
                Message.AssistantMessage.text("Working on it")
        );

        ContextPipeline.CompactionOutcome first = compactor.compact(
                new ContextPipeline.CompactionRequest(msgs, MODEL, client, 500, null, AbortSignal.none()));
        assertTrue(first.summary().contains("## Goal"));
        assertTrue(lastPrompt.get().contains("Preserve file paths"));

        ContextPipeline.CompactionOutcome second = compactor.compact(
                new ContextPipeline.CompactionRequest(msgs, MODEL, client, 500, first.summary(), AbortSignal.none()));
        assertTrue(lastPrompt.get().contains("<previous_summary>"));
        assertTrue(lastPrompt.get().contains("Build husky-core v1.0"));
        assertEquals("## Goal\nMerged Goal\n## Next Steps\nShip", second.summary());

        // Deterministic fallback on non-abort LLM exception
        ContextPipeline.CompactionOutcome fallback = compactor.compact(
                new ContextPipeline.CompactionRequest(msgs, MODEL, client, 500, "Prior goal", AbortSignal.none()));
        assertTrue(fallback.summary().contains("## Goal"));
        assertTrue(fallback.summary().contains("Implement RFC-006"));
        assertTrue(fallback.summary().contains("Prior goal"));

        // AbortSignal.AbortedException is rethrown
        LlmClient abortingClient = LlmClient.of((req, sig, ev) -> {
            throw new AbortSignal.AbortedException("cancelled");
        });
        StructuredCompactor abortingCompactor = new StructuredCompactor(abortingClient, MODEL);
        assertThrows(AbortSignal.AbortedException.class, () ->
                abortingCompactor.compact(new ContextPipeline.CompactionRequest(
                        msgs, MODEL, abortingClient, 500, null, AbortSignal.none())));
    }

    @Test
    void agentLoopPersistsFirstKeptEntryIdAndSessionCompactNowWorks() {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger modelCalls = new AtomicInteger();

        LlmClient client = LlmClient.of((req, sig, ev) -> {
            if (!req.systemPrompt().isEmpty() && req.systemPrompt().contains("summarizer")) {
                return new ChatResponse(Message.AssistantMessage.text(
                        "## Goal\nTest compaction\n## Constraints & Preferences\nNone\n## Progress\nDone\n## Key Findings & Artifacts\nNone\n## Next Steps\nContinue"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            int n = modelCalls.incrementAndGet();
            return new ChatResponse(Message.AssistantMessage.text("reply-" + n + " " + "z".repeat(120)),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        });

        ContextPipeline pipeline = ContextPipeline.builder()
                .compactionThresholdRatio(0.95)
                .protectedTailMessages(2)
                .keepRecentTokens(10)
                .compactor(new StructuredCompactor(client, MODEL))
                .build();

        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(client)
                .model(MODEL)
                .sessionStore(store)
                .contextPipeline(pipeline)
                .build();

        AgentSession session = runtime.openSession("s-compact", io.github.huskyruntime.core.tool.Principal.anonymous());
        List<AgentEvent> events = new ArrayList<>();
        session.subscribe(events::add);

        session.prompt("Turn 1 " + "a".repeat(120));
        session.prompt("Turn 2 " + "b".repeat(120));
        assertFalse(session.history().isEmpty());

        boolean compacted = session.compactNow();
        assertTrue(compacted);
        assertTrue(events.stream().anyMatch(AgentEvent.CompactionApplied.class::isInstance));

        SessionEntry.CompactionEntry ce = session.history().stream()
                .filter(SessionEntry.CompactionEntry.class::isInstance)
                .map(SessionEntry.CompactionEntry.class::cast)
                .findFirst()
                .orElseThrow();
        assertNotNull(ce.firstKeptEntryId(), "CompactionEntry.firstKeptEntryId must be persisted");

        // Reload projection from store and verify kept tail messages remain present after compaction summary!
        List<Message> projected = SessionProjector.deriveMessages(store.getActiveBranch("s-compact"));
        assertTrue(projected.get(0).plainText().contains("<compacted_history>"));
        assertEquals(3, projected.size(), "Expected compacted summary + 2 kept tail messages");
        assertTrue(projected.get(2).plainText().contains("reply-2"));

        // Calling compactNow again immediately has <= 2 messages in window -> returns false
        assertFalse(session.compactNow());
    }

    private static SessionEntry.MessageEntry msgEntry(String id, String parentId, Message message) {
        return new SessionEntry.MessageEntry(id, parentId, Instant.now(), message);
    }
}
