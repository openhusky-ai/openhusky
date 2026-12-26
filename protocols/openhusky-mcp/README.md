# `openhusky-mcp`

Pure JDK 17+ (native JDK 21+ Virtual Threads via `HuskyExecutors`) **bidirectional** Model Context Protocol (**MCP `2025-11-25`**) Client & Server — zero Spring, zero Servlet API, zero Project Reactor, zero Netty, zero external MCP SDKs (enforced by `McpArchitectureGuardrailTest`).

## Maven Coordinates

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-mcp</artifactId>
    <version>0.7.2</version>
</dependency>
```

*(Version managed automatically when importing `dev.openhusky:openhusky-bom:0.7.2`.)*

## Client Features

- **Stdio & Streamable HTTP Transports (`StdioMcpTransport`, `StreamableHttpMcpTransport`)**:
  - Virtual-thread `stdin`/`stdout`/`stderr` loops with `ReentrantLock` frame serialization, non-JSON stdout banner resilience, and `AbortSignal` → `notifications/cancelled`.
  - Streamable HTTP with `application/json` & `text/event-stream`, OAuth 2.1 PKCE (`OAuthMcpAuthProvider`), dynamic per-request `McpAuthProvider` + `McpRequestContext`, and multi-tenant session pooling (`TENANT_SCOPED_STATEFUL` / `STATELESS` / `SHARED_STATEFUL`, RFC-020).
- **Dynamic Tooling, Resources, Instructions & Prompts (RFC-020 & RFC-027)**:
  - `McpToolkit.asToolProvider()` for dynamic per-step tool discovery and debounced `notifications/tools/list_changed` live refresh.
  - **`McpResourceToolkit`**: Capability-gated `ToolProvider` exposing `mcp__list_resources` and `mcp__read_resource` (`PARALLEL_SAFE`, `readOnly = true`) with `maxChars` (`32,000` default) and `maxBytes` (`64 KiB` default) context-window protection ceilings.
  - **`McpToolkit.serverInstructions()` / `appendServerInstructions(basePrompt)`**: Aggregates server-provided usage instructions cleanly into system prompts.
  - **`McpPromptMapper`**: Losslessly converts `McpModels.PromptResult` into `openhusky-ai` `List<Message>` (preserving `TextBlock`, `ImageBlock`, and `DocumentBlock`) or `toSingleUserMessage(...)`.

## Pure-JDK MCP Server (`dev.openhusky.mcp.server`, RFC-027)

Expose OpenHusky `@Tool` beans, `AgentTool`s, dynamic `ToolProvider`s, full `AgentRuntime`s, read-only resources, and prompts to any external MCP host (Claude Desktop, Cursor, IDEs, or other agents) with **zero Servlet / zero Spring**:

- **`McpServer`**: Transport-agnostic JSON-RPC 2.0 dispatcher, **Stateless-first** (`stateless = true` default) with opt-in bounded LRU + idle-TTL tenant-bound stateful `Mcp-Session-Id` mode, Fail-Closed `PermissionPolicy` (both `DENY` and `REQUIRE_APPROVAL` rejected deterministically), `ToolInterceptor` chain, `AbortSignal` cooperative cancellation, and `notifications/progress`.
- **`StdioMcpServerTransport`**: Pure-JDK newline-delimited JSON-RPC stdio server with virtual-thread dispatch for instant `notifications/cancelled` and strict stdout purity.
- **`JdkHttpMcpServerHandler` & `McpHttpServer`**: Pure-JDK `com.sun.net.httpserver` Streamable HTTP server with lazy `application/json` → `text/event-stream` SSE upgrade on progress notifications, `127.0.0.1` loopback-by-default fail-closed auth (`McpHttpPrincipalResolver`), `413` body-size limit, and `Origin` DNS-rebinding guard.

## Quickstart

### 1. MCP Client with Dynamic Tools, Resources & Server Instructions

```java
try (McpToolkit mcp = McpToolkit.fromJsonFile(Path.of("mcp.json"))) {
    AgentRuntime runtime = AgentRuntime.builder()
            .llmClient(llmClient)
            .model(model)
            .systemPrompt(mcp.appendServerInstructions("You are a helpful engineering assistant."))
            .toolProvider(mcp.asToolProvider())
            .toolProvider(mcp.resourceToolProvider())
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allow("mcp__weather__*", "mcp__list_resources", "mcp__read_resource")
                    .build())
            .build();
    ...
}
```

### 2. Pure-JDK Stateless MCP Server over Streamable HTTP

```java
import dev.openhusky.mcp.server.*;

McpServer mcpServer = McpServer.builder()
        .serverInfo("acme-tools", "1.0.0")
        .instructions("Use lookup_order for order status and ask_specialist for complex escalations.")
        .toolsFrom(new OrderTools())
        .agentTool("ask_specialist", "Delegate complex questions to the support agent.", agentRuntime)
        .resource(McpServerResource.text("policy://returns", "Return Policy", "Standard return terms", "text/markdown",
                ctx -> "# Returns\n30-day unconditional return window."))
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("lookup_order", "ask_specialist")
                .build())
        .build();

try (McpHttpServer http = McpHttpServer.start(mcpServer, 8088)) {
    System.out.println("MCP Server listening at " + http.endpointUrl());
}
```

## Progressive Tool Discovery with MCP (RFC-032)

For a configured McpToolkit, classify adapters by server so newly advertised tools follow the same policy. The example keeps GitHub tools discoverable and subjects writes to approval.

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolDiscoveryConfig.Exposure;
import dev.openhusky.mcp.McpToolAdapter;

ToolDiscoveryConfig discovery = ToolDiscoveryConfig.builder()
        .classifier(tool -> tool instanceof McpToolAdapter adapter
                && "github".equals(adapter.client().serverName())
                ? Exposure.deferred("github")
                : Exposure.direct())
        .groupDescription("github", "Issues, pull requests, and repository operations")
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .model(model)
        .provider(provider)
        .toolProvider(toolkit.asToolProvider())
        .toolDiscovery(discovery)
        .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
        .build();
```

Configure an approval handler or suspended approvals to run writes. The runtime still resolves the host catalog under RFC-020. Discovery reduces the tool definitions sent to the model.

## Testing

```bash
./mvnw -B -ntp test -pl protocols/openhusky-mcp
```

## RFC-034 参数级权限

MCP 客户端工具通过 `McpToolAdapter` 接入 `openhusky-core` 统一执行链，直接使用 `PermissionPolicy.Builder.argumentPolicy(...)` 按实际暴露工具名和本次参数作出放行、一次审批或拒绝决定。目录过滤与工具发现仍保持名称级判断。详见[接入与独立验收指南](../../docs/guides/rfc-034-argument-policies-verification.md)。
