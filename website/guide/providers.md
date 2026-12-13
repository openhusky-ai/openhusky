# Model Gateway (`openhusky-ai`)

`openhusky-ai` is a standalone, zero-framework streaming LLM gateway built on the JDK's `java.net.http.HttpClient`. It normalizes wire protocols, multimodal inputs, native server tools, prompt caching, dynamic cloud IAM authentication, retry/fallback routing, and cost accounting behind a single `LlmProvider` / `LlmClient` abstraction.

::: tip Use Standalone or Inside `AgentRuntime`
`openhusky-ai` has zero dependency on `openhusky-session` or `openhusky-core`. You can adopt it standalone for pure streaming LLM calls or wire it into `AgentRuntime` and `DurableTurnRuntime`.
:::

## Supported Wire Protocols & Providers

All factory methods live in `dev.openhusky.ai.transport.Providers`:

| Provider / Gateway | Factory Method | Wire Protocol | Spring Boot `type` |
| --- | --- | --- | --- |
| **OpenAI (Chat Completions)** | `Providers.openai(apiKey)` / `openai(apiKey, baseUrl)` | `OPENAI_CHAT_COMPLETIONS` | `openai` |
| **OpenAI (Responses API)** | `Providers.openaiResponses(apiKey)` / `openaiResponses(apiKey, baseUrl)` | `OPENAI_RESPONSES` | `openai-responses` |
| **Anthropic (Messages)** | `Providers.anthropic(apiKey)` / `anthropic(apiKey, baseUrl)` | `ANTHROPIC_MESSAGES` | `anthropic` |
| **Google Gemini (AI Studio)** | `Providers.gemini(apiKey)` / `gemini(apiKey, baseUrl)` | `GOOGLE_GEMINI` | `gemini` |
| **Azure OpenAI (v1 & Legacy)** | `Providers.azureOpenAi(endpoint, apiKey \| auth)`, `azureOpenAiResponses(...)`, `azureOpenAiLegacy(...)` | `OPENAI_CHAT_COMPLETIONS` / `OPENAI_RESPONSES` | `azure-openai` / `azure-openai-responses` |
| **Google Vertex AI Gemini** | `Providers.vertexAiGemini(project, location, auth)`, `vertexAiGeminiExpress(apiKey)` | `GOOGLE_GEMINI` | `vertex-ai` / `vertex-ai-express` |
| **Volcengine Ark (Doubao)** | `Providers.volcengineArk(apiKey)` / `volcengineArk(apiKey, baseUrl)` | `OPENAI_CHAT_COMPLETIONS` | `volcengine-ark` |
| **DeepSeek / Qwen / Zhipu / Mistral** | `Providers.deepseek(...)`, `qwen(...)`, `zhipu(...)`, `mistral(...)` | `OPENAI_CHAT_COMPLETIONS` | `deepseek` / `qwen` / `zhipu` / `mistral` |
| **OpenRouter / Ollama / LiteLLM** | `Providers.openRouter(...)`, `ollama(...)`, `litellm(baseUrl, apiKey)` | `OPENAI_CHAT_COMPLETIONS` | `openrouter` / `ollama` / `litellm` |

::: warning `Providers.litellm` Parameter Order
The convenience method `Providers.litellm(baseUrl, apiKey)` takes `(baseUrl, apiKey)`—the reverse of `openai(apiKey, baseUrl)`. In multi-tenant BYOK wiring, prefer explicit `ProviderConfig.builder("litellm", baseUrl).apiKey(apiKey).build()` to prevent accidental swaps.
:::

## Dynamic Enterprise Auth (`RequestAuth` SPI)

Static API keys do not fit enterprise IAM policies. `RequestAuth` lets you inject per-request OAuth2 / IAM bearer tokens or custom request signatures (Azure Entra ID, GCP ADC, AWS STS, or internal signing proxies) immediately before each HTTP attempt—with zero cloud SDK coupling in `openhusky-ai`:

