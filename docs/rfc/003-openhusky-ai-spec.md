# RFC-003: `openhusky-ai` v0.1 详细设计方案、接口契约与测试验收标准

> **定位**：纯 Java 21 零框架 LLM 接入与轻量网关层。以 **`pi-ai`** 的协议抽象与跨厂商转换机制为主干，吸收 **`LiteLLM`** 的路由/降级/重试/成本统计网关能力，同时无缝兼容外部 LiteLLM Proxy。

---

## 1. 目标能力矩阵（v0.1 必须具备）

| 能力域 | 具体能力 | 对标来源 |
| :--- | :--- | :--- |
| **统一数据模型** | `ContentBlock`（Text / Thinking+Signature / Image / ToolCall / ToolResult）、`Message`、`ModelSpec`、`ReasoningEffort`、`CacheRetention`、`TokenUsage`（含 CacheRead/CacheWrite）、`CostBreakdown` | `pi-ai` |
| **模型目录与计费** | `ModelCatalog`（内置 OpenAI / Anthropic / DeepSeek / Gemini 主流模型窗口、最大输出、能力与定价；支持动态注册与自定义覆盖；精确美元费用计算） | `pi-ai` / `LiteLLM` |
| **标准错误分类体系** | `LlmException` 层次：`RateLimitException`（解析 `Retry-After`）、`ContextOverflowException`、`AuthException`、`TransientLlmException`、`InvalidRequestException` + 跨厂商 `ContextOverflowDetector` | `pi-ai` / `LiteLLM` |
| **跨厂商消息转换** | `MessageTransformer`：同模型保留 `ThinkingBlock(signature)`、跨厂商安全降级；`toolCallId` 字符集/长度规范化（Anthropic 严格正则 `^[a-zA-Z0-9_-]{1,64}$`、OpenAI Responses `call_xxx\|fc_xxx`）；空/中断消息清洗 | `pi-ai` |
| **三大核心 Wire 驱动** | 1. `OpenAiChatCompletionsProvider`（覆盖 OpenAI / DeepSeek / Qwen / OpenRouter / vLLM / Ollama / **LiteLLM Proxy**）<br>2. `OpenAiResponsesProvider`（新版 OpenAI `/v1/responses`）<br>3. `AnthropicMessagesProvider`（Thinking Signature 往返 + 自动 `cache_control: ephemeral` 断点 + 连续 `tool_result` 合并 + 多模态） | `pi-ai` + `OpenHuskyAgent` 实战经验 |
| **厂商快捷工厂** | `Providers` 门面：`openai(...)`、`openaiResponses(...)`、`anthropic(...)`、`deepseek(...)`、`openRouter(...)`、`ollama(...)`、`litellm(...)` | `pi-ai` / `LiteLLM` |
| **真流式取消** | `AbortSignal` 绑定底层 `HttpResponse<InputStream>`，触发 `abort()` 立即关闭流并抛出 `AbortSignal.AbortedException`，不浪费 token | `pi-ai` |
| **LiteLLM 风格网关中间件** | 1. `RetryInterceptor`（指数退避 + Jitter + `Retry-After` + 感知 `AbortSignal` + 空响应重试）<br>2. `FallbackProvider`（有序主备降级 + 429/5xx 冷却窗口摘除 + 自动替换候选 `ModelSpec`）<br>3. `CostTrackerInterceptor`（累计 & 回调每次调用精确 USD 费用与缓存节省） | `LiteLLM` |
| **架构硬约束** | 零 Spring / Reactor / LangGraph4j / 第三方 HTTP SDK（仅用 JDK 21 `java.net.http.HttpClient` + Jackson + SLF4J），受 ArchUnit 持续守卫 | `OpenHusky` |

> **v0.1 明确暂不做（留到 v0.2）**：Google Gemini 原生协议、AWS Bedrock SigV4、Embedding/Audio/TTS API、本地数据库虚拟 Key 管理。

---

## 2. 包结构规划（`dev.openhusky.ai`）

