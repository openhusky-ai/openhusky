# Changelog

All notable changes to OpenHusky are documented in this file.
This project adheres to [Semantic Versioning](https://semver.org/) (while in `0.x`, minor releases may introduce additive APIs and carefully noted refinements).

## [Unreleased]

### Breaking changes

The four `ContinuationPhase` values that resume the agent loop now use the action name followed by `_PENDING`. Update Java references and any filters on turn responses, AG-UI recovery events or OpenTelemetry attributes.

| Previous value | New value |
|---|---|
| `INITIAL_INPUT_PENDING` | `PROCESS_INPUT_PENDING` |
| `MODEL_STEP_PENDING` | `CALL_MODEL_PENDING` |
| `TOOL_BATCH_PENDING` | `EXECUTE_TOOLS_PENDING` |
| `POST_BATCH_PENDING` | `ROUTE_AFTER_TOOLS_PENDING` |

The V5 schema is unchanged. JDBC stores the exact enum name in `continuation_phase`. Use a fresh development store when switching versions and keep the previous store for rollback. Workers using different phase names cannot share a queue.

## [0.7.2] - 2026-12-14

### Added
- [RFC-031](docs/rfc/031-redis-hybrid-cluster-overlay.md) adds the optional [Redis cluster adapter](cluster/openhusky-cluster-redis/README.md) for JDBC deployments. It supports bounded AG-UI replay, cross-node notifications and shared tenant quotas. Redis is disabled by default. When replay history is lost, authorized Durable clients receive a session snapshot when available and a resync error.
- Scheduled tasks use the next claimable time and wake on changes through configured PostgreSQL notifications or enabled Redis. Healthy subscriptions now default to a 60-second fallback check. During mixed-version upgrades, set `openhusky.wakeup.schedule-notified-max-poll-interval` to the ordinary interval (default 5 seconds) to bound delays from missed notifications.
- **Lightweight Durable Turn Runtime (`DurableTurnRuntime`, RFC-028)**:
  - Added backend-agnostic Durable Execution SPIs in `openhusky-core` (`dev.openhusky.core.durable`): `TurnStore`, `ToolExecutionJournal`, `ApprovalStore`, `DurableTurnRuntime`, `DurableExecutionBridge`, `DurableTurnObserver`, `RunOptionsResolver`, 11-phase `ContinuationCheckpoint` crash recovery, fail-closed `ToolRecoveryPolicy` (`SUSPEND_FOR_RECONCILIATION` / `SUSPENDED_UNKNOWN_EFFECT`), operator reconciliation (`reconcileUnknownEffect`), and step-unique 69-char `ToolContext.idempotencyKey`.
  - Added JDBC V5 migrations (`META-INF/openhusky/sql/{generic,postgresql,mysql}/V5__openhusky_durable_turns.sql`) and pure-JDBC implementations in `openhusky-cluster-jdbc`: `JdbcTurnStore` (strict per-session FIFO + atomic lease claim + multi-pod candidate window jitter), `JdbcToolExecutionJournal`, unified `JdbcApprovalStore` (`openhusky_approvals`), DB-clock & epoch-advancing `JdbcSessionLeaseManager`, writer-fenced `JdbcEventStreamLog`, and transaction-aware `JdbcSessionStore.appendToLeafFencedInTransaction`.
  - Added `DurableAgUiStreamBridge` and `/turns` HTTP/SSE endpoints (`Last-Event-ID` resumable streams) in `openhusky-agui`, `OtelDurableTurnObserver` in `openhusky-otel`, `OpenHuskyDurableAutoConfiguration` in `openhusky-spring-boot-starter`, and runnable `DurableOrderRefundDemoServer` in `openhusky-examples`.
- **1.0 Architecture Convergence (`AgentDefinition`, `RuntimeInfrastructure`, `DurableInfrastructure`)**:
  - Added immutable `AgentDefinition` (`AgentDefinition.builder(id)`, `filterTools`, `AgentRuntime.builder(definition)`) and canonical `agentId` propagation to new `SessionHeader`s, Spring `OpenHuskyAgentRegistry`, and `OpenHuskyOtel` default agent naming.
  - Added `RuntimeInfrastructure` and `DurableInfrastructure` (including `DurableInfrastructure.inMemory()`) in `openhusky-core`, `JdbcCluster.infrastructure()` / `durableInfrastructure()` in `openhusky-cluster-jdbc`, and borrowed-bean bundle auto-wiring in `OpenHuskyInfrastructureConfiguration` (`openhusky-spring-boot-starter`).
  - Published [docs/architecture-towards-1.0.md](docs/architecture-towards-1.0.md) and [docs/api-freeze-1.0.md](docs/api-freeze-1.0.md) establishing the 1.0 compatibility contract (100% source and binary compatible).

### Changed
- **Unified Direct & Durable `AgentLoop` (`TurnExecutionHost`, RFC-029)**:
  - Re-rooted `DurableExecutionBridge` onto the same 4-phase `AgentLoop.runTurn` (`INPUT -> MODEL -> BATCH -> POST_BATCH`) kernel via package-private `TurnExecutionHost` / `DurableTurnHost`, retiring `DurableTurnExecutor` (-1,108 net runtime LOC) with zero Direct-mode overhead and full behavioral parity (`DirectVsDurableParityTest`).
- **Modularized `AgentRuntime` & Single-Pass Spring Tool Filtering**:
  - Extracted package-private `WakeupDispatcher`, `RunRegistry`, `RuntimeEvents`, and `DefinitionDraft` from `AgentRuntime`, and eliminated the temporary `probe` runtime during Spring Boot tool filtering.
- **Virtual-Thread Offloading for Background Maintenance**:
  - Offloaded blocking JDBC heartbeats, stale-turn reaping, and retention cleanup from timer threads onto `HuskyExecutors` virtual-thread pools with per-task in-flight guards to prevent head-of-line blocking.

### Fixed
- **Durable Turn Isolation, MySQL UTC Clock & Bounded Cleanup**: Fenced durable writes and control commands by `executionIncarnation`, preserved guardrail outcomes and scheduled wakeup accounting across retries, enforced session ownership and error sanitization, used `UTC_TIMESTAMP(6)` + UTC decoding on real MySQL/MariaDB servers without mutating shared connection-pool session timezone, bounded repeated lease-expiry cleanup loops via `cleanupAttempts` quarantine, and fixed W4 handoff recovery when interceptors strip `toolDetails`.
- **Schedule Inject Deduplication, Active-Window Folding & Flow `agentId` Propagation**: Tightened scheduled inject deduplication to match consumed `sched:` command IDs instead of arbitrary user metadata fields, reused the loaded active window to avoid redundant full-branch reads on non-compacted or in-window schedule retries, and propagated `runtime.agentId()` when `AgentFlowNode` forks child sessions with `inheritParentHistory`.
- **Examples & Test Stability**: Used a thread-safe event collector in `McpBidirectionalExample`, synchronized branch start in `ParallelFlowNestedAndAtomicMergeTest`, and handled transient H2 `INFORMATION_SCHEMA.SESSIONS` NPE in `RepairDuringPurge`.

## [0.7.1] - 2026-12-12

### Added
- **Unified Pure-JDBC Cluster Facade (`JdbcCluster`) & Transactional Fencing SPI (`JdbcFencingGuard`)**:
  - Added `dev.openhusky.cluster.jdbc.JdbcCluster` (`AutoCloseable`) wiring `JdbcSessionLeaseManager`, `JdbcSessionStore` (always bound with `.fencingGuard(leaseManager.fencingGuard())` and aligned `sessionTablePrefix`), and lazy `JdbcRunControlPlane` / `JdbcScheduleStore` / `JdbcBackgroundTaskStore` / `JdbcArtifactStore` / `JdbcMemoryStore` from a single `DataSource`.
  - Added pure-JDBC `dev.openhusky.session.jdbc.JdbcFencingGuard` SPI in `openhusky-session-jdbc` and automatic Spring Boot wiring in `OpenHuskyClusterAutoConfiguration` / `OpenHuskyJdbcSessionAutoConfiguration`.
- **Durable HITL Approval Cancellation (`AgentSession.cancelPendingApproval` & `RunControlPlane.markApprovalCancelled`)**:
  - Added durable, lease- and fencing-protected `AgentSession.cancelPendingApproval(approvalId, reason)` and atomic `RunControlPlane.markApprovalCancelled` / `isApprovalCancelled` across `InMemoryRunControlPlane` and `JdbcRunControlPlane` (zero schema changes), ensuring cancellations during concurrent `compactNow()` or active runs converge cleanly without leaving orphaned checkpoints.

### Changed
- **Unified Collision-Free Flyway Migration Layout (`META-INF/openhusky/sql/{generic,postgresql,mysql}/V1..V4__*.sql`)**:
  - Reorganized JDBC SQL migrations into three flat sibling dialect directories (`generic/`, `postgresql/`, `mysql/`) with strictly unique version numbers across `openhusky-session-jdbc` and `openhusky-cluster-jdbc`: `V1__openhusky_session.sql`, `V2__openhusky_cluster.sql`, `V3__openhusky_scheduling.sql` (consolidating background tasks, schedules, wakeup counters, and `openhusky_schedule_quota_locks`), and `V4__openhusky_artifacts_and_memory.sql`.
  - Standardized all MySQL DDL scripts and `JdbcDialect.MYSQL` auto-init tables on `COLLATE=utf8mb4_bin` to match Java/PostgreSQL case-sensitive multi-tenant identifier semantics, paired with read-side exact-scope guards in `JdbcMemoryStore` and `JdbcArtifactStore`.
- **Fail-Fast Ambiguous Single-Slot Bean Wiring in Spring Boot Starter**:
  - Replaced silent-skip `ObjectProvider.ifUnique` on `QuotaPolicy` and other single-slot coordination, security, storage, and `SqlDialect` beans in `openhusky-spring-boot-starter` with `SpringBeanResolution.resolveOptionalUnique(...)` so multiple candidates without `@Primary` fail startup with an actionable error instead of silently disabling protections.

### Fixed
- **Session Fencing & Multi-Pod Lease Takeover (R01, R02)**: Added `SessionStore.advanceFencingEpoch(...)` across memory, JSONL, SQLite, and JDBC stores (with per-session `ReentrantLock` in `InMemorySessionLeaseManager` and `WeakReference` in `SessionExecutionCoordinator`) so restarted runtimes resume monotonic epochs without rejecting the first write, and enforced strict `leases -> sessions` lock order so zombie pods are rejected immediately upon takeover even before the new holder's first write or before a session row exists.
- **HITL Approval Admission, Turn Budgets & A2A Task Lifecycle (R03, R04, R12, R18)**: Moved `tryClaimApproval` after `acquireQuotaLease` so quota rejections stay retryable; deferred A2A `WORKING` transition on approval resume until `AgentEvent.RunStarted` so `QuotaExceededException` / `SessionBusyException` keep `INPUT_REQUIRED` without getting stuck; cleaned up canceled approvals and trailing control-plane aborts on all exit paths; preserved typed `stepInTurn` on `SessionEntry.PendingApprovalEntry` across suspend/resume; and tightened `A2aApprovalParser` so ordinary business `DataPart` payloads are not misclassified as approvals.
- **Schedule Concurrency, Idle Wakeups & Event Ordering (R05, R06, R13)**: Serialized concurrent `JdbcScheduleStore.create(...)` via `openhusky_schedule_quota_locks` before any snapshot read; deferred step-1 user message persistence past step-1 quota admission, classified 0-step quota/abort wakeups as `FAILED_TRANSIENT`, and released/unclaimed consumed injects cleanly; fixed `JdbcEventStreamPoller` local delivery to detect sequence gaps, catch up from DB (compatible with retention trimming), and defer `onTerminal` until subscribers drain all events.
- **Streaming Providers, MCP Transport & Sandbox Line Buffering (R07, R08, R09, R17)**: Rejected truncated/unterminated SSE streams before `Done` across `OpenAiChatCompletionsProvider`, `GoogleGeminiProvider`, and `AnthropicMessagesProvider`; bounded `StreamableHttpMcpTransport` with a single shared deadline, async stream-close watchdog, immediate SSE match-and-stop, and unified JSON-RPC `id` correlation; bounded progress line buffers (`16 KiB` UTF-8-safe truncation) in `ProcessRunner` and `InstaBoxOutputBuffers` with zero allocation when no progress emitter is attached.
- **Flow, Eval/DevUI & Harness Web UI (R11, R14, R15, R16)**: Prevented thread-starvation deadlock on nested `ParallelFlowNode` using a bounded caller executor by running nested branches inline; staged branch writes in `LinkedHashMap` for atomic conflict-free merging; fixed multi-turn final assistant extraction in `EvalSetReport`, `LlmJudgeGrader`, `SessionTrajectoryImporter`, and `DevUiEvalExporter`; and added `SessionStateGuard` in `openhusky-harness/web` preventing stale cross-session or out-of-order async responses from overwriting the active session detail.

## [0.7.0] - 2026-12-10

### Added
- **Dynamic Tooling (`ToolProvider`), First-Class `ToolContext.state()`, Zero-Dependency Schema DX & Multi-Tenant MCP (RFC-020)**:
  - Added per-step dynamic `ToolProvider` / `ToolResolutionContext` and immutable `ResolvedToolCatalog` across `AgentRuntime`, `RunOptions`, `AgentLoop`, `EagerToolDispatcher`, `ToolBatchExecutor`, and `ApprovalCheckpointRecovery` (preserving deterministic `LinkedHashMap` insertion order across JVMs for Prompt Cache stability).
  - Promoted read-only, deeply frozen `ToolContext.state()` (backed by `StateSnapshotFreezer` in `openhusky-session`) and added compile-time typed `ToolContextKey<T>` attributes alongside internal-key overwrite protection.
  - Upgraded `@ToolParam` to target `PARAMETER`, `RECORD_COMPONENT`, and `FIELD`, added zero-dependency reflective reading of Bean Validation (`jakarta.validation.constraints.*` / `javax.validation.constraints.*`) and Swagger (`@Schema`) metadata plus `sealed interface` polymorphic schemas in `JsonSchemaGenerator`, and added pre-compiled tool argument validation in `AnnotatedToolScanner`.
  - Upgraded `openhusky-mcp` for multi-tenant SaaS: `McpRequestContext` propagation, per-request `McpAuthProvider`, tenant-scoped stateful/stateless `StreamableHttpMcpTransport` session pooling, live `notifications/tools/list_changed` debounced refresh, and `McpToolkit.asToolProvider()`, plus `ReplayToolProvider` in `openhusky-eval`.
- **Enterprise Cloud Model Gateways, Dynamic `RequestAuth`, Multimodal `DocumentBlock`, `ServerTool` & Externalized `ModelCatalog` (RFC-021)**:
  - Added `RequestAuth` SPI (`RequestAuth.bearer(...)`, `RequestAuth.header(...)`, custom per-attempt request signers with UTF-8 body bytes) in `openhusky-ai` so rotating Entra ID / GCP ADC / OAuth2 / HMAC credentials refresh transparently on every attempt and retry with zero cloud SDK dependencies.
  - Added first-class pure-JDK `Providers` factories for **Azure OpenAI** (`azureOpenAi`, `azureOpenAiResponses`, `azureOpenAiLegacy`), **Google Vertex AI Gemini** (`vertexAiGemini`, `vertexAiGeminiExpress`), and **Volcengine Ark** (`volcengineArk`).
  - Added `ContentBlock.DocumentBlock` (PDF/Docs via Base64, URL, or provider `fileId`) across all 4 wire encoders, `openhusky-session`, `openhusky-core`, `openhusky-otel`, `openhusky-agui`, `openhusky-a2a`, and `openhusky-eval`.
  - Added `ServerTool` (`webSearch()`, `codeExecution()`, `urlContext()`, `raw(JsonNode)`) pass-through coexisting cleanly with client-executed `AgentTool`s.
  - Externalized `ModelCatalog.defaults()` into `META-INF/openhusky/models.json` with `ModelCatalog.fromJson(...)` and overlay support.
- **Non-Bypassable Content Safety Guardrails & Cross-Run Tenant Quotas (RFC-022)**:
  - Added `dev.openhusky.core.guardrail`: `InputGuardrail` (`BLOCKING` and `PARALLEL_TRIPWIRE` modes with optional output buffering until parallel checks pass), real-time `OutputStreamGuardrail`, `SlidingWindowBatchOutputGuardrail`, `KeywordBlocklistGuardrail`, `RegexPiiGuardrail` (including Chinese ID card & Luhn validation), `GuardrailAction`, and `GuardrailDirection` — non-bypassable at runtime level with `RunTerminationReason.GUARDRAIL_BLOCKED` and `AgentEvent.GuardrailTriggered`.
  - Added `dev.openhusky.core.quota`: `QuotaPolicy` SPI, `InMemoryTenantQuotaPolicy` (concurrent runs, subagent concurrency, RPM, TPM, daily USD cost), and `QuotaExceededException` mapped to HTTP `429 Too Many Requests` (`Retry-After`) in `openhusky-agui` and `openhusky-spring-boot-starter`.
- **Low-Cardinality OTel Metrics, Multi-Model / Multi-Agent Spring Boot Starter & Extensible `SqlDialect` SPI (RFC-023)**:
  - Added 13 low-cardinality OpenTelemetry `Meter` instruments in `openhusky-otel` (`OtelMetrics`): `gen_ai.client.token.usage`, `gen_ai.client.operation.duration`, `gen_ai.client.operation.time_to_first_chunk`, `openhusky.tool.execution.duration`, `openhusky.tool.calls`, `openhusky.hitl.approvals.pending`, `openhusky.hitl.approval.wait.duration`, `openhusky.guardrail.doom_loop.count`, `openhusky.guardrail.triggered.count`, `openhusky.quota.exceeded.count`, `openhusky.run.completed`, `openhusky.llm.retries`, and `openhusky.agent.handoffs` (RFC-025).
  - Upgraded `openhusky-spring-boot-starter` with multi-provider / multi-model + `FallbackProvider` routing (`OpenHuskyModelRegistry`), multi-agent runtimes (`OpenHuskyAgentRegistry`, `NamedAgentRuntimeCustomizer`, per-agent `/agui/{agentName}/*` & `/a2a/{agentName}` endpoints), standalone `OpenHuskyJdbcSessionAutoConfiguration` (`openhusky.session.store=JDBC`), `OpenHuskyMcpAutoConfiguration`, `OpenHuskySkillsAutoConfiguration`, `OpenHuskyMicrometerAutoConfiguration`, and full `openhusky.otel.*` / `eager-tool-execution` / cloud provider properties.
  - Added extensible `SqlDialect` SPI (with `ServiceLoader` auto-discovery for Oracle, SQL Server, Dameng DM8, OceanBase, KingbaseES, etc.) in `openhusky-session-jdbc` and dedicated PostgreSQL & MySQL Flyway/Liquibase migration scripts (`META-INF/openhusky/sql/{postgresql,mysql}/V1..V4__*.sql`).
- **`ArtifactStore` (Multi-Pod Offload), Long-Term `MemoryStore` & Standardized `KnowledgeRetriever` Citations (RFC-024)**:
  - Added `dev.openhusky.core.artifact`: tenant-scoped `ArtifactStore` SPI (`InMemoryArtifactStore`, `LocalFileArtifactStore`, and zero-middleware `JdbcArtifactStore` in `openhusky-cluster-jdbc`), `ArtifactToolkit` (`read_artifact` / `list_artifacts`), and `OutputOffloadToolInterceptor.spillingTo(ArtifactStore, maxInlineChars)` eliminating host-path leakage and surviving multi-Pod failover.
  - Added `dev.openhusky.core.memory`: `MemoryStore` SPI (`InMemoryMemoryStore` & `JdbcMemoryStore` with GDPR erasure), `MemoryToolkit` (`memory_remember`, `memory_recall`, `memory_forget`), and non-blocking `AsyncMemoryIngestionListener` + `MemoryExtractor`.
  - Added `dev.openhusky.core.knowledge`: `KnowledgeRetriever` SPI, `KnowledgeChunk`, structured `Citation` (emitted on `ToolResult.details`), and `KnowledgeToolkit` (`search_knowledge`), plus `V4__openhusky_artifacts_and_memory.sql` and `OpenHuskyJdbcArtifactMemoryAutoConfiguration`.
- **Same-Session `Handoff` (`AgentProfile`), `extensions/openhusky-flow` & `PlanToolkit` (RFC-025)**:
  - Added `dev.openhusky.core.handoff` (`AgentProfile`, `HandoffTool` `transfer_to_<profileId>`, `AgentEvent.AgentHandoff`, `PermissionPolicy.strictest(...)`) and zero-DDL `SessionEntry.ProfileChangeEntry` in `openhusky-session` for zero-re-narration, single-lease, single-SSE-stream specialist handoffs.
  - Published new zero-dependency module **`extensions/openhusky-flow`** (`dev.openhusky:openhusky-flow`): pure-JDK deterministic orchestration (`Flows.sequential`, `Flows.parallel` with mandatory isolated child sessions and `FailurePolicy`, `Flows.route`, `Flows.loop` / `Flows.whileLoop`, `Flows.agent`, `Flows.step`, thread-safe `FlowContext` blackboard, and `FlowObserver`), guarded by `FlowArchitectureGuardrailTest`.
  - Added `dev.openhusky.core.plan.PlanToolkit` (`update_plan` tool syncing structured multi-step progress into `plan` state namespace via `STATE_DELTA`).
- **Eval LLM-Judge Closed Loop & Publishable Embedded DevUI (`extensions/openhusky-devui`) (RFC-026)**:
  - Upgraded `extensions/openhusky-eval` with structured JSON-Schema `LlmJudgeGrader` (`rubric`, `responseEquivalence`, `hallucinationCheck`, odd majority voting, XML data fencing, Fail-Closed parsing), declarative `EvalSet` JSON (`EvalSetLoader`, `EvalSetRunner` with `LIVE` / `TOOL_REPLAY` / `FULL_OFFLINE` modes), `EvalSetDiff` CI gating, and self-contained offline `HtmlEvalReportRenderer` (single reports & A/B diffs).
  - Published new zero-framework module **`extensions/openhusky-devui`** (`dev.openhusky:openhusky-devui`): one-line embedded developer workbench (`OpenHuskyDevUi.serve(runtime, 8089)`), pure-JDK HTTP server + zero-Node embedded vanilla SPA (multi-agent switcher, live AG-UI SSE chat, interactive HITL approve/modify/reject, session tree/state/tool inspector, and optional 1-click Cassette / `EvalSet` export via `openhusky-eval`), plus opt-in `OpenHuskyDevUiMvcAutoConfiguration` (`openhusky.devui.enabled=true`) in `openhusky-spring-boot-starter`, guarded by `DevUiArchitectureGuardrailTest`.
- **Bidirectional MCP: Resources, Prompts & Pure-JDK Stateless-First MCP Server (RFC-027)**:
  - Added `McpResourceToolkit` (capability-gated `ToolProvider` exposing `mcp__list_resources` & `mcp__read_resource` with `maxChars` / `maxBytes` protection), `McpToolkit.serverInstructions(...)` / `appendServerInstructions(...)`, and `McpPromptMapper` (`PromptResult` → `openhusky-ai` `List<Message>` with `TextBlock`/`ImageBlock`/`DocumentBlock`).
  - Added pure-JDK, zero-Servlet, zero-Spring MCP Server (`dev.openhusky.mcp.server`): Stateless-first `McpServer` (with opt-in tenant-bound stateful `Mcp-Session-Id` LRU+TTL mode), exposing `AgentTool`s, `@Tool` beans, `ToolProvider`s, first-class `AgentRuntime` (`agentTool(...)`), `McpServerResource` / `McpServerResourceTemplate`, and `McpServerPrompt` with Fail-Closed `PermissionPolicy`, `ToolInterceptor`s, `AbortSignal` cancellation, and `notifications/progress` over `StdioMcpServerTransport` and `JdkHttpMcpServerHandler` / `McpHttpServer` (lazy JSON → SSE upgrade, loopback-by-default fail-closed auth, `Origin` DNS-rebinding & `413` guards).
  - Added `openhusky.mcp.register-resource-tools` / `include-server-instructions` and multi-bean `SystemPromptDecorator` composition in `openhusky-spring-boot-starter`.

### Changed
- Added `extensions/openhusky-flow` and `extensions/openhusky-devui` to the reactor and `openhusky-bom` (now **21 reactor modules / 18 published Maven artifacts including BOM**, guarded by **15 ArchUnit suites** and verified by **892 offline tests** across JDK 17 and JDK 21).

### Fixed
- Fixed cross-JVM prompt-cache invalidation caused by salted `Map.copyOf(...)` iteration order on `AgentRuntime.tools` and `McpToolkit.clients`, fixed `@ToolParam` target annotations for `record` components and fields, enforced deep snapshot immutability via `StateSnapshotFreezer`, fixed multi-bean `SystemPromptDecorator` composition in Spring Boot Starter, and hardened concurrent/timeout/replay edge cases across the offline test suite.

## [0.6.0] - 2026-12-09

### Added
- **Non-Destructive Step-Boundary `Command.Inject` & Unified AgentScope-Style Async Subagents (RFC-018)**:
  - Extended `RunControlPlane.Command` with idempotent `Command.Inject` (`drainInject`, `discardAbortableInjects`, and `publishIdempotent` across both `InMemoryRunControlPlane` and `JdbcRunControlPlane` with zero DDL changes to `openhusky_control_commands`).
  - Integrated non-destructive step-boundary `Inject` draining in `AgentLoop` (`commitToolBatchOutcome`, `handleNoToolCallsBranch`, `drainFollowUpTurns`, and `ConcurrentRunAdmission` tail handoff) so background completions are perceived on the very next LLM step without skipping in-flight tools, while protecting `endsTurnOnSuccess()`, `promptStructured()`, and `ApprovalMode.SUSPEND` checkpoints.
  - Added `WakeupRunOptionsResolver` (zero-secret BYOK rehydration on IDLE wakeups), `WakeupOutcome` (permanent vs transient failure classification and `quietOnNoAction` silence detection), `AgentRuntime.deliverInjectAsync(...)`, and new `AgentEvent` records (`ContextInjected`, `BackgroundTaskUpdated`, `ScheduleUpdated`).
  - Upgraded `SubagentTool` into a single unified sync-or-async entry point: 100% backward compatible by default; attaching `.backgroundManager(...)` (eager or lazy `Supplier<BackgroundSubagentManager>`) adds AgentScope-style `wait_seconds` (`0` = immediate async; `> 0` = sync with seamless transition to background on timeout), paired with `BackgroundSubagentManager`, `BackgroundTaskStore` (`InMemoryBackgroundTaskStore` & `JdbcBackgroundTaskStore`), and `SubagentControlToolkit` (`send_subagent`, `list_subagents`, `get_subagent_result`, `stop_subagent`).
- **Durable Scheduled Wakeup & Bounded Recurrence (RFC-019)**:
  - Added pure-JDK `dev.openhusky.core.schedule`: DST-safe 5-field `CronExpression`, `ScheduleStore` (`InMemoryScheduleStore` & `JdbcScheduleStore` with `FOR UPDATE SKIP LOCKED`, DB `CURRENT_TIMESTAMP` skew resistance, and portable `active_dedup_key` uniqueness), `ScheduleDispatcher` (deterministic occurrence `commandId`, `OverlapPolicy.INJECT_AT_STEP` / `SKIP_IF_BUSY`, `TimerCondition` early-cancel, atomic `ScheduleQuotas`, `minInterval` enforcement on delay/interval/cron, `maxAutonomousWakeupsWithoutHumanInput` anti-self-rearming cap, missed-tick single-flight coalescing + jitter, and exponential backoff → `DEAD_LETTER`), `ScheduleToolkit`, and opt-in `TimeContextInterceptor`.
  - Added `V2__openhusky_wakeup.sql` and `JdbcClusterSchema.initWakeupTables(...)` in `cluster/openhusky-cluster-jdbc`.
- **AG-UI Background Wakeup Bridge & Spring Boot Wakeup Auto-Configuration**:
  - Mapped `ContextInjected`, `BackgroundTaskUpdated`, and `ScheduleUpdated` in `AgUiEventMapper`, and upgraded `AgUiRunner` (`AutoCloseable`) to bridge untracked background/scheduled IDLE wakeup runs into `EventStreamLog`.
  - Added `openhusky.wakeup.*` properties (`enabled=false` default opt-in), `WakeupRunOptionsResolver` auto-wiring, JDBC wakeup store beans in `OpenHuskyClusterAutoConfiguration`, circular-dependency-free lazy tool registration, and ordered `SmartLifecycle` graceful shutdown (`DEFAULT_PHASE - 50` before `AgentRuntime` at `DEFAULT_PHASE - 100`).
- **Zero-Extra-Round-Trip Presentation Tools, Context Strategy SPI & O(window) Session Loading**:
  - Added `AgentTool.endsTurnOnSuccess()` presentation tools closing pure presentation batches as `END_TURN` and `metadata.toolName` on AG-UI `TOOL_CALL_RESULT`.
  - Added pluggable `TokenEstimator` SPI, usage-anchored context estimation persisted on request baselines, and `ContextStrategy` / `ContextPipeline` stage SPIs (`MessagePruner`, `CutPointSelector`, `Compactor`).
  - Added O(window) `ActiveSessionWindow` SPI, materialized `SessionHead`, `RunWindowState`, single-step projection snapshot forwarding, and bounded event-driven AG-UI stream tailing.

### Changed
- Excluded `openhusky-harness` (top-level coding workbench application) from Maven Central publishing (`<skipPublishing>true</skipPublishing>`) and removed it from `openhusky-bom` so Maven Central publishes strictly the 15 embeddable library modules plus `openhusky-bom` and `openhusky-parent`.

### Fixed
- Hardened proactive OAuth refresh, non-2xx HTTP error reads, stream timeouts, active-window reload races, concurrent permission-policy revocation scoping, lease/SSE thread lifecycles, and timer early-cancellation ordering before terminal subagent event broadcast.

## [0.5.1] - 2026-12-07

### Changed
- **Architecture & Modularity Decomposition (Zero Breaking Changes)**:
  - Decomposed oversized runtime, protocol, sandbox, transport, cluster, and starter classes into focused, package-private `final` collaborators with clear lock ownership and zero behavioral regressions:
    - `core/openhusky-core`: extracted `ControlPlaneBridge`, `ModelStepExecutor`, `ApprovalCheckpointRecovery` from `AgentLoop`; `SessionLeaseRunner`, `ConcurrentRunAdmission` from `AgentSession`; and shared `AbortableTaskExecutor` + `ToolApprovalGate` across `ToolInvocationRunner`, `ToolBatchExecutor`, and `EagerToolDispatcher`.
    - `sandbox/openhusky-sandbox-instabox`: decomposed `InstaBoxSandbox` and `InstaBoxSandboxProvider` into `InstaBoxWireClient`, `InstaBoxMachineLifecycle`, `InstaBoxFileClient`, `InstaBoxExecClient`, and `InstaBoxOutputBuffers`.
    - `protocols/openhusky-agui`, `protocols/openhusky-a2a`, and `integrations/openhusky-spring-boot-starter`: extracted container-neutral `AgUiHttpProtocol` and `A2aRpcProtocol`, split JDK SSE sessions, stream tailer, and approval/message mappers, and consolidated duplicate Spring MVC SSE bridges into `SpringMvcSseBridge`.
    - `core/openhusky-ai`: consolidated shared transport helpers in `TransportSupport` and extracted stateless per-protocol `*RequestEncoder` collaborators.
    - `cluster/*`: extracted shared `JdbcSupport`, schema/query executors, `JdbcEventStreamPoller`, `JdbcAgUiEventCodec`, and `JdbcNudgeDispatcher`.
    - `openhusky-harness`, `extensions/openhusky-eval`, and `protocols/openhusky-mcp`: split `HarnessMcpSettingsHandler` and provider/MCP codecs, promoted `ActiveTrajectory`, and unified `McpClient` pagination loops.
  - Polished intra-class readability across 10 core orchestration classes with top-down step skeletons and internal context records, eliminating local branch/EOF/failure duplication.

## [0.5.0] - 2026-12-05

### Added
- **Stateless Multi-Pod Distributed Runtime, Suspended HITL & Resumable AG-UI Streams (RFC-014)**:
  - Added fenced/CAS `SessionStore` append methods (`appendToLeafIfMatch`, `appendToLeafFenced`, `StaleSessionWriteException`) and durable append-only entries `SessionEntry.ApprovalGrantEntry` (cluster-wide `APPROVE_SESSION` persistence with `policyFingerprint` isolation) and `SessionEntry.PendingApprovalEntry` (zero-secret HITL suspension checkpoint).
  - Added cluster SPIs in `dev.openhusky.core.cluster`: `SessionLeaseManager` (monotonic `fencingToken`, background lease renewal decoupled from LLM token streaming, split-brain abort on lease loss), `RunControlPlane` (Durable Write + Ephemeral Nudge inbox for cross-pod `Abort`/`Steer`/`FollowUp`, atomic `tryClaimApproval` Compare-And-Consume, and zero-evaporation follow-up lease handoff), `ConcurrentRunPolicy` (`REJECT`, `STEER`, `FOLLOW_UP`, `INTERRUPT`), `ApprovalMode` (`BLOCKING`, `SUSPEND`), `AgentSession.resumeApproval(...)`, `PendingApprovalPolicy` (`SUPERSEDE_AND_CONTINUE`, `REJECT_UNTIL_RESOLVED`), crash self-healing for dangling `tool_calls`, deterministic `ToolContext.idempotencyKey()`, `ModelBindingResolver` auto-rehydration, and `AgentRuntime.shutdownGracefully(Duration)`.
  - Added resumable AG-UI SSE streams (`EventStreamLog` SPI, `InMemoryEventStreamLog`, `id: <seq>` + `Last-Event-ID` subscribe-before-replay deduplication) and multi-pod endpoints (`POST /follow-up`, `GET /runs/{runId}/stream`, `GET /threads/{threadId}/status`, suspend/resume `POST /approve`) across both `AgUiJdkHttpHandler` and `OpenHuskyAgUiMvcController`.
  - Added official pure-JDBC cluster modules: `cluster/openhusky-session-jdbc` (`dev.openhusky:openhusky-session-jdbc`, `JdbcSessionStore` with `FOR UPDATE` CAS & fencing epochs for PostgreSQL/MySQL/H2) and `cluster/openhusky-cluster-jdbc` (`dev.openhusky:openhusky-cluster-jdbc`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane` with optional PG `LISTEN/NOTIFY`, `JdbcEventStreamLog`, `JdbcA2aTaskStore`, plus versioned `V1__openhusky_*.sql` migrations).
  - Added `OpenHuskyClusterAutoConfiguration` (`openhusky.cluster.*`) and `SmartLifecycle` graceful shutdown in `openhusky-spring-boot-starter`.
- **Agent2Agent (A2A) Protocol Adapter — Client & Server (RFC-015)**:
  - Added `protocols/openhusky-a2a` (`dev.openhusky:openhusky-a2a`), a zero-framework, zero-Servlet, zero-JDBC A2A protocol module supporting `AgentCard` discovery (`/.well-known/agent-card.json` & legacy `/.well-known/agent.json`), tolerant `A2aPart` (`TextPart`, `DataPart`, `FilePart`), and JSON-RPC 2.0 + SSE (`message/send`, `message/stream`, `tasks/get`, `tasks/cancel`).
  - **Client**: `A2aClient`, `A2aToolkit`, and `A2aAgentTool` (`a2a__<alias>`) mounting remote A2A agents directly into `AgentRuntime` with `PermissionPolicy`, `AbortSignal` → `tasks/cancel`, streaming progress, and W3C `traceparent` propagation.
  - **Server**: `A2aTaskRunner`, `A2aTaskStore` (`InMemoryA2aTaskStore` & multi-pod `JdbcA2aTaskStore`), `A2aJdkHttpHandler` (with fail-closed `A2aHttpPrincipalResolver` & `A2aRunOptionsResolver`), `input-required` ↔ `ApprovalMode.SUSPEND` HITL suspend/resume, and Spring Boot MVC auto-configuration (`openhusky.a2a.*`, `OpenHuskyA2aMvcController`, `SpringA2aPrincipalResolver`).
- **Opt-in Streaming Eager Tool Execution, Fine-Grained Timing & Cancel Telemetry, and `NO_PROGRESS` (RFC-016)**:
  - Added mid-stream `StreamEvent.ToolCallEnd` emission in `OpenAiChatCompletionsProvider` and `AbortSignal.abortedAt()`.
  - Added opt-in `eagerToolExecution(boolean)` (default `false`) on `AgentRuntime.Builder` and `RunOptions.Builder`: eagerly dispatches `PARALLEL_SAFE` + `ALLOW` tools on `ToolCallEnd` during LLM streaming, buffers `ToolCallProgress`, cancels/discards cleanly on stream error/retry/abort/steering, and commits results & `stateDelta` in original `toolCalls` order.
  - Added fine-grained telemetry: `ttftMs`, `generationMs`, `totalMs` on `AgentEvent.StepFinished`; `approvalWaitMs`, `executionMs`, `eagerlyExecuted` on `AgentEvent.ToolCallFinished`; 3-stage `CancelTiming` (`cancelAcceptedAt` → `outputStoppedAt` → `cleanupCompletedAt`) on `AgentEvent.RunFinished` and `RunResult`; `RunTerminationReason.NO_PROGRESS` for doom-loop `BREAK` halts; and matching OTel attributes/events in `openhusky-otel`.
- **OTel GenAI 2025–2026 Upgrade & `extensions/openhusky-eval` (RFC-017)**:
  - Upgraded `protocols/openhusky-otel` with `ContentCaptureMode` (`NO_CONTENT`, `SPAN_ONLY`, `EVENT_ONLY`, `SPAN_AND_EVENT`), bounded OTel GenAI `parts[]` JSON serialization (`gen_ai.system_instructions`, `gen_ai.tool.definitions`, `gen_ai.input.messages`, `gen_ai.output.messages`), `gen_ai.client.inference.operation.details` span events, `gen_ai.truncated`, `maxCapturedChars`, and zero-coupling `trajectoryUriResolver` (`openhusky.trajectory.uri` / `openhusky.trajectory.id`).
  - Added `extensions/openhusky-eval` (`dev.openhusky:openhusky-eval`): lossless append-only JSONL `TrajectoryRecorder` (with default `DefaultSensitiveKeyRedactor`, tail-based `TrajectoryFilter`, and zero-OTel `TraceContextSupplier`), `SessionTrajectoryImporter`, fail-closed `ReplayToolInterceptor` (`CanonicalJson` + `ignoreArgPaths` + FIFO + null-preserving `stateDelta` + `FaultInjector`), offline streaming `ReplayLlmProvider`, **ATIF v1.2** (`AtifTrajectoryExporter`) and **OpenAI/RL multi-turn JSONL** (`OpenAiJsonlTrajectoryExporter`) exporters, `TrajectoryAssertions` (`EXACT`, `IN_ORDER`, `ANY_ORDER`), and `EvalRunner` (`pass@k`, `pass^k`).
- **Tier L4 Remote Sandbox SPI & InstaBox Reference Extension**:
  - Added 100% vendor-neutral Tier L4 remote sandbox SPI in `sandbox/openhusky-sandbox` (`dev.openhusky.sandbox.remote`: `SandboxHandle`, `RemoteSandboxSpec`, `RemoteAgentSandbox`, `RemoteSandboxProvider`, `SandboxPaths`).
  - Extracted pure-JDK Firecracker reference extension `sandbox/openhusky-sandbox-instabox` (`dev.openhusky:openhusky-sandbox-instabox`) featuring SSE streaming `exec`, `409` auto-wake retry, activity leases, and credential-free cross-pod `SandboxHandle` reattach.

### Changed
- **Phase 5 Capability-Domain Repository Layout**: Reorganized reactor modules into capability domains (`core/`, `protocols/`, `sandbox/`, `cluster/`, `extensions/`, `integrations/`, plus top-level `openhusky-bom/`, `openhusky-harness/`, `openhusky-examples/` — 19 reactor modules total, 16 published artifacts managed by `openhusky-bom`) while preserving flat `dev.openhusky:openhusky-*` Maven Central coordinates.

## [0.4.0] - 2026-12-04

### Added
- **Multi-Tenant BYOK & Per-Run `RunOptions` (RFC-013)**:
  - Added immutable `dev.openhusky.core.runtime.RunOptions` allowing per-run overrides of `llmClient`, `model`, `reasoningEffort`, `temperature`, `maxOutputTokens`, `permissionPolicy`, `systemPrompt` / `systemPromptSupplier`, `contextPipeline`, `maxRecentTurns`, budgets, timeouts, and whitelisted `toolAttributes` without mutating the shared `AgentRuntime` or writing `ModelChangeEntry` records.
  - Made default `llmClient` and `modelSpec` optional on `AgentRuntime.Builder` for pure BYOK multi-tenant runtimes, with fail-fast validation before writing any session entries when unbound.
  - Added monotonic `policyGenerationSeq` isolation on `AgentSession` so `APPROVE_SESSION` grants never leak across different per-run `PermissionPolicy` overrides.
- **HITL Approve with Modified Arguments**:
  - Extended `ApprovalDecision` with `approveOnceWithModifiedArgs(String | Map<String, Object>)` and `hasModifiedArguments()` (strictly restricted to `APPROVE_ONCE`), and extended `AgentEvent.ApprovalResolved` + `openhusky:approval_resolved` with `modified` and `effectiveArgumentsJson`.
  - Enforced fail-closed JSON validation in `ToolInvocationRunner`, kept original `AssistantMessage.ToolCallBlock` immutable for auditability, prepended `[Approved with user-modified arguments: ...]` to the model-visible `ToolResult` to prevent re-planning hallucination, and persisted `"approvalModifications"` in `Message.ToolMessage.metadata()`.
  - Added `modifiedArguments` / `modifiedArgumentsJson` support to `POST /approve` in both `AgUiJdkHttpHandler` and `OpenHuskyAgUiMvcController`.
- **AG-UI DX, Replay Projector & Spring MVC Parity**:
  - Added `AgUiContextKeys` (`STATE`, `CONTEXT`, `THREAD_ID`, `RUN_ID`) auto-injected by `AgUiRunner` into `ToolContext.attributes()` (never auto-injecting `forwardedProps`), plus typed `ToolContext.attribute(key, type)`.
  - Added `AgUiSessionProjector` (`toMessages`, `toMessagesSnapshot`, `deriveTitle`) to replay full uncompacted `MessageEntry` history including persisted `ToolResult.details` (`ToolMessage.metadata().get("toolDetails")`) and `modifiedArguments`.
  - Added `AgUiRunOptionsResolver`, `AgUiInputTransformer`, `SpringAgUiRunOptionsResolver`, typed `ConcurrentRunException` (`HTTP 409 Conflict`), and `X-Accel-Buffering: no` SSE headers.
- **Sliding Context Window, Smart Endpoint Normalization & `LlmClient.ping()`**:
  - Added pure in-memory `ContextPipeline.maxRecentTurns(int)` turn windowing prior to `ToolPairSanitizer` (keeping full history in `SessionStore`).
  - Added idempotent endpoint URL normalization across OpenAI Chat, OpenAI Responses, Anthropic, and Google Gemini drivers (deduplicating `/v1`, `/v4`, `/v1beta`, and full terminal endpoints) and `http://`/`https://` scheme validation in `ProviderConfig`.
  - Added non-throwing `LlmClient.ping(ModelSpec[, Duration])` with hard `AbortSignal` timeout and defensive secret redaction.
  - Added `durationMs` on `RunResult` and `AgentEvent.RunFinished`, plus `modified` span event attribute in `openhusky-otel`.

### Docs
- Added [RFC-013](docs/rfc/013-multitenant-run-options-hitl-and-agui-dx.md) and updated bilingual README & `openhusky.dev` guides with BYOK `RunOptions`, HITL argument editing, `ToolResult.details` persistence/replay, `AgUiSessionProjector`, `LlmClient.ping()`, and `maven-shade-plugin` Fat JAR packaging configuration.

## [0.3.1] - 2026-12-01

### Added
- **Java 17+ Compatibility with Automatic JDK 21+ Virtual Threads**:
  - Lowered compilation baseline across all 13 modules to **Java 17** (`<maven.compiler.release>17</maven.compiler.release>`, bytecode major version `61.0`), enabling seamless adoption in both JDK 17 LTS and JDK 21+ projects from the same Maven Central artifacts.
  - Added zero-dependency `dev.openhusky.ai.util.HuskyExecutors` using one-time `MethodHandles.publicLookup()` detection at class load to automatically run native **JDK 21+ Virtual Threads** when on JDK 21+ while cleanly falling back to named daemon thread pools on JDK 17.
  - Updated GitHub Actions CI to verify every change across a **JDK 17 + JDK 21** matrix.

### Fixed
- **`openhusky-mcp`**: Avoided child-exit reaping and stderr race conditions on stdio EOF (`StdioMcpTransport`).
- **`openhusky-harness`**: Preserved strict reverse resource-closing order (`executor` inside `batchController`) in `DeepSeekWebClient`.

### Docs
- Added bilingual live product demo GIFs to `README.md` and `README.zh-CN.md`.
- Overhauled bilingual website documentation (`openhusky.dev`) with dedicated integration chapters, configuration reference, testing/troubleshooting guide, and updated JDK 17+ / JDK 21+ virtual-thread guidance.

## [0.3.0] - 2026-11-30

### Added
- **`openhusky-bom`** & **`openhusky-spring-boot-starter`** (RFC-012): Maven BOM managing all 11 published `dev.openhusky` modules and thin Spring Boot 3.4+ auto-configuration (`@OpenHuskyTools`, `SpringAnnotatedToolScanner` for CGLIB/JDK AOP proxies, `AgentRuntimeCustomizer`, `@ConditionalOnSingleCandidate` multi-runtime back-off, optional `SqliteSessionStore` / `OpenHuskyOtel` / `AgUiRunner` / fail-closed `OpenHuskyAgUiMvcController` with `SpringAgUiPrincipalResolver`).
- Bilingual EN/ZH **Practical Manual** (`Embedding in Spring Boot`, `Production Cookbook`) and **API & Protocol Reference** (`Core Runtime & AI API`, `Session SPI & AG-UI HTTP API`) on `openhusky.dev`.
- Ecosystem comparison guide (`OpenHusky vs. Spring AI & LangChain4j`).
- Open-source community files (`CONTRIBUTING.md`, `CHANGELOG.md`, `SECURITY.md`, GitHub issue & PR templates).

### Fixed
- Updated website availability callouts and `ApprovalDecision.reject(...)` reference in documentation guides.

## [0.2.0] - 2026-11-30

### Added
- **`openhusky-otel`**: Optional OpenTelemetry GenAI semantic-convention tracing (`invoke_agent`, `chat`, `execute_tool`) with virtual-thread span propagation across parallel tools and nested `SubagentTool` runs.
- **Typed Structured Output**: Native `ResponseFormat` support across all 4 wire drivers (OpenAI Chat, OpenAI Responses, Anthropic, Google Gemini) + cycle-safe `JsonSchemaGenerator` + `AgentSession.promptStructured(prompt, Class<T> | TypeReference<T>)`.
- **Multi-Tenant Safety & AG-UI Auth SPI**: `SessionAccessPolicy` (`TENANT_ISOLATED` default, `PRINCIPAL_ISOLATED`, `UNRESTRICTED`), `SessionAccessDeniedException`, `AgentRuntime.listSessions`, and fail-closed `AgUiHttpPrincipalResolver` returning structured HTTP `401`/`403` JSON before SSE headers are sent.
- **Runtime-Level Global `eventListener`**: `AgentRuntime.Builder.eventListener(BiConsumer<EventContext, AgentEvent>)`.
- **Unified Interactive Showcase (`openhusky-examples`)**: Live at [demo.openhusky.dev](https://demo.openhusky.dev) featuring HuskyGear Shop Copilot & Multi-Tenant Enterprise Support Desk with bilingual EN/ZH UI, responsive layout, and in-browser BYOK Live LLM mode.
- **Official Bilingual Website (`website/`)**: VitePress documentation deployed to [openhusky.dev](https://openhusky.dev).

### Changed
- Rebranded `openhusky-studio` to `openhusky-harness` and focused it on coding-agent workbench mode.
- Tagged `SubagentTool` child sessions in metadata (`sessionKind=subagent`) and hid them from Harness's main sidebar while preserving user forks.
- Added `AgentSession.restoreModelBinding(...)` to eliminate phantom `ModelChangeEntry` writes on cold reload.

### Fixed
- Eliminated HITL approval registration race (`prepareApproval` / `cancelApproval` hooks), HTTP/1.1 keep-alive mismatch, and shutdown hangs.
- Probed macOS Seatbelt availability and bounded HTTP request body reads (`413 Payload Too Large`) across `agui`, `harness`, `sandbox`, and `mcp`.
- Prevented interrupting normally completing virtual-thread tool workers during event emission.

## [0.1.0] - 2026-11-29

### Added
- Initial public release of OpenHusky under `dev.openhusky` on Maven Central (MIT License).
- `openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`, `openhusky-core`, `openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, `openhusky-sandbox`, and `openhusky-harness`.
