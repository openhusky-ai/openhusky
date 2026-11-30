# RFC-012: `openhusky-bom` & Thin `openhusky-spring-boot-starter`

- **Status**: Approved for Implementation
- **Target Version**: Next release (`0.2.1-SNAPSHOT` / `0.3.0`)
- **Modules**: `openhusky-bom`, `openhusky-spring-boot-starter`
- **JDK / Spring Boot Baseline**: JDK 21+, Spring Boot `3.4.x` (`3.4.4`, aligning Jackson `2.18.3` / SLF4J `2.0.17` / Logback `1.5.17` with root `pom.xml`)

---

## 1. Motivation & Design Goals

OpenHusky's core runtime (`openhusky-ai`, `openhusky-session`, `openhusky-core`, `openhusky-agui`, `openhusky-mcp`, `openhusky-skills`, `openhusky-sandbox`, `openhusky-otel`, `openhusky-harness`) strictly enforces a **zero-framework** architecture via ArchUnit. That guarantees zero Spring/Reactor/Netty lock-in and makes OpenHusky embeddable in any JVM stack.

At the same time, the majority of enterprise Java teams build on **Spring Boot 3.x**. Without a thin official starter and a BOM:
1. Teams repeat the same boilerplate in every service (`@Bean(destroyMethod="close")` lifecycle management, `@Tool` bean registration, `SseEmitter` + `AbortSignal` streaming glue, `@PreDestroy` `AgUiRunner.abortAll(...)`).
2. Multi-module consumers must repeat identical `<version>` tags across up to 10 `dev.openhusky` artifacts.
3. Spring AOP / CGLIB proxies (e.g., `@Transactional` / `@Cacheable` services carrying `@Tool` methods) lose method-level annotations under naive `bean.getClass().getMethods()` reflection unless target-class metadata is unwrapped while still invoking through the proxy.

### Core Principles (Non-Negotiable)
1. **Zero Reverse Contamination**: `openhusky-spring-boot-starter` sits strictly at the outer integration layer. No core or protocol module (`ai`, `session`, `session-sqlite`, `core`, `otel`, `mcp`, `agui`, `skills`, `sandbox`, `harness`) may ever depend on Spring or `openhusky-spring-boot-starter`.
2. **Razor-Thin Auto-Configuration**: Expose OpenHusky's real native types (`AgentRuntime`, `AgentSession`, `LlmClient`, `SessionStore`, `PermissionPolicy`, `AgUiRunner`, `AgUiApprovalBroker`) directly as Spring beans—**never** invent Spring-proprietary wrapper abstractions around `AgentRuntime` or `AgentSession`.
3. **Fail-Closed by Default**:
   - `PermissionPolicy` defaults to `PermissionPolicy.failClosed()` (denies all tools unless explicitly allowed or approved).
   - `SessionAccessPolicy` defaults to `SessionAccessPolicy.TENANT_ISOLATED`.
   - AG-UI Spring MVC HTTP endpoints (`/agui/{run,steer,abort,approve}`) **refuse to expose unauthenticated access by default**: the controller only activates when a `SpringAgUiPrincipalResolver` bean is provided **or** `openhusky.agui.mvc.allow-anonymous=true` is explicitly configured.
4. **Optional Integration Isolation**: `openhusky-agui`, `openhusky-otel`, `openhusky-session-sqlite`, and `spring-boot-starter-web` are `<optional>true</optional>` dependencies of the starter. Each integration lives in its own `@AutoConfiguration` class guarded by `@ConditionalOnClass` so absent optional JARs never cause `ClassNotFoundException` or `NoClassDefFoundError`.
5. **Virtual-Thread Safe**: Never hold `synchronized` locks across blocking I/O or `SseEmitter.send(...)`—use `ReentrantLock` and virtual threads.

---

## 2. Module 1: `openhusky-bom`

### Maven Coordinates
- `groupId`: `dev.openhusky`
- `artifactId`: `openhusky-bom`
- `packaging`: `pom`
- Parent: `dev.openhusky:openhusky-parent`

