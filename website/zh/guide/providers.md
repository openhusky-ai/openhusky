# 模型与云网关（`openhusky-ai`）

`openhusky-ai` 是独立的底层流式 LLM 网关模块，零框架依赖，基于 JDK 内置 `java.net.http.HttpClient` 构建。它在统一的 `LlmProvider` / `LlmClient` 抽象背后规范化了多厂商线协议、多模态文档、服务端内置工具、Prompt 缓存、动态云 IAM 鉴权、重试/故障转移路由与成本核算。

::: tip 可独立使用或集成于 `AgentRuntime`
`openhusky-ai` 对 `openhusky-session` 与 `openhusky-core` 零依赖。你可以在纯 LLM 调用服务中单独引入，也可以装配进 `AgentRuntime` 与 `DurableTurnRuntime`。
:::

## 支持的线协议与云网关

全部厂商工厂方法统一收口在 `dev.openhusky.ai.transport.Providers`：

| 模型厂商 / 云网关 | 工厂方法 | 底层协议 | Spring Boot `type` |
| --- | --- | --- | --- |
| **OpenAI (Chat Completions)** | `Providers.openai(apiKey)` / `openai(apiKey, baseUrl)` | `OPENAI_CHAT_COMPLETIONS` | `openai` |
| **OpenAI (Responses API)** | `Providers.openaiResponses(apiKey)` / `openaiResponses(apiKey, baseUrl)` | `OPENAI_RESPONSES` | `openai-responses` |
| **Anthropic (Messages)** | `Providers.anthropic(apiKey)` / `anthropic(apiKey, baseUrl)` | `ANTHROPIC_MESSAGES` | `anthropic` |
| **Google Gemini (AI Studio)** | `Providers.gemini(apiKey)` / `gemini(apiKey, baseUrl)` | `GOOGLE_GEMINI` | `gemini` |
| **Azure OpenAI (v1 & Legacy)** | `Providers.azureOpenAi(endpoint, apiKey \| auth)`、`azureOpenAiResponses(...)`、`azureOpenAiLegacy(...)` | `OPENAI_CHAT_COMPLETIONS` / `OPENAI_RESPONSES` | `azure-openai` / `azure-openai-responses` |
| **GCP Vertex AI Gemini** | `Providers.vertexAiGemini(project, location, auth)`、`vertexAiGeminiExpress(apiKey)` | `GOOGLE_GEMINI` | `vertex-ai` / `vertex-ai-express` |
| **火山方舟 Ark (Doubao)** | `Providers.volcengineArk(apiKey)` / `volcengineArk(apiKey, baseUrl)` | `OPENAI_CHAT_COMPLETIONS` | `volcengine-ark` |
| **DeepSeek / Qwen / 智谱 / Mistral** | `Providers.deepseek(...)`、`qwen(...)`、`zhipu(...)`、`mistral(...)` | `OPENAI_CHAT_COMPLETIONS` | `deepseek` / `qwen` / `zhipu` / `mistral` |
| **OpenRouter / Ollama / LiteLLM** | `Providers.openRouter(...)`、`ollama(...)`、`litellm(baseUrl, apiKey)` | `OPENAI_CHAT_COMPLETIONS` | `openrouter` / `ollama` / `litellm` |

::: warning `Providers.litellm` 参数顺序提示
便捷方法 `Providers.litellm(baseUrl, apiKey)` 的参数顺序为 `(baseUrl, apiKey)`，与 `openai(apiKey, baseUrl)` 相反。在多租户 BYOK 场景下，建议显式使用 `ProviderConfig.builder("litellm", baseUrl).apiKey(apiKey).build()` 避免参数传反。
:::

## 动态企业鉴权 SPI：`RequestAuth`

企业级云网关（如 Azure Entra ID、GCP ADC、公司内部 STS / HMAC 签名代理）通常采用短期动态 Token 而非静态 API Key。`RequestAuth` 会在每次 HTTP 尝试（含重试）序列化完请求体之后、发出网络请求之前被调用，零云 SDK 耦合：

