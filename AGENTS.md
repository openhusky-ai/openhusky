# AGENTS.md — OpenHusky

Authoritative working rules for all coding agents operating in this repository.

## 1. Architecture & Dependency Boundaries (Enforced by ArchUnit)

```text
                                         ┌──  protocols/openhusky-mcp       ◄──┐
core/openhusky-ai ◄── core/openhusky-session ◄── core/openhusky-core ◄── protocols/openhusky-agui   ◄── openhusky-harness
                           ▲          ▲          ▲    ◄── protocols/openhusky-skills ◄──┘
       cluster/openhusky-session-sqlite│          │    ◄── sandbox/openhusky-sandbox  ◄──┘
       cluster/openhusky-session-jdbc  │          │                ▲
                                                  │                └── sandbox/openhusky-sandbox-instabox
                                                  │    ◄── protocols/openhusky-otel
                                                  │    ◄── protocols/openhusky-a2a
                                                  │    ◄── extensions/openhusky-eval
                                                  │    ◄── extensions/openhusky-flow
                                                  │    ◄── extensions/openhusky-devui (agui + optional eval)
                                                  │    ◄── cluster/openhusky-cluster-jdbc (optional agui/a2a)
                                                  │    ◄── cluster/openhusky-cluster-redis (optional cluster-jdbc/agui)
                                                  │
                                         openhusky-examples
                                         integrations/openhusky-spring-boot-starter (outer Spring Boot 3.x adapter; optional agui/a2a/devui/otel/sqlite/jdbc-cluster/redis-cluster/web)
                                         openhusky-bom                              (Maven BOM managing all 19 published modules; 22 reactor modules total)
```

