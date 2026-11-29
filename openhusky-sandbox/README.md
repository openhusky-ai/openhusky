# `openhusky-sandbox`

Pure JDK 21 Unified Execution Plane (`dev.openhusky.sandbox`) decoupling the Agent Execution Plane from the Control Plane (`openhusky-core` + `openhusky-skills`).

## Isolation Tiers (L0 – L4)

| Tier | Backend | Isolation Mechanism | `supportsExec()` |
|---|---|---|---|
| **L0** | `InMemorySandbox` | `ConcurrentHashMap<String, byte[]>` virtual workspace | `false` |
| **L1** | `LocalHostSandbox` | Host directory (`toRealPath()` jail) + JDK 21 `ProcessBuilder` | `true` |
| **L2** | `LocalOsSandbox` | Linux `bubblewrap` (`bwrap`) / macOS `sandbox-exec` (Seatbelt SBPL), `FAIL_CLOSED` default | `true` |
| **L3** | `DockerSandbox` | Pure JDK 21 `docker` CLI lifecycle (zero `docker-java`/Netty) | `true` |
| **L4** | Custom `AgentSandbox` | Cloud sandboxes (E2B, Modal, Daytona, Kubernetes Pods) | Implementation-defined |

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
