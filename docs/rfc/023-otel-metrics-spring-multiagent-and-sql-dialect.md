# RFC-023: OTel GenAI Metrics, Spring Boot Multi-Model / Multi-Agent / Standalone JDBC Auto-Configuration & Extensible `SqlDialect` SPI

- **Status**: Implemented (Accepted on `0.6.1-SNAPSHOT`)
- **Target Version**: `0.7.0` (developing on `0.6.1-SNAPSHOT`, Wave 1 / P0 Capstone)
- **Affected Modules**:
  - `protocols/openhusky-otel` (`OpenHuskyOtelConfig`, `OtelMetrics`, `OtelRunState`, `OtelLlmInterceptor`, `OpenHuskyOtel`)
  - `integrations/openhusky-spring-boot-starter` (`pom.xml`, `OpenHuskyProperties`, `OpenHuskyJdbcSessionAutoConfiguration`, `OpenHuskyAutoConfiguration`, `OpenHuskyClusterAutoConfiguration`, `OpenHuskyOtelAutoConfiguration`, `OpenHuskyModelRegistry`, `OpenHuskyAgentRegistry`, `NamedAgentRuntimeCustomizer`, `OpenHuskyTools`, `OpenHuskyAgUiAutoConfiguration`, `OpenHuskyAgUiRunnerRegistry`, `OpenHuskyAgUiMvcAutoConfiguration`, `OpenHuskyAgUiMvcController`, `OpenHuskyA2aAutoConfiguration`, `OpenHuskyA2aRunnerRegistry`, `OpenHuskyA2aMvcAutoConfiguration`, `OpenHuskyA2aMvcController`, `OpenHuskyMcpAutoConfiguration`, `OpenHuskySkillsAutoConfiguration`, `OpenHuskyMicrometerAutoConfiguration`, `AutoConfiguration.imports`)
  - `cluster/openhusky-session-jdbc` (`SqlDialect`, `JdbcDialect`, `JdbcSessionSchema`, `JdbcSessionStore`, `JdbcSessionQueryExecutor`, `META-INF/openhusky/sql/{postgresql,mysql}/V1__openhusky_session.sql`)
  - `cluster/openhusky-cluster-jdbc` (`JdbcClusterSchema`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcNudgeDispatcher`, `JdbcBackgroundTaskStore`, `JdbcScheduleStore`, `JdbcEventStreamLog`, `JdbcA2aTaskStore`, `META-INF/openhusky/sql/{postgresql,mysql}/V{1,2,3}__openhusky_*.sql`)
- **Hard Invariants (Enforced by ArchUnit)**:
  - **Zero new dependencies in `openhusky-otel`, `openhusky-session-jdbc`, and `openhusky-cluster-jdbc`**: `openhusky-otel` MUST reuse existing `io.opentelemetry:opentelemetry-api` (`Meter`) and NEVER depend on Micrometer, Spring, or `opentelemetry-sdk` in main scope. `openhusky-session-jdbc` and `openhusky-cluster-jdbc` MUST remain pure JDK JDBC (`java.sql.*` / `javax.sql.*`).
  - **Strict Optionality & Zero Framework Contamination in `openhusky-spring-boot-starter`**: New starter integrations (`openhusky-mcp`, `openhusky-skills`, `io.micrometer:micrometer-core`) MUST be `<optional>true</optional>`. Starter MUST NEVER depend on Reactor, Netty, Spring AI, LangGraph4j, `TransmittableThreadLocal`, `openhusky-harness`, `openhusky-sandbox`, or `openhusky-eval`. `OpenHuskyProperties` MUST NEVER reference any optional integration class (`dev.openhusky.otel.*`, `dev.openhusky.mcp.*`, `dev.openhusky.skills.*`, `dev.openhusky.session.jdbc.*`, `io.micrometer.*`, etc.).
  - **JDK 17 Compilation Baseline + Automatic JDK 21+ Virtual Threads**: All concurrency MUST route through `HuskyExecutors` + `ReentrantLock` (zero `synchronized` across blocking I/O; zero direct JDK 18–21+ APIs).
  - **100% Backward Compatibility**: All existing constructors (`OpenHuskyOtelConfig` 4-arg and 7-arg), single-provider/single-agent Spring Boot configurations (`openhusky.provider.*`, single `@Autowired AgentRuntime`/`LlmClient`/`ModelSpec`, `openhusky.cluster.mode=jdbc`), `JdbcDialect` enum usages, and existing root-level SQL scripts MUST continue to compile and pass without modification.

---

## 1. Motivation & Problem Statement

As the final Wave 1 / P0 capstone before `0.7.0`, RFC-023 closes three concrete production-operations gaps that remain after RFC-020 (Dynamic Tooling & Multi-Tenant MCP), RFC-021 (Cloud Gateways, `DocumentBlock`, `ModelCatalog`), and RFC-022 (Guardrails & Tenant Quotas):

1. **Observability Gap — Tracing Without Metrics (`protocols/openhusky-otel`)**:
   - `openhusky-otel` currently emits OpenTelemetry GenAI Spans (`invoke_agent`, `chat`, `execute_tool`) and lifecycle Span Events, but emits **zero OTel `Meter` metrics**.
   - Production SRE teams cannot build low-cost Prometheus/Grafana dashboards or SLO alerts on TTFT p95/p99, token burn by type (`input`/`output`/`cache_read`/`cache_creation`), tool failure rates, in-flight HITL approval backlog, approval wait time, doom-loop triggers, RFC-022 guardrail/quota triggers, run termination distributions, or LLM retry storms without tail-sampling spans.
   - Furthermore, naive span-to-metric conversion risks **cardinality explosions** (putting `session_id`, `run_id`, `tenant_id`, or raw error strings onto metric labels) and **gauge leaks** when runs abort or suspend (`ApprovalMode.SUSPEND`) mid-approval.

2. **Spring Boot Enterprise Wiring Gap (`integrations/openhusky-spring-boot-starter`)**:
   - **Coupled JDBC Session Persistence**: `JdbcSessionStore` is currently auto-configured *only* inside `OpenHuskyClusterAutoConfiguration` when `openhusky.cluster.mode=jdbc`. Single-node Spring Boot services that want PostgreSQL/MySQL session durability without multi-pod lease/control-plane tables cannot select `openhusky.session.store=jdbc`.
   - **Single-Provider / Single-Model / Single-Agent Assumption**: Real production services routinely route between multiple models (e.g., `smart` Claude with OpenAI `FallbackProvider` failover + `fast` GPT-4.1-mini), switch models mid-session across pods (requiring `ModelBindingResolver`), and host multiple domain-isolated `AgentRuntime` instances (e.g., `support`, `billing`, `coder`) with scoped `@OpenHuskyTools` and independent `/agui/{agentName}/*` and `/a2a/{agentName}` endpoints.
   - **Unwired Core & Optional Features**: `AgentRuntime.Builder.eagerToolExecution` (RFC-016), full `OpenHuskyOtelConfig` properties (RFC-017/RFC-023), RFC-021 cloud providers (`volcengine-ark`, `azure-openai`, `vertex-ai-express`), and optional outer modules (`openhusky-mcp`, `openhusky-skills`, Micrometer `/actuator/prometheus`) currently require boilerplate manual `@Bean` wiring.

3. **Closed JDBC Dialect & Manual MySQL DDL Editing (`cluster/openhusky-session-jdbc`, `cluster/openhusky-cluster-jdbc`)**:
   - `JdbcDialect` is currently a closed `enum` (`POSTGRESQL`, `MYSQL`, `H2`), with several store classes hardcoding `dialect == JdbcDialect.POSTGRESQL` (`JdbcSessionStore`, `JdbcNudgeDispatcher`), `dialect != JdbcDialect.MYSQL` (`JdbcScheduleStore`), or literal `LIMIT ? OFFSET ?` / `FOR UPDATE` / `FALSE` / `TRUE` / `SELECT CURRENT_TIMESTAMP` SQL fragments. Enterprise teams deploying on Oracle, SQL Server, Dameng (DM8), OceanBase, or KingbaseES cannot plug in a custom dialect without forking OpenHusky.
   - Packaged migration scripts (`META-INF/openhusky/sql/V1~V3`) currently ship only PostgreSQL/H2 syntax with comments instructing MySQL 8+ operators to manually search-and-replace `GENERATED BY DEFAULT AS IDENTITY`, `TEXT`, `TIMESTAMP`, and `CREATE INDEX IF NOT EXISTS` — creating friction and human error in Flyway/Liquibase pipelines.

### Architectural Four-Quadrant Boundary

- **Core/Protocol/Cluster Zero-Dependency Enhancements**:
  - `protocols/openhusky-otel`: Pure `opentelemetry-api` `Meter` metrics (`OtelMetrics`), 0 new Maven dependencies.
  - `cluster/openhusky-session-jdbc` & `cluster/openhusky-cluster-jdbc`: `SqlDialect` SPI + `ServiceLoader` discovery + `JdbcDialect implements SqlDialect` + dialect-specific `postgresql/` & `mysql/` V1–V3 migration scripts, 0 new Maven dependencies.
- **Optional Spring Boot Starter Wiring (`<optional>true</optional>` in `openhusky-spring-boot-starter/pom.xml`)**:
  - Standalone `OpenHuskyJdbcSessionAutoConfiguration`, `OpenHuskyModelRegistry`, `OpenHuskyAgentRegistry`, multi-agent AG-UI/A2A MVC routing, `OpenHuskyMcpAutoConfiguration`, `OpenHuskySkillsAutoConfiguration`, `OpenHuskyMicrometerAutoConfiguration`.
- **Left to Caller via SPI**:
  - Commercial/domestic database dialects (Oracle, SQL Server, DM8, OceanBase, KingbaseES) plugged via `META-INF/services/dev.openhusky.session.jdbc.SqlDialect` or `.dialect(customDialect)` / `@Bean SqlDialect`.
  - Dynamic cloud IAM credential providers (`RequestAuth` Spring beans for Azure Entra ID / GCP ADC) referenced via `auth-bean`.
- **Deliberately Out of Scope (Enforced by ArchUnit)**:
  - **NEVER** auto-configure `AgentSandbox` (L0–L4 arbitrary command/container execution requires explicit security review in application code) or `openhusky-eval` (offline CI/regression harness).
  - **NEVER** pull Micrometer or Spring into `protocols/openhusky-otel`.

---

## 2. High-Level Architecture Overview

```text
┌───────────────────────────────────────────────────────────────────────────────────────┐
│ Pillar 1: protocols/openhusky-otel (0 new deps — opentelemetry-api Tracer + Meter)    │
│                                                                                       │
│   OpenHuskyOtel.install(builder, otel, config)                                        │
│     ├─ Tracer -> invoke_agent / chat / execute_tool Spans + Span Events (unchanged)   │
│     └─ Meter  -> OtelMetrics (strict low-cardinality allowlist, NO session/run/tenant)│
│                  • GenAI SemConv: token.usage, operation.duration, time_to_first_chunk│
│                  • OpenHusky: tool.*, hitl.* (leak-free), guardrail.*, quota.*,       │
│                               run.completed, llm.retries                              │
│   OtelLlmInterceptor (standalone) -> shares OtelMetrics; ContextKey dedup guard       │
└───────────────────────────────────────────────────────────────────────────────────────┘

┌───────────────────────────────────────────────────────────────────────────────────────┐
│ Pillar 2: integrations/openhusky-spring-boot-starter (100% single-bean compatible)    │
│                                                                                       │
│  [Infrastructure — shared across all agents]                                          │
│    OpenHuskyJdbcSessionAutoConfiguration  (store=jdbc OR cluster.mode=jdbc)           │
│    OpenHuskyClusterAutoConfiguration      (reuses SessionStore; honors SqlDialect)    │
│    OpenHuskyOtelAutoConfiguration         (full config; per-agent gen_ai.agent.name)  │
│    OpenHuskyMicrometerAutoConfiguration   (optional; auto when OTel metrics inactive) │
│    OpenHuskyMcpAutoConfiguration          (optional; McpToolkit as ToolProvider!)     │
│    OpenHuskySkillsAutoConfiguration       (optional; SkillRegistry + PromptComposer)  │
│                                                                                       │
│  [Model Plane]                                                                        │
│    openhusky.provider.* (legacy) OR openhusky.providers.* + openhusky.models.*        │
│      └─► OpenHuskyModelRegistry (FallbackProvider auto-wiring)                        │
│            ├─ @Primary LlmClient & @Primary ModelSpec (for default model)             │
│            └─ Default ModelBindingResolver Bean (cross-pod hot-switch recovery!)      │
│                                                                                       │
│  [Agent Plane]                                                                        │
│    Single Agent (legacy) OR openhusky.agents.<name>.* + @OpenHuskyTools(agents=...)   │
│      └─► OpenHuskyAgentRegistry (shared SessionStore/Cluster/Quota/Guardrails)        │
│            ├─ @Primary AgentRuntime (when default agent exists)                       │
│            ├─ Unified SmartLifecycle (parallel bounded gracefulShutdownTimeout)       │
│            ├─ OpenHuskyAgUiRunnerRegistry -> /agui/* & /agui/{agentName}/* (401->404) │
│            └─ OpenHuskyA2aRunnerRegistry  -> /a2a & /a2a/{agentName} + AgentCards     │
└───────────────────────────────────────────────────────────────────────────────────────┘

┌───────────────────────────────────────────────────────────────────────────────────────┐
│ Pillar 3: cluster/openhusky-session-jdbc & cluster/openhusky-cluster-jdbc             │
│                                                                                       │
│   <<interface>> SqlDialect  ◄── ServiceLoader<SqlDialect> (Oracle / MSSQL / DM8 / ..) │
│         ▲                                                                             │
│         └── enum JdbcDialect { POSTGRESQL, MYSQL, H2 }  (100% source & binary compat) │
│                                                                                       │
│   META-INF/openhusky/sql/                                                             │
│     ├── V1__openhusky_session.sql  &  V1~V3__openhusky_*.sql  (retained compat)       │
│     ├── postgresql/  (PG 13+ native, ready for Flyway/Liquibase)                      │
│     └── mysql/       (MySQL 8.0+ InnoDB utf8mb4, LONGTEXT, TIMESTAMP(6), ready to run)│
└───────────────────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Deliverable 1 — OTel GenAI Metrics (`protocols/openhusky-otel`)

### 3.1 Dependency Verification (Zero New Dependencies)

- **Main scope** (`protocols/openhusky-otel/pom.xml`): `io.opentelemetry:opentelemetry-api:1.49.0` already contains the complete Metrics API (`io.opentelemetry.api.metrics.Meter`, `LongCounter`, `LongUpDownCounter`, `LongHistogram`, `DoubleHistogram`, `setExplicitBucketBoundariesAdvice`). **Zero `pom.xml` changes are required.**
- **Test scope**: `io.opentelemetry:opentelemetry-sdk-testing:1.49.0` (already declared in `test` scope) transitively includes `io.opentelemetry:opentelemetry-sdk-metrics:1.49.0` (`SdkMeterProvider`, `InMemoryMetricReader`, `MetricData`).
- **ArchUnit Guardrail**: `OtelArchitectureGuardrailTest` remains unchanged and additionally guarantees zero `io.micrometer..` or `org.springframework..` dependencies ever enter `dev.openhusky.otel..`.

### 3.2 `OpenHuskyOtelConfig` Backward-Compatible Upgrade

Add an 8th record component `boolean metricsEnabled` (default `true`) while preserving **both** legacy constructors (`4-arg` from `0.4.0` and `7-arg` from `0.5.0`) for **100% source and binary compatibility**:

```java
public record OpenHuskyOtelConfig(
        String agentName,
        boolean captureContent,
        boolean recordLifecycleSpanEvents,
        boolean emitLegacyGenAiSystem,
        ContentCaptureMode contentCaptureMode,
        int maxCapturedChars,
        Function<String, String> trajectoryUriResolver,
        boolean metricsEnabled
) {
    // Existing 4-arg constructor (0.4.0) -> delegates with metricsEnabled = true
    public OpenHuskyOtelConfig(
            String agentName,
            boolean captureContent,
            boolean recordLifecycleSpanEvents,
            boolean emitLegacyGenAiSystem
    ) {
        this(agentName, captureContent, recordLifecycleSpanEvents, emitLegacyGenAiSystem,
                captureContent ? ContentCaptureMode.SPAN_ONLY : ContentCaptureMode.NO_CONTENT,
                DEFAULT_MAX_CAPTURED_CHARS, null, true);
    }

    // Backward-compatible 7-arg constructor (0.5.0) -> delegates with metricsEnabled = true
    public OpenHuskyOtelConfig(
            String agentName,
            boolean captureContent,
            boolean recordLifecycleSpanEvents,
            boolean emitLegacyGenAiSystem,
            ContentCaptureMode contentCaptureMode,
            int maxCapturedChars,
            Function<String, String> trajectoryUriResolver
    ) {
        this(agentName, captureContent, recordLifecycleSpanEvents, emitLegacyGenAiSystem,
                contentCaptureMode, maxCapturedChars, trajectoryUriResolver, true);
    }

    // Builder addition:
    // private boolean metricsEnabled = true;
    // public Builder metricsEnabled(boolean metricsEnabled) { ... }
}
```

### 3.3 Strict Low-Cardinality Metric Attribute Guardrail

Metric series cardinality grows multiplicatively with every attribute's distinct value count. `OtelMetrics` enforces a **strict allowlist** and **explicit denylist**:

- **FORBIDDEN on ALL metrics (NEVER attached)**:
  - `openhusky.session.id`, `gen_ai.conversation.id`
  - `openhusky.run.id`, `openhusky.trajectory.id`, `openhusky.trajectory.uri`
  - `gen_ai.tool.call.id`, `approval_id`
  - `openhusky.principal.id`, `openhusky.tenant.id` *(keep tenant/principal attribution on Spans/Logs; multi-tenant SaaS with 10k+ tenants would otherwise explode Prometheus/OTLP series)*
  - Raw prompts, completions, tool arguments/results, raw exception messages, or raw `ModelRetryScheduled.reason()` strings.

- **ALLOWED low-cardinality metric attributes**:

| Attribute Key | Type | Value Domain / Cardinality Bound |
| :--- | :--- | :--- |
| `gen_ai.operation.name` | `String` | `"chat"` |
| `gen_ai.provider.name` | `String` | Provider ID (`"openai"`, `"anthropic"`, `"google"`, `"azure-openai"`, `"vertex-ai"`, `"volcengine-ark"`, etc.) |
| `gen_ai.system` | `String` | Optional 1:1 mirror of `gen_ai.provider.name` emitted only when `config.emitLegacyGenAiSystem()` is `true` (adds 0 new series) |
| `gen_ai.request.model` | `String` | Configured model ID (bounded model catalog) |
| `gen_ai.response.model` | `String` | Response model ID when reported (falls back to request model) |
| `gen_ai.token.type` | `String` | Fixed enum: `"input"`, `"output"`, `"cache_read"`, `"cache_creation"` |
| `gen_ai.agent.name` | `String` | Attached only when `config.agentName() != null` (bounded agent roster) |
| `gen_ai.tool.name` | `String` | Registered tool name |
| `error.type` | `String` | Attached ONLY on failure: exception class name or `"model_error"` |
| `openhusky.tool.outcome` | `String` | Fixed enum: `"ok"`, `"tool_error"`, `"exception"` |
| `openhusky.tool.eager` | `Boolean` | `true` / `false` |
| `openhusky.approval.approved` | `Boolean` | `true` / `false` |
| `openhusky.termination.reason` | `String` | Fixed enum: `RunTerminationReason.name()` (12 values) |
| `openhusky.doom_loop.action` | `String` | Bounded action string from `DoomLoopDetected.action()` (normalized lowercase) |
| `openhusky.guardrail.direction` | `String` | Fixed enum: `"INPUT"`, `"OUTPUT"` |
| `openhusky.guardrail.action` | `String` | Fixed enum: `"MODIFY"`, `"BLOCK"` |
| `openhusky.guardrail.name` | `String` | Registered guardrail name (capped at 64 chars) |
| `openhusky.guardrail.code` | `String` | Bounded rule code (capped at 64 chars, blank -> `"UNKNOWN"`) |
| `openhusky.quota.type` | `String` | Bounded quota dimension (`"CONCURRENT_RUNS"`, `"RPM"`, `"TPM"`, `"DAILY_USD"`, etc.) |
| `openhusky.retry.reason` | `String` | Normalized fixed bucket: `"rate_limit"`, `"server_error"`, `"timeout"`, `"network"`, `"other"` (NEVER raw message!) |

### 3.4 Complete Metric Catalog

All instruments are created on `openTelemetry.getMeter(OpenHuskyOtel.INSTRUMENTATION_NAME)` (`"dev.openhusky.otel"`) when `config.metricsEnabled()` is `true`.

#### A. OTel GenAI Standard Client Metrics

| Metric Name | Instrument | Unit | Explicit Bucket Advice | Attributes | Recording Point |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `gen_ai.client.token.usage` | `LongHistogram` | `"{token}"` | `[1, 4, 16, 64, 256, 1024, 4096, 16384, 65536, 262144, 1048576, 4194304, 16777216, 67108864]` | `gen_ai.operation.name="chat"`, `gen_ai.provider.name`, (`gen_ai.system`), `gen_ai.request.model`, `gen_ai.response.model`, `gen_ai.token.type`, (`gen_ai.agent.name`) | Recorded per completed LLM step for each token bucket `> 0`: `input`, `output`, `cache_read`, `cache_creation`. |
| `gen_ai.client.operation.duration` | `DoubleHistogram` | `"s"` | `[0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28, 2.56, 5.12, 10.24, 20.48, 40.96, 81.92]` | Same as above + optional `error.type` on exception or `StopReason.ERROR` | Recorded in `finally` of every LLM step (`(endNanos - attemptStartNanos) / 1e9`). |
| `gen_ai.client.operation.time_to_first_chunk` | `DoubleHistogram` | `"s"` | `[0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28, 2.56, 5.12, 10.24, 20.48, 40.96]` | `gen_ai.operation.name="chat"`, `gen_ai.provider.name`, (`gen_ai.system`), `gen_ai.request.model`, (`gen_ai.agent.name`) | Recorded ONLY when a first stream chunk actually arrived (`firstTokenNanos > 0L`); never polluted with pre-stream HTTP 4xx/5xx failures. Reset cleanly on `RetryScheduled` so TTFT measures the winning attempt. |

#### B. OpenHusky Runtime & Governance Extension Metrics

| Metric Name | Instrument | Unit | Explicit Bucket Advice | Attributes | Recording Point |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `openhusky.tool.execution.duration` | `DoubleHistogram` | `"s"` | `[0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0]` | `gen_ai.tool.name`, `openhusky.tool.outcome`, `openhusky.tool.eager`, (`gen_ai.agent.name`) | `finally` of `OtelRunState.toolInterceptor()` (`(endNanos - execStartNanos) / 1e9`; excludes HITL approval wait). |
| `openhusky.tool.calls` | `LongCounter` | `"{call}"` | N/A | `gen_ai.tool.name`, `openhusky.tool.outcome` (`"ok"` / `"tool_error"` / `"exception"`), `openhusky.tool.eager`, (`gen_ai.agent.name`) | `finally` of `OtelRunState.toolInterceptor()`. |
| `openhusky.hitl.approvals.pending` | `LongUpDownCounter` | `"{approval}"` | N/A | `gen_ai.tool.name`, (`gen_ai.agent.name`) | `+1` on `ApprovalRequested`; `-1` on `ApprovalResolved` OR on `RunFinished` leak-drain (§3.5). |
| `openhusky.hitl.approval.wait.duration` | `DoubleHistogram` | `"s"` | `[0.5, 1.0, 2.0, 5.0, 10.0, 30.0, 60.0, 120.0, 300.0, 600.0, 1800.0]` | `gen_ai.tool.name`, `openhusky.approval.approved`, (`gen_ai.agent.name`) | Recorded on `ApprovalResolved` (from tracked `requestedNanos` in blocking mode, or from `ToolContext.ATTR_APPROVAL_WAIT_MS` on cross-pod `SUSPEND` resume when `> 0`). |
| `openhusky.guardrail.doom_loop.count` | `LongCounter` | `"{event}"` | N/A | `gen_ai.tool.name`, `openhusky.doom_loop.action`, (`gen_ai.agent.name`) | `AgentEvent.DoomLoopDetected`. |
| `openhusky.guardrail.triggered.count` | `LongCounter` | `"{event}"` | N/A | `openhusky.guardrail.direction`, `openhusky.guardrail.action`, `openhusky.guardrail.name`, `openhusky.guardrail.code`, (`gen_ai.agent.name`) | `AgentEvent.GuardrailTriggered` (RFC-022). |
| `openhusky.quota.exceeded.count` | `LongCounter` | `"{event}"` | N/A | `openhusky.quota.type`, (`gen_ai.agent.name`) | `AgentEvent.QuotaExceeded` (RFC-022). |
| `openhusky.run.completed` | `LongCounter` | `"{run}"` | N/A | `openhusky.termination.reason`, (`gen_ai.agent.name`) | `AgentEvent.RunFinished`. |
| `openhusky.llm.retries` | `LongCounter` | `"{retry}"` | N/A | `gen_ai.provider.name`, (`gen_ai.system`), `gen_ai.request.model`, `openhusky.retry.reason`, (`gen_ai.agent.name`) | `AgentEvent.ModelRetryScheduled` (in `OtelRunState`) and `StreamEvent.RetryScheduled` (in standalone `OtelLlmInterceptor`). |

### 3.5 Leak-Free Pending Approval Accounting & Double-Counting Prevention

#### 1. Pending Approval State Machine (`openhusky.hitl.approvals.pending`)

Because OpenHusky supports both **in-process blocking HITL** (`ApprovalMode.BLOCKING`) and **stateless cross-Pod suspended HITL** (`ApprovalMode.SUSPEND`), naive `+1 / -1` accounting would leak on aborts/exceptions/suspends or underflow on cross-Pod resumes. `OtelRunState` maintains:

```java
private record PendingApproval(
        String approvalId,
        String runId,
        String toolName,
        long requestedNanos,
        Attributes gaugeAttrs,
        AtomicBoolean released
) {}
```

- `ConcurrentHashMap<String, PendingApproval> pendingApprovals` (keyed by `approvalId`)
- `ConcurrentHashMap<String, Set<String>> pendingApprovalsByRun` (keyed by `runId`, values are `ConcurrentHashMap.newKeySet()`)

Exact transition rules:
1. **`AgentEvent.ApprovalRequested(e)`**:
   - Build `PendingApproval` with `released = new AtomicBoolean(false)`.
   - `if (pendingApprovals.putIfAbsent(e.approvalId(), pending) == null)`:
     - Register `e.approvalId()` under `pendingApprovalsByRun.computeIfAbsent(e.runId(), ...)`.
     - `metrics.incrementPendingApprovals(pending.gaugeAttrs())` (`+1`).
2. **`AgentEvent.ApprovalResolved(e)`**:
   - `PendingApproval pending = pendingApprovals.remove(e.approvalId())`.
   - If `pending != null && pending.released().compareAndSet(false, true)`:
     - Remove `e.approvalId()` from `pendingApprovalsByRun.get(pending.runId())`.
     - `metrics.decrementPendingApprovals(pending.gaugeAttrs())` (`-1`).
     - Compute `waitSeconds = Math.max(0.0, (System.nanoTime() - pending.requestedNanos()) / 1_000_000_000.0)` and record `openhusky.hitl.approval.wait.duration` with `openhusky.approval.approved = e.approved()`.
   - If `pending == null` (cross-Pod `ApprovalMode.SUSPEND` resume on Pod B, where `ApprovalRequested` ran on Pod A):
     - **DO NOT decrement** `openhusky.hitl.approvals.pending` (prevents negative counter drift!).
     - Wait duration for cross-pod approved tool invocations is recorded in `toolInterceptor()` when `approvalWaitMs > 0` and the approval was not already locally timed.
3. **`AgentEvent.RunFinished(rf)` (ANY `terminationReason`, including `ABORTED`, `ERROR`, `DURATION_BUDGET_EXHAUSTED`, and `SUSPENDED_WAITING_APPROVAL`)**:
   - `Set<String> orphaned = pendingApprovalsByRun.remove(rf.runId())`.
   - For each `approvalId` in `orphaned`:
     - `PendingApproval pending = pendingApprovals.remove(approvalId)`.
     - `if (pending != null && pending.released().compareAndSet(false, true))` → `metrics.decrementPendingApprovals(pending.gaugeAttrs())` (`-1`).
   - **Invariant**: Every `+1` on a JVM is guaranteed to be matched by exactly one `-1` no later than `RunFinished`. In multi-Pod `SUSPEND` mode, `openhusky.hitl.approvals.pending` accurately reflects local in-flight blocking approvals on that JVM with zero monotonic leak.

#### 2. Double-Counting Guard (`OtelRunState` vs Standalone `OtelLlmInterceptor`)

- `OpenHuskyOtel.install(builder, openTelemetry, config)` installs `OtelRunState(tracer, meter, config)` which instruments LLM calls at `StepInterceptor` granularity (capturing `gen_ai.agent.name`, step retries, and `ActiveStep` TTFT).
- `OpenHuskyOtel.llmInterceptor(openTelemetry, config)` installs `OtelLlmInterceptor(tracer, meter, config)` for standalone `LlmClient` callers without `AgentRuntime`.
- `OtelRunState.stepInterceptor()` sets a package-private `ContextKey<Boolean> STEP_METRICS_RECORDED = ContextKey.named("openhusky.otel.step_metrics_recorded")` on the active OTel `Context`.
- If a caller inadvertently installs *both* `OpenHuskyOtel.install(runtimeBuilder, otel)` and `OpenHuskyOtel.llmInterceptor(otel)` on the same `LlmClient`, `OtelLlmInterceptor` detects `Boolean.TRUE.equals(Context.current().get(STEP_METRICS_RECORDED))` and skips emitting duplicate LLM metrics (`token.usage`, `operation.duration`, `time_to_first_chunk`, `llm.retries`), preventing 2x inflation.

#### 3. Hot-Path Allocation Discipline

- When `!config.metricsEnabled()`, `OtelMetrics.disabled()` is a stateless no-op singleton — zero `Attributes.builder()` calls on hot paths.
- `OpenHuskyOtel.install(...)` and `OpenHuskyOtel.llmInterceptor(...)` obtain `Meter` once at install time via `openTelemetry.getMeter(INSTRUMENTATION_NAME)` and pre-build all 12 instrument handles in `OtelMetrics` constructor.

---

## 4. Deliverable 2 — Spring Boot Starter Production Upgrade (`integrations/openhusky-spring-boot-starter`)

### 4.1 Spring Boot `@ConfigurationProperties` Design & Binder Safety

> [!IMPORTANT]
> **Why `openhusky.default-model` & `openhusky.default-agent` (instead of `openhusky.models.default` / `openhusky.agents.default`)?**
> In Spring Boot 3.x typed `@ConfigurationProperties`, binding `Map<String, ModelProperties> models` alongside a sibling scalar `openhusky.models.default: smart` causes `Spring Binder` to attempt converting `"smart"` (`String`) into `ModelProperties` under map key `"default"`, failing startup with `ConverterNotFoundException`. Placing the default selector at `openhusky.default-model` and `openhusky.default-agent` (plus supporting an optional `primary: true` boolean inside a single entry as convenience shorthand) keeps YAML clean, flat, type-safe, and 100% compatible with `spring-boot-configuration-processor` IDE autocomplete.

> [!IMPORTANT]
> **ArchUnit Rule on `OpenHuskyProperties`**:
> `SpringStarterArchitectureGuardrailTest.openHuskyPropertiesMustNotReferenceOptionalIntegrationTypes()` forbids `OpenHuskyProperties` (and all inner classes) from referencing optional integration packages. All enums in `OpenHuskyProperties` (`Otel.ContentCaptureMode`, `Mcp.ToolNaming`, `Mcp.SessionMode`, `Mcp.TransportType`, `Session.StoreType`) MUST be local enums inside `OpenHuskyProperties` and mapped inside their respective `@AutoConfiguration` classes. We also expand the ArchUnit rule to explicitly cover `dev.openhusky.mcp..`, `dev.openhusky.skills..`, `io.micrometer..`, `dev.openhusky.sandbox..`, and `dev.openhusky.eval..`.

#### Complete Target `application.yml` Surface

```yaml
openhusky:
  # --- Legacy single-provider mode remains 100% supported ---
  # provider:
  #   type: openai
  #   api-key: ${OPENAI_API_KEY}
  #   model: gpt-4.1

  # --- Standalone JDBC SessionStore (no Cluster required) ---
  session:
    store: jdbc # in-memory | jsonl | sqlite | jdbc
    jdbc:
      schema-auto-init: false
      table-prefix: openhusky_

  # --- Runtime properties (defaults inherited by all named agents) ---
  runtime:
    system-prompt: "You are a helpful enterprise assistant."
    eager-tool-execution: true
    buffer-output-until-parallel-guardrails-pass: true

  # --- Full OTel configuration ---
  otel:
    enabled: true
    agent-name: openhusky-agent
    content-capture-mode: no-content # no-content | span-only | event-only | span-and-event
    max-captured-chars: 4096
    record-lifecycle-span-events: true
    emit-legacy-gen-ai-system: true
    metrics-enabled: true

  # --- Optional Micrometer metrics (/actuator/prometheus) ---
  metrics:
    micrometer:
      enabled: true # null/omitted = auto (enabled iff MeterRegistry exists & OTel metrics inactive)

  # --- Multi-Provider & Multi-Model with FallbackProvider ---
  default-model: smart
  providers:
    anthropic-prod:
      type: anthropic
      api-key: ${ANTHROPIC_API_KEY}
    azure-east:
      type: azure-openai # also: azure-openai-responses | volcengine-ark | vertex-ai-express | vertex-ai
      base-url: https://my-resource.openai.azure.com
      api-key: ${AZURE_OPENAI_API_KEY}
      # Optional legacy deployment mode:
      # deployment: gpt-4o-deploy
      # api-version: 2024-10-21
      # Optional custom RequestAuth Spring Bean name (e.g. Entra ID / GCP ADC):
      # auth-bean: azureEntraRequestAuth
    ark-cn:
      type: volcengine-ark
      api-key: ${ARK_API_KEY}
    vertex-express:
      type: vertex-ai-express
      api-key: ${VERTEX_API_KEY}

  models:
    smart:
      provider: anthropic-prod
      model: claude-sonnet-4-5
      reasoning-effort: medium
      fallback:
        cooldown: 60s
        routes:
          - provider: azure-east
            model: gpt-4.1
          - provider: ark-cn
            model: doubao-seed-1-6-250615
    fast:
      provider: vertex-express
      model: gemini-2.5-flash

  # --- Multi-Agent Runtime with Tool Scoping ---
  default-agent: support
  agents:
    support:
      model: smart
      system-prompt: "You are the Tier-1 Support Agent."
      eager-tool-execution: true
      tools: ["order_*", "ticket_create", "load_skill", "read_skill_resource"]
      permissions:
        mode: require-approval-for-writes
      a2a:
        description: "Customer Support Agent"
        version: "1.2.0"
    analyst:
      model: fast
      system-prompt: "You are a read-only Data Analyst."
      tools: ["sql_query", "mcp__warehouse__*"]
      permissions:
        mode: read-only

  # --- Optional MCP Auto-Configuration ---
  mcp:
    enabled: true
    resilient-startup: false
    naming: mcp-prefixed # mcp-prefixed | server-prefixed | raw
    session-mode: tenant-scoped-stateful # shared-stateful | stateless | tenant-scoped-stateful
    max-scoped-sessions: 1024
    session-idle-ttl: 30m
    auto-refresh: true
    refresh-debounce: 200ms
    refresh-ttl: 5m
    auto-register-tools: true
    servers:
      warehouse:
        transport: http # http | stdio (auto-inferred from url vs command)
        url: https://mcp.internal/warehouse
        headers:
          X-Client: openhusky
        timeout: 30s
        trust-read-only-hint: false
        agents: ["analyst"] # empty = all agents
      local-docs:
        transport: stdio
        command: ["npx", "-y", "@modelcontextprotocol/server-filesystem", "/data/docs"]
        agents: []

  # --- Optional Skills Auto-Configuration ---
  skills:
    enabled: true
    locations:
      - classpath:skills
      - file:/etc/openhusky/skills
    strict: false
    max-resource-bytes: 65536
    auto-register-tools: true
    append-to-system-prompt: true
```

### 4.2 Standalone `JdbcSessionStore` Decoupling (`OpenHuskyJdbcSessionAutoConfiguration`)

1. **`OpenHuskyProperties.Session`**:
   - `StoreType` enum gains `JDBC` (`IN_MEMORY`, `JSONL`, `SQLITE`, `JDBC`).
   - Nested `Session.Jdbc` POJO:
     - `Boolean schemaAutoInit` (default `null` — distinguishes explicit setting from fallback)
     - `String tablePrefix` (default `null`)
2. **New `OpenHuskyJdbcSessionAutoConfiguration`**:
   - `@AutoConfiguration(afterName = "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration", before = {OpenHuskyClusterAutoConfiguration.class, OpenHuskyAutoConfiguration.class})`
   - `@ConditionalOnClass({DataSource.class, JdbcSessionStore.class})`
   - Condition: `openhusky.enabled=true` (matchIfMissing) AND (`openhusky.session.store=jdbc` OR `openhusky.cluster.mode=jdbc`).
   - Exposes `@Bean @ConditionalOnMissingBean(SessionStore.class) @ConditionalOnSingleCandidate(DataSource.class) JdbcSessionStore openHuskyJdbcSessionStore(DataSource, OpenHuskyProperties, ObjectProvider<SqlDialect>)`:
     - Effective `schemaAutoInit`: `session.jdbc.schemaAutoInit != null ? session.jdbc.schemaAutoInit : (cluster.mode == JDBC && cluster.isSchemaAutoInit())`.
     - Effective `tablePrefix`: non-blank `session.jdbc.tablePrefix`, else non-blank `cluster.tablePrefix`, else `JdbcDialect.DEFAULT_TABLE_PREFIX`.
     - If a `SqlDialect` bean is registered (`sqlDialectProvider.getIfUnique()`), passes `.dialect(sqlDialect)`.
3. **`OpenHuskyClusterAutoConfiguration` Cleanup**:
   - Removes its inner `JdbcSessionStoreConfiguration` class (no duplicate `SessionStore` bean definition). When `openhusky.cluster.mode=jdbc`, `OpenHuskyJdbcSessionAutoConfiguration` creates the single `JdbcSessionStore`, and `OpenHuskyClusterAutoConfiguration` creates `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcEventStreamLog`, `JdbcA2aTaskStore`, `JdbcBackgroundTaskStore`, `JdbcScheduleStore` — all sharing the same `DataSource`, `tablePrefix`, and optional `SqlDialect` bean.
4. **Fail-Fast Diagnostic**:
   - In `OpenHuskyAutoConfiguration.openHuskySessionStore(...)`, add `case JDBC -> throw new IllegalStateException("openhusky.session.store=jdbc requires dev.openhusky:openhusky-session-jdbc and a DataSource bean")` (symmetric with `case SQLITE`).

### 4.3 Missing Core Properties & RFC-021 Provider Support

1. **Runtime properties wired into every `AgentRuntime.Builder`**:
   - `openhusky.runtime.eager-tool-execution` (`boolean`, default `false`) → `builder.eagerToolExecution(rt.isEagerToolExecution())`.
   - `openhusky.runtime.buffer-output-until-parallel-guardrails-pass` (`boolean`, default `true`) → `builder.bufferOutputUntilParallelGuardrailsPass(rt.isBufferOutputUntilParallelGuardrailsPass())`.
2. **Full OTel properties wired in `OpenHuskyOtelAutoConfiguration`**:
   - `contentCaptureMode` (local enum `NO_CONTENT`, `SPAN_ONLY`, `EVENT_ONLY`, `SPAN_AND_EVENT`; default `null`). Resolution rule: if `contentCaptureMode != null`, map it directly; otherwise honor legacy `captureContent` (`true -> SPAN_ONLY`, `false -> NO_CONTENT`).
   - `maxCapturedChars` (default `4096`), `recordLifecycleSpanEvents` (default `true`), `emitLegacyGenAiSystem` (default `true`), `metricsEnabled` (default `true`).
   - Exposed as a `NamedAgentRuntimeCustomizer` (which also works for single-agent mode) so each named agent automatically gets `gen_ai.agent.name = agentConfig.otelAgentName` (or the agent's registry name) while legacy single-agent mode retains `openhusky.otel.agent-name` (`"openhusky-agent"`).
3. **RFC-021 Cloud & Domestic Provider Types** (supported uniformly in both legacy `openhusky.provider.*` and `openhusky.providers.<id>.*`):
   - `volcengine-ark`: `ProviderConfig.builder("volcengine-ark", baseUrlOrDefault).apiKey(apiKey).openAiCompat(OpenAiCompat.volcengineArk())` → `OPENAI_CHAT_COMPLETIONS`.
   - `azure-openai`: requires `baseUrl`. If `deployment` and `apiVersion` are non-blank, uses legacy Azure endpoint path (`/openai/deployments/{deployment}/chat/completions?api-version={apiVersion}`); otherwise normalizes Azure v1 base URL (`/openai/v1`). Auth: uses `RequestAuth` bean if `authBean` is set, else `RequestAuth.header("api-key", () -> apiKey)`.
   - `azure-openai-responses`: requires `baseUrl`, normalizes Azure v1 base URL, uses `OPENAI_RESPONSES` + `RequestAuth` (`authBean` or `api-key` header).
   - `vertex-ai-express`: `GoogleGeminiProvider` with `/v1/publishers/google/models/{model}`, `baseUrl` defaulting to `Providers.DEFAULT_VERTEX_AI_GLOBAL_BASE_URL`, `apiKey`.
   - `vertex-ai`: requires `project`, `location`, and `authBean` (or unique `RequestAuth` bean on context) — builds `GoogleGeminiProvider` matching `Providers.vertexAiGemini(project, location, auth, baseUrl)` with provider timeouts applied.
   - All provider types also honor `headers` (`Map<String, String>` -> `ProviderConfig.Builder.defaultHeaders`) and all four timeout settings (`connectTimeout`, `readTimeout`, `streamIdleTimeout`, `streamTotalTimeout`).

### 4.4 Multi-Provider, Multi-Model & `FallbackProvider` (`OpenHuskyModelRegistry`)

#### Public API (`dev.openhusky.spring.OpenHuskyModelRegistry`)

```java
public final class OpenHuskyModelRegistry {

    public record RegisteredModel(
            String alias,
            String providerId,
            ModelSpec modelSpec,
            LlmProvider provider,
            LlmClient client,
            ReasoningEffort defaultReasoningEffort
    ) {}

    public Optional<RegisteredModel> find(String alias);
    public RegisteredModel require(String alias);
    public Optional<RegisteredModel> findByProviderAndModel(String providerId, String modelId);
    public Optional<RegisteredModel> findDefault();
    public RegisteredModel defaultModel(); // throws IllegalStateException if none
    public String defaultAlias();          // nullable if no default
    public Map<String, RegisteredModel> all();
    public Set<String> aliases();

    /**
     * Returns a ModelBindingResolver that rehydrates persisted ModelChangeEntry records
     * across pods/restarts by matching (providerId, modelId) first, then alias/modelId.
     */
    public ModelBindingResolver asModelBindingResolver();
}
```

#### Resolution, Fallback Assembly & Backward Compatibility Rules

1. **Legacy Single-Provider Path** (`openhusky.providers` and `openhusky.models` are both empty):
   - Existing `openHuskyLlmProvider`, `openHuskyLlmClient`, and `openHuskyModelSpec` beans work identically to `0.6.0` (100% compatible with custom `@Bean LlmProvider`, `@Bean LlmClient`, `@Bean ModelSpec`).
   - `OpenHuskyModelRegistry` is still exposed as a bean wrapping the single `(LlmClient, ModelSpec)` under alias `"default"` so downstream code and `ModelBindingResolver` work uniformly.
2. **Multi-Model Path** (`openhusky.models` is non-empty):
   - Every key in `openhusky.providers.<id>.*` is instantiated into a named `LlmProvider` via shared `OpenHuskyProviderFactory` (with support for also referencing user-supplied `@Bean("myProvider") LlmProvider` beans by name!).
   - Every key in `openhusky.models.<alias>.*` builds:
     - Primary `ModelSpec` via `ModelCatalog.defaults().find(modelId)` (honoring `contextWindow` / `maxOutputTokens` overrides, falling back to `ModelSpec.custom(...)` and ensuring `ModelSpec.provider()` aligns with the provider if custom).
     - If `fallback.routes` is non-empty:
       - Constructs `List<FallbackProvider.Route>` starting with `new Route(primarySpec, primaryProvider)` followed by each fallback route's `(routeSpec, routeProvider)`.
       - Wraps in `new FallbackProvider(routes, fallback.getCooldown(), Clock.systemUTC())`.
     - Wraps the effective `LlmProvider` in `new LlmClient(effectiveProvider, interceptorChain)` where `interceptorChain` prepends `RetryInterceptor.defaults()` when effective `retryEnabled == true` followed by `interceptors.orderedStream()`.
   - **Default Model Selection**:
     1. Explicit `openhusky.default-model` (must exist in `openhusky.models`, else fail fast with `IllegalStateException`).
     2. Else if exactly one model has `primary: true`, select it (if >1 have `primary: true`, fail fast).
     3. Else if `openhusky.models.size() == 1`, select that sole model.
     4. Else if legacy `openhusky.provider.type` is also configured, build it as `"default"`.
     5. Else `defaultAlias = null` (multi-model registry without a global default; agents MUST explicitly set `openhusky.agents.<name>.model`).
   - **Primary Single-Bean Exposure (Zero Ambiguity)**:
     - Named `LlmProvider`/`LlmClient`/`ModelSpec` entries live inside `OpenHuskyModelRegistry` — they are **NOT** registered as N separate competing Spring beans (which would break `@ConditionalOnSingleCandidate` and `@Autowired LlmClient`).
     - When `registry.findDefault().isPresent()`, expose `@Primary @ConditionalOnMissingBean(LlmClient.class) LlmClient` and `@Primary @ConditionalOnMissingBean(ModelSpec.class) ModelSpec` delegating to `registry.defaultModel()`.
   - **Default `ModelBindingResolver` Bean**:
     - `@Bean @ConditionalOnMissingBean(ModelBindingResolver.class) ModelBindingResolver openHuskyModelBindingResolver(OpenHuskyModelRegistry registry)` → returns `registry.asModelBindingResolver()`.
     - Lookup algorithm inside `asModelBindingResolver()`:
       1. Exact match on `(providerId, modelId)` across registered models (including matching any configured fallback route's primary `modelSpec`).
       2. Match on `alias.equals(modelId)` or unique `modelSpec.id().equals(modelId)`.
       3. Match `providerId` against `openhusky.providers.<providerId>` (if found, resolve `ModelSpec` via `ModelCatalog.defaults().find(modelId)` and construct/cache an `LlmClient` with the provider's interceptors — enabling dynamic model switching to any model on a registered provider!).
       4. Otherwise return `Optional.empty()`.

### 4.5 Multi-`AgentRuntime`, Tool Isolation & Multi-Path MVC Routing

#### 1. `@OpenHuskyTools` Agent Scoping

```java
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Component
public @interface OpenHuskyTools {
    @AliasFor(annotation = Component.class)
    String value() default "";

