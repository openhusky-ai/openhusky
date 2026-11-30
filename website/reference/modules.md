# Module Matrix

OpenHusky is organized into 11 focused Maven modules under `groupId = dev.openhusky` (requires **JDK 21+**). ArchUnit tests verify dependency direction so lower-level modules stay lightweight and framework-free.

::: info Published Coordinates (`0.2.0`) & Upcoming `0.3.0`
Ten runtime & application modules plus `openhusky-parent` are published on **Maven Central** at version **`0.2.0`** (including the new `openhusky-otel` module). `openhusky-bom` and `openhusky-spring-boot-starter` are newly added on `main` (`0.2.1-SNAPSHOT`) for the upcoming `0.3.0` release. `openhusky-examples` is a sample repository module and is not published to Maven Central.
:::

## Complete Module Overview

| Layer | ArtifactId | Maven Central | Key Responsibilities |
|---|---|---|---|
| **Foundation** | [`openhusky-ai`](#openhusky-ai) | `0.2.0` | 4-protocol streaming LLM gateway, `MessageTransformer`, retries, `FallbackProvider`, cost/cache tracking. |
| **Foundation** | [`openhusky-session`](#openhusky-session) | `0.2.0` | Append-only tree session model (`fork`, `rewind`, `StatePatchEntry`, compaction), `InMemorySessionStore`, `JsonlSessionStore`. |
| **Storage Plugin** | [`openhusky-session-sqlite`](#openhusky-session-sqlite) | `0.2.0` | `SqliteSessionStore` with SQLite WAL mode, external `DataSource` support, and FTS5 (`unicode61`) search. |
| **Brain (Kernel)** | [`openhusky-core`](#openhusky-core) | `0.2.0` | `AgentRuntime`, `AgentSession`, virtual-thread `AgentLoop`, `@Tool`, `PermissionPolicy`, `SubagentTool`, `promptStructured` <VersionBadge />, `SessionAccessPolicy` <VersionBadge />, `eventListener` <VersionBadge />. |
| **Observability** | [`openhusky-otel`](#openhusky-otel) | `0.2.0` <VersionBadge /> | OpenTelemetry GenAI spans (`invoke_agent`, `chat`, `execute_tool`) and lifecycle span events across virtual threads. |
| **Hand (Execution)** | [`openhusky-sandbox`](#openhusky-sandbox) | `0.2.0` | `AgentSandbox` L0–L4 isolation (`InMemory`, `LocalHost`, `LocalOs` bwrap/Seatbelt, `Docker`) and 6 `SandboxToolkit` primitives. |
| **External Tools** | [`openhusky-mcp`](#openhusky-mcp) | `0.2.0` | MCP (`2025-11-25`) client over Stdio & Streamable HTTP (SSE, OAuth 2.1 PKCE) + `McpToolkit`. |
| **Domain Knowledge** | [`openhusky-skills`](#openhusky-skills) | `0.2.0` | Progressive `agentskills.io` `SKILL.md` discovery (`Directory`, `Classpath`, `InMemory`) + `AGENTS.md` loader. |
| **Protocol Adapter** | [`openhusky-agui`](#openhusky-agui) | `0.2.0` | AG-UI v1.0 SSE codec, RFC 6902 `STATE_DELTA`, `AgUiRunner`, `AgUiApprovalBroker`, `AgUiJdkHttpHandler`, `AgUiHttpPrincipalResolver` <VersionBadge />. |
| **Spring Integration** | [`openhusky-spring-boot-starter`](#openhusky-spring-boot-starter) | *`main` / `0.3.0`* | Thin Spring Boot 3.4+ auto-configuration, `@OpenHuskyTools`, `SpringAnnotatedToolScanner` (AOP-safe), `AgentRuntimeCustomizer`, optional OTel/SQLite/AG-UI MVC SSE bridge. |
| **Dependency BOM** | [`openhusky-bom`](#openhusky-bom) | *`main` / `0.3.0`* | Maven Bill of Materials managing all 11 published `dev.openhusky` modules at a unified version. |
| **Reference App** | [`openhusky-harness`](#openhusky-harness) | `0.2.0` | Coding Agent Harness workbench (JDK 21 HTTP daemon + React 19 UI + SQLite FTS5). |
| **Reference App** | [`openhusky-examples`](#openhusky-examples) | *Repo only* | Unified Interactive Showcase (`demo.openhusky.dev`: HuskyGear Shop Copilot + Enterprise Support Desk) & CLI examples. |

---

## Module Details

### `openhusky-ai`
- **Coordinates**: `dev.openhusky:openhusky-ai:0.2.0`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-ai](https://javadoc.io/doc/dev.openhusky/openhusky-ai)
- **Key Types**: `LlmProvider`, `LlmClient`, `Providers`, `OpenAiChatCompletionsProvider`, `OpenAiResponsesProvider`, `AnthropicMessagesProvider`, `GoogleGeminiProvider`, `ModelCatalog`, `ModelSpec`, `RetryInterceptor`, `FallbackProvider`, `CostTrackerInterceptor`, `MessageTransformer`.

### `openhusky-session`
- **Coordinates**: `dev.openhusky:openhusky-session:0.2.0`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-session](https://javadoc.io/doc/dev.openhusky/openhusky-session)
- **Key Types**: `SessionStore`, `SessionHeader`, `SessionEntry` (`MessageEntry`, `CompactionEntry`, `StatePatchEntry`, `ModelChangeEntry`, `SessionInfoEntry`, `CustomEntry`), `SessionProjector`, `SessionQuery`, `InMemorySessionStore`, `JsonlSessionStore`.

### `openhusky-session-sqlite`
- **Coordinates**: `dev.openhusky:openhusky-session-sqlite:0.2.0`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-session-sqlite](https://javadoc.io/doc/dev.openhusky/openhusky-session-sqlite)
- **Key Types**: `SqliteSessionStore` (`open(Path)` and `fromDataSource(DataSource)`).

### `openhusky-core`
- **Coordinates**: `dev.openhusky:openhusky-core:0.2.0`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-core](https://javadoc.io/doc/dev.openhusky/openhusky-core)
- **Key Types**: `AgentRuntime`, `AgentSession`, `AgentLoop`, `AgentEvent`, `RunResult`, `StructuredRunResult` <VersionBadge />, `@Tool`, `@ToolParam`, `ToolContext`, `ToolResult`, `PermissionPolicy`, `ApprovalDecision`, `Principal`, `SessionAccessPolicy` <VersionBadge />, `DoomLoopGuardInterceptor`, `OutputOffloadToolInterceptor`, `SubagentTool`.

### `openhusky-otel`
- **Coordinates**: `dev.openhusky:openhusky-otel:0.2.0` <VersionBadge />
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-otel](https://javadoc.io/doc/dev.openhusky/openhusky-otel)
- **Key Types**: `OpenHuskyOtel`, `OpenHuskyOtelConfig`.

### `openhusky-sandbox`
- **Coordinates**: `dev.openhusky:openhusky-sandbox:0.2.0`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-sandbox](https://javadoc.io/doc/dev.openhusky/openhusky-sandbox)
- **Key Types**: `AgentSandbox`, `InMemorySandbox`, `LocalHostSandbox`, `LocalOsSandbox`, `DockerSandbox`, `SandboxToolkit`.

### `openhusky-mcp`
- **Coordinates**: `dev.openhusky:openhusky-mcp:0.2.0`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-mcp](https://javadoc.io/doc/dev.openhusky/openhusky-mcp)
- **Key Types**: `McpClient`, `McpToolkit`, `McpServerConfig`, `McpToolAdapter`, `StdioMcpTransport`, `StreamableHttpMcpTransport`.

### `openhusky-skills`
- **Coordinates**: `dev.openhusky:openhusky-skills:0.2.0`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-skills](https://javadoc.io/doc/dev.openhusky/openhusky-skills)
- **Key Types**: `SkillRegistry`, `SkillToolkit`, `SkillContextComposer`, `InstructionLoader`, `DirectorySkillSource`, `ClasspathSkillSource`, `InMemorySkillSource`, `FrontmatterParser`.

### `openhusky-agui`
- **Coordinates**: `dev.openhusky:openhusky-agui:0.2.0`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-agui](https://javadoc.io/doc/dev.openhusky/openhusky-agui)
- **Key Types**: `AgUiEvent`, `AgUiEventMapper`, `AgUiSseCodec`, `AgUiRunner`, `AgUiApprovalBroker`, `AgUiJdkHttpHandler`, `AgUiHttpPrincipalResolver` <VersionBadge />, `AgUiAuthException` <VersionBadge />.

### `openhusky-spring-boot-starter`
- **Coordinates**: `dev.openhusky:openhusky-spring-boot-starter:0.2.1-SNAPSHOT` *(new on `main` / upcoming `0.3.0`)*
- **Key Types**: `@OpenHuskyTools`, `AgentRuntimeCustomizer`, `SpringAgUiPrincipalResolver`, `SpringAnnotatedToolScanner`, `OpenHuskyProperties`, `OpenHuskyAutoConfiguration`, `OpenHuskySqliteAutoConfiguration`, `OpenHuskyOtelAutoConfiguration`, `OpenHuskyAgUiAutoConfiguration`, `OpenHuskyAgUiMvcAutoConfiguration`, `OpenHuskyAgUiMvcController`.

### `openhusky-bom`
- **Coordinates**: `dev.openhusky:openhusky-bom:0.2.1-SNAPSHOT` *(new on `main` / upcoming `0.3.0`)*
- **Role**: Importable Maven `<type>pom</type><scope>import</scope>` BOM managing all 11 published `dev.openhusky` artifacts.

### `openhusky-harness`
- **Coordinates**: `dev.openhusky:openhusky-harness:0.2.0`
- **Key Types**: `HarnessMain` — full coding agent workbench with React 19 UI, SQLite FTS5, and sandbox integration.

### `openhusky-examples`
- **Repository Module**: [`openhusky-examples`](https://github.com/openhusky-ai/openhusky/tree/main/openhusky-examples)
- **Key Types**: `OpenHuskyShowcaseApp`, `ShopBackend`, `SupportBackend`, `EcommerceGuideExample`.
