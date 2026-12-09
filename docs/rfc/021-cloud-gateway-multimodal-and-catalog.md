# RFC-021: Enterprise Cloud Model Gateways, Dynamic `RequestAuth`, Multimodal `DocumentBlock`, Server Tools & Externalized `ModelCatalog`

- **Status**: Implemented (Accepted on `0.6.1-SNAPSHOT`)
- **Target Version**: `0.7.0` (developing on `0.6.1-SNAPSHOT`, Wave 1 / P0)
- **Affected Modules**:
  - `core/openhusky-ai` (`RequestAuth`, `ProviderConfig`, `TransportSupport`, `Providers`, `OpenAiCompat`, `ContentBlock.DocumentBlock`, `ServerTool`, `ChatRequest`, `ModelSpec`, `ModelCatalog`, `META-INF/openhusky/models.json`, `OpenAiChatCompletionsProvider`, `OpenAiChatRequestEncoder`, `OpenAiResponsesProvider`, `OpenAiResponsesRequestEncoder`, `AnthropicMessagesProvider`, `AnthropicRequestEncoder`, `GoogleGeminiProvider`, `GeminiRequestEncoder`, `MessageTransformer`, `RetryInterceptor`)
  - `core/openhusky-session` (`SessionJsonCodec`, `SessionProjector`)
  - `core/openhusky-core` (`HeuristicTokenEstimator`, `StructuredCompactor`, `OutputOffloadToolInterceptor`)
  - `protocols/openhusky-otel` (`OtelGenAiContentMapper`)
  - `protocols/openhusky-a2a` (`A2aMessageMapper`)
  - `protocols/openhusky-agui` (`AgUiRunInput`, `AgUiSessionProjector`)
  - `extensions/openhusky-eval` (`RecordedRequest`, `TrajectoryCodec`, `AtifTrajectoryExporter`, `OpenAiJsonlTrajectoryExporter`)
  - `integrations/openhusky-spring-boot-starter` (`OpenHuskyAutoConfiguration` wire model ID preservation)
  - `openhusky-harness` (`HarnessSessionViewMapper`, `HarnessSessionEventRecorder`)
- **Hard Invariants (Enforced by ArchUnit)**:
  - **Zero new Maven dependencies / zero frameworks**: No AWS/Azure/GCP cloud SDKs, no Spring, no Project Reactor, no Netty, no JDBC, no Servlet API, no `TransmittableThreadLocal` in any core/protocol/eval module. Cloud identity SDKs (`azure-identity`, `google-auth-library`, custom OAuth/STS/HMAC signers) bridge via 3–5 lines of `RequestAuth`.
  - **JDK 17 compilation baseline + automatic JDK 21+ Virtual Threads**: All concurrency MUST route through `HuskyExecutors` + `ReentrantLock` (never `synchronized` across I/O; never direct JDK 21+ APIs).
  - **100% Backward Compatibility**: All existing public constructors (`ProviderConfig` 12-arg, `ChatRequest` 12-arg, `HeuristicTokenEstimator` 1-arg, `RecordedRequest` 10-arg), wire behaviors, built-in `ModelCatalog` IDs, and offline tests MUST continue to compile and pass without modification.

---

## 1. Motivation & Problem Statement

Enterprise teams adopting OpenHusky in regulated cloud environments (Azure, GCP, Volcengine, internal AI gateways) and document-heavy agent workflows hit five structural gaps in `core/openhusky-ai` and its downstream consumers:

1. **Static API-Key-Only Authentication**:
   - `ProviderConfig` only supports a static `String apiKey` and static `Map<String, String> defaultHeaders`.
   - Enterprise cloud gateways require short-lived rotating OAuth2/OIDC bearer tokens (Azure Entra ID, GCP Workload Identity / ADC), per-request HMAC body signatures, or custom STS headers that must be refreshed on every attempt (including `RetryInterceptor` retries) without rebuilding `LlmProvider` or leaking credentials into exception messages.
2. **Missing First-Class Enterprise Cloud & Domestic Gateway Support**:
   - **Azure OpenAI** requires either the v1 unified path (`/openai/v1/chat/completions`, `/openai/v1/responses`) or legacy deployment URLs (`/openai/deployments/{deployment}/chat/completions?api-version=...`), and uses the `api-key` header (or Entra ID `Authorization: Bearer`) rather than OpenAI's static bearer header.
   - **Google Vertex AI Gemini** cannot work with `GoogleGeminiProvider.resolveGeminiEndpoint(...)` because it hardcodes `/v1beta/models/{model}:...` whenever `baseUrl` does not end with a trailing version segment (`/v1`), breaking `/v1/projects/{project}/locations/{location}/publishers/google/models/{model}:...`, the `location = "global"` host rule (`aiplatform.googleapis.com` vs `{location}-aiplatform.googleapis.com`), and Express Mode (`/v1/publishers/google/models/{model}:...`).
   - **Multi-turn Signature Loss on Cloud Gateways**: Currently all four encoders call `MessageTransformer.transform(request.messages(), model)` (matching `model.provider()`, e.g., `"google"` / `"openai"`), while `TransportSupport.assistantMetadata(...)` stamps `config.providerId()` (e.g., `"vertex-ai"` / `"azure-openai"`). On turn 2, `isSameModel(...)` evaluates to `false` and strips Gemini `thoughtSignature` and OpenAI Responses `reasoning.encrypted_content`!
   - **Volcengine Ark (火山方舟)**: No built-in `OpenAiCompat.volcengineArk()` preset or `Providers.volcengineArk(...)` factory for Doubao / DeepSeek Ark endpoints (`https://ark.cn-beijing.volces.com/api/v3` + `thinking: {type: enabled|disabled}`).
3. **No Multimodal Document Support (`PDF` / Text File Attachments)**:
   - `ContentBlock` only permits `TextBlock`, `ThinkingBlock`, `ImageBlock`, `ToolCallBlock`, and `ToolResultBlock`.
   - Callers analyzing PDFs, contracts, or invoices via OpenAI (`input_file` / `file`), Anthropic (`document`), or Gemini (`inlineData` / `fileData`) have no protocol-neutral block, and A2A `FilePart` / AG-UI `binary` non-image attachments degrade to `[File: ...]` placeholder strings.
4. **Server-Side Built-In Tools Collide With Client `ToolSpec`s and Break `AgentLoop`**:
   - Passing provider-executed tools (Web Search, Code Execution, URL Context) via `ChatRequest.extraOptions` overwrites the top-level `"tools"` JSON array via `TransportSupport.mergeExtraOptions(...)`, wiping out all local `ToolSpec` function tools.
   - Provider responses for server-executed tools carry `web_search_call` / `server_tool_use` / `executableCode` items and `annotations` / `citations` / `groundingMetadata` that must NEVER be misclassified as client `ContentBlock.ToolCallBlock` (which crashes `AgentLoop` with `"Unknown tool: ..."`), while preserving citations uniformly in `AssistantMessage.metadata()`.
5. **Hardcoded `ModelCatalog` Without Layered Overrides or Gateway Prefix Resolution**:
   - `ModelCatalog` hardcodes 19 models in a Java `static {}` block, missing mainstream 2025–2026 OpenAI/Anthropic/Gemini/Qwen/GLM/Volcengine Ark models and offering no JSON override path for enterprise custom deployments or negotiated pricing.
   - `ModelCatalog.find(modelId)` only performs exact map lookup, returning `Optional.empty()` for gateway-prefixed IDs (`openai/gpt-4o`, `anthropic/claude-sonnet-4-5`, `openrouter/deepseek/deepseek-chat:free`, `us.anthropic.claude-sonnet-4-20250514-v1:0`) and dated snapshot variants (`gpt-4o-2024-11-20`, `gpt-4.1-2025-04-14`), breaking `CostTrackerInterceptor` billing and context-window resolution.

### Architectural Four-Quadrant Boundary (from `docs/roadmap.md`)

- **Built into `core/openhusky-ai` (0 new dependencies)**: `RequestAuth` SPI, Azure OpenAI, Vertex AI Gemini, Volcengine Ark, `ContentBlock.DocumentBlock`, `ChatRequest.serverTools` + `ServerTool`, externalized `ModelCatalog` JSON + smart lookup.
- **External optional module (deferred to P2 / RFC-028+)**: `providers/openhusky-ai-bedrock` (isolates AWS SigV4/STS SDK and binary EventStream framing).
- **Left to caller via `RequestAuth` SPI (3–5 LOC)**: Azure Entra ID (`azure-identity`), GCP ADC (`google-auth-library`), enterprise OAuth2/STS/HMAC signers.
- **Explicitly out of scope**: Full-duplex WebSocket Realtime audio (`protocols/openhusky-realtime`), `AudioBlock`/`VideoBlock` (P2), standalone `EmbeddingModel` SPI.

---

## 2. High-Level Architecture Overview

```text
  Caller / AgentRuntime / Spring Boot
    │
    ├── ModelCatalog (META-INF/openhusky/models.json + fromJson/mergeFromJson)
    │     └─ find(id): Exact -> Gateway/Region Prefix & Suffix Strip -> Date/Alias Fallback
    │
    ├── ChatRequest (13-arg; 12-arg compat ctor)
    │     ├─ messages: List<Message>  [supports ContentBlock.DocumentBlock (base64 | url | fileId)]
    │     ├─ tools: List<ToolSpec>    [client-executed function tools]
    │     └─ serverTools: List<ServerTool> [WebSearch | CodeExecution | UrlContext | Raw(JsonNode)]
    │
    ▼
  Wire Providers (OpenAiChat / OpenAiResponses / AnthropicMessages / GoogleGemini)
    │  Providers.azureOpenAi* / Providers.vertexAiGemini* / Providers.volcengineArk
    │
    ├─ 1. MessageTransformer.transform(messages, Target(protocol, config.providerId(), model.id()))
    ├─ 2. Request Encoder:
    │       ├─ Encodes DocumentBlock (fail-closed InvalidRequestException on unsupported source)
    │       └─ Appends serverTools to "tools" array alongside client ToolSpecs (zero overwrite)
    ├─ 3. TransportSupport.dispatchRequest():
    │       ├─ Serializes ObjectNode -> byte[] requestBytes
    │       ├─ If config.requestAuth() != null:
    │       │     • Provider skips static apiKey auth header (zero dual-auth conflict)
    │       │     • Invokes requestAuth.headers(RequestContext(providerId, "POST", uri, body))
    │       └─ Header precedence: Defaults < protocolHeaders < defaultHeaders < requestAuth < extraHeaders
    └─ 4. Response Parser:
            ├─ Server tool items NEVER emit ContentBlock.ToolCallBlock / StreamEvent.ToolCall*
            └─ Extracts citations / groundingMetadata / serverToolResults -> AssistantMessage.metadata()

  Downstream DocumentBlock & ServerTool Synchronization (100% Exhaustive Audit):
    ├─ core/openhusky-ai:      RetryInterceptor.isEmptyResponse
    ├─ core/openhusky-session: SessionJsonCodec (@JsonSubTypes "document"), SessionProjector
    ├─ core/openhusky-core:    HeuristicTokenEstimator (O(1) size-aware), StructuredCompactor
    ├─ protocols/openhusky-otel: OtelGenAiContentMapper (uri / file / blob, modality="document")
    ├─ protocols/openhusky-a2a:  A2aMessageMapper (bidirectional A2aPart.FilePart <-> DocumentBlock)
    ├─ protocols/openhusky-agui: AgUiRunInput & AgUiSessionProjector
    ├─ extensions/openhusky-eval: RecordedRequest (+serverTools), TrajectoryCodec, Atif/OpenAI Exporters
    ├─ integrations/spring-boot: OpenHuskyAutoConfiguration (preserve wire model ID on prefix match)
    └─ openhusky-harness:      HarnessSessionViewMapper, HarnessSessionEventRecorder
```

