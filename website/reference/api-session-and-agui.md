# Session, Cluster & Protocol API Reference

Concise, source-verified reference of the public SPIs, classes, and HTTP endpoints across `openhusky-session`, `openhusky-session-jdbc`, `openhusky-cluster-jdbc`, `openhusky-agui`, `openhusky-a2a`, `openhusky-mcp`, `openhusky-skills`, `openhusky-devui`, `openhusky-otel`, and `openhusky-sandbox` in OpenHusky `0.7.2`.

## 1. `openhusky-session` (`dev.openhusky.session.*`)

| Type | Key Methods / Members |
| --- | --- |
| `SessionStore` | `createSession(header)`, `loadHeader(id)`, `loadHead(id)`, `append(sessionId, expectedLeafId, entry)`, `getActiveBranch(id)`, `list(SessionQuery)`, `rewind(id, targetEntryId)`, `fork(sourceId, fromEntryId, newHeader)`, `delete(sessionId)`. |
| `SessionEntry` | Sealed: `MessageEntry`, `CompactionEntry`, `StatePatchEntry`, `ModelChangeEntry`, `ProfileChangeEntry`, `SessionInfoEntry`, `CustomEntry`, `ApprovalGrantEntry`, `PendingApprovalEntry`. |
| `SessionHead` & `BranchSnapshot` | Immutable current leaf pointer + projected active `messages()` and `state()` map (`Map<String, Map<String, Object>>`). |
| `SessionQuery` | `builder().tenantId(...).principalId(...).agentId(...).textQuery(...).limit(...).offset(...).build()`. |
| Built-in Stores | `InMemorySessionStore`, `JsonlSessionStore` (`openhusky-session`), `SqliteSessionStore` (`openhusky-session-sqlite`). |

## 2. `openhusky-session-jdbc` & `openhusky-cluster-jdbc`

### `JdbcCluster` Facade (`dev.openhusky.cluster.jdbc.JdbcCluster`)

Unified `AutoCloseable` assembly facade creating all JDBC cluster stores from one `DataSource` with aligned `SqlDialect`, table prefixes, DB-clock authority (`clock == null`), and automatic `fencingGuard()`:

| Accessor / Builder Option | Type Returned / Configured | Schema Version |
| --- | --- | --- |
| `sessionStore()` | `JdbcSessionStore` (auto-wired with `leaseManager().fencingGuard()`) | `V1` |
| `leaseManager()` | `JdbcSessionLeaseManager` | `V2` |
| `controlPlane()` | `JdbcRunControlPlane` (supports `controlPollInterval`, `pgNotifyChannel`, `pgListenConnectionSupplier`) | `V2` / `V5` |
| `turnStore()` | `JdbcTurnStore` (auto-wired with `leaseManager`, `sessionStore`, `approvalStore`) | `V5` |
| `toolExecutionJournal()` | `JdbcToolExecutionJournal` (auto-wired with `turnStore`, `sessionStore`) | `V5` |
| `approvalStore()` | `JdbcApprovalStore` | `V5` |
| `scheduleStore()` / `backgroundTaskStore()` | `JdbcScheduleStore` / `JdbcBackgroundTaskStore` | `V3` / `V5` |
| `artifactStore()` / `memoryStore()` | `JdbcArtifactStore` / `JdbcMemoryStore` | `V4` |

### Individual JDBC Stores & Dialect SPI

| Type | Package | Purpose |
| --- | --- | --- |
| `JdbcSessionStore` | `session.jdbc` | Pure JDBC `SessionStore` (`builder(ds).dialect(...).tablePrefix(...).schemaAutoInit(false).fencingGuard(leaseManager.fencingGuard()).build()`). |
| `SqlDialect` / `JdbcDialect` | `session.jdbc` | `ServiceLoader` SPI for custom SQL dialects (Oracle, SQL Server, DM, OceanBase); built-in `POSTGRESQL`, `MYSQL`, `H2`. |
| `JdbcEventStreamLog` | `cluster.jdbc.agui` | Resumable monotonic AG-UI SSE event log (`Last-Event-ID`, `open_spans_json`, writer-generation & incarnation fencing; `V2`/`V5`). |
| `JdbcA2aTaskStore` | `cluster.jdbc.a2a` | Persistent multi-Pod A2A task store (`V2`). |

## 3. `openhusky-agui` (`dev.openhusky.agui.*`)

### Primary Java Types & Durable Stream Bridge

