# `openhusky-sandbox`

Pure JDK 21 Unified Execution Plane (`dev.openhusky.sandbox`) decoupling the Agent Execution Plane from the Control Plane (`openhusky-core` + `openhusky-skills`).

## Isolation Tiers (L0 – L4)

| Tier | Backend | Isolation Mechanism | `supportsExec()` |
|---|---|---|---|
| **L0** | `InMemorySandbox` | `ConcurrentHashMap<String, byte[]>` virtual workspace | `false` |
| **L1** | `LocalHostSandbox` | Host directory (`toRealPath()` jail) + JDK 21 `ProcessBuilder` | `true` |
| **L2** | `LocalOsSandbox` | Linux `bubblewrap` (`bwrap`) / macOS `sandbox-exec` (Seatbelt SBPL), `FAIL_CLOSED` default | `true` |
| **L3** | `DockerSandbox` | Pure JDK 21 `docker` CLI lifecycle (zero `docker-java`/Netty) | `true` |
| **L4** | `RemoteAgentSandbox` / `InstaBoxSandbox` | Pure-JDK cloud VM sandboxes (`dev.openhusky.sandbox.remote`: `SandboxHandle`, `RemoteSandboxProvider`, `InstaBoxSandboxProvider`) | `true` |

## L4 Remote Sandboxes (`dev.openhusky.sandbox.remote`)

The vendor-agnostic L4 SPI separates remote provisioning/reattachment (`RemoteSandboxProvider`, `RemoteSandboxSpec`) from execution (`RemoteAgentSandbox`) using a credential-free, JSON-serializable `SandboxHandle` safe to persist inside `SessionStore` / `StatePatchEntry` across stateless Brain Pods:

- **`SandboxHandle`**: immutable handle (`provider`, `sandboxId`, `workspaceRoot`, `endpointUrl`, `expiresAt`, `metadata`) with `toStateMap()` / `fromStateMap(...)` and `toJson()` / `fromJson(...)` — never stores API keys or tokens.
- **`RemoteAgentSandbox`**: extends `AgentSandbox` with `handle()`, `suspend()`, `resume()`, and `isRunning()`. Calling `close()` releases only local client resources without destroying the remote sandbox.
- **`InstaBoxSandboxProvider` / `InstaBoxSandbox`**: built-in pure-JDK L4 adapter for [InstaBox](https://api.instabox.sh) supporting async `202` operation polling, SSE streaming `exec` with cooperative `AbortSignal` cancellation, HTTP `Range` file reads, `409 machine_not_running` auto-wake + retry, activity leases (`acquireActivityLease` / `releaseActivityLease`), and strict `SandboxPaths` workspace confinement.

```java
InstaBoxSandboxProvider provider = InstaBoxSandboxProvider.fromEnv(); // reads INSTABOX_API_KEY

// Brain Pod A: provision, run, suspend, persist handle (zero credentials in handle!)
SandboxHandle handle;
try (InstaBoxSandbox sandbox = provider.create(RemoteSandboxSpec.builder()
        .workspaceRoot("/data/home/workspace")
        .build())) {
    sandbox.writeBytes("notes.txt", "checkpoint".getBytes(StandardCharsets.UTF_8));
    sandbox.suspend();
    handle = sandbox.handle();
}

// Brain Pod B: reattach and auto-resume from SessionStore handle
try (InstaBoxSandbox reattached = provider.attach(handle)) {
    byte[] data = reattached.readBytes("notes.txt", 4096);
}
```

## Core Tool Primitives (`SandboxToolkit`)

- `read_file` (`readOnly = true`, `PARALLEL_SAFE`)
- `glob_files` (`readOnly = true`, `PARALLEL_SAFE`)
- `grep_files` (`readOnly = true`, `PARALLEL_SAFE`)
- `write_file` (`readOnly = false`, `SEQUENTIAL`)
- `edit_file` (`readOnly = false`, `SEQUENTIAL`)
- `shell_exec` (`readOnly = false`, `SEQUENTIAL`, registered only when `sandbox.supportsExec() && enableExec`)

## Quickstart

```java
SkillRegistry skills = SkillRegistry.builder()
        .addDirectory(Path.of(".agents/skills"))
        .build();

try (AgentSandbox sandbox = LocalOsSandbox.ephemeral()) {
    sandbox.mountBundles(".skills", skills.exportAllFiles());

    AgentRuntime runtime = AgentRuntime.builder()
            .provider(provider)
            .model(model)
            .tools(SkillToolkit.builder(skills)
                    .workspacePathResolver(meta -> ".skills/" + meta.name())
                    .build())
            .tools(SandboxToolkit.tools(sandbox))
            .permissionPolicy(PermissionPolicy.requireApprovalForWrites())
            .build();
}
```

## Testing

```bash
./mvnw -B -ntp test -pl openhusky-sandbox
```
