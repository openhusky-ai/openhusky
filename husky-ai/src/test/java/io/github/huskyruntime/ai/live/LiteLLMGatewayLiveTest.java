package io.github.huskyruntime.ai.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.ReasoningEffort;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.ToolSpec;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.transport.AnthropicMessagesProvider;
import io.github.huskyruntime.ai.transport.OpenAiChatCompletionsProvider;
import io.github.huskyruntime.ai.transport.Providers;
import io.github.huskyruntime.ai.util.PartialJsonParser;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live integration tests against a LiteLLM gateway supporting both OpenAI Chat Completions
 * ({@code /v1/chat/completions}) and Anthropic Messages ({@code /v1/messages}).
 *
 * <p>Activated only via {@code -Plive-tests}; skips cleanly when {@code LITELLM_BASE_URL}
 * or {@code LITELLM_API_KEY} is unset.</p>
 */
@Tag("live")
class LiteLLMGatewayLiveTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String MODEL_DEEPSEEK = "deepseek-v4-1-flash-1017";
    private static final String MODEL_GLM = "zai-glm-5-3";
    private static final String MODEL_GLM_FLASH = "zai-glm-5-3-flash";
    private static final String MODEL_MISTRAL = "mistral-large-4";

    private static String baseUrl;
    private static String apiKey;
    private static OpenAiChatCompletionsProvider openAiProvider;
    private static AnthropicMessagesProvider anthropicProvider;

    @BeforeAll
    static void initCredentials() {
        baseUrl = System.getenv("LITELLM_BASE_URL");
        apiKey = System.getenv("LITELLM_API_KEY");
        Assumptions.assumeTrue(baseUrl != null && !baseUrl.isBlank(), "LITELLM_BASE_URL not set");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "LITELLM_API_KEY not set");

        openAiProvider = Providers.litellm(baseUrl, apiKey);
        anthropicProvider = Providers.anthropic(apiKey, baseUrl);
    }

    private static ModelSpec openAiModel(String id, boolean thinking, boolean vision) {
        return new ModelSpec(
                id,
                "litellm",
                ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                128_000,
                16_384,
                new ModelSpec.Capabilities(true, thinking, vision, true),
                ModelSpec.Pricing.ZERO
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
                ModelSpec.Pricing.ZERO
        );
    }

    private static String createSolidRedPngBase64() throws IOException {
        System.setProperty("java.awt.headless", "true");
        BufferedImage img = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(255, 0, 0));
            g.fillRect(0, 0, 128, 128);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, "png", baos));
        return Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    @Test
    void textNonStreamingComplete() {
        ModelSpec model = openAiModel(MODEL_DEEPSEEK, false, false);
        ChatRequest request = ChatRequest.builder(model)
                .systemPrompt("Reply concisely.")
                .messages(List.of(Message.UserMessage.of("Reply with the exact word: HUSKY_OK")))
                .maxOutputTokens(128)
                .temperature(0.0)
                .build();

        long startNanos = System.nanoTime();
        ChatResponse response = openAiProvider.complete(request, AbortSignal.none());
        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        System.out.printf("[LIVE][Text Complete] model=%s latencyMs=%d usage=%s text=%s%n",
                response.modelId(), latencyMs, response.usage(), response.message().plainText().trim());

        assertNotNull(response.message());
        assertTrue(response.message().plainText().contains("HUSKY_OK"),
                "Expected HUSKY_OK in response: " + response.message().plainText());
        assertEquals(StopReason.END_TURN, response.stopReason());
        assertTrue(response.usage().inputTokens() > 0, "Expected non-zero inputTokens");
        assertTrue(response.usage().outputTokens() > 0, "Expected non-zero outputTokens");
    }

    @Test
    void textStreaming() {
        ModelSpec model = openAiModel(MODEL_GLM_FLASH, false, false);
        ChatRequest request = ChatRequest.builder(model)
                .systemPrompt("Be clear and concise.")
                .messages(List.of(Message.UserMessage.of("List the 4 seasons in order, one short sentence each.")))
                .maxOutputTokens(512)
                .temperature(0.2)
                .build();

        List<StreamEvent> events = new ArrayList<>();
        StringBuilder streamedText = new StringBuilder();
        long startNanos = System.nanoTime();
        ChatResponse response = openAiProvider.stream(request, AbortSignal.none(), event -> {
            events.add(event);
            if (event instanceof StreamEvent.TextDelta td) {
                streamedText.append(td.delta());
            }
        });
        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        long textDeltaCount = events.stream().filter(StreamEvent.TextDelta.class::isInstance).count();
        long usageDeltaCount = events.stream().filter(StreamEvent.UsageDelta.class::isInstance).count();

        System.out.printf("[LIVE][Text Stream] model=%s latencyMs=%d textDeltas=%d usageDeltas=%d usage=%s%n",
                response.modelId(), latencyMs, textDeltaCount, usageDeltaCount, response.usage());

        assertTrue(textDeltaCount >= 2, "Expected multiple TextDelta chunks, got " + textDeltaCount);
        assertEquals(1, usageDeltaCount, "Expected UsageDelta event");
        assertInstanceOf(StreamEvent.Done.class, events.getLast());
        assertEquals(streamedText.toString(), response.message().plainText());
        assertEquals(StopReason.END_TURN, response.stopReason());
        assertTrue(response.usage().inputTokens() > 0);
        assertTrue(response.usage().outputTokens() > 0);
    }

    @Test
    void thinkingStreamingAndNonStreamingWithMultiTurnReplay() {
        List<String> models = List.of(MODEL_DEEPSEEK, MODEL_GLM, MODEL_MISTRAL);
        for (String modelId : models) {
            ModelSpec model = openAiModel(modelId, true, false);

            // 1. Non-streaming thinking (note: deepseek-v4-1-flash-1017 accepts none/low/high/xhigh/max)
            ChatRequest nonStreamReq = ChatRequest.builder(model)
                    .messages(List.of(Message.UserMessage.of("What is 23 * 19? Give just the number after thinking.")))
                    .reasoningEffort(ReasoningEffort.HIGH)
                    .maxOutputTokens(2048)
                    .build();

            long t0 = System.nanoTime();
            ChatResponse nonStreamResp = openAiProvider.complete(nonStreamReq, AbortSignal.none());
            long completeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            List<ContentBlock.ThinkingBlock> completeThinking = nonStreamResp.message().content().stream()
                    .filter(ContentBlock.ThinkingBlock.class::isInstance)
                    .map(ContentBlock.ThinkingBlock.class::cast)
                    .toList();

            System.out.printf("[LIVE][Thinking Complete] model=%s latencyMs=%d thinkingBlocks=%d usage=%s text=%s%n",
                    modelId, completeMs, completeThinking.size(), nonStreamResp.usage(), nonStreamResp.message().plainText().trim());

            assertFalse(completeThinking.isEmpty(), "Expected ThinkingBlock in complete() for " + modelId);
            assertFalse(completeThinking.getFirst().thinking().isBlank());
            assertTrue(nonStreamResp.message().plainText().contains("437"),
                    "Expected 437 for 23*19, got: " + nonStreamResp.message().plainText());

            // 2. Streaming thinking + 2nd-turn follow-up replay
            ChatRequest streamReq = ChatRequest.builder(model)
                    .messages(List.of(Message.UserMessage.of("Calculate 37 * 43 + 19 carefully step by step. Give the final number.")))
                    .reasoningEffort(ReasoningEffort.HIGH)
                    .maxOutputTokens(2048)
                    .build();

            List<StreamEvent> events = new ArrayList<>();
            long t1 = System.nanoTime();
            ChatResponse turn1 = openAiProvider.stream(streamReq, AbortSignal.none(), events::add);
            long streamMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);

            long thinkingDeltas = events.stream().filter(StreamEvent.ThinkingDelta.class::isInstance).count();
            List<ContentBlock.ThinkingBlock> streamThinking = turn1.message().content().stream()
                    .filter(ContentBlock.ThinkingBlock.class::isInstance)
                    .map(ContentBlock.ThinkingBlock.class::cast)
                    .toList();

            System.out.printf("[LIVE][Thinking Stream Turn1] model=%s latencyMs=%d thinkingDeltas=%d usage=%s text=%s%n",
                    modelId, streamMs, thinkingDeltas, turn1.usage(), turn1.message().plainText().trim());

            assertTrue(thinkingDeltas >= 1, "Expected ThinkingDelta events for " + modelId);
            assertFalse(streamThinking.isEmpty(), "Expected ThinkingBlock in stream() for " + modelId);
            assertTrue(turn1.message().plainText().replace(",", "").contains("1610"),
                    "Expected 1610 for 37*43+19, got: " + turn1.message().plainText());

            // 2nd-turn follow-up passing back turn1.message() (including ThinkingBlock)
            ChatRequest turn2Req = ChatRequest.builder(model)
                    .messages(List.of(
                            Message.UserMessage.of("Calculate 37 * 43 + 19 carefully step by step. Give the final number."),
                            turn1.message(),
                            Message.UserMessage.of("Now add 90 to that result. Reply with the new number.")
                    ))
                    .reasoningEffort(ReasoningEffort.LOW)
                    .maxOutputTokens(2048)
                    .build();

            long t2 = System.nanoTime();
            ChatResponse turn2 = openAiProvider.stream(turn2Req, AbortSignal.none(), e -> {});
            long turn2Ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2);

            System.out.printf("[LIVE][Thinking Replay Turn2] model=%s latencyMs=%d usage=%s text=%s%n",
                    modelId, turn2Ms, turn2.usage(), turn2.message().plainText().trim());

            assertTrue(turn2.message().plainText().replace(",", "").contains("1700"),
                    "Expected 1700 in 2nd-turn replay for " + modelId + ", got: " + turn2.message().plainText());
        }
    }

    @Test
    void toolCallingStreamingNonStreamingAndMultiTurnRoundTrip() throws Exception {
        ModelSpec model = openAiModel(MODEL_DEEPSEEK, false, false);
        ToolSpec discountTool = new ToolSpec(
                "calculate_discount",
                "Calculates the final discounted price given an original_price and discount_percent.",
                MAPPER.readTree("""
                        {
                          "type": "object",
                          "properties": {
                            "original_price": { "type": "number", "description": "Original price in USD" },
                            "discount_percent": { "type": "number", "description": "Discount percentage from 0 to 100" }
                          },
                          "required": ["original_price", "discount_percent"]
                        }
                        """)
        );

        String prompt = "Use the calculate_discount tool for an item priced at 200 USD with a 15 percent discount.";

        // 1. Non-streaming tool call
        ChatRequest nonStreamReq = ChatRequest.builder(model)
                .systemPrompt("Always call the provided tool to compute discounts.")
                .messages(List.of(Message.UserMessage.of(prompt)))
                .tools(List.of(discountTool))
                .maxOutputTokens(512)
                .temperature(0.0)
                .build();

        long t0 = System.nanoTime();
        ChatResponse nonStreamResp = openAiProvider.complete(nonStreamReq, AbortSignal.none());
        long nonStreamMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        System.out.printf("[LIVE][Tool Call Complete] model=%s latencyMs=%d stop=%s toolCalls=%d usage=%s%n",
                model.id(), nonStreamMs, nonStreamResp.stopReason(),
                nonStreamResp.message().toolCalls().size(), nonStreamResp.usage());

        assertEquals(StopReason.TOOL_USE, nonStreamResp.stopReason());
        assertFalse(nonStreamResp.message().toolCalls().isEmpty(), "Expected tool call in complete()");
        ContentBlock.ToolCallBlock tcComplete = nonStreamResp.message().toolCalls().getFirst();
        assertEquals("calculate_discount", tcComplete.name());
        JsonNode argsComplete = MAPPER.readTree(tcComplete.argumentsJson());
        assertEquals(200.0, argsComplete.path("original_price").asDouble(), 0.01);
        assertEquals(15.0, argsComplete.path("discount_percent").asDouble(), 0.01);

        // 2. Streaming tool call + PartialJsonParser verification + multi-turn ToolMessage round-trip
        List<StreamEvent> streamEvents = new ArrayList<>();
        StringBuilder partialArgs = new StringBuilder();
        List<Optional<JsonNode>> parsedFragments = new ArrayList<>();

        long t1 = System.nanoTime();
        ChatResponse turn1 = openAiProvider.stream(nonStreamReq, AbortSignal.none(), event -> {
            streamEvents.add(event);
            if (event instanceof StreamEvent.ToolCallDelta tcd) {
                partialArgs.append(tcd.argumentsDelta());
                parsedFragments.add(PartialJsonParser.parse(partialArgs.toString()));
            }
        });
        long streamT1Ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);

        assertTrue(streamEvents.stream().anyMatch(StreamEvent.ToolCallStart.class::isInstance));
        assertTrue(streamEvents.stream().anyMatch(StreamEvent.ToolCallDelta.class::isInstance));
        assertTrue(streamEvents.stream().anyMatch(StreamEvent.ToolCallEnd.class::isInstance));
        assertFalse(parsedFragments.isEmpty(), "Expected ToolCallDelta fragments");
        assertTrue(parsedFragments.getLast().isPresent(), "Expected PartialJsonParser to parse final args");
        assertEquals(StopReason.TOOL_USE, turn1.stopReason());

        ContentBlock.ToolCallBlock tcStream = turn1.message().toolCalls().getFirst();
        assertEquals("calculate_discount", tcStream.name());
        JsonNode argsStream = MAPPER.readTree(tcStream.argumentsJson());
        assertEquals(200.0, argsStream.path("original_price").asDouble(), 0.01);
        assertEquals(15.0, argsStream.path("discount_percent").asDouble(), 0.01);

        // Execute tool deterministically and send Message.ToolMessage back
        double orig = argsStream.path("original_price").asDouble();
        double pct = argsStream.path("discount_percent").asDouble();
        double finalPrice = orig * (1.0 - pct / 100.0); // 170.0
        String toolOutput = String.format(Locale.ROOT, "{\"final_price_usd\": %.2f, \"saved_usd\": %.2f}", finalPrice, orig - finalPrice);

        ChatRequest turn2Req = ChatRequest.builder(model)
                .systemPrompt("Always call the provided tool to compute discounts.")
                .messages(List.of(
                        Message.UserMessage.of(prompt),
                        turn1.message(),
                        Message.ToolMessage.of(ContentBlock.ToolResultBlock.text(
                                tcStream.id(), tcStream.name(), toolOutput, false))
                ))
                .tools(List.of(discountTool))
                .maxOutputTokens(512)
                .temperature(0.0)
                .build();

        long t2 = System.nanoTime();
        ChatResponse turn2 = openAiProvider.stream(turn2Req, AbortSignal.none(), e -> {});
        long streamT2Ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2);

        System.out.printf("[LIVE][Tool RoundTrip Stream] model=%s t1Ms=%d t2Ms=%d t1Usage=%s t2Usage=%s final=%s%n",
                model.id(), streamT1Ms, streamT2Ms, turn1.usage(), turn2.usage(), turn2.message().plainText().trim());

        assertEquals(StopReason.END_TURN, turn2.stopReason());
        assertTrue(turn2.message().plainText().contains("170"),
                "Expected final answer to mention 170, got: " + turn2.message().plainText());
    }

    @Test
    void multimodalImageInputStreamingAndNonStreaming() throws Exception {
        String redPngBase64 = createSolidRedPngBase64();
        List<String> visionModels = List.of(MODEL_MISTRAL, MODEL_DEEPSEEK, MODEL_GLM_FLASH);

        for (String modelId : visionModels) {
            ModelSpec model = openAiModel(modelId, false, true);
            Message userMsg = new Message.UserMessage(List.of(
                    new ContentBlock.TextBlock("What single dominant color is this solid square image? Reply with the color name."),
                    ContentBlock.ImageBlock.fromBase64("image/png", redPngBase64)
            ), java.util.Map.of());

            ChatRequest request = ChatRequest.builder(model)
                    .messages(List.of(userMsg))
                    .maxOutputTokens(512)
                    .temperature(0.0)
                    .build();

            long t0 = System.nanoTime();
            ChatResponse completeResp = openAiProvider.complete(request, AbortSignal.none());
            long completeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            System.out.printf("[LIVE][Vision Complete] model=%s latencyMs=%d usage=%s text=%s%n",
                    modelId, completeMs, completeResp.usage(), completeResp.message().plainText().trim());
            assertTrue(completeResp.message().plainText().toLowerCase(Locale.ROOT).contains("red"),
                    "Expected 'red' in complete() vision response for " + modelId + ", got: " + completeResp.message().plainText());

            long t1 = System.nanoTime();
            List<StreamEvent> streamEvents = new ArrayList<>();
            ChatResponse streamResp = openAiProvider.stream(request, AbortSignal.none(), streamEvents::add);
            long streamMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);

            System.out.printf("[LIVE][Vision Stream] model=%s latencyMs=%d deltas=%d usage=%s text=%s%n",
                    modelId, streamMs,
                    streamEvents.stream().filter(StreamEvent.TextDelta.class::isInstance).count(),
                    streamResp.usage(), streamResp.message().plainText().trim());
            assertTrue(streamResp.message().plainText().toLowerCase(Locale.ROOT).contains("red"),
                    "Expected 'red' in stream() vision response for " + modelId + ", got: " + streamResp.message().plainText());
            assertInstanceOf(StreamEvent.Done.class, streamEvents.getLast());
        }
    }

    @Test
    void anthropicMessagesProtocolTextAndToolCallingRoundTrip() throws Exception {
        ModelSpec model = anthropicModel(MODEL_DEEPSEEK, false);

        // 1. Text complete + stream via /v1/messages
        ChatRequest textReq = ChatRequest.builder(model)
                .systemPrompt("Respond briefly and accurately.")
                .messages(List.of(Message.UserMessage.of("Reply with the exact token: ANTHROPIC_WIRE_OK")))
                .maxOutputTokens(256)
                .temperature(0.0)
                .build();

        long t0 = System.nanoTime();
        ChatResponse textComplete = anthropicProvider.complete(textReq, AbortSignal.none());
        long completeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        System.out.printf("[LIVE][Anthropic Text Complete] model=%s latencyMs=%d usage=%s text=%s%n",
                textComplete.modelId(), completeMs, textComplete.usage(), textComplete.message().plainText().trim());
        assertTrue(textComplete.message().plainText().contains("ANTHROPIC_WIRE_OK"));
        assertTrue(textComplete.usage().inputTokens() > 0);
        assertTrue(textComplete.usage().outputTokens() > 0);

        List<StreamEvent> textEvents = new ArrayList<>();
        long t1 = System.nanoTime();
        ChatResponse textStream = anthropicProvider.stream(textReq, AbortSignal.none(), textEvents::add);
        long streamMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);

        System.out.printf("[LIVE][Anthropic Text Stream] model=%s latencyMs=%d textDeltas=%d usage=%s%n",
                textStream.modelId(), streamMs,
                textEvents.stream().filter(StreamEvent.TextDelta.class::isInstance).count(),
                textStream.usage());
        assertTrue(textStream.message().plainText().contains("ANTHROPIC_WIRE_OK"));
        assertInstanceOf(StreamEvent.Done.class, textEvents.getLast());

        // 2. Multi-turn Tool Calling via /v1/messages (non-streaming + streaming)
        ToolSpec weatherTool = new ToolSpec(
                "get_city_weather",
                "Returns the current weather for a city.",
                MAPPER.readTree("""
                        {
                          "type": "object",
                          "properties": {
                            "city": { "type": "string", "description": "City name" }
                          },
                          "required": ["city"]
                        }
                        """)
        );
        String prompt = "Use get_city_weather to check the weather in Kyoto, then summarize it.";
        ChatRequest toolTurn1Req = ChatRequest.builder(model)
                .systemPrompt("Always use get_city_weather when asked about weather.")
                .messages(List.of(Message.UserMessage.of(prompt)))
                .tools(List.of(weatherTool))
                .maxOutputTokens(512)
                .temperature(0.0)
                .build();

        long tc0 = System.nanoTime();
        ChatResponse toolComplete = anthropicProvider.complete(toolTurn1Req, AbortSignal.none());
        long toolCompleteMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tc0);
        System.out.printf("[LIVE][Anthropic Tool Complete] model=%s latencyMs=%d stop=%s toolCalls=%d usage=%s%n",
                model.id(), toolCompleteMs, toolComplete.stopReason(),
                toolComplete.message().toolCalls().size(), toolComplete.usage());
        assertEquals(StopReason.TOOL_USE, toolComplete.stopReason());
        assertFalse(toolComplete.message().toolCalls().isEmpty(), "Expected tool call in Anthropic complete()");
        assertEquals("get_city_weather", toolComplete.message().toolCalls().getFirst().name());

        List<StreamEvent> toolEvents = new ArrayList<>();
        long t2 = System.nanoTime();
        ChatResponse toolTurn1 = anthropicProvider.stream(toolTurn1Req, AbortSignal.none(), toolEvents::add);
        long toolT1Ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2);

        assertEquals(StopReason.TOOL_USE, toolTurn1.stopReason());
        assertFalse(toolTurn1.message().toolCalls().isEmpty(), "Expected tool call on /v1/messages");
        assertTrue(toolEvents.stream().anyMatch(StreamEvent.ToolCallStart.class::isInstance));
        assertTrue(toolEvents.stream().anyMatch(StreamEvent.ToolCallEnd.class::isInstance));

        ContentBlock.ToolCallBlock tc = toolTurn1.message().toolCalls().getFirst();
        assertEquals("get_city_weather", tc.name());
        JsonNode args = MAPPER.readTree(tc.argumentsJson());
        assertTrue(args.path("city").asText().toLowerCase(Locale.ROOT).contains("kyoto"));

        ChatRequest toolTurn2Req = ChatRequest.builder(model)
                .systemPrompt("Always use get_city_weather when asked about weather.")
                .messages(List.of(
                        Message.UserMessage.of(prompt),
                        toolTurn1.message(),
                        Message.ToolMessage.of(ContentBlock.ToolResultBlock.text(
                                tc.id(), tc.name(), "{\"city\":\"Kyoto\",\"condition\":\"Crisp Autumn\",\"temp_c\":18}", false))
                ))
                .tools(List.of(weatherTool))
                .maxOutputTokens(512)
                .temperature(0.0)
                .build();

        long t3 = System.nanoTime();
        ChatResponse toolTurn2 = anthropicProvider.stream(toolTurn2Req, AbortSignal.none(), e -> {});
        long toolT2Ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t3);

        System.out.printf("[LIVE][Anthropic Tool RoundTrip] model=%s t1Ms=%d t2Ms=%d t1Usage=%s t2Usage=%s final=%s%n",
                model.id(), toolT1Ms, toolT2Ms, toolTurn1.usage(), toolTurn2.usage(), toolTurn2.message().plainText().trim());

        assertEquals(StopReason.END_TURN, toolTurn2.stopReason());
        String finalLower = toolTurn2.message().plainText().toLowerCase(Locale.ROOT);
        assertTrue(finalLower.contains("kyoto") && finalLower.contains("18"),
                "Expected Kyoto and 18 in Anthropic tool final answer: " + toolTurn2.message().plainText());
    }

    @Test
    void midStreamAbortSignalCancelsPromptly() {
        ModelSpec model = openAiModel(MODEL_DEEPSEEK, false, false);
        ChatRequest request = ChatRequest.builder(model)
                .messages(List.of(Message.UserMessage.of(
                        "Count from 1 to 200, printing one number per line with a short note on each line.")))
                .maxOutputTokens(2048)
                .temperature(0.2)
                .build();

        AbortSignal.Controller controller = AbortSignal.create();
        AtomicInteger deltasSeen = new AtomicInteger();
        AtomicBoolean abortedTriggered = new AtomicBoolean(false);
        long startNanos = System.nanoTime();
        final long[] abortTriggerNanos = new long[1];

        AbortSignal.AbortedException ex = assertThrows(AbortSignal.AbortedException.class, () ->
                openAiProvider.stream(request, controller.signal(), event -> {
                    if (event instanceof StreamEvent.TextDelta) {
                        if (deltasSeen.incrementAndGet() >= 2 && abortedTriggered.compareAndSet(false, true)) {
                            abortTriggerNanos[0] = System.nanoTime();
                            controller.abort("user cancelled");
                        }
                    }
                })
        );

        long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        long afterAbortMs = abortTriggerNanos[0] > 0
                ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - abortTriggerNanos[0])
                : totalMs;

        System.out.printf("[LIVE][AbortSignal] model=%s deltasBeforeAbort=%d totalMs=%d afterAbortMs=%d reason=%s%n",
                model.id(), deltasSeen.get(), totalMs, afterAbortMs, ex.getMessage());

        assertTrue(abortedTriggered.get(), "Expected at least 2 TextDelta chunks before abort");
        assertEquals("user cancelled", ex.getMessage());
        assertTrue(afterAbortMs < Duration.ofSeconds(5).toMillis(),
                "Expected prompt cancellation within 5s after abort(), took " + afterAbortMs + "ms");
    }
}