---

## 3. Deliverable 1: Dynamic Authentication & Request Signing SPI (`RequestAuth`)

### 3.1 Public SPI (`dev.openhusky.ai.transport.RequestAuth`)

```java
package dev.openhusky.ai.transport;

import dev.openhusky.ai.error.AuthException;

import java.net.URI;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Dynamic per-request HTTP authentication and request-signing hook for wire-level {@code LlmProvider}s.
 *
 * <p>Invoked once per HTTP attempt (including retries) after the JSON request payload has been serialized
 * and immediately before the {@link java.net.http.HttpRequest} is built. Implementations MUST be
 * thread-safe and virtual-thread friendly (never hold {@code synchronized} locks across token-refresh I/O).</p>
 */
@FunctionalInterface
public interface RequestAuth {

    /**
     * Immutable per-attempt signing context.
     *
     * <p>{@code body} is the exact UTF-8 JSON payload bytes about to be transmitted. To avoid multi-MB
     * allocations on multimodal requests, {@code body} is not defensively copied; implementations MUST
     * treat it as strictly read-only.</p>
     */
    record RequestContext(
            String providerId,
            String method,
            URI uri,
            byte[] body
    ) {
        private static final byte[] EMPTY_BODY = new byte[0];

        public RequestContext {
            providerId = Objects.requireNonNull(providerId, "providerId");
            method = Objects.requireNonNull(method, "method");
            uri = Objects.requireNonNull(uri, "uri");
            body = body == null ? EMPTY_BODY : body;
        }

        @Override
        public String toString() {
            return "RequestContext[providerId=" + providerId
                    + ", method=" + method
                    + ", uri=" + uri
                    + ", bodyBytes=" + body.length + "]";
        }
    }

    /**
     * Computes dynamic HTTP headers (e.g. {@code Authorization}, {@code api-key}, HMAC signatures)
     * for the given outbound request attempt. Returning {@code null} or an empty map adds no headers.
     */
    Map<String, String> headers(RequestContext context);

    /**
     * Produces {@code Authorization: Bearer <token>} from a dynamic token supplier (e.g. Azure Entra ID,
     * GCP ADC, OAuth2 client-credentials cache). Strips an accidental leading {@code "Bearer "} prefix
     * and fails closed with {@link AuthException} if the supplied token is null or blank.
     */
    static RequestAuth bearer(Supplier<String> tokenSupplier) {
        Objects.requireNonNull(tokenSupplier, "tokenSupplier");
        return ctx -> {
            String raw = tokenSupplier.get();
            String token = normalizeBearerToken(raw);
            if (token == null) {
                throw new AuthException(
                        "RequestAuth bearer token supplier returned null or blank token",
                        ctx.providerId(), 401, null, null);
            }
            return Map.of("Authorization", "Bearer " + token);
        };
    }

    /**
     * Produces a single dynamic header {@code <headerName>: <value>}. Fails closed with
     * {@link AuthException} if the supplied value is null or blank.
     */
    static RequestAuth header(String headerName, Supplier<String> valueSupplier) {
        Objects.requireNonNull(headerName, "headerName");
        String trimmedName = headerName.trim();
        if (trimmedName.isEmpty()) {
            throw new IllegalArgumentException("headerName must not be blank");
        }
        Objects.requireNonNull(valueSupplier, "valueSupplier");
        return ctx -> {
            String value = valueSupplier.get();
            if (value == null || value.isBlank()) {
                throw new AuthException(
                        "RequestAuth header supplier for '" + trimmedName + "' returned null or blank value",
                        ctx.providerId(), 401, null, null);
            }
            return Map.of(trimmedName, value.trim());
        };
    }

    /**
     * Produces a dynamic header map per request (e.g. multi-header STS or corporate gateway auth).
     */
    static RequestAuth dynamicHeaders(Supplier<Map<String, String>> headersSupplier) {
        Objects.requireNonNull(headersSupplier, "headersSupplier");
        return ctx -> {
            Map<String, String> headers = headersSupplier.get();
            return (headers == null || headers.isEmpty()) ? Map.of() : headers;
        };
    }

    /**
     * Explicit no-op auth that suppresses static {@code apiKey} headers (useful for mTLS or
     * IAM-authenticated sidecar proxies).
     */
    static RequestAuth none() {
        return ignored -> Map.of();
    }

    private static String normalizeBearerToken(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() >= 7 && trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            trimmed = trimmed.substring(7).trim();
        }
        return trimmed.isEmpty() ? null : trimmed;
    }
}
```

### 3.2 `ProviderConfig` Evolution (100% Backward Compatible)

- Append nullable 13th record component `RequestAuth requestAuth` to `ProviderConfig`:
  ```java
  public record ProviderConfig(
          String providerId,
          String baseUrl,
          String apiKey,
          String endpointPath,
          Duration connectTimeout,
          Duration readTimeout,
          Duration streamIdleTimeout,
          Duration streamTotalTimeout,
          Map<String, String> defaultHeaders,
          boolean includeStreamUsage,
          HttpClient httpClient,
          OpenAiCompat openAiCompat,
          RequestAuth requestAuth
  ) {
      /** Backward-compatible 12-argument constructor delegating with {@code requestAuth = null}. */
      public ProviderConfig(
              String providerId, String baseUrl, String apiKey, String endpointPath,
              Duration connectTimeout, Duration readTimeout,
              Duration streamIdleTimeout, Duration streamTotalTimeout,
              Map<String, String> defaultHeaders, boolean includeStreamUsage,
              HttpClient httpClient, OpenAiCompat openAiCompat
      ) {
          this(providerId, baseUrl, apiKey, endpointPath, connectTimeout, readTimeout,
                  streamIdleTimeout, streamTotalTimeout, defaultHeaders, includeStreamUsage,
                  httpClient, openAiCompat, null);
      }
  }
  ```
- `ProviderConfig.Builder` adds:
  ```java
  private RequestAuth requestAuth;
  public Builder requestAuth(RequestAuth requestAuth) {
      this.requestAuth = requestAuth;
      return this;
  }
  ```

### 3.3 `TransportSupport` Dispatch, Dual-Auth Prevention & Header Precedence

