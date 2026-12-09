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
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.core.context.CompactionCutPoint;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.HeuristicTokenEstimator;
import dev.openhusky.core.context.TokenEstimator;
import dev.openhusky.core.interceptor.DoomLoopGuardInterceptor;
import dev.openhusky.core.interceptor.StepInterceptor;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.JsonlSessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class TokenEstimationAndBudgetTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ModelSpec MODEL_128K = ModelSpec.custom("test-128k", 128_000, 4_096);
    private static final ModelSpec MODEL_1M = ModelSpec.custom("test-1m", 1_048_576, 65_536);

    @Test
    void heuristicEstimatorDistinguishesEnglishCodeCjkAndEmoji() {
        HeuristicTokenEstimator est = HeuristicTokenEstimator.DEFAULT;

        assertEquals(0, est.estimateText(null));
        assertEquals(0, est.estimateText(""));
        assertEquals(0, est.estimateMessage(null));
        assertEquals(0, est.estimateMessages(List.of()));
        assertEquals(0, est.estimateTools(List.of()));

        // 400 ASCII alphanumeric/space chars -> 100 tokens (~4 chars/token)
        String english = "hello world ".repeat(33) + "abcd"; // 400 chars
        assertEquals(400, english.length());
        assertEquals(100, est.estimateText(english));

        // 400 ASCII code/JSON punctuation chars -> 160 tokens (0.40 tok/char > English 0.25)
        String punctuation = "{}[]():;,\"'".repeat(36) + "{}[]";
        assertEquals(400, punctuation.length());
        assertEquals(160, est.estimateText(punctuation));

        // 1,000 CJK characters -> 1,250 tokens (1.25 tok/char, fixing old 3-4x undercount)
        String chinese = "中".repeat(1_000);
        assertEquals(1_250, est.estimateText(chinese));

        // 10 emoji surrogate pairs (20 UTF-16 chars, 10 code points) -> 20 tokens (2.0 tok/emoji)
        String emojis = "\uD83D\uDE80".repeat(10);
        assertEquals(20, est.estimateText(emojis));
    }

    @Test
    void heuristicEstimatorCountsNestedToolResultImagesWithoutScanningBase64() {
        HeuristicTokenEstimator est = HeuristicTokenEstimator.DEFAULT;
        String hugeBase64 = "A".repeat(100_000);

        Message userWithImg = new Message.UserMessage(List.of(
                new ContentBlock.TextBlock("inspect this"),
                ContentBlock.ImageBlock.fromBase64("image/png", hugeBase64)
        ), Map.of());
        int userTokens = est.estimateMessage(userWithImg);
        assertTrue(userTokens >= HeuristicTokenEstimator.DEFAULT_IMAGE_TOKENS
                        && userTokens < HeuristicTokenEstimator.DEFAULT_IMAGE_TOKENS + 50,
                "Expected fixed image cost (~1200) without scanning 100KB base64, got " + userTokens);

        // Bug 1 regression: ImageBlock nested inside ToolResultBlock must be counted
        ContentBlock.ToolResultBlock nestedResult = new ContentBlock.ToolResultBlock(
                "call_1",
                "screenshot",
                List.of(
                        new ContentBlock.TextBlock("ok"),
                        ContentBlock.ImageBlock.fromBase64("image/png", hugeBase64)
                ),
                false
        );
        Message toolMsg = Message.ToolMessage.of(nestedResult);
        int toolTokens = est.estimateMessage(toolMsg);
        assertTrue(toolTokens >= HeuristicTokenEstimator.DEFAULT_IMAGE_TOKENS
                        && toolTokens < HeuristicTokenEstimator.DEFAULT_IMAGE_TOKENS + 50,
                "Expected nested ToolResultBlock image to be counted (~1200) without scanning base64, got " + toolTokens);
    }

    @Test
    void heuristicEstimatorIncludesToolSchemaOverheadAndFields() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("path").put("type", "string").put("description", "Absolute path to file");
        ToolSpec tool = new ToolSpec("read_file", "Reads a file from the workspace", schema);

        int tokens = HeuristicTokenEstimator.DEFAULT.estimateTools(List.of(tool));
        assertTrue(tokens > HeuristicTokenEstimator.TOOL_SCHEMA_OVERHEAD_TOKENS + 20,
                "Expected tool overhead + name/description/schema tokens, got " + tokens);
    }

    @Test
    void usageAnchoredEstimationAvoidsHiddenReasoningInflationAndCountsCacheAndTrailing() {
        // Hidden reasoning case: input=10_000 (incl cacheRead=7_000, cacheWrite=1_000), output=6_000
        // where 5,900 output tokens were hidden thoughts not echoed in AssistantMessage content.
        TokenUsage usageWithCacheAndHiddenReasoning = new TokenUsage(2_000, 6_000, 7_000, 1_000);
        Message.AssistantMessage shortReply = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock("Done.")),
                StopReason.END_TURN,
                usageWithCacheAndHiddenReasoning,
                Map.of()
        );
        Message.UserMessage trailingUser = Message.UserMessage.of("继续下一步");
        SessionEntry.CustomEntry trailingCustom = new SessionEntry.CustomEntry(
                "c1", "e3", Instant.now(), "note", Map.of("text", "extra context"), true);

        List<SessionEntry> branch = List.of(
                msgEntry("e1", null, Message.UserMessage.of("start")),
                msgEntry("e2", "e1", shortReply),
                msgEntry("e3", "e2", trailingUser),
                trailingCustom
        );

        int estimated = ContextPipeline.estimateBranchContextTokens(branch);
        int expectedAssistant = HeuristicTokenEstimator.DEFAULT.estimateMessage(shortReply);
        List<Message> projectedCustom = dev.openhusky.session.SessionProjector.project(List.of(trailingCustom)).messages();
        assertEquals(1, projectedCustom.size());
        int expectedTrailing = HeuristicTokenEstimator.DEFAULT.estimateMessages(List.of(
                trailingUser,
                projectedCustom.get(0)
        ));
        // Baseline must be totalInputTokens (10_000) + visible assistant estimate (NOT 10_000 + 6_000!)
        assertTrue(estimated < 10_500, "Hidden reasoning output tokens must not inflate context estimate: " + estimated);
        assertEquals(10_000 + expectedAssistant + expectedTrailing, estimated);
    }

    @Test
    void usageAnchorResetsAfterCompactionAndFallsBackOnMaxRecentTurnsTruncation() {
        TokenUsage oldUsage = new TokenUsage(50_000, 500, 0, 0);
        Message.AssistantMessage oldAssistant = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock("old reply")),
                StopReason.END_TURN, oldUsage, Map.of());

        // 1. After CompactionEntry, old usage before compaction MUST be ignored
        List<SessionEntry> postCompaction = List.of(
                msgEntry("e1", null, Message.UserMessage.of("old turn")),
                msgEntry("e2", "e1", oldAssistant),
                new SessionEntry.CompactionEntry("c1", "e2", Instant.now(), "concise summary", "e3", 50_500, Map.of(), BranchSnapshot.EMPTY),
                msgEntry("e3", "c1", Message.UserMessage.of("fresh prompt"))
        );
        int postCompactTokens = ContextPipeline.estimateBranchContextTokens(postCompaction);
        assertTrue(postCompactTokens > 0 && postCompactTokens < 1_000,
                "Pre-compaction usage (50k) must be ignored after CompactionEntry, got " + postCompactTokens);

        // 2. Empty branch with no system prompt or tools returns 0 (not priming=3)
        assertEquals(0, ContextPipeline.estimateBranchContextTokens(List.of()));

        // 3. When maxRecentTurns truncates history, old usage anchor is invalidated
        List<SessionEntry> multiTurn = List.of(
                msgEntry("t1u", null, Message.UserMessage.of("turn 1")),
                msgEntry("t1a", "t1u", oldAssistant),
                msgEntry("t2u", "t1a", Message.UserMessage.of("turn 2")),
                msgEntry("t2a", "t2u", Message.AssistantMessage.text("reply 2")),
                msgEntry("t3u", "t2a", Message.UserMessage.of("turn 3"))
        );
        ContextPipeline windowedPipeline = ContextPipeline.builder().maxRecentTurns(1).build();
        ContextPipeline.PreparedContext prepared = windowedPipeline.prepareBranch(
                multiTurn, MODEL_128K, null, null, List.of(),
                ContextPipeline.CompactionMode.PROACTIVE, AbortSignal.none());
        assertTrue(prepared.tokensBefore() < 1_000,
                "Windowed history must not reuse truncated turn's 50k usage anchor, got " + prepared.tokensBefore());
    }

    @Test
    void turnZeroIncludesSystemPromptAndToolSchemasInProactiveCompactionDecision() {
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicBoolean compactorCalled = new AtomicBoolean(false);
        AtomicInteger capturedEstimatedTokens = new AtomicInteger();

        // Small model window with low reserve so systemPrompt + tool schemas alone push Turn 0 over threshold
        ModelSpec smallModel = ModelSpec.custom("small-model", 4_000, 512);
        String bigSystemPrompt = "System policy rule. ".repeat(400); // ~2000 tokens
        ObjectNode bigSchema = MAPPER.createObjectNode();
        bigSchema.put("type", "object");
        bigSchema.put("description", "schema ".repeat(300));
        AgentTool bigTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("big_tool", "A tool with large schema ".repeat(50), bigSchema);
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> arguments) {
                return ToolResult.ok("done");
            }
        };

        ContextPipeline pipeline = ContextPipeline.builder()
                .compactionThresholdRatio(0.80)
                .reserveTokens(512)
                .protectedTailMessages(2)
                .keepRecentTokens(1)
                .compactor(req -> {
                    compactorCalled.set(true);
                    capturedEstimatedTokens.set(req.estimatedTokens());
                    return new ContextPipeline.CompactionOutcome("Compacted summary", List.of());
                })
                .build();

        LlmClient client = LlmClient.of((req, sig, ev) ->
                new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, smallModel.id()));

        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(client)
                .model(smallModel)
                .systemPrompt(bigSystemPrompt)
                .tool(bigTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .sessionStore(store)
                .contextPipeline(pipeline)
                .build();

        // Seed 3 short prior messages (without provider usage) so a valid cut point exists
        String sid = "turn0-sys-tools";
        store.create(dev.openhusky.session.SessionHeader.builder(sid)
                .principalId(Principal.anonymous().id())
                .tenantId(Principal.anonymous().tenantId())
                .build());
        store.appendToLeaf(sid, p -> msgEntry("m1", p, Message.UserMessage.of("hi 1")));
        store.appendToLeaf(sid, p -> msgEntry("m2", p, Message.AssistantMessage.text("ok 1")));
        store.appendToLeaf(sid, p -> msgEntry("m3", p, Message.UserMessage.of("hi 2")));

        AgentSession session = runtime.openSession(sid, Principal.anonymous());
        session.prompt("go");

        assertTrue(compactorCalled.get(),
                "Proactive compaction must trigger when systemPrompt + ToolSpecs exceed threshold");
        assertTrue(capturedEstimatedTokens.get() > 2_000,
                "Estimated tokens must include systemPrompt + ToolSpecs, got " + capturedEstimatedTokens.get());

        // Bug 2 regression: CompactionEntry.tokensBefore stores token count (not message count)
        SessionEntry.CompactionEntry ce = session.history().stream()
                .filter(SessionEntry.CompactionEntry.class::isInstance)
                .map(SessionEntry.CompactionEntry.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals(capturedEstimatedTokens.get(), ce.tokensBefore(),
                "CompactionEntry.tokensBefore must store estimated tokens, not message count");
        assertTrue(ce.tokensBefore() > 100);
        assertTrue(ce.metadata().containsKey("messagesBefore"));
        assertTrue(ce.metadata().containsKey("messagesAfter"));
    }

    @Test
    void manualCompactNowPersistsRealTokensBeforeAndMessagesMetadata() {
        InMemorySessionStore store = new InMemorySessionStore();
        LlmClient client = LlmClient.of((req, sig, ev) ->
                new ChatResponse(Message.AssistantMessage.text("reply " + "中".repeat(200)),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL_128K.id()));

        ContextPipeline pipeline = ContextPipeline.builder()
                .protectedTailMessages(2)
                .keepRecentTokens(10)
                .compactor(req -> new ContextPipeline.CompactionOutcome("Manual summary", List.of()))
                .build();

        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(client)
                .model(MODEL_128K)
                .sessionStore(store)
                .contextPipeline(pipeline)
                .build();

        AgentSession session = runtime.openSession("manual-tokens-before", Principal.anonymous());
        session.prompt("第一轮提问 " + "汉".repeat(200));
        session.prompt("第二轮提问 " + "字".repeat(200));

        assertTrue(session.compactNow());

        SessionEntry.CompactionEntry ce = session.history().stream()
                .filter(SessionEntry.CompactionEntry.class::isInstance)
                .map(SessionEntry.CompactionEntry.class::cast)
                .findFirst()
                .orElseThrow();
        // 4 messages x ~200 CJK chars => > 1,000 tokens (previously wrongly persisted as 4!)
        assertTrue(ce.tokensBefore() > 900,
                "Manual compactNow CompactionEntry.tokensBefore must be real token count, got " + ce.tokensBefore());
        assertEquals(4, ce.metadata().get("messagesBefore"));
        assertNotNull(ce.metadata().get("messagesAfter"));
    }

    @Test
    void compactionCutPointRespectsCjkWeightAndCustomTokenEstimatorSpi() {
        // 4 CJK messages of 100 chars each (~129 tokens each with HeuristicTokenEstimator)
        List<SessionEntry> branch = List.of(
                msgEntry("e1", null, Message.UserMessage.of("甲".repeat(100))),
                msgEntry("e2", "e1", Message.AssistantMessage.text("乙".repeat(100))),
                msgEntry("e3", "e2", Message.UserMessage.of("丙".repeat(100))),
                msgEntry("e4", "e3", Message.AssistantMessage.text("丁".repeat(100)))
        );

        // keepRecentTokens=250 with CJK heuristic: e4 (~129) + e3 (~129) = ~258 >= 250 -> keeps e3,e4; compacts e1,e2
        Optional<CompactionCutPoint.CutResult> cjkCut =
                CompactionCutPoint.findCutPoint(branch, 250, 1, HeuristicTokenEstimator.DEFAULT);
        assertTrue(cjkCut.isPresent());
        assertEquals("e3", cjkCut.get().firstKeptEntryId());

        // Custom SPI estimator returning 10 tokens/message -> 4 messages total = 40 < 250 -> no cut point
        TokenEstimator tinyEstimator = new TokenEstimator() {
            @Override public int estimateText(String text) { return text == null || text.isEmpty() ? 0 : 10; }
            @Override public int estimateMessage(Message message) { return 10; }
            @Override public int estimateTools(List<ToolSpec> tools) { return 0; }
        };
        assertTrue(CompactionCutPoint.findCutPoint(branch, 250, 1, tinyEstimator).isEmpty());

        // Custom SPI estimator plugged into ContextPipeline.Builder is used for prepareBranch
        ContextPipeline customPipeline = ContextPipeline.builder()
                .tokenEstimator(tinyEstimator)
                .build();
        ContextPipeline.PreparedContext prepared = customPipeline.prepareBranch(
                branch, MODEL_128K, null, null, List.of(),
                ContextPipeline.CompactionMode.PROACTIVE, AbortSignal.none());
        // 4 * 10 + 3 priming = 43
        assertEquals(43, prepared.tokensBefore());
    }

    @Test
    void builderBudgetOptionsConfigureReserveTokensSoftCapAndPreserveOnWithMaxRecentTurns() {
        // Default reserveTokens = 16_384; on 128k model with 4k maxOutput:
        // effectiveReserve = max(4096, 16384) = 16384; (128000 - 16384) * 0.80 = 89_292
        ContextPipeline defaultPipeline = ContextPipeline.builder().build();
        assertEquals(ContextPipeline.DEFAULT_RESERVE_TOKENS, defaultPipeline.reserveTokens());
        assertEquals(0, defaultPipeline.maxContextTokens());
        assertSame(HeuristicTokenEstimator.DEFAULT, defaultPipeline.tokenEstimator());
        assertEquals((int) ((128_000 - 16_384) * 0.80), defaultPipeline.computeThreshold(MODEL_128K));

        // On 1M model with 65_536 maxOutput > 16_384 reserve: effectiveReserve = 65_536
        assertEquals((int) ((1_048_576 - 65_536) * 0.80), defaultPipeline.computeThreshold(MODEL_1M));

        // On small 16k local model, default 16_384 reserve is bounded to window/4 (4_000) so it isn't starved
        ModelSpec smallLocal = ModelSpec.custom("local-16k", 16_000, 2_048);
        assertEquals((int) ((16_000 - 4_000) * 0.80), defaultPipeline.computeThreshold(smallLocal));

        // Soft cap maxContextTokens = 250_000 caps 1M model threshold
        TokenEstimator customEst = new HeuristicTokenEstimator(800);
        ContextPipeline capped = ContextPipeline.builder()
                .tokenEstimator(customEst)
                .reserveTokens(32_000)
                .maxContextTokens(250_000)
                .build();
        assertEquals(250_000, capped.computeThreshold(MODEL_1M));
        assertEquals((int) ((128_000 - 32_000) * 0.80), capped.computeThreshold(MODEL_128K));

        // withMaxRecentTurns preserves tokenEstimator, reserveTokens, and maxContextTokens
        ContextPipeline copied = capped.withMaxRecentTurns(5);
        assertEquals(5, copied.maxRecentTurns());
        assertSame(customEst, copied.tokenEstimator());
        assertEquals(32_000, copied.reserveTokens());
        assertEquals(250_000, copied.maxContextTokens());

        // Validation guards
        assertThrows(NullPointerException.class, () -> ContextPipeline.builder().tokenEstimator(null));
        assertThrows(IllegalArgumentException.class, () -> ContextPipeline.builder().reserveTokens(-1));
        assertThrows(IllegalArgumentException.class, () -> ContextPipeline.builder().maxContextTokens(-1));
        assertThrows(IllegalArgumentException.class, () -> new HeuristicTokenEstimator(-1));
    }

    @Test
    void firstPrunePreventsUnnecessaryL3CompactionForDefaultL2AndCustomPruner() {
        // Turn 5 sent unpruned context (~50k prior + ~40k tool result = ~90k heuristic, 100k provider input -> +10k residual).
        // On Turn 6, L2 shrinks the 40k tool output to ~1k -> post-prune estimate ~61k < 80k threshold, so L3 MUST NOT run.
        String prior50k = "a".repeat(200_000);   // 50_000 tokens
        String hugeTool40k = "b".repeat(160_000); // 40_000 tokens
        Message.UserMessage u1 = Message.UserMessage.of(prior50k);
        Message.AssistantMessage a1 = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("tc1", "read_big", "{}")),
                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
        Message.ToolMessage t1 = Message.ToolMessage.of(
                ContentBlock.ToolResultBlock.text("tc1", "read_big", hugeTool40k, false));

        int sentBaseline = ContextPipeline.estimateRequestTokens(
                null, List.of(), List.of(u1, a1, t1), HeuristicTokenEstimator.DEFAULT);
        assertTrue(sentBaseline >= 90_000 && sentBaseline <= 90_200, "Unexpected baseline: " + sentBaseline);

        Message.AssistantMessage turn5Reply = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock("Analyzed.")),
                StopReason.END_TURN,
                new TokenUsage(100_000, 100, 0, 0),
                Map.of(
                        ContextPipeline.META_SENT_REQUEST_TOKENS, sentBaseline,
                        ContextPipeline.META_SENT_ESTIMATOR_ID, ContextPipeline.estimatorFingerprint(HeuristicTokenEstimator.DEFAULT)
                ));

        List<SessionEntry> branch = List.of(
                msgEntry("e1", null, u1),
                msgEntry("e2", "e1", a1),
                msgEntry("e3", "e2", t1),
                msgEntry("e4", "e3", turn5Reply),
                msgEntry("e5", "e4", Message.UserMessage.of("Continue with next step"))
        );

        // (a) Default L2 microPruneOldToolResults
        AtomicBoolean defaultCompactorCalled = new AtomicBoolean(false);
        ContextPipeline defaultPipeline = ContextPipeline.builder()
                .maxContextTokens(80_000)
                .protectedTailMessages(2)
                .maxOldToolResultChars(4_000)
                .compactor(req -> {
                    defaultCompactorCalled.set(true);
                    return new ContextPipeline.CompactionOutcome("should not compact", List.of());
                })
                .build();

        ContextPipeline.PreparedContext defaultPrepared = defaultPipeline.prepareBranch(
                branch, MODEL_128K, null, ContextPipeline.CompactionMode.PROACTIVE, AbortSignal.none());
        assertFalse(defaultPrepared.compacted());
        assertFalse(defaultCompactorCalled.get(), "L3 compactor must not fire when default L2 brings estimate below threshold");
        assertTrue(defaultPrepared.tokensBefore() >= 60_500 && defaultPrepared.tokensBefore() <= 62_000,
                "Expected ~61k post-prune anchored tokens, got " + defaultPrepared.tokensBefore());

        // (b) Custom MessagePruner offloading old tool output to a compact pointer
        AtomicBoolean customCompactorCalled = new AtomicBoolean(false);
        AtomicInteger seenPrePruneTokens = new AtomicInteger();
        ContextPipeline.MessagePruner customPruner = (messages, ctx) -> {
            seenPrePruneTokens.set(ctx.estimatedTokens());
            return ContextPipeline.microPruneOldToolResults(messages, ctx.protectedTailMessages(), 4_000);
        };
        ContextPipeline customPipeline = ContextPipeline.builder()
                .maxContextTokens(80_000)
                .protectedTailMessages(2)
                .maxOldToolResultChars(4_000)
                .messagePruner(customPruner)
                .compactor(req -> {
                    customCompactorCalled.set(true);
                    return new ContextPipeline.CompactionOutcome("should not compact", List.of());
                })
                .build();

        ContextPipeline.PreparedContext customPrepared = customPipeline.prepareBranch(
                branch, MODEL_128K, null, ContextPipeline.CompactionMode.PROACTIVE, AbortSignal.none());
        assertTrue(seenPrePruneTokens.get() >= 100_000,
                "PruneContext must see unpruned anchored estimate (~100k), got " + seenPrePruneTokens.get());
        assertFalse(customPrepared.compacted());
        assertFalse(customCompactorCalled.get(), "L3 compactor must not fire when custom pruner brings estimate below threshold");
        assertEquals(defaultPrepared.tokensBefore(), customPrepared.tokensBefore());
    }

    @Test
    void trailingMessagePruningAfterAnchorReflectedInBothA2AndLegacyFallback() {
        Message.UserMessage u1 = Message.UserMessage.of("start");
        int baseHeuristic = ContextPipeline.estimateRequestTokens(null, List.of(), List.of(u1), HeuristicTokenEstimator.DEFAULT);

        Message.AssistantMessage a2Anchored = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("tc-tail", "dump", "{}")),
                StopReason.TOOL_USE,
                new TokenUsage(15_000, 50, 0, 0),
                Map.of(
                        ContextPipeline.META_SENT_REQUEST_TOKENS, baseHeuristic,
                        ContextPipeline.META_SENT_ESTIMATOR_ID, ContextPipeline.estimatorFingerprint(HeuristicTokenEstimator.DEFAULT)
                ));
        Message.AssistantMessage legacyAnchored = new Message.AssistantMessage(
                List.of(new ContentBlock.ToolCallBlock("tc-tail", "dump", "{}")),
                StopReason.TOOL_USE,
                new TokenUsage(15_000, 50, 0, 0),
                Map.of());

        // Huge fresh ToolMessage appended AFTER lastReportedMsg (~10_000 tokens)
        Message.ToolMessage hugeTrailingTool = Message.ToolMessage.of(
                ContentBlock.ToolResultBlock.text("tc-tail", "dump", "x".repeat(40_000), false));

        List<SessionEntry> a2Branch = List.of(
                msgEntry("e1", null, u1),
                msgEntry("e2", "e1", a2Anchored),
                msgEntry("e3", "e2", hugeTrailingTool)
        );
        List<SessionEntry> legacyBranch = List.of(
                msgEntry("e1", null, u1),
                msgEntry("e2", "e1", legacyAnchored),
                msgEntry("e3", "e2", hugeTrailingTool)
        );

        ContextPipeline.MessagePruner trailingShrinker = (messages, ctx) -> {
            List<Message> out = new ArrayList<>(messages.size());
            for (Message m : messages) {
                if (m instanceof Message.ToolMessage) {
                    out.add(Message.ToolMessage.of(
                            ContentBlock.ToolResultBlock.text("tc-tail", "dump", "pruned", false)));
                } else {
                    out.add(m);
                }
            }
            return List.copyOf(out);
        };

        AtomicInteger a2Pre = new AtomicInteger();
        ContextPipeline a2Pipeline = ContextPipeline.builder()
                .messagePruner((msgs, ctx) -> {
                    a2Pre.set(ctx.estimatedTokens());
                    return trailingShrinker.prune(msgs, ctx);
                })
                .build();
        ContextPipeline.PreparedContext a2Prepared = a2Pipeline.prepareBranch(
                a2Branch, MODEL_128K, null, ContextPipeline.CompactionMode.PROACTIVE, AbortSignal.none());
        assertTrue(a2Pre.get() >= 25_000, "A2 pre-prune should include ~10k trailing tool output, got " + a2Pre.get());
        assertTrue(a2Prepared.tokensBefore() < 16_000 && a2Prepared.tokensBefore() >= 15_000,
                "A2 post-prune must reflect pruned trailing message (~15k), got " + a2Prepared.tokensBefore());

        AtomicInteger legacyPre = new AtomicInteger();
        ContextPipeline legacyPipeline = ContextPipeline.builder()
                .messagePruner((msgs, ctx) -> {
                    legacyPre.set(ctx.estimatedTokens());
                    return trailingShrinker.prune(msgs, ctx);
                })
                .build();
        ContextPipeline.PreparedContext legacyPrepared = legacyPipeline.prepareBranch(
                legacyBranch, MODEL_128K, null, ContextPipeline.CompactionMode.PROACTIVE, AbortSignal.none());
        assertTrue(legacyPre.get() >= 25_000, "Legacy pre-prune should include ~10k trailing tool output, got " + legacyPre.get());
        assertTrue(legacyPrepared.tokensBefore() < 16_000 && legacyPrepared.tokensBefore() >= 15_000,
                "Legacy post-prune must reflect pruned trailing message (~15k), got " + legacyPrepared.tokensBefore());

        // When anchor assistant message itself is dropped without sentRequestTokens, fall back cleanly to heuristic
        ContextPipeline anchorDropPipeline = ContextPipeline.builder()
                .messagePruner((msgs, ctx) -> List.of(Message.UserMessage.of("only kept message")))
                .build();
        ContextPipeline.PreparedContext droppedPrepared = anchorDropPipeline.prepareBranch(
                legacyBranch, MODEL_128K, null, ContextPipeline.CompactionMode.PROACTIVE, AbortSignal.none());
        int expectedFallback = ContextPipeline.estimateRequestTokens(
                null, List.of(), List.of(Message.UserMessage.of("only kept message")), HeuristicTokenEstimator.DEFAULT);
        assertEquals(expectedFallback, droppedPrepared.tokensBefore());
    }

    @Test
    void positiveResidualPreservedAndOverestimationShrinkageScalesSafelyWithoutUnderflow() {
        // Use a deterministic TokenEstimator so every arithmetic branch is verified to the exact token.
        TokenEstimator exactEstimator = new TokenEstimator() {
            @Override
            public int estimateText(String text) {
                return text == null ? 0 : text.length();
            }

            @Override
            public int estimateMessage(Message message) {
                if (message == null) {
                    return 0;
                }
                if (message instanceof Message.ToolMessage tm) {
                    return tm.toolResults().get(0).plainText().length();
                }
                return message.plainText().length();
            }

            @Override
            public int estimateTools(List<ToolSpec> tools) {
                return 0;
            }
        };

        String estId = ContextPipeline.estimatorFingerprint(exactEstimator);
        ContextPipeline pipeline = ContextPipeline.builder().tokenEstimator(exactEstimator).build();

        // (a) Positive +20k residual preserved across growth AND shrinkage:
        // U = 50_000, H = 30_000 (residual = +20_000)
        Message.AssistantMessage posAnchor = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock("ok")),
                StopReason.END_TURN,
                new TokenUsage(50_000, 10, 0, 0),
                Map.of(
                        ContextPipeline.META_SENT_REQUEST_TOKENS, 30_000L, // Long to verify Number handling
                        ContextPipeline.META_SENT_ESTIMATOR_ID, estId
                ));
        List<SessionEntry> posBranch = List.of(
                msgEntry("e1", null, Message.UserMessage.of("u")),
                msgEntry("e2", "e1", posAnchor)
        );
        // Growth: currentHeuristic = 34_997 + 3 priming = 35_000 -> 50_000 + (35_000 - 30_000) = 55_000
        int grown = pipeline.estimateContextTokens(
                posBranch, List.of(Message.UserMessage.of("x".repeat(34_997))), null, List.of());
        assertEquals(55_000, grown);
        // Shrinkage with U >= H: currentHeuristic = 19_997 + 3 = 20_000 -> 50_000 + (20_000 - 30_000) = 40_000
        int shrunkPos = pipeline.estimateContextTokens(
                posBranch, List.of(Message.UserMessage.of("x".repeat(19_997))), null, List.of());
        assertEquals(40_000, shrunkPos);

        // (b) Heuristic overestimation shrinkage (U = 25_000, H = 45_000 -> pruned to H' = 5_100):
        // Safe proportional scaling: (25_000 * 5_100) / 45_000 = 2_833 (strictly positive, never 0!)
        Message.AssistantMessage overAnchor = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock("ok")),
                StopReason.END_TURN,
                new TokenUsage(25_000, 10, 0, 0),
                Map.of(
                        ContextPipeline.META_SENT_REQUEST_TOKENS, 45_000,
                        ContextPipeline.META_SENT_ESTIMATOR_ID, estId
                ));
        List<SessionEntry> overBranch = List.of(
                msgEntry("e1", null, Message.UserMessage.of("u")),
                msgEntry("e2", "e1", overAnchor)
        );
        int scaled = pipeline.estimateContextTokens(
                overBranch, List.of(Message.UserMessage.of("x".repeat(5_097))), null, List.of());
        assertEquals(2_833, scaled);

        // (c) Estimator mismatch falls back to legacy Branch 2 instead of subtracting across incompatible scales
        Message.AssistantMessage mismatchAnchor = new Message.AssistantMessage(
                List.of(new ContentBlock.TextBlock("ok")),
                StopReason.END_TURN,
                new TokenUsage(25_000, 10, 0, 0),
                Map.of(
                        ContextPipeline.META_SENT_REQUEST_TOKENS, 45_000,
                        ContextPipeline.META_SENT_ESTIMATOR_ID, "heuristic:999"
                ));
        List<SessionEntry> mismatchBranch = List.of(
                msgEntry("e1", null, Message.UserMessage.of("u")),
                msgEntry("e2", "e1", mismatchAnchor),
                msgEntry("e3", "e2", Message.UserMessage.of("12345"))
        );
        int mismatchEstimate = pipeline.estimateContextTokens(
                mismatchBranch,
                List.of(Message.UserMessage.of("u"), mismatchAnchor, Message.UserMessage.of("12345")),
                null,
                List.of());
        // Branch 2: 25_000 + min(10, 2) + 5 = 25_007
        assertEquals(25_007, mismatchEstimate);
    }

    @Test
    void ephemeralStepInterceptorNudgeCancelsOutAndMetadataSurvivesJsonlRoundTrip(@TempDir Path tempDir) {
        String ephemeralNudge = "EPHEMERAL_NUDGE " + "n".repeat(4_000); // ~1_000 tokens
        int nudgeTokens = HeuristicTokenEstimator.DEFAULT.estimateMessage(Message.UserMessage.of(ephemeralNudge));
        assertTrue(nudgeTokens >= 1_000);

        AtomicInteger stepCounter = new AtomicInteger();
        StepInterceptor nudgeOnFirstStep = (ctx, next) -> {
            if (stepCounter.incrementAndGet() == 1) {
                List<Message> nudged = new ArrayList<>(ctx.request().messages());
                nudged.add(Message.UserMessage.of(ephemeralNudge));
                return next.proceed(ctx.withRequest(ctx.request().toBuilder().messages(nudged).build()));
            }
            return next.proceed(ctx);
        };

        int providerResidual = 5_000;
        AtomicInteger firstStepSentHeuristic = new AtomicInteger();
        LlmClient client = LlmClient.of((req, sig, ev) -> {
            int reqHeuristic = ContextPipeline.estimateRequestTokens(
                    req.systemPrompt(), req.tools(), req.messages(), HeuristicTokenEstimator.DEFAULT);
            if (stepCounter.get() == 1) {
                firstStepSentHeuristic.set(reqHeuristic);
            }
            TokenUsage usage = new TokenUsage(reqHeuristic + providerResidual, 20, 0, 0);
            return new ChatResponse(
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.TextBlock("ack")),
                            StopReason.END_TURN, usage, Map.of()),
                    StopReason.END_TURN, usage, MODEL_128K.id());
        });

        AtomicInteger turn2EstimatedTokens = new AtomicInteger();
        ContextPipeline pipeline = ContextPipeline.builder()
                .messagePruner((msgs, ctx) -> {
                    if (stepCounter.get() >= 1) {
                        turn2EstimatedTokens.set(ctx.estimatedTokens());
                    }
                    return msgs;
                })
                .build();

        JsonlSessionStore store = JsonlSessionStore.open(tempDir);
        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(client)
                .model(MODEL_128K)
                .sessionStore(store)
                .stepInterceptor(nudgeOnFirstStep)
                .stepInterceptor(DoomLoopGuardInterceptor.defaults())
                .contextPipeline(pipeline)
                .build();

        String sid = "jsonl-a2-roundtrip";
        AgentSession session = runtime.openSession(sid, Principal.anonymous());
        session.prompt("hello world");

        // Verify persisted assistant metadata recorded sentRequestTokens INCLUDING the ephemeral nudge
        List<SessionEntry> branchAfterTurn1 = store.getActiveBranch(sid);
        Message.AssistantMessage persistedTurn1 = branchAfterTurn1.stream()
                .filter(SessionEntry.MessageEntry.class::isInstance)
                .map(e -> ((SessionEntry.MessageEntry) e).message())
                .filter(Message.AssistantMessage.class::isInstance)
                .map(Message.AssistantMessage.class::cast)
                .findFirst()
                .orElseThrow();
        Object rawSent = persistedTurn1.metadata().get(ContextPipeline.META_SENT_REQUEST_TOKENS);
        assertInstanceOf(Number.class, rawSent);
        assertEquals(firstStepSentHeuristic.get(), ((Number) rawSent).intValue());
        assertEquals(
                ContextPipeline.estimatorFingerprint(HeuristicTokenEstimator.DEFAULT),
                persistedTurn1.metadata().get(ContextPipeline.META_SENT_ESTIMATOR_ID));

        // Reload from disk via a brand-new JsonlSessionStore instance and verify parity
        JsonlSessionStore reloadedStore = JsonlSessionStore.open(tempDir);
        List<SessionEntry> reloadedBranch = reloadedStore.getActiveBranch(sid);
        List<Message> nextProjected = new ArrayList<>(
                dev.openhusky.session.SessionProjector.project(reloadedBranch).messages());
        nextProjected.add(Message.UserMessage.of("follow up"));

        int liveEstimate = pipeline.estimateContextTokens(branchAfterTurn1, nextProjected, null, List.of());
        int reloadedEstimate = pipeline.estimateContextTokens(reloadedBranch, nextProjected, null, List.of());
        assertEquals(liveEstimate, reloadedEstimate, "Estimate must match identically after JSONL reload");

        // Run Turn 2 (without ephemeral nudge): ephemeral nudge tokens (~1000) MUST cancel out!
        session.prompt("follow up");
        int unnudgedHeuristic = ContextPipeline.estimateRequestTokens(
                null, List.of(), nextProjected, HeuristicTokenEstimator.DEFAULT);
        assertEquals(unnudgedHeuristic + providerResidual, turn2EstimatedTokens.get(),
                "Ephemeral StepInterceptor nudge tokens must cancel out on Turn 2");
        assertTrue(turn2EstimatedTokens.get() < persistedTurn1.usage().totalInputTokens() - 500,
                "Turn 2 estimate must drop after ephemeral nudge disappears");
    }

    @Test
    void doomLoopGuardEphemeralNudgeCancelsOutOnSubsequentStep() {
        int providerResidual = 4_000;
        AtomicBoolean nudgeObserved = new AtomicBoolean(false);
        AtomicInteger callIdx = new AtomicInteger();
        AtomicInteger nudgedStepSentTokens = new AtomicInteger();
        AtomicInteger turn2PrePruneTokens = new AtomicInteger();

        ObjectNode emptySchema = MAPPER.createObjectNode().put("type", "object");
        AgentTool pingTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("ping", "ping tool", emptySchema);
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> arguments) {
                return ToolResult.ok("pong");
            }
        };

        LlmClient client = LlmClient.of((req, sig, ev) -> {
            int n = callIdx.incrementAndGet();
            int sentHeuristic = ContextPipeline.estimateRequestTokens(
                    req.systemPrompt(), req.tools(), req.messages(), HeuristicTokenEstimator.DEFAULT);
            TokenUsage usage = new TokenUsage(sentHeuristic + providerResidual, 15, 0, 0);
            if (n <= 2) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("p" + n, "ping", "{}")),
                        StopReason.TOOL_USE, usage, Map.of()), StopReason.TOOL_USE, usage, MODEL_128K.id());
            }
            if (n == 3) {
                nudgedStepSentTokens.set(sentHeuristic);
                assertTrue(req.messages().get(req.messages().size() - 1).plainText().startsWith("Notice: You have called 'ping'"),
                        "Expected DoomLoopGuardInterceptor ephemeral nudge on step 3");
            }
            return new ChatResponse(new Message.AssistantMessage(
                    List.of(new ContentBlock.TextBlock("recovered")),
                    StopReason.END_TURN, usage, Map.of()), StopReason.END_TURN, usage, MODEL_128K.id());
        });

        ContextPipeline pipeline = ContextPipeline.builder()
                .messagePruner((msgs, ctx) -> {
                    if (callIdx.get() == 3) {
                        turn2PrePruneTokens.set(ctx.estimatedTokens());
                    }
                    return msgs;
                })
                .build();

        InMemorySessionStore store = new InMemorySessionStore();
        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(client)
                .model(MODEL_128K)
                .sessionStore(store)
                .tool(pingTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .stepInterceptor(DoomLoopGuardInterceptor.builder()
                        .nudgeThreshold(2)
                        .breakThreshold(4)
                        .onDetected(ev -> {
                            if ("NUDGE".equals(ev.action())) {
                                nudgeObserved.set(true);
                            }
                        })
                        .build())
                .contextPipeline(pipeline)
                .build();

        AgentSession session = runtime.openSession("doom-nudge-cancel", Principal.anonymous());
        session.prompt("try pinging");
        assertTrue(nudgeObserved.get(), "DoomLoopGuardInterceptor must fire NUDGE on step 3");

        // Capture exact unnudged heuristic for Turn 2 before running it
        List<SessionEntry> branchBeforeTurn2 = store.getActiveBranch("doom-nudge-cancel");
        Message.AssistantMessage step3Assistant = branchBeforeTurn2.stream()
                .filter(SessionEntry.MessageEntry.class::isInstance)
                .map(e -> ((SessionEntry.MessageEntry) e).message())
                .filter(Message.AssistantMessage.class::isInstance)
                .map(Message.AssistantMessage.class::cast)
                .reduce((first, second) -> second)
                .orElseThrow();
        assertEquals(nudgedStepSentTokens.get(),
                ((Number) step3Assistant.metadata().get(ContextPipeline.META_SENT_REQUEST_TOKENS)).intValue());

        List<Message> turn2Messages = new ArrayList<>(
                dev.openhusky.session.SessionProjector.project(branchBeforeTurn2).messages());
        turn2Messages.add(Message.UserMessage.of("next task"));
        int expectedTurn2Heuristic = ContextPipeline.estimateRequestTokens(
                null, List.of(pingTool.spec()), turn2Messages, HeuristicTokenEstimator.DEFAULT);

        session.prompt("next task");
        assertEquals(expectedTurn2Heuristic + providerResidual, turn2PrePruneTokens.get(),
                "DoomLoopGuard ephemeral nudge tokens must cancel cleanly on Turn 2");
    }

    private static SessionEntry.MessageEntry msgEntry(String id, String parentId, Message message) {
        return new SessionEntry.MessageEntry(id, parentId, Instant.now(), message);
    }
}
