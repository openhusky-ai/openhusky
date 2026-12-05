# 模型网关 (`openhusky-ai`)

`openhusky-ai` 是基于标准 JDK 17+ `java.net.http.HttpClient` 与线性流式 `SseReader` 实现的多厂商大模型协议与弹性网关层，不依赖任何第三方 HTTP SDK、Spring 或 Reactor。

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

*（引入 `openhusky-core` 或 `openhusky-spring-boot-starter` 时会自动传递依赖本模块。）*

---

## 4 种原生流式线协议矩阵

`openhusky-ai` 将各大厂商模型抽象为 4 种原生线协议实现（通过 `ModelSpec.Protocol` 标识）：

| 驱动实现类 | `ModelSpec.Protocol` | 默认端点与路径 | 鉴权请求头 | 思考 / 推理支持 | 缓存、多模态与结构化输出 |
|---|---|---|---|---|---|
| `OpenAiChatCompletionsProvider` | `OPENAI_CHAT_COMPLETIONS` / `LITELLM_PROXY` | `/v1/chat/completions`（Zhipu 默认 `/chat/completions`） | `Authorization: Bearer <key>` | 由 `OpenAiCompat.ThinkingFormat` 驱动（`reasoning_effort` / `enable_thinking` / `thinking` / `reasoning`） | 支持 `stream_options.include_usage`、`prompt_cache_key`、流式中途 `StreamEvent.ToolCallEnd`、图像多模态与 `response_format` |
| `OpenAiResponsesProvider` | `OPENAI_RESPONSES` | `/v1/responses` | `Authorization: Bearer <key>` | 原生 `reasoning.effort` 与加密 `encrypted_content` 往返保真 | 支持 `prompt_cache_key`、图像输入与 `text.format` 严格 JSON Schema |
| `AnthropicMessagesProvider` | `ANTHROPIC_MESSAGES` | `/v1/messages` | `x-api-key: <key>` + `anthropic-version` | 原生扩展 `thinking` 块与加密 `signature` 保真回传（含 `redacted` 思考块） | 自动注入 `cache_control: ephemeral` 缓存断点、支持多模态工具结果与结构化输出 |
| `GoogleGeminiProvider` | `GOOGLE_GEMINI` | `:streamGenerateContent?alt=sse` / `:generateContent` | `x-goog-api-key: <key>` | 支持 Gemini 2.5 `thinkingBudget` 与 Gemini 3/4 `thinkingLevel`，完整保留 `thoughtSignature` | 支持多模态内容、工具调用与 `responseSchema` |

---

## `Providers` 工厂与 `ProviderConfig` 配置体系

### `Providers` 静态工厂方法速查

所有方法位于 `dev.openhusky.ai.transport.Providers`：

| 工厂方法 | 默认 `BaseUrl` | 协议实现 | 适用厂商 / 网关 |
|---|---|---|---|
| `Providers.openai(apiKey [, baseUrl])` | `https://api.openai.com` | `OpenAiChatCompletionsProvider` | OpenAI Chat Completions 及兼容服务 |
| `Providers.openaiResponses(apiKey [, baseUrl])` | `https://api.openai.com` | `OpenAiResponsesProvider` | OpenAI Responses API（GPT-4.1 / GPT-5 / o3 / o4-mini） |
| `Providers.anthropic(apiKey [, baseUrl])` | `https://api.anthropic.com` | `AnthropicMessagesProvider` | Anthropic Claude Messages API |
| `Providers.gemini(apiKey [, baseUrl])` | `GoogleGeminiProvider.DEFAULT_BASE_URL` | `GoogleGeminiProvider` | Google Gemini Developer API |
| `Providers.deepseek(apiKey [, baseUrl])` | `https://api.deepseek.com` | `OpenAiChatCompletionsProvider` | DeepSeek API |
| `Providers.qwen(apiKey [, baseUrl])` | `https://dashscope.aliyuncs.com/compatible-mode` | `OpenAiChatCompletionsProvider` | 阿里云百炼 / 通义千问 DashScope（自动应用 `OpenAiCompat.qwen()`） |
| `Providers.zhipu(apiKey [, baseUrl])` | `https://open.bigmodel.cn/api/paas/v4` | `OpenAiChatCompletionsProvider` | 智谱 GLM（自动应用 `OpenAiCompat.zhipu()`） |
| `Providers.mistral(apiKey [, baseUrl])` | `https://api.mistral.ai` | `OpenAiChatCompletionsProvider` | Mistral API（自动应用 `OpenAiCompat.mistral()`） |
| `Providers.openRouter(apiKey [, baseUrl])` | `https://openrouter.ai/api` | `OpenAiChatCompletionsProvider` | OpenRouter 聚合网关 |
| `Providers.ollama([baseUrl])` | `http://localhost:11434` | `OpenAiChatCompletionsProvider` | 本地 Ollama（默认 `apiKey="ollama"`） |
| `Providers.litellm(baseUrl, apiKey [, defaultHeaders])` | 必填自定义地址 | `OpenAiChatCompletionsProvider` | LiteLLM Proxy 统一代理网关 |
| `Providers.forConfig(protocol, config)` | 取决于 `ProviderConfig` | 按 `ModelSpec.Protocol` 路由 | 编程式多协议动态构造 |

