# `openhusky-sandbox`

Pure JDK 17+ (automatic JDK 21+ Virtual Threads via `HuskyExecutors`) Unified Execution Plane (`dev.openhusky.sandbox`) decoupling the Agent Execution Plane from the Control Plane (`openhusky-core` + `openhusky-skills`).

## Isolation Tiers (L0 – L4)

| Tier | Backend / SPI | Isolation Mechanism | `supportsExec()` |
|---|---|---|---|
| **L0** | `InMemorySandbox` | `ConcurrentHashMap<String, byte[]>` virtual workspace | `false` |
| **L1** | `LocalHostSandbox` | Host directory (`toRealPath()` jail) + pure-JDK `ProcessBuilder` | `true` |
| **L2** | `LocalOsSandbox` | Linux `bubblewrap` (`bwrap`) / macOS `sandbox-exec` (Seatbelt SBPL), `FAIL_CLOSED` default | `true` |
| **L3** | `DockerSandbox` | Pure-JDK `docker` CLI lifecycle (zero `docker-java`/Netty) | `true` |
| **L4** | `RemoteAgentSandbox` / `RemoteSandboxProvider` | Vendor-neutral remote cloud VM sandbox SPI (`dev.openhusky.sandbox.remote`: `SandboxHandle`, `RemoteSandboxSpec`, `RemoteAgentSandbox`, `RemoteSandboxProvider`) | `true` |

## L4 Remote Sandbox SPI (`dev.openhusky.sandbox.remote`)

`openhusky-sandbox` remains **100% vendor-neutral** and defines the Tier L4 SPI separating remote provisioning/reattachment (`RemoteSandboxProvider`, `RemoteSandboxSpec`) from execution (`RemoteAgentSandbox`) via a credential-free, JSON-serializable `SandboxHandle` safe to persist inside `SessionStore` / `StatePatchEntry` across stateless Brain Pods:

- **`SandboxHandle`**: immutable, credential-free handle (`provider`, `sandboxId`, `workspaceRoot`, `endpointUrl`, `expiresAt`, `metadata`) with `toStateMap()` / `fromStateMap(...)` and `toJson()` / `fromJson(...)` — never stores API keys or tokens.
- **`RemoteSandboxSpec`**: vendor-agnostic provisioning specification (`name`, `image`, `workspaceRoot`, `vcpus`, `memoryMb`, `diskGb`, `autoSuspendAfterSeconds`, `env`, `metadata`).
- **`RemoteAgentSandbox`**: extends `AgentSandbox` with `handle()`, `suspend()`, `resume()`, and `isRunning()`. Calling `close()` releases only local client resources without destroying the remote sandbox.
- **`RemoteSandboxProvider`**: vendor-agnostic factory (`providerId()`, `create(spec)`, `attach(handle)`, `destroy(handle)`).
- **`SandboxPaths`**: remote POSIX workspace confinement helpers (`normalizePosixRoot`, `resolveRemoteFilePath`, `resolveRemoteDirPath`, `isConfinedPosixPath`) shared by all L4 providers.

```java
RemoteSandboxProvider provider = ...; // e.g. from an optional L4 vendor extension

// Brain Pod A: provision, run, suspend, persist handle (zero credentials in handle!)
SandboxHandle handle;
try (RemoteAgentSandbox sandbox = provider.create(RemoteSandboxSpec.builder()
        .workspaceRoot("/workspace/project")
        .build())) {
    sandbox.writeBytes("notes.txt", "checkpoint".getBytes(StandardCharsets.UTF_8));
    sandbox.suspend();
    handle = sandbox.handle();
}

// Brain Pod B: reattach and resume from SessionStore handle
try (RemoteAgentSandbox reattached = provider.attach(handle)) {
    byte[] data = reattached.readBytes("notes.txt", 4096);
}
```

### Optional L4 Vendor Extensions

Vendor-specific L4 adapters live in dedicated optional modules under `extensions/` so `openhusky-sandbox` stays zero-vendor:

- **[`extensions/openhusky-sandbox-instabox`](../extensions/openhusky-sandbox-instabox/README.md)** (`dev.openhusky:openhusky-sandbox-instabox`): Pure-JDK L4 adapter for InstaBox (async operation polling, SSE streaming `exec` + `AbortSignal`, HTTP `Range` reads, `409` auto-wake retry, activity leases) — also serves as a clean reference template for implementing Daytona, Runloop, E2B, or Kubernetes `agent-sandbox` providers.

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
