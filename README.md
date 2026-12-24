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
   - OpenHusky isolates the runtime into a zero-framework **Java 17+** microkernel (auto-enabling native **JDK 21+ Virtual Threads**; **zero Spring, zero Reactor, zero Netty, zero JPA** across all core, protocol, sandbox, cluster, eval, flow, and devui modules, enforced by **15 ArchUnit suites**), while shipping a thin `openhusky-spring-boot-starter` with multi-model/Fallback routing, multi-agent registries, standalone JDBC, MCP, Skills, Micrometer, and DevUI auto-configuration that embeds straight into existing Spring Boot services, transactions, and AOP proxies.
   - **Dynamic Tooling & Zero-Dep Schema DX**: Per-step `ToolProvider`, deeply frozen first-class `ToolContext.state()`, typed `ToolContextKey<T>`, zero-dependency Bean Validation / Swagger / `sealed interface` JSON Schema generation, and pre-compiled argument validation — paired with pure-JDK cloud gateways (`RequestAuth` SPI for rotating Entra ID / GCP ADC / HMAC auth, **Azure OpenAI**, **Vertex AI Gemini**, **Volcengine Ark**), multimodal `DocumentBlock` (PDF/Docs), `ServerTool` pass-through, and externalized `ModelCatalog` JSON.
2. **Built for High-Concurrency Consumer & E-Commerce Latency**
   - **Parallel + Eager Tool Execution (`eagerToolExecution(true)`)**: Dispatches `PARALLEL_SAFE` + `ALLOW` tools mid-stream the instant each `ToolCallEnd` arrives, trimming critical-path tail latency.
   - **Zero-Extra-Round-Trip Presentation Tools (`endsTurnOnSuccess()`) + Dual-Track UI**: First-class support for *"UI Components as Typed Tools"* (product cards, comparison tables, contextual next-action chips). The model passes lightweight decision IDs; your server validates provenance and enriches canonical facts into `ToolResult.details` (streamed via AG-UI `TOOL_CALL_RESULT` with `metadata.toolName` + `metadata.details`, kept out of LLM tokens, and restored in-place on reload via `MESSAGES_SNAPSHOT`), while workspace state (cart, filters, checkout drawer) syncs via `STATE_SNAPSHOT` / RFC 6902 `STATE_DELTA`. A single tool can return LLM `content` + `stateDelta` + UI `details` simultaneously — and pure presentation batches with `endsTurnOnSuccess() == true` persist `ToolMessage` and close the turn cleanly (`END_TURN`), **saving an entire LLM round-trip**.
   - **Prompt Caching + Progressive Skills (`agentskills.io`)**: Native cache accounting and progressive skill disclosure keep system prompts lean and TTFT fast.
3. **Stateless Multi-Pod Cluster & Strict Cancel / Recovery Boundaries**
   - **Pure-JDBC Cluster (`openhusky-session-jdbc` + `openhusky-cluster-jdbc`)**: Deploy statelessly on Kubernetes over PostgreSQL or MySQL (or any enterprise DB via the `ServiceLoader`-extensible `SqlDialect` SPI and dedicated PG/MySQL Flyway migrations) with **zero extra middleware**. Monotonic **Fencing leases** prevent zombie/split-brain pods from overwriting session state after failover, with durable cross-pod `steer()`, `followUp()`, `abort()`, and `JdbcArtifactStore` / `JdbcMemoryStore` offload.
   - **Deterministic Cancel, Guardrails & Tenant Quotas**: Request-scoped cascading `AbortSignal`, **3-stage `CancelTiming`** (*cancel accepted → output stopped → cleanup completed*), non-bypassable `InputGuardrail` (`BLOCKING` & `PARALLEL_TRIPWIRE`), real-time `OutputStreamGuardrail`, cross-run `QuotaPolicy` (returning HTTP `429` with `Retry-After`), safe pre-stream retries, and `SIGTERM` graceful draining.
   - **Fail-Closed Auth & Zero-Secret Cross-Pod Suspended HITL (`ApprovalMode.SUSPEND`)**: Tool execution defaults to deny. High-risk mutations (orders, refunds, price or code edits) suspend durably with zero secrets persisted, release virtual threads and leases immediately, support modified-argument approval, and resume hours later on any pod — paired with **resumable `Last-Event-ID` AG-UI SSE streams** for seamless mobile/web reconnection.
