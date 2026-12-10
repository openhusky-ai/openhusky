# `openhusky-ai`

Pure Java 17+ (native JDK 21+ Virtual Threads via `HuskyExecutors`) unified LLM protocol & lightweight gateway library — zero Spring, zero Reactor, zero Netty, zero cloud SDKs. Combines multi-provider wire protocols, enterprise cloud auth (`RequestAuth`), multimodal `DocumentBlock`, `ServerTool` pass-through, and **`LiteLLM`**-compatible routing, failover, and cost tracking.

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-ai</artifactId>
    <version>0.7.0</version>
</dependency>
```

*(Version managed automatically when importing `dev.openhusky:openhusky-bom:0.7.0`.)*

## Capabilities

- **4 Native Wire Protocols** (on JDK `java.net.http.HttpClient` + linear streaming `SseReader` + shared `ProviderConfig.sharedHttpClient()`):
  - `OpenAiChatCompletionsProvider` — OpenAI, **Azure OpenAI** (`azureOpenAi`, `azureOpenAiLegacy`), **Volcengine Ark** (`volcengineArk`), DeepSeek, Qwen/DashScope, Zhipu GLM, Mistral, OpenRouter, Ollama, vLLM, **LiteLLM Proxy** (driven by `OpenAiCompat`)
  - `OpenAiResponsesProvider` — OpenAI & **Azure OpenAI** `/v1/responses` (`reasoning.effort`, `prompt_cache_key`, `encrypted_content`)
  - `AnthropicMessagesProvider` — `/v1/messages` (extended `thinking` + cryptographic `signature` round-trip, automatic `cache_control: ephemeral` breakpoints, multimodal tool results)
  - `GoogleGeminiProvider` — Google AI Studio & **Vertex AI Gemini** (`vertexAiGemini`, `vertexAiGeminiExpress`) over `:streamGenerateContent?alt=sse` & `:generateContent` (`thinkingBudget` / `thinkingLevel`, `thoughtSignature` round-trip)
- **Dynamic Per-Attempt `RequestAuth` SPI (RFC-021)**:
  - `RequestAuth.bearer(Supplier<String>)`, `RequestAuth.header(name, Supplier<String>)`, or custom signers receiving `(providerId, method, uri, body)` — refreshes rotating Azure Entra ID, GCP Workload Identity / ADC, OAuth2, or HMAC credentials on every attempt and retry with zero cloud SDK dependencies.
- **Multimodal `DocumentBlock` & Native `ServerTool` Pass-Through (RFC-021)**:
  - `ContentBlock` (`TextBlock`, `ThinkingBlock`, `ImageBlock`, **`DocumentBlock`** via `fromBase64` / `fromUrl` / `fromFileId`, `ToolCallBlock`, `ToolResultBlock`).
  - `ServerTool` (`ServerTool.webSearch()`, `ServerTool.codeExecution()`, `ServerTool.urlContext()`, `ServerTool.raw(JsonNode)`) coexisting cleanly alongside client-executed `ToolSpec`s.
- **Externalized `ModelCatalog` & Cross-Provider Robustness**:
  - Built-in catalog loaded from `META-INF/openhusky/models.json`, extensible via `ModelCatalog.fromJson(String | InputStream | Path)`.
  - `MessageTransformer`, `ContextOverflowDetector`, `HttpErrorClassifier`, `UnicodeSanitizer`, `PartialJsonParser`, `EnvProxySelector`, and non-throwing `LlmClient.ping(model)`.
- **LiteLLM-Style Gateway Middleware**:
  - `RetryInterceptor` (exponential backoff + jitter + `Retry-After` + `AbortSignal`)
  - `FallbackProvider` (ordered failover + cooldown window + partial-output guard)
  - `CostTrackerInterceptor` + `ModelCatalog` (exact USD accounting including cache read/write)

## Quickstart

```java
ModelCatalog catalog = ModelCatalog.defaults();
ModelSpec primary = catalog.require("gpt-4.1");
ModelSpec backup = catalog.require("claude-sonnet-4-5-20250929");

// Dynamic cloud auth (e.g., Azure Entra ID or GCP ADC) with zero cloud SDK coupling
RequestAuth entraAuth = RequestAuth.bearer(() -> tokenCache.getAccessToken());
LlmProvider azurePrimary = Providers.azureOpenAi("https://my-resource.openai.azure.com", entraAuth);

LlmProvider router = FallbackProvider.of(
        new FallbackProvider.Route(primary, azurePrimary),
        new FallbackProvider.Route(backup, Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
);

CostTrackerInterceptor costTracker = new CostTrackerInterceptor(catalog, null);
LlmClient client = LlmClient.of(router)
        .withInterceptor(costTracker)
        .withInterceptor(RetryInterceptor.defaults());

ChatRequest req = ChatRequest.builder(primary)
        .systemPrompt("You are a concise Java architect.")
        .messages(List.of(new Message.UserMessage(List.of(
                new ContentBlock.TextBlock("Summarize the key architecture decisions in this PDF."),
                ContentBlock.DocumentBlock.fromUrl("application/pdf", "rfc.pdf", "https://example.com/rfc.pdf")
        ), Map.of())))
        .serverTools(List.of(ServerTool.webSearch()))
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
