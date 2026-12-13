package dev.openhusky.otel;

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
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.TurnSubmission;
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

import java.time.Clock;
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
    void durableInstallationInheritsTheRuntimeAgentId() {
        var sessions = new InMemorySessionStore();
        var leases = new InMemorySessionLeaseManager();
        var approvals = new InMemoryApprovalStore();
        var turns = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        try (var runtime = AgentRuntime.builder().agentId("orders").model(MODEL)
                .provider((req, signal, events) -> new ChatResponse(Message.AssistantMessage.text("ok"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()))
                .sessionStore(sessions).leaseManager(leases).turnStore(turns).approvalStore(approvals)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(turns, sessions)).build();
             var worker = OpenHuskyOtel.install(DurableTurnRuntime.builder(runtime), OTEL.getOpenTelemetry())
                     .autoStart(false).build()) {
            worker.submit(Principal.of("alice"), TurnSubmission.text("orders-session", "hello"));
            assertTrue(worker.processNextTurnOnce());
            assertEquals("orders", attr(findSingle(OTEL.getSpans(), "durable_turn"), "gen_ai.agent.name"));
        }
    }

    @Test
    void usesLogicalAgentIdUnlessAnExplicitNameIsConfigured() {
        for (String name : List.of("support", "explicit")) {
            var builder = AgentRuntime.builder().agentId("support").model(MODEL)
                    .provider((req, signal, events) -> new ChatResponse(Message.AssistantMessage.text("ok"),
                            StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()));
            var config = OpenHuskyOtelConfig.builder().agentName(name.equals("support") ? null : name).build();
            try (var runtime = OpenHuskyOtel.install(builder, OTEL.getOpenTelemetry(), config).build()) {
                runtime.openSession().prompt("hello");
                assertEquals(name, attr(findSingle(OTEL.getSpans(), "invoke_agent " + name), "gen_ai.agent.name"));
            }
        }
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

    @Test
    void recordsLlmTimingToolTimingEagerFlagCancelTelemetryAndNoProgress() throws Exception {
        OpenTelemetry openTelemetry = OTEL.getOpenTelemetry();

        // 1. Standalone OtelLlmInterceptor: ttft_ms, generation_ms, total_ms, gen_ai.client.first_token
        LlmClient streamingClient = LlmClient.of((req, sig, onEvent) -> {
            sleepQuietly(35);
            onEvent.accept(new StreamEvent.TextDelta("hi "));
            sleepQuietly(35);
            onEvent.accept(new StreamEvent.TextDelta("there"));
            return new ChatResponse(Message.AssistantMessage.text("hi there"),
                    StopReason.END_TURN, new TokenUsage(10, 4, 0, 0), MODEL.id());
        }).withInterceptor(OpenHuskyOtel.llmInterceptor(openTelemetry));

        streamingClient.stream(
                ChatRequest.builder(MODEL).messages(List.of(Message.UserMessage.of("hello"))).build(),
                AbortSignal.none(),
                ev -> {});

        SpanData llmSpan = findSingle(OTEL.getSpans(), "chat gpt-4o-test");
        Long llmTtft = llmSpan.getAttributes().get(AttributeKey.longKey("openhusky.llm.ttft_ms"));
        Long llmGen = llmSpan.getAttributes().get(AttributeKey.longKey("openhusky.llm.generation_ms"));
        Long llmTotal = llmSpan.getAttributes().get(AttributeKey.longKey("openhusky.llm.total_ms"));
        assertNotNull(llmTtft);
        assertNotNull(llmGen);
        assertNotNull(llmTotal);
        assertTrue(llmTtft >= 20L, "Expected openhusky.llm.ttft_ms >= 20, got " + llmTtft);
        assertTrue(llmGen >= 20L, "Expected openhusky.llm.generation_ms >= 20, got " + llmGen);
        assertEquals(llmTotal, llmTtft + llmGen);
        assertTrue(llmSpan.getEvents().stream().anyMatch(e -> e.getName().equals("gen_ai.client.first_token")));

        // 2. Full AgentRuntime: step timing + first_token, eager tool + approved sequential tool timing, run.duration_ms
        OTEL.clearSpans();
        AgentTool eagerRead = simpleTool("eager_read", ToolExecutionMode.PARALLEL_SAFE, (ctx, args) -> {
            sleepQuietly(25);
            return ToolResult.ok("read-ok");
        });
        AgentTool approvedWrite = simpleTool("approved_write", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            sleepQuietly(25);
            return ToolResult.ok("write-ok");
        });

        AtomicInteger step = new AtomicInteger();
        LlmProvider runtimeProvider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                ContentBlock.ToolCallBlock c1 = new ContentBlock.ToolCallBlock("c-eager", "eager_read", "{}");
                ContentBlock.ToolCallBlock c2 = new ContentBlock.ToolCallBlock("c-write", "approved_write", "{}");
                sleepQuietly(25);
                onEvent.accept(new StreamEvent.ToolCallStart(0, c1.id(), c1.name()));
                onEvent.accept(new StreamEvent.ToolCallEnd(0, c1));
                sleepQuietly(25);
                onEvent.accept(new StreamEvent.ToolCallStart(1, c2.id(), c2.name()));
                onEvent.accept(new StreamEvent.ToolCallEnd(1, c2));
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(c1, c2), StopReason.TOOL_USE, new TokenUsage(20, 10, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(20, 10, 0, 0), MODEL.id());
            }
            onEvent.accept(new StreamEvent.TextDelta("done"));
            return new ChatResponse(Message.AssistantMessage.text("done"),
                    StopReason.END_TURN, new TokenUsage(25, 5, 0, 0), MODEL.id());
        };

        AgentRuntime.Builder rtBuilder = AgentRuntime.builder()
                .provider(runtimeProvider)
                .model(MODEL)
                .tools(eagerRead, approvedWrite)
                .permissionPolicy(PermissionPolicy.failClosed()
                        .allow("eager_read")
                        .requireApproval("approved_write")
                        .build())
                .approvalHandler((req, sig) -> {
                    sleepQuietly(45);
                    return ApprovalDecision.approveOnce();
                })
                .eagerToolExecution(true);
        OpenHuskyOtel.install(rtBuilder, openTelemetry);

        try (AgentRuntime rt = rtBuilder.build()) {
            RunResult res = rt.openSession("otel-timing-1", Principal.anonymous()).prompt("go");
            assertEquals("done", res.finalText());
        }

        List<SpanData> rtSpans = OTEL.getSpans();
        SpanData invokeSpan = findSingle(rtSpans, "invoke_agent");
        Long runDurationMs = invokeSpan.getAttributes().get(AttributeKey.longKey("openhusky.run.duration_ms"));
        assertNotNull(runDurationMs);
        assertTrue(runDurationMs >= 0L);

        SpanData step1Chat = rtSpans.stream()
                .filter(s -> s.getName().equals("chat gpt-4o-test")
                        && Long.valueOf(1L).equals(s.getAttributes().get(AttributeKey.longKey("openhusky.step.index"))))
                .findFirst()
                .orElseThrow();
        assertTrue(step1Chat.getAttributes().get(AttributeKey.longKey("openhusky.llm.ttft_ms")) >= 15L);
        assertTrue(step1Chat.getAttributes().get(AttributeKey.longKey("openhusky.llm.generation_ms")) >= 15L);
        assertTrue(step1Chat.getAttributes().get(AttributeKey.longKey("openhusky.llm.total_ms")) >= 30L);
        assertTrue(step1Chat.getEvents().stream().anyMatch(e -> e.getName().equals("gen_ai.client.first_token")));

        SpanData eagerToolSpan = findSingle(rtSpans, "execute_tool eager_read");
        assertEquals(Boolean.TRUE, eagerToolSpan.getAttributes().get(AttributeKey.booleanKey("openhusky.tool.eager")));
        assertEquals(0L, eagerToolSpan.getAttributes().get(AttributeKey.longKey("openhusky.tool.approval_wait_ms")));
        assertTrue(eagerToolSpan.getAttributes().get(AttributeKey.longKey("openhusky.tool.execution_ms")) >= 15L);

        SpanData approvedToolSpan = findSingle(rtSpans, "execute_tool approved_write");
        assertEquals(Boolean.FALSE, approvedToolSpan.getAttributes().get(AttributeKey.booleanKey("openhusky.tool.eager")));
        assertTrue(approvedToolSpan.getAttributes().get(AttributeKey.longKey("openhusky.tool.approval_wait_ms")) >= 35L);
        assertTrue(approvedToolSpan.getAttributes().get(AttributeKey.longKey("openhusky.tool.execution_ms")) >= 15L);

        // 3. Aborted run: cancel stop/cleanup latency attributes & 3 cancel span events
        OTEL.clearSpans();
        CountDownLatch entered = new CountDownLatch(1);
        AgentTool waitTool = simpleTool("wait_cancel", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> {
            entered.countDown();
            while (!ctx.abortSignal().isAborted()) {
                sleepQuietly(5);
            }
            ctx.abortSignal().throwIfAborted();
            return ToolResult.ok("never");
        });
        AgentRuntime.Builder cancelBuilder = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c-wait", "wait_cancel", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()))
                .model(MODEL)
                .tool(waitTool)
                .permissionPolicy(PermissionPolicy.allowAll());
        OpenHuskyOtel.install(cancelBuilder, openTelemetry);
        try (AgentRuntime cancelRt = cancelBuilder.build()) {
            AgentSession s = cancelRt.openSession("otel-cancel-1", Principal.anonymous());
            Thread aborter = HuskyExecutors.startThread(() -> {
                try {
                    if (entered.await(2, TimeUnit.SECONDS)) {
                        s.abort("cancel test");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });
            RunResult aborted = s.prompt("go");
            aborter.join(2000);
            assertEquals(RunTerminationReason.ABORTED, aborted.terminationReason());
        }

        SpanData cancelInvoke = findSingle(OTEL.getSpans(), "invoke_agent");
        assertNotNull(cancelInvoke.getAttributes().get(AttributeKey.longKey("openhusky.cancel.stop_latency_ms")));
        assertNotNull(cancelInvoke.getAttributes().get(AttributeKey.longKey("openhusky.cancel.cleanup_latency_ms")));
        List<String> cancelEvents = cancelInvoke.getEvents().stream().map(EventData::getName).toList();
        assertTrue(cancelEvents.contains("openhusky.cancel_accepted"));
        assertTrue(cancelEvents.contains("openhusky.output_stopped"));
        assertTrue(cancelEvents.contains("openhusky.cleanup_completed"));

        // 4. DoomLoop BREAK -> openhusky.run.termination_reason = "NO_PROGRESS"
        OTEL.clearSpans();
        AtomicInteger loopSeq = new AtomicInteger();
        AgentTool loopTool = simpleTool("loop_tool", ToolExecutionMode.SEQUENTIAL, (ctx, args) -> ToolResult.ok("same"));
        AgentRuntime.Builder noProgressBuilder = AgentRuntime.builder()
                .provider((req, sig, onEvent) -> new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("l-" + loopSeq.incrementAndGet(), "loop_tool", "{\"k\":1}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id()))
                .model(MODEL)
                .tool(loopTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .stepInterceptor(DoomLoopGuardInterceptor.builder().nudgeThreshold(2).breakThreshold(3).build());
        OpenHuskyOtel.install(noProgressBuilder, openTelemetry);
        try (AgentRuntime noProgressRt = noProgressBuilder.build()) {
            RunResult noProgress = noProgressRt.openSession("otel-noprogress-1", Principal.anonymous()).prompt("loop");
            assertEquals(RunTerminationReason.NO_PROGRESS, noProgress.terminationReason());
        }

        SpanData noProgressInvoke = findSingle(OTEL.getSpans(), "invoke_agent");
        assertEquals("NO_PROGRESS", attr(noProgressInvoke, "openhusky.run.termination_reason"));
        assertEquals("NO_PROGRESS", attr(noProgressInvoke, "openhusky.termination.reason"));
    }

    @Test
    void supportsContentCaptureModesPartsSerializationTruncationAndTrajectoryCorrelation() throws Exception {
        OpenTelemetry openTelemetry = OTEL.getOpenTelemetry();
        var mapper = dev.openhusky.ai.transport.ProviderConfig.sharedObjectMapper();

        // Verify backward-compatible 4-arg constructor
        OpenHuskyOtelConfig legacyOn = new OpenHuskyOtelConfig("legacy-agent", true, true, false);
        assertEquals(OpenHuskyOtelConfig.ContentCaptureMode.SPAN_ONLY, legacyOn.contentCaptureMode());
        assertTrue(legacyOn.captureContent());
        assertEquals(OpenHuskyOtelConfig.DEFAULT_MAX_CAPTURED_CHARS, legacyOn.maxCapturedChars());

        OpenHuskyOtelConfig legacyOff = new OpenHuskyOtelConfig("legacy-agent", false, true, true);
        assertEquals(OpenHuskyOtelConfig.ContentCaptureMode.NO_CONTENT, legacyOff.contentCaptureMode());
        assertFalse(legacyOff.captureContent());

        AgentTool calcTool = simpleTool("calc", ToolExecutionMode.SEQUENTIAL,
                (ctx, args) -> ToolResult.ok("{\"answer\":42}"));

        // 1. SPAN_ONLY + trajectoryUriResolver
        OTEL.clearSpans();
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        ContentBlock.ThinkingBlock.of("Let me calculate."),
                                        new ContentBlock.ToolCallBlock("tc-1", "calc", "{\"expr\":\"6*7\"}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE,
                        new TokenUsage(20, 10, 0, 0),
                        MODEL.id()
                );
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("The answer is 42."),
                    StopReason.END_TURN,
                    new TokenUsage(30, 8, 0, 0),
                    MODEL.id()
            );
        };

        AgentRuntime.Builder spanOnlyBuilder = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .systemPrompt("You are a math assistant.")
                .tool(calcTool)
                .permissionPolicy(PermissionPolicy.allowAll());
        OpenHuskyOtel.install(spanOnlyBuilder, openTelemetry, OpenHuskyOtelConfig.builder()
                .agentName("math-agent")
                .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.SPAN_ONLY)
                .trajectoryUriResolver(runId -> "s3://trajectories/prod/" + runId + ".jsonl")
                .build());

        RunResult spanOnlyResult = spanOnlyBuilder.build()
                .openSession("otel-span-only", Principal.anonymous())
                .prompt("What is 6*7?");
        assertEquals("The answer is 42.", spanOnlyResult.finalText());

        List<SpanData> spanOnlySpans = OTEL.getSpans();
        SpanData invoke = findSingle(spanOnlySpans, "invoke_agent math-agent");
        assertEquals("s3://trajectories/prod/" + spanOnlyResult.runId() + ".jsonl",
                attr(invoke, "openhusky.trajectory.uri"));
        assertEquals(spanOnlyResult.runId(), attr(invoke, "openhusky.trajectory.id"));

        SpanData step1Chat = spanOnlySpans.stream()
                .filter(s -> s.getName().equals("chat gpt-4o-test")
                        && Long.valueOf(1L).equals(s.getAttributes().get(AttributeKey.longKey("openhusky.step.index"))))
                .findFirst().orElseThrow();
        var sysNode = mapper.readTree(attr(step1Chat, "gen_ai.system_instructions"));
        assertEquals("text", sysNode.get(0).get("type").asText());
        assertEquals("You are a math assistant.", sysNode.get(0).get("content").asText());

        var toolsNode = mapper.readTree(attr(step1Chat, "gen_ai.tool.definitions"));
        assertEquals("function", toolsNode.get(0).get("type").asText());
        assertEquals("calc", toolsNode.get(0).get("name").asText());

        var inNode = mapper.readTree(attr(step1Chat, "gen_ai.input.messages"));
        assertEquals("user", inNode.get(0).get("role").asText());
        assertEquals("What is 6*7?", inNode.get(0).get("parts").get(0).get("content").asText());

        var outNode = mapper.readTree(attr(step1Chat, "gen_ai.output.messages"));
        assertEquals("assistant", outNode.get(0).get("role").asText());
        assertEquals("tool_use", outNode.get(0).get("finish_reason").asText());
        assertEquals("reasoning", outNode.get(0).get("parts").get(0).get("type").asText());
        assertEquals("tool_call", outNode.get(0).get("parts").get(1).get("type").asText());
        assertEquals("calc", outNode.get(0).get("parts").get(1).get("name").asText());
        assertNull(step1Chat.getAttributes().get(AttributeKey.booleanKey("gen_ai.truncated")));
        assertTrue(step1Chat.getEvents().stream()
                .noneMatch(e -> e.getName().equals("gen_ai.client.inference.operation.details")));

        SpanData step2Chat = spanOnlySpans.stream()
                .filter(s -> s.getName().equals("chat gpt-4o-test")
                        && Long.valueOf(2L).equals(s.getAttributes().get(AttributeKey.longKey("openhusky.step.index"))))
                .findFirst().orElseThrow();
        var step2Inputs = mapper.readTree(attr(step2Chat, "gen_ai.input.messages"));
        assertEquals("tool", step2Inputs.get(2).get("role").asText());
        assertEquals("tool_call_response", step2Inputs.get(2).get("parts").get(0).get("type").asText());
        assertEquals("tc-1", step2Inputs.get(2).get("parts").get(0).get("id").asText());

        // 2. EVENT_ONLY keeps chat & tool span attributes lean and emits operation.details event
        OTEL.clearSpans();
        step.set(0);
        AgentRuntime.Builder eventOnlyBuilder = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .systemPrompt("Event-only prompt.")
                .tool(calcTool)
                .permissionPolicy(PermissionPolicy.allowAll());
        OpenHuskyOtel.install(eventOnlyBuilder, openTelemetry, OpenHuskyOtelConfig.builder()
                .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.EVENT_ONLY)
                .build());
        eventOnlyBuilder.build().openSession("otel-event-only", Principal.anonymous()).prompt("6*7?");

        List<SpanData> eventOnlySpans = OTEL.getSpans();
        SpanData eventOnlyChat = eventOnlySpans.stream()
                .filter(s -> s.getName().equals("chat gpt-4o-test"))
                .findFirst().orElseThrow();
        assertNull(attr(eventOnlyChat, "gen_ai.system_instructions"));
        assertNull(attr(eventOnlyChat, "gen_ai.tool.definitions"));
        assertNull(attr(eventOnlyChat, "gen_ai.input.messages"));
        assertNull(attr(eventOnlyChat, "gen_ai.output.messages"));
        EventData detailsEvent = eventOnlyChat.getEvents().stream()
                .filter(e -> e.getName().equals("gen_ai.client.inference.operation.details"))
                .findFirst().orElseThrow();
        assertNotNull(detailsEvent.getAttributes().get(AttributeKey.stringKey("gen_ai.input.messages")));
        assertNotNull(detailsEvent.getAttributes().get(AttributeKey.stringKey("gen_ai.output.messages")));
        assertNotNull(detailsEvent.getAttributes().get(AttributeKey.stringKey("gen_ai.system_instructions")));
        assertNotNull(detailsEvent.getAttributes().get(AttributeKey.stringKey("gen_ai.tool.definitions")));

        SpanData eventOnlyTool = findSingle(eventOnlySpans, "execute_tool calc");
        assertNull(attr(eventOnlyTool, "gen_ai.tool.call.arguments"));
        assertNull(attr(eventOnlyTool, "gen_ai.tool.call.result"));

        // 3. SPAN_AND_EVENT + truncation sets gen_ai.truncated=true on both span and event
        OTEL.clearSpans();
        LlmClient truncatedClient = LlmClient.of((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("R".repeat(300)),
                        StopReason.END_TURN,
                        new TokenUsage(50, 20, 0, 0),
                        MODEL.id()))
                .withInterceptor(OpenHuskyOtel.llmInterceptor(openTelemetry, OpenHuskyOtelConfig.builder()
                        .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.SPAN_AND_EVENT)
                        .maxCapturedChars(64)
                        .build()));

        ChatRequest multimodalReq = ChatRequest.builder(MODEL)
                .systemPrompt("S".repeat(120))
                .messages(List.of(new Message.UserMessage(
                        List.of(
                                new ContentBlock.TextBlock("U".repeat(120)),
                                ContentBlock.ImageBlock.fromUrl("https://example.com/a.png"),
                                ContentBlock.ImageBlock.fromBase64("image/png", "QUJD")
                        ), Map.of())))
                .build();
        truncatedClient.complete(multimodalReq, AbortSignal.none());

        SpanData bothSpan = findSingle(OTEL.getSpans(), "chat gpt-4o-test");
        assertEquals(Boolean.TRUE, bothSpan.getAttributes().get(AttributeKey.booleanKey("gen_ai.truncated")));
        assertTrue(attr(bothSpan, "gen_ai.input.messages").length() <= 64);
        assertTrue(attr(bothSpan, "gen_ai.output.messages").endsWith("...[truncated]"));
        EventData bothEvent = bothSpan.getEvents().stream()
                .filter(e -> e.getName().equals("gen_ai.client.inference.operation.details"))
                .findFirst().orElseThrow();
        assertEquals(Boolean.TRUE, bothEvent.getAttributes().get(AttributeKey.booleanKey("gen_ai.truncated")));
        assertTrue(bothEvent.getAttributes().get(AttributeKey.stringKey("gen_ai.output.messages")).length() <= 64);

        // 4. NO_CONTENT emits neither span content attributes nor inference details event
        OTEL.clearSpans();
        LlmClient noContentClient = LlmClient.of((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("secret"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()))
                .withInterceptor(OpenHuskyOtel.llmInterceptor(openTelemetry, OpenHuskyOtelConfig.builder()
                        .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.NO_CONTENT)
                        .build()));
        noContentClient.complete(multimodalReq, AbortSignal.none());
        SpanData noContentSpan = findSingle(OTEL.getSpans(), "chat gpt-4o-test");
        assertNull(attr(noContentSpan, "gen_ai.input.messages"));
        assertNull(attr(noContentSpan, "gen_ai.output.messages"));
        assertNull(attr(noContentSpan, "gen_ai.system_instructions"));
        assertTrue(noContentSpan.getEvents().stream()
                .noneMatch(e -> e.getName().equals("gen_ai.client.inference.operation.details")));
    }

    @Test
    void updatesGenAiAgentNameRecordsSpanEventAndLowCardinalityHandoffCounter() {
        OpenTelemetry openTelemetry = OTEL.getOpenTelemetry();
        OTEL.clearSpans();
        OTEL.clearMetrics();

        AgentTool refundTool = simpleTool("issue_refund", ToolExecutionMode.SEQUENTIAL,
                (ctx, args) -> ToolResult.ok("refunded"));
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "transfer_to_billing", "{\"reason\":\"invoice issue\"}")),
                        StopReason.TOOL_USE, new TokenUsage(10, 4, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(10, 4, 0, 0), MODEL.id());
            } else if (s == 2) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c2", "issue_refund", "{}")),
                        StopReason.TOOL_USE, new TokenUsage(12, 5, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(12, 5, 0, 0), MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("Done"),
                    StopReason.END_TURN, new TokenUsage(8, 3, 0, 0), MODEL.id());
        };

        var triage = dev.openhusky.core.handoff.AgentProfile.builder("triage")
                .description("Triage")
                .handoffTarget("billing")
                .build();
        var billing = dev.openhusky.core.handoff.AgentProfile.builder("billing")
                .description("Billing")
                .tool(refundTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();

        // 1. captureContent = false -> reason is omitted from span event
        AgentRuntime.Builder builderNoContent = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .profile(triage)
                .profile(billing)
                .defaultProfileId("triage");
        OpenHuskyOtel.install(builderNoContent, openTelemetry, OpenHuskyOtelConfig.builder()
                .agentName("triage-root")
                .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.NO_CONTENT)
                .build());

        try (AgentRuntime rt = builderNoContent.build()) {
            assertEquals("Done", rt.openSession("otel-handoff-1", Principal.anonymous()).prompt("refund").finalText());
        }

        List<SpanData> spans = OTEL.getSpans();
        SpanData invoke = findSingle(spans, "invoke_agent triage-root");
        EventData handoffEvent = invoke.getEvents().stream()
                .filter(e -> "openhusky.agent.handoff".equals(e.getName()))
                .findFirst().orElseThrow();
        assertEquals("triage", handoffEvent.getAttributes().get(AttributeKey.stringKey("from_profile")));
        assertEquals("billing", handoffEvent.getAttributes().get(AttributeKey.stringKey("to_profile")));
        assertEquals(1L, handoffEvent.getAttributes().get(AttributeKey.longKey("handoff_count")));
        assertNull(handoffEvent.getAttributes().get(AttributeKey.stringKey("reason")),
                "Handoff reason MUST NOT be recorded when captureContent is false");

        List<SpanData> chatSpans = spans.stream().filter(s -> s.getName().startsWith("chat ")).toList();
        assertEquals(3, chatSpans.size());
        assertEquals("triage-root", attr(chatSpans.get(0), "gen_ai.agent.name"));
        assertEquals("billing", attr(chatSpans.get(1), "gen_ai.agent.name"));
        assertEquals("billing", attr(chatSpans.get(2), "gen_ai.agent.name"));

        SpanData refundSpan = findSingle(spans, "execute_tool issue_refund");
        assertEquals("billing", attr(refundSpan, "gen_ai.agent.name"));

        // Verify low-cardinality counter openhusky.agent.handoffs
        var handoffMetric = OTEL.getMetrics().stream()
                .filter(m -> "openhusky.agent.handoffs".equals(m.getName()))
                .findFirst().orElseThrow();
        var point = handoffMetric.getLongSumData().getPoints().iterator().next();
        assertEquals(1L, point.getValue());
        assertEquals("triage", point.getAttributes().get(AttributeKey.stringKey("openhusky.handoff.from_profile")));
        assertEquals("billing", point.getAttributes().get(AttributeKey.stringKey("openhusky.handoff.to_profile")));
        assertNull(point.getAttributes().get(AttributeKey.stringKey("reason")));

        // 2. captureContent = true -> reason IS recorded on span event
        OTEL.clearSpans();
        step.set(0);
        AgentRuntime.Builder builderWithContent = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .profile(triage)
                .profile(billing)
                .defaultProfileId("triage");
        OpenHuskyOtel.install(builderWithContent, openTelemetry, OpenHuskyOtelConfig.builder()
                .agentName("triage-root")
                .contentCaptureMode(OpenHuskyOtelConfig.ContentCaptureMode.SPAN_ONLY)
                .build());
        try (AgentRuntime rt2 = builderWithContent.build()) {
            assertEquals("Done", rt2.openSession("otel-handoff-2", Principal.anonymous()).prompt("refund").finalText());
        }
        SpanData invoke2 = findSingle(OTEL.getSpans(), "invoke_agent triage-root");
        EventData handoffEvent2 = invoke2.getEvents().stream()
                .filter(e -> "openhusky.agent.handoff".equals(e.getName()))
                .findFirst().orElseThrow();
        assertEquals("invoice issue", handoffEvent2.getAttributes().get(AttributeKey.stringKey("reason")));
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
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