```java
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.ai.transport.RequestAuth;

// 1. Azure OpenAI v1 Responses API + Entra ID 动态 Bearer Token
LlmProvider azureProvider = Providers.azureOpenAiResponses(
        "https://my-resource.openai.azure.com",
        RequestAuth.bearer(() -> myTokenCache.getFreshAccessToken())
);

// 2. GCP Vertex AI Gemini + ADC 动态 Token
LlmProvider vertexProvider = Providers.vertexAiGemini(
        "my-gcp-project",
        "us-central1",
        RequestAuth.bearer(() -> googleCredentials.refreshAccessToken().getTokenValue())
);

// 3. 自定义 HMAC 请求体签名网关（读取 uri、method 与只读 UTF-8 请求体字节）
RequestAuth hmacAuth = ctx -> Map.of(
        "X-Signature", computeHmacSha256(ctx.method(), ctx.uri(), ctx.body())
);
```

`RequestAuth.bearer(...)` 与 `RequestAuth.header(...)` 均遵循 Fail-Closed：若 supplier 返回 `null` 或空白字符串，会立即抛出 `AuthException`（HTTP `401` 语义），不会发出无效请求。

::: warning 保持 `RequestAuth` 轻量且虚拟线程安全
`RequestAuth` 会在每次出站 LLM 调用及重试时执行。请将 Token 缓存在内存中，并使用 `ReentrantLock` 异步刷新（切勿在网络刷新时持有 `synchronized` 锁），也不要打印原始密钥（`RequestContext.toString()` 会自动省略载荷与密钥）。
:::

## 多模态输入：`DocumentBlock` 与图片

使用 `ContentBlock.DocumentBlock` 与 `ContentBlock.ImageBlock` 可在 OpenAI Responses、Anthropic Messages 与 Google Gemini / Vertex AI 之间无缝传输 PDF、纯文本、CSV、HTML 与图片：

```java
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;

import java.util.List;
import java.util.Map;

Message.UserMessage userMsg = new Message.UserMessage(
        List.of(
                new ContentBlock.TextBlock("请提取这份 SLA 合同中的违约金条款。"),
                ContentBlock.DocumentBlock.fromBase64("application/pdf", "enterprise-sla.pdf", pdfBase64),
                // 也支持远程 URL 或厂商 File API ID：
                // ContentBlock.DocumentBlock.fromUrl("application/pdf", "sla.pdf", "https://..."),
                // ContentBlock.DocumentBlock.fromFileId("file-abc123")
                ContentBlock.ImageBlock.fromUrl("https://cdn.example.com/architecture.png")
        ),
        Map.of()
);
```

`DocumentBlock` 强制校验三选一数据来源（`base64Data`、`url` 或 `fileId`）；使用 `base64Data` 时必须显式提供 `mediaType`（例如 `application/pdf`），由网关自动翻译为各厂商原生格式。

## 服务端内置工具：`ServerTool`

部分模型在服务端原生提供联网搜索、沙箱代码执行或 URL 上下文解析能力。可通过 `ChatRequest` 或 `AgentRuntime.Builder#serverTool(...)` 声明 `ServerTool`：

```java
import dev.openhusky.ai.model.ServerTool;

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .serverTool(ServerTool.webSearch())       // OpenAI Responses、Anthropic、Gemini
        .serverTool(ServerTool.codeExecution())   // OpenAI Responses、Anthropic、Gemini
        .serverTool(ServerTool.urlContext())      // Gemini URL Context
        // 如需透传厂商专属字段，可使用 ServerTool.raw(customJsonNode)
        .build();
```

## Prompt 缓存策略（`CacheRetention`）与用量拆分

支持缓存的协议（如 Anthropic `cache_control` 断点与 OpenAI `prompt_cache_key`）会自动遵循 `ChatRequest.cacheRetention(...)`（`CacheRetention.NONE`、默认 `SHORT`、`LONG`）与 `ChatRequest.cacheKey(...)`。