4. **Multi-Agent Orchestration, Context Facts & Full Open Protocol Stack**
   - Event-sourced, append-only **tree sessions** (`fork`, `rewindTo`, tool-pair sanitization, cut-point-safe compaction) paired with multi-Pod `ArtifactStore`, cross-session `MemoryStore` (`MemoryToolkit` + `AsyncMemoryIngestionListener`), and `KnowledgeRetriever` + structured `Citation`s keep full audit/replay history decoupled from bounded model prompts.
   - **3 Native Multi-Agent Patterns**: Same-session zero-re-narration **`Handoff`** (`AgentProfile` + zero-DDL `ProfileChangeEntry`), lightweight zero-dependency **`openhusky-flow`** deterministic orchestration (`Sequential`, `Parallel` with isolated child sessions, `Router`, `Loop`), plus `SubagentTool` (sync/async) and `PlanToolkit`.
   - Native open-protocol coverage: **AG-UI v1.0**, **A2A** (Client & Server), **Bidirectional MCP 2025-11-25** (multi-tenant Client with `McpResourceToolkit`, `serverInstructions()`, `McpPromptMapper` + pure-JDK Stateless-first **`dev.openhusky.mcp.server`** over Stdio & Streamable HTTP), **Agent Skills**, and **vendor-neutral L0–L4 Sandboxes** (in-memory, host jail, OS sandbox, Docker, plus L4 Remote Sandbox SPI & InstaBox Firecracker adapter).
5. **Production Observability, Eval Closed Loop & Embedded DevUI**
   - Separate latency accounting (TTFT, generation, approval wait, tool execution, cancel cleanup) + **OpenTelemetry GenAI 2025–2026** tracing & **13 low-cardinality OTel Metrics** (GenAI, Tool, HITL, Guardrail, Quota, Retry, and Handoff) + optional Spring Boot Micrometer bridge.
   - **`openhusky-eval` + `openhusky-devui`**: Redacted JSONL trajectory recording, **fail-closed offline replay** & chaos `FaultInjector`, structured JSON-Schema **`LlmJudgeGrader`** (rubric / equivalence / hallucination with majority voting), declarative `EvalSet` JSON, offline HTML A/B Diff reports, ATIF v1.2 / OpenAI RL JSONL export, and one-line embedded **`OpenHuskyDevUi.serve(runtime, 8089)`** with live AG-UI chat, HITL approval, session inspection, and 1-click cassette/`EvalSet` export.

### At a Glance: OpenHusky vs. General Java LLM SDKs

OpenHusky complements general LLM/RAG SDKs such as **Spring AI** and **LangChain4j** (you can wrap any existing `VectorStore` / `EmbeddingStore` as a `KnowledgeRetriever` or `PARALLEL_SAFE` `@Tool`):

