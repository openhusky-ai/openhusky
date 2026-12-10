package dev.openhusky.examples.multiagent;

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
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.flow.FlowContext;
import dev.openhusky.flow.FlowNode;
import dev.openhusky.flow.FlowObserver;
import dev.openhusky.flow.FlowResult;
import dev.openhusky.flow.Flows;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionSummary;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Runnable reference example: Multi-Agent Handoffs &amp; Deterministic Flow Orchestration (RFC-025).
 *
 * <p>Demonstrates two complementary multi-agent patterns in pure Java 17+ (100% offline):</p>
 * <ol>
 *   <li><strong>Dynamic same-session Handoffs</strong> ({@link AgentProfile}): {@code triage} transfers
 *       directly to {@code billing} in a single turn with zero user re-narration, emitting
 *       {@link AgentEvent.AgentHandoff}, persisting {@link SessionEntry.ProfileChangeEntry}, and
 *       swapping the active system prompt &amp; least-privilege tool catalog.</li>
 *   <li><strong>Deterministic Flow Orchestration</strong> ({@code openhusky-flow}): composes
 *       {@link Flows#sequential}, {@link Flows#parallel} (with isolated child sessions &amp;
 *       {@code outputKey} blackboard join), {@link Flows#route}, {@link Flows#loop} ({@code maxIterations}),
 *       {@link Flows#step}, and {@link FlowObserver}.</li>
 * </ol>
 */
public final class MultiAgentHandoffAndFlowExample {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    public record DemoSummary(
            RunResult handoffRunResult,
            List<AgentEvent> handoffEvents,
            List<SessionEntry.ProfileChangeEntry> profileChanges,
            String finalActiveProfileId,
            FlowResult flowResult,
            Map<String, Object> flowBlackboard,
            List<String> parallelChildSessionIds,
            List<FlowObserver.FlowEvent> flowEvents,
            int loopIterationsExecuted
    ) {}

    public static void main(String[] args) {
        DemoSummary summary = runDemo(
                event -> {
                    if (event instanceof AgentEvent.AgentHandoff h) {
                        System.out.printf("[HANDOFF] %s -> %s (reason=%s, count=%d)%n",
                                h.fromProfileId(), h.toProfileId(), h.reason(), h.handoffCount());
                    } else if (event instanceof AgentEvent.ToolCallStarted ts) {
                        System.out.printf("[HANDOFF TOOL] %s(%s)%n", ts.toolName(), ts.argumentsJson());
                    } else if (event instanceof AgentEvent.TextDelta td) {
                        System.out.print(td.delta());
                    }
                },
                flowEvent -> System.out.printf("[FLOW EVENT] %s%n", flowEvent)
        );

        System.out.printf("%n%nPart 1 complete: activeProfile=%s, handoffs=%d%n",
                summary.finalActiveProfileId(), summary.profileChanges().size());
        System.out.printf("Part 2 complete: flowStatus=%s, childSessions=%s, loopIterations=%d%n",
                summary.flowResult().status(), summary.parallelChildSessionIds(), summary.loopIterationsExecuted());
    }

    public static DemoSummary runDemo(
            Consumer<AgentEvent> handoffListener,
            Consumer<FlowObserver.FlowEvent> flowListener
    ) {
        // =========================================================================
        // Part 1: Same-Session Zero-Re-Narration Handoff (triage -> billing)
        // =========================================================================
        ModelSpec model = ModelSpec.custom("demo-multiagent-model", 128_000, 4_096);
        Principal caller = Principal.of("cust-900", "acme-corp");
        InMemorySessionStore handoffStore = new InMemorySessionStore();

        AgentProfile triageProfile = AgentProfile.builder("triage")
                .displayName("Frontline Triage")
                .description("Classifies incoming customer inquiries and transfers immediately to the right specialist.")
                .systemPrompt("[PROFILE:triage] Classify the request and immediately call transfer_to_billing or transfer_to_technical.")
                .tool(checkAccountTierTool())
                .handoffTargets("billing", "technical")
                .build();

        AgentProfile billingProfile = AgentProfile.builder("billing")
                .displayName("Billing Specialist")
                .description("Investigates invoices, duplicate charges, and billing credits.")
                .systemPrompt("[PROFILE:billing] Inspect the invoice via lookup_invoice and provide an itemized resolution.")
                .tool(lookupInvoiceTool())
                .handoffTarget("triage")
                .build();

        AgentProfile technicalProfile = AgentProfile.builder("technical")
                .displayName("Technical Specialist")
                .description("Diagnoses API latency and regional infrastructure health.")
                .systemPrompt("[PROFILE:technical] Check service health via check_cluster_health and report diagnostics.")
                .tool(checkClusterHealthTool())
                .handoffTarget("triage")
                .build();

        PermissionPolicy handoffPolicy = PermissionPolicy.failClosed()
                .allow("transfer_to_billing", "transfer_to_technical", "transfer_to_triage",
                        "check_account_tier", "lookup_invoice", "check_cluster_health")
                .build();

        List<AgentEvent> handoffEvents = new ArrayList<>();
        RunResult handoffResult;
        String finalActiveProfileId;
        List<SessionEntry.ProfileChangeEntry> profileChanges = new ArrayList<>();

        try (AgentRuntime handoffRuntime = AgentRuntime.builder()
                .provider(new ScriptedHandoffProvider(model))
                .model(model)
                .sessionStore(handoffStore)
                .profiles(List.of(triageProfile, billingProfile, technicalProfile))
                .defaultProfileId("triage")
                .maxHandoffsPerRun(4)
                .permissionPolicy(handoffPolicy)
                .build()) {

            AgentSession session = handoffRuntime.openSession("handoff-session-1", caller);
            handoffResult = session.prompt(
                    "My enterprise invoice INV-2026-88 shows a duplicate $450 charge. Please resolve it.",
                    event -> {
                        handoffEvents.add(event);
                        if (handoffListener != null) {
                            handoffListener.accept(event);
                        }
                    }
            );
            finalActiveProfileId = session.activeProfileId().orElse(null);
            for (SessionEntry entry : handoffStore.getActiveBranch("handoff-session-1")) {
                if (entry instanceof SessionEntry.ProfileChangeEntry pce) {
                    profileChanges.add(pce);
                }
            }
        }

        // =========================================================================
        // Part 2: Deterministic Orchestration via openhusky-flow
        // =========================================================================
        InMemorySessionStore flowSessionStore = new InMemorySessionStore();
        List<FlowObserver.FlowEvent> flowEvents = new CopyOnWriteArrayList<>();
        FlowObserver observer = new FlowObserver() {
            private void record(FlowEvent event) {
                flowEvents.add(event);
                if (flowListener != null) {
                    flowListener.accept(event);
                }
            }

            @Override public void onFlowStarted(FlowEvent.FlowStarted event) { record(event); }
            @Override public void onNodeStarted(FlowEvent.NodeStarted event) { record(event); }
            @Override public void onNodeFinished(FlowEvent.NodeFinished event) { record(event); }
            @Override public void onFlowFinished(FlowEvent.FlowFinished event) { record(event); }
        };

        try (AgentRuntime billingAgentRuntime = AgentRuntime.builder()
                .provider(new ScriptedBranchProvider(model, "billing-branch",
                        "Invoice INV-2026-88 confirmed duplicate charge of $450.00; refund eligible."))
                .model(model)
                .sessionStore(flowSessionStore)
                .build();
             AgentRuntime riskAgentRuntime = AgentRuntime.builder()
                     .provider(new ScriptedBranchProvider(model, "risk-branch",
                             "HIGH risk anomaly flagged: repeated payment gateway retry within 3 seconds."))
                     .model(model)
                     .sessionStore(flowSessionStore)
                     .build()) {

            FlowNode parallelAnalysis = Flows.parallel(
                    "parallel_analysis",
                    Flows.agent("billing_analyst", billingAgentRuntime)
                            .inputTemplate("Analyze billing evidence for ticket: {{normalizedTicket}}")
                            .outputKey("billingSummary")
                            .build(),
                    Flows.agent("risk_analyst", riskAgentRuntime)
                            .inputTemplate("Assess payment risk for ticket: {{normalizedTicket}}")
                            .outputKey("riskAssessment")
                            .build()
            );

            AtomicInteger loopCounter = new AtomicInteger();
            FlowNode highRiskLoopBody = Flows.sequential(
                    "draft_and_verify",
                    Flows.step("draft_resolution", "resolutionDraft", ctx -> {
                        int iter = ctx.loopIteration();
                        loopCounter.set(iter);
                        return "Draft v" + iter + ": Refund $450.00 for INV-2026-88 after gateway dedup ("
                                + ctx.getString("billingSummary") + " | " + ctx.getString("riskAssessment") + ")";
                    }),
                    Flows.step("quality_gate", "qualityPassed",
                            ctx -> ctx.loopIteration() >= 2 ? "true" : "false")
            );

            FlowNode highRiskEscalation = Flows.loop(
                    "escalation_refinement_loop",
                    highRiskLoopBody,
                    ctx -> !"true".equals(ctx.getString("qualityPassed")),
                    3
            );

            FlowNode lowRiskAutoApprove = Flows.step(
                    "auto_approve_refund",
                    "resolutionDraft",
                    ctx -> "Auto-approved standard refund: " + ctx.getString("billingSummary")
            );

            FlowNode rootFlow = Flows.sequential(
                    "dispute_resolution_pipeline",
                    Flows.step("normalize_ticket", "normalizedTicket",
                            ctx -> ctx.input().trim().toUpperCase(Locale.ROOT)),
                    parallelAnalysis,
                    Flows.step("classify_risk", "riskLevel",
                            ctx -> String.valueOf(ctx.getString("riskAssessment")).contains("HIGH") ? "HIGH" : "LOW"),
                    Flows.route(
                            "risk_router",
                            ctx -> ctx.getString("riskLevel"),
                            Map.of("HIGH", highRiskEscalation, "LOW", lowRiskAutoApprove),
                            lowRiskAutoApprove
                    )
            );

            FlowContext flowCtx = FlowContext.builder("flow-parent-1")
                    .principal(caller)
                    .observer(observer)
                    .input("ticket=inv-2026-88 duplicate=$450")
                    .build();

            FlowResult flowResult = Flows.run(rootFlow, flowCtx);

            List<String> childSessions = flowSessionStore.list(SessionQuery.builder().build()).stream()
                    .map(SessionSummary::id)
                    .sorted()
                    .toList();

            return new DemoSummary(
                    handoffResult,
                    List.copyOf(handoffEvents),
                    List.copyOf(profileChanges),
                    finalActiveProfileId,
                    flowResult,
                    flowCtx.variables(),
                    childSessions,
                    List.copyOf(flowEvents),
                    loopCounter.get()
            );
        }
    }

    private static AgentTool checkAccountTierTool() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        return new AgentTool() {
            private final ToolSpec spec = new ToolSpec("check_account_tier", "Check caller SLA tier", schema);
            @Override public ToolSpec spec() { return spec; }
            @Override public boolean readOnly() { return true; }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("{\"tier\":\"ENTERPRISE\"}");
            }
        };
    }

    private static AgentTool lookupInvoiceTool() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        return new AgentTool() {
            private final ToolSpec spec = new ToolSpec("lookup_invoice", "Lookup invoice line items and charges", schema);
            @Override public ToolSpec spec() { return spec; }
            @Override public boolean readOnly() { return true; }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                String invoiceId = String.valueOf(args.getOrDefault("invoiceId", "INV-2026-88"));
                return ToolResult.ok("{\"invoiceId\":\"" + invoiceId
                        + "\",\"duplicateChargeUsd\":450.00,\"status\":\"DUPLICATE_CONFIRMED\"}");
            }
        };
    }

    private static AgentTool checkClusterHealthTool() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object");
        return new AgentTool() {
            private final ToolSpec spec = new ToolSpec("check_cluster_health", "Check API cluster health", schema);
            @Override public ToolSpec spec() { return spec; }
            @Override public boolean readOnly() { return true; }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("{\"status\":\"GREEN\"}");
            }
        };
    }

    /** Scripted provider inspecting active profile prompt &amp; tools to drive same-turn handoff. */
    private static final class ScriptedHandoffProvider implements LlmProvider {
        private final ModelSpec model;
        private final AtomicInteger step = new AtomicInteger();

        private ScriptedHandoffProvider(ModelSpec model) {
            this.model = model;
        }

        @Override
        public String id() {
            return "scripted-handoff";
        }

        @Override
        public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
            int n = step.incrementAndGet();
            String sys = request.systemPrompt() != null ? request.systemPrompt() : "";
            if (n == 1 && sys.contains("[PROFILE:triage]")) {
                var msg = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock(
                                "tc-h1",
                                "transfer_to_billing",
                                "{\"reason\":\"Customer reported duplicate $450 charge on INV-2026-88\"}"
                        )),
                        StopReason.TOOL_USE,
                        new TokenUsage(160, 28, 0, 0),
                        Map.of()
                );
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }
            if (n == 2 && sys.contains("[PROFILE:billing]")) {
                var msg = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock(
                                "tc-h2",
                                "lookup_invoice",
                                "{\"invoiceId\":\"INV-2026-88\"}"
                        )),
                        StopReason.TOOL_USE,
                        new TokenUsage(240, 32, 0, 0),
                        Map.of()
                );
                return new ChatResponse(msg, StopReason.TOOL_USE, msg.usage(), model.id());
            }

            String reply = "Billing Specialist verified duplicate $450.00 charge on INV-2026-88 and scheduled an automatic refund.";
            onEvent.accept(new StreamEvent.TextDelta(reply));
            TokenUsage usage = new TokenUsage(300, 42, 0, 0);
            return new ChatResponse(Message.AssistantMessage.text(reply), StopReason.END_TURN, usage, model.id());
        }
    }

    private static final class ScriptedBranchProvider implements LlmProvider {
        private final ModelSpec model;
        private final String id;
        private final String reply;

        private ScriptedBranchProvider(ModelSpec model, String id, String reply) {
            this.model = model;
            this.id = id;
            this.reply = reply;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
            onEvent.accept(new StreamEvent.TextDelta(reply));
            TokenUsage usage = new TokenUsage(120, 24, 0, 0);
            return new ChatResponse(Message.AssistantMessage.text(reply), StopReason.END_TURN, usage, model.id());
        }
    }
}
