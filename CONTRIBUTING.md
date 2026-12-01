# Contributing to OpenHusky

Thank you for your interest in contributing to **OpenHusky**!

## Prerequisites

- **JDK 17 LTS or newer** (Temurin / OpenJDK 17+; JDK 21+ automatically enables native Virtual Threads via `HuskyExecutors`)
- **Node.js 22+ & pnpm 9+** *(only needed when editing `openhusky-harness/web` or `website/`)*

## Local Build & Verification

The default Maven build is **100% offline, deterministic, and pure JDK 17+** (it never invokes external LLM endpoints or Node/pnpm):

```bash
# Run unit tests and ArchUnit guardrails across all 11 modules
./mvnw -B -ntp verify

# Run the unified interactive showcase locally (zero API key required, http://localhost:8080)
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java
```

If you modify the documentation site (`website/`):

```bash
cd website
npm ci
npm run build
```

If you modify the Harness frontend (`openhusky-harness/web/`):

```bash
cd openhusky-harness/web
pnpm install --frozen-lockfile
pnpm run build
```

## Architectural Invariants (Enforced by ArchUnit)

Before opening a PR that adds dependencies or touches module boundaries, please review [AGENTS.md](AGENTS.md):

1. **Zero-framework core**: `openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`, `openhusky-core`, `openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, `openhusky-sandbox`, and `openhusky-harness` must never depend on Spring, Reactor, Netty, LangGraph4j, or Servlet APIs.
2. **Strict layer direction**: `openhusky-ai` → `openhusky-session` → `openhusky-core` → outer adapters (`openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, `openhusky-sandbox`, `openhusky-otel`) → `openhusky-harness`.
3. **Virtual-thread safety**: Never hold `synchronized` locks across blocking network, subprocess, database, or file I/O—use `ReentrantLock`.
4. **Offline-first tests**: Every default test must pass offline without external credentials or binaries. Tests calling live provider APIs must be annotated with `@Tag("live")` and guarded with `Assumptions.assumeTrue(...)`.
5. **No unapproved third-party dependencies**: Open an issue or RFC before introducing new runtime dependencies in `pom.xml`.

## Pull Request Process

1. Fork the repository and create a focused branch from `main` (e.g., `fix/agui-heartbeat` or `feat/session-query-filter`).
2. Follow Conventional Commits (`feat(core): ...`, `fix(agui): ...`, `docs(website): ...`).
3. Ensure `./mvnw -B -ntp verify` passes cleanly (including ArchUnit tests).
4. Open a PR describing the motivation, behavior change, and verification steps.
