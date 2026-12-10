# Execution Sandboxes (`openhusky-sandbox` & `openhusky-sandbox-instabox`)

`openhusky-sandbox` provides a **100% vendor-neutral Execution Plane (`AgentSandbox`)** covering L0–L3 local/container isolation plus an L4 remote microVM SPI (`RemoteSandboxProvider`). Every sandbox uses pure JDK `ProcessBuilder` / `HttpClient` / `docker` CLI — **zero `docker-java` and zero `zt-exec`**.

## Maven Dependencies

```xml
<dependencies>
    <!-- L0-L3 sandboxes, SandboxToolkit, and L4 RemoteSandboxProvider SPI -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-sandbox</artifactId>
    </dependency>
    <!-- Optional L4 InstaBox cloud microVM adapter -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-sandbox-instabox</artifactId>
    </dependency>
</dependencies>
```

## Five Isolation Tiers (L0–L4)

| Tier | Implementation | Isolation Boundary | Best For |
| --- | --- | --- | --- |
| **L0** | `InMemorySandbox` | Pure in-memory virtual filesystem (no host disk, no shell). | Fast offline unit tests, read/write/edit verification. |
| **L1** | `LocalHostSandbox` | Host directory jail (`toRealPath()` symlink/traversal protection) + `ProcessBuilder`. | Trusted developer CLI & local coding harness. |
| **L2** | `LocalOsSandbox` | OS-native sandboxing (`sandbox-exec` on macOS / `bwrap` on Linux) over workspace root. | Hardened local workstations & CI runners. |
| **L3** | `DockerSandbox` | Pure `docker` CLI container isolation (`--network none`, `--read-only`, CPU/memory/PID caps, non-root user). | Self-hosted container clusters & code execution. |
| **L4** | `RemoteAgentSandbox` (`RemoteSandboxProvider` SPI) | Remote cloud microVM / Firecracker / gVisor (e.g., `InstaBoxSandboxProvider`). | Multi-tenant SaaS untrusted code execution. |

## Registering `SandboxToolkit` Tools

`SandboxToolkit` exposes six battle-tested workspace tools over any `AgentSandbox` implementation (`read_file`, `glob_files`, `grep_files`, `write_file`, `edit_file`, `shell_exec`) with built-in byte caps, line-numbered slices, unified diff editing, and output truncation:

```java
import dev.openhusky.sandbox.*;

try (AgentSandbox sandbox = LocalHostSandbox.builder(Path.of("/workspace/project")).build()) {
    List<AgentTool> sandboxTools = SandboxToolkit.builder(sandbox)
            .enableWrites(true)
            .enableExec(true)
            .maxReadBytes(131_072)
            .defaultExecTimeout(Duration.ofSeconds(60))
            .build();

    AgentRuntime runtime = AgentRuntime.builder()
            .llmClient(client)
            .model(model)
            .tools(sandboxTools)
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allowReadOnlyTools()
                    .requireApproval("write_file", "edit_file", "shell_exec")
                    .build())
            .build();
}
```

Use `SandboxToolkit.readOnlyTools(sandbox)` when an agent only needs safe code search and file inspection (`read_file`, `glob_files`, `grep_files`).

## L4 Cloud MicroVMs (`openhusky-sandbox-instabox`)

For untrusted multi-tenant code execution, plug in `InstaBoxSandboxProvider` (or implement `RemoteSandboxProvider` for E2B, Modal, Daytona, or internal Firecracker fleets):

```java
import dev.openhusky.sandbox.instabox.InstaBoxSandbox;
import dev.openhusky.sandbox.instabox.InstaBoxSandboxProvider;
import dev.openhusky.sandbox.remote.RemoteSandboxSpec;

InstaBoxSandboxProvider provider = InstaBoxSandboxProvider.fromEnv(); // reads INSTABOX_API_KEY & INSTABOX_BASE_URL

try (InstaBoxSandbox sandbox = provider.create(RemoteSandboxSpec.builder()
        .image("python:3.12-slim")
        .build())) {
    List<AgentTool> tools = SandboxToolkit.tools(sandbox);
    // Re-attach across stateless Pods using sandbox.handle() and provider.attach(handle)
}
```

::: warning Keep Execution Strictly in Sandboxes
OpenHusky's ArchUnit guardrails prohibit `openhusky-skills` from spawning processes. Always mount skill files into `AgentSandbox` and execute scripts exclusively through `SandboxToolkit`.
:::

## Next Steps

- [Agent Skills & `AGENTS.md`](/integrations/skills) — Export skill files into sandboxes cleanly.
- [Security & Multi-Tenant Isolation](/guide/security-and-multi-tenant) — Pair `write_file` and `shell_exec` with `SUSPEND` HITL approvals.
- [Examples & Coding Harness](/manual/examples-and-harness) — See `openhusky-sandbox` powering `openhusky-harness`.
