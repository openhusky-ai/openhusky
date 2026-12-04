# Overview & Architecture

**OpenHusky** is a durable, embeddable **Agent Runtime foundation for Java 17+** (automatically enabling native Virtual Threads on JDK 21+). Rather than coupling application logic to a single vertical agent pattern or a monolithic web framework, OpenHusky provides a modular runtime microkernel for building production AI agents—support automation, e-commerce copilots, coding workbenches, operational triage, and workflow orchestration—directly inside existing JVM services.

## Architectural Positioning: Control Plane & Execution Plane Separation

Conventional agent frameworks frequently combine LLM orchestration, prompt state, storage, and operating-system side effects into a single dependency tree. OpenHusky enforces strict **Control Plane & Execution Plane Separation** verified at build time by ArchUnit architecture tests:

1. **Foundation Layer (`openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`)**:
   - `openhusky-ai` implements a unified 4-protocol streaming LLM gateway directly over `java.net.http.HttpClient` with retries, failover, cost accounting, and cross-provider message normalization.
   - `openhusky-session` models conversation history as an immutable, append-only event-sourced tree (`SessionStore` SPI) with `InMemorySessionStore` and `JsonlSessionStore`. `openhusky-session-sqlite` adds WAL-mode SQLite persistence and FTS5 (`unicode61`) full-text search.
2. **Agent Runtime Microkernel (`openhusky-core`)**:
   - Hosts `AgentRuntime`, `AgentSession`, the virtual-thread `AgentLoop`, declarative `@Tool` scanning, parallel/sequential tool scheduling, fail-closed `PermissionPolicy` & HITL approval gating, cut-point-safe context compaction, typed `promptStructured(...)`, and bounded `SubagentTool` delegation.
   - Has zero Spring, Reactor, Netty, JDBC, or OS-process assumptions.
3. **Protocol & Execution Adapters (Outer Ring)**:
   - `openhusky-agui`: AG-UI v1.0 SSE streaming, RFC 6902 `STATE_DELTA` synchronization, `AgUiRunner`, `AgUiApprovalBroker`, and `AgUiJdkHttpHandler`.
   - `openhusky-mcp`: Model Context Protocol (`2025-11-25`) client over Stdio and Streamable HTTP (SSE, `Mcp-Session-Id`, OAuth 2.1 PKCE).
   - `openhusky-skills`: Progressive `agentskills.io` `SKILL.md` discovery and hierarchical `AGENTS.md` instruction loading (zero SnakeYAML, zero process execution).
   - `openhusky-sandbox`: **Execution Sandbox Plane** (`AgentSandbox` L0–L4) isolating file and shell operations across `InMemorySandbox`, `LocalHostSandbox`, `LocalOsSandbox` (`bwrap`/Seatbelt), `DockerSandbox`, and custom remote backends.
   - `openhusky-otel`: OpenTelemetry GenAI semantic-convention tracing across virtual threads.
4. **Spring Boot Integration Layer (`openhusky-spring-boot-starter`, `openhusky-bom`)**:
   - Thin auto-configuration for Spring Boot 3.4+ providing AOP-safe `@OpenHuskyTools` scanning, `AgentRuntimeCustomizer`, optional SQLite/OTel wiring, and fail-closed AG-UI Spring MVC SSE endpoints.
5. **Reference Applications (`openhusky-examples`, `openhusky-harness`)**:
   - First-party consumers demonstrating the runtime end-to-end without reverse dependencies into core or protocol modules.

### ArchUnit Dependency Invariants

Every pull request runs seven ArchUnit test suites (`ArchitectureGuardrailTest`, `McpArchitectureGuardrailTest`, `AgUiArchitectureGuardrailTest`, `SkillsArchitectureGuardrailTest`, `SandboxArchitectureGuardrailTest`, `HarnessArchitectureGuardrailTest`, and `SpringStarterArchitectureGuardrailTest`) enforcing:

- **Zero-framework core & protocol modules**: `openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`, `openhusky-core`, `openhusky-otel`, `openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, `openhusky-sandbox`, and `openhusky-harness` never depend on Spring, Project Reactor (`reactor.*`), Netty (`io.netty.*`), LangGraph4j, or `TransmittableThreadLocal`.
- **Zero JDBC in core**: Only `openhusky-session-sqlite` imports `java.sql.*`, `javax.sql.*`, or `org.sqlite.*`.
- **Zero Servlet API in `openhusky-agui` and `openhusky-harness`**: Standalone HTTP hosting uses only JDK `com.sun.net.httpserver`.
- **Zero SnakeYAML or process execution in `openhusky-skills`**: Skills parsing relies solely on standard JDK 17+ APIs; command execution belongs strictly to `openhusky-sandbox`.
- **Zero `docker-java` in `openhusky-sandbox`**: Container lifecycle uses standard JDK 17+ `ProcessBuilder` and the `docker` CLI.
- **Unidirectional layering**: `openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, and `openhusky-sandbox` never depend on one another in main sources.

---

## The Three-Track Runtime

`openhusky-core` organizes every active session around three orthogonal execution tracks:

1. **Control Track (`AgentSession`)**: Enforces a single-active-run lease per `sessionId`, cooperative `AbortSignal` cancellation, mid-run `steer(...)` redirection, queued `followUp(...)` turns, live `setModel(...)` / `setReasoningEffort(...)` switching, `fork()`, `rewindTo()`, and `compactNow()`.
2. **Extension Track (`LlmInterceptor`, `StepInterceptor`, `ToolInterceptor`)**: Synchronous OkHttp-style waterfall chains wrapping every LLM transport call, reasoning step, and tool invocation—powering retries, USD cost tracking, doom-loop detection, output offloading, and audit logging.
3. **Event & Persistence Track (`AgentEvent` + `SessionStore`)**: A unified 22-type `sealed interface` of runtime events delivered to per-run listeners, session subscribers, and runtime-level `eventListener`s, backed by an append-only event-sourced session tree.

---

## `AgentLoop` Step Execution Lifecycle

Each call to `session.prompt(...)` or `session.promptStructured(...)` executes inside `AgentLoop` on the calling thread (a native Virtual Thread on JDK 21+, or a named daemon thread on JDK 17) following a deterministic state sequence:

```text
1. Acquire single-active-run lease on AgentSession (rejects concurrent runs on same sessionId)
2. Emit RunStarted ─▶ For each turn (initial prompt + queued followUp() turns):
   ├─ Emit TurnStarted & append UserMessage to SessionStore (atomic appendToLeaf)
   └─ Step loop (while stepInTurn <= maxStepsPerTurn and budgets not exhausted):
       ├─ a. Emit StepStarted
       ├─ b. Atomically snapshot ModelBinding (ModelSpec, LlmClient, ReasoningEffort)
       ├─ c. Load active branch from SessionStore ─▶ SessionProjector.project(branch)
       ├─ d. ContextPipeline.prepareBranch(..., PROACTIVE):
       │     ToolPairSanitizer ─▶ micro-prune old tool outputs ─▶ CompactionCutPoint if over threshold
       ├─ e. Build ChatRequest (systemPrompt / systemPromptSupplier + visible non-DENY tools + ResponseFormat)
       ├─ f. Execute StepInterceptor chain ─▶ LlmClient.stream(...) (on ContextOverflowException: EMERGENCY compaction + 1 retry)
       ├─ g. Append AssistantMessage to SessionStore & emit StepFinished
       ├─ h. If no ToolCallBlocks:
       │     ├─ Drain steeringQueue ─▶ if present, emit SteeringApplied, append UserMessage, continue step loop
       │     ├─ Else if structuredTask & followUpQueue empty ─▶ decode & validate JSON (up to maxValidationRetries)
       │     └─ Else break turn
       └─ i. ToolBatchExecutor.executeToolBatch(...):
             ├─ Partition calls: PARALLEL_SAFE & ALLOW (if >1) vs SEQUENTIAL / REQUIRE_APPROVAL
             ├─ Execute parallel batch on virtual-thread toolExecutor; serialize SEQUENTIAL & HITL approvals
             ├─ Evaluate PermissionPolicy ─▶ if REQUIRE_APPROVAL, prepareApproval -> emit ApprovalRequested -> suspend on Handler
             ├─ Run ToolInterceptor chain ─▶ invoke AgentTool.execute(ToolContext, args)
             ├─ Commit ToolMessage & StatePatchEntry atomically via BatchResultLedger
             └─ Drain steeringQueue at tool boundary ─▶ synthesize skipped ToolResultBlocks if steered, emit SteeringApplied
3. Emit TurnFinished ─▶ Poll followUpQueue for next turn ─▶ Emit RunFinished (or RunError) & release lease
```

