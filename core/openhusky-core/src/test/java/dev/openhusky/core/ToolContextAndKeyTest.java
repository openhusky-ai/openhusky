package dev.openhusky.core;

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
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ToolContextAndKeyTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    private static ToolSpec noArgsSpec(String name, String desc) {
        return new ToolSpec(name, desc, ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
    }

    @Test
    void sevenArgConstructorDefaultsStateAndStateHelpersAreDeeplyImmutable() {
        ToolContext legacy = new ToolContext(
                "s1", "r1", "tc1", Principal.of("alice"), AbortSignal.none(), null, Map.of("k", "v"));
        assertEquals(Map.of(), legacy.state());
        assertEquals(Map.of(), legacy.state("missing"));
        assertEquals(Map.of(), legacy.state(null));
        assertEquals(Map.of(), legacy.state("  "));
        assertEquals(Optional.empty(), legacy.stateValue("missing", "k", String.class));

        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("tags", new ArrayList<>(List.of("vip", "beta")));
        nested.put("score", 99);
        ToolContext withState = new ToolContext(
                "s1", "r1", "tc1", Principal.of("alice"), AbortSignal.none(), null,
                Map.of(), Map.of("profile", nested));

        assertEquals(Optional.of(99), withState.stateValue("profile", "score", Integer.class));
        assertEquals(Optional.empty(), withState.stateValue("profile", "score", String.class));
        assertEquals(Optional.empty(), withState.stateValue("profile", null, String.class));

        @SuppressWarnings("unchecked")
        List<String> tags = (List<String>) withState.state("profile").get("tags");
        assertEquals(List.of("vip", "beta"), tags);
        assertThrows(UnsupportedOperationException.class, () -> tags.add("tamper"));
        assertThrows(UnsupportedOperationException.class, () -> withState.state("profile").put("x", 1));
    }

    @Test
    void toolContextKeyTypedLookupsDefaultsFallbackAndTypeMismatch() {
        ToolContextKey<String> tenantToken = ToolContextKey.of("app.tenant.token", String.class);
        ToolContextKey<String> region = ToolContextKey.of("app.region", String.class, "us-east-1");
        ToolContextKey<Integer> maxRetries = ToolContextKey.of("app.retries", Integer.class);

        assertEquals(ToolContextKey.of("app.tenant.token", String.class), tenantToken);
        assertEquals(ToolContextKey.of("app.tenant.token", String.class).hashCode(), tenantToken.hashCode());

        ToolContext ctx = new ToolContext(
                "s1", "r1", "tc1", Principal.of("alice"), AbortSignal.none(), null,
                Map.of("app.tenant.token", "tok-123", "app.retries", "not-an-int"),
                Map.of());

        assertEquals(Optional.of("tok-123"), ctx.get(tenantToken));
        assertEquals("tok-123", ctx.require(tenantToken));
        assertEquals(Optional.of("us-east-1"), ctx.get(region));
        assertEquals("us-east-1", ctx.require(region));
        // Caller fallback in getOrDefault takes precedence over ToolContextKey.defaultValue()
        assertEquals("eu-west-1", ctx.getOrDefault(region, "eu-west-1"));
        assertEquals("tok-123", ctx.getOrDefault(tenantToken, "ignored"));

        // Missing key without default throws IllegalStateException on require
        ToolContextKey<String> missingKey = ToolContextKey.of("app.missing", String.class);
        assertEquals(Optional.empty(), ctx.get(missingKey));
        assertThrows(IllegalStateException.class, () -> ctx.require(missingKey));

        // Type mismatch throws ClassCastException
        assertThrows(ClassCastException.class, () -> ctx.get(maxRetries));
        assertThrows(ClassCastException.class, () -> ctx.getOrDefault(maxRetries, 3));
    }

    @Test
    void rejectsReservedKeysInToolContextKeyAndStripsReservedKeysFromLegacyRunOptions() {
        assertThrows(IllegalArgumentException.class, () -> ToolContextKey.of("projectedState", Map.class));
        assertThrows(IllegalArgumentException.class, () -> ToolContextKey.of("openhusky.tool.eager", Boolean.class));
        assertThrows(IllegalArgumentException.class, () -> ToolContextKey.of("openhusky.tool.approval_wait_ms", Long.class));
        assertThrows(IllegalArgumentException.class, () -> ToolContextKey.of("openhusky.tool.custom", String.class));
        assertThrows(IllegalArgumentException.class, () -> ToolContextKey.of("delegationDepth", Integer.class));

        ToolContextKey<String> traceKey = ToolContextKey.of("app.trace_id", String.class);
        AtomicReference<ToolContext> captured = new AtomicReference<>();

        AgentTool inspector = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return noArgsSpec("inspect", "inspect ctx");
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                captured.set(context);
                return ToolResult.ok("ok");
            }
        };

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                var am = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "inspect", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(inspector)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        // Legacy untrusted RunOptions.toolAttribute(String, Object) does NOT throw at build time,
        // but reserved keys are stripped at merge time without tampering with inheritedAttributes or runtime metadata.
        RunOptions opts = RunOptions.builder()
                .toolAttribute(traceKey, "trace-99")
                .toolAttribute("projectedState", "tampered")
                .toolAttribute("openhusky.tool.eager", Boolean.TRUE)
                .toolAttribute("openhusky.tool.custom", "injected")
                .toolAttribute(SubagentTool.ATTR_DELEGATION_DEPTH, 0)
                .build();

        AgentSession session = runtime.openSession("s-reserved", Principal.of("alice"));
        session.promptWithParentSignal(
                Message.UserMessage.of("go"),
                opts,
                AbortSignal.none(),
                Map.of(SubagentTool.ATTR_DELEGATION_DEPTH, 2),
                null);

        ToolContext tc = captured.get();
        assertNotNull(tc);
        assertEquals("trace-99", tc.require(traceKey));
        assertSame(tc.state(), tc.attributes().get(ToolContext.ATTR_PROJECTED_STATE));
        assertEquals(Boolean.FALSE, tc.attributes().get(ToolContext.ATTR_EAGER));
        assertFalse(tc.attributes().containsKey("openhusky.tool.custom"));
        assertEquals(2, tc.attributes().get(SubagentTool.ATTR_DELEGATION_DEPTH));
    }

    @Test
    void verifiesSnapshotIsolationForEagerAndParallelToolsAndReadYourWritesForSequentialViaFirstClassState() {
        AtomicReference<Object> eagerSaw = new AtomicReference<>();
        AtomicReference<Object> par1Saw = new AtomicReference<>();
        AtomicReference<Object> par2Saw = new AtomicReference<>();
        AtomicReference<Object> seq1Saw = new AtomicReference<>();
        AtomicReference<Object> seq2Saw = new AtomicReference<>();
        AtomicBoolean mutationRejected = new AtomicBoolean(false);
        CountDownLatch parallelBarrier = new CountDownLatch(2);

        AgentTool eagerWrite = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("eager_write", "eager"); }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                eagerSaw.set(ctx.state("flow"));
                assertSame(ctx.state(), ctx.attributes().get("projectedState"));
                return ToolResult.okWithState("eager-ok", "flow", Map.of(
                        "fromEager", "yes",
                        "items", new ArrayList<>(List.of("e1"))));
            }
        };

        AgentTool par1 = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("par1", "par1"); }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                par1Saw.set(ctx.state("flow"));
                parallelBarrier.countDown();
                try { parallelBarrier.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                return ToolResult.okWithState("p1", "flow", Map.of("fromPar1", 1));
            }
        };

        AgentTool par2 = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("par2", "par2"); }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                par2Saw.set(ctx.state("flow"));
                parallelBarrier.countDown();
                try { parallelBarrier.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                return ToolResult.okWithState("p2", "flow", Map.of("fromPar2", 2));
            }
        };

        AgentTool seq1 = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("seq1", "seq1"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                seq1Saw.set(ctx.state("flow"));
                @SuppressWarnings("unchecked")
                List<String> items = (List<String>) ctx.state("flow").get("items");
                if (items != null) {
                    try {
                        items.add("illegal");
                    } catch (UnsupportedOperationException expected) {
                        mutationRejected.set(true);
                    }
                }
                return ToolResult.okWithState("s1", "flow", Map.of("fromSeq1", "s1-done"));
            }
        };

        AgentTool seq2 = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("seq2", "seq2"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                seq2Saw.set(ctx.state("flow"));
                assertSame(ctx.state(), ctx.attributes().get("projectedState"));
                return ToolResult.ok("s2");
            }
        };

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                ContentBlock.ToolCallBlock cEager = new ContentBlock.ToolCallBlock("c0", "eager_write", "{}");
                // Emit ToolCallEnd mid-stream for eager_write ONLY; par1/par2/seq1/seq2 finalized in response
                onEvent.accept(new StreamEvent.ToolCallStart(0, "c0", "eager_write"));
                onEvent.accept(new StreamEvent.ToolCallEnd(0, cEager));
                var am = new Message.AssistantMessage(
                        List.of(
                                cEager,
                                new ContentBlock.ToolCallBlock("c1", "par1", "{}"),
                                new ContentBlock.ToolCallBlock("c2", "par2", "{}"),
                                new ContentBlock.ToolCallBlock("c3", "seq1", "{}"),
                                new ContentBlock.ToolCallBlock("c4", "seq2", "{}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("all done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .eagerToolExecution(true)
                .tools(eagerWrite, par1, par2, seq1, seq2)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        RunResult result = runtime.openSession("s-iso", Principal.of("alice")).prompt("run");
        assertEquals("all done", result.finalText());

        // Eager saw empty pre-step state
        assertEquals(Map.of(), eagerSaw.get());
        // Parallel batch saw reconciled eager state, but NOT each other's sibling writes
        @SuppressWarnings("unchecked")
        Map<String, Object> p1Map = (Map<String, Object>) par1Saw.get();
        @SuppressWarnings("unchecked")
        Map<String, Object> p2Map = (Map<String, Object>) par2Saw.get();
        assertEquals("yes", p1Map.get("fromEager"));
        assertFalse(p1Map.containsKey("fromPar2"));
        assertEquals("yes", p2Map.get("fromEager"));
        assertFalse(p2Map.containsKey("fromPar1"));
        // seq1 saw eager + par1 + par2; nested list mutation threw UnsupportedOperationException
        @SuppressWarnings("unchecked")
        Map<String, Object> s1Map = (Map<String, Object>) seq1Saw.get();
        assertEquals(1, s1Map.get("fromPar1"));
        assertEquals(2, s1Map.get("fromPar2"));
        assertTrue(mutationRejected.get(), "Nested list in ToolContext.state() must be deeply frozen");
        // seq2 saw seq1's committed write (Read-Your-Writes)
        @SuppressWarnings("unchecked")
        Map<String, Object> s2Map = (Map<String, Object>) seq2Saw.get();
        assertEquals("s1-done", s2Map.get("fromSeq1"));
    }

    @Test
    void runtimeToolsPreserveExactRegistrationOrderAcrossBuildAndToBuilder() {
        List<String> expectedOrder = List.of(
                "z_tool", "a_tool", "m_tool", "b_tool", "y_tool",
                "c_tool", "x_tool", "d_tool", "w_tool", "e_tool",
                "v_tool", "f_tool", "u_tool", "g_tool", "t_tool");
        AgentRuntime.Builder b = AgentRuntime.builder().model(MODEL);
        for (String name : expectedOrder) {
            b.tool(new AgentTool() {
                @Override public ToolSpec spec() { return noArgsSpec(name, name); }
                @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) { return ToolResult.ok(name); }
            });
        }
        AgentRuntime rt = b.build();
        assertEquals(expectedOrder, List.copyOf(rt.tools().keySet()));

        AgentRuntime rebuilt = rt.toBuilder().build();
        assertEquals(expectedOrder, List.copyOf(rebuilt.tools().keySet()));
    }
}
