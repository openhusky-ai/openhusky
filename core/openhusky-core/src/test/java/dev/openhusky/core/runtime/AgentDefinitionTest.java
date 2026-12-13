package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.CacheRetention;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.ServerTool;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AgentDefinitionTest {
    private static final ModelSpec MODEL = ModelSpec.custom("test", 8192, 2048);

    @Test
    void agentIdIsTrimmedBeforeCheckingTheSessionColumnLimit() {
        String id = "x".repeat(128);
        assertEquals(id, AgentDefinition.builder(" " + id + " ").build().id());
        assertEquals(id, AgentRuntime.builder().agentId(" " + id + " ").agentId());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> AgentDefinition.builder(id + "x"))
                .getMessage().contains("128"));
        assertThrows(IllegalArgumentException.class, () -> AgentRuntime.builder().agentId(id + "x"));
    }

    @Test
    void onlyRuntimeProfilesMayCarryExplicitClients() {
        var client = LlmClient.of((request, signal, sink) -> fail("Unexpected model call"));
        var profile = AgentProfile.builder("local").description("Local").model(MODEL, client).build();
        var definition = AgentDefinition.builder("shop").profile(profile);
        assertTrue(assertThrows(IllegalStateException.class, definition::build).getMessage()
                .contains("modelBindingResolver"));
        try (var runtime = AgentRuntime.builder().profile(profile).build()) {
            assertSame(client, runtime.profile("local").orElseThrow().llmClient());
        }
    }

    @Test
    void definitionRequiresIdentityButNoEnvironmentAndSharesRuntimeDefaults() {
        assertThrows(IllegalArgumentException.class, () -> AgentDefinition.builder(null));
        assertThrows(IllegalArgumentException.class, () -> AgentDefinition.builder(" \t"));
        AgentDefinition definition = AgentDefinition.builder("support").build();
        assertEquals("support", definition.id());
        try (var runtime = new AgentRuntime.Builder().build()) {
            assertNull(runtime.agentId());
            assertEquals(runtime.systemPrompt(), definition.systemPrompt());
            assertEquals(runtime.cacheRetention(), definition.cacheRetention());
            assertEquals(runtime.reasoningEffort(), definition.reasoningEffort());
            assertEquals(runtime.maxStepsPerTurn(), definition.maxStepsPerTurn());
            assertEquals(runtime.maxHandoffsPerRun(), definition.maxHandoffsPerRun());
            assertEquals(runtime.toolTimeout(), definition.toolTimeout());
            assertEquals(PermissionPolicy.Decision.DENY, definition.permissionPolicy().evaluate("any"));
            assertNotNull(definition.contextPipeline());
        }
    }

    @Test
    void bothBuildersValidateBudgetsImmediatelyAndResetNullableDefaults() {
        var definition = AgentDefinition.builder("shop");
        var runtime = AgentRuntime.builder();
        assertThrows(IllegalArgumentException.class, () -> definition.maxStepsPerTurn(0));
        assertThrows(IllegalArgumentException.class, () -> runtime.maxStepsPerTurn(0));
        assertThrows(IllegalArgumentException.class, () -> definition.maxTotalTokensPerRun(-1));
        assertThrows(IllegalArgumentException.class, () -> runtime.maxTotalTokensPerRun(-1));
        assertThrows(IllegalArgumentException.class, () -> definition.maxHandoffsPerRun(0));
        assertThrows(IllegalArgumentException.class, () -> runtime.maxHandoffsPerRun(0));
        assertThrows(NullPointerException.class, () -> runtime.filterTools(null));
        var reset = definition.systemPrompt("hi").systemPrompt(null)
                .reasoningEffort(ReasoningEffort.HIGH).reasoningEffort(null)
                .cacheRetention(CacheRetention.LONG).cacheRetention(null).build();
        assertEquals("", reset.systemPrompt());
        assertEquals(ReasoningEffort.NONE, reset.reasoningEffort());
        assertEquals(CacheRetention.SHORT, reset.cacheRetention());
    }

    @Test
    void snapshotsAndRuntimeCopiesAreIndependent() {
        AgentTool read = tool("read");
        var pipeline = ContextPipeline.withDefaultCompactor();
        var builder = AgentDefinition.builder("support").model(MODEL).systemPrompt("original")
                .systemPromptSupplier(ctx -> fail("Supplier called at assembly"))
                .temperature(0.25).maxOutputTokens(512).reasoningEffort(ReasoningEffort.HIGH)
                .cacheRetention(CacheRetention.LONG).cacheKey("shared").tool(read)
                .toolProvider(ToolProvider.empty()).serverTool(ServerTool.webSearch())
                .permissionPolicy(PermissionPolicy.allowAll()).contextPipeline(pipeline)
                .maxStepsPerTurn(7).maxTotalTokensPerRun(1234).maxRunDuration(Duration.ofMinutes(3))
                .toolTimeout(Duration.ofSeconds(4)).inputGuardrail(ctx -> InputGuardrail.Result.allow())
                .outputStreamGuardrail(ctx -> fail("Guardrail opened at assembly"))
                .bufferOutputUntilParallelGuardrailsPass(false)
                .profile(AgentProfile.builder("sales").description("Sales").build())
                .defaultProfileId("sales").maxHandoffsPerRun(2);
        AgentDefinition original = builder.build();
        builder.clearTools().clearToolProviders().clearServerTools().clearInputGuardrails()
                .clearOutputStreamGuardrails().clearProfiles().systemPrompt("modified");
        assertSame(MODEL, original.model());
        assertThrows(UnsupportedOperationException.class, () -> original.tools().clear());
        assertThrows(UnsupportedOperationException.class, () -> original.toolProviders().clear());
        assertThrows(UnsupportedOperationException.class, () -> original.serverTools().clear());
        assertThrows(UnsupportedOperationException.class, () -> original.profiles().clear());
        assertThrows(UnsupportedOperationException.class, () -> original.inputGuardrails().clear());
        assertThrows(UnsupportedOperationException.class, () -> original.outputStreamGuardrails().clear());
        AgentDefinition copy = original.toBuilder().tool(tool("write")).build();
        try (var first = AgentRuntime.builder(copy).instanceId("node").build();
             var second = first.toBuilder().filterTools("write"::equals).build();
             var third = AgentRuntime.builder(copy).agentId("other").clearTools().build()) {
            assertEquals("support", second.agentId());
            assertNotEquals("node", second.instanceId());
            assertEquals("other", third.agentId());
            assertTrue(third.tools().isEmpty());
            assertEquals(List.of("write"), List.copyOf(second.tools().keySet()));
            assertEquals(List.of("read", "write"), List.copyOf(first.tools().keySet()));
            assertEquals(first.tools(), copy.tools());
            assertEquals(Map.of("read", read), original.tools());
            assertSame(MODEL, second.modelSpec());
            assertEquals("original", second.systemPrompt());
            assertSame(original.systemPromptSupplier(), second.systemPromptSupplier());
            assertEquals(0.25, second.temperature());
            assertEquals(512, second.maxOutputTokens());
            assertEquals(ReasoningEffort.HIGH, second.reasoningEffort());
            assertEquals(CacheRetention.LONG, second.cacheRetention());
            assertEquals("shared", second.cacheKey());
            assertEquals(1, first.toolProviders().size());
            assertEquals(List.of(ServerTool.webSearch()), second.serverTools());
            assertSame(original.permissionPolicy(), second.permissionPolicy());
            assertSame(pipeline, second.contextStrategy());
            assertEquals(7, second.maxStepsPerTurn());
            assertEquals(1234, second.maxTotalTokensPerRun());
            assertEquals(Duration.ofMinutes(3), second.maxRunDuration());
            assertEquals(Duration.ofSeconds(4), second.toolTimeout());
            assertEquals(1, second.inputGuardrails().size());
            assertEquals(1, second.outputStreamGuardrails().size());
            assertFalse(second.bufferOutputUntilParallelGuardrailsPass());
            assertTrue(second.profile("sales").isPresent());
            assertEquals("sales", second.defaultProfileId());
            assertEquals(2, second.maxHandoffsPerRun());
        }
    }

    @Test
    void filteringAffectsOnlyCurrentRootRegistrationsAndDefersResolution() {
        var calls = new AtomicInteger();
        AgentTool replacement = tool("keep_z");
        AgentTool dynamic = tool("keep_dynamic");
        var profile = AgentProfile.builder("sales").description("Sales").tool(tool("local")).build();
        var original = AgentDefinition.builder("sales").tools(tool("keep_z"), tool("hide"), tool("keep_a"), replacement)
                .profile(profile).serverTool(ServerTool.webSearch())
                .toolProvider(ctx -> {
                    calls.incrementAndGet();
                    return List.of(tool("hide_dynamic"), dynamic);
                }).toolProvider(ctx -> null).build();
        var filtered = original.filterTools(name -> name.startsWith("keep"));
        try (var runtime = AgentRuntime.builder(filtered).filterTools(name -> !name.equals("keep_a"))
                .tool(tool("later")).toolProvider(ToolProvider.of(tool("later_dynamic"))).build()) {
            assertEquals(0, calls.get());
            assertEquals(List.of("keep_z", "hide", "keep_a"), List.copyOf(original.tools().keySet()));
            assertEquals(List.of("keep_z", "keep_a"), List.copyOf(filtered.tools().keySet()));
            assertSame(replacement, runtime.tools().get("keep_z"));
            assertEquals(List.of(ServerTool.webSearch()), runtime.serverTools());
            var options = RunOptions.builder().extraTool(tool("extra")).build();
            var config = EffectiveRunConfig.resolve(runtime, options, null, null);
            var catalog = ResolvedToolCatalog.resolve(runtime, config, null);
            assertEquals(List.of("keep_z", "later", "extra", "keep_dynamic", "later_dynamic"),
                    catalog.allTools().stream().map(t -> t.spec().name()).toList());
            assertSame(dynamic, catalog.get("keep_dynamic"));
            assertEquals(1, calls.get());
            assertNotNull(ResolvedToolCatalog.resolve(runtime, profile, config, null).get("local"));
            assertEquals(2, original.toolProviders().get(0).resolve(null).size());
        }
    }

    @Test
    void draftCopyAndStructureChecksPrecedeEnvironmentBinding() {
        DefinitionDraft draft = new DefinitionDraft();
        draft.tool(tool("original"));
        draft.copy().filterTools(name -> false);
        assertTrue(draft.tools.containsKey("original"));
        var sales = AgentProfile.builder("sales").description("Sales").handoffTargets("billing").build();
        var billing = AgentProfile.builder("billing").description("Billing")
                .model(new ModelSpec("other", "vendor", ModelSpec.Protocol.OPENAI_RESPONSES,
                        4096, 512, null, null)).build();
        var builder = AgentDefinition.builder("shop").model(MODEL).profile(sales);
        assertThrows(IllegalStateException.class, builder::build);
        assertThrows(IllegalArgumentException.class, () -> builder.profile(sales));
        AgentDefinition definition = builder.profile(billing).build();
        assertThrows(IllegalStateException.class, () -> definition.toBuilder().defaultProfileId("missing").build());
        assertThrows(IllegalStateException.class, () -> definition.toBuilder().tool(tool("transfer_to_billing")).build());
        var runtime = AgentRuntime.builder(definition);
        assertThrows(IllegalStateException.class, () -> new AgentRuntime(runtime, () -> fail("Allocated executor")));
        runtime.modelBindingResolver((provider, model, effort, principal) -> Optional.empty());
        try (var valid = runtime.build()) {
            assertNotNull(valid.toolExecutor());
        }
        runtime.tool(tool("transfer_to_billing"));
        assertThrows(IllegalStateException.class, () -> new AgentRuntime(runtime, () -> fail("Allocated executor")));
    }

    private static AgentTool tool(String name) {
        ToolSpec spec = new ToolSpec(name, name, ProviderConfig.sharedObjectMapper().createObjectNode());
        return new AgentTool() {
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) { return ToolResult.ok(name); }
        };
    }
}