OpenHusky 在内核层配合保持稳定前缀——静态 `@Tool` 声明始终位于动态工具之前，`MemoryToolkit` 按需召回记忆而不破坏 System Prompt 缓存——同时 `TokenUsage` 分别记录 `inputTokens()`、`cacheReadTokens()`、`cacheWriteTokens()` 与 `outputTokens()` 以便精确计费。

## 外置化模型目录：`ModelCatalog`

`ModelCatalog.defaults()` 从 `META-INF/openhusky/models.json` 加载模型能力与费率规格（上下文窗口、最大输出 Token、推理能力、缓存费率与输入/输出单价），并支持：

- **网关前缀与日期快照自动归一化**：自动剥离 `openrouter/`、`openai/`、`vertex_ai/`、`publishers/google/models/`、`us.`、`global.` 等网关前缀，`:free` / `:thinking` / `:online` 路由后缀以及 `-20250514` / `-latest` 快照后缀。
- **外部 JSON 合并覆盖**：无需重新编译即可注入私有部署模型或自定义定价：

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.model.ModelSpec;

ModelCatalog catalog = ModelCatalog.defaults()
        .mergeFromJson(Path.of("/etc/openhusky/custom-models.json"));

ModelSpec spec = catalog.find("gpt-4.1")
        .orElseGet(() -> ModelSpec.custom("internal-llama-70b", 128_000, 8_192));
```

## 容错与拦截链：`LlmClient`、`RetryInterceptor` 与 `FallbackProvider`

通过 `LlmClient.of(provider)` 串联责任链拦截器——如 `RetryInterceptor`（仅针对可重试的 HTTP `429`/`5xx` 执行带 Jitter 的指数退避，对 `AuthException` / `InvalidRequestException` / `ContextOverflowException` 立即失败）与 `CostTrackerInterceptor`——并组合 `FallbackProvider` 实现多路故障转移与冷却期保护：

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
        Duration.ofSeconds(60), // 故障路由冷却期
        Clock.systemUTC()
);

CostTrackerInterceptor costTracker = new CostTrackerInterceptor(
        catalog,
        record -> System.out.println("本次调用成本 USD: " + record.cost().totalCostUsd())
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

## 传输超时与代理支持

`ProviderConfig` 内置四级超时控制防止 SSE 半开连接永久挂死，并通过 `EnvProxySelector` 自动遵循标准 `HTTP_PROXY` / `HTTPS_PROXY` / `NO_PROXY` 环境变量：

| 参数 | 默认值 | 含义 |
| --- | --- | --- |
| `connectTimeout` | `30s` | TCP / TLS 建连超时 |
| `readTimeout` | `120s` | 首字节响应头（TTFB）等待超时 |
| `streamIdleTimeout` | `60s` | HTTP `200` 之后相邻 SSE chunk 之间的最大空闲间隔（`Duration.ZERO` 关闭） |
| `streamTotalTimeout` | `10m` | 单次流式调用的总墙钟上限（`Duration.ZERO` 关闭） |

::: tip Spring Boot 多模型 YAML 装配
在 Spring Boot 中可以直接通过 `openhusky.providers.*`、`openhusky.models.*` 与 `fallback.routes` 在 `application.yml` 中声明多路故障转移。详见 [Spring Boot 集成手册](/zh/manual/spring-boot-integration)。
:::

## 下一步

- [工具与动态挂载](/zh/guide/tools-and-structured-output) — 构建强类型 `@Tool`、动态 `ToolProvider`、及早并行执行与持久幂等键。
- [OTel 链路与指标](/zh/integrations/otel) — 自动采集 TTFT、Token/缓存命中、重试次数与供应商耗时。
- [核心、模型与持久执行 API](/zh/reference/api-core) — 查阅 `ChatRequest`、`StreamEvent`、`TokenUsage` 与异常体系详情。