```java
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.ai.transport.RequestAuth;

// 1. Azure OpenAI v1 Responses API with dynamic Entra ID bearer token
LlmProvider azureProvider = Providers.azureOpenAiResponses(
        "https://my-resource.openai.azure.com",
        RequestAuth.bearer(() -> myTokenCache.getFreshAccessToken())
);

// 2. Google Vertex AI Gemini with dynamic GCP ADC bearer token
LlmProvider vertexProvider = Providers.vertexAiGemini(
        "my-gcp-project",
        "us-central1",
        RequestAuth.bearer(() -> googleCredentials.refreshAccessToken().getTokenValue())
);

// 3. Custom HMAC signer reading RequestContext (uri, method, read-only UTF-8 body bytes)
RequestAuth hmacAuth = ctx -> Map.of(
        "X-Signature", computeHmacSha256(ctx.method(), ctx.uri(), ctx.body())
);
```

`RequestAuth.bearer(...)` and `RequestAuth.header(...)` fail closed with `AuthException` (HTTP `401` semantics) if the supplier returns `null` or blank text.

::: warning Keep `RequestAuth` Fast and Virtual-Thread Safe
`RequestAuth` executes on every outbound LLM attempt and retry. Cache tokens in memory and refresh asynchronously using `ReentrantLock` rather than `synchronized` across network calls. Never log raw tokens (`RequestContext.toString()` automatically omits payloads and secrets).
:::

## Multimodal Documents (`DocumentBlock`) & Images

Send PDFs, text, CSV, HTML, or images cleanly across OpenAI Responses, Anthropic Messages, and Google Gemini / Vertex AI using `ContentBlock.DocumentBlock` and `ContentBlock.ImageBlock`:

```java
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;

import java.util.List;
import java.util.Map;

Message.UserMessage userMsg = new Message.UserMessage(
        List.of(
                new ContentBlock.TextBlock("Summarize the SLA penalties in this contract."),
                ContentBlock.DocumentBlock.fromBase64("application/pdf", "enterprise-sla.pdf", pdfBase64),
                // Or reference remote URLs / provider File API IDs:
                // ContentBlock.DocumentBlock.fromUrl("application/pdf", "sla.pdf", "https://..."),
                // ContentBlock.DocumentBlock.fromFileId("file-abc123")
                ContentBlock.ImageBlock.fromUrl("https://cdn.example.com/architecture.png")
        ),
        Map.of()
);
```

`DocumentBlock` enforces exactly one source (`base64Data`, `url`, or `fileId`) and requires an explicit `mediaType` when using `base64Data`. OpenHusky translates it automatically to each provider's native wire representation.

## Provider-Native Server Tools (`ServerTool`)

Some providers execute built-in server-side tools (web search, sandboxed code execution, URL fetching) inside the model turn. Declare them via `ServerTool` on `ChatRequest` or `AgentRuntime.Builder#serverTool(...)`:

```java
import dev.openhusky.ai.model.ServerTool;

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .serverTool(ServerTool.webSearch())       // OpenAI Responses, Anthropic, Gemini
        .serverTool(ServerTool.codeExecution())   // OpenAI Responses, Anthropic, Gemini
        .serverTool(ServerTool.urlContext())      // Gemini URL Context
        // Provider-specific passthrough when needed:
        // .serverTool(ServerTool.raw(customJsonNode))
        .build();
```

## Prompt Caching (`CacheRetention`) & `TokenUsage`

Cache-capable providers (such as Anthropic ephemeral `cache_control` breakpoints and OpenAI `prompt_cache_key`) honor `ChatRequest.cacheRetention(...)` (`CacheRetention.NONE`, `SHORT` default, `LONG`) and `ChatRequest.cacheKey(...)`.

OpenHusky keeps prompt prefixes stable across turns—static `@Tool` definitions stay ordered ahead of dynamic tools, and `MemoryToolkit` recalls memories on demand instead of mutating system prompts—while `TokenUsage` tracks `inputTokens()`, `cacheReadTokens()`, `cacheWriteTokens()`, and `outputTokens()` separately for accurate billing.

## Externalized `ModelCatalog` & Prefix Matching

