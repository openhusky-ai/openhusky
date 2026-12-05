# Model Gateway (`openhusky-ai`)

`openhusky-ai` is a Java 17+ unified LLM wire-protocol and gateway library built directly on `java.net.http.HttpClient`, a shared Jackson `ObjectMapper`, and a linear streaming `SseReader`—with zero Spring, Project Reactor, or third-party HTTP SDK dependencies.

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-ai</artifactId>
    <version>0.5.0</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-ai:0.5.0")
```

:::

*(Included transitively whenever you depend on `openhusky-core`.)*

---

## 4 Native Wire Protocols

OpenHusky implements four distinct streaming wire drivers (`dev.openhusky.ai.transport`), mapped via `ModelSpec.Protocol`:

| Protocol Driver | `ModelSpec.Protocol` | Endpoint Path & Auth Header | Reasoning / Thinking & Caching Capabilities |
|---|---|---|---|
| `OpenAiChatCompletionsProvider` | `OPENAI_CHAT_COMPLETIONS` / `LITELLM_PROXY` | `POST /v1/chat/completions` (`Authorization: Bearer`) | `OpenAiCompat`-driven `reasoning_effort`, `enable_thinking`, `thinking`, `reasoning_content`, `prompt_cache_key`, `stream_options.include_usage`, mid-stream `StreamEvent.ToolCallEnd`, multimodal `image_url`, structured `response_format` |
| `OpenAiResponsesProvider` | `OPENAI_RESPONSES` | `POST /v1/responses` (`Authorization: Bearer`) | `reasoning.effort`, `prompt_cache_key`, `encrypted_content` reasoning item round-tripping, native JSON Schema text format |
| `AnthropicMessagesProvider` | `ANTHROPIC_MESSAGES` | `POST /v1/messages` (`x-api-key` + `anthropic-version`) | Extended `thinking` (`budget_tokens`), cryptographic `signature` preservation, automatic `cache_control: ephemeral` breakpoints (`CacheRetention`), multimodal `ToolResultBlock` |
| `GoogleGeminiProvider` | `GOOGLE_GEMINI` | `:streamGenerateContent?alt=sse` / `:generateContent` (`x-goog-api-key`) | Gemini 2.5 `thinkingBudget`, Gemini 3/4 `thinkingLevel`, `thoughtSignature` preservation, native `responseJsonSchema` |

---

## `Providers` Factory & `ProviderConfig`

Construct standard providers in one call with `dev.openhusky.ai.transport.Providers`, or customize timeouts, headers, HTTP client, and compatibility flags via `ProviderConfig.builder(providerId, baseUrl)`:

### `Providers` Factory Reference

| Factory Method | Default Base URL | Protocol Driver |
|---|---|---|
| `Providers.openai(apiKey)` / `(apiKey, baseUrl)` | `https://api.openai.com` | `OpenAiChatCompletionsProvider` |
| `Providers.openaiResponses(apiKey)` / `(apiKey, baseUrl)` | `https://api.openai.com` | `OpenAiResponsesProvider` |
| `Providers.anthropic(apiKey)` / `(apiKey, baseUrl)` | `https://api.anthropic.com` | `AnthropicMessagesProvider` |
| `Providers.gemini(apiKey)` / `(apiKey, baseUrl)` | `GoogleGeminiProvider.DEFAULT_BASE_URL` | `GoogleGeminiProvider` |
| `Providers.deepseek(apiKey)` / `(apiKey, baseUrl)` | `https://api.deepseek.com` | `OpenAiChatCompletionsProvider` (`deepseek`) |
| `Providers.qwen(apiKey)` / `(apiKey, baseUrl)` | `https://dashscope.aliyuncs.com/compatible-mode` | `OpenAiChatCompletionsProvider` (`OpenAiCompat.qwen()`) |
| `Providers.zhipu(apiKey)` / `(apiKey, baseUrl)` | `https://open.bigmodel.cn/api/paas/v4` (`/chat/completions`) | `OpenAiChatCompletionsProvider` (`OpenAiCompat.zhipu()`) |
| `Providers.mistral(apiKey)` / `(apiKey, baseUrl)` | `https://api.mistral.ai` | `OpenAiChatCompletionsProvider` (`OpenAiCompat.mistral()`) |
| `Providers.openRouter(apiKey)` / `(apiKey, baseUrl)` | `https://openrouter.ai/api` | `OpenAiChatCompletionsProvider` |
| `Providers.ollama()` / `(baseUrl)` | `http://localhost:11434` | `OpenAiChatCompletionsProvider` |
| `Providers.litellm(baseUrl, apiKey)` / `(baseUrl, apiKey, defaultHeaders)` | User-supplied | `OpenAiChatCompletionsProvider` *(legacy `(baseUrl, apiKey)` order; prefer `ProviderConfig.builder(...)` for BYOK)* |
| `Providers.forConfig(ModelSpec.Protocol, ProviderConfig)` | `config.baseUrl()` | Dispatches to driver for `protocol` |

### `ProviderConfig.Builder` Options & Smart Endpoint Resolution

