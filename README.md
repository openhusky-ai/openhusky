<p align="center">
  <a href="https://openhusky.dev">
    <img src="docs/assets/logo.svg" width="88" height="88" alt="OpenHusky Logo" />
  </a>
</p>

<h1 align="center">OpenHusky</h1>

<p align="center">
  <strong>The durable, embeddable Agent Runtime foundation for Java.</strong>
</p>

<p align="center">
  <a href="https://github.com/openhusky-ai/openhusky/actions/workflows/ci.yml"><img src="https://github.com/openhusky-ai/openhusky/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="https://central.sonatype.com/search?q=g:dev.openhusky"><img src="https://img.shields.io/maven-central/v/dev.openhusky/openhusky-core.svg?label=Maven%20Central" alt="Maven Central" /></a>
  <a href="https://openjdk.org/projects/jdk/17/"><img src="https://img.shields.io/badge/JDK-17%2B%20(21%2B%20Virtual%20Threads)-ED8B00?logo=openjdk&logoColor=white" alt="JDK 17+ (21+ Virtual Threads)" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-10b981.svg" alt="License: MIT" /></a>
  <a href="https://openhusky.dev"><img src="https://img.shields.io/badge/Website-openhusky.dev-2563eb.svg" alt="Website" /></a>
  <a href="https://demo.openhusky.dev"><img src="https://img.shields.io/badge/Live%20Demo-demo.openhusky.dev-0ea5e9.svg" alt="Live Demo" /></a>
</p>

<p align="center">
  <strong>English</strong> · <a href="README.zh-CN.md">简体中文</a> · <a href="https://openhusky.dev/guide/getting-started">Quickstart</a> · <a href="https://openhusky.dev/manual/spring-boot-integration">Spring Boot Manual</a> · <a href="https://openhusky.dev/reference/api-core">API Reference</a> · <a href="https://demo.openhusky.dev">Live Demo</a>
</p>

OpenHusky provides the core runtime building blocks for production AI Agents in Java — streaming multi-provider LLM gateway, append-only tree sessions, steerable virtual-thread execution loop, fail-closed permissions & human-in-the-loop approvals, pluggable execution sandboxes, and open protocol adapters (MCP, Agent Skills, AG-UI, A2A).

Instead of locking you into a single vertical agent or a heavy application stack, OpenHusky gives Java teams a clean, modular runtime foundation so you can build **any** agent — coding, operations, customer support, e-commerce, data analysis, or enterprise workflow automation — and focus solely on your domain tools, skills, policies, and product experience.

---

## Live Applications Built on OpenHusky

