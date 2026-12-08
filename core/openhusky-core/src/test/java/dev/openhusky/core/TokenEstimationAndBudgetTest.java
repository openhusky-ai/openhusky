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
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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
                new SessionEntry.CompactionEntry("c1", "e2", Instant.now(), "concise summary", "e3", 50_500, Map.of()),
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

    private static SessionEntry.MessageEntry msgEntry(String id, String parentId, Message message) {
        return new SessionEntry.MessageEntry(id, parentId, Instant.now(), message);
    }
}
