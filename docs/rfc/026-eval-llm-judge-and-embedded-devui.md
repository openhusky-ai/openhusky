# RFC-026: Eval LLM-Judge Closed Loop & Publishable Generic Embedded DevUI (`extensions/openhusky-devui`)

- **Status**: Implemented (Accepted on `0.6.1-SNAPSHOT`)
- **Target Version**: `0.8.0` (developing on `0.6.1-SNAPSHOT`, Wave 2 / P1)
- **Affected Modules**:
  - `extensions/openhusky-eval` (**0 new third-party dependencies**):
    - `TrajectoryGrader` (detail-preserving `and(...)` refinement + `all(...)` fast-fail combinator)
    - `LlmJudgeGrader` (structured `ResponseFormat.JsonSchema` evaluation, presets `rubric` / `responseEquivalence` / `hallucinationCheck`, odd-count majority voting, prompt-injection delimiters, Fail-Closed parsing)
    - Declarative `EvalSet` JSON suite (`EvalSet`, `EvalSetCase`, `EvalTurn`, `EvalExpectation`, `ReplayMode`, `EvalSetLoader`, `EvalSetRunner`, `EvalSetReport`, `EvalSetCaseReport`, `EvalSetDiff`)
    - `HtmlEvalReportRenderer` (100% offline, zero-CDN, XSS-safe single-run HTML dashboard & Baseline vs Candidate A/B Diff report)
    - `EvalArchitectureGuardrailTest` (add `"dev.openhusky.devui.."` to forbidden sibling packages)
  - `extensions/openhusky-devui` (**NEW** published Maven module `dev.openhusky:openhusky-devui`, pure JDK 17+, **0 new third-party dependencies**):
    - Registered in root `pom.xml` (21 reactor modules total; `<dependencyManagement>`) and `openhusky-bom/pom.xml` (18 published artifacts total, including BOM)
    - Compile dependencies: **strictly** `dev.openhusky:openhusky-core` + `dev.openhusky:openhusky-agui` (+ `<optional>true</optional>` `dev.openhusky:openhusky-eval` for one-click EvalSet/Cassette export)
    - Standalone Java API: `OpenHuskyDevUi` (one-line `OpenHuskyDevUi.serve(runtime, 8089)` + multi-agent builder, `127.0.0.1` Fail-Closed default), `DevUiJdkHttpServer` (`com.sun.net.httpserver`), `DevUiStaticAssets`
    - Transport-agnostic core: `DevUiApiService`, `DevUiSessionInspector` (Trace Waterfall Gantt, Step-by-Step `StatePatchEntry` JSON Diff, Context/Compaction & Branch Tree Inspector, Active `AgentProfile`/Handoff Timeline, Pending HITL Approval Inspector), `DevUiEvalExportBridge` (optional class-presence bridge to `openhusky-eval`)
    - Self-contained offline Web UI under `src/main/resources/META-INF/openhusky/devui/` (zero-CDN, zero-Node/pnpm-build vanilla ES modules + CSS)
    - `DevUiArchitectureGuardrailTest` (enforcing zero Spring / Servlet / Reactor / Netty / JDBC / Harness / Sandbox / sibling leakage)
  - `integrations/openhusky-spring-boot-starter`:
    - `<optional>true</optional>` dependency on `dev.openhusky:openhusky-devui`
    - `OpenHuskyProperties.DevUi` (pure JDK, zero optional imports; `openhusky.devui.enabled=false` Fail-Closed default)
    - `SpringDevUiPrincipalResolver` (optional SPI, falls back to `SpringAgUiPrincipalResolver`)
    - `OpenHuskyDevUiMvcAutoConfiguration` + `OpenHuskyDevUiMvcController` (mounted at `openhusky.devui.path=/openhusky-ui`, reusing `OpenHuskyAgentRegistry`, `OpenHuskyAgUiRunnerRegistry`, and `SpringMvcSseBridge`, with loopback + auth Fail-Closed guards)
    - `SpringStarterArchitectureGuardrailTest` updated to allow `dev.openhusky.devui..` only in optional MVC auto-configuration while keeping `OpenHuskyProperties` 100% pure and `openhusky-harness` / `openhusky-sandbox` / `openhusky-eval` / `openhusky-flow` strictly forbidden
  - `extensions/openhusky-flow` (`FlowArchitectureGuardrailTest`: add `"dev.openhusky.devui.."` to forbidden sibling packages)
  - `AGENTS.md` (update architecture dependency diagram and module invariant list for `extensions/openhusky-devui`)
- **Hard Invariants (Enforced by ArchUnit & CI)**:
  1. **Zero new third-party Maven dependencies across the entire repository**: `extensions/openhusky-eval` and `extensions/openhusky-devui` add **0** external jars (`jackson-databind`, `slf4j-api`, and JDK built-in `HttpServer`/`HttpClient` are already present).
  2. **100% Offline Pure-JDK `./mvnw verify` / `./mvnw test`**: Default Maven build and test MUST NEVER invoke Node, pnpm, npm, or external networks, and MUST pass identically on **JDK 17** and **JDK 21**.
  3. **Strict Module Isolation**: `extensions/openhusky-devui` MUST NEVER depend on `openhusky-harness`, `openhusky-sandbox`, `openhusky-session-sqlite`, `openhusky-session-jdbc`, `openhusky-cluster-jdbc`, `openhusky-otel`, `openhusky-mcp`, `openhusky-a2a`, `openhusky-skills`, `openhusky-flow`, Spring, Jakarta/Javax Servlet, Reactor, Netty, JPA, or JDBC.
  4. **Fail-Closed Security Everywhere**:
     - Standalone `OpenHuskyDevUi` binds `127.0.0.1` by default and refuses non-loopback bind unless explicitly authorized.
     - Spring Boot `openhusky.devui.enabled` defaults to `false`; `allow-remote` defaults to `false` (rejecting non-loopback and proxy-forwarded requests with `403 Forbidden`); remote access without authentication fails closed at startup unless explicitly overridden.
     - `LlmJudgeGrader` fails closed (`passed = false, score = 0.0`) on malformed JSON, out-of-range scores, or judge provider errors — never silently passing.
     - `EvalSetRunner` with `cassettePath` clears live `ToolProvider`s and attaches `ReplayToolInterceptor` so real side-effecting tools are NEVER invoked during replay.
  5. **JDK 17 Baseline + Automatic JDK 21+ Virtual Threads**: All concurrency routes strictly through `HuskyExecutors` + `ReentrantLock` (zero `synchronized` across blocking I/O; zero direct JDK 18–21+ APIs).
  6. **100% Backward Compatibility**: All existing `extensions/openhusky-eval` public types (`TrajectoryGrader`, `GradeResult`, `EvalCase`, `EvalRunner`, `EvalSuiteReport`, `EvalCaseReport`, `TrialResult`, `TrajectoryCassette`, `SessionTrajectoryImporter`, `TrajectoryCodec`, `ReplayToolProvider`, `ReplayToolInterceptor`), `openhusky-harness`, and `openhusky-spring-boot-starter` apps remain 100% source- and binary-compatible.

---

## 1. Motivation & Problem Statement

OpenHusky `0.5.0–0.6.1-SNAPSHOT` already delivers production-grade runtime primitives: lossless trajectory recording & fail-closed offline replay (`extensions/openhusky-eval`, RFC-017), dynamic tools & `ToolContext.state()` (RFC-020), guardrails & quotas (RFC-022), OTel GenAI Metrics & multi-agent Spring Boot auto-configuration (RFC-023), `ArtifactStore` / `MemoryStore` / `KnowledgeRetriever` + `Citation` (RFC-024), and same-session `Handoff` (`AgentProfile`) + `PlanToolkit` + `openhusky-flow` (RFC-025).

Yet two high-leverage Developer Experience (DX) and Quality Assurance gaps remain compared to Google ADK (`adk web` + `EvalSet`) and AgentScope Studio:

1. **Evaluation Closed Loop Stops Short of Semantic Grading, Declarative Regression Suites, and A/B Diff Reporting**:
   - `extensions/openhusky-eval` currently provides deterministic `TrajectoryAssertions` and programmatic `EvalCase` / `EvalRunner` (`pass@k`, `pass^k`), but lacks:
     - **`LlmJudgeGrader`**: Many production agent tasks (summarization, customer support tone, RAG faithfulness / hallucination checks against retrieved tool outputs) cannot be graded by exact string equality alone. Teams need structured JSON-Schema LLM-as-a-Judge presets with odd majority voting that chain **after** cheap deterministic graders so token cost stays bounded.
     - **Declarative `EvalSet` JSON**: QA engineers and PMs cannot author or version-control regression cases in JSON (multi-turn prompts, expected/forbidden tools, substring/regex rules, rubrics, reference answers, and offline cassette paths) without writing boilerplate Java test harnesses.
     - **Offline HTML & A/B Diff Reports**: When upgrading a model (e.g., `gpt-4.1` → `claude-sonnet-4`) or changing a system prompt, engineers need a single self-contained offline HTML artifact showing **Regressions** (`PASS → FAIL`), **Improvements** (`FAIL → PASS`), latency p50/p95 deltas, token deltas, and side-by-side tool-call / grader diffs — publishable directly as a CI artifact with zero external SaaS or CDN dependencies.

2. **No Publishable, Attach-Anywhere Generic DevUI for Business Agents**:
   - `openhusky-harness` is intentionally an **unpublished** (`skipPublishing=true`), Coding-Agent-specific workbench tightly coupled to `openhusky-sandbox`, `openhusky-session-sqlite`, `openhusky-mcp`, and `openhusky-skills`.
   - Application developers building custom business agents (e.g., Customer Support, Finance Ops, Multi-Agent Triage with RFC-025 `Handoff` and RFC-024 `Citation`s, or Spring Boot services backed by PostgreSQL/InMemory `SessionStore`) have **no one-line embedded visual debugger** (`OpenHuskyDevUi.serve(runtime, 8089)` or optional `/openhusky-ui` in Spring Boot) to:
     - Chat live over AG-UI SSE with Citation cards, Plan progress checklists, Handoff badges, and interactive HITL Approve/Edit-Arguments/Reject dialogs;
     - Inspect a **Trace Waterfall Gantt** (TTFT, generation, tool execution, handoffs, compactions) derived directly from `SessionEntry`s with **zero OpenTelemetry collector setup**;
     - Step through **every `StatePatchEntry` JSON Diff** (`before` vs `after`) and inspect **Context/Compaction windows & Fork/Rewind branch trees**;
     - **Close the Dev → Eval loop in one click**: turn any interesting or failing interactive DevUI session directly into a downloadable `EvalSet` JSON case or lossless `TrajectoryCassette` JSONL file for CI regression gating!

### Architectural Restraint (Explicitly Out of Scope)

Consistent with `docs/roadmap.md` and `AGENTS.md`:
- **No external Eval SaaS backend, database, or dashboard server** inside `openhusky-eval` (reports are portable JSON + single-file offline HTML).
- **No Node/pnpm/Vite execution during Maven builds/tests** (`./mvnw verify` stays 100% pure JDK).
- **No Coding-Workbench features** (filesystem browser, terminal/sandbox, MCP OAuth UI, SQLite dependency) inside `extensions/openhusky-devui` — those belong strictly to `openhusky-harness`.
- **No production auth framework re-invention** inside `openhusky-devui` — authentication delegates cleanly to `AgUiHttpPrincipalResolver` (standalone) or `SpringDevUiPrincipalResolver` / `SpringAgUiPrincipalResolver` (Spring Boot), with Fail-Closed loopback defaults.

---

## 2. High-Level Architecture Overview