### Responsibilities
- Declares `<dependencyManagement>` for all published `dev.openhusky` artifacts at `${project.version}`:
  - `openhusky-ai`
  - `openhusky-session`
  - `openhusky-session-sqlite`
  - `openhusky-core`
  - `openhusky-otel`
  - `openhusky-mcp`
  - `openhusky-agui`
  - `openhusky-skills`
  - `openhusky-sandbox`
  - `openhusky-harness`
  - `openhusky-spring-boot-starter`
- Declares zero `<dependencies>`.
- Added to root `pom.xml` `<modules>` (and `<dependencyManagement>` as an importable BOM or versioned artifact).

---

## 3. Module 2: `openhusky-spring-boot-starter`

### Maven Coordinates & Dependencies
- `groupId`: `dev.openhusky`
- `artifactId`: `openhusky-spring-boot-starter`
- `packaging`: `jar`
- Package root: `dev.openhusky.spring`

**Required dependencies (`compile`):**
- `dev.openhusky:openhusky-core`
- `org.springframework.boot:spring-boot-starter` (`3.4.4`, version managed via `<spring-boot.version>3.4.4</spring-boot.version>` in root `pom.xml`)

**Optional dependencies (`<optional>true</optional>`):**
- `dev.openhusky:openhusky-agui`
- `dev.openhusky:openhusky-otel`
- `io.opentelemetry:opentelemetry-api`
- `dev.openhusky:openhusky-session-sqlite`
- `org.springframework.boot:spring-boot-starter-web` (for Spring MVC `SseEmitter` bridge)
- `org.springframework.boot:spring-boot-configuration-processor` (for `spring-configuration-metadata.json` IDE autocomplete)

**Test dependencies (`test`):**
- `org.springframework.boot:spring-boot-starter-test`
- `org.springframework.boot:spring-boot-starter-aop` (to verify CGLIB/JDK AOP proxy `@Tool` scanning!)
- `io.opentelemetry:opentelemetry-sdk-testing`
- `com.tngtech.archunit:archunit-junit5`

---

## 4. Public API Surface (`dev.openhusky.spring`)

Keep the public surface minimal and idiomatic:

### 4.1 `@OpenHuskyTools`
```java
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Component
public @interface OpenHuskyTools {
    @AliasFor(annotation = Component.class)
    String value() default "";
}
```
- Opt-in marker annotation meta-annotated with `@Component`.
- Only beans annotated with `@OpenHuskyTools` (plus beans implementing `AgentTool`) are automatically discovered and registered into `AgentRuntime`, avoiding costly full-context reflective scanning of hundreds of Spring infrastructure beans.

### 4.2 `AgentRuntimeCustomizer`
```java
@FunctionalInterface
public interface AgentRuntimeCustomizer {
    void customize(AgentRuntime.Builder builder);
}
```
- Collected via `ObjectProvider<AgentRuntimeCustomizer>.orderedStream()` before `builder.build()`.
- Lets applications plug in `SkillRegistry`, `McpToolkit`, `SandboxToolkit`, `systemPromptSupplier`, or custom interceptors without rewriting the entire `AgentRuntime` bean.

### 4.3 `SpringAgUiPrincipalResolver` (available when `spring-web` + `openhusky-agui` are present)
```java
@FunctionalInterface
public interface SpringAgUiPrincipalResolver {
    Principal resolve(HttpServletRequest request) throws AgUiAuthException;
}
```
- Servlet-native counterpart to `AgUiHttpPrincipalResolver`.
- Returning `null` is treated fail-closed as HTTP `401 Unauthorized`.
- Throwing `AgUiAuthException.unauthorized(...)` returns HTTP `401`; throwing `AgUiAuthException.forbidden(...)` returns HTTP `403`.

