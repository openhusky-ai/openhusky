# Overview & Architecture

**OpenHusky** is a durable, embeddable **Agent Runtime foundation for Java 17+** (automatically enabling native Virtual Threads on JDK 21+). Rather than coupling application logic to a single vertical agent pattern or a monolithic web framework, OpenHusky provides a modular runtime microkernel for building production AI agents—support automation, e-commerce copilots, coding workbenches, operational triage, and workflow orchestration—directly inside existing JVM services.

## Architectural Positioning: Control Plane & Execution Plane Separation

Conventional agent frameworks frequently combine LLM orchestration, prompt state, storage, and operating-system side effects into a single dependency tree. OpenHusky enforces strict **Control Plane & Execution Plane Separation** verified at build time by ArchUnit architecture tests:

1. **Foundation & Cluster Layer (`core/openhusky-ai`, `core/openhusky-session`, `cluster/openhusky-session-sqlite`, `cluster/openhusky-session-jdbc`, `cluster/openhusky-cluster-jdbc`)**:
   - `openhusky-ai` implements a unified 4-protocol streaming LLM gateway directly over `java.net.http.HttpClient` with retries, failover, cost accounting, mid-stream `ToolCallEnd` signals, and cross-provider message normalization.
   - `openhusky-session` models conversation history as an immutable, append-only event-sourced tree (`SessionStore` SPI with fenced/CAS appends, `ApprovalGrantEntry`, and `PendingApprovalEntry`), shipping `InMemorySessionStore` and `JsonlSessionStore`.
   - `openhusky-session-sqlite` adds single-node WAL-mode SQLite persistence + FTS5 search; `openhusky-session-jdbc` and `openhusky-cluster-jdbc` add stateless multi-pod PostgreSQL / MySQL / H2 persistence, monotonic fencing leases, durable `RunControlPlane`, resumable `EventStreamLog`, and `JdbcA2aTaskStore`.
2. **Agent Runtime Microkernel (`core/openhusky-core`)**:
   - Hosts `AgentRuntime`, `AgentSession`, the virtual-thread `AgentLoop`, opt-in streaming `eagerToolExecution(true)`, declarative `@Tool` scanning, parallel/sequential tool scheduling, fail-closed `PermissionPolicy` & blocking/suspended HITL approvals, cluster SPIs (`SessionLeaseManager`, `RunControlPlane`), fine-grained timing & 3-stage `CancelTiming`, cut-point-safe compaction, typed `promptStructured(...)`, and bounded `SubagentTool` delegation.
   - Has zero Spring, Reactor, Netty, JDBC, or OS-process assumptions.
3. **Protocols, Sandboxes & Eval Extensions (`protocols/`, `sandbox/`, `extensions/`)**:
   - `protocols/openhusky-agui`: AG-UI v1.0 resumable SSE (`EventStreamLog` + `Last-Event-ID`), RFC 6902 `STATE_DELTA` sync, `AgUiRunner`, `AgUiApprovalBroker`, and `AgUiJdkHttpHandler`.
   - `protocols/openhusky-a2a`: Agent2Agent (A2A) Client (`A2aClient`, `A2aToolkit`, `A2aAgentTool`) & Server (`A2aTaskRunner`, `A2aJdkHttpHandler`, `/.well-known/agent-card.json`, `input-required` ↔ Suspend HITL).
   - `protocols/openhusky-mcp`: Model Context Protocol (`2025-11-25`) client over Stdio and Streamable HTTP (SSE, `Mcp-Session-Id`, OAuth 2.1 PKCE).
   - `protocols/openhusky-skills`: Progressive `agentskills.io` `SKILL.md` discovery and hierarchical `AGENTS.md` instruction loading (zero SnakeYAML, zero process execution).
   - `protocols/openhusky-otel`: OpenTelemetry GenAI 2025–2026 tracing (`ContentCaptureMode`, `parts[]` JSON, `gen_ai.truncated`, RFC-016 timing/cancel attributes, and trajectory `_ref` correlation) across virtual threads.
   - `sandbox/openhusky-sandbox` & `sandbox/openhusky-sandbox-instabox`: 100% vendor-neutral **Execution Sandbox Plane** (`AgentSandbox` L0–L3 + L4 Remote SPI `SandboxHandle` / `RemoteSandboxProvider`) plus the standalone Firecracker L4 reference adapter (`openhusky-sandbox-instabox`).
   - `extensions/openhusky-eval`: Lossless JSONL `TrajectoryRecorder` (default redaction + tail sampling), fail-closed `ReplayToolInterceptor`, chaos `FaultInjector`, offline streaming `ReplayLlmProvider`, ATIF v1.2 & OpenAI/RL JSONL exporters, and `EvalRunner` (`pass@k`, `pass^k`).
4. **Spring Boot Integration & BOM (`integrations/openhusky-spring-boot-starter`, `openhusky-bom`)**:
   - Thin auto-configuration for Spring Boot 3.4+ providing AOP-safe `@OpenHuskyTools` scanning, `AgentRuntimeCustomizer`, `SmartLifecycle` graceful shutdown, optional SQLite / JDBC Cluster / OTel wiring, and fail-closed AG-UI & A2A Spring MVC SSE controllers. `openhusky-bom` manages all 16 published artifacts with flat `dev.openhusky:openhusky-*` Maven coordinates.