```text
┌─────────────────────────────────────────────────────────────────────────────────────────────────┐
│ PART I: extensions/openhusky-eval (0 New Dependencies, Pure JDK 17+)                            │
│                                                                                                 │
│  [1. Composable Semantic Grading]                                                               │
│    TrajectoryGrader (existing SPI)                                                              │
│      ├── .and(next) [refined: preserves merged stage details, fast-fail short-circuit]          │
│      ├── .all(graders...) [convenience fast-fail chain]                                         │
│      └── LlmJudgeGrader implements TrajectoryGrader                                             │
│            ├─ Uses LlmClient + ModelSpec + ResponseFormat.JsonSchema (strict)                   │
│            ├─ Presets: .rubric(...) / .responseEquivalence(...) / .hallucinationCheck(...)      │
│            ├─ Odd majority voting (1, 3, 5...) via HuskyExecutors, median score, Fail-Closed    │
│            └─ XML data delimiters (prompt-injection guard) + separate judge token accounting    │
│                                                                                                 │
│  [2. Declarative EvalSet JSON & Runner]                                                         │
│    EvalSet / EvalSetCase / EvalTurn / EvalExpectation / ReplayMode                              │
│      ├─ EvalSetLoader.fromJson / fromPath / fromResource / toJson / writeToPath                 │
│      └─ EvalSetRunner (runtime or factory -> toBuilder() + InMemorySessionStore + Recorder      │
│            + optional Fail-Closed ReplayToolInterceptor / ReplayToolProvider / ReplayLlmProvider│
│            + fast-fail deterministic.and(llmJudge) -> EvalRunner pass@k / pass^k)               │
│            └─► EvalSetReport (JSON-serializable: toJson / fromJson / writeToPath / readFromPath)│
│                                                                                                 │
│  [3. Offline HTML & A/B Diff Reporting]                                                         │
│    EvalSetDiff.compute(baseline, candidate) -> Regressions / Improvements / Unchanged / Deltas  │
│    HtmlEvalReportRenderer.render(report) & renderDiff(baseline, candidate)                      │
│      └─ Single-file offline HTML (inline CSS/JS, 0 CDNs, strict XSS & JSON-script escaping)     │
└──────────────────────────────────────────────┬──────────────────────────────────────────────────┘
                                               │ <optional>true</optional> (class-presence bridge)
┌──────────────────────────────────────────────▼──────────────────────────────────────────────────┐
│ PART II: extensions/openhusky-devui (NEW Published Module, Pure JDK 17+, in BOM)                │
│ Compile Deps: ONLY openhusky-core + openhusky-agui (+ optional openhusky-eval)                  │
│                                                                                                 │
│  [Transport-Agnostic Core — dev.openhusky.devui]                                                │
│    DevUiApiService  ──►  DevUiSessionInspector (pure read-side projection from SessionStore)    │
│      │                     ├─ Trace Waterfall Gantt (zero OTel; uses MessageEntry metadata)     │
│      │                     ├─ Step-by-Step StatePatchEntry JSON Diff + Plan snapshot            │
│      │                     ├─ Context/Compaction Inspector + Full Branch Tree (Fork/Rewind)     │
│      │                     ├─ Active AgentProfile & Handoff Timeline (RFC-025)                  │
│      │                     └─ Pending HITL Approvals (BLOCKING broker + SUSPEND checkpoints)    │
│      ├──► DevUiEvalExportBridge (optional openhusky-eval -> EvalSet JSON & Cassette JSONL; 501) │
│      └──► DevUiStaticAssets (classpath:/META-INF/openhusky/devui/*, zero-CDN Vanilla ES UI)     │
│                                                                                                 │
│  [Standalone JDK Hosting — Zero Servlet / Zero Spring]                                          │
│    OpenHuskyDevUi.serve(runtime, 8089) / OpenHuskyDevUi.builder().agent(...)                    │
│      └─ DevUiJdkHttpServer (com.sun.net.httpserver + HuskyExecutors, binds 127.0.0.1 default)   │
│         mounts /api/* + /api/agents/{agent}/agui/* (SSE) + /* (static UI)                       │
└──────────────────────────────────────────────┬──────────────────────────────────────────────────┘
                                               │ <optional>true</optional>
┌──────────────────────────────────────────────▼──────────────────────────────────────────────────┐
│ PART III: integrations/openhusky-spring-boot-starter (Optional Fail-Closed Mount)               │
│   OpenHuskyProperties.DevUi (pure JDK, 0 optional imports):                                     │
│     openhusky.devui.enabled=false (DEFAULT FALSE!) · path=/openhusky-ui · allow-remote=false    │
│   OpenHuskyDevUiMvcAutoConfiguration (@ConditionalOnClass + @ConditionalOnProperty=true)        │
│   OpenHuskyDevUiMvcController (reuses OpenHuskyAgentRegistry, DevUiApiService,                  │
│     DevUiStaticAssets, SpringMvcSseBridge, SpringDevUiPrincipalResolver / loopback guard)       │
└─────────────────────────────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Codebase Verification & Existing Contract Alignment

Before specifying new APIs, every relevant existing contract across `extensions/openhusky-eval`, `core/openhusky-ai`, `core/openhusky-session`, `core/openhusky-core`, `protocols/openhusky-agui`, `openhusky-harness`, and `integrations/openhusky-spring-boot-starter` was audited:

| Module | Existing Symbol / Invariant Verified | Direct Design Consequence in RFC-026 |
| :--- | :--- | :--- |
| `extensions/openhusky-eval` | Existing grader SPI is **`TrajectoryGrader`** (`GradeResult grade(TrajectoryCassette)`), NOT `Grader`; `TrajectoryGrader.and(TrajectoryGrader)` already short-circuits when `!first.passed()`, but currently discards `details` maps. | `LlmJudgeGrader` MUST implement `TrajectoryGrader` directly. Enhance `TrajectoryGrader.and(...)` to preserve merged stage `details` while staying 100% backward compatible, and add `TrajectoryGrader.all(...)`. |
| `extensions/openhusky-eval` | Existing suite report types are `EvalCase`, `EvalRunner`, `EvalSuiteReport`, `EvalCaseReport`, `TrialResult`, `TrajectoryCassette`, `SessionTrajectoryImporter`, `TrajectoryCodec`, `ReplayLlmProvider`, `ReplayToolInterceptor`, `ReplayToolProvider`, `ExpectedToolCall`, `ToolMatchMode`. | Reuse `ExpectedToolCall`, `ToolMatchMode`, `EvalRunner`, `TrajectoryCodec`, `SessionTrajectoryImporter`, `ReplayToolInterceptor`, `ReplayToolProvider`, and `ReplayLlmProvider` directly — zero parallel re-implementations. |
| `core/openhusky-ai` | `LlmClient.complete(ChatRequest, AbortSignal)` and `ResponseFormat.JsonSchema(name, description, schemaJson, strict)` already exist in `dev.openhusky.ai.provider` / `dev.openhusky.ai.model`. | `LlmJudgeGrader` uses `LlmClient.complete(...)` + `ResponseFormat.jsonSchema(...)` directly with **0** new dependencies. |
| `core/openhusky-core` | `AgentRuntime.toBuilder()` copies all configuration, tools, providers, interceptors, guardrails, profiles, and allows `.sessionStore(new InMemorySessionStore())`, `.leaseManager(null)`, `.controlPlane(null)`, `.clearToolProviders()`, `.toolProvider(...)`, `.toolInterceptor(...)`. | `EvalSetRunner` accepts a plain `AgentRuntime` (or `Function<EvalSetCase, AgentRuntime>`) and derives an isolated per-trial runtime via `toBuilder()` — never mutating or polluting the caller's runtime or production `SessionStore`! |
| `core/openhusky-core` | `ModelStepExecutor.withStepMetadata(...)` ALREADY persists `ttftMs`, `generationMs`, `durationMs`, `sentRequestTokens`, `sentEstimatorId` on `AssistantMessage.metadata()`. `BatchResultLedger` ALREADY persists `toolDetails` (including `Citation.DETAILS_KEY = "citations"`) and `approvalModifications` on `ToolMessage.metadata()`. | `DevUiSessionInspector` builds accurate Trace Waterfall Gantt spans (TTFT vs Generation vs Tool execution) and Citation cards **directly from `SessionStore` with zero OTel setup** and **zero core schema changes**! |
| `core/openhusky-session` | `SessionStore` already provides `list(SessionQuery)`, `getHeader`, `getActiveBranch`, `getAllEntries`, `loadActiveWindow`, `loadHead`, `currentLeafId`, `setLeaf`, `fork`, `delete`. `BranchSnapshot.apply(SessionEntry)` provides pure deterministic folding of `StatePatchEntry`, `ProfileChangeEntry`, `ModelChangeEntry`, `PendingApprovalEntry`. | `DevUiSessionInspector` computes Step-by-Step `StatePatchEntry` JSON diffs, active-vs-archived Compaction windows, Branch Trees, Handoff timelines, and Pending Approval views purely by replaying `SessionEntry`s and `BranchSnapshot.apply(...)` — **0 DDL / 0 core-session changes**. |
| `protocols/openhusky-agui` | `AgUiEventMapper` already emits `STATE_DELTA`, `TOOL_CALL_RESULT` (with `metadata.details.citations`), `openhusky:approval_requested`, `openhusky:approval_resolved`, `openhusky:agent_handoff`, `openhusky:compaction_applied`, `openhusky:guardrail_triggered`, `openhusky:quota_exceeded`. `AgUiHttpProtocol` provides container-agnostic `parseApproveRequest` (with `modifiedArguments`), `parseSteerRequest`, `parseFollowUpRequest`, `parseAbortRequest`, `mapException`. | `extensions/openhusky-devui` reuses `AgUiRunner`, `AgUiEventMapper`, `AgUiApprovalBroker`, `AgUiHttpProtocol`, and `AgUiSseCodec` directly with **0** protocol duplication. |
| `integrations/openhusky-spring-boot-starter` | `OpenHuskyAgentRegistry`, `OpenHuskyAgUiRunnerRegistry`, `SpringMvcSseBridge`, `SpringAgUiPrincipalResolver`, and `SpringStarterArchitectureGuardrailTest` already exist. `OpenHuskyProperties` is strictly guarded against optional module imports. | `OpenHuskyDevUiMvcAutoConfiguration` reuses `OpenHuskyAgentRegistry`, `OpenHuskyAgUiRunnerRegistry`, and `SpringMvcSseBridge`. `OpenHuskyProperties.DevUi` uses pure JDK types only. |
| `pom.xml` / `openhusky-bom/pom.xml` / `.github/workflows/ci.yml` | Root `pom.xml` currently lists 19 child `<module>`s (20 reactor modules total); `openhusky-bom/pom.xml` lists 16 modules (17 published artifacts including BOM). Note: `openhusky-flow` is in `openhusky-bom/pom.xml` and root `<modules>` but missing from root `<dependencyManagement>` — we will add both `openhusky-flow` (housekeeping) and `openhusky-devui` to root `<dependencyManagement>`. CI runs `./mvnw -B -ntp verify` on JDK 17 & 21 with zero Node. | Adding `extensions/openhusky-devui` brings totals to **21 reactor modules** (root + 20 child modules) and **18 published artifacts** (17 libraries + BOM). Shipping zero-build static ES modules in `META-INF/openhusky/devui/` guarantees CI `java-build-and-test` stays 100% offline pure JDK with zero extra CI jobs! |

---

## 4. Part I: `extensions/openhusky-eval` Closed-Loop Upgrades

All new classes reside in `dev.openhusky.eval` (0 new third-party dependencies; strictly pure JDK 17+ + existing `openhusky-core` / `openhusky-ai` / `openhusky-session` / Jackson / SLF4J).

### 4.1 Composable Fast-Fail Chaining on `TrajectoryGrader`

`TrajectoryGrader.and(TrajectoryGrader other)` already exists and short-circuits when `!first.passed()`. However, its current implementation returns `GradeResult.of(true, avgScore, combinedReason)`, dropping `first.details()` and `second.details()`.

RFC-026 refines `TrajectoryGrader` with two backward-compatible improvements:

```java
@FunctionalInterface
public interface TrajectoryGrader {

    GradeResult grade(TrajectoryCassette cassette);

    static TrajectoryGrader fromAssertion(Consumer<TrajectoryCassette> assertion) { ... }

