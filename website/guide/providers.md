# Model Gateway (`openhusky-ai`)

`openhusky-ai` is a standalone, zero-framework streaming LLM gateway built on the JDK's `java.net.http.HttpClient`. It normalizes wire protocols, multimodal inputs, native server tools, dynamic cloud IAM authentication, retry/fallback routing, and cost accounting behind a single `LlmProvider` / `LlmClient` abstraction.

## Supported Wire Protocols & Providers

All factory methods live in `dev.openhusky.ai.transport.Providers`:

| Provider / Gateway | Factory Method | Wire Protocol |
| --- | --- | --- |
| **OpenAI (Chat Completions)** | `Providers.openai(apiKey)` / `openai(apiKey, baseUrl)` | `OPENAI_CHAT` |
| **OpenAI (Responses API)** | `Providers.openaiResponses(apiKey)` / `openaiResponses(apiKey, baseUrl)` | `OPENAI_RESPONSES` |
| **Anthropic (Messages)** | `Providers.anthropic(apiKey)` / `anthropic(apiKey, baseUrl)` | `ANTHROPIC_MESSAGES` |
| **Google Gemini (AI Studio)** | `Providers.gemini(apiKey)` / `gemini(apiKey, baseUrl)` | `GOOGLE_GEMINI` |
| **Azure OpenAI (v1 & Legacy)** | `Providers.azureOpenAi(endpoint, apiKey \| auth)`, `azureOpenAiResponses(...)`, `azureOpenAiLegacy(...)` | `OPENAI_CHAT` / `OPENAI_RESPONSES` |
| **Google Vertex AI Gemini** | `Providers.vertexAiGemini(project, location, auth)`, `vertexAiGeminiExpress(apiKey)` | `GOOGLE_GEMINI` |
| **Volcengine Ark (Doubao)** | `Providers.volcengineArk(apiKey)` / `volcengineArk(apiKey, baseUrl)` | `OPENAI_CHAT` |
| **DeepSeek / Qwen / Zhipu / Mistral** | `Providers.deepseek(...)`, `qwen(...)`, `zhipu(...)`, `mistral(...)` | `OPENAI_CHAT` |
| **OpenRouter / Ollama / LiteLLM** | `Providers.openRouter(...)`, `ollama(...)`, `litellm(baseUrl, apiKey)` | `OPENAI_CHAT` |

## Dynamic Enterprise Auth (`RequestAuth` SPI)

Static API keys do not fit enterprise IAM policies. `RequestAuth` lets you inject per-request OAuth2 / IAM tokens (Azure Entra ID, GCP ADC, AWS STS, or internal token brokers) without pulling cloud SDKs into `openhusky-ai`:

```java
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.ai.transport.RequestAuth;

// Example: Azure Entra ID / GCP ADC bearer token provider
RequestAuth bearerAuth = ctx -> {
    String token = myTokenCache.getFreshAccessToken(); // cached & refreshed safely
    ctx.headers().put("Authorization", "Bearer " + token);
};

// Azure OpenAI v1 Responses API with Entra ID
var azureProvider = Providers.azureOpenAiResponses(
        "https://my-resource.openai.azure.com",
        bearerAuth
);

// Google Vertex AI Gemini with GCP ADC
var vertexProvider = Providers.vertexAiGemini(
        "my-gcp-project",
        "us-central1",
        bearerAuth
);
```

::: warning Keep `RequestAuth` fast and thread-safe
`RequestAuth` executes on every outbound LLM call and retry attempt. Cache tokens in memory and refresh asynchronously before expiration; never log raw token strings (`RequestContext.toString()` automatically omits secrets).
:::

## Multimodal Documents (`DocumentBlock`) & Images

Send PDFs, Word documents, spreadsheets, or images cleanly across OpenAI Responses, Anthropic Messages, and Google Gemini using `ContentBlock.DocumentBlock` and `ContentBlock.ImageBlock`:

```java
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;

Message.UserMessage userMsg = new Message.UserMessage(List.of(
        new ContentBlock.TextBlock("Summarize the SLA penalties in this contract."),
        ContentBlock.DocumentBlock.fromBase64("application/pdf", "enterprise-sla.pdf", pdfBase64),
        // Or reference remote URLs / provider File API IDs:
        // ContentBlock.DocumentBlock.fromUrl("application/pdf", "sla.pdf", "https://..."),
        // ContentBlock.DocumentBlock.fromFileId("file-abc123")
        ContentBlock.ImageBlock.fromUrl("https://cdn.example.com/architecture.png")
));
```

OpenHusky automatically translates `DocumentBlock` to the target provider's native wire format (OpenAI `input_file`, Anthropic `document` block, or Gemini `inlineData` / `fileData`).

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

## Externalized `ModelCatalog` & Prefix Matching

`ModelCatalog.defaults()` loads model specs (context window, max output tokens, reasoning support, prompt caching, and per-token pricing) from `META-INF/openhusky/models.json`. It supports:

- **Exact & prefix matching**: Versioned IDs like `claude-sonnet-4-20250514` or gateway-prefixed IDs automatically resolve against catalog definitions.
- **External JSON loading & merging**: Update pricing or register internal fine-tuned models without recompiling:

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.model.ModelSpec;

ModelCatalog catalog = ModelCatalog.defaults()
        .mergeFromJson(Path.of("/etc/openhusky/custom-models.json"));

ModelSpec spec = catalog.find("gpt-4.1")
        .orElseGet(() -> ModelSpec.custom("internal-llama-70b", 128_000, 8_192));
```

## Resilience: `RetryInterceptor` & `FallbackProvider`

Combine `RetryInterceptor` (for transient HTTP `429`/`5xx` and empty-response recovery with jittered exponential backoff) with `FallbackProvider` (for cross-model / cross-provider failover with per-route cooldown):

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.CostTrackerInterceptor;
import dev.openhusky.ai.gateway.FallbackProvider;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.transport.Providers;

import java.time.Duration;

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

CostTrackerInterceptor costTracker = new CostTrackerInterceptor(catalog);
LlmClient client = LlmClient.builder(failover)
        .interceptor(RetryInterceptor.builder()
                .maxRetries(3)
                .initialBackoff(Duration.ofMillis(300))
                .maxBackoff(Duration.ofSeconds(8))
                .retryOnEmptyResponse(true)
                .build())
        .interceptor(costTracker)
        .build();
```

::: tip Spring Boot multi-provider YAML
In Spring Boot, you can declare named `openhusky.providers.*` and `openhusky.models.*` aliases with `fallback.routes` directly in `application.yml`. See [Spring Boot Integration](/manual/spring-boot-integration).
:::

## Next Steps

- [Tools & Structured Output](/guide/tools-and-structured-output) — Register typed `@Tool`s, dynamic `ToolProvider`s, and eager execution.
- [OpenTelemetry GenAI](/integrations/otel) — Track TTFT, token usage, retries, and provider latencies automatically.
- [Core Runtime & AI API](/reference/api-core) — Inspect `ChatRequest`, `StreamEvent`, `TokenUsage`, and error hierarchy details.
