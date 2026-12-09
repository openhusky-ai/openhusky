# AGENTS.md — `openhusky-mcp`

Module-specific invariants for the pure JDK 17+ (JDK 21+ Virtual Threads) MCP client, `openhusky-core` tool/resource/prompt bridge (`dev.openhusky.mcp`), and pure-JDK MCP server (`dev.openhusky.mcp.server`).

## 1. Zero-Framework & Dependency Guardrails (Enforced by `McpArchitectureGuardrailTest`)

- `openhusky-mcp` MUST depend ONLY on `openhusky-core` (and transitively `openhusky-session` / `openhusky-ai`), `jackson-databind`, and `slf4j-api` at compile scope.
- NEVER add Spring, Servlet API (`jakarta.servlet.*` / `javax.servlet.*`), Project Reactor, Netty, LangGraph4j, `TransmittableThreadLocal`, JDBC/SQLite, JPA/Hibernate, `io.modelcontextprotocol.sdk`, or sibling OpenHusky protocol/extension/cluster/spring/harness dependencies.
- Standalone HTTP server hosting in `dev.openhusky.mcp.server` MUST use only the JDK's built-in `com.sun.net.httpserver`.
- Reuse `ProviderConfig.sharedObjectMapper()`, `SseReader`, `EnvProxySelector.systemDefault()`, `HuskyExecutors`, and `AbortSignal` from `openhusky-ai`.

## 2. Virtual-Thread & Protocol Invariants

- **Never hold `synchronized` across I/O**: Use `ReentrantLock` for stdio writes (client & server), lifecycle transitions, HTTP 404 session re-initialization, SSE frame writes, and stateful server session registry.
- **64-char 3-provider tool naming**: `McpToolNaming` MUST sanitize names to `[a-zA-Z0-9_-]` and truncate deterministically at 64 chars (55-char prefix + `_` + 8-char SHA-256) so tools pass OpenAI, Anthropic, and Gemini schemas simultaneously.
- **Fail-Closed security on client & server**:
  - Client `McpToolAdapter` maps `ToolAnnotations.readOnlyHint == true` ONLY to `ToolExecutionMode.PARALLEL_SAFE` scheduling; it NEVER bypasses `openhusky-core`'s `PermissionPolicy` or `ApprovalDecision.Handler`.
  - `McpResourceToolkit` is opt-in, capability-gated (returns `List.of()` when 0 capable servers exist), and enforces `maxChars` / `maxBytes` limits plus default binary blob omission.
  - `McpServer` defaults to `stateless = true` and `PermissionPolicy.failClosed().build()`, treating both `DENY` and `REQUIRE_APPROVAL` as Fail-Closed execution denial.
  - `McpHttpServer` binds `127.0.0.1` by default and refuses non-loopback binds without a `McpHttpPrincipalResolver` (unless `allowUnauthenticatedRemote(true)` is explicitly configured).
  - `JdkHttpMcpServerHandler` enforces `Origin` DNS-rebinding protection, bounded request bodies (`413`), and `tenantScopeKey` session ownership checks (`403`) in stateful mode.
- **Clean cancellation & shutdown**: `AbortSignal` MUST close active HTTP SSE streams immediately, emit/handle best-effort `notifications/cancelled` without blocking reader loops, and preserve stdout purity in `StdioMcpServerTransport`.