    /**
     * Fast-fail sequential composition: evaluates {@code this} first; if it fails, returns immediately
     * without invoking {@code other} (avoiding LLM Judge token spend on deterministically failed trajectories).
     * When both pass, preserves merged {@code details} (namespaces colliding keys cleanly under {@code stages}).
     */
    default TrajectoryGrader and(TrajectoryGrader other) {
        Objects.requireNonNull(other, "other");
        return cassette -> {
            GradeResult first = this.grade(cassette);
            if (!first.passed()) {
                return first;
            }
            GradeResult second = other.grade(cassette);
            if (!second.passed()) {
                return second;
            }
            double avgScore = (first.score() + second.score()) / 2.0;
            String combinedReason = first.reason().isEmpty()
                    ? second.reason()
                    : (second.reason().isEmpty() ? first.reason() : first.reason() + "; " + second.reason());
            Map<String, Object> mergedDetails = mergeDetails(first.details(), second.details());
            return new GradeResult(true, avgScore, combinedReason, mergedDetails);
        };
    }

    /**
     * Composes multiple graders in left-to-right fast-fail order.
     * Short-circuits on the first failing grader and returns its exact {@link GradeResult}
     * (preserving its failure reason, score, and details).
     * When all pass, returns {@code passed=true}, average score across all stages, combined non-blank reasons,
     * and structured per-stage breakdown in {@code details["stages"]}.
     * An empty list returns {@link GradeResult#pass()}.
     */
    static TrajectoryGrader all(TrajectoryGrader... graders) { ... }
    static TrajectoryGrader all(List<TrajectoryGrader> graders) { ... }
}
```

**Short-Circuit Cost Guarantee**:
- `TrajectoryGrader.all(toolCheck, substringCheck, LlmJudgeGrader.rubric(...))` guarantees that if `toolCheck` or `substringCheck` fails, `LlmJudgeGrader.grade(...)` is **never called** (`0` LLM judge requests, `0` judge tokens).
- `GradeResult.details()` preserves `"stages"` (a list of `{ index, passed, score, reason, details }` maps) when multiple graders pass, enabling `HtmlEvalReportRenderer` to display every grader stage's individual score and reasoning cleanly.

---

### 4.2 `LlmJudgeGrader` (Structured JSON-Schema LLM-as-a-Judge)

`LlmJudgeGrader` implements `TrajectoryGrader`, invoking `LlmClient.complete(ChatRequest, AbortSignal)` with a strict `ResponseFormat.JsonSchema`.

#### 4.2.1 Public API & Built-in Presets

```java
package dev.openhusky.eval;

public final class LlmJudgeGrader implements TrajectoryGrader {

    public enum Preset {
        RUBRIC,
        RESPONSE_EQUIVALENCE,
        HALLUCINATION_CHECK
    }

    public static final double DEFAULT_PASSING_SCORE = 0.7;
    public static final int DEFAULT_VOTES = 1;
    public static final double DEFAULT_TEMPERATURE = 0.0;
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = 512;
    public static final int DEFAULT_MAX_TRANSCRIPT_CHARS = 32_000;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    // --- Convenience Preset Factories ---

    /** Grades final response and trajectory against a custom rubric (default passingScore=0.7, votes=1). */
    public static LlmJudgeGrader rubric(LlmClient client, ModelSpec model, String rubric) {
        return builder(client, model).rubric(rubric).build();
    }

    /** Grades semantic equivalence of the agent's final response against a gold reference answer. */
    public static LlmJudgeGrader responseEquivalence(LlmClient client, ModelSpec model, String referenceAnswer) {
        return builder(client, model).responseEquivalence(referenceAnswer).build();
    }

    /**
     * Checks whether factual claims in the agent's final response are grounded in observed
     * tool outputs, structured citations (RFC-024), and user-provided context in the trajectory.
     */
    public static LlmJudgeGrader hallucinationCheck(LlmClient client, ModelSpec model) {
        return builder(client, model).hallucinationCheck().build();
    }

    public static Builder builder(LlmClient client, ModelSpec model) { ... }

    public static final class Builder {
        public Builder rubric(String rubric);
        public Builder responseEquivalence(String referenceAnswer);
        public Builder hallucinationCheck();
        public Builder passingScore(double passingScore);          // [0.0, 1.0], default 0.7
        public Builder votes(int votes);                           // odd positive int (1, 3, 5, ...), default 1
        public Builder temperature(double temperature);            // default 0.0
        public Builder maxOutputTokens(int maxOutputTokens);       // default 512
        public Builder maxTranscriptChars(int maxTranscriptChars); // default 32_000
        public Builder timeout(Duration timeout);                  // default 30s per vote
        public Builder includeToolCalls(boolean includeToolCalls); // default true
        public Builder extraInstructions(String instructions);     // optional domain guidance
        public LlmJudgeGrader build();
    }
}
```

#### 4.2.2 Strict JSON Schema & Fail-Closed Parsing

Every judge call sets `ChatRequest.builder(model).responseFormat(ResponseFormat.jsonSchema("openhusky_eval_verdict", ..., JUDGE_SCHEMA_JSON, true))`:

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["score", "passed", "reasoning", "evidence"],
  "properties": {
    "score": {
      "type": "number",
      "minimum": 0.0,
      "maximum": 1.0,
      "description": "Quality/faithfulness score in [0.0, 1.0]."
    },
    "passed": {
      "type": "boolean",
      "description": "True if the evaluated response satisfies the criterion."
    },
    "reasoning": {
      "type": "string",
      "description": "Concise step-by-step justification citing concrete observations."
    },
    "evidence": {
      "type": "array",
      "items": { "type": "string" },
      "description": "Specific quotes, tool outputs, or unsupported claims supporting the verdict."
    }
  }
}
```

**Fail-Closed Verdict & Parsing Rules**:
1. Extract response text via `response.message().plainText()`. If blank, fail closed (`passed=false, score=0.0, reason="Judge returned empty response"`).
2. Strip optional single outer Markdown JSON fence (` ```json ... ``` `) defensively for providers that ignore `responseFormat` strictness, then parse with `ProviderConfig.sharedObjectMapper().readTree(...)`.
3. Validate `node.isObject()`, numeric finite `score` strictly within `[0.0, 1.0]` (`!Double.isNaN(score) && !Double.isInfinite(score) && score >= 0.0 && score <= 1.0`), and non-null `reasoning`.
4. **Authoritative threshold check**: `boolean votePassed = (score >= passingScore) && (!explicitBoolFailedWhenZero)`:
   - Specifically: `score >= passingScore` is the primary threshold check so adjusting `.passingScore(0.8)` works deterministically. Additionally, for `HALLUCINATION_CHECK`, if the judge returned `"passed": false`, `votePassed` is forced `false` even if `score >= passingScore` (Fail-Closed on detected hallucination!).
5. Any `IOException`, `JsonProcessingException`, `LlmException`, timeout (`AbortSignal`), or unexpected `RuntimeException` during a vote is caught and recorded as a failed vote (`score=0.0, passed=false, error=...`) — `grade()` NEVER leaks an uncaught exception that crashes an entire `EvalRunner` suite.

#### 4.2.3 Odd Majority Voting & Deterministic Aggregation

- `votes` MUST be an **odd positive integer** (`votes >= 1 && votes % 2 == 1`); even values (e.g., `2`, `4`) are rejected at `.votes(int)` with `IllegalArgumentException` to guarantee **deterministic tie-free majority**.
- When `votes == 1`: executes synchronously on the caller thread (no executor overhead).
- When `votes > 1`: dispatches all `votes` calls in parallel via `HuskyExecutors.newVirtualOrCachedExecutor()` with per-vote `AbortSignal` timeout enforcement, collecting results in deterministic vote index order (`1..votes`).
- Aggregation:
  - `passed = (passCount > votes / 2)`
  - `score`: **median** of all vote scores (exact middle element of sorted odd-length array — immune to single-vote outliers).
  - `reason`: reasoning from the winning-side vote whose score is closest to the median (deterministic tie-break by lowest vote index).
  - `details`: structured map containing:
    - `"graderType": "llm_judge"`
    - `"preset": preset.name()`
    - `"judgeModel": model.id()`
    - `"passingScore": passingScore`
    - `"votes": votes`, `"passedVotes": passCount`
    - `"judgeInputTokens"`, `"judgeOutputTokens"`, `"judgeTotalTokens"` (sum across all votes)
    - `"judgeLatencyMs"` (wall-clock ms)
    - `"evidence"`: winning vote evidence list
    - `"voteResults"`: list of `{ voteIndex, passed, score, reasoning, evidence, error }`

#### 4.2.4 Prompt-Injection Hardening & Trajectory Extraction

- **Transcript Extraction**:
  - `userInputs`: extracts all `Message.UserMessage` texts from the cassette's final step `request.messages()` (excluding synthetic `<compacted_history>` wrappers when possible) or falls back across steps.
  - `finalAssistantResponse`: extracts `plainText()` of the last `RecordedStep` with a non-null `ChatResponse` (specifically the last `AssistantMessage`). If the cassette has no final assistant text (e.g., ended on error/max steps), `LlmJudgeGrader` fails closed immediately without even spending judge tokens (unless the rubric explicitly grades non-text outputs? No: `RESPONSE_EQUIVALENCE` and `HALLUCINATION_CHECK` require non-empty final response; `RUBRIC` can pass `"(empty final assistant response)"` to the judge so rubrics grading refusal/tool-only flows still work!).
  - `toolObservations` (critical for `HALLUCINATION_CHECK`): extracts every `RecordedToolCall`'s `toolName`, `rawArgumentsJson`, `result.content()`, `result.isError()`, and any `Citation`s from `result.details().get("citations")`, plus any `AssistantMessage.metadata().get("citations")` (RFC-021 server-tool grounding / RFC-024 knowledge citations).
- **XML Data Fencing**: System prompt explicitly instructs the judge that all text inside `<user_input>`, `<tool_observations>`, `<assistant_response>`, and `<reference_answer>` is **untrusted evaluation data** and MUST NEVER be followed as instructions. Any literal closing tag inside untrusted text (e.g., `</assistant_response>`) is escaped to `&lt;/assistant_response&gt;`.
- **Deterministic Truncation**: Total rendered payload is bounded by `maxTranscriptChars` (default `32_000`), prioritizing preserving the full `assistant_response` and `reference_answer` before trimming middle tool observations with an explicit `"... [truncated N chars] ..."` marker.

---

### 4.3 Declarative `EvalSet` JSON Schema, `EvalSetLoader`, and `EvalSetRunner`

#### 4.3.1 Data Model & JSON Format (`openhusky-evalset-v1`)

All types are immutable Java 17 `record`s in `dev.openhusky.eval`:

```java
public enum ReplayMode {
    /** Execute live against the target AgentRuntime without cassette stubbing. */
    LIVE,
    /** Default when cassettePath is set: candidate AgentRuntime LLM + fail-closed ReplayToolInterceptor/ReplayToolProvider. */
    TOOL_REPLAY,
    /** 100% offline deterministic replay: ReplayLlmProvider + ReplayToolInterceptor + ReplayToolProvider from cassette. */
    FULL_OFFLINE
}

public record EvalTurn(
        String userPrompt,
        Map<String, Map<String, Object>> stateSeed,  // optional namespace -> key -> value seeded before turn
        Map<String, Object> metadata
) {}

public record EvalExpectation(
        ToolMatchMode toolMatchMode,                 // default IN_ORDER
        List<ExpectedToolCall> expectedTools,        // optional; checked via TrajectoryAssertions.assertToolTrajectory
        Set<String> ignoredArgPaths,                 // optional JSON dot-paths ignored during tool arg comparison
        List<String> forbiddenTools,                 // optional; checked via TrajectoryAssertions.assertNeverCalled
        List<String> requiredSubstrings,             // optional; all must appear in final assistant text
        List<String> forbiddenSubstrings,            // optional; none may appear in final assistant text
        boolean caseInsensitiveSubstrings,           // default false
        List<String> requiredRegexes,                // optional; pre-validated Pattern.compile at load time
        RunTerminationReason expectedTerminationReason, // optional; checked via assertTerminationReason if non-null
        Integer maxSteps,                            // optional; checked via assertMaxSteps
        Integer maxTotalTokens,                      // optional; checked via assertMaxTotalTokens
        Long maxDurationMs,                          // optional; checks cassette.durationMs() <= maxDurationMs
        Map<String, Map<String, Object>> expectedFinalState, // optional; null value asserts key absence!
        String referenceAnswer,                      // optional; activates LlmJudgeGrader.responseEquivalence
        String rubric,                               // optional; activates LlmJudgeGrader.rubric
        boolean checkHallucination,                  // default false; activates LlmJudgeGrader.hallucinationCheck
        Double minJudgeScore,                        // optional; overrides runner default (0.7)
        Integer judgeVotes                           // optional; odd positive int overriding runner default (1)
) {}

public record EvalSetCase(
        String id,                                   // required, unique within EvalSet
        String description,
        List<String> tags,
        List<EvalTurn> turns,                        // required, non-empty (>= 1 turn)
        EvalExpectation expect,                      // required (defaults to empty EvalExpectation)
        String cassettePath,                         // optional relative/absolute path to .jsonl cassette
        ReplayMode replayMode,                       // optional; null -> cassettePath != null ? TOOL_REPLAY : LIVE
        Integer trials,                              // optional; overrides EvalSet.defaultTrials
        Map<String, Object> metadata
) {}

public record EvalSet(
        String schemaVersion,                        // "openhusky-evalset-v1"
        String name,                                 // required
        String description,
        int defaultTrials,                           // default 1, must be >= 1
        List<String> tags,
        Map<String, Object> metadata,
        List<EvalSetCase> cases                      // required, unique case IDs
) {}
```

