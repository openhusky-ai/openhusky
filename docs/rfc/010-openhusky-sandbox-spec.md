# RFC-010: `openhusky-sandbox` — Pure JDK 21 Unified Execution Plane

- **Status**: Approved for Implementation
- **Target Module**: `openhusky-sandbox` (**NEW** pure JDK 21 module, package `dev.openhusky.sandbox`)
- **Architectural Constraints**:
  - Pure Java 21 LTS (`record`, `sealed interface`, Virtual Threads, `ReentrantLock`, `ProcessBuilder`, `ProcessHandle`, `Path.toRealPath()`)
  - **Zero** Spring, Project Reactor, Netty, Servlet API, JDBC, `docker-java`, `zt-exec`, LangGraph4j, or `TransmittableThreadLocal` (enforced via `SandboxArchitectureGuardrailTest`)
  - **Zero compile-time coupling** with `openhusky-skills`, `openhusky-mcp`, or `openhusky-agui`: `AgentSandbox#mountBundles(String, Map<String, Map<String, byte[]>>)` interoperates directly with `SkillRegistry#exportAllFiles()` using pure JDK types (`openhusky-skills` may be referenced in `test` scope only for end-to-end integration tests)

---

## 1. Motivation & Unified Execution Plane Paradigm

Modern agent runtimes (Anthropic Agent Skills + Sandbox Runtime, OpenAI Agents SDK `SandboxAgent`, LangChain DeepAgents, Pi) decouple the **Control Plane** (`openhusky-core` + `openhusky-skills`) from the **Execution Plane** (`openhusky-sandbox`).

Customer support agents (ephemeral per-user container running pricing/PDF scripts), data analysis agents, and local/cloud coding agents all use the **exact same `AgentSandbox` SPI and 6 core tool primitives** — differing only in which isolation backend (L0–L4) and `PermissionPolicy` are attached:

| Tier | Backend | Isolation Mechanism | Primary Use Case |
|---|---|---|---|
| **L0** | `InMemorySandbox` | `ConcurrentHashMap<String, byte[]>` (`supportsExec = false`) | Ultra-lightweight multi-tenant virtual scratchpad / document workspace |
| **L1** | `LocalHostSandbox` | Host directory (`toRealPath()` jail) + JDK 21 `ProcessBuilder` | Local CLI / trusted dev environments / ephemeral temp dir testing |
| **L2** | `LocalOsSandbox` | Linux `bubblewrap (bwrap)` / macOS `sandbox-exec` (Seatbelt SBPL) | Mainstream local Coding Agent default (read-only root, writable workspace, optional network deny, **Fail-Closed** by default) |
| **L3** | `DockerSandbox` | Pure JDK 21 `docker` CLI (zero `docker-java`/Netty) | Ephemeral per-session containerized execution (customer support, data analysis, cloud coding) |
| **L4** | Custom / Cloud SPI | Implement `AgentSandbox` | E2B, Modal, Daytona, Kubernetes Pods (zero vendor lock-in in core) |

---

## 2. Core SPI & Domain Models (`dev.openhusky.sandbox`)

### 2.1 Exceptions & Value Records

- `SandboxException extends RuntimeException`
- `FileEntry(String relativePath, long sizeBytes, boolean directory, Instant lastModified)`
- `GrepMatch(String relativePath, int lineNumber, String lineText)`
- `ExecRequest`:
  - `String command` (required, non-blank)
  - `String workingDirectory` (nullable relative path inside workspace; defaults to workspace root `"."`)
  - `Map<String, String> env` (immutable, default `Map.of()`)
  - `Duration timeout` (default 60s)
  - `AbortSignal abortSignal` (default `AbortSignal.none()`)
  - `int maxOutputBytes` (default `65_536` per stream)
  - `Consumer<String> onOutputLine` (optional live output callback)
  - Convenience factory `ExecRequest.of(String command)` + `ExecRequest.builder(String command)`.
- `ExecResult(int exitCode, String stdout, String stderr, long durationMs, boolean timedOut, boolean truncated)`

