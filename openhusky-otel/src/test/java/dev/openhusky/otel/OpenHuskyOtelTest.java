package dev.openhusky.otel;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.subagent.SubagentTool;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class OpenHuskyOtelTest {

    @RegisterExtension
    static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

    private static final ModelSpec MODEL = new ModelSpec(
            "gpt-4o-test",
            "openai",
            ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000,
            4_096,
            ModelSpec.Capabilities.full(),
            ModelSpec.Pricing.ZERO
    );

    @BeforeEach
    void clearSpans() {
        OTEL.clearSpans();
    }

    @Test
    void recordsFullSpanTreeWithGenAiSemconvAndCacheTokens() {
        OpenTelemetry openTelemetry = OTEL.getOpenTelemetry();
        Tracer callerTracer = openTelemetry.getTracer("test.caller");

        AgentTool weatherTool = simpleTool("get_weather", ToolExecutionMode.SEQUENTIAL,
                (ctx, args) -> ToolResult.ok("Sunny 22C in " + args.get("city")));

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("call-1", "get_weather", "{\"city\":\"Tokyo\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE,
                        new TokenUsage(100, 25, 40, 10),
                        MODEL.id()
                );
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("It is sunny in Tokyo."),
                    StopReason.END_TURN,
                    new TokenUsage(150, 30, 80, 0),
                    MODEL.id()
            );
        };

        AgentRuntime.Builder builder = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .temperature(0.25)
                .maxOutputTokens(1024)
                .tool(weatherTool)
                .permissionPolicy(PermissionPolicy.allowAll());

        OpenHuskyOtel.install(builder, openTelemetry, OpenHuskyOtelConfig.builder()
                .agentName("weather-bot")
                .build());

        AgentRuntime runtime = builder.build();
        Principal alice = Principal.of("alice", "tenant-42");

        Span callerSpan = callerTracer.spanBuilder("http.request").startSpan();
        RunResult result;
        try (Scope ignored = callerSpan.makeCurrent()) {
            AgentSession session = runtime.openSession("conv-123", alice);
            result = session.prompt("Weather in Tokyo?");
        } finally {
            callerSpan.end();
        }
        assertEquals("It is sunny in Tokyo.", result.finalText());
        assertFalse(Span.current().getSpanContext().isValid());

        List<SpanData> spans = OTEL.getSpans();
        SpanData caller = findSingle(spans, "http.request");
        SpanData invoke = findSingle(spans, "invoke_agent weather-bot");
        SpanData tool = findSingle(spans, "execute_tool get_weather");
        List<SpanData> chats = spans.stream().filter(s -> s.getName().equals("chat gpt-4o-test")).toList();
        assertEquals(2, chats.size());

        // Trace & Parent hierarchy
        assertEquals(caller.getTraceId(), invoke.getTraceId());
        assertEquals(caller.getSpanId(), invoke.getParentSpanId());
        assertEquals(SpanKind.INTERNAL, invoke.getKind());
        assertEquals(invoke.getSpanId(), tool.getParentSpanId());
        assertEquals(SpanKind.INTERNAL, tool.getKind());
        for (SpanData chat : chats) {
            assertEquals(invoke.getTraceId(), chat.getTraceId());
            assertEquals(invoke.getSpanId(), chat.getParentSpanId());
            assertEquals(SpanKind.CLIENT, chat.getKind());
            assertEquals("chat", attr(chat, "gen_ai.operation.name"));
            assertEquals("openai", attr(chat, "gen_ai.provider.name"));
            assertEquals("openai", attr(chat, "gen_ai.system"));
            assertEquals("gpt-4o-test", attr(chat, "gen_ai.request.model"));
            assertEquals("gpt-4o-test", attr(chat, "gen_ai.response.model"));
            assertEquals(0.25, chat.getAttributes().get(AttributeKey.doubleKey("gen_ai.request.temperature")));
            assertEquals(1024L, chat.getAttributes().get(AttributeKey.longKey("gen_ai.request.max_tokens")));
        }

        // Run attributes & aggregated usage
        assertEquals("invoke_agent", attr(invoke, "gen_ai.operation.name"));
        assertEquals("weather-bot", attr(invoke, "gen_ai.agent.name"));
        assertEquals("conv-123", attr(invoke, "gen_ai.conversation.id"));
        assertEquals("tenant-42", attr(invoke, "openhusky.tenant.id"));
        assertEquals("alice", attr(invoke, "openhusky.principal.id"));
        assertEquals("COMPLETED", attr(invoke, "openhusky.termination.reason"));
        assertEquals("END_TURN", attr(invoke, "openhusky.stop.reason"));
        assertEquals(250L, invoke.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens")));
        assertEquals(55L, invoke.getAttributes().get(AttributeKey.longKey("gen_ai.usage.output_tokens")));
        assertEquals(120L, invoke.getAttributes().get(AttributeKey.longKey("gen_ai.usage.cache_read.input_tokens")));
        assertEquals(10L, invoke.getAttributes().get(AttributeKey.longKey("gen_ai.usage.cache_creation.input_tokens")));

        // PII safety by default
        assertNull(attr(tool, "gen_ai.tool.call.arguments"));
        assertNull(attr(tool, "gen_ai.tool.call.result"));
    }

    @Test
    void parallelVirtualThreadToolsShareRunParentLinkDownstreamSpansAndLeakNoContextOnAbortOrTimeout() throws Exception {
        OpenTelemetry openTelemetry = OTEL.getOpenTelemetry();
        Tracer downstreamTracer = openTelemetry.getTracer("test.downstream");

        CountDownLatch allEntered = new CountDownLatch(3);
        AgentTool parallelTool = simpleTool("p_work", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            allEntered.countDown();
            try {
                assertTrue(allEntered.await(3, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Span dbSpan = downstreamTracer.spanBuilder("db.query").startSpan();
            try (Scope ignored = dbSpan.makeCurrent()) {
                dbSpan.setAttribute("worker.id", String.valueOf(args.get("id")));
            } finally {
                dbSpan.end();
            }
            return ToolResult.ok("done-" + args.get("id"));
        });

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(
                                new ContentBlock.ToolCallBlock("c1", "p_work", "{\"id\":1}"),
                                new ContentBlock.ToolCallBlock("c2", "p_work", "{\"id\":2}"),
                                new ContentBlock.ToolCallBlock("c3", "p_work", "{\"id\":3}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("all-parallel-done"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime.Builder builder = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(parallelTool)
                .permissionPolicy(PermissionPolicy.allowAll());
        OpenHuskyOtel.install(builder, openTelemetry);
        AgentRuntime runtime = builder.build();

        RunResult res = runtime.openSession("p-sess", Principal.anonymous()).prompt("run 3 parallel");
        assertEquals("all-parallel-done", res.finalText());
        assertSame(Context.root(), Context.current());

        List<SpanData> spans = OTEL.getSpans();
        SpanData invoke = findSingle(spans, "invoke_agent");
        List<SpanData> toolSpans = spans.stream().filter(s -> s.getName().equals("execute_tool p_work")).toList();
        List<SpanData> dbSpans = spans.stream().filter(s -> s.getName().equals("db.query")).toList();
        assertEquals(3, toolSpans.size());
        assertEquals(3, dbSpans.size());

        for (SpanData toolSpan : toolSpans) {
            assertEquals(invoke.getTraceId(), toolSpan.getTraceId());
            assertEquals(invoke.getSpanId(), toolSpan.getParentSpanId());
        }
        var toolSpanIds = toolSpans.stream().map(SpanData::getSpanId).collect(java.util.stream.Collectors.toSet());
        for (SpanData dbSpan : dbSpans) {
            assertEquals(invoke.getTraceId(), dbSpan.getTraceId());
            assertTrue(toolSpanIds.contains(dbSpan.getParentSpanId()),
                    "Downstream span inside AgentTool.execute must parent under its execute_tool span");
        }

        // Verify zero Context.current() leakage after tool timeout & abort
        OTEL.clearSpans();
        CountDownLatch slowStarted = new CountDownLatch(1);
        AgentTool slowTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("slow_tool", "slow", com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode());
            }

            @Override
            public Duration timeout() {
                return Duration.ofMillis(80);
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                slowStarted.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ToolResult.ok("unreachable");
            }
        };

        AtomicInteger abortStep = new AtomicInteger();
        LlmProvider slowProvider = (req, sig, onEvent) -> {
            if (abortStep.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("s1", "slow_tool", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("after-timeout"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime.Builder timeoutBuilder = AgentRuntime.builder()
                .provider(slowProvider)
                .model(MODEL)
                .tool(slowTool)
                .permissionPolicy(PermissionPolicy.allowAll());
        OpenHuskyOtel.install(timeoutBuilder, openTelemetry);
        AgentRuntime timeoutRuntime = timeoutBuilder.build();

        RunResult timeoutResult = timeoutRuntime.openSession("timeout-sess", Principal.anonymous()).prompt("slow");
        assertEquals("after-timeout", timeoutResult.finalText());
        assertSame(Context.root(), Context.current());

        // Also test explicit session abort during tool execution
        OTEL.clearSpans();
        abortStep.set(0);
        CountDownLatch abortToolEntered = new CountDownLatch(1);
        AgentTool abortableTool = simpleTool("abort_tool", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            abortToolEntered.countDown();
            while (!ctx.abortSignal().isAborted()) {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            ctx.abortSignal().throwIfAborted();
            return ToolResult.ok("never");
        });
        AgentRuntime.Builder abortBuilder = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("a1", "abort_tool", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()))
                .model(MODEL)
                .tool(abortableTool)
                .permissionPolicy(PermissionPolicy.allowAll());
        OpenHuskyOtel.install(abortBuilder, openTelemetry);
        AgentRuntime abortRuntime = abortBuilder.build();
        AgentSession abortSession = abortRuntime.openSession("abort-sess", Principal.anonymous());
        Thread aborter = HuskyExecutors.startThread(() -> {
            try {
                if (abortToolEntered.await(3, TimeUnit.SECONDS)) {
                    abortSession.abort("user cancelled");
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        RunResult aborted = abortSession.prompt("go");
        aborter.join(2000);
        assertEquals(RunTerminationReason.ABORTED, aborted.terminationReason());
        assertSame(Context.root(), Context.current());
        SpanData abortedInvoke = findSingle(OTEL.getSpans(), "invoke_agent");
        assertEquals("ABORTED", attr(abortedInvoke, "openhusky.termination.reason"));
    }

    @Test
    void subagentSpansNestCleanlyUnderParentExecuteToolSpan() {
        OpenTelemetry openTelemetry = OTEL.getOpenTelemetry();
        InMemorySessionStore store = new InMemorySessionStore();

        LlmProvider childProvider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("child-result"),
                StopReason.END_TURN,
                new TokenUsage(12, 6, 0, 0),
                MODEL.id());

        AgentRuntime.Builder childBuilder = AgentRuntime.builder()
                .provider(childProvider)
                .model(MODEL)
                .sessionStore(store);
        OpenHuskyOtel.install(childBuilder, openTelemetry, OpenHuskyOtelConfig.builder()
                .agentName("child-researcher")
                .build());
        AgentRuntime childRuntime = childBuilder.build();

        SubagentTool subagent = SubagentTool.builder("research", "research subagent", childRuntime).build();

        AtomicInteger parentStep = new AtomicInteger();
        LlmProvider parentProvider = (req, sig, onEvent) -> {
            if (parentStep.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("sub-1", "research", "{\"task\":\"check\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("parent-complete"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime.Builder parentBuilder = AgentRuntime.builder()
                .provider(parentProvider)
                .model(MODEL)
                .sessionStore(store)
                .tool(subagent)
                .permissionPolicy(PermissionPolicy.allowAll());
        OpenHuskyOtel.install(parentBuilder, openTelemetry, OpenHuskyOtelConfig.builder()
                .agentName("parent-orchestrator")
                .build());
        AgentRuntime parentRuntime = parentBuilder.build();

        RunResult result = parentRuntime.openSession("parent-otel", Principal.of("u1")).prompt("delegate");
        assertEquals("parent-complete", result.finalText());

        List<SpanData> spans = OTEL.getSpans();
        SpanData parentInvoke = findSingle(spans, "invoke_agent parent-orchestrator");
        SpanData parentTool = findSingle(spans, "execute_tool research");
        SpanData childInvoke = findSingle(spans, "invoke_agent child-researcher");
        List<SpanData> chats = spans.stream().filter(s -> s.getName().equals("chat gpt-4o-test")).toList();
        SpanData childChat = chats.stream()
                .filter(c -> c.getParentSpanId().equals(childInvoke.getSpanId()))
                .findFirst()
                .orElseThrow();

        assertEquals(parentInvoke.getTraceId(), parentTool.getTraceId());
        assertEquals(parentInvoke.getSpanId(), parentTool.getParentSpanId());
        assertEquals(parentInvoke.getTraceId(), childInvoke.getTraceId());
        assertEquals(parentTool.getSpanId(), childInvoke.getParentSpanId());
        assertEquals(parentInvoke.getTraceId(), childChat.getTraceId());
        assertEquals(childInvoke.getSpanId(), childChat.getParentSpanId());
    }

    @Test
    void standaloneLlmInterceptorRecordsSuccessAndExceptions() {
        OpenTelemetry openTelemetry = OTEL.getOpenTelemetry();

        LlmClient okClient = LlmClient.of((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"),
                        StopReason.END_TURN,
                        new TokenUsage(30, 15, 5, 2),
                        "gpt-4o-actual"))
                .withInterceptor(OpenHuskyOtel.llmInterceptor(openTelemetry));

        ChatRequest req = ChatRequest.builder(MODEL)
                .messages(List.of(Message.UserMessage.of("hi")))
                .temperature(0.5)
                .maxOutputTokens(512)
                .build();
        ChatResponse okResp = okClient.complete(req, AbortSignal.none());
        assertEquals("ok", okResp.message().plainText());

        SpanData okSpan = findSingle(OTEL.getSpans(), "chat gpt-4o-test");
        assertEquals(SpanKind.CLIENT, okSpan.getKind());
        assertEquals("gpt-4o-actual", attr(okSpan, "gen_ai.response.model"));
        assertEquals(List.of("end_turn"), okSpan.getAttributes().get(AttributeKey.stringArrayKey("gen_ai.response.finish_reasons")));
        assertEquals(30L, okSpan.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens")));
        assertEquals(15L, okSpan.getAttributes().get(AttributeKey.longKey("gen_ai.usage.output_tokens")));
        assertEquals(5L, okSpan.getAttributes().get(AttributeKey.longKey("gen_ai.usage.cache_read.input_tokens")));
        assertEquals(2L, okSpan.getAttributes().get(AttributeKey.longKey("gen_ai.usage.cache_creation.input_tokens")));

        OTEL.clearSpans();
        LlmClient failingClient = LlmClient.of((r, sig, onEvent) -> {
            throw new IllegalStateException("upstream 503");
        }).withInterceptor(OpenHuskyOtel.llmInterceptor(openTelemetry));

        assertThrows(IllegalStateException.class, () -> failingClient.complete(req, AbortSignal.none()));
        SpanData errSpan = findSingle(OTEL.getSpans(), "chat gpt-4o-test");
        assertEquals(StatusCode.ERROR, errSpan.getStatus().getStatusCode());
        assertTrue(errSpan.getEvents().stream().anyMatch(e -> e.getName().equals("exception")));
        assertEquals(IllegalStateException.class.getName(), attr(errSpan, "error.type"));
    }

    @Test
    void respectsCaptureContentPiiSafetyToolErrorsLifecycleEventsAndLegacyToggle() {
        OpenTelemetry openTelemetry = OTEL.getOpenTelemetry();

        String longInput = "X".repeat(5_000);
        String longOutput = "Y".repeat(5_000);

        AgentTool failingTool = simpleTool("fail_tool", ToolExecutionMode.SEQUENTIAL,
                (ctx, args) -> ToolResult.error("bad:" + longOutput));

        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int n = step.incrementAndGet();
            if (n <= 3) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-" + n, "fail_tool",
                                "{\"secret\":\"" + longInput + "\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("recovered"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        // 1. captureContent=true, emitLegacyGenAiSystem=false, approval + doom loop lifecycle events
        AgentRuntime.Builder capturedBuilder = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(failingTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("fail_tool").build())
                .approvalHandler((req, sig) -> ApprovalDecision.approveForSession())
                .stepInterceptor(DoomLoopGuardInterceptor.builder().nudgeThreshold(2).breakThreshold(4).build());

        OpenHuskyOtel.install(capturedBuilder, openTelemetry, OpenHuskyOtelConfig.builder()
                .captureContent(true)
                .emitLegacyGenAiSystem(false)
                .recordLifecycleSpanEvents(true)
                .build());

        RunResult res = capturedBuilder.build().openSession("pii-on", Principal.anonymous()).prompt("go");
        assertEquals("recovered", res.finalText());

        List<SpanData> spans = OTEL.getSpans();
        SpanData invoke = findSingle(spans, "invoke_agent");
        assertNull(attr(invoke, "gen_ai.system"));
        assertEquals("openai", attr(invoke, "gen_ai.provider.name"));

        List<String> eventNames = invoke.getEvents().stream().map(EventData::getName).toList();
        assertTrue(eventNames.contains("openhusky.approval_requested"));
        assertTrue(eventNames.contains("openhusky.approval_resolved"));
        assertTrue(eventNames.contains("openhusky.doom_loop_detected"));

        SpanData toolSpan = spans.stream()
                .filter(s -> s.getName().equals("execute_tool fail_tool"))
                .findFirst()
                .orElseThrow();
        assertEquals(StatusCode.ERROR, toolSpan.getStatus().getStatusCode());
        assertEquals("tool_error", attr(toolSpan, "error.type"));
        String capturedArgs = attr(toolSpan, "gen_ai.tool.call.arguments");
        String capturedResult = attr(toolSpan, "gen_ai.tool.call.result");
        assertNotNull(capturedArgs);
        assertNotNull(capturedResult);
        assertTrue(capturedArgs.length() <= OtelRunState.MAX_CAPTURED_CHARS);
        assertTrue(capturedResult.length() <= OtelRunState.MAX_CAPTURED_CHARS);
        assertTrue(capturedResult.endsWith("...[truncated]"));

        // 2. captureContent=false omits arguments and results even on tool error
        OTEL.clearSpans();
        step.set(0);
        AgentRuntime.Builder safeBuilder = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(failingTool)
                .permissionPolicy(PermissionPolicy.allowAll());
        OpenHuskyOtel.install(safeBuilder, openTelemetry, OpenHuskyOtelConfig.defaults());
        safeBuilder.build().openSession("pii-off", Principal.anonymous()).prompt("go");

        SpanData safeTool = OTEL.getSpans().stream()
                .filter(s -> s.getName().equals("execute_tool fail_tool"))
                .findFirst()
                .orElseThrow();
        assertEquals(StatusCode.ERROR, safeTool.getStatus().getStatusCode());
        assertNull(attr(safeTool, "gen_ai.tool.call.arguments"));
        assertNull(attr(safeTool, "gen_ai.tool.call.result"));
    }

    private static AgentTool simpleTool(
            String name,
            ToolExecutionMode mode,
            java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn
    ) {
        ToolSpec spec = new ToolSpec(name, name,
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("type", "object"));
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

    private static SpanData findSingle(List<SpanData> spans, String name) {
        List<SpanData> matches = spans.stream().filter(s -> s.getName().equals(name)).toList();
        assertEquals(1, matches.size(), () -> "Expected 1 span named '" + name + "', got " + matches.size() + " in " + spans);
        return matches.get(0);
    }

    private static String attr(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }
}
