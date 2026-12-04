# RFC-013: Multi-Tenant `RunOptions`, BYOK Runtime, Modified HITL Arguments & AG-UI DX

- **Status**: Implemented
- **Target Version**: `0.4.0`
- **Modules**: `openhusky-ai`, `openhusky-core`, `openhusky-otel`, `openhusky-agui`, `openhusky-spring-boot-starter`
- **JDK Baseline**: Java 17+ (`<maven.compiler.release>17</maven.compiler.release>`) with automatic JDK 21+ Virtual Threads via `HuskyExecutors`

---

## 1. Motivation & Design Goals

In multi-tenant SaaS backends and Bring-Your-Own-Key (BYOK) deployments, a single shared `AgentRuntime` (holding shared tools, interceptors, `SessionStore`, and `ExecutorService`) frequently serves many tenants and users concurrently—each bringing different API keys, base URLs, models, permission policies, budgets, and AG-UI request metadata.

Prior to `0.4.0`:
1. `AgentRuntime` required a non-null default `llmClient` and `modelSpec` at startup.
2. Switching model/provider/policy required mutating session-wide `bindingState` (`ModelChangeEntry`) or creating one `AgentRuntime` per tenant.
3. `ApprovalDecision` only supported binary `APPROVE_ONCE` / `APPROVE_SESSION` / `REJECT` without allowing users to edit tool arguments before execution.
4. `ContextPipeline` lacked a pure in-memory sliding turn window (`maxRecentTurns`), and `ToolResult.details` was only emitted on SSE events (`ToolCallFinished`) rather than persisted for thread reload.
5. `openhusky-ai` lacked smart versioned/terminal endpoint URL normalization, `baseUrl` scheme validation, and a non-throwing `LlmClient.ping(...)` connectivity probe.
6. `openhusky-agui` lacked `AgUiRunOptionsResolver`, `AgUiInputTransformer`, `AgUiContextKeys`, typed `ConcurrentRunException` (`409 Conflict`), and `AgUiSessionProjector` for replaying full uncompacted history.

---

## 2. `openhusky-ai` Upgrades

### 2.1 `ProviderConfig` Scheme Validation & `Providers.litellm` Javadoc
- `ProviderConfig`'s compact constructor trims trailing slashes from `baseUrl`, rejects blank values, and requires an `http://` or `https://` scheme prefix (case-insensitive); otherwise throws `IllegalArgumentException("baseUrl must start with http:// or https:// (did you swap baseUrl and apiKey?)")`.
- `Providers.litellm(baseUrl, apiKey)` retains its legacy `(baseUrl, apiKey)` signature for binary/source compatibility, with explicit Javadoc warning about its reversed parameter order and recommending `ProviderConfig.builder(providerId, baseUrl).apiKey(apiKey).build()` for BYOK callers.

### 2.2 Smart Endpoint URL Resolution (`TransportSupport` & `GoogleGeminiProvider`)
Using pre-compiled `static final Pattern`s:
1. **Explicit `config.endpointPath()`**: normalized with a leading `/` and deduplicated when `baseUrl` already ends with that exact path.
2. **Empty `config.endpointPath()`**:
   - **Terminal endpoint**: if `baseUrl` ends with `/chat/completions`, `/responses`, `/messages`, `:streamGenerateContent`, or `:generateContent` (with optional query string), `baseUrl` is used directly (`GoogleGeminiProvider` appends `?alt=sse` / `&alt=sse` for streaming if `alt=sse` is absent).
   - **Versioned base URL**: if `baseUrl` ends with `/v\d+(?:beta\d*|alpha\d*)?` (e.g. `/v1`, `/v4`, `/v1beta`) and `defaultPath` starts with `/v\d+(?:beta\d*|alpha\d*)?(/...)`, the leading version segment is stripped from `defaultPath` before concatenation. This unifies `https://api.openai.com/v1`, `https://open.bigmodel.cn/api/paas/v4`, and `https://generativelanguage.googleapis.com/v1beta`.
   - **Root base URL**: concatenates `baseUrl + defaultPath`.

