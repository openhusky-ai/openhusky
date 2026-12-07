# Changelog

All notable changes to OpenHusky are documented in this file.
This project adheres to [Semantic Versioning](https://semver.org/) (while in `0.x`, minor releases may introduce additive APIs and carefully noted refinements).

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
