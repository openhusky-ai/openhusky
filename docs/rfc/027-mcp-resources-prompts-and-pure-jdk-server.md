# RFC-027: MCP Ecosystem Closure — Client Resources/Instructions/Prompts Bridge & Pure-JDK MCP Server (`protocols/openhusky-mcp`)

- **Status**: Implemented (Accepted on `0.6.1-SNAPSHOT`)
- **Target Version**: `0.8.0` (developing on `0.6.1-SNAPSHOT`, Wave 2 / P1 Capstone)
- **Affected Modules**:
  - `protocols/openhusky-mcp` (**0 new third-party dependencies**, pure JDK 17+ / JDK 21+ Virtual Threads):
    - **Protocol & Models (`dev.openhusky.mcp`)**:
      - `McpProtocol` (add standard JSON-RPC 2.0 error codes `-32700` / `-32600` / `-32602` / `-32603`, `SUPPORTED_PROTOCOL_VERSIONS`, and `negotiateProtocolVersion(...)`)
      - `McpModels` (add `ResourceListPage(List<ResourceInfo> resources, String nextCursor)` for single-page cursor pagination)
      - `McpClient` (add backward-compatible `McpRequestContext` and `AbortSignal` overloads for `listResources`, `listResourcesPage`, `listResourceTemplates`, `readResource`, `listPrompts`, `getPrompt`)
      - `McpToolkit` (capability-aware startup/refresh skipping `tools/list` when `!capabilities.tools()`, `serverInstructions()` / `serverInstructions(Predicate<String>)` / `serverInstructionsByName()` / `appendServerInstructions(String)`, resource & prompt convenience facades, `resourceToolkit()` / `resourceTools()` / `resourceToolProvider()`)
      - `McpResourceToolkit` (**NEW**, implements `ToolProvider`; optional, capability-gated, exposing `mcp__list_resources` and `mcp__read_resource` with `PARALLEL_SAFE`, `readOnly() == true`, `McpRequestContext` propagation, and `maxChars` / `maxBytes` context-protection ceilings)
      - `McpPromptMapper` (**NEW**, lossless conversion from `McpModels.PromptResult` to `openhusky-ai` `List<Message>` with `TextBlock` / `ImageBlock` / `DocumentBlock` + `toSingleUserMessage(...)` convenience helper)
    - **Pure-JDK MCP Server (`dev.openhusky.mcp.server`, **NEW** subpackage — 0 Servlet / 0 Spring)**:
      - `McpServer` (transport-agnostic JSON-RPC 2.0 core dispatcher, **Stateless-first** default `stateless = true` with optional bounded LRU+TTL stateful `Mcp-Session-Id` mode; exposes `AgentTool`s, `@Tool` beans via `AnnotatedToolScanner`, dynamic `ToolProvider`s, first-class `AgentRuntime` via `agentTool(...)`, read-only `McpServerResource` / `McpServerResourceTemplate`, `McpServerPrompt`, Fail-Closed `PermissionPolicy`, `ToolInterceptor` chain, `AbortSignal` cooperative cancellation, and `notifications/progress`)
      - `McpServerContext`, `McpServerResource`, `McpServerResourceTemplate`, `McpServerPrompt`, `McpAgentToolOptions`
      - `McpServerSessionRegistry` (package-private bounded LRU + idle-TTL session registry for opt-in stateful mode, bound to `tenantScopeKey` to prevent cross-tenant session hijacking)
      - `StdioMcpServerTransport` (pure-JDK newline-delimited JSON-RPC stdio server over `InputStream`/`OutputStream` with `ReentrantLock` frame serialization, virtual-thread request dispatch for instant `notifications/cancelled`, bounded line guard, and strict stdout purity)
      - `McpHttpPrincipalResolver` & `McpHttpAuthException` (pluggable authentication SPI supporting HTTP `401` + `WWW-Authenticate` and `403`)
      - `JdkHttpMcpServerHandler` (`com.sun.net.httpserver.HttpHandler` implementing MCP Streamable HTTP: `POST` with lazy `application/json` → `text/event-stream` SSE upgrade on progress notifications, `202 Accepted` for notifications, `DELETE` session termination, `405` on unsupported `GET`, `413` body limit, `Origin` DNS-rebinding guard)
      - `McpHttpServer` (standalone `AutoCloseable` pure-JDK `HttpServer` launcher binding `127.0.0.1` by default with Fail-Closed non-loopback auth guard)
    - `McpArchitectureGuardrailTest` (strengthened ArchUnit rules covering `dev.openhusky.mcp..` including `dev.openhusky.mcp.server..`: zero Servlet API, zero Spring, zero Reactor, zero Netty, zero JDBC, zero JPA/Hibernate, zero `io.modelcontextprotocol.*`, zero sibling OpenHusky protocol/extension/cluster/spring/harness modules)
  - `integrations/openhusky-spring-boot-starter` (**0 new dependencies**, 100% opt-in & backward-compatible):
    - `OpenHuskyProperties.Mcp` (pure-JDK opt-in properties: `registerResourceTools=false`, `resourceMaxChars=32000`, `resourceMaxBytes=65536`, `includeServerInstructions=false`)
    - `OpenHuskyMcpAutoConfiguration` (optional `openHuskyMcpResourceToolsCustomizer` and `openHuskyMcpSystemPromptDecorator`, both respecting per-server `agents` allowlists)
    - `SystemPromptDecorator`, `OpenHuskyAutoConfiguration`, `OpenHuskySkillsAutoConfiguration` (fix multi-bean `SystemPromptDecorator` composition so Skills and MCP server instructions compose cleanly instead of colliding)
  - Documentation & Guardrail Hygiene:
    - `protocols/openhusky-mcp/AGENTS.md` (document `dev.openhusky.mcp.server` invariants)
    - `AGENTS.md` (add `protocols/openhusky-mcp` to Rule 3 Zero Servlet API invariant list)
- **Hard Invariants (Enforced by ArchUnit & CI)**:
  1. **Zero new third-party Maven dependencies across the entire repository**: `protocols/openhusky-mcp` continues to compile strictly against `openhusky-core` (+ transitive `openhusky-session` / `openhusky-ai`), `jackson-databind`, `slf4j-api`, and JDK standard library (`com.sun.net.httpserver`, `java.net.http`).
  2. **Zero Servlet API & Zero Spring in `protocols/openhusky-mcp`**: `dev.openhusky.mcp..` (including `dev.openhusky.mcp.server..`) MUST NEVER import `jakarta.servlet.*`, `javax.servlet.*`, `org.springframework.*`, `reactor.*`, `io.netty.*`, `java.sql.*`, or `io.modelcontextprotocol.*`.
  3. **JDK 17 Baseline + Automatic JDK 21+ Virtual Threads**: All concurrency routes strictly through `HuskyExecutors` and `ReentrantLock` (zero `synchronized` across blocking I/O; zero direct JDK 18–21+ APIs). All offline tests MUST pass identically on **JDK 17** and **JDK 21**.
  4. **Fail-Closed Security Everywhere**:
     - `McpServer` evaluates `PermissionPolicy` Fail-Closed: only `Decision.ALLOW` executes; both `Decision.DENY` and `Decision.REQUIRE_APPROVAL` return a deterministic error (stateless MCP has no interactive HITL approval callback).
     - `McpHttpServer` binds `127.0.0.1` by default and refuses non-loopback binds without a `McpHttpPrincipalResolver` (unless explicitly overridden via `allowUnauthenticatedRemote(true)`).
     - `JdkHttpMcpServerHandler` enforces bounded request body size (`4 MiB` default → `413`), optional DNS-rebinding `Origin` validation (`403`), and cross-tenant `Mcp-Session-Id` ownership verification in stateful mode.
     - `McpResourceToolkit` enforces `maxChars` (`32,000` default) and `maxBytes` (`64 KiB` default) ceilings so oversized resources or binary blobs can never blow up the LLM context window.
  5. **100% Offline, Deterministic Verification**: End-to-end round-trip tests between OpenHusky's `McpClient` (`StdioMcpTransport` & `StreamableHttpMcpTransport`) and `McpServer` (`StdioMcpServerTransport` & `JdkHttpMcpServerHandler` / `McpHttpServer`) run 100% offline with pure Java child processes and loopback JDK `HttpServer`.
  6. **100% Backward Compatibility**: All existing `McpClient`, `McpToolkit`, `McpToolAdapter`, `McpModels`, `McpProtocol`, `StdioMcpTransport`, `StreamableHttpMcpTransport`, and `OpenHuskyMcpAutoConfiguration` usages compile and behave identically without modification.

---

## 1. Motivation & Problem Statement

OpenHusky's MCP client (`protocols/openhusky-mcp`, introduced in RFC-007 and upgraded for multi-tenancy and hot-refresh in RFC-020) already provides production-grade tool execution over Stdio and Streamable HTTP, including OAuth 2.1, `McpRequestContext`, `TENANT_SCOPED_STATEFUL` session caching, `notifications/tools/list_changed` auto-refresh, and cooperative `AbortSignal` cancellation.

However, two major gaps remain before OpenHusky's MCP story is a complete bidirectional production ecosystem:

1. **Client-Side Resources, Server Instructions, and Prompts Are Half-Wired**:
   - `McpClient` already has low-level `listResources()`, `readResource()`, `listPrompts()`, and `getPrompt()` methods, and already parses `ServerInfo.instructions` during `initialize`.
   - Yet **none** of them are bridged cleanly to `AgentRuntime` or multi-tenant `McpRequestContext`:
     - LLMs connected via `McpToolkit` cannot discover or read MCP resources on demand unless every application hand-rolls custom meta-tools and context-size guards.
     - `McpClient.listResources()` / `readResource()` / `listPrompts()` / `getPrompt()` do not accept `McpRequestContext` or `AbortSignal`, breaking RFC-020 multi-tenant auth and `TENANT_SCOPED_STATEFUL` routing for resource/prompt calls.
     - `McpToolkit` unconditionally calls `tools/list` on startup, causing resources-only or prompts-only MCP servers (which do not advertise `capabilities.tools`) to fail initialization.
     - `McpToolkit` provides no way to aggregate connected servers' `instructions` into an agent's system prompt, and no typed mapper converting `McpModels.PromptResult` into `openhusky-ai` `List<Message>` (with RFC-021 `DocumentBlock` support) for slash-command / application-layer prompt templates.

2. **No Pure-JDK MCP Server to Expose OpenHusky Tools & Agents Externally**:
   - Enterprises and IDE developers increasingly want to expose existing OpenHusky `@Tool` beans, `AgentTool`s, `ToolProvider`s, or an entire `AgentRuntime` directly to **Claude Code, Cursor, Windsurf, or enterprise MCP Gateways** — without pulling in Spring AI, WebFlux, Project Reactor, Netty, or the official MCP SDK's Servlet/Reactor stack.
   - OpenHusky already has every server building block (`AnnotatedToolScanner`, `PermissionPolicy`, `ToolInterceptor`, `ToolProvider`, `AbortSignal`, `HuskyExecutors`, `ProviderConfig.sharedObjectMapper()`, and proven `com.sun.net.httpserver` SSE patterns from `openhusky-agui` and `openhusky-a2a`), yet lacks a transport-agnostic `McpServer` + `StdioMcpServerTransport` + `JdkHttpMcpServerHandler` / `McpHttpServer`.

### Explicit Industry Boundary Calibration (Out of Scope by Design)

