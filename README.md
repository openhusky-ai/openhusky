<p align="center">
  <a href="https://openhusky.dev">
    <img src="docs/assets/logo.svg" width="88" height="88" alt="OpenHusky Logo" />
  </a>
</p>

<h1 align="center">OpenHusky</h1>

<p align="center">
  <strong>The Production-Grade Agent Harness &amp; Embeddable Agent Runtime for Java.</strong><br/>
  <sub>Java 17+ microkernel (native JDK 21+ Virtual Threads) built for high-concurrency consumer apps, e-commerce copilots, coding workbenches, and enterprise automation.</sub>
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

**OpenHusky** is an independently engineered **Agent Harness & embeddable Agent Runtime for Java** built to bridge the engineering gap between toy LLM demos and **high-concurrency consumer (ToC) apps & strict enterprise (ToB) systems** — from e-commerce shopping and merchant copilots to AI search, multi-tenant customer support desks, coding workbenches, and enterprise workflow automation.

---

## Why OpenHusky?

1. **A Real Agent Harness, Not Another LLM/RAG Wrapper (Zero-Framework Microkernel)**
   - General LLM SDKs focus on model calls and RAG pipelines; production agents fail on **runtime governance** — multi-step tool orchestration, live intervention, failure recovery, authorization boundaries, and offline regression.
   - OpenHusky isolates the runtime into a zero-framework **Java 17+** microkernel (auto-enabling native **JDK 21+ Virtual Threads**; **zero Spring, zero Reactor, zero Netty, zero JPA** across core, protocol, sandbox, cluster, and eval modules, enforced by **13 ArchUnit suites**), while shipping a thin `openhusky-spring-boot-starter` that embeds straight into existing Spring Boot services, transactions, and AOP proxies.
2. **Built for High-Concurrency Consumer & E-Commerce Latency**
   - **Parallel + Eager Tool Execution (`eagerToolExecution(true)`)**: Dispatches `PARALLEL_SAFE` + `ALLOW` tools mid-stream the instant each `ToolCallEnd` arrives, trimming critical-path tail latency.
   - **Zero-Extra-Round-Trip Presentation Tools (`endsTurnOnSuccess()`) + Dual-Track UI**: First-class support for *"UI Components as Typed Tools"* (product cards, comparison tables, contextual next-action chips). The model passes lightweight decision IDs; your server validates provenance and enriches canonical facts into `ToolResult.details` (streamed via AG-UI `TOOL_CALL_RESULT` with `metadata.toolName` + `metadata.details`, kept out of LLM tokens, and restored in-place on reload via `MESSAGES_SNAPSHOT`), while workspace state (cart, filters, checkout drawer) syncs via `STATE_SNAPSHOT` / RFC 6902 `STATE_DELTA`. A single tool can return LLM `content` + `stateDelta` + UI `details` simultaneously — and pure presentation batches with `endsTurnOnSuccess() == true` persist `ToolMessage` and close the turn cleanly (`END_TURN`), **saving an entire LLM round-trip**.
   - **Prompt Caching + Progressive Skills (`agentskills.io`)**: Native cache accounting and progressive skill disclosure keep system prompts lean and TTFT fast.
3. **Stateless Multi-Pod Cluster & Strict Cancel / Recovery Boundaries**
   - **Pure-JDBC Cluster (`openhusky-session-jdbc` + `openhusky-cluster-jdbc`)**: Deploy statelessly on Kubernetes over PostgreSQL or MySQL with **zero extra middleware**. Monotonic **Fencing leases** prevent zombie/split-brain pods from overwriting session state after failover, with durable cross-pod `steer()`, `followUp()`, and `abort()`.
   - **Deterministic Cancel & Recovery**: Request-scoped cascading `AbortSignal`, **3-stage `CancelTiming`** (*cancel accepted → output stopped → cleanup completed*), safe pre-stream retries (no spliced mid-stream output), and `SIGTERM` graceful draining.
   - **Fail-Closed Auth & Zero-Secret Cross-Pod Suspended HITL (`ApprovalMode.SUSPEND`)**: Tool execution defaults to deny. High-risk mutations (orders, refunds, price or code edits) suspend durably with zero secrets persisted, release virtual threads and leases immediately, support modified-argument approval, and resume hours later on any pod — paired with **resumable `Last-Event-ID` AG-UI SSE streams** for seamless mobile/web reconnection.
