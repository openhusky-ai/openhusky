# `openhusky-mcp`

Pure JDK 21 Model Context Protocol (MCP `2025-11-25`) client and `openhusky-core` `AgentTool` bridge — zero Spring, zero Project Reactor, zero Netty, zero external MCP SDKs.

## Features

- **Stdio Transport (`StdioMcpTransport`)**: Virtual-thread `stdin`/`stdout`/`stderr` reader/writer loops, `ReentrantLock` write synchronization, concurrent out-of-order JSON-RPC correlation, non-JSON stdout banner resilience, bounded stderr capture on crash, and server `ping` response handling.
- **Streamable HTTP Transport (`StreamableHttpMcpTransport`)**: Pure JDK 21 `java.net.http.HttpClient` + linear streaming `SseReader` + `EnvProxySelector.systemDefault()`, supporting `application/json` and `text/event-stream` responses, `Mcp-Session-Id` & `MCP-Protocol-Version` headers, lock-protected HTTP `404` stale-session re-initialization, instant `AbortSignal` stream cancellation, and best-effort `DELETE` on `close()`.
- **Full MCP Client (`McpClient`)**: `initialize` + `notifications/initialized`, `ping`, cursor-paginated `listTools`, `listResources`, `listResourceTemplates`, `listPrompts`, `callTool` (with `_meta.progressToken` & `AbortSignal` -> `notifications/cancelled`), `readResource`, `getPrompt`, and `notifications/tools/list_changed`.
- **Core Bridge & Lifecycle (`McpToolNaming`, `McpToolAdapter`, `McpServerConfig`, `McpToolkit`)**:
  - OpenAI / Anthropic / Gemini compatible `[a-zA-Z0-9_-]` tool names capped at 64 chars with deterministic SHA-256 suffixing.
  - Multimodal `ImageBlock` + `structuredContent` + `readOnlyHint -> ToolExecutionMode.PARALLEL_SAFE` mapping.
  - Standard `mcpServers` JSON loader with `${VAR}` / `${VAR:-default}` expansion and `"disabled": true`.
  - Multi-server `McpToolkit` with `resilientStartup(true)` and `AgentRuntime.Builder.tools(toolkit.tools())`.

## Quickstart

```java
try (McpToolkit mcp = McpToolkit.fromJsonFile(Path.of("mcp.json"))) {
    AgentRuntime runtime = AgentRuntime.builder()
            .provider(provider)
            .model(model)
            .tools(mcp.tools())
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allow("mcp__weather__*")
                    .build())
            .build();
    ...
}
```

## Testing

```bash
./mvnw -B -ntp test -pl protocols/openhusky-mcp
```