1. **MCP `2026-07-28` (SEP-2577) — Sampling & Roots Explicitly Out of Scope**:
   - Following the MCP `2026-07-28` / SEP-2577 direction, server-initiated **Sampling** (`sampling/createMessage`) and **Roots** (`roots/list`) are formally deprecated / out of scope.
   - Both OpenHusky's MCP client transports (`StdioMcpTransport` / `StreamableHttpMcpTransport`) and `McpServer` retain polite JSON-RPC `-32601 Method not found` rejection for unsupported / deprecated methods (`sampling/*`, `roots/*`).
2. **Strict Complementarity with `protocols/openhusky-a2a`**:

| Dimension | `protocols/openhusky-a2a` (RFC-015) | `protocols/openhusky-mcp` Server (RFC-027) |
| :--- | :--- | :--- |
| **Primary Consumers** | Remote peer Agents & orchestrators | Claude Code, Cursor, Windsurf, IDEs, MCP Clients, Enterprise MCP Gateways |
| **Interaction Model** | Agent-to-Agent long-running stateful Tasks (`message/send`, `message/stream`, `tasks/get`, `tasks/cancel`, `AgentCard`) | Tool / Resource / Prompt RPC (`tools/list`, `tools/call`, `resources/*`, `prompts/*`, `notifications/progress`) |
| **State Model** | Durable `A2aTaskStore` (`submitted` / `working` / `input-required` / `completed`) | **Stateless-first** (K8s multi-Pod native) with optional bounded `Mcp-Session-Id` |
| **Exposed Surface** | Whole `AgentRuntime` as an A2A Agent | Individual `@Tool` / `AgentTool` / `ToolProvider`, Read-only Resources, Prompts, OR `AgentRuntime` wrapped as an MCP Tool |

3. **No Collision with `protocols/openhusky-skills`**:
   - `protocols/openhusky-skills` implements **model-invoked** progressive-disclosure agent skills (`list_skills` / `load_skill` / `read_skill_resource`).
   - MCP Prompts (`McpToolkit.listPrompts` / `getPrompt` + `McpPromptMapper`) are **application-layer / user-controlled** templates (e.g., UI slash commands `/review`, `/incident-triage`) and are deliberately **not** auto-injected as LLM tools.
4. **No Spring MVC MCP Server Auto-Exposure by Default**:
   - RFC-027 keeps Spring Boot Starter changes strictly to opt-in client-side properties (`register-resource-tools`, `include-server-instructions`). Standalone `McpHttpServer` and `StdioMcpServerTransport` run cleanly inside any Java or Spring application with zero Servlet coupling.

---

## 2. High-Level Architecture Overview

```text
┌─────────────────────────────────────────────────────────────────────────────────────────────────┐
│ protocols/openhusky-mcp (Pure JDK 17+, Automatic JDK 21+ Virtual Threads, 0 New Dependencies)  │
│                                                                                                 │
│  PART I: Client-Side Closure (dev.openhusky.mcp)                                                │
│  ┌───────────────────────────────────────────────────────────────────────────────────────────┐  │
│  │ McpClient (context + AbortSignal overloads for resources/* and prompts/*)                 │  │
│  │   ▲                                                                                       │  │
│  │   │                                                                                       │  │
│  │ McpToolkit (capability-aware startup: skips tools/list when !capabilities.tools())        │  │
│  │   ├── serverInstructions() / serverInstructionsByName() / appendServerInstructions(...)   │  │
│  │   ├── listResources / listResourceTemplates / readResource  (propagates McpRequestContext)│  │
│  │   ├── listPrompts / listAllPrompts / getPrompt              (propagates McpRequestContext)│  │
│  │   └── resourceToolkit() / resourceTools() / resourceToolProvider()                        │  │
│  │          │                                                                                │  │
│  │          ▼                                                                                │  │
│  │   McpResourceToolkit implements ToolProvider (Capability-Gated: List.of() if 0 capable)   │  │
│  │     ├─ mcp__list_resources (PARALLEL_SAFE, readOnly=true, cursor/limit, templates)        │  │
│  │     └─ mcp__read_resource  (PARALLEL_SAFE, readOnly=true, maxChars=32k, maxBytes=64KiB,   │  │
│  │                             binary base64 guard, McpRequestContext + AbortSignal)         │  │
│  │                                                                                           │  │
│  │   McpPromptMapper (Application-layer slash commands; never collides with openhusky-skills)│  │
│  │     └─ PromptResult -> List<Message> (UserMessage / AssistantMessage with                 │  │
│  │          TextBlock / ImageBlock / DocumentBlock) & toSingleUserMessage(...)               │  │
│  └───────────────────────────────────────────────────────────────────────────────────────────┘  │
│                                                                                                 │
│  PART II: Pure-JDK MCP Server (dev.openhusky.mcp.server — 0 Servlet / 0 Spring)                 │
│  ┌───────────────────────────────────────────────────────────────────────────────────────────┐  │
│  │ Transport-Agnostic Core Dispatcher: McpServer (Stateless-first default; optional LRU+TTL) │  │
│  │   ├─ Tool Sources: .tool(AgentTool) / .toolsFrom(@Tool) / .toolProvider(ToolProvider)     │  │
│  │   │                .agentTool(name, desc, AgentRuntime [, McpAgentToolOptions])           │  │
│  │   ├─ Read-Only Data: .resource(McpServerResource) / .resourceTemplate(...)                │  │
│  │   ├─ Prompt Templates: .prompt(McpServerPrompt)                                           │  │
│  │   ├─ Governance: PermissionPolicy (Fail-Closed: ALLOW only; REQUIRE_APPROVAL -> DENY)     │  │
│  │   │              + ToolInterceptor chain + toolTimeout + AbortSignal cancellation         │  │
│  │   └─ JSON-RPC 2.0: initialize, notifications/initialized, ping, tools/list, tools/call,   │  │
│  │                    resources/list, resources/templates/list, resources/read,              │  │
│  │                    prompts/list, prompts/get, notifications/cancelled, -32601 fallback    │  │
│  │          ▲                                                  ▲                             │  │
│  │          │ (Newline-delimited JSON-RPC + ReentrantLock)     │ (Streamable HTTP + Lazy SSE)│  │
│  │  ┌───────┴─────────────────────┐              ┌─────────────┴──────────────────────────┐  │  │
│  │  │ StdioMcpServerTransport     │              │ JdkHttpMcpServerHandler (HttpHandler)  │  │  │
│  │  │  • InputStream/OutputStream │              │  • POST /mcp (JSON or lazy SSE stream) │  │  │
│  │  │  • Virtual-thread dispatch  │              │  • 202 Accepted for notifications      │  │  │
│  │  │  • Instant cancel support   │              │  • DELETE /mcp (stateful) / 405 GET    │  │  │
│  │  │  • Zero stdout log noise    │              │  • McpHttpPrincipalResolver (401/403)  │  │  │
│  │  └─────────────────────────────┘              │  • Origin guard + 413 body ceiling     │  │  │
│  │                                               │ McpHttpServer (127.0.0.1 Fail-Closed)  │  │  │
│  │                                               └────────────────────────────────────────┘  │  │
│  └───────────────────────────────────────────────────────────────────────────────────────────┘  │
└───────────────────────────────────────────────┬─────────────────────────────────────────────────┘
                                                │ <optional>true</optional>
┌───────────────────────────────────────────────▼─────────────────────────────────────────────────┐
│ PART III: integrations/openhusky-spring-boot-starter (100% Opt-In, Zero Breaking Changes)       │
│   OpenHuskyProperties.Mcp: registerResourceTools (false), resourceMaxChars (32000),             │
│                            resourceMaxBytes (65536), includeServerInstructions (false)          │
│   OpenHuskyMcpAutoConfiguration: optional ResourceTools customizer + ServerInstructions         │
│                                  SystemPromptDecorator (respects per-server agents allowlist)   │
│   OpenHuskyAutoConfiguration + OpenHuskySkillsAutoConfiguration: multi-decorator chaining fix   │
└─────────────────────────────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Codebase Verification & Existing Contract Audit

Every touched file in `protocols/openhusky-mcp`, `core/openhusky-core`, `core/openhusky-ai`, `protocols/openhusky-agui`, `protocols/openhusky-a2a`, `extensions/openhusky-devui`, and `integrations/openhusky-spring-boot-starter` was directly inspected before authoring this RFC. Key verified facts and latent gaps uncovered:

| Verified Component | Observed Current State | Impact on RFC-027 Design |
| :--- | :--- | :--- |
| `McpModels.ServerInfo` (`McpModels.java:15-28`) | **Already** contains `(name, version, protocolVersion, instructions, capabilities)` and `McpClient.performInitialize` (`McpClient.java:294`) **already** parses `result.get("instructions")`. | Zero breaking record changes needed for `ServerInfo` or `ServerCapabilities`. Only additive `ResourceListPage` is needed. |
| `McpClient` resource/prompt methods (`McpClient.java:184-245`) | `listResources()`, `listResourceTemplates()`, `readResource(uri)`, `listPrompts()`, `getPrompt(name, args)` exist, **but lack `McpRequestContext` and `AbortSignal` overloads** (they hardcode `McpRequestContext.forServer(serverName)` and `AbortSignal.none()`). | Must add context- and signal-aware overloads on `McpClient` so `McpResourceToolkit` and `McpToolkit` propagate `Principal`, `toolAttributes`, and `AbortSignal` for RFC-020 multi-tenant auth and `TENANT_SCOPED_STATEFUL` sessions. |
| `McpToolkit` constructor & refresh (`McpToolkit.java:70-76`, `167-185`, `242`, `336`) | Unconditionally invokes `client.toAgentTools(naming)` (`tools/list`) during initialization and refresh, even if `client.serverInfo().capabilities().tools() == false`. | Must gate `tools/list` on `supportsTools(client)` (`info == null \|\| info.capabilities().tools()`) so resources-only and prompts-only MCP servers connect cleanly without hitting `-32601`. |
| `McpProtocol.java:13-20` | Defines `LATEST_PROTOCOL_VERSION = "2025-11-25"` and `JSONRPC_METHOD_NOT_FOUND = -32601`, but omits `-32700` (Parse error), `-32600` (Invalid Request), `-32602` (Invalid params), `-32603` (Internal error), and version negotiation helpers. | Add standard JSON-RPC 2.0 error constants and `SUPPORTED_PROTOCOL_VERSIONS` (`2025-11-25`, `2025-06-18`, `2025-03-26`, `2024-11-05`) to `McpProtocol`. |
| `StreamableHttpMcpTransport.java:448-452, 604-642` | Sends `Accept: application/json, text/event-stream`, branches on response `Content-Type` (`text/event-stream` via `SseReader` vs `application/json`), auto-retries HTTP `404` session expiry, and sends `DELETE` on `close()`. | `JdkHttpMcpServerHandler` returning `application/json` (fast path), lazy `text/event-stream` (when progress notifications fire), `202` for notifications, `404` for expired sessions, and handling `DELETE` guarantees 100% seamless round-trip interoperability. |
| `StdioMcpTransport.java:151-152, 346-369` | Reads/writes UTF-8 newline-delimited JSON-RPC, sends `_meta.progressToken = "req-" + requestId`, sends `notifications/cancelled` on abort, and already rejects server-initiated non-`ping` requests with `-32601`. | `StdioMcpServerTransport` echoing exact `id`, matching `_meta.progressToken` in `notifications/progress`, and honoring `notifications/cancelled` guarantees 100% seamless round-trip interoperability. |
| `McpArchitectureGuardrailTest.java:20-34` | Currently guards against Spring, Reactor, Netty, LangGraph4j, TTL, JDBC/SQLite, and `io.modelcontextprotocol.*`, **but does not yet forbid `jakarta.servlet..`, `javax.servlet..`, JPA/Hibernate, or sibling OpenHusky protocol/extension packages**. | Expand `McpArchitectureGuardrailTest` to explicitly lock down `dev.openhusky.mcp..` (covering `dev.openhusky.mcp.server..`) against Servlet API, JPA/Hibernate, and all sibling modules. |
| `OpenHuskyAutoConfiguration.java:628` & `OpenHuskySkillsAutoConfiguration.java:86` | **Critical latent defect caught during audit**: `OpenHuskyAutoConfiguration` calls `systemPromptDecorators.orderedStream().findFirst()` (ignoring any second decorator!) and `OpenHuskySkillsAutoConfiguration` uses `@ConditionalOnMissingBean(SystemPromptDecorator.class)`, which would mutually exclude a new MCP `SystemPromptDecorator`. | Upgrade `SystemPromptDecorator` with a default `compose(...)` method, chain all ordered `SystemPromptDecorator` beans in `OpenHuskyAutoConfiguration`, and narrow Skills' condition to `@ConditionalOnMissingBean(name = "openHuskySkillsSystemPromptDecorator")`. |
| `ContentBlock.DocumentBlock` (`ContentBlock.java:57-121`) | Added in RFC-021 (`fromBase64(mediaType, filename, base64Data)`). | `McpPromptMapper` and `McpResourceToolkit` (when `allowInlineBinaryDocuments = true`) can emit first-class `DocumentBlock` for `application/pdf` blobs, and `McpServer` can serialize `DocumentBlock` back to MCP `resource` / `resource_link` content items. |
| `AgentRuntime.java:190` & `PermissionPolicy.java:143-236` | `AgentRuntime` defaults to `PermissionPolicy.failClosed().build()`. `PermissionPolicy.evaluate(AgentTool)` returns `ALLOW`, `REQUIRE_APPROVAL`, or `DENY`. | `McpServer` reuses `PermissionPolicy` directly, treating `REQUIRE_APPROVAL` as Fail-Closed denial with an explicit explanation. |
| `OpenHuskyDevUi.java:53-57, 171-190` & `A2aJdkHttpHandler.java:255-279` | Established OpenHusky pure-JDK HTTP security idioms: loopback host detection (`127.0.0.1` / `localhost` / `::1`), Fail-Closed non-loopback refusal without auth, and `4 MiB` bounded body read returning `413`. | `McpHttpServer` and `JdkHttpMcpServerHandler` follow the exact same security idioms verbatim. |

---

## 4. Part I: Client-Side Resources, Server Instructions & Prompts Bridge (`dev.openhusky.mcp`)

### 4.1 `McpProtocol` & `McpModels` Additions

#### `McpProtocol` (additive constants & version negotiation)
```java
public static final int JSONRPC_PARSE_ERROR = -32700;
public static final int JSONRPC_INVALID_REQUEST = -32600;
public static final int JSONRPC_METHOD_NOT_FOUND = -32601; // existing
public static final int JSONRPC_INVALID_PARAMS = -32602;
public static final int JSONRPC_INTERNAL_ERROR = -32603;
public static final int JSONRPC_RESOURCE_NOT_FOUND = -32002;
public static final int JSONRPC_REQUEST_CANCELLED = -32800;

