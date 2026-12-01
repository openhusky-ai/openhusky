# 13-Module Matrix

OpenHusky is organized into 13 focused Maven modules under `groupId = dev.openhusky` (compatible with **JDK 17 LTS+**, automatically enabling native Virtual Threads on **JDK 21+** from `0.3.1+`). Eight ArchUnit test suites verify dependency direction so lower-level modules remain lightweight and framework-free.

::: info Published Coordinates (`0.3.1`)
Twelve runtime, integration, BOM, and application artifacts (`openhusky-bom`, `openhusky-ai`, `openhusky-session`, `openhusky-session-sqlite`, `openhusky-core`, `openhusky-otel`, `openhusky-mcp`, `openhusky-agui`, `openhusky-skills`, `openhusky-sandbox`, `openhusky-spring-boot-starter`, `openhusky-harness`) plus `openhusky-parent` are published on **Maven Central** at version **`0.3.1`**. `openhusky-examples` is a repository-only reference application module.
:::

## Complete 13-Module Overview

| Layer | ArtifactId | Maven Central | Key Responsibilities |
|---|---|---|---|
| **Dependency BOM** | [`openhusky-bom`](#openhusky-bom) | `0.3.1` | Maven Bill of Materials managing all 11 published `dev.openhusky` library/application modules at version `0.3.1`. |
| **Foundation** | [`openhusky-ai`](#openhusky-ai) | `0.3.1` | 4-protocol streaming LLM gateway, `MessageTransformer`, `RetryInterceptor`, `FallbackProvider`, cost/cache tracking. |
| **Foundation** | [`openhusky-session`](#openhusky-session) | `0.3.1` | Append-only tree session model (`fork`, `rewindTo`, `StatePatchEntry`, compaction), `InMemorySessionStore`, `JsonlSessionStore`. |
| **Storage Plugin** | [`openhusky-session-sqlite`](#openhusky-session-sqlite) | `0.3.1` | `SqliteSessionStore` with SQLite WAL mode, external `DataSource` support, and FTS5 (`unicode61`) search. |
| **Runtime Microkernel** | [`openhusky-core`](#openhusky-core) | `0.3.1` | `AgentRuntime`, `AgentSession`, virtual-thread `AgentLoop`, `@Tool`, `PermissionPolicy`, `SubagentTool`, `promptStructured`, `SessionAccessPolicy`, `eventListener`. |
| **Observability** | [`openhusky-otel`](#openhusky-otel) | `0.3.1` | OpenTelemetry GenAI spans (`invoke_agent`, `chat`, `execute_tool`) and lifecycle span events across virtual threads. |
| **Execution Plane** | [`openhusky-sandbox`](#openhusky-sandbox) | `0.3.1` | `AgentSandbox` L0–L4 isolation (`InMemory`, `LocalHost`, `LocalOs` `bwrap`/Seatbelt, `Docker`) and 6 `SandboxToolkit` primitives. |
| **External Tools** | [`openhusky-mcp`](#openhusky-mcp) | `0.3.1` | MCP (`2025-11-25`) client over Stdio & Streamable HTTP (SSE, OAuth 2.1 PKCE) + `McpToolkit`. |
| **Domain Knowledge** | [`openhusky-skills`](#openhusky-skills) | `0.3.1` | Progressive `agentskills.io` `SKILL.md` discovery (`Directory`, `Classpath`, `InMemory`) + `AGENTS.md` loader. |
| **Protocol Adapter** | [`openhusky-agui`](#openhusky-agui) | `0.3.1` | AG-UI v1.0 SSE codec, RFC 6902 `STATE_DELTA`, `AgUiRunner`, `AgUiApprovalBroker`, `AgUiJdkHttpHandler`, `AgUiHttpPrincipalResolver`. |
| **Spring Integration** | [`openhusky-spring-boot-starter`](#openhusky-spring-boot-starter) | `0.3.1` | Thin Spring Boot 3.4+ auto-configuration, `@OpenHuskyTools`, `SpringAnnotatedToolScanner` (AOP-safe), `AgentRuntimeCustomizer`, optional OTel/SQLite/AG-UI MVC SSE bridge. |
| **Reference App** | [`openhusky-harness`](#openhusky-harness) | `0.3.1` | Coding Agent Harness workbench (JDK 17+ HTTP daemon + React 19 UI + SQLite FTS5). |
| **Reference App** | [`openhusky-examples`](#openhusky-examples) | *Repo only* | Unified Interactive Showcase (`demo.openhusky.dev`: HuskyGear Shop Copilot + Enterprise Support Desk) & CLI examples. |

---

## Module Details

### `openhusky-bom`
- **Coordinates**: `dev.openhusky:openhusky-bom:0.3.1`
- **Role**: Importable Maven `<type>pom</type><scope>import</scope>` (or Gradle `platform(...)`) BOM managing all 11 published `dev.openhusky` library and application artifacts.

### `openhusky-ai`
- **Coordinates**: `dev.openhusky:openhusky-ai:0.3.1`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-ai](https://javadoc.io/doc/dev.openhusky/openhusky-ai)
- **Key Types**: `LlmProvider`, `LlmClient`, `Providers`, `ProviderConfig`, `OpenAiCompat`, `OpenAiChatCompletionsProvider`, `OpenAiResponsesProvider`, `AnthropicMessagesProvider`, `GoogleGeminiProvider`, `ModelCatalog`, `ModelSpec`, `RetryInterceptor`, `FallbackProvider`, `CostTrackerInterceptor`, `MessageTransformer`, `ContextOverflowDetector`, `HttpErrorClassifier`.

### `openhusky-session`
- **Coordinates**: `dev.openhusky:openhusky-session:0.3.1`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-session](https://javadoc.io/doc/dev.openhusky/openhusky-session)
- **Key Types**: `SessionStore`, `SessionHeader`, `SessionEntry` (`MessageEntry`, `CompactionEntry`, `StatePatchEntry`, `ModelChangeEntry`, `SessionInfoEntry`, `CustomEntry`), `SessionProjector`, `SessionQuery`, `InMemorySessionStore`, `JsonlSessionStore`.

### `openhusky-session-sqlite`
- **Coordinates**: `dev.openhusky:openhusky-session-sqlite:0.3.1`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-session-sqlite](https://javadoc.io/doc/dev.openhusky/openhusky-session-sqlite)
- **Key Types**: `SqliteSessionStore` (`open(Path)` and `fromDataSource(DataSource)`).

### `openhusky-core`
- **Coordinates**: `dev.openhusky:openhusky-core:0.3.1`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-core](https://javadoc.io/doc/dev.openhusky/openhusky-core)
- **Key Types**: `AgentRuntime`, `AgentSession`, `AgentLoop`, `AgentEvent`, `RunResult`, `RunTerminationReason`, `StructuredRunResult`, `StructuredOutputOptions`, `@Tool`, `@ToolParam`, `ToolContext`, `ToolResult`, `PermissionPolicy`, `ApprovalDecision`, `Principal`, `SessionAccessPolicy`, `DoomLoopGuardInterceptor`, `OutputOffloadToolInterceptor`, `CompactionCutPoint`, `StructuredCompactor`, `SubagentTool`.

### `openhusky-otel`
- **Coordinates**: `dev.openhusky:openhusky-otel:0.3.1`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-otel](https://javadoc.io/doc/dev.openhusky/openhusky-otel)
- **Key Types**: `OpenHuskyOtel`, `OpenHuskyOtelConfig`, `OtelLlmInterceptor`.

### `openhusky-sandbox`
- **Coordinates**: `dev.openhusky:openhusky-sandbox:0.3.1`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-sandbox](https://javadoc.io/doc/dev.openhusky/openhusky-sandbox)
- **Key Types**: `AgentSandbox`, `InMemorySandbox`, `LocalHostSandbox`, `LocalOsSandbox`, `DockerSandbox`, `SandboxToolkit`.

### `openhusky-mcp`
- **Coordinates**: `dev.openhusky:openhusky-mcp:0.3.1`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-mcp](https://javadoc.io/doc/dev.openhusky/openhusky-mcp)
- **Key Types**: `McpClient`, `McpToolkit`, `McpServerConfig`, `McpToolAdapter`, `McpToolNaming`, `StdioMcpTransport`, `StreamableHttpMcpTransport`, `OAuthMcpAuthProvider`.

### `openhusky-skills`
- **Coordinates**: `dev.openhusky:openhusky-skills:0.3.1`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-skills](https://javadoc.io/doc/dev.openhusky/openhusky-skills)
- **Key Types**: `SkillRegistry`, `SkillToolkit`, `SkillContextComposer`, `InstructionLoader`, `DirectorySkillSource`, `ClasspathSkillSource`, `InMemorySkillSource`, `FrontmatterParser`.

### `openhusky-agui`
- **Coordinates**: `dev.openhusky:openhusky-agui:0.3.1`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-agui](https://javadoc.io/doc/dev.openhusky/openhusky-agui)
- **Key Types**: `AgUiEvent`, `AgUiEventType`, `AgUiEventMapper`, `AgUiSseCodec`, `AgUiRunner`, `AgUiApprovalBroker`, `AgUiJdkHttpHandler`, `AgUiHttpPrincipalResolver`, `AgUiAuthException`.

### `openhusky-spring-boot-starter`
- **Coordinates**: `dev.openhusky:openhusky-spring-boot-starter:0.3.1`
- **Javadoc**: [javadoc.io/doc/dev.openhusky/openhusky-spring-boot-starter](https://javadoc.io/doc/dev.openhusky/openhusky-spring-boot-starter)
- **Key Types**: `@OpenHuskyTools`, `AgentRuntimeCustomizer`, `SpringAgUiPrincipalResolver`, `SpringAnnotatedToolScanner`, `OpenHuskyProperties`, `OpenHuskyAutoConfiguration`, `OpenHuskySqliteAutoConfiguration`, `OpenHuskyOtelAutoConfiguration`, `OpenHuskyAgUiAutoConfiguration`, `OpenHuskyAgUiMvcAutoConfiguration`, `OpenHuskyAgUiMvcController`.

### `openhusky-harness`
- **Coordinates**: `dev.openhusky:openhusky-harness:0.3.1`
- **Key Types**: `HarnessMain`, `HarnessServer`, `HarnessConfig` — coding agent workbench with React 19 UI, SQLite FTS5, and sandbox integration.

### `openhusky-examples`
- **Repository Module**: [`openhusky-examples`](https://github.com/openhusky-ai/openhusky/tree/main/openhusky-examples)
- **Key Types**: `OpenHuskyShowcaseApp`, `ShopBackend`, `SupportBackend`, `EcommerceGuideExample`.