4. **Separation of Model Context & Execution Facts + Open Protocol Stack**
   - Event-sourced, append-only **tree sessions** (`fork`, `rewindTo`, tool-pair sanitization, cut-point-safe compaction) keep full audit/replay history decoupled from bounded model prompts.
   - Native open-protocol coverage: **AG-UI v1.0**, **A2A** (mount remote specialist agents as governed tools or expose local agents as standard A2A services), **MCP 2025-11-25** (Stdio & Streamable HTTP + OAuth 2.1 PKCE), **Agent Skills**, and **vendor-neutral L0–L4 Sandboxes** (in-memory, host jail, OS sandbox, Docker, plus L4 Remote Sandbox SPI & InstaBox Firecracker adapter).
5. **Production Stability: Fine-Grained Telemetry, Fail-Closed Replay & RL/Eval Loop**
   - Separate latency accounting (TTFT, generation, approval wait, tool execution, cancel cleanup) + **OpenTelemetry GenAI 2025–2026** tracing across virtual threads.
   - **`openhusky-eval`**: Redacted JSONL trajectory recording, **fail-closed zero-side-effect offline replay** (reproduce production incidents safely without touching real external systems), chaos `FaultInjector` regression testing, ATIF v1.2 & **OpenAI RL JSONL export**, and deterministic `pass@k` / `pass^k` evaluation.

### At a Glance: OpenHusky vs. General Java LLM SDKs

OpenHusky complements general LLM/RAG SDKs such as **Spring AI** and **LangChain4j** (you can wrap any existing `VectorStore` / `EmbeddingStore` as a `PARALLEL_SAFE` `@Tool`):

| Capability | OpenHusky (`0.5.1`) | General Java LLM SDKs (Spring AI / LangChain4j) |
|---|---|---|
| **Core Focus** | **Production Agent Harness & Runtime** (durable loop, governance, multi-pod state, protocols, replay/eval) | Model clients, prompt templates, RAG & `VectorStore` / `EmbeddingStore` pipelines |
| **Framework Coupling** | **Zero** in core, protocol, sandbox, cluster & eval (13 ArchUnit suites) + thin Spring Boot starter | Coupled to Spring or toolkit-specific abstractions |
| **Latency & Generative UI** | **Eager mid-stream tool execution**, **`endsTurnOnSuccess()`** zero-extra-round-trip presentation tools, dual-track AG-UI `details` + RFC 6902 `STATE_DELTA` | Sequential/blocking tool rounds; custom UI protocol wiring |
| **Cluster, Cancel & HITL** | Pure-JDBC **Fencing leases**, cross-pod `steer`/`followUp`/`abort`, 3-stage `CancelTiming`, zero-secret **`ApprovalMode.SUSPEND`** HITL, resumable `Last-Event-ID` SSE | Flat `ChatMemory`; cluster coordination, cancel boundaries & suspended HITL left to app code |
| **Protocols & Sandboxes** | Native **AG-UI v1.0**, **A2A**, **MCP 2025-11-25**, **Agent Skills**, vendor-neutral **L0–L4 Sandboxes** | MCP & basic callbacks; AG-UI, A2A, Skills & multi-tier sandboxes require custom integration |
| **Replay, Chaos & RL Eval** | Built-in **`openhusky-eval`**: redacted JSONL cassettes, **fail-closed offline replay**, chaos `FaultInjector`, ATIF v1.2 / OpenAI RL export, `pass@k` / `pass^k` | External tooling required |

---

## Live Applications Built on OpenHusky