5. **Reference Applications (`openhusky-examples`, `openhusky-harness`)**:
   - First-party consumers demonstrating the runtime end-to-end without reverse dependencies into core or protocol modules.

### ArchUnit Dependency Invariants

Every pull request runs 13 ArchUnit guardrail test suites (`ArchitectureGuardrailTest`, `OtelArchitectureGuardrailTest`, `McpArchitectureGuardrailTest`, `AgUiArchitectureGuardrailTest`, `A2aArchitectureGuardrailTest`, `SkillsArchitectureGuardrailTest`, `SandboxArchitectureGuardrailTest`, `InstaBoxSandboxArchitectureGuardrailTest`, `EvalArchitectureGuardrailTest`, `SessionJdbcArchitectureGuardrailTest`, `ClusterJdbcArchitectureGuardrailTest`, `HarnessArchitectureGuardrailTest`, and `SpringStarterArchitectureGuardrailTest`) enforcing:

- **Zero-framework across all core, protocol, sandbox, eval & cluster modules**: All modules under `core/`, `protocols/`, `sandbox/`, `cluster/`, `extensions/`, and `openhusky-harness` never depend on Spring, Project Reactor (`reactor.*`), Netty (`io.netty.*`), LangGraph4j, JPA/Hibernate, or `TransmittableThreadLocal`.
- **Zero JDBC in core & protocol layers**: Pure JDBC lives strictly in `cluster/openhusky-session-sqlite`, `cluster/openhusky-session-jdbc`, and `cluster/openhusky-cluster-jdbc`.
- **Zero Servlet API in `openhusky-agui`, `openhusky-a2a`, `openhusky-eval`, and `openhusky-harness`**: Standalone HTTP hosting uses only JDK `com.sun.net.httpserver`.
- **Zero SnakeYAML or process execution in `openhusky-skills`**: Skills parsing relies solely on standard JDK 17+ APIs; command execution belongs strictly to `openhusky-sandbox`.
- **Zero `docker-java` or `zt-exec` in `sandbox/*`**: Container and remote sandbox lifecycles use standard JDK 17+ `ProcessBuilder`, `HttpClient`, `HuskyExecutors`, and the `docker` CLI.
- **Zero OpenTelemetry or JUnit in `openhusky-eval` main sources**: `openhusky-otel` and `openhusky-eval` remain completely decoupled at compile time.
- **Unidirectional layering**: Sibling adapters under `protocols/`, `sandbox/openhusky-sandbox`, and `extensions/` never depend on one another in main sources.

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

## `0.5.0` Release Lineup

::: info Maven Central (`dev.openhusky:0.5.0`)
All **16 BOM-managed published artifacts** (`openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`, `openhusky-session-jdbc`, `openhusky-cluster-jdbc`, `openhusky-core`, `openhusky-otel`, `openhusky-mcp`, `openhusky-agui`, `openhusky-a2a`, `openhusky-skills`, `openhusky-sandbox`, `openhusky-sandbox-instabox`, `openhusky-eval`, `openhusky-harness`, `openhusky-spring-boot-starter`) plus `openhusky-bom` and `openhusky-parent` are published on **Maven Central** at version **`0.5.0`** (19 reactor modules total, Java 17+ bytecode `61.0` with automatic JDK 21+ Virtual Threads).
:::

Key capabilities added in `0.5.0` include the **Stateless Multi-Pod Distributed Runtime** (RFC-014: `openhusky-session-jdbc`, `openhusky-cluster-jdbc`, fenced leases, `ApprovalMode.SUSPEND`, resumable `Last-Event-ID` AG-UI streams, `SIGTERM` graceful shutdown), **Agent2Agent (A2A) Client & Server** (RFC-015: `openhusky-a2a`), **Opt-in Streaming Eager Tool Execution & Fine-Grained Timing / 3-Stage Cancel Telemetry / `NO_PROGRESS`** (RFC-016), **OTel GenAI 2025–2026 `parts[]` Upgrade & `openhusky-eval`** (RFC-017: lossless trajectory recording, fail-closed replay, chaos `FaultInjector`, ATIF v1.2 / OpenAI RL export, `pass@k` / `pass^k`), **Tier L4 Remote Sandbox SPI + `openhusky-sandbox-instabox`**, and the **capability-domain repository layout**.

## Next Steps

- [Getting Started](/guide/getting-started) — Add `openhusky-bom` and build a runnable `@Tool` agent in standard Java 17+ or Spring Boot.
- [Multi-Pod Cluster & JDBC](/integrations/cluster) — Deploy stateless multi-pod OpenHusky on Kubernetes with PostgreSQL or MySQL.
- [Integrations](/integrations/ag-ui) — Connect AG-UI v1.0, A2A, MCP, Agent Skills, L0–L4 Sandboxes, OTel GenAI, and `openhusky-eval`.
- [19-Module Matrix (16 BOM)](/reference/modules) — Inspect all modules, capability domains, Maven coordinates, and Javadoc links.
