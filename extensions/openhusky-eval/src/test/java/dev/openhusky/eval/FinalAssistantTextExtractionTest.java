package dev.openhusky.eval;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FinalAssistantTextExtractionTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "gpt-4.1",
            "openai",
            ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000,
            4_096,
            ModelSpec.Capabilities.full(),
            ModelSpec.Pricing.ZERO
    );

    private static RecordedStep textStep(int stepIndex, List<Message> requestMessages, String assistantText) {
        RecordedRequest req = new RecordedRequest(
                MODEL, "sys", requestMessages, List.of(),
                null, null, null, null, null, null);
        Message.AssistantMessage am = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock(assistantText)),
                StopReason.END_TURN,
                new TokenUsage(10, 5, 0, 0),
                Map.of());
        return new RecordedStep(
                stepIndex, Instant.now(), 10L, 2L, 8L,
                req, new ChatResponse(am, StopReason.END_TURN, am.usage(), MODEL.id()), null, null);
    }

    private static RecordedStep toolOnlyStep(int stepIndex, List<Message> requestMessages, String callId, String toolName) {
        RecordedRequest req = new RecordedRequest(
                MODEL, "sys", requestMessages, List.of(),
                null, null, null, null, null, null);
        Message.AssistantMessage am = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock(callId, toolName, "{}")),
                StopReason.TOOL_USE,
                new TokenUsage(10, 5, 0, 0),
                Map.of());
        return new RecordedStep(
                stepIndex, Instant.now(), 10L, 2L, 8L,
                req, new ChatResponse(am, StopReason.TOOL_USE, am.usage(), MODEL.id()), null, null);
    }

    @Test
    void multiTurnEndingWithQuotaExceededZeroStepsReturnsEmptyNotPreviousTurnAnswer() {
        TrajectoryCassette turn1 = TrajectoryCassette.builder("t1", "sess-quota")
                .model(MODEL.id())
                .terminationReason(RunTerminationReason.COMPLETED)
                .steps(List.of(textStep(1, List.of(Message.UserMessage.of("Turn 1")), "Turn 1 answer")))
                .build();
        TrajectoryCassette turn2QuotaExceeded = TrajectoryCassette.builder("t2", "sess-quota")
                .model(MODEL.id())
                .terminationReason(RunTerminationReason.QUOTA_EXCEEDED)
                .steps(List.of())
                .build();

        TrajectoryCassette merged = EvalSetRunner.mergeCassettes(List.of(turn1, turn2QuotaExceeded));
        assertEquals(2, merged.metadata().get("turnCount"));
        assertEquals(List.of("Turn 1 answer", ""), merged.metadata().get("turnAssistantOutputs"));
        assertEquals("", EvalSetReport.extractFinalAssistantText(merged));
    }

    @Test
    void toolOnlyFinalTurnReturnsEmptyViaMergedMetadataAndSessionImport() {
        Message.UserMessage u1 = Message.UserMessage.of("Check status");
        Message.AssistantMessage a1 = Message.AssistantMessage.text("Status is OK");
        Message.UserMessage u2 = Message.UserMessage.of("Now trigger webhook");
        Message.AssistantMessage a2ToolOnly = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("tc-2", "trigger_webhook", "{}")),
                StopReason.TOOL_USE,
                new TokenUsage(12, 4, 0, 0),
                Map.of());

        // 1. Merged cassettes path
        TrajectoryCassette turn1 = TrajectoryCassette.builder("m1", "sess-tool")
                .model(MODEL.id())
                .terminationReason(RunTerminationReason.COMPLETED)
                .steps(List.of(textStep(1, List.of(u1), "Status is OK")))
                .build();
        TrajectoryCassette turn2 = TrajectoryCassette.builder("m2", "sess-tool")
                .model(MODEL.id())
                .terminationReason(RunTerminationReason.MAX_STEPS)
                .steps(List.of(toolOnlyStep(1, List.of(u1, a1, u2), "tc-2", "trigger_webhook")))
                .build();

        TrajectoryCassette merged = EvalSetRunner.mergeCassettes(List.of(turn1, turn2));
        assertEquals(List.of("Status is OK", ""), merged.metadata().get("turnAssistantOutputs"));
        assertEquals("", EvalSetReport.extractFinalAssistantText(merged));

        // 2. SessionTrajectoryImporter path
        Instant t0 = Instant.parse("2026-06-01T10:00:00Z");
        List<SessionEntry> branch = List.of(
                new SessionEntry.MessageEntry("e1", null, t0, u1),
                new SessionEntry.MessageEntry("e2", "e1", t0.plusSeconds(1), a1),
                new SessionEntry.MessageEntry("e3", "e2", t0.plusSeconds(2), u2),
                new SessionEntry.MessageEntry("e4", "e3", t0.plusSeconds(3), a2ToolOnly)
        );
        TrajectoryCassette imported = SessionTrajectoryImporter.fromBranch("sess-tool", MODEL.id(), branch);
        assertEquals(2, imported.metadata().get("turnCount"));
        assertEquals(List.of("Status is OK", ""), imported.metadata().get("turnAssistantOutputs"));
        assertEquals("", EvalSetReport.extractFinalAssistantText(imported));
    }

    @Test
    void legacyCassetteWithoutTurnAssistantOutputsStopsAtFinalTurnUserMessageBoundary() {
        Message.UserMessage u1 = Message.UserMessage.of("First question");
        Message.AssistantMessage a1 = Message.AssistantMessage.text("First answer");
        Message.UserMessage u2 = Message.UserMessage.of("Second question");
        Message.UserMessage compaction = Message.UserMessage.of(
                "<compacted_history>\nsummary\n</compacted_history>",
                Map.of("compactionEntryId", "cmp-1"));

        // Legacy cassette: Turn 1 answered, Turn 2 only emitted a tool call (no text).
        TrajectoryCassette legacyToolOnlyFinalTurn = TrajectoryCassette.builder("legacy-1", "sess-legacy")
                .model(MODEL.id())
                .terminationReason(RunTerminationReason.MAX_STEPS)
                .steps(List.of(
                        textStep(1, List.of(u1), "First answer"),
                        toolOnlyStep(2, List.of(compaction, u1, a1, u2), "tc-1", "lookup")
                ))
                .build();
        assertNull(legacyToolOnlyFinalTurn.metadata().get("turnAssistantOutputs"));
        assertEquals("", EvalSetReport.extractFinalAssistantText(legacyToolOnlyFinalTurn));

        // Legacy cassette: Turn 2 had text on step 2 and a follow-up tool-only step 3 in the SAME turn.
        Message.AssistantMessage a2Step1 = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock("Working on second question"),
                        new ContentBlock.ToolCallBlock("tc-1", "lookup", "{}")),
                StopReason.TOOL_USE, new TokenUsage(10, 5, 0, 0), Map.of());
        RecordedStep step2 = new RecordedStep(
                2, Instant.now(), 10L, 2L, 8L,
                new RecordedRequest(MODEL, "sys", List.of(u1, a1, u2), List.of(),
                        null, null, null, null, null, null),
                new ChatResponse(a2Step1, StopReason.TOOL_USE, a2Step1.usage(), MODEL.id()), null, null);
        RecordedStep step3 = toolOnlyStep(
                3,
                List.of(u1, a1, u2, a2Step1, Message.ToolMessage.of(
                        ContentBlock.ToolResultBlock.text("tc-1", "lookup", "res", false))),
                "tc-2", "verify");
        TrajectoryCassette legacyMultiStepSameTurn = TrajectoryCassette.builder("legacy-2", "sess-legacy")
                .model(MODEL.id())
                .terminationReason(RunTerminationReason.MAX_STEPS)
                .steps(List.of(
                        textStep(1, List.of(u1), "First answer"),
                        step2,
                        step3
                ))
                .build();
        assertEquals("Working on second question", EvalSetReport.extractFinalAssistantText(legacyMultiStepSameTurn));
    }

    @Test
    void llmJudgeGraderUsesFinalTurnEmptyOutputInsteadOfPreviousTurnAnswer() {
        TrajectoryCassette turn1 = TrajectoryCassette.builder("j1", "sess-judge")
                .model(MODEL.id())
                .terminationReason(RunTerminationReason.COMPLETED)
                .steps(List.of(textStep(1, List.of(Message.UserMessage.of("Q1")), "Turn 1 answer")))
                .build();
        TrajectoryCassette turn2Empty = TrajectoryCassette.builder("j2", "sess-judge")
                .model(MODEL.id())
                .terminationReason(RunTerminationReason.QUOTA_EXCEEDED)
                .steps(List.of())
                .build();
        TrajectoryCassette merged = EvalSetRunner.mergeCassettes(List.of(turn1, turn2Empty));

        AtomicInteger judgeCalls = new AtomicInteger();
        List<String> capturedPayloads = new ArrayList<>();
        LlmClient judgeClient = LlmClient.of((req, sig, onEvent) -> {
            judgeCalls.incrementAndGet();
            capturedPayloads.add(req.messages().get(0).plainText());
            return new ChatResponse(
                    Message.AssistantMessage.text("{\"score\":0.0,\"passed\":false,\"reasoning\":\"Empty\",\"evidence\":[]}"),
                    StopReason.END_TURN,
                    new TokenUsage(20, 10, 0, 0),
                    MODEL.id());
        });

        // RESPONSE_EQUIVALENCE must fail closed without invoking the judge LLM
        GradeResult equiv = LlmJudgeGrader.responseEquivalence(judgeClient, MODEL, "Turn 1 answer").grade(merged);
        assertFalse(equiv.passed());
        assertEquals(0.0, equiv.score(), 1e-6);
        assertEquals(0, judgeCalls.get());

        // HALLUCINATION_CHECK must also fail closed without invoking the judge LLM
        GradeResult hallucination = LlmJudgeGrader.hallucinationCheck(judgeClient, MODEL).grade(merged);
        assertFalse(hallucination.passed());
        assertEquals(0, judgeCalls.get());

        // RUBRIC invokes the judge with the empty placeholder, never the previous turn's answer
        GradeResult rubric = LlmJudgeGrader.rubric(judgeClient, MODEL, "Must answer Q2").grade(merged);
        assertFalse(rubric.passed());
        assertEquals(1, judgeCalls.get());
        assertTrue(capturedPayloads.get(0).contains("(empty final assistant response)"));
        assertFalse(capturedPayloads.get(0).contains("Turn 1 answer"));
    }

    @Test
    void normalMultiTurnExtractsFinalTurnAnswerAcrossMergedImportedAndLegacyCassettes() {
        Message.UserMessage u1 = Message.UserMessage.of("Q1");
        Message.AssistantMessage a1 = Message.AssistantMessage.text("A1");
        Message.UserMessage u2 = Message.UserMessage.of("Q2");
        Message.AssistantMessage a2 = Message.AssistantMessage.text("A2 final");

        // Merged
        TrajectoryCassette merged = EvalSetRunner.mergeCassettes(List.of(
                TrajectoryCassette.builder("n1", "sess-normal")
                        .model(MODEL.id())
                        .steps(List.of(textStep(1, List.of(u1), "A1")))
                        .build(),
                TrajectoryCassette.builder("n2", "sess-normal")
                        .model(MODEL.id())
                        .steps(List.of(textStep(1, List.of(u1, a1, u2), "A2 final")))
                        .build()
        ));
        assertEquals("A2 final", EvalSetReport.extractFinalAssistantText(merged));

        // Imported from session branch
        Instant t0 = Instant.parse("2026-06-01T12:00:00Z");
        TrajectoryCassette imported = SessionTrajectoryImporter.fromBranch("sess-normal", MODEL.id(), List.of(
                new SessionEntry.MessageEntry("e1", null, t0, u1),
                new SessionEntry.MessageEntry("e2", "e1", t0.plusSeconds(1), a1),
                new SessionEntry.MessageEntry("e3", "e2", t0.plusSeconds(2), u2),
                new SessionEntry.MessageEntry("e4", "e3", t0.plusSeconds(3), a2)
        ));
        assertEquals(2, imported.metadata().get("turnCount"));
        assertEquals(List.of("A1", "A2 final"), imported.metadata().get("turnAssistantOutputs"));
        assertEquals("A2 final", EvalSetReport.extractFinalAssistantText(imported));

        // Legacy without turnAssistantOutputs
        TrajectoryCassette legacy = TrajectoryCassette.builder("n-legacy", "sess-normal")
                .model(MODEL.id())
                .steps(List.of(
                        textStep(1, List.of(u1), "A1"),
                        textStep(2, List.of(u1, a1, u2), "A2 final")
                ))
                .build();
        assertEquals("A2 final", EvalSetReport.extractFinalAssistantText(legacy));
    }
}
