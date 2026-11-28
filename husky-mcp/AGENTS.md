# AGENTS.md — `husky-mcp`

Module-specific invariants for the pure JDK 21 MCP client and `husky-core` tool bridge (`io.github.huskyruntime.mcp`).

## 1. Zero-Framework & Dependency Guardrails (Enforced by `McpArchitectureGuardrailTest`)

- `husky-mcp` MUST depend ONLY on `husky-core` (and transitively `husky-session` / `husky-ai`), `jackson-databind`, and `slf4j-api` at compile scope.
- NEVER add Spring, Project Reactor, Netty, LangGraph4j, `TransmittableThreadLocal`, JDBC/SQLite, or `io.modelcontextprotocol.sdk` dependencies.
- Reuse `ProviderConfig.sharedObjectMapper()`, `SseReader`, `EnvProxySelector.systemDefault()`, and `AbortSignal` from `husky-ai`.

## 2. Virtual-Thread & Protocol Invariants

- **Never hold `synchronized` across I/O**: Use `ReentrantLock` for stdio writes, lifecycle transitions, and HTTP 404 session re-initialization.
- **64-char 3-provider tool naming**: `McpToolNaming` MUST sanitize names to `[a-zA-Z0-9_-]` and truncate deterministically at 64 chars (55-char prefix + `_` + 8-char SHA-256) so tools pass OpenAI, Anthropic, and Gemini schemas simultaneously.
- **Fail-Closed security with untrusted MCP annotations**:
  - `McpToolAdapter` maps `ToolAnnotations.readOnlyHint == true` ONLY to `ToolExecutionMode.PARALLEL_SAFE` scheduling; it NEVER bypasses `husky-core`'s `PermissionPolicy` or `ApprovalDecision.Handler`.
  - All MCP server tools remain subject to `PermissionPolicy.failClosed()` and explicit allow/approval rules in `AgentRuntime`.
- **Clean cancellation & shutdown**: `AbortSignal` MUST close active HTTP SSE streams immediately and send best-effort `notifications/cancelled` without blocking the abort listener thread.
