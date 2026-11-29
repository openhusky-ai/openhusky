# RFC-007: `openhusky-mcp` — Pure JDK 21 MCP Client & `openhusky-core` Tool Bridge

- **Status**: Approved for Implementation
- **Module**: `openhusky-mcp` (new Maven module depending ONLY on `openhusky-core`, `jackson-databind`, `slf4j-api`)
- **Spec Alignment**: Model Context Protocol (`2025-11-25` primary, backward-compatible with `2025-06-18` / `2025-03-26` / `2024-11-05`)
- **Non-Negotiable Constraints**: Pure JDK 21 LTS (Virtual Threads, `java.net.http.HttpClient`, `ProcessBuilder`, `record`, `sealed interface`), zero Spring, zero Project Reactor, zero Netty, zero JDBC, zero `io.modelcontextprotocol.sdk`.

---

## 1. Module & Maven Layout

1. Register `<module>openhusky-mcp</module>` in root `pom.xml` (after `openhusky-core`, before `openhusky-examples`) and add `dev.openhusky:openhusky-mcp:${project.version}` in `<dependencyManagement>`.
2. `openhusky-mcp/pom.xml`:
   - Dependencies:
     - `dev.openhusky:openhusky-core` (compile)
     - `com.fasterxml.jackson.core:jackson-databind` (compile)
     - `org.slf4j:slf4j-api` (compile)
     - `org.junit.jupiter:junit-jupiter` (test)
     - `ch.qos.logback:logback-classic` (test)
     - `com.tngtech.archunit:archunit-junit5` (test — for `McpArchitectureGuardrailTest` enforcing zero Spring / Reactor / Netty / JDBC / LangGraph4j!)
3. Package: `dev.openhusky.mcp`

---

## 2. File & Component Specification

### 2.1 `McpException`
- `public class McpException extends RuntimeException`
- Optional structured fields:
  - `Integer jsonRpcCode` (`null` for transport/HTTP errors)
  - `Integer httpStatus` (`null` for stdio / JSON-RPC errors)
- Constructors: `(String message)`, `(String message, Throwable cause)`, `(String message, Integer jsonRpcCode, Integer httpStatus, Throwable cause)`.

### 2.2 `McpProtocol`
- `public final class McpProtocol` (constants & JSON-RPC 2.0 wire helpers):
  - `public static final String LATEST_PROTOCOL_VERSION = "2025-11-25";`
  - `public static final String JSONRPC_VERSION = "2.0";`
  - `public static final String HEADER_SESSION_ID = "Mcp-Session-Id";`
  - `public static final String HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version";`
  - `public static final String ACCEPT_STREAMABLE_HTTP = "application/json, text/event-stream";`
  - Shared static `ObjectMapper` (`ProviderConfig.sharedObjectMapper()`).
  - Helpers to build JSON-RPC 2.0 request `ObjectNode` (`jsonrpc`, `id`, `method`, optional `params`) and notification `ObjectNode` (`jsonrpc`, `method`, optional `params`).

### 2.3 `McpModels`
- `public final class McpModels` holding immutable `record`s:
  1. `ServerInfo(String name, String version, String protocolVersion, String instructions, ServerCapabilities capabilities)`
  2. `ServerCapabilities(boolean tools, boolean toolsListChanged, boolean resources, boolean resourcesListChanged, boolean prompts, boolean promptsListChanged)`
  3. `ToolAnnotations(String title, Boolean readOnlyHint, Boolean destructiveHint, Boolean idempotentHint, Boolean openWorldHint)`:
     - Helper `public boolean isReadOnly() { return Boolean.TRUE.equals(readOnlyHint); }`
     - Helper `public boolean isDestructive() { return Boolean.TRUE.equals(destructiveHint); }`
  4. `ToolDefinition(String name, String description, JsonNode inputSchema, ToolAnnotations annotations)`
  5. `ContentItem`: sealed interface representing MCP tool/resource/prompt content items:
     - `record TextItem(String text) implements ContentItem`
     - `record ImageItem(String data, String mimeType) implements ContentItem`
     - `record AudioItem(String data, String mimeType) implements ContentItem`
     - `record EmbeddedResourceItem(String uri, String mimeType, String text, String blob) implements ContentItem`
     - `record ResourceLinkItem(String uri, String name, String description, String mimeType) implements ContentItem`
  6. `CallToolResult(List<ContentItem> content, JsonNode structuredContent, boolean isError)`
  7. `ResourceInfo(String uri, String name, String description, String mimeType)`
  8. `ResourceTemplate(String uriTemplate, String name, String description, String mimeType)`
  9. `ResourceContent(String uri, String mimeType, String text, String blob)`
  10. `PromptArgument(String name, String description, boolean required)`
  11. `PromptInfo(String name, String description, List<PromptArgument> arguments)`
  12. `PromptMessage(String role, ContentItem content)`
  13. `PromptResult(String description, List<PromptMessage> messages)`
  14. `ProgressNotification(String progressToken, double progress, Double total, String message)`

