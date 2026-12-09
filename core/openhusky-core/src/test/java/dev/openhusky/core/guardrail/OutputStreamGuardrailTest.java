package dev.openhusky.core.guardrail;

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
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class OutputStreamGuardrailTest {

    private static final ModelSpec TEST_MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void multiGuardrailPipelineGuaranteesSseEqualsSessionStoreEqualsNextTurnContext() {
        List<ChatRequest> capturedRequests = Collections.synchronizedList(new ArrayList<>());
        List<AgentEvent> turn1Events = Collections.synchronizedList(new ArrayList<>());

        // G1 holds everything until onComplete, replacing "foo" -> "bar"
        OutputStreamGuardrail g1 = ctx -> new OutputStreamGuardrail.Session() {
            final StringBuilder buf = new StringBuilder();
            @Override
            public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                buf.append(delta);
                return OutputStreamGuardrail.ChunkAction.hold();
            }
            @Override
            public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                String out = buf.toString().replace("foo", "bar");
                buf.setLength(0);
                return OutputStreamGuardrail.FinalAction.pass(out);
            }
        };
        // G2 uppercases chunks and adds rewrite metadata
        OutputStreamGuardrail g2 = ctx -> new OutputStreamGuardrail.Session() {
            @Override
            public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                return OutputStreamGuardrail.ChunkAction.emit(delta.toUpperCase());
            }
            @Override
            public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                return ch == OutputStreamGuardrail.Channel.TEXT
                        ? OutputStreamGuardrail.FinalAction.rewrite("", null, Map.of("checkedBy", "g2"))
                        : OutputStreamGuardrail.FinalAction.pass();
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        capturedRequests.add(req);
                        if (capturedRequests.size() == 1) {
                            listener.accept(new StreamEvent.TextDelta("hello "));
                            listener.accept(new StreamEvent.TextDelta("foo"));
                            return assistantResponse("hello foo", Map.of("providerMeta", "kept"));
                        }
                        listener.accept(new StreamEvent.TextDelta("turn2"));
                        return assistantResponse("turn2", Map.of());
                    }
                })
                .model(TEST_MODEL)
                .outputStreamGuardrail(g1)
                .outputStreamGuardrail(g2)
                .build();
        try {
            AgentSession session = runtime.openSession("sess-consistency", Principal.anonymous());
            RunResult r1 = session.prompt("turn 1", turn1Events::add);
            assertEquals(RunTerminationReason.COMPLETED, r1.terminationReason());

            String sseText = turn1Events.stream()
                    .filter(e -> e instanceof AgentEvent.TextDelta)
                    .map(e -> ((AgentEvent.TextDelta) e).delta())
                    .reduce("", String::concat);
            assertEquals("HELLO BAR", sseText);
            assertEquals("HELLO BAR", r1.finalText());

            // SessionStore must match SSE output identically and preserve provider + rewrite metadata
            List<SessionEntry> history = session.history();
            Message.AssistantMessage stored = (Message.AssistantMessage) ((SessionEntry.MessageEntry) history.get(1)).message();
            assertEquals("HELLO BAR", stored.plainText());
            assertEquals("kept", stored.metadata().get("providerMeta"));
            assertEquals("g2", stored.metadata().get("checkedBy"));

            // Turn 2 must receive sanitized history
            session.prompt("turn 2");
            Message.AssistantMessage turn2HistoryAssistant = (Message.AssistantMessage) capturedRequests.get(1).messages().get(1);
            assertEquals("HELLO BAR", turn2HistoryAssistant.plainText());
        } finally {
            runtime.close();
        }
    }

    @Test
    void realTimeOutputBlockAbortsUpstreamStreamCancelsEagerToolsStripsToolCallsAndHandlesEmptyReplacement() {
        AtomicBoolean upstreamAborted = new AtomicBoolean(false);
        AtomicInteger eagerToolCompleted = new AtomicInteger(0);
        List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());

        AgentTool slowTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("slow_read", "read", ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public boolean readOnly() { return true; }
            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                try {
                    Thread.sleep(200);
                    ctx.abortSignal().throwIfAborted();
                    eagerToolCompleted.incrementAndGet();
                    return ToolResult.ok("done");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AbortSignal.AbortedException("interrupted");
                }
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        listener.accept(new StreamEvent.TextDelta("safe prefix "));
                        listener.accept(new StreamEvent.ToolCallEnd(0, new ContentBlock.ToolCallBlock("c1", "slow_read", "{}")));
                        listener.accept(new StreamEvent.TextDelta("BAD_SECRET"));
                        if (sig.isAborted()) {
                            upstreamAborted.set(true);
                            sig.throwIfAborted();
                        }
                        return assistantResponse("safe prefix BAD_SECRET", Map.of());
                    }
                })
                .model(TEST_MODEL)
                .tool(slowTool)
                .permissionPolicy(PermissionPolicy.failClosed().allowReadOnlyTools().build())
                .eagerToolExecution(true)
                .outputStreamGuardrail(ctx -> new OutputStreamGuardrail.Session() {
                    @Override
                    public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                        if (delta.contains("BAD_SECRET")) {
                            return OutputStreamGuardrail.ChunkAction.block("LEAK", "secret leaked", "Safe replacement.", true);
                        }
                        return OutputStreamGuardrail.ChunkAction.emit(delta);
                    }
                    @Override
                    public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                        return OutputStreamGuardrail.FinalAction.pass();
                    }
                })
                .build();
        try {
            AgentSession session = runtime.openSession("sess-out-blk", Principal.anonymous());
            RunResult result = session.prompt("tell me", events::add);

            assertTrue(upstreamAborted.get(), "Step AbortSignal must immediately cut upstream SSE");
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, result.terminationReason());
            assertEquals(StopReason.END_TURN, result.stopReason());
            assertEquals("Safe replacement.", result.finalText());
            assertTrue(result.finalMessage().toolCalls().isEmpty(), "Blocked response must strip all ToolCallBlocks");
            assertEquals(0, eagerToolCompleted.get());

            AgentEvent.GuardrailTriggered gt = events.stream()
                    .filter(e -> e instanceof AgentEvent.GuardrailTriggered)
                    .map(e -> (AgentEvent.GuardrailTriggered) e)
                    .findFirst().orElseThrow();
            assertEquals(GuardrailDirection.OUTPUT, gt.direction());
            assertEquals(GuardrailAction.BLOCK, gt.action());
            assertTrue(gt.retractPrevious(), "safe prefix was emitted before block so retractPrevious must be true");
        } finally {
            runtime.close();
        }

        // Empty replacementText must NOT persist a 0-block empty AssistantMessage to SessionStore
        AgentRuntime emptyReplRuntime = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        listener.accept(new StreamEvent.TextDelta("BLOCK"));
                        sig.throwIfAborted();
                        return assistantResponse("BLOCK", Map.of());
                    }
                })
                .model(TEST_MODEL)
                .outputStreamGuardrail(ctx -> new OutputStreamGuardrail.Session() {
                    @Override
                    public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                        return OutputStreamGuardrail.ChunkAction.block("B", "blocked", "", false);
                    }
                    @Override
                    public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                        return OutputStreamGuardrail.FinalAction.pass();
                    }
                })
                .build();
        try {
            AgentSession session = emptyReplRuntime.openSession("sess-empty-repl", Principal.anonymous());
            RunResult res = session.prompt("hi");
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, res.terminationReason());
            assertEquals("", res.finalText());
            // Only UserMessage persisted; NO 0-block AssistantMessage
            assertEquals(1, session.history().size());
        } finally {
            emptyReplRuntime.close();
        }
    }

    @Test
    void retryScheduledClosesOldSessionAndOpensFreshSessionForAttempt2() {
        List<Integer> openedAttempts = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger closedSessions = new AtomicInteger();

        OutputStreamGuardrail attemptTracker = ctx -> {
            openedAttempts.add(ctx.attempt());
            return new OutputStreamGuardrail.Session() {
                final StringBuilder buf = new StringBuilder();
                @Override
                public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                    buf.append(delta);
                    return OutputStreamGuardrail.ChunkAction.hold();
                }
                @Override
                public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                    return OutputStreamGuardrail.FinalAction.pass(buf.toString());
                }
                @Override
                public void close() {
                    closedSessions.incrementAndGet();
                }
            };
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        listener.accept(new StreamEvent.TextDelta("stale-attempt-1 "));
                        listener.accept(new StreamEvent.RetryScheduled(1, 3, 1L, "429"));
                        listener.accept(new StreamEvent.TextDelta("clean-attempt-2"));
                        return assistantResponse("clean-attempt-2", Map.of());
                    }
                })
                .model(TEST_MODEL)
                .outputStreamGuardrail(attemptTracker)
                .build();
        try {
            AgentSession session = runtime.openSession("sess-retry-reset", Principal.anonymous());
            RunResult result = session.prompt("hello");
            assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
            assertEquals("clean-attempt-2", result.finalText());
            assertEquals(List.of(1, 2), openedAttempts);
            assertEquals(2, closedSessions.get());
        } finally {
            runtime.close();
        }
    }

    @Test
    void thinkingChannelPreservesUnmodifiedSignatureAndRoutesThinkingBlockToText() {
        // 1. Unmodified THINKING preserves cryptographic signature
        AgentRuntime passRuntime = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        listener.accept(new StreamEvent.ThinkingDelta("reasoning..."));
                        listener.accept(new StreamEvent.TextDelta("answer 13812345678"));
                        Message.AssistantMessage msg = new Message.AssistantMessage(
                                List.of(
                                        ContentBlock.ThinkingBlock.signed("reasoning...", "sig-xyz-123"),
                                        new ContentBlock.TextBlock("answer 13812345678")),
                                StopReason.END_TURN,
                                new TokenUsage(10, 10, 0, 0),
                                Map.of());
                        return new ChatResponse(msg, StopReason.END_TURN, msg.usage(), req.model().id());
                    }
                })
                .model(TEST_MODEL)
                .outputStreamGuardrail(RegexPiiGuardrail.defaults()) // scanThinking = false
                .build();
        try {
            AgentSession session = passRuntime.openSession("sess-sig-keep", Principal.anonymous());
            RunResult result = session.prompt("hi");
            assertEquals("answer [REDACTED:PHONE]", result.finalText());
            ContentBlock.ThinkingBlock tb = (ContentBlock.ThinkingBlock) result.finalMessage().content().get(0);
            assertEquals("reasoning...", tb.thinking());
            assertEquals("sig-xyz-123", tb.signature(), "Unmodified ThinkingBlock MUST retain provider signature");
        } finally {
            passRuntime.close();
        }

        // 2. Blocking during Channel.THINKING emits replacementText on Channel.TEXT and strips thinking
        List<AgentEvent> blockEvents = Collections.synchronizedList(new ArrayList<>());
        AgentRuntime blockRuntime = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        listener.accept(new StreamEvent.ThinkingDelta("unsafe thought"));
                        sig.throwIfAborted();
                        return assistantResponse("unused", Map.of());
                    }
                })
                .model(TEST_MODEL)
                .outputStreamGuardrail(ctx -> new OutputStreamGuardrail.Session() {
                    @Override
                    public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                        if (ch == OutputStreamGuardrail.Channel.THINKING && delta.contains("unsafe")) {
                            return OutputStreamGuardrail.ChunkAction.block("THINK_BLK", "unsafe reasoning", "Safe refusal", false);
                        }
                        return OutputStreamGuardrail.ChunkAction.emit(delta);
                    }
                    @Override
                    public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                        return OutputStreamGuardrail.FinalAction.pass();
                    }
                })
                .build();
        try {
            AgentSession session = blockRuntime.openSession("sess-think-blk", Principal.anonymous());
            RunResult result = session.prompt("hi", blockEvents::add);
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, result.terminationReason());
            assertEquals("Safe refusal", result.finalText());
            assertEquals(1, result.finalMessage().content().size());
            assertInstanceOf(ContentBlock.TextBlock.class, result.finalMessage().content().get(0));
            assertTrue(blockEvents.stream().anyMatch(e -> e instanceof AgentEvent.TextDelta td && "Safe refusal".equals(td.delta())));
        } finally {
            blockRuntime.close();
        }
    }

    @Test
    void nonStreamingMockProviderStillEnforcedWithoutDuplicateTextDeltas() {
        List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());
        AgentRuntime runtime = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "non-streaming-mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        // Emits NO StreamEvent deltas at all!
                        return assistantResponse("My phone is 13812345678", Map.of());
                    }
                })
                .model(TEST_MODEL)
                .outputStreamGuardrail(RegexPiiGuardrail.defaults())
                .build();
        try {
            AgentSession session = runtime.openSession("sess-nonstream", Principal.anonymous());
            RunResult result = session.prompt("hi", events::add);
            assertEquals(RunTerminationReason.COMPLETED, result.terminationReason());
            assertEquals("My phone is [REDACTED:PHONE]", result.finalText());
            assertTrue(events.stream().noneMatch(e -> e instanceof AgentEvent.TextDelta),
                    "Non-streaming pass should not inject unexpected TextDeltas");
        } finally {
            runtime.close();
        }
    }

    @Test
    void externalRunAbortTakesPrecedenceOverGuardrailBlock() throws Exception {
        CountDownLatch inStream = new CountDownLatch(1);
        CountDownLatch runAborted = new CountDownLatch(1);
        AtomicReference<AgentSession> sessionRef = new AtomicReference<>();

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(new LlmProvider() {
                    @Override public String id() { return "mock"; }
                    @Override
                    public ChatResponse stream(ChatRequest req, AbortSignal sig, Consumer<StreamEvent> listener) {
                        inStream.countDown();
                        try {
                            assertTrue(runAborted.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        listener.accept(new StreamEvent.TextDelta("TRIGGER_BLOCK"));
                        sig.throwIfAborted();
                        return assistantResponse("TRIGGER_BLOCK", Map.of());
                    }
                })
                .model(TEST_MODEL)
                .outputStreamGuardrail(ctx -> new OutputStreamGuardrail.Session() {
                    @Override
                    public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel ch, String delta) {
                        return OutputStreamGuardrail.ChunkAction.block("B", "blocked", "Refused", false);
                    }
                    @Override
                    public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel ch) {
                        return OutputStreamGuardrail.FinalAction.pass();
                    }
                })
                .build();
        try {
            AgentSession session = runtime.openSession("sess-ext-abort", Principal.anonymous());
            sessionRef.set(session);
            Thread aborter = new Thread(() -> {
                try {
                    assertTrue(inStream.await(5, TimeUnit.SECONDS));
                    sessionRef.get().abort("user cancelled");
                    runAborted.countDown();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            aborter.start();
            RunResult result = session.prompt("hi");
            aborter.join(5000);
            assertEquals(RunTerminationReason.ABORTED, result.terminationReason());
            assertEquals(StopReason.ABORTED, result.stopReason());
        } finally {
            runtime.close();
        }
    }

    private static ChatResponse assistantResponse(String text, Map<String, Object> meta) {
        Message.AssistantMessage msg = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock(text)),
                StopReason.END_TURN,
                new TokenUsage(10, 5, 0, 0),
                meta);
        return new ChatResponse(msg, StopReason.END_TURN, msg.usage(), TEST_MODEL.id());
    }
}