/** Ordered newest-first protocol versions supported by OpenHusky MCP client and server. */
public static final List<String> SUPPORTED_PROTOCOL_VERSIONS = List.of(
        "2025-11-25",
        "2025-06-18",
        "2025-03-26",
        "2024-11-05"
);

/**
 * Negotiates the MCP protocol version per spec: echoes {@code requestedVersion} when supported,
 * otherwise returns {@link #LATEST_PROTOCOL_VERSION} so the client decides whether to proceed.
 */
public static String negotiateProtocolVersion(String requestedVersion) {
    if (requestedVersion != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requestedVersion)) {
        return requestedVersion;
    }
    return LATEST_PROTOCOL_VERSION;
}
```

#### `McpModels` (additive record)
```java
public record ResourceListPage(
        List<ResourceInfo> resources,
        String nextCursor
) {
    public ResourceListPage {
        resources = resources == null ? List.of() : List.copyOf(resources);
        nextCursor = (nextCursor == null || nextCursor.isBlank()) ? null : nextCursor;
    }
}
```

---

### 4.2 `McpClient` Multi-Tenant & Cancellable Resource/Prompt Overloads

All existing zero-context methods on `McpClient` remain unchanged and delegate to the new overloads:

```java
// Resources (all propagate McpRequestContext + AbortSignal; defaultTimeout applied)
public List<McpModels.ResourceInfo> listResources() // existing
public List<McpModels.ResourceInfo> listResources(McpRequestContext requestContext)
public List<McpModels.ResourceInfo> listResources(AbortSignal signal, McpRequestContext requestContext)

/** Fetches a single page from {@code resources/list} using an optional opaque cursor. */
public McpModels.ResourceListPage listResourcesPage(String cursor,
                                                    AbortSignal signal,
                                                    McpRequestContext requestContext)

public List<McpModels.ResourceTemplate> listResourceTemplates() // existing
public List<McpModels.ResourceTemplate> listResourceTemplates(McpRequestContext requestContext)
public List<McpModels.ResourceTemplate> listResourceTemplates(AbortSignal signal, McpRequestContext requestContext)

public List<McpModels.ResourceContent> readResource(String uri) // existing
public List<McpModels.ResourceContent> readResource(String uri, McpRequestContext requestContext)
public List<McpModels.ResourceContent> readResource(String uri, AbortSignal signal, McpRequestContext requestContext)

// Prompts (all propagate McpRequestContext + AbortSignal)
public List<McpModels.PromptInfo> listPrompts() // existing
public List<McpModels.PromptInfo> listPrompts(McpRequestContext requestContext)
public List<McpModels.PromptInfo> listPrompts(AbortSignal signal, McpRequestContext requestContext)

public McpModels.PromptResult getPrompt(String name, Map<String, String> arguments) // existing
public McpModels.PromptResult getPrompt(String name, Map<String, String> arguments, McpRequestContext requestContext)
public McpModels.PromptResult getPrompt(String name,
                                        Map<String, String> arguments,
                                        AbortSignal signal,
                                        McpRequestContext requestContext)
```

Implementation notes:
- `paginate(...)` receives an `AbortSignal` parameter (checking `effectiveSignal.throwIfAborted()` before each page fetch) and forwards both `effectiveSignal` and `effectiveContext(requestContext)` to `executeRequest(...)`.
- `readResource(...)` and `getPrompt(...)` check `effectiveSignal.throwIfAborted()` before sending and forward `effectiveSignal` + `effectiveContext(requestContext)` to `executeRequest(...)`.

---

### 4.3 `McpToolkit` Enhancements (Capability-Aware Startup, Instructions, Resources & Prompts)

#### 4.3.1 Capability-Aware Tool Discovery
During `McpToolkit` construction, `refreshServer(...)`, `refreshAllTools()`, `maybeTriggerLazyTtlRefresh()`, and `ServerRefreshCoordinator.runLoop()`:
- Check `supportsTools(McpClient client)`:
  ```java
  private static boolean supportsTools(McpClient client) {
      McpModels.ServerInfo info = client.serverInfo();
      return info == null || info.capabilities().tools();
  }
  ```
- When `supportsTools(client)` is `false`, store `List.of()` in `toolsByServer` without issuing `tools/list`. This allows resources-only and prompts-only MCP servers to connect cleanly alongside tool-bearing servers.

#### 4.3.2 Server Instructions Aggregation
```java
/**
 * Returns connected servers' non-blank {@code initialize.instructions} in deterministic
 * server registration order.
 */
public Map<String, String> serverInstructionsByName()

/**
 * Returns formatted aggregated instructions from all connected servers that declared
 * non-blank {@code instructions}, or {@code ""} if none did.
 */
public String serverInstructions()

/**
 * Filtered variant aggregating instructions only for servers matching {@code serverFilter}
 * (used by multi-agent setups with per-server allowlists).
 */
public String serverInstructions(Predicate<String> serverFilter)

/**
 * Convenience helper appending {@link #serverInstructions()} to {@code baseSystemPrompt}
 * (returning {@code baseSystemPrompt} unchanged if no server provided instructions).
 */
public String appendServerInstructions(String baseSystemPrompt)
```

Deterministic formatting when at least one server has non-blank instructions:
```markdown
## Connected MCP Server Instructions

### MCP Server: <serverName>
<trimmed instructions>
```
Multiple servers are separated by a blank line (`\n\n`) in exact registration order so prompt prefixes remain byte-for-byte cache-stable across turns and JVMs.

#### 4.3.3 Resource & Prompt Convenience Facades on `McpToolkit`
```java
// Resource Toolkit factories (optional, capability-gated)
public McpResourceToolkit resourceToolkit()
public McpResourceToolkit.Builder resourceToolkitBuilder()
public List<AgentTool> resourceTools()
public ToolProvider resourceToolProvider()

// Direct Resource accessors
public List<McpModels.ResourceInfo> listResources(String serverName)
public List<McpModels.ResourceInfo> listResources(String serverName, McpRequestContext requestContext)
public List<McpModels.ResourceTemplate> listResourceTemplates(String serverName)
public List<McpModels.ResourceTemplate> listResourceTemplates(String serverName, McpRequestContext requestContext)
public List<McpModels.ResourceContent> readResource(String serverName, String uri)
public List<McpModels.ResourceContent> readResource(String serverName, String uri, McpRequestContext requestContext)

// Direct Prompt accessors (application-layer / slash commands)
public List<McpModels.PromptInfo> listPrompts(String serverName)
public List<McpModels.PromptInfo> listPrompts(String serverName, McpRequestContext requestContext)
public Map<String, List<McpModels.PromptInfo>> listAllPrompts()
public Map<String, List<McpModels.PromptInfo>> listAllPrompts(McpRequestContext requestContext)
public McpModels.PromptResult getPrompt(String serverName, String promptName, Map<String, String> arguments)
public McpModels.PromptResult getPrompt(String serverName,
                                        String promptName,
                                        Map<String, String> arguments,
                                        McpRequestContext requestContext)
```
Contract details:
- Unknown `serverName` throws `IllegalArgumentException("Unknown MCP server: " + serverName)` (consistent with `refreshServer(String)`).
- `listAllPrompts(...)` iterates ONLY over connected servers where `client.serverInfo() != null && client.serverInfo().capabilities().prompts()` in deterministic registration order, passing `new McpRequestContext(serverName, ctx.principal(), ctx.toolAttributes())` to each server so multi-tenant auth propagates per server.

---

### 4.4 `McpResourceToolkit` (Optional, Capability-Gated Read-Only Meta-Tools)

`public final class McpResourceToolkit implements ToolProvider`

#### Construction & Configuration
```java
public static final String TOOL_LIST_RESOURCES = "mcp__list_resources";
public static final String TOOL_READ_RESOURCE = "mcp__read_resource";
public static final int DEFAULT_MAX_CHARS = 32_000;
public static final int DEFAULT_MAX_BYTES = 64 * 1024; // 64 KiB
public static final int DEFAULT_LIST_LIMIT = 50;
public static final int DEFAULT_MAX_LIST_LIMIT = 200;

