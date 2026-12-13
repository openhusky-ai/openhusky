# Module Matrix (`0.7.2`)

OpenHusky `0.7.2` consists of **21 reactor modules** (`openhusky-parent` + 20 child modules), with **18 published Maven artifacts** managed cleanly through **`openhusky-bom`**. Every dependency boundary is enforced automatically at test time via ArchUnit.

## Importing the BOM (`0.7.2`)

::: code-group

```xml [Maven]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.7.2</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
}
```

:::

## Complete 21-Module Reactor Matrix

| # | Artifact ID | Path | In BOM? | Framework Deps | Primary Purpose |
| --- | --- | --- | --- | --- | --- |
| 1 | `openhusky-parent` | `/` | Parent POM | None | Root Maven parent (`java 17` release, shared plugins & dependency versions). |
| 2 | `openhusky-bom` | `openhusky-bom` | **BOM** | None | Bill of Materials managing all 17 published library modules (`18` published artifacts incl. BOM). |
| 3 | `openhusky-ai` | `core/openhusky-ai` | Yes | Zero | Streaming LLM gateway (OpenAI Chat/Responses, Anthropic, Gemini, Azure, Vertex AI, Ark, Ollama, LiteLLM), `RequestAuth`, `DocumentBlock`, `ServerTool`, `ModelCatalog`, `FallbackProvider`, `RetryInterceptor`, `HuskyExecutors`. |
| 4 | `openhusky-session` | `core/openhusky-session` | Yes | Zero | Append-only event-sourced tree `SessionStore`, `InMemorySessionStore`, `JsonlSessionStore`, `BranchSnapshot`, `ActiveSessionWindow`, OCC. |
| 5 | `openhusky-core` | `core/openhusky-core` | Yes | Zero | Unified `AgentLoop`, `AgentRuntime`, `AgentSession`, `@Tool`, `ToolProvider`, `DurableTurnRuntime`, `DurableExecutionBridge`, `TurnStore`, `ToolExecutionJournal`, `ApprovalStore`, guardrails, `QuotaPolicy`, `ArtifactStore`, `MemoryStore`, `KnowledgeRetriever`, `AgentProfile` handoffs, `PlanToolkit`, `SubagentTool`, `ScheduleDispatcher`. |
| 6 | `openhusky-session-sqlite` | `cluster/openhusky-session-sqlite` | Yes | Zero (SQLite JDBC) | Embedded SQLite `SessionStore` for local CLIs, desktop apps, and single-node direct sessions. |
| 7 | `openhusky-session-jdbc` | `cluster/openhusky-session-jdbc` | Yes | Zero (Pure JDBC) | Production `JdbcSessionStore` (`V1`) for PostgreSQL/MySQL/H2 + extensible `SqlDialect` `ServiceLoader` SPI. |
| 8 | `openhusky-cluster-jdbc` | `cluster/openhusky-cluster-jdbc` | Yes | Zero (Pure JDBC) | Stateless multi-Pod `JdbcCluster` (`V2–V5`): `JdbcSessionLeaseManager`, `JdbcRunControlPlane`, `JdbcTurnStore`, `JdbcToolExecutionJournal`, `JdbcApprovalStore`, `JdbcEventStreamLog`, `JdbcScheduleStore`, `JdbcBackgroundTaskStore`, `JdbcArtifactStore`, `JdbcMemoryStore`, `JdbcA2aTaskStore`. |
| 9 | `openhusky-otel` | `protocols/openhusky-otel` | Yes | Zero (`otel-api`) | OpenTelemetry GenAI spans, `OtelDurableTurnObserver` (`durable_turn` spans & durable gauges), dynamic handoff attribution, and low-cardinality metrics. |
| 10 | `openhusky-mcp` | `protocols/openhusky-mcp` | Yes | Zero (Pure JDK) | Bidirectional MCP `2025-11-25`: multi-tenant Client (`McpToolkit`, `McpResourceToolkit`, `McpPromptMapper`, OAuth2) + Pure-JDK Stateless-first Server (`McpServer`, `McpHttpServer`, `StdioMcpServerTransport`). |
| 11 | `openhusky-agui` | `protocols/openhusky-agui` | Yes | Zero (Pure JDK) | AG-UI v1.0 SSE (`AgUiRunner`, `DurableAgUiStreamBridge`, `AgUiRunStreamTailer`, `AgUiEventMapper`, `AgUiJdkHttpHandler`, `AgUiApprovalBroker`, `EventStreamLog`) + `/turns` durable endpoints. |
| 12 | `openhusky-a2a` | `protocols/openhusky-a2a` | Yes | Zero (Pure JDK) | Agent2Agent JSON-RPC 2.0 + SSE client (`A2aToolkit`) & server (`A2aTaskRunner`, `A2aJdkHttpHandler`, `AgentCard`). |
| 13 | `openhusky-skills` | `protocols/openhusky-skills` | Yes | Zero (No SnakeYAML) | Progressive `agentskills.io` `SKILL.md` registry, `SkillToolkit`, and hierarchical `AGENTS.md` `InstructionLoader`. |
| 14 | `openhusky-sandbox` | `sandbox/openhusky-sandbox` | Yes | Zero (Pure JDK) | Vendor-neutral L0–L3 `AgentSandbox` (`InMemory`, `LocalHost`, `LocalOs`, `DockerSandbox`), `SandboxToolkit`, and L4 `RemoteSandboxProvider` SPI. |
| 15 | `openhusky-sandbox-instabox` | `sandbox/openhusky-sandbox-instabox` | Yes | Zero (Pure JDK) | L4 cloud microVM adapter implementing `RemoteSandboxProvider` for InstaBox. |
| 16 | `openhusky-eval` | `extensions/openhusky-eval` | Yes | Zero | `TrajectoryRecorder`, fail-closed `ReplayLlmProvider` / `ReplayToolInterceptor` / `ReplayToolProvider`, `FaultInjector`, `LlmJudgeGrader`, `EvalSetRunner`, `EvalSetDiff`, `HtmlEvalReportRenderer`. |
| 17 | `openhusky-flow` | `extensions/openhusky-flow` | Yes | Zero | Deterministic DAG orchestrator (`Flows.sequential`, `parallel`, `route`, `loop`, `whileLoop`, `step`, `agent`) with isolated child sessions & HITL suspension passthrough. |
| 18 | `openhusky-devui` | `extensions/openhusky-devui` | Yes | Zero (Pure JDK) | Embedded one-line `OpenHuskyDevUi` inspector (Trace Waterfall, State Diff, Branch Tree, Handoff Timeline, HITL Queue) + optional `openhusky-eval` export. |
| 19 | `openhusky-spring-boot-starter` | `integrations/openhusky-spring-boot-starter` | Yes | Spring Boot 3.x | Outer Spring Boot 3.x auto-configuration (`OpenHuskyProperties`, `OpenHuskyDurableAutoConfiguration`, `OpenHuskyClusterAutoConfiguration`), multi-agent registries, Spring MVC AG-UI/A2A/DevUI controllers, Micrometer bridge. |
| 20 | `openhusky-harness` | `openhusky-harness` | Standalone App | Zero (Pure JDK) | Top-level Coding Agent Workbench composing core, SQLite, AG-UI, MCP, Skills, and Sandbox. |
| 21 | `openhusky-examples` | `openhusky-examples` | Examples | Zero (Pure JDK) | 7 runnable offline/live reference apps (led by `DurableOrderRefundDemoServer` and `OpenHuskyShowcaseApp`). |