`ModelCatalog.defaults()` loads model specs (context window, max output tokens, reasoning support, prompt caching rates, and per-token pricing) from `META-INF/openhusky/models.json`. It supports:

- **Gateway prefix & snapshot normalization**: Strips gateway prefixes (`openrouter/`, `openai/`, `vertex_ai/`, `publishers/google/models/`, `us.`, `global.`), routing suffixes (`:free`, `:thinking`, `:online`), and snapshot dates (`-20250514`, `-latest`) automatically.
- **External JSON loading & merging**: Update pricing or register internal fine-tuned / custom endpoints without recompiling:

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.model.ModelSpec;

ModelCatalog catalog = ModelCatalog.defaults()
        .mergeFromJson(Path.of("/etc/openhusky/custom-models.json"));

ModelSpec spec = catalog.find("gpt-4.1")
        .orElseGet(() -> ModelSpec.custom("internal-llama-70b", 128_000, 8_192));
```

## Resilience: `LlmClient`, `RetryInterceptor` & `FallbackProvider`

Compose `LlmClient.of(provider)` with ordered `LlmInterceptor`s—such as `RetryInterceptor` (jittered exponential backoff for transient HTTP `429`/`5xx`, skipping immediate `AuthException`/`InvalidRequestException`/`ContextOverflowException`) and `CostTrackerInterceptor`—over a multi-route `FallbackProvider`:

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.CostTrackerInterceptor;
import dev.openhusky.ai.gateway.FallbackProvider;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.Providers;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

ModelCatalog catalog = ModelCatalog.defaults();
ModelSpec primaryModel = catalog.require("gpt-4.1");
ModelSpec backupModel = catalog.require("claude-sonnet-4-20250514");

FallbackProvider failover = new FallbackProvider(
        List.of(
                new FallbackProvider.Route(primaryModel, Providers.openai(openaiKey)),
                new FallbackProvider.Route(backupModel, Providers.anthropic(anthropicKey))
        ),
        Duration.ofSeconds(60), // Cooldown after a route fails
        Clock.systemUTC()
);

CostTrackerInterceptor costTracker = new CostTrackerInterceptor(
        catalog,
        record -> System.out.println("Call cost USD: " + record.cost().totalCostUsd())
);

LlmClient client = LlmClient.of(failover)
        .withInterceptor(RetryInterceptor.builder()
                .maxRetries(3)
                .initialBackoff(Duration.ofMillis(300))
                .maxBackoff(Duration.ofSeconds(8))
                .retryOnEmptyResponse(true)
                .build())
        .withInterceptor(costTracker);
```

## Transport Timeouts & Proxy Support

`ProviderConfig` guards against stalled half-open SSE streams using four explicit timeouts, and ships `EnvProxySelector` (honoring standard `HTTP_PROXY` / `HTTPS_PROXY` / `NO_PROXY` environment variables):

| Setting | Default | Meaning |
| --- | --- | --- |
| `connectTimeout` | `30s` | TCP / TLS handshake timeout |
| `readTimeout` | `120s` | Time-to-first-byte (HTTP response headers) timeout |
| `streamIdleTimeout` | `60s` | Max idle gap between consecutive SSE chunks after HTTP `200` (`Duration.ZERO` disables) |
| `streamTotalTimeout` | `10m` | Hard wall-clock cap for a single streaming call (`Duration.ZERO` disables) |

::: tip Spring Boot Multi-Provider YAML
In Spring Boot, declare named `openhusky.providers.*` and `openhusky.models.*` aliases with `fallback.routes` directly in `application.yml`. See [Spring Boot Integration](/manual/spring-boot-integration).
:::

## Next Steps

- [Tools & Structured Output](/guide/tools-and-structured-output) — Register typed `@Tool`s, dynamic `ToolProvider`s, eager execution, and durable idempotency keys.
- [OpenTelemetry GenAI](/integrations/otel) — Track TTFT, token usage, cache hits, retries, and provider latencies automatically.
- [Core Runtime & AI API](/reference/api-core) — Inspect `ChatRequest`, `StreamEvent`, `TokenUsage`, and error hierarchy details.