public static McpResourceToolkit of(McpToolkit toolkit)
public static Builder builder(McpToolkit toolkit)
public static Builder builder() // for standalone McpClient map without McpToolkit

public static final class Builder {
    public Builder client(McpClient client);
    public Builder clients(Map<String, McpClient> clients);
    public Builder maxChars(int maxChars);                           // > 0, default 32_000
    public Builder maxBytes(int maxBytes);                           // > 0, default 65_536 (64 KiB)
    public Builder defaultListLimit(int defaultListLimit);           // > 0, default 50
    public Builder maxListLimit(int maxListLimit);                   // >= defaultListLimit, default 200
    public Builder includeTemplates(boolean includeTemplates);       // default true
    public Builder allowInlineBinaryDocuments(boolean allow);        // default false (Fail-Closed)
    public Builder serverFilter(Predicate<String> serverFilter);     // optional per-agent allowlist
    public McpResourceToolkit build();
}
```

#### Capability-Gating Contract
- `public boolean hasCapableServers()`: returns `true` iff at least one visible client (`serverFilter` passes) has `client.serverInfo() != null && client.serverInfo().capabilities().resources()`.
- `public List<String> capableServerNames()`: deterministic unmodifiable list of visible resource-capable server names.
- `public List<AgentTool> tools()` and `resolve(ToolResolutionContext context)`:
  - When `!hasCapableServers()`: returns **`List.of()`** — **zero tool schemas injected into LLM context** when connected MCP servers only expose tools or prompts.
  - When `hasCapableServers()`: returns an immutable 2-element list `[mcp__list_resources, mcp__read_resource]`.
- Both tools declare:
  - `executionMode() == ToolExecutionMode.PARALLEL_SAFE`
  - `readOnly() == true` (so `PermissionPolicy.readOnly()` and `PermissionPolicy.requireApprovalForWrites()` allow read-only resource inspection automatically, while `PermissionPolicy.failClosed()` still requires explicit allow or `allowReadOnlyTools()`!).

#### Tool 1: `mcp__list_resources`
- **Input JSON Schema**:
  - `server` (`string`, optional): Filter to a specific MCP server name. Description embeds available server names when known.
  - `cursor` (`string`, optional): Opaque pagination cursor returned by a previous `mcp__list_resources` call (valid when targeting a single server).
  - `limit` (`integer`, optional, minimum `1`, maximum `maxListLimit`, default `defaultListLimit`): Maximum resource entries to return.
  - `include_templates` (`boolean`, optional, default `includeTemplates`): Whether to include URI templates (`resources/templates/list`).
- **Execution Semantics**:
  1. Validates `server` if provided (if unknown or not resource-capable, returns self-correcting `ToolResult.error("Unknown or non-resource MCP server '<name>'. Available resource servers: [...]")`).
  2. If `cursor` is non-blank and multiple capable servers are targeted without `server`, returns `ToolResult.error("Specify 'server' when passing 'cursor' with multiple MCP resource servers: [...]")`.
  3. Propagates `McpRequestContext.fromToolContext(serverName, context)` and `context.abortSignal()` on every RPC call!
  4. When targeting a single server with `cursor != null`: calls `client.listResourcesPage(cursor, signal, reqCtx)` and applies `limit` (note: if the page contains more items than `limit`, truncates locally and marks `truncated = true`). Otherwise paginates up to `limit` items cleanly (stopping pagination early as soon as `limit` is reached so huge servers are never drained in full!).
  5. When `include_templates` is `true` and `cursor == null`: calls `client.listResourceTemplates(signal, reqCtx)`, gracefully swallowing JSON-RPC `-32601 Method not found` (since templates are optional in MCP).
  6. Formats clean, compact LLM-readable text listing each resource (`[server] uri — name (mimeType): description`) and each template (`[server] template: uriTemplate — name`), plus `nextCursor` when present.
  7. Populates `details` with `servers`, `resourceCount`, `templateCount`, `nextCursor`, `truncated`, and any per-server `errors` (partial failure across multiple servers succeeds with warning unless all targeted servers failed).

#### Tool 2: `mcp__read_resource`
- **Input JSON Schema**:
  - `uri` (`string`, **required**): Exact resource URI to read.
  - `server` (`string`, optional if `capableServerNames().size() == 1`; required if `> 1`): Target MCP server name.
  - `max_chars` (`integer`, optional, minimum `1`, clamped to configured `maxChars`): Optional tighter per-call character limit.
- **Execution Semantics & Context-Protection Guardrails**:
  1. Resolves target server (auto-selects sole capable server if `server` omitted; returns self-correcting `ToolResult.error(...)` listing capable servers if ambiguous or unknown).
  2. Builds `McpRequestContext.fromToolContext(serverName, context)` and calls `client.readResource(uri, context.abortSignal(), reqCtx)`.
  3. **Cumulative Text & UTF-8 Byte Ceiling Enforcement**:
     - Maintains running `charsEmitted` against `effectiveMaxChars = min(requestedMaxChars, maxChars)` and running `utf8BytesEmitted` against `maxBytes`.
     - For each `ResourceContent` with non-null `text`:
       - Computes remaining character and UTF-8 byte budget without ever allocating giant copies.
       - Truncates cleanly on a valid UTF-16 code-point / UTF-8 character boundary (never splitting a surrogate pair!).
       - When truncated, appends an explicit marker:
         `\n\n[Truncated: returned <returnedChars> of <totalChars> chars (limit: <effectiveMaxChars> chars / <maxBytes> bytes). Request a narrower resource URI or raise McpResourceToolkit limits if needed.]`
  4. **Binary Blob Guard (Fail-Closed against Context-Window Blowup)**:
     - For each `ResourceContent` with `text == null && blob != null`:
       - Computes `approxDecodedBytes = estimateBase64DecodedBytes(blob)` in O(1) without decoding.
       - If `allowInlineBinaryDocuments && approxDecodedBytes <= remainingByteBudget`:
         - If `mimeType` starts with `image/` → emits `ContentBlock.ImageBlock.fromBase64(mimeType, blob)` and decrements byte budget.
         - Else if `isSupportedDocumentMime(mimeType)` (e.g., `application/pdf`, `text/*`, `application/json`, `application/xml`, `application/csv`) → emits `ContentBlock.DocumentBlock.fromBase64(mimeType, extractFilename(uri), blob)` and decrements byte budget.
         - Else → emits safe metadata `TextBlock`.
       - Otherwise (default `allowInlineBinaryDocuments == false` or `approxDecodedBytes > remainingByteBudget`):
         - Emits safe metadata `TextBlock`:
           `[Binary resource omitted to protect context window: uri=<uri>, mimeType=<mime>, approxBytes=<N>, maxBytes=<maxBytes>]`
  5. Rethrows `AbortSignal.AbortedException` directly; catches `McpException` into `ToolResult.error("Failed to read MCP resource '<uri>' from server '<server>': " + e.getMessage(), details)`.

---

### 4.5 `McpPromptMapper` (Application-Layer Prompt Template Bridge)

`public final class McpPromptMapper` in `dev.openhusky.mcp`:

```java
public final class McpPromptMapper {
    public static final int DEFAULT_MAX_EMBEDDED_TEXT_CHARS = 64_000;

    private McpPromptMapper() {}

    /** Converts an MCP {@link McpModels.PromptResult} into protocol-neutral {@code openhusky-ai} messages. */
    public static List<Message> toMessages(McpModels.PromptResult promptResult)

    /** Overload enforcing a character ceiling on embedded text resources (<= 0 disables truncation). */
    public static List<Message> toMessages(McpModels.PromptResult promptResult, int maxEmbeddedTextChars)

    /**
     * Converts a {@link McpModels.PromptResult} into a single {@link Message.UserMessage} suitable
     * for {@code AgentSession.prompt(Message.UserMessage)}.
     *
     * <p>When all prompt messages have role {@code "user"}, all {@link ContentBlock}s (text, image,
     * document) are preserved losslessly in order. When mixed user/assistant turns exist, role
     * prefixes are rendered cleanly into text blocks while preserving multimodal attachments.</p>
     */
    public static Message.UserMessage toSingleUserMessage(McpModels.PromptResult promptResult)
}
```

#### Exact Wire-to-Domain Mapping Rules
1. **Role Mapping**:
   - `"user"` (case-insensitive) → `Message.UserMessage(List.of(block), metadata)`
   - `"assistant"` (case-insensitive) → `Message.AssistantMessage(List.of(block), StopReason.END_TURN, TokenUsage.ZERO, metadata)`
   - Missing/null or unrecognized role → throws `McpException("Unsupported MCP prompt message role: " + role)` (Fail-Closed).
2. **`McpModels.ContentItem` → `ContentBlock` Mapping**:
   - `TextItem(text)` → `ContentBlock.TextBlock(text)`
   - `ImageItem(data, mimeType)` → `ContentBlock.ImageBlock.fromBase64(mimeType, data)`
   - `EmbeddedResourceItem(uri, mimeType, text, blob)`:
     - `text != null` → `ContentBlock.TextBlock("[Resource: " + safeUri + "]\n" + maybeTruncate(text, maxEmbeddedTextChars))`
     - `blob != null && !blob.isBlank()`:
       - `mimeType` starting with `image/` → `ContentBlock.ImageBlock.fromBase64(mimeType, blob)`
       - `mimeType` is a document type (`application/pdf`, `text/*`, `application/json`, `application/xml`, `application/csv`, `text/markdown`) → `ContentBlock.DocumentBlock.fromBase64(mimeType, filenameFromUri(uri), blob)`
       - Otherwise → `ContentBlock.TextBlock("[Resource: " + safeUri + " (" + effectiveMime + ", binary)]")`
   - `ResourceLinkItem(uri, name, description, mimeType)` → `ContentBlock.TextBlock("[Resource Link: " + label + " (" + uri + ")]" + descSuffix)`
   - `AudioItem(data, mimeType)` → `ContentBlock.TextBlock("[Audio: " + mimeType + "]")` (until P2 `AudioBlock` in RFC-028+)
3. **Provenance Metadata**:
   - When `promptResult.description()` is non-blank, attaches `Map.of("mcpPromptDescription", promptResult.description())` on the first message (or `Map.of()` when absent).

---

## 5. Part II: Pure-JDK MCP Server (`dev.openhusky.mcp.server`)

### 5.1 Server-Side Domain Models & Functional SPIs

All classes live in `dev.openhusky.mcp.server` inside `protocols/openhusky-mcp` (**0 new dependencies, 0 Servlet, 0 Spring**).

#### `McpServerContext`
```java
public record McpServerContext(
        String sessionId,
        String requestId,
        Principal principal,
        AbortSignal abortSignal,
        Map<String, Object> attributes
) {
    public McpServerContext {
        sessionId = sessionId == null ? "" : sessionId;
        requestId = requestId == null ? "" : requestId;
        principal = principal == null ? Principal.anonymous() : principal;
        abortSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
        attributes = (attributes == null || attributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }
}
```

#### `McpServerResource` & `McpServerResourceTemplate`
```java
public final class McpServerResource {
    public McpModels.ResourceInfo info();
    public List<McpModels.ResourceContent> read(McpServerContext context);

    public static McpServerResource text(String uri, String name, String description, String mimeType, Supplier<String> supplier);
    public static McpServerResource text(String uri, String name, String description, String mimeType, Function<McpServerContext, String> reader);
    public static McpServerResource of(McpModels.ResourceInfo info, Function<McpServerContext, McpModels.ResourceContent> reader);
    public static McpServerResource ofMultiple(McpModels.ResourceInfo info, Function<McpServerContext, List<McpModels.ResourceContent>> reader);
}

public final class McpServerResourceTemplate {
    public McpModels.ResourceTemplate template();
    public Optional<Map<String, String>> match(String uri);
    public List<McpModels.ResourceContent> read(String uri, Map<String, String> variables, McpServerContext context);

    /**
     * Compiles an RFC 6570 Level-1 URI template (e.g. {@code "docs://{category}/{slug}"}) into a
     * pre-compiled {@link Pattern} matching non-empty single-segment values (rejecting {@code ".."}
     * path traversal segments by default).
     */
    public static McpServerResourceTemplate of(
            String uriTemplate,
            String name,
            String description,
            String mimeType,
            BiFunction<Map<String, String>, McpServerContext, McpModels.ResourceContent> reader);
}
```

#### `McpServerPrompt`
```java
public final class McpServerPrompt {
    public McpModels.PromptInfo info();
    public McpModels.PromptResult render(Map<String, String> arguments, McpServerContext context);

