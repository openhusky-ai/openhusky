# Model Context Protocol (`openhusky-mcp`)

`openhusky-mcp` is a **full bidirectional MCP `2025-11-25`** implementation built purely on JDK 17+ (`HttpClient`, `ProcessBuilder`, `com.sun.net.httpserver`, Jackson, SLF4J) — zero Servlet API, zero Netty, and zero Reactor.

Use it both to **consume** external MCP servers (tools, resources, prompts, server instructions, OAuth 2.1) and to **expose** your Java `@Tool`s, `ToolProvider`s, and `AgentRuntime`s as a stateless-first MCP server for Claude Code, Cursor, Windsurf, or any MCP host.

## Dependencies

::: code-group

```xml [Maven]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.7.2</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-mcp</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-mcp")
}
```

:::

## Part 1: Bidirectional MCP Client (`dev.openhusky.mcp`)

### Transports & Multi-Tenant Session Isolation (`SessionMode`)

`openhusky-mcp` supports `StdioMcpTransport` (child process stdio) and `StreamableHttpMcpTransport` (Streamable HTTP + SSE with `OAuthMcpAuthProvider`). To prevent cross-tenant session leakage in multi-tenant backends, `StreamableHttpMcpTransport` provides three explicit `SessionMode`s:

| `SessionMode` | Behavior |
| --- | --- |
| `TENANT_SCOPED_STATEFUL` (Spring Boot default) | Maintains an LRU-evicted, idle-TTL-bounded MCP session per caller `Principal` (`maxScopedSessions`, `sessionIdleTtl`). Prevents one tenant from seeing another tenant's stateful MCP session. |
| `STATELESS` | Sends every JSON-RPC request without persistent server session state — ideal for horizontally scaled stateless MCP servers. |
| `SHARED_STATEFUL` | Single shared stateful MCP session (suited for single-tenant or local CLI tools). |

`McpRequestContext` explicitly forwards caller `Principal` and `ToolContext` attributes without `ThreadLocal`, letting `McpAuthProvider` mint tenant-scoped headers or OAuth tokens per call.

### Tools, Hot-Refresh, Resources, Server Instructions & Prompts

```java
import dev.openhusky.ai.model.Message;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.mcp.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;

StreamableHttpMcpTransport transport = StreamableHttpMcpTransport.builder("https://mcp.internal/mcp")
        .sessionMode(StreamableHttpMcpTransport.SessionMode.TENANT_SCOPED_STATEFUL)
        .maxScopedSessions(1024)
        .sessionIdleTtl(Duration.ofMinutes(30))
        .build();

try (McpToolkit toolkit = McpToolkit.builder()
        .client(McpClient.builder("catalog", transport).build())
        .naming(McpToolNaming.MCP_PREFIXED)     // mcp__catalog__lookup_sku
        .autoRefreshOnToolsChanged(true)        // Reacts to notifications/tools/list_changed
        .refreshDebounce(Duration.ofMillis(200))
        .refreshTtl(Duration.ofMinutes(5))      // Optional Stale-While-Revalidate TTL
        .build()) {

    // 1. Dynamic tool discovery (hot-refreshes when server emits tools/list_changed)
    ToolProvider mcpTools = toolkit.asToolProvider();

    // 2. On-demand MCP Resource tools (mcp__list_resources & mcp__read_resource)
    McpResourceToolkit resourceToolkit = toolkit.resourceToolkit();

    // 3. Server instructions negotiated during MCP initialize
    String instructions = toolkit.serverInstructions();
    String systemPrompt = toolkit.appendServerInstructions("You are an SRE & procurement copilot.");

    // 4. Lossless MCP Prompt -> openhusky-ai Messages mapping
    McpModels.PromptResult prompt =
            toolkit.getPrompt("catalog", "incident_triage", Map.of("service", "checkout-api"));
    List<Message> messages = McpPromptMapper.toMessages(prompt);
    Message.UserMessage singlePrompt = McpPromptMapper.toSingleUserMessage(prompt);
}
```

::: warning Fail-Closed `trustReadOnlyHint`
By default, OpenHusky treats remote MCP `readOnlyHint` annotations as untrusted (`trustReadOnlyHint = false`) so an untrusted server cannot bypass `PermissionPolicy.failClosed()`. Explicitly allow remote MCP tool names (`mcp__catalog__*`) in your policy.
:::

## Part 2: Pure-JDK Stateless-First MCP Server (`dev.openhusky.mcp.server`)

Expose Java `@Tool` beans, dynamic `ToolProvider`s, embedded `AgentRuntime`s (`agentTool`), static `McpServerResource`s, RFC 6570 `McpServerResourceTemplate`s, and `McpServerPrompt`s over **Streamable HTTP** or **stdio** — **stateless-first by default** (`stateless(true)`):

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.mcp.McpModels;
import dev.openhusky.mcp.server.*;

import java.util.List;

McpServer mcpServer = McpServer.builder()
        .serverInfo("husky-catalog-mcp", "0.7.2")
        .instructions("Use catalog tools for SKU pricing and read runbook:// resources for SLA policies.")
        .toolsFrom(new CatalogMcpTools())                  // Standard @Tool / @ToolParam beans
        .agentTool("pricing_advisor",                      // Expose an entire AgentRuntime as an MCP tool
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

```java [Streamable HTTP (`McpHttpServer`)]
// Pure-JDK server (binds 127.0.0.1 by default; supports Origin validation & Principal resolution)
try (McpHttpServer http = McpHttpServer.builder(mcpServer)
        .host("127.0.0.1")
        .port(8088)
        .principalResolver(exchange -> resolveBearerPrincipal(exchange))
        .start()) {
    System.out.println("MCP endpoint: " + http.endpointUrl()); // http://127.0.0.1:8088/mcp
}
```

```java [Stdio (`StdioMcpServerTransport`)]
// Pure-JDK stdio transport — keep logs on stderr so stdout carries strictly JSON-RPC frames
try (StdioMcpServerTransport stdio = StdioMcpServerTransport.builder(mcpServer)
        .principal(Principal.of("local-dev"))
        .build()) {
    stdio.runBlocking();
}
```

:::

Server tools automatically stream `ctx.emitProgress(...)` back to MCP clients as `notifications/progress` frames, honor `notifications/cancelled` via `AbortSignal`, and enforce `PermissionPolicy` per caller `Principal` (optionally hiding denied tools from `tools/list` via `hideDeniedToolsFromList(true)`).

## Next Steps

- [Production Recipes](/manual/recipes) — Complete recipe for exposing Java `@Tool`s and `AgentRuntime` to external MCP hosts.
- [Examples & Coding Harness](/manual/examples-and-harness) — Run `McpBidirectionalExample` offline in seconds.
- [Durable Execution Overview](/durable/) — Understand how `AgentRuntime` tools inside MCP servers compose with OpenHusky's runtime contracts.
- [Spring Boot Configuration](/reference/configuration) — Configure `openhusky.mcp.*` servers, resource tools, and server instructions in YAML.