| Type | Key Methods / Role |
| --- | --- |
| `AgUiRunner` | `builder(runtime).approvalBroker(...).eventStreamLog(...).durableTurnRuntime(...).durableStreamBridge(...).emitInitialStateSnapshot(true).build()`; Direct API: `run`, `runSequenced`, `resumeApproval`, `steer`, `followUp`, `abort`, `approve`, `getThreadStatus`, `streamRun`; Durable API: `submitTurn`, `getTurn`, `listTurns`, `cancelTurn`, `reconcileTurn`, `resumeDurableApproval`, `streamTurn`, `findDurableTurnIdForApproval`. |
| `DurableAgUiStreamBridge` | Logical single-stream `DurableTurnObserver` bridging `DurableTurnRuntime` → `EventStreamLog`: `attach(durableRuntime, eventStreamLog, [emitInitialStateSnapshot])`, `create(eventStreamLog, [turnStore], emitInitialStateSnapshot)`, `ownsRunId(runId)`, `purgeStaleUnterminated(maxIdleAge)`. Suppresses attempt-level `RUN_FINISHED`/`RUN_ERROR` across crashes/yields/suspensions and synthesizes closing frames from `open_spans_json` on worker takeover. |
| `EventStreamLog` | Resumable stream SPI: `StreamIdentity(sessionId, incarnation)`, `SequencedEvent(sequenceId, event, identity)`, `OpenSpansSnapshot`, `StreamMetadata`, `WriterClaimResult`; methods: `claimWriterGeneration`, `appendFenced`, `markTerminalFenced`, `revokeWriter`, `purgeIfIncarnationMatches`, `purgeStaleUnterminated`, `readAfter`, `subscribe`, `onTerminal`, `hasCursor`, `isTerminal`. *(Throws `StaleStreamWriteException` on stale writer writes.)* |
| `AgUiRunStreamTailer` | Subscribe-before-replay SSE tailer with `Last-Event-ID` cursor replay and `SessionStore` snapshot fallback. |
| `AgUiJdkHttpHandler` | `builder(runner).principalResolver(...).runOptionsResolver(...).disconnectPolicy(...).heartbeatInterval(...).build()`. |
| `AgUiEvent` | Sealed AG-UI v1.0 wire types (`RunStarted`, `RunFinished`, `RunError`, `TextMessageStart/Content/End`, `ToolCallStart/Args/End/Result`, `StateSnapshot`, `StateDelta`, `Custom`). |

### HTTP Endpoints (Pure JDK `AgUiJdkHttpHandler` & Spring MVC `OpenHuskyAgUiMvcController`)

| Method & Route | Request / Headers | Response |
| --- | --- | --- |
| `POST {basePath}/run` | `AgUiRunInput` JSON; optional `Last-Event-ID` | `200` `text/event-stream` (or `202` queued JSON / `401`/`403`/`409`/`429`/`503`). |
| `GET {basePath}/runs/{runId}/stream` | Optional `Last-Event-ID` or `?afterSeq=` | `200` `text/event-stream` replaying missed events across Pods. |
| `GET {basePath}/threads/{threadId}/status` | Auth headers | `200` `application/json` (`ThreadStatus` + pending approval info). |
| `POST {basePath}/steer` / `follow-up` / `abort` | `threadId` + `instruction` / `message` / `reason` | `200 OK` (or `202` for `follow-up`) JSON. |
| `POST {basePath}/approve` | `{"approvalId","decision":"APPROVE_ONCE\|APPROVE_SESSION\|REJECT","turnId?","threadId?","modifiedArguments?","reason?"}` | Routes to `resumeDurableApproval` when durable turn matches (`202` JSON or `200` SSE when `Accept: text/event-stream`); otherwise `BLOCKING` / `SUSPEND` direct approval. |
| **`POST {basePath}/turns`** *(Durable)* | `TurnSubmission` JSON (`sessionId`/`threadId`, `prompt`/`messages`, `idempotencyKey?`, `source?`, `metadata?`, `maxAttempts?`, `maxYields?`) | `202 Accepted` (`TurnView` JSON) or `200` live SSE if `Accept: text/event-stream` (`403`/`409`/`429`/`503`). |
| **`GET {basePath}/turns/{turnId}`** *(Durable)* | Auth headers | `200` sanitized `TurnView` JSON (`403` cross-tenant, `404` missing). |
| **`GET {basePath}/turns/{turnId}/events`** *(alias `/stream`, Durable)* | `Last-Event-ID` header (preferred) or `?afterSeq=` | `200` `text/event-stream` resumable logical turn SSE across crashes & suspensions. |
| **`POST {basePath}/turns/{turnId}/cancel`** *(Durable)* | Optional `{"reason":"..."}` | `200 OK` updated `TurnView` JSON. |
| **`POST {basePath}/turns/{turnId}/reconcile`** *(Durable)* | `{"assistantMessageEntryId","toolCallId","resolutionType":"SUPPLY_RESULT\|ALLOW_RETRY\|FAIL_TO_MODEL\|CANCEL_TURN","auditReason","resultText?","isError?","stateNamespace?","stateDelta?"}` | `200 OK` (`turn`, `turnResumed`, `journalStatus`, `auditId`) or `403 Forbidden` (`ReconciliationDeniedException`). |