### 2.4 `McpTransport` (Single Internal Transport SPI)
```java
public interface McpTransport extends AutoCloseable {

    record Response(JsonNode result, JsonNode error) {
        public boolean isError() { return error != null && !error.isNull(); }
    }

    /**
     * Starts underlying resources (e.g. spawns child process for stdio). Idempotent.
     */
    void start();

    /**
     * Sends a JSON-RPC 2.0 request and awaits its matching response, respecting {@code timeout} and {@code signal}.
     */
    Response sendRequest(long requestId,
                         String method,
                         JsonNode params,
                         Duration timeout,
                         AbortSignal signal,
                         Consumer<JsonNode> onNotification);

    /**
     * Sends a JSON-RPC 2.0 notification (no response expected).
     */
    void sendNotification(String method, JsonNode params);

    /**
     * Registers a handler for unsolicited server-to-client notifications (e.g. notifications/tools/list_changed).
     */
    void setNotificationHandler(Consumer<JsonNode> handler);

    /**
     * Updates the negotiated MCP protocol version (used by Streamable HTTP to populate MCP-Protocol-Version header).
     */
    default void setProtocolVersion(String protocolVersion) {}

    /**
     * Hook invoked when a Streamable HTTP transport receives HTTP 404 for a stale Mcp-Session-Id.
     * Allows McpClient to transparently re-run initialize() and retry once.
     */
    default void setSessionExpiredHandler(Runnable onSessionExpired) {}

    @Override
    void close();
}
```

### 2.5 `StdioMcpTransport` (`implements McpTransport`)
- Builder: `StdioMcpTransport.builder(List<String> command)`
  - `.environment(Map<String, String>)`
  - `.workingDirectory(Path)`
  - `.shutdownGracePeriod(Duration)` (default `2s`)
- Implementation:
  - Uses `ProcessBuilder(command)` (inherits parent env + overlays custom `env`, optional `workingDirectory`).
  - Uses a `ReentrantLock writeLock` around writing UTF-8 single-line JSON + `\n` + `flush()` to process `stdin` (never `synchronized` across I/O!).
  - Spawns 2 Virtual Threads on `start()`:
    1. **stdout reader**: reads line-by-line via `BufferedReader`, parses each non-blank JSON line:
       - If it has `"id"` and (`"result"` or `"error"`): completes matching `CompletableFuture<Response>` in `pendingRequests` map.
       - If it has `"method"` and no `"id"` (server-to-client notification): dispatches to per-request notification listener (if `notifications/progress` matches a registered progressToken) AND global `notificationHandler`.
       - If it has `"method"` AND `"id"` (server-to-client request like `ping`): responds cleanly (`{"jsonrpc":"2.0","id":<id>,"result":{}}` for `ping`, or JSON-RPC `-32601 Method not found` for unsupported server requests so the server never hangs!).
       - Non-JSON stdout noise lines (some misbehaving CLI tools print startup banners): log at DEBUG and ignore cleanly instead of crashing the reader thread!
    2. **stderr reader**: reads lines into a bounded ring buffer (last 64 lines) and logs at DEBUG; when process exits unexpectedly, fails all `pendingRequests` with an `McpException` containing the exit code and recent stderr lines!
  - `sendRequest(...)`:
    - Registers `AbortSignal.onAbort(...)` so aborting completes the pending future exceptionally with `AbortSignal.AbortedException` and detaches the listener in `finally`!
    - Awaits `future.get(timeout)` cleanly.
  - `close()`:
    - Idempotent via `AtomicBoolean closed`.
    - Fails any remaining `pendingRequests` cleanly, closes `stdin`, waits up to `shutdownGracePeriod` for exit, then `destroyForcibly()`.

