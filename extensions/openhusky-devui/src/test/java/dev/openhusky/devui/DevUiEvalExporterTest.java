package dev.openhusky.devui;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.eval.EvalSet;
import dev.openhusky.eval.EvalSetLoader;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DevUiEvalExporterTest {

    @Test
    void exportEvalSetClearsPreviousTurnAnswerWhenFinalUserTurnHasNoAssistantAnswer() {
        Instant t0 = Instant.parse("2026-06-01T10:00:00Z");
        List<SessionEntry> branchWithoutFinalAnswer = List.of(
                new SessionEntry.MessageEntry("e1", null, t0, Message.UserMessage.of("First prompt")),
                new SessionEntry.MessageEntry("e2", "e1", t0.plusSeconds(1), Message.AssistantMessage.text("First answer")),
                new SessionEntry.MessageEntry("e3", "e2", t0.plusSeconds(2), Message.UserMessage.of("Second prompt without answer"))
        );

        DevUiDtos.ExportPayload payload = DevUiEvalExporter.exportEvalSet(
                "support", "sess-no-final-ans", "gpt-4.1", branchWithoutFinalAnswer);
        EvalSet exported = EvalSetLoader.fromJson(payload.content());
        assertEquals(1, exported.cases().size());
        assertEquals(2, exported.cases().get(0).turns().size());
        assertNull(exported.cases().get(0).expect().referenceAnswer(),
                "Final user turn with no assistant reply must export referenceAnswer == null");

        // Also verify tool-only final assistant message (no text) exports referenceAnswer == null
        Message.AssistantMessage toolOnly = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("tc-1", "lookup", "{}")),
                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
        List<SessionEntry> branchToolOnlyFinal = List.of(
                new SessionEntry.MessageEntry("e1", null, t0, Message.UserMessage.of("First prompt")),
                new SessionEntry.MessageEntry("e2", "e1", t0.plusSeconds(1), Message.AssistantMessage.text("First answer")),
                new SessionEntry.MessageEntry("e3", "e2", t0.plusSeconds(2), Message.UserMessage.of("Second prompt")),
                new SessionEntry.MessageEntry("e4", "e3", t0.plusSeconds(3), toolOnly)
        );

        DevUiDtos.ExportPayload toolOnlyPayload = DevUiEvalExporter.exportEvalSet(
                "support", "sess-tool-only", "gpt-4.1", branchToolOnlyFinal);
        EvalSet exportedToolOnly = EvalSetLoader.fromJson(toolOnlyPayload.content());
        assertNull(exportedToolOnly.cases().get(0).expect().referenceAnswer());
    }

    @Test
    void exportEvalSetPreservesFinalTurnAnswerAndIgnoresCompactionSummaries() {
        Instant t0 = Instant.parse("2026-06-01T10:00:00Z");
        List<SessionEntry> branch = List.of(
                new SessionEntry.MessageEntry("e1", null, t0, Message.UserMessage.of("Turn 1")),
                new SessionEntry.MessageEntry("e2", "e1", t0.plusSeconds(1), Message.AssistantMessage.text("Answer 1")),
                new SessionEntry.MessageEntry("e3", "e2", t0.plusSeconds(2), Message.UserMessage.of(
                        "<compacted_history>\nSummary\n</compacted_history>",
                        Map.of("compactionEntryId", "cmp-1"))),
                new SessionEntry.MessageEntry("e4", "e3", t0.plusSeconds(3), Message.UserMessage.of("Turn 2")),
                new SessionEntry.MessageEntry("e5", "e4", t0.plusSeconds(4), Message.AssistantMessage.text("Answer 2"))
        );

        DevUiDtos.ExportPayload payload = DevUiEvalExporter.exportEvalSet(
                "support", "sess-normal", "gpt-4.1", branch);
        EvalSet exported = EvalSetLoader.fromJson(payload.content());
        assertEquals(2, exported.cases().get(0).turns().size());
        assertEquals("Answer 2", exported.cases().get(0).expect().referenceAnswer());
    }
}
