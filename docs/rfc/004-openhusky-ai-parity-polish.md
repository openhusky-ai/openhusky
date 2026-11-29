# RFC-004: `openhusky-ai` `pi-ai` 完整度收口方案（v0.1.5 封版级打磨）

> **目标**：在不破坏零框架、低分配、扁平 JDK 21 原则的前提下，补齐 `openhusky-ai` 对标 `badlogic/pi-mono/packages/ai` 的最后 4 块高价值实战能力，使 `openhusky-ai` 达到可独立发布、通吃国内外主流模型的生产级标杆标准。

---

## 1. 交付范围（4 个紧凑模块，零过度抽象）

| 编号 | 目标类（全部 `final`） | 对标 `pi-ai` 源码 | 解决的核心实战问题 |
| :--- | :--- | :--- | :--- |
| **1** | `transport/OpenAiCompat` (`record`) + 集成进 `ProviderConfig` / `OpenAiChatCompletionsProvider` / `Providers` | `providers/compat-schema.ts` + `api/openai-completions.ts` | 去掉硬编码 `isDeepSeek()`，通过轻量不可变 compat 配置通吃 **OpenAI / DeepSeek / Qwen(DashScope) / 智谱 GLM / Kimi / Mistral / vLLM / Ollama / LiteLLM** |
| **2** | `transport/GoogleGeminiProvider` (`final class`) + `Providers.gemini(...)` + `MessageTransformer` 适配 | `api/google-generative-ai.ts` + `api/google-shared.ts` | 补齐 **Google Gemini 原生协议**（`:streamGenerateContent?alt=sse` & `:generateContent`、`thinkingBudget` / `thinkingLevel`、`thoughtSignature` 往返、多模态与工具调用） |
| **3** | `util/UnicodeSanitizer` & `util/PartialJsonParser`（`final` 纯工具类） | `utils/sanitize-unicode.ts` + `utils/streaming-json.ts` | ① 零分配快路径清洗孤立 UTF-16 代理对，防止截断 Emoji/CJK 导致 400；② 流式半截工具参数 JSON 实时修复解析，供 TUI / AG-UI 实时渲染 |
| **4** | `transport/EnvProxySelector` (`final class extends ProxySelector`) | `utils/node-http-proxy.ts` + `OpenHuskyAgent` `ProxyResolver` | 默认 `HttpClient` 自动识别 `HTTPS_PROXY` / `HTTP_PROXY` / `ALL_PROXY` / `NO_PROXY`，并默认直连 `localhost`/`127.0.0.1`/`::1` |

---

## 2. 详细契约设计

### 2.1 `transport/OpenAiCompat`（替代硬编码判断）
```java
public record OpenAiCompat(
        MaxTokensField maxTokensField,              // MAX_COMPLETION_TOKENS | MAX_TOKENS
        ThinkingFormat thinkingFormat,              // OPENAI_REASONING_EFFORT | QWEN_ENABLE_THINKING | ZHIPU_THINKING | DEEPSEEK_REASONING | NONE
        boolean supportsDeveloperRole,              // true -> reasoning 模型用 "developer"; false -> 始终 "system"
        boolean supportsStreamUsage,                // 是否发送 stream_options.include_usage
        boolean supportsPromptCacheKey,             // 是否发送 prompt_cache_key
        boolean requiresToolResultName,             // Mistral 等要求 tool 消息带 "name" 字段
        boolean requiresThinkingReplayOnToolTurn    // DeepSeek 等要求 tool_calls 轮次携带 reasoning_content
) {
    public enum MaxTokensField { MAX_COMPLETION_TOKENS, MAX_TOKENS }
    public enum ThinkingFormat { OPENAI_REASONING_EFFORT, QWEN_ENABLE_THINKING, ZHIPU_THINKING, DEEPSEEK_REASONING, NONE }
}
```
- **内置静态预设**：`openai()`、`deepseek()`、`qwen()`、`zhipu()`、`mistral()`、`ollama()`、`vllm()`、`litellm()` + `autoDetect(providerId, baseUrl)`。
- **行为契约**：
  - `QWEN_ENABLE_THINKING`：当 `reasoningEffort != NONE` 时发送 `"enable_thinking": true`（及按级别映射的 `thinking_budget`），为 `NONE` 时不发送或按需关闭；使用 `max_tokens`。
  - `ZHIPU_THINKING`：当 `reasoningEffort != NONE` 时发送 `"thinking": {"type": "enabled"}`，否则 `"thinking": {"type": "disabled"}`；使用 `max_tokens`。
  - `requiresToolResultName == true`：`role: "tool"` 消息额外附加 `"name": tr.toolName()`。