Hard invariants (checked automatically by `ArchitectureGuardrailTest`, `OtelArchitectureGuardrailTest`, `McpArchitectureGuardrailTest`, `AgUiArchitectureGuardrailTest`, `A2aArchitectureGuardrailTest`, `SkillsArchitectureGuardrailTest`, `SandboxArchitectureGuardrailTest`, `InstaBoxSandboxArchitectureGuardrailTest`, `EvalArchitectureGuardrailTest`, `FlowArchitectureGuardrailTest`, `DevUiArchitectureGuardrailTest`, `SessionJdbcArchitectureGuardrailTest`, `ClusterJdbcArchitectureGuardrailTest`, `ClusterRedisArchitectureGuardrailTest`, `HarnessArchitectureGuardrailTest`, and `SpringStarterArchitectureGuardrailTest`):
1. **Zero-framework across all core, protocol, sandbox, eval, flow, devui & cluster modules**: `core/openhusky-ai`, `core/openhusky-session`, `core/openhusky-core`, `cluster/openhusky-session-sqlite`, `cluster/openhusky-session-jdbc`, `cluster/openhusky-cluster-jdbc`, `cluster/openhusky-cluster-redis`, `protocols/openhusky-otel`, `protocols/openhusky-mcp`, `protocols/openhusky-agui`, `protocols/openhusky-a2a`, `protocols/openhusky-skills`, `sandbox/openhusky-sandbox`, `sandbox/openhusky-sandbox-instabox`, `extensions/openhusky-eval`, `extensions/openhusky-flow`, `extensions/openhusky-devui`, and `openhusky-harness` MUST NEVER depend on Spring, Project Reactor (`reactor.*`), Netty (`io.netty.*`), LangGraph4j, JPA/Hibernate, or `TransmittableThreadLocal`. Optional Spring Boot integration lives strictly in `integrations/openhusky-spring-boot-starter` (which MUST also never depend on Reactor, Netty, Spring AI, LangGraph4j, TTL, `extensions/openhusky-eval`, `extensions/openhusky-flow`, or `openhusky-harness`, and has zero reverse contamination into core/protocol/cluster/extension modules).
2. **Zero JDBC in core layers**: `core/openhusky-ai`, `core/openhusky-session`, `core/openhusky-core`, `protocols/openhusky-otel`, `protocols/openhusky-mcp`, `protocols/openhusky-agui`, `protocols/openhusky-a2a`, `protocols/openhusky-skills`, `sandbox/openhusky-sandbox`, `sandbox/openhusky-sandbox-instabox`, `extensions/openhusky-eval`, `extensions/openhusky-flow`, and `extensions/openhusky-devui` MUST NEVER import `java.sql.*`, `javax.sql.*`, or `org.sqlite.*`. Pure JDBC persistence and cluster coordination live strictly in `cluster/openhusky-session-sqlite` (SQLite) and `cluster/openhusky-session-jdbc` + `cluster/openhusky-cluster-jdbc` (PostgreSQL/MySQL/H2).
3. **Zero Servlet API in `protocols/openhusky-mcp`, `protocols/openhusky-agui`, `protocols/openhusky-a2a`, `extensions/openhusky-eval`, `extensions/openhusky-flow`, `extensions/openhusky-devui`, and `openhusky-harness`**: `protocols/openhusky-mcp`, `protocols/openhusky-agui`, `protocols/openhusky-a2a`, `extensions/openhusky-devui`, and `openhusky-harness` MUST use only the JDK's built-in `com.sun.net.httpserver` for standalone hosting — NEVER import `jakarta.servlet.*` or `javax.servlet.*`.
4. **Zero SnakeYAML or process execution in `protocols/openhusky-skills`**: `protocols/openhusky-skills` MUST NEVER depend on `org.yaml.snakeyaml.*`, `ProcessBuilder`, or `Runtime.exec`. Execution belongs strictly to the Execution Plane (`sandbox/openhusky-sandbox`).
5. **Zero `docker-java` or `zt-exec` in `sandbox/*`**: `sandbox/openhusky-sandbox` (100% vendor-neutral L0–L3 implementations + L4 SPI) and `sandbox/openhusky-sandbox-instabox` use pure JDK `ProcessBuilder` / `HttpClient` / `HuskyExecutors` / `docker` CLI — NEVER pull in heavy container SDKs.
6. **Strict layer direction**:
   - `core/openhusky-ai` MUST NOT depend on `core/openhusky-session`, `core/openhusky-core`, `protocols/*`, `sandbox/*`, `extensions/*`, `cluster/*`, `integrations/*`, or `openhusky-harness`.
   - `core/openhusky-session`, `cluster/openhusky-session-sqlite`, and `cluster/openhusky-session-jdbc` MUST NOT depend on `core/openhusky-core`, `protocols/*`, `sandbox/*`, `extensions/*`, `cluster/openhusky-cluster-jdbc`, `integrations/*`, or `openhusky-harness`.
   - `core/openhusky-core` MUST NOT depend on `protocols/*`, `sandbox/*`, `extensions/*`, `cluster/*`, `integrations/*`, or `openhusky-harness` (except test scope for `ArchitectureGuardrailTest` / live tests).
   - `protocols/openhusky-otel`, `protocols/openhusky-mcp`, `protocols/openhusky-agui`, `protocols/openhusky-a2a`, `protocols/openhusky-skills`, `sandbox/openhusky-sandbox`, and `extensions/openhusky-eval` MUST NOT depend on each other, `sandbox/openhusky-sandbox-instabox`, `cluster/*`, `integrations/*`, or `openhusky-harness` in main sources (`sandbox/openhusky-sandbox` may reference `protocols/openhusky-skills` in `test` scope only for end-to-end mount verification; `extensions/openhusky-eval` MUST also never depend on `io.opentelemetry.*` or `dev.openhusky.devui..`).
   - `sandbox/openhusky-sandbox-instabox` depends strictly on `sandbox/openhusky-sandbox` (and transitively `openhusky-core`/`jackson-databind`/`slf4j-api`); never on Spring, Reactor, Netty, Servlet, JDBC, `docker-java`, `zt-exec`, or sibling adapters (`protocols/*`, `extensions/*`, `cluster/*`, `integrations/*`, `openhusky-harness`).
   - `extensions/openhusky-eval` depends strictly on `core/openhusky-core` (and transitively `openhusky-ai`/`openhusky-session`/`jackson-databind`/`slf4j-api`); never on OpenTelemetry (`io.opentelemetry.*`), Spring, Reactor, Netty, Servlet, JDBC, JUnit in main sources, or sibling extensions (`dev.openhusky.flow..`, `dev.openhusky.devui..`).
   - `extensions/openhusky-flow` depends strictly on `core/openhusky-core` (and transitively `openhusky-ai`/`openhusky-session`/`jackson-databind`/`slf4j-api`); never on OpenTelemetry (`io.opentelemetry.*`), Spring, Reactor, Netty, Servlet, JPA/Hibernate, JDBC, LangGraph4j, TTL, JUnit in main sources, or sibling extensions (`dev.openhusky.eval..`, `dev.openhusky.devui..`).
   - `extensions/openhusky-devui` depends strictly on `core/openhusky-core`, `protocols/openhusky-agui`, and `<optional>true</optional>` `extensions/openhusky-eval` (isolated strictly inside `DevUiEvalExporter`); never on OpenTelemetry, Spring, Reactor, Netty, Servlet, JPA/Hibernate, JDBC, `openhusky-harness`, `openhusky-sandbox`, `openhusky-flow`, or sibling protocols (`otel`/`mcp`/`a2a`/`skills`). Default `./mvnw test` MUST stay 100% offline pure JDK (zero Node/pnpm build).
   - `cluster/openhusky-cluster-jdbc` depends only on `cluster/openhusky-session-jdbc`, `core/openhusky-core`, and optional `protocols/openhusky-agui` / `protocols/openhusky-a2a` (plus pure JDK `java.sql`; optional adapters isolated in `dev.openhusky.cluster.jdbc.agui` and `dev.openhusky.cluster.jdbc.a2a`); never on Spring, Reactor, Netty, JPA/Hibernate, `integrations/*`, or `openhusky-harness`.
   - `openhusky-harness` is the top-level composition & Coding Agent Harness workbench module; nothing else may depend on `openhusky-harness`. Default `./mvnw test` MUST stay 100% offline pure JDK (never invoking Node/pnpm during Maven build/test).