## ArchUnit-Enforced Invariants

1. **Zero framework contamination**: All core, session, cluster, protocol, sandbox, eval, flow, DevUI, and harness modules strictly prohibit Spring, Project Reactor (`reactor.*`), Netty (`io.netty.*`), JPA/Hibernate, and `TransmittableThreadLocal` (and `openhusky-spring-boot-starter` also prohibits Reactor, Netty, JPA/Hibernate, TTL, `openhusky-eval`, `openhusky-flow`, and `openhusky-harness`).
2. **Zero JDBC in core & protocols**: `java.sql.*` / `javax.sql.*` / `org.sqlite.*` live strictly in `openhusky-session-sqlite`, `openhusky-session-jdbc`, and `openhusky-cluster-jdbc`.
3. **Zero Servlet API outside Spring Boot Starter**: Standalone HTTP servers use only `com.sun.net.httpserver`.
4. **Zero SnakeYAML or process spawning in `openhusky-skills`**: Execution belongs exclusively to `openhusky-sandbox`.
5. **Zero `docker-java` or `zt-exec` in `sandbox/*`**: Container and remote sandboxes use pure JDK `ProcessBuilder` / `HttpClient` / `docker` CLI.
6. **Strict acyclic layering**: Sibling protocols and extensions never depend on each other in main sources (`openhusky-devui` connects to `openhusky-eval` strictly as `<optional>true</optional>` inside `DevUiEvalExporter`).

## Next Steps

- [Spring Boot Configuration Reference](/reference/configuration) — All `openhusky.*` properties including `openhusky.durable.*`.
- [Core, AI & Durable API](/reference/api-core) — Public APIs for `ai`, `core`, `durable`, `flow`, and `eval`.
- [Session, Cluster & Protocol API](/reference/api-session-and-agui) — Public APIs for `session`, `jdbc`, `agui`, `a2a`, `mcp`, `devui`, `otel`, and `sandbox`.
