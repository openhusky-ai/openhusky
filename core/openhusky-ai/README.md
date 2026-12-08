# `openhusky-ai`

Pure Java 21 unified LLM protocol & lightweight gateway library — zero Spring, zero Reactor, zero third-party HTTP SDKs. Combines unified multi-provider wire protocols with **`LiteLLM`**-compatible gateway routing, failover, and cost tracking.

## Capabilities

- **4 Native Wire Protocols** (on JDK 21 `java.net.http.HttpClient` + linear streaming `SseReader`):
  - `OpenAiChatCompletionsProvider` — OpenAI, DeepSeek, Qwen/DashScope, Zhipu GLM, Mistral, OpenRouter, Ollama, vLLM, **LiteLLM Proxy** (driven by `OpenAiCompat`)
  - `OpenAiResponsesProvider` — OpenAI `/v1/responses` (`reasoning.effort`, `prompt_cache_key`, `encrypted_content`)
  - `AnthropicMessagesProvider` — `/v1/messages` (extended `thinking` + cryptographic `signature` round-trip, automatic `cache_control: ephemeral` breakpoints, multimodal tool results)
  - `GoogleGeminiProvider` — `:streamGenerateContent?alt=sse` & `:generateContent` (`x-goog-api-key`, Gemini 2.5 `thinkingBudget` vs Gemini 3/4 `thinkingLevel`, `thoughtSignature` round-trip)
- **Cross-Provider Robustness**:
  - `ContentBlock` (`TextBlock`, `ThinkingBlock`, `ImageBlock`, `ToolCallBlock`, `ToolResultBlock`)
  - `MessageTransformer` (same-model signature retention, cross-provider stripping, deterministic `toolCallId` normalization)
  - `ContextOverflowDetector` & `HttpErrorClassifier` (20+ provider patterns, `NON_OVERFLOW_PATTERNS`, silent overflow, `Retry-After`)
  - `UnicodeSanitizer` (zero-allocation fast path), `PartialJsonParser` (streaming tool args), `EnvProxySelector` (`HTTPS_PROXY`/`HTTP_PROXY`/`NO_PROXY` + loopback bypass)
- **LiteLLM-Style Gateway Middleware**:
  - `RetryInterceptor` (exponential backoff + jitter + `Retry-After` + `AbortSignal`)
  - `FallbackProvider` (ordered failover + cooldown window + partial-output guard)
  - `CostTrackerInterceptor` + `ModelCatalog` (exact USD accounting including cache read/write)

## Quickstart

```java
ModelCatalog catalog = ModelCatalog.defaults();
ModelSpec primary = catalog.require("deepseek-chat");
ModelSpec backup = catalog.require("claude-sonnet-4-5-20250929");

LlmProvider router = FallbackProvider.of(
        new FallbackProvider.Route(primary, Providers.deepseek(System.getenv("DEEPSEEK_API_KEY"))),
        new FallbackProvider.Route(backup, Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
);

// Or connect directly to a LiteLLM Proxy:
// LlmProvider litellm = Providers.litellm("https://your-litellm.example.com", System.getenv("LITELLM_API_KEY"));

CostTrackerInterceptor costTracker = new CostTrackerInterceptor(catalog, null);
LlmClient client = LlmClient.of(router)
        .withInterceptor(costTracker)
        .withInterceptor(RetryInterceptor.defaults());

ChatRequest req = ChatRequest.builder(primary)
        .systemPrompt("You are a concise Java architect.")
        .messages(List.of(Message.UserMessage.of("Explain Java 21 virtual threads in 2 sentences.")))
        .reasoningEffort(ReasoningEffort.HIGH)
        .build();

ChatResponse resp = client.stream(req, AbortSignal.none(), event -> {
    if (event instanceof StreamEvent.TextDelta td) {
        System.out.print(td.delta());
    }
});
```

## Testing

```bash
# Offline unit & JDK HttpServer wire tests
./mvnw -B -ntp test -pl core/openhusky-ai

# Live LiteLLM gateway tests (requires LITELLM_BASE_URL & LITELLM_API_KEY)
./mvnw -B -ntp test -pl core/openhusky-ai -Plive-tests -Dtest=LiteLLMGatewayLiveTest
```