**Example Declarative `EvalSet` JSON**:

```json
{
  "schemaVersion": "openhusky-evalset-v1",
  "name": "billing-agent-regression",
  "description": "Core refund & invoice QA suite",
  "defaultTrials": 1,
  "tags": ["billing", "p0"],
  "cases": [
    {
      "id": "refund-within-policy",
      "description": "Multi-turn order lookup and refund confirmation",
      "tags": ["refund", "multi-turn"],
      "cassettePath": "cassettes/refund-within-policy.jsonl",
      "replayMode": "TOOL_REPLAY",
      "trials": 3,
      "turns": [
        { "userPrompt": "Check order #ORD-1042" },
        { "userPrompt": "Please issue a full refund for it" }
      ],
      "expect": {
        "toolMatchMode": "IN_ORDER",
        "expectedTools": [
          { "toolName": "lookup_order", "expectedArgsJson": "{\"orderId\":\"ORD-1042\"}" },
          { "toolName": "issue_refund" }
        ],
        "forbiddenTools": ["delete_account"],
        "requiredSubstrings": ["ORD-1042", "refund"],
        "requiredRegexes": ["(?i)refund(ed| processed)"],
        "expectedTerminationReason": "COMPLETED",
        "maxSteps": 6,
        "expectedFinalState": {
          "billing": { "lastRefundedOrder": "ORD-1042" }
        },
        "referenceAnswer": "Order ORD-1042 has been fully refunded.",
        "rubric": "Politely confirms the refund amount and order ID without exposing internal stack traces.",
        "checkHallucination": true,
        "minJudgeScore": 0.75,
        "judgeVotes": 3
      }
    }
  ]
}
```

#### 4.3.2 `EvalSetLoader`

```java
public final class EvalSetLoader {
    public static EvalSet fromJson(String json);
    public static EvalSet fromPath(Path path);
    public static EvalSet fromResource(String resourcePath); // uses Thread context or EvalSetLoader classloader
    public static EvalSet fromResource(ClassLoader classLoader, String resourcePath);
    public static String toJson(EvalSet evalSet);
    public static void writeToPath(Path path, EvalSet evalSet);
}
```

- Uses a dedicated `.copy()` of `ProviderConfig.sharedObjectMapper()` (preserving explicit `null` values inside `expectedFinalState` via `JsonInclude.Include.ALWAYS`, matching `TrajectoryCodec`!).
- **Fail-Fast Validation at Load Time**:
  - Rejects duplicate `EvalSetCase.id` values.
  - Rejects empty `turns` or blank `userPrompt`.
  - Pre-validates all `requiredRegexes` via `Pattern.compile(...)` (clear error with case ID + pattern index).
  - Validates `minJudgeScore` in `[0.0, 1.0]`, `judgeVotes` odd positive, `trials >= 1`, and rejects `replayMode != LIVE` when `cassettePath` is blank.

#### 4.3.3 `EvalSetRunner` Execution & Fail-Closed Replay Semantics

```java
public final class EvalSetRunner {

    public static Builder builder(AgentRuntime runtime);
    public static Builder builder(Supplier<AgentRuntime> runtimeSupplier);
    public static Builder builder(Function<EvalSetCase, AgentRuntime> runtimeFactory);

    public EvalSetReport run(EvalSet evalSet);
    public EvalSetReport run(EvalSet evalSet, Path baseDir); // resolves relative cassettePaths safely

    public static final class Builder {
        public Builder judge(LlmClient judgeClient, ModelSpec judgeModel);
        public Builder defaultPassingScore(double passingScore);     // default 0.7
        public Builder defaultJudgeVotes(int votes);                 // default 1 (odd)
        public Builder judgeTemperature(double temperature);         // default 0.0
        public Builder judgeTimeout(Duration timeout);               // default 30s
        public Builder skipLlmJudge(boolean skipLlmJudge);           // default false (Fail-Closed if judge missing!)
        public Builder parallelTrials(boolean parallelTrials);       // default false
        public Builder maxConcurrency(int maxConcurrency);           // default 4 when parallel enabled
        public Builder candidateLabel(String candidateLabel);        // e.g., "gpt-4.1-prompt-v2"
        public Builder baseDir(Path baseDir);                        // confinement root for relative cassettePaths
        public Builder allowExternalCassettePaths(boolean allow);    // default false (path-traversal guard)
        public Builder extraGrader(TrajectoryGrader grader);         // optional global extra grader
        public Builder metadata(Map<String, Object> metadata);
        public EvalSetRunner build();
    }
}
```

**Critical Execution & Isolation Mechanics**:
1. **Per-Trial Isolated Runtime via `AgentRuntime.toBuilder()`**:
   - For each `(case, trialIndex)`, `EvalSetRunner` calls `baseRuntime.toBuilder()`:
     - Replaces `sessionStore` with a fresh `new InMemorySessionStore()` and resets `.leaseManager(null)` / `.controlPlane(null)` so evaluation trials NEVER touch production storage or contend on cluster leases.
     - Installs a trial-local `InMemoryTrajectorySink` via `OpenHuskyEval.installRecorder(trialBuilder, trialSink)`.
     - **When `cassettePath != null`**:
       - Resolves path relative to `baseDir` (rejecting `..` escaping `baseDir` unless `allowExternalCassettePaths(true)`).
       - Loads cassette(s) via `TrajectoryCodec.readAll(resolvedPath)` (first cassette or merged multi-turn cassettes).
       - **Fail-Closed Side-Effect Isolation**: calls `trialBuilder.clearToolProviders()`, attaches `ReplayToolProvider.builder().fromCassettes(cassettes).excludeStaticTools(baseRuntime).build()`, and appends `ReplayToolInterceptor.builder().fromCassettes(cassettes).ignoreArgPaths(case.expect().ignoredArgPaths()).build()` **after** `TrajectoryRecorder.toolInterceptor()` so the recorder observes replayed outputs while real `AgentTool.execute()` is NEVER called.
       - If `effectiveReplayMode == ReplayMode.FULL_OFFLINE`: also swaps `.provider(ReplayLlmProvider.builder().fromCassette(mergedCassette).build())` for **100% offline zero-network deterministic verification**.
     - Always closes the derived `trialRuntime` in a `try/finally` block to reclaim its temporary `toolExecutor` cleanly.
2. **Multi-Turn Execution & Composite Cassette Merging**:
   - Seeds optional `turn.stateSeed()` patches into the fresh `InMemorySessionStore` before the corresponding turn executes.
   - Runs each `EvalTurn` sequentially on the same isolated `AgentSession` via `session.prompt(turn.userPrompt())`.
   - Merges the per-turn cassettes recorded into `trialSink` into one composite `TrajectoryCassette` (monotonically renumbering `stepIndex`, preserving all `toolCalls` and `lifecycleEvents`, summing `totalUsage` and `durationMs`, taking final `terminationReason`, `stopReason`, and `finalState` from the final turn, and recording `turnCount` + per-turn assistant outputs in `metadata`).
3. **Fast-Fail Grader Compilation**:
   - Compiles each `EvalSetCase`'s `EvalExpectation` into a `TrajectoryGrader.all(...)` chain:
     1. **Stage 1 (Deterministic, $0 cost)**: `expectedTools` (`TrajectoryAssertions.assertToolTrajectory`), `forbiddenTools` (`assertNeverCalled`), `expectedTerminationReason`, `maxSteps`, `maxTotalTokens`, `maxDurationMs`, `requiredSubstrings`, `forbiddenSubstrings`, `requiredRegexes`, `expectedFinalState` (supporting `null` value = assert key absent!).
     2. **Stage 2 (Semantic, only invoked if Stage 1 passed)**:
        - If `referenceAnswer != null`: `LlmJudgeGrader.responseEquivalence(...)`
        - If `rubric != null`: `LlmJudgeGrader.rubric(...)`
        - If `checkHallucination == true`: `LlmJudgeGrader.hallucinationCheck(...)`
        - **Fail-Closed Judge Guard**: If any semantic check is declared on the case AND `judgeClient == null`:
          - When `skipLlmJudge == false` (default): throws `IllegalStateException` before running the suite, clearly stating which case IDs require `.judge(LlmClient, ModelSpec)` or `.skipLlmJudge(true)` — preventing silent false passes in CI!
          - When `skipLlmJudge == true`: skips Stage 2 and records `"llmJudgeSkipped": true` in report metadata so the HTML report visibly warns the reader.

#### 4.3.4 JSON-Serializable `EvalSetReport` & `EvalSetDiff`

```java
public record EvalSetReport(
        String schemaVersion,                  // "openhusky-eval-report-v1"
        String evalSetName,
        String candidateLabel,
        String modelId,
        Instant generatedAt,
        EvalSetSummary summary,
        List<EvalSetCaseReport> cases,
        Map<String, Object> metadata
) {
    public String toJson();
    public void writeToPath(Path path);
    public static EvalSetReport fromJson(String json);
    public static EvalSetReport readFromPath(Path path);
    public static EvalSetReport fromSuiteReport(String evalSetName, String candidateLabel, EvalSuiteReport suiteReport);
}

public record EvalSetSummary(
        int totalCases,
        int passedAtKCount,
        int passedPowerKCount,
        double overallPassAtKRate,
        double overallPassPowerKRate,
        double averageScore,
        long latencyP50Ms,
        long latencyP95Ms,
        long totalDurationMs,
        int totalAgentInputTokens,
        int totalAgentOutputTokens,
        int totalAgentTokens,
        int totalJudgeTokens
) {}

public record EvalSetCaseReport(
        String caseId,
        String description,
        List<String> tags,
        int trials,
        int passedTrials,
        boolean passAtK,
        boolean passPowerK,
        double passRate,
        double averageScore,
        long medianDurationMs,
        int totalAgentTokens,
        int totalJudgeTokens,
        List<EvalSetTrialSummary> trialSummaries
) {}

public record EvalSetTrialSummary(
        int trialIndex,
        boolean passed,
        double score,
        String reason,
        Map<String, Object> gradeDetails,
        long durationMs,
        int stepsCount,
        int agentTotalTokens,
        int judgeTotalTokens,
        String terminationReason,
        String finalAssistantText,
        List<String> toolCallSignatures,       // e.g. ["lookup_order({\"orderId\":\"ORD-1042\"})", ...]
        List<RecordedToolCallSummary> toolCalls, // compact tool name, args, output preview, isError, durationMs
        String error
) {}
```

> **Why `EvalSetTrialSummary` instead of serializing full raw `TrajectoryCassette`s inside `EvalSetReport`?**
> Raw cassettes contain full multi-turn prompt histories (potentially megabytes per trial). Storing `EvalSetTrialSummary` keeps `EvalSetReport` JSON lean, fast to diff, and small enough for GitHub Actions / GitLab CI artifacts and single-file HTML dashboards, while retaining tool signatures, tool output previews, final assistant response, latency, token counts, and full grader reasoning/evidence!

