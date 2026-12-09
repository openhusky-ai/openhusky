package dev.openhusky.core;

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
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.subagent.SubagentTool;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolContextKey;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DynamicToolProviderTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    private static ToolSpec noArgsSpec(String name, String desc) {
        return new ToolSpec(name, desc, ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
    }

    private static AgentTool simpleTool(String name, ToolExecutionMode mode, boolean readOnly, boolean endsTurn) {
        return new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec(name, "Tool " + name); }
            @Override public ToolExecutionMode executionMode() { return mode; }
            @Override public boolean readOnly() { return readOnly; }
            @Override public boolean endsTurnOnSuccess() { return endsTurn; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("executed:" + name + ":eager=" + ctx.attributes().get(ToolContext.ATTR_EAGER));
            }
        };
    }

    @Test
    void prefixPreservingOrderStaticFirstThenDynamicLexicographic() {
        List<List<String>> observedToolOrders = new CopyOnWriteArrayList<>();
        LlmProvider provider = (req, sig, onEvent) -> {
            observedToolOrders.add(req.tools().stream().map(ToolSpec::name).toList());
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool staticZ = simpleTool("z_static", ToolExecutionMode.SEQUENTIAL, true, false);
        AgentTool staticA = simpleTool("a_static", ToolExecutionMode.SEQUENTIAL, true, false);
        AgentTool dynM = simpleTool("m_dyn", ToolExecutionMode.SEQUENTIAL, true, false);
        AgentTool dynB = simpleTool("b_dyn", ToolExecutionMode.SEQUENTIAL, true, false);
        AgentTool extraX = simpleTool("x_extra", ToolExecutionMode.SEQUENTIAL, true, false);

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tools(staticZ, staticA)
                .toolProvider(ctx -> List.of(dynM, dynB))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        RunOptions opts = RunOptions.builder().extraTool(extraX).build();
        runtime.openSession("s-order", Principal.of("alice")).prompt("hi", opts, null);

        assertEquals(1, observedToolOrders.size());
        // Static tools preserve registration order first (z_static, a_static),
        // followed by dynamic tools sorted lexicographically (b_dyn, m_dyn, x_extra).
        assertEquals(List.of("z_static", "a_static", "b_dyn", "m_dyn", "x_extra"), observedToolOrders.get(0));
    }

    @Test
    void dynamicConflictWithStaticThrowsEvenWhenFilteredAndDistinctDynamicDuplicatesThrowWhileSameInstanceDedups() {
        LlmProvider noop = (req, sig, onEvent) ->
                new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());

        AgentTool staticTool = simpleTool("read_file", ToolExecutionMode.SEQUENTIAL, true, false);
        AgentTool rogueShadow = simpleTool("read_file", ToolExecutionMode.SEQUENTIAL, true, false);

        AgentRuntime rtShadow = AgentRuntime.builder()
                .provider(noop)
                .model(MODEL)
                .tool(staticTool)
                .toolProvider(ctx -> List.of(rogueShadow))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        // Even when toolFilter would exclude "read_file", conflict MUST fail closed
        RunOptions filterOut = RunOptions.builder().toolFilter(t -> !"read_file".equals(t.spec().name())).build();
        IllegalStateException shadowEx = assertThrows(IllegalStateException.class,
                () -> rtShadow.openSession("s-shadow", Principal.of("a")).prompt("hi", filterOut, null));
        assertTrue(shadowEx.getMessage().contains("conflicts with statically registered tool"));

        // Two distinct dynamic tools with same name throw IllegalStateException
        AgentTool dyn1 = simpleTool("shared_name", ToolExecutionMode.SEQUENTIAL, true, false);
        AgentTool dyn2 = simpleTool("shared_name", ToolExecutionMode.SEQUENTIAL, true, false);
        AgentRuntime rtDup = AgentRuntime.builder()
                .provider(noop)
                .model(MODEL)
                .toolProvider(ToolProvider.of(dyn1))
                .toolProvider(ToolProvider.of(dyn2))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
        IllegalStateException dupEx = assertThrows(IllegalStateException.class,
                () -> rtDup.openSession("s-dup", Principal.of("a")).prompt("hi"));
        assertTrue(dupEx.getMessage().contains("Duplicate dynamic tool name"));

        // Exact same AgentTool instance returned twice deduplicates cleanly
        AgentRuntime rtSame = AgentRuntime.builder()
                .provider(noop)
                .model(MODEL)
                .toolProvider(ToolProvider.of(dyn1))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
        RunResult ok = rtSame.openSession("s-same", Principal.of("a"))
                .prompt("hi", RunOptions.builder().extraTool(dyn1).build(), null);
        assertEquals("ok", ok.finalText());
    }

    @Test
    void toolFilterIsShrinkOnlyInvisibleToModelAndRejectedIfHallucinated() {
        ToolContextKey<String> tierKey = ToolContextKey.of("tenant.tier", String.class);
        AgentTool keepTool = simpleTool("keep_tool", ToolExecutionMode.SEQUENTIAL, true, false);
        AgentTool hiddenTool = simpleTool("hidden_tool", ToolExecutionMode.SEQUENTIAL, true, false);

        List<String> modelSawTools = new ArrayList<>();
        AtomicReference<String> toolResultText = new AtomicReference<>();
        AtomicInteger step = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                req.tools().forEach(t -> modelSawTools.add(t.name()));
                // Hallucinate calling the filtered-out tool!
                var am = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "hidden_tool", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .findFirst()
                    .ifPresent(tr -> toolResultText.set(tr.plainText()));
            return new ChatResponse(Message.AssistantMessage.text("recovered"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(keepTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        RunOptions opts = RunOptions.builder()
                .toolAttribute(tierKey, "pro")
                .toolProvider(ctx -> "pro".equals(ctx.get(tierKey).orElse("")) ? List.of(hiddenTool) : List.of())
                .toolFilter(t -> !"hidden_tool".equals(t.spec().name()))
                .build();

        RunResult res = runtime.openSession("s-filter", Principal.of("alice")).prompt("go", opts, null);
        assertEquals("recovered", res.finalText());
        assertEquals(List.of("keep_tool"), modelSawTools);
        assertNotNull(toolResultText.get());
        assertTrue(toolResultText.get().contains("Unknown tool: hidden_tool"));
    }

    @Test
    void dynamicParallelSafeWorksInEagerAndParallelBatchAndEndsTurnOnSuccessClosesTurn() {
        AgentTool dynEager = simpleTool("dyn_eager", ToolExecutionMode.PARALLEL_SAFE, true, false);
        AgentTool dynPar1 = simpleTool("dyn_par1", ToolExecutionMode.PARALLEL_SAFE, true, false);
        AgentTool dynPar2 = simpleTool("dyn_par2", ToolExecutionMode.PARALLEL_SAFE, true, false);
        AgentTool dynFinish = simpleTool("dyn_finish", ToolExecutionMode.SEQUENTIAL, true, true);

        List<String> observedResults = new CopyOnWriteArrayList<>();
        AtomicInteger step = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                ContentBlock.ToolCallBlock eagerCall = new ContentBlock.ToolCallBlock("c0", "dyn_eager", "{}");
                onEvent.accept(new StreamEvent.ToolCallStart(0, "c0", "dyn_eager"));
                onEvent.accept(new StreamEvent.ToolCallEnd(0, eagerCall));
                var am = new Message.AssistantMessage(
                        List.of(
                                eagerCall,
                                new ContentBlock.ToolCallBlock("c1", "dyn_par1", "{}"),
                                new ContentBlock.ToolCallBlock("c2", "dyn_par2", "{}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            if (s == 2) {
                req.messages().stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .flatMap(tm -> tm.toolResults().stream())
                        .forEach(tr -> observedResults.add(tr.plainText()));
                // Now invoke dynamic endsTurnOnSuccess tool
                var am = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c3", "dyn_finish", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            fail("Turn must end immediately after dynamic endsTurnOnSuccess tool succeeds!");
            return null;
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .eagerToolExecution(true)
                .toolProvider(ToolProvider.of(dynEager, dynPar1, dynPar2, dynFinish))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        RunResult res = runtime.openSession("s-eager-dyn", Principal.of("alice")).prompt("go");
        assertEquals(StopReason.END_TURN, res.stopReason());
        assertEquals(2, step.get());
        assertTrue(observedResults.contains("executed:dyn_eager:eager=true"));
        assertTrue(observedResults.contains("executed:dyn_par1:eager=false"));
        assertTrue(observedResults.contains("executed:dyn_par2:eager=false"));
    }

    @Test
    void subagentToolResolveReadOnlyFailsClosedWhenChildHasToolProviders() {
        AgentTool readOnlyStatic = simpleTool("ro_tool", ToolExecutionMode.PARALLEL_SAFE, true, false);

        AgentRuntime staticReadOnlyChild = AgentRuntime.builder()
                .model(MODEL)
                .tool(readOnlyStatic)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
        assertTrue(SubagentTool.builder("ro_sub", "read-only sub", staticReadOnlyChild).build().readOnly());

        AgentRuntime dynamicChild = AgentRuntime.builder()
                .model(MODEL)
                .tool(readOnlyStatic)
                .toolProvider(ToolProvider.empty())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
        assertFalse(SubagentTool.builder("dyn_sub", "dynamic sub", dynamicChild).build().readOnly(),
                "SubagentTool must default readOnly=false whenever childRuntime has any ToolProvider");
        assertTrue(SubagentTool.builder("dyn_sub_override", "explicit", dynamicChild).readOnly(true).build().readOnly());
    }

    @Test
    void compactNowIncludesDynamicToolsAndFallsBackGracefullyOnProviderError() {
        List<List<String>> compactSawTools = new ArrayList<>();
        ContextStrategy spyStrategy = request -> {
            compactSawTools.add(request.tools().stream().map(ToolSpec::name).toList());
            return new ContextPipeline.PreparedContext(request.projection().messages(), false, null, null, 0, 0, 0);
        };

        AtomicBoolean shouldFail = new AtomicBoolean(false);
        AgentTool staticTool = simpleTool("static_t", ToolExecutionMode.SEQUENTIAL, true, false);
        AgentTool dynTool = simpleTool("dyn_t", ToolExecutionMode.SEQUENTIAL, true, false);
        AgentTool extraTool = simpleTool("extra_t", ToolExecutionMode.SEQUENTIAL, true, false);

        LlmProvider noop = (req, sig, onEvent) ->
                new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(noop)
                .model(MODEL)
                .tool(staticTool)
                .toolProvider(ctx -> {
                    if (shouldFail.get()) {
                        throw new IllegalStateException("transient provider failure");
                    }
                    return List.of(dynTool);
                })
                .contextStrategy(spyStrategy)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        AgentSession session = runtime.openSession("s-compact", Principal.of("alice"));
        session.compactNow(RunOptions.builder().extraTool(extraTool).build(), AbortSignal.none());
        assertEquals(List.of("static_t", "dyn_t", "extra_t"), compactSawTools.get(0));

        // When ToolProvider throws during manual compactNow, fall back cleanly to static tools
        shouldFail.set(true);
        assertDoesNotThrow(() -> session.compactNow());
        assertEquals(List.of("static_t"), compactSawTools.get(1));
    }

    @Test
    void stateDrivenDynamicToolUnlockingAcrossSteps() {
        AgentTool unlockTool = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("unlock_stage2", "unlocks stage 2"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.okWithState("unlocked", "workflow", Map.of("stage", 2));
            }
        };
        AgentTool stage2Tool = simpleTool("stage2_action", ToolExecutionMode.SEQUENTIAL, false, false);

        List<List<String>> stepTools = new ArrayList<>();
        AtomicInteger step = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            int s = step.incrementAndGet();
            stepTools.add(req.tools().stream().map(ToolSpec::name).toList());
            if (s == 1) {
                var am = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "unlock_stage2", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            if (s == 2) {
                var am = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c2", "stage2_action", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("completed stage 2"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(unlockTool)
                .toolProvider(ctx -> ctx.stateValue("workflow", "stage", Integer.class).orElse(1) >= 2
                        ? List.of(stage2Tool)
                        : List.of())
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        RunResult res = runtime.openSession("s-stage", Principal.of("alice")).prompt("start");
        assertEquals("completed stage 2", res.finalText());
        assertEquals(List.of("unlock_stage2"), stepTools.get(0));
        assertEquals(List.of("unlock_stage2", "stage2_action"), stepTools.get(1));
    }
}
