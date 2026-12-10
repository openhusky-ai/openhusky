# 模型与云网关

`openhusky-ai` 是独立的底层模型网关模块，零框架依赖，提供统一的流式 `LlmProvider` 协议、企业级云网关适配、动态请求鉴权、多模态文档输入、服务端内置工具以及外置化模型目录。

你可以将 `openhusky-ai` 与 `openhusky-core` 配合使用，也可以在只需要纯 LLM 调用的项目中单独引入。

## 支持的模型与云网关

`Providers` 工厂类内置覆盖主流原厂协议、云企业网关与国内模型平台：

| 类别 | 工厂方法 | 底层协议 | Spring Boot `type` |
| :--- | :--- | :--- | :--- |
| **OpenAI Chat** | `Providers.openai(apiKey)` | Chat Completions | `openai` |
| **OpenAI Responses** | `Providers.openaiResponses(apiKey)` | Responses API | `openai-responses` |
| **Anthropic** | `Providers.anthropic(apiKey)` | Messages API | `anthropic` |
| **Google Gemini** | `Providers.gemini(apiKey)` | Gemini API | `gemini` |
| **Azure OpenAI (v1)** | `Providers.azureOpenAi(endpoint, auth)` / `azureOpenAiResponses(...)` | Chat / Responses | `azure-openai` / `azure-openai-responses` |
| **Azure OpenAI (Legacy)** | `Providers.azureOpenAiLegacy(endpoint, deployment, apiVersion, auth)` | Chat Completions | `azure-openai`（配 `deployment` + `api-version`） |
| **GCP Vertex AI Gemini** | `Providers.vertexAiGemini(project, location, auth)` / `vertexAiGeminiExpress(apiKey)` | Vertex Gemini API | `vertex-ai` / `vertex-ai-express` |
| **火山方舟 Ark** | `Providers.volcengineArk(apiKey)` | OpenAI 兼容 + `OpenAiCompat.volcengineArk()` | `volcengine-ark` |
| **国内与开源兼容** | `deepseek`、`qwen`、`zhipu`、`mistral`、`openRouter`、`ollama`、`litellm` | OpenAI 兼容（自动匹配 `OpenAiCompat`） | 对应小写名称 |

::: warning `Providers.litellm` 参数顺序提示
历史便捷方法 `Providers.litellm(baseUrl, apiKey)` 参数顺序为 `(baseUrl, apiKey)`，与其他工厂 `(apiKey, baseUrl)` 相反。在多租户 BYOK 场景中，建议直接使用 `ProviderConfig.builder("litellm", baseUrl).apiKey(apiKey).build()` 以避免传反。
:::

## 动态鉴权 SPI：`RequestAuth`

企业级云网关（如 Azure Entra ID、GCP ADC、公司内部 STS / HMAC 签名网关）通常使用短期动态 Token 而非静态 API Key。`RequestAuth` 在每次 HTTP 尝试（含重试）序列化完请求体之后、发出请求之前调用，天然支持虚拟线程且不绑定任何云 SDK：

```java
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.ai.transport.RequestAuth;

// 1. Azure OpenAI + Entra ID 动态 Bearer Token
LlmProvider azure = Providers.azureOpenAi(
        "https://my-resource.openai.azure.com",
        RequestAuth.bearer(() -> azureTokenCredential.getTokenSync(scope).getToken())
);

// 2. GCP Vertex AI Gemini + ADC 动态 Token
LlmProvider vertex = Providers.vertexAiGemini(
        "my-gcp-project",
        "us-central1",
        RequestAuth.bearer(() -> googleCredentials.refreshAccessToken().getTokenValue())
);

// 3. 火山方舟 Ark
LlmProvider ark = Providers.volcengineArk(System.getenv("ARK_API_KEY"));

// 4. 零额外鉴权头（适用于 mTLS 或 Sidecar 代理）
RequestAuth mtls = RequestAuth.none();
```

`RequestAuth.bearer(...)` 与 `RequestAuth.header(...)` 均遵循 Fail-Closed：如果 supplier 返回 `null` 或空白字符串，会立即抛出 `AuthException`（HTTP 401 语义），不会发出无效请求。对于需要请求体哈希签名的内部网关，可实现函数式接口 `RequestAuth` 读取 `RequestContext.body()`（只读 UTF-8 字节数组）与 `RequestContext.uri()`。

## 多模态输入：`DocumentBlock`（PDF 与文档）

除了文本（`TextBlock`）与图片（`ImageBlock`），`ContentBlock.DocumentBlock` 原生支持向 OpenAI Responses、Anthropic Messages 与 Google Gemini / Vertex AI 发送 PDF 等文档内容：

```java
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

String pdfBase64 = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of("invoice.pdf")));

Message.UserMessage message = Message.UserMessage.of(List.of(
        new ContentBlock.TextBlock("请提取这份发票的金额、税号和开票日期。"),
        ContentBlock.DocumentBlock.fromBase64("application/pdf", "invoice.pdf", pdfBase64)
));
```

`DocumentBlock` 强制校验三选一数据来源（`base64Data`、`url` 或 `fileId`）；使用 `base64Data` 时必须显式指定 `mediaType`（如 `application/pdf`）。

