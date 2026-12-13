# L0–L4 执行沙箱（`openhusky-sandbox` & `openhusky-sandbox-instabox`）

`openhusky-sandbox` 与 `openhusky-sandbox-instabox` 构成了**100% 厂商中立的独立执行平面（`AgentSandbox`）**，提供从内存到远端云微虚机的 **L0–L4 五级渐进式隔离模型**。所有沙箱均采用纯 JDK `ProcessBuilder` / `HttpClient` / `docker` CLI 实现——**零 `docker-java`、零 `zt-exec` 依赖**。

## 依赖引入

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
    <!-- L0-L3 本地/OS/Docker 沙箱、SandboxToolkit 与 L4 RemoteSandboxProvider SPI -->
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-sandbox</artifactId>
    </dependency>
    <!-- 可选：L4 InstaBox 云端微虚机适配器 -->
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

## L0–L4 五级隔离矩阵

五个层级共享同一个 `AgentSandbox` 接口，业务工具与 Agent 代码无需修改即可从单元测试无缝迁移到生产多租户微虚机：

| 隔离级别 | 实现类 | 隔离边界 | 典型适用场景 |
| :--- | :--- | :--- | :--- |
| **L0 内存沙箱** | `InMemorySandbox` | 纯内存虚拟文件系统，无宿主机磁盘与 Shell 访问。 | 高速离线单元测试、读写与 Diff 编辑验证。 |
| **L1 宿主目录沙箱** | `LocalHostSandbox` | 工作目录越界校验（`toRealPath()` 拦截软链/路径穿越）+ `ProcessBuilder`。 | 受信任的本地开发 CLI 与编程工作台。 |
| **L2 OS 原生沙箱** | `LocalOsSandbox` | 原生系统沙箱（macOS `sandbox-exec` / Linux `bwrap`，由 `detectCapability()` 自动探测，默认 `FallbackPolicy.FAIL_CLOSED`）。 | 本地强隔离工作站与 CI Runner。 |
| **L3 容器沙箱** | `DockerSandbox` | 纯 `docker` CLI 容器隔离（`--network none`、`--read-only`、内存/CPU/PID 配额限制）。 | 自建容器集群与隔离代码执行。 |
| **L4 远端微虚机 SPI** | `RemoteAgentSandbox`（`RemoteSandboxProvider` SPI） | 远端云微虚机 / Firecracker / Kata Containers（官方内置 `InstaBoxSandboxProvider`）。 | 多租户 SaaS 不可信代码执行。 |

## 注册 `SandboxToolkit` 工具集

`SandboxToolkit` 基于任意 `AgentSandbox` 暴露最多 6 个标准化工作区工具（`read_file`、`glob_files`、`grep_files`、`write_file`、`edit_file`、`shell_exec`），内置字节上限保护、行号切片、精确 Diff 编辑（`EditEngine`）与输出截断（`OutputTruncator`）：

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.sandbox.AgentSandbox;
import dev.openhusky.sandbox.DockerSandbox;
import dev.openhusky.sandbox.SandboxToolkit;

import java.time.Duration;
import java.util.List;

try (AgentSandbox sandbox = DockerSandbox.builder("python:3.12-slim")
        .workspaceDir("/workspace")
        .networkAccess(false)
        .memoryLimit("512m")
        .pidsLimit(64)
        .readOnlyRootFs(true)
        .build()) {

    List<AgentTool> sandboxTools = SandboxToolkit.builder(sandbox)
            .enableWrites(true)
            .enableExec(true)
            .maxReadBytes(131_072)
            .defaultExecTimeout(Duration.ofSeconds(30))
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

当 Agent 仅需代码检索与文件巡检时，可直接挂载 `SandboxToolkit.readOnlyTools(sandbox)`（仅包含 `read_file`、`glob_files`、`grep_files`）。

## L4 远端云微虚机（`openhusky-sandbox-instabox`）

多租户生产环境中推荐使用 `InstaBoxSandboxProvider`（或实现 `RemoteSandboxProvider` SPI 对接自建 Firecracker / Kata Containers 平台）：

```java
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.sandbox.SandboxToolkit;
import dev.openhusky.sandbox.instabox.InstaBoxSandbox;
import dev.openhusky.sandbox.instabox.InstaBoxSandboxProvider;
import dev.openhusky.sandbox.remote.RemoteSandboxSpec;

import java.util.List;

InstaBoxSandboxProvider provider = InstaBoxSandboxProvider.fromEnv(); // 读取 INSTABOX_API_KEY 与 INSTABOX_BASE_URL

try (InstaBoxSandbox sandbox = provider.create(RemoteSandboxSpec.builder()
        .image("python:3.12-slim")
        .build())) {
    List<AgentTool> tools = SandboxToolkit.tools(sandbox);
    // 无状态 Pod 切换或持久轮次恢复时，可通过 sandbox.handle() 与 provider.attach(handle) 重新附着
}
```

::: warning 严禁在沙箱之外执行技能脚本
OpenHusky 的 ArchUnit 守卫严禁 `openhusky-skills` 启动外部进程。请始终通过 `sandbox.mountBundles(...)` 将技能文件挂载至 `AgentSandbox`，并仅通过 `SandboxToolkit` 执行脚本。
:::

## 下一步

- [Agent Skills 与 `AGENTS.md`](/zh/integrations/skills) — 将技能包导出并安全挂载至沙箱工作目录。
- [人工审批与副作用对账](/zh/durable/interactions) — 使用 `ApprovalMode.SUSPEND` 与 `ToolRecoveryPolicy` 保护 `write_file` 与 `shell_exec`。
- [安全护栏、权限与配额](/zh/guide/security-and-multi-tenant) — 结合 Fail-Closed `PermissionPolicy` 精细控制工具放行边界。
- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 查看 `openhusky-harness` 如何集成 L0–L4 沙箱。