| Capability | OpenHusky (`0.7.2`) | General Java LLM SDKs (Spring AI / LangChain4j) |
|---|---|---|
| **Core Focus** | **Production Agent Harness & Runtime** (durable loop, guardrails, quotas, multi-pod state, handoff/flow, protocols, replay/eval, DevUI) | Model clients, prompt templates, RAG & `VectorStore` / `EmbeddingStore` pipelines |
| **Framework Coupling** | **Zero** across core, protocol, sandbox, cluster, eval, flow & devui (**15 ArchUnit suites**) + thin multi-agent Spring Boot starter | Coupled to Spring or toolkit-specific abstractions |
| **Tooling, Safety & Latency** | Dynamic `ToolProvider`, `ToolContext.state()`, **eager mid-stream execution**, **`endsTurnOnSuccess()`** zero-round-trip UI tools, **sync/parallel/streaming Guardrails** & cross-run **`QuotaPolicy`** (`429`) | Sequential/blocking tool rounds; custom UI, guardrail & tenant quota wiring |
| **Multi-Agent, Memory & Cluster** | Same-session **`Handoff`**, **`openhusky-flow`**, `ArtifactStore`/`MemoryStore`/`KnowledgeRetriever`, pure-JDBC **Fencing leases** (`SqlDialect` SPI), zero-secret **`ApprovalMode.SUSPEND`** HITL, resumable `Last-Event-ID` SSE | Flat `ChatMemory`; multi-pod coordination, handoff & suspended HITL left to app code |
| **Protocols & Sandboxes** | Native **AG-UI v1.0**, **A2A**, **Bidirectional MCP 2025-11-25** (Client + Pure-JDK Server), **Agent Skills**, **L0–L4 Sandboxes**, pure-JDK **Azure / Vertex / Ark** (`RequestAuth`) | MCP & basic callbacks; AG-UI, A2A, Skills & multi-tier sandboxes require custom integration |
| **Metrics, Eval & DevUI** | **13 OTel GenAI/Runtime Metrics**, **`openhusky-eval`** (fail-closed replay, chaos, **`LlmJudgeGrader`**, `EvalSet`, HTML A/B Diff), and 1-line embedded **`openhusky-devui`** | External tooling required |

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

    subgraph Capabilities["Outer Ring — Capabilities, Hand, Extensions & Protocols"]
        MCP["openhusky-mcp<br/>MCP Client & Server"]
        Skills["openhusky-skills<br/>Skills & AGENTS.md"]
        Sandbox["openhusky-sandbox<br/>Sandbox (L0-L3 + L4 SPI)"]
        InstaBox["openhusky-sandbox-instabox<br/>L4 Remote Sandbox Extension"]
        AGUI["openhusky-agui<br/>AG-UI SSE"]
        A2A["openhusky-a2a<br/>A2A Client & Server"]
        OTel["openhusky-otel<br/>OTel GenAI Traces & Metrics"]
        Eval["openhusky-eval<br/>Replay, LLM-Judge & Eval"]
        Flow["openhusky-flow<br/>Deterministic Orchestration"]
        DevUI["openhusky-devui<br/>Embedded Dev Workbench"]
    end

    subgraph Kernel["Brain — Pure Microkernel"]
        Core["openhusky-core<br/>AgentLoop · Guardrails · Quotas · Handoff · Artifacts/Memory"]
    end

    subgraph Foundation["Foundation — Model Gateway, Storage & Cluster"]
        AI["openhusky-ai<br/>LLM Gateway & RequestAuth"]
        Session["openhusky-session<br/>Tree Session & SPI"]
        SQLite["openhusky-session-sqlite<br/>SQLite WAL + FTS5"]
        SessionJdbc["openhusky-session-jdbc<br/>JDBC SessionStore & SqlDialect"]
        ClusterJdbc["openhusky-cluster-jdbc<br/>Leases · ControlPlane · Artifacts/Memory"]
        ClusterRedis["openhusky-cluster-redis<br/>Event streams · Wakeups · Quotas"]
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
    Flow --> Core
    DevUI --> AGUI
    DevUI -. optional .-> Eval
    ClusterJdbc --> Core
    ClusterJdbc --> SessionJdbc
    ClusterRedis --> Core
    ClusterRedis -. optional .-> ClusterJdbc
    ClusterRedis -. optional .-> AGUI
    Core --> AI
    Core --> Session
    SQLite --> Session
    SessionJdbc --> Session
```

> **`openhusky-harness` is a coding agent harness workbench built on top of OpenHusky, not the boundary of the framework.** Every module below it is independently consumable via Maven Central.

---

## Quickstart

### 1. Add Maven Dependencies

Pick only the modules your agent needs (`dev.openhusky:0.7.2` on Maven Central; **JDK 17+** compatible, with native Virtual Threads automatically enabled on **JDK 21+**):

```xml
<!-- Core agent runtime (transitively brings openhusky-ai and openhusky-session) -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-core</artifactId>
    <version>0.7.2</version>
</dependency>

<!-- Optional: SQLite WAL + FTS5 persistence (or openhusky-session-jdbc + openhusky-cluster-jdbc for multi-pod K8s) -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-session-sqlite</artifactId>
    <version>0.7.2</version>
</dependency>

