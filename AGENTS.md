# AGENTS.md — HuskyRuntimeAgent

Authoritative working rules for all coding agents operating in this repository.

## 1. Architecture & Dependency Boundaries (Enforced by ArchUnit)

```text
                                ┌──  husky-mcp       ◄──┐
husky-ai  ◄──  husky-session  ◄──  husky-core  ◄──  husky-agui   ◄──  husky-studio
                    ▲                  ▲       ◄──  husky-skills ◄──┘
         husky-session-sqlite    husky-examples◄──  husky-sandbox◄──┘
```

Hard invariants (checked automatically by `ArchitectureGuardrailTest`, `McpArchitectureGuardrailTest`, `AgUiArchitectureGuardrailTest`, `SkillsArchitectureGuardrailTest`, `SandboxArchitectureGuardrailTest`, and `StudioArchitectureGuardrailTest`):
1. **Zero-framework across all modules**: `husky-ai`, `husky-session`, `husky-session-sqlite`, `husky-core`, `husky-mcp`, `husky-agui`, `husky-skills`, `husky-sandbox`, and `husky-studio` MUST NEVER depend on Spring, Project Reactor (`reactor.*`), Netty (`io.netty.*`), LangGraph4j, or `TransmittableThreadLocal`.
2. **Zero JDBC in core layers**: `husky-ai`, `husky-session`, `husky-core`, `husky-mcp`, `husky-agui`, `husky-skills`, and `husky-sandbox` MUST NEVER import `java.sql.*`, `javax.sql.*`, or `org.sqlite.*`. Optional SQLite persistence lives strictly in `husky-session-sqlite` (composed at the top layer in `husky-studio`).
3. **Zero Servlet API in `husky-agui` and `husky-studio`**: `husky-agui` and `husky-studio` MUST use only JDK 21's built-in `com.sun.net.httpserver` for standalone hosting — NEVER import `jakarta.servlet.*` or `javax.servlet.*`.
4. **Zero SnakeYAML or process execution in `husky-skills`**: `husky-skills` MUST NEVER depend on `org.yaml.snakeyaml.*`, `ProcessBuilder`, or `Runtime.exec`. Execution belongs strictly to the Execution Plane (`husky-sandbox`).
5. **Zero `docker-java` or `zt-exec` in `husky-sandbox`**: `husky-sandbox` uses pure JDK 21 `ProcessBuilder` / Virtual Threads / `docker` CLI — NEVER pull in heavy container SDKs.
6. **Strict layer direction**:
   - `husky-ai` MUST NOT depend on `husky-session`, `husky-core`, `husky-mcp`, `husky-agui`, `husky-skills`, `husky-sandbox`, or `husky-studio`.
   - `husky-session` and `husky-session-sqlite` MUST NOT depend on `husky-core`, `husky-mcp`, `husky-agui`, `husky-skills`, `husky-sandbox`, or `husky-studio`.
   - `husky-core` MUST NOT depend on `husky-mcp`, `husky-agui`, `husky-skills`, `husky-sandbox`, `husky-studio`, or `husky-session-sqlite` (except test scope for `ArchitectureGuardrailTest` / live tests).
   - `husky-mcp`, `husky-agui`, `husky-skills`, and `husky-sandbox` MUST NOT depend on each other or `husky-studio` in main sources (`husky-sandbox` may reference `husky-skills` in `test` scope only for end-to-end mount verification).
   - `husky-studio` is the top-level composition & Web Workbench module; nothing else may depend on `husky-studio`. Default `./mvnw test` MUST stay 100% offline pure JDK 21 (never invoking Node/pnpm during Maven build/test).
7. Read the relevant module `AGENTS.md` and `docs/rfc/*.md` before modifying any public contract:
   - [husky-ai/AGENTS.md](husky-ai/AGENTS.md)
   - [husky-session/AGENTS.md](husky-session/AGENTS.md)
   - [husky-core/AGENTS.md](husky-core/AGENTS.md)
   - [husky-mcp/AGENTS.md](husky-mcp/AGENTS.md)
   - [husky-agui/AGENTS.md](husky-agui/AGENTS.md)
   - [husky-skills/AGENTS.md](husky-skills/AGENTS.md)
   - [husky-sandbox/AGENTS.md](husky-sandbox/AGENTS.md)
   - [husky-studio/AGENTS.md](husky-studio/AGENTS.md)

## 2. JDK 21 Minimalist & High-Performance Style

- Prefer **flat `final` classes**, `record`s, and `sealed interface`s with exhaustive `switch` pattern matching.
- **No Enterprise Java over-abstraction**: Do NOT create `FooService` + `DefaultFooServiceImpl` + `AbstractFooManager` pairs for pure algorithms or registries. Only introduce interfaces for genuine polymorphic seams (`LlmProvider`, `LlmInterceptor`, `SessionStore`, `AgentTool`, `StepInterceptor`, `ToolInterceptor`, `McpTransport`).
- **Virtual-thread safe**: NEVER hold `synchronized` locks across blocking network, subprocess, database, or file I/O — always use `ReentrantLock`.
- **Low-allocation hot paths**: Reuse shared `ObjectMapper` (`ProviderConfig.sharedObjectMapper()`, or a dedicated `.copy()` when custom serialization inclusion is needed without mutating the shared instance), shared `HttpClient` (`ProviderConfig.effectiveHttpClient()`), and pre-compiled `static final Pattern`s.
- **Null-preserving state patches**: `StatePatchEntry.patch` and `ToolResult.stateDelta` treat `null` map values as key deletion (`Collections.unmodifiableMap(new LinkedHashMap<>(...))`, never `Map.copyOf`).

## 3. Build & Test Commands

Requires **JDK 21 LTS**. On machines whose default `java` is older, point `JAVA_HOME` to JDK 21:

```bash
# Default offline test suite across all 11 reactor projects (MUST stay 100% offline & deterministic; excludes @Tag("live"))
./mvnw -B -ntp test

# Live integration tests (requires env vars: GOOGLE_AI_STUDIO_API_KEY, LITELLM_BASE_URL, LITELLM_API_KEY)
./mvnw -B -ntp -Plive-tests -Dtest="LiteLLMGatewayLiveTest,LiteLLMCoreLiveTest,GoogleGeminiAndCrossProtocolLiveTest,MultiProviderSessionLiveTest,McpLiveIntegrationTest,AgUiLiveIntegrationTest,SkillsLiveIntegrationTest,SandboxLiveIntegrationTest" test
```

## 4. Security & Testing Discipline

- **NEVER** hardcode, print, log, commit, or pass API keys, tokens, or credentials into subagent prompts.
- All default unit/wire tests MUST run offline without external network access or external CLI binaries (use JDK built-in `com.sun.net.httpserver.HttpServer` for HTTP/SSE tests and pure-Java child processes for stdio tests).
- Any test hitting a real external endpoint MUST be annotated with `@Tag("live")` and guarded with `Assumptions.assumeTrue(...)`.
- Do not add third-party dependencies to `pom.xml` without an explicit RFC decision.