### 4.4 `SpringAnnotatedToolScanner`
- Public utility class: `public static List<AgentTool> scan(Object... beans)`.
- For non-proxied beans (`!AopUtils.isAopProxy(bean)`), delegates directly to `AnnotatedToolScanner.scan(bean)` so behavior is 100% identical to core.
- For Spring AOP proxies (CGLIB subclass proxies or JDK dynamic proxies):
  1. Resolves the target class via `AopUtils.getTargetClass(bean)`.
  2. Finds `@Tool`-annotated public methods on the target class (and implemented interfaces for JDK proxies), reading `@Tool` / `@ToolParam` metadata and parameter types from the target method.
  3. Resolves the invocable proxy method via `AopUtils.selectInvocableMethod(targetMethod, bean.getClass())`.
  4. Generates the exact same `ToolSpec` JSON Schema via `JsonSchemaGenerator.generate(...)` and enforces the same parameter binding (`ToolContext`, `Principal`, `AbortSignal`, `Optional<T>`, Jackson conversion, duplicate tool name rejection, `AbortSignal.AbortedException` rethrow).
  5. Invokes the method **on the Spring proxy instance `bean`** so Spring AOP interceptors (`@Transactional`, `@Cacheable`, `@PreAuthorize`, custom aspects) execute normally!

### 4.5 `OpenHuskyProperties` (`@ConfigurationProperties(prefix = "openhusky")`)
Complete property tree:

```yaml
openhusky:
  enabled: true
  provider:
    type: openai                 # openai | openai-responses | anthropic | gemini | deepseek | qwen | zhipu | mistral | openrouter | ollama | litellm
    api-key: ${OPENAI_API_KEY:}
    base-url:                    # optional custom endpoint
    model: gpt-4.1               # looked up in ModelCatalog.defaults(), or custom if context-window/max-output-tokens given or unknown
    context-window:              # optional int (default 128000 for custom unknown models)
    max-output-tokens:           # optional int (default 8192 for custom unknown models)
    retry-enabled: true          # wraps LlmClient with RetryInterceptor.defaults()
  runtime:
    system-prompt: ""
    temperature:                 # optional Double
    max-output-tokens:           # optional Integer
    max-steps-per-turn: 32
    reasoning-effort: NONE       # NONE | LOW | MEDIUM | HIGH
    cache-retention: SHORT       # NONE | SHORT | LONG
    cache-key:
    tool-timeout: 2m
    approval-timeout:            # optional Duration
    max-total-tokens-per-run: 0
    max-run-duration:            # optional Duration
    session-access-policy: TENANT_ISOLATED # TENANT_ISOLATED | PRINCIPAL_ISOLATED | UNRESTRICTED
    doom-loop-guard-enabled: true
    output-offload-max-bytes: 32768 # <= 0 disables OutputOffloadToolInterceptor
  permissions:
    mode: FAIL_CLOSED            # FAIL_CLOSED | READ_ONLY | REQUIRE_APPROVAL_FOR_WRITES | ALLOW_ALL
    allow-read-only-tools: false # used when mode=FAIL_CLOSED
    allow: []
    require-approval: []
    deny: []
  session:
    store: IN_MEMORY             # IN_MEMORY | JSONL | SQLITE
    path:                        # required for JSONL (dir) and SQLITE (db file path)
  tools:
    auto-scan: true              # auto-register @OpenHuskyTools beans and AgentTool beans
  otel:
    enabled: true
    agent-name: openhusky-agent
    capture-content: false
  agui:
    enabled: true
    approval-timeout: 5m
    emit-initial-state-snapshot: true
    mvc:
      enabled: true
      base-path: /agui
      allow-anonymous: false     # FAIL-CLOSED: requires SpringAgUiPrincipalResolver bean unless explicitly true
      heartbeat-interval: 15s
      disconnect-policy: DETACH  # DETACH | ABORT
```

---

## 5. Auto-Configuration Classes

Registered in `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`:
1. `dev.openhusky.spring.OpenHuskySqliteAutoConfiguration`
2. `dev.openhusky.spring.OpenHuskyAutoConfiguration`
3. `dev.openhusky.spring.OpenHuskyOtelAutoConfiguration`
4. `dev.openhusky.spring.OpenHuskyAgUiAutoConfiguration`
5. `dev.openhusky.spring.OpenHuskyAgUiMvcAutoConfiguration`