```text
dev.openhusky.ai
├── model/          # 不可变值对象与事件（ContentBlock, Message, ModelSpec, ChatRequest, ChatResponse,
│                   # StreamEvent, TokenUsage, StopReason, ReasoningEffort, CacheRetention, CostBreakdown, ToolSpec）
├── error/          # 强类型异常体系与分类器（LlmException, RateLimitException, ContextOverflowException,
│                   # AuthException, TransientLlmException, InvalidRequestException, ContextOverflowDetector, HttpErrorClassifier）
├── catalog/        # ModelCatalog SPI + DefaultModelCatalog（内置主流模型目录与费用计算）
├── transform/      # MessageTransformer SPI + DefaultMessageTransformer（跨厂商无损/降级转换）
├── provider/       # LlmProvider, LlmInterceptor, LlmClient, AbortSignal
├── transport/      # Wire 协议实现（ProviderConfig, SseReader, OpenAiChatCompletionsProvider,
│                   # OpenAiResponsesProvider, AnthropicMessagesProvider, Providers 工厂）
└── gateway/        # 网关中间件（RetryInterceptor, FallbackProvider, CostTrackerInterceptor）
```

---

## 3. 核心接口契约与行为不变量

### 3.1 `ChatRequest`（完整调用契约）
- `model`（必填 `ModelSpec`）
- `systemPrompt`（稳定系统提示词；由各协议驱动放到顶层 `system` / `instructions` / 首条 system message）
- `messages`（`List<Message>`，全量基于 `ContentBlock`）
- `tools`（`List<ToolSpec>`）
- `temperature`（可选 `Double`；注意启用 Anthropic extended thinking 时不得发送非 1.0 temperature 或按协议规则省略）
- `maxOutputTokens`（可选 `Integer`；Anthropic 未传时回退到 `model.maxOutputTokens()` 或默认 8192）
- `reasoningEffort`（`ReasoningEffort`: `NONE | MINIMAL | LOW | MEDIUM | HIGH | XHIGH`，默认 `NONE`）
- `cacheRetention`（`CacheRetention`: `NONE | SHORT | LONG`，默认 `SHORT`）
- `cacheKey`（可选 `String`，OpenAI 映射为 `prompt_cache_key`）
- `extraHeaders`（`Map<String, String>`，用于透传 LiteLLM `x-litellm-*` / 租户 trace headers）
- `extraOptions`（`Map<String, Object>`，透传扩展字段如 `metadata`、`user`、`top_p`）

### 3.2 错误分类与溢出检测契约（`error/`）
`HttpErrorClassifier.classify(providerId, statusCode, responseBody, retryAfterHeader)` 必须满足以下映射：
1. **溢出优先判断**（覆盖 HTTP 400 / 413 / 422）：若 `ContextOverflowDetector.isOverflow(statusCode, responseBody)` 命中以下任一模式，抛出 `ContextOverflowException`（`retryable = false`，由上层 `AgentLoop` 触发压缩后重试）：
   - OpenAI / DeepSeek / LiteLLM：`context_length_exceeded`、`maximum context length`、`exceeds the context window`、`too many tokens`
   - Anthropic：`prompt is too long`、`input is too long`、`request_too_large` / HTTP 413
   - vLLM / OpenRouter / 通用：`exceeds maximum input length`、`max_tokens.*exceeds`、`token limit exceeded`
2. **认证/鉴权失败**（HTTP 401 / 403）→ `AuthException`（`retryable = false`）
3. **限流**（HTTP 429）→ `RateLimitException`（`retryable = true`，自动解析整数秒或 HTTP-date 格式的 `Retry-After` 为 `Optional<Duration>`）
4. **服务端瞬态故障**（HTTP 408 / 425 / 500 / 502 / 503 / 504 / 529 Anthropic overloaded）或网络超时/连接重置 → `TransientLlmException`（`retryable = true`）
5. **其余 4xx** → `InvalidRequestException`（`retryable = false`）

### 3.3 跨厂商消息转换契约（`transform/MessageTransformer`）
`transform(List<Message> messages, Target target)` 必须满足：
1. **ThinkingBlock 处理**：
   - 若消息元数据 `providerId + modelId` 与 `target` 一致：原样保留 `ThinkingBlock(thinking, signature, redacted)`。
   - 若跨厂商/跨模型（如 Anthropic → OpenAI/DeepSeek，或无 signature 的 ThinkingBlock 发往 Anthropic）：剥离不兼容的 `ThinkingBlock`（若该 `AssistantMessage` 只剩空内容且无 `ToolCallBlock`，则不发送畸形空消息）。
