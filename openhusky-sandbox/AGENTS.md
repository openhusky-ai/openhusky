# AGENTS.md — `husky-sandbox`

Module-specific invariants for the pure JDK 21 Unified Execution Plane (`io.github.huskyruntime.sandbox`).

## 1. Zero-Framework & Module Isolation Guardrails (Enforced by `SandboxArchitectureGuardrailTest`)

- `husky-sandbox` MUST depend ONLY on `husky-core` (and transitively `husky-session` / `husky-ai`), `jackson-databind`, and `slf4j-api` at compile scope.
- NEVER add Spring, Project Reactor, Netty, Jakarta/Javax Servlet API, JDBC/SQLite, `docker-java`, `zt-exec`, LangGraph4j, or `TransmittableThreadLocal`.
- **Zero compile-time coupling with sibling extensions**: `husky-sandbox` main sources MUST NEVER import `io.github.huskyruntime.skills..`, `io.github.huskyruntime.mcp..`, or `io.github.huskyruntime.agui..`. `AgentSandbox#mountBundles` accepts pure JDK `Map<String, Map<String, byte[]>>` compatible with `SkillRegistry#exportAllFiles()` (`husky-skills` is `test` scope only).

## 2. Security & Execution Plane Invariants

- **Strict path confinement (`SandboxPaths`)**: Reject null bytes, leading `/` or `\`, backslashes `\`, and any `..` segment. Filesystem backends MUST verify `toRealPath().startsWith(realRoot)` on reads, writes (walking up to nearest existing ancestor + checking target symlink), deletes, `list`, and `exec` working directories.
- **Bounded I/O & Virtual-Thread stream draining (`ProcessRunner`)**: Drain `stdout` and `stderr` concurrently on separate Virtual Threads up to `maxOutputBytes` per stream while draining remaining output to EOF. `readBytes` MUST check file size before allocating/reading full bytes into memory.
- **Process-tree cancellation**: Wire `AbortSignal.onAbort(...)` before waiting on any subprocess and kill `process.descendants()` + `process.destroyForcibly()` on abort or timeout.
- **Fail-closed OS sandboxing (`LocalOsSandbox`)**: Default `FallbackPolicy` is `FAIL_CLOSED`. Never silently downgrade to unsandboxed host execution unless `ALLOW_HOST_FALLBACK` is explicitly configured.
- **Virtual-thread safety**: NEVER hold `synchronized` locks across blocking subprocess or file I/O — use `ReentrantLock`.