### 5.1 `OpenHuskySqliteAutoConfiguration`
- `@AutoConfiguration(before = OpenHuskyAutoConfiguration.class)`
- `@ConditionalOnClass(SqliteSessionStore.class)`
- `@ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)`
- `@ConditionalOnProperty(prefix = "openhusky.session", name = "store", havingValue = "sqlite")`
- `@EnableConfigurationProperties(OpenHuskyProperties.class)`
- Provides `@Bean(destroyMethod = "close") @ConditionalOnMissingBean(SessionStore.class)` creating `SqliteSessionStore.open(path)` (validating `openhusky.session.path` is configured and non-blank with a clear `IllegalStateException` message).

### 5.2 `OpenHuskyAutoConfiguration`
- `@AutoConfiguration`
- `@ConditionalOnClass(AgentRuntime.class)`
- `@ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)`
- `@EnableConfigurationProperties(OpenHuskyProperties.class)`
- Beans (all `@ConditionalOnMissingBean`):
  1. `LlmProvider`: created via `Providers.*` when `openhusky.provider.type` is configured (and `apiKey` is provided, or `ollama` which needs no key). If neither a custom `LlmProvider`/`LlmClient` bean nor `openhusky.provider.type` is configured, do **not** fail context startup if `AgentRuntime` is not created—wait: `@ConditionalOnProperty(prefix = "openhusky.provider", name = "type")` guards the default `LlmProvider` bean, and `LlmClient` uses `@ConditionalOnBean(LlmProvider.class)`, and `AgentRuntime` uses `@ConditionalOnBean({LlmClient.class, ModelSpec.class})`! That way:
     - Users providing `openhusky.provider.type` + `model` get everything auto-configured immediately.
     - Users providing their own custom `LlmProvider` or `LlmClient` + `ModelSpec` beans (e.g. `FallbackProvider` or scripted test provider) seamlessly plug into the auto-configured `AgentRuntime` without setting `openhusky.provider.type`!
  2. `LlmClient`: wraps `LlmProvider` with `RetryInterceptor.defaults()` (when `retryEnabled = true`) plus any ordered `ObjectProvider<LlmInterceptor>` beans.
  3. `ModelSpec`: resolved when `openhusky.provider.model` is non-blank: looks up `ModelCatalog.defaults().find(modelId)`, falling back to `ModelSpec.custom(modelId, contextWindowOrDefault, maxOutputTokensOrDefault)`.
  4. `SessionStore`:
     - `IN_MEMORY` (default): `new InMemorySessionStore()`
     - `JSONL`: `new JsonlSessionStore(path)` (validating `path` is configured)
     - `SQLITE`: handled by `OpenHuskySqliteAutoConfiguration`; if `openhusky-session-sqlite` is missing on classpath, throw a clear `IllegalStateException` instructing the user to add `dev.openhusky:openhusky-session-sqlite`.
  5. `PermissionPolicy`: built from `openhusky.permissions.*` (strictly fail-closed by default!).
  6. `AgentRuntime` (`@Bean(destroyMethod = "close")`):
     - Wires `llmClient`, `modelSpec`, `sessionStore`, `permissionPolicy`, optional `ApprovalDecision.Handler` bean, all runtime properties (`systemPrompt`, `temperature`, `maxOutputTokens`, `maxStepsPerTurn`, `reasoningEffort`, `cacheRetention`, `cacheKey`, `toolTimeout`, `approvalTimeout`, `maxTotalTokensPerRun`, `maxRunDuration`, `sessionAccessPolicy`).
     - Attaches `DoomLoopGuardInterceptor.defaults()` when `doomLoopGuardEnabled = true`, `OutputOffloadToolInterceptor.inMemory(maxBytes)` when `outputOffloadMaxBytes > 0`, plus any ordered `StepInterceptor` and `ToolInterceptor` beans.
     - When `tools.autoScan = true`, registers all `AgentTool` beans and scans all `@OpenHuskyTools`-annotated beans via `SpringAnnotatedToolScanner.scan(...)`.
     - Applies all ordered `AgentRuntimeCustomizer` beans last (so user customizers or OTel/AG-UI customizers can augment or override cleanly).