- **`ProviderConfig` 扩展**：增加可选字段 `OpenAiCompat openAiCompat`（默认 `null`，由 `OpenAiChatCompletionsProvider` 自动调用 `OpenAiCompat.autoDetect(...)`）；保持原有工厂/Builder 完全向后兼容。
- **`Providers` 新增快捷入口**：`Providers.qwen(apiKey)`、`Providers.zhipu(apiKey)`、`Providers.mistral(apiKey)`、`Providers.gemini(apiKey)` / `Providers.gemini(apiKey, baseUrl)`。

### 2.2 `transport/GoogleGeminiProvider`（纯 JDK 21 `HttpClient`，零 Google SDK）
- **Endpoint**：
  - 默认 `baseUrl`：`https://generativelanguage.googleapis.com`
  - 流式：`{baseUrl}/v1beta/models/{model.id()}:streamGenerateContent?alt=sse`
  - 非流式：`{baseUrl}/v1beta/models/{model.id()}:generateContent`
  - 鉴权：使用 Header `x-goog-api-key: <apiKey>`（绝不把 API Key 拼进 URL query，防止日志泄漏）。
- **请求体映射**：
  - `systemInstruction`：`{"parts": [{"text": systemPrompt}]}`
  - `contents`：
    - `UserMessage` → `role: "user"`, `parts`: `{"text": ...}`、`{"inlineData": {"mimeType": ..., "data": ...}}` 或 `{"fileData": {"fileUri": ...}}`
    - `AssistantMessage` → `role: "model"`, `parts`:
      - 同模型 `ThinkingBlock` → `{"thought": true, "text": ..., "thoughtSignature": ...}`（仅在有 signature 时附带）
      - `TextBlock` → `{"text": ...}`
      - `ToolCallBlock` → `{"functionCall": {"name": ..., "args": {...}}, "thoughtSignature": ...}`（若同模型携带了 signature 则原样回传）
    - 连续 `ToolMessage` → 合并为单条 `role: "user"`，每个 `ToolResultBlock` 映射为 `{"functionResponse": {"name": tr.toolName(), "response": {"output" | "error": ...}}}`；若含 `ImageBlock` 则附带 `inlineData` part。
  - `tools`：`[{"functionDeclarations": [{"name", "description", "parameters"}]}]`（清洗 Gemini 不接受的 `$schema` / `additionalProperties` 顶层字段）。
  - `generationConfig`：
    - `temperature`、`maxOutputTokens`
    - `thinkingConfig`（当 `reasoningEffort != NONE && model.capabilities().thinking()`）：
      - 遵循 `pi-ai/src/api/google-shared.ts` 规则：Gemini 3/4 与 Gemma 4 系列发送 `{"includeThoughts": true, "thinkingLevel": "MINIMAL"|"LOW"|"MEDIUM"|"HIGH"|"XHIGH"}`；Gemini 2.5 系列发送 `{"includeThoughts": true, "thinkingBudget": <int>}`。
- **响应与 SSE 解析**：
  - 按 `candidates[0].content.parts` 逐项解析：`part.path("thought").asBoolean(false)` → `StreamEvent.ThinkingDelta` + `ThinkingBlock`；普通 `text` → `StreamEvent.TextDelta` + `TextBlock`；`functionCall` → 发射 `ToolCallStart/Delta/End` + `ToolCallBlock`（无 id 时生成确定性 `call_<index>`）。
  - `usageMetadata`：`cachedContentTokenCount` → `cacheReadTokens`，`promptTokenCount - cached` → `inputTokens`，`candidatesTokenCount + thoughtsTokenCount` → `outputTokens`。
  - `finishReason`：`STOP` → `END_TURN`（若有工具调用则 `TOOL_USE`）、`MAX_TOKENS` → `MAX_TOKENS`、`SAFETY`/`RECITATION`/`BLOCKLIST` → `InvalidRequestException`。
  - 支持 `ContextOverflowDetector.isSilentOverflow(...)` 与 `AbortSignal` 立即关闭 `InputStream`。
- **更新 `Providers.forConfig`**：`GOOGLE_GEMINI` 分支返回 `new GoogleGeminiProvider(config)`。
- **更新 `MessageTransformer`**：支持 `GOOGLE_GEMINI` 同模型保留 `ThinkingBlock`、跨厂商剥离。