Three end-to-end applications built on the exact same `AgentRuntime` microkernel (runnable locally from this repo or at [demo.openhusky.dev](https://demo.openhusky.dev)):

| Coding Agent Workbench (`openhusky-harness`) | Consumer E-Commerce Copilot (`openhusky-examples`) |
| :---: | :---: |
| ![OpenHusky Harness Demo](docs/assets/demos/harness-coding-agent-en.gif) | ![HuskyGear E-Commerce Copilot Demo](docs/assets/demos/ecommerce-shop-agent-en.gif) |
| *`read_file` → HITL `edit_file` approval + unified diff → `shell_exec` `javac` check* | *Parallel catalog/review tools → AG-UI `StateDelta` storefront highlights → HITL checkout* |

**Enterprise Multi-Tenant Support Desk (`openhusky-examples`)** — *Tenant isolation → SOP Skills & cross-session memory → Supervisor HITL refund approval → OpenTelemetry trace waterfall*

![TrailPeak Multi-Tenant Support Desk Demo](docs/assets/demos/ecommerce-support-hitl-en.gif)

---

## Core Design Principles

- **Control Plane & Execution Plane Separation**
  - `openhusky-core` is a zero-framework agent microkernel: loop orchestration, dual-queue live control, typed interceptors, fail-closed permissions, context compaction, and bounded subagents — with zero hardcoded I/O or domain assumptions.
  - Concrete execution lives outside the core: file & shell primitives run through `openhusky-sandbox` (L0 in-memory, L1 host jail, L2 OS sandbox, L3 Docker, plus vendor-neutral L4 remote sandbox SPI with optional vendor adapters under `sandbox/` such as `sandbox/openhusky-sandbox-instabox`), external tools connect via `openhusky-mcp`, domain instructions load progressively via `openhusky-skills`, and streaming clients connect via `openhusky-agui`.
- **Durable, Steerable & Safe by Default**
  - **Append-Only Tree Sessions**: Every run persists to an event-sourced session tree supporting `fork`, `rewind`, and non-destructive context compaction. Storage is an open `SessionStore` SPI (In-Memory, JSONL, optional SQLite + FTS5, or your own database).
  - **Live Mid-Run Control**: Dual queues allow callers to interrupt and redirect a running agent (`steer`) or queue follow-up turns (`followUp`) without restarting sessions.
  - **Fail-Closed Permissions & HITL**: Tool execution defaults to explicit allowlists and interactive approval decisions.
  - **Three-Track Runtime**: Clear separation between the **Control Track** (`AgentSession`), **Extension Track** (`LlmInterceptor` / `StepInterceptor` / `ToolInterceptor`), and **Event & Persistence Track** (`AgentEvent` + `SessionStore`).
- **Lightweight & Standard-Library-First**
  - Built directly on standard JDK capabilities (Virtual Threads, `java.net.http.HttpClient`, `jdk.httpserver`, sealed types) with minimal dependencies and strict ArchUnit module boundaries, making it effortless to embed inside any existing Java service.
- **Open Protocols, Multi-Provider Portability**
  - Native streaming drivers for OpenAI (Chat Completions & Responses), Anthropic Messages, Google Gemini, and OpenAI-compatible gateways (DeepSeek, Qwen, Zhipu, Mistral, Ollama, LiteLLM) with mid-session model switching, thinking signature preservation, and prompt cache accounting.

---

## Architecture

```mermaid
%%{init: {'flowchart': {'htmlLabels': false}}}%%
flowchart TD
    subgraph Apps["Reference Applications"]
        Harness["openhusky-harness<br/>Coding Harness Workbench"]
        Examples["openhusky-examples<br/>Sample Agents"]
    end

    subgraph Capabilities["Outer Ring — Capabilities, Hand & Protocols"]
        MCP["openhusky-mcp<br/>MCP Client"]
        Skills["openhusky-skills<br/>Skills & AGENTS.md"]
        Sandbox["openhusky-sandbox<br/>Sandbox (L0-L3 + L4 SPI)"]
        InstaBox["openhusky-sandbox-instabox<br/>L4 Remote Sandbox Extension"]
        AGUI["openhusky-agui<br/>AG-UI SSE"]
        A2A["openhusky-a2a<br/>A2A Client & Server"]
        OTel["openhusky-otel<br/>OpenTelemetry GenAI"]
        Eval["openhusky-eval<br/>Trajectory Record, Replay & Eval"]
    end

    subgraph Kernel["Brain — Pure Microkernel"]
        Core["openhusky-core<br/>AgentLoop · Queues · Permissions · Compaction"]
    end

    subgraph Foundation["Foundation — Model Gateway, Storage & Cluster"]
        AI["openhusky-ai<br/>LLM Gateway"]
        Session["openhusky-session<br/>Tree Session & SPI"]
        SQLite["openhusky-session-sqlite<br/>SQLite WAL + FTS5"]
        SessionJdbc["openhusky-session-jdbc<br/>PostgreSQL/MySQL SessionStore"]
        ClusterJdbc["openhusky-cluster-jdbc<br/>Leases · ControlPlane · SSE Log"]
    end

    Harness --> Capabilities
    Examples --> Core
    MCP --> Core
    Skills --> Core
    Sandbox --> Core
    InstaBox --> Sandbox
    AGUI --> Core
    A2A --> Core
    OTel --> Core
    Eval --> Core
    ClusterJdbc --> Core
    ClusterJdbc --> SessionJdbc
    Core --> AI
    Core --> Session
    SQLite --> Session
    SessionJdbc --> Session
```

> **`openhusky-harness` is a coding agent harness workbench built on top of OpenHusky, not the boundary of the framework.** Every module below it is independently consumable via Maven Central.

---

## Quickstart

### 1. Add Maven Dependencies

Pick only the modules your agent needs (`dev.openhusky:0.5.1` on Maven Central; **JDK 17+** compatible, with native Virtual Threads automatically enabled on **JDK 21+**):

```xml
<!-- Core agent runtime (transitively brings openhusky-ai and openhusky-session) -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-core</artifactId>
    <version>0.5.1</version>
</dependency>

<!-- Optional: SQLite WAL + FTS5 persistence (or openhusky-session-jdbc + openhusky-cluster-jdbc for multi-pod K8s) -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-session-sqlite</artifactId>
    <version>0.5.1</version>
</dependency>

<!-- Optional: Add openhusky-otel, openhusky-sandbox, openhusky-sandbox-instabox, openhusky-mcp, openhusky-skills, openhusky-agui, openhusky-a2a, openhusky-eval, or openhusky-spring-boot-starter -->
```

> **Using Spring Boot 3.4+ or managing multiple OpenHusky modules?** Import `dev.openhusky:openhusky-bom:0.5.1` and add `dev.openhusky:openhusky-spring-boot-starter` for thin auto-configuration, AOP-safe `@OpenHuskyTools` scanning, and fail-closed AG-UI / A2A Spring MVC streaming. See [integrations/openhusky-spring-boot-starter/README.md](integrations/openhusky-spring-boot-starter/README.md).

### 2. Embed an Agent in Java

```java
try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
     McpToolkit mcp = McpToolkit.fromJsonFile(Path.of("mcp.json"));
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY"))))
             .model(ModelSpec.custom("gpt-4.1", 1_047_576, 32_768))
             .sessionStore(store)
             .toolsFrom(new OrderTools())        // Your domain @Tool methods
             .tools(mcp.tools())                 // External MCP tools
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("lookup_order", "mcp__docs__*")
                     .requireApproval("create_order")
                     .build())
             .build()) {

    // Run directly in-process
    AgentSession session = runtime.openSession();
    RunResult result = session.prompt("Check order #1042 and summarize its status.");
    System.out.println(result.finalText());
}
```

Need isolated file/command execution, multi-tenant BYOK overrides, or a streaming HTTP endpoint? Compose them cleanly without touching your core logic:
- **BYOK & Per-Run Multi-Tenancy (`RunOptions`)**: Share a single `AgentRuntime` (even built without a default `llmClient`/`model`) and supply per-request `llmClient`, `model`, `permissionPolicy` (isolated `APPROVE_SESSION` scope), `systemPrompt`, `maxRecentTurns`, budgets, and `toolAttributes` via `session.prompt(msg, runOptions, listener)` or `AgUiJdkHttpHandler.builder(runner).runOptionsResolver(...)`.
- **Modified HITL Arguments & Replay**: Approve tool calls with edited parameters via `ApprovalDecision.approveOnceWithModifiedArgs(...)` (or `/approve` `modifiedArguments`), persist `ToolResult.okWithDetails(...)` & `approvalModifications` on `Message.ToolMessage`, and replay full uncompacted threads with `AgUiSessionProjector`.
- **Connectivity Probe & Turn Windowing**: Validate BYOK credentials non-destructively via `LlmClient.ping(model)` and bound active prompt windows in memory via `ContextPipeline.builder().maxRecentTurns(n)`.
- **Add a Sandbox ("Hand")**: `.tools(SandboxToolkit.tools(LocalOsSandbox.builder(workspace).build()))` (or `LocalHostSandbox`, `DockerSandbox`, `InMemorySandbox`, or an L4 `RemoteAgentSandbox` adapter under `sandbox/` such as `sandbox/openhusky-sandbox-instabox`).
- **Expose AG-UI SSE over HTTP**: Mount `AgUiJdkHttpHandler.builder(runner).runOptionsResolver(...).inputTransformer(...).build()` on JDK's `HttpServer` (or adapt `AgUiRunner` into any HTTP server).
- **Stateless Multi-Pod Kubernetes Deployment (RFC-014)**: Add `openhusky-session-jdbc` + `openhusky-cluster-jdbc` (PostgreSQL/MySQL, zero extra middleware) and set `openhusky.cluster.mode=jdbc` + `openhusky.cluster.approval-mode=suspend` in Spring Boot for fenced session leases, cross-pod `/steer`/`/follow-up`/`/abort`, suspended HITL `/approve` resume, `Last-Event-ID` SSE stream replay, and `SIGTERM` graceful draining.
- **Cross-Service Agent2Agent Collaboration (RFC-015)**: Add `openhusky-a2a` to mount remote A2A agents directly as governed `AgentTool`s (`A2aToolkit.builder().addAgent("billing", uri).build()`) or expose any `AgentRuntime` as an A2A server (`A2aJdkHttpHandler` or Spring Boot auto-configured `/.well-known/agent-card.json` + JSON-RPC 2.0 / SSE `/a2a`).
- **Opt-in Streaming Eager Tool Execution & Telemetry (RFC-016)**: Enable `.eagerToolExecution(true)` on `AgentRuntime` or `RunOptions` to dispatch `PARALLEL_SAFE` + `ALLOW` tools mid-stream as soon as each `ToolCallEnd` arrives, alongside fine-grained TTFT/generation/approval/execution timings, 3-stage `CancelTiming`, and `RunTerminationReason.NO_PROGRESS`.
- **Lossless Trajectory Recording, Fail-Closed Replay & Eval (RFC-017)**: Add `openhusky-eval` (`extensions/openhusky-eval`) to record redacted JSONL trajectories with tail-based sampling and OTel `_ref` correlation, replay tool & streaming LLM calls offline with fail-closed side-effect protection and chaos `FaultInjector`, export ATIF v1.2 / OpenAI RL JSONL, and run deterministic `pass@k` / `pass^k` evaluations.

### 3. Build Locally or Try the Interactive Demos

```bash
# Run the full offline test suite across all modules (requires JDK 17+; JDK 21+ enables native Virtual Threads)
./mvnw -B -ntp verify

# Launch the Unified Interactive Showcase (E-Commerce Copilot + Multi-Tenant Enterprise Support Desk on http://localhost:8080)
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java

# Launch OpenHusky Harness coding workbench (auto-discovers API keys, or runs in offline demo mode)
./mvnw -B -ntp -pl openhusky-harness -am compile dependency:build-classpath -Dmdep.outputFile=/tmp/harness.cp
java -cp "openhusky-harness/target/classes:$(cat /tmp/harness.cp)" dev.openhusky.harness.HarnessMain --port 3080 --workspace ./workspace
```

---

## Modules

Modules are grouped by capability domain in the repository (`core/`, `protocols/`, `sandbox/`, `cluster/`, `extensions/`, `integrations/`) while keeping **flat Maven coordinates** (`dev.openhusky:openhusky-*`) managed by `openhusky-bom`. Adding a new L4 sandbox vendor adapter? Follow [`sandbox/openhusky-sandbox-instabox`](sandbox/openhusky-sandbox-instabox/README.md) as a template under `sandbox/openhusky-sandbox-<vendor>`.

| Domain | Module (ArtifactId) | Directory | Responsibility | Docs |
|---|---|---|---|---|
| **Core (`core/`)** | **`openhusky-ai`** | `core/openhusky-ai` | Unified streaming LLM gateway (OpenAI Chat & Responses, Anthropic Messages, Google Gemini, DeepSeek/Qwen/Zhipu/Mistral/Ollama/LiteLLM), cross-provider message transformation, retries, fallback, and cost/cache tracking. | [README](core/openhusky-ai/README.md) |
| **Core (`core/`)** | **`openhusky-session`** | `core/openhusky-session` | Append-only tree session model (`fork`, `rewind`, non-destructive compaction, state patches) and `SessionStore` SPI with built-in In-Memory and JSONL stores. | [README](core/openhusky-session/README.md) |
| **Core (`core/`)** | **`openhusky-core`** | `core/openhusky-core` | Pure agent runtime microkernel: virtual-thread `AgentLoop`, dual-queue `steer`/`followUp`, typed interceptors, fail-closed `PermissionPolicy` & HITL approval, multi-tenant `SessionAccessPolicy`, runtime-level `eventListener`, typed `promptStructured` output, declarative `@Tool` scanning, context compaction, and `SubagentTool`. | [README](core/openhusky-core/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-mcp`** | `protocols/openhusky-mcp` | MCP (`2025-11-25`) client over Stdio and Streamable HTTP (SSE, sessions, OAuth 2.1 PKCE, progress & cancellation) bridging external MCP servers into `AgentTool`. | [README](protocols/openhusky-mcp/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-agui`** | `protocols/openhusky-agui` | AG-UI v1.0 streaming protocol adapter (SSE codec, RFC 6902 state deltas, interactive & suspended HITL approvals, resumable `EventStreamLog` streams, HTTP `AgUiHttpPrincipalResolver` auth SPI, configurable heartbeats & disconnect policy). | [README](protocols/openhusky-agui/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-a2a`** | `protocols/openhusky-a2a` | Agent2Agent (A2A) Client & Server protocol adapter (`A2aToolkit` remote-agent tools, `A2aTaskRunner`, `A2aJdkHttpHandler`, JSON-RPC 2.0 + SSE, `input-required` ↔ HITL suspend/resume). | [README](protocols/openhusky-a2a/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-skills`** | `protocols/openhusky-skills` | Progressive skill discovery (`agentskills.io`) and `AGENTS.md` instruction loading with prompt-cache-friendly context composition. | [README](protocols/openhusky-skills/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-otel`** | `protocols/openhusky-otel` | Optional OpenTelemetry GenAI 2025-2026 semantic-convention instrumentation (`invoke_agent`, `chat`, `execute_tool`, opt-in `ContentCaptureMode` / `parts[]` / `gen_ai.truncated`, and trajectory `_ref` correlation) with virtual-thread span propagation for parallel tools and subagents. | [README](protocols/openhusky-otel/README.md) |
| **Sandbox Core (`sandbox/`)** | **`openhusky-sandbox`** | `sandbox/openhusky-sandbox` | 100% vendor-neutral `AgentSandbox` execution plane (L0 In-Memory, L1 Host Jail, L2 OS Sandbox `bwrap`/Seatbelt, L3 Docker, L4 Remote SPI) and 6 sandboxed primitives (`read_file`, `write_file`, `edit_file`, `glob_files`, `grep_files`, `shell_exec`). | [README](sandbox/openhusky-sandbox/README.md) |
| **Sandbox Vendor Adapter (`sandbox/`)** | **`openhusky-sandbox-instabox`** | `sandbox/openhusky-sandbox-instabox` | Optional pure-JDK Tier L4 `RemoteSandboxProvider` / `RemoteAgentSandbox` adapter for InstaBox (SSE streaming `exec`, `409` auto-wake retry, activity leases, credential-free `SandboxHandle` cross-pod reattach). | [README](sandbox/openhusky-sandbox-instabox/README.md) |
| **Persistence & Cluster (`cluster/`)** | **`openhusky-session-sqlite`** | `cluster/openhusky-session-sqlite` | Optional single-node `SessionStore` implementation backed by SQLite WAL + FTS5 full-text search. | [README](cluster/openhusky-session-sqlite/README.md) |
| **Persistence & Cluster (`cluster/`)** | **`openhusky-session-jdbc`** | `cluster/openhusky-session-jdbc` | Pure-JDBC `SessionStore` for PostgreSQL/MySQL/H2 with row-level `FOR UPDATE` CAS and monotonic fencing epochs. | [RFC-014](docs/rfc/014-distributed-stateless-runtime.md) |
| **Persistence & Cluster (`cluster/`)** | **`openhusky-cluster-jdbc`** | `cluster/openhusky-cluster-jdbc` | Pure-JDBC `SessionLeaseManager`, durable `RunControlPlane`, resumable `EventStreamLog`, and `JdbcA2aTaskStore` for stateless multi-pod Kubernetes. | [RFC-014](docs/rfc/014-distributed-stateless-runtime.md) |
| **Eval & Extensions (`extensions/`)** | **`openhusky-eval`** | `extensions/openhusky-eval` | Pure-JDK lossless trajectory recording (redaction + tail-based sampling + zero-OTel `TraceContextSupplier`), fail-closed side-effect-free tool & streaming LLM replay, chaos `FaultInjector`, ATIF v1.2 & OpenAI/RL JSONL exporters, and deterministic `pass@k` / `pass^k` eval runner. | [README](extensions/openhusky-eval/README.md) |
| **Integrations (`integrations/`)** | **`openhusky-spring-boot-starter`** | `integrations/openhusky-spring-boot-starter` | Thin Spring Boot 3.4+ auto-configuration, `@OpenHuskyTools` AOP-aware scanner, `AgentRuntimeCustomizer`, optional OTel/SQLite/JDBC-Cluster/AG-UI/A2A MVC SSE bridges, and `SmartLifecycle` graceful shutdown. | [README](integrations/openhusky-spring-boot-starter/README.md) |
| **BOM & Apps (top-level)** | **`openhusky-bom`** | `openhusky-bom` | Maven Bill of Materials managing compatible versions across all 16 published `dev.openhusky` modules (19 reactor modules total). | [POM](openhusky-bom/pom.xml) |
| **BOM & Apps (top-level)** | **`openhusky-harness`** | `openhusky-harness` | First-party coding agent harness workbench (JDK HTTP daemon + React UI) demonstrating multi-session streaming, approvals, diff viewing, session trees, skills, and MCP management. | [README](openhusky-harness/README.md) |
| **BOM & Apps (top-level)** | **`openhusky-examples`** | `openhusky-examples` | Unified interactive web showcase (**HuskyGear E-Commerce Copilot** + **Multi-Tenant Enterprise Support Desk** with Skills, HITL, sidecar memory, structured triage, and live OTel traces) plus minimal CLI examples (not published to Maven Central). | [README](openhusky-examples/README.md) |

---

## Architecture RFCs

Detailed design specs live in [`docs/rfc/`](docs/rfc/):

- [RFC-001: Architecture & Developer Experience](docs/rfc/001-architecture-and-dx.md)
- [RFC-002: Internal Protocols, Events & Interceptors](docs/rfc/002-protocol-and-events.md)
- [RFC-003: `openhusky-ai` Model Gateway Specification](docs/rfc/003-openhusky-ai-spec.md)
- [RFC-004: `openhusky-ai` Provider Parity & Utilities](docs/rfc/004-openhusky-ai-parity-polish.md)
- [RFC-005: `openhusky-session` & `openhusky-session-sqlite`](docs/rfc/005-openhusky-session-spec.md)
- [RFC-006: `openhusky-core` Production Runtime](docs/rfc/006-openhusky-core-spec.md)
- [RFC-007: `openhusky-mcp` Client & Tool Bridge](docs/rfc/007-openhusky-mcp-spec.md)
- [RFC-008: `openhusky-agui` AG-UI v1.0 Protocol Adapter](docs/rfc/008-openhusky-agui-spec.md)
- [RFC-009: Universal Permission Modes & `openhusky-skills`](docs/rfc/009-openhusky-skills-spec.md)
- [RFC-010: `openhusky-sandbox` Unified Execution Plane](docs/rfc/010-openhusky-sandbox-spec.md)
- [RFC-010.1: Sandbox Tool Parity & `SubagentTool` Hardening](docs/rfc/010.1-pi-tools-parity-hardening.md)
- [RFC-011: `openhusky-harness` Reference Web Workbench (originally `openhusky-studio`)](docs/rfc/011-openhusky-studio-spec.md)
- [RFC-012: `openhusky-bom` & Thin `openhusky-spring-boot-starter`](docs/rfc/012-spring-boot-starter-spec.md)
- [RFC-013: Multi-Tenant `RunOptions`, BYOK Runtime, Modified HITL Arguments & AG-UI DX](docs/rfc/013-multitenant-run-options-hitl-and-agui-dx.md)
- [RFC-014: Stateless Multi-Pod Distributed Runtime, Suspended HITL & Resumable AG-UI Streams](docs/rfc/014-distributed-stateless-runtime.md)
- [RFC-015: `protocols/openhusky-a2a` — Agent2Agent (A2A) Protocol Adapter (Client & Server)](docs/rfc/015-openhusky-a2a-spec.md)
- [RFC-016: Opt-in Streaming Eager Tool Execution, Fine-Grained Timing & Cancel Telemetry, and `NO_PROGRESS`](docs/rfc/016-eager-tool-execution-and-telemetry.md)
- [RFC-017: Lossless Trajectory Recording, Fail-Closed Replay, Chaos Fault Injection & OTel GenAI 2025-2026 Unification](docs/rfc/017-trajectory-recording-replay-and-eval.md)

---

## License

Licensed under the [MIT License](LICENSE).