    public static McpServerPrompt of(
            String name,
            String description,
            List<McpModels.PromptArgument> arguments,
            BiFunction<Map<String, String>, McpServerContext, McpModels.PromptResult> handler);
}
```
Validation invariant: Before calling `handler`, `McpServer` validates that every `PromptArgument` with `required == true` is present and non-blank in `arguments`; otherwise returns JSON-RPC `-32602 Invalid params` with a clear list of missing arguments.

#### `McpAgentToolOptions` (Configuring `AgentRuntime` Exposed as an MCP Tool)
```java
public record McpAgentToolOptions(
        boolean allowSessionResume,
        boolean readOnly,
        Duration timeout,
        boolean forwardProgressEvents,
        boolean includeSessionIdInOutput
) {
    public static McpAgentToolOptions defaults() {
        return new McpAgentToolOptions(true, false, null, true, true);
    }
}
```
How `McpServer.Builder.agentTool(String toolName, String description, AgentRuntime runtime, McpAgentToolOptions options)` works:
- Exposes an `AgentTool` with JSON Schema:
  - `prompt` (`string`, **required**): Instruction or question for the OpenHusky agent.
  - `session_id` (`string`, optional, exposed only when `allowSessionResume == true`): Optional prior session ID to continue a multi-turn conversation.
- Execution semantics:
  1. Validates `prompt` is non-blank; rejects blank input with `ToolResult.error("Missing required argument: prompt")`.
  2. **Session Isolation & Multi-Tenant Safety**:
     - When `session_id` is omitted (or `allowSessionResume == false`): generates a fresh isolated session ID `"mcp-" + UUID.randomUUID()` owned by `context.principal()` (`tenantId`, `principalId`).
     - When `session_id` is supplied: validates with `SessionHeader.requireSafeSessionId(sessionId)` (preventing path traversal / control characters) and relies on `runtime.openSession(sessionId, context.principal())` which enforces `runtime.sessionAccessPolicy()` (default `TENANT_ISOLATED` — Tenant B cannot resume Tenant A's session!).
  3. **Cancellation & Progress Streaming**:
     - Invokes `session.promptWithParentSignal(Message.UserMessage.of(prompt), context.abortSignal(), Map.of(ToolContext.ATTR_INTERNAL_TRIGGER_SOURCE, "MCP_SERVER"), event -> ...)`!
     - When `forwardProgressEvents == true`:
       - `AgentEvent.ToolCallStarted` → `context.emitProgress("Calling tool: " + tcs.toolName())`
       - `AgentEvent.ToolProgress` → `context.emitProgress(tp.statusMessage())`
       - `AgentEvent.AgentHandoff` → `context.emitProgress("Handoff: " + h.fromProfileId() + " -> " + h.toProfileId())`
       - `AgentEvent.TurnFinished` → `context.emitProgress("Completed turn " + tf.turnIndex())`
     - These progress calls automatically flow through `McpServer` into MCP `notifications/progress` (over stdio lines or HTTP SSE frames) whenever the MCP client supplied `_meta.progressToken`!
  4. **Terminal State Mapping**:
     - `StopReason.ABORTED` → rethrows `AbortSignal.AbortedException`.
     - `RunTerminationReason.SUSPENDED_WAITING_APPROVAL` → returns `ToolResult.error("Agent run suspended awaiting out-of-band human approval (session_id=" + sessionId + ").")`.
     - `StopReason.ERROR` / `GUARDRAIL_BLOCKED` / `QUOTA_EXCEEDED` → returns `ToolResult.error(effectiveMessage)`.
     - Normal completion → returns `ToolResult.ok(finalText)` (optionally appending `[session_id: <id>]` footer or returning it cleanly when `allowSessionResume && includeSessionIdInOutput` so the calling client can continue the conversation!).

---

### 5.2 Transport-Agnostic Core Dispatcher (`McpServer`)

#### Builder API
```java
public final class McpServer implements AutoCloseable {
    public static Builder builder();