    /**
     * Optional named-agent allowlist. Empty (default) exposes this bean's {@code @Tool}
     * methods to all auto-configured agents (and single-agent default mode). Non-empty
     * binds them exclusively to the named agents listed here.
     */
    String[] agents() default {};
}
```

#### 2. `NamedAgentRuntimeCustomizer` & `OpenHuskyAgentRegistry`

```java
@FunctionalInterface
public interface NamedAgentRuntimeCustomizer {
    void customize(String agentName, AgentRuntime.Builder builder);
}

public final class OpenHuskyAgentRegistry {
    public Optional<AgentRuntime> find(String name);
    public AgentRuntime require(String name);
    public Optional<AgentRuntime> defaultAgent();
    public String defaultAgentName(); // nullable when multi-agent has no default
    public Map<String, AgentRuntime> all();
    public Set<String> names();
    public boolean isMultiAgent();
}
```

#### 3. Per-Agent Assembly & Validation Rules

- **Strict Agent Name Validation**: Every key in `openhusky.agents.<name>` MUST match `^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$` and MUST NOT equal a reserved AG-UI/A2A route segment (`"run"`, `"steer"`, `"follow-up"`, `"abort"`, `"approve"`, `"runs"`, `"threads"`, `".well-known"`). Invalid names fail fast on startup.
- **Shared Infrastructure**: All named `AgentRuntime` instances share the exact same `SessionStore`, `SessionLeaseManager`, `RunControlPlane`, `ModelBindingResolver`, `WakeupRunOptionsResolver`, `ContextStrategy`, `ApprovalDecision.Handler`, `InputGuardrail`s, `OutputStreamGuardrail`s, `QuotaPolicy`, and `OpenTelemetry` instance.
- **Inheritance**: Every nullable runtime field in `openhusky.agents.<name>.*` (`systemPrompt`, `temperature`, `maxOutputTokens`, `maxStepsPerTurn`, `reasoningEffort`, `cacheRetention`, `cacheKey`, `toolTimeout`, `approvalTimeout`, `maxTotalTokensPerRun`, `maxRunDuration`, `sessionAccessPolicy`, `eagerToolExecution`, `doomLoopGuardEnabled`, `outputOffloadMaxBytes`, `permissions`) inherits from `openhusky.runtime.*` / `openhusky.permissions.*` when omitted.
- **Tool Isolation & YAML Filter (`openhusky.agents.<name>.tools`)**:
  1. Collect global `AgentTool` beans + `@OpenHuskyTools` beans where `agents().length == 0` or `agents()` contains `<name>` (scanned via `SpringAnnotatedToolScanner`, preserving Spring AOP proxies). Note: inspect target class via `AnnotationUtils.findAnnotation(AopProxyUtils.ultimateTargetClass(bean), OpenHuskyTools.class)` so CGLIB/JDK proxies never lose `agents()` metadata!
  2. If `openhusky.agents.<name>.tools` is non-empty (e.g. `["order_*", "ticket_create"]`), filter static tools by exact match or `*` wildcard glob (`matchesPattern(toolName, pattern)`), AND attach an equivalent `ToolProvider` wrapper filter on any dynamic `ToolProvider` (such as `McpToolkit`) registered for that agent so wildcard rules like `"mcp__warehouse__*"` work consistently across static and dynamic tools!
  3. Apply global `AgentRuntimeCustomizer`s, then `NamedAgentRuntimeCustomizer`s with `(agentName, builder)`.
- **Primary `AgentRuntime` Exposure**:
  - When `openhusky.agents` is empty: builds the single `AgentRuntime` bean exactly as before and wraps it in `OpenHuskyAgentRegistry` under `"default"`.
  - When `openhusky.agents` is non-empty:
    - Default agent resolution: explicit `openhusky.default-agent`, else single `primary: true`, else sole agent if `agents.size() == 1`, else `null`.
    - If a default agent exists, expose it as `@Primary @ConditionalOnMissingBean(AgentRuntime.class) AgentRuntime` (so existing `@Autowired AgentRuntime` code and `Wakeup` beans continue working seamlessly).
- **Unified Parallel Graceful Shutdown (`SmartLifecycle`)**:
  - `OpenHuskyRuntimeGracefulShutdownLifecycle` holds `OpenHuskyAgentRegistry` (instead of a single `AgentRuntime`).
  - On `stop()`, invokes `runtime.shutdownGracefully(gracefulShutdownTimeout)` across all runtimes in parallel via `HuskyExecutors.newVirtualOrCachedExecutor(...)` bounded by one shared `gracefulShutdownTimeout` deadline (so 10 agents drain within 15s total, not 150s), and `OpenHuskyAgentRegistry` implements `AutoCloseable` (`destroyMethod = "close"`) to close all runtimes on Spring context close.

#### 4. Multi-Agent AG-UI MVC Routing

- **`OpenHuskyAgUiRunnerRegistry`** (created by `OpenHuskyAgUiAutoConfiguration` whenever `OpenHuskyAgentRegistry` exists):
  - Instantiates one `AgUiRunner` per agent in `OpenHuskyAgentRegistry`, sharing the single `AgUiApprovalBroker` and optional `EventStreamLog`.
  - Exposes `@Primary @ConditionalOnMissingBean(AgUiRunner.class) AgUiRunner` for `agentRegistry.defaultAgent()` when present.
  - `DisposableBean` shutdown hook calls `abortAll(...)` and `close()` across all runners in the registry.
- **`OpenHuskyAgUiMvcController`**:
  - Keeps 4-arg constructor `(AgUiRunner, SpringAgUiPrincipalResolver, OpenHuskyProperties, SpringAgUiRunOptionsResolver)` 100% backward compatible, and adds constructor accepting `OpenHuskyAgUiRunnerRegistry`.
  - Default routes (unchanged, routed to `registry.defaultRunner()` — returning `404` if multi-agent mode configured without a default agent):
    - `POST ${basePath}` / `POST ${basePath}/` / `POST ${basePath}/run`
    - `POST ${basePath}/steer`, `/follow-up`, `/abort`, `/approve`
    - `GET ${basePath}/runs/{runId}/stream`, `/threads/{threadId}/status`
  - Multi-agent routes (active automatically when `OpenHuskyAgUiRunnerRegistry` is wired):
    - `POST ${basePath}/{agentName}/run`
    - `POST ${basePath}/{agentName}/steer`
    - `POST ${basePath}/{agentName}/follow-up`
    - `POST ${basePath}/{agentName}/abort`
    - `POST ${basePath}/{agentName}/approve`
    - `GET ${basePath}/{agentName}/runs/{runId}/stream`
    - `GET ${basePath}/{agentName}/threads/{threadId}/status`
  - **Fail-Closed Auth & Enumeration Defense**:
    - `authenticate(request)` MUST execute **before** looking up `{agentName}` so unauthenticated callers always receive `401 Unauthorized` (never `404` probing of agent names).
    - `{agentName}` is validated against `AGENT_NAME_PATTERN` and resolved in `runnerRegistry.find(agentName)`; unknown or invalid names return `404 Not Found` JSON (`{"error": "Unknown agent"}`).
  - `OpenHuskyAgUiMvcAutoConfiguration` condition relaxes `@ConditionalOnSingleCandidate(AgUiRunner.class)` to `@ConditionalOnBean(OpenHuskyAgUiRunnerRegistry.class)` (or `AgUiRunner.class` for manual single-runner setups) so multi-agent-only deployments without a default agent still mount MVC endpoints cleanly!

#### 5. Multi-Agent A2A MVC Routing

- **`OpenHuskyA2aRunnerRegistry`** (created by `OpenHuskyA2aAutoConfiguration`):
  - Builds one `(AgentCard, A2aTaskRunner)` per agent in `OpenHuskyAgentRegistry`, sharing `A2aTaskStore`.
  - Each agent's `AgentCard` derives `name` from `agentName`, `description`/`version`/`publicUrl` from `openhusky.agents.<name>.a2a.*` (falling back to `openhusky.a2a.*`), `skills` from that agent's `runtime.tools()`, and default relative URL `rpcPath + "/" + agentName`.
  - Exposes `@Primary AgentCard` and `@Primary A2aTaskRunner` when a default agent exists.
- **`OpenHuskyA2aMvcController`**:
  - Retains existing 4-arg constructor and default routes (`GET /.well-known/agent-card.json`, `GET /.well-known/agent.json`, `POST ${openhusky.a2a.rpc-path:/a2a}`).
  - Adds multi-agent routes:
    - `GET ${openhusky.a2a.rpc-path:/a2a}/{agentName}/.well-known/agent-card.json`
    - `GET ${openhusky.a2a.rpc-path:/a2a}/{agentName}/.well-known/agent.json`
    - `POST ${openhusky.a2a.rpc-path:/a2a}/{agentName}`
  - Same Fail-Closed authentication (respecting `publicAgentCard` for `GET` discovery and strictly requiring auth before agent lookup on `POST`), dynamic base-URL rewriting on `AgentCard`, and `404 Not Found` on unknown `{agentName}`.

### 4.6 Optional Outer-Ring Auto-Configurations (`<optional>true</optional>`)

Add three `<optional>true</optional>` dependencies to `integrations/openhusky-spring-boot-starter/pom.xml`:
- `dev.openhusky:openhusky-mcp` (`<optional>true</optional>`)
- `dev.openhusky:openhusky-skills` (`<optional>true</optional>`)
- `io.micrometer:micrometer-core` (`<optional>true</optional>`, version managed by `spring-boot-dependencies` 3.4.4 BOM)

#### 1. `OpenHuskyMcpAutoConfiguration`

- **Activation**: `@AutoConfiguration(before = OpenHuskyAutoConfiguration.class)`, `@ConditionalOnClass(McpToolkit.class)`, `openhusky.enabled=true` (matchIfMissing), `openhusky.mcp.enabled=true` (matchIfMissing).
- **Bean creation**: Creates `@Bean(destroyMethod = "close") @ConditionalOnMissingBean(McpToolkit.class) McpToolkit` ONLY when `openhusky.mcp.servers` has at least one non-disabled server OR `openhusky.mcp.config-file` is non-blank (otherwise stays dormant with zero threads/processes).
- **Wiring**:
  - Maps `openhusky.mcp.servers.<name>.*` to `McpServerConfig.Stdio` or `McpServerConfig.StreamableHttp` (transport auto-inferred from `command` vs `url` if `transport` omitted), plus any servers parsed from `openhusky.mcp.config-file` via `McpServerConfig.parseMcpJson(...)`.
  - Applies `naming`, `resilientStartup`, `sessionMode`, `maxScopedSessions`, `sessionIdleTtl`, `autoRefreshOnToolsChanged` (`auto-refresh`), `refreshDebounce`, `refreshTtl`, and optional `ObjectProvider<McpAuthProvider>` (via `authProviderFactory(ignored -> authProvider)` when present; or custom `Function<McpServerConfig.StreamableHttp, McpAuthProvider>` bean if supplied).
  - When `openhusky.mcp.auto-register-tools=true` (default): registers a `NamedAgentRuntimeCustomizer` that calls **`builder.toolProvider(scopedProvider)`** — NOT `builder.tools(toolkit.tools())`! Using `ToolProvider` (RFC-020) guarantees live `notifications/tools/list_changed` hot refresh and lazy `refresh-ttl` updates flow into every step automatically. When a server configures `agents: ["analyst"]`, the wrapper filters `McpToolkit.resolve(ctx)` by allowed server prefixes for that agent.

#### 2. `OpenHuskySkillsAutoConfiguration`

- **Activation**: `@AutoConfiguration(before = OpenHuskyAutoConfiguration.class)`, `@ConditionalOnClass(SkillRegistry.class)`, `openhusky.enabled=true` (matchIfMissing), `openhusky.skills.enabled=true` (matchIfMissing).
- **Bean creation**: Creates `@Bean @ConditionalOnMissingBean(SkillRegistry.class) SkillRegistry` when `openhusky.skills.locations` is non-empty OR any `SkillSource` beans exist.
  - Location syntax:
    - `"classpath:<prefix>"` → `SkillRegistry.Builder.addClasspath(prefix)`
    - `"file:<path>"` or plain filesystem path → `SkillRegistry.Builder.addDirectory(Path.of(path))`
  - Loaded in declared order (honoring `SkillRegistry`'s Last-Wins override semantics), plus any custom `ObjectProvider<SkillSource>` beans.
  - Applies `strict` (default `false`) and `maxResourceBytes` (default `65536`).
- **Tool & Prompt Integration (Zero Changes to `openhusky-core`)**:
  - When `auto-register-tools=true` (default): `NamedAgentRuntimeCustomizer` registers `SkillToolkit.tools(skillRegistry)` (`load_skill`, `read_skill_resource`).
  - When `append-to-system-prompt=true` (default): exposes a package-private `SystemPromptDecorator` bean (`Function<String, Function<AgentRuntime.SessionContext, String>>`) consumed by `OpenHuskyAutoConfiguration` during each agent's builder assembly:
    ```java
    SkillContextComposer.builder()
            .baseSystemPrompt(effectiveBaseSystemPrompt)
            .skillRegistry(skillRegistry)
            .build()
    ```
    This composes cleanly with per-agent `openhusky.agents.<name>.system-prompt` overrides while keeping `SkillRegistry.reload()` dynamically reflected and prompt-cache-friendly!

#### 3. `OpenHuskyMicrometerAutoConfiguration`

- **Purpose**: Serves existing Spring Boot Actuator (`/actuator/prometheus`) clusters that do NOT deploy an OpenTelemetry SDK/Collector.
- **Activation**:
  - `@AutoConfiguration(after = OpenHuskyOtelAutoConfiguration.class, before = OpenHuskyAutoConfiguration.class)`
  - `@ConditionalOnClass(MeterRegistry.class)`
  - `@ConditionalOnBean(MeterRegistry.class)`
  - Activation matrix for `openhusky.metrics.micrometer.enabled` (`Boolean`, default `null` = auto):
    - `false` → **Never active**.
    - `true` → **Always active** (explicit opt-in even if OTel is also present).
    - `null` (omitted, default) → **Active iff OTel metrics are NOT active** (i.e., `OpenHuskyOtelAutoConfiguration`'s metrics customizer is absent OR `openhusky.otel.metrics-enabled=false`). Prevents accidental double metric export when Micrometer + OTel both sit on the classpath (e.g., Spring Boot Actuator + OTel starter).
- **Metrics Emitted**: Mirrors the exact same low-cardinality metric names and tags as §3.4 onto Micrometer `MeterRegistry`:
  - `DistributionSummary` for `gen_ai.client.token.usage`
  - `Timer` for `gen_ai.client.operation.duration`, `gen_ai.client.operation.time_to_first_chunk`, `openhusky.tool.execution.duration`, `openhusky.hitl.approval.wait.duration`
  - `Counter` for `openhusky.tool.calls`, `openhusky.guardrail.doom_loop.count`, `openhusky.guardrail.triggered.count`, `openhusky.quota.exceeded.count`, `openhusky.run.completed`, `openhusky.llm.retries`
  - Leak-free `AtomicLong`-backed `Gauge` (per `(agentName, toolName)` key, registered via `Gauge.builder("openhusky.hitl.approvals.pending", ...)` using the exact same `RunFinished` drain state machine as §3.5!).

#### 4. `AutoConfiguration.imports` Ordering

```text
dev.openhusky.spring.OpenHuskySqliteAutoConfiguration
dev.openhusky.spring.OpenHuskyJdbcSessionAutoConfiguration
dev.openhusky.spring.OpenHuskyClusterAutoConfiguration
dev.openhusky.spring.OpenHuskyOtelAutoConfiguration
dev.openhusky.spring.OpenHuskyMicrometerAutoConfiguration
dev.openhusky.spring.OpenHuskyMcpAutoConfiguration
dev.openhusky.spring.OpenHuskySkillsAutoConfiguration
dev.openhusky.spring.OpenHuskyAutoConfiguration
dev.openhusky.spring.OpenHuskyAgUiAutoConfiguration
dev.openhusky.spring.OpenHuskyAgUiMvcAutoConfiguration
dev.openhusky.spring.OpenHuskyA2aAutoConfiguration
dev.openhusky.spring.OpenHuskyA2aMvcAutoConfiguration
```

#### 5. Deliberate Non-Auto-Configuration Policy (`AgentSandbox` & `Eval`)

- `sandbox/openhusky-sandbox` and `extensions/openhusky-eval` are **intentionally excluded** from `openhusky-spring-boot-starter`.
- `SpringStarterArchitectureGuardrailTest` adds `"dev.openhusky.sandbox.."` and `"dev.openhusky.eval.."` to `springStarterMustNeverDependOn...` so accidental starter coupling is caught automatically in CI.

---

## 5. Deliverable 3 — Extensible `SqlDialect` SPI & Per-Dialect SQL Migration Scripts (`cluster/openhusky-session-jdbc`, `cluster/openhusky-cluster-jdbc`)

### 5.1 `dev.openhusky.session.jdbc.SqlDialect` Interface Contract

Introduce `public interface SqlDialect` in `cluster/openhusky-session-jdbc` and make existing `public enum JdbcDialect implements SqlDialect`:

```java
package dev.openhusky.session.jdbc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Optional;