### `ProviderConfig.Builder` 参数

`ProviderConfig` 是不可变连接配置对象，进程内共享静态 `ObjectMapper`（`ProviderConfig.sharedObjectMapper()`）与按超时时间复用的 `HttpClient` 连接池：

| Builder 方法 | 默认值 | 说明 |
|---|---|---|
| `apiKey(String)` | `""` | 厂商 API 密钥。 |
| `endpointPath(String)` | `""`（由驱动决定） | 覆盖默认 API 相对路径（如 `"/chat/completions"`）。 |
| `connectTimeout(Duration)` | `Duration.ofSeconds(30)` | TCP / TLS 连接超时时间。 |
| `readTimeout(Duration)` | `Duration.ofMinutes(5)` | 单次 HTTP 请求与 SSE 流读取超时。 |
| `defaultHeaders(Map<String, String>)` | `Map.of()` | 附加到每次请求的自定义 HTTP 头（如网关鉴权头、组织 ID）。 |
| `includeStreamUsage(boolean)` | `true` | 流式请求是否附带 `stream_options.include_usage`。 |
| `httpClient(HttpClient)` | 共享默认池（挂载 `EnvProxySelector`） | 传入业务方托管的 `HttpClient` 实例。 |
| `openAiCompat(OpenAiCompat)` | `null`（自动检测） | 显式覆盖 OpenAI 兼容方言描述符。 |

---

## `OpenAiCompat` 兼容方言矩阵

对于 OpenAI Chat Completions 生态中的各类网关与国产模型，`OpenAiCompat` 将差异抽象为不可变描述符（当未显式指定时，`OpenAiCompat.autoDetect(providerId, baseUrl)` 会按厂商标识与 URL 自动识别）：

| 预设方法 | `MaxTokensField` | `ThinkingFormat` | `supportsDeveloperRole` | `supportsPromptCacheKey` | `requiresToolResultName` | `requiresThinkingReplayOnToolTurn` | `StructuredOutputMode` |
|---|---|---|---|---|---|---|---|
| `OpenAiCompat.openai()` | `MAX_COMPLETION_TOKENS` | `OPENAI_REASONING_EFFORT` | `true` | `true` | `false` | `false` | `JSON_SCHEMA` |
| `OpenAiCompat.deepseek()` | `MAX_TOKENS` | `DEEPSEEK_REASONING` | `false` | `true` | `false` | `true` | `JSON_OBJECT_ONLY` |
| `OpenAiCompat.qwen()` | `MAX_TOKENS` | `QWEN_ENABLE_THINKING` | `false` | `false` | `false` | `false` | `JSON_SCHEMA` |
| `OpenAiCompat.zhipu()` | `MAX_TOKENS` | `ZHIPU_THINKING` | `false` | `false` | `false` | `false` | `JSON_OBJECT_ONLY` |
| `OpenAiCompat.mistral()` | `MAX_TOKENS` | `NONE` | `false` | `false` | `true` | `false` | `JSON_SCHEMA` |
| `OpenAiCompat.ollama()` | `MAX_TOKENS` | `OPENAI_REASONING_EFFORT` | `false` | `false` | `false` | `false` | `JSON_SCHEMA` |
| `OpenAiCompat.vllm()` | `MAX_TOKENS` | `OPENAI_REASONING_EFFORT` | `false` | `false` | `false` | `false` | `JSON_SCHEMA` |
| `OpenAiCompat.litellm()` | `MAX_COMPLETION_TOKENS` | `OPENAI_REASONING_EFFORT` | `false` | `true` | `false` | `false` | `JSON_SCHEMA` |

---

## `ModelCatalog` 与自定义模型（`ModelSpec.custom`）