### 2.6 `StreamableHttpMcpTransport` (`implements McpTransport`)
- Builder: `StreamableHttpMcpTransport.builder(String endpointUrl)`
  - `.headers(Map<String, String>)`
  - `.connectTimeout(Duration)` (default `15s`)
  - `.requestTimeout(Duration)` (default `60s`)
  - `.proxySelector(ProxySelector)` (defaults to `EnvProxySelector.fromSystemEnv()`)
- Implementation (pure JDK 21 `java.net.http.HttpClient` + `dev.openhusky.ai.transport.SseReader`):
  - Maintains `volatile String sessionId` and `volatile String protocolVersion` (initially `McpProtocol.LATEST_PROTOCOL_VERSION`).
  - `sendRequest(...)`:
    - Sends HTTP `POST` to `endpointUrl` with:
      - `Content-Type: application/json`
      - `Accept: application/json, text/event-stream`
      - `MCP-Protocol-Version: <protocolVersion>` (once set/negotiated)
      - `Mcp-Session-Id: <sessionId>` (if non-null)
      - All configured custom headers
    - Captures `Mcp-Session-Id` response header (case-insensitive) whenever returned by the server (e.g., on `initialize`).
    - **HTTP 404 stale session handling**:
      - If status is `404` AND `sessionId != null` AND `!"initialize".equals(method)` AND `sessionExpiredHandler != null`:
        - Clears `sessionId = null`, invokes `sessionExpiredHandler.run()` (under a `ReentrantLock` so concurrent callers don't stampede re-init!), and retries the POST **once** with the new `sessionId`!
    - Non-2xx status: reads response body (bounded) and throws `McpException("MCP HTTP error (" + status + "): " + body, null, status, null)`.
    - **Response Content-Type branching**:
      - `text/event-stream`: streams using `SseReader.read(bodyStream, effectiveSignal, sseEvent -> ...)`!
        - Registers `effectiveSignal.onAbort(...)` to close `bodyStream` immediately for sub-millisecond cancellation!
        - For each non-blank SSE `data`: parses JSON; if it's a notification (has `method`, no `id`), dispatches to `onNotification` and global `notificationHandler`; if it has matching `id`, captures the `Response`.
      - `application/json` (or default): reads JSON body and extracts `Response`.
  - `sendNotification(...)`:
    - Sends HTTP `POST` with JSON-RPC notification payload; accepts `202 Accepted` or any `2xx` cleanly.
  - `close()`:
    - Idempotent; if `sessionId != null`, sends best-effort HTTP `DELETE` to `endpointUrl` with `Mcp-Session-Id` and `MCP-Protocol-Version` headers (ignoring `405 Method Not Allowed` or network errors on shutdown).

### 2.7 `McpClient` (`implements AutoCloseable`)
- Constructors / Factories:
  - `McpClient.stdio(String serverName, List<String> command)`
  - `McpClient.streamableHttp(String serverName, String endpointUrl)`
  - `McpClient.streamableHttp(String serverName, String endpointUrl, Map<String, String> headers)`
  - `McpClient.builder(String serverName, McpTransport transport)`
    - `.clientInfo(String name, String version)` (default `"openhusky-runtime"`, `"0.1.0"`)
    - `.defaultTimeout(Duration)` (default `60s`)
    - `.onToolsChanged(Runnable)`
    - `.build()`
- Lifecycle & Methods:
  - `initialize()` -> calls `transport.start()`, sends JSON-RPC `initialize` with `protocolVersion: "2025-11-25"`, `capabilities: {}`, `clientInfo`, negotiates & stores `ServerInfo`, calls `transport.setProtocolVersion(negotiated)`, sends `notifications/initialized`, wires `transport.setSessionExpiredHandler(this::reinitialize)`. Idempotent (safe to call once; auto-initializes on first RPC if not yet initialized).
  - `serverName()`, `serverInfo()`, `ping()`
  - `listTools()` -> cursor-paginated `tools/list` (`nextCursor` loop with max-page safety guard = 100) returning `List<McpModels.ToolDefinition>`.
  - `callTool(String toolName, Map<String, Object> arguments, Duration timeout, AbortSignal signal, Consumer<McpModels.ProgressNotification> onProgress)` ->
    - Allocates unique `requestId` (`AtomicLong`), attaches `_meta.progressToken` when `onProgress != null`.
    - Registers `signal.onAbort(...)` to fire best-effort `notifications/cancelled` (`{"requestId": id, "reason": ...}`) to the server!
    - Parses `content[]`, `structuredContent`, `isError` into `McpModels.CallToolResult`.
  - `listResources()`, `listResourceTemplates()`, `readResource(String uri)`
  - `listPrompts()`, `getPrompt(String name, Map<String, String> arguments)`
  - `toAgentTools()` / `toAgentTools(McpToolNaming naming)` -> converts all discovered tools into `List<AgentTool>` via `McpToolAdapter`.
  - `close()` -> closes underlying `McpTransport`.

### 2.8 `McpToolNaming` & `McpToolAdapter`
- **`McpToolNaming`** (enum or strategy interface with built-in constants):
  - `MCP_PREFIXED` (default): `mcp__<sanitizedServer>__<sanitizedTool>`
  - `SERVER_PREFIXED`: `<sanitizedServer>__<sanitizedTool>`
  - `RAW`: `<sanitizedTool>`
  - **Strict 3-provider compatibility guarantee**:
    - Sanitizes any character outside `[a-zA-Z0-9_-]` to `_`.
    - Guarantees length `<= 64`: if longer than 64 chars, truncates prefix to 55 chars + `_` + 8-char SHA-256 hex digest of the raw `serverName + "/" + toolName` (deterministic, collision-free, passes OpenAI, Anthropic, AND Gemini!).
- **`McpToolAdapter`** (`public final class McpToolAdapter implements AgentTool`):
  - Wraps `(McpClient client, McpModels.ToolDefinition definition, String exposedName, Duration timeout)`.
  - `spec()` returns `new ToolSpec(exposedName, effectiveDescription, normalizedInputSchema)` (ensuring `inputSchema` defaults to `{"type":"object"}` if missing).
  - `executionMode()`: returns `ToolExecutionMode.PARALLEL_SAFE` when `definition.annotations() != null && definition.annotations().isReadOnly()`, else `ToolExecutionMode.SEQUENTIAL`.
  - `timeout()`: returns configured `timeout` (or `null` to inherit `AgentRuntime.toolTimeout()`).
  - `metadata()`: returns `McpModels.ToolDefinition` (exposing `annotations` for callers/UI).
  - `execute(ToolContext context, Map<String, Object> arguments)`:
    - Calls `client.callTool(definition.name(), arguments, timeout, context.abortSignal(), progress -> context.emitProgress(formatProgress(progress)))`.
    - Maps `CallToolResult` to `ToolResult`:
      - `TextItem` -> `ContentBlock.TextBlock`
      - `ImageItem` -> `ContentBlock.ImageBlock.fromBase64(mimeType, data)`
      - `AudioItem` -> `ContentBlock.TextBlock("[Audio: " + mimeType + "]")`
      - `EmbeddedResourceItem` -> `ContentBlock.TextBlock` (with URI + text/blob summary)
      - `ResourceLinkItem` -> `ContentBlock.TextBlock("[Resource Link: " + name + " (" + uri + ")] ...")`
      - `structuredContent`: stored in `details.put("structuredContent", ...)` (converted to plain Java Map/List via Jackson), and if `content` produced no blocks, serialized as a JSON `TextBlock` so the model always receives it.
      - Always attaches `mcpServer` and `mcpToolName` in `details`.
      - Preserves `isError`.
      - Rethrows `AbortSignal.AbortedException` cleanly; wraps `McpException` into `ToolResult.error(...)`.

### 2.9 `McpServerConfig` & `McpToolkit`
- **`McpServerConfig`**: sealed interface with two variants:
  - `record Stdio(String name, List<String> command, Map<String, String> env, Path workingDirectory, Duration timeout) implements McpServerConfig`
  - `record StreamableHttp(String name, String url, Map<String, String> headers, Duration timeout) implements McpServerConfig`
  - Static JSON loader:
    - `McpServerConfig.parseMcpJson(String json)` / `McpServerConfig.parseMcpJson(String json, Function<String, String> envResolver)`
    - Supports standard `{"mcpServers": { "name": { "command": ..., "args": [...], "env": {...} } | { "url": ..., "headers": {...} } }}` format (also supporting optional `"disabled": true` to skip disabled servers cleanly!).
    - Expands `${VAR_NAME}` placeholders in `args`, `env` values, `url`, and `headers` using `envResolver` (defaults to `System::getenv`; leaves unresolved placeholders empty or throws if `${VAR:?msg}` — simple standard `${VAR}` -> value or empty string, or keep literal if unset? Wait: best practice is replace `${VAR}` when present in env, keep empty or throw? Let's resolve `${VAR}` -> `envResolver.apply(VAR)` if non-null else `""`, and support `${VAR:-default}` syntax cleanly!).
- **`McpToolkit`** (`public final class McpToolkit implements AutoCloseable`):
  - Fluent `Builder`:
    - `.server(McpServerConfig)`
    - `.stdioServer(String name, List<String> command)`
    - `.httpServer(String name, String url, Map<String, String> headers)`
    - `.client(McpClient)` (for custom pre-built clients in tests/apps)
    - `.naming(McpToolNaming)` (default `MCP_PREFIXED`)
    - `.resilientStartup(boolean)` (default `false`: fail-fast; when `true`, logs failed server startup, records failure in `startupErrors()`, and continues loading healthy servers!)
    - `.build()` -> initializes all configured clients and caches discovered `AgentTool`s.
  - Static factories:
    - `McpToolkit.fromJsonFile(Path mcpJsonPath)`
    - `McpToolkit.fromJson(String json)`
  - Accessors:
    - `List<AgentTool> tools()` (flat list ready for `AgentRuntime.Builder.tools(mcp.tools().toArray(AgentTool[]::new))` — ALSO add `AgentRuntime.Builder.tools(Collection<? extends AgentTool>)` convenience overload in `openhusky-core`!)
    - `Optional<McpClient> client(String serverName)`
    - `Map<String, Throwable> startupErrors()`
    - `void refreshAllTools()`
    - `void close()` (closes all clients, suppressing individual close errors so every server cleans up).

### 2.10 Small Ergonomic Addition in `openhusky-core`
- Add `public Builder tools(Collection<? extends AgentTool> tools)` to `AgentRuntime.Builder` so users can write `.tools(mcp.tools())` cleanly in one expression!

---

## 3. Documentation, Guardrails & Verification Plan

1. Add `openhusky-mcp/README.md` and `openhusky-mcp/AGENTS.md` (documenting zero Reactor/Spring/Netty invariant, 64-char tool naming, Fail-Closed security with untrusted MCP annotations, and virtual-thread stdio/HTTP lifecycles).
2. Add `McpArchitectureGuardrailTest` (ArchUnit) inside `openhusky-mcp` enforcing zero Spring, Reactor, Netty, LangGraph4j, or JDBC/SQLite imports in `openhusky-mcp`.
3. Unit & Integration Tests (100% offline, zero external binaries/network required):
   - `StdioMcpTransportTest`: spawns a pure-Java mock MCP server child process (invoking a test main class via `ProcessHandle.current().info().command()` + `java.class.path`), testing `initialize`, `ping`, paginated `tools/list` (`nextCursor`), concurrent out-of-order `tools/call`, `notifications/progress`, `notifications/cancelled` via `AbortSignal`, `notifications/tools/list_changed`, `resources/list` + `resources/read`, `prompts/list` + `prompts/get`, stderr capture on crash, and clean `close()` termination.
   - `StreamableHttpMcpTransportTest`: local JDK `HttpServer` testing direct `application/json` response, request-scoped `text/event-stream` SSE response with mid-call `notifications/progress`, `Mcp-Session-Id` + `MCP-Protocol-Version` headers, HTTP `404` stale-session auto-reinitialization + retry, `DELETE` on `close()` (including `405` tolerance), and `AbortSignal` mid-SSE cancellation.
   - `McpToolkitAndCoreIntegrationTest`: tests `McpToolNaming` (sanitization + >64 char deterministic hash), `McpServerConfig.parseMcpJson` (`${VAR}` + `${VAR:-default}` + `disabled: true`), `resilientStartup(true)`, `McpToolAdapter` multimodal (`TextItem` + `ImageItem` + `structuredContent` + `isError`), `readOnlyHint -> PARALLEL_SAFE`, and full `AgentRuntime` + `PermissionPolicy` wildcard (`mcp__mock__*`) E2E execution!
4. Full Maven build on JDK 21:
   ```bash
   cd /home/handlecoding/githubWork/OpenHusky && JAVA_HOME="$HOME/.jdks/temurin-21" PATH="$HOME/.jdks/temurin-21/bin:$PATH" ./mvnw -B -ntp test
   ```
   All 7 reactor modules (`parent` + `openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`, `openhusky-core`, `openhusky-mcp`, `openhusky-examples`) MUST compile and pass 100%.
