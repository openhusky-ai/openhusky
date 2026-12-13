# Protocols & Extensions

OpenHusky `0.7.2` keeps its microkernel lean by isolating every protocol, durable persistence adapter, sandbox, observability bridge, orchestrator, and developer workbench into its own ArchUnit-enforced module. Adopt only what your service uses — every protocol and extension builds on `openhusky-core` with zero sibling coupling.

## 1. Open Protocols & Telemetry (`protocols/*`)

| Module | Guide | Key Capabilities |
| --- | --- | --- |
| `openhusky-agui` | [AG-UI v1.0 Streaming](/integrations/ag-ui) | Pure-JDK & Spring MVC SSE streaming (`AgUiRunner`, `AgUiEventMapper`), **`DurableAgUiStreamBridge`** for resumable `Last-Event-ID` durable turn streams, `STATE_DELTA` JSON Patch, HITL approval broker, HTTP `429` quota mapping, and `openhusky:*` events. |
| `openhusky-mcp` | [Model Context Protocol (MCP)](/integrations/mcp) | Bidirectional MCP `2025-11-25`: multi-tenant Client (`McpToolkit`, `McpResourceToolkit`, `McpPromptMapper`, OAuth2) **and** Pure-JDK Stateless-first Server (`McpServer`, `McpHttpServer`, `StdioMcpServerTransport`). |
| `openhusky-a2a` | [Agent2Agent Protocol (A2A)](/integrations/a2a) | Remote agent discovery (`/.well-known/agent-card.json`), JSON-RPC 2.0 + SSE client (`A2aToolkit`) and server (`A2aTaskRunner`, `A2aJdkHttpHandler`). |
| `openhusky-skills` | [Agent Skills & `AGENTS.md`](/integrations/skills) | Progressive `agentskills.io` `SKILL.md` discovery, zero-SnakeYAML frontmatter parser, `SkillToolkit`, and hierarchical `AGENTS.md` instruction loading. |
| `openhusky-otel` | [OpenTelemetry GenAI](/integrations/otel) | OTel GenAI spans, dynamic `gen_ai.agent.name` on handoffs, **`OtelDurableTurnObserver`** for durable turns, and 13 low-cardinality metrics (TTFT, tokens, tools, HITL, guardrails, quotas, retries, handoffs). |

::: tip Durable SSE & Telemetry Out of the Box
In `openhusky-spring-boot-starter`, enabling `openhusky.durable.enabled=true` automatically wires `DurableAgUiStreamBridge` (so SSE consumers resume seamlessly across pod restarts via `Last-Event-ID`) and `OtelDurableTurnObserver` (if `openhusky-otel` is on the classpath). See [Resumable SSE & Events](/durable/events).
:::

## 2. Persistence, Durable Cluster & Sandboxes (`cluster/*` & `sandbox/*`)

| Module | Guide | Key Capabilities |
| --- | --- | --- |
| `openhusky-session-sqlite` | [Module Matrix](/reference/modules) | Zero-ops local WAL + FTS5 tree `SessionStore` for desktop apps, CLIs, and `openhusky-harness`. |
| `openhusky-session-jdbc` + `openhusky-cluster-jdbc` | [Multi-Pod Cluster & JDBC](/integrations/cluster) · [Durable Deployment](/durable/deployment) | **`JdbcCluster`** wiring **`V1`–`V5` Durable Turn Store** (`JdbcTurnStore`, `JdbcToolExecutionJournal`, `JdbcApprovalStore`), DB-clock fencing leases, `JdbcSessionStore`, `JdbcRunControlPlane`, `JdbcEventStreamLog`, `JdbcScheduleStore`, `JdbcArtifactStore`, `JdbcMemoryStore`, PostgreSQL/MySQL/H2 migrations, and `SqlDialect` SPI. |
| `openhusky-sandbox` + `openhusky-sandbox-instabox` | [Execution Sandboxes (L0–L4)](/integrations/sandbox) | Vendor-neutral `AgentSandbox` abstraction across L0 InMemory, L1 LocalHost, L2 LocalOs, L3 Docker CLI, and L4 Remote MicroVM (`InstaBoxSandboxProvider`). |

## 3. Orchestration, Inspection & Evaluation (`extensions/*`)

| Module | Guide | Key Capabilities |
| --- | --- | --- |
| `openhusky-flow` | [Deterministic Flow Orchestration](/integrations/flow) | Zero-dependency DAG primitives (`Flows.sequential`, `parallel`, `route`, `loop`, `whileLoop`, `step`, `agent`), isolated child sessions, HITL `SUSPENDED_WAITING_APPROVAL` passthrough, and `FlowObserver`. |
| `openhusky-devui` | [Embedded DevUI](/integrations/devui) | One-line `OpenHuskyDevUi.serve(runtime, 8089)` and Spring Boot `/openhusky-ui` with 5 built-in inspector views (Trace Waterfall, State Diff, Branch Tree, Handoff Timeline, HITL Queue) and `EvalSet` export. |
| `openhusky-eval` | [Trajectory Replay & Eval](/integrations/eval) | `TrajectoryRecorder`, fail-closed `ReplayLlmProvider`/`ReplayToolProvider`, `FaultInjector`, 3-vote `LlmJudgeGrader`, declarative `EvalSet` runner, `EvalSetDiff` CI gating, and offline HTML reports. |

## Composable Dependency Profiles

- **Minimal Embedded Agent**: `openhusky-core` only.
- **Interactive Streaming Service**: `openhusky-core` + `openhusky-agui` (or `openhusky-spring-boot-starter`) + `openhusky-devui` (dev/staging).
- **Crash-Resilient Multi-Pod Durable Cluster**: Add `openhusky-cluster-jdbc` (`V1`–`V5` schemas) + `openhusky-otel` + your PostgreSQL/MySQL JDBC driver.
- **CI Regression Gating**: Add `openhusky-eval` in `test` scope.

## Next Steps

- [AG-UI v1.0 Streaming](/integrations/ag-ui) — Stream live tokens, `STATE_DELTA` patches, and HITL approvals over HTTP/SSE.
- [Resumable SSE & Events](/durable/events) — See how `DurableAgUiStreamBridge` powers `Last-Event-ID` recovery across worker pods.
- [Spring Boot Integration Manual](/manual/spring-boot-integration) — Auto-configure all protocols, durable execution, and extensions via `openhusky-spring-boot-starter`.
- [Module Matrix](/reference/modules) — Review exact Maven coordinates and ArchUnit dependency invariants.