### 5.3 `OpenHuskyOtelAutoConfiguration`
- `@AutoConfiguration(before = OpenHuskyAutoConfiguration.class)`
- `@ConditionalOnClass({OpenHuskyOtel.class, OpenTelemetry.class})`
- `@ConditionalOnProperty(prefix = "openhusky.otel", name = "enabled", havingValue = "true", matchIfMissing = true)`
- `@ConditionalOnBean(OpenTelemetry.class)`
- Registers an `AgentRuntimeCustomizer` bean that invokes `OpenHuskyOtel.install(builder, openTelemetry, config)`.

### 5.4 `OpenHuskyAgUiAutoConfiguration`
- `@AutoConfiguration(before = OpenHuskyAutoConfiguration.class)`
- `@ConditionalOnClass(AgUiRunner.class)`
- `@ConditionalOnProperty(prefix = "openhusky.agui", name = "enabled", havingValue = "true", matchIfMissing = true)`
- Provides:
  - `@Bean @ConditionalOnMissingBean(AgUiApprovalBroker.class)`: `new AgUiApprovalBroker(props.getAgui().getApprovalTimeout())`.
  - `@Bean @ConditionalOnMissingBean(ApprovalDecision.Handler.class)`: registers `AgentRuntimeCustomizer` wiring `builder.approvalHandler(broker)` ONLY when no custom `ApprovalDecision.Handler` bean is defined.
  - `@Bean(destroyMethod = "abortAllOnShutdown")` or a tiny Spring `DisposableBean` lifecycle hook / `@Bean @ConditionalOnBean(AgentRuntime.class) @ConditionalOnMissingBean(AgUiRunner.class)` creating `AgUiRunner.builder(runtime).approvalBroker(broker).emitInitialStateSnapshot(...).build()`, plus a `SmartLifecycle` or `DisposableBean` calling `runner.abortAll("Spring application shutting down")` on context close.

### 5.5 `OpenHuskyAgUiMvcAutoConfiguration` & `OpenHuskyAgUiMvcController`
- `@AutoConfiguration(after = OpenHuskyAgUiAutoConfiguration.class)`
- `@ConditionalOnClass({AgUiRunner.class, SseEmitter.class, RestController.class, HttpServletRequest.class})`
- `@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)`
- `@ConditionalOnBean(AgUiRunner.class)`
- `@ConditionalOnProperty(prefix = "openhusky.agui.mvc", name = "enabled", havingValue = "true", matchIfMissing = true)`
- **Fail-Closed Auth Gate**:
  - Uses a custom `AnyNestedCondition` (`PrincipalResolverOrAnonymousCondition`) requiring EITHER:
    - `@ConditionalOnBean(SpringAgUiPrincipalResolver.class)`, OR
    - `@ConditionalOnProperty(prefix = "openhusky.agui.mvc", name = "allow-anonymous", havingValue = "true")`
  - Thus, simply adding `openhusky-agui` + `spring-boot-starter-web` NEVER silently exposes unauthenticated `/agui/*` routes!
- **`OpenHuskyAgUiMvcController`** (`@RestController`, `@RequestMapping("${openhusky.agui.mvc.base-path:/agui}")`):
  - Routes match `AgUiJdkHttpHandler` 1:1:
    - `POST /run` (and `POST ""` / `POST "/"`): parses `AgUiRunInput.fromJson(rawBody)`, authenticates via `SpringAgUiPrincipalResolver` **before** opening the SSE stream (returning structured JSON `401`/`403` on auth failure and `400` on invalid input/missing user message), runs `runner.run(input, principal, signal, sink)` on a virtual thread, serializes events via `AgUiSseCodec.encodeJson(event)`, supports periodic SSE keepalive comments (`heartbeatInterval`) guarded by `ReentrantLock` (never `synchronized`), and respects `DisconnectPolicy` (`DETACH` vs `ABORT`).
    - `POST /steer`: `{ "threadId", "instruction" }` → `{ "accepted": boolean }` (`400`/`401`/`403` on error).
    - `POST /abort`: `{ "threadId", "reason" }` → `{ "aborted": boolean }` (`400`/`401`/`403` on error).
    - `POST /approve`: `{ "approvalId", "decision", "reason" }` (`APPROVE_ONCE` | `APPROVE_SESSION` | `REJECT`) → `{ "resolved": boolean }` (`400`/`401`/`403` on error).
  - Handles `AgUiAuthException` (`401`/`403`), `SessionAccessDeniedException` (`403`), and `IllegalArgumentException` (`400`) cleanly with JSON `{"error": "..."}`.

