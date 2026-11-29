# AGENTS.md — `openhusky-skills`

Module-specific invariants for the pure JDK 21 Agent Skills & Instructions module (`dev.openhusky.skills`).

## 1. Zero-Framework & Execution Separation Guardrails (Enforced by `SkillsArchitectureGuardrailTest`)

- `openhusky-skills` MUST depend ONLY on `openhusky-core` (and transitively `openhusky-session` / `openhusky-ai`), `jackson-databind`, and `slf4j-api` at compile scope.
- NEVER add Spring, Project Reactor, Netty, Jakarta/Javax Servlet API, LangGraph4j, `TransmittableThreadLocal`, JDBC/SQLite, or SnakeYAML dependencies.
- **No process execution in Control Plane**: `openhusky-skills` MUST NEVER invoke `ProcessBuilder` or `Runtime.exec(...)`. It exposes `exportFiles()` and `SkillToolkit.Builder.workspacePathResolver(...)` as clean seams for Execution Plane sandboxes (`openhusky-sandbox`).

## 2. Security & Specification Invariants

- **Strict `agentskills.io` validation**: `name` must be 1..64 chars matching `^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$` with no `--`, `description` 1..1024 non-blank, optional `compatibility` <= 500, and directory/folder name must equal `metadata.name()`.
- **Path-traversal & symlink-escape defense**: Reject null bytes, leading `/` or `\`, backslashes, and `..` segments; always verify `toRealPath().startsWith(skillDir.toRealPath())` on filesystem reads and directory enumeration.
- **Advisory `allowed-tools` only**: `SkillMetadata.allowedTools()` is metadata/observability only and MUST NEVER bypass `openhusky-core`'s `PermissionPolicy`.
- **Fail-closed resource reading**: Enforce `maxResourceBytes` (default 64 KiB) and reject binary content (null bytes or invalid UTF-8) in `readResourceText(...)`.
- **Prompt cache stability**: `SkillContextComposer` places base prompt first, static `<project_instructions>` second, and live `<available_skills>` third, omitting empty blocks cleanly.