Three end-to-end applications built on the exact same `AgentRuntime` microkernel (runnable locally from this repo or at [demo.openhusky.dev](https://demo.openhusky.dev)):

| Coding Agent Workbench (`openhusky-harness`) | Consumer E-Commerce Copilot (`openhusky-examples`) |
| :---: | :---: |
| ![OpenHusky Harness Demo](docs/assets/demos/harness-coding-agent-en.gif) | ![HuskyGear E-Commerce Copilot Demo](docs/assets/demos/ecommerce-shop-agent-en.gif) |
| *`read_file` → HITL `edit_file` approval + unified diff → `shell_exec` `javac` check* | *Parallel catalog/review tools → `STATE_DELTA` storefront & presentation cards → HITL checkout* |

**Enterprise Multi-Tenant Support Desk (`openhusky-examples`)** — *Tenant isolation → SOP Skills & cross-session memory → Supervisor HITL refund approval → OpenTelemetry trace waterfall*

![TrailPeak Multi-Tenant Support Desk Demo](docs/assets/demos/ecommerce-support-hitl-en.gif)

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

### 2. Embed a Production Agent with Dual-Track UI & Zero-Round-Trip Presentation Tools

```java
public final class CommerceTools {

    @Tool(name = "add_to_cart", description = "Add a verified SKU to the active cart.",
          mode = ToolExecutionMode.SEQUENTIAL, readOnly = false)
    public ToolResult addToCart(ToolContext ctx, @ToolParam(name = "sku") String sku) {
        CartState cart = cartService.add(ctx.principal(), sku);
        // Sync workspace state via AG-UI STATE_DELTA + attach timeline details in one call
        return ToolResult.okWithState("Added " + sku + " to cart.", "storefront", Map.of("cart", cart))
                .withDetails(Map.of("action", "cart_updated", "sku", sku, "itemCount", cart.itemCount()));
    }

    @Tool(name = "present_products", description = "Render verified product cards and end the turn.",
          mode = ToolExecutionMode.PARALLEL_SAFE, readOnly = true, endsTurnOnSuccess = true)
    public ToolResult presentProducts(ToolContext ctx, @ToolParam(name = "skus") List<String> skus) {
        // Model picks lightweight IDs; server verifies provenance & enriches canonical UI facts
        List<ProductCard> cards = catalogService.verifyAndEnrich(ctx.sessionId(), skus);
        // Pure presentation batch persists ToolMessage and closes END_TURN — zero extra LLM round-trip!
        return ToolResult.okWithDetails("Presented " + cards.size() + " product cards.",
                Map.of("kind", "product_cards", "cards", cards));
    }
}

try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
     McpToolkit mcp = McpToolkit.fromJsonFile(Path.of("mcp.json"));
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY"))))
             .model(ModelSpec.custom("gpt-4.1", 1_047_576, 32_768))
             .sessionStore(store)
             .eagerToolExecution(true)           // Dispatch PARALLEL_SAFE + ALLOW tools mid-stream
             .toolsFrom(new CommerceTools())     // Your domain & presentation @Tool methods
             .tools(mcp.tools())                 // External MCP tools
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("present_products", "mcp__catalog__*")
                     .requireApproval("add_to_cart", "place_order")
                     .build())
             .build()) {

    AgentSession session = runtime.openSession("shop-1042", Principal.of("buyer-42", "huskygear"));
    RunResult result = session.prompt("Find waterproof trail shoes under $160 and show the top 3.");
    System.out.println(result.stopReason()); // END_TURN — saved a full LLM round-trip
}
```

Need isolated file/command execution, multi-tenant BYOK overrides, or multi-pod clustering? Compose them cleanly without touching your core logic:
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
| **Core (`core/`)** | **`openhusky-core`** | `core/openhusky-core` | Pure agent runtime microkernel: virtual-thread `AgentLoop`, eager parallel & zero-round-trip presentation tools (`endsTurnOnSuccess`), dual-queue `steer`/`followUp`, typed interceptors, fail-closed `PermissionPolicy` & HITL approval, multi-tenant `SessionAccessPolicy`, runtime-level `eventListener`, typed `promptStructured` output, declarative `@Tool` scanning, context compaction, and `SubagentTool`. | [README](core/openhusky-core/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-mcp`** | `protocols/openhusky-mcp` | MCP (`2025-11-25`) client over Stdio and Streamable HTTP (SSE, sessions, OAuth 2.1 PKCE, progress & cancellation) bridging external MCP servers into `AgentTool`. | [README](protocols/openhusky-mcp/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-agui`** | `protocols/openhusky-agui` | AG-UI v1.0 streaming protocol adapter (SSE codec, `TOOL_CALL_RESULT` `metadata.toolName` + `metadata.details`, RFC 6902 state deltas, interactive & suspended HITL approvals, resumable `EventStreamLog` streams, HTTP `AgUiHttpPrincipalResolver` auth SPI, configurable heartbeats & disconnect policy). | [README](protocols/openhusky-agui/README.md) |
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
- [RFC-010.1: Sandbox Tool Parity & `SubagentTool` Hardening](docs/rfc/010.1-sandbox-tools-hardening.md)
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
