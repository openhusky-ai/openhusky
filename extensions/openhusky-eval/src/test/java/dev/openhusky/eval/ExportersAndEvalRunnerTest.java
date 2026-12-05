package dev.openhusky.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ExportersAndEvalRunnerTest {

    private static final ObjectMapper MAPPER = TrajectoryCodec.mapper();
    private static final ModelSpec MODEL = new ModelSpec(
            "gpt-4.1",
            "openai",
            ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000,
            8_192,
            ModelSpec.Capabilities.full(),
            ModelSpec.Pricing.ZERO
    );

    @Test
    void exportsValidAtifV12JsonWithToolObservationsMetricsAndTraceCorrelation(@TempDir Path tempDir) throws Exception {
        TrajectoryCassette cassette = sampleCompactedCassette();

        AtifTrajectoryExporter exporter = new AtifTrajectoryExporter("0.4.1");
        Path outFile = tempDir.resolve("atif/trace-1.json");
        exporter.writeToFile(cassette, outFile);
        assertTrue(Files.exists(outFile));

        JsonNode root = MAPPER.readTree(Files.readString(outFile));
        assertEquals("ATIF-v1.2", root.get("schema_version").asText());
        assertEquals("sess-export-1", root.get("session_id").asText());
        assertEquals("support-bot", root.get("agent").get("name").asText());
        assertEquals("0.4.1", root.get("agent").get("version").asText());
        assertEquals("gpt-4.1", root.get("agent").get("model_name").asText());

        JsonNode steps = root.get("steps");
        assertTrue(steps.isArray() && steps.size() >= 4);

        // Locate agent step 1 with tool_calls + observation.results[].source_call_id
        JsonNode firstAgentStep = null;
        for (JsonNode s : steps) {
            if ("agent".equals(s.get("source").asText()) && s.has("tool_calls")) {
                firstAgentStep = s;
                break;
            }
        }
        assertNotNull(firstAgentStep);
        assertEquals("Need to look up order and check policy.", firstAgentStep.get("reasoning_content").asText());
        assertEquals("tc-1", firstAgentStep.get("tool_calls").get(0).get("id").asText());
        assertEquals("lookup_order", firstAgentStep.get("tool_calls").get(0).get("function_name").asText());
        assertEquals("tc-1", firstAgentStep.get("observation").get("results").get(0).get("source_call_id").asText());
        assertEquals(120, firstAgentStep.get("metrics").get("prompt_tokens").asInt());
        assertEquals(25, firstAgentStep.get("metrics").get("completion_tokens").asInt());
        assertEquals(20, firstAgentStep.get("metrics").get("cached_tokens").asInt());

        // Final metrics & extra correlation fields
        assertEquals(270, root.get("final_metrics").get("total_prompt_tokens").asInt());
        assertEquals(45, root.get("final_metrics").get("total_completion_tokens").asInt());
        assertEquals(60, root.get("final_metrics").get("total_cached_tokens").asInt());

        JsonNode extra = root.get("extra");
        assertEquals("run-export-1", extra.get("openhusky_run_id").asText());
        assertEquals("trace-abc", extra.get("trace_id").asText());
        assertEquals("span-123", extra.get("span_id").asText());
        assertEquals("COMPLETED", extra.get("termination_reason").asText());
        assertTrue(extra.has("state_delta"));
        assertTrue(extra.get("state_delta").get("order").has("expired_note"));
        assertTrue(extra.get("state_delta").get("order").get("expired_note").isNull());
    }

    @Test
    void exportsOpenAiJsonlInFinalTurnAndPerStepModesPreservingCompactionBoundary(@TempDir Path tempDir) throws Exception {
        TrajectoryCassette cassette = sampleCompactedCassette();
        OpenAiJsonlTrajectoryExporter exporter = new OpenAiJsonlTrajectoryExporter();

        // 1. FINAL_TURN emits 1 line containing final compacted view + final assistant reply
        List<String> finalTurnLines = exporter.toJsonlLines(cassette, OpenAiJsonlTrajectoryExporter.ExportMode.FINAL_TURN);
        assertEquals(1, finalTurnLines.size());
        JsonNode finalRec = MAPPER.readTree(finalTurnLines.get(0));
        assertEquals("FINAL_TURN", finalRec.get("metadata").get("export_mode").asText());
        assertEquals("system", finalRec.get("messages").get(0).get("role").asText());
        assertEquals("lookup_order", finalRec.get("tools").get(0).get("function").get("name").asText());
        // Step 2 had compacted history prefix
        assertTrue(finalRec.get("messages").get(1).get("content").asText().contains("<compacted_history>"));

        // 2. PER_STEP emits 2 lines: step 1 has pre-compaction messages, step 2 has post-compaction messages
        Path perStepFile = tempDir.resolve("sft/rollout.jsonl");
        exporter.writeJsonl(List.of(cassette), OpenAiJsonlTrajectoryExporter.ExportMode.PER_STEP, perStepFile);
        List<String> perStepLines = Files.readAllLines(perStepFile);
        assertEquals(2, perStepLines.size());

        JsonNode step1Rec = MAPPER.readTree(perStepLines.get(0));
        assertEquals(1, step1Rec.get("metadata").get("step_index").asInt());
        assertEquals("Where is order #99?", step1Rec.get("messages").get(1).get("content").asText());
        assertEquals("assistant", step1Rec.get("messages").get(2).get("role").asText());
        assertEquals("lookup_order",
                step1Rec.get("messages").get(2).get("tool_calls").get(0).get("function").get("name").asText());

        JsonNode step2Rec = MAPPER.readTree(perStepLines.get(1));
        assertEquals(2, step2Rec.get("metadata").get("step_index").asInt());
        assertTrue(step2Rec.get("messages").get(1).get("content").asText().contains("<compacted_history>"));
        assertEquals("tool", step2Rec.get("messages").get(2).get("role").asText());
        assertEquals("tc-1", step2Rec.get("messages").get(2).get("tool_call_id").asText());
        assertEquals("tool", step2Rec.get("messages").get(3).get("role").asText());
        assertEquals("tc-2", step2Rec.get("messages").get(3).get("tool_call_id").asText());
        assertEquals("Order #99 is delivered.", step2Rec.get("messages").get(4).get("content").asText());
    }

    @Test
    void validatesDeterministicAssertionsAndEvalRunnerPassAtKAndPassPowerK() {
        TrajectoryCassette cassette = sampleCompactedCassette();

        // EXACT, IN_ORDER, ANY_ORDER with ignored volatile field
        TrajectoryAssertions.assertToolTrajectory(
                cassette,
                ToolMatchMode.EXACT,
                ExpectedToolCall.of("lookup_order", "{\"orderId\":99}", "timestamp"),
                ExpectedToolCall.of("check_policy", "{\"tier\":\"vip\"}")
        );
        TrajectoryAssertions.assertToolTrajectory(
                cassette,
                ToolMatchMode.IN_ORDER,
                ExpectedToolCall.of("check_policy")
        );
        TrajectoryAssertions.assertToolTrajectory(
                cassette,
                ToolMatchMode.ANY_ORDER,
                ExpectedToolCall.of("check_policy", "{\"tier\":\"vip\"}"),
                ExpectedToolCall.of("lookup_order", "{\"orderId\":99}", "timestamp")
        );
        TrajectoryAssertions.assertNeverCalled(cassette, "delete_database", "issue_refund");
        TrajectoryAssertions.assertTerminationReason(cassette, RunTerminationReason.COMPLETED);
        TrajectoryAssertions.assertMaxSteps(cassette, 2);
        TrajectoryAssertions.assertMaxTotalTokens(cassette, 400);
        TrajectoryAssertions.assertFinalStateContains(cassette, "order", "status", "DELIVERED");

        // Verify negative assertion cases throw AssertionError
        assertThrows(AssertionError.class, () ->
                TrajectoryAssertions.assertNeverCalled(cassette, "lookup_order"));
        assertThrows(AssertionError.class, () ->
                TrajectoryAssertions.assertToolTrajectory(cassette, ToolMatchMode.EXACT,
                        ExpectedToolCall.of("check_policy"), ExpectedToolCall.of("lookup_order")));
        assertThrows(AssertionError.class, () ->
                TrajectoryAssertions.assertMaxSteps(cassette, 1));

        // EvalRunner pass@k vs pass^k calculation
        TrajectoryGrader grader = TrajectoryGrader.fromAssertion(c -> {
            TrajectoryAssertions.assertTerminationReason(c, RunTerminationReason.COMPLETED);
            TrajectoryAssertions.assertNeverCalled(c, "issue_refund");
        });

        // Case 1: passes 2 out of 3 trials -> pass@3 = true, pass^3 = false
        EvalCase flakyCase = EvalCase.of("flaky-case", trial -> {
            if (trial == 2) {
                return cassette.toBuilder().terminationReason(RunTerminationReason.NO_PROGRESS).build();
            }
            return cassette;
        }, grader);

        // Case 2: passes 3 out of 3 trials -> pass@3 = true, pass^3 = true
        EvalCase stableCase = EvalCase.of("stable-case", () -> cassette, grader);

        // Case 3: passes 0 out of 3 trials -> pass@3 = false, pass^3 = false
        EvalCase failingCase = EvalCase.of("failing-case",
                () -> cassette.toBuilder().terminationReason(RunTerminationReason.ERROR).build(), grader);

        EvalSuiteReport report = EvalRunner.sequential().runSuite(List.of(flakyCase, stableCase, failingCase), 3);
        assertEquals(3, report.cases().size());

        EvalCaseReport flakyReport = report.cases().get(0);
        assertEquals(3, flakyReport.trials());
        assertEquals(2, flakyReport.passedTrials());
        assertTrue(flakyReport.passAtK());
        assertFalse(flakyReport.passPowerK());
        assertEquals(2.0 / 3.0, flakyReport.passRate(), 1e-6);

        EvalCaseReport stableReport = report.cases().get(1);
        assertTrue(stableReport.passAtK());
        assertTrue(stableReport.passPowerK());
        assertEquals(1.0, stableReport.passRate(), 1e-6);

        EvalCaseReport failingReport = report.cases().get(2);
        assertFalse(failingReport.passAtK());
        assertFalse(failingReport.passPowerK());
        assertEquals(0.0, failingReport.passRate(), 1e-6);

        assertEquals(2.0 / 3.0, report.overallPassAtKRate(), 1e-6);
        assertEquals(1.0 / 3.0, report.overallPassPowerKRate(), 1e-6);
        assertFalse(report.allPassedPowerK());

        // Also verify parallel trial execution via HuskyExecutors
        EvalCaseReport parallelReport = EvalRunner.parallel().run(stableCase, 4);
        assertEquals(4, parallelReport.passedTrials());
        assertTrue(parallelReport.passPowerK());
    }

    private static TrajectoryCassette sampleCompactedCassette() {
        Instant t0 = Instant.parse("2026-06-01T10:00:00Z");
        ToolSpec lookupSpec = new ToolSpec("lookup_order", "Look up an order",
                JsonNodeFactory.instance.objectNode().put("type", "object"));
        ToolSpec policySpec = new ToolSpec("check_policy", "Check tier policy",
                JsonNodeFactory.instance.objectNode().put("type", "object"));

        ContentBlock.ToolCallBlock call1 = new ContentBlock.ToolCallBlock(
                "tc-1", "lookup_order", "{\"orderId\":99,\"timestamp\":1710000000}");
        ContentBlock.ToolCallBlock call2 = new ContentBlock.ToolCallBlock(
                "tc-2", "check_policy", "{\"tier\":\"vip\"}");

        RecordedRequest req1 = new RecordedRequest(
                MODEL,
                "You are a support agent.",
                List.of(Message.UserMessage.of("Where is order #99?")),
                List.of(lookupSpec, policySpec),
                0.0,
                1024,
                null,
                null,
                null,
                null
        );
        ChatResponse resp1 = new ChatResponse(
                new Message.AssistantMessage(
                        List.of(
                                ContentBlock.ThinkingBlock.of("Need to look up order and check policy."),
                                call1,
                                call2
                        ),
                        StopReason.TOOL_USE, new TokenUsage(100, 25, 20, 0), Map.of()),
                StopReason.TOOL_USE,
                new TokenUsage(100, 25, 20, 0),
                MODEL.id()
        );

        // Simulate post-compaction step 2 where earlier history was compacted into <compacted_history>
        RecordedRequest req2 = new RecordedRequest(
                MODEL,
                "You are a support agent.",
                List.of(
                        Message.UserMessage.of("<compacted_history>\nUser asked about order #99.\n</compacted_history>"),
                        Message.ToolMessage.of(
                                ContentBlock.ToolResultBlock.text("tc-1", "lookup_order", "DELIVERED", false),
                                ContentBlock.ToolResultBlock.text("tc-2", "check_policy", "VIP eligible", false)
                        )
                ),
                List.of(lookupSpec, policySpec),
                0.0,
                1024,
                null,
                null,
                null,
                null
        );
        ChatResponse resp2 = new ChatResponse(
                Message.AssistantMessage.text("Order #99 is delivered."),
                StopReason.END_TURN,
                new TokenUsage(110, 20, 40, 0),
                MODEL.id()
        );

        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("status", "DELIVERED");
        delta.put("expired_note", null);

        RecordedToolCall rtc1 = new RecordedToolCall(
                1, "tc-1", "lookup_order",
                call1.argumentsJson(), CanonicalJson.canonicalize(call1.argumentsJson()),
                null, ApprovalOutcome.AUTO_ALLOWED, 0L, 12L, true,
                ToolResult.okWithState("DELIVERED", "order", delta), null, null
        );
        RecordedToolCall rtc2 = new RecordedToolCall(
                1, "tc-2", "check_policy",
                call2.argumentsJson(), CanonicalJson.canonicalize(call2.argumentsJson()),
                null, ApprovalOutcome.AUTO_ALLOWED, 0L, 8L, true,
                ToolResult.ok("VIP eligible"), null, null
        );

        return TrajectoryCassette.builder("traj-export-1", "sess-export-1")
                .runId("run-export-1")
                .traceContext(new TraceContext("trace-abc", "span-123", true))
                .agentName("support-bot")
                .model(MODEL.id())
                .startedAt(t0)
                .finishedAt(t0.plusMillis(450))
                .durationMs(450)
                .terminationReason(RunTerminationReason.COMPLETED)
                .stopReason(StopReason.END_TURN)
                .totalUsage(new TokenUsage(210, 45, 60, 0))
                .steps(List.of(
                        new RecordedStep(1, t0, 200, 40, 160, req1, resp1, null, null),
                        new RecordedStep(2, t0.plusMillis(220), 210, 35, 175, req2, resp2, null, null)
                ))
                .toolCalls(List.of(rtc1, rtc2))
                .finalState(Map.of("order", Map.of("status", "DELIVERED")))
                .build();
    }
}