### 2.3 Non-Throwing `LlmClient.ping`
- Record: `public record PingResult(boolean ok, long latencyMs, String modelId, String replyPreview, String error)`
- Methods: `ping(ModelSpec model)` (default `15s`) and `ping(ModelSpec model, Duration timeout)`
- Sends a minimal `ChatRequest` (`UserMessage.of("Reply OK")`, `maxOutputTokens(16)`, `temperature = null`, `ReasoningEffort.NONE`).
- Enforces the hard timeout via a lazy shared single-thread daemon `ScheduledExecutorService` (`openhusky-llm-ping-timeout`) + `AbortSignal.create()`, cancelling the timeout future in `finally`.
- Never throws on provider, network, or timeout errors; returns `PingResult(false, latencyMs, model.id(), "", redactedError)` with defensive redaction of `Bearer ...`, `sk-...`, and `AIza...` secrets.

---

## 3. `openhusky-core` & `openhusky-otel` Upgrades

### 3.1 `RunOptions` & BYOK Dynamic Runtime
- Immutable `dev.openhusky.core.runtime.RunOptions` (+ `RunOptions.empty()`, `RunOptions.builder()`, `toBuilder()`) supporting per-run overrides:
  `llmClient`, `model`, `reasoningEffort`, `temperature`, `maxOutputTokens`, `permissionPolicy`, `systemPrompt`, `systemPromptSupplier`, `contextPipeline`, `maxRecentTurns`, `maxStepsPerTurn`, `maxTotalTokensPerRun`, `maxRunDuration`, `toolTimeout`, `approvalTimeout`, and `toolAttributes`.
- System prompt precedence:
  `runOptions.systemPromptSupplier()` → `runOptions.systemPrompt()` → `runtime.systemPromptSupplier()` → `runtime.systemPrompt()`.
- `AgentRuntime.Builder.build()` allows `llmClient` and `modelSpec` to be `null` (with null-safe `toBuilder()`).
- `EventContext.model` may be `null` only for out-of-run control events on an unbound BYOK session; every in-run event (`RunStarted`..`RunFinished`/`RunError`) is guaranteed to carry the resolved non-null `ModelSpec`.
- `AgentSession` exposes `RunOptions` overloads on `prompt(...)`, `promptWithParentSignal(...)`, and `promptStructured(...)`, fails fast with `IllegalStateException` **before** writing any `SessionHeader`/`SessionEntry` when effective `llmClient` or `modelSpec` is null at `prompt`/`compactNow` time, and never writes `ModelChangeEntry` for per-run `RunOptions`.
- **Cross-policy `APPROVE_SESSION` isolation**: `AgentSession` maintains a monotonic `AtomicLong policyGenerationSeq`. When `RunOptions.permissionPolicy()` is non-null, that run receives a fresh generation so `APPROVE_SESSION` grants cached in `ToolInvocationRunner` never leak across runs with different per-run policies or back to the default session policy.
- Immutable package-private `EffectiveRunConfig` threads all overrides through `AgentLoop`, `ToolBatchExecutor`, and `ToolInvocationRunner`. `RunOptions.toolAttributes()` is merged into `ToolContext.attributes()` before `"projectedState"` so internal state can never be overwritten.
- `ToolContext.attribute(String key, Class<T> type)` provides typed attribute lookup.
- `AgentEvent.RunFinished` and `RunResult` include `long durationMs` (with backward-compatible constructors).