## 服务端内置工具：`ServerTool`

部分模型原生提供服务端执行的联网搜索、代码执行或 URL 解析能力。通过 `ServerTool` 可在 `ChatRequest` 中声明服务端内置工具，并与本地客户端 `ToolSpec` 安全共存：

```java
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ServerTool;

ChatRequest request = ChatRequest.builder(model)
        .message(Message.UserMessage.of("查询最新的 JDK LTS 发布节奏"))
        .serverTool(ServerTool.webSearch())       // 联网搜索
        .serverTool(ServerTool.codeExecution())   // 服务端代码执行
        .serverTool(ServerTool.urlContext())      // URL 上下文读取
        // 如需厂商特有参数，可通过 ServerTool.raw(objectNode) 透传原始 JSON 对象
        .build();
```

## 外置化模型目录：`ModelCatalog`

`ModelCatalog` 维护模型的上下文窗口、最大输出 Token、能力标记与费率元数据。默认内置资源位于 `META-INF/openhusky/models.json`，同时支持：

- **三层网关与快照归一化匹配**：自动剥离网关前缀（如 `openrouter/`、`openai/`、`vertex_ai/`、`publishers/google/models/`、`us.`、`global.`）、路由后缀（如 `:free`、`:thinking`、`:online`）以及日期快照后缀（如 `-2025-04-14`、`-20250514`、`-latest`），无需为每个网关别名重复登记。
- **JSON 外置化覆盖**：支持在运行期从本地文件或 JSON 字符串叠加私有模型定价与企业自定义部署名，无需升级 SDK 版本。

```java
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.model.ModelSpec;

// 自动匹配前缀与快照版本
ModelSpec spec = ModelCatalog.defaults().require("openrouter/anthropic/claude-sonnet-4-20250514");

// 叠加团队自定义模型目录 JSON（原地合并或使用 fromJson 创建独立目录）
ModelCatalog customCatalog = ModelCatalog.defaults()
        .mergeFromJson("""
        {
          "models": [
            {
              "id": "ep-202601-prod",
              "provider": "volcengine-ark",
              "protocol": "OPENAI_CHAT_COMPLETIONS",
              "contextWindow": 128000,
              "maxOutputTokens": 8192
            }
          ]
        }
        """);
```

## 容错：重试拦截器与多路故障转移

`LlmClient` 在底层 `LlmProvider` 外层提供责任链拦截器与多路容错组合：

- **`RetryInterceptor`**：仅对可重试错误（HTTP `429`、`5xx`、连接超时、流式空闲中断）进行指数退避 + Jitter 重试；对 `AuthException`（401/403）、`InvalidRequestException`（400）与 `ContextOverflowException` 立即失败，不浪费重试配额。
- **`FallbackProvider`**：按优先级配置多条 `(provider, modelSpec)` 路由。当主路由触发限流或不可用时自动切换至备用模型或备用云区，并对故障路由施加冷却期（Cooldown），避免雪崩重试。
- **`CostTrackerInterceptor`**：在拦截器链上实时汇总 Token 用量与美元成本明细（`CostBreakdown`）。

```java
import dev.openhusky.ai.gateway.FallbackProvider;
import dev.openhusky.ai.gateway.RetryInterceptor;
import dev.openhusky.ai.provider.LlmClient;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

FallbackProvider resilientProvider = new FallbackProvider(
        List.of(
                new FallbackProvider.Route(
                        ModelCatalog.defaults().require("gpt-4.1"),
                        Providers.openai(openAiKey)),
                new FallbackProvider.Route(
                        ModelCatalog.defaults().require("claude-sonnet-4-20250514"),
                        Providers.anthropic(anthropicKey))
        ),
        Duration.ofSeconds(60),
        Clock.systemUTC()
);

LlmClient client = LlmClient.of(resilientProvider)
        .withInterceptor(RetryInterceptor.defaults());
```

## 传输超时与代理

`ProviderConfig` 内置四级超时控制，防止流式请求在半开连接中永久挂死：

| 参数 | 默认值 | 含义 |
| :--- | :--- | :--- |
| `connectTimeout` | `30s` | TCP / TLS 建连超时 |
| `readTimeout` | `120s` | 首字节响应头（TTFB）等待超时 |
| `streamIdleTimeout` | `60s` | HTTP 200 之后相邻两个 SSE chunk 之间的最大空闲间隔（`Duration.ZERO` 关闭） |
| `streamTotalTimeout` | `10m` | 单次流式调用的总墙钟上限（`Duration.ZERO` 关闭） |

同时内置 `EnvProxySelector`，自动遵循标准 `HTTP_PROXY` / `HTTPS_PROXY` / `NO_PROXY` 环境变量。

## 下一步

- [工具与动态挂载](/zh/guide/tools-and-structured-output) — 构建声明式工具、按上下文动态挂载与 0-RTT 展示工具
- [安全护栏与治理](/zh/guide/security-and-multi-tenant) — 在模型调用前后配置输入/输出护栏与租户配额
- [Spring Boot 配置参考](/zh/reference/configuration) — 查看 `openhusky.providers.*` 与 `openhusky.models.*` 完整配置表
