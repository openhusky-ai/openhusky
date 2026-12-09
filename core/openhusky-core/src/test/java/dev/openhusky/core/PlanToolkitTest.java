package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.StructuredCompactor;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.plan.PlanSnapshot;
import dev.openhusky.core.plan.PlanStepStatus;
import dev.openhusky.core.plan.PlanToolkit;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PlanToolkitTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("plan-model", 64_000, 4_096);

    @Test
    void validatesInputsAndOptionalSingleInProgressConstraint() {
        AgentTool tool = PlanToolkit.updatePlanTool();
        assertEquals(PlanToolkit.TOOL_UPDATE_PLAN, tool.spec().name());
        assertEquals(ToolExecutionMode.SEQUENTIAL, tool.executionMode());
        assertFalse(tool.readOnly());
        assertFalse(PlanToolkit.PLANNING_PROMPT_GUIDANCE.isBlank());
        assertTrue(PlanToolkit.PLANNING_SKILL_MARKDOWN.contains("name: structured-planning"));

        ToolContext ctx = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), null, null, Map.of(), Map.of());

        assertTrue(tool.execute(ctx, Map.of()).isError());
        assertTrue(tool.execute(ctx, Map.of("steps", List.of())).isError());
        assertTrue(tool.execute(ctx, Map.of("steps", List.of(
                Map.of("id", "s1", "title", "A", "status", "invalid_status")))).isError());
        assertTrue(tool.execute(ctx, Map.of("steps", List.of(
                Map.of("id", "s1", "title", "A", "status", "pending"),
                Map.of("id", "s1", "title", "B", "status", "pending")))).isError());

        PlanToolkit strictToolkit = PlanToolkit.builder()
                .maxSteps(2)
                .singleInProgressStep(true)
                .build();
        AgentTool strictTool = strictToolkit.tool();

        // > maxSteps rejected
        assertTrue(strictTool.execute(ctx, Map.of("steps", List.of(
                Map.of("id", "1", "title", "A", "status", "pending"),
                Map.of("id", "2", "title", "B", "status", "pending"),
                Map.of("id", "3", "title", "C", "status", "pending")))).isError());

        // > 1 in_progress rejected when singleInProgressStep == true
        assertTrue(strictTool.execute(ctx, Map.of("steps", List.of(
                Map.of("id", "1", "title", "A", "status", "in_progress"),
                Map.of("id", "2", "title", "B", "status", "in_progress")))).isError());

        // Valid single in_progress accepted
        ToolResult ok = strictTool.execute(ctx, Map.of("steps", List.of(
                Map.of("id", "1", "title", "A", "status", "in_progress"),
                Map.of("id", "2", "title", "B", "status", "pending"))));
        assertFalse(ok.isError());
    }

    @Test
    void preservesGoalIncrementsRevisionSurvivesCompactionAndIsReadableBySiblingTools() {
        AtomicReference<PlanSnapshot> observedBySibling = new AtomicReference<>();
        ObjectNode emptySchema = MAPPER.createObjectNode().put("type", "object");
        AgentTool inspectPlanTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("inspect_plan", "Reads plan from ToolContext", emptySchema);
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                PlanSnapshot snap = PlanSnapshot.fromState(context.state(PlanToolkit.STATE_NAMESPACE)).orElseThrow();
                observedBySibling.set(snap);
                return ToolResult.ok("rev=" + snap.revision());
            }
        };

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                ContentBlock.ToolCallBlock c1 = new ContentBlock.ToolCallBlock(
                        "c1", "update_plan",
                        "{\"goal\":\"Ship RFC-025\",\"steps\":["
                                + "{\"id\":\"s1\",\"title\":\"Session layer\",\"status\":\"in_progress\"},"
                                + "{\"id\":\"s2\",\"title\":\"Flow module\",\"status\":\"pending\"}"
                                + "]}");
                return toolResp(c1);
            } else if (s == 2) {
                // Omit goal on revision 2; must preserve "Ship RFC-025"
                ContentBlock.ToolCallBlock c2 = new ContentBlock.ToolCallBlock(
                        "c2", "update_plan",
                        "{\"steps\":["
                                + "{\"id\":\"s1\",\"title\":\"Session layer\",\"status\":\"completed\",\"note\":\"0 DDL\"},"
                                + "{\"id\":\"s2\",\"title\":\"Flow module\",\"status\":\"skipped\"}"
                                + "]}");
                ContentBlock.ToolCallBlock c3 = new ContentBlock.ToolCallBlock("c3", "inspect_plan", "{}");
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(c2, c3), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("Plan complete."),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        SessionStore sharedStore = new InMemorySessionStore();
        List<AgentEvent.StateDelta> deltas = new CopyOnWriteArrayList<>();

        ContextPipeline pipeline = ContextPipeline.builder()
                .compactor(StructuredCompactor.builder().build())
                .protectedTailMessages(2)
                .keepRecentTokens(0)
                .build();

        try (AgentRuntime podA = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(sharedStore)
                .contextStrategy(pipeline)
                .tools(PlanToolkit.tools())
                .tool(inspectPlanTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .eventListener(ev -> {
                    if (ev instanceof AgentEvent.StateDelta sd) {
                        deltas.add(sd);
                    }
                })
                .build()) {

            AgentSession sessionA = podA.openSession("sess-plan-1", Principal.anonymous());
            RunResult result = sessionA.prompt("Execute plan");
            assertEquals("Plan complete.", result.finalText());

            assertEquals(2, deltas.size());
            assertEquals("plan", deltas.get(0).namespace());
            assertEquals(1, deltas.get(0).patch().get("revision"));
            assertEquals(2, deltas.get(1).patch().get("revision"));
            assertEquals("Ship RFC-025", deltas.get(1).patch().get("goal"));

            PlanSnapshot siblingSnap = observedBySibling.get();
            assertNotNull(siblingSnap);
            assertEquals("Ship RFC-025", siblingSnap.goal());
            assertEquals(2, siblingSnap.revision());
            assertEquals(1, siblingSnap.countByStatus(PlanStepStatus.COMPLETED));
            assertEquals(1, siblingSnap.countByStatus(PlanStepStatus.SKIPPED));
            assertTrue(siblingSnap.isAllTerminal());
            assertEquals("0 DDL", siblingSnap.steps().get(0).note());

            // Force compaction and verify plan survives compaction & Pod B reload
            LlmProvider compactSummaryProvider = (req, sig, onEvent) -> new ChatResponse(
                    Message.AssistantMessage.text("Compacted summary"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            // Add enough turns to trigger compaction
            try (AgentRuntime podB = AgentRuntime.builder()
                    .provider(compactSummaryProvider)
                    .model(MODEL)
                    .sessionStore(sharedStore)
                    .contextStrategy(pipeline)
                    .tools(PlanToolkit.tools())
                    .permissionPolicy(PermissionPolicy.allowAll())
                    .build()) {
                AgentSession sessionB = podB.openSession("sess-plan-1", Principal.anonymous());
                sessionB.prompt("extra turn to enable compaction");
                sessionB.compactNow();

                PlanSnapshot reloaded = PlanSnapshot.fromSessionState(sessionB.projectedState()).orElseThrow();
                assertEquals("Ship RFC-025", reloaded.goal());
                assertEquals(2, reloaded.revision());
                assertTrue(reloaded.isAllTerminal());
            }
        }
    }

    private static ChatResponse toolResp(ContentBlock.ToolCallBlock tc) {
        return new ChatResponse(
                new Message.AssistantMessage(List.of(tc), StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
    }
}
