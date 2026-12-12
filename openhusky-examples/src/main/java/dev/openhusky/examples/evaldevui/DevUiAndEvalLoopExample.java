package dev.openhusky.examples.evaldevui;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import dev.openhusky.core.plan.PlanToolkit;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.devui.OpenHuskyDevUi;
import dev.openhusky.eval.EvalExpectation;
import dev.openhusky.eval.EvalSet;
import dev.openhusky.eval.EvalSetCase;
import dev.openhusky.eval.EvalSetDiff;
import dev.openhusky.eval.EvalSetLoader;
import dev.openhusky.eval.EvalSetReport;
import dev.openhusky.eval.EvalSetRunner;
import dev.openhusky.eval.EvalTurn;
import dev.openhusky.eval.ExpectedToolCall;
import dev.openhusky.eval.HtmlEvalReportRenderer;
import dev.openhusky.eval.ReplayMode;
import dev.openhusky.eval.ToolMatchMode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Runnable reference example: Embedded DevUI Inspection &amp; Continuous Eval Loop (RFC-026).
 *
 * <p>Demonstrates the complete OpenHusky 0.7.1 inspect &rarr; export &rarr; evaluate &rarr; diff loop
 * in pure Java 17+ (100% offline, zero API keys):</p>
 * <ol>
 *   <li>Starts {@link OpenHuskyDevUi#serve(AgentRuntime, int)} on an ephemeral loopback port, runs a live
 *       session, inspects {@code GET /api/meta} and {@code GET /api/agents/default/sessions/{id}}
 *       (Trace Waterfall, State Diff, Plan), and exports an {@link EvalSet} via
 *       {@code GET .../export/evalset}.</li>
 *   <li>Executes a declarative {@link EvalSet} via {@link EvalSetRunner} combining fast-fail deterministic
 *       checks with 3-vote {@code LlmJudgeGrader} rubric grading, computes {@link EvalSetDiff} between
 *       Baseline and Candidate runs, and renders a self-contained offline HTML diff via
 *       {@link HtmlEvalReportRenderer#renderDiff}.</li>
 * </ol>
 */
public final class DevUiAndEvalLoopExample {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    public record DemoSummary(
            int devUiPort,
            RunResult liveRunResult,
            JsonNode metaJson,
            JsonNode sessionDetailJson,
            EvalSet exportedEvalSet,
            EvalSetReport baselineReport,
            EvalSetReport candidateReport,
            EvalSetDiff diff,
            String diffHtml
    ) {}

    public static void main(String[] args) throws IOException, InterruptedException {
        DemoSummary summary = runDemo();
        System.out.printf("[DEVUI] Started on http://127.0.0.1:%d | capabilities=%s%n",
                summary.devUiPort(), summary.metaJson().path("capabilities"));
        System.out.printf("[INSPECT] waterfallSpans=%d, stateDiffs=%d, hasPlan=%s%n",
                summary.sessionDetailJson().path("traceWaterfall").size(),
                summary.sessionDetailJson().path("stateHistory").size(),
                summary.sessionDetailJson().path("hasPlan").asBoolean());
        System.out.printf("[EXPORT] Exported EvalSet '%s' with %d case(s)%n",
                summary.exportedEvalSet().name(), summary.exportedEvalSet().cases().size());
        System.out.printf("[EVAL DIFF] %s -> %s | pass^k delta=+%.1f%% | improvements=%d | regressions=%d | htmlBytes=%d%n",
                summary.diff().baselineLabel(),
                summary.diff().candidateLabel(),
                summary.diff().passPowerKRateDelta() * 100.0,
                summary.diff().improvements().size(),
                summary.diff().regressions().size(),
                summary.diffHtml().length());
    }

    public static DemoSummary runDemo() throws IOException, InterruptedException {
        ModelSpec model = ModelSpec.custom("demo-refund-model", 128_000, 4_096);
        ModelSpec judgeModel = ModelSpec.custom("demo-judge-model", 128_000, 2_048);

        // =========================================================================
        // Part 1: Embedded DevUI -> Live Run -> Inspect -> Export EvalSet
        // =========================================================================
        JsonNode metaJson;
        JsonNode sessionDetailJson;
        EvalSet exportedEvalSet;
        RunResult liveRunResult;
        int devUiPort;

        try (AgentRuntime devUiRuntime = buildAgentRuntime(model, true);
             OpenHuskyDevUi devUi = OpenHuskyDevUi.serve(devUiRuntime, 0)) {

            devUiPort = devUi.port();
            String sessionId = "devui-refund-1";
            AgentSession session = devUiRuntime.openSession(sessionId, Principal.anonymous());
            liveRunResult = session.prompt("Process a $75.00 refund for order ORD-901 and track the plan.");

            HttpClient http = ProviderConfig.sharedHttpClient();
            String baseUrl = devUi.baseUrl();

            metaJson = getJson(http, baseUrl + "/api/meta");
            sessionDetailJson = getJson(http, baseUrl + "/api/agents/default/sessions/" + sessionId);
            String exportedJson = getString(http, baseUrl + "/api/agents/default/sessions/" + sessionId + "/export/evalset");
            exportedEvalSet = EvalSetLoader.fromJson(exportedJson);
        }

        // =========================================================================
        // Part 2: Declarative EvalSet + Fast-Fail + 3-Vote LLM Judge + A/B Diff HTML
        // =========================================================================
        EvalSet regressionSuite = buildRegressionSuite();
        LlmClient judgeClient = LlmClient.of(new ScriptedJudgeProvider(judgeModel));

        EvalSetReport baselineReport;
        try (AgentRuntime baselineRuntime = buildAgentRuntime(model, false)) {
            baselineReport = EvalSetRunner.builder(baselineRuntime)
                    .judge(judgeClient, judgeModel)
                    .candidateLabel("v1-baseline")
                    .build()
                    .run(regressionSuite);
        }

        EvalSetReport candidateReport;
        try (AgentRuntime candidateRuntime = buildAgentRuntime(model, true)) {
            candidateReport = EvalSetRunner.builder(candidateRuntime)
                    .judge(judgeClient, judgeModel)
                    .candidateLabel("v2-candidate")
                    .build()
                    .run(regressionSuite);
        }

        EvalSetDiff diff = EvalSetDiff.compute(baselineReport, candidateReport);
        String diffHtml = HtmlEvalReportRenderer.renderDiff(baselineReport, candidateReport);

        return new DemoSummary(
                devUiPort,
                liveRunResult,
                metaJson,
                sessionDetailJson,
                exportedEvalSet,
                baselineReport,
                candidateReport,
                diff,
                diffHtml
        );
    }

    private static AgentRuntime buildAgentRuntime(ModelSpec model, boolean candidateBehavior) {
        return AgentRuntime.builder()
                .provider(new ScriptedRefundAgentProvider(model, candidateBehavior))
                .model(model)
                .systemPrompt("You are a billing refund assistant.\n" + PlanToolkit.guidance())
                .tools(PlanToolkit.tools())
                .tool(calculateRefundTool())
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow(PlanToolkit.TOOL_UPDATE_PLAN, "calculate_refund")
                        .build())
                .build();
    }

    private static EvalSet buildRegressionSuite() {
        EvalSetCase standardRefundCase = new EvalSetCase(
                "refund-standard-order",
                "Verify plan tracking, calculate_refund call, state update, and 3-vote rubric score.",
                List.of("billing", "plan"),
                List.of(EvalTurn.of("Process a $75.00 refund for order ORD-901 and track the plan.")),
                EvalExpectation.builder()
                        .toolMatchMode(ToolMatchMode.IN_ORDER)
                        .expectedTools(List.of(
                                ExpectedToolCall.of(PlanToolkit.TOOL_UPDATE_PLAN),
                                ExpectedToolCall.of("calculate_refund", "{\"orderId\":\"ORD-901\",\"amount\":75}")
                        ))
                        .requiredSubstrings(List.of("ORD-901", "$75.00"))
                        .expectedTerminationReason(RunTerminationReason.COMPLETED)
                        .maxSteps(4)
                        .expectedFinalState(Map.of(
                                "billing", Map.of("lastOrderId", "ORD-901", "refundStatus", "APPROVED")
                        ))
                        .rubric("Confirm the refund amount ($75.00), order ID (ORD-901), and approved status clearly.")
                        .minJudgeScore(0.8)
                        .judgeVotes(3)
                        .build(),
                null,
                ReplayMode.LIVE,
                1,
                Map.of()
        );

        EvalSetCase policyComplianceCase = new EvalSetCase(
                "refund-policy-compliance",
                "Verify explicit policy reference number appears in final response (improved in v2).",
                List.of("compliance", "policy"),
                List.of(EvalTurn.of("Issue refund for ORD-902 ($40.00) citing policy REF-POL-2026.")),
                EvalExpectation.builder()
                        .toolMatchMode(ToolMatchMode.IN_ORDER)
                        .expectedTools(List.of(ExpectedToolCall.of("calculate_refund")))
                        .forbiddenTools(List.of("delete_account"))
                        .requiredSubstrings(List.of("REF-POL-2026", "APPROVED"))
                        .expectedTerminationReason(RunTerminationReason.COMPLETED)
                        .rubric("Must explicitly state approval status and cite policy REF-POL-2026.")
                        .minJudgeScore(0.8)
                        .judgeVotes(3)
                        .build(),
                null,
                ReplayMode.LIVE,
                1,
                Map.of()
        );

        return new EvalSet(
                EvalSet.CURRENT_SCHEMA_VERSION,
                "refund-agent-regression",
                "Continuous regression suite comparing baseline v1 vs candidate v2",
                1,
                List.of("release-gate"),
                Map.of("owner", "billing-platform"),
                List.of(standardRefundCase, policyComplianceCase)
        );
    }

    private static AgentTool calculateRefundTool() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        return new AgentTool() {
            private final ToolSpec spec = new ToolSpec("calculate_refund", "Compute and approve a refund", schema);

            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolExecutionMode executionMode() {
                return ToolExecutionMode.SEQUENTIAL;
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                String orderId = String.valueOf(args.getOrDefault("orderId", "ORD-901"));
                Object amount = args.getOrDefault("amount", 75);
                return ToolResult.okWithState(
                        "{\"orderId\":\"" + orderId + "\",\"amount\":" + amount + ",\"status\":\"APPROVED\"}",
                        "billing",
                        Map.of("lastOrderId", orderId, "refundStatus", "APPROVED", "amountUsd", amount)
                );
            }
        };
    }

    private static JsonNode getJson(HttpClient http, String url) throws IOException, InterruptedException {
        return MAPPER.readTree(getString(http, url));
    }

    private static String getString(HttpClient http, String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + " from " + url + ": " + resp.body());
        }
        return resp.body();
    }

    private static final class ScriptedRefundAgentProvider implements LlmProvider {
        private final ModelSpec model;
        private final boolean candidateBehavior;
        private final AtomicInteger calls = new AtomicInteger();

        private ScriptedRefundAgentProvider(ModelSpec model, boolean candidateBehavior) {
            this.model = model;
            this.candidateBehavior = candidateBehavior;
        }

        @Override
        public String id() {
            return candidateBehavior ? "scripted-refund-v2" : "scripted-refund-v1";
        }

        @Override
        public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
            String userText = extractLatestUserText(request.messages());
            boolean hasToolResult = request.messages().stream().anyMatch(Message.ToolMessage.class::isInstance);
            calls.incrementAndGet();

            if (!hasToolResult) {
                String orderId = userText.contains("ORD-902") ? "ORD-902" : "ORD-901";
                int amount = userText.contains("40.00") ? 40 : 75;
                String planArgs = toJson(Map.of(
                        "goal", "Process refund for " + orderId,
                        "steps", List.of(
                                Map.of("id", "verify", "title", "Validate refund eligibility", "status", "completed"),
                                Map.of("id", "issue", "title", "Issue refund via calculate_refund", "status", "in_progress")
                        )
                ));
                String refundArgs = toJson(Map.of("orderId", orderId, "amount", amount));
                var msg = new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("tc-plan-" + orderId, PlanToolkit.TOOL_UPDATE_PLAN, planArgs),
                                new ContentBlock.ToolCallBlock("tc-ref-" + orderId, "calculate_refund", refundArgs)
                        ),
                        StopReason.TOOL_USE,
                        new TokenUsage(180, 40, 0, 0),
                        Map.of()
                );
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }

            String reply;
            if (userText.contains("ORD-902")) {
                // Baseline forgets to cite policy REF-POL-2026 (fails deterministic check fast before LLM judge);
                // Candidate explicitly cites REF-POL-2026 and APPROVED status.
                reply = candidateBehavior
                        ? "Refund for ORD-902 ($40.00) is APPROVED under policy REF-POL-2026."
                        : "Refund for ORD-902 ($40.00) has been processed.";
            } else {
                reply = "Refund for order ORD-901 ($75.00) is APPROVED and recorded in billing state.";
            }
            onEvent.accept(new StreamEvent.TextDelta(reply));
            TokenUsage usage = new TokenUsage(250, 32, 0, 0);
            return new ChatResponse(Message.AssistantMessage.text(reply), StopReason.END_TURN, usage, model.id());
        }

        private static String extractLatestUserText(List<Message> messages) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i) instanceof Message.UserMessage um) {
                    return um.plainText();
                }
            }
            return "";
        }

        private static String toJson(Object value) {
            try {
                return MAPPER.writeValueAsString(value);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Failed to serialize JSON", e);
            }
        }
    }

    /** Deterministic offline LLM-as-a-Judge provider returning schema-compliant verdicts. */
    private static final class ScriptedJudgeProvider implements LlmProvider {
        private final ModelSpec model;

        private ScriptedJudgeProvider(ModelSpec model) {
            this.model = model;
        }

        @Override
        public String id() {
            return "scripted-judge";
        }

        @Override
        public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
            String verdictJson = """
                    {
                      "score": 0.95,
                      "passed": true,
                      "reasoning": "Response accurately states order ID, refund amount, approval status, and observed tool outputs.",
                      "evidence": ["calculate_refund returned status APPROVED", "Order ID and amount match prompt"]
                    }""";
            TokenUsage usage = new TokenUsage(110, 35, 0, 0);
            var msg = new Message.AssistantMessage(
                    List.of(new ContentBlock.TextBlock(verdictJson)),
                    StopReason.END_TURN,
                    usage,
                    Map.of()
            );
            return new ChatResponse(msg, StopReason.END_TURN, usage, model.id());
        }
    }
}
