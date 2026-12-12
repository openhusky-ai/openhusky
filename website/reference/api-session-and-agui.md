# Session, Cluster & Protocol API Reference

Concise reference of the public SPIs, classes, and HTTP endpoints across `openhusky-session`, `openhusky-session-jdbc`, `openhusky-cluster-jdbc`, `openhusky-agui`, `openhusky-a2a`, `openhusky-mcp`, `openhusky-devui`, `openhusky-otel`, and `openhusky-sandbox`.

## 1. `openhusky-session` (`dev.openhusky.session.*`)

| Type | Key Methods / Members |
| --- | --- |
| `SessionStore` | `createSession(header)`, `loadHeader(id)`, `loadHead(id)`, `append(sessionId, expectedLeafId, entry)`, `getActiveBranch(id)`, `list(SessionQuery)`, `rewind(id, targetEntryId)`, `fork(sourceId, fromEntryId, newHeader)`, `delete(sessionId)`. |
| `SessionEntry` | Sealed: `MessageEntry`, `CompactionEntry`, `StatePatchEntry`, `ModelChangeEntry`, `ProfileChangeEntry`, `SessionInfoEntry`, `CustomEntry`, `ApprovalGrantEntry`, `PendingApprovalEntry`. |
| `SessionHead` & `BranchSnapshot` | Immutable current leaf pointer + projected active `messages()` and `state()` map (`Map<String, Map<String, Object>>`). |
| `SessionQuery` | `builder().tenantId(...).principalId(...).agentId(...).textQuery(...).limit(...).offset(...).build()`. |
| Built-in Stores | `InMemorySessionStore`, `JsonlSessionStore` (`openhusky-session`), `SqliteSessionStore` (`openhusky-session-sqlite`). |

## 2. `openhusky-session-jdbc` & `openhusky-cluster-jdbc`

| Type | Package | Purpose |
| --- | --- | --- |
| `JdbcSessionStore` | `session.jdbc` | Pure JDBC `SessionStore` (`builder(ds).dialect(...).tablePrefix(...).schemaAutoInit(false).fencingGuard(leaseManager.fencingGuard()).build()`). |
| `SqlDialect` / `JdbcDialect` | `session.jdbc` | `ServiceLoader` SPI for custom SQL dialects (Oracle, SQL Server, DM, OceanBase); built-in PostgreSQL, MySQL, H2. |
| `JdbcSessionLeaseManager` | `cluster.jdbc` | Distributed per-session exclusive fencing leases (`SessionLeaseManager`); construct before `JdbcSessionStore` to supply `fencingGuard()`. |
| `JdbcRunControlPlane` | `cluster.jdbc` | Multi-Pod delivery of `Command.Abort`, `Steer`, `FollowUp`, `Inject`. |
| `JdbcEventStreamLog` | `cluster.jdbc.agui` | Resumable monotonic AG-UI SSE event log (`Last-Event-ID`). |
| `JdbcScheduleStore` / `JdbcBackgroundTaskStore` | `cluster.jdbc` | Durable claim-leased schedules & background subagent task records. |
| `JdbcArtifactStore` / `JdbcMemoryStore` | `cluster.jdbc` | Multi-Pod `ArtifactStore` & `MemoryStore` (`V4` migration). |
| `JdbcA2aTaskStore` | `cluster.jdbc.a2a` | Persistent multi-Pod A2A task store. |

## 3. `openhusky-agui` (`dev.openhusky.agui.*`)

### Primary Java Types
- **`AgUiRunner`**: `builder(runtime).approvalBroker(...).eventStreamLog(...).emitInitialStateSnapshot(true).build()`; methods: `run`, `runSequenced`, `resumeApproval`, `steer`, `followUp`, `abort`, `approve`, `getThreadStatus`, `streamRun`.
- **`AgUiJdkHttpHandler`**: `builder(runner).principalResolver(...).runOptionsResolver(...).disconnectPolicy(...).heartbeatInterval(...).build()`.
- **`AgUiEvent`**: Sealed AG-UI v1.0 wire types (`RunStarted`, `RunFinished`, `RunError`, `TextMessageStart/Content/End`, `ToolCallStart/Args/End/Result`, `StateSnapshot`, `StateDelta`, `Custom`).

### HTTP Endpoints (Pure JDK & Spring MVC)

| Method & Route | Request / Headers | Response |
| --- | --- | --- |
| `POST {basePath}/run` | `AgUiRunInput` JSON; optional `Last-Event-ID` | `text/event-stream` (AG-UI SSE) or `401`/`403`/`409`/`429`/`503`. |
| `GET {basePath}/runs/{runId}/events` | Optional `Last-Event-ID` | `text/event-stream` replaying missed events across Pods. |
| `GET {basePath}/threads/{threadId}/status` | Auth headers | `application/json` (`ThreadStatus` + pending approval info). |
| `POST {basePath}/steer` | `{"threadId":"...","text":"..."}` | `200 OK` JSON. |
| `POST {basePath}/followup` | `{"threadId":"...","text":"..."}` | `200 OK` JSON. |
| `POST {basePath}/abort` | `{"threadId":"...","runId":"...","reason":"..."}` | `200 OK` JSON. |
| `POST {basePath}/approve` | `{"approvalId":"...","decision":"APPROVE_ONCE\|APPROVE_FOR_SESSION\|REJECT","modifiedArguments":{...},"reason":"..."}` | `200 OK` JSON or `text/event-stream` (when resuming `SUSPEND`). |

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

## 6. `openhusky-devui`, `openhusky-otel` & `openhusky-sandbox`

| Module | Primary Types & Key Entry Points |
| --- | --- |
| `openhusky-devui` | `OpenHuskyDevUi.serve(runtime, port)`, `OpenHuskyDevUi.builder().agent(...).readOnly(...).allowRemote(...).start()`; REST API under `/api/meta`, `/api/agents/{agent}/sessions/{id}`, `/export/evalset`, `/export/cassette`. |
| `openhusky-otel` | `OpenHuskyOtel.install(runtimeBuilder, otel, config)`, `OpenHuskyOtel.llmInterceptor(otel, config)`, `OpenHuskyOtelConfig` (`ContentCaptureMode`, `metricsEnabled`). |
| `openhusky-sandbox` | `AgentSandbox`, `InMemorySandbox`, `LocalHostSandbox`, `LocalOsSandbox`, `DockerSandbox`, `SandboxToolkit` (`tools`, `readOnlyTools`), `RemoteSandboxProvider`, `RemoteAgentSandbox`, `RemoteSandboxSpec`. |
| `openhusky-sandbox-instabox` | `InstaBoxSandboxProvider.fromEnv()` / `builder()`, `InstaBoxSandbox`. |

## Next Steps

- [Core Runtime, AI, Flow & Eval API](/reference/api-core) — Core `AgentRuntime`, `AgentSession`, `Flows`, and `openhusky-eval` types.
- [Module Matrix](/reference/modules) — Full 21-module dependency map.
- [Spring Boot Configuration Reference](/reference/configuration) — Exhaustive `openhusky.*` property tables.