    public static final class Builder {
        public Builder serverInfo(String name, String version);        // default "openhusky-mcp-server", "0.1.0"
        public Builder instructions(String instructions);              // optional
        public Builder tool(AgentTool tool);
        public Builder tools(Collection<? extends AgentTool> tools);
        public Builder toolsFrom(Object... annotatedInstances);        // uses AnnotatedToolScanner.scan(...)
        public Builder toolProvider(ToolProvider provider);            // repeatable; dynamic per-principal discovery
        public Builder agentTool(String toolName, String description, AgentRuntime runtime);
        public Builder agentTool(String toolName, String description, AgentRuntime runtime, McpAgentToolOptions options);
        public Builder resource(McpServerResource resource);
        public Builder resourceTemplate(McpServerResourceTemplate template);
        public Builder prompt(McpServerPrompt prompt);
        public Builder permissionPolicy(PermissionPolicy policy);      // default PermissionPolicy.failClosed().build()
        public Builder permissionPolicyResolver(Function<Principal, PermissionPolicy> resolver);
        public Builder hideDeniedToolsFromList(boolean hideDenied);    // default false
        public Builder toolInterceptor(ToolInterceptor interceptor);   // repeatable
        public Builder toolTimeout(Duration toolTimeout);              // optional default timeout for tools
        public Builder stateless(boolean stateless);                   // DEFAULT true (Stateless-first!)
        public Builder maxSessions(int maxSessions);                   // stateful mode only; default 1024
        public Builder sessionIdleTtl(Duration sessionIdleTtl);        // stateful mode only; default 30m
        public Builder maxPageSize(int maxPageSize);                   // <= 0 disables pagination; default 0
        public McpServer build();
    }
}
```

#### Static vs Dynamic Tool Precedence (RFC-020 Parity)
- Static tools registered via `.tool(...)`, `.tools(...)`, `.toolsFrom(...)`, `.agentTool(...)` are stored in a deterministic `LinkedHashMap<String, AgentTool>` (rejecting duplicate static tool names at build time).
- When `toolProviders` are configured, on `tools/list` and `tools/call`:
  - Constructs `ToolResolutionContext(effectiveSessionId, principal, null, Map.of(), attributes)`.
  - Appends provider-returned tools in registration order; **dynamic tools NEVER override static tools** (matching RFC-020 `ResolvedToolCatalog` Fail-Closed invariant; duplicates from providers are ignored with a `DEBUG` log).

#### Fail-Closed `PermissionPolicy` Enforcement
On `tools/call`:
1. Resolve effective `PermissionPolicy`: `permissionPolicyResolver != null ? permissionPolicyResolver.apply(principal) : permissionPolicy` (if resolver returns `null`, Fail-Closed to `PermissionPolicy.failClosed().build()`!).
2. Evaluate `PermissionPolicy.Decision decision = effectivePolicy.evaluate(tool)`:
   - `ALLOW`: proceed to execute `ToolInterceptor` chain → `tool.execute(toolContext, arguments)`.
   - `DENY`: return MCP `CallToolResult` with `isError = true` and `"Permission denied for tool: " + toolName` (HTTP `200 OK` JSON-RPC result per MCP spec so LLM clients can self-correct without crashing transport!).
   - `REQUIRE_APPROVAL`: **Fail-Closed denial** — return MCP `CallToolResult` with `isError = true` and `"Tool '" + toolName + "' requires interactive approval, which is not supported over MCP; execution denied."`.
3. Optionally, if `hideDeniedToolsFromList == true`, `tools/list` filters out any tool whose policy decision is not `ALLOW` for the caller's `Principal` (supporting strict multi-tenant least-privilege discovery).

#### Tool Execution Pipeline (`tools/call`)
1. Validate `params.name` (non-blank string; else `-32602 Invalid params`) and `params.arguments` (absent/null → `Map.of()`, object → `Map<String, Object>`, non-object → `-32602 Invalid params`).
2. Lookup tool in resolved catalog; if absent → return JSON-RPC `-32602 Invalid params` (`"Unknown tool: " + name`) — matching MCP spec (`2025-11-25`)!
3. Evaluate `PermissionPolicy` (Section above).
4. Extract optional `progressToken` from `params._meta.progressToken` (preserving original `JsonNode` type — string or integer — when echoing back in `notifications/progress`!).
5. Create per-request `AbortSignal.Controller requestAbort = AbortSignal.create()`:
   - Link to `transportAbortSignal` (so HTTP disconnect / stdio EOF / server `close()` aborts immediately).
   - Register in `inFlightRequests` map under `cancellationKey(cancellationScope, requestId)` so incoming `notifications/cancelled` aborts `requestAbort` immediately.
   - If effective timeout (`tool.timeout() != null ? tool.timeout() : serverToolTimeout`) is configured, schedule a daemon timeout timer that calls `requestAbort.abort("Tool '" + toolName + "' timed out after " + effectiveTimeout)` (cancelled in `finally`!).
6. Build `ToolContext`:
   - `sessionId = effectiveSessionId` (stateful `Mcp-Session-Id` or `"stateless"`)
   - `runId = "mcp-" + UUID.randomUUID()`
   - `toolCallId = canonicalIdString`
   - `principal = effectivePrincipal`
   - `abortSignal = requestAbort.signal()`
   - `progressEmitter`: if `progressToken != null && notificationSink != null`, increments `AtomicLong step = new AtomicLong(0)` and emits:
     ```json
     {
       "jsonrpc": "2.0",
       "method": "notifications/progress",
       "params": {
         "progressToken": "<token>",
         "progress": 1,
         "message": "<statusMessage>"
       }
     }
     ```
   - `attributes = requestAttributes` (filtering out reserved `ToolContext.isReservedAttributeKey` keys!)
   - `state = Map.of()`
7. Execute `ToolInterceptor` chain (identical waterfall order as `AgentRuntime`: interceptor 0 → interceptor 1 → ... → `tool.execute(toolContext, arguments)`):
   - If `AbortSignal.AbortedException` is thrown (client cancelled, disconnected, or timed out):
     - If caused by timeout → return `CallToolResult(isError = true, "Tool '" + toolName + "' timed out after ...")`.
     - Otherwise → return JSON-RPC error `-32800` ("Request cancelled") so any awaiting HTTP or stdio client unblocks deterministically.
   - Any unexpected `RuntimeException` from a tool or interceptor is caught and converted to `CallToolResult(isError = true, "Tool '" + toolName + "' failed: " + safeMessage)` (never leaking raw stack traces over the wire).
8. Convert `ToolResult` to MCP `CallToolResult` JSON:
   - `TextBlock(text)` → `{"type": "text", "text": text}`
   - `ImageBlock(mediaType, base64Data, url)`:
     - `base64Data != null` → `{"type": "image", "data": base64Data, "mimeType": mediaType}`
     - `url != null` → `{"type": "resource_link", "uri": url, "name": "image", "mimeType": mediaType}`
   - `DocumentBlock(mediaType, filename, base64Data, url, fileId)`:
     - `base64Data != null` → `{"type": "resource", "resource": {"uri": "openhusky://document/" + safeName, "mimeType": mediaType, "blob": base64Data}}`
     - `url != null` → `{"type": "resource_link", "uri": url, "name": safeName, "mimeType": mediaType}`
     - `fileId != null` → `{"type": "text", "text": "[Document: " + fileId + "]"}`
   - `ThinkingBlock` / internal blocks → skipped.
   - If `content` array is empty → emit `[{"type": "text", "text": ""}]`.
   - `isError` → set `"isError": true` when `result.isError()`. (Internal `ToolResult.details` and `stateDelta` are **not** leaked externally.)

#### Complete JSON-RPC 2.0 Method Dispatch Table

| JSON-RPC Method | Capability Guard | Behavior |
| :--- | :--- | :--- |
| `initialize` | Always enabled | Negotiates `protocolVersion` via `McpProtocol.negotiateProtocolVersion(...)`, returns `capabilities` advertising ONLY registered sections (`tools: {}` if tools or toolProviders exist; `resources: {}` if resources or templates exist; `prompts: {}` if prompts exist), `serverInfo: {name, version}`, and optional `instructions` (omitted when blank). In stateful mode, allocates a session in `McpServerSessionRegistry`. |
| `notifications/initialized` | Always enabled | Notification (`id == null`): marks stateful session initialized if stateful; returns `Optional.empty()` (HTTP `202`, stdio no output). |
| `ping` | Always enabled | Returns `{}` (`{"jsonrpc":"2.0","id":<id>,"result":{}}`). |
| `tools/list` | Tools or `ToolProvider` registered (else `-32601`; see Section 10 Q3) | Returns `{"tools": [...]}` (with optional `nextCursor` when `maxPageSize > 0`). Each entry includes `name`, `description`, `inputSchema` (from `ToolSpec.parametersSchema()`, defaulting to `{"type":"object"}`), and `annotations: {"readOnlyHint": true}` when `tool.readOnly()` is `true`. |
| `tools/call` | Tools or `ToolProvider` registered (else `-32601`) | Runs validation → `PermissionPolicy` → `ToolContext` + `AbortSignal` + `progressToken` → `ToolInterceptor` chain → `AgentTool.execute` → `CallToolResult`. |
| `resources/list` | Resources or templates registered (else `-32601`) | Returns `{"resources": [...]}` (with optional `nextCursor` when `maxPageSize > 0`). |
| `resources/templates/list` | Resources or templates registered (else `-32601`) | Returns `{"resourceTemplates": [...]}` (with optional `nextCursor` when `maxPageSize > 0`). |
| `resources/read` | Resources or templates registered (else `-32601`) | Matches exact registered `McpServerResource` first, then `McpServerResourceTemplate` in registration order. Returns `{"contents": [...]}`. Unknown URI → JSON-RPC error `-32002` (`"Resource not found: <uri>"`). |
| `prompts/list` | Prompts registered (else `-32601`) | Returns `{"prompts": [...]}` with `name`, `description`, and `arguments[]` (with optional `nextCursor` when `maxPageSize > 0`). |
| `prompts/get` | Prompts registered (else `-32601`) | Validates `name` & required arguments (`-32602` on missing/unknown), invokes `McpServerPrompt.render(...)`, serializes `description` + `messages[]` (`role`, `content`). |
| `notifications/cancelled` | Always enabled | Notification (`id == null`): extracts `params.requestId` (string or integer) and `params.reason`, aborts matching in-flight `AbortSignal.Controller` in the caller's cancellation scope. |
| Unknown / `sampling/*` / `roots/*` | N/A | Request (`id != null`) → JSON-RPC `-32601 Method not found`. Notification (`id == null`) → silently ignored (`Optional.empty()`). |

#### Pagination Cursor Encoding (when `maxPageSize > 0`)
- Stateless offset cursor encoded as Base64URL `"offset:<N>"` (validated strictly: malformed or negative cursor → `-32602 Invalid params`). Works across multiple K8s Pods with zero server-side state!

#### Stateful Mode (`stateless = false`) — `McpServerSessionRegistry`
- Package-private, `ReentrantLock`-protected `LinkedHashMap<String, SessionRecord>` with access-order LRU eviction (`maxSessions`, default `1024`) and idle TTL expiration (`sessionIdleTtl`, default `30m`).
- Session ID generated from 16 bytes of `SecureRandom` hex (128-bit entropy, URL/header safe).
- Each `SessionRecord` stores `(sessionId, tenantScopeKey, negotiatedProtocolVersion, lastAccessNanos, initialized)`.
- **Tenant Isolation Guard**: On every subsequent request with `Mcp-Session-Id`, `McpServerSessionRegistry` verifies `Objects.equals(record.tenantScopeKey(), callerTenantScopeKey)`. A mismatched tenant/principal is rejected Fail-Closed with HTTP `403 Forbidden` (never leaking another tenant's session!).
- `terminate(sessionId, callerTenantScopeKey)` removes the session and aborts all in-flight `AbortSignal.Controller`s scoped to that session.

---

### 5.3 Stdio Server Transport (`StdioMcpServerTransport`)

`public final class StdioMcpServerTransport implements AutoCloseable`

```java
public static Builder builder(McpServer server);

public static final class Builder {
    public Builder input(InputStream input);                  // default System.in
    public Builder output(OutputStream output);               // default System.out
    public Builder principal(Principal principal);            // default Principal.anonymous()
    public Builder attributes(Map<String, Object> attrs);     // default Map.of()
    public Builder maxLineBytes(int maxLineBytes);            // default 4 * 1024 * 1024 (4 MiB)
    public StdioMcpServerTransport build();
}
```

Lifecycle & Concurrency Contract:
1. **`start()`**: Idempotently starts a virtual reader thread (`HuskyExecutors.startThread("openhusky-mcp-stdio-server-reader", this::readLoop)`).
2. **`runBlocking()`**: Runs `readLoop()` on the calling thread until EOF or `close()` (ideal for CLI `public static void main(String[] args)` MCP servers launched by Claude Code / Cursor).
3. **Concurrent Request Dispatch & Instant Cancellation**:
   - `readLoop()` reads UTF-8 lines (enforcing `maxLineBytes` so an unterminated multi-gigabyte line cannot OOM the JVM).
   - Malformed JSON lines emit a JSON-RPC `-32700 Parse error` (`id: null`) frame and keep reading (never crashing the loop).
   - `notifications/cancelled` is handled **inline** (O(1) non-blocking `ConcurrentHashMap` lookup + `controller.abort(...)`) before returning to read the next line — guaranteeing sub-millisecond cancellation even under heavy load!
   - All JSON-RPC requests (`id != null`) are dispatched to an internal virtual-thread executor (`HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mcp-stdio-worker-")`), allowing concurrent requests and immediate cancellation processing.
4. **Strict Line Framing & Stdout Purity**:
   - Every response and `notifications/progress` frame is serialized as compact single-line JSON (Jackson default, no pretty printing) followed by `\n` + `flush()`, guarded strictly by `ReentrantLock writeLock` (never `synchronized` across I/O; concurrent virtual threads can never interleave partial JSON frames!).
   - `StdioMcpServerTransport` NEVER writes to `System.out` via `println` or logging; only JSON-RPC frames touch `output`.
5. **Clean EOF & `close()`**:
   - On input EOF, waits briefly for in-flight requests to finish (or exits immediately when none are active), then closes cleanly.
   - `close()` is idempotent: sets `closed`, aborts all in-flight stdio requests via a transport-wide `AbortSignal.Controller`, closes the reader, and shuts down the worker executor via `HuskyExecutors.close(...)`.

---

### 5.4 Pure-JDK Streamable HTTP Server (`JdkHttpMcpServerHandler` & `McpHttpServer`)

#### `McpHttpPrincipalResolver` & `McpHttpAuthException`
```java
@FunctionalInterface
public interface McpHttpPrincipalResolver {
    /**
     * Authenticates an incoming MCP HTTP request and returns the verified {@link Principal}.
     * Returning {@code null} is treated Fail-Closed as HTTP 401 Unauthorized.
     * Throw {@link McpHttpAuthException} to customize status code (401/403) and {@code WWW-Authenticate}.
     */
    Principal resolve(HttpExchange exchange);
}

public class McpHttpAuthException extends RuntimeException {
    public McpHttpAuthException(int statusCode, String message);
    public McpHttpAuthException(int statusCode, String message, String wwwAuthenticate);
    public int statusCode();
    public String wwwAuthenticate();
}
```

#### `JdkHttpMcpServerHandler implements HttpHandler`
```java
public final class JdkHttpMcpServerHandler implements HttpHandler {
    public static final String DEFAULT_ENDPOINT_PATH = "/mcp";
    public static final int DEFAULT_MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024; // 4 MiB

    public static JdkHttpMcpServerHandler of(McpServer server);
    public static Builder builder(McpServer server);

