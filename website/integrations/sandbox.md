# Execution Sandbox Plane (`openhusky-sandbox`)

`openhusky-sandbox` implements OpenHusky's **Execution Sandbox Plane**, decoupling the Control Plane (`openhusky-core`, `openhusky-skills`) from filesystem and process execution across five isolation tiers (`L0`–`L4`). It relies on standard JDK 17+ APIs (`ProcessBuilder`, `HuskyExecutors`, `java.nio.file`) with zero `docker-java` or Netty dependencies.

::: code-group

```xml [Maven]
<!-- Vendor-neutral L0–L3 implementations + L4 Remote Sandbox SPI -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-sandbox</artifactId>
    <version>0.5.1</version>
</dependency>

<!-- Optional: Tier L4 Firecracker remote sandbox reference adapter (InstaBox) -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-sandbox-instabox</artifactId>
    <version>0.5.1</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-sandbox:0.5.1")
// Optional L4 remote adapter:
implementation("dev.openhusky:openhusky-sandbox-instabox:0.5.1")
```

:::

---

## Security Isolation Tiers (`L0`–`L4`)

| Tier | Implementation | Isolation Mechanism | `supportsExec()` | Typical Use Case |
|---|---|---|---|---|
| **L0** | `InMemorySandbox` | `ConcurrentHashMap<String, byte[]>` virtual workspace | `false` | Fast unit tests, stateless text/artifact generation without disk I/O |
| **L1** | `LocalHostSandbox` | Host directory with `toRealPath()` jail, atomic temp+move writes, standard JDK `ProcessBuilder` | `true` | Local developer tools and trusted CI runners |
| **L2** | `LocalOsSandbox` | Linux `bubblewrap` (`bwrap` with `--unshare-net`, `--ro-bind / /`, `--die-with-parent`) or macOS `sandbox-exec` (Seatbelt SBPL), **`FAIL_CLOSED` by default** | `true` | Coding agents and untrusted workspace inspection on Linux/macOS hosts |
| **L3** | `DockerSandbox` | Ephemeral container via standard JDK `docker` CLI (`--cap-drop ALL`, `--security-opt no-new-privileges`, `--network none` default, memory/CPU/PID limits) | `true` | Multi-tenant code execution and untrusted build/test workloads |
| **L4** | **Remote Sandbox SPI** (`dev.openhusky.sandbox.remote`) + `openhusky-sandbox-instabox` | 100% vendor-neutral L4 SPI (`SandboxHandle`, `RemoteSandboxSpec`, `RemoteAgentSandbox`, `RemoteSandboxProvider`, `SandboxPaths`) + pure-JDK Firecracker reference adapter (`InstaBoxSandboxProvider` / `InstaBoxSandbox`) | `true` | Stateless multi-pod K8s agents, cloud micro-VMs, suspend/resume & credential-free cross-pod reattach (InstaBox, E2B, Daytona, Runloop, K8s `agent-sandbox`) |

---

## The 6 `SandboxToolkit` Tools

`SandboxToolkit` (`dev.openhusky.sandbox.SandboxToolkit`) exposes up to six `AgentTool` primitives backed by any `AgentSandbox`:

| Tool Name | `executionMode()` | `readOnly()` | Key Arguments | Safety Defaults & Behavior |
|---|---|---|---|---|
| `read_file` | `PARALLEL_SAFE` | `true` | `path`, `offset` / `start_line`, `limit` | Streaming UTF-8 reader rejecting binary files; 1-based line numbers; `2000` lines / `50 KiB` truncation; `maxReadBytes = 131_072` (`128 KiB`). |
| `glob_files` | `PARALLEL_SAFE` | `true` | `pattern`, `path` (default `.`), `limit` / `max_results` | Skips `.git`, `node_modules`, `target`, `build`, `.idea`; sorted by `lastModified` descending; default `limit = 1000`. |
| `grep_files` | `PARALLEL_SAFE` | `true` | `pattern`, `path`, `glob`, `ignore_case`, `literal`, `context`, `limit` / `max_matches` | Streaming regex/literal search over UTF-8 files (skips binaries); default `limit = 100`. |
| `write_file` | `SEQUENTIAL` | `false` | `path`, `content` | Atomic write inside sandbox jail; auto-creates parent directories; `maxWriteBytes = 1_048_576` (`1 MiB`). |
| `edit_file` | `SEQUENTIAL` | `false` | `path`, `edits[{old_text, new_text}]` or `old_text` + `new_text`, `replace_all` | Surgical replacement with BOM/CRLF preservation, fuzzy whitespace fallback, uniqueness check, and unified diff output. |
| `shell_exec` | `SEQUENTIAL` | `false` | `command`, `description`, `cwd`, `timeout_seconds` | Only exposed when `sandbox.supportsExec()` and `enableExec` are `true`; streams throttled progress; `defaultExecTimeout = 60s`, `maxExecTimeout = 300s`, tail truncation (`50 KiB`). |

Use `SandboxToolkit.readOnlyTools(sandbox)` to expose only `read_file`, `glob_files`, and `grep_files` (ideal for `SubagentTool` research agents).

---

## Configuration Examples (`L1`, `L2`, `L3`)

### Tier L1: Host Directory Sandbox

```java
try (LocalHostSandbox sandbox = LocalHostSandbox.builder(Path.of("/workspace/project"))
        .deleteOnClose(false)
        .defaultEnv(Map.of("CI", "true"))
        .build()) {

    List<AgentTool> tools = SandboxToolkit.builder(sandbox)
            .defaultExecTimeout(Duration.ofSeconds(30))
            .maxExecTimeout(Duration.ofSeconds(120))
            .build();
}
```

