package io.github.huskyruntime.ai.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.huskyruntime.ai.catalog.ModelCatalog;
import io.github.huskyruntime.ai.gateway.CostTrackerInterceptor;
import io.github.huskyruntime.ai.gateway.FallbackProvider;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.ReasoningEffort;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.transport.AnthropicMessagesProvider;
import io.github.huskyruntime.ai.transport.GoogleGeminiProvider;
import io.github.huskyruntime.ai.transport.OpenAiChatCompletionsProvider;
import io.github.huskyruntime.ai.transport.Providers;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live integration &amp; chaos suite across all 3 wire protocols:
 * <ul>
 *   <li>Google Gemini native REST/SSE ({@code gemini-4-hydrogen}, {@code gemini-3.8-flash}, {@code gemini-2.5-flash})</li>
 *   <li>OpenAI Chat Completions via LiteLLM ({@code deepseek-v4-1-flash-1017}, {@code mistral-large-4})</li>
 *   <li>Anthropic Messages via LiteLLM ({@code deepseek-v4-1-flash-1017})</li>
 * </ul>
 *
 * <p>Activated only via {@code -Plive-tests}; skips cleanly when required environment variables are unset.</p>
 */
@Tag("live")
class GoogleGeminiAndCrossProtocolLiveTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String MODEL_HYDROGEN = "gemini-4-hydrogen";
    private static final String MODEL_ARGON = "gemini-4-argon";
    private static final String MODEL_GEMINI_38 = "gemini-3.8-flash";
    private static final String MODEL_DEEPSEEK = "deepseek-v4-1-flash-1017";
    private static final String MODEL_MISTRAL = "mistral-large-4";

    private static GoogleGeminiProvider geminiProvider;
    private static OpenAiChatCompletionsProvider openAiProvider;
    private static AnthropicMessagesProvider anthropicProvider;
    private static boolean hasLiteLLM;

    @BeforeAll
    static void initCredentials() {
        String googleKey = System.getenv("GOOGLE_AI_STUDIO_API_KEY");
        Assumptions.assumeTrue(googleKey != null && !googleKey.isBlank(), "GOOGLE_AI_STUDIO_API_KEY not set");
        geminiProvider = Providers.gemini(googleKey);

        String litellmUrl = System.getenv("LITELLM_BASE_URL");
        String litellmKey = System.getenv("LITELLM_API_KEY");
        if (litellmUrl != null && !litellmUrl.isBlank() && litellmKey != null && !litellmKey.isBlank()) {
            openAiProvider = Providers.litellm(litellmUrl, litellmKey);
            anthropicProvider = Providers.anthropic(litellmKey, litellmUrl);
            hasLiteLLM = true;
        }
    }

    private static ModelSpec geminiModel(String id, boolean thinking, boolean vision) {
        return new ModelSpec(
                id,
                "google",
                ModelSpec.Protocol.GOOGLE_GEMINI,
                1_048_576,
                65_536,
                new ModelSpec.Capabilities(true, thinking, vision, true),
                new ModelSpec.Pricing(1.00, 4.00, 0.25, 0.0)
        );
    }

    private static ModelSpec openAiModel(String id, boolean thinking, boolean vision) {
        return new ModelSpec(
                id,
                "litellm",
                ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000,
                16_384,
                new ModelSpec.Capabilities(true, thinking, vision, true),
                new ModelSpec.Pricing(0.50, 2.00, 0.10, 0.0)
        );
    }

    private static ModelSpec anthropicModel(String id, boolean thinking) {
        return new ModelSpec(
                id,
                "anthropic",
                ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                128_000,
                8_192,
                new ModelSpec.Capabilities(true, thinking, true, false),
                new ModelSpec.Pricing(0.50, 2.00, 0.10, 0.0)
        );
    }

    private static String createSolidBluePngBase64() throws IOException {
        System.setProperty("java.awt.headless", "true");
        BufferedImage img = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(0, 70, 255));
            g.fillRect(0, 0, 128, 128);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, "png", baos));
        return Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    @Test
    void geminiTextCompleteAndStream() {
        ModelSpec hydrogen = geminiModel(MODEL_HYDROGEN, true, true);
        ChatRequest req = ChatRequest.builder(hydrogen)
                .systemPrompt("Reply concisely.")
                .messages(List.of(Message.UserMessage.of("Reply with the exact token: HYDROGEN_OK")))
                .reasoningEffort(ReasoningEffort.MINIMAL) // clamped to LOW for Hydrogen
                .maxOutputTokens(1024)
                .temperature(0.0)
                .build();

        long t0 = System.nanoTime();
        ChatResponse complete = geminiProvider.complete(req, AbortSignal.none());
        long completeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        System.out.printf("[LIVE][Gemini Complete] model=%s latencyMs=%d usage=%s text=%s%n",
                complete.modelId(), completeMs, complete.usage(), complete.message().plainText().trim());

        assertTrue(complete.message().plainText().contains("HYDROGEN_OK"),
                "Expected HYDROGEN_OK, got: " + complete.message().plainText());
        assertEquals(StopReason.END_TURN, complete.stopReason());
        assertTrue(complete.usage().inputTokens() > 0);
        assertTrue(complete.usage().outputTokens() > 0);

        List<StreamEvent> events = new ArrayList<>();
        StringBuilder streamed = new StringBuilder();
        ChatRequest streamReq = ChatRequest.builder(hydrogen)
                .messages(List.of(Message.UserMessage.of("Name the 3 primary colors of light, one short sentence each.")))
                .reasoningEffort(ReasoningEffort.LOW)
                .maxOutputTokens(2048)
                .temperature(0.1)
                .build();

        long t1 = System.nanoTime();
        ChatResponse streamResp = geminiProvider.stream(streamReq, AbortSignal.none(), ev -> {
            events.add(ev);
            if (ev instanceof StreamEvent.TextDelta td) {
                streamed.append(td.delta());
            }
        });
        long streamMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);

        long textDeltas = events.stream().filter(StreamEvent.TextDelta.class::isInstance).count();
        System.out.printf("[LIVE][Gemini Stream] model=%s latencyMs=%d textDeltas=%d usage=%s%n",
                streamResp.modelId(), streamMs, textDeltas, streamResp.usage());

        assertTrue(textDeltas >= 1, "Expected TextDelta chunks");
        assertEquals(streamed.toString(), streamResp.message().plainText());
        assertInstanceOf(StreamEvent.Done.class, events.getLast());
        assertEquals(StopReason.END_TURN, streamResp.stopReason());
    }

    @Test
    void geminiThinkingLevelsWithThoughtSignatureSameModelReplay() {
        // 1. Gemini 4 Hydrogen (LOW) + 2nd-turn replay with thoughtSignature
        verifyGeminiThinking(MODEL_HYDROGEN, ReasoningEffort.LOW);
        // 2. Gemini 3.8 Flash (XHIGH -> clamped to HIGH) + 2nd-turn replay
        verifyGeminiThinking(MODEL_GEMINI_38, ReasoningEffort.XHIGH);
        // 3. Gemini 4 Argon (LOW) + 2nd-turn replay
        verifyGeminiThinking(MODEL_ARGON, ReasoningEffort.LOW);
    }

    private void verifyGeminiThinking(String modelId, ReasoningEffort effort) {
        ModelSpec model = geminiModel(modelId, true, true);
        ChatRequest req1 = ChatRequest.builder(model)
                .messages(List.of(Message.UserMessage.of("Calculate 29 * 31 + 11 carefully. Reply with the final number.")))
                .reasoningEffort(effort)
                .maxOutputTokens(2048)
                .build();

        List<StreamEvent> events = new ArrayList<>();
        long t0 = System.nanoTime();
        ChatResponse turn1 = geminiProvider.stream(req1, AbortSignal.none(), events::add);
        long ms1 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        List<ContentBlock.ThinkingBlock> thinkingBlocks = turn1.message().content().stream()
                .filter(ContentBlock.ThinkingBlock.class::isInstance)
                .map(ContentBlock.ThinkingBlock.class::cast)
                .toList();
        boolean hasSig = thinkingBlocks.stream().anyMatch(tb -> tb.signature() != null && !tb.signature().isBlank());

        System.out.printf("[LIVE][Gemini Thinking Turn1] model=%s latencyMs=%d thinkingBlocks=%d hasSig=%s usage=%s text=%s%n",
                modelId, ms1, thinkingBlocks.size(), hasSig, turn1.usage(), turn1.message().plainText().trim());

        assertFalse(thinkingBlocks.isEmpty(), "Expected ThinkingBlock for " + modelId);
        assertTrue(turn1.message().plainText().replace(",", "").contains("910"),
                "Expected 910 (29*31+11) for " + modelId + ", got: " + turn1.message().plainText());

        // Turn 2 same-model replay preserving ThinkingBlock + signature
        ChatRequest req2 = ChatRequest.builder(model)
                .messages(List.of(
                        Message.UserMessage.of("Calculate 29 * 31 + 11 carefully. Reply with the final number."),
                        turn1.message(),
                        Message.UserMessage.of("Now subtract 10 from that number. Reply with only the new number.")
                ))
                .reasoningEffort(effort)
                .maxOutputTokens(2048)
                .build();

        long t1 = System.nanoTime();
        ChatResponse turn2 = geminiProvider.stream(req2, AbortSignal.none(), e -> {});
        long ms2 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);

        System.out.printf("[LIVE][Gemini Thinking Replay Turn2] model=%s latencyMs=%d usage=%s text=%s%n",
                modelId, ms2, turn2.usage(), turn2.message().plainText().trim());

        assertTrue(turn2.message().plainText().replace(",", "").contains("900"),
                "Expected 900 in replay for " + modelId + ", got: " + turn2.message().plainText());
    }

    @Test
    void geminiToolCallingWithThinkingAndThoughtSignatureRoundTrip() throws Exception {
        ModelSpec hydrogen = geminiModel(MODEL_HYDROGEN, true, true);
        ToolSpec fxTool = new ToolSpec(
                "convert_currency",
                "Converts an amount from one currency to another.",
                MAPPER.readTree("""
                        {
                          "$schema": "https://json-schema.org/draft/2020-12/schema",
                          "type": "object",
                          "additionalProperties": false,
                          "properties": {
                            "amount": { "type": "number", "description": "Amount to convert" },
                            "from": { "type": "string", "description": "Source ISO currency code" },
                            "to": { "type": "string", "description": "Target ISO currency code" }
                          },
                          "required": ["amount", "from", "to"]
                        }
                        """)
        );

        String prompt = "Use convert_currency to convert 100 USD to JPY, then report the result.";
        ChatRequest req1 = ChatRequest.builder(hydrogen)
                .systemPrompt("Always call convert_currency for currency conversion requests.")
                .messages(List.of(Message.UserMessage.of(prompt)))
                .tools(List.of(fxTool))
                .reasoningEffort(ReasoningEffort.LOW)
                .maxOutputTokens(2048)
                .build();

        List<StreamEvent> events = new ArrayList<>();
        long t0 = System.nanoTime();
        ChatResponse turn1 = geminiProvider.stream(req1, AbortSignal.none(), events::add);
        long ms1 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        assertEquals(StopReason.TOOL_USE, turn1.stopReason());
        assertFalse(turn1.message().toolCalls().isEmpty(), "Expected tool call from Gemini Hydrogen");
        ContentBlock.ToolCallBlock tc = turn1.message().toolCalls().getFirst();
        assertEquals("convert_currency", tc.name());
        JsonNode args = MAPPER.readTree(tc.argumentsJson());
        assertEquals(100.0, args.path("amount").asDouble(), 0.01);

        System.out.printf("[LIVE][Gemini Tool Turn1] model=%s latencyMs=%d callId=%s hasThoughtSig=%s args=%s%n",
                MODEL_HYDROGEN, ms1, tc.id(), tc.thoughtSignature() != null, tc.argumentsJson());

        ChatRequest req2 = ChatRequest.builder(hydrogen)
                .systemPrompt("Always call convert_currency for currency conversion requests.")
                .messages(List.of(
                        Message.UserMessage.of(prompt),
                        turn1.message(),
                        Message.ToolMessage.of(ContentBlock.ToolResultBlock.text(
                                tc.id(), tc.name(), "{\"converted_amount\": 15420, \"currency\": \"JPY\"}", false))
                ))
                .tools(List.of(fxTool))
                .reasoningEffort(ReasoningEffort.LOW)
                .maxOutputTokens(2048)
                .build();

        long t1 = System.nanoTime();
        ChatResponse turn2 = geminiProvider.stream(req2, AbortSignal.none(), e -> {});
        long ms2 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);

        System.out.printf("[LIVE][Gemini Tool Turn2] model=%s latencyMs=%d usage=%s text=%s%n",
                MODEL_HYDROGEN, ms2, turn2.usage(), turn2.message().plainText().trim());

        assertEquals(StopReason.END_TURN, turn2.stopReason());
        assertTrue(turn2.message().plainText().replace(",", "").contains("15420"),
                "Expected 15420 in final answer, got: " + turn2.message().plainText());
    }

    @Test
    void geminiVisionCompleteAndStream() throws Exception {
        String bluePngBase64 = createSolidBluePngBase64();
        ModelSpec hydrogen = geminiModel(MODEL_HYDROGEN, false, true);

        Message userMsg = new Message.UserMessage(List.of(
                new ContentBlock.TextBlock("What single dominant color is this solid square image? Reply with one word."),
                ContentBlock.ImageBlock.fromBase64("image/png", bluePngBase64)
        ), Map.of());

        ChatRequest req = ChatRequest.builder(hydrogen)
                .messages(List.of(userMsg))
                .maxOutputTokens(256)
                .temperature(0.0)
                .build();

        ChatResponse complete = geminiProvider.complete(req, AbortSignal.none());
        System.out.printf("[LIVE][Gemini Vision Complete] model=%s usage=%s text=%s%n",
                MODEL_HYDROGEN, complete.usage(), complete.message().plainText().trim());
        assertTrue(complete.message().plainText().toLowerCase(Locale.ROOT).contains("blue"),
                "Expected blue, got: " + complete.message().plainText());

        List<StreamEvent> events = new ArrayList<>();
        ChatResponse streamed = geminiProvider.stream(req, AbortSignal.none(), events::add);
        System.out.printf("[LIVE][Gemini Vision Stream] model=%s usage=%s text=%s%n",
                MODEL_HYDROGEN, streamed.usage(), streamed.message().plainText().trim());
        assertTrue(streamed.message().plainText().toLowerCase(Locale.ROOT).contains("blue"));
        assertInstanceOf(StreamEvent.Done.class, events.getLast());
    }

    @Test
    void geminiMidStreamAbortSignalCancelsPromptly() {
        ModelSpec hydrogen = geminiModel(MODEL_HYDROGEN, true, true);
        ChatRequest req = ChatRequest.builder(hydrogen)
                .messages(List.of(Message.UserMessage.of(
                        "Write a numbered list from 1 to 150 with a two-sentence astronomy fact on each line.")))
                .reasoningEffort(ReasoningEffort.LOW)
                .maxOutputTokens(8192)
                .build();

        AbortSignal.Controller controller = AbortSignal.create();
        AtomicInteger deltas = new AtomicInteger();
        AtomicBoolean triggered = new AtomicBoolean(false);
        final long[] triggerNanos = new long[1];

        AbortSignal.AbortedException ex = assertThrows(AbortSignal.AbortedException.class, () ->
                geminiProvider.stream(req, controller.signal(), ev -> {
                    if ((ev instanceof StreamEvent.TextDelta || ev instanceof StreamEvent.ThinkingDelta)
                            && deltas.incrementAndGet() >= 2
                            && triggered.compareAndSet(false, true)) {
                        triggerNanos[0] = System.nanoTime();
                        controller.abort("gemini abort test");
                    }
                }));

        long afterAbortMs = triggerNanos[0] > 0
                ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - triggerNanos[0])
                : 0;
        System.out.printf("[LIVE][Gemini Abort] deltas=%d afterAbortMs=%d reason=%s%n",
                deltas.get(), afterAbortMs, ex.getMessage());

        assertTrue(triggered.get(), "Expected at least 2 deltas before abort");
        assertEquals("gemini abort test", ex.getMessage());
        assertTrue(afterAbortMs < Duration.ofSeconds(5).toMillis());
    }

    @Test
    void threeProtocolRoundRobinHandoffWithToolsAndThinking() throws Exception {
        Assumptions.assumeTrue(hasLiteLLM, "LITELLM credentials not set; skipping 3-protocol handoff");

        ModelSpec gemini = geminiModel(MODEL_HYDROGEN, true, true);
        ModelSpec openAi = openAiModel(MODEL_DEEPSEEK, true, false);
        ModelSpec anthropic = anthropicModel(MODEL_DEEPSEEK, false);

        ToolSpec lookupTool = new ToolSpec(
                "lookup_secret_code",
                "Returns the secret code for a given codename.",
                MAPPER.readTree("""
                        {
                          "type": "object",
                          "properties": {
                            "codename": { "type": "string" }
                          },
                          "required": ["codename"]
                        }
                        """)
        );

        List<Message> history = new ArrayList<>();

        // === TURN 1: Google Gemini Hydrogen (Thinking + Tool Call + Tool Result) ===
        history.add(Message.UserMessage.of("Call lookup_secret_code for codename 'ALPHA' and remember its value."));
        ChatResponse g1 = geminiProvider.stream(
                ChatRequest.builder(gemini)
                        .systemPrompt("Always call lookup_secret_code when asked for a codename.")
                        .messages(history)
                        .tools(List.of(lookupTool))
                        .reasoningEffort(ReasoningEffort.LOW)
                        .maxOutputTokens(2048)
                        .build(),
                AbortSignal.none(),
                e -> {});
        assertEquals(StopReason.TOOL_USE, g1.stopReason());
        ContentBlock.ToolCallBlock gCall = g1.message().toolCalls().getFirst();
        history.add(g1.message());
        history.add(Message.ToolMessage.of(ContentBlock.ToolResultBlock.text(
                gCall.id(), gCall.name(), "{\"codename\":\"ALPHA\",\"code\":\"A-771\"}", false)));

        ChatResponse g1Final = geminiProvider.stream(
                ChatRequest.builder(gemini)
                        .systemPrompt("Always call lookup_secret_code when asked for a codename.")
                        .messages(history)
                        .tools(List.of(lookupTool))
                        .reasoningEffort(ReasoningEffort.LOW)
                        .maxOutputTokens(1024)
                        .build(),
                AbortSignal.none(),
                e -> {});
        assertTrue(g1Final.message().plainText().contains("A-771"));
        history.add(g1Final.message());
        System.out.printf("[LIVE][3-Protocol T1 Gemini] text=%s%n", g1Final.message().plainText().trim());

        // === TURN 2: Switch to OpenAI Chat Completions (LiteLLM DeepSeek) with Thinking + Tool Call ===
        history.add(Message.UserMessage.of("Now call lookup_secret_code for codename 'BETA'."));
        ChatResponse o1 = openAiProvider.stream(
                ChatRequest.builder(openAi)
                        .systemPrompt("Always call lookup_secret_code when asked for a codename.")
                        .messages(history)
                        .tools(List.of(lookupTool))
                        .reasoningEffort(ReasoningEffort.HIGH)
                        .maxOutputTokens(2048)
                        .build(),
                AbortSignal.none(),
                e -> {});
        assertEquals(StopReason.TOOL_USE, o1.stopReason());
        ContentBlock.ToolCallBlock oCall = o1.message().toolCalls().getFirst();
        history.add(o1.message());
        history.add(Message.ToolMessage.of(ContentBlock.ToolResultBlock.text(
                oCall.id(), oCall.name(), "{\"codename\":\"BETA\",\"code\":\"B-882\"}", false)));

        ChatResponse o1Final = openAiProvider.stream(
                ChatRequest.builder(openAi)
                        .systemPrompt("Always call lookup_secret_code when asked for a codename.")
                        .messages(history)
                        .tools(List.of(lookupTool))
                        .maxOutputTokens(1024)
                        .build(),
                AbortSignal.none(),
                e -> {});
        assertTrue(o1Final.message().plainText().contains("B-882"));
        history.add(o1Final.message());
        System.out.printf("[LIVE][3-Protocol T2 OpenAI] text=%s%n", o1Final.message().plainText().trim());

        // === TURN 3: Switch to Anthropic Messages (LiteLLM /v1/messages) with Tool Call ===
        history.add(Message.UserMessage.of("Now call lookup_secret_code for codename 'GAMMA'."));
        ChatResponse a1 = anthropicProvider.stream(
                ChatRequest.builder(anthropic)
                        .systemPrompt("Always call lookup_secret_code when asked for a codename.")
                        .messages(history)
                        .tools(List.of(lookupTool))
                        .maxOutputTokens(1024)
                        .build(),
                AbortSignal.none(),
                e -> {});
        assertEquals(StopReason.TOOL_USE, a1.stopReason());
        ContentBlock.ToolCallBlock aCall = a1.message().toolCalls().getFirst();
        history.add(a1.message());
        history.add(Message.ToolMessage.of(ContentBlock.ToolResultBlock.text(
                aCall.id(), aCall.name(), "{\"codename\":\"GAMMA\",\"code\":\"G-993\"}", false)));

        ChatResponse a1Final = anthropicProvider.stream(
                ChatRequest.builder(anthropic)
                        .systemPrompt("Always call lookup_secret_code when asked for a codename.")
                        .messages(history)
                        .tools(List.of(lookupTool))
                        .maxOutputTokens(1024)
                        .build(),
                AbortSignal.none(),
                e -> {});
        assertTrue(a1Final.message().plainText().contains("G-993"));
        history.add(a1Final.message());
        System.out.printf("[LIVE][3-Protocol T3 Anthropic] text=%s%n", a1Final.message().plainText().trim());

        // === TURN 4: Switch BACK to Google Gemini Hydrogen with FULL mixed 3-protocol history ===
        history.add(Message.UserMessage.of(
                "List all three secret codes we retrieved earlier (ALPHA, BETA, GAMMA) on a single line."));
        ChatResponse gBack = geminiProvider.stream(
                ChatRequest.builder(gemini)
                        .systemPrompt("Summarize accurately from the conversation history.")
                        .messages(history)
                        .tools(List.of(lookupTool))
                        .reasoningEffort(ReasoningEffort.LOW)
                        .maxOutputTokens(1024)
                        .build(),
                AbortSignal.none(),
                e -> {});

        String summary = gBack.message().plainText();
        System.out.printf("[LIVE][3-Protocol T4 Back-to-Gemini] usage=%s text=%s%n", gBack.usage(), summary.trim());
        assertEquals(StopReason.END_TURN, gBack.stopReason());
        assertTrue(summary.contains("A-771"), "Missing A-771: " + summary);
        assertTrue(summary.contains("B-882"), "Missing B-882: " + summary);
        assertTrue(summary.contains("G-993"), "Missing G-993: " + summary);
    }

    @Test
    void chaosOrphanedToolCallsUglyIdsErroredMessagesAndLoneSurrogatesAcrossAllThreeProtocols() throws Exception {
        Assumptions.assumeTrue(hasLiteLLM, "LITELLM credentials not set; skipping 3-protocol chaos test");

        ToolSpec dummyTool = new ToolSpec(
                "ping_service",
                "Pings an internal service.",
                MAPPER.readTree("{\"type\":\"object\",\"properties\":{\"svc\":{\"type\":\"string\"}}}")
        );

        // Nasty synthetic history combining:
        // 1. Errored/Aborted assistant turn (must be stripped by MessageTransformer)
        // 2. Orphaned tool call with illegal characters in ID + foreign thinking block (must be sanitized & closed)
        // 3. Broken UTF-16 lone surrogates in user text (must be sanitized by UnicodeSanitizer)
        String dirtyText = "Previous call crashed. Lone surrogates test: \uD800 mid \uDC00 end. Reply with CHAOS_SURVIVED.";
        List<Message> chaoticHistory = List.of(
                Message.UserMessage.of("Check service alpha"),
                new Message.AssistantMessage(
                        List.of(new ContentBlock.TextBlock("partial crashed output")),
                        StopReason.ERROR,
                        TokenUsage.ZERO,
                        Map.of("provider", "foreign", "model", "broken-model")),
                new Message.AssistantMessage(
                        List.of(
                                ContentBlock.ThinkingBlock.signed("foreign secret thought", "sig_foreign_xyz"),
                                ContentBlock.ToolCallBlock.signed("call|weird/id:123!@#very_long_identifier_exceeding_40_chars",
                                        "ping_service", "{\"svc\":\"alpha\"}", "bad_sig_999")
                        ),
                        StopReason.TOOL_USE,
                        TokenUsage.ZERO,
                        Map.of("provider", "foreign", "model", "broken-model", "protocol", "OPENAI_RESPONSES")),
                // Deliberately NO ToolMessage here (orphaned tool call!)
                Message.UserMessage.of(dirtyText)
        );

        // Fire the exact same chaotic history at all 3 wire protocols
        ChatResponse geminiResp = geminiProvider.complete(
                ChatRequest.builder(geminiModel(MODEL_HYDROGEN, true, true))
                        .messages(chaoticHistory)
                        .tools(List.of(dummyTool))
                        .maxOutputTokens(256)
                        .build(),
                AbortSignal.none());
        System.out.printf("[LIVE][Chaos Gemini] text=%s%n", geminiResp.message().plainText().trim());
        assertTrue(geminiResp.message().plainText().contains("CHAOS_SURVIVED"));

        ChatResponse openAiResp = openAiProvider.complete(
                ChatRequest.builder(openAiModel(MODEL_DEEPSEEK, false, false))
                        .messages(chaoticHistory)
                        .tools(List.of(dummyTool))
                        .maxOutputTokens(256)
                        .build(),
                AbortSignal.none());
        System.out.printf("[LIVE][Chaos OpenAI] text=%s%n", openAiResp.message().plainText().trim());
        assertTrue(openAiResp.message().plainText().contains("CHAOS_SURVIVED"));

        ChatResponse anthropicResp = anthropicProvider.complete(
                ChatRequest.builder(anthropicModel(MODEL_DEEPSEEK, false))
                        .messages(chaoticHistory)
                        .tools(List.of(dummyTool))
                        .maxOutputTokens(256)
                        .build(),
                AbortSignal.none());
        System.out.printf("[LIVE][Chaos Anthropic] text=%s%n", anthropicResp.message().plainText().trim());
        assertTrue(anthropicResp.message().plainText().contains("CHAOS_SURVIVED"));
    }

    @Test
    void crossProtocolFallbackFailoverAndAccurateCostBilling() throws Exception {
        Assumptions.assumeTrue(hasLiteLLM, "LITELLM credentials not set; skipping cross-protocol failover test");

        // Spin up a lightweight local fault injector returning 503 (for OpenAI route) and 429 (for Gemini route)
        HttpServer faultServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        faultServer.createContext("/v1/chat/completions", ex -> {
            byte[] body = "{\"error\":{\"message\":\"upstream overloaded\",\"type\":\"server_error\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(503, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        faultServer.createContext("/v1beta/models/", ex -> {
            byte[] body = "{\"error\":{\"code\":429,\"message\":\"Resource exhausted\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(429, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        faultServer.start();
        String faultUrl = "http://127.0.0.1:" + faultServer.getAddress().getPort();

        try {
            // Direction 1: Broken OpenAI (503) -> Live Google Gemini Hydrogen
            ModelSpec primaryOpenAi = openAiModel(MODEL_MISTRAL, false, false);
            ModelSpec liveGeminiModel = geminiModel(MODEL_HYDROGEN, true, true);
            ModelSpec liveDeepSeekModel = openAiModel(MODEL_DEEPSEEK, false, false);

            FallbackProvider toGemini = FallbackProvider.of(
                    new FallbackProvider.Route(primaryOpenAi, Providers.litellm(faultUrl, "fake")),
                    new FallbackProvider.Route(liveGeminiModel, geminiProvider)
            );

            ModelCatalog catalog = ModelCatalog.empty();
            catalog.register(primaryOpenAi);
            catalog.register(liveGeminiModel);
            catalog.register(liveDeepSeekModel);

            List<CostTrackerInterceptor.CostRecord> records = new ArrayList<>();
            CostTrackerInterceptor costTracker = new CostTrackerInterceptor(catalog, records::add);
            LlmClient clientToGemini = LlmClient.of(toGemini).withInterceptor(costTracker);

            ChatResponse resp1 = clientToGemini.stream(
                    ChatRequest.builder(primaryOpenAi)
                            .messages(List.of(Message.UserMessage.of("Reply with exactly: FAILOVER_TO_GEMINI_OK")))
                            .reasoningEffort(ReasoningEffort.LOW)
                            .maxOutputTokens(1024)
                            .build(),
                    AbortSignal.none(),
                    e -> {});

            System.out.printf("[LIVE][Failover OpenAI->Gemini] actualModel=%s billedModel=%s costUsd=%s cooldown0=%s text=%s%n",
                    resp1.modelId(),
                    records.getFirst().model().id(),
                    costTracker.totalCost().totalCostUsd(),
                    toGemini.isInCooldown(0),
                    resp1.message().plainText().trim());

            assertTrue(resp1.message().plainText().contains("FAILOVER_TO_GEMINI_OK"));
            assertEquals(MODEL_HYDROGEN, resp1.modelId());
            assertTrue(toGemini.isInCooldown(0));
            assertFalse(toGemini.isInCooldown(1));
            assertEquals(MODEL_HYDROGEN, records.getFirst().model().id());

            // Direction 2: Rate-limited Gemini (429) -> Live LiteLLM OpenAI DeepSeek
            FallbackProvider toOpenAi = FallbackProvider.of(
                    new FallbackProvider.Route(liveGeminiModel, Providers.gemini("fake", faultUrl)),
                    new FallbackProvider.Route(liveDeepSeekModel, openAiProvider)
            );
            LlmClient clientToOpenAi = LlmClient.of(toOpenAi).withInterceptor(costTracker);

            ChatResponse resp2 = clientToOpenAi.stream(
                    ChatRequest.builder(liveGeminiModel)
                            .messages(List.of(Message.UserMessage.of("Reply with exactly: FAILOVER_TO_OPENAI_OK")))
                            .maxOutputTokens(256)
                            .build(),
                    AbortSignal.none(),
                    e -> {});

            System.out.printf("[LIVE][Failover Gemini->OpenAI] actualModel=%s billedModel=%s totalCostUsd=%s cooldown0=%s text=%s%n",
                    resp2.modelId(),
                    records.get(1).model().id(),
                    costTracker.totalCost().totalCostUsd(),
                    toOpenAi.isInCooldown(0),
                    resp2.message().plainText().trim());

            assertTrue(resp2.message().plainText().contains("FAILOVER_TO_OPENAI_OK"));
            assertEquals(MODEL_DEEPSEEK, resp2.modelId());
            assertTrue(toOpenAi.isInCooldown(0));
            assertEquals(MODEL_DEEPSEEK, records.get(1).model().id());
            assertTrue(costTracker.totalCost().totalCostUsd().compareTo(BigDecimal.ZERO) > 0);
        } finally {
            faultServer.stop(0);
        }
    }
}
