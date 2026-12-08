package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.ContextOverflowException;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.context.CompactionCutPoint;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.context.TokenEstimator;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjector;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ContextStrategySpiTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);

    @Test
    void defaultBehaviorParityAndMaxRecentTurnsFlowThroughStrategyRequest() {
        ContextPipeline.MessagePruner pruner = (messages, ctx) -> messages;
        ContextPipeline.CutPointSelector selector = ctx -> Optional.empty();
        TokenEstimator estimator = new TokenEstimator() {
            @Override public int estimateText(String text) { return text == null ? 0 : text.length(); }
            @Override public int estimateMessage(Message message) { return message == null ? 0 : 10; }
            @Override public int estimateTools(List<ToolSpec> tools) { return tools == null ? 0 : tools.size() * 5; }
        };

        ContextPipeline pipeline = ContextPipeline.builder()
                .compactionThresholdRatio(0.75)
                .maxOldToolResultChars(512)
                .protectedTailMessages(4)
                .keepRecentTokens(1024)
                .maxRecentTurns(5)
                .tokenEstimator(estimator)
                .reserveTokens(2048)
                .maxContextTokens(16_000)
                .messagePruner(pruner)
                .cutPointSelector(selector)
                .build();

        ContextPipeline copied = pipeline.withMaxRecentTurns(2);
        assertEquals(2, copied.maxRecentTurns());
        assertSame(pruner, copied.messagePruner());
        assertSame(selector, copied.cutPointSelector());
        assertSame(estimator, copied.tokenEstimator());
        assertEquals(2048, copied.reserveTokens());
        assertEquals(16_000, copied.maxContextTokens());

        LlmClient client = LlmClient.of((req, sig, ev) ->
                new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()));

        AgentRuntime defaultRuntime = AgentRuntime.builder()
                .llmClient(client)
                .model(MODEL)
                .build();
        assertInstanceOf(ContextPipeline.class, defaultRuntime.contextStrategy());
        assertSame(defaultRuntime.contextStrategy(), defaultRuntime.contextPipeline());

        AtomicReference<Integer> seenOverride = new AtomicReference<>();
        AtomicReference<String> seenSessionId = new AtomicReference<>();
        AtomicReference<Principal> seenPrincipal = new AtomicReference<>();
        ContextStrategy customStrategy = request -> {
            seenOverride.set(request.maxRecentTurnsOverride());
            seenSessionId.set(request.sessionId());
            seenPrincipal.set(request.principal());
            List<Message> msgs = request.projection() != null
                    ? request.projection().messages()
                    : SessionProjector.project(request.activeBranch()).messages();
            return new ContextPipeline.PreparedContext(msgs, false, null, null, msgs.size(), msgs.size(), 10);
        };

        AgentRuntime customRuntime = AgentRuntime.builder()
                .llmClient(client)
                .model(MODEL)
                .contextStrategy(customStrategy)
                .build();
        assertSame(customStrategy, customRuntime.contextStrategy());
        assertNull(customRuntime.contextPipeline(), "Non-ContextPipeline strategy should return null from contextPipeline()");
        assertSame(customStrategy, customRuntime.toBuilder().build().contextStrategy());

        RunOptions opts = RunOptions.builder()
                .contextStrategy(customStrategy)
                .maxRecentTurns(3)
                .build();
        assertSame(customStrategy, opts.contextStrategy());
        assertNull(opts.contextPipeline());
        assertSame(customStrategy, opts.toBuilder().build().contextStrategy());

        Principal alice = Principal.of("alice", "acme");
        AgentSession session = customRuntime.openSession("s-spi-1", alice);
        RunResult res = session.prompt("hello", RunOptions.builder().maxRecentTurns(3).build(), null);
        assertEquals("ok", res.finalText());
        assertEquals(3, seenOverride.get());
        assertEquals("s-spi-1", seenSessionId.get());
        assertEquals(alice, seenPrincipal.get());
    }

    @Test
    void customMessagePrunerOffloadsOldToolResultsIdempotentlyAndCompanionToolRecallsThem() {
        Map<String, String> offloadedPayloads = new ConcurrentHashMap<>();
        AtomicInteger offloadWrites = new AtomicInteger();
        AtomicReference<ContextPipeline.PruneContext> capturedPruneCtx = new AtomicReference<>();

        String hugePayload = "SECRET_REPORT_DATA:" + "A".repeat(800);

        ContextPipeline.MessagePruner offloadingPruner = (messages, ctx) -> {
            capturedPruneCtx.set(ctx);
            int cutoff = Math.max(0, messages.size() - ctx.protectedTailMessages());
            if (cutoff == 0) {
                return messages;
            }
            List<Message> out = new ArrayList<>(messages.size());
            boolean changed = false;
            for (int i = 0; i < messages.size(); i++) {
                Message msg = messages.get(i);
                if (i < cutoff && msg instanceof Message.ToolMessage tm) {
                    List<ContentBlock.ToolResultBlock> rewritten = new ArrayList<>();
                    for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                        String text = tr.plainText();
                        if (text.length() > ctx.maxOldToolResultChars() && !text.startsWith("[offloaded:")) {
                            String key = ctx.request().sessionId() + ":" + tr.toolCallId();
                            offloadedPayloads.computeIfAbsent(key, k -> {
                                offloadWrites.incrementAndGet();
                                return text;
                            });
                            rewritten.add(ContentBlock.ToolResultBlock.text(
                                    tr.toolCallId(), tr.toolName(), "[offloaded:" + key + "]", tr.isError()));
                            changed = true;
                        } else {
                            rewritten.add(tr);
                        }
                    }
                    out.add(Message.ToolMessage.of(rewritten));
                } else {
                    out.add(msg);
                }
            }
            return changed ? List.copyOf(out) : messages;
        };

        AgentTool fetchReport = simpleTool("fetch_report", (ctx, args) -> ToolResult.ok(hugePayload));
        AgentTool fetchOffloaded = simpleTool("fetch_offloaded", (ctx, args) -> {
            String key = String.valueOf(args.get("key"));
            String payload = offloadedPayloads.get(key);
            return payload != null ? ToolResult.ok(payload) : ToolResult.error("not found: " + key);
        });

        AtomicInteger step = new AtomicInteger();
        AtomicReference<String> recalledInFinalStep = new AtomicReference<>();
        LlmProvider scripted = (req, sig, ev) -> {
            int n = step.incrementAndGet();
            if (n == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-big", "fetch_report", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            if (n == 2) {
                return new ChatResponse(Message.AssistantMessage.text("Report fetched."),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            if (n == 3) {
                // On Turn 2, tc-big's result is now outside protectedTailMessages=2, so it must be offloaded!
                String toolText = req.messages().stream()
                        .filter(Message.ToolMessage.class::isInstance)
                        .map(Message.ToolMessage.class::cast)
                        .flatMap(tm -> tm.toolResults().stream())
                        .filter(tr -> "tc-big".equals(tr.toolCallId()))
                        .map(ContentBlock.ToolResultBlock::plainText)
                        .findFirst()
                        .orElse("");
                assertTrue(toolText.startsWith("[offloaded:s-offload:tc-big]"),
                        "Expected offloaded pointer, got: " + toolText);
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock(
                                "tc-recall", "fetch_offloaded", "{\"key\":\"s-offload:tc-big\"}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            // Step 4: verify the recalled payload arrived intact and offload remained idempotent!
            String recalled = req.messages().stream()
                    .filter(Message.ToolMessage.class::isInstance)
                    .map(Message.ToolMessage.class::cast)
                    .flatMap(tm -> tm.toolResults().stream())
                    .filter(tr -> "tc-recall".equals(tr.toolCallId()))
                    .map(ContentBlock.ToolResultBlock::plainText)
                    .findFirst()
                    .orElse("");
            recalledInFinalStep.set(recalled);
            return new ChatResponse(Message.AssistantMessage.text("Recalled OK"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        ContextPipeline pipeline = ContextPipeline.builder()
                .protectedTailMessages(2)
                .maxOldToolResultChars(256)
                .messagePruner(offloadingPruner)
                .build();

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(MODEL)
                .tools(fetchReport, fetchOffloaded)
                .permissionPolicy(PermissionPolicy.allowAll())
                .contextPipeline(pipeline)
                .build();

        Principal bob = Principal.of("bob", "tenant-x");
        AgentSession session = runtime.openSession("s-offload", bob);
        assertEquals("Report fetched.", session.prompt("Get report").finalText());
        assertEquals("Recalled OK", session.prompt("Recall original report").finalText());

        assertEquals(hugePayload, recalledInFinalStep.get());
        assertEquals(1, offloadWrites.get(), "Offload must be idempotent per toolCallId across steps");

        ContextPipeline.PruneContext pCtx = capturedPruneCtx.get();
        assertNotNull(pCtx);
        assertEquals("s-offload", pCtx.request().sessionId());
        assertEquals(bob, pCtx.request().principal());
        assertEquals(2, pCtx.protectedTailMessages());
        assertEquals(256, pCtx.maxOldToolResultChars());
        assertTrue(pCtx.estimatedTokens() > 0);
        assertTrue(pCtx.threshold() > 0);
        assertNotNull(pCtx.request().signal());
    }

    @Test
    void customCutPointSelectorOverridesBoundaryWhileCompactorRunsOnSelectedSlice() {
        List<SessionEntry> branch = List.of(
                msgEntry("e1", null, Message.UserMessage.of("Turn 1")),
                msgEntry("e2", "e1", Message.AssistantMessage.text("Answer 1")),
                msgEntry("e3", "e2", Message.UserMessage.of("PINNED_TURN")),
                msgEntry("e4", "e3", Message.AssistantMessage.text("Pinned answer")),
                msgEntry("e5", "e4", Message.UserMessage.of("Turn 3")),
                msgEntry("e6", "e5", Message.AssistantMessage.text("Answer 3"))
        );

        AtomicReference<List<Message>> compactedSlice = new AtomicReference<>();
        AtomicReference<ContextPipeline.CutPointContext> capturedCutCtx = new AtomicReference<>();

        ContextPipeline.CutPointSelector pinnedSelector = ctx -> {
            capturedCutCtx.set(ctx);
            List<SessionEntry> entries = ctx.request().activeBranch();
            // Keep from e3 ("PINNED_TURN") onward, compact only e1..e2
            return Optional.of(new CompactionCutPoint.CutResult(
                    entries.subList(0, 2),
                    entries.subList(2, entries.size()),
                    "e3",
                    null
            ));
        };

        ContextPipeline.Compactor compactor = req -> {
            compactedSlice.set(req.messages());
            return new ContextPipeline.CompactionOutcome("Summary of turn 1 only", List.of());
        };

        ContextPipeline pipeline = ContextPipeline.builder()
                .protectedTailMessages(2)
                .keepRecentTokens(100)
                .cutPointSelector(pinnedSelector)
                .compactor(compactor)
                .build();

        ContextPipeline.PreparedContext prepared = pipeline.prepareBranch(
                branch, MODEL, null, ContextPipeline.CompactionMode.MANUAL, AbortSignal.none());

        assertTrue(prepared.compacted());
        assertEquals("e3", prepared.firstKeptEntryId());
        assertEquals("Summary of turn 1 only", prepared.compactionSummary());
        assertEquals(2, compactedSlice.get().size(), "Compactor should only receive e1..e2");
        assertEquals("Turn 1", compactedSlice.get().get(0).plainText());
        assertTrue(prepared.messages().stream().anyMatch(m -> m.plainText().contains("PINNED_TURN")));
        assertEquals(5, prepared.messages().size(), "Summary + 4 kept messages (e3..e6)");

        assertNotNull(capturedCutCtx.get());
        assertEquals(100, capturedCutCtx.get().keepRecentTokens());
        assertEquals(2, capturedCutCtx.get().protectedTailMessages());
        assertNotNull(capturedCutCtx.get().tokenEstimator());
    }

    @Test
    void outerKernelSanitizerRepairsBrokenCustomStrategyAndEmergencyInMemoryRecoverySucceedsWithoutCompactionEntry() {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger callNumber = new AtomicInteger();
        List<List<Message>> observedRequests = new ArrayList<>();

        LlmProvider scripted = (req, sig, ev) -> {
            observedRequests.add(List.copyOf(req.messages()));
            int n = callNumber.incrementAndGet();
            if (n == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c-1", "ping", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            if (n == 2) {
                // Simulate context overflow on second step so EMERGENCY recovery triggers!
                throw new ContextOverflowException("simulated overflow");
            }
            return new ChatResponse(Message.AssistantMessage.text("Recovered in memory!"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool pingTool = simpleTool("ping", (ctx, args) -> ToolResult.ok("pong-payload-" + "x".repeat(200)));

        // Custom sliding-window ContextStrategy (never writes CompactionEntry):
        // - In PROACTIVE mode when a ToolMessage is present, intentionally drops the AssistantMessage
        //   before it to test the outer kernel ToolPairSanitizer safety net!
        // - In EMERGENCY mode, drops earlier messages and keeps only the latest UserMessage in memory
        //   with compacted = false!
        ContextStrategy slidingStrategy = request -> {
            List<Message> projected = request.projection() != null
                    ? request.projection().messages()
                    : SessionProjector.project(request.activeBranch()).messages();
            if (request.mode() == ContextPipeline.CompactionMode.EMERGENCY) {
                List<Message> shrunk = List.of(Message.UserMessage.of("Trimmed emergency window"));
                return new ContextPipeline.PreparedContext(
                        shrunk, false, null, null, projected.size(), shrunk.size(), 10);
            }
            if (projected.size() >= 3) {
                // Intentionally malformed: drop index 1 (AssistantMessage with ToolCallBlock),
                // leaving [UserMessage, ToolMessage] (an orphan ToolMessage!).
                List<Message> broken = List.of(projected.get(0), projected.get(2));
                return new ContextPipeline.PreparedContext(
                        broken, false, null, null, projected.size(), broken.size(), 500);
            }
            return new ContextPipeline.PreparedContext(
                    projected, false, null, null, projected.size(), projected.size(), 100);
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(scripted)
                .model(MODEL)
                .sessionStore(store)
                .tools(pingTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .contextStrategy(slidingStrategy)
                .build();

        AgentSession session = runtime.openSession("s-sliding", Principal.anonymous());
        RunResult result = session.prompt("Ping with long prompt " + "p".repeat(300));
        assertEquals("Recovered in memory!", result.finalText());
        assertEquals(3, callNumber.get(), "Expected step 1, overflowed step 2, and emergency retry");

        // Verify outer kernel ToolPairSanitizer stripped the orphan ToolMessage before step 2 hit LlmClient!
        List<Message> step2Sent = observedRequests.get(1);
        assertTrue(step2Sent.stream().noneMatch(Message.ToolMessage.class::isInstance),
                "Outer kernel ToolPairSanitizer must strip orphan ToolMessage from broken custom strategy");

        // Verify EMERGENCY retry sent the shrunk in-memory window
        List<Message> emergencySent = observedRequests.get(2);
        assertEquals(1, emergencySent.size());
        assertEquals("Trimmed emergency window", emergencySent.get(0).plainText());

        // Verify NO bogus CompactionEntry was persisted because emergency.compacted() was false!
        boolean hasCompactionEntry = store.getActiveBranch("s-sliding").stream()
                .anyMatch(SessionEntry.CompactionEntry.class::isInstance);
        assertFalse(hasCompactionEntry, "In-memory EMERGENCY recovery with compacted=false must not write CompactionEntry");
    }

    @Test
    void emergencyWithoutCompactionOrReductionRethrowsOverflow() {
        LlmProvider alwaysOverflow = (req, sig, ev) -> {
            throw new ContextOverflowException("hard overflow");
        };

        ContextStrategy nonReducing = request -> {
            List<Message> msgs = request.projection().messages();
            return new ContextPipeline.PreparedContext(msgs, false, null, null, msgs.size(), msgs.size(), 100);
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(alwaysOverflow)
                .model(MODEL)
                .contextStrategy(nonReducing)
                .build();

        AgentSession session = runtime.openSession("s-overflow-fail", Principal.anonymous());
        assertThrows(ContextOverflowException.class, () -> session.prompt("boom"));
    }

    @Test
    void customStrategyCompactionMetadataPersistsInAgentLoopAndCompactNow() {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger calls = new AtomicInteger();
        LlmClient client = LlmClient.of((req, sig, ev) ->
                new ChatResponse(Message.AssistantMessage.text("reply-" + calls.incrementAndGet()),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()));

        ContextStrategy metadataStrategy = request -> {
            List<SessionEntry> branch = request.activeBranch();
            List<Message> msgs = request.projection().messages();
            if (request.mode() == ContextPipeline.CompactionMode.MANUAL
                    || (request.mode() == ContextPipeline.CompactionMode.PROACTIVE && msgs.size() >= 3)) {
                String firstKeptId = branch.get(branch.size() - 1).id();
                List<Message> compacted = List.of(
                        Message.UserMessage.of("<compacted_history>\nCustom summary\n</compacted_history>"),
                        msgs.get(msgs.size() - 1)
                );
                return new ContextPipeline.PreparedContext(
                        compacted,
                        true,
                        "Custom summary",
                        firstKeptId,
                        msgs.size(),
                        compacted.size(),
                        777,
                        Map.of(
                                "cursor", "v2",
                                "strategy", "external-index",
                                "messagesBefore", 999 // must be overwritten by authoritative prepared.messagesBefore()
                        )
                );
            }
            return new ContextPipeline.PreparedContext(msgs, false, null, null, msgs.size(), msgs.size(), 50);
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(client)
                .model(MODEL)
                .sessionStore(store)
                .contextStrategy(metadataStrategy)
                .build();

        AgentSession session = runtime.openSession("s-meta", Principal.anonymous());
        session.prompt("Turn 1");
        // Turn 2 enters PROACTIVE with 3 messages -> triggers compaction in AgentLoop!
        session.prompt("Turn 2");

        List<SessionEntry.CompactionEntry> afterLoop = store.getActiveBranch("s-meta").stream()
                .filter(SessionEntry.CompactionEntry.class::isInstance)
                .map(SessionEntry.CompactionEntry.class::cast)
                .toList();
        assertEquals(1, afterLoop.size());
        SessionEntry.CompactionEntry loopEntry = afterLoop.get(0);
        assertEquals("v2", loopEntry.metadata().get("cursor"));
        assertEquals("external-index", loopEntry.metadata().get("strategy"));
        assertEquals(3, loopEntry.metadata().get("messagesBefore"));
        assertEquals(2, loopEntry.metadata().get("messagesAfter"));
        assertEquals(777, loopEntry.tokensBefore());

        // Now trigger MANUAL compaction via compactNow()
        assertTrue(session.compactNow());
        List<SessionEntry.CompactionEntry> afterManual = store.getActiveBranch("s-meta").stream()
                .filter(SessionEntry.CompactionEntry.class::isInstance)
                .map(SessionEntry.CompactionEntry.class::cast)
                .toList();
        assertEquals(2, afterManual.size());
        SessionEntry.CompactionEntry manualEntry = afterManual.get(1);
        assertEquals("v2", manualEntry.metadata().get("cursor"));
        assertEquals("external-index", manualEntry.metadata().get("strategy"));
        assertEquals(2, manualEntry.metadata().get("messagesAfter"));
        assertEquals(777, manualEntry.tokensBefore());
    }

    @Test
    void publicStaticWindowAndMicroPruneHelpersWorkStandalone() {
        List<Message> multiTurn = List.of(
                Message.UserMessage.of("Turn 1"),
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "read", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("c1", "read", "X".repeat(600), false)),
                Message.AssistantMessage.text("Answer 1"),
                Message.UserMessage.of("Turn 2"),
                Message.AssistantMessage.text("Answer 2"),
                Message.UserMessage.of("Turn 3"),
                Message.AssistantMessage.text("Answer 3")
        );

        List<Message> windowed = ContextPipeline.windowRecentTurns(multiTurn, 2);
        assertEquals(4, windowed.size());
        assertEquals("Turn 2", windowed.get(0).plainText());
        assertEquals("Answer 3", windowed.get(3).plainText());

        List<Message> pruned = ContextPipeline.microPruneOldToolResults(multiTurn, 2, 100);
        assertEquals(multiTurn.size(), pruned.size());
        Message.ToolMessage prunedTool = (Message.ToolMessage) pruned.get(2);
        String prunedText = prunedTool.toolResults().get(0).plainText();
        assertTrue(prunedText.startsWith("X".repeat(100)));
        assertTrue(prunedText.contains("[pruned older tool output from 600 chars]"));
    }

    @Test
    void customMessagePrunerRetainsUsageAnchoringAcrossSubsequentTurns() {
        // Branch where an earlier tool result gets rewritten on every step by a custom MessagePruner,
        // and a subsequent AssistantMessage already carries provider-reported TokenUsage (12_000 input).
        List<SessionEntry> branch = List.of(
                msgEntry("e1", null, Message.UserMessage.of("Turn 1")),
                msgEntry("e2", "e1", new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "read", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of())),
                msgEntry("e3", "e2", Message.ToolMessage.of(
                        ContentBlock.ToolResultBlock.text("c1", "read", "X".repeat(1_000), false))),
                msgEntry("e4", "e3", new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock("Done.")),
                        StopReason.END_TURN, new TokenUsage(12_000, 100, 0, 0), Map.of())),
                msgEntry("e5", "e4", Message.UserMessage.of("Next step"))
        );

        ContextPipeline.MessagePruner pruner = (messages, ctx) ->
                ContextPipeline.microPruneOldToolResults(messages, ctx.protectedTailMessages(), 50);

        ContextPipeline customPrunerPipeline = ContextPipeline.builder()
                .protectedTailMessages(2)
                .maxOldToolResultChars(50)
                .messagePruner(pruner)
                .build();
        ContextPipeline defaultPipeline = ContextPipeline.builder()
                .protectedTailMessages(2)
                .maxOldToolResultChars(50)
                .build();

        ContextPipeline.PreparedContext customRes = customPrunerPipeline.prepareBranch(
                branch, MODEL, null, ContextPipeline.CompactionMode.PROACTIVE, AbortSignal.none());
        ContextPipeline.PreparedContext defaultRes = defaultPipeline.prepareBranch(
                branch, MODEL, null, ContextPipeline.CompactionMode.PROACTIVE, AbortSignal.none());

        assertTrue(customRes.tokensBefore() >= 12_000,
                "Custom MessagePruner must retain usage-anchored estimation instead of permanently disabling it, got "
                        + customRes.tokensBefore());
        assertEquals(defaultRes.tokensBefore(), customRes.tokensBefore(),
                "Custom MessagePruner and default L2 micro-pruner must produce identical anchored estimates");
    }

    @Test
    void emergencyInMemoryReductionUsesPipelineCustomTokenEstimator() {
        AtomicInteger calls = new AtomicInteger();
        LlmProvider overflowOnce = (req, sig, ev) -> {
            if (calls.incrementAndGet() == 1) {
                throw new ContextOverflowException("overflow");
            }
            return new ChatResponse(Message.AssistantMessage.text("recovered"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        // Custom TokenEstimator scores "HEAVY" as 5000 tokens and "LIGHT" as 5 tokens
        // (same char length so default HeuristicTokenEstimator would consider them identical!).
        TokenEstimator semanticEstimator = new TokenEstimator() {
            @Override public int estimateText(String text) { return 0; }
            @Override
            public int estimateMessage(Message message) {
                return message.plainText().contains("HEAVY") ? 5_000 : 5;
            }
            @Override public int estimateTools(List<ToolSpec> tools) { return 0; }
        };

        ContextPipeline.MessagePruner emergencyShrinker = (messages, ctx) -> {
            if (ctx.request().mode() == ContextPipeline.CompactionMode.EMERGENCY) {
                return List.of(Message.UserMessage.of("LIGHT"));
            }
            return messages;
        };

        ContextPipeline pipeline = ContextPipeline.builder()
                .tokenEstimator(semanticEstimator)
                .messagePruner(emergencyShrinker)
                .build();

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(overflowOnce)
                .model(MODEL)
                .contextPipeline(pipeline)
                .build();

        AgentSession session = runtime.openSession("s-custom-est-emergency", Principal.anonymous());
        RunResult result = session.prompt("HEAVY");
        assertEquals("recovered", result.finalText());
        assertEquals(2, calls.get());
    }

    @Test
    void thresholdTriggeredOffloadPrunerAvoidsDoubleSubtractionAndTurnOscillationAcrossMultiTurnSession() {
        ModelSpec model200k = ModelSpec.custom("test-200k", 200_000, 8_192);
        int threshold = 80_000;
        int providerResidual = 10_000;
        // Turn 1 tool output: 180_000 ASCII chars (~45k tokens) -> with +10k residual = ~55k < 80k (unpruned)
        // Turn 2 tool output: 120_000 ASCII chars (~30k tokens) -> combined ~85k >= 80k (triggers offload of tc-1!)
        String payload1 = "A".repeat(180_000);
        String payload2 = "B".repeat(120_000);

        InMemorySessionStore store = new InMemorySessionStore();
        Map<String, String> offloadedStore = new ConcurrentHashMap<>();
        List<Integer> observedPrePruneTokens = new ArrayList<>();
        List<Boolean> observedOffloadFired = new ArrayList<>();
        AtomicInteger compactorCalls = new AtomicInteger();

        // Threshold-triggered S3-style MessagePruner: only offloads when ctx.estimatedTokens() >= ctx.threshold()
        ContextPipeline.MessagePruner thresholdPruner = (messages, ctx) -> {
            observedPrePruneTokens.add(ctx.estimatedTokens());
            if (ctx.estimatedTokens() < ctx.threshold()) {
                observedOffloadFired.add(false);
                return messages;
            }
            int cutoff = Math.max(0, messages.size() - ctx.protectedTailMessages());
            if (cutoff == 0) {
                observedOffloadFired.add(false);
                return messages;
            }
            List<Message> out = new ArrayList<>(messages.size());
            boolean changed = false;
            for (int i = 0; i < messages.size(); i++) {
                Message msg = messages.get(i);
                if (i < cutoff && msg instanceof Message.ToolMessage tm) {
                    List<ContentBlock.ToolResultBlock> rewritten = new ArrayList<>();
                    for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                        String text = tr.plainText();
                        if (text.length() > ctx.maxOldToolResultChars()) {
                            String key = "s3://" + ctx.request().sessionId() + "/" + tr.toolCallId();
                            offloadedStore.putIfAbsent(key, text);
                            rewritten.add(ContentBlock.ToolResultBlock.text(
                                    tr.toolCallId(), tr.toolName(), "[offloaded:" + key + "]", tr.isError()));
                            changed = true;
                        } else {
                            rewritten.add(tr);
                        }
                    }
                    out.add(Message.ToolMessage.of(rewritten));
                } else {
                    out.add(msg);
                }
            }
            observedOffloadFired.add(changed);
            return changed ? List.copyOf(out) : messages;
        };

        AgentTool fetchHuge = simpleTool("fetch_huge", (ctx, args) -> {
            String which = String.valueOf(args.get("which"));
            return ToolResult.ok("1".equals(which) ? payload1 : payload2);
        });

        AtomicInteger step = new AtomicInteger();
        List<Map<String, String>> toolPayloadsSeenByLlm = new ArrayList<>();
        LlmProvider simulatedProvider = (req, sig, ev) -> {
            int n = step.incrementAndGet();
            // Simulate realistic provider token counting: heuristic(actually sent request) + 10k residual
            int sentHeuristic = ContextPipeline.estimateRequestTokens(
                    req.systemPrompt(), req.tools(), req.messages(), dev.openhusky.core.context.HeuristicTokenEstimator.DEFAULT);
            TokenUsage reportedUsage = new TokenUsage(sentHeuristic + providerResidual, 30, 0, 0);

            Map<String, String> seenTools = new ConcurrentHashMap<>();
            for (Message m : req.messages()) {
                if (m instanceof Message.ToolMessage tm) {
                    for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                        seenTools.put(tr.toolCallId(), tr.plainText());
                    }
                }
            }
            toolPayloadsSeenByLlm.add(seenTools);

            if (n == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-1", "fetch_huge", "{\"which\":\"1\"}")),
                        StopReason.TOOL_USE, reportedUsage, Map.of()), StopReason.TOOL_USE, reportedUsage, model200k.id());
            }
            if (n == 3) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-2", "fetch_huge", "{\"which\":\"2\"}")),
                        StopReason.TOOL_USE, reportedUsage, Map.of()), StopReason.TOOL_USE, reportedUsage, model200k.id());
            }
            return new ChatResponse(new Message.AssistantMessage(
                    List.of(new ContentBlock.TextBlock("Done step " + n)),
                    StopReason.END_TURN, reportedUsage, Map.of()), StopReason.END_TURN, reportedUsage, model200k.id());
        };

        ContextPipeline pipeline = ContextPipeline.builder()
                .maxContextTokens(threshold)
                .protectedTailMessages(2)
                .maxOldToolResultChars(256)
                .messagePruner(thresholdPruner)
                .compactor(req -> {
                    compactorCalls.incrementAndGet();
                    return new ContextPipeline.CompactionOutcome("Unexpected compaction", List.of());
                })
                .build();

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(simulatedProvider)
                .model(model200k)
                .sessionStore(store)
                .tools(fetchHuge)
                .permissionPolicy(PermissionPolicy.allowAll())
                .contextPipeline(pipeline)
                .build();

        AgentSession session = runtime.openSession("s-s3-steady", Principal.anonymous());
        // Turn 1 (steps 1-2): builds up ~55k (< 80k threshold) unpruned
        assertEquals("Done step 2", session.prompt("Turn 1: fetch part 1").finalText());
        // Turn 2 (steps 3-4): step 4 hits ~85k >= 80k -> offloads tc-1 -> postPrune ~40k < 80k -> no L3!
        assertEquals("Done step 4", session.prompt("Turn 2: fetch part 2").finalText());
        // Turn 3 (step 5): repeat prune! prePrune MUST still see ~85k >= 80k (NO oscillation!) -> offloads tc-1 & tc-2 -> ~10k!
        assertEquals("Done step 5", session.prompt("Turn 3: continue").finalText());
        // Turn 4 (step 6): steady-state repeat prune! prePrune ~85k >= 80k -> offloads tc-1 & tc-2 -> ~10k (NO double subtraction!)
        assertEquals("Done step 6", session.prompt("Turn 4: final check").finalText());

        assertEquals(0, compactorCalls.get(), "L3 compaction must never fire while L2 offloading keeps context under threshold");
        assertEquals(6, observedPrePruneTokens.size());

        // Steps 1-3 (indices 0, 1, 2) are under threshold -> no offload
        assertFalse(observedOffloadFired.get(0));
        assertFalse(observedOffloadFired.get(1));
        assertFalse(observedOffloadFired.get(2));

        // Steps 4, 5, 6 (indices 3, 4, 5) MUST all see unpruned prePruneTokens >= threshold and offload consistently!
        for (int idx = 3; idx < 6; idx++) {
            assertTrue(observedPrePruneTokens.get(idx) >= threshold,
                    "Step " + (idx + 1) + " prePruneTokens must reflect unpruned cost >= " + threshold
                            + " to prevent oscillation, got " + observedPrePruneTokens.get(idx));
            assertTrue(observedOffloadFired.get(idx),
                    "Step " + (idx + 1) + " must keep offloading without oscillating back to raw payload");
        }

        // Verify what the LLM actually saw on each step:
        assertEquals(payload1, toolPayloadsSeenByLlm.get(1).get("tc-1"));
        assertEquals(payload1, toolPayloadsSeenByLlm.get(2).get("tc-1"));
        // Step 4: tc-1 offloaded, tc-2 raw (inside protected tail)
        assertEquals("[offloaded:s3://s-s3-steady/tc-1]", toolPayloadsSeenByLlm.get(3).get("tc-1"));
        assertEquals(payload2, toolPayloadsSeenByLlm.get(3).get("tc-2"));
        // Steps 5 & 6: BOTH tc-1 and tc-2 remain offloaded (never flip back to raw payload!)
        assertEquals("[offloaded:s3://s-s3-steady/tc-1]", toolPayloadsSeenByLlm.get(4).get("tc-1"));
        assertEquals("[offloaded:s3://s-s3-steady/tc-2]", toolPayloadsSeenByLlm.get(4).get("tc-2"));
        assertEquals("[offloaded:s3://s-s3-steady/tc-1]", toolPayloadsSeenByLlm.get(5).get("tc-1"));
        assertEquals("[offloaded:s3://s-s3-steady/tc-2]", toolPayloadsSeenByLlm.get(5).get("tc-2"));

        // Verify post-prune estimate stays accurate (~10k residual + small message tokens, NEVER double-subtracted near 0)
        List<SessionEntry> finalBranch = store.getActiveBranch("s-s3-steady");
        List<Message> projected = SessionProjector.project(finalBranch).messages();
        List<Message> prunedFinal = ContextPipeline.microPruneOldToolResults(projected, 2, 256);
        int postPruneEstimate = pipeline.estimateContextTokens(finalBranch, prunedFinal, null, List.of());
        assertTrue(postPruneEstimate >= providerResidual && postPruneEstimate < 15_000,
                "Post-prune anchored estimate must preserve residual (~10k) without double subtraction, got "
                        + postPruneEstimate);

        // Every persisted AssistantMessage with usage > 0 carries sentRequestTokens + sentEstimatorId
        List<Message.AssistantMessage> assistants = finalBranch.stream()
                .filter(SessionEntry.MessageEntry.class::isInstance)
                .map(e -> ((SessionEntry.MessageEntry) e).message())
                .filter(Message.AssistantMessage.class::isInstance)
                .map(Message.AssistantMessage.class::cast)
                .toList();
        assertEquals(6, assistants.size());
        for (Message.AssistantMessage am : assistants) {
            assertInstanceOf(Number.class, am.metadata().get(ContextPipeline.META_SENT_REQUEST_TOKENS));
            assertNotNull(am.metadata().get(ContextPipeline.META_SENT_ESTIMATOR_ID));
        }
    }

    private static SessionEntry.MessageEntry msgEntry(String id, String parentId, Message message) {
        return new SessionEntry.MessageEntry(id, parentId, Instant.now(), message);
    }

    @FunctionalInterface
    private interface ToolFn {
        ToolResult execute(ToolContext ctx, Map<String, Object> args);
    }

    private static AgentTool simpleTool(String name, ToolFn fn) {
        ToolSpec spec = new ToolSpec(name, "test tool " + name, MAPPER.createObjectNode().put("type", "object"));
        return new AgentTool() {
            @Override
            public ToolSpec spec() { return spec; }

            @Override
            public ToolExecutionMode executionMode() { return ToolExecutionMode.SEQUENTIAL; }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.execute(context, arguments);
            }
        };
    }
}