### 2.2 `AgentSandbox` Interface

```java
public interface AgentSandbox extends AutoCloseable {

    String id();

    String backendType();

    String workspaceRoot();

    boolean supportsExec();

    byte[] readBytes(String relativePath, int maxBytes);

    void writeBytes(String relativePath, byte[] content);

    boolean exists(String relativePath);

    boolean delete(String relativePath);

    List<FileEntry> list(String relativeDir, boolean recursive, int maxEntries);

    default void mountFiles(String targetRelativeDir, Map<String, byte[]> files) { ... }

    default void mountBundles(String targetBaseDir, Map<String, Map<String, byte[]>> bundles) { ... }

    default List<String> glob(String pattern, String relativeBaseDir, int maxResults) { ... }

    default List<GrepMatch> grep(String pattern, String relativePath, String fileGlob, int maxMatches) { ... }

    ExecResult exec(ExecRequest request);

    @Override
    void close();
}
```

- `mountFiles(targetRelativeDir, files)`: validates every key via `SandboxPaths`, prefixes with `targetRelativeDir` (unless root `""`/`"."`), and calls `writeBytes(...)`.
- `mountBundles(targetBaseDir, bundles)`: iterates `bundles.entrySet()` and calls `mountFiles(join(targetBaseDir, bundleName), bundleFiles)`. Directly consumes `SkillRegistry.exportAllFiles()`.
- `glob` and `grep` default implementations operate over `list(...)` + `readBytes(...)`:
  - Skip default noisy directories (`.git`, `node_modules`, `target`, `build`, `.idea`).
  - Handle Java `PathMatcher` edge case where `"**/*.ext"` must also match root-level `"file.ext"` (strip leading `"**/"` as fallback match).
  - `grep` skips binary files (null byte check on first 8 KiB) and invalid UTF-8 cleanly.

---

## 3. Path Safety & Process Execution Infrastructure

### 3.1 `SandboxPaths` (package-private)

