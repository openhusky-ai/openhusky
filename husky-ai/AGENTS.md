# AGENTS.md — `husky-ai`

Module-specific invariants for the pure Java 21 LLM transport & gateway layer (`io.github.huskyruntime.ai`).

## 1. Non-Negotiable Wire & Accounting Invariants

1. **`TokenUsage.inputTokens` means UNCACHED input tokens only**:
   - Every wire driver MUST normalize provider usage so `inputTokens = totalPromptTokens - cacheReadTokens - cacheWriteTokens` (clamped at `>= 0`).
   - Total prompt tokens = `inputTokens + cacheReadTokens + cacheWriteTokens`. Both `CostBreakdown.calculate(...)` and `ContextOverflowDetector.isSilentOverflow(...)` rely on this convention — violating it double-counts cached tokens.
2. **All OpenAI-compatible dialect quirks go through `OpenAiCompat`**:
   - NEVER add hardcoded `if ("deepseek".equals(...))` or `baseUrl.contains(...)` checks inside `OpenAiChatCompletionsProvider`. Put dialect differences in `OpenAiCompat` and its `autoDetect(...)` presets.
3. **Outbound text sanitization**:
   - All user, system, tool-description, and tool-result text serialized to wire JSON MUST pass through `UnicodeSanitizer.sanitizeSurrogates(...)` so truncated UTF-16 emojis/CJK never cause HTTP 400 errors.
4. **Cross-provider message normalization**:
   - Every wire provider MUST normalize incoming `request.messages()` via `MessageTransformer.transform(request.messages(), request.model())` before serialization.
   - Same-model `ThinkingBlock` signatures (and `ToolCallBlock.thoughtSignature` for Gemini) are preserved; foreign thinking blocks are stripped cleanly.
5. **Streaming cancellation (`AbortSignal`)**:
   - `AbortSignal.onAbort(...)` MUST cancel the in-flight `CompletableFuture` and immediately close the underlying `InputStream`, always cleaning up the abort registration in `finally`.
6. **Partial-output safety in Gateway middleware**:
   - Neither `RetryInterceptor` (by default) nor `FallbackProvider` may silently retry/failover after `TextDelta`, `ToolCallStart`, or `ToolCallDelta` has already been emitted to the caller.
   - `CostTrackerInterceptor` MUST resolve the billed `ModelSpec` using `response.modelId()` when failover switches to a backup model.
7. **Overflow classification**:
   - `ContextOverflowDetector` MUST evaluate `NON_OVERFLOW_PATTERNS` (TPM / rate-limit errors) BEFORE `OVERFLOW_PATTERNS`, and wire transports MUST check `isSilentOverflow(...)` on completed responses.
   - `RetryInterceptor` and `FallbackProvider` MUST NEVER retry or fail over on `ContextOverflowException` or `AbortSignal.AbortedException`.

## 2. Resource Reuse & Testing Rules

- Always reuse `ProviderConfig.sharedObjectMapper()` and `config.effectiveHttpClient()` (which wires `EnvProxySelector.systemDefault()` with automatic loopback bypass).
- Never add third-party HTTP or mock-server libraries; write offline wire tests using JDK's `com.sun.net.httpserver.HttpServer`.
- Never place API keys in URL query parameters (e.g., Gemini MUST use the `x-goog-api-key` header).