/**
 * Extensible SQL dialect SPI for OpenHusky's pure-JDBC session and cluster modules.
 *
 * <p>Built-in dialects are provided by {@link JdbcDialect} ({@code POSTGRESQL}, {@code MYSQL}, {@code H2}).
 * Enterprise/community dialects (Oracle, SQL Server, Dameng DM8, OceanBase, KingbaseES, etc.)
 * can be registered via {@link java.util.ServiceLoader}
 * ({@code META-INF/services/dev.openhusky.session.jdbc.SqlDialect}) or passed explicitly to
 * store builders via {@code .dialect(SqlDialect)}.</p>
 */
public interface SqlDialect {

    // --- Identity & Auto-Detection ---

    /** Canonical lowercase identifier, e.g. "postgresql", "mysql", "h2", "oracle", "sqlserver", "dm8". */
    String name();

    /** Returns true when this dialect handles the given JDBC DatabaseMetaData product name / URL. */
    boolean matches(String databaseProductName, String jdbcUrl);

    /** Higher priority wins when multiple ServiceLoader dialects match (built-in JdbcDialect uses 0). */
    default int priority() {
        return 0;
    }

    // --- DDL Type & Syntax Hooks ---

    /** Auto-incrementing 64-bit primary key column definition. */
    String identityPrimaryKeySql();

