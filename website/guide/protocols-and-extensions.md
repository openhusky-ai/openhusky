# Protocol & Extension Overview

OpenHusky's outer adapter layer connects the `openhusky-core` microkernel to streaming UI protocols, external tool servers, progressive domain instructions, isolated execution environments, and OpenTelemetry observability backends—built directly on standard JDK 17+ APIs (with automatic JDK 21+ Virtual Threads) and zero cross-adapter coupling.

Each capability lives in an independent Maven module published at **`0.3.1`** and is documented in its own dedicated integration guide.

---

## Integration Modules at a Glance

| Module | Standard / Capability | Key Types | Guide |
|---|---|---|---|
| **`openhusky-agui`** | **AG-UI v1.0** SSE streaming, RFC 6902 `STATE_DELTA` synchronization, and HITL approvals | `AgUiEvent`, `AgUiEventMapper`, `AgUiRunner`, `AgUiApprovalBroker`, `AgUiJdkHttpHandler`, `AgUiSseCodec` | [AG-UI v1.0 Streaming](/integrations/ag-ui) |
| **`openhusky-mcp`** | **Model Context Protocol (`2025-11-25`)** client over Stdio & Streamable HTTP with OAuth 2.1 PKCE | `McpToolkit`, `McpClient`, `McpServerConfig`, `McpToolAdapter`, `StdioMcpTransport`, `StreamableHttpMcpTransport` | [Model Context Protocol (MCP)](/integrations/mcp) |
| **`openhusky-skills`** | Progressive **`agentskills.io`** `SKILL.md` catalog + hierarchical **`AGENTS.md`** loading | `SkillRegistry`, `SkillToolkit`, `SkillContextComposer`, `InstructionLoader`, `DirectorySkillSource`, `InMemorySkillSource` | [Agent Skills & AGENTS.md](/integrations/skills) |
| **`openhusky-sandbox`** | **Execution Sandbox Plane (L0–L4)** decoupling file/shell I/O from the control plane | `AgentSandbox`, `InMemorySandbox`, `LocalHostSandbox`, `LocalOsSandbox`, `DockerSandbox`, `SandboxToolkit` | [Execution Sandbox Plane](/integrations/sandbox) |
| **`openhusky-otel`** | **OpenTelemetry GenAI** semantic-convention spans and lifecycle span events across virtual threads | `OpenHuskyOtel`, `OpenHuskyOtelConfig`, `OtelLlmInterceptor` | [OpenTelemetry GenAI](/integrations/otel) |

---

## How the Modules Compose

```text
                        ┌─────────────────────────────────────────┐
                        │   Frontend / Client (SSE + POST API)    │
                        └────────────────────┬────────────────────┘
                                             │ AG-UI v1.0 (openhusky-agui)
                                             ▼
┌──────────────────────┐   OTel Spans   ┌─────────────────────────────────────────┐
│    openhusky-otel    │◄───────────────│   openhusky-core (AgentRuntime / Loop)  │
└──────────────────────┘                └──────┬─────────────────────┬────────────┘
                                               │                     │
              MCP 2025-11-25 (openhusky-mcp)   │                     │ Progressive Skills &
              Stdio / Streamable HTTP          ▼                     ▼ Sandbox Tools
                                     ┌──────────────────┐   ┌─────────────────────┐
                                     │   External MCP   │   │  openhusky-skills   │
                                     │     Servers      │   │  openhusky-sandbox  │
                                     └──────────────────┘   └─────────────────────┘
```

- **Zero forced transitive bloat**: If your backend agent only needs structured output and SQLite persistence, you only depend on `openhusky-core` and `openhusky-session-sqlite`—none of the 5 integration adapters are pulled in automatically.
- **No horizontal coupling**: `openhusky-agui`, `openhusky-mcp`, `openhusky-skills`, `openhusky-sandbox`, and `openhusky-otel` never depend on one another in main sources, as enforced by ArchUnit.

## Explore Each Integration

1. [AG-UI v1.0 Streaming (`openhusky-agui`)](/integrations/ag-ui)
2. [Model Context Protocol (`openhusky-mcp`)](/integrations/mcp)
3. [Agent Skills & `AGENTS.md` (`openhusky-skills`)](/integrations/skills)
4. [Execution Sandbox Plane (`openhusky-sandbox`)](/integrations/sandbox)
5. [OpenTelemetry GenAI Observability (`openhusky-otel`)](/integrations/otel)
