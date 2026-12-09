package dev.openhusky.eval;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TrajectoryRecorderAndCodecTest {

    private static final ModelSpec MODEL = new ModelSpec(
            "gpt-4o-eval",
            "openai",
            ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000,
            4_096,
            ModelSpec.Capabilities.full(),
            ModelSpec.Pricing.ZERO
    );

    @Test
    void recordsLosslessTrajectoryWithNullStateDeltaRedactionTraceCorrelationAndJsonlRoundTrip(@TempDir Path tempDir) {
        Path jsonlPath = tempDir.resolve("trajectories/runs.jsonl");

        // Tool that writes a state key AND deletes another key via null value, while receiving a sensitive api_key arg.
        AgentTool cartTool = simpleTool("update_cart", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            Map<String, Object> delta = new LinkedHashMap<>();
            delta.put("item", args.get("item"));
            delta.put("obsolete_coupon", null); // explicit null deletion!
            delta.put("api_key", "sk-secret-state-value");
            return new ToolResult(
                    List.of(new ContentBlock.TextBlock("{\"status\":\"ok\",\"access_token\":\"tok-live-999\"}")),
                    false,
                    "cart",
                    delta,
                    Map.of("authorization", "Bearer super-secret", "source", "inventory")
            );
        });

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                ContentBlock.ToolCallBlock call = new ContentBlock.ToolCallBlock(
                        "call-1",
                        "update_cart",
                        "{\"item\":\"husky-mug\",\"api_key\":\"sk-live-12345\",\"nested\":{\"password\":\"hunter2\"}}"
                );
                onEvent.accept(new StreamEvent.ThinkingDelta("Checking cart update."));
                onEvent.accept(new StreamEvent.ToolCallStart(0, call.id(), call.name()));
                onEvent.accept(new StreamEvent.ToolCallEnd(0, call));
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(ContentBlock.ThinkingBlock.of("Checking cart update."), call),
                                StopReason.TOOL_USE, new TokenUsage(100, 20, 10, 0), Map.of()),
                        StopReason.TOOL_USE,
                        new TokenUsage(100, 20, 10, 0),
                        MODEL.id()
                );
            }
            onEvent.accept(new StreamEvent.TextDelta("Cart updated!"));
            return new ChatResponse(
                    Message.AssistantMessage.text("Cart updated!"),
                    StopReason.END_TURN,
                    new TokenUsage(140, 12, 30, 5),
                    MODEL.id()
            );
        };

        TraceContext expectedTrace = new TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", true);

        try (JsonlFileTrajectorySink fileSink = new JsonlFileTrajectorySink(jsonlPath)) {
            AgentRuntime.Builder builder = AgentRuntime.builder()
                    .provider(provider)
                    .model(MODEL)
                    .systemPrompt("You are a store assistant.")
                    .temperature(0.2)
                    .maxOutputTokens(512)
                    .tool(cartTool)
                    .permissionPolicy(PermissionPolicy.failClosed().requireApproval("update_cart").build())
                    .approvalHandler((req, sig) -> ApprovalDecision.approveOnce());

            TrajectoryRecorder recorder = OpenHuskyEval.installRecorder(builder, fileSink,
                    TrajectoryRecorderConfig.builder()
                            .agentName("shop-agent")
                            .traceContextSupplier(() -> expectedTrace)
                            .metadata("env", "ci")
                            .metadata("secret", "do-not-leak")
                            .build());

            try (AgentRuntime runtime = builder.build()) {
                RunResult result = runtime.openSession("sess-record-1", Principal.of("u1", "t1"))
                        .prompt("Add husky-mug to cart");
                assertEquals("Cart updated!", result.finalText());
                assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
                assertEquals(0, recorder.activeRunCount(), "In-memory run buffer must be released on RunFinished");
                assertTrue(recorder.recordedTrajectoryId(result.runId()).isPresent());
            }

            List<TrajectoryCassette> reloaded = fileSink.readAll();
            assertEquals(1, reloaded.size());
            TrajectoryCassette cassette = reloaded.get(0);

            assertEquals(TrajectoryCassette.CURRENT_SCHEMA_VERSION, cassette.schemaVersion());
            assertEquals("sess-record-1", cassette.sessionId());
            assertEquals("shop-agent", cassette.agentName());
            assertEquals("gpt-4o-eval", cassette.model());
            assertEquals(expectedTrace, cassette.traceContext());
            assertEquals(RunTerminationReason.COMPLETED, cassette.terminationReason());
            assertEquals(StopReason.END_TURN, cassette.stopReason());
            assertEquals(new TokenUsage(240, 32, 40, 5), cassette.totalUsage());

            // Verify rendered ChatRequest snapshot fidelity
            assertEquals(2, cassette.steps().size());
            RecordedStep step1 = cassette.steps().get(0);
            assertEquals("You are a store assistant.", step1.request().systemPrompt());
            assertEquals(1, step1.request().tools().size());
            assertEquals("update_cart", step1.request().tools().get(0).name());
            assertEquals(0.2, step1.request().temperature());
            assertEquals(512, step1.request().maxOutputTokens());
            assertNotNull(step1.response());

            // Verify tool call capture, approval outcome, null-preserving stateDelta, AND default sensitive-key redaction
            assertEquals(1, cassette.toolCalls().size());
            RecordedToolCall tc = cassette.toolCalls().get(0);
            assertEquals("update_cart", tc.toolName());
            assertEquals(ApprovalOutcome.APPROVED, tc.approvalDecision());
            assertFalse(tc.rawArgumentsJson().contains("sk-live-12345"));
            assertFalse(tc.rawArgumentsJson().contains("hunter2"));
            assertTrue(tc.rawArgumentsJson().contains("[REDACTED]"));

            assertNotNull(tc.result());
            assertFalse(tc.result().plainText().contains("tok-live-999"));
            assertTrue(tc.result().plainText().contains("[REDACTED]"));
            assertEquals("cart", tc.result().stateNamespace());
            assertTrue(tc.result().stateDelta().containsKey("obsolete_coupon"),
                    "Explicit null key deletion in stateDelta MUST survive JSONL round-trip!");
            assertNull(tc.result().stateDelta().get("obsolete_coupon"));
            assertEquals("husky-mug", tc.result().stateDelta().get("item"));
            assertEquals("[REDACTED]", tc.result().stateDelta().get("api_key"));
            assertEquals("[REDACTED]", tc.result().details().get("authorization"));
            assertEquals("inventory", tc.result().details().get("source"));

            // Metadata redaction
            assertEquals("ci", cassette.metadata().get("env"));
            assertEquals("[REDACTED]", cassette.metadata().get("secret"));

            // Final state captured
            assertEquals("husky-mug", cassette.finalState().get("cart").get("item"));
            assertFalse(cassette.finalState().get("cart").containsKey("obsolete_coupon"));

            // Lifecycle events include RunStarted, StepFinished, ApprovalResolved, ToolCallFinished, RunFinished
            List<String> eventTypes = cassette.lifecycleEvents().stream().map(RecordedLifecycleEvent::type).toList();
            assertTrue(eventTypes.contains("RunStarted"));
            assertTrue(eventTypes.contains("StepFinished"));
            assertTrue(eventTypes.contains("ApprovalResolved"));
            assertTrue(eventTypes.contains("ToolCallFinished"));
            assertTrue(eventTypes.contains("RunFinished"));
        }
    }

    @Test
    void tailBasedFilterDropsUnsampledHealthyRunsAndKeepsErrorsSlowOrSampledRuns() {
        InMemoryTrajectorySink sink = new InMemoryTrajectorySink();
        AtomicBoolean sampled = new AtomicBoolean(false);
        AtomicBoolean failTool = new AtomicBoolean(false);
        AtomicInteger step = new AtomicInteger();

        AgentTool workTool = simpleTool("work", ToolExecutionMode.SEQUENTIAL, (ctx, args) ->
                failTool.get() ? ToolResult.error("boom") : ToolResult.ok("ok"));

        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() % 2 == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c-" + step.get(), "work", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime.Builder builder = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(workTool)
                .permissionPolicy(PermissionPolicy.allowAll());

        OpenHuskyEval.installRecorder(builder, sink, TrajectoryRecorderConfig.builder()
                .traceContextSupplier(() -> new TraceContext("trace-1", "span-1", sampled.get()))
                .filter(TrajectoryFilter.errorsOrSampled())
                .build());

        try (AgentRuntime rt = builder.build()) {
            // 1. Healthy + unsampled -> DROPPED by tail filter
            rt.openSession("s-drop", Principal.anonymous()).prompt("normal run");
            assertEquals(0, sink.size());

            // 2. Healthy + sampled -> KEPT
            sampled.set(true);
            rt.openSession("s-sampled", Principal.anonymous()).prompt("sampled run");
            assertEquals(1, sink.size());
            assertEquals("s-sampled", sink.last().orElseThrow().sessionId());

            // 3. Unsampled + tool error -> KEPT
            sampled.set(false);
            failTool.set(true);
            rt.openSession("s-err", Principal.anonymous()).prompt("error run");
            assertEquals(2, sink.size());
            assertEquals("s-err", sink.last().orElseThrow().sessionId());
        }

        // Verify errorsOrSlow filter directly
        TrajectoryFilter slowFilter = TrajectoryFilter.errorsOrSlow(Duration.ofMillis(500));
        TrajectoryCassette fastOk = TrajectoryCassette.builder("t1", "s1").durationMs(100).build();
        TrajectoryCassette slowOk = TrajectoryCassette.builder("t2", "s1").durationMs(750).build();
        assertFalse(slowFilter.shouldRecord(fastOk));
        assertTrue(slowFilter.shouldRecord(slowOk));
    }

    @Test
    void importsExistingSessionStoreBranchIntoSeedCassette() {
        InMemorySessionStore store = new InMemorySessionStore();
        String sid = "session-import-1";
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");

        SessionEntry e1 = store.appendToLeaf(sid, parent ->
                new SessionEntry.ModelChangeEntry("e1", parent, t0, "anthropic", "claude-sonnet-4", "MEDIUM"));
        SessionEntry e2 = store.appendToLeaf(sid, parent ->
                new SessionEntry.MessageEntry("e2", parent, t0.plusSeconds(1), Message.UserMessage.of("Check order 42")));
        SessionEntry e3 = store.appendToLeaf(sid, parent ->
                new SessionEntry.MessageEntry("e3", parent, t0.plusSeconds(2), new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-42", "lookup_order", "{\"orderId\":42}")),
                        StopReason.TOOL_USE, new TokenUsage(80, 15, 0, 0), Map.of())));
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("status", "SHIPPED");
        patch.put("pendingFlag", null);
        SessionEntry e4 = store.appendToLeaf(sid, parent ->
                new SessionEntry.StatePatchEntry("e4", parent, t0.plusSeconds(3), "order", patch));
        SessionEntry e5 = store.appendToLeaf(sid, parent ->
                new SessionEntry.MessageEntry("e5", parent, t0.plusSeconds(4), Message.ToolMessage.of(
                        ContentBlock.ToolResultBlock.text("tc-42", "lookup_order", "Order 42 shipped", false))));
        store.appendToLeaf(sid, parent ->
                new SessionEntry.MessageEntry("e6", parent, t0.plusSeconds(5), new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock("Order 42 is shipped.")),
                        StopReason.END_TURN, new TokenUsage(120, 10, 0, 0), Map.of())));

        assertNotNull(e1);
        assertNotNull(e2);
        assertNotNull(e3);
        assertNotNull(e4);
        assertNotNull(e5);

        TrajectoryCassette imported = SessionTrajectoryImporter.fromSessionStore(store, sid);
        assertEquals(sid, imported.sessionId());
        assertEquals("claude-sonnet-4", imported.model());
        assertEquals(2, imported.steps().size());
        assertEquals(1, imported.toolCalls().size());
        assertEquals(new TokenUsage(200, 25, 0, 0), imported.totalUsage());

        RecordedToolCall call = imported.toolCalls().get(0);
        assertEquals("lookup_order", call.toolName());
        assertEquals("{\"orderId\":42}", call.canonicalArgumentsJson());
        assertEquals("order", call.result().stateNamespace());
        assertEquals("SHIPPED", call.result().stateDelta().get("status"));
        assertTrue(call.result().stateDelta().containsKey("pendingFlag"));
        assertNull(call.result().stateDelta().get("pendingFlag"));
        assertEquals("SHIPPED", imported.finalState().get("order").get("status"));
    }

    @Test
    void recordsApprovedModifiedAndDeniedToolCallsAndReplaysModifiedArguments() {
        AtomicInteger realExecs = new AtomicInteger();
        AgentTool transferTool = simpleTool("transfer", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            realExecs.incrementAndGet();
            return ToolResult.ok("transferred:" + args.get("amount"));
        });
        AgentTool deleteTool = simpleTool("delete_all", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            realExecs.incrementAndGet();
            return ToolResult.ok("deleted");
        });

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("m-1", "transfer", "{\"amount\":1000}"),
                                new ContentBlock.ToolCallBlock("d-1", "delete_all", "{\"confirm\":true}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("finished"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        InMemoryTrajectorySink sink = new InMemoryTrajectorySink();
        AgentRuntime.Builder builder = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tools(transferTool, deleteTool)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .requireApproval("transfer", "delete_all")
                        .build())
                .approvalHandler((req, sig) -> {
                    if ("transfer".equals(req.toolName())) {
                        return ApprovalDecision.approveOnceWithModifiedArgs("{\"amount\":100}");
                    }
                    return ApprovalDecision.reject("too dangerous");
                });
        OpenHuskyEval.installRecorder(builder, sink, TrajectoryRecorderConfig.builder()
                .redactor(TrajectoryRedactor.noop())
                .build());

        try (AgentRuntime rt = builder.build()) {
            RunResult res = rt.openSession("mod-deny-sess", Principal.anonymous()).prompt("do both");
            assertEquals("finished", res.finalText());
        }
        assertEquals(1, realExecs.get());

        TrajectoryCassette cassette = sink.last().orElseThrow();
        assertEquals(2, cassette.toolCalls().size());
        RecordedToolCall modifiedCall = cassette.toolCalls().get(0);
        assertEquals("transfer", modifiedCall.toolName());
        assertEquals(ApprovalOutcome.APPROVED_MODIFIED, modifiedCall.approvalDecision());
        assertEquals("{\"amount\":100}", modifiedCall.effectiveArgumentsJson());

        RecordedToolCall deniedCall = cassette.toolCalls().get(1);
        assertEquals("delete_all", deniedCall.toolName());
        assertEquals(ApprovalOutcome.DENIED, deniedCall.approvalDecision());
        assertTrue(deniedCall.isError());

        // Replay indexes the effective modified arguments and ignores DENIED entries
        ReplayToolInterceptor replay = ReplayToolInterceptor.fromCassette(cassette);
        assertEquals(1, replay.remainingStubCount());
        ToolContext tc = new ToolContext("s", "r", "m-1", Principal.anonymous(), null, null, Map.of());
        ToolResult replayed = replay.intercept(
                new dev.openhusky.core.interceptor.ToolInterceptor.Invocation(
                        transferTool, tc, Map.of("amount", 100)),
                inv -> {
                    throw new AssertionError("Should not invoke real tool");
                });
        assertEquals("transferred:100", replayed.plainText());
    }

    @Test
    void recordsAndImportsAgentHandoffLifecycleEvents() {
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("h1", "transfer_to_billing", "{\"reason\":\"invoice\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("billed"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        var triage = dev.openhusky.core.handoff.AgentProfile.builder("triage")
                .description("Triage")
                .handoffTarget("billing")
                .build();
        var billing = dev.openhusky.core.handoff.AgentProfile.builder("billing")
                .description("Billing")
                .build();

        InMemorySessionStore store = new InMemorySessionStore();
        InMemoryTrajectorySink sink = new InMemoryTrajectorySink();
        AgentRuntime.Builder builder = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .profile(triage)
                .profile(billing)
                .defaultProfileId("triage");
        OpenHuskyEval.installRecorder(builder, sink);

        try (AgentRuntime rt = builder.build()) {
            assertEquals("billed", rt.openSession("eval-handoff-1", Principal.anonymous()).prompt("refund").finalText());
        }

        TrajectoryCassette recorded = sink.last().orElseThrow();
        RecordedLifecycleEvent recordedHandoff = recorded.lifecycleEvents().stream()
                .filter(e -> "AgentHandoff".equals(e.type()))
                .findFirst().orElseThrow();
        assertEquals("triage", recordedHandoff.attributes().get("fromProfileId"));
        assertEquals("billing", recordedHandoff.attributes().get("toProfileId"));
        assertEquals("invoice", recordedHandoff.attributes().get("reason"));
        assertEquals(1, recordedHandoff.attributes().get("handoffCount"));

        TrajectoryCassette imported = SessionTrajectoryImporter.fromSessionStore(store, "eval-handoff-1");
        RecordedLifecycleEvent importedHandoff = imported.lifecycleEvents().stream()
                .filter(e -> "AgentHandoff".equals(e.type()))
                .findFirst().orElseThrow();
        assertEquals("triage", importedHandoff.attributes().get("fromProfileId"));
        assertEquals("billing", importedHandoff.attributes().get("toProfileId"));
        assertEquals("invoice", importedHandoff.attributes().get("reason"));
    }

    private static AgentTool simpleTool(
            String name,
            ToolExecutionMode mode,
            java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn
    ) {
        ToolSpec spec = new ToolSpec(name, name, JsonNodeFactory.instance.objectNode().put("type", "object"));
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolExecutionMode executionMode() {
                return mode;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }
}
