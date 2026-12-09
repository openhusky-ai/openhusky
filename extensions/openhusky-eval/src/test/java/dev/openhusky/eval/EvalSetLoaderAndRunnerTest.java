package dev.openhusky.eval;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class EvalSetLoaderAndRunnerTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "gpt-4.1",
            "openai",
            ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000,
            4_096,
            ModelSpec.Capabilities.full(),
            ModelSpec.Pricing.ZERO
    );

    private static ObjectNode objectSchema() {
        ObjectNode node = ProviderConfig.sharedObjectMapper().createObjectNode();
        node.put("type", "object");
        return node;
    }

    @Test
    void jsonRoundTripAndFailFastValidationRejectsDuplicatesInvalidRegexAndPathTraversal(@TempDir Path tempDir) throws Exception {
        String validJson = """
                {
                  "schemaVersion": "openhusky-evalset-v1",
                  "name": "billing-suite",
                  "description": "Core billing regression",
                  "defaultTrials": 2,
                  "tags": ["billing"],
                  "cases": [
                    {
                      "id": "refund-1",
                      "turns": [
                        { "userPrompt": "Check order #1" }
                      ],
                      "expect": {
                        "expectedTools": [{ "toolName": "lookup_order" }],
                        "requiredRegexes": ["(?i)order"],
                        "expectedFinalState": {
                          "billing": { "status": "refunded", "staleFlag": null }
                        }
                      }
                    }
                  ]
                }
                """;

        EvalSet loaded = EvalSetLoader.fromJson(validJson);
        assertEquals("billing-suite", loaded.name());
        assertEquals(2, loaded.defaultTrials());
        assertEquals(1, loaded.cases().size());
        Map<String, Object> billingState = loaded.cases().get(0).expect().expectedFinalState().get("billing");
        assertTrue(billingState.containsKey("staleFlag"));
        assertNull(billingState.get("staleFlag"));

        Path outFile = tempDir.resolve("suite.json");
        EvalSetLoader.writeToPath(outFile, loaded);
        EvalSet reloaded = EvalSetLoader.fromPath(outFile);
        assertEquals(loaded, reloaded);
        String reSerialized = EvalSetLoader.toJson(reloaded);
        assertTrue(reSerialized.contains("\"staleFlag\" : null") || reSerialized.contains("\"staleFlag\":null"));

        // Resource loading
        EvalSet fromResource = EvalSetLoader.fromResource("eval/sample-evalset.json");
        assertEquals("sample-resource-suite", fromResource.name());

        // Duplicate ID rejection
        String dupJson = """
                {
                  "schemaVersion": "openhusky-evalset-v1",
                  "name": "dup",
                  "cases": [
                    { "id": "c1", "turns": [{ "userPrompt": "hi" }] },
                    { "id": "c1", "turns": [{ "userPrompt": "bye" }] }
                  ]
                }
                """;
        assertThrows(IllegalArgumentException.class, () -> EvalSetLoader.fromJson(dupJson));

        // Invalid regex rejection
        String badRegexJson = """
                {
                  "schemaVersion": "openhusky-evalset-v1",
                  "name": "bad-regex",
                  "cases": [
                    {
                      "id": "c1",
                      "turns": [{ "userPrompt": "hi" }],
                      "expect": { "requiredRegexes": ["[unclosed"] }
                    }
                  ]
                }
                """;
        assertThrows(IllegalArgumentException.class, () -> EvalSetLoader.fromJson(badRegexJson));

        // Path traversal rejection in runner
        Path secret = tempDir.resolve("secret.jsonl");
        Files.writeString(secret, "{}");
        Path baseDir = tempDir.resolve("suites");
        Files.createDirectories(baseDir);

        EvalSet traversalSet = EvalSetLoader.fromJson("""
                {
                  "schemaVersion": "openhusky-evalset-v1",
                  "name": "traversal",
                  "cases": [
                    {
                      "id": "escape-case",
                      "cassettePath": "../secret.jsonl",
                      "replayMode": "TOOL_REPLAY",
                      "turns": [{ "userPrompt": "hi" }]
                    }
                  ]
                }
                """);
        try (AgentRuntime rt = AgentRuntime.builder()
                .provider((req, sig, ev) -> new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "m"))
                .model(MODEL)
                .build()) {
            EvalSetRunner runner = EvalSetRunner.builder(rt).baseDir(baseDir).build();
            assertThrows(IllegalArgumentException.class, () -> runner.run(traversalSet));
        }
    }

    @Test
    void multiTurnExecutionWithStateSeedNullAbsenceCheckAndFullOfflineAndToolReplay(@TempDir Path tempDir) {
        AtomicInteger realToolInvocations = new AtomicInteger();
        AtomicInteger liveProviderResolutions = new AtomicInteger();

        AgentTool lookupTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("lookup_order", "Looks up order", objectSchema());
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                realToolInvocations.incrementAndGet();
                Map<String, Object> delta = new LinkedHashMap<>();
                delta.put("orderStatus", "FOUND");
                delta.put("tempFlag", null); // delete seeded tempFlag!
                return ToolResult.okWithState("Order ORD-1042: $50", "billing", delta);
            }
        };

        ToolProvider dynamicLiveProvider = ctx -> {
            liveProviderResolutions.incrementAndGet();
            return List.of();
        };

        LlmProvider scriptedAgent = new LlmProvider() {
            @Override
            public String id() { return "scripted-agent"; }

            @Override
            public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
                List<Message> msgs = request.messages();
                Message last = msgs.get(msgs.size() - 1);
                if (last instanceof Message.UserMessage um && um.plainText().contains("Check order")) {
                    Message.AssistantMessage callMsg = new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("tc-1", "lookup_order", "{\"orderId\":\"ORD-1042\"}")),
                            StopReason.TOOL_USE,
                            new TokenUsage(50, 20, 0, 0),
                            Map.of()
                    );
                    return new ChatResponse(callMsg, StopReason.TOOL_USE, callMsg.usage(), MODEL.id());
                }
                if (last instanceof Message.ToolMessage) {
                    TokenUsage u = new TokenUsage(60, 20, 0, 0);
                    Message.AssistantMessage ans = new Message.AssistantMessage(
                            List.of(new ContentBlock.TextBlock("Order ORD-1042 is $50 and ready.")),
                            StopReason.END_TURN, u, Map.of());
                    return new ChatResponse(ans, StopReason.END_TURN, u, MODEL.id());
                }
                TokenUsage u2 = new TokenUsage(40, 15, 0, 0);
                Message.AssistantMessage turn2Ans = new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock("Refund processed for ORD-1042.")),
                        StopReason.END_TURN, u2, Map.of());
                return new ChatResponse(turn2Ans, StopReason.END_TURN, u2, MODEL.id());
            }
        };

        InMemorySessionStore prodStore = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(scriptedAgent)
                .model(MODEL)
                .sessionStore(prodStore)
                .permissionPolicy(PermissionPolicy.failClosed().allow("lookup_order").build())
                .tool(lookupTool)
                .toolProvider(dynamicLiveProvider)
                .build()) {

            // First capture a real multi-turn cassette to disk to test TOOL_REPLAY and FULL_OFFLINE
            InMemoryTrajectorySink captureSink = new InMemoryTrajectorySink();
            AgentRuntime.Builder captureBuilder = runtime.toBuilder().sessionStore(new InMemorySessionStore());
            OpenHuskyEval.installRecorder(captureBuilder, captureSink);
            try (AgentRuntime capRt = captureBuilder.build()) {
                AgentSession s = capRt.openSession();
                s.prompt("Check order #ORD-1042");
                s.prompt("Confirm status");
            }
            TrajectoryCassette composite = EvalSetRunner.mergeCassettes(captureSink.cassettes());
            Path cassetteFile = tempDir.resolve("cassettes/order-flow.jsonl");
            TrajectoryCodec.writeAll(cassetteFile, List.of(composite));

            realToolInvocations.set(0);
            liveProviderResolutions.set(0);

            Map<String, Map<String, Object>> seed = Map.of("billing", Map.of("tempFlag", "stale"));
            Map<String, Object> expectedBilling = new LinkedHashMap<>();
            expectedBilling.put("orderStatus", "FOUND");
            expectedBilling.put("tempFlag", null);

            EvalExpectation expect = EvalExpectation.builder()
                    .toolMatchMode(ToolMatchMode.IN_ORDER)
                    .expectedTools(List.of(ExpectedToolCall.of("lookup_order", "{\"orderId\":\"ORD-1042\"}")))
                    .forbiddenTools(List.of("delete_account"))
                    .requiredSubstrings(List.of("refund", "ORD-1042"))
                    .forbiddenSubstrings(List.of("stacktrace"))
                    .caseInsensitiveSubstrings(true)
                    .requiredRegexes(List.of("(?i)refund\\s+processed"))
                    .expectedTerminationReason(RunTerminationReason.COMPLETED)
                    .maxSteps(5)
                    .maxTotalTokens(500)
                    .maxDurationMs(10_000L)
                    .expectedFinalState(Map.of("billing", expectedBilling))
                    .build();

            EvalSet suite = new EvalSet(
                    EvalSet.CURRENT_SCHEMA_VERSION,
                    "multi-turn-replay",
                    "Verifies replay isolation",
                    1,
                    List.of("replay"),
                    Map.of(),
                    List.of(
                            new EvalSetCase(
                                    "tool-replay-case",
                                    "Uses candidate LLM + replayed tools",
                                    List.of("tool-replay"),
                                    List.of(EvalTurn.of("Check order #ORD-1042", seed), EvalTurn.of("Confirm status")),
                                    expect,
                                    "cassettes/order-flow.jsonl",
                                    ReplayMode.TOOL_REPLAY,
                                    1,
                                    Map.of()
                            ),
                            new EvalSetCase(
                                    "full-offline-case",
                                    "Uses ReplayLlmProvider + replayed tools",
                                    List.of("offline"),
                                    List.of(EvalTurn.of("Check order #ORD-1042", seed), EvalTurn.of("Confirm status")),
                                    expect,
                                    "cassettes/order-flow.jsonl",
                                    ReplayMode.FULL_OFFLINE,
                                    1,
                                    Map.of()
                            )
                    )
            );

            EvalSetRunner runner = EvalSetRunner.builder(runtime)
                    .baseDir(tempDir)
                    .candidateLabel("v2")
                    .build();
            EvalSetReport report = runner.run(suite);

            assertEquals(2, report.cases().size());
            for (EvalSetCaseReport c : report.cases()) {
                assertTrue(c.passPowerK(), () -> c.caseId() + " failed: " + c.trialSummaries());
            }
            assertEquals(1.0, report.summary().overallPassPowerKRate(), 1e-6);
            assertEquals(0, realToolInvocations.get(), "Real AgentTool.execute() MUST NOT be called during replay");
            assertEquals(0, liveProviderResolutions.get(), "Live ToolProvider MUST be cleared during replay");
            assertTrue(prodStore.list(dev.openhusky.session.SessionQuery.builder().build()).isEmpty(),
                    "Production SessionStore must remain untouched");
        }
    }

    @Test
    void failClosedMissingJudgeGuardAndReportRoundTripAndEvalSetDiff() {
        TokenUsage simpleUsage = new TokenUsage(10, 5, 0, 0);
        LlmProvider simpleLlm = (req, sig, ev) -> new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("Done cleanly.")), StopReason.END_TURN, simpleUsage, Map.of()),
                StopReason.END_TURN, simpleUsage, MODEL.id());

        EvalSet setWithJudge = new EvalSet(
                EvalSet.CURRENT_SCHEMA_VERSION,
                "judge-guard",
                "",
                1,
                List.of(),
                Map.of(),
                List.of(new EvalSetCase(
                        "c-judge",
                        "",
                        List.of(),
                        List.of(EvalTurn.of("Hi")),
                        EvalExpectation.builder().rubric("Be polite").requiredSubstrings(List.of("Done")).build(),
                        null,
                        ReplayMode.LIVE,
                        1,
                        Map.of()
                ))
        );

        try (AgentRuntime rt = AgentRuntime.builder().provider(simpleLlm).model(MODEL).build()) {
            // Default skipLlmJudge=false must fail closed
            EvalSetRunner strictRunner = EvalSetRunner.builder(rt).build();
            IllegalStateException ex = assertThrows(IllegalStateException.class, () -> strictRunner.run(setWithJudge));
            assertTrue(ex.getMessage().contains("c-judge"));

            // Explicit skipLlmJudge(true) runs deterministic checks and flags metadata
            EvalSetReport skippedReport = EvalSetRunner.builder(rt).skipLlmJudge(true).build().run(setWithJudge);
            assertEquals(Boolean.TRUE, skippedReport.metadata().get("llmJudgeSkipped"));
            assertEquals(1.0, skippedReport.summary().overallPassPowerKRate(), 1e-6);

            // Report JSON round-trip
            String json = skippedReport.toJson();
            EvalSetReport parsed = EvalSetReport.fromJson(json);
            assertEquals(skippedReport.evalSetName(), parsed.evalSetName());
            assertEquals(skippedReport.summary().totalCases(), parsed.summary().totalCases());
        }

        // Diff classification test: REGRESSION, IMPROVEMENT, UNCHANGED_PASS, UNCHANGED_FAIL, ADDED, REMOVED
        EvalSetReport baseline = new EvalSetReport(
                EvalSetReport.CURRENT_SCHEMA_VERSION, "suite", "baseline", "m1", Instant.now(),
                new EvalSetSummary(5, 3, 2, 0.6, 0.4, 0.6, 100L, 200L, 500L, 50, 50, 100, 20),
                List.of(
                        caseReport("c-reg", true, true, 1.0, 100L, 20),
                        caseReport("c-imp", false, false, 0.2, 120L, 20),
                        caseReport("c-pass", true, true, 0.9, 80L, 20),
                        caseReport("c-fail", false, false, 0.1, 150L, 20),
                        caseReport("c-removed", true, true, 1.0, 50L, 20)
                ),
                Map.of()
        );
        EvalSetReport candidate = new EvalSetReport(
                EvalSetReport.CURRENT_SCHEMA_VERSION, "suite", "candidate", "m2", Instant.now(),
                new EvalSetSummary(5, 4, 3, 0.8, 0.6, 0.7, 90L, 180L, 450L, 45, 45, 90, 30),
                List.of(
                        caseReport("c-reg", false, false, 0.3, 110L, 25),
                        caseReport("c-imp", true, true, 0.95, 90L, 18),
                        caseReport("c-pass", true, true, 0.95, 70L, 15),
                        caseReport("c-fail", false, false, 0.2, 140L, 22),
                        caseReport("c-added", true, true, 1.0, 40L, 10)
                ),
                Map.of()
        );

        EvalSetDiff diff = EvalSetDiff.compute(baseline, candidate);
        assertTrue(diff.hasRegressions());
        assertEquals(List.of("c-reg"), diff.regressions().stream().map(EvalSetDiff.CaseDiff::caseId).toList());
        assertEquals(List.of("c-imp"), diff.improvements().stream().map(EvalSetDiff.CaseDiff::caseId).toList());
        assertEquals(List.of("c-pass"), diff.unchangedPass().stream().map(EvalSetDiff.CaseDiff::caseId).toList());
        assertEquals(List.of("c-fail"), diff.unchangedFail().stream().map(EvalSetDiff.CaseDiff::caseId).toList());
        assertEquals(List.of("c-added"), diff.added().stream().map(EvalSetDiff.CaseDiff::caseId).toList());
        assertEquals(List.of("c-removed"), diff.removed().stream().map(EvalSetDiff.CaseDiff::caseId).toList());
        assertEquals(-10L, diff.latencyP50DeltaMs());
        assertEquals(-20L, diff.latencyP95DeltaMs());
    }

    private static EvalSetCaseReport caseReport(
            String id, boolean passAtK, boolean passPowerK, double score, long durMs, int tokens
    ) {
        return new EvalSetCaseReport(
                id, "", List.of(), 1, passPowerK ? 1 : 0, passAtK, passPowerK,
                passPowerK ? 1.0 : 0.0, score, durMs, tokens, 0,
                List.of(new EvalSetTrialSummary(
                        1, passPowerK, score, passPowerK ? "OK" : "Failed", Map.of(),
                        durMs, 1, tokens, 0, "COMPLETED", "Reply for " + id,
                        List.of("tool_a({})"), List.of(), null
                ))
        );
    }
}
