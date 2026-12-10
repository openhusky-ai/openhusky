# L0–L4 执行沙箱

当 Agent 需要读写代码库、运行测试、执行数据分析脚本或操作技能附带脚本时，直接在宿主 JVM 中调用 `Runtime.exec` 会带来严重的安全风险。`openhusky-sandbox` 与 `openhusky-sandbox-instabox` 构成了独立的执行平面，提供从内存到远端微虚机的 **L0–L4 五级渐进式隔离模型**。

所有沙箱模块保持纯 JDK 实现，**绝不引入** `docker-java` 或 `zt-exec` 等重型依赖。

## 依赖引入

```xml
<!-- L0–L3 本地/OS/Docker 沙箱 + L4 远端 SPI + SandboxToolkit -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-sandbox</artifactId>
</dependency>

<!-- 可选：L4 远端微虚机适配器（InstaBox） -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-sandbox-instabox</artifactId>
</dependency>
```

## L0–L4 五级隔离矩阵

所有层级共享同一套 `AgentSandbox` 接口，业务工具与 Agent 逻辑无需修改一行代码即可在开发与生产环境间切换隔离级别：

| 隔离级别 | 实现类 | 隔离机制 | 典型适用场景 |
| :--- | :--- | :--- | :--- |
| **L0 内存沙箱** | `InMemorySandbox` | 纯内存虚拟文件系统，无真实进程执行 | 单元测试、离线评测、纯文件编辑演练 |
| **L1 宿主目录沙箱** | `LocalHostSandbox` | 工作目录路径逃逸校验 + `ProcessRunner` 超时与输出截断 | 受信任的本地开发 CLI / 开发者个人工作站 |
| **L2 OS 原生沙箱** | `LocalOsSandbox` | 自动探测 Linux `bwrap` (bubblewrap) 或 macOS `sandbox-exec`（`detectCapability()`）限制文件系统与网络 | 本地编码助手、单机轻隔离 |
| **L3 容器沙箱** | `DockerSandbox` | 纯 JDK 调用 `docker` CLI，支持 `--network none`、只读根文件系统、CPU/内存/PID 限额与卷挂载 | 团队内网 CI、隔离脚本执行 |
| **L4 远端微虚机 SPI** | `RemoteAgentSandbox` / `InstaBoxSandboxProvider` | 独立内核微虚机 / 托管云端沙箱（通过 `RemoteSandboxProvider` SPI 扩展，官方内置 InstaBox 实现） | 不可信多租户代码执行、公有云 SaaS 编码 Agent |

## 挂载 `SandboxToolkit` 到 Agent

`SandboxToolkit` 自动将任意 `AgentSandbox` 封装为一组安全可控的标准化工具：

- **只读工具**（`SandboxToolkit.readOnlyTools(sandbox)`）：`read_file`、`glob_files`、`grep_files`。
- **完整读写与执行工具**（`SandboxToolkit.tools(sandbox)`）：上述只读工具 + `write_file`、`edit_file`（精确 Diff 编辑）+ `shell_exec`（强制超时上限与 `OutputTruncator` 输出截断）。

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.sandbox.DockerSandbox;
import dev.openhusky.sandbox.SandboxToolkit;

import java.nio.file.Path;
import java.time.Duration;

try (DockerSandbox sandbox = DockerSandbox.builder("python:3.12-slim")
        .workspaceDir("/workspace")
        .networkAccess(false)
        .memoryLimit("512m")
        .pidsLimit(64)
        .readOnlyRootFs(true)
        .build()) {

    AgentRuntime runtime = AgentRuntime.builder()
            .provider(provider)
            .model(model)
            .tools(SandboxToolkit.builder(sandbox)
                    .defaultExecTimeout(Duration.ofSeconds(30))
                    .build())
            // 只读工具直接放行，写文件与命令执行要求人工审批
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allow("read_file", "glob_files", "grep_files")
                    .requireApproval("write_file", "edit_file", "shell_exec")
                    .build())
            .build();
}
```

## L4 远端沙箱：InstaBox 适配器

在多租户 SaaS 环境中，推荐使用 L4 远端微虚机隔离。`openhusky-sandbox-instabox` 实现了 `RemoteSandboxProvider` SPI，基于纯 JDK `HttpClient` 对接 InstaBox 云端沙箱：

```java
import dev.openhusky.sandbox.instabox.InstaBoxSandboxProvider;
import dev.openhusky.sandbox.remote.RemoteAgentSandbox;
import dev.openhusky.sandbox.remote.RemoteSandboxSpec;

InstaBoxSandboxProvider provider = InstaBoxSandboxProvider.builder()
        .apiKey(System.getenv("INSTABOX_API_KEY"))
        .build();

try (RemoteAgentSandbox remoteSandbox = provider.create(
        RemoteSandboxSpec.builder()
                .image("ubuntu-24.04")
                .build())) {
    // 同样通过 SandboxToolkit.tools(remoteSandbox) 挂载给 Agent
    // 跨 Pod 恢复时可通过 provider.attach(remoteSandbox.handle()) 重新附着
}
```

你也可以实现 `RemoteSandboxProvider` SPI 接入自建 Firecracker、E2B、Modal 或 Kubernetes Kata Containers 平台。

## 下一步

- [Agent Skills](/zh/integrations/skills) — 将只读技能脚本安全挂载进沙箱执行
- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 查看 Coding Harness 如何在真实工作台中组合 L0–L4 沙箱与审批策略
