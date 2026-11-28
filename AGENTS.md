# AGENTS.md — HuskyRuntimeAgent

Authoritative working rules for all coding agents operating in this repository.

## 1. Architecture & Dependency Boundaries (Enforced by ArchUnit)

```text
husky-ai  ◄──  husky-session  ◄──  husky-core  ◄──  husky-examples
```

Hard invariants (checked automatically by `ArchitectureGuardrailTest`):
1. `husky-ai`, `husky-session`, and `husky-core` MUST remain **zero-framework Java 21** — NEVER add Spring, Project Reactor, LangGraph4j, or `TransmittableThreadLocal` dependencies.
2. `husky-ai` MUST NOT depend on `husky-session` or `husky-core`.
3. `husky-session` MUST NOT depend on `husky-core`.
4. Read the relevant module `AGENTS.md` (if present) and `docs/rfc/*.md` before modifying public contracts.

## 2. JDK 21 Minimalist & High-Performance Style

- Prefer **flat `final` classes**, `record`s, and `sealed interface`s with exhaustive `switch` pattern matching.
- **No Enterprise Java over-abstraction**: Do NOT create `FooService` + `DefaultFooServiceImpl` + `AbstractFooManager` pairs for pure algorithms or registries. Only introduce interfaces for genuine polymorphic seams (e.g., `LlmProvider`, `LlmInterceptor`, `SessionStore`, `AgentTool`, `StepInterceptor`, `ToolInterceptor`).
- **Virtual-thread safe**: NEVER hold `synchronized` locks across blocking network or file I/O.
- **Low-allocation hot paths**: Reuse shared `ObjectMapper` (`ProviderConfig.sharedObjectMapper()`), shared `HttpClient` (`ProviderConfig.effectiveHttpClient()`), and pre-compiled `static final Pattern`s; avoid reflection on hot paths.

## 3. Build & Test Commands

Requires **JDK 21 LTS**. On machines whose default `java` is older, point `JAVA_HOME` to JDK 21:

```bash
# Default offline test suite (MUST stay 100% offline & deterministic; excludes @Tag("live"))
./mvnw -B -ntp test

# Live integration tests (requires env vars such as LITELLM_BASE_URL / LITELLM_API_KEY)
./mvnw -B -ntp test -Plive-tests -Dtest="LiteLLMGatewayLiveTest,LiteLLMCoreLiveTest"
```

## 4. Security & Testing Discipline

- **NEVER** hardcode, print, log, or commit API keys, tokens, or credentials.
- All unit/wire tests MUST run offline without external network access (use JDK built-in `com.sun.net.httpserver.HttpServer` for HTTP/SSE tests).
- Any test hitting a real external endpoint MUST be annotated with `@Tag("live")` and guarded with `Assumptions.assumeTrue(...)`.
- Do not add third-party dependencies to `pom.xml` without an explicit RFC decision.