### 3.2 HITL Modified Arguments Approval
- `ApprovalDecision` record expanded to `(Kind kind, String reason, String modifiedArgumentsJson)` with a 2-arg backward-compatible constructor, rejecting non-blank `modifiedArgumentsJson` when `kind != Kind.APPROVE_ONCE`, plus `approveOnceWithModifiedArgs(String)`, `approveOnceWithModifiedArgs(Map<String, Object>)`, and `hasModifiedArguments()`.
- `AgentEvent.ApprovalResolved` expanded with `(boolean modified, String effectiveArgumentsJson)` plus a 7-arg backward-compatible constructor.
- In `ToolInvocationRunner`, when `approval.hasModifiedArguments()`:
  - **Fail-closed validation**: `parseArgsStrict(...)` validates the JSON object. On invalid JSON or non-object, emits `ApprovalResolved(..., approved=false, ..., modified=false, effectiveArgumentsJson=null, ...)` and commits `ToolResult.error(...)` without executing the tool.
  - **Execution & auditability**: on valid JSON object, executes the tool with the modified arguments, emits `ApprovalResolved(..., approved=true, ..., modified=true, effectiveArgumentsJson=canonicalJson, ...)`, keeps the persisted `AssistantMessage.ToolCallBlock` unmodified, prepends `ContentBlock.TextBlock("[Approved with user-modified arguments: " + canonicalJson + "]")` to the `ToolResult` content so the LLM knows the exact executed parameters, and records `call.id() -> canonicalJson` in `BatchResultLedger` under `"approvalModifications"`.
- `openhusky-otel`'s `OtelRunState` handles null `eventContext.model()` defensively and attaches `modified` (`boolean`) to `openhusky.approval_resolved` span events.

### 3.3 Sliding Turn Window (`ContextPipeline.maxRecentTurns`) & `ToolResult.details` Persistence
- `ContextPipeline` adds `int maxRecentTurns` (default `0` = unlimited, plus 5-arg backward-compatible constructor and `withMaxRecentTurns(int)`).
- In `prepareBranch(...)`, before `ToolPairSanitizer` and `microPruneOldToolResults`, real user turns (`UserMessage` without `steering=true`, `structuredOutputRetry=true`, or `compactionEntryId`) are counted; if `maxRecentTurns > 0` and count exceeds `maxRecentTurns`, messages are sliced in-memory from the Nth-from-last real user turn to the end (never mutating `SessionStore`), followed by `ToolPairSanitizer.sanitize(...)`.
- `BatchResultLedger` records non-empty `result.details()` under `"toolDetails"` and `approvalModifications` under `"approvalModifications"` in `Message.ToolMessage.metadata()` on both normal batch completion and `closeAndPersistAborted(...)`.

---

## 4. `openhusky-agui` & `openhusky-spring-boot-starter` Upgrades

- `AgUiContextKeys`: `STATE` (`"agui.state"`), `CONTEXT` (`"agui.context"`), `THREAD_ID` (`"agui.threadId"`), `RUN_ID` (`"agui.runId"`). Auto-injected by `AgUiRunner` into `inheritedAttributes`; `forwardedProps` is **never** auto-injected.
- `ConcurrentRunException extends IllegalStateException`: thrown by `AgUiRunner` when `threadId` already has an active run; mapped to HTTP `409 Conflict` by `AgUiJdkHttpHandler` and `OpenHuskyAgUiMvcController`.
- `AgUiRunOptionsResolver` & `AgUiInputTransformer` SPIs on `AgUiJdkHttpHandler.Builder`; `SpringAgUiRunOptionsResolver` SPI auto-wired optionally by `OpenHuskyAgUiMvcAutoConfiguration` into `OpenHuskyAgUiMvcController`.
- `AgUiEventMapper` emits `modified` and (when true) `effectiveArgumentsJson` in `openhusky:approval_resolved`, and `durationMs` in `RUN_FINISHED` metadata.
- SSE streams set `X-Accel-Buffering: no` in both `AgUiJdkHttpHandler` and `OpenHuskyAgUiMvcController`.
- `POST /approve` in both handlers accepts optional `modifiedArguments` (JSON object) or `modifiedArgumentsJson` (JSON string) for `APPROVE_ONCE`, returning HTTP `400` if paired with `APPROVE_SESSION`/`REJECT`, duplicated, or invalid.
- `AgUiSessionProjector` provides `toMessages(List<SessionEntry>)`, `toMessagesSnapshot(List<SessionEntry>)`, and `deriveTitle(List<SessionEntry>)`, projecting full uncompacted `MessageEntry` history (text/multimodal user messages, assistant text/reasoning/AG-UI `toolCalls`, and tool results with `isError`, `details`, and `modifiedArguments`).
