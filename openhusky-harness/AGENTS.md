# AGENTS.md — `openhusky-harness`

Module-specific invariants for `openhusky-harness` (`dev.openhusky.harness`).

## 1. Zero-Framework & Architectural Guardrails (Enforced by `HarnessArchitectureGuardrailTest`)

- Backend MUST remain pure JDK 21 (`com.sun.net.httpserver.HttpServer` + Virtual Threads + `ReentrantLock`) plus internal `openhusky-*` modules, `jackson-databind`, `slf4j-api`, and `logback-classic`.
- NEVER introduce Spring, Jakarta/Javax Servlet API, Project Reactor, Netty, LangGraph4j, or `TransmittableThreadLocal`.
- NEVER execute Node/pnpm during default `./mvnw test`; prebuilt static assets live in `src/main/resources/static/` and `--web-dir` overrides them during local dev.

## 2. Security & Reliability Invariants

- **Never log or expose API keys**: `HarnessModelRegistry` reads keys from env vars and only exposes non-secret model metadata over `/api/meta`.
- **Workspace path safety**: `/api/workspace/file` and `/api/workspace/files` delegate strictly to `AgentSandbox` (`toRealPath()` jail) and reject traversal (`..`), binary files, and invalid UTF-8 cleanly.
- **Virtual-thread safety**: Never hold `synchronized` locks across blocking HTTP, SQLite, or sandbox I/O; use `ReentrantLock` and `ConcurrentHashMap`.