---

## JDK 17+ Compatibility & Automatic JDK 21+ Virtual Threads

OpenHusky compiles against **Java 17** (`class version 61.0`) and automatically activates native **JDK 21+ Virtual Threads** at runtime via `HuskyExecutors` (one-time `MethodHandle` detection at class load; zero hot-path overhead, graceful fallback to named daemon thread pools on JDK 17):

- **Zero carrier-thread pinning**: Every lock spanning blocking network, subprocess, database, or file I/O (including `SqliteSessionStore`, `AgUiEventMapper`, `AgUiJdkHttpHandler`, `OpenHuskyAgUiMvcController`, `StdioMcpTransport`, `StreamableHttpMcpTransport`, and `DockerSandbox`) uses `ReentrantLock` rather than `synchronized`.
- **Explicit context propagation**: Instead of `ThreadLocal` or `TransmittableThreadLocal`, runtime identity and cancellation flow explicitly via `ToolContext` (`sessionId`, `runId`, `toolCallId`, `Principal`, `AbortSignal`, `attributes`) and `EventContext`.
- **Cooperative cancellation**: `AbortSignal` supports parent-to-child linking (`SubagentTool`, `AgUiRunner`), immediate interruption of `RetryInterceptor` backoff waits, HTTP stream closure in `StreamableHttpMcpTransport`, and subprocess termination in `ProcessRunner`.

---

## `0.4.0` Release Lineup

::: info Maven Central (`dev.openhusky:0.4.0`)
Twelve runtime, integration, BOM, and application artifacts (`openhusky-bom`, `openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`, `openhusky-core`, `openhusky-otel`, `openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, `openhusky-sandbox`, `openhusky-spring-boot-starter`, `openhusky-harness`) plus `openhusky-parent` are published on **Maven Central** at version **`0.4.0`** (Java 17+ bytecode `61.0` with automatic JDK 21+ Virtual Threads).
:::

Key capabilities in `0.3.x` include full **JDK 17+ compatibility** via `HuskyExecutors` (auto-enabling native JDK 21+ Virtual Threads), `openhusky-bom`, `openhusky-spring-boot-starter` (AOP-safe `@OpenHuskyTools`, `AgentRuntimeCustomizer`, and fail-closed AG-UI Spring MVC streaming), `StructuredCompactor`, `OutputOffloadToolInterceptor` disk spill, and full `SubagentTool` session lineage and resume support.

## Next Steps

- [Getting Started](/guide/getting-started) — Add `openhusky-bom` and build a runnable `@Tool` agent in standard Java 17+ or Spring Boot.
- [Model Gateway (`openhusky-ai`)](/guide/providers) — Configure wire protocols, `OpenAiCompat` flags, retries, failover, and cost tracking.
- [Integrations](/integrations/ag-ui) — Connect AG-UI v1.0, MCP, Agent Skills, Sandboxes, and OpenTelemetry GenAI.
- [Module Matrix](/reference/modules) — Inspect all 13 modules, coordinates, and Javadoc links.