7. Read the relevant module `AGENTS.md` and `docs/rfc/*.md` before modifying any public contract:
   - [core/openhusky-ai/AGENTS.md](core/openhusky-ai/AGENTS.md)
   - [core/openhusky-session/AGENTS.md](core/openhusky-session/AGENTS.md)
   - [core/openhusky-core/AGENTS.md](core/openhusky-core/AGENTS.md)
   - [protocols/openhusky-mcp/AGENTS.md](protocols/openhusky-mcp/AGENTS.md)
   - [protocols/openhusky-agui/AGENTS.md](protocols/openhusky-agui/AGENTS.md)
   - [protocols/openhusky-skills/AGENTS.md](protocols/openhusky-skills/AGENTS.md)
   - [sandbox/openhusky-sandbox/AGENTS.md](sandbox/openhusky-sandbox/AGENTS.md)
   - [openhusky-harness/AGENTS.md](openhusky-harness/AGENTS.md)

## 2. JDK 17+ Compatibility & JDK 21+ Virtual-Thread Style

- **Compilation baseline is Java 17 (`<maven.compiler.release>17</maven.compiler.release>`)** with **automatic native Virtual Threads on JDK 21+** via `dev.openhusky.ai.util.HuskyExecutors`:
  - **NEVER** directly call JDK 18–21+ APIs (`Executors.newVirtualThreadPerTaskExecutor()`, `Thread.ofVirtual()`, `Thread.startVirtualThread()`, `Thread.isVirtual()`, `ExecutorService.close()`, `Thread.join(Duration)`, `List.getFirst()`/`getLast()`/`removeFirst()`/`removeLast()`, or JDK 21 `switch` type-pattern matching `case Foo f ->`).
  - Always route concurrency through `HuskyExecutors` (`newVirtualOrCachedExecutor`, `newThreadFactory`, `startThread`, `isVirtual`, `close`) so JDK 21+ runs genuine Virtual Threads and JDK 17 cleanly falls back to named daemon platform threads.
  - Prefer **flat `final` classes**, `record`s, and `sealed interface`s dispatched via `if (x instanceof Sub s) ... else { throw new IllegalStateException(...); }` (Java 17 compatible).