    /** Unbounded / medium text column type (PostgreSQL/H2: TEXT, MySQL: LONGTEXT, Oracle: CLOB, MSSQL: NVARCHAR(MAX)). */
    String textTypeSql();

    /** Large text / JSON payload column type (defaults to textTypeSql(); allows distinct CLOB/LONGTEXT override). */
    default String longTextTypeSql() {
        return textTypeSql();
    }

    /** Timestamp column type preserving sub-second precision (PostgreSQL/H2: TIMESTAMP, MySQL: TIMESTAMP(6)). */
    String timestampTypeSql();

    /** Boolean column type (PostgreSQL/MySQL/H2: BOOLEAN, Oracle: NUMBER(1), SQL Server: BIT). */
    default String booleanTypeSql() {
        return "BOOLEAN";
    }

    /** SQL literal for boolean true (PostgreSQL/MySQL/H2: TRUE, Oracle/SQL Server: 1). */
    default String booleanTrueLiteral() {
        return "TRUE";
    }

    /** SQL literal for boolean false (PostgreSQL/MySQL/H2: FALSE, Oracle/SQL Server: 0). */
    default String booleanFalseLiteral() {
        return "FALSE";
    }

    /** Whether CREATE INDEX IF NOT EXISTS is natively supported. */
    boolean supportsCreateIndexIfNotExists();