### 2.3 `util/UnicodeSanitizer` & `util/PartialJsonParser`
- **`UnicodeSanitizer.sanitizeSurrogates(String text)`**：
  - 快路径：单遍扫描 `charAt(i)`，若全程无孤立高/低代理字符（`Character.isHighSurrogate` / `isLowSurrogate` 未成对），**零内存分配直接 `return text`**。
  - 慢路径：仅在发现孤立代理时分配 `StringBuilder`，保留合法代理对（如完整 Emoji），剔除所有孤立代理字符。
  - 在 `OpenAiChatCompletionsProvider`、`OpenAiResponsesProvider`、`AnthropicMessagesProvider`、`GoogleGeminiProvider` 发送用户/系统/工具文本时统一清洗。
- **`PartialJsonParser.parse(String partialJson)`**：
  - 返回 `Optional<JsonNode>`：
    - 空/空白输入 → `Optional.empty()`
    - 完整合法 JSON → 直接由 `ProviderConfig.sharedObjectMapper().readTree(...)` 解析返回
    - 不完整流式 JSON（未闭合字符串、末尾悬空反斜杠、未闭合 `{`/`[`、尾随逗号/冒号、未完整键值、不完整字面量 `tru`/`fals`/`nul`/`12.`）→ O(n) 单遍状态机自动补齐闭合后解析返回合法 `JsonNode`；若结构不可恢复则返回 `Optional.empty()`（永不抛异常）。

### 2.4 `transport/EnvProxySelector`
- 继承 `java.net.ProxySelector`，支持注入 `Function<String, String> envLookup`（默认 `System::getenv`，便于离线单测）。
- 优先级：`https` URI 依次检查 `HTTPS_PROXY` / `https_proxy` / `ALL_PROXY` / `all_proxy`；`http` URI 依次检查 `HTTP_PROXY` / `http_proxy` / `ALL_PROXY` / `all_proxy`。
- 始终对 `localhost`、`127.0.0.1`、`::1` 返回 `Proxy.NO_PROXY`；解析 `NO_PROXY` / `no_proxy`（逗号分隔，支持 `*`、精确域名、`.example.com` 后缀通配、可选 `:port`）。
- 接入 `ProviderConfig` 的进程级共享默认 `HttpClient`（仅在未显式传入自定义 `httpClient` 时生效）。

---

## 3. 测试验收标准（全离线、零外网依赖、Java 21）

运行以下命令必须 **100% 绿灯**，且无新增第三方依赖、ArchUnit 守卫全部通过：
```bash
JAVA_HOME="$HOME/.jdks/temurin-21" PATH="$HOME/.jdks/temurin-21/bin:$PATH" ./mvnw -B -ntp test
```

新增必须通过的 5 组测试套件：
1. **`OpenAiCompatTest`**：
   - Qwen (`enable_thinking` + `max_tokens`)、智谱 GLM (`thinking.type=enabled` + `max_tokens`)、Mistral (`tool` 消息含 `name`)、DeepSeek (`reasoning_content` 回传)、OpenAI (`max_completion_tokens` + `developer` 角色) 请求体逐字段校验。
2. **`GoogleGeminiProviderTest`**（本地 `HttpServer`）：
   - 验证 URL 为 `:streamGenerateContent?alt=sse` 且鉴权走 `x-goog-api-key` Header（URL 不含 key）
   - Gemini 2.5 `thinkingBudget` 与 Gemini 3/4 `thinkingLevel` 切换校验
   - 流式 `thought=true` + `thoughtSignature` + `text` + `functionCall` 解析，以及多轮回传 `thoughtSignature` + 连续 `ToolMessage` 合并为 `functionResponse` + 内嵌 `ImageBlock`
   - `usageMetadata`（含 `cachedContentTokenCount` 与 `thoughtsTokenCount`）准确解析
   - 非流式 `complete(...)`、HTTP 400 溢出 / 429 限流分类、以及流中途 `AbortSignal.abort()` 500ms 内断流
3. **`UnicodeSanitizerTest`**：
   - 纯 ASCII / 中文 / 合法 Emoji 代理对走零分配快路径（`assertSame`）
   - 孤立高代理、孤立低代理、反转代理对、被 `substring` 截断的 Emoji 均被精准清理且不破坏前后正常字符
4. **`PartialJsonParserTest`**：
   - 未闭合字符串、悬空转义 `\`、嵌套未闭合对象/数组、尾随逗号、悬空 key/colon、截断数字/布尔值均解析出合理 `JsonNode`；完整 JSON 精确解析；彻底垃圾字符串返回 `Optional.empty()` 不抛异常
5. **`EnvProxySelectorTest`**：
   - `HTTPS_PROXY` vs `HTTP_PROXY` 协议分流、`NO_PROXY` 后缀/通配符/端口匹配、`localhost`/`127.0.0.1` 自动直连、非法代理 URL 安全降级直连