- Normalizes relative paths to forward-slash form (`a/b/c`).
- Rejects `null`, blank (for file paths), `\0` null bytes, leading `/` or `\`, backslashes `\`, and any `..` segment.
- Allows `""` or `"."` for directory/cwd arguments meaning workspace root.
- Local filesystem validation helpers:
  - `resolveExisting(Path realRoot, Path rootDir, String normalizedRel)`: resolves `toRealPath()` and verifies `realTarget.startsWith(realRoot)`.
  - `resolveWritable(Path realRoot, Path rootDir, String normalizedRel)`: walks upward to nearest existing ancestor and verifies `ancestor.toRealPath().startsWith(realRoot)`; if target already exists (even as a symlink), verifies `target.toRealPath().startsWith(realRoot)` and rejects symlinks escaping `realRoot`.

### 3.2 `ProcessRunner` (package-private)

Shared pure JDK 21 subprocess engine for `LocalHostSandbox`, `LocalOsSandbox`, and `DockerSandbox`:

- Spawns `ProcessBuilder` with explicit command array, working directory, and environment variables.
- Drains `stdout` and `stderr` concurrently on two **Virtual Threads** (`Thread.startVirtualThread`) so child processes NEVER deadlock on full pipe buffers.
- Captures up to `maxOutputBytes` per stream while continuing to drain remaining output to EOF (setting `truncated = true` if exceeded); optionally invokes `onOutputLine` callback.
- Wires `AbortSignal.onAbort(...)` BEFORE waiting to immediately kill the entire **process tree** (`process.descendants().forEach(ProcessHandle::destroyForcibly)` + `process.destroyForcibly()`), unregistering the listener in `finally`.
- On `signal.isAborted()`: throws `AbortSignal.AbortedException(signal.reason())`.
- On timeout (`!process.waitFor(timeout)`): kills the entire process tree and returns `ExecResult` with `timedOut = true` and captured partial output.
- Supports optional `byte[] stdinBytes` (used by `DockerSandbox` for binary-safe `writeBytes`).

---

## 4. Built-in Backends (L0 – L3)

### 4.1 L0 — `InMemorySandbox`

- Thread-safe virtual filesystem backed by `ConcurrentHashMap<String, byte[]>` + `ConcurrentHashMap<String, Instant>` timestamps.
- `backendType() = "in-memory"`, `workspaceRoot() = "."`, `supportsExec() = false`.
- `exec(...)` throws `SandboxException("InMemorySandbox does not support command execution")`.
- `readBytes` checks `maxBytes` and returns defensive `.clone()`; `writeBytes` stores defensive `.clone()`.
- `delete` deletes exact file or directory prefix (`dir/...`).
- `close()` clears in-memory state.

### 4.2 L1 — `LocalHostSandbox`

- Factories:
  - `LocalHostSandbox.of(Path workspaceRoot)` (binds existing directory; `close()` does NOT delete user's directory)
  - `LocalHostSandbox.ephemeral()` (creates a temp directory via `Files.createTempDirectory("openhusky-sandbox-")` and recursively deletes it on `close()`)
  - `LocalHostSandbox.builder(Path workspaceRoot)` (optional `deleteOnClose(boolean)`, `defaultEnv(Map<String, String>)`, `shellCommandPrefix(List<String>)`).
- `backendType() = "local-host"`, `supportsExec() = true`.
- Strict `toRealPath()` jail on `readBytes`, `writeBytes`, `exists`, `delete`, `list` (skipping escaping symlinks), and `exec` working directory.
- `readBytes` checks `Files.size(realTarget) > maxBytes` BEFORE `Files.readAllBytes` to prevent OOM.
- Cross-platform shell selection: POSIX `["/bin/sh", "-c", command]` (or Windows `["cmd.exe", "/c", command]`).

### 4.3 L2 — `LocalOsSandbox`

- `public enum Capability { BUBBLEWRAP, SEATBELT, UNAVAILABLE }`
- `public enum FallbackPolicy { FAIL_CLOSED, ALLOW_HOST_FALLBACK }` (default: **`FAIL_CLOSED`**)
- `public static Capability detectCapability()`:
  - Linux: probes `bwrap` availability on PATH (`bwrap --version`).
  - macOS: checks `/usr/bin/sandbox-exec` is executable.
  - Other OS (e.g. native Windows): returns `UNAVAILABLE`.
- Builder (`LocalOsSandbox.builder(Path workspaceRoot)`):
  - `networkAccess(boolean)` (default `false`)
  - `fallbackPolicy(FallbackPolicy)` (default `FallbackPolicy.FAIL_CLOSED`)
  - `deleteOnClose(boolean)` (default `false`; also `LocalOsSandbox.ephemeral()`)
  - `extraReadOnlyPaths(List<Path>)` (optional extra read-only mounts)
  - Package-private capability override for deterministic offline unit testing.
- **Linux `bwrap` command builder** (package-private testable `buildBwrapCommand`):
  ```
  bwrap --ro-bind / / --dev /dev --proc /proc --tmpfs /tmp
        [--ro-bind <extra> <extra> ...]
        --bind <realWorkspace> <realWorkspace>
        [--unshare-net]
        --die-with-parent
        --chdir <realCwd>
        -- /bin/sh -c <command>
  ```
- **macOS Seatbelt SBPL profile builder** (package-private testable `buildSeatbeltProfile`):
  - `(version 1)`, `(deny default)`, `(allow process-exec)`, `(allow process-fork)`, `(allow sysctl-read)`, `(allow file-read-metadata)`, `(allow file-read* (subpath "/usr") (subpath "/bin") (subpath "/sbin") (subpath "/System") (subpath "/Library") (subpath "/opt") (subpath "/private/var/db") (subpath "/dev"))`, `(allow file-read* file-write* (subpath "<realWorkspace>") (subpath "<realTmpDir>"))`, `(deny network*)` when `!networkAccess` else `(allow network*)`.
  - Executes via `["/usr/bin/sandbox-exec", "-p", profile, "/bin/sh", "-c", command]`.
- Delegates file operations (`readBytes`, `writeBytes`, `exists`, `delete`, `list`) to an internal `LocalHostSandbox` with the same `toRealPath()` jail.

### 4.4 L3 — `DockerSandbox`

- Pure JDK 21 container lifecycle over `docker` CLI (zero `docker-java`, zero Netty).
- Builder (`DockerSandbox.builder(String image)`):
  - `image` (required, e.g. `"python:3.12-slim"`)
  - `dockerBinary(String)` (default `"docker"`)
  - `workspaceDir(String)` (default `"/workspace"`)
  - `networkAccess(boolean)` (default `false` -> `--network none`)
  - `memoryLimit(String)` (default `"512m"`)
  - `cpuLimit(String)` (default `"1"`)
  - `pidsLimit(int)` (default `128`)
  - `readOnlyRootFs(boolean)` (default `false`)
  - `extraEnv(Map<String, String>)`
  - `startupTimeout(Duration)` (default 30s)
  - Package-private `CommandExecutor` seam for 100% deterministic offline unit testing without requiring a local Docker daemon.
- Lifecycle:
  - Starts container lazily or on `start()` / `build()` via:
    `docker run -d --rm --init --network none --cap-drop ALL --security-opt no-new-privileges --memory 512m --cpus 1 --pids-limit 128 -w /workspace <image> sleep infinity`
  - Ensures `/workspace` exists (`mkdir -p /workspace`).
  - `writeBytes`: binary-safe stdin pipe `docker exec -i <cid> sh -c 'mkdir -p "$(dirname "$1")" && cat > "$1"' _ "<path>"`.
  - `readBytes`: bounded read `docker exec <cid> sh -c 'if [ ! -f "$1" ]; then exit 44; fi; head -c "$2" "$1"' _ "<path>" "<maxBytes+1>"`.
  - `exists` / `delete` / `list`: standard POSIX `test -e`, `rm -rf`, `find` via `docker exec`.
  - `exec`: `docker exec -w <cwd> [-e K=V ...] <cid> sh -c <command>`.
  - `close()`: idempotent `AtomicBoolean` guard running `docker rm -f <cid>` best-effort so no orphan containers leak.

---

## 5. Six Core Tool Primitives (`SandboxToolkit`)

Exposed as `List<AgentTool>` for `AgentRuntime.Builder#tools(...)`:

- `SandboxToolkit.tools(AgentSandbox)` (all applicable tools; automatically omits `shell_exec` if `!sandbox.supportsExec()`)
- `SandboxToolkit.readOnlyTools(AgentSandbox)` (only `read_file`, `glob_files`, `grep_files`)
- `SandboxToolkit.builder(AgentSandbox)`:
  - `.enableExec(boolean)` (default `sandbox.supportsExec()`)
  - `.enableWrites(boolean)` (default `true`)
  - `.maxReadBytes(int)` (default `131_072` = 128 KiB)
  - `.maxWriteBytes(int)` (default `1_048_576` = 1 MiB)
  - `.maxOutputBytes(int)` (default `32_768` = 32 KiB)
  - `.defaultExecTimeout(Duration)` (default `60s`)
  - `.maxExecTimeout(Duration)` (default `300s`)

### Tool Specifications

1. **`read_file`** (`readOnly = true`, `PARALLEL_SAFE`):
   - Args: `path` (required), `start_line` (optional int, 1-based, default 1), `limit` (optional int, default 200, clamped 1..2000).
   - Rejects binary files (null byte / strict UTF-8 check).
   - Outputs numbered lines (`  1 | ...`) plus footer metadata when truncated (`Showing lines X-Y of Z. Call read_file with start_line=... to continue.`).
2. **`glob_files`** (`readOnly = true`, `PARALLEL_SAFE`):
   - Args: `pattern` (required), `path` (optional relative base dir, default `"."`), `max_results` (optional int, default 200, clamped 1..1000).
3. **`grep_files`** (`readOnly = true`, `PARALLEL_SAFE`):
   - Args: `pattern` (required), `path` (optional relative file or dir, default `"."`), `glob` (optional file filter), `literal` (optional boolean, default `false`), `max_matches` (optional int, default 100, clamped 1..500).
   - Outputs `path:line: text` per match.
