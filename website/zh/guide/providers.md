# 模型网关 (`openhusky-ai`)

`openhusky-ai` 是纯 Java 21 打造的统一大模型协议与轻量级网关库——直接基于 `java.net.http.HttpClient` 与线性流式 `SseReader` 实现，零 Spring、零 Reactor、零第三方 HTTP SDK。

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-ai</artifactId>
    <version>0.3.0</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-ai:0.3.0")
```

:::

*（引入 `openhusky-core` 时会自动传递依赖本模块。）*

## 4 种原生流式底层协议

通过 `Providers` 工厂一行代码即可构建任意厂商驱动：

| 协议驱动 | 工厂方法 | 核心能力 |
|---|---|---|
| `OpenAiChatCompletionsProvider` | `Providers.openai(key)`、`deepseek(key)`、`qwen(key)`、`zhipu(key)`、`mistral(key)`、`openRouter(key)`、`ollama()`、`litellm(url, key)` | 基于 `OpenAiCompat` 精细适配各家兼容网关差异、流式 Tool Call 解析与用量记账。 |
| `OpenAiResponsesProvider` | `Providers.openaiResponses(key)` | OpenAI `/v1/responses` 协议，支持 `reasoning.effort`、`prompt_cache_key` 与 `encrypted_content`。 |
| `AnthropicMessagesProvider` | `Providers.anthropic(key)` | `/v1/messages` 协议，支持扩展 `thinking` 与加密 `signature` 完整回传、自动 `cache_control: ephemeral` 缓存断点与多模态工具结果。 |
| `GoogleGeminiProvider` | `Providers.gemini(key)` | `:streamGenerateContent?alt=sse` 与 `:generateContent`（`x-goog-api-key`），支持 Gemini 2.5 `thinkingBudget`、Gemini 3/4 `thinkingLevel` 与 `thoughtSignature` 往返保真。 |

## 弹性网关中间件（`LlmClient`）

使用 `LlmClient` 包装底层 `LlmProvider`，可自由叠加重试、故障降级与成本统计拦截器：

```java
ModelCatalog catalog = ModelCatalog.defaults();
ModelSpec primary = catalog.require("deepseek-chat");
ModelSpec backup = catalog.require("claude-sonnet-4-5-20250929");

LlmProvider router = FallbackProvider.of(
        new FallbackProvider.Route(primary, Providers.deepseek(System.getenv("DEEPSEEK_API_KEY"))),
        new FallbackProvider.Route(backup, Providers.anthropic(System.getenv("ANTHROPIC_API_KEY")))
);

// 或直连 LiteLLM Proxy：
// LlmProvider litellm = Providers.litellm("https://litellm.example.com", System.getenv("LITELLM_API_KEY"));

CostTrackerInterceptor costTracker = new CostTrackerInterceptor(catalog, null);
LlmClient client = LlmClient.of(router)
        .withInterceptor(costTracker)
        .withInterceptor(RetryInterceptor.defaults());

ChatRequest req = ChatRequest.builder(primary)
        .systemPrompt("你是一位精炼的 Java 架构师。")
        .messages(List.of(Message.UserMessage.of("用两句话解释 Java 21 虚拟线程。")))
        .reasoningEffort(ReasoningEffort.HIGH)
        .build();

ChatResponse resp = client.stream(req, AbortSignal.none(), event -> {
    if (event instanceof StreamEvent.TextDelta td) {
        System.out.print(td.delta());
    }
});
```

### 内置网关鲁棒性能力

- **`RetryInterceptor`**：指数退避 + 随机抖动、自动尊重服务端 `Retry-After` 响应头，并支持 `AbortSignal` 秒级取消。
- **`FallbackProvider`**：按序路由故障转移 + 冷却窗口 + **半途输出保护**（已向调用方吐出部分 Token 后绝不静默切换路由）。
- **`CostTrackerInterceptor` + `ModelCatalog`**：精确核算美元成本，完整计入 `cacheRead` 与 `cacheWrite` Token 折扣。
- **跨模型 `MessageTransformer`**：同一模型/厂商内保留加密思考签名，跨厂商切换模型时自动剥离不兼容字段并确定性规范化 `toolCallId`。
- **`ContextOverflowDetector` 与 `HttpErrorClassifier`**：内置 20+ 种厂商上下文溢出与瞬态错误识别模式（含 `NON_OVERFLOW_PATTERNS` 与静默溢出检测），让 `openhusky-core` 能自动触发紧急压缩并重试。
- **`EnvProxySelector`**：自动识别 `HTTPS_PROXY` / `HTTP_PROXY` / `NO_PROXY` 环境变量并默认放行本地回环地址。

## 自定义与本地私有模型

针对私有化部署、微调模型或本地 vLLM / Ollama 服务，可使用 `ModelSpec.custom(...)`：

```java
ModelSpec localLlama = ModelSpec.custom("llama3.3:70b", 131_072, 8_192);
LlmClient client = LlmClient.of(Providers.ollama("http://localhost:11434"));
```