<!-- Optional: Add openhusky-otel, openhusky-sandbox, openhusky-sandbox-instabox, openhusky-mcp, openhusky-skills, openhusky-agui, openhusky-a2a, openhusky-eval, openhusky-flow, openhusky-devui, or openhusky-spring-boot-starter -->
```

> **Using Spring Boot 3.4+ or managing multiple OpenHusky modules?** Import `dev.openhusky:openhusky-bom:0.7.2` and add `dev.openhusky:openhusky-spring-boot-starter` for thin auto-configuration, multi-model/multi-agent registries, AOP-safe `@OpenHuskyTools` scanning, MCP/Skills/Micrometer/DevUI wiring, and fail-closed AG-UI / A2A Spring MVC streaming. See [integrations/openhusky-spring-boot-starter/README.md](integrations/openhusky-spring-boot-starter/README.md).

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

Need enterprise cloud auth, guardrails, multi-agent orchestration, embedded DevUI, or bidirectional MCP? Compose them cleanly without touching your core logic:
- **Dynamic Tooling & Schema DX (RFC-020)**: Attach per-step `ToolProvider`s (`.toolProvider(...)`), read deeply frozen `ToolContext.state()`, pass compile-time typed `ToolContextKey<T>` attributes, and rely on zero-dependency Bean Validation / Swagger / `sealed interface` JSON Schema generation with pre-compiled validation.
- **Cloud Gateways, `DocumentBlock` & `ServerTool` (RFC-021)**: Connect directly via pure-JDK `Providers.azureOpenAi(...)`, `Providers.vertexAiGemini(...)`, or `Providers.volcengineArk(...)` with rotating `RequestAuth` (`RequestAuth.bearer(...)` / custom signers), send PDFs/Docs via `ContentBlock.DocumentBlock`, pass native `ServerTool.webSearch()` / `codeExecution()` / `urlContext()`, and customize `ModelCatalog` via JSON.
- **Guardrails & Tenant Quotas (RFC-022)**: Enforce non-bypassable `InputGuardrail` (`BLOCKING` & `PARALLEL_TRIPWIRE`), real-time `OutputStreamGuardrail` (`RegexPiiGuardrail`, `KeywordBlocklistGuardrail`, `SlidingWindowBatchOutputGuardrail`), and cross-run `InMemoryTenantQuotaPolicy` / `QuotaPolicy` (HTTP `429` with `Retry-After`).
- **OTel Metrics, Spring Boot Multi-Agent & `SqlDialect` SPI (RFC-023)**: Emit 13 low-cardinality OTel GenAI/Tool/HITL/Guardrail/Quota/Handoff metrics (or Micrometer in Spring Boot), wire multiple models (`FallbackProvider`) & named `AgentRuntime`s via `openhusky-spring-boot-starter`, and plug custom DB dialects via `SqlDialect` `ServiceLoader` SPI + dedicated PostgreSQL/MySQL Flyway scripts.
- **Multi-Pod Artifacts, Long-Term Memory & Citations (RFC-024)**: Spill huge tool outputs safely across Pods via `OutputOffloadToolInterceptor.spillingTo(artifactStore, maxInlineChars)` + `ArtifactToolkit`, persist cross-session facts via `MemoryStore` / `MemoryToolkit` / `AsyncMemoryIngestionListener`, and attach structured `Citation`s via `KnowledgeRetriever` / `KnowledgeToolkit`.
- **Same-Session `Handoff`, `openhusky-flow` & `PlanToolkit` (RFC-025)**: Route specialists within a single session & SSE stream via `AgentProfile` (`transfer_to_<profileId>` + zero-DDL `ProfileChangeEntry`), compose deterministic workflows with `Flows.sequential` / `parallel` / `route` / `loop`, and track multi-step progress with `PlanToolkit`.
- **LLM-Judge Eval Loop & 1-Line Embedded DevUI (RFC-026)**: Grade runs with structured `LlmJudgeGrader`, execute declarative `EvalSet` JSON suites with offline HTML A/B Diff reports (`HtmlEvalReportRenderer`), and launch a zero-Node local workbench in one line: `OpenHuskyDevUi.serve(runtime, 8089)` (or `openhusky.devui.enabled=true` in Spring Boot).
- **Bidirectional MCP Client & Pure-JDK Server (RFC-027)**: Consume MCP resources (`McpResourceToolkit`), `serverInstructions()`, and prompts (`McpPromptMapper`) on the client side, or expose your `@Tool`s, `AgentRuntime`s, resources, and prompts via Stateless-first `McpServer` over `StdioMcpServerTransport` or `McpHttpServer` (zero Servlet / zero Spring).
- **BYOK Multi-Tenancy, Cluster, A2A & Sandboxes**: Compose per-run `RunOptions`, `ApprovalMode.SUSPEND` + `Last-Event-ID` resumable AG-UI SSE (`openhusky-session-jdbc` + `openhusky-cluster-jdbc`), `A2aToolkit` / `A2aTaskRunner`, and vendor-neutral L0–L4 `SandboxToolkit` (`LocalOsSandbox`, `DockerSandbox`, `openhusky-sandbox-instabox`).

> **Explore runnable `0.7.2` examples**: See [openhusky-examples/README.md](openhusky-examples/README.md) for **`EnterpriseAssistantExample`**, **`MultiAgentHandoffAndFlowExample`**, **`DevUiAndEvalLoopExample`**, and **`McpBidirectionalExample`** alongside the interactive Showcase web app!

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
| **Core (`core/`)** | **`openhusky-ai`** | `core/openhusky-ai` | Unified streaming LLM gateway (OpenAI Chat & Responses, Anthropic Messages, Google Gemini, pure-JDK Azure OpenAI / Vertex AI Gemini / Volcengine Ark, DeepSeek/Qwen/Zhipu/Mistral/Ollama/LiteLLM), dynamic `RequestAuth` SPI, `DocumentBlock`, `ServerTool`, externalized `ModelCatalog` JSON, retries, fallback, and cost/cache tracking. | [README](core/openhusky-ai/README.md) |
| **Core (`core/`)** | **`openhusky-session`** | `core/openhusky-session` | Append-only tree session model (`fork`, `rewind`, non-destructive compaction, `ProfileChangeEntry`, deeply frozen `StateSnapshotFreezer`, state patches) and `SessionStore` SPI with built-in In-Memory and JSONL stores. | [README](core/openhusky-session/README.md) |
| **Core (`core/`)** | **`openhusky-core`** | `core/openhusky-core` | Pure agent runtime microkernel: virtual-thread `AgentLoop`, dynamic `ToolProvider`, `ToolContext.state()` & `ToolContextKey<T>`, eager & zero-round-trip presentation tools, sync/parallel/streaming Guardrails, cross-run `QuotaPolicy`, same-session `Handoff` (`AgentProfile`), `ArtifactStore`/`MemoryStore`/`KnowledgeRetriever` + `Citation`, `PlanToolkit`, async `SubagentTool`, durable `ScheduleDispatcher`, fail-closed HITL, and zero-dep Schema DX. | [README](core/openhusky-core/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-mcp`** | `protocols/openhusky-mcp` | Bidirectional MCP (`2025-11-25`): multi-tenant Client (Stdio & Streamable HTTP, OAuth 2.1 PKCE, `McpResourceToolkit`, `serverInstructions()`, `McpPromptMapper`, live refresh) + pure-JDK Stateless-first `McpServer` (`dev.openhusky.mcp.server`, Stdio & Streamable HTTP, zero Servlet/Spring). | [README](protocols/openhusky-mcp/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-agui`** | `protocols/openhusky-agui` | AG-UI v1.0 streaming protocol adapter (SSE codec, `TOOL_CALL_RESULT` `metadata.toolName` + `metadata.details`, RFC 6902 state deltas, interactive & suspended HITL approvals, resumable `EventStreamLog` streams, HTTP `429` quota mapping, `AgUiHttpPrincipalResolver` auth SPI, heartbeats & disconnect policy). | [README](protocols/openhusky-agui/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-a2a`** | `protocols/openhusky-a2a` | Agent2Agent (A2A) Client & Server protocol adapter (`A2aToolkit` remote-agent tools, `A2aTaskRunner`, `A2aJdkHttpHandler`, JSON-RPC 2.0 + SSE, `input-required` ↔ HITL suspend/resume). | [README](protocols/openhusky-a2a/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-skills`** | `protocols/openhusky-skills` | Progressive skill discovery (`agentskills.io`) and `AGENTS.md` instruction loading with prompt-cache-friendly context composition. | [README](protocols/openhusky-skills/README.md) |
| **Protocols (`protocols/`)** | **`openhusky-otel`** | `protocols/openhusky-otel` | Optional OpenTelemetry GenAI 2025–2026 semantic-convention tracing (`invoke_agent`, `chat`, `execute_tool`, opt-in `ContentCaptureMode` / `parts[]` / trajectory `_ref`) + **13 low-cardinality OTel Metrics** (GenAI, Tool, HITL, Guardrail, Quota, Retry, Handoff) with virtual-thread propagation. | [README](protocols/openhusky-otel/README.md) |
| **Sandbox Core (`sandbox/`)** | **`openhusky-sandbox`** | `sandbox/openhusky-sandbox` | 100% vendor-neutral `AgentSandbox` execution plane (L0 In-Memory, L1 Host Jail, L2 OS Sandbox `bwrap`/Seatbelt, L3 Docker, L4 Remote SPI) and 6 sandboxed primitives (`read_file`, `write_file`, `edit_file`, `glob_files`, `grep_files`, `shell_exec`). | [README](sandbox/openhusky-sandbox/README.md) |
| **Sandbox Vendor Adapter (`sandbox/`)** | **`openhusky-sandbox-instabox`** | `sandbox/openhusky-sandbox-instabox` | Optional pure-JDK Tier L4 `RemoteSandboxProvider` / `RemoteAgentSandbox` adapter for InstaBox (SSE streaming `exec`, `409` auto-wake retry, activity leases, credential-free `SandboxHandle` cross-pod reattach). | [README](sandbox/openhusky-sandbox-instabox/README.md) |
| **Persistence & Cluster (`cluster/`)** | **`openhusky-session-sqlite`** | `cluster/openhusky-session-sqlite` | Optional single-node `SessionStore` implementation backed by SQLite WAL + FTS5 full-text search. | [README](cluster/openhusky-session-sqlite/README.md) |
| **Persistence & Cluster (`cluster/`)** | **`openhusky-session-jdbc`** | `cluster/openhusky-session-jdbc` | Pure-JDBC `SessionStore` for PostgreSQL/MySQL/H2 + `ServiceLoader`-extensible `SqlDialect` SPI, row-level `FOR UPDATE` CAS, fencing epochs, and dialect-specific Flyway/Liquibase SQL migrations. | [README](cluster/openhusky-session-jdbc/README.md) |
| **Persistence & Cluster (`cluster/`)** | **`openhusky-cluster-jdbc`** | `cluster/openhusky-cluster-jdbc` | Pure-JDBC `SessionLeaseManager`, durable `RunControlPlane`, resumable `EventStreamLog`, `JdbcA2aTaskStore`, wakeup stores (`JdbcBackgroundTaskStore` / `JdbcScheduleStore`), and `JdbcArtifactStore` / `JdbcMemoryStore` for stateless multi-pod Kubernetes. | [README](cluster/openhusky-cluster-jdbc/README.md) |
| **Persistence & Cluster (`cluster/`)** | **`openhusky-cluster-redis`** | `cluster/openhusky-cluster-redis` | Optional JDBC cluster acceleration with Redis Streams replay, Pub/Sub notifications and shared tenant quotas. Disabled by default. Unreleased. | [README](cluster/openhusky-cluster-redis/README.md) |
| **Extensions (`extensions/`)** | **`openhusky-eval`** | `extensions/openhusky-eval` | Pure-JDK lossless trajectory recording, fail-closed tool & streaming LLM replay (`ReplayToolProvider`), chaos `FaultInjector`, structured **`LlmJudgeGrader`**, declarative `EvalSet` JSON, `EvalSetDiff` CI gating, offline `HtmlEvalReportRenderer`, ATIF v1.2 / OpenAI RL export, and `pass@k` / `pass^k`. | [README](extensions/openhusky-eval/README.md) |
| **Extensions (`extensions/`)** | **`openhusky-flow`** | `extensions/openhusky-flow` | Pure-JDK zero-dependency deterministic orchestration (`Flows.sequential`, `Flows.parallel` with isolated child sessions, `Flows.route`, `Flows.loop` / `whileLoop`, `Flows.agent`, `Flows.step`, `FlowContext`, `FlowObserver`). | [README](extensions/openhusky-flow/README.md) |
| **Extensions (`extensions/`)** | **`openhusky-devui`** | `extensions/openhusky-devui` | Publishable zero-Node embedded developer workbench (`OpenHuskyDevUi.serve(runtime, 8089)`): multi-agent switcher, live AG-UI SSE chat, interactive HITL approve/modify/reject, session/state/tool inspector, and optional 1-click Cassette & `EvalSet` export. | [README](extensions/openhusky-devui/README.md) |
| **Integrations (`integrations/`)** | **`openhusky-spring-boot-starter`** | `integrations/openhusky-spring-boot-starter` | Thin Spring Boot 3.4+ auto-configuration: multi-model/Fallback & multi-agent registries, `@OpenHuskyTools` AOP-aware scanner, `AgentRuntimeCustomizer`, standalone JDBC/SQLite/Cluster/Artifacts/Memory, MCP/Skills/OTel/Micrometer/DevUI/AG-UI/A2A auto-configuration, and `SmartLifecycle` graceful shutdown. | [README](integrations/openhusky-spring-boot-starter/README.md) |
| **BOM & Apps (top-level)** | **`openhusky-bom`** | `openhusky-bom` | Maven Bill of Materials managing compatible versions across all **19 publishable artifacts** (18 libraries + BOM, **22 reactor modules** total). | [POM](openhusky-bom/pom.xml) |
| **BOM & Apps (top-level)** | **`openhusky-harness`** | `openhusky-harness` | First-party coding agent harness workbench (JDK HTTP daemon + React UI) demonstrating multi-session streaming, approvals, diff viewing, session trees, skills, and MCP management (not published to Maven Central). | [README](openhusky-harness/README.md) |
| **BOM & Apps (top-level)** | **`openhusky-examples`** | `openhusky-examples` | Unified interactive web showcase (**HuskyGear E-Commerce Copilot** + **Multi-Tenant Enterprise Support Desk**) plus runnable `0.7.2` CLI examples (`EnterpriseAssistantExample`, `MultiAgentHandoffAndFlowExample`, `DevUiAndEvalLoopExample`, `McpBidirectionalExample`; not published to Maven Central). | [README](openhusky-examples/README.md) |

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
- [RFC-018: Non-Destructive Step-Boundary `Command.Inject` & Unified Async Subagents](docs/rfc/018-async-subagents-and-durable-wakeup.md)
- [RFC-019: Durable Scheduled Wakeup & Bounded Recurrence](docs/rfc/019-durable-scheduled-wakeup.md)
- [RFC-020: Dynamic Tooling (`ToolProvider`), First-Class `ToolContext.state()`, Zero-Dependency Schema DX & Multi-Tenant MCP](docs/rfc/020-dynamic-tooling-dx-and-multitenant-mcp.md)
- [RFC-021: Enterprise Cloud Model Gateways, Dynamic `RequestAuth`, Multimodal `DocumentBlock`, Server Tools & Externalized `ModelCatalog`](docs/rfc/021-cloud-gateway-multimodal-and-catalog.md)
- [RFC-022: Content Safety Guardrails (Sync / Parallel Tripwire / Real-Time Streaming) & Cross-Run Tenant Quotas](docs/rfc/022-guardrails-and-tenant-quotas.md)
- [RFC-023: Low-Cardinality OTel Metrics, Multi-Model / Multi-Agent Spring Boot Starter & Extensible `SqlDialect` SPI](docs/rfc/023-otel-metrics-spring-multiagent-and-sql-dialect.md)
- [RFC-024: `ArtifactStore` (Multi-Pod Offload), Minimal Long-Term `MemoryStore`, and Standardized `KnowledgeRetriever` & Citations](docs/rfc/024-artifacts-memory-and-knowledge-citation.md)
- [RFC-025: Same-Session `Handoff` (`AgentProfile`), Lightweight Deterministic Orchestration (`openhusky-flow`), and `PlanToolkit`](docs/rfc/025-handoff-flow-and-plan-toolkit.md)
- [RFC-026: Eval LLM-Judge Closed Loop & Publishable Generic Embedded DevUI (`openhusky-devui`)](docs/rfc/026-eval-llm-judge-and-embedded-devui.md)
- [RFC-027: Bidirectional MCP — Resources, Prompts & Pure-JDK Stateless-First MCP Server](docs/rfc/027-mcp-resources-prompts-and-pure-jdk-server.md)

---

## License

Licensed under the [MIT License](LICENSE).
