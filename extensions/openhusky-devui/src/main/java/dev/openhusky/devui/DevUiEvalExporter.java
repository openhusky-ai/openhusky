package dev.openhusky.devui;

import dev.openhusky.ai.model.Message;
import dev.openhusky.eval.EvalExpectation;
import dev.openhusky.eval.EvalSet;
import dev.openhusky.eval.EvalSetCase;
import dev.openhusky.eval.EvalSetLoader;
import dev.openhusky.eval.EvalTurn;
import dev.openhusky.eval.ExpectedToolCall;
import dev.openhusky.eval.RecordedToolCall;
import dev.openhusky.eval.ReplayMode;
import dev.openhusky.eval.SessionTrajectoryImporter;
import dev.openhusky.eval.ToolMatchMode;
import dev.openhusky.eval.TrajectoryCassette;
import dev.openhusky.eval.TrajectoryCodec;
import dev.openhusky.session.SessionEntry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Package-private helper isolating all {@code dev.openhusky.eval.*} imports so {@code openhusky-devui}
 * degrades cleanly with HTTP 501 when {@code openhusky-eval} is absent from the runtime classpath.
 */
final class DevUiEvalExporter {

    private DevUiEvalExporter() {}

    static DevUiDtos.ExportPayload exportCassette(String sessionId, String modelId, List<SessionEntry> branch) {
        TrajectoryCassette cassette = SessionTrajectoryImporter.fromBranch(sessionId, modelId, branch);
        String jsonl = TrajectoryCodec.encode(cassette) + "\n";
        String safeId = sanitizeFilename(sessionId);
        return new DevUiDtos.ExportPayload(
                safeId + "-cassette.jsonl",
                "application/x-ndjson; charset=utf-8",
                jsonl
        );
    }

    static DevUiDtos.ExportPayload exportEvalSet(
            String agentName,
            String sessionId,
            String modelId,
            List<SessionEntry> branch
    ) {
        TrajectoryCassette cassette = SessionTrajectoryImporter.fromBranch(sessionId, modelId, branch);

        List<EvalTurn> turns = new ArrayList<>();
        String finalAssistantAnswer = "";
        for (SessionEntry entry : branch) {
            if (entry instanceof SessionEntry.MessageEntry me) {
                if (me.message() instanceof Message.UserMessage um) {
                    if (um.metadata() != null && um.metadata().containsKey("compactionEntryId")) {
                        continue;
                    }
                    String text = um.plainText();
                    if (text != null && text.trim().startsWith("<compacted_history>")) {
                        continue;
                    }
                    finalAssistantAnswer = "";
                    if (text != null && !text.isBlank()) {
                        turns.add(EvalTurn.of(text));
                    }
                } else if (me.message() instanceof Message.AssistantMessage am) {
                    String text = am.plainText();
                    if (text != null && !text.isBlank()) {
                        finalAssistantAnswer = text;
                    }
                }
            }
        }
        if (turns.isEmpty()) {
            turns.add(EvalTurn.of("(session prompt)"));
        }

        List<ExpectedToolCall> expectedTools = new ArrayList<>();
        for (RecordedToolCall call : cassette.toolCalls()) {
            String args = call.effectiveArgumentsJson() != null
                    ? call.effectiveArgumentsJson()
                    : call.rawArgumentsJson();
            expectedTools.add(ExpectedToolCall.of(call.toolName(), args));
        }

        EvalExpectation expectation = EvalExpectation.builder()
                .toolMatchMode(ToolMatchMode.IN_ORDER)
                .expectedTools(expectedTools)
                .expectedFinalState(cassette.finalState())
                .referenceAnswer(finalAssistantAnswer.isBlank() ? null : finalAssistantAnswer)
                .build();

        String safeId = sanitizeFilename(sessionId);
        EvalSetCase evalCase = new EvalSetCase(
                safeId,
                "Exported from OpenHusky DevUI session '" + sessionId + "' (agent=" + agentName + ")",
                List.of("devui-export", agentName),
                turns,
                expectation,
                "cassettes/" + safeId + "-cassette.jsonl",
                ReplayMode.LIVE,
                1,
                Map.of("sourceSessionId", sessionId, "sourceAgent", agentName)
        );

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("exportedFrom", "openhusky-devui");
        meta.put("sourceSessionId", sessionId);
        meta.put("sourceAgent", agentName);

        EvalSet evalSet = new EvalSet(
                EvalSet.CURRENT_SCHEMA_VERSION,
                safeId + "-evalset",
                "Regression suite exported from DevUI session " + sessionId,
                1,
                List.of("devui-export"),
                meta,
                List.of(evalCase)
        );

        String json = EvalSetLoader.toJson(evalSet);
        return new DevUiDtos.ExportPayload(
                safeId + "-evalset.json",
                "application/json; charset=utf-8",
                json
        );
    }

    private static String sanitizeFilename(String raw) {
        if (raw == null || raw.isBlank()) {
            return "session";
        }
        return raw.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