    /** Prefix for idempotent table creation (default: "CREATE TABLE IF NOT EXISTS "). */
    default String createTableIfNotExistsPrefix() {
        return "CREATE TABLE IF NOT EXISTS ";
    }

    // --- DML / Pagination / Locking / Clock / Driver Hooks ---

    /** SQL expression returning DB server current timestamp (default: "CURRENT_TIMESTAMP"). */
    default String currentTimestampSql() {
        return "CURRENT_TIMESTAMP";
    }

    /** Complete single-row query returning DB server current timestamp (Oracle/DM8 override: "SELECT CURRENT_TIMESTAMP FROM DUAL"). */
    default String currentTimestampQuerySql() {
        return "SELECT " + currentTimestampSql();
    }

    /**
     * Appends parameterized pagination clause to a SELECT ... ORDER BY ... query.
     * Default: " LIMIT ? OFFSET ?" (when hasOffset=true) or " LIMIT ?" (when hasOffset=false).
     * SQL:2008 dialects (Oracle 12c+, SQL Server 2012+) override to
     * " OFFSET ? ROWS FETCH NEXT ? ROWS ONLY" (with offsetBeforeLimit() == true).
     */
    default void appendLimitOffset(StringBuilder sql, boolean hasOffset) {
        if (hasOffset) {
            sql.append(" LIMIT ? OFFSET ?");
        } else {
            sql.append(" LIMIT ?");
        }
    }