*(Multi-agent Spring Boot deployments expose named routes under `{basePath}/{agent}/...`.)*

## 4. `openhusky-a2a` (`dev.openhusky.a2a.*`)

| Type | Package | Purpose |
| --- | --- | --- |
| `AgentCard`, `AgentSkill`, `AgentCapabilities`, `A2aTask`, `A2aTaskState` | `a2a.model` | A2A v1.0 / v0.3 domain records (`AgentCard.builder(name, url)`). |
| `A2aClient`, `A2aToolkit`, `A2aAgentTool` | `a2a.client` | Discovers remote `AgentCard`s and wraps remote A2A agents as `AgentTool`s. |
| `A2aTaskRunner`, `A2aJdkHttpHandler`, `A2aTaskStore` | `a2a.server` | Serves `/.well-known/agent-card.json` + JSON-RPC 2.0 (`message/send`, `message/stream`, `tasks/get`, `tasks/cancel`). |

## 5. `openhusky-mcp` (`dev.openhusky.mcp.*`)

| Type | Package | Purpose |
| --- | --- | --- |
| `McpClient`, `McpToolkit`, `StreamableHttpMcpTransport`, `StdioMcpTransport` | `mcp` | MCP `2025-11-25` client (`SessionMode.TENANT_SCOPED_STATEFUL`/`STATELESS`/`SHARED_STATEFUL`, hot-refresh, `serverInstructions()`). |
| `McpResourceToolkit`, `McpPromptMapper`, `McpRequestContext` | `mcp` | Resource tools (`mcp__list_resources`, `mcp__read_resource`), lossless prompt mapping, per-request `Principal` propagation. |
| `McpOAuthClient`, `OAuthMcpAuthProvider` | `mcp.oauth` | Standards-compliant OAuth 2.0 / PKCE token acquisition for protected MCP servers. |
| `McpServer`, `McpHttpServer`, `JdkHttpMcpServerHandler`, `StdioMcpServerTransport` | `mcp.server` | Pure-JDK stateless-first MCP server (`toolsFrom`, `toolProvider`, `agentTool`, `resource`, `resourceTemplate`, `prompt`, `permissionPolicy`). |

## 6. `openhusky-devui`, `openhusky-otel`, `openhusky-skills` & `openhusky-sandbox`

| Module | Primary Types & Key Entry Points |
| --- | --- |
| `openhusky-devui` | `OpenHuskyDevUi.serve(runtime, port)`, `OpenHuskyDevUi.builder().agent(...).readOnly(...).allowRemote(...).start()`; REST API under `/api/meta`, `/api/agents/{agent}/sessions/{id}`, `/export/evalset`, `/export/cassette`. |
| `openhusky-otel` | `OpenHuskyOtel.install(runtimeBuilder, otel, config)`, `OpenHuskyOtel.durableTurnObserver(otel, config, turnStore)` (`OtelDurableTurnObserver`), `OpenHuskyOtel.install(durableBuilder, otel, config)`, `OpenHuskyOtel.llmInterceptor(otel, config)`, `OpenHuskyOtelConfig` (`ContentCaptureMode`, `metricsEnabled`). |
| `openhusky-skills` | `SkillRegistry`, `DirectorySkillSource`, `SkillToolkit` (`load_skill`, `read_skill_resource`), `SkillContextComposer`, `InstructionLoader` (`AGENTS.md`). |
| `openhusky-sandbox` | `AgentSandbox`, `InMemorySandbox`, `LocalHostSandbox`, `LocalOsSandbox`, `DockerSandbox`, `SandboxToolkit` (`tools`, `readOnlyTools`), `RemoteSandboxProvider`, `RemoteAgentSandbox`, `RemoteSandboxSpec`. |
| `openhusky-sandbox-instabox` | `InstaBoxSandboxProvider.fromEnv()` / `builder()`, `InstaBoxSandbox`. |

## Next Steps

- [Core Runtime, AI, Durable, Flow & Eval API](/reference/api-core) — Core `AgentRuntime`, `DurableTurnRuntime`, `DurableExecutionBridge`, `Flows`, and `openhusky-eval` types.
- [Module Matrix](/reference/modules) — Full 21-module dependency map.
- [Spring Boot Configuration Reference](/reference/configuration) — Exhaustive `openhusky.*` and `openhusky.durable.*` property tables.
