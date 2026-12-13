# Execution Sandboxes (`openhusky-sandbox` & `openhusky-sandbox-instabox`)

`openhusky-sandbox` provides a **100% vendor-neutral Execution Plane (`AgentSandbox`)** covering L0–L3 local and containerized isolation plus an L4 remote microVM SPI (`RemoteSandboxProvider`). Every sandbox uses pure JDK `ProcessBuilder` / `HttpClient` / `docker` CLI — **zero `docker-java` and zero `zt-exec`**.

## Dependencies

::: code-group

```xml [Maven]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.7.2</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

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

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-sandbox")
    implementation("dev.openhusky:openhusky-sandbox-instabox")
}
```

:::

## Five Isolation Tiers (L0–L4)

All tiers implement the identical `AgentSandbox` interface, allowing agents and tools to move from unit tests to hardened multi-tenant production microVMs without code changes:

| Tier | Implementation | Isolation Boundary | Best For |
| --- | --- | --- | --- |
| **L0** | `InMemorySandbox` | Pure in-memory virtual filesystem (no host disk, no shell). | Fast offline unit tests, read/write/edit verification. |
| **L1** | `LocalHostSandbox` | Host directory jail (`toRealPath()` symlink/traversal protection) + `ProcessBuilder`. | Trusted developer CLI & local coding harness. |
| **L2** | `LocalOsSandbox` | OS-native sandboxing (`sandbox-exec` on macOS / `bwrap` on Linux via `detectCapability()`, default `FallbackPolicy.FAIL_CLOSED`). | Hardened local workstations & CI runners. |
| **L3** | `DockerSandbox` | Pure `docker` CLI container isolation (`--network none`, `--read-only`, memory/CPU/PID caps). | Self-hosted container clusters & isolated code execution. |
| **L4** | `RemoteAgentSandbox` (`RemoteSandboxProvider` SPI) | Remote cloud microVM / Firecracker / Kata Containers (built-in `InstaBoxSandboxProvider`). | Multi-tenant SaaS untrusted code execution. |

## Registering `SandboxToolkit` Tools

`SandboxToolkit` exposes up to six workspace tools over any `AgentSandbox` (`read_file`, `glob_files`, `grep_files`, `write_file`, `edit_file`, `shell_exec`) with built-in byte caps, line-numbered slices, unified diff editing (`EditEngine`), and bounded output truncation (`OutputTruncator`):

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.sandbox.AgentSandbox;
import dev.openhusky.sandbox.LocalHostSandbox;
import dev.openhusky.sandbox.SandboxToolkit;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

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

For untrusted multi-tenant execution, plug in `InstaBoxSandboxProvider` (or implement `RemoteSandboxProvider` for internal Firecracker or Kata Containers fleets):

```java
import dev.openhusky.sandbox.SandboxToolkit;
import dev.openhusky.sandbox.instabox.InstaBoxSandbox;
import dev.openhusky.sandbox.instabox.InstaBoxSandboxProvider;
import dev.openhusky.sandbox.remote.RemoteSandboxSpec;

InstaBoxSandboxProvider provider = InstaBoxSandboxProvider.fromEnv(); // reads INSTABOX_API_KEY & INSTABOX_BASE_URL

try (InstaBoxSandbox sandbox = provider.create(RemoteSandboxSpec.builder()
        .image("python:3.12-slim")
        .build())) {
    List<AgentTool> tools = SandboxToolkit.tools(sandbox);
    // Re-attach across stateless pods or durable turn recoveries using sandbox.handle() & provider.attach(handle)
}
```

::: warning Keep Execution Strictly in Sandboxes
OpenHusky's ArchUnit guardrails prohibit `openhusky-skills` from spawning processes. Always mount skill bundles via `sandbox.mountBundles(...)` and execute scripts exclusively through `SandboxToolkit`.
:::

## Next Steps

- [Agent Skills & `AGENTS.md`](/integrations/skills) — Export skill files into sandboxes cleanly.
- [HITL & Unknown-Effect Reconciliation](/durable/interactions) — Protect `write_file`, `edit_file`, and `shell_exec` with `ApprovalMode.SUSPEND` and `ToolRecoveryPolicy`.
- [Guardrails, Permissions & Quotas](/guide/security-and-multi-tenant) — Pair sandbox tools with fail-closed `PermissionPolicy`.
- [Examples & Coding Harness](/manual/examples-and-harness) — See `openhusky-sandbox` powering `openhusky-harness`.