---

## 6. Verification & Testing Requirements

All tests MUST run 100% offline with JDK 21 (zero live API calls):
1. **`OpenHuskyAutoConfigurationTest`** (using `ApplicationContextRunner`):
   - Default auto-configuration creates `LlmProvider`, `LlmClient`, `ModelSpec`, `SessionStore` (InMemory), `PermissionPolicy` (fail-closed!), `AgentRuntime`.
   - Back-off behavior: user-provided `LlmProvider`, `LlmClient`, `SessionStore`, `PermissionPolicy`, `AgentRuntime` beans override defaults cleanly.
   - `AgentRuntimeCustomizer` runs in `@Order` sequence and augments runtime.
   - `openhusky.session.store=jsonl` and `sqlite` create `JsonlSessionStore` and `SqliteSessionStore` respectively, and fail clearly when `path` is missing.
   - `openhusky.enabled=false` disables all auto-configuration.
   - `OpenHuskyOtelAutoConfiguration` installs OTel instrumentation when an `OpenTelemetry` bean (e.g. `OpenTelemetryTesting`) is present and emits `invoke_agent` / `execute_tool` spans.
2. **`SpringAnnotatedToolScannerTest`**:
   - Scans plain `@OpenHuskyTools` bean and executes `@Tool` method via `AgentRuntime` with a scripted `LlmProvider`.
   - Scans a **Spring CGLIB AOP-proxied** `@OpenHuskyTools` bean (e.g., with a custom `@Aspect` / interceptor verifying advice invocation) and proves BOTH that `@Tool` is discovered AND that the AOP advice actually executes on tool call!
3. **`OpenHuskyAgUiMvcAutoConfigurationTest`** (using `WebApplicationContextRunner` + `MockMvc`):
   - **Fail-closed check**: Without `SpringAgUiPrincipalResolver` and with default `allow-anonymous=false`, `OpenHuskyAgUiMvcController` is **not** registered.
   - With `allow-anonymous=true`, `POST /agui/run` streams valid AG-UI SSE frames (`RUN_STARTED`, `TEXT_MESSAGE_CONTENT`, `RUN_FINISHED`), and `/steer`, `/abort`, `/approve` work end-to-end.
   - With a `SpringAgUiPrincipalResolver` bean: missing token → `401`, forbidden token → `403`, cross-tenant session access → `403`, valid token → `200` SSE stream.
   - HITL approval round-trip over `/agui/run` + `/agui/approve` succeeds on virtual threads without race conditions.
4. **`SpringStarterArchitectureGuardrailTest`** (ArchUnit):
   - Enforces `dev.openhusky.spring..` never depends on `reactor..`, `io.netty..`, `org.springframework.ai..`, `org.bsc.langgraph4j..`, `com.alibaba.ttl..`, or `dev.openhusky.harness..`.
   - Re-confirms all existing ArchUnit guardrail tests across the entire reactor pass with zero violations.
5. **Documentation Updates**:
   - Update `AGENTS.md`, `README.md`, `README.zh-CN.md`, `openhusky-spring-boot-starter/README.md`, and the website's Spring Boot Integration Manual (EN & ZH) + Module Matrix (EN & ZH) to document `openhusky-bom` and `openhusky-spring-boot-starter` accurately (clearly noting `0.2.1-SNAPSHOT` / upcoming `0.3.0` release until published to Maven Central).
