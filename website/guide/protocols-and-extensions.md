# Protocol & Extension Overview

OpenHusky's microkernel stays lean by isolating every protocol, sandbox, observability bridge, orchestrator, and developer tool into its own ArchUnit-enforced module. Adopt only the modules your service needs — every protocol and extension module shares `openhusky-core` with zero sibling coupling.

## Protocols & Transport Bridges

| Module | Guide | What It Provides |
| --- | --- | --- |
| `openhusky-agui` | [AG-UI v1.0 Streaming](/integrations/ag-ui) | Pure-JDK & Spring MVC SSE streaming (`AgUiRunner`, `AgUiEventMapper`), resumable `Last-Event-ID`, `STATE_DELTA` JSON Patch, HITL approval broker, HTTP `429` quota mapping, custom `openhusky:*` events. |
| `openhusky-mcp` | [Model Context Protocol (MCP)](/integrations/mcp) | Bidirectional MCP `2025-11-25`: multi-tenant Client (`McpToolkit`, `McpResourceToolkit`, `McpPromptMapper`, OAuth2) **and** Pure-JDK Stateless-first Server (`McpServer`, `McpHttpServer`, `StdioMcpServerTransport`). |
| `openhusky-a2a` | [Agent2Agent Protocol (A2A)](/integrations/a2a) | Remote agent discovery (`/.well-known/agent-card.json`), JSON-RPC 2.0 + SSE client (`A2aToolkit`) and server (`A2aTaskRunner`, `A2aJdkHttpHandler`). |
| `openhusky-skills` | [Agent Skills & `AGENTS.md`](/integrations/skills) | Progressive `agentskills.io` SKILL.md discovery, zero-SnakeYAML frontmatter parser, `SkillToolkit`, and `AGENTS.md` instruction loading. |
| `openhusky-otel` | [OpenTelemetry GenAI](/integrations/otel) | OTel GenAI spans, dynamic `gen_ai.agent.name` on handoffs, and 13 low-cardinality metrics (TTFT, tokens, tools, HITL, guardrails, quotas, retries, handoffs). |

## Execution, Persistence & Cluster Extensions

| Module | Guide | What It Provides |
| --- | --- | --- |
| `openhusky-session-jdbc` + `openhusky-cluster-jdbc` | [Multi-Pod Cluster & JDBC](/integrations/cluster) | Stateless Kubernetes multi-Pod fencing leases, `JdbcSessionStore`, `JdbcRunControlPlane`, `JdbcEventStreamLog`, `JdbcArtifactStore`, `JdbcMemoryStore`, PostgreSQL/MySQL `V1–V4` migrations, and `SqlDialect` SPI. |
| `openhusky-sandbox` + `openhusky-sandbox-instabox` | [Execution Sandboxes (L0–L4)](/integrations/sandbox) | Vendor-neutral `AgentSandbox` abstraction across L0 InMemory, L1 LocalHost, L2 LocalOs, L3 Docker CLI, and L4 Remote MicroVM (`InstaBoxSandboxProvider`). |

## Orchestration, Inspection & Evaluation Extensions

| Module | Guide | What It Provides |
| --- | --- | --- |
| `openhusky-flow` | [Deterministic Flow Orchestration](/integrations/flow) | Zero-dependency DAG primitives (`Flows.sequential`, `parallel`, `route`, `loop`, `whileLoop`, `step`, `agent`), isolated child sessions, HITL `SUSPENDED_WAITING_APPROVAL` passthrough, and `FlowObserver`. |
| `openhusky-devui` | [Embedded DevUI](/integrations/devui) | One-line `OpenHuskyDevUi.serve(runtime, 8089)` and Spring Boot `/openhusky-ui` with 5 built-in inspector views (Trace Waterfall, State Diff, Branch Tree, Handoff Timeline, HITL Queue) and EvalSet export. |
| `openhusky-eval` | [Trajectory Replay & Eval](/integrations/eval) | `TrajectoryRecorder`, fail-closed `ReplayLlmProvider`/`ReplayToolProvider`, `FaultInjector`, 3-vote `LlmJudgeGrader`, declarative `EvalSet` runner, `EvalSetDiff` CI gating, and offline HTML reports. |

## Next Steps

- [Spring Boot Integration Manual](/manual/spring-boot-integration) — Auto-configure all protocols and extensions via `openhusky-spring-boot-starter`.
- [Module Matrix](/reference/modules) — Review exact Maven coordinates and ArchUnit dependency rules.