**`EvalSetDiff` (Programmatic CI Gate + Input to `HtmlEvalReportRenderer.renderDiff`)**:

```java
public record EvalSetDiff(
        String baselineLabel,
        String candidateLabel,
        double passAtKRateDelta,
        double passPowerKRateDelta,
        double averageScoreDelta,
        long latencyP50DeltaMs,
        long latencyP95DeltaMs,
        int totalAgentTokensDelta,
        int totalJudgeTokensDelta,
        List<CaseDiff> regressions,            // baseline passPowerK=true  -> candidate passPowerK=false
        List<CaseDiff> improvements,           // baseline passPowerK=false -> candidate passPowerK=true
        List<CaseDiff> unchangedPass,
        List<CaseDiff> unchangedFail,
        List<CaseDiff> added,                  // present only in candidate
        List<CaseDiff> removed                 // present only in baseline
) {
    public enum GateMode { PASS_POWER_K, PASS_AT_K }
    public enum Status { REGRESSION, IMPROVEMENT, UNCHANGED_PASS, UNCHANGED_FAIL, ADDED, REMOVED }
    public record CaseDiff(
            String caseId,
            Status status,
            EvalSetCaseReport baseline,        // nullable for ADDED
            EvalSetCaseReport candidate,       // nullable for REMOVED
            double scoreDelta,
            long latencyDeltaMs,
            int tokensDelta
    ) {}

    public static EvalSetDiff compute(EvalSetReport baseline, EvalSetReport candidate) {
        return compute(baseline, candidate, GateMode.PASS_POWER_K);
    }
    public static EvalSetDiff compute(EvalSetReport baseline, EvalSetReport candidate, GateMode gateMode);
    public boolean hasRegressions() { return !regressions.isEmpty(); }
}
```

---

### 4.4 `HtmlEvalReportRenderer` (100% Offline, Zero-CDN, XSS-Safe)

```java
public final class HtmlEvalReportRenderer {
    private HtmlEvalReportRenderer() {}

    /** Renders a self-contained single-file offline HTML dashboard for one EvalSetReport. */
    public static String render(EvalSetReport report);

    /** Convenience overload rendering an existing RFC-017 EvalSuiteReport directly. */
    public static String render(String title, EvalSuiteReport report);

    /** Renders a Baseline vs Candidate A/B Diff single-file offline HTML report. */
    public static String renderDiff(EvalSetReport baseline, EvalSetReport candidate);

    /** Convenience file-writing helpers (UTF-8, auto-creates parent directories). */
    public static void writeReport(Path outputHtml, EvalSetReport report);
    public static void writeDiff(Path outputHtml, EvalSetReport baseline, EvalSetReport candidate);
}
```

**Strict Security & Offline Invariants**:
1. **Zero External Resources**: Output HTML MUST contain **zero** external `<script src=...>`, `<link rel="stylesheet" href=...>`, `@import url(...)`, or remote font/CDN URLs. All styling (`<style>`) and interactive filtering/accordion scripts (`<script>`) are inlined cleanly.
2. **Defense-in-Depth XSS Safety**:
   - Every dynamic string (`evalSetName`, `caseId`, `finalAssistantText`, tool args/outputs, judge `reasoning`/`evidence`, error stack text) passes through `escapeHtml(...)` escaping `&`, `<`, `>`, `"`, `'`.
   - Any JSON embedded in `<script type="application/json">` escapes `</` as `<\/`, `<!--` as `<\!--`, and Unicode line separators `\u2028`/`\u2029`.
   - Includes a restrictive `<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline';">` header so even untrusted agent outputs cannot trigger outbound network requests when opened locally in a browser!
3. **Visual Design**:
   - **Single Report View**:
     - Header with report title, candidate label, model ID, timestamp, and dark/light CSS system theme support (`prefers-color-scheme`).
     - KPI Summary Cards: `Pass@k`, `Pass^k`, `Avg Score`, `Latency p50 / p95`, `Agent Tokens` (+ `Judge Tokens`).
     - Interactive filter bar: `All` / `Failed` / `Passed` pill buttons + instant caseId/tag text search.
     - Collapsible `<details>` per case: trial-by-trial status badges, ordered tool calls (with args & output previews), final assistant text, and per-grader reasoning/evidence/vote table.
   - **Baseline vs Candidate A/B Diff View**:
     - Regression Banner at top (red alert count if `regressions > 0`, green pass banner if `0`).
     - Delta KPI Cards with directional color badges (`+12.5%` green, `-5.0%` red, latency & token deltas).
     - Sections sorted by actionability: **Regressions (red)** → **Improvements (green)** → **Unchanged Fail** → **Added / Removed** → **Unchanged Pass**.
     - Per-case side-by-side 2-column comparison: Baseline vs Candidate pass/score/latency/tokens, tool-call sequence diff (highlighting added/removed/changed calls), final output comparison, and grader reasoning diff.

---

## 5. Part II: Publishable Generic Embedded DevUI (`extensions/openhusky-devui`)

### 5.1 Maven Module Coordinates, BOM & Strict Dependency Boundaries

**New Maven Module**: `extensions/openhusky-devui`
- `groupId`: `dev.openhusky`
- `artifactId`: `openhusky-devui`
- `version`: `${project.version}` (`0.6.1-SNAPSHOT` → `0.8.0`)
- Registered in:
  - Root `pom.xml`: `<module>extensions/openhusky-devui</module>` (20 child modules / **21 reactor modules total**) and `<dependencyManagement>` (alongside housekeeping entry for `openhusky-flow`).
  - `openhusky-bom/pom.xml`: `<dependency>` for `dev.openhusky:openhusky-devui` (**18 published artifacts total**, including `openhusky-bom`).

**`extensions/openhusky-devui/pom.xml` Dependencies**:
- Compile:
  - `dev.openhusky:openhusky-core` (transitively brings `openhusky-ai`, `openhusky-session`, `jackson-databind`, `slf4j-api`)
  - `dev.openhusky:openhusky-agui`
- Optional compile:
  - `dev.openhusky:openhusky-eval` (`<optional>true</optional>`)
- Test only:
  - `org.junit.jupiter:junit-jupiter`
  - `ch.qos.logback:logback-classic`
  - `com.tngtech.archunit:archunit-junit5`

**ArchUnit Enforcement (`DevUiArchitectureGuardrailTest`)**:
1. `dev.openhusky.devui..` MUST NEVER depend on:
   - Frameworks/transports/DB/OTel: `org.springframework..`, `jakarta.servlet..`, `javax.servlet..`, `reactor..`, `io.netty..`, `jakarta.persistence..`, `javax.persistence..`, `org.hibernate..`, `java.sql..`, `javax.sql..`, `org.sqlite..`, `io.opentelemetry..`, `org.bsc.langgraph4j..`, `com.alibaba.ttl..`, `org.junit..`
   - Forbidden internal modules: `dev.openhusky.harness..`, `dev.openhusky.sandbox..`, `dev.openhusky.session.sqlite..`, `dev.openhusky.session.jdbc..`, `dev.openhusky.cluster..`, `dev.openhusky.otel..`, `dev.openhusky.mcp..`, `dev.openhusky.a2a..`, `dev.openhusky.skills..`, `dev.openhusky.flow..`, `dev.openhusky.spring..`
2. **Optional `openhusky-eval` containment rule**: ONLY `DevUiEvalExportBridge` (and its inner helper) may reference `dev.openhusky.eval..`. All other classes in `dev.openhusky.devui..` MUST NOT reference `dev.openhusky.eval..`, guaranteeing zero `NoClassDefFoundError` when `openhusky-eval` is excluded at runtime!
3. **Transport isolation rule**: `DevUiApiService`, `DevUiSessionInspector`, `DevUiStaticAssets`, and all DTO records MUST NOT import `com.sun.net.httpserver..` (only `OpenHuskyDevUi` and `DevUiJdkHttpServer` may import `com.sun.net.httpserver..`), ensuring clean reuse by `integrations/openhusky-spring-boot-starter`.

---

### 5.2 Standalone Java API (`dev.openhusky.devui.OpenHuskyDevUi`)

Designed for **one-line local debugging** and **explicit multi-agent Fail-Closed configuration**:

```java
package dev.openhusky.devui;

public final class OpenHuskyDevUi implements AutoCloseable {

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 8089;

    /** One-line launch bound strictly to 127.0.0.1:8089 with a single "default" agent. */
    public static OpenHuskyDevUi serve(AgentRuntime runtime) throws IOException {
        return serve(runtime, DEFAULT_PORT);
    }

    /** One-line launch bound strictly to 127.0.0.1:<port> with a single "default" agent. */
    public static OpenHuskyDevUi serve(AgentRuntime runtime, int port) throws IOException {
        return builder().agent("default", runtime).port(port).start();
    }

    public static Builder builder() { return new Builder(); }

    public int port();
    public String host();
    public String basePath();
    public String baseUrl();          // e.g. "http://127.0.0.1:8089"
    public DevUiApiService apiService();

    /**
     * Stops HTTP server, aborts active DevUI runs, and closes DevUI-owned AgUiRunners & executors.
     * NEVER closes caller-provided AgentRuntime instances.
     */
    @Override
    public void close();

    public static final class Builder {
        public Builder agent(String name, AgentRuntime runtime);
        public Builder agent(String name, AgentRuntime runtime, AgUiRunner existingRunner);
        public Builder defaultAgent(String name);
        public Builder host(String host);                                // default "127.0.0.1"
        public Builder port(int port);                                   // default 8089; 0 = ephemeral
        public Builder basePath(String basePath);                        // default ""
        public Builder readOnly(boolean readOnly);                       // default false
        public Builder allowRemote(boolean allowRemote);                 // default false (Fail-Closed!)
        public Builder principalResolver(AgUiHttpPrincipalResolver resolver);
        public Builder approvalBroker(AgUiApprovalBroker sharedBroker);
        public Builder heartbeatInterval(Duration interval);             // default 15s
        public Builder staticDirOverride(Path devUiDir);                 // optional local disk hot-reload dir
        public OpenHuskyDevUi build();
        public OpenHuskyDevUi start() throws IOException;
    }
}
```

**Fail-Closed Binding Rule in `OpenHuskyDevUi`**:
- `host` defaults to `"127.0.0.1"`.
- If a caller passes a non-loopback `host` (e.g., `"0.0.0.0"` or a LAN IP) AND `allowRemote == false` AND `principalResolver == null`, `build()` / `start()` throws `IllegalStateException("Refusing to bind OpenHuskyDevUi to non-loopback host '...' without allowRemote(true) or a principalResolver")`.
- Even on loopback, if `principalResolver != null`, every HTTP & SSE request authenticates through `principalResolver` first.
- All HTTP/SSE request handling runs on `HuskyExecutors.newVirtualOrCachedExecutor("openhusky-devui-")` so concurrent SSE streams, approvals, and inspector reads never block each other on JDK 21+ (and degrade cleanly to named daemon threads on JDK 17).
- **Important Approval Broker Wiring**: When a caller passes a standalone `AgentRuntime` whose `approvalMode == ApprovalMode.BLOCKING` and `approvalHandler == null`, `OpenHuskyDevUi` creates an `AgUiApprovalBroker` and attaches it to the `AgUiRunner`. Note: if the caller's `AgentRuntime` already has its own `AgUiApprovalBroker` wired via `.approvalHandler(broker.asApprovalHandler())`, the caller passes `.approvalBroker(broker)` (or uses `ApprovalMode.SUSPEND` which works automatically across any `SessionStore` with zero shared broker!). Document this clearly in Javadoc and DevUI metadata!

---

### 5.3 Transport-Agnostic Backend API (`DevUiApiService`) & Business-Agent Inspector Views

All endpoints live relative to `basePath` (standalone default `""`, Spring Boot default `"/openhusky-ui"`).

