# Model Context Protocol (`openhusky-mcp`)

`openhusky-mcp` is a **full bidirectional MCP `2025-11-25`** implementation built purely on JDK 17+ (`HttpClient`, `ProcessBuilder`, `com.sun.net.httpserver`, Jackson, SLF4J) — zero Servlet API, zero Netty, zero Reactor.

Use it both to **consume** external MCP servers (tools, resources, prompts, server instructions, OAuth2) and to **expose** your Java `@Tool`s, `ToolProvider`s, and `AgentRuntime`s as an MCP server for Claude Code, Cursor, Windsurf, or other MCP hosts.

## Maven Dependency

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-mcp</artifactId>
</dependency>
```

## Part 1: MCP Client (`dev.openhusky.mcp`)

### Connecting & Multi-Tenant Sessions (`SessionMode`)

`StreamableHttpMcpTransport` supports three session modes to prevent cross-tenant session leakage in SaaS backends:

| `SessionMode` | Behavior |
| --- | --- |
| `TENANT_SCOPED_STATEFUL` (default in Spring Starter) | Maintains an LRU-evicted, idle-TTL-bounded MCP session per `Principal` (`maxScopedSessions`, `sessionIdleTtl`). Prevents one tenant from seeing another tenant's stateful MCP session. |
| `STATELESS` | Sends every JSON-RPC request without persistent server session state — ideal for horizontally scaled stateless MCP servers. |
| `SHARED_STATEFUL` | Single shared stateful MCP session (best for single-user CLI or local stdio servers). |

`McpRequestContext` automatically forwards caller `Principal` and dynamic per-request headers (`McpAuthProvider`, including built-in `OAuthMcpAuthProvider`) on every tool, resource, and prompt call.

### Tools, Hot-Refresh, Resources, Server Instructions & Prompts

```java
import dev.openhusky.mcp.*;

StreamableHttpMcpTransport transport = StreamableHttpMcpTransport.builder("https://mcp.internal/mcp")
        .sessionMode(StreamableHttpMcpTransport.SessionMode.TENANT_SCOPED_STATEFUL)
        .maxScopedSessions(1024)
        .sessionIdleTtl(Duration.ofMinutes(30))
        .build();

McpToolkit toolkit = McpToolkit.builder()
        .client(McpClient.builder("catalog", transport).build())
        .naming(McpToolNaming.MCP_PREFIXED)     // mcp__catalog__lookup_sku
        .autoRefreshOnToolsChanged(true)        // Reacts to notifications/tools/list_changed
        .refreshDebounce(Duration.ofMillis(200))
        .refreshTtl(Duration.ofMinutes(5))
        .build();

// 1. Dynamic tool discovery (automatically updates when server emits tools/list_changed)
ToolProvider mcpTools = toolkit.asToolProvider();

// 2. On-demand MCP Resource tools (mcp__list_resources & mcp__read_resource)
McpResourceToolkit resourceToolkit = toolkit.resourceToolkit();

// 3. Server instructions from the MCP initialize handshake
String systemPrompt = toolkit.appendServerInstructions("You are an SRE & procurement copilot.");

// 4. Lossless MCP Prompt -> openhusky-ai Messages mapping
McpModels.PromptResult prompt = toolkit.getPrompt("catalog", "incident_triage", Map.of("service", "checkout-api"));
List<Message> messages = McpPromptMapper.toMessages(prompt);
Message.UserMessage singlePrompt = McpPromptMapper.toSingleUserMessage(prompt);
```

::: warning Fail-Closed `trustReadOnlyHint`
By default, OpenHusky treats remote MCP `readOnlyHint` annotations as untrusted (`trustReadOnlyHint = false`) so an untrusted server cannot bypass `PermissionPolicy.failClosed()`. Explicitly allow remote MCP tool names (`mcp__catalog__*`) in your policy.
:::

## Part 2: Pure-JDK MCP Server (`dev.openhusky.mcp.server`)

Expose existing Java `@Tool` beans, dynamic `ToolProvider`s, embedded `AgentRuntime`s, static resources, RFC 6570 resource templates, and prompts to any MCP client (Claude Code, Cursor, Inspector) over **Streamable HTTP** or **stdio** — **stateless-first by default** (`stateless(true)`):

```java
import dev.openhusky.mcp.McpModels;
import dev.openhusky.mcp.server.*;

McpServer mcpServer = McpServer.builder()
        .serverInfo("husky-catalog-mcp", "0.7.1")
        .instructions("Use catalog tools for SKU pricing and read runbook:// resources for SLA policies.")
        .toolsFrom(new CatalogMcpTools())                  // Standard @Tool / @ToolParam beans
        .agentTool("pricing_advisor",                      // Expose an entire AgentRuntime as an MCP tool!
                "Consult the embedded OpenHusky pricing advisor agent.",
                advisorRuntime)
        .resource(McpServerResource.text(
                "runbook://sla/tier1",
                "Tier-1 SLA Policy",
                "Authoritative Tier-1 uptime & escalation policy",
                "text/markdown",
                () -> "# Tier-1 SLA\n- Uptime: 99.99%\n- P1 response: <= 15m\n"))
        .resourceTemplate(McpServerResourceTemplate.of(
                "runbook://services/{serviceId}",
                "Service Runbook",
                "Per-service operational runbook",
                "text/plain",
                (vars, ctx) -> new McpModels.ResourceContent(
                        null, "text/plain", "Runbook for " + vars.get("serviceId"), null)))
        .prompt(McpServerPrompt.of(
                "incident_triage",
                "Structured incident triage starter prompt",
                List.of(new McpModels.PromptArgument("service", "Impacted service ID", true)),
                (args, ctx) -> new McpModels.PromptResult(
                        "Triage " + args.get("service"),
                        List.of(new McpModels.PromptMessage("user",
                                new McpModels.TextItem("Investigate " + args.get("service")))))))
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("lookup_sku", "pricing_advisor")
                .build())
        .stateless(true)
        .build();
```

### Hosting Transports

::: code-group

```java [Streamable HTTP (McpHttpServer / JdkHttpMcpServerHandler)]
// Standalone pure-JDK server (binds 127.0.0.1 by default; supports Origin validation & Principal resolution)
try (McpHttpServer http = McpHttpServer.builder(mcpServer)
        .host("127.0.0.1")
        .port(8088)
        .principalResolver(exchange -> resolveBearerPrincipal(exchange))
        .start()) {
    System.out.println("MCP endpoint: " + http.endpointUrl()); // http://127.0.0.1:8088/mcp
}
```

```java [Stdio (Claude Code / Cursor CLI)]
// Pure-JDK stdio transport — logs MUST go to stderr so stdout carries strictly JSON-RPC frames
try (StdioMcpServerTransport stdio = StdioMcpServerTransport.builder(mcpServer)
        .principal(Principal.of("local-dev"))
        .build()) {
    stdio.runBlocking();
}
```

:::

Server tools automatically stream `ctx.emitProgress(...)` back to MCP clients as `notifications/progress` frames, honor `notifications/cancelled` via `AbortSignal`, and enforce `PermissionPolicy` per caller `Principal` (optionally hiding denied tools from `tools/list` via `hideDeniedToolsFromList(true)`).

## Next Steps

- [Production Recipes](/manual/recipes) — See the complete recipe for exposing Java `@Tool`s and `AgentRuntime` to Claude Code & Cursor.
- [Examples & Coding Harness](/manual/examples-and-harness) — Run `McpBidirectionalExample` offline in seconds.
- [Spring Boot Configuration](/reference/configuration) — Configure `openhusky.mcp.*` servers, resource tools, and server instructions in YAML.