4. **`write_file`** (`readOnly = false`, `SEQUENTIAL`):
   - Args: `path` (required), `content` (required).
   - Enforces `maxWriteBytes`, creates parent directories automatically, returns byte/line summary.
5. **`edit_file`** (`readOnly = false`, `SEQUENTIAL`):
   - Args: `path` (required), `old_text` (required, non-empty), `new_text` (required), `replace_all` (optional boolean, default `false`).
   - Exact match semantics:
     - 0 occurrences -> `ToolResult.error("old_text not found in '<path>'")`
     - >1 occurrences when `replace_all == false` -> `ToolResult.error("old_text matched N occurrences in '<path>'; provide more surrounding context or set replace_all=true")`
   - Writes updated file and returns replacement count + brief preview.
6. **`shell_exec`** (`readOnly = false`, `SEQUENTIAL`, only registered when `sandbox.supportsExec() && enableExec`):
   - Args: `command` (required), `cwd` (optional relative path), `timeout_seconds` (optional int, clamped `1..maxExecTimeout`).
   - Passes `context.abortSignal()` into `ExecRequest`.
   - Formats exit code, stdout, stderr (bounded by `maxOutputBytes`), and returns `ToolResult` with `details` containing `exitCode`, `durationMs`, `timedOut`, `truncated`; sets `isError = (exitCode != 0 || timedOut)`.

---

## 6. Maven Wiring & Verification Plan

1. Root `pom.xml`: register `<module>openhusky-sandbox</module>` between `openhusky-skills` and `openhusky-examples`, and add `dev.openhusky:openhusky-sandbox` to `<dependencyManagement>`.
2. `openhusky-sandbox/pom.xml`:
   - Compile: `openhusky-core`, `jackson-databind`, `slf4j-api`.
   - Test: `junit-jupiter`, `logback-classic`, `archunit-junit5`, `openhusky-skills` (`<scope>test</scope>`).
3. Docs: `openhusky-sandbox/README.md`, `openhusky-sandbox/AGENTS.md`, `openhusky-sandbox/src/test/resources/logback-test.xml`.
4. Tests:
   - `InMemorySandboxTest`
   - `LocalHostSandboxTest` (path traversal, symlink escape, `edit_file` ambiguity/replace_all, `read_file` pagination/binary, real subprocess exec + timeout + `AbortSignal` process-tree cancellation + truncation + `ephemeral()` cleanup)
   - `LocalOsSandboxTest` (Linux `bwrap` command construction, macOS Seatbelt SBPL generation & escaping, `FAIL_CLOSED` vs `ALLOW_HOST_FALLBACK`, conditional real `bwrap`/`sandbox-exec` smoke test if supported by host kernel)
   - `DockerSandboxTest` (full offline command & lifecycle verification via injected `CommandExecutor` seam)
   - `SandboxToolkitAndPermissionTest` (6 tools `readOnly()` flags, `PermissionPolicy.readOnly()` / `requireApprovalForWrites()` / `autoAcceptEdits`, end-to-end `SkillRegistry.exportAllFiles()` -> `sandbox.mountBundles(".skills", ...)` -> mock `AgentRuntime` executing a mounted skill script!)
   - `SandboxArchitectureGuardrailTest` (ArchUnit forbidding Spring, Reactor, Netty, Servlet, JDBC, `docker-java`, `zt-exec`, LangGraph4j, TTL, and verifying `openhusky-sandbox` main sources do NOT depend on `openhusky-skills` / `openhusky-mcp` / `openhusky-agui`).
5. Post-review Live Integration Test (`@Tag("live")`, added & run during acceptance):
   - Real Gemini 4 Hydrogen activates an in-memory `quote-calculator` skill mounted into an ephemeral sandbox via `sandbox.mountBundles(".skills", skills.exportAllFiles())`, runs `.skills/quote-calculator/scripts/calc_quote.sh` via `shell_exec`, writes a quote summary via `write_file`, and edits it via `edit_file` under `PermissionPolicy`!
