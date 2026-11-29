# RFC-009: Universal Permission Modes & `openhusky-skills` (`agentskills.io` + `AGENTS.md`)

- **Status**: Approved for Implementation
- **Target Modules**:
  - `openhusky-core` (universal permission mode mechanism)
  - `openhusky-mcp` (fail-closed `trustReadOnlyHint` opt-in wiring)
  - `openhusky-agui` (`PermissionPolicyChanged` event mapping)
  - `openhusky-skills` (**NEW** pure JDK 21 module)
- **Architectural Constraints**:
  - Pure Java 21 LTS (`record`, `sealed interface`, `AtomicReference`, `Path.toRealPath()`)
  - **Zero** Spring, Project Reactor, Netty, Servlet API, JDBC, SnakeYAML, LangGraph4j, or process execution (`ProcessBuilder` / `Runtime.exec`) in `openhusky-skills`
  - Control Plane / Execution Plane separation: `openhusky-skills` owns skill discovery, progressive disclosure, instruction loading, and mountable bundle export (`exportFiles`); actual script/shell execution belongs to the upcoming Execution Plane module (`openhusky-sandbox`, RFC-010)

---

## 1. Motivation & Design Principles

1. **Universal Permission Modes in `openhusky-core`**:
   - Both Business Agents (e-commerce shopping guide, customer support) and Coding Agents need standard runtime permission modes (`read-only`, `require-approval-for-writes`, `allow-all`) and live mid-session mode switching.
   - `openhusky-core` owns the universal **mechanism** (`AgentTool.readOnly()`, `PermissionPolicy` presets & tool-aware evaluation, `AgentSession.setPermissionPolicy(...)`), while upper layers remain free to build domain-specific policies.
2. **Open-Standard Agent Skills (`agentskills.io`) + `AGENTS.md` Instructions (`openhusky-skills`)**:
   - Implement the Linux Foundation / AAIF `agentskills.io` `SKILL.md` specification with 3-stage Progressive Disclosure (`<available_skills>` metadata catalog -> `load_skill` -> `read_skill_resource`).
   - Support filesystem directories (`DirectorySkillSource`), in-memory/DB/config-center skills (`InMemorySkillSource`), and packaged JAR skills (`ClasspathSkillSource`) with Last-Wins override precedence.
   - Provide a clean seam (`exportFiles()` + `workspacePathResolver`) so any Execution Plane sandbox (local OS sandbox, Docker, K8s Pod, E2B) can mount skill directories (including `scripts/`) without duplicating skill logic or adding shell execution to `openhusky-skills`.

---

## 2. Part A — Universal Permission Modes (`openhusky-core`, `openhusky-mcp`, `openhusky-agui`)

### 2.1 `AgentTool` & `@Tool` (`openhusky-core`)

- `dev.openhusky.core.tool.AgentTool`:
  - Add conservative default method:
    ```java
    default boolean readOnly() {
        return false;
    }
    ```
- `dev.openhusky.core.tool.Tool`:
  - Add `boolean readOnly() default false;`.
- `dev.openhusky.core.tool.AnnotatedToolScanner`:
  - Wire `annotation.readOnly()` into the generated `AgentTool#readOnly()`.

### 2.2 Fail-Closed MCP `readOnlyHint` Wiring (`openhusky-mcp`)

Per MCP specification, server-supplied `ToolAnnotations` (`readOnlyHint`) are untrusted hints unless the host explicitly trusts the server.

- `McpServerConfig.Stdio` and `McpServerConfig.StreamableHttp`:
  - Add `boolean trustReadOnlyHint` record component.
  - **Preserve full backward compatibility** via secondary constructors matching the existing 5-arg (`Stdio`) and 4-arg (`StreamableHttp`) signatures defaulting `trustReadOnlyHint = false`.
  - Parse optional `"trustReadOnlyHint": true|false` in `McpServerConfig.parseMcpJson(...)` (default `false`).
- `McpClient.Builder`:
  - Add `trustReadOnlyHint(boolean trustReadOnlyHint)` (default `false`).
  - Pass `trustReadOnlyHint` when creating `McpToolAdapter` in `toAgentTools(McpToolNaming)`.
- `McpToolkit`:
  - Propagate `config.trustReadOnlyHint()` into `McpClient.Builder` in `createClient(McpServerConfig)`.
- `McpToolAdapter`:
  - Add 5-arg constructor `(McpClient client, McpModels.ToolDefinition definition, String exposedName, Duration timeout, boolean trustReadOnlyHint)`.
  - Preserve existing 4-arg constructor delegating with `trustReadOnlyHint = false`.
  - Override `readOnly()`:
    ```java
    @Override
    public boolean readOnly() {
        McpModels.ToolAnnotations annotations = definition.annotations();
        return trustReadOnlyHint && annotations != null && annotations.isReadOnly();
    }
    ```