2. **`toolCallId` 规范化**：
   - 当目标协议为 `ANTHROPIC_MESSAGES` 时：任何不符合 `^[a-zA-Z0-9_-]{1,64}$` 的 `toolCallId`（例如 OpenAI Responses 产生的 `call_abc|fc_xyz`）必须映射为确定性合法 ID（如 `tc_<normalized_or_hash>`），并且**同步改写后续对应的 `ToolResultBlock.toolCallId()`**，确保调用与结果 ID 100% 保持配对！
3. **连续同角色 / ToolMessage 处理**：
   - 保持消息不可变，返回全新的 `List<Message>`，绝不修改调用方传入列表。

### 3.4 三大 Wire 驱动细节契约（`transport/`）

#### (1) `OpenAiChatCompletionsProvider`
- 路径默认 `/v1/chat/completions`（通过 `ProviderConfig.endpointPath` 可定制）。
- 流式请求自动附带 `"stream": true` 与 `"stream_options": {"include_usage": true}`（可通过 config 开关关闭以兼容不支持该字段的老代理）。
- `reasoning_content` 支持：解析流式 delta 与非流式 message 中的 `reasoning_content` / `reasoning` 字段，发射 `StreamEvent.ThinkingDelta` 并归档到 `ContentBlock.ThinkingBlock`；同模型回传支持（兼容 DeepSeek Thinking 模式）。
- `ReasoningEffort != NONE` 时：支持按模型/配置输出 `reasoning_effort`。
- `ImageBlock`：支持 `url` 与 `data:<mediaType>;base64,<data>` 两种 `image_url` 编码。
- 工具调用流式拼接：按 `index` 聚合分片 `id`、`name`、`arguments`，按序发射 `ToolCallStart` → `ToolCallDelta*` → `ToolCallEnd`，并在 `ChatResponse` 返回完整 `ToolCallBlock` 列表。
- Usage 解析：兼容 `prompt_tokens_details.cached_tokens` 与 DeepSeek `prompt_cache_hit_tokens`，映射到 `TokenUsage.cacheReadTokens`。
- `AbortSignal`：通过 `signal.onAbort(...)` 注册回调，直接关闭 `InputStream`（及取消异步请求），立即中断阻塞读取并抛出 `AbortSignal.AbortedException`。

#### (2) `OpenAiResponsesProvider`
- 路径默认 `/v1/responses`。
- 请求体：`model`、`instructions`（来自 `systemPrompt`）、`input` 数组（User 消息映射为 `input_text`/`input_image`，Assistant 文本为 `output_text`，ToolCall 为 `function_call`，ToolResult 为 `function_call_output`）、`tools`（扁平 `type: "function", name, description, parameters`）、`reasoning: {"effort": ...}`（当 `ReasoningEffort != NONE`）、`prompt_cache_key`（当 `cacheKey != null`）。
- SSE 事件解析：
  - `response.output_text.delta` → `StreamEvent.TextDelta`
  - `response.reasoning_summary_text.delta` / `response.reasoning_text.delta` → `StreamEvent.ThinkingDelta`
  - `response.output_item.added` (`type == "function_call"`) → `StreamEvent.ToolCallStart`
  - `response.function_call_arguments.delta` → `StreamEvent.ToolCallDelta`
  - `response.output_item.done` (`type == "function_call"`) → `StreamEvent.ToolCallEnd`
  - `response.completed` → 提取完整 `usage`（含 `input_tokens_details.cached_tokens`）与 `status`/`stopReason`，发射 `UsageDelta` 与 `Done`
  - `response.failed` / `error` → 经 `HttpErrorClassifier` / `ContextOverflowDetector` 分类抛出对应 `LlmException`