    /**
     * Parameter binding order for {@link #appendLimitOffset(StringBuilder, boolean)} when {@code hasOffset == true}.
     * False (default): bind (limit, offset). True (SQL:2008 OFFSET ... FETCH NEXT ...): bind (offset, limit).
     */
    default boolean offsetBeforeLimit() {
        return false;
    }

    /** Appends a fixed row limit clause (e.g. " LIMIT 1" or " FETCH FIRST 1 ROWS ONLY"). */
    default void appendLimit(StringBuilder sql, int limit) {
        sql.append(" LIMIT ").append(limit);
    }

    /** Appends row-level exclusive lock clause (default: " FOR UPDATE"). */
    default void appendForUpdate(StringBuilder sql) {
        sql.append(" FOR UPDATE");
    }

    /** Appends non-blocking skip-locked row-level lock clause (default: " FOR UPDATE SKIP LOCKED"). */
    default void appendForUpdateSkipLocked(StringBuilder sql) {
        sql.append(" FOR UPDATE SKIP LOCKED");
    }

    /**
     * Appends combined row limit + row lock clause (handles clause ordering differences cleanly).
     * If {@code fixedLimit > 0}, embeds the constant; if {@code fixedLimit <= 0}, emits a {@code ?} placeholder.
     */
    default void appendLimitForUpdate(StringBuilder sql, int fixedLimit, boolean skipLocked) {
        if (fixedLimit > 0) {
            appendLimit(sql, fixedLimit);
        } else {
            appendLimitOffset(sql, false);
        }
        if (skipLocked) {
            appendForUpdateSkipLocked(sql);
        } else {
            appendForUpdate(sql);
        }
    }

    /** Optional table lock hint placed after table name in FROM (empty by default; e.g. SQL Server "WITH (UPDLOCK, ROWLOCK)"). */
    default String tableLockHintSql() {
        return "";
    }

    /**
     * Whether INSERT returning generated keys should use {@code conn.prepareStatement(sql, new String[]{keyColumn})}
     * instead of {@code Statement.RETURN_GENERATED_KEYS} (true for PostgreSQL and Oracle).
     */
    default boolean usesColumnNameForGeneratedKey() {
        return false;
    }

    /** Whether PostgreSQL {@code SELECT pg_notify(?, ?)} / {@code LISTEN} fast path is supported. */
    default boolean supportsPgNotify() {
        return false;
    }

    /** Optional upper bound on representable TIMESTAMP values (MySQL returns 2038-01-19T00:00:00Z). */
    default Optional<Instant> maxTimestamp() {
        return Optional.empty();
    }

    /** Returns true if {@code e} (or any chained SQLException) represents a PK/unique violation. */
    default boolean isDuplicateKey(SQLException e) {
        return JdbcDialect.isDuplicateKey(e);
    }

    /** Returns true if {@code e} represents a duplicate-index error. */
    default boolean isIndexAlreadyExists(SQLException e) {
        return JdbcDialect.isIndexAlreadyExists(e);
    }

    // --- Static Discovery & Utility Methods ---