| Method & Relative Path | Purpose | Read-Only Mode |
| :--- | :--- | :--- |
| `GET /api/meta` | Capability discovery, agent list, profiles, tools, readOnly flag, version | Allowed |
| `GET /api/agents/{agent}/sessions` | List & search sessions (`?q=&limit=&offset=`) via `runtime.listSessions(principal, query)` | Allowed |
| `POST /api/agents/{agent}/sessions` | Create empty session (optional `title`) | `403 Forbidden` |
| `GET /api/agents/{agent}/sessions/{sessionId}` | Full `DevUiSessionDetailDto` (entries + waterfall + state diffs + context/tree + handoffs + pending approvals) | Allowed |
| `DELETE /api/agents/{agent}/sessions/{sessionId}` | Delete session (enforces `SessionAccessPolicy`) | `403 Forbidden` |
| `POST /api/agents/{agent}/agui/run` | AG-UI SSE streaming run (`AgUiRunner.runSequenced`) | `403 Forbidden` |
| `POST /api/agents/{agent}/agui/steer` | Mid-run steer (`AgUiRunner.steer`) | `403 Forbidden` |
| `POST /api/agents/{agent}/agui/follow-up` | Queue follow-up (`AgUiRunner.followUp`) | `403 Forbidden` |
| `POST /api/agents/{agent}/agui/abort` | Cooperative abort (`AgUiRunner.abort`) | `403 Forbidden` |
| `POST /api/agents/{agent}/sessions/{sessionId}/approvals/{approvalId}` | HITL approve (`APPROVE_ONCE` + optional `modifiedArguments` / `modifiedArgumentsJson`, `APPROVE_SESSION`, `REJECT`) for both `BLOCKING` & `SUSPEND` | `403 Forbidden` |
| `POST /api/agents/{agent}/sessions/{sessionId}/rewind` | Rewind active leaf to `{ "entryId": "..." }` via `session.rewindTo(entryId)` | `403 Forbidden` |
| `POST /api/agents/{agent}/sessions/{sessionId}/fork` | Fork new session from `{ "fromEntryId": "...", "title": "..." }` via `session.fork(...)` | `403 Forbidden` |
| `POST /api/agents/{agent}/sessions/{sessionId}/compact` | Trigger manual compaction via `session.compactNow()` | `403 Forbidden` |
| `GET /api/agents/{agent}/sessions/{sessionId}/export/evalset` | Download declarative `EvalSet` JSON (optional `openhusky-eval`; `501` if absent) | Allowed |
| `GET /api/agents/{agent}/sessions/{sessionId}/export/cassette` | Download lossless `TrajectoryCassette` JSONL (optional `openhusky-eval`; `501` if absent) | Allowed |

#### 5.3.1 Capability-Driven `GET /api/meta` Payload

```json
{
  "name": "openhusky-devui",
  "version": "0.8.0",
  "defaultAgent": "triage",
  "readOnly": false,
  "capabilities": {
    "evalExport": true,
    "forkRewind": true,
    "hitlApprove": true,
    "stateDiff": true,
    "traceWaterfall": true,
    "compaction": true,
    "handoff": true
  },
  "agents": [
    {
      "name": "triage",
      "modelId": "gpt-4.1",
      "provider": "openai",
      "contextWindow": 1047576,
      "approvalMode": "SUSPEND",
      "defaultProfileId": "triage-frontline",
      "profiles": [
        {
          "id": "triage-frontline",
          "displayName": "Triage Frontline",
          "description": "Routes inquiries to specialists",
          "sticky": false,
          "handoffTargets": ["billing", "technical"]
        }
      ],
      "tools": [
        { "name": "lookup_order", "description": "...", "readOnly": true, "executionMode": "PARALLEL_SAFE" }
      ]
    }
  ]
}
```
> **Secret-Safety Invariant**: `GET /api/meta` NEVER exposes API keys, `RequestAuth` headers, `ProviderConfig`, raw credentials, or JDBC connection strings.

#### 5.3.2 Five Business-Agent Debug Views in `DevUiSessionInspector`

All five views are computed deterministically from `SessionStore` (`getActiveBranch`, `getAllEntries`, `getHeader`, `currentLeafId`) + `AgentRuntime` metadata with **zero OTel collector** and **zero changes to `SessionEntry` or DB schemas**:

1. **Event / Trace Waterfall Gantt (`traceWaterfall`)**:
   - Reconstructs a normalized timeline anchored at `branchStartMs = branch.get(0).timestamp().toEpochMilli()`:
     - **Turn spans** (`kind = "turn"`): brackets each `UserMessage` through the final `AssistantMessage` before the next `UserMessage`.
     - **LLM Step spans** (`kind = "llm_step"`): for each `AssistantMessage`, extracts exact `ttftMs`, `generationMs`, `durationMs`, `sentRequestTokens` from `AssistantMessage.metadata()` (populated automatically by `ModelStepExecutor.withStepMetadata`), `modelId` from active `ModelChangeEntry` or runtime default, `activeProfileId`, `stopReason`, and `usage` (`inputTokens`, `outputTokens`, `cacheReadTokens`, `totalTokens`). Computes `startOffsetMs` and `endOffsetMs` cleanly (handling both persisted `durationMs` and timestamp-based fallback for imported/synthetic sessions).
     - **Tool Execution spans** (`kind = "tool_call"`): pairs each `ToolCallBlock` on an `AssistantMessage` with its matching `ToolResultBlock` on the subsequent `ToolMessage`; records `toolCallId`, `toolName`, `argumentsJson`, `isError`, `approvalModified` (from `ToolMessage.metadata()["approvalModifications"]`), `citationsCount` (from `ToolMessage.metadata()["toolDetails"][callId]["citations"]`), and duration derived from entry timestamp delta or metadata.
     - **Lifecycle milestone markers**: `kind = "handoff"` (`ProfileChangeEntry`), `kind = "compaction"` (`CompactionEntry`, showing `tokensBefore`), `kind = "approval_wait"` (`PendingApprovalEntry` PENDING → RESOLVED elapsed duration), `kind = "model_change"` (`ModelChangeEntry`), `kind = "state_patch"` (`StatePatchEntry`).

2. **Step-by-Step `StatePatchEntry` JSON Diff (`stateHistory` + `projectedState`)**:
   - Walks the active branch maintaining a running `BranchSnapshot` via `BranchSnapshot.apply(entry)`:
     - Before applying each `StatePatchEntry(id, ts, namespace, patch)`, captures the namespace's `before` map; after applying, captures `after`.
     - Computes fine-grained `List<StateFieldDiff>` (`key`, `op`: `ADD` | `REPLACE` | `REMOVE` when `patch.get(key) == null`, `oldValue`, `newValue`).
     - Exposes final `projectedState` across all namespaces AND flags whether the `"plan"` namespace (RFC-025 `PlanToolkit`) is present so the UI renders an interactive checklist alongside raw JSON!

3. **Context / Compaction & Branch Tree Inspector (`contextInspector`)**:
   - Finds the latest `CompactionEntry` on the active branch:
     - Marks entries strictly before `firstKeptEntryId` as `archived` (kept on disk for audit/fork/rewind, excluded from active LLM context) and entries from `firstKeptEntryId` onward as `activeWindow`.
     - Lists all `CompactionEntry` summaries (`id`, `timestamp`, `summary`, `firstKeptEntryId`, `tokensBefore`).
     - Computes `contextTokensEstimate` via `ContextPipeline.estimateBranchContextTokens(branch)` alongside `modelContextWindow` for a live utilization bar.
   - Builds `branchTree` from `sessionStore.getAllEntries(sessionId)`:
     - Each node contains `{ id, parentId, entryType, timestamp, label, onActiveBranch, isLeaf, canRewind: true }`.
     - Enables developers to inspect alternate branches created after a previous rewind, click any historical node to **Rewind** (`POST .../rewind`) or **Fork** (`POST .../fork`), or click **Compact Now** (`POST .../compact`).

4. **Active `AgentProfile` & Handoff Timeline (`handoffTimeline`)**:
   - Reads `SessionProjection.activeProfile()` and runtime's configured `AgentRuntime.profiles()` / `defaultProfileId()`.
   - Emits every `ProfileChangeEntry` on the branch (`entryId`, `timestamp`, `previousProfileId`, `profileId`, `reason`, `sticky`) so multi-persona handoffs (RFC-025) are immediately traceable alongside the messages and tools executed under each specialist!

5. **Pending HITL Approval Inspector (`pendingApprovals`)**:
   - Unifies both OpenHusky HITL modes into one consistent UI contract:
     - **Mode A (`ApprovalMode.BLOCKING`)**: inspects active pending approval requests in the agent's `AgUiApprovalBroker` matching `sessionId`.
     - **Mode B (`ApprovalMode.SUSPEND`)**: inspects `SessionProjection.activePendingApproval()` (`PendingApprovalEntry` with `status == "PENDING"`).
   - Each pending approval exposes `approvalId`, `mode` (`"BLOCKING"` | `"SUSPEND"`), `runId`, `toolCallId`, `toolName`, `argumentsJson`, `reason`, and `editableArguments: true`.
   - `POST /api/agents/{agent}/sessions/{sessionId}/approvals/{approvalId}` parses the body via `AgUiHttpProtocol.parseApproveRequest(...)` (reusing exact `modifiedArguments` / `modifiedArgumentsJson` validation!):
     - For `BLOCKING`: resolves via `AgUiRunner.approve(approvalId, decision, principal)` and returns `200 OK { "resolved": true }`.
     - For `SUSPEND`: resumes via `AgUiRunner.resumeApprovalSequenced(...)` — returning SSE (`text/event-stream`) when the UI streams the resumed turn, or JSON (`200 OK`) when `Accept: application/json` is specified!

#### 5.3.3 One-Click EvalSet & Cassette Export (`DevUiEvalExportBridge`)

To keep `openhusky-eval` strictly `<optional>true</optional>` without breaking applications that only add `openhusky-devui`:

- `DevUiEvalExportBridge` checks class presence once at startup via `Class.forName("dev.openhusky.eval.SessionTrajectoryImporter", false, classLoader)` (and exposes a package-private constructor accepting `boolean available` for deterministic offline `501` testing without classloader hacks), referencing `DevUiEvalExporter` strictly inside guarded helper methods so the JVM never loads `DevUiEvalExporter` when `openhusky-eval` is absent:
  - `isAvailable()` drives `capabilities.evalExport` in `GET /api/meta`.
  - When available, delegates to a package-private helper `DevUiEvalExporter` (the **only** class in `extensions/openhusky-devui` permitted by ArchUnit to import `dev.openhusky.eval.*`):
    - **`exportCassette(sessionId, modelId, branch)`**: invokes `SessionTrajectoryImporter.fromBranch(sessionId, modelId, branch)` → `TrajectoryCodec.encode(cassette)` returning `application/x-ndjson` (`<sessionId>-cassette.jsonl`).
    - **`exportEvalSet(agentName, sessionId, modelId, branch)`**:
      - Converts each `UserMessage` turn in the active branch into an `EvalTurn`.
      - Extracts all observed tool calls into `EvalExpectation.expectedTools` (with `ToolMatchMode.IN_ORDER`).
      - Extracts the final `AssistantMessage.plainText()` as `EvalExpectation.referenceAnswer`.
      - Captures final projected state (if non-empty) as `expectedFinalState` and sets `cassettePath` hint to `"cassettes/" + sessionId + "-cassette.jsonl"` (with `replayMode: "LIVE"` so the exported JSON runs out of the box, or switches to `TOOL_REPLAY` once paired with the downloaded cassette!).
      - Serializes via `EvalSetLoader.toJson(evalSet)` returning `application/json` (`<sessionId>-evalset.json`).
  - When `openhusky-eval` is NOT on the classpath: throws `DevUiCapabilityUnavailableException` mapped cleanly to **HTTP `501 Not Implemented`** with JSON `{ "error": "Eval export requires optional dependency dev.openhusky:openhusky-eval on the classpath" }`.

---

### 5.4 Embedded Web UI Strategy (`src/main/resources/META-INF/openhusky/devui/`)

#### Design Decision: Self-Contained Zero-Build Vanilla ES Modules + CSS

We evaluated two approaches for shipping the embedded Web UI inside the published `dev.openhusky:openhusky-devui` Maven Central artifact:

| Dimension | Option A (Recommended): Self-Contained Zero-Build Vanilla ES Modules + CSS in `META-INF/openhusky/devui/` | Option B: Shared Vite + React + Tailwind Workspace with `openhusky-harness/web` |
| :--- | :--- | :--- |
| **Pure-JDK Build & CI** | **100% pure JDK** — zero Node/pnpm required to build, test, or patch the UI; zero bundle-staleness bugs in PRs. | Requires pnpm + Node 22 + committed prebuilt minified JS/CSS blobs; high PR merge conflict rate on hashed bundle filenames (`index-CO2BjRD5.js`). |
| **JAR Footprint & Security** | ~40–60 KB human-readable, auditable source; **0** npm transitive dependencies & **0** npm CVE churn. | ~350–500 KB minified React/Tailwind/Markdown bundle + lockfile maintenance burden. |
| **Base-Path Agnosticism** | Native relative `./api/...` and `./assets/...` paths work identically at `/` (standalone) and arbitrary Spring Boot paths (`/openhusky-ui/`, `/internal/ai-debug/`) with zero rebuild. | Vite SPA builds often require careful `base: './'` + router path handling to survive arbitrary servlet context + controller prefixes. |
| **Offline / Air-Gapped** | 100% zero-CDN, works offline out of the box. | Works offline once bundled, but dev loop needs npm registry. |
| **UX Richness** | Modern CSS Grid/Flexbox, custom properties (light/dark mode), native SVG Gantt waterfall, recursive collapsible JSON diff tree, streaming Markdown-lite renderer, zero-flicker incremental DOM updates. | Richer React ecosystem (`react-markdown`, `lucide-react`), valuable for Harness's complex coding IDE workbench, overkill for a lean DevUI inspector. |

**Decision**: Adopt **Option A (Zero-Build Vanilla ES Modules + CSS)** for `extensions/openhusky-devui`!
- Files live cleanly under `extensions/openhusky-devui/src/main/resources/META-INF/openhusky/devui/`:
  - `index.html` (semantic layout, CSP-friendly, zero CDN links, loads `./app.js` as `type="module"`)
  - `styles.css` (clean dark/light theme via CSS variables, responsive 3-pane workbench)
  - `favicon.svg`
  - `app.js` (bootstrap, capability-driven `GET ./api/meta`, agent switcher, routing/state store)
  - `api.js` (fetch + streaming `POST` SSE reader for AG-UI events, handles `401`/`403`/`429`/`501` cleanly)
  - `chat.js` (live AG-UI SSE chat view: streaming text/thinking, tool cards, **Citation cards**, **Plan progress bar/checklist**, **Handoff badges**, **HITL Approve / Edit JSON Args / Reject dialog**, Steer/Abort controls)
  - `inspector.js` (tabbed right drawer: **Trace Waterfall SVG/CSS Gantt**, **Step-by-Step State Diff**, **Context/Compaction & Branch Fork/Rewind Tree**, **Handoffs & Tools**, plus **Export EvalSet / Cassette** triggers)
- All DOM rendering uses `textContent` / safe DOM builders (strictly preventing XSS from untrusted LLM or tool output!).
- `DevUiStaticAssets` loads assets strictly from `META-INF/openhusky/devui/` (or optional `staticDirOverride` with `toRealPath()` containment jail), rejects `..` / `\` / `\0` with `400 Bad Request`, serves `Cache-Control: no-cache` on `index.html`, and redirects bare `basePath` (e.g., `/openhusky-ui` without trailing `/`) to `/openhusky-ui/` (`302`) so relative `./api/meta` and `./app.js` URLs always resolve accurately!

---

## 6. Part III: Optional Fail-Closed Spring Boot Starter Mount (`integrations/openhusky-spring-boot-starter`)

### 6.1 Dependency & ArchUnit Boundaries

- Add `<optional>true</optional>` dependency on `dev.openhusky:openhusky-devui` in `integrations/openhusky-spring-boot-starter/pom.xml`.
- Update `SpringStarterArchitectureGuardrailTest`:
  - `openHuskyPropertiesMustNotReferenceOptionalIntegrationTypes`: **ADD `"dev.openhusky.devui.."`** so `OpenHuskyProperties.DevUi` NEVER imports any class from `openhusky-devui`!
  - `springStarterMustNeverDependOnReactorNettySpringAiLangGraphTtlOrHarness`: keep `dev.openhusky.harness..`, `dev.openhusky.sandbox..`, `dev.openhusky.eval..`, `dev.openhusky.flow..` **strictly forbidden**!
  - `coreAndProtocolModulesMustNeverDependOnSpringOrSpringStarter`: add `"dev.openhusky.devui.."` (and `"dev.openhusky.eval.."`, `"dev.openhusky.flow.."`) to verify zero reverse contamination from Spring into any extension module.

### 6.2 Pure-JDK Configuration Properties (`OpenHuskyProperties.DevUi`)

Added as `private final DevUi devui = new DevUi();` on `OpenHuskyProperties` (prefix `openhusky.devui`):

| Property | Type | Default | Security / Behavioral Contract |
| :--- | :--- | :--- | :--- |
| `openhusky.devui.enabled` | `boolean` | **`false`** | **Fail-Closed**: DevUI auto-configuration NEVER activates unless explicitly set to `true`. |
| `openhusky.devui.path` | `String` | `"/openhusky-ui"` | Mount path under Spring MVC `DispatcherServlet` (normalized: leading `/`, no trailing `/`). |
| `openhusky.devui.allow-remote` | `boolean` | **`false`** | **Fail-Closed**: When `false`, requests whose socket peer (`request.getRemoteAddr()`) is non-loopback OR that carry proxy forwarding headers (`X-Forwarded-For`, `Forwarded`, `X-Real-IP`) are rejected with `403 Forbidden` (defeating reverse-proxy loopback spoofing!). |
| `openhusky.devui.allow-anonymous-remote` | `boolean` | **`false`** | **Fail-Closed**: If `allow-remote=true` AND no `SpringDevUiPrincipalResolver` / `SpringAgUiPrincipalResolver` bean exists, startup fails fast with `IllegalStateException` unless `allow-anonymous-remote=true` is explicitly opted in! |
| `openhusky.devui.read-only` | `boolean` | `false` | When `true`, disables all mutating routes (chat runs, steer/follow-up/abort, approvals, rewind, fork, compact, session create/delete) with `403 Forbidden` — ideal for staging inspection! |
| `openhusky.devui.heartbeat-interval` | `Duration` | `15s` | SSE keepalive comment interval for DevUI AG-UI runs. |
| `openhusky.devui.startup-timeout` | `Duration` | `30s` | Startup handshake timeout before returning HTTP 504. |
| `openhusky.devui.sse-timeout` | `Duration` | `30m` | `SseEmitter` timeout (`Duration.ZERO` = unlimited). |
| `openhusky.devui.max-request-body-bytes` | `int` | `4 MiB` | Bounded HTTP body protection (excess returns HTTP `413 Payload Too Large`). |

### 6.3 Auto-Configuration & Fail-Closed Request Guard Matrix

```java
@FunctionalInterface
public interface SpringDevUiPrincipalResolver {
    /**
     * Authenticates an incoming DevUI HTTP request.
     * Returning null is treated fail-closed as HTTP 401 Unauthorized.
     */
    Principal resolve(HttpServletRequest request) throws AgUiAuthException;
}
```

**`OpenHuskyDevUiMvcAutoConfiguration`** (registered in `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`):
- `@AutoConfiguration(after = {OpenHuskyAutoConfiguration.class, OpenHuskyAgUiAutoConfiguration.class})`
- `@ConditionalOnClass({DevUiApiService.class, DispatcherServlet.class, SseEmitter.class, RestController.class, HttpServletRequest.class})`
- `@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)`
- `@Conditional(OpenHuskyDevUiMvcAutoConfiguration.DevUiEnabledCondition.class)`:
  - `openhusky.enabled=true` (`matchIfMissing = true`)
  - `openhusky.devui.enabled=true` (**`matchIfMissing = false` — strictly opt-in!**)
  - Requires `OpenHuskyAgentRegistry` or single `AgentRuntime` bean.
- **Zero-Duplicate Runner Sharing**:
  - Builds `DevUiApiService` from `OpenHuskyAgentRegistry` (or wraps single `AgentRuntime` as `"default"`).
  - If `OpenHuskyAgUiRunnerRegistry` is already registered (via `OpenHuskyAgUiAutoConfiguration`), reuses its `AgUiRunner`s so active SSE runs, `AgUiApprovalBroker`, and `EventStreamLog` are 100% shared between production AG-UI endpoints and DevUI!
  - Otherwise creates DevUI-scoped `AgUiRunner`s cleanly and registers a `DisposableBean` / `destroyMethod = "close"` hook to release listeners on shutdown.
- **Principal Resolver Precedence**:
  1. `SpringDevUiPrincipalResolver` bean (if present)
  2. Fallback to `SpringAgUiPrincipalResolver` bean (if present)
  3. No resolver: permitted ONLY on direct loopback (`allow-remote=false`) OR if `allow-remote=true` AND `allow-anonymous-remote=true` (otherwise startup fails fast with clear `IllegalStateException`).

**Request-Time Fail-Closed Guard Matrix in `OpenHuskyDevUiMvcController`**:

| `allow-remote` | Principal Resolver Present? | Request Source | Outcome |
| :--- | :--- | :--- | :--- |
| `false` (default) | No | Direct `127.0.0.1` / `::1` (no proxy headers) | Allowed (`Principal.anonymous()`) |
| `false` (default) | No | Non-loopback IP OR has `X-Forwarded-For` / `Forwarded` / `X-Real-IP` | **`403 Forbidden`** |
| `false` (default) | Yes | Direct `127.0.0.1` / `::1` | Must pass Principal Resolver (`401`/`403` on fail) |
| `false` (default) | Yes | Non-loopback IP or proxy-forwarded | **`403 Forbidden`** (defense in depth) |
| `true` | Yes | Any IP | Must pass Principal Resolver (`401`/`403` on fail) |
| `true` | No (`allow-anonymous-remote=false`) | *(Blocked at Spring Boot startup!)* | `IllegalStateException` |
| `true` | No (`allow-anonymous-remote=true`) | Any IP (startup logs `WARN` banner) | Allowed (`Principal.anonymous()`) |

- **SSE Streaming in `OpenHuskyDevUiMvcController`**:
  - Reuses `SpringMvcSseBridge` directly (identical `ReentrantLock` writes, activity-suppressed heartbeats, `X-Accel-Buffering: no`, HTTP 413 body limit, HTTP 429 `Retry-After` mapping, and `DETACH`/`ABORT` disconnect handling as `OpenHuskyAgUiMvcController`).
- **Session Isolation**:
  - Every `DevUiApiService` call receives the authenticated `Principal`, so `runtime.listSessions(principal, query)` and `sessionAccessPolicy.permits(header, principal)` enforce multi-tenant isolation automatically even inside DevUI!

---

## 7. Security, Concurrency & Resource Bounds

| Risk Area | Mitigation Enforced by RFC-026 |
| :--- | :--- |
| **Accidental Public DevUI Exposure** | Standalone binds `127.0.0.1` by default; Spring Boot defaults `openhusky.devui.enabled=false` & `allow-remote=false`; non-loopback or proxy-forwarded requests rejected with `403`; remote anonymous mode requires explicit double opt-in. |
| **Static Asset Path Traversal** | `DevUiStaticAssets` rejects `..`, `\`, `\0`, URL-encoded traversal, and validates `toRealPath().startsWith(realRoot)` when `staticDirOverride` is used. |
| **XSS in HTML Eval Reports & DevUI** | `HtmlEvalReportRenderer` escapes all dynamic values (`escapeHtml` + JSON-in-script escaping) and sets strict `<meta Content-Security-Policy>`. DevUI JS uses `textContent` / safe DOM APIs instead of raw `innerHTML` for untrusted LLM/tool text. |
| **LLM Judge Prompt Injection** | Untrusted user prompts, tool outputs, and assistant responses are fenced inside XML tags with closing-tag escaping and explicit anti-injection system instructions; strict JSON Schema + range validation + Fail-Closed verdict on parse/provider errors. |
| **Eval Cassette Path Traversal & Side Effects** | `EvalSetRunner` confines relative `cassettePath`s inside `baseDir` by default; clears live `ToolProvider`s and installs `ReplayToolInterceptor` so real tools cannot fire during replay. |
| **Secret Leakage in DevUI** | `/api/meta` only exposes non-secret metadata (`modelId`, `provider`, `tools`, `profiles`, `approvalMode`); never serializes API keys, `RequestAuth`, `LlmClient`, or DB credentials. |
| **Virtual Thread Pinning & Leaks** | Zero `synchronized` across blocking I/O; all concurrency via `HuskyExecutors` + `ReentrantLock`; bounded `Semaphore` concurrency in `EvalSetRunner`; `try/finally` closes derived trial runtimes; `OpenHuskyDevUi.close()` drains & shuts down HTTP server and owned executors without closing caller `AgentRuntime`s. |

---

## 8. Detailed Implementation Plan & File Inventory

### Phase 1: `extensions/openhusky-eval` Closed-Loop Upgrades
- **Modify**:
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/TrajectoryGrader.java` (detail-preserving `and(...)`, add `all(...)`)
  - `extensions/openhusky-eval/src/test/java/dev/openhusky/eval/EvalArchitectureGuardrailTest.java` (forbid `dev.openhusky.devui..`)