### 2.3 Tool-Aware `PermissionPolicy` (`openhusky-core`)

Keep 100% compatibility with existing `failClosed()`, `allowAll()`, `evaluate(String)`, and `Builder` methods, while adding tool-attribute-aware defaults:

- New evaluation method:
  ```java
  public Decision evaluate(AgentTool tool)
  ```
- Precedence rules (highest to lowest):
  1. `denyPatterns` match -> `Decision.DENY`
  2. `approvalPatterns` match -> `Decision.REQUIRE_APPROVAL`
  3. `allowPatterns` match -> `Decision.ALLOW`
  4. Fallback defaults:
     - If `tool != null && tool.readOnly()` -> `readOnlyDefault` (defaults to `Decision.DENY` in `failClosed()`)
     - Otherwise -> `writeDefault` (defaults to `Decision.DENY` in `failClosed()`)
- `evaluate(String toolName)` continues to check patterns 1–3, and if unmatched falls back to `writeDefault` (never assumes read-only when `AgentTool` metadata is absent: `failClosed()` -> `DENY`, `readOnly()` -> `DENY`, `requireApprovalForWrites()` -> `REQUIRE_APPROVAL`, `allowAll()` -> `ALLOW`).
- New `PermissionPolicy.Builder` methods:
  - `Builder allowReadOnlyTools()` (`readOnlyDefault = Decision.ALLOW`)
  - `Builder requireApprovalForWrites()` (`writeDefault = Decision.REQUIRE_APPROVAL`)
  - `Builder defaultReadOnlyDecision(Decision decision)`
  - `Builder defaultWriteDecision(Decision decision)`
- New static presets on `PermissionPolicy`:
  - `PermissionPolicy.readOnly()` -> `failClosed().allowReadOnlyTools().build()` (allows `readOnly == true`, denies writes)
  - `PermissionPolicy.requireApprovalForWrites()` -> `failClosed().allowReadOnlyTools().requireApprovalForWrites().build()` (allows `readOnly == true`, requires approval for writes)
  - `PermissionPolicy.allowAll()` (existing)
  - `PermissionPolicy.failClosed()` (existing)

### 2.4 Live Session Permission Switching (`AgentSession`, `AgentLoop`, `AgentEvent`, `AgUiEventMapper`)

- `AgentEvent` (`openhusky-core`):
  - Add permitted record:
    ```java
    record PermissionPolicyChanged(String sessionId, String runId, String modeName, Instant timestamp) implements AgentEvent {}
    ```
- `AgentSession` (`openhusky-core`):
  - Add `private volatile PermissionPolicy activePermissionPolicy;` initialized to `runtime.permissionPolicy()`.
  - Add `public PermissionPolicy activePermissionPolicy()`.
  - Add:
    ```java
    public void setPermissionPolicy(PermissionPolicy policy)
    public void setPermissionPolicy(PermissionPolicy policy, String modeName)
    ```
    - Rejects `null` policy (`Objects.requireNonNull`).
    - Updates `activePermissionPolicy`.
    - Calls `loop.clearSessionApprovedTools()` so prior `APPROVE_SESSION` grants cannot outlive a policy change.
    - Broadcasts `AgentEvent.PermissionPolicyChanged(sessionId, null, effectiveModeName, Instant.now())` to subscribers (`effectiveModeName` defaults to `"custom"` if null/blank).
- `AgentLoop` (`openhusky-core`):
  - Add package-private `void clearSessionApprovedTools()`.
  - Accept `Supplier<PermissionPolicy> permissionPolicySupplier` in `run(...)`.
  - Use `permissionPolicySupplier.get()` dynamically in:
    - `buildChatRequest(...)`: `policy.evaluate(tool) != PermissionPolicy.Decision.DENY`
    - `executeToolBatch(...)`: `tool != null ? policy.evaluate(tool) : policy.evaluate(call.name())`
    - `executeSingleTool(...)`: `policy.evaluate(tool)`
- `AgUiEventMapper` (`openhusky-agui`):
  - Handle `AgentEvent.PermissionPolicyChanged ppc` in the exhaustive `switch`, emitting:
    `new AgUiEvent.Custom("openhusky:permission_policy_changed", Map.of("modeName", ppc.modeName()), ts, Map.of())` (using `LinkedHashMap` for consistency).

---

## 3. Part B — New Module `openhusky-skills` (`dev.openhusky.skills`)