#### (3) `AnthropicMessagesProvider`
- 路径默认 `/v1/messages`，默认 Header `anthropic-version: 2023-06-01` + `x-api-key`（并可按需附加 `Authorization: Bearer` 兼容 DeepSeek Anthropic 网关）。
- `system` 支持结构化数组块：当 `cacheRetention != NONE` 且 `model.capabilities().promptCaching()` 为真时，自动在 `system` 最后一块、最后一个 `tool` 定义、以及倒数第二条历史消息上打 `cache_control: {"type": "ephemeral"}`（`LONG` 时支持 `ttl: "1h"` 扩展字段可选配置）。
- `thinking` 支持：当 `reasoningEffort != NONE` 时发送 `thinking: {"type": "enabled", "budget_tokens": ...}`（并自动省略不兼容的 `temperature`）；流式解析 `thinking_delta` 与 `signature_delta`，完整组装 `ContentBlock.ThinkingBlock(thinking, signature, false)` 并在同模型下一轮原样回传。
- 连续 `Message.ToolMessage` 自动合并进单条 Anthropic `role: "user"` 消息的多个 `tool_result` content block 中；`ToolResultBlock` 内若含 `ImageBlock`，正确序列化为 Anthropic `image` source 块。
- Usage 解析：正确累加 `message_start.message.usage` 与 `message_delta.usage`，完整填充 `inputTokens`、`outputTokens`、`cacheReadTokens`（`cache_read_input_tokens`）、`cacheWriteTokens`（`cache_creation_input_tokens`）。
- `stop_reason` 映射：`end_turn` → `END_TURN`、`tool_use` → `TOOL_USE`、`max_tokens` → `MAX_TOKENS`。

### 3.5 Gateway 中间件契约（`gateway/`）
1. **`RetryInterceptor`**
   - 参数：`maxRetries`、`initialBackoff`、`maxBackoff`、`jitterFactor`、`retryOnEmptyResponse`、`sleeper`（可注入测试时钟避免单测真 sleep！）。
   - 仅重试 `RateLimitException`、`TransientLlmException` 以及（可选）无文本无思考无工具调用的空响应。
   - **绝不重试** `AuthException`、`ContextOverflowException`、`InvalidRequestException`、`AbortSignal.AbortedException`。
   - 若已向外发射过部分 `TextDelta` 后中途断流，默认不再静默重复流式输出（或通过策略控制），避免前端出现重复半句。
   - 若 `RateLimitException.retryAfter()` 存在，优先按 `min(retryAfter, maxBackoff)` 等待；等待期间响应 `AbortSignal`。
2. **`FallbackProvider`**
   - 维护有序候选列表 `List<Route(ModelSpec model, LlmProvider provider)>` + 失败冷却时间 `cooldownDuration` + 可注入 `Clock`。
   - 遇 `RateLimitException` / `TransientLlmException` / `AuthException` 自动标记当前 route 进入冷却并切换到下一个健康 route（同步将 `ChatRequest.model` 替换为候选 route 的 `ModelSpec`）。
   - 遇 `ContextOverflowException` 或 `AbortSignal.AbortedException` 直接向上抛出，不做错误降级。
   - 当所有 route 都处于冷却期时，退化为尝试最早到期的 route，避免全员假死。
3. **`CostTrackerInterceptor`**
   - 每次调用结束后，基于 `ModelCatalog.calculateCost(request.model(), response.usage())` 计算 `CostBreakdown`，累加到线程安全总账并触发可选回调 `Consumer<CostRecord>`。

---

## 4. 测试验收标准（怎么样测试才算通过？）

