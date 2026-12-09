package dev.openhusky.eval;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResolutionContext;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReplayToolProviderTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    private static ToolSpec noArgsSpec(String name, String desc) {
        return new ToolSpec(name, desc, ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
    }

    @Test
    void replaysDynamicMcpCassetteOfflineWithExcludeStaticToolsAndStepScopedMode(@TempDir Path tempDir) {
        AgentTool staticEcho = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("static_echo", "static"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) { return ToolResult.ok("static"); }
        };

        ObjectNode querySchema = ProviderConfig.sharedObjectMapper().createObjectNode();
        querySchema.put("type", "object");
        querySchema.putObject("properties").putObject("q").put("type", "string");

        AgentTool liveDynStep1 = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("mcp_search", "Search docs", querySchema); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.okWithState("found:rfc020", "search", Map.of("unlocked", true));
            }
        };
        AgentTool liveDynStep2 = new AgentTool() {
            @Override public ToolSpec spec() { return noArgsSpec("mcp_deploy", "Deploy artifact"); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("deployed-ok");
            }
        };

        // 1. Record a real trajectory with static + state-unlocked dynamic tools
        InMemoryTrajectorySink sink = new InMemoryTrajectorySink();
        AtomicInteger recordStep = new AtomicInteger();
        LlmProvider liveLlm = (req, sig, onEvent) -> {
            int s = recordStep.incrementAndGet();
            if (s == 1) {
                var am = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "mcp_search", "{\"q\":\"rfc020\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            if (s == 2) {
                var am = new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c2", "mcp_deploy", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Search + Deploy succeeded"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime.Builder recordBuilder = AgentRuntime.builder()
                .provider(liveLlm)
                .model(MODEL)
                .tool(staticEcho)
                .toolProvider(ctx -> ctx.stateValue("search", "unlocked", Boolean.class).orElse(false)
                        ? List.of(liveDynStep1, liveDynStep2)
                        : List.of(liveDynStep1))
                .permissionPolicy(PermissionPolicy.allowAll());
        OpenHuskyEval.installRecorder(recordBuilder, sink);
        AgentRuntime recordRuntime = recordBuilder.build();

        RunResult recordedRun = recordRuntime.openSession("s-rec", Principal.of("alice")).prompt("search and deploy");
        assertEquals("Search + Deploy succeeded", recordedRun.finalText());
        assertEquals(1, sink.cassettes().size());
        TrajectoryCassette cassette = sink.cassettes().get(0);

        Path jsonlFile = tempDir.resolve("dyn-cassette.jsonl");
        TrajectoryCodec.writeAll(jsonlFile, List.of(cassette));

        // 2. Offline replay in union mode with excludeStaticTools (no live MCP tools attached!)
        AgentRuntime baseReplayRuntime = AgentRuntime.builder()
                .model(MODEL)
                .tool(staticEcho)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        ReplayToolProvider unionProvider = ReplayToolProvider.builder()
                .fromJsonl(jsonlFile)
                .excludeStaticTools(baseReplayRuntime)
                .build();

        ReplayToolInterceptor replayTools = ReplayToolInterceptor.fromCassette(cassette);
        AgentRuntime offlineRuntime = baseReplayRuntime.toBuilder()
                .provider(ReplayLlmProvider.fromCassette(cassette))
                .toolProvider(unionProvider)
                .toolInterceptor(replayTools)
                .build();

        RunResult replayed = offlineRuntime.openSession("s-replay-union", Principal.of("alice"))
                .prompt("search and deploy");
        assertEquals("Search + Deploy succeeded", replayed.finalText());
        assertEquals(2, replayTools.replayHits());

        // 3. Step-scoped mode replays exact per-step dynamic tool sets and clamps on extra calls
        ReplayToolProvider stepProvider = ReplayToolProvider.builder()
                .fromCassette(cassette)
                .excludeToolNames("static_echo")
                .stepScoped(true)
                .build();

        ToolResolutionContext dummyCtx = new ToolResolutionContext("s1", Principal.anonymous(), MODEL, Map.of(), Map.of());
        List<String> step0 = stepProvider.resolve(dummyCtx).stream().map(t -> t.spec().name()).toList();
        List<String> step1 = stepProvider.resolve(dummyCtx).stream().map(t -> t.spec().name()).toList();
        List<String> step2 = stepProvider.resolve(dummyCtx).stream().map(t -> t.spec().name()).toList();
        List<String> clamped = stepProvider.resolve(dummyCtx).stream().map(t -> t.spec().name()).toList();

        assertEquals(List.of("mcp_search"), step0);
        assertEquals(List.of("mcp_deploy", "mcp_search"), step1);
        assertEquals(List.of("mcp_deploy", "mcp_search"), step2);
        assertEquals(step2, clamped);

        stepProvider.resetStepCursor();
        assertEquals(List.of("mcp_search"),
                stepProvider.resolve(dummyCtx).stream().map(t -> t.spec().name()).toList());
    }

    @Test
    void synthesizesFallbackSpecsFromRecordedToolCallsAndFailsClosedWithoutInterceptor() {
        TrajectoryCassette synthetic = TrajectoryCassette.builder("t-synth", "s-synth")
                .steps(List.of(new RecordedStep(
                        1, Instant.now(), 5L, 2L, 3L,
                        new RecordedRequest(MODEL, "", List.of(), List.of(), null, null, null, null, null, null),
                        new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()),
                        null, null)))
                .toolCalls(List.of(new RecordedToolCall(
                        1, "tc1", "synthetic_remote_tool", "{}", "{}", null,
                        ApprovalOutcome.AUTO_ALLOWED, 0L, 1L, false, ToolResult.ok("ok"), null, null)))
                .build();

        ReplayToolProvider provider = ReplayToolProvider.fromCassette(synthetic);
        ToolResolutionContext ctx = new ToolResolutionContext("s1", Principal.anonymous(), MODEL, Map.of(), Map.of());
        List<AgentTool> stubs = provider.resolve(ctx);
        assertEquals(1, stubs.size());
        AgentTool stub = stubs.get(0);
        assertEquals("synthetic_remote_tool", stub.spec().name());
        assertEquals("object", stub.spec().inputSchema().path("type").asText());
        assertFalse(stub.readOnly());

        // Executing stub directly without ReplayToolInterceptor MUST fail closed with IllegalStateException
        ToolContext tc = new ToolContext("s1", "r1", "tc1", Principal.anonymous(), AbortSignal.none(), null, Map.of());
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> stub.execute(tc, Map.of()));
        assertTrue(ex.getMessage().contains("ReplayToolInterceptor"));
    }
}
