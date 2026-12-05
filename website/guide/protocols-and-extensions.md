# Protocol, Cluster & Extension Overview

OpenHusky's outer adapter layer connects the `openhusky-core` microkernel to stateless multi-pod JDBC clusters, streaming UI and cross-service agent protocols, external tool servers, progressive domain instructions, isolated L0–L4 execution sandboxes, OpenTelemetry GenAI observability, and lossless trajectory replay & eval—built directly on standard JDK 17+ APIs (with automatic JDK 21+ Virtual Threads) and zero cross-adapter coupling.

Each capability lives in an independent Maven module published at **`0.5.0`** (grouped in the repo under `cluster/`, `protocols/`, `sandbox/`, `extensions/`, and `integrations/` with flat `dev.openhusky:openhusky-*` Maven coordinates) and is documented in its own dedicated integration guide.

---

## Integration Modules at a Glance

| Module | Standard / Capability | Key Types | Guide |
|---|---|---|---|
| **`openhusky-session-jdbc` & `openhusky-cluster-jdbc`** | **Stateless Multi-Pod Cluster (RFC-014)** over PostgreSQL / MySQL / H2 with fenced leases, durable control inbox, and resumable SSE | `JdbcSessionStore`, `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcEventStreamLog`, `JdbcA2aTaskStore` | [Multi-Pod Cluster & JDBC](/integrations/cluster) |
| **`openhusky-agui`** | **AG-UI v1.0** resumable SSE (`EventStreamLog` + `Last-Event-ID`), RFC 6902 `STATE_DELTA` sync, blocking & suspended HITL approvals | `AgUiEvent`, `AgUiEventMapper`, `AgUiRunner`, `AgUiApprovalBroker`, `AgUiSessionProjector`, `AgUiJdkHttpHandler`, `EventStreamLog` | [AG-UI v1.0 Streaming](/integrations/ag-ui) |
| **`openhusky-a2a`** | **Agent2Agent (A2A) Client & Server (RFC-015)**: `AgentCard` discovery, JSON-RPC 2.0 + SSE, `input-required` ↔ Suspend HITL | `A2aClient`, `A2aToolkit`, `A2aAgentTool`, `A2aTaskRunner`, `A2aTaskStore`, `A2aJdkHttpHandler` | [Agent2Agent Protocol (A2A)](/integrations/a2a) |
| **`openhusky-mcp`** | **Model Context Protocol (`2025-11-25`)** client over Stdio & Streamable HTTP with OAuth 2.1 PKCE | `McpToolkit`, `McpClient`, `McpServerConfig`, `McpToolAdapter`, `StdioMcpTransport`, `StreamableHttpMcpTransport` | [Model Context Protocol (MCP)](/integrations/mcp) |
| **`openhusky-skills`** | Progressive **`agentskills.io`** `SKILL.md` catalog + hierarchical **`AGENTS.md`** loading | `SkillRegistry`, `SkillToolkit`, `SkillContextComposer`, `InstructionLoader`, `DirectorySkillSource`, `InMemorySkillSource` | [Agent Skills & AGENTS.md](/integrations/skills) |
| **`openhusky-sandbox` & `openhusky-sandbox-instabox`** | **Execution Sandbox Plane (L0–L3 + vendor-neutral L4 Remote SPI)** + Firecracker InstaBox reference extension | `AgentSandbox`, `InMemorySandbox`, `LocalHostSandbox`, `LocalOsSandbox`, `DockerSandbox`, `RemoteSandboxProvider`, `SandboxHandle`, `InstaBoxSandboxProvider` | [Execution Sandbox Plane](/integrations/sandbox) |
| **`openhusky-otel`** | **OpenTelemetry GenAI 2025–2026** tracing (`ContentCaptureMode`, `parts[]`, RFC-016 timing/cancel metrics, trajectory `_ref`) | `OpenHuskyOtel`, `OpenHuskyOtelConfig`, `OtelLlmInterceptor` | [OpenTelemetry GenAI](/integrations/otel) |
| **`openhusky-eval`** | **Lossless Trajectory Recording, Fail-Closed Replay, Chaos Fault Injection & Eval (RFC-017)** | `OpenHuskyEval`, `TrajectoryRecorder`, `ReplayToolInterceptor`, `ReplayLlmProvider`, `FaultInjector`, `AtifTrajectoryExporter`, `OpenAiJsonlTrajectoryExporter`, `EvalRunner` | [Trajectory Replay & Eval](/integrations/eval) |

---

## How the Modules Compose

```text
                ┌──────────────────────────────────────────────────────┐
                │   Frontend / Remote Agents (AG-UI SSE · A2A RPC)     │
                └──────────────────────────┬───────────────────────────┘
                                           │ openhusky-agui · openhusky-a2a
                                           ▼
┌──────────────────────┐  OTel / Eval  ┌─────────────────────────────────────────┐
│    openhusky-otel    │◄──────────────│   openhusky-core (AgentRuntime / Loop)  │
│    openhusky-eval    │   zero-coup.  └───────┬──────────────────┬──────────────┘
└──────────────────────┘                       │                  │
             MCP / A2A Client / Cluster        ▼                  ▼ Skills & L0–L4 Sandboxes
                                    ┌───────────────────┐  ┌──────────────────────────────┐
                                    │ openhusky-mcp     │  │ openhusky-skills             │
                                    │ openhusky-a2a     │  │ openhusky-sandbox (+L4 SPI)  │
                                    │ openhusky-cluster │  │ openhusky-sandbox-instabox   │
                                    └───────────────────┘  └──────────────────────────────┘
```

- **Zero forced transitive bloat**: If your backend agent only needs structured output and SQLite persistence, you only depend on `openhusky-core` and `openhusky-session-sqlite`—none of the outer integration adapters are pulled in automatically.
- **No horizontal coupling**: Sibling adapters (`openhusky-agui`, `openhusky-a2a`, `openhusky-mcp`, `openhusky-skills`, `openhusky-sandbox`, `openhusky-otel`, and `openhusky-eval`) never depend on one another in main sources, as enforced by ArchUnit.

## Explore Each Integration

1. [Multi-Pod Cluster & JDBC (`openhusky-session-jdbc` & `openhusky-cluster-jdbc`)](/integrations/cluster)
2. [AG-UI v1.0 Streaming (`openhusky-agui`)](/integrations/ag-ui)
3. [Agent2Agent Protocol (`openhusky-a2a`)](/integrations/a2a)
4. [Model Context Protocol (`openhusky-mcp`)](/integrations/mcp)
5. [Agent Skills & `AGENTS.md` (`openhusky-skills`)](/integrations/skills)
6. [Execution Sandbox Plane (`openhusky-sandbox` & `openhusky-sandbox-instabox`)](/integrations/sandbox)
7. [OpenTelemetry GenAI Observability (`openhusky-otel`)](/integrations/otel)
8. [Trajectory Recording, Replay & Eval (`openhusky-eval`)](/integrations/eval)