### Tier L2: OS-Level Sandbox (`bwrap` / Seatbelt, Fail-Closed)

`LocalOsSandbox` probes `bwrap` (on Linux) or `/usr/bin/sandbox-exec` (on macOS) at construction time. Under the default `FallbackPolicy.FAIL_CLOSED`, calling `shell_exec` throws `SandboxException` if OS sandboxing is unavailable rather than silently running unsandboxed on the host:

```java
try (LocalOsSandbox sandbox = LocalOsSandbox.builder(Path.of("/workspace/project"))
        .networkAccess(false)                                     // --unshare-net / (deny network*)
        .fallbackPolicy(LocalOsSandbox.FallbackPolicy.FAIL_CLOSED)
        .extraReadOnlyPaths(List.of(Path.of("/opt/toolchains")))
        .build()) {

    // Optional: mount read-only skill bundles inside the sandbox workspace
    sandbox.mountBundles(".openhusky/skills", skillRegistry.exportAllFiles());

    AgentRuntime runtime = AgentRuntime.builder()
            .provider(provider)
            .model(model)
            .tools(SandboxToolkit.tools(sandbox))
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allowReadOnlyTools()
                    .requireApproval("write_file", "edit_file", "shell_exec")
                    .build())
            .approvalHandler(approvalHandler)
            .build();
}
```

### Tier L3: Ephemeral Container Sandbox (`DockerSandbox`)

`DockerSandbox` starts an ephemeral container lazily on first operation (`sleep infinity` with `--rm --init --cap-drop ALL --security-opt no-new-privileges`) and cleans it up via `docker rm -f` on `close()`:

```java
try (DockerSandbox sandbox = DockerSandbox.builder("eclipse-temurin:21-jdk")
        .workspaceDir("/workspace")
        .networkAccess(false)
        .memoryLimit("512m")
        .cpuLimit("1")
        .pidsLimit(128)
        .readOnlyRootFs(false)
        .startupTimeout(Duration.ofSeconds(30))
        .build()) {

    AgentRuntime runtime = AgentRuntime.builder()
            .provider(provider)
            .model(model)
            .tools(SandboxToolkit.tools(sandbox))
            .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
            .approvalHandler(approvalHandler)
            .build();
}
```

### Tier L4: Vendor-Neutral Remote Sandbox SPI & `openhusky-sandbox-instabox`

`openhusky-sandbox` remains **100% vendor-neutral** and exposes the Tier L4 remote sandbox contract under `dev.openhusky.sandbox.remote` (`SandboxHandle`, `RemoteSandboxSpec`, `RemoteAgentSandbox`, `RemoteSandboxProvider`, and `SandboxPaths`). Vendor adapters live in separate extension modules under `sandbox/openhusky-sandbox-<vendor>`, starting with the official pure-JDK Firecracker reference adapter **`openhusky-sandbox-instabox`**:

- **Credential-Free Cross-Pod Handoff**: Vendor API keys (`INSTABOX_API_KEY`) stay strictly in memory on `InstaBoxSandboxProvider` and are **never** serialized into `SandboxHandle` or `SessionStore`.
- **Suspend, Resume & Auto-Wake**: `sandbox.close()` releases only local client state while keeping the remote VM suspended; Pod B restores `SandboxHandle.fromJson(...)` and calls `provider.attach(handle)` (with automatic `409 machine_not_running` wake retry, SSE streaming `exec`, activity leases, and symlink escape validation).

```java
import dev.openhusky.sandbox.instabox.InstaBoxSandbox;
import dev.openhusky.sandbox.instabox.InstaBoxSandboxProvider;
import dev.openhusky.sandbox.remote.RemoteSandboxSpec;
import dev.openhusky.sandbox.remote.SandboxHandle;

InstaBoxSandboxProvider provider = InstaBoxSandboxProvider.fromEnv();

// Pod A: provision, run tools, suspend, persist credential-free SandboxHandle
SandboxHandle handle;
try (InstaBoxSandbox sandbox = provider.create(RemoteSandboxSpec.builder()
        .name("coding-agent-ws")
        .workspaceRoot("/data/home/workspace")
        .vcpus(2)
        .memoryMb(4096)
        .autoSuspendAfterSeconds(1800)
        .build())) {
    // Mount SandboxToolkit.tools(sandbox) onto AgentRuntime
    sandbox.suspend();
    handle = sandbox.handle();
}

// Pod B: reattach from persisted handle.toJson() with zero secrets stored in SessionStore
SandboxHandle restored = SandboxHandle.fromJson(handle.toJson());
try (InstaBoxSandbox reattached = provider.attach(restored)) {
    byte[] data = reattached.readBytes("notes.txt", 4096);
}
provider.destroy(restored);
```

---

## Security Threat Model & Defense-in-Depth

1. **Path Traversal & Symlink Escape**: `SandboxPaths` and `LocalHostSandbox` resolve `toRealPath()` on reads, writes, directory listings, and `cwd` resolution, rejecting `..` escapes, null bytes, and symlinks pointing outside `workspaceRoot`.
2. **Fail-Closed OS Probe**: `LocalOsSandbox` defaults to `FallbackPolicy.FAIL_CLOSED` and `networkAccess = false`, ensuring missing `bwrap` or `sandbox-exec` binaries never degrade silently unless `FallbackPolicy.ALLOW_HOST_FALLBACK` is explicitly opted into.
3. **Control-Plane Gating**: Combining `LocalOsSandbox` or `DockerSandbox` with `PermissionPolicy.failClosed()` and `ApprovalDecision.Handler` gives defense-in-depth—writes and shell commands are gated both by human approval in the Control Plane and by kernel/container isolation in the Execution Plane.