- **No Enterprise Java over-abstraction**: Do NOT create `FooService` + `DefaultFooServiceImpl` + `AbstractFooManager` pairs for pure algorithms or registries. Only introduce interfaces for genuine polymorphic seams (`LlmProvider`, `LlmInterceptor`, `SessionStore`, `AgentTool`, `StepInterceptor`, `ToolInterceptor`, `McpTransport`).
- **Virtual-thread safe**: NEVER hold `synchronized` locks across blocking network, subprocess, database, or file I/O — always use `ReentrantLock`.
- **Low-allocation hot paths**: Reuse shared `ObjectMapper` (`ProviderConfig.sharedObjectMapper()`, or a dedicated `.copy()` when custom serialization inclusion is needed without mutating the shared instance), shared `HttpClient` (`ProviderConfig.effectiveHttpClient()`), and pre-compiled `static final Pattern`s.
- **Null-preserving state patches**: `StatePatchEntry.patch` and `ToolResult.stateDelta` treat `null` map values as key deletion (`Collections.unmodifiableMap(new LinkedHashMap<>(...))`, never `Map.copyOf`).

## 3. Build & Test Commands

Requires **JDK 17 LTS or newer** (JDK 21+ automatically enables native Virtual Threads). CI verifies both **JDK 17** and **JDK 21**; locally test against both whenever changing concurrency or JDK APIs:

```bash
# Default offline test suite across all reactor projects (MUST stay 100% offline & deterministic; excludes @Tag("live"))
./mvnw -B -ntp test

# Live integration tests (requires env vars: GOOGLE_AI_STUDIO_API_KEY, LITELLM_BASE_URL, LITELLM_API_KEY)
./mvnw -B -ntp -Plive-tests -Dtest="LiteLLMGatewayLiveTest,LiteLLMCoreLiveTest,GoogleGeminiAndCrossProtocolLiveTest,MultiProviderSessionLiveTest,McpLiveIntegrationTest,AgUiLiveIntegrationTest,SkillsLiveIntegrationTest,SandboxLiveIntegrationTest" test
```

## 4. Security & Testing Discipline

- **NEVER** hardcode, print, log, commit, or pass API keys, tokens, or credentials into subagent prompts.
- All default unit/wire tests MUST run offline without external network access or external CLI binaries (use JDK built-in `com.sun.net.httpserver.HttpServer` for HTTP/SSE tests and pure-Java child processes for stdio tests).
- Any test hitting a real external endpoint MUST be annotated with `@Tag("live")` and guarded with `Assumptions.assumeTrue(...)`.
- Do not add third-party dependencies to `pom.xml` without an explicit RFC decision.

## 5. Pragmatic Engineering & Complexity Budgeting

No non-trivial distributed or concurrent system is completely free of edge cases. Agents MUST distinguish real production risks from contrived corner cases whose mitigation adds disproportionate complexity:

- **Always fix (non-negotiable)**:
  - Security, tenant isolation, credential leakage, or authorization bypasses.
  - Data corruption, silent data loss, duplicate non-idempotent side effects, or broken public API/persistence contracts on normal or common failure paths (e.g., process crash / `kill -9`, network timeout, DB failover, common DB/timezone configurations).
  - Unbounded loops, deadlocks, resource/connection leaks, or regressions in existing documented behavior.
- **Evaluate cost vs. real-world probability before fixing (prefer explicit boundaries over heroic machinery)**:
  - If an edge case requires an adversarial, artificially stacked, or near-impossible sequence of conditions AND fixing it in code would introduce substantial state-machine branching, extra protocol/schema layers, shared-resource side effects, or high maintenance burden, **do NOT over-engineer it by default**.
  - Instead: (1) check whether a minimal, zero-side-effect safeguard exists; if not, (2) document the explicit operational precondition or known boundary in the relevant RFC or module `README.md`, and (3) surface the tradeoff concisely to the user before committing to a complex fix.
- **Review convergence**: During code review or hardening loops, weigh each finding by **real-world likelihood × blast radius × complexity cost**. Avoid open-ended polish cycles chasing theoretical micro-races with negligible production probability; converge and ship once core invariants are solid and remaining boundaries are clearly documented.