### 3.1 Maven Wiring

- Register `<module>openhusky-skills</module>` in root `pom.xml` between `openhusky-agui` and `openhusky-examples`, and add `dev.openhusky:openhusky-skills:${project.version}` in `<dependencyManagement>`.
- `openhusky-skills/pom.xml` dependencies:
  - Compile: `openhusky-core`, `jackson-databind`, `slf4j-api`
  - Test: `junit-jupiter`, `logback-classic`, `archunit-junit5`
  - **Zero** SnakeYAML or framework dependencies.

### 3.2 Domain Models (`SkillMetadata`, `SkillDefinition`, `SkillResource`, `SkillException`, `SkillLoadError`)

- `SkillException extends RuntimeException`
- `SkillLoadError(String source, String message, Throwable cause)`
- `SkillMetadata` (immutable `record`):
  - `String name`
  - `String description`
  - `String license` (nullable)
  - `String compatibility` (nullable)
  - `List<String> allowedTools` (immutable, empty if omitted; **metadata/observability only — never bypasses `PermissionPolicy`**)
  - `Map<String, String> metadata` (immutable, empty if omitted)
  - `String sourceDescription` (human-readable provenance such as `"directory"`, `"in-memory"`, `"classpath"`)
- `SkillResource` (immutable `record`):
  - `String relativePath` (forward-slash normalized, e.g. `references/refund-matrix.md`, `scripts/calc.py`)
  - `long sizeBytes`
- `SkillDefinition` (immutable `record`):
  - `SkillMetadata metadata`
  - `String body` (Markdown body stripped of YAML frontmatter)
  - `List<SkillResource> resources` (sorted by `relativePath`, excluding `SKILL.md`)

### 3.3 Pure JDK 21 `FrontmatterParser`

Parses `SKILL.md` into `ParsedSkill(SkillMetadata metadata, String body)` with strict `agentskills.io` validation:

- **Format**:
  - Strips optional leading UTF-8 BOM (`\uFEFF`), handles both `\r\n` and `\n`.
  - Requires opening `---` line and closing `---` (or `...`) delimiter line.
- **Supported YAML Subset**:
  - Scalar `key: value` (unquoted, single-quoted `'...'` with `''` escape, double-quoted `"..."` with `\"`, `\\`, `\n`, `\t` escapes, trailing `# comment` stripping when preceded by whitespace on unquoted scalars).
  - Multiline block scalars: `|`, `|-`, `|+`, `>`, `>-`, `>+`.
  - Nested 1-level `metadata:` mapping (indented `key: value` entries).
  - `allowed-tools`: space-delimited string (`Read Bash`), inline flow list (`[Read, Bash]`), or indented block list (`- Read\n- Bash`).
  - Ignores blank lines and `#` comment lines.
- **Validation Rules (`agentskills.io` spec)**:
  - `name`: required, non-blank, 1..64 chars, matches `^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$`, must NOT contain consecutive `--`.
  - `description`: required, non-blank, 1..1024 chars.
  - `compatibility`: optional, max 500 chars if non-null.

### 3.4 `SkillSource` (`sealed interface`)

`public sealed interface SkillSource permits DirectorySkillSource, InMemorySkillSource, ClasspathSkillSource`

Each source loads skills (reporting invalid entries cleanly in lenient mode or throwing `SkillException` in strict mode) and provides lazy resource reading + full bundle export:

1. **`DirectorySkillSource`**:
   - Scans immediate child directories `<root>/<dir>/SKILL.md` (skipping hidden directories starting with `.` unless explicitly targeted, and skipping subdirectories without `SKILL.md`).
   - Validates `dirName.equals(metadata.name())` per `agentskills.io` spec.
   - Enumerates files under `<skill-dir>/` (sorted by forward-slash relative path, skipping `SKILL.md` in `resources` list and skipping any symlink whose `toRealPath()` escapes `skillDir.toRealPath()`).
   - **Strict Path-Traversal & Symlink-Escape Defense** on `readResourceBytes(relativePath)`:
     - Rejects null/blank, leading `/` or `\`, `\0` null byte, any `..` segment, or unnormalized escapes.
     - Resolves `Path realRoot = skillDir.toRealPath()` and `Path realTarget = skillDir.resolve(normalizedRel).toRealPath()`.
     - Requires `realTarget.startsWith(realRoot)` and `Files.isRegularFile(realTarget)`.
   - Exposes `Optional<Path> skillDirectory(String skillName)` for callers that explicitly opt into local workspace mounting.
2. **`InMemorySkillSource`**:
   - Accepts raw `SKILL.md` text (parsed via `FrontmatterParser`) or pre-built `SkillMetadata` + body, plus optional `Map<String, byte[]>` / `Map<String, String>` resources (validating relative paths with the same normalization rules, rejecting `..`, leading `/`, `\0`, and `"SKILL.md"` collisions in resource map).
   - Ideal for unit tests and enterprise Java apps loading business SOP skills dynamically from DB / Nacos / Apollo without touching disk.
3. **`ClasspathSkillSource`**:
   - Loads skills from a classpath prefix (e.g. `META-INF/skills` or `test-skills`) via `ClassLoader.getResources(...)`.
   - Supports both exploded `file:` URLs and `jar:` URLs (`JarURLConnection`) in pure JDK 21.
   - Applies the same `name == folderName` validation and path-safety checks.

### 3.5 `SkillRegistry`

- Built via `SkillRegistry.builder()`:
  - `.addSource(SkillSource)`
  - `.addDirectory(Path)` (ignores non-existent directories silently by default unless `strict(true)`)
  - `.addInMemory(InMemorySkillSource)` / `.addSkill(String rawSkillMd, Map<String, String> textResources)`
  - `.addClasspath(String resourcePrefix)` / `.addClasspath(ClassLoader, String resourcePrefix)`
  - `.strict(boolean)` (default `false` — lenient mode collects bad skills into `loadErrors()` and logs a warning without failing startup)
  - `.maxResourceBytes(int)` (default `65_536` = 64 KiB)
- **Precedence**: **Last-Wins** — sources added later override earlier sources on duplicate `name` (e.g. global `~/.agents/skills` added first, project `.agents/skills` added second).
- **Thread-Safety & Hot Reload**:
  - Stores an immutable snapshot in `AtomicReference<Snapshot>` for lock-free reads; `reload()` atomically rescans all configured sources and swaps the snapshot.
- **API**:
  - `List<SkillMetadata> listMetadata()` (deterministic order sorted by `name`)
  - `Optional<SkillMetadata> findMetadata(String name)`
  - `Optional<SkillDefinition> loadDefinition(String name)`
  - `String readResourceText(String skillName, String relativePath)` (validates path, enforces `maxResourceBytes`, detects binary content via null-byte / strict UTF-8 decoder and throws `SkillException` with clear message)
  - `byte[] readResourceBytes(String skillName, String relativePath)` (enforces path safety & `maxResourceBytes`)
  - `Map<String, byte[]> exportFiles(String skillName)` (returns complete forward-slash relative path -> bytes map including `"SKILL.md"` and all resources, for mounting into any Execution Plane sandbox)
  - `Map<String, Map<String, byte[]>> exportAllFiles()`
  - `List<SkillLoadError> loadErrors()`
  - `void reload()`

### 3.6 Progressive Disclosure Tools (`SkillToolkit`, `LoadSkillTool`, `ReadSkillResourceTool`)

- `SkillToolkit.tools(SkillRegistry)` or `SkillToolkit.builder(SkillRegistry)`:
  - Optional `.workspacePathResolver(Function<SkillMetadata, String> resolver)`:
    - When `null` (default, no sandbox attached): `load_skill` returns the `SKILL.md` body and relative resource listing without exposing host filesystem paths, instructing the model to use `read_skill_resource` to inspect reference files.
    - When configured (e.g. `meta -> "/skills/" + meta.name()` for a Docker/E2B sandbox or local path for a Coding Agent): `load_skill` includes `<skill_location>...</skill_location>` so the model can invoke bundled `scripts/` through the workspace's execution tool.
- **`load_skill`** (`AgentTool`):
  - `readOnly() == true`, `executionMode() == ToolExecutionMode.PARALLEL_SAFE`.
  - Parameter: `name` (string, required).
  - Returns `ToolResult.ok(formattedBodyAndResources, details)` where `details` carries `skillName`, `allowedTools`, `resourceCount`, `metadata`, and optional `workspaceLocation`.
  - Unknown skill returns `ToolResult.error("Unknown skill: '...' ...")` listing available skill names.
- **`read_skill_resource`** (`AgentTool`):
  - `readOnly() == true`, `executionMode() == ToolExecutionMode.PARALLEL_SAFE`.
  - Parameters: `skill_name` (string, required), `path` (string, required — relative path such as `references/refund-matrix.md`).
  - Returns `ToolResult.ok(text, details)` or clean `ToolResult.error(...)` on missing skill/resource, path traversal, binary file, or size limit violation.

### 3.7 Hierarchical Instruction Loader (`InstructionLoader`)

- Walks from `rootDir` down to `workingDir` (outer -> inner, general -> specific) collecting instruction files (default filenames: `List.of("AGENTS.md")`).
- Optional global instruction files prepended before workspace files (e.g. user-level `~/.openhusky/AGENTS.md`).
- Deduplicates files by `toRealPath()`.
- Enforces configurable `maxFileBytes` (default 32 KiB) and `maxTotalBytes` (default 64 KiB) with clear truncation notice.
- If `workingDir` is not under `rootDir`, loads only `workingDir` cleanly without failing.
- Returns `LoadedInstructions(List<InstructionFile> files, String combinedText)`.

### 3.8 Prompt Cache-Friendly Context Composer (`SkillContextComposer`)

- Implements `Function<AgentRuntime.SessionContext, String>` for direct plug-in to `AgentRuntime.Builder.systemPromptSupplier(...)`.
- Composition order (most static first -> KV prompt cache friendly):
  1. Base system prompt (static `String` or dynamic `Function<SessionContext, String>`)
  2. `<project_instructions>` block (omitted entirely if empty)
  3. `<available_skills>` XML catalog (omitted entirely if registry is empty; queries live `registry.listMetadata()` on each call so `reload()` takes effect immediately):
     ```xml
     <available_skills>
       <skill>
         <name>return-policy</name>
         <description>Handles e-commerce return and refund eligibility rules. Use when customers ask about returns, exchanges, or refunds.</description>
       </skill>
     </available_skills>
     ```
     With concise usage guidance telling the model to call `load_skill` when a user's request matches a skill's description.
  - Proper XML escaping (`&`, `<`, `>`, `"`, `'`) on `name` and `description`.