1. **Dual-Auth Suppression Rule (Zero Conflicting Auth Headers)**:
   - Whenever `config.requestAuth() != null`, EVERY built-in provider MUST skip its default static `apiKey` protocol header:
     - `TransportSupport.bearerAuthHeaders(ProviderConfig config)`:
       ```java
       static Map<String, String> bearerAuthHeaders(ProviderConfig config) {
           if (config.requestAuth() != null || config.apiKey().isBlank()) {
               return Map.of();
           }
           return Map.of("Authorization", "Bearer " + config.apiKey());
       }
       ```
     - `AnthropicMessagesProvider.buildHeaders()`: always emits `"anthropic-version": "2023-06-01"` (and optional `anthropic-beta` when needed), but skips `"x-api-key"` (and DeepSeek's `"Authorization"` fallback) whenever `config.requestAuth() != null`.
     - `GoogleGeminiProvider.buildAuthHeaders()`: returns `Map.of()` whenever `config.requestAuth() != null` (skips `"x-goog-api-key"`).
   - This guarantees that even if a caller configures both `.apiKey(...)` and `.requestAuth(...)`, static auth headers are never emitted alongside dynamic `RequestAuth` headers.

2. **Exact Invocation Point & Failure Semantics in `TransportSupport.dispatchRequest(...)`**:
   - Execution order inside `dispatchRequest(...)`:
     1. `ObjectNode payload = payloadSupplier.get();`
     2. `byte[] requestBytes = mapper().writeValueAsBytes(payload);`
     3. `URI uri = URI.create(endpointUrl);`
     4. Resolve dynamic headers **once per attempt**:
        ```java
        Map<String, String> authHeaders = resolveRequestAuthHeaders(config, uri, requestBytes);
        ```
        where `resolveRequestAuthHeaders`:
        - If `config.requestAuth() == null`, returns `Map.of()`.
        - Calls `config.requestAuth().headers(new RequestAuth.RequestContext(config.providerId(), "POST", uri, requestBytes))`.
        - If the callback throws `AbortSignal.AbortedException` or `LlmException` (including `AuthException` or caller-raised `TransientLlmException`), rethrow directly.
        - Any other `RuntimeException` is wrapped in `new AuthException("RequestAuth failed for provider '" + config.providerId() + "': " + ex.getClass().getSimpleName(), config.providerId(), 401, null, ex)` — **never interpolating header names, header values, or raw credentials into the exception message**.
        - Because `RetryInterceptor` invokes the provider cleanly per attempt, transient 429/5xx retries re-invoke `RequestAuth` and automatically receive fresh tokens / HMAC timestamps; `AuthException` remains non-retryable (Fail-Closed).
     5. Merge headers in ascending precedence (case-insensitive key deduplication preserving latest key casing):
        1. `Content-Type: application/json`, `Accept: <acceptHeader>`
        2. `protocolHeaders` (protocol version headers, or static `apiKey` auth header when `requestAuth == null`)
        3. `config.defaultHeaders()`
        4. `authHeaders` (returned by `config.requestAuth()` — overrides any static default header!)
        5. `extraHeaders` (`ChatRequest.extraHeaders()` — highest precedence for per-request overrides / tracing)
   - **Secret Redaction & GC Hygiene**:
     - `TransportSupport` MUST NEVER log `authHeaders`, `protocolHeaders`, `defaultHeaders`, `extraHeaders`, or `mergedHeaders`, nor include them in any exception message or `rawBody`.
     - As already enforced by `TransportSupport.executeRequest(...)`, `payloadSupplier`, `futureRef`, and `HttpResponse` references are dropped before SSE streaming begins so `requestBytes` and `HttpRequest` headers become eligible for Young GC immediately.

### 3.4 Enterprise Cloud Auth Integration Examples (Zero Core Dependencies)

```java
// Azure Entra ID (using caller's own azure-identity dependency)
RequestAuth entraAuth = RequestAuth.bearer(() ->
        credential.getTokenSync(new TokenRequestContext()
                .addScopes("https://cognitiveservices.azure.com/.default")).getToken());
LlmProvider azure = Providers.azureOpenAi("https://my-res.openai.azure.com", entraAuth);

// GCP Application Default Credentials (using caller's own google-auth-library)
RequestAuth gcpAuth = RequestAuth.bearer(() -> {
    credentials.refreshIfExpired();
    return credentials.getAccessToken().getTokenValue();
});
LlmProvider vertex = Providers.vertexAiGemini("my-gcp-project", "global", gcpAuth);
```

---

## 4. Deliverable 2: Pure JDK Enterprise Cloud Gateways (Azure OpenAI, Vertex AI Gemini, Volcengine Ark)

### 4.1 Azure OpenAI (`Providers.azureOpenAi*` + `OpenAiCompat`)

1. **Supported Endpoints & URL Normalization**:
   - **v1 Unified Endpoint (Recommended, 2025+)**:
     - Accepts any of:
       - Resource host: `https://<resource>.openai.azure.com` (or Azure AI Foundry `https://<resource>.services.ai.azure.com`)
       - With `/openai`: `https://<resource>.openai.azure.com/openai`
       - With `/openai/v1`: `https://<resource>.openai.azure.com/openai/v1`
       - Full terminal URL: `https://<resource>.openai.azure.com/openai/v1/chat/completions` or `.../responses`
     - Helper `normalizeAzureV1BaseUrl(String endpoint)`:
       - Validates non-null, non-blank, `http://` or `https://`, trims trailing `/`.
       - If `TransportSupport.hasTerminalEndpoint(trimmed)` or `trimmed` ends with `/openai/v1` (case-insensitive): return `trimmed`.
       - Else if `trimmed` ends with `/openai` (case-insensitive): return `trimmed + "/v1"`.
       - Else: return `trimmed + "/openai/v1"`.
     - Because the normalized `baseUrl` ends with `/v1`, `TransportSupport.resolveEndpointUrl(...)` automatically resolves:
       - `OpenAiChatCompletionsProvider` → `https://<resource>.openai.azure.com/openai/v1/chat/completions`
       - `OpenAiResponsesProvider` → `https://<resource>.openai.azure.com/openai/v1/responses`
   - **Legacy Deployment Endpoint**:
     - URL format: `{normalizedHost}/openai/deployments/{encodedDeployment}/chat/completions?api-version={encodedApiVersion}`
     - Validates `endpoint`, `deployment`, `apiVersion` are non-null and non-blank; rejects path-traversal/separator characters (`/`, `?`, `#`) in `deployment` and `apiVersion` (or URL-encodes cleanly after rejecting blank/control chars); trims trailing `/` and accidental `/openai` or `/openai/v1` suffix from `endpoint` before setting `endpointPath = "/openai/deployments/" + encodePathSegment(deployment) + "/chat/completions?api-version=" + encodeQueryValue(apiVersion)`.
2. **Dual Authentication Modes**:
   - **API Key Mode**: Uses `RequestAuth.header("api-key", () -> trimmedApiKey)` (validating `apiKey` is non-null & non-blank fail-fast). Because `requestAuth != null`, `TransportSupport.bearerAuthHeaders` skips `Authorization: Bearer`, emitting strictly `api-key: <key>` with zero Azure-specific `if` branches in `OpenAiChatCompletionsProvider` or `OpenAiResponsesProvider`.
   - **Entra ID Mode**: Passes caller's `RequestAuth` (e.g. `RequestAuth.bearer(tokenSupplier)`) directly to `ProviderConfig.Builder.requestAuth(auth)`.
3. **Exact `Providers` Factory Signatures**:
   ```java
   // Azure OpenAI v1 Unified API — Chat Completions (providerId = "azure-openai")
   public static OpenAiChatCompletionsProvider azureOpenAi(String endpoint, String apiKey)
   public static OpenAiChatCompletionsProvider azureOpenAi(String endpoint, RequestAuth auth)

   // Azure OpenAI v1 Unified API — Responses API (providerId = "azure-openai")
   public static OpenAiResponsesProvider azureOpenAiResponses(String endpoint, String apiKey)
   public static OpenAiResponsesProvider azureOpenAiResponses(String endpoint, RequestAuth auth)

   // Azure OpenAI Legacy Deployment API — Chat Completions (providerId = "azure-openai")
   public static OpenAiChatCompletionsProvider azureOpenAiLegacy(
           String endpoint, String deployment, String apiVersion, String apiKey)
   public static OpenAiChatCompletionsProvider azureOpenAiLegacy(
           String endpoint, String deployment, String apiVersion, RequestAuth auth)
   ```
   - **Parameter Order Note**: Unlike `openai(apiKey, baseUrl)` (which has a global default URL), Azure OpenAI has no global default host and always requires a tenant-specific `endpoint`. Putting resource coordinates first (`endpoint[, deployment, apiVersion]`) and credentials last (`apiKey` or `RequestAuth`) aligns across all 6 `azureOpenAi*` overloads and `vertexAiGemini(project, location, auth)`. Additionally, `ProviderConfig` fails fast with `"baseUrl must start with http:// or https:// (did you swap baseUrl and apiKey?)"` if a caller accidentally reverses `(endpoint, apiKey)`.
4. **`OpenAiCompat` Alignment**:
   - Update `OpenAiCompat.autoDetect(providerId, baseUrl)` so `"azure-openai"`, `"azure"`, `url.contains(".openai.azure.com")`, and `url.contains(".services.ai.azure.com")` resolve to `OpenAiCompat.openai()` (`max_completion_tokens`, `OPENAI_REASONING_EFFORT`, `supportsDeveloperRole = true`, `supportsPromptCacheKey = true`, `StructuredOutputMode.JSON_SCHEMA`), rather than falling back to `litellm()`.

### 4.2 Google Vertex AI Gemini (`GoogleGeminiProvider` + `Providers.vertexAiGemini*`)

1. **Upgraded `GoogleGeminiProvider.resolveGeminiEndpoint(ModelSpec model, boolean streaming)`**:
   - Pre-compiled static patterns:
     - `VERTEX_PUBLISHER_PREFIX_PATTERN = Pattern.compile("/publishers/[^/]+$", Pattern.CASE_INSENSITIVE)`
     - `MODELS_SUFFIX_PATTERN = Pattern.compile("/models$", Pattern.CASE_INSENSITIVE)`
     - `GEMINI_ACTION_PATTERN = Pattern.compile(":(?:streamGenerateContent|generateContent)(?:\\?.*)?$")`
   - Let `encodedModel = URLEncoder.encode(model.id(), StandardCharsets.UTF_8).replace("+", "%20")`, `actionName = streaming ? "streamGenerateContent" : "generateContent"`, `actionSuffix = streaming ? ":streamGenerateContent?alt=sse" : ":generateContent"`.
   - Deterministic 4-step resolution:
     1. **Explicit `config.endpointPath()` is non-empty**:
        - Normalize leading `/` on `path`.
        - Replace `{model}` → `encodedModel` and `{action}` → `actionName` if present.
        - Join `url = baseUrl.endsWith(path) ? baseUrl : baseUrl + path`.
        - If `!GEMINI_ACTION_PATTERN.matcher(url).find()`:
          - If `VERTEX_PUBLISHER_PREFIX_PATTERN.matcher(url).find()`: append `"/models/" + encodedModel + actionSuffix`.
          - Else if `MODELS_SUFFIX_PATTERN.matcher(url).find()`: append `"/" + encodedModel + actionSuffix`.
          - Else: append `actionSuffix`.
        - If `streaming && url.contains(":streamGenerateContent") && !ALT_SSE_QUERY_PATTERN.matcher(url).find()`: append `alt=sse` query param.
        - Return `url`.
     2. **Terminal endpoint directly in `config.baseUrl()`** (`TransportSupport.hasTerminalEndpoint(baseUrl)`):
        - Preserve existing behavior (append `alt=sse` when `streaming` and absent).
     3. **Vertex / Publisher / Models prefix in `config.baseUrl()`**:
        - If `VERTEX_PUBLISHER_PREFIX_PATTERN.matcher(baseUrl).find()`: return `baseUrl + "/models/" + encodedModel + actionSuffix`.
        - If `MODELS_SUFFIX_PATTERN.matcher(baseUrl).find()`: return `baseUrl + "/" + encodedModel + actionSuffix`.
     4. **Default AI Studio fallback (100% unchanged)**:
        - `TransportSupport.resolveEndpointUrl(config, "/v1beta/models/" + encodedModel + actionSuffix)`.
2. **Vertex AI Location Host Rule & Exact `Providers` Factory Signatures**:
   ```java
   public static final String DEFAULT_VERTEX_AI_GLOBAL_BASE_URL = "https://aiplatform.googleapis.com";

   // Vertex AI Enterprise Standard Mode (OAuth2/ADC Bearer via RequestAuth; providerId = "vertex-ai")
   public static GoogleGeminiProvider vertexAiGemini(String project, String location, RequestAuth auth)
   public static GoogleGeminiProvider vertexAiGemini(String project, String location, RequestAuth auth, String baseUrl)

   // Vertex AI Express Mode (API key via x-goog-api-key header, NEVER query param; providerId = "vertex-ai")
   public static GoogleGeminiProvider vertexAiGeminiExpress(String apiKey)
   public static GoogleGeminiProvider vertexAiGeminiExpress(String apiKey, String baseUrl)
   ```
   - **Host Resolution Rule**:
     - Validate `project` and `location` are non-null, non-blank, and match safe GCP identifier characters (`^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$` — prevents URL path injection).
     - `String normalizedLocation = location.trim().toLowerCase(Locale.ROOT);`
     - Default `baseUrl`: `"global".equals(normalizedLocation) ? DEFAULT_VERTEX_AI_GLOBAL_BASE_URL : "https://" + normalizedLocation + "-aiplatform.googleapis.com"`.
     - Standard Enterprise `endpointPath`: `"/v1/projects/" + project.trim() + "/locations/" + normalizedLocation + "/publishers/google/models/{model}"`.
     - Express Mode `baseUrl`: `DEFAULT_VERTEX_AI_GLOBAL_BASE_URL` (overridable via 2-arg overload); `endpointPath`: `"/v1/publishers/google/models/{model}"`; authenticates via `apiKey` (`x-goog-api-key` header, strictly complying with `core/openhusky-ai/AGENTS.md` §2).

### 4.3 Volcengine Ark (`OpenAiCompat.volcengineArk()` + `Providers.volcengineArk(...)`)

1. **`OpenAiCompat` Additions**:
   - Add `VOLCENGINE_THINKING` to `OpenAiCompat.ThinkingFormat`:
     - In `OpenAiChatRequestEncoder.applyThinkingOptions(ObjectNode root, ReasoningEffort effort, ModelSpec model, OpenAiCompat compat)`:
       - When `effort != ReasoningEffort.NONE`: emit `"thinking": { "type": "enabled" }`.
       - When `effort == ReasoningEffort.NONE`: emit `"thinking": { "type": "disabled" }` **only when `model.capabilities().thinking()` is `true`** (so non-thinking Ark models like `doubao-1-5-pro-32k` never receive an unexpected `"thinking"` parameter and fail with HTTP 400, while hybrid thinking models like `doubao-seed-1-6` explicitly disable thinking when `ReasoningEffort.NONE`).
   - Add `OpenAiCompat.volcengineArk()`:
     ```java
     public static OpenAiCompat volcengineArk() {
         return new OpenAiCompat(
                 MaxTokensField.MAX_TOKENS,
                 ThinkingFormat.VOLCENGINE_THINKING,
                 false, // supportsDeveloperRole
                 true,  // supportsStreamUsage
                 false, // supportsPromptCacheKey
                 false, // requiresToolResultName
                 false, // requiresThinkingReplayOnToolTurn
                 StructuredOutputMode.JSON_SCHEMA
         );
     }
     ```
   - Update `OpenAiCompat.autoDetect(providerId, baseUrl)`:
     - Match `"volcengine"`, `"volcengine-ark"`, `"ark"`, `"doubao"`, `url.contains("volces.com")`, `url.contains("bytepluses.com")` → `volcengineArk()`.
2. **`Providers` Factory Signatures**:
   ```java
   public static final String DEFAULT_VOLCENGINE_ARK_BASE_URL = "https://ark.cn-beijing.volces.com/api/v3";

   public static OpenAiChatCompletionsProvider volcengineArk(String apiKey) {
       return volcengineArk(apiKey, DEFAULT_VOLCENGINE_ARK_BASE_URL);
   }

   public static OpenAiChatCompletionsProvider volcengineArk(String apiKey, String baseUrl) {
       return new OpenAiChatCompletionsProvider(ProviderConfig.builder("volcengine-ark", baseUrl)
               .apiKey(apiKey)
               .openAiCompat(OpenAiCompat.volcengineArk())
               .build());
   }
   ```
   - Because `DEFAULT_VOLCENGINE_ARK_BASE_URL` ends with `/v3`, `TransportSupport.TRAILING_VERSION_PATTERN` automatically resolves the endpoint to `https://ark.cn-beijing.volces.com/api/v3/chat/completions` (and works seamlessly for BytePlus `https://ark.ap-southeast.bytepluses.com/api/v3` or custom proxies).

### 4.4 Cross-Cutting Fix: Multi-Turn Thinking Signature Preservation on Cloud Gateways

- **Bug Prevented**: When calling `Providers.vertexAiGemini(...)` (`config.providerId() = "vertex-ai"`) or `Providers.azureOpenAiResponses(...)` (`config.providerId() = "azure-openai"`) with a `ModelCatalog` spec (`model.provider() = "google"` or `"openai"`):
  - Turn 1 response stamps `AssistantMessage.metadata().put("provider", config.providerId())`.
  - Turn 2 currently calls `MessageTransformer.transform(request.messages(), model)` which compares against `model.provider()` instead of `config.providerId()`, falsely treating Turn 1 as a foreign provider and stripping `thoughtSignature` / `reasoning.encrypted_content`!
- **Fix**: All 4 encoders (`OpenAiChatRequestEncoder`, `OpenAiResponsesRequestEncoder`, `AnthropicRequestEncoder`, `GeminiRequestEncoder`) construct:
  ```java
  MessageTransformer.Target target = new MessageTransformer.Target(
          model.protocol(), config.providerId(), model.id());
  List<Message> transformed = MessageTransformer.transform(request.messages(), target);
  ```
  (passing `ProviderConfig config` into `OpenAiResponsesRequestEncoder.buildPayload(request, config, streaming)` and `GeminiRequestEncoder.buildPayload(request, config)` as package-private methods).
- **Backward Compatibility**: All existing providers (`"openai"`, `"anthropic"`, `"google"`, `"deepseek"`) already have `config.providerId().equals(model.provider())`, so all existing tests remain 100% unchanged while Vertex AI and Azure OpenAI preserve cryptographic signatures losslessly across turns (and still safely strip signatures when switching between AI Studio `"google"` and Vertex AI `"vertex-ai"`!).

---

## 5. Deliverable 3: Multimodal Document Block (`ContentBlock.DocumentBlock`)

### 5.1 Domain Model (`dev.openhusky.ai.model.ContentBlock`)

Add `ContentBlock.DocumentBlock` to the `sealed interface ContentBlock permits ...` list:

```java
public sealed interface ContentBlock permits
        ContentBlock.TextBlock,
        ContentBlock.ThinkingBlock,
        ContentBlock.ImageBlock,
        ContentBlock.DocumentBlock,
        ContentBlock.ToolCallBlock,
        ContentBlock.ToolResultBlock {

    record DocumentBlock(
            String mediaType,
            String filename,
            String base64Data,
            String url,
            String fileId
    ) implements ContentBlock {
        public DocumentBlock {
            mediaType = normalizeOptional(mediaType);
            filename = normalizeOptional(filename);
            base64Data = normalizeOptional(base64Data);
            url = normalizeOptional(url);
            fileId = normalizeOptional(fileId);

            int sourceCount = (base64Data != null ? 1 : 0)
                    + (url != null ? 1 : 0)
                    + (fileId != null ? 1 : 0);
            if (sourceCount != 1) {
                throw new IllegalArgumentException(
                        "DocumentBlock must specify exactly one source (base64Data, url, or fileId), got " + sourceCount);
            }
            if (base64Data != null && mediaType == null) {
                throw new IllegalArgumentException(
                        "DocumentBlock with base64Data requires non-blank mediaType (e.g. 'application/pdf')");
            }
        }

        public static DocumentBlock fromBase64(String mediaType, String filename, String base64Data) {
            return new DocumentBlock(
                    Objects.requireNonNull(mediaType, "mediaType"),
                    filename,
                    Objects.requireNonNull(base64Data, "base64Data"),
                    null,
                    null
            );
        }

        public static DocumentBlock fromBase64(String mediaType, String base64Data) {
            return fromBase64(mediaType, null, base64Data);
        }

        public static DocumentBlock fromUrl(String mediaType, String filename, String url) {
            return new DocumentBlock(mediaType, filename, null, Objects.requireNonNull(url, "url"), null);
        }

        public static DocumentBlock fromUrl(String url) {
            return fromUrl(null, null, url);
        }

        public static DocumentBlock fromFileId(String fileId) {
            return fromFileId(null, null, fileId);
        }

        public static DocumentBlock fromFileId(String mediaType, String filename, String fileId) {
            return new DocumentBlock(mediaType, filename, null, null, Objects.requireNonNull(fileId, "fileId"));
        }

        private static String normalizeOptional(String s) {
            if (s == null) {
                return null;
            }
            String trimmed = s.trim();
            return trimmed.isEmpty() ? null : trimmed;
        }
    }
}
```

### 5.2 Exact Wire Encoding Across All 4 Encoders (Fail-Closed — Never Silently Drop!)

All encoders MUST sanitize `filename` via `UnicodeSanitizer.sanitizeSurrogates(...)` and provide a deterministic fallback filename (`defaultDocumentFilename(mediaType)`: `"application/pdf"` → `"document.pdf"`, `"text/plain"` → `"document.txt"`, `"text/markdown"` → `"document.md"`, `"text/csv"` → `"document.csv"`, `"text/html"` → `"document.html"`, default `"document"`) when a protocol requires a filename.

| Encoder | `base64Data` | `url` | `fileId` | Unsupported Source / Missing Field Behavior |
| :--- | :--- | :--- | :--- | :--- |
| **`OpenAiResponsesRequestEncoder`** (`input_file`) | `{"type":"input_file","filename":"<name>","file_data":"data:<mediaType>;base64,<base64Data>"}` | `{"type":"input_file","file_url":"<url>"}` | `{"type":"input_file","file_id":"<fileId>"}` | All 3 sources natively supported. |
| **`OpenAiChatRequestEncoder`** (`file`) | `{"type":"file","file":{"filename":"<name>","file_data":"data:<mediaType>;base64,<base64Data>"}}` | **Throws `InvalidRequestException`** (`400`, `"OpenAI Chat Completions 'file' content part does not support remote URLs; provide base64Data, fileId, or use OpenAI Responses API"`) | `{"type":"file","file":{"file_id":"<fileId>"}}` | `appendUserMessage` checks `hasImages \|\| hasDocuments` before choosing array `content`. Never silently drops `url`. |
| **`AnthropicRequestEncoder`** (`document`) | • If `mediaType` is `"text/plain"` (case-insensitive): decode Base64 as UTF-8 and emit `{"type":"document","source":{"type":"text","media_type":"text/plain","data":"<utf8Text>"}}` (invalid Base64 → `InvalidRequestException`)<br>• Otherwise (e.g. `application/pdf`): `{"type":"document","source":{"type":"base64","media_type":"<mediaType>","data":"<base64Data>"}}`<br>• Include `"title":"<filename>"` whenever `filename != null`. | `{"type":"document","source":{"type":"url","url":"<url>"}}` (+ optional `"title":"<filename>"`) | `{"type":"document","source":{"type":"file","file_id":"<fileId>"}}` (+ optional `"title":"<filename>"`) | When any message in the request contains a `DocumentBlock` with `fileId != null`, `AnthropicMessagesProvider` automatically merges beta token `files-api-2025-04-14` into `anthropic-beta` header (comma-joining without duplicates if caller also supplied `anthropic-beta`). |
| **`GeminiRequestEncoder`** (`inlineData` / `fileData`) | `{"inlineData":{"mimeType":"<mediaType>","data":"<base64Data>"}}` | • If `url` starts with `data:` and `;base64,`: decode into `{"inlineData":{"mimeType":"<mime>","data":"<data>"}}`<br>• Otherwise (`gs://...`, `https://...`): resolve `effectiveMime = doc.mediaType()` or infer from known extension (`.pdf`, `.txt`, `.md`, `.csv`, `.html`, `.json`, `.xml`); if still unknown, **throw `InvalidRequestException`** (`400`, `"Gemini fileData requires a mediaType for document URL: ..."`); emit `{"fileData":{"fileUri":"<url>","mimeType":"<effectiveMime>"}}` | • If `fileId` starts with `https://` or `gs://`: emit `{"fileData":{"fileUri":"<fileId>","mimeType":"<effectiveMime>"}}` (same `effectiveMime` check)<br>• Otherwise (opaque vendor ID like `file-abc123`): **throw `InvalidRequestException`** (`400`, `"Gemini does not support opaque provider fileId '...'; use DocumentBlock.fromUrl(...) with a Gemini Files API / GCS URI or inline base64Data"`) | Never silently drops `fileId` or sends invalid `fileData` without `mimeType` to Vertex AI! |

#### `DocumentBlock` Inside `ToolResultBlock`
- **`OpenAiResponsesRequestEncoder`**: Include `DocumentBlock`s as `input_file` items in `function_call_output.output[]` alongside `input_text` and `input_image` (do NOT gate `DocumentBlock` on `model.capabilities().vision()`).
- **`OpenAiChatRequestEncoder`**: `role: "tool"` only supports string `content`; defer `DocumentBlock`s alongside `deferredImages` into the follow-up synthetic `role: "user"` attachment message (using the same wire encoder, validating `url` fail-closed).
- **`AnthropicRequestEncoder`**: Emit `document` blocks directly inside `tool_result.content[]` (and when `tr.isError() == true`, defer `document` blocks alongside `errorImages` after `tool_result` blocks so Anthropic never rejects attachments inside `is_error=true` tool results).
- **`GeminiRequestEncoder`**: Append document `inlineData`/`fileData` parts directly after `functionResponse` inside the `role: "user"` parts array.

### 5.3 `MessageTransformer` Cross-Protocol Rules

- `UserMessage`: passed through untouched (`DocumentBlock` preserved).
- `AssistantMessage`: `else { outBlocks.add(block); }` preserves `DocumentBlock`, and `hasMeaningfulAssistantContent(...)` treats `DocumentBlock` as meaningful content.
- `ToolMessage`: `remapToolResults(...)` preserves `tr.content()` including `DocumentBlock`.
- Provider-scoped `fileId`s are preserved by `MessageTransformer` and validated fail-closed at encode time by the target wire encoder (`InvalidRequestException`).

### 5.4 Complete Repository-Wide Audit of Downstream `ContentBlock` Touchpoints

Every occurrence of `ContentBlock` and every `throw new IllegalStateException("Unhandled ContentBlock...")` across all 19 reactor modules has been audited:

| # | Module & Exact File (Lines) | Current State | Required RFC-021 Update |
| :-: | :--- | :--- | :--- |
| 1 | `core/openhusky-ai` — `RetryInterceptor.java:177-193` | `isEmptyResponse(...)` **throws `IllegalStateException`** on unknown `ContentBlock` | Add `\|\| block instanceof ContentBlock.DocumentBlock` alongside `ToolCallBlock`/`ImageBlock`/`ToolResultBlock` → returns `false` (non-empty). |
| 2 | `core/openhusky-session` — `SessionJsonCodec.java:146-154` | `ContentBlockMixIn` lists 5 subtypes | Register `@JsonSubTypes.Type(value = ContentBlock.DocumentBlock.class, name = "document")`. Automatically inherited by `TrajectoryCodec` in `openhusky-eval`. |
| 3 | `core/openhusky-session` — `SessionProjector.java:323-339` | `extractMessageText(...)` **throws `IllegalStateException`** on unknown `ContentBlock` | Add `else if (block instanceof ContentBlock.DocumentBlock doc)` → `appendToken(sb, doc.filename())` (indexes filename for session search without scanning base64). |
| 4 | `core/openhusky-core` — `HeuristicTokenEstimator.java:28-142` | `estimateBlock(...)` **throws `IllegalStateException`** on unknown `ContentBlock` | Add `public static final int DEFAULT_DOCUMENT_TOKENS = 2_000;` and 2-arg constructor `HeuristicTokenEstimator(int tokensPerImage, int tokensPerDocument)` (existing 1-arg constructor delegates with `DEFAULT_DOCUMENT_TOKENS`), plus `tokensPerDocument()`. Estimate `DocumentBlock` in **O(1) time without scanning `base64Data`**: if `base64Data != null`, compute `decodedBytes = (base64Data.length() * 3L) / 4L`; for `text/*` media types return `Math.max(1L, decodedBytes / 4L)` (~4 bytes/token), for binary docs (e.g. PDF) return `Math.max(tokensPerDocument, Math.min(100_000L, decodedBytes / 40L))`; for `url`/`fileId` return `tokensPerDocument`. |
| 5 | `core/openhusky-core` — `StructuredCompactor.java:145-166` | `formatTranscript(...)` **throws `IllegalStateException`** on unknown `ContentBlock` | Add `else if (block instanceof ContentBlock.DocumentBlock doc)` → render `[document: <filename or url or fileId> (<mediaType>)]` (never dumps base64 into compaction prompt). |
| 6 | `core/openhusky-core` — `OutputOffloadToolInterceptor.java:22, 90-98` | Already preserves all non-`TextBlock` blocks via `else` branch | Update Javadoc comment to mention `DocumentBlock`; no behavioral change needed. |
| 7 | `protocols/openhusky-otel` — `OtelGenAiContentMapper.java:128-179` | `toPart(...)` **throws `IllegalStateException`** on unknown `ContentBlock` | Add `else if (block instanceof ContentBlock.DocumentBlock doc)`: emit OTel GenAI `parts[]` with `"modality": "document"`:<br>• `url != null` → `type: "uri"`, `uri`, optional `mime_type`, optional `filename`<br>• `fileId != null` → `type: "file"`, `file_id`, optional `mime_type`, optional `filename`<br>• `base64Data != null` → `type: "blob"`, `mime_type`, optional `filename`, `content: base64Data` (bounded by outer `truncate(..., maxChars)`). |
| 8 | `protocols/openhusky-a2a` — `A2aMessageMapper.java:112-142` | `toUserMessage(...)` only maps `image/*` `FilePart` to `ImageBlock`; converts PDFs to `[File: ...]` text. No outgoing `ContentBlock -> A2aPart` mapper. | **Bidirectional `A2aPart.FilePart` ↔ `DocumentBlock` mapping**:<br>1. **Inbound (`toUserMessage`)**: `FilePart` with `image/*` → `ImageBlock` (`fromBase64` if `bytes != null`, else `fromUrl` if `uri != null`); non-image `FilePart` with `bytes != null` → `DocumentBlock.fromBase64(effectiveMime, fc.name(), fc.bytes())` (defaulting `effectiveMime` to `"application/octet-stream"` if null); non-image `FilePart` with `uri != null` → `DocumentBlock.fromUrl(fc.mimeType(), fc.name(), fc.uri())`; fall back to `[File: ...]` text only if both `bytes` and `uri` are blank.<br>2. **Outbound helper (`toA2aParts(List<ContentBlock>)`)**: maps `TextBlock` → `TextPart`, `ImageBlock` → `FilePart`, and `DocumentBlock` → `FilePart` (`FileContent.fromBytes` for `base64Data`, `FileContent.fromUri` for `url`, or `TextPart("[Document fileId: ...]")` with `fileId` metadata if only opaque `fileId` is present). |
| 9 | `protocols/openhusky-agui` — `AgUiRunInput.java:96-144` & `AgUiSessionProjector.java:98-131` | `AgUiRunInput` maps `type: "binary"` unconditionally to `ImageBlock`; `AgUiSessionProjector` only checks `ImageBlock` | 1. **`AgUiRunInput.convertPart`**: handle `"document"`, `"file"`, `"input_file"`, and `"binary"` when `mimeType` is non-null and NOT `image/*` → construct `DocumentBlock` (`fromBase64` / `fromUrl` / `fromFileId`, preserving `filename`/`name` and supporting `data:<mime>;base64,...` URIs). Keep `"binary"` with `image/*` or omitted `mimeType` mapping to `ImageBlock` for 100% backward compatibility.<br>2. **`AgUiSessionProjector.projectUserMessage`**: check `hasImages \|\| hasDocuments`; project `DocumentBlock` as `{ "type": "binary", "mimeType"?: ..., "filename"?: ..., "data"\|"url"\|"fileId": ... }`. |
| 10 | `extensions/openhusky-eval` — `TrajectoryCodec.java`, `AtifTrajectoryExporter.java`, `OpenAiJsonlTrajectoryExporter.java`, `DefaultSensitiveKeyRedactor.java`, `ReplayLlmProvider.java` | `TrajectoryCodec` inherits `SessionJsonCodec` MixIn; `DefaultSensitiveKeyRedactor` preserves non-text blocks; `ReplayLlmProvider` skips non-text/thinking/tool blocks; exporters read `msg.plainText()` | • `TrajectoryCodec` automatically round-trips `DocumentBlock` via `SessionJsonCodec`.<br>• `AtifTrajectoryExporter`: when a `UserMessage` contains `DocumentBlock`(s), append concise `[document: <filename or mediaType>]` markers if `plainText()` is blank (or suffix) so ATIF export retains attachment visibility.<br>• `OpenAiJsonlTrajectoryExporter`: when a `UserMessage` contains `DocumentBlock`(s), preserve document summary marker (or multimodal content parts) rather than exporting empty `""`. |
| 11 | `openhusky-harness` — `HarnessSessionViewMapper.java:343-376` & `HarnessSessionEventRecorder.java:176-193` | `encodeContentBlock(...)` **throws `IllegalStateException`** on unknown `ContentBlock`; `deriveAutoTitle` checks `ImageBlock` only | 1. **`HarnessSessionViewMapper.encodeContentBlock`**: add `else if (cb instanceof ContentBlock.DocumentBlock doc)` returning `{ "type": "document", "mediaType": ..., "filename": ..., "url"?: ..., "fileId"?: ..., "hasInlineData": boolean }` (intentionally omits raw multi-MB `base64Data` from session list JSON!).<br>2. **`HarnessSessionEventRecorder.deriveAutoTitle`**: if no text or image exists and a `DocumentBlock` is found, return `doc.filename() != null ? "[Document: " + doc.filename() + "]" : "[Document]"`. |

---

## 6. Deliverable 4: Provider Server-Side Built-In Tools (`ChatRequest.serverTools` + `ServerTool`)

### 6.1 Public Model (`dev.openhusky.ai.model.ServerTool`)

```java
package dev.openhusky.ai.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * Provider-executed server-side built-in tools (Web Search, Code Execution, URL Context, or raw vendor spec)
 * that coexist safely alongside client-executed {@link ToolSpec} function tools on {@link ChatRequest}.
 */
public sealed interface ServerTool permits
        ServerTool.WebSearch,
        ServerTool.CodeExecution,
        ServerTool.UrlContext,
        ServerTool.Raw {

    record WebSearch() implements ServerTool {}

    record CodeExecution() implements ServerTool {}

    record UrlContext() implements ServerTool {}

    /**
     * Escape hatch for vendor-specific server tool configurations (e.g. OpenAI {@code web_search} with
     * {@code search_context_size}/{@code user_location}, Anthropic {@code web_search_20250305} with
     * {@code allowed_domains}/{@code max_uses}, or Gemini {@code googleSearchRetrieval}).
     */
    record Raw(JsonNode spec) implements ServerTool {
        public Raw {
            Objects.requireNonNull(spec, "spec");
            if (!spec.isObject()) {
                throw new IllegalArgumentException(
                        "ServerTool.Raw spec must be a JSON object, got: " + spec.getNodeType());
            }
            spec = spec.deepCopy();
        }
    }

    static WebSearch webSearch() {
        return new WebSearch();
    }

    static CodeExecution codeExecution() {
        return new CodeExecution();
    }

    static UrlContext urlContext() {
        return new UrlContext();
    }

    static Raw raw(JsonNode spec) {
        return new Raw(spec);
    }
}
```

### 6.2 `ChatRequest` & `RecordedRequest` Evolution (100% Backward Compatible)

- **`ChatRequest`** (`core/openhusky-ai`):
  - Upgrade from 12 to **13 record components** by appending `List<ServerTool> serverTools`.
  - Compact constructor: `serverTools = serverTools == null ? List.of() : List.copyOf(serverTools);`
  - **Backward-compatible 12-argument constructor**:
    ```java
    public ChatRequest(
            ModelSpec model, String systemPrompt, List<Message> messages, List<ToolSpec> tools,
            Double temperature, Integer maxOutputTokens, ReasoningEffort reasoningEffort,
            CacheRetention cacheRetention, String cacheKey, Map<String, String> extraHeaders,
            Map<String, Object> extraOptions, ResponseFormat responseFormat
    ) {
        this(model, systemPrompt, messages, tools, temperature, maxOutputTokens,
                reasoningEffort, cacheRetention, cacheKey, extraHeaders, extraOptions,
                responseFormat, List.of());
    }
    ```
  - Synchronize `withModel(ModelSpec)` (preserves `serverTools`), `toBuilder()` (copies `serverTools`), and `ChatRequest.Builder`:
    - `public Builder serverTools(List<ServerTool> serverTools)`
    - `public Builder serverTools(ServerTool... serverTools)`
- **`RecordedRequest` & `TrajectoryCodec`** (`extensions/openhusky-eval`):
  - Add optional 11th record component `List<ServerTool> serverTools` to `RecordedRequest`, retaining the existing 10-argument constructor delegating with `List.of()`. Update `RecordedRequest.from(ChatRequest)` and `toChatRequest()` to round-trip `serverTools`.
  - Register `ServerToolMixIn` in `TrajectoryCodec` (`"web_search"`, `"code_execution"`, `"url_context"`, `"raw"`). Existing cassettes without `"serverTools"` deserialize seamlessly to `List.of()`.
- **`AgentRuntime` / `RunOptions` First-Class Ergonomics (`core/openhusky-core`)**:
  - `AgentRuntime.Builder` adds `serverTool(ServerTool)` / `serverTools(Collection<? extends ServerTool>)` / `serverTools(ServerTool...)` / `clearServerTools()` (exposed via `AgentRuntime.serverTools()` and preserved in `toBuilder()`).
  - `RunOptions.Builder` adds `serverTools(Collection<? extends ServerTool>)` / `serverTools(ServerTool...)` (nullable override semantics: `null` inherits runtime's `serverTools`, non-null list including empty `List.of()` overrides for that run; preserved in `toBuilder()`).
  - `EffectiveRunConfig` resolves `List<ServerTool> serverTools` and `ModelStepExecutor.assembleChatRequest(...)` forwards `forceNoTools ? List.of() : runConfig.serverTools()` into `ChatRequest.Builder.serverTools(...)`.

### 6.3 Request-Side Wire Encoding (Safe Append — Never Overwrites Client `ToolSpec`s)

All 4 encoders build a single combined `"tools"` array when `!request.tools().isEmpty() || !request.serverTools().isEmpty()`. Client `ToolSpec`s come first in registration order (preserving prompt-cache prefix stability), and `serverTools` are appended immediately after. Unsupported portable `ServerTool` variants fail closed with `InvalidRequestException` (HTTP 400):

| `ServerTool` Variant | `OpenAiResponsesRequestEncoder` | `AnthropicRequestEncoder` | `GeminiRequestEncoder` | `OpenAiChatRequestEncoder` |
| :--- | :--- | :--- | :--- | :--- |
| `WebSearch` | `{"type":"web_search"}` | `{"type":"web_search_20250305","name":"web_search"}` | `{"googleSearch":{}}` (separate element in `tools[]` after `{"functionDeclarations":[...]}`) | **Throws `InvalidRequestException`** (`"OpenAI Chat Completions does not support portable ServerTool.WebSearch; use OpenAI Responses API or ServerTool.raw(...)"`) |
| `CodeExecution` | `{"type":"code_interpreter","container":{"type":"auto"}}` | `{"type":"code_execution_20250522","name":"code_execution"}` (+ auto-merge `anthropic-beta: code-execution-2025-05-22` header) | `{"codeExecution":{}}` | **Throws `InvalidRequestException`** |
| `UrlContext` | **Throws `InvalidRequestException`** | **Throws `InvalidRequestException`** | `{"urlContext":{}}` | **Throws `InvalidRequestException`** |
| `Raw(spec)` | `spec.deepCopy()` appended to `tools[]` | `spec.deepCopy()` appended to `tools[]` | `spec.deepCopy()` appended to `tools[]` | `spec.deepCopy()` appended to `tools[]` |

- **Anthropic `cache_control` Placement Rule**: In `AnthropicRequestEncoder.appendTools(...)`, attach `cache_control` to the **last client `ToolSpec`** (when client tools exist), NOT onto `ServerTool` entries. This keeps the client tool prefix cached even when server tools are toggled and prevents Anthropic API rejections on server tool types that disallow `cache_control`.
- **Gemini `hasTools` + `ResponseFormat` Rule**: Treat `hasTools = !request.tools().isEmpty() || !request.serverTools().isEmpty()` so combining `serverTools` with `ResponseFormat.JsonObject`/`JsonSchema` safely degrades to prompt instructions instead of triggering Gemini HTTP 400.

### 6.4 Response-Side Parsing: Zero Fake `ToolCallBlock` + Unified `AssistantMessage.metadata()`

1. **Standardized Metadata Keys** (public constants on `Message.AssistantMessage`):
   - `public static final String META_CITATIONS = "citations";` — `List<Map<String, Object>>` normalized across OpenAI Responses, Anthropic Messages, and Google Gemini. Each entry is an unmodifiable map containing available fields from: `type`, `url`, `title`, `citedText`, `fileId`, `filename`, `startIndex`, `endIndex`.
   - `public static final String META_GROUNDING_METADATA = "groundingMetadata";` — unmodifiable `Map<String, Object>` holding Gemini's raw `groundingMetadata` (and `urlContextMetadata` if present).
   - `public static final String META_SERVER_TOOL_RESULTS = "serverToolResults";` — unmodifiable `List<Map<String, Object>>` recording provider-executed tool items for audit/UI inspection without touching `Message.content()`.
   - Add overload `TransportSupport.finalizeChatResponse(..., Map<String, Object> extraMetadata)` that merges `extraMetadata` with `assistantMetadata(providerId, model)` (always preserving `"provider"`, `"model"`, `"protocol"` so `MessageTransformer` invariants stay intact). Existing 7-arg `finalizeChatResponse(...)` delegates with `Map.of()`.
2. **Protocol-Specific Parsing Rules (Streaming & Non-Streaming)**:
   - **`OpenAiResponsesProvider`**:
     - Only `item.type == "function_call"` creates `ContentBlock.ToolCallBlock` and emits `StreamEvent.ToolCallStart/Delta/End`.
     - Server tool items (`"web_search_call"`, `"code_interpreter_call"`, `"file_search_call"`, `"mcp_call"`, `"image_generation_call"`) are **never** added to `ContentBlock`s; completed items are recorded in `serverToolResults`.
     - Extract `annotations[]` from `output_text` parts in `complete()`, from `response.output_text.annotation.added` events, and from `response.output_item.done` / `response.completed` backfill (deduplicated) into `META_CITATIONS` (`url_citation` → `{type, url, title, startIndex, endIndex}`; `file_citation` → `{type, fileId, filename, startIndex}`).
   - **`AnthropicMessagesProvider`**:
     - Only `type == "tool_use"` creates `ContentBlock.ToolCallBlock` and emits `StreamEvent.ToolCallStart/Delta/End`.
     - Server tool blocks (`"server_tool_use"`, `"web_search_tool_result"`, `"code_execution_tool_result"`, `"bash_code_execution_tool_result"`, `"text_editor_code_execution_tool_result"`, `"mcp_tool_use"`, `"mcp_tool_result"`) are **never** converted into `ToolCallBlock`; recorded in `serverToolResults`.
     - Extract `citations[]` from `"text"` blocks in `complete()`, from `content_block_start` initial citations, and from streaming `content_block_delta` events where `delta.type == "citations_delta"` (`delta.get("citation")`) into `META_CITATIONS` (`type`, `url`, `title`, `citedText` from `cited_text`, and index/page fields when present).
   - **`GoogleGeminiProvider`**:
     - Only `part.has("functionCall")` creates `ContentBlock.ToolCallBlock`.
     - Parts containing `"executableCode"` or `"codeExecutionResult"` are **never** converted into `ToolCallBlock`; recorded in `serverToolResults`.
     - Capture candidate-level `groundingMetadata` (and `urlContextMetadata` if present) across chunks (retaining latest non-empty object), store deep-converted immutable map under `META_GROUNDING_METADATA`, and project `groundingMetadata.groundingChunks[]` (`web.uri` → `url`, `web.title` → `title`, `type: "grounding_chunk"`) into `META_CITATIONS` so downstream consumers have one portable citations schema across all three vendors!
   - **Loop Safety Invariant**: Because server tool executions never produce `ContentBlock.ToolCallBlock`, `hasToolCalls` remains `false` (unless the model also invoked a real client `ToolSpec`), yielding `StopReason.END_TURN` so `AgentLoop` terminates cleanly without attempting local execution of server tools.

---

## 7. Deliverable 5: `ModelCatalog` Externalized JSON, Layered Overrides & Smart Lookup

### 7.1 Externalized Resource (`core/openhusky-ai/src/main/resources/META-INF/openhusky/models.json`)

- Bundled in `openhusky-ai.jar`, 100% offline, zero network calls.
- Supports both wrapped object form (`{"schemaVersion": 1, "models": [...]}`) and bare JSON array form (`[...]`) for operator convenience:
  ```json
  {
    "schemaVersion": 1,
    "models": [
      {
        "id": "claude-sonnet-4-5-20250929",
        "provider": "anthropic",
        "protocol": "ANTHROPIC_MESSAGES",
        "contextWindow": 200000,
        "maxOutputTokens": 64000,
        "capabilities": {
          "toolCalling": true,
          "thinking": true,
          "vision": true,
          "promptCaching": true
        },
        "pricing": {
          "inputPerMillionUsd": 3.00,
          "outputPerMillionUsd": 15.00,
          "cacheReadPerMillionUsd": 0.30,
          "cacheWritePerMillionUsd": 3.75
        },
        "aliases": ["claude-sonnet-4-5", "claude-sonnet-4.5"]
      }
    ]
  }
  ```
- **Included Built-in Model Families** (100% preserving all 19 existing built-in IDs + adding 2025–2026 mainstream & Chinese cloud models):
  - **OpenAI**: `gpt-4o`, `gpt-4o-mini`, `gpt-4.1`, `gpt-4.1-mini`, `gpt-4.1-nano`, `gpt-5`, `gpt-5-mini`, `gpt-5-nano`, `o3`, `o3-mini`, `o4-mini`
  - **Anthropic**: `claude-sonnet-4-20250514`, `claude-opus-4-20250514`, `claude-opus-4-1-20250805`, `claude-sonnet-4-5-20250929`, `claude-haiku-4-5-20251001`, `claude-3-7-sonnet-20250219`, `claude-3-5-sonnet-20241022`, `claude-3-5-haiku-20241022` (with undated aliases such as `claude-sonnet-4`, `claude-sonnet-4-0`, `claude-opus-4`, `claude-sonnet-4-5`, `claude-haiku-4-5`, `claude-3-7-sonnet-latest`)
  - **Google Gemini**: `gemini-2.5-pro`, `gemini-2.5-flash`, `gemini-2.5-flash-lite`, `gemini-2.0-flash`
  - **DeepSeek**: `deepseek-chat`, `deepseek-reasoner`
  - **Qwen / DashScope**: `qwen3-max`, `qwen-plus`, `qwen-turbo`, `qwen-max`, `qwq-plus`, `qwen3-coder-plus`
  - **Zhipu GLM**: `glm-4.5`, `glm-4.5-air`, `glm-4-plus`, `glm-4-flash`
  - **Volcengine Ark (Doubao)**: `doubao-seed-1-6-250615`, `doubao-seed-1-6-thinking-250615`, `doubao-seed-1-6-flash-250615`, `doubao-1-5-pro-32k-250115`, `doubao-1-5-thinking-pro-250415` (with undated aliases such as `doubao-seed-1-6`, `doubao-seed-1-6-thinking`, `doubao-1-5-pro-32k`)
  - **Mistral**: `mistral-large-latest`, `mistral-medium-latest`, `codestral-latest`
- **Lazy Static Cache (`DefaultsHolder` Idiom)**:
  - `ModelCatalog.defaults()` lazily loads and validates `META-INF/openhusky/models.json` once via `DefaultsHolder.SNAPSHOT` (using `ProviderConfig.sharedObjectMapper()`), then constructs a fresh thread-safe `ModelCatalog` copy so per-instance `register(...)` / `mergeFromJson(...)` mutations never pollute global defaults.

### 7.2 Layered Override APIs (`ModelCatalog` & `ModelSpec`)

```java
public final class ModelCatalog {
    public static final String DEFAULT_RESOURCE_PATH = "META-INF/openhusky/models.json";

    public static ModelCatalog defaults();
    public static ModelCatalog empty();

    public static ModelCatalog fromJson(String json);
    public static ModelCatalog fromJson(InputStream in) throws IOException;
    public static ModelCatalog fromJson(Path path) throws IOException;

    /** Atomically validates and upserts all models & aliases from JSON into this catalog. Returns {@code this}. */
    public ModelCatalog mergeFromJson(String json);
    public ModelCatalog mergeFromJson(InputStream in) throws IOException;
    public ModelCatalog mergeFromJson(Path path) throws IOException;

    public Optional<ModelSpec> find(String modelId);
    public ModelSpec require(String modelId);
    public void register(ModelSpec spec);
    public Collection<ModelSpec> all();
    public CostBreakdown calculateCost(ModelSpec spec, TokenUsage usage);
    public CostBreakdown calculateCost(String modelId, TokenUsage usage);
}
```

- **Atomic All-or-Nothing Merge**: `mergeFromJson(...)` parses and validates the entire JSON payload into a staging list before acquiring the catalog's short update `ReentrantLock` to apply all upserts. Malformed JSON or invalid model fields throw `IllegalArgumentException` (I/O errors throw `IOException`) without partially mutating the catalog.
- **Deterministic Ordering**: Store internal catalog state using thread-safe volatile snapshot or `ConcurrentHashMap` + `ReentrantLock` on writes (keeping `all()` deterministic in insertion/override order).
- **Additive Helper on `ModelSpec`**:
  ```java
  /** Returns a copy of this spec with a different wire model ID (or {@code this} if already equal). */
  public ModelSpec withId(String newId) { ... }
  ```
  - **Critical Spring Boot Compatibility Fix (`OpenHuskyAutoConfiguration.java:186-200`)**:
    - Previously, `openhusky.provider.model=openai/gpt-4o` (for OpenRouter / LiteLLM) missed `ModelCatalog.defaults().find("openai/gpt-4o")` and fell back to `ModelSpec.custom("openai/gpt-4o", ...)`.
    - With smart prefix resolution, `ModelCatalog.defaults().find("openai/gpt-4o")` now matches canonical `ModelSpec("gpt-4o", ...)`.
    - `OpenHuskyAutoConfiguration.openHuskyModelSpec(...)` MUST preserve `trimmedId` via `catalogSpec.withId(trimmedId)` so OpenRouter / LiteLLM deployments gain GPT-4o's exact context window, capabilities, and pricing **while still sending `"model": "openai/gpt-4o"` over the wire**!

### 7.3 Three-Tier Smart Resolution in `ModelCatalog.find(String modelId)`

Given trimmed non-blank `id` (all reads lock-free / thread-safe; `calculateCost(String, TokenUsage)` automatically inherits this resolution):

1. **Tier 1 — Exact & Registered Alias Match (Highest Priority)**:
   - `models.get(id)` → if present, return immediately! (Guarantees custom `register(...)` entries — even gateway-prefixed ones like `catalog.register(customSpec("openai/gpt-4o", ...))` — ALWAYS win over built-in normalization.)
   - Case-insensitive exact ID lookup (`lowercaseIdIndex.get(lower)`), then explicit alias lookup (`aliasIndex.get(lower)`).
2. **Tier 2 — Strip Known Gateway / Cloud / Regional Prefixes & Route Suffixes**:
   - Iteratively strip (bounded loop, max 4 iterations) known routing prefixes (case-insensitive allowlist):
     - Slash prefixes: `openrouter/`, `litellm/`, `openai/`, `anthropic/`, `google/`, `gemini/`, `vertex_ai/`, `vertex/`, `azure/`, `azure_ai/`, `bedrock/`, `deepseek/`, `qwen/`, `dashscope/`, `zhipu/`, `zai/`, `volcengine/`, `ark/`, `mistral/`, `ollama/`, `vllm/`, `publishers/google/models/`, `models/`
     - Regional dot prefixes: `us.`, `eu.`, `ap.`, `global.`, `us-gov.`
     - Provider dot prefixes: `anthropic.`, `openai.`, `google.`, `deepseek.`, `mistral.`
   - Strip known route/version suffixes (case-insensitive):
     - OpenRouter tags: `:free`, `:beta`, `:extended`, `:thinking`, `:nitro`, `:floor`, `:online`
     - Bedrock version tags: `-v\d+:\d+$` (e.g., `-v1:0`, `-v2:0`)
   - Retry Tier 1 lookup on the stripped candidate.
   - *Examples*:
     - `openai/gpt-4o` → `gpt-4o`
     - `openrouter/anthropic/claude-sonnet-4-5:thinking` → `claude-sonnet-4-5` → `claude-sonnet-4-5-20250929`
     - `us.anthropic.claude-sonnet-4-20250514-v1:0` → `claude-sonnet-4-20250514`
     - `publishers/google/models/gemini-2.5-pro` → `gemini-2.5-pro`
3. **Tier 3 — Snapshot Date Suffix Normalization & Undated Base Fallback**:
   - Strip trailing snapshot suffixes from the Tier 2 candidate using pre-compiled `static final Pattern`s:
     - ISO date: `-\d{4}-\d{2}-\d{2}$` (e.g., `gpt-4o-2024-11-20` → `gpt-4o`, `gpt-4.1-2025-04-14` → `gpt-4.1`, `o3-2025-04-16` → `o3`)
     - Compact 8-digit date: `-\d{8}$` (e.g., `claude-sonnet-4-5-20251015` → `claude-sonnet-4-5`)
     - Compact 6-digit date: `-\d{6}$` (e.g., `doubao-seed-1-6-250801` → `doubao-seed-1-6`)
     - Preview/exp date: `-(?:preview|exp)-\d{2}-\d{2}$` (e.g., `gemini-2.5-pro-preview-05-06` → `gemini-2.5-pro`)
     - Trailing `-latest` (e.g., `gpt-4o-latest` → `gpt-4o`)
   - Retry Tier 1 lookup on the normalized base; if still not found, check `undatedBaseIndex.get(baseLower)` (which maps any dated catalog entry's stripped base to the lexicographically newest dated entry registered in the catalog).
   - Never fall back to arbitrary substring matching — unknown models like `"my-custom-finetune-v1"` cleanly return `Optional.empty()`.

---

## 8. Security & Architectural Invariants Checklist

1. **Zero Secret Leakage**:
   - `RequestAuth` header maps and token values are NEVER logged or interpolated into exception messages.
   - `RequestContext.toString()` prints only `bodyBytes=<len>`, never raw request bytes.
   - Vertex AI Express Mode authenticates strictly via `x-goog-api-key` HTTP header, never URL query parameters (`?key=`).
   - Azure OpenAI API Key mode uses `api-key` header and suppresses `Authorization: Bearer` via `RequestAuth`.
2. **Fail-Closed Validation Everywhere**:
   - `RequestAuth.bearer` / `header` reject `null`/blank tokens with `AuthException` (non-retryable).
   - `DocumentBlock` enforces exactly one source (`base64Data` | `url` | `fileId`) and requires `mediaType` for `base64Data`.
   - Unsupported `DocumentBlock` sources (e.g., `url` on OpenAI Chat Completions, opaque `fileId` on Gemini, missing `mediaType` on non-inferrable Gemini `fileData` URL) and unsupported portable `ServerTool`s throw explicit `InvalidRequestException` — **zero silent dropping**.
   - `Providers.vertexAiGemini` validates `project` and `location` against a strict safe-identifier regex to prevent URL path injection.
3. **Zero Fake Tool Calls**:
   - Provider-executed server tools (`web_search_call`, `code_interpreter_call`, `server_tool_use`, `executableCode`, etc.) NEVER construct `ContentBlock.ToolCallBlock` or emit `StreamEvent.ToolCall*`.
4. **Virtual-Thread & JDK 17 Safety**:
   - Zero `synchronized` blocks across I/O; `ModelCatalog` write lock uses `ReentrantLock` (never held during `InputStream`/`Path` file reads — parse first, lock only to swap/upsert).
   - Zero JDK 18–21+ API calls; all sealed-type dispatches use Java 17 `if (x instanceof Sub s) ... else ...`.
5. **ArchUnit & Zero-Dependency Compliance**:
   - Zero new dependencies in any `pom.xml`.
   - All 13 existing ArchUnit guardrail test suites remain 100% green.

---

## 9. Phased Implementation Plan

### Phase 1 — `RequestAuth` SPI & Cloud Gateways (`core/openhusky-ai`)
- Add `RequestAuth` (`RequestContext`, `bearer`, `header`, `dynamicHeaders`, `none`).
- Upgrade `ProviderConfig` to 13-arg record (+ 12-arg compat constructor, `Builder.requestAuth`).
- Wire `RequestAuth` into `TransportSupport.dispatchRequest` / `mergeHeaders` and suppress static `apiKey` headers across `TransportSupport.bearerAuthHeaders`, `AnthropicMessagesProvider.buildHeaders`, and `GoogleGeminiProvider.buildAuthHeaders`.
- Upgrade `GoogleGeminiProvider.resolveGeminiEndpoint` for Vertex AI templates/prefixes.
- Add `OpenAiCompat.ThinkingFormat.VOLCENGINE_THINKING`, `OpenAiCompat.volcengineArk()`, and Azure/Ark `autoDetect(...)` rules.
- Add `Providers.azureOpenAi*`, `Providers.vertexAiGemini*`, and `Providers.volcengineArk*`.
- Fix all 4 encoders to pass `new MessageTransformer.Target(model.protocol(), config.providerId(), model.id())`.

### Phase 2 — `ContentBlock.DocumentBlock` & Full Downstream Sync
- Add `ContentBlock.DocumentBlock` in `core/openhusky-ai` and wire all 4 request encoders (+ Anthropic `files-api-2025-04-14` auto-beta header) and `RetryInterceptor.isEmptyResponse`.
- Synchronize all downstream modules in one atomic wave:
  - `core/openhusky-session`: `SessionJsonCodec`, `SessionProjector`
  - `core/openhusky-core`: `HeuristicTokenEstimator`, `StructuredCompactor`, `OutputOffloadToolInterceptor`
  - `protocols/openhusky-otel`: `OtelGenAiContentMapper`
  - `protocols/openhusky-a2a`: `A2aMessageMapper` (bidirectional `FilePart` ↔ `DocumentBlock`)
  - `protocols/openhusky-agui`: `AgUiRunInput`, `AgUiSessionProjector`
  - `extensions/openhusky-eval`: `AtifTrajectoryExporter`, `OpenAiJsonlTrajectoryExporter`
  - `openhusky-harness`: `HarnessSessionViewMapper`, `HarnessSessionEventRecorder`

### Phase 3 — `ServerTool` & `ChatRequest.serverTools`
- Add `ServerTool` and upgrade `ChatRequest` to 13-arg record (+ 12-arg compat constructor, `Builder`, `toBuilder`, `withModel`).
- Append `serverTools` safely in all 4 request encoders (fail-closed `InvalidRequestException` on unsupported portable tools; Anthropic `code-execution-2025-05-22` auto-beta header).
- Upgrade `TransportSupport.finalizeChatResponse` with `extraMetadata` overload and extract `citations` / `groundingMetadata` / `serverToolResults` in `OpenAiResponsesProvider`, `AnthropicMessagesProvider`, and `GoogleGeminiProvider` without creating fake `ToolCallBlock`s.
- Update `AgentRuntime`, `RunOptions`, `EffectiveRunConfig`, and `ModelStepExecutor` in `core/openhusky-core` to forward `serverTools` (cleared to `List.of()` when `forceNoTools == true`).
- Update `RecordedRequest` (+ 10-arg compat constructor) and `TrajectoryCodec` (`ServerToolMixIn`) in `extensions/openhusky-eval`.

### Phase 4 — Externalized `ModelCatalog` JSON & Smart Prefix/Alias Resolution
- Create `core/openhusky-ai/src/main/resources/META-INF/openhusky/models.json`.
- Refactor `ModelCatalog` to lazy-load & cache `DefaultsHolder`, add `fromJson` / `mergeFromJson` (`String`, `InputStream`, `Path`), and implement 3-tier `find(String)` resolution.
- Add `ModelSpec.withId(String)` and update `OpenHuskyAutoConfiguration.openHuskyModelSpec` to preserve configured wire model IDs.

---

## 10. Verification & Offline Test Matrix

All tests MUST run **100% offline** (pure JDK `com.sun.net.httpserver.HttpServer` wire tests, zero external network or CLI tools) under `./mvnw -B -ntp test` on **both JDK 17 and JDK 21**:

| Deliverable | Test Class / Scope | Mandatory Offline Test Cases |
| :--- | :--- | :--- |
| **1. `RequestAuth` SPI** | `RequestAuthTest` (`openhusky-ai`) | (1) `bearer`/`header`/`dynamicHeaders`/`none` factories; bearer strips duplicate `"Bearer "` prefix and fails closed with `AuthException` on null/blank token; (2) Dynamic token refresh invoked on every `RetryInterceptor` retry attempt; (3) Custom HMAC signer reads exact `RequestContext(providerId, "POST", uri, body)` bytes; (4) Dual-auth suppression verified across OpenAI Chat, OpenAI Responses, Anthropic (keeps `anthropic-version`, omits `x-api-key`), and Gemini (omits `x-goog-api-key`) when both `apiKey` and `requestAuth` are set; (5) Precedence verified (`extraHeaders > requestAuth > defaultHeaders > protocolHeaders`); (6) `AuthException` never leaks credential strings; (7) Legacy 12-arg `ProviderConfig` constructor compiles and works identically. |
| **2. Cloud Gateways** | `CloudGatewayProvidersTest` (`openhusky-ai`) | (1) Azure OpenAI v1 Chat & Responses normalize host / `/openai` / `/openai/v1` and emit `api-key` header (no `Authorization`) or Entra ID Bearer via `RequestAuth`; (2) Azure Legacy Deployment formats `/openai/deployments/{deployment}/chat/completions?api-version=...`; (3) Vertex AI Gemini resolves regional (`us-central1-aiplatform.googleapis.com`), global (`aiplatform.googleapis.com`), Express Mode (`/v1/publishers/google/models/{model}` + `x-goog-api-key`), and custom `/publishers/google` proxy URLs for both `stream()` and `complete()`; rejects unsafe project/location path injection; (4) Multi-turn `thoughtSignature` (Vertex AI) and `reasoning.encrypted_content` (Azure Responses) survive Turn 2 when using `ModelCatalog` specs (`provider="google"`/`"openai"`); (5) Volcengine Ark resolves `/api/v3/chat/completions`, auto-detects `OpenAiCompat.volcengineArk()`, emits `thinking: {type: enabled|disabled}` appropriately for thinking vs non-thinking models. |
| **3. `DocumentBlock`** | `DocumentBlockWireTest` (`openhusky-ai`) + downstream tests across `session`, `core`, `otel`, `a2a`, `agui`, `eval`, `harness` | (1) Compact constructor rejects 0 or >1 sources and rejects `base64Data` without `mediaType`; (2) All 4 encoders wire-tested for `base64Data`, `url`, `fileId` in both `UserMessage` and `ToolResultBlock` (including Anthropic `text/plain` decoding, Anthropic `files-api-2025-04-14` auto-beta header, and fail-closed `InvalidRequestException` on OpenAI Chat `url`, Gemini opaque `fileId`, and Gemini unknown-MIME URL); (3) `RetryInterceptor.isEmptyResponse`, `SessionJsonCodec` round-trip, `SessionProjector` search indexing, `HeuristicTokenEstimator` O(1) sizing, `StructuredCompactor` transcript formatting, `OtelGenAiContentMapper` `uri`/`file`/`blob`, `A2aMessageMapper` bidirectional `FilePart`, `AgUiRunInput`/`AgUiSessionProjector`, `eval` exporters, and `HarnessSessionViewMapper`/`HarnessSessionEventRecorder` all pass with zero `Unhandled ContentBlock` errors. |
| **4. `ServerTool`** | `ServerToolWireTest` (`openhusky-ai`), `TrajectoryCodecTest` (`openhusky-eval`) | (1) Coexistence of client `ToolSpec` + `ServerTool` (`WebSearch`, `CodeExecution`, `UrlContext`, `Raw`) in `"tools"` array without overwriting client tools; (2) Fail-closed `InvalidRequestException` on unsupported portable variants (e.g., `WebSearch` on OpenAI Chat, `UrlContext` on OpenAI Responses/Anthropic); (3) Anthropic `cache_control` stays on last client `ToolSpec`, auto-merges `code-execution-2025-05-22` beta header; (4) Streaming & non-streaming responses with OpenAI `web_search_call` + `annotations`, Anthropic `server_tool_use` + `citations_delta`, and Gemini `executableCode` + `groundingMetadata` produce ZERO `ToolCallBlock`s (`StopReason.END_TURN`) and populate `AssistantMessage.metadata()` (`citations`, `groundingMetadata`, `serverToolResults`); (5) Legacy 12-arg `ChatRequest` and 10-arg `RecordedRequest` constructors remain backward-compatible; `TrajectoryCodec` round-trips `serverTools`. |
| **5. `ModelCatalog`** | `ModelCatalogTest` (`openhusky-ai`), `OpenHuskyAutoConfigurationTest` (`spring-boot-starter`) | (1) `ModelCatalog.defaults()` loads `META-INF/openhusky/models.json` offline, preserves all 19 legacy IDs plus new 2025–2026 OpenAI/Anthropic/Gemini/Qwen/GLM/Ark/Mistral models, and isolates per-instance mutations; (2) `fromJson` & `mergeFromJson` (`String`, `InputStream`, `Path`) support both wrapped and array JSON, override built-in pricing/limits, and fail atomically on invalid JSON without corrupting existing catalog; (3) 3-tier resolution tested for `openai/gpt-4o`, `openrouter/anthropic/claude-sonnet-4-5:thinking`, `us.anthropic.claude-sonnet-4-20250514-v1:0`, `publishers/google/models/gemini-2.5-pro`, `gpt-4o-2024-11-20`, `claude-sonnet-4-5`, `doubao-seed-1-6`; (4) Custom `register(...)` exact entry overrides prefix stripping; (5) `calculateCost("openai/gpt-4o-2024-11-20", usage)` computes non-zero cost; (6) `OpenHuskyAutoConfiguration` preserves `"openai/gpt-4o"` as `ModelSpec.id()` while inheriting GPT-4o's context window/pricing. |
| **6. Guardrails & JDK 17/21** | Full `./mvnw -B -ntp test` | All 19 reactor modules and all 13 ArchUnit guardrail suites pass cleanly on JDK 17 and JDK 21. |

---

## 11. Resolved Design Decisions

All three review boundary choices have been resolved cleanly before implementation:

1. **`ModelCatalog.find(modelId)` Returned `ModelSpec.id()` Semantics** (§7.2): `find("openai/gpt-4o")` returns the canonical catalog `ModelSpec` (`id = "gpt-4o"`), paired with `ModelSpec.withId(String)` and preserving the user's configured wire ID in `OpenHuskyAutoConfiguration`.
2. **`ServerTool` Pass-Through on `AgentRuntime` / `RunOptions`** (§6.2): Included in RFC-021 so `AgentRuntime` users can configure `ServerTool.webSearch()` / `urlContext()` / `raw(...)` directly without boilerplate `StepInterceptor` glue, while honoring `forceNoTools == true`.
3. **Anthropic Auto-Beta Header Injection (`files-api-2025-04-14`, `code-execution-2025-05-22`)** (§5.2, §6.3): Enabled automatically via deduplicated comma-merge with any caller-supplied `anthropic-beta` header, ensuring out-of-the-box success.
