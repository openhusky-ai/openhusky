# AGENTS.md — `openhusky-mcp`

Module-specific invariants for the pure JDK 21 MCP client and `openhusky-core` tool bridge (`dev.openhusky.mcp`).

## 1. Zero-Framework & Dependency Guardrails (Enforced by `McpArchitectureGuardrailTest`)

- `openhusky-mcp` MUST depend ONLY on `openhusky-core` (and transitively `openhusky-session` / `openhusky-ai`), `jackson-databind`, and `slf4j-api` at compile scope.
- NEVER add Spring, Project Reactor, Netty, LangGraph4j, `TransmittableThreadLocal`, JDBC/SQLite, or `io.modelcontextprotocol.sdk` dependencies.
- Reuse `ProviderConfig.sharedObjectMapper()`, `SseReader`, `EnvProxySelector.systemDefault()`, and `AbortSignal` from `openhusky-ai`.

## 2. Virtual-Thread & Protocol Invariants

- **Never hold `synchronized` across I/O**: Use `ReentrantLock` for stdio writes, lifecycle transitions, and HTTP 404 session re-initialization.
- **64-char 3-provider tool naming**: `McpToolNaming` MUST sanitize names to `[a-zA-Z0-9_-]` and truncate deterministically at 64 chars (55-char prefix + `_` + 8-char SHA-256) so tools pass OpenAI, Anthropic, and Gemini schemas simultaneously.
- **Fail-Closed security with untrusted MCP annotations**:
  - `McpToolAdapter` maps `ToolAnnotations.readOnlyHint == true` ONLY to `ToolExecutionMode.PARALLEL_SAFE` scheduling; it NEVER bypasses `openhusky-core`'s `PermissionPolicy` or `ApprovalDecision.Handler`.
  - All MCP server tools remain subject to `PermissionPolicy.failClosed()` and explicit allow/approval rules in `AgentRuntime`.
- **Clean cancellation & shutdown**: `AbortSignal` MUST close active HTTP SSE streams immediately and send best-effort `notifications/cancelled` without blocking the abort listener thread.
