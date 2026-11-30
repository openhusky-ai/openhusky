# Changelog

All notable changes to OpenHusky are documented in this file.
This project adheres to [Semantic Versioning](https://semver.org/) (while in `0.x`, minor releases may introduce additive APIs and carefully noted refinements).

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