---

## 4. Verification & Acceptance Criteria

1. **Unit & Architecture Tests**:
   - `openhusky-core`: `AgentTool.readOnly()`, `@Tool(readOnly = true)`, `PermissionPolicy` presets (`readOnly()`, `requireApprovalForWrites()`, `allowAll()`, `failClosed()`) + rule precedence overrides, `AgentSession.setPermissionPolicy(...)` live switching (hiding `DENY` tools, clearing `sessionApprovedTools`, emitting `PermissionPolicyChanged`).
   - `openhusky-mcp`: `McpToolAdapter` `trustReadOnlyHint` default `false` vs opt-in `true`, `McpServerConfig.parseMcpJson` `trustReadOnlyHint` parsing & backward-compatible constructors.
   - `openhusky-agui`: `PermissionPolicyChanged` -> `CUSTOM("openhusky:permission_policy_changed")`.
   - `openhusky-skills`:
     - `FrontmatterParserTest` (valid minimal/full, quotes, comments, `|`/`>`/`|-`/`>-` multiline blocks, nested `metadata`, `allowed-tools` space/list, UTF-8 BOM + CRLF, invalid `name` patterns / `--` / uppercase / >64 chars, missing or >1024 `description`, >500 `compatibility`).
     - `SkillRegistryTest` (multi-directory Last-Wins override, `InMemorySkillSource`, `ClasspathSkillSource`, lenient `loadErrors()` vs `strict(true)`, `reload()`, `exportFiles()` / `exportAllFiles()`, **path traversal (`../`, absolute path, `\0`) & symlink escape blocked**, binary file blocked, max size enforced).
     - `SkillToolkitTest` (`load_skill` & `read_skill_resource` both `readOnly() == true` & `PARALLEL_SAFE`, default mode omits host path, `workspacePathResolver` emits `<skill_location>`, end-to-end mock `AgentRuntime` loop with `PermissionPolicy.readOnly()`).
     - `InstructionLoaderTest` (outer-to-inner ordering, global prepend, deduplication, custom filenames, per-file & total budget truncation).
     - `SkillContextComposerTest` (XML escaping, empty-state zero noise, dynamic `reload()` reflection).
     - `SkillsArchitectureGuardrailTest` (ArchUnit forbidding Spring, Reactor, Netty, Servlet, JDBC, SnakeYAML, LangGraph4j, `ProcessBuilder`, `Runtime.exec`).
2. **Full Offline Suite**:
   - `./mvnw -B -ntp test` passes 100% across all 8 reactor modules on JDK 21.
3. **Live Integration Verification** (post-review, `@Tag("live")`):
   - Real LLM (Gemini 4 Hydrogen / DeepSeek) autonomously discovers a skill from `<available_skills>`, activates it via `load_skill`, reads a nested `references/...` matrix via `read_skill_resource`, and respects live mid-session `setPermissionPolicy(readOnly() -> requireApprovalForWrites() -> allowAll())`.