`ModelCatalog.defaults()` 预置了 OpenAI（`gpt-4o`、`gpt-4o-mini`、`gpt-4.1`、`gpt-4.1-mini`、`gpt-5`、`gpt-5-mini`、`o3`、`o4-mini`）、Anthropic（`claude-sonnet-4-20250514`、`claude-opus-4-20250514`、`claude-3-7-sonnet-20250219`、`claude-3-5-sonnet-20241022`、`claude-3-5-haiku-20241022`、`claude-haiku-4-5-20251001`、`claude-sonnet-4-5-20250929`）、DeepSeek（`deepseek-chat`、`deepseek-reasoner`）与 Google Gemini（`gemini-2.5-pro`、`gemini-2.5-flash`）的上下文窗口、能力标记与定价元数据。

针对私有化部署的 vLLM、Ollama 或微调模型，可通过 `ModelSpec.custom(id, contextWindow, maxOutputTokens)` 快速构造规格，或向目录注册完整定价：

```java
ModelCatalog catalog = ModelCatalog.defaults();
ModelSpec localModel = ModelSpec.custom("qwen2.5-coder:32b", 131_072, 8_192);
catalog.register(new ModelSpec(
        "my-finetuned-model",
        "vllm",
        ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
        65_536,
        8_192,
        new ModelSpec.Capabilities(true, false, false, false),
        new ModelSpec.Pricing(0.50, 1.50, 0.0, 0.0)
));
```

---

## 弹性网关中间件（`LlmClient`）

通过 `LlmClient` 包装底层 `LlmProvider`，可叠加重试、故障转移与成本统计拦截器：

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.gateway.CostTrackerInterceptor;
import dev.openhusky.ai.gateway.FallbackProvider;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.Providers;

import java.time.Duration;
import java.util.List;

ModelCatalog catalog = ModelCatalog.defaults();
ModelSpec primary = catalog.require("deepseek-chat");
ModelSpec backup = catalog.require("claude-sonnet-4-5-20250929");