    public static final class Builder {
        public Builder endpointPath(String endpointPath);                     // default "/mcp"
        public Builder principalResolver(McpHttpPrincipalResolver resolver);  // optional (required on non-loopback via McpHttpServer)
        public Builder maxRequestBodyBytes(int maxBytes);                     // default 4 MiB -> HTTP 413
        public Builder validateOrigin(boolean validateOrigin);                // default true (DNS rebinding guard)
        public Builder allowedOrigins(Collection<String> origins);            // optional explicit allowlist
        public Builder corsAllowOrigin(String corsAllowOrigin);               // default null (CORS disabled by default)
        public Builder corsAllowHeaders(String corsAllowHeaders);             // default "Content-Type, Authorization, Accept, Mcp-Session-Id, MCP-Protocol-Version"
        public Builder heartbeatInterval(Duration heartbeatInterval);         // default 15s for active SSE streams
        public JdkHttpMcpServerHandler build();
    }
}
```

#### HTTP Request Handling & Security Flow
1. **Path Matching**: Matches `""`, `"/"` (when mounted directly at `/mcp` context), or `endpointPath` / `endpointPath + "/"`; all other paths return `404 Not Found`.
2. **`OPTIONS`**: Applies CORS headers (if `corsAllowOrigin != null`) and returns `204 No Content`.
3. **DNS Rebinding `Origin` Protection (MCP Streamable HTTP Spec)**:
   - When `validateOrigin == true` and the incoming request includes an `Origin` header:
     - If `allowedOrigins` is non-empty: `Origin` MUST match an entry in `allowedOrigins`; else `403 Forbidden`.
     - If `allowedOrigins` is empty: `Origin` host MUST be a loopback host (`localhost`, `127.0.0.1`, `[::1]`) or equal to the request's `Host` header host; else `403 Forbidden`.
   - Requests with no `Origin` header (standard non-browser MCP clients: Claude Code, Cursor, Java `HttpClient`, curl) pass cleanly.
4. **Method Routing**:
   - `GET`: returns `405 Method Not Allowed` with `Allow: POST, OPTIONS` (stateless) or `Allow: POST, DELETE, OPTIONS` (stateful).
   - `DELETE`:
     - If `server.isStateless()` → `405 Method Not Allowed` (`Allow: POST, OPTIONS`).
     - If stateful → authenticates via `principalResolver`, reads `Mcp-Session-Id` (missing → `400`), terminates session via `McpServerSessionRegistry` (wrong tenant → `403`, not found → `404`, terminated → `204 No Content`).
   - `POST`:
     1. Authenticate via `principalResolver` (if configured): `null` → `401 Unauthorized`; `McpHttpAuthException` → `ex.statusCode()` + optional `WWW-Authenticate` header.
     2. Validate `Content-Type` contains `application/json` (else `415 Unsupported Media Type`).
     3. Validate `Accept` header (if present and non-blank, must accept at least one of `application/json`, `text/event-stream`, `*/*`, or `application/*`; else `406 Not Acceptable`). Record `boolean clientAcceptsSse = acceptsEventStream(acceptHeader)`.
     4. Read request body strictly bounded by `maxRequestBodyBytes` (checking `Content-Length` fast-path + `readNBytes(max + 1)` — exceeding returns `413 Payload Too Large` with `Connection: close`).
     5. Parse JSON via `McpProtocol.mapper().readTree(...)`:
        - Syntax error → HTTP `400 Bad Request` with JSON-RPC `-32700 Parse error`.
        - Non-object (including JSON array batches removed in MCP `2025-06-18`+) → HTTP `400 Bad Request` with JSON-RPC `-32600 Invalid Request`.
     6. Stateful session enforcement (skipped completely when `server.isStateless() == true`!):
        - If method is NOT `"initialize"`:
          - Missing `Mcp-Session-Id` header → HTTP `400 Bad Request`.
          - Unknown / idle-expired `Mcp-Session-Id` → HTTP `404 Not Found` (allowing OpenHusky's `StreamableHttpMcpTransport` to transparently re-initialize and retry!).
          - `Mcp-Session-Id` owned by another `(tenantId, principalId)` → HTTP `403 Forbidden`.
     7. Notification (`id == null`):
        - Dispatch to `McpServer` (e.g., `notifications/initialized`, `notifications/cancelled`).
        - Return HTTP `202 Accepted` (`sendResponseHeaders(202, -1)`).
     8. Request (`id != null`):
        - Create a lazy `McpJdkSseSession` (modeling `A2aJdkSseSession` with `ReentrantLock writeLock`, deferred SSE header commit, activity-suppressed periodic `: keepalive\n\n` heartbeats on virtual writer threads, and client-disconnect `AbortSignal` trigger!).
        - `notificationSink`:
          - If `clientAcceptsSse == true`: first `notifications/progress` commits HTTP `200 OK` with `Content-Type: text/event-stream; charset=utf-8`, `Cache-Control: no-cache`, `X-Accel-Buffering: no`, `MCP-Protocol-Version`, and optional `Mcp-Session-Id`, then writes `event: message\ndata: <compact-json>\n\n` + `flush()`.
          - If `clientAcceptsSse == false`: drops progress notifications cleanly.
        - On completion of `McpServer.dispatch(...)`:
          - If SSE headers were already committed → write final JSON-RPC response as `event: message\ndata: <compact-json>\n\n`, flush, mark completed, and close stream.
          - If SSE headers were NOT committed (99% fast path!) → send crisp HTTP `200 OK` with `Content-Type: application/json; charset=utf-8`, `MCP-Protocol-Version`, optional `Mcp-Session-Id` (on stateful `initialize`), and JSON body!

#### `McpHttpServer` (Standalone Pure-JDK Launcher)
```java
public final class McpHttpServer implements AutoCloseable {
    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 8088;

    public static McpHttpServer start(McpServer server, int port) throws IOException;
    public static Builder builder(McpServer server);

    public int port();
    public String host();
    public String endpointPath();
    public String endpointUrl();
    @Override
    public void close();

    public static final class Builder {
        public Builder host(String host);                                     // default "127.0.0.1"
        public Builder port(int port);                                        // 0..65535, default 8088
        public Builder endpointPath(String endpointPath);                     // default "/mcp"
        public Builder principalResolver(McpHttpPrincipalResolver resolver);  // required for non-loopback unless allowUnauthenticatedRemote(true)
        public Builder allowUnauthenticatedRemote(boolean allow);             // default false (Fail-Closed!)
        public Builder maxRequestBodyBytes(int maxBytes);                     // default 4 MiB
        public Builder validateOrigin(boolean validateOrigin);                // default true
        public Builder allowedOrigins(Collection<String> origins);
        public Builder corsAllowOrigin(String corsAllowOrigin);
        public Builder heartbeatInterval(Duration heartbeatInterval);
        public McpHttpServer start() throws IOException;
    }
}
```
- **Fail-Closed Non-Loopback Guard** (identical to `OpenHuskyDevUi`):
  ```java
  if (!isLoopbackHost(this.host) && !builder.allowUnauthenticatedRemote && builder.principalResolver == null) {
      throw new IllegalStateException(
              "Refusing to bind McpHttpServer to non-loopback host '" + this.host
                      + "' without principalResolver or explicit allowUnauthenticatedRemote(true)");
  }
  ```
- Uses `HttpServer.create(new InetSocketAddress(host, port), 0)` with `HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mcp-http-server-")`.
- `close()` is idempotent: stops `HttpServer`, aborts in-flight `McpServer` calls (without closing caller-owned `AgentRuntime`s), and shuts down the HTTP executor via `HuskyExecutors.close(...)`.

---

## 6. Part III: Architecture Guardrails & Spring Boot Starter Integration

### 6.1 Strengthened `McpArchitectureGuardrailTest`

Update `protocols/openhusky-mcp/src/test/java/dev/openhusky/mcp/McpArchitectureGuardrailTest.java` so `dev.openhusky.mcp..` (including `dev.openhusky.mcp.server..`) is verified to NEVER depend on:
- Frameworks & reactive stacks: `org.springframework..`, `reactor..`, `io.netty..`, `org.bsc.langgraph4j..`, `com.alibaba.ttl..`
- Servlet APIs: `jakarta.servlet..`, `javax.servlet..`
- Persistence/JDBC: `java.sql..`, `javax.sql..`, `org.sqlite..`, `jakarta.persistence..`, `javax.persistence..`, `org.hibernate..`
- External MCP SDKs: `io.modelcontextprotocol..`
- Sibling OpenHusky modules: `dev.openhusky.agui..`, `dev.openhusky.a2a..`, `dev.openhusky.otel..`, `dev.openhusky.skills..`, `dev.openhusky.sandbox..`, `dev.openhusky.eval..`, `dev.openhusky.flow..`, `dev.openhusky.devui..`, `dev.openhusky.cluster..`, `dev.openhusky.spring..`, `dev.openhusky.harness..`

### 6.2 `integrations/openhusky-spring-boot-starter` (100% Opt-In, Pure-JDK Properties)

#### 6.2.1 `OpenHuskyProperties.Mcp` Additions (zero optional imports!)
```java
private boolean registerResourceTools = false;
private int resourceMaxChars = 32_000;
private int resourceMaxBytes = 65_536;
private boolean includeServerInstructions = false;
```
All 4 fields are pure JDK primitives (`boolean` / `int`), preserving `SpringStarterArchitectureGuardrailTest.openHuskyPropertiesMustNotReferenceOptionalIntegrationTypes()`.

#### 6.2.2 `OpenHuskyMcpAutoConfiguration` Additions
1. **Opt-In Resource Tools Customizer** (`openhusky.mcp.register-resource-tools=true`):
   ```java
   @Bean
   @ConditionalOnBean(McpToolkit.class)
   @ConditionalOnProperty(prefix = "openhusky.mcp", name = "register-resource-tools", havingValue = "true")
   public NamedAgentRuntimeCustomizer openHuskyMcpResourceToolsCustomizer(
           McpToolkit toolkit,
           OpenHuskyProperties properties
   )
   ```
   - Builds per-agent `McpResourceToolkit` using `resourceMaxChars` / `resourceMaxBytes` and applies the same per-server `openhusky.mcp.servers.<name>.agents` allowlist via `.serverFilter(...)`!
   - Registers `builder.toolProvider(resourceToolkit)` (which returns `List.of()` automatically when the agent's visible servers have no `resources` capability!).
2. **Opt-In Server Instructions Decorator** (`openhusky.mcp.include-server-instructions=true`):
   ```java
   @Bean
   @Order(100)
   @ConditionalOnBean(McpToolkit.class)
   @ConditionalOnProperty(prefix = "openhusky.mcp", name = "include-server-instructions", havingValue = "true")
   public SystemPromptDecorator openHuskyMcpSystemPromptDecorator(
           McpToolkit toolkit,
           OpenHuskyProperties properties
   )
   ```
   - Computes the filtered instructions for `agentName` (respecting per-server `agents` allowlists) and appends them to the upstream system prompt only when non-empty.

#### 6.2.3 Multi-Bean `SystemPromptDecorator` Composition Fix
To ensure `openHuskySkillsSystemPromptDecorator` and `openHuskyMcpSystemPromptDecorator` compose seamlessly when both `openhusky-skills` and `openhusky-mcp` are active:
1. **`SystemPromptDecorator.java`**: Add default `compose(String agentName, Function<AgentRuntime.SessionContext, String> previous)` method.
2. **`OpenHuskySkillsAutoConfiguration.java`**: Change `@ConditionalOnMissingBean(SystemPromptDecorator.class)` → `@ConditionalOnMissingBean(name = "openHuskySkillsSystemPromptDecorator")` (and add `@Order(0)`).
3. **`OpenHuskyAutoConfiguration.java:628`**: Replace `findFirst()` with ordered reduction across all `SystemPromptDecorator` beans:
   ```java
   List<SystemPromptDecorator> decorators = systemPromptDecorators.orderedStream().toList();
   if (!decorators.isEmpty()) {
       Function<AgentRuntime.SessionContext, String> supplier = null;
       for (SystemPromptDecorator decorator : decorators) {
           if (supplier == null) {
               supplier = decorator.decorate(agentName, systemPrompt);
           } else {
               supplier = decorator.compose(agentName, supplier);
           }
       }
       if (supplier != null) {
           builder.systemPromptSupplier(supplier);
       }
   }
   ```
   When only 1 decorator exists (Skills alone or MCP alone), `decorate(...)` runs once with zero extra overhead; when both exist, Skills builds its dynamic prompt supplier once and MCP appends its precomputed server instructions cleanly!

---

## 7. Security, Concurrency & Resource Bounds

| Threat / Failure Mode | Architectural Mitigation |
| :--- | :--- |
| **Virtual-thread pinning on blocking I/O** | Zero `synchronized` blocks across stdio/HTTP/session I/O; strictly `ReentrantLock` for stdio writes, SSE frame writes, and stateful session LRU cache. |
| **Interleaved JSON lines on concurrent stdio tool calls** | `StdioMcpServerTransport` serializes every stdout write (`JSON + '\n' + flush()`) under `ReentrantLock writeLock`. |
| **Untrusted client triggering write tools on `McpServer`** | `McpServer` evaluates `PermissionPolicy` Fail-Closed; `DENY` and `REQUIRE_APPROVAL` both reject execution without invoking the tool. |
| **Accidental unauthenticated remote MCP Server exposure** | `McpHttpServer` defaults to `127.0.0.1` and throws `IllegalStateException` on non-loopback bind unless `principalResolver` or explicit `allowUnauthenticatedRemote(true)` is set. |
| **Browser DNS rebinding attack against loopback MCP Server** | `JdkHttpMcpServerHandler` validates `Origin` header by default (`validateOrigin = true`), rejecting untrusted cross-origin requests with HTTP `403`. |
| **Oversized HTTP / stdio payload OOM** | Bounded reads (`DEFAULT_MAX_REQUEST_BODY_BYTES = 4 MiB`, `maxLineBytes = 4 MiB`); HTTP rejects with `413 Payload Too Large`. |
| **Giant MCP resource blowing up LLM context window** | `McpResourceToolkit` enforces cumulative `maxChars` (`32,000`) + `maxBytes` (`64 KiB`) + `maxListLimit` (`200`), truncates on code-point boundaries with an explicit notice, and omits binary base64 blobs by default. |
| **Cross-tenant `Mcp-Session-Id` hijacking (stateful mode)** | `McpServerSessionRegistry` binds every session to `principal.tenantId() + "\0" + principal.id()` and returns `403 Forbidden` on mismatch; bounded LRU (`1024`) + idle TTL (`30m`) prevents memory exhaustion. |
| **Multi-tenant resource/prompt credential bleed (client side)** | `McpResourceToolkit` and `McpToolkit` propagate `McpRequestContext(serverName, principal, attributes)` to `McpClient`, honoring `McpAuthProvider` and `TENANT_SCOPED_STATEFUL`. |
| **Zombie tool execution after cancel / disconnect / timeout** | `McpServer` links per-request `AbortSignal.Controller` to `notifications/cancelled`, HTTP SSE disconnect, stdio EOF/`close()`, and optional `toolTimeout`. |
| **Path traversal in URI templates or `agentTool` session resume** | `McpServerResourceTemplate` rejects `..` / control chars in captured variables; `agentTool` validates `session_id` with `SessionHeader.requireSafeSessionId` and delegates tenant verification to `AgentRuntime.sessionAccessPolicy()`. |

---

## 8. Detailed Implementation Plan & File Inventory

### Phase 1: Client-Side Closure (`protocols/openhusky-mcp`, `dev.openhusky.mcp`)
1. Edit `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/McpProtocol.java`: add JSON-RPC error codes (`-32700`, `-32600`, `-32602`, `-32603`), `SUPPORTED_PROTOCOL_VERSIONS`, and `negotiateProtocolVersion(...)`.
2. Edit `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/McpModels.java`: add `ResourceListPage`.
3. Edit `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/McpClient.java`: add `McpRequestContext` & `AbortSignal` overloads for `listResources`, `listResourcesPage`, `listResourceTemplates`, `readResource`, `listPrompts`, `getPrompt`.
4. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/McpResourceToolkit.java`: optional capability-gated `ToolProvider` exposing `mcp__list_resources` and `mcp__read_resource`.
5. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/McpPromptMapper.java`: `PromptResult` → `List<Message>` & `toSingleUserMessage(...)`.
6. Edit `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/McpToolkit.java`: capability-aware tool startup/refresh, `serverInstructions*`, `appendServerInstructions`, resource/prompt facades, and `resourceToolkit()` / `resourceTools()` / `resourceToolProvider()`.

### Phase 2: Pure-JDK MCP Server (`protocols/openhusky-mcp`, `dev.openhusky.mcp.server`)
7. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpServerContext.java`.
8. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpServerResource.java`.
9. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpServerResourceTemplate.java`.
10. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpServerPrompt.java`.
11. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpAgentToolOptions.java`.
12. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpServerSessionRegistry.java` (package-private).
13. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpServer.java` (core dispatcher + `agentTool` adapter).
14. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/StdioMcpServerTransport.java`.
15. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpHttpPrincipalResolver.java`.
16. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpHttpAuthException.java`.
17. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpJdkSseSession.java` (package-private).
18. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/JdkHttpMcpServerHandler.java`.
19. Create `protocols/openhusky-mcp/src/main/java/dev/openhusky/mcp/server/McpHttpServer.java`.

### Phase 3: Guardrails, Spring Boot Starter & Documentation
20. Edit `protocols/openhusky-mcp/src/test/java/dev/openhusky/mcp/McpArchitectureGuardrailTest.java`: add Servlet, JPA/Hibernate, and sibling module rules across `dev.openhusky.mcp..`.
21. Edit `integrations/openhusky-spring-boot-starter/src/main/java/dev/openhusky/spring/OpenHuskyProperties.java`: add 4 pure-JDK opt-in fields on `OpenHuskyProperties.Mcp`.
22. Edit `integrations/openhusky-spring-boot-starter/src/main/java/dev/openhusky/spring/SystemPromptDecorator.java`, `OpenHuskyAutoConfiguration.java`, `OpenHuskySkillsAutoConfiguration.java`, and `OpenHuskyMcpAutoConfiguration.java`.
23. Update `protocols/openhusky-mcp/AGENTS.md` and root `AGENTS.md` (Rule 3).

---

## 9. Comprehensive Offline Verification Plan (100% Pure JDK, JDK 17 & 21)

All tests MUST run 100% offline with `./mvnw -B -ntp test` on **both JDK 17 and JDK 21**:

1. **`McpResourceToolkitAndInstructionsTest`**:
   - Capability-gating: server without `resources` capability → `McpResourceToolkit.tools()` and `resolve(...)` return `List.of()`; server with `resources` → returns `[mcp__list_resources, mcp__read_resource]` (`PARALLEL_SAFE`, `readOnly() == true`).
   - Resource-only server (`capabilities: {resources: {}}`, no `tools`) initializes cleanly in `McpToolkit` without invoking `tools/list`.
   - `mcp__list_resources`: server filter, cursor pagination, `limit` clamping, template listing, graceful `-32601` fallback when templates unsupported.
   - `mcp__read_resource`: `maxChars` & `maxBytes` truncation at valid UTF-16 code-point boundary (emoji/CJK), truncation notice, binary base64 blob default omission, opt-in `allowInlineBinaryDocuments` (`ImageBlock` + `DocumentBlock`).
   - Multi-tenant `McpRequestContext` propagation: verifies `Principal` and `ToolContextKey` attributes reach `McpAuthProvider.authorizationHeaders(McpRequestContext)` during `mcp__list_resources`, `mcp__read_resource`, `McpToolkit.listPrompts`, and `McpToolkit.getPrompt`.
   - `serverInstructions()` / `serverInstructionsByName()` / `appendServerInstructions(...)`: deterministic ordering, blank filtering, `serverFilter` scoping.
2. **`McpPromptMapperTest`**:
   - Maps `TextItem`, `ImageItem`, `EmbeddedResourceItem` (text, `image/*`, `application/pdf` → `DocumentBlock`, generic binary), `ResourceLinkItem`, `AudioItem`.
   - Maps `user` → `UserMessage`, `assistant` → `AssistantMessage`, rejects invalid roles Fail-Closed.
   - `toSingleUserMessage(...)` lossless block preservation for user-only prompts and clean flattening for multi-role prompts.
3. **`McpServerCoreTest`**:
   - `initialize` capability reflection (only registered capabilities advertised), protocol version negotiation, optional `instructions`.
   - `tools/list` & `tools/call` across `.tool(...)`, `.toolsFrom(@Tool)`, `.toolProvider(...)` (verifying static-over-dynamic shadowing protection), and `.agentTool(...)` (fresh session isolation, `session_id` resume, tenant isolation, `AbortSignal` propagation, progress forwarding).
   - Fail-Closed `PermissionPolicy`: `ALLOW` executes, `DENY` returns `isError=true`, `REQUIRE_APPROVAL` returns `isError=true` without invoking tool; per-principal `permissionPolicyResolver` + `hideDeniedToolsFromList`.
   - `ToolInterceptor` chain invocation order and argument rewriting.
   - `resources/list`, `resources/templates/list`, `resources/read` (static + RFC 6570 template extraction + path traversal rejection + `-32002` not found).
   - `prompts/list`, `prompts/get` (required argument validation `-32602`, rendering).
   - Unknown / deprecated methods (`sampling/createMessage`, `roots/list`) → `-32601 Method not found`.
   - Stateless cursor pagination (`maxPageSize > 0`).
4. **`McpStdioRoundTripTest`**:
   - Spawns a pure-Java child JVM running `McpServer` + `StdioMcpServerTransport` and connects OpenHusky's `McpClient` + `StdioMcpTransport`.
   - Verifies full round-trip: `initialize` (with `instructions`), `ping`, `tools/list`, `tools/call` (text + image + document + `isError`), live `notifications/progress`, concurrent `tools/call` + `AbortSignal` → `notifications/cancelled` cancelling an in-flight slow tool immediately, `resources/list` + `resources/read`, `prompts/list` + `prompts/get`, and clean EOF shutdown.
5. **`McpStreamableHttpRoundTripTest`**:
   - Launches `McpHttpServer` on ephemeral port (`127.0.0.1:0`) and connects OpenHusky's `McpClient` + `StreamableHttpMcpTransport` (both `STATELESS` and `SHARED_STATEFUL` / `TENANT_SCOPED_STATEFUL`).
   - Verifies:
     - Fast-path `application/json` response when no progress notifications fire.
     - Automatic lazy SSE (`text/event-stream`) upgrade when `ToolContext.emitProgress` fires during `tools/call`, delivering all `ProgressNotification`s and final `CallToolResult`.
     - `notifications/initialized` → `202 Accepted`; `GET /mcp` → `405`; `DELETE /mcp` → `405` (stateless) / `204` (stateful).
     - Stateful mode: `Mcp-Session-Id` issuance, HTTP `404` expired-session auto-reinit by `StreamableHttpMcpTransport`, HTTP `403` cross-tenant session hijacking rejection, LRU eviction & TTL expiry.
     - Security guards: `McpHttpPrincipalResolver` (`401` + `WWW-Authenticate`, `403`), `413 Payload Too Large` body ceiling, `Origin` DNS-rebinding `403`, Fail-Closed non-loopback `McpHttpServer` refusal without auth.
6. **`McpArchitectureGuardrailTest` & Spring Boot Starter Tests**:
   - ArchUnit verifies zero Servlet / Spring / Reactor / Netty / JDBC / sibling dependencies in `dev.openhusky.mcp..`.
   - `OpenHuskyMcpAutoConfigurationTest`: verifies `register-resource-tools=true`, `include-server-instructions=true`, per-server `agents` allowlist scoping, and simultaneous Skills + MCP `SystemPromptDecorator` composition.
   - `SpringStarterArchitectureGuardrailTest`: verifies `OpenHuskyProperties` remains 100% pure JDK.

---

## 10. Coordinator Sign-Off & Locked Decisions

All three recommended defaults below are **Approved** for implementation:
1. **Default `PermissionPolicy` on `McpServer.Builder`**: **`PermissionPolicy.failClosed().build()`** (100% symmetric with `AgentRuntime.Builder`).
2. **`McpServer.Builder.agentTool(...)` Parameter Name**: **`prompt`** (required) + optional **`session_id`**.
3. **Zero-Tool `McpServer` (`tools/list`)**: **Strict MCP spec compliance** — omit `tools` from `initialize.capabilities` and return JSON-RPC `-32601 Method not found` if called.
4. **Deterministic Cancellation Tests**: In `McpStdioRoundTripTest` / `McpStreamableHttpRoundTripTest`, synchronize in-flight cancellation using an initial `notifications/progress` signal from the slow tool (no `Thread.sleep` races) so tests are 100% deterministic on both JDK 17 and JDK 21 Virtual Threads.