`ProviderConfig` reuses a process-wide static `ObjectMapper` (`ProviderConfig.sharedObjectMapper()`) and a lazy shared `HttpClient` pool configured with `EnvProxySelector.systemDefault()`. It validates that `baseUrl` is non-blank and starts with `http://` or `https://` (case-insensitive) to catch swapped `(baseUrl, apiKey)` arguments immediately.

When `endpointPath` is omitted, `TransportSupport` and `GoogleGeminiProvider` resolve endpoints cleanly across root, versioned (`/v1`, `/v4`, `/v1beta`), and full terminal URLs (`/chat/completions`, `/responses`, `/messages`, `:streamGenerateContent`, `:generateContent` — appending `?alt=sse` on Gemini streams when absent) without duplicating version segments.

| Option | Default | Description |
|---|---|---|
| `apiKey(String)` | `""` | Bearer or vendor API key (`x-api-key` / `x-goog-api-key`). |
| `endpointPath(String)` | `""` (driver default) | Overrides the path appended to `baseUrl` (e.g., `"/chat/completions"`). |
| `connectTimeout(Duration)` | `30s` | TCP/TLS connect timeout. |
| `readTimeout(Duration)` | `5m` | Per-request response/stream timeout. |
| `defaultHeaders(Map<String, String>)` | `Map.of()` | Extra headers attached to every HTTP call (e.g., OpenRouter `HTTP-Referer`). |
| `includeStreamUsage(boolean)` | `true` | Requests `stream_options.include_usage` on Chat Completions streams. |
| `httpClient(HttpClient)` | Shared pooled client | Supplies an explicit `HttpClient` instance. |
| `openAiCompat(OpenAiCompat)` | `OpenAiCompat.autoDetect(...)` | Explicit wire-dialect overrides for OpenAI-compatible endpoints. |

---

## `OpenAiCompat` Vendor Dialect Flags

Many OpenAI-compatible providers diverge on `max_tokens` field naming, thinking payload shapes, tool-result `name` requirements, and `response_format` strictness. `OpenAiCompat` parameterizes all of them cleanly without hardcoded `if/else` chains in `OpenAiChatCompletionsProvider`:

| Preset | `maxTokensField` | `thinkingFormat` | `supportsDeveloperRole` | `supportsPromptCacheKey` | `requiresToolResultName` | `requiresThinkingReplayOnToolTurn` | `structuredOutputMode` |
|---|---|---|---|---|---|---|---|
| `OpenAiCompat.openai()` | `MAX_COMPLETION_TOKENS` | `OPENAI_REASONING_EFFORT` | `true` | `true` | `false` | `false` | `JSON_SCHEMA` |
| `OpenAiCompat.deepseek()` | `MAX_TOKENS` | `DEEPSEEK_REASONING` | `false` | `true` | `false` | `true` | `JSON_OBJECT_ONLY` |
| `OpenAiCompat.qwen()` | `MAX_TOKENS` | `QWEN_ENABLE_THINKING` | `false` | `false` | `false` | `false` | `JSON_SCHEMA` |
| `OpenAiCompat.zhipu()` | `MAX_TOKENS` | `ZHIPU_THINKING` | `false` | `false` | `false` | `false` | `JSON_OBJECT_ONLY` |
| `OpenAiCompat.mistral()` | `MAX_TOKENS` | `NONE` | `false` | `false` | `true` | `false` | `JSON_SCHEMA` |
| `OpenAiCompat.ollama()` | `MAX_TOKENS` | `OPENAI_REASONING_EFFORT` | `false` | `false` | `false` | `false` | `JSON_SCHEMA` |
| `OpenAiCompat.vllm()` | `MAX_TOKENS` | `OPENAI_REASONING_EFFORT` | `false` | `false` | `false` | `false` | `JSON_SCHEMA` |
| `OpenAiCompat.litellm()` | `MAX_COMPLETION_TOKENS` | `OPENAI_REASONING_EFFORT` | `false` | `true` | `false` | `false` | `JSON_SCHEMA` |

When `openAiCompat` is omitted on `ProviderConfig`, `OpenAiCompat.autoDetect(providerId, baseUrl)` selects the matching preset automatically (defaulting unknown endpoints to `litellm()`).

---

## `ModelCatalog` & Custom Models

`ModelCatalog.defaults()` ships a thread-safe registry of built-in `ModelSpec` entries (OpenAI `gpt-4o`, `gpt-4o-mini`, `gpt-4.1`, `gpt-4.1-mini`, `gpt-5`, `gpt-5-mini`, `o3`, `o4-mini`; Anthropic Claude 3.5 / 3.7 / 4 / 4.5 models; DeepSeek `deepseek-chat`, `deepseek-reasoner`; Google `gemini-2.5-pro`, `gemini-2.5-flash`) with context windows, max output tokens, capability flags, and per-million-token pricing.

For private deployments, fine-tuned weights, or local vLLM / Ollama instances, construct a `ModelSpec` with `ModelSpec.custom(...)` or register it into a `ModelCatalog`:

```java
ModelSpec localLlama = ModelSpec.custom("llama3.3:70b", 131_072, 8_192);
LlmClient client = LlmClient.of(Providers.ollama("http://localhost:11434"));
```