    static SqlDialect detect(DataSource dataSource) { ... }
    static SqlDialect detect(Connection connection) { ... }
    static Optional<SqlDialect> findByName(String name) { ... }
    static void createIndexIdempotent(Statement st, SqlDialect dialect, String indexName, String tableName, String columnsSql) throws SQLException { ... }
    static String normalizeTablePrefix(String tablePrefix) { return JdbcDialect.normalizeTablePrefix(tablePrefix); }
}
```

#### Discovery Precedence in `SqlDialect.detect(Connection)`

1. Inspect `DatabaseMetaData.getDatabaseProductName()` and `getURL()`.
2. Load `ServiceLoader.load(SqlDialect.class)` (caching loaded providers or loading cleanly with classloader fallback), sort by `priority()` descending.
3. Return the first SPI dialect where `dialect.matches(productName, jdbcUrl)` is `true` (allowing e.g. an OceanBase MySQL-compatible dialect with `priority = 10` to match before generic `MYSQL`).
4. Otherwise delegate to built-in `JdbcDialect.detect(connection)` (preserving H2 `INFORMATION_SCHEMA.SETTINGS` `MODE=PostgreSQL` / `MODE=MySQL` inspection).
5. Unknown database falls back to `JdbcDialect.POSTGRESQL` (ANSI-closest baseline, preserving existing behavior).

#### Built-In `JdbcDialect` Enum Implementations (100% Source & Binary Compatible)

| Method | `JdbcDialect.POSTGRESQL` | `JdbcDialect.MYSQL` | `JdbcDialect.H2` |
| :--- | :--- | :--- | :--- |
| `name()` | `"postgresql"` | `"mysql"` | `"h2"` |
| `identityPrimaryKeySql()` | `"BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY"` | `"BIGINT AUTO_INCREMENT PRIMARY KEY"` | `"BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY"` |
| `textTypeSql()` / `longTextTypeSql()` | `"TEXT"` | `"LONGTEXT"` | `"TEXT"` |
| `timestampTypeSql()` | `"TIMESTAMP"` | `"TIMESTAMP(6)"` | `"TIMESTAMP"` |
| `booleanTypeSql()` / literals | `"BOOLEAN"` / `"TRUE"` / `"FALSE"` | `"BOOLEAN"` / `"TRUE"` / `"FALSE"` | `"BOOLEAN"` / `"TRUE"` / `"FALSE"` |
| `supportsCreateIndexIfNotExists()` | `true` | `false` | `true` |
| `usesColumnNameForGeneratedKey()` | `true` | `false` | `false` |
| `supportsPgNotify()` | `true` | `false` | `false` |
| `maxTimestamp()` | `Optional.empty()` | `Optional.of(2038-01-19T00:00:00Z)` | `Optional.empty()` |

#### Binary & Source Compatibility on Every Store & Schema Class

Across all 7 JDBC stores (`JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcBackgroundTaskStore`, `JdbcScheduleStore`, `JdbcEventStreamLog`, `JdbcA2aTaskStore`) and `JdbcClusterSchema`:
- **Builders**: Add `Builder dialect(SqlDialect dialect)` AND keep `Builder dialect(JdbcDialect dialect)` delegating to `dialect((SqlDialect) dialect)`. Because `JdbcDialect` is a subtype of `SqlDialect`, Java overload resolution (JLS §15.12.2.5) is **100% unambiguous** even for `builder.dialect(null)` and **100% binary compatible** for pre-compiled callers!
- **Accessors**: Add `public SqlDialect sqlDialect()` returning the active `SqlDialect`, AND keep `public JdbcDialect dialect()` returning `(sqlDialect instanceof JdbcDialect jd) ? jd : null` (marked with Javadoc pointing custom-dialect users to `sqlDialect()`). Existing PG/MySQL/H2 callers experience zero change.
- **`JdbcClusterSchema`**: Add `SqlDialect` overloads for `initAll`, `initLeaseTable`, `initControlPlaneTables`, `initEventStreamTables`, `initA2aTaskTable`, `initWakeupTables`, `initBackgroundTaskTable`, `initScheduleTable`, `initWakeupCounterTable`, with existing `JdbcDialect` overloads delegating directly to them.

### 5.2 Complete SQL Site Audit Across All 10 JDBC Classes

Every single dialect-sensitive SQL construction site audited across `openhusky-session-jdbc` and `openhusky-cluster-jdbc` will route through `SqlDialect` (leaving **zero** `dialect == JdbcDialect.*` comparisons in main code):

| Class | Current Hardcoded SQL / Branch | Refactored `SqlDialect` Call |
| :--- | :--- | :--- |
| `JdbcSessionSchema` | `CREATE TABLE IF NOT EXISTS`, `textTypeSql()`, `timestampTypeSql()`, `identityPrimaryKeySql()`, `JdbcDialect.createIndexIdempotent` | `createTableIfNotExistsPrefix()`, `longTextTypeSql()`, `timestampTypeSql()`, `identityPrimaryKeySql()`, `SqlDialect.createIndexIdempotent(...)` |
| `JdbcSessionStore` | `lockSessionRow`: `... FOR UPDATE`; `insertEntry`: `dialect == JdbcDialect.POSTGRESQL ? new String[]{"seq_no"} : RETURN_GENERATED_KEYS`; `JdbcDialect.isDuplicateKey(e)` | `tableLockHintSql()` + `appendForUpdate(sql)`; `dialect.usesColumnNameForGeneratedKey()`; `dialect.isDuplicateKey(e)` |
| `JdbcSessionQueryExecutor` | `list()`: `LIMIT ? OFFSET ?`; `findSessionIdByApprovalId()`: `LIMIT 1` | `appendLimitOffset(sql, true)` + `offsetBeforeLimit()` param binding; `appendLimit(sql, 1)` |
| `JdbcClusterSchema` | `CREATE TABLE IF NOT EXISTS`, `BOOLEAN NOT NULL DEFAULT FALSE`, `textTypeSql()`, `timestampTypeSql()`, `identityPrimaryKeySql()`, `createIndexIdempotent` | `createTableIfNotExistsPrefix()`, `booleanTypeSql()` + `booleanFalseLiteral()`, `longTextTypeSql()`, `timestampTypeSql()`, `identityPrimaryKeySql()`, `SqlDialect.createIndexIdempotent(...)` |
| `JdbcSessionLeaseManager` | `tryAcquire`: `... FOR UPDATE`; `JdbcDialect.isDuplicateKey(e)` | `tableLockHintSql()` + `appendForUpdate(sql)`; `dialect.isDuplicateKey(e)` |
| `JdbcRunControlPlane` | `drainSteer`/`drainInject`/`discardAbortableInjects`: `... FOR UPDATE`; `pollFollowUp`/`pollAbort`: `... LIMIT 1 FOR UPDATE`; `JdbcDialect.isDuplicateKey(e)` | `appendForUpdate(sql)`; `appendLimitForUpdate(sql, 1, false)`; `dialect.isDuplicateKey(e)` |
| `JdbcNudgeDispatcher` | `if (pgNotifyChannel == null \|\| dialect != JdbcDialect.POSTGRESQL)` | `if (pgNotifyChannel == null \|\| !dialect.supportsPgNotify())` |
| `JdbcEventStreamLog` | `FALSE` / `TRUE` literals in 8 DML queries; `readAfterWithTerminal`: `LIMIT ?`; `activeRunIdForThread`: `LIMIT 1`; `lockStreamRow`: `FOR UPDATE`; `JdbcDialect.isDuplicateKey(e)` | `booleanFalseLiteral()` / `booleanTrueLiteral()`; `appendLimitOffset(sql, false)`; `appendLimit(sql, 1)`; `appendForUpdate(sql)`; `dialect.isDuplicateKey(e)` |
| `JdbcBackgroundTaskStore` | `markTerminalIfRunning` / `markSuspendedIfRunning`: `FOR UPDATE`; `findStaleRunning`: `LIMIT ?`; `JdbcDialect.isDuplicateKey(e)` | `appendForUpdate(sql)`; `appendLimitOffset(sql, false)`; `dialect.isDuplicateKey(e)` |
| `JdbcScheduleStore` | `cancelAbortableBySession`: `discard_on_abort = TRUE`; `claimDue`: `LIMIT ? FOR UPDATE SKIP LOCKED`; `tryIncrementAutonomousWakeup`: `FOR UPDATE`; `queryDbCurrentTimestamp`: `SELECT CURRENT_TIMESTAMP`; `validateMysqlTimestamp`: `dialect != JdbcDialect.MYSQL`; `JdbcDialect.isDuplicateKey(e)` | `booleanTrueLiteral()`; `appendLimitForUpdate(sql, -1, true)`; `appendForUpdate(sql)`; `currentTimestampQuerySql()`; `dialect.maxTimestamp()`; `dialect.isDuplicateKey(e)` |
| `JdbcA2aTaskStore` | `findLatestByContextId`: `LIMIT 1`; `updateTaskAtomically` / `lockExistingOwner`: `FOR UPDATE`; `JdbcDialect.isDuplicateKey(e)` | `appendLimit(sql, 1)`; `appendForUpdate(sql)`; `dialect.isDuplicateKey(e)` |

### 5.3 Per-Dialect Production SQL Migration Scripts

#### Directory Layout (100% Backward Compatible)

Existing root-level SQL scripts remain intact so existing Flyway/Liquibase configurations referencing `classpath:META-INF/openhusky/sql` do not break. Dialect-specific production directories are added alongside them:

```text
cluster/openhusky-session-jdbc/src/main/resources/META-INF/openhusky/sql/
├── V1__openhusky_session.sql                 (retained for backward compatibility)
├── postgresql/
│   └── V1__openhusky_session.sql             (PostgreSQL 13+ native)
└── mysql/
    └── V1__openhusky_session.sql             (MySQL 8.0+ native)

cluster/openhusky-cluster-jdbc/src/main/resources/META-INF/openhusky/sql/
├── V1__openhusky_cluster.sql                 (retained for backward compatibility)
├── V2__openhusky_wakeup.sql                  (retained for backward compatibility)
├── V3__openhusky_wakeup_counters.sql         (retained for backward compatibility)
├── postgresql/
│   ├── V1__openhusky_cluster.sql             (PostgreSQL 13+ native)
│   ├── V2__openhusky_wakeup.sql              (PostgreSQL 13+ native)
│   └── V3__openhusky_wakeup_counters.sql     (PostgreSQL 13+ native)
└── mysql/
    ├── V1__openhusky_cluster.sql             (MySQL 8.0+ native)
    ├── V2__openhusky_wakeup.sql              (MySQL 8.0+ native)
    └── V3__openhusky_wakeup_counters.sql     (MySQL 8.0+ native)
```

#### Exact Dialect Differences Enforced in Packaged Scripts

| Construct | `postgresql/` (PG 13+) | `mysql/` (MySQL 8.0+) |
| :--- | :--- | :--- |
| Auto-increment PK (`seq_no`) | `BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY` | `BIGINT AUTO_INCREMENT PRIMARY KEY` |
| Large text / JSON columns | `TEXT` | `LONGTEXT` (avoids MySQL 64 KB `TEXT` truncation on tool outputs/snapshots) |
| Timestamps | `TIMESTAMP` (microsecond precision native) | `TIMESTAMP(6) NOT NULL` / `TIMESTAMP(6) NULL` (preserves microsecond ordering; explicit `NULL` prevents legacy `explicit_defaults_for_timestamp=OFF` surprises) |
| Booleans | `BOOLEAN NOT NULL DEFAULT FALSE` | `BOOLEAN NOT NULL DEFAULT FALSE` (alias for `TINYINT(1)` in MySQL 8+) |
| Table options | Standard (none) | `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci` (ensures row-level `FOR UPDATE SKIP LOCKED`, FK cascade, and 4-byte UTF-8 emoji/CJK safety) |
| Index creation | `CREATE INDEX IF NOT EXISTS ...` | `CREATE INDEX ...` (standard MySQL 8.0 syntax; Flyway/Liquibase executes versioned `V*` scripts once) |
| Composite index key length | Unlimited | Verified `<= 1024` bytes under `utf8mb4` (well within InnoDB 3072-byte limit) |
| Active-only dedup uniqueness | `UNIQUE (session_id, active_dedup_key)` (SQL standard: multiple `NULL`s allowed) | `UNIQUE (session_id, active_dedup_key)` (InnoDB natively allows multiple `NULL`s) |

#### Flyway Configuration Example

```yaml
# PostgreSQL 13+
spring:
  flyway:
    locations:
      - classpath:db/migration
      - classpath:META-INF/openhusky/sql/postgresql

# MySQL 8.0+
spring:
  flyway:
    locations:
      - classpath:db/migration
      - classpath:META-INF/openhusky/sql/mysql