LlmProvider router = new FallbackProvider(
        List.of(
                new FallbackProvider.Route(primary, Providers.deepseek(System.getenv("DEEPSEEK_API_KEY"))),
                new FallbackProvider.Route(backup, Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
        ),
        Duration.ofSeconds(60),
        null
);

CostTrackerInterceptor costTracker = new CostTrackerInterceptor(catalog, record ->
        System.out.printf("计费模型=%s 花费=$%.6f%n", record.model().id(), record.cost().totalUsd()));

LlmClient client = LlmClient.of(router)
        .withInterceptor(costTracker)
        .withInterceptor(RetryInterceptor.builder()
                .maxRetries(3)
                .initialBackoff(Duration.ofMillis(500))
                .maxBackoff(Duration.ofSeconds(30))
                .jitterFactor(0.25)
                .retryOnEmptyResponse(true)
                .build());

ChatRequest req = ChatRequest.builder(primary)
        .systemPrompt("你是一位专注分布式系统的 Java 架构师。")
        .messages(List.of(Message.UserMessage.of("简述虚拟线程对阻塞 I/O 的调度收益。")))
        .reasoningEffort(ReasoningEffort.HIGH)
        .build();

ChatResponse resp = client.stream(req, AbortSignal.none(), event -> {
    if (event instanceof StreamEvent.TextDelta td) {
        System.out.print(td.delta());
    }
});
```

### 核心弹性组件行为说明与连通性探针

1. **`LlmClient.ping(model)` / `ping(model, timeout)`**：
   - 非抛出异常的 BYOK 凭证与连通性探针（默认硬超时 `15s`）：发送最小化请求（`"Reply OK"`、`maxOutputTokens(16)`、`ReasoningEffort.NONE`），通过 `AbortSignal` 强超时控制，返回 `PingResult(ok, latencyMs, modelId, replyPreview, error)`，并对报错中的 `Bearer ...` / `sk-...` 密钥自动脱敏。
   - 配合 `ProviderConfig` 的 `http(s)://` 校验与智能路径归一化（自动识别 `/v1`、`/v4`、`/v1beta` 版本前缀与完整终端路径 `/chat/completions`、`:streamGenerateContent` 等；`Providers.litellm(baseUrl, apiKey)` 参数顺序与其它工厂相反，BYOK 场景推荐直接使用 `ProviderConfig.builder(providerId, baseUrl).apiKey(apiKey).build()`）。
2. **`RetryInterceptor`**：
   - 仅对 `RateLimitException`（HTTP 429）与 `TransientLlmException`（HTTP 408 / 425 / 5xx / 529 或网络瞬态错误）执行重试；对 `AuthException`、`ContextOverflowException`、`InvalidRequestException` 及 `AbortSignal.AbortedException` 立即透传。
   - 当响应包含 `Retry-After`（或 `retry-after-ms`）时优先按服务端指令退避（上限为 `maxBackoff`），否则按指数退避叠加 `jitterFactor`（默认 `0.25`）随机抖动。
   - 支持 **半途输出保护**（默认 `retryAfterPartialOutput = false`）：一旦下游已向上层吐出 `TextDelta`、`ToolCallStart` 或 `ToolCallDelta`，绝不静默重放请求。
   - 退避等待通过 `CountDownLatch` 绑定 `AbortSignal.onAbort`，用户取消时可毫秒级唤醒退出，且重试前广播 `StreamEvent.RetryScheduled`（在 `AgentLoop` 中映射为 `AgentEvent.ModelRetryScheduled`）。
2. **`FallbackProvider`**：
   - 按路由顺序尝试候选模型，并将 `ChatRequest.withModel(route.model())` 自动替换为目标路由的模型规格。
   - 仅对 `RateLimitException`、`TransientLlmException` 与 `AuthException` 触发路由冷却（默认 `DEFAULT_COOLDOWN = 60s`）并切换至下一健康路由；绝不对 `ContextOverflowException`、`InvalidRequestException` 或 `AbortSignal.AbortedException` 降级切换，且同样强制执行半途输出保护。
   - 当全部路由均处于冷却窗口内时，按冷却到期时间最早的顺序进行降级尝试，避免服务彻底不可用。
3. **`CostTrackerInterceptor`**：
   - 基于无锁 `AtomicReference` 与 `LongAdder` 累计全量 `CostBreakdown`（精准计入 `input`、`output`、`cacheRead` 与 `cacheWrite` 四项费率）与 `TokenUsage`，并支持按调用触发回调。

---

## 跨模型消息归一化（`MessageTransformer`）

在单一会话中途切换不同模型或通过 `FallbackProvider` 自动切换协议时，历史消息中可能包含特定厂商的加密字段或不兼容的调用标识。`MessageTransformer.transform(messages, targetModel)` 执行两阶段归一化处理：

- **同模型保真**：当来源与目标的 `(provider, model, protocol)` 一致时，完整保留 `ThinkingBlock`（含 Anthropic 加密 `signature`）与 Gemini `thoughtSignature`。
- **跨厂商安全剥离与重映射**：跨厂商切换时自动剥离不兼容的思考签名与错误/中止状态的半成品 `AssistantMessage`；按目标协议规范确定性重写 `toolCallId`（例如 Anthropic 限制 `^[a-zA-Z0-9_-]{1,64}$`，OpenAI Chat Completions 限制 40 字符并清理管道符 `|`，OpenAI Responses 保持 `call|fc_...` 格式），并同步重映射对应的 `ToolResultBlock`。
- **孤立调用修复**：Pass 2 为未匹配到结果的悬空 `ToolCallBlock` 自动合成错误结果并保持 `SystemMessage` 时序正确，避免目标接口返回 HTTP 400。

---

## 溢出检测、错误分类与环境代理

- **`ContextOverflowDetector`**：覆盖 20+ 种主流厂商（OpenAI、Anthropic、DeepSeek、LiteLLM、OpenRouter、vLLM、Google、Bedrock、Groq、Ollama、DashScope 等）的显式上下文溢出报错模式，并通过 `NON_OVERFLOW_PATTERNS` 排除限流文案误判；同时支持静默溢出（`input + cacheRead > contextWindow`）与零输出截断检测。
- **`HttpErrorClassifier`**：将 HTTP 状态码、响应体与 `retry-after-ms` / `Retry-After` 头（含秒数、RFC-1123 与 ISO 时间格式）精准分类为强类型 `LlmException` 子类（详见[测试、异常体系与故障排查](/zh/manual/testing-and-troubleshooting)）。
- **`EnvProxySelector`**：`ProviderConfig` 默认连接池与 `StreamableHttpMcpTransport` 均内置该代理选择器，自动解析 `HTTPS_PROXY`、`HTTP_PROXY`、`ALL_PROXY` 与 `NO_PROXY`（支持域名后缀、端口与 `*` 通配），对 `localhost`、`127.0.0.1`、`::1` 始终直连绕过代理，遇到不支持的协议（如 SOCKS）时安全降级为直连。
- **`AbortSignal.abortedAt()`**：记录首次触发取消的精确 `Instant`（`Optional<Instant>`），为 RFC-016 三阶段取消耗时（`CancelTiming`）提供精准起点。