---

## Resilient Gateway Middleware (`LlmClient`)

Wrap any `LlmProvider` inside `LlmClient` and attach `LlmInterceptor`s for retries, cost tracking, and multi-route failover:

```java
ModelCatalog catalog = ModelCatalog.defaults();
ModelSpec primary = catalog.require("deepseek-chat");
ModelSpec backup = catalog.require("claude-sonnet-4-5-20250929");

LlmProvider router = FallbackProvider.of(
        new FallbackProvider.Route(primary, Providers.deepseek(System.getenv("DEEPSEEK_API_KEY"))),
        new FallbackProvider.Route(backup, Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
);

CostTrackerInterceptor costTracker = new CostTrackerInterceptor(catalog, record ->
        metrics.recordSpend(record.model().id(), record.cost().totalUsd()));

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

### Gateway Component Guarantees

- **`RetryInterceptor`**:
  - Defaults: `maxRetries = 3`, `initialBackoff = 500ms`, `maxBackoff = 30s`, `jitterFactor = 0.25`, `retryOnEmptyResponse = false`, `retryAfterPartialOutput = false`.
  - Retries `RateLimitException` (honoring `Retry-After` / `retry-after-ms` capped by `maxBackoff`) and `TransientLlmException`. Never retries `AuthException`, `ContextOverflowException`, `InvalidRequestException`, or `AbortSignal.AbortedException`.
  - **Partial-output guard**: Once `TextDelta`, `ToolCallStart`, or `ToolCallDelta` has been emitted to downstream consumers, retries are suppressed by default (`retryAfterPartialOutput = false`) to prevent duplicate text.
  - **Interruptible backoff**: Uses `AbortSignal.onAbort(...)` on a `CountDownLatch` so cancellation wakes immediately without waiting out the backoff timer.
- **`FallbackProvider`**:
  - Routes across ordered `Route(ModelSpec, LlmProvider)` candidates using `request.withModel(route.model())`.
  - Fails over on `RateLimitException`, `TransientLlmException`, and `AuthException` (provided no partial output was emitted yet), placing failed routes in cooldown (`DEFAULT_COOLDOWN = 60s`). If all routes are cooled down, it tries the earliest-expiring route first.
  - Never fails over on `AbortSignal.AbortedException`, `ContextOverflowException`, or `InvalidRequestException`.
- **`CostTrackerInterceptor`**:
  - Lock-free cumulative `CostBreakdown` (input, output, cache read, cache write USD) and `TokenUsage` accounting using `AtomicReference` + `LongAdder`, resolving actual `response.modelId()` against `ModelCatalog`.
- **Connectivity Probe (`LlmClient.ping`)**:
  - Call `client.ping(model)` (default `15s` hard timeout) or `client.ping(model, Duration.ofSeconds(5))` to validate BYOK API keys and endpoints before starting a session.
  - Sends a minimal `ChatRequest` (`"Reply OK"`, `maxOutputTokens(16)`, `ReasoningEffort.NONE`), enforces the timeout via `AbortSignal`, never throws, and returns `PingResult(ok, latencyMs, modelId, replyPreview, error)` with `Bearer ...` / `sk-...` secrets defensively redacted from `error`.

---

## Cross-Provider Normalization, Error Classification & Proxy Routing

- **`MessageTransformer`**: Runs a two-pass normalization when switching models or providers mid-session:
  1. Drops assistant turns that ended with `StopReason.ERROR` or `ABORTED`; preserves cryptographic thinking signatures (`ThinkingBlock.signature`) when staying on the same model/provider while stripping incompatible thinking blocks across providers; deterministically normalizes `toolCallId` values (e.g., Anthropic `^[a-zA-Z0-9_-]{1,64}$`) and remaps matching `ToolResultBlock` IDs.
  2. Synthesizes error `ToolResultBlock`s for any orphaned `ToolCallBlock`s so provider APIs never reject interrupted history.
- **`HttpErrorClassifier` & `ContextOverflowDetector`**:
  - Maps HTTP status codes and response bodies into `ContextOverflowException` (400/413/422 matching 29 overflow regexes while excluding rate-limit strings via `NON_OVERFLOW_PATTERNS`), `AuthException` (401/403), `RateLimitException` (429), `TransientLlmException` (408/425/5xx/529), and `InvalidRequestException` (remaining 4xx).
  - `ContextOverflowDetector.isSilentOverflow(...)` also detects silent overflows where `inputTokens + cacheReadTokens > contextWindow` or `MAX_TOKENS` finishes with zero output at `>= 99%` of the context window.
- **`EnvProxySelector`**: Shared `ProxySelector` honoring `HTTPS_PROXY`, `HTTP_PROXY`, `ALL_PROXY`, and `NO_PROXY` (and lowercase variants) while bypassing loopback hosts (`localhost`, `127.0.0.1`, `::1`).
- **`AbortSignal.abortedAt()`**: Records the exact `Instant` of the first abort transition (`Optional<Instant>`) to power RFC-016 3-stage `CancelTiming` observability.