```

> Note: Offline tests MUST execute ALL `postgresql/V1~V3` scripts against H2 `MODE=PostgreSQL` and ALL `mysql/V1~V3` scripts against H2 `MODE=MySQL` (stripping or verifying `COLLATE` compatibility if H2 `MODE=MySQL` differs) AND run full store CRUD + fencing + wakeup + event-stream assertions against the script-initialized schemas with `schemaAutoInit(false)`.

---

## 6. Security & Architectural Invariants Checklist

1. **Zero Framework Leakage & Strict Optionality (ArchUnit)**:
   - `OtelArchitectureGuardrailTest`: `dev.openhusky.otel..` depends only on `openhusky-core`, `opentelemetry-api`, and `slf4j-api` (add `io.micrometer..` to forbidden packages).
   - `SessionJdbcArchitectureGuardrailTest` & `ClusterJdbcArchitectureGuardrailTest`: unchanged pure JDK JDBC guarantees; `openhusky-agui` / `openhusky-a2a` stay isolated to `.agui` / `.a2a`.
   - `SpringStarterArchitectureGuardrailTest`:
     - Extend forbidden packages for `dev.openhusky.spring..` with `"dev.openhusky.sandbox.."` and `"dev.openhusky.eval.."`.
     - Extend `openHuskyPropertiesMustNotReferenceOptionalIntegrationTypes()` with `"dev.openhusky.mcp.."`, `"dev.openhusky.skills.."`, `"io.micrometer.."`, `"dev.openhusky.sandbox.."`, `"dev.openhusky.eval.."`.
2. **Low-Cardinality Telemetry Security**:
   - No PII, tenant IDs, session IDs, run IDs, principal IDs, or raw error strings ever enter OTel or Micrometer metric attributes.
   - `openhusky.hitl.approvals.pending` drains deterministically on `RunFinished` across all termination reasons (`ABORTED`, `ERROR`, `SUSPENDED_WAITING_APPROVAL`, `COMPLETED`).
3. **Fail-Closed Multi-Agent HTTP Security**:
   - Both `OpenHuskyAgUiMvcController` and `OpenHuskyA2aMvcController` authenticate requests **before** agent name lookup (preventing unauthenticated agent-name enumeration).
   - Agent names are strictly validated against `^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$` and cannot shadow reserved path literals.
   - Tool isolation is strictly enforced at runtime assembly (`@OpenHuskyTools(agents = ...)` + YAML `tools` filter) so one agent can never invoke another agent's scoped tools.
4. **JDK 17+ & Virtual-Thread Discipline**:
   - Zero `synchronized` blocks across blocking I/O; parallel multi-agent graceful shutdown uses `HuskyExecutors`.
   - Zero JDK 18–21+ APIs (`List.getFirst()`, `Thread.ofVirtual()`, `switch` type patterns, etc.).

---

## 7. Phased Implementation Plan

### Phase 1 — OTel GenAI Metrics (`protocols/openhusky-otel`)
- Upgrade `OpenHuskyOtelConfig` (8-arg record + 4-arg & 7-arg backward-compatible constructors + `Builder.metricsEnabled(boolean)`).
- Implement package-private `OtelMetrics` (all 12 instruments, explicit bucket advice, strict low-cardinality attribute builders, `classifyRetryReason`, `OtelMetrics.disabled()`).
- Wire `OtelMetrics` into `OpenHuskyOtel`, `OtelRunState` (including leak-free `PendingApproval` tracking and `STEP_METRICS_RECORDED` ContextKey guard), and standalone `OtelLlmInterceptor`.
- Update `OtelArchitectureGuardrailTest` (+ forbid `io.micrometer..`) and add comprehensive offline `OtelMetricsTest` using `InMemoryMetricReader`.

### Phase 2 — Extensible `SqlDialect` SPI & Dialect Migration Scripts (`cluster/openhusky-session-jdbc`, `cluster/openhusky-cluster-jdbc`)
- Introduce `SqlDialect` interface + `ServiceLoader<SqlDialect>` discovery + `JdbcDialect implements SqlDialect`.
- Refactor all 10 JDBC schema/store classes to consume `SqlDialect` hooks with zero `dialect == JdbcDialect.*` checks, keeping 100% source & binary compatibility (`dialect(JdbcDialect)` + `dialect(SqlDialect)`, `dialect()` + `sqlDialect()`).
- Add `postgresql/` and `mysql/` V1–V3 migration scripts across both modules (retaining root scripts).
- Add offline tests for custom `ServiceLoader` `SqlDialect` (including `offsetBeforeLimit() == true` SQL:2008 pagination, `SELECT CURRENT_TIMESTAMP FROM DUAL`, `0`/`1` boolean literals) and full H2 `MODE=PostgreSQL` & `MODE=MySQL` execution of all packaged migration scripts with `schemaAutoInit(false)`.

### Phase 3 — Spring Boot Starter Core Upgrades (`integrations/openhusky-spring-boot-starter`)
- Add `OpenHuskyProperties.Session.StoreType.JDBC` + `Session.Jdbc`, `OpenHuskyJdbcSessionAutoConfiguration`, and remove duplicate `JdbcSessionStoreConfiguration` from `OpenHuskyClusterAutoConfiguration` (injecting optional `SqlDialect`).
- Wire `eagerToolExecution`, `bufferOutputUntilParallelGuardrailsPass`, full `openhusky.otel.*` properties, and RFC-021 providers (`volcengine-ark`, `azure-openai`, `azure-openai-responses`, `vertex-ai-express`, `vertex-ai`).
- Implement `OpenHuskyModelRegistry`, `FallbackProvider` auto-assembly, default `ModelBindingResolver` bean, and `@Primary` single-model compatibility.

### Phase 4 — Spring Boot Multi-Agent & Multi-Path MVC (`integrations/openhusky-spring-boot-starter`)
- Extend `@OpenHuskyTools(agents = ...)`, add `NamedAgentRuntimeCustomizer`, `OpenHuskyAgentRegistry`, tool wildcard filtering, and unified parallel `SmartLifecycle` graceful shutdown.
- Implement `OpenHuskyAgUiRunnerRegistry` + multi-agent routes in `OpenHuskyAgUiMvcController` and `OpenHuskyA2aRunnerRegistry` + multi-agent routes in `OpenHuskyA2aMvcController` with Fail-Closed auth-before-lookup.

### Phase 5 — Optional Outer-Ring Auto-Configurations & Guardrails (`integrations/openhusky-spring-boot-starter`)
- Add `<optional>true</optional>` dependencies (`openhusky-mcp`, `openhusky-skills`, `micrometer-core`) to `integrations/openhusky-spring-boot-starter/pom.xml`.
- Implement `OpenHuskyMcpAutoConfiguration`, `OpenHuskySkillsAutoConfiguration`, and `OpenHuskyMicrometerAutoConfiguration`, and register all in `AutoConfiguration.imports`.
- Expand `SpringStarterArchitectureGuardrailTest` and run full `./mvnw -B -ntp test` across JDK 17 and JDK 21.

---

## 8. Verification & Offline Test Matrix

All tests MUST run **100% offline** under `./mvnw -B -ntp test` on **both JDK 17 and JDK 21**:

| Deliverable | Test Class / Scope | Mandatory Offline Test Cases |
| :--- | :--- | :--- |
| **1. OTel GenAI Metrics** | `OtelMetricsTest` (`openhusky-otel`) | (1) `gen_ai.client.token.usage` records `input`/`output`/`cache_read`/`cache_creation` with OTel buckets; (2) `gen_ai.client.operation.duration` & `gen_ai.client.operation.time_to_first_chunk` (TTFT recorded on streaming chunks, omitted on fast-fail pre-chunk error, reset on retry); (3) `openhusky.tool.execution.duration` & `openhusky.tool.calls` across `ok` / `tool_error` / `exception` and `eager=true/false`; (4) `openhusky.hitl.approvals.pending` returns to **exact 0** after approve, deny, run abort, run exception, AND `ApprovalMode.SUSPEND` (and never goes negative on cross-Pod `ApprovalResolved`); (5) `openhusky.hitl.approval.wait.duration` recorded accurately; (6) `openhusky.guardrail.doom_loop.count`, `openhusky.guardrail.triggered.count`, `openhusky.quota.exceeded.count`, `openhusky.run.completed`, `openhusky.llm.retries` (with normalized reason bucket); (7) Strict cardinality assertion verifying NO metric point ever contains `session_id`/`run_id`/`tool_call_id`/`principal_id`/`tenant_id`/`approval_id`; (8) `metricsEnabled=false` emits zero metrics; (9) Nested `OpenHuskyOtel.install` + `OtelLlmInterceptor` produces **zero double-counting**; (10) 4-arg and 7-arg `OpenHuskyOtelConfig` constructors compile and default `metricsEnabled=true`. |
| **2. Standalone JDBC & Core Starter Props** | `OpenHuskyJdbcSessionAutoConfigurationTest`, `OpenHuskyAutoConfigurationTest`, `OpenHuskyOtelAutoConfigurationTest` | (1) `openhusky.session.store=jdbc` creates `JdbcSessionStore` without `openhusky.cluster.mode=jdbc` or `openhusky-cluster-jdbc`; (2) `openhusky.cluster.mode=jdbc` reuses the single `JdbcSessionStore` bean and honors legacy `cluster.schema-auto-init`/`table-prefix` + custom `SqlDialect` bean; (3) `eager-tool-execution`, full `otel.*` properties (`content-capture-mode`, `metrics-enabled`, etc.), and RFC-021 provider types (`volcengine-ark`, `azure-openai` v1/legacy, `azure-openai-responses`, `vertex-ai-express`, `vertex-ai` + `auth-bean`) wire cleanly; (4) Legacy single-provider/single-agent tests pass with zero edits. |
| **3. Multi-Model & Multi-Agent Starter** | `OpenHuskyModelRegistryTest`, `OpenHuskyAgentRegistryTest`, `OpenHuskyMultiAgentMvcTest` | (1) `openhusky.providers.*` + `openhusky.models.*` builds `OpenHuskyModelRegistry`, wires `FallbackProvider` failover + cooldown, exposes `@Primary LlmClient`/`ModelSpec`, and auto-registers `ModelBindingResolver` that rehydrates `ModelChangeEntry`; (2) `openhusky.agents.*` creates isolated `AgentRuntime`s with `@OpenHuskyTools(agents=...)` (including AOP-proxied beans!), YAML `tools` wildcards, `NamedAgentRuntimeCustomizer`, per-agent OTel `gen_ai.agent.name`, and unified parallel `SmartLifecycle` shutdown; (3) AG-UI `/agui/{agentName}/*` and A2A `/a2a/{agentName}` + `/.well-known/agent-card.json` route cleanly, enforce `401` before `404` on unauthenticated calls, return `404` on unknown agent, and reject reserved agent names at startup. |
| **4. Optional MCP / Skills / Micrometer** | `OpenHuskyMcpAutoConfigurationTest`, `OpenHuskySkillsAutoConfigurationTest`, `OpenHuskyMicrometerAutoConfigurationTest` | (1) `OpenHuskyMcpAutoConfiguration` connects to an offline JDK `HttpServer` MCP stub, registers `McpToolkit` as `ToolProvider`, reflects live `tools/list_changed` refresh, respects server-level `agents` scoping, and closes on context shutdown; (2) `OpenHuskySkillsAutoConfiguration` loads classpath + temp-dir skills, registers `load_skill`/`read_skill_resource`, and composes `<available_skills>` into per-agent system prompts; (3) `OpenHuskyMicrometerAutoConfiguration` auto-activates with `SimpleMeterRegistry` when OTel is absent, backs off when OTel metrics are active unless `openhusky.metrics.micrometer.enabled=true`, and emits leak-free low-cardinality metrics. |
| **5. `SqlDialect` SPI & Migration Scripts** | `SqlDialectSpiTest`, `JdbcMigrationScriptsTest` (`session-jdbc`, `cluster-jdbc`) | (1) `ServiceLoader<SqlDialect>` discovers a custom test dialect (with priority override, `offsetBeforeLimit=true`, `0`/`1` booleans, `DUAL` clock query, custom `isDuplicateKey`); (2) All `JdbcDialect` legacy APIs (`dialect(JdbcDialect)`, `dialect()`, `JdbcClusterSchema.initAll(..., JdbcDialect, ...)`) pass unchanged; (3) Packaged `postgresql/V1~V3` execute cleanly on H2 `MODE=PostgreSQL` and `mysql/V1~V3` execute cleanly on H2 `MODE=MySQL`, followed by full store functional tests with `schemaAutoInit(false)`. |
| **6. Guardrails & JDK 17/21** | Full `./mvnw -B -ntp test` | All 19 reactor modules and all 13 ArchUnit guardrail suites pass cleanly on both JDK 17 and JDK 21. |

---

## 9. Recommended Defaults & Open Decisions for Sign-Off

Every section above specifies a concrete, production-safe default; four subtle design boundaries are highlighted here for quick sign-off before implementation:

1. **Spring Boot YAML Key for Default Model / Default Agent (§4.1)**:
   - *Constraint*: Spring Boot's `@ConfigurationProperties` typed `Map<String, ModelProperties>` binder cannot share the same parent key with a scalar `default: smart` (`openhusky.models.default` conflicts with `openhusky.models.<alias>.*`).
   - *Recommended Default*: Use **`openhusky.default-model`** + `openhusky.models.<alias>.*` and **`openhusky.default-agent`** + `openhusky.agents.<name>.*` (also allowing optional `primary: true` inside a single map entry).
   - *Alternative*: Introduce an extra nesting level (`openhusky.models.default-alias` + `openhusky.models.catalog.<alias>.*`), which is more verbose.

2. **Metric Label `gen_ai.system` Parity vs Lean Attributes (§3.3)**:
   - *Recommended Default*: Mirror `gen_ai.provider.name` to legacy `gen_ai.system` on OTel GenAI client metrics ONLY when `config.emitLegacyGenAiSystem()` is `true` (default `true`, matching Span behavior; adds zero series cardinality because it is a 1:1 copy of `gen_ai.provider.name`, while keeping existing OTel SemConv 1.28–1.36 Grafana dashboards working out of the box).

3. **`Wakeup` (`ScheduleDispatcher` / `BackgroundSubagentManager`) in Multi-Agent Mode (§4.5)**:
   - *Recommended Default*: Keep `ScheduleDispatcher` and `BackgroundSubagentManager` bound to the `@Primary AgentRuntime` (default agent) via `@ConditionalOnSingleCandidate(AgentRuntime.class)` when `openhusky.wakeup.enabled=true`, avoiding surprising N-fold background pollers per pod; multi-agent apps needing per-agent schedulers can instantiate additional dispatchers from `OpenHuskyAgentRegistry`.

4. **`JdbcSessionStore.dialect()` Return Type Compatibility (§5.1)**:
   - *Recommended Default*: Add `public SqlDialect sqlDialect()` on all 7 JDBC stores and keep `public JdbcDialect dialect()` returning `(sqlDialect instanceof JdbcDialect jd) ? jd : null` for 100% source & binary compatibility with all existing PG/MySQL/H2 callers (rather than changing `dialect()`'s return type to `SqlDialect`, which would break binary compatibility).