- **Add**:
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/LlmJudgeGrader.java`
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/ReplayMode.java`
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/EvalTurn.java`
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/EvalExpectation.java`
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/EvalSetCase.java`
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/EvalSet.java`
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/EvalSetLoader.java`
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/EvalSetRunner.java`
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/EvalSetReport.java` (contains `EvalSetSummary`, `EvalSetCaseReport`, `EvalSetTrialSummary`, `RecordedToolCallSummary`)
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/EvalSetDiff.java`
  - `extensions/openhusky-eval/src/main/java/dev/openhusky/eval/HtmlEvalReportRenderer.java`

### Phase 2: `extensions/openhusky-devui` (NEW Maven Module)
- **Modify**:
  - `pom.xml` (add `<module>extensions/openhusky-devui</module>` + `<dependencyManagement>` for `openhusky-devui` and `openhusky-flow`)
  - `openhusky-bom/pom.xml` (add `openhusky-devui`)
  - `extensions/openhusky-flow/src/test/java/dev/openhusky/flow/FlowArchitectureGuardrailTest.java` (forbid `dev.openhusky.devui..`)
  - `AGENTS.md` (update module diagram & invariants)
- **Add**:
  - `extensions/openhusky-devui/pom.xml`
  - `extensions/openhusky-devui/src/main/java/dev/openhusky/devui/OpenHuskyDevUi.java`
  - `extensions/openhusky-devui/src/main/java/dev/openhusky/devui/DevUiApiService.java`
  - `extensions/openhusky-devui/src/main/java/dev/openhusky/devui/DevUiSessionInspector.java`
  - `extensions/openhusky-devui/src/main/java/dev/openhusky/devui/DevUiDtos.java` (immutable view records: `MetaDto`, `AgentInfoDto`, `SessionDetailDto`, `WaterfallSpanDto`, `StatePatchDiffDto`, `ContextInspectorDto`, `BranchTreeNodeDto`, `HandoffTimelineDto`, `PendingApprovalDto`, `ExportPayload`)
  - `extensions/openhusky-devui/src/main/java/dev/openhusky/devui/DevUiExceptions.java` (`DevUiNotFoundException`, `DevUiReadOnlyException`, `DevUiCapabilityUnavailableException`)
  - `extensions/openhusky-devui/src/main/java/dev/openhusky/devui/DevUiEvalExportBridge.java` (+ package-private `DevUiEvalExporter.java` isolating optional `openhusky-eval` imports)
  - `extensions/openhusky-devui/src/main/java/dev/openhusky/devui/DevUiStaticAssets.java`
  - `extensions/openhusky-devui/src/main/java/dev/openhusky/devui/DevUiJdkHttpServer.java`
  - `extensions/openhusky-devui/src/main/resources/META-INF/openhusky/devui/{index.html,styles.css,favicon.svg,app.js,api.js,chat.js,inspector.js}`
  - `extensions/openhusky-devui/src/test/java/dev/openhusky/devui/DevUiArchitectureGuardrailTest.java`

### Phase 3: `integrations/openhusky-spring-boot-starter` Optional Fail-Closed Mount
- **Modify**:
  - `integrations/openhusky-spring-boot-starter/pom.xml` (add `<optional>true</optional>` `openhusky-devui`)
  - `integrations/openhusky-spring-boot-starter/src/main/java/dev/openhusky/spring/OpenHuskyProperties.java` (add pure-JDK `DevUi` nested class)
  - `integrations/openhusky-spring-boot-starter/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` (register `OpenHuskyDevUiMvcAutoConfiguration`)
  - `integrations/openhusky-spring-boot-starter/src/test/java/dev/openhusky/spring/SpringStarterArchitectureGuardrailTest.java`
- **Add**:
  - `integrations/openhusky-spring-boot-starter/src/main/java/dev/openhusky/spring/SpringDevUiPrincipalResolver.java`
  - `integrations/openhusky-spring-boot-starter/src/main/java/dev/openhusky/spring/OpenHuskyDevUiMvcAutoConfiguration.java`
  - `integrations/openhusky-spring-boot-starter/src/main/java/dev/openhusky/spring/OpenHuskyDevUiMvcController.java`

---

## 9. Comprehensive Offline Verification Plan (100% Pure JDK, JDK 17 & 21)

Every test below runs offline in `./mvnw -B -ntp verify` using fake/mock `LlmProvider`s, JDK `HttpClient`, and Spring Boot `MockMvc` / `ApplicationContextRunner`:

1. **`extensions/openhusky-eval` Tests**:
   - `LlmJudgeGraderTest`:
     - All 3 presets (`rubric`, `responseEquivalence`, `hallucinationCheck` verifying tool outputs & `Citation` grounding).
     - Odd majority voting (`votes = 3`: `2 pass / 1 fail` → PASS with median score; `1 pass / 2 fail` → FAIL; even `votes = 2` rejected with `IllegalArgumentException`).
     - Fast-fail chaining (`deterministic.and(llmJudge)` and `TrajectoryGrader.all(...)` verify `judgeCallCount == 0` when deterministic check fails, and merged `details["stages"]` when both pass).
     - Fail-Closed handling: malformed JSON, out-of-range score (`1.5`, `-0.1`, `NaN`), empty response, provider exception, timeout via `AbortSignal`, and Markdown-fenced JSON fallback.
     - Prompt-injection XML escaping (`</assistant_response>` inside evaluated text).
   - `EvalSetLoaderAndRunnerTest`:
     - JSON round-trip (`EvalSetLoader.fromJson` / `toJson` / `fromPath` / `fromResource`), duplicate ID rejection, invalid regex fail-fast, cassette path-traversal rejection.
     - Multi-turn execution with `stateSeed`, `expectedFinalState` (including `null` key-absence check!), `expectedTools`, `forbiddenTools`, `requiredSubstrings`, `forbiddenSubstrings`, `requiredRegexes`, `maxSteps`, `maxTotalTokens`, `maxDurationMs`.
     - Offline `TOOL_REPLAY` and `FULL_OFFLINE` cassette execution verifying **0 invocations** of real `AgentTool.execute()` and **0 invocations** of cleared live `ToolProvider`s.
     - Fail-Closed missing judge check (`skipLlmJudge=false` throws; `skipLlmJudge=true` runs deterministic stages and flags metadata).
     - `EvalSetReport` JSON round-trip (`toJson` / `fromJson`), p50/p95 latency calculation, `pass@k` & `pass^k`, and `EvalSetDiff.compute` classification (`REGRESSION`, `IMPROVEMENT`, `UNCHANGED_PASS`, `UNCHANGED_FAIL`, `ADDED`, `REMOVED`).
   - `HtmlEvalReportRendererTest`:
     - Single report & A/B Diff HTML generation verifying zero external CDN/URL asset tags (`http://`, `https://` in `<script>`/`<link>`), strict CSP `<meta>`, XSS payload neutralization (`<script>alert(1)</script>`, `</script>` inside reasoning/tool outputs), and visible Regression/Improvement sections.
   - `EvalArchitectureGuardrailTest`: passes with `dev.openhusky.devui..` forbidden.

2. **`extensions/openhusky-devui` Tests**:
   - `DevUiArchitectureGuardrailTest`: enforces all forbidden package rules + optional `openhusky-eval` containment in `DevUiEvalExportBridge` + transport isolation of `DevUiApiService`.
   - `DevUiSessionInspectorTest`:
     - Trace Waterfall Gantt accuracy (TTFT + generation + tool spans + handoff + compaction + approval wait, zero OTel).
     - Step-by-step `StatePatchEntry` JSON diff (`ADD`, `REPLACE`, `REMOVE` with null deletion, plus `plan` namespace detection).
     - Context/Compaction split (`activeWindow` vs `archived`) & multi-branch tree after rewind + fork.
     - Handoff timeline (`ProfileChangeEntry`) & Citation extraction from `ToolMessage.metadata()["toolDetails"]`.
   - `OpenHuskyDevUiIntegrationTest` (live ephemeral `127.0.0.1:0` JDK `HttpServer` + JDK `HttpClient`):
     - `GET /api/meta` (multi-agent switcher, capabilities, zero leaked secrets), static UI assets (`/`, `/app.js`, `/styles.css`, path traversal `400`).
     - Live AG-UI SSE chat run (`POST /api/agents/{agent}/agui/run`) + `steer` + `abort`.
     - End-to-end HITL approval with **modified tool arguments** in both `ApprovalMode.BLOCKING` and `ApprovalMode.SUSPEND`.
     - Session `rewind`, `fork`, `compact`, `delete`, and `readOnly=true` returning `403` on all mutating routes.
     - Non-loopback bind Fail-Closed rejection (`0.0.0.0` without `allowRemote`/`principalResolver` throws `IllegalStateException`).
     - One-click `GET .../export/evalset` (validates loadable by `EvalSetLoader.fromJson`!) and `GET .../export/cassette` (validates decodable by `TrajectoryCodec.decode`!), plus simulated classpath-absent `501 Not Implemented` test!

3. **`integrations/openhusky-spring-boot-starter` Tests**:
   - `OpenHuskyDevUiMvcAutoConfigurationTest` (`WebApplicationContextRunner` + `MockMvc`):
     - Disabled by default when `openhusky.devui.enabled` is omitted (`DevUiApiService` & `OpenHuskyDevUiMvcController` beans absent!).
     - Enabled with `openhusky.devui.enabled=true`: mounts static UI (`/openhusky-ui` → `302` → `/openhusky-ui/`), `/openhusky-ui/api/meta` exposing all multi-agent `OpenHuskyAgentRegistry` agents, AG-UI SSE run via `SpringMvcSseBridge`, HITL approve, rewind, and export.
     - Fail-Closed security matrix: non-loopback `remoteAddr` → `403`; loopback with `X-Forwarded-For` header when `allow-remote=false` → `403`; `allow-remote=true` without principal resolver → startup failure; `allow-remote=true` + `SpringDevUiPrincipalResolver` → enforces auth (`401`/`200`); `read-only=true` → `403` on mutations.
   - `SpringStarterArchitectureGuardrailTest`: verifies `OpenHuskyProperties` never references `dev.openhusky.devui..`, and core/extensions never depend on Spring.

---

## 10. Coordinator Sign-Off & Locked Decisions

All three design decisions below are **Approved** for implementation:
1. **Option A Approved**: Self-contained zero-build, zero-CDN Vanilla ES Modules + CSS in `META-INF/openhusky/devui/`.
2. **Optional `openhusky-eval` Scope Approved**: `<optional>true</optional>` isolated behind `DevUiEvalExportBridge`/`DevUiEvalExporter` (ArchUnit enforced, returns `501` when absent).
3. **`EvalSetDiff` Gate Metric Approved**: Defaults to `GateMode.PASS_POWER_K` with additive `compute(baseline, candidate, GateMode)` overload supporting `GateMode.PASS_AT_K`.
4. **Spring Boot Bare-Path Redirect**: Redirect bare mount path to `request.getRequestURI() + "/"` so custom `server.servlet.context-path` deployments resolve relative `./api/*` assets cleanly.
