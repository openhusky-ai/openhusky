# `openhusky-examples` (OpenHusky `0.7.1`)

Runnable, 100% offline-tested reference agents and end-to-end walkthroughs built on `openhusky-core`, `openhusky-flow`, `openhusky-eval`, `openhusky-devui`, `openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, `openhusky-otel`, `openhusky-session`, and `openhusky-ai`.

## 1. Unified Interactive Showcase Web App

Launch both flagship web demos inside one pure-JDK virtual-thread portal (`http://localhost:8080`) with zero Spring, Netty, Reactor, or npm build step:

```bash
./mvnw -pl openhusky-examples exec:java
```

Optional flags (`--port=9090`, `--mock`, `--delay-ms=550`):

```bash
./mvnw -pl openhusky-examples exec:java -Dexec.args="--port=9090 --mock"
```

Set any of `OPENHUSKY_API_KEY`, `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `DEEPSEEK_API_KEY`, or `GEMINI_API_KEY` to switch automatically from **Offline Demo** mode to live LLM execution.

### Included Demos in [OpenHuskyShowcaseApp.java](src/main/java/dev/openhusky/examples/showcase/OpenHuskyShowcaseApp.java)

1. **HuskyGear Shop Copilot** (`/shop/api/*`, `/shop/agui/*`)
   - 10-SKU storefront synced live via AG-UI `STATE_DELTA` (`/storefront/cart`, `/storefront/highlightedSkus`, `/storefront/orders`)
   - `PARALLEL_SAFE` discovery (`search_catalog`, `get_product_reviews`, `check_inventory`) with `openhusky:tool_progress`
   - Mid-run steering (`POST /shop/agui/steer`) & cooperative abort (`POST /shop/agui/abort`)
   - Fail-closed HITL checkout approval (`place_order` → `POST /shop/agui/approve`)
   - Typed `ProductComparison` structured output (`POST /shop/api/compare`)

2. **Enterprise Support Desk** (`/support/api/*`, `/support/agui/*`)
   - Multi-tenant brand switcher (**NimbusCloud B2B SaaS** ↔ **TrailPeak Outdoor Retail**)
   - Shared `InMemorySessionStore` with `SessionAccessPolicy.TENANT_ISOLATED` + `AgUiHttpPrincipalResolver` (HTTP `401` / `403` enforcement)
   - Per-tenant `SkillRegistry` (`InMemorySkillSource` + `references/*.md` progressive disclosure)
   - Zero-framework cross-session `CustomerMemorySidecar` (`eventListener` + `systemPromptSupplier` + `@Tool`)
   - Typed `TicketTriage` structured output (`POST /support/api/triage`)
   - Live `openhusky-otel` trace waterfall (`SdkTracerProvider` + in-memory `SpanProcessor` filtered by `openhusky.tenant.id`)

---

## 2. Runnable CLI Reference Examples (Zero API Keys Required)

Every CLI example below uses a deterministic scripted offline `LlmProvider` so you can run and debug it immediately with zero external dependencies or credentials.

### 2.1 E-Commerce Shopping Guide Agent
**File**: [EcommerceGuideExample.java](src/main/java/dev/openhusky/examples/ecommerce/EcommerceGuideExample.java)
- Parallel-safe product search (`search_products`) with live `ToolCallProgress`
- Shopping cart state synchronization (`add_to_cart` → `AgentEvent.StateDelta`)
- Fail-closed `PermissionPolicy` with Human-in-the-Loop confirmation (`create_order` → `ApprovalRequested` / `ApprovalResolved`)
- Typed waterfall `ToolInterceptor` hook

```bash
./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.ecommerce.EcommerceGuideExample
```

### 2.2 Enterprise Operations Assistant (`0.7.1`: RFC-020, RFC-022, RFC-024, RFC-025)
**File**: [EnterpriseAssistantExample.java](src/main/java/dev/openhusky/examples/enterprise/EnterpriseAssistantExample.java)
- Dynamic `ToolProvider` + `ToolContext.state(...)` + compile-time type-safe `ToolContextKey<T>`
- Kernel guardrails: `RegexPiiGuardrail` (`InputGuardrail` input PII redaction) & `KeywordBlocklistGuardrail` (`OutputStreamGuardrail` split-chunk streaming masking)
- Cross-run tenant governance via `InMemoryTenantQuotaPolicy` (`QuotaPolicy`)
- `InMemoryArtifactStore` + `OutputOffloadToolInterceptor.spillingTo(...)` + `ArtifactToolkit` (`read_artifact` paginated slices)
- Long-term scoped memory via `InMemoryMemoryStore` + `MemoryToolkit` (`memory_remember`, `memory_recall`)
- Tenant-aware RAG via `KnowledgeRetriever` + `KnowledgeToolkit` emitting structured `Citation`s in `ToolResult.details`
- Structured task planning via `PlanToolkit` (`update_plan` → `StatePatchEntry("plan")`)

```bash
./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.enterprise.EnterpriseAssistantExample
```

### 2.3 Multi-Agent Handoffs & Deterministic Flow (`0.7.1`: RFC-025)
**File**: [MultiAgentHandoffAndFlowExample.java](src/main/java/dev/openhusky/examples/multiagent/MultiAgentHandoffAndFlowExample.java)
- **Part 1 — Same-Session Handoffs**: `AgentProfile` personas (`triage` → `billing` / `technical`) transferring control within one turn with zero user re-narration, emitting `AgentEvent.AgentHandoff`, persisting `SessionEntry.ProfileChangeEntry`, and swapping tool catalogs & prompts
- **Part 2 — Deterministic Flow Orchestration (`openhusky-flow`)**: Composes `Flows.sequential`, `Flows.parallel` (isolated derived child sessions + `outputKey` blackboard join), `Flows.route`, `Flows.loop` (`maxIterations`), `Flows.step`, and `FlowObserver`

```bash
./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.multiagent.MultiAgentHandoffAndFlowExample
```

### 2.4 Embedded DevUI & Continuous Eval Loop (`0.7.1`: RFC-026)
**File**: [DevUiAndEvalLoopExample.java](src/main/java/dev/openhusky/examples/evaldevui/DevUiAndEvalLoopExample.java)
- **Part 1 — Embedded DevUI**: Launches `OpenHuskyDevUi.serve(runtime, 0)` on `127.0.0.1`, runs a live session, inspects `GET /api/meta` and `GET /api/agents/default/sessions/{id}` (Trace Waterfall, State Diff, Plan), and exports a regression `EvalSet` via `GET .../export/evalset`
- **Part 2 — Eval & A/B Diff**: Runs a declarative `EvalSet` via `EvalSetRunner` with fast-fail deterministic checks chained with 3-vote `LlmJudgeGrader` rubric grading, computes `EvalSetDiff` between Baseline and Candidate reports, and renders a self-contained offline HTML diff via `HtmlEvalReportRenderer.renderDiff(...)`

```bash
./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.evaldevui.DevUiAndEvalLoopExample
```

### 2.5 Bidirectional Pure-JDK MCP Server & Client (`0.7.1`: RFC-027)
**File**: [McpBidirectionalExample.java](src/main/java/dev/openhusky/examples/mcp/McpBidirectionalExample.java)
- **Server Side**: Pure-JDK Stateless `McpServer` hosted on `McpHttpServer` (`127.0.0.1:0`) exposing `@Tool` beans (`toolsFrom`), an embedded `AgentRuntime` (`agentTool`), a static `McpServerResource`, an RFC 6570 `McpServerResourceTemplate`, and an `McpServerPrompt` under `PermissionPolicy.allowAll()`
- **Client Side**: Connects `McpClient` + `StreamableHttpMcpTransport` (`STATELESS`) + `McpToolkit` + `McpResourceToolkit` + `McpPromptMapper`, demonstrating `serverInstructions()`, `tools/call` with live `ProgressNotification`s, `mcp__list_resources` / `mcp__read_resource`, and `McpPromptMapper.toMessages(...)`

```bash
./mvnw -pl openhusky-examples exec:java -Dexec.mainClass=dev.openhusky.examples.mcp.McpBidirectionalExample
```

---

## 3. Run All Offline Tests

```bash
./mvnw -B -ntp -pl openhusky-examples -am test
```