### 4.1 强制构建与守卫门禁
运行以下命令必须 **0 失败、0 错误、无编译器告警**：
```bash
JAVA_HOME="$HOME/.jdks/temurin-21" PATH="$HOME/.jdks/temurin-21/bin:$PATH" ./mvnw -B -ntp test
```
且包含以下硬门禁：
1. `openhusky-core` 中 [ArchitectureGuardrailTest.java](file:///home/handlecoding/githubWork/OpenHusky/openhusky-core/src/test/java/io/github/huskyruntime/core/ArchitectureGuardrailTest.java) 全部通过（确保 `openhusky-ai` 未引入任何 Spring / Reactor / LangGraph4j / TTL 或非预期依赖）。
2. `openhusky-session`、`openhusky-core`、`openhusky-examples` 既有全部测试保持 100% 绿灯无回退。

### 4.2 `openhusky-ai` 必须通过的离线测试清单（基于 JDK 内置 `com.sun.net.httpserver.HttpServer`，零外网依赖）

#### A. ModelCatalog & CostCalculator 测试（`ModelCatalogTest`）
- [ ] 内置主流模型（OpenAI / Anthropic / DeepSeek）可查询且 `contextWindow > maxOutputTokens > 0`
- [ ] 自定义注册 `ModelSpec` 可覆盖内置模型
- [ ] `calculateCost` 对 `input`、`output`、`cacheRead`、`cacheWrite` 精确计算且无浮点精度异常

#### B. Error Classifier & ContextOverflowDetector 测试（`ErrorClassificationTest`）
- [ ] OpenAI `context_length_exceeded` (400)、Anthropic `prompt is too long` (400) 与 HTTP 413、DeepSeek/vLLM 溢出文案均精准识别为 `ContextOverflowException`
- [ ] HTTP 429 正确解析整数秒与 RFC-1123 日期格式 `Retry-After` 为 `RateLimitException`
- [ ] HTTP 401/403 → `AuthException`；HTTP 500/502/503/529 → `TransientLlmException`；其余 400 → `InvalidRequestException`

#### C. MessageTransformer 跨厂商转换测试（`MessageTransformerTest`）
- [ ] 同厂商同模型：`ThinkingBlock(text, signature)` 完整保留
- [ ] 跨厂商切换（Anthropic → OpenAI）：不兼容的 `ThinkingBlock` 被剥离，文本与 `ToolCallBlock` 无损保留
- [ ] 发往 Anthropic 时，含非法字符的 `toolCallId`（如 `call_1|fc_2`）被规范化为合法正则 ID，且后续 `ToolResultBlock.toolCallId` 同步映射保持配对

#### D. OpenAI Chat Completions Wire 测试（`OpenAiChatCompletionsProviderTest`）
- [ ] 流式文本 + DeepSeek `reasoning_content` + 分片多工具 JSON 参数拼接，事件顺序 `TextDelta` / `ThinkingDelta` / `ToolCallStart` / `ToolCallDelta` / `ToolCallEnd` / `UsageDelta` / `Done` 全部正确
- [ ] 请求体包含 `stream_options.include_usage=true`、自定义 `extraHeaders`（验证 LiteLLM 透传）、`ImageBlock` base64 & URL 格式
- [ ] 解析 `prompt_tokens_details.cached_tokens` 与 DeepSeek `prompt_cache_hit_tokens`
- [ ] 非流式 `complete(...)` 正确解析文本、工具调用与 usage
- [ ] 400 溢出报错抛出 `ContextOverflowException`；429 抛出 `RateLimitException`
- [ ] 流式传输中途触发 `AbortSignal.abort()` 能在 500ms 内断开流并抛出 `AbortSignal.AbortedException`

#### E. OpenAI Responses Wire 测试（`OpenAiResponsesProviderTest`）
- [ ] 请求体正确序列化 `instructions`、`input`（含 `function_call` 与 `function_call_output`）、扁平 `tools`、`reasoning.effort`、`prompt_cache_key`
- [ ] 流式 SSE 正确处理 `response.output_text.delta`、`response.reasoning_summary_text.delta`、`response.output_item.added`、`response.function_call_arguments.delta`、`response.output_item.done`、`response.completed`
- [ ] `response.failed` / HTTP 错误正确分类为 `ContextOverflowException` / `RateLimitException`

#### F. Anthropic Messages Wire 测试（`AnthropicMessagesProviderTest`）
- [ ] 请求体正确合并连续 `ToolMessage` 为单条 `user` 消息的多个 `tool_result` 块，并支持 `ToolResultBlock` 内嵌 `ImageBlock`
- [ ] `CacheRetention.SHORT` 时自动在 `system`、最后一个 `tool`、倒数第二条消息注入 `cache_control: {"type": "ephemeral"}`
- [ ] `ReasoningEffort != NONE` 时发送 `thinking.budget_tokens` 并省略不兼容 `temperature`；流式解析 `thinking_delta` + `signature_delta` 并在第二轮请求原样回传 `signature`
- [ ] 正确汇总 `message_start` + `message_delta` 的 `inputTokens` / `outputTokens` / `cacheReadTokens` / `cacheWriteTokens`
- [ ] 中途 `AbortSignal.abort()` 立即断流

#### G. Gateway 中间件测试（`GatewayMiddlewareTest`）
- [ ] `RetryInterceptor`：遇到 429/503 按退避策略重试成功；优先遵循 `Retry-After`；对 `AuthException` 与 `ContextOverflowException` 零重试；等待期间 `AbortSignal` 立即终止
- [ ] `FallbackProvider`：主模型 429/503 自动切换备模型并替换 `ChatRequest.model`，主模型进入冷却窗口期间后续请求直接走备模型，冷却过期后恢复探测主模型；遇 `ContextOverflowException` 不降级直接透传
- [ ] `CostTrackerInterceptor`：多次调用后累计 USD 费用与单次回调账单精确一致

#### H. 端到端集成验证（`HuskyAiCoreIntegrationTest`）
- [ ] 用 `openhusky-core` 的 `AgentRuntime` 挂接真实 `OpenAiChatCompletionsProvider`（指向本地 mock `HttpServer`）+ `RetryInterceptor` + `CostTrackerInterceptor`，完整跑通一次多步工具调用 + 400 溢出自动压缩重试闭环！

---

## 5. `pi-ai` 代码 1:1 对标清单与 JDK 21 极简高性能准则

实现时直接对照上游 `badlogic/pi-mono`（`packages/ai/src/`）的真实源码，不做过度抽象（**禁止**无意义的 `XxxService` / `DefaultXxxImpl` / `AbstractXxxManager` 套娃），全量用扁平 `final` 类 + `record` + `sealed interface` 实现：

| `pi-ai` 源码参考 | `openhusky-ai` 目标类（扁平实现） | 关键对标细节 |
| :--- | :--- | :--- |
| `utils/sse.ts` | `transport/SseReader` (`final`) | 单遍线性 UTF-8 行扫描，支持 LF/CRLF/CR、多行 `data:`、`:` 注释与无尾空行 flush；零整串重复拷贝 |
| `utils/overflow.ts` | `error/ContextOverflowDetector` (`final` 工具类) | 预编译静态 `Pattern`；完整覆盖 `OVERFLOW_PATTERNS` + **`NON_OVERFLOW_PATTERNS`**（防止 TPM 限流误判溢出）+ 静默溢出（`input+cacheRead > contextWindow`）+ 零输出截断溢出 |
| `api/transform-messages.ts` | `transform/MessageTransformer` (`final` 纯函数类) | 直接静态/无状态转换：同模型保留 `ThinkingBlock(signature)`、跨厂商安全降级、Anthropic `toolCallId` 规范化与同步映射 |
| `model-catalog.ts` / `models.ts` | `catalog/ModelCatalog` (`final` 线程安全类) | `ConcurrentHashMap` 单例/实例目录，直接内置主流模型规格与 `calculateCost` |
| `api/openai-completions.ts` + `openai-completions-reasoning.ts` | `transport/OpenAiChatCompletionsProvider` (`final`) | 复用全局 `ObjectMapper` 与 `HttpClient`；流式 `stream_options.include_usage`、`reasoning_content`、工具 JSON 分片拼接、`AbortSignal` 直接关闭 `InputStream` |
| `api/openai-responses.ts` + `openai-prompt-cache.ts` | `transport/OpenAiResponsesProvider` (`final`) | `/v1/responses` 请求体 + `prompt_cache_key` + `reasoning.effort` + 完整 SSE 事件状态机 |
| `api/anthropic-messages.ts` | `transport/AnthropicMessagesProvider` (`final`) | `thinking` + `signature` 往返、自动 `cache_control: ephemeral` 断点、连续 `tool_result` 合并、多模态与完整缓存 Usage 汇总 |
| `utils/retry.ts` + LiteLLM Router | `gateway/RetryInterceptor`, `FallbackProvider`, `CostTrackerInterceptor` | 保持仅有的两个多态扩展点（`LlmProvider` / `LlmInterceptor`），零反射、低分配 |

### JDK 21 性能与简洁硬要求
1. **零多余抽象层**：只有 `LlmProvider` 和 `LlmInterceptor` 保留接口，其余算法/目录/解析器一律扁平 `final` 类，不写 `Interface + DefaultImpl`。
2. **热路径零反射、零重复实例化**：`ObjectMapper` 静态共享，未传入自定义 `HttpClient` 时复用进程级默认 `HttpClient`，正则全部 `static final Pattern` 预编译。
3. **流式低分配与真断流**：SSE 按行流式消费，不缓存整个响应体；`AbortSignal.onAbort` 直接关闭底层 `InputStream` 释放连接。
4. **Java 21 原生语法**：`record`、`sealed interface`、`switch` 模式匹配、虚拟线程友好（无 `synchronized` 锁住网络 I/O）。

