# 沙箱执行层 (`openhusky-sandbox`)

`openhusky-sandbox` 是 OpenHusky 实现**运行时内核与执行面解耦**的核心载体：所有文件读写、模式搜索与命令行执行均通过 `AgentSandbox` SPI 与 `SandboxToolkit` 路由至受控工作区或强隔离沙箱，完全脱离 `openhusky-core` 微内核运行。

::: code-group

```xml [Maven]
<!-- 100% 厂商中立的 L0–L3 沙箱实现与 L4 远端沙箱 SPI -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-sandbox</artifactId>
    <version>0.5.1</version>
</dependency>

<!-- 可选：Tier L4 Firecracker 远端沙箱官方参考适配（InstaBox） -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-sandbox-instabox</artifactId>
    <version>0.5.1</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-sandbox:0.5.1")
// 可选 L4 远端沙箱适配：
implementation("dev.openhusky:openhusky-sandbox-instabox:0.5.1")
```

:::

---

## L0–L4 安全隔离分级体系

`AgentSandbox` 接口定义了统一的文件操作、`glob`、`grep`、`mountFiles` / `mountBundles` 与命令执行契约，支持五级渐进式隔离实现：

| 隔离等级 | 实现类 | 底层隔离机制 | `supportsExec()` | 适用场景 |
|---|---|---|---|---|
| **L0** | `InMemorySandbox` | 基于 `ConcurrentHashMap<String, byte[]>` 的纯内存虚拟工作区 | `false` | 单元测试、无磁盘状态文档草拟、高并发轻量级文本工作区 |
| **L1** | `LocalHostSandbox` | 宿主机目录，通过 `toRealPath()` 强制边界校验、原子临时文件替换写入，并使用 标准 JDK `ProcessBuilder` 执行命令 | `true` | 本地开发调试、受信任内网 CI/CD 构建机 |
| **L2** | `LocalOsSandbox` | Linux 下探测并使用 `bubblewrap` (`bwrap`) 只读系统挂载 + 隔离工作区绑定 + 可选 `--unshare-net`；macOS 下探测并使用 `/usr/bin/sandbox-exec`（Seatbelt SBPL Profile） | `true` | 生产单机编程工作台、本机不可信命令防护 |
| **L3** | `DockerSandbox` | 基于 标准 JDK `ProcessBuilder` 调用 `docker` CLI 管理临时容器生命周期（零 `docker-java` / Netty 依赖），默认开启 `--network none`、`--cap-drop ALL`、`--security-opt no-new-privileges`、内存/CPU/PIDs 限制 | `true` | 多租户 SaaS 代码运行环境、强隔离不可信代码验证 |
| **L4** | **远端沙箱 SPI**（`dev.openhusky.sandbox.remote`）+ `openhusky-sandbox-instabox` | 100% 厂商中立 L4 SPI（`SandboxHandle`、`RemoteSandboxSpec`、`RemoteAgentSandbox`、`RemoteSandboxProvider`、`SandboxPaths`）+ 标准 JDK Firecracker 参考实现（`InstaBoxSandboxProvider` / `InstaBoxSandbox`） | `true` | 无状态多 Pod K8s Agent、云微虚拟机、挂起恢复与无凭证跨 Pod 接管（InstaBox / E2B / Daytona / Runloop / K8s） |

::: warning L2 `LocalOsSandbox` 默认 Fail-Closed 策略
`LocalOsSandbox` 在构造时探测 `bwrap` 或 `sandbox-exec` 可用性。若系统未安装对应隔离工具，调用 `exec(...)` 默认遵循 `FallbackPolicy.FAIL_CLOSED` 抛出 `SandboxException`，绝不会静默降级为无隔离的宿主机执行（仅当显式配置 `FallbackPolicy.ALLOW_HOST_FALLBACK` 时才会回退）。
:::

---

## `SandboxToolkit` 6 项核心工具原语

`SandboxToolkit.tools(sandbox)`（或仅暴露只读工具集的 `SandboxToolkit.readOnlyTools(sandbox)`）将 `AgentSandbox` 封装为标准化 `AgentTool`：

| 工具名 | 实现类 | `ToolExecutionMode` | `readOnly()` | 核心能力与安全/截断限制 |
|---|---|---|---|---|
| `read_file` | `SandboxToolkit.ReadFileTool` | `PARALLEL_SAFE` | `true` | 流式 UTF-8 逐行读取并附带 1-based 行号，支持 `offset` / `limit` 分页、拒绝二进制文件；单次输出截断上限 `2000` 行或 `50 KiB`，默认最大文件读取 `DEFAULT_MAX_READ_BYTES = 131,072`（128 KiB）。 |
| `glob_files` | `SandboxToolkit.GlobFilesTool` | `PARALLEL_SAFE` | `true` | 按工作区路径模式搜索文件（跳过 `.git`、`node_modules`、`target`、`build`、`.idea`），按修改时间倒序排列；默认上限 `1000` 条结果。 |
| `grep_files` | `SandboxToolkit.GrepFilesTool` | `PARALLEL_SAFE` | `true` | 流式 UTF-8 正则或字面量（`literal=true`）检索，支持 `glob` 文件过滤、`ignore_case` 与上下文行 `context`；默认最大匹配数 `100`，输出上限 `50 KiB`。 |
| `write_file` | `SandboxToolkit.WriteFileTool` | `SEQUENTIAL` | `false` | 创建或全量覆盖 UTF-8 文本文件（自动创建父目录并校验写入路径未逃逸工作区）；默认写入上限 `DEFAULT_MAX_WRITE_BYTES = 1,048,576`（1 MiB）。 |
| `edit_file` | `SandboxToolkit.EditFileTool` | `SEQUENTIAL` | `false` | 基于文本锚点的精准局部替换（支持单条 `old_text`/`new_text` 或批量 `edits[]`、`replace_all`、保留 BOM/CRLF、模糊空白兜底并生成 Unified Diff）。 |
| `shell_exec` | `SandboxToolkit.ShellExecTool` | `SEQUENTIAL` | `false` | 仅当 `sandbox.supportsExec() && enableExec` 时注册；支持 `cwd`、`timeout_seconds`、通过 `ToolContext.emitProgress` 节流推送输出行、`AbortSignal` 级联中止及尾部保留截断（`2000` 行 / `50 KiB`）；默认超时 `60s`（上限 `300s`）。 |

---

## L1 / L2 / L3 沙箱配置示例

### L1 宿主机路径边界沙箱

```java
import dev.openhusky.sandbox.LocalHostSandbox;
import dev.openhusky.sandbox.SandboxToolkit;

import java.nio.file.Path;

try (LocalHostSandbox sandbox = LocalHostSandbox.builder(Path.of("/srv/workspaces/repo-42"))
        .deleteOnClose(false)
        .defaultEnv(Map.of("CI", "true"))
        .build()) {
    List<AgentTool> tools = SandboxToolkit.builder(sandbox)
            .maxReadBytes(262_144)
            .defaultExecTimeout(Duration.ofSeconds(30))
            .build();
}
```

### L2 操作系统级沙箱（`bwrap` / Seatbelt）

```java
import dev.openhusky.sandbox.LocalOsSandbox;

try (LocalOsSandbox sandbox = LocalOsSandbox.builder(Path.of("/srv/workspaces/repo-42"))
        .fallbackPolicy(LocalOsSandbox.FallbackPolicy.FAIL_CLOSED)
        .networkAccess(false)
        .extraReadOnlyPaths(List.of(Path.of("/opt/shared-toolchains")))
        .build()) {
    // 在 Linux 下自动构造带 --unshare-net 与 --die-with-parent 的 bwrap 命令
    // 在 macOS 下生成默认拒绝网络与写操作的 Seatbelt SBPL 策略
}
```

### L3 Docker 容器化沙箱

```java
import dev.openhusky.sandbox.DockerSandbox;

try (DockerSandbox sandbox = DockerSandbox.builder("eclipse-temurin:21-jdk-alpine")
        .workspaceDir("/workspace")
        .networkAccess(false)
        .memoryLimit("512m")
        .cpuLimit("1")
        .pidsLimit(128)
        .readOnlyRootFs(false)
        .startupTimeout(Duration.ofSeconds(30))
        .build()) {
    sandbox.start();
    // close() 时自动执行 docker rm -f <containerId> 清理容器
}
```

### L4 厂商中立远端沙箱 SPI 与 `openhusky-sandbox-instabox`

`openhusky-sandbox` 本身保持 **100% 厂商中立**，在 `dev.openhusky.sandbox.remote` 中定义了 `SandboxHandle`、`RemoteSandboxSpec`、`RemoteAgentSandbox`、`RemoteSandboxProvider` 与 `SandboxPaths`。具体云厂商适配器位于 `sandbox/openhusky-sandbox-<vendor>`，官方提供基于标准 JDK `HttpClient` 的 Firecracker 参考实现 **`openhusky-sandbox-instabox`**：

- **无凭证跨 Pod 接管**：`INSTABOX_API_KEY` 仅驻留在 `InstaBoxSandboxProvider` 内存中，**绝不**序列化进 `SandboxHandle` 或 `SessionStore`。
- **挂起、自动唤醒与流式执行**：`sandbox.close()` 仅释放本地客户端状态而保持远端微虚拟机挂起；Pod B 通过 `SandboxHandle.fromJson(...)` 与 `provider.attach(handle)` 即可接管同一工作区（内置 SSE 流式 `exec`、`409 machine_not_running` 自动唤醒重试、活动租约与符号链接逃逸校验）。

```java
import dev.openhusky.sandbox.instabox.InstaBoxSandbox;
import dev.openhusky.sandbox.instabox.InstaBoxSandboxProvider;
import dev.openhusky.sandbox.remote.RemoteSandboxSpec;
import dev.openhusky.sandbox.remote.SandboxHandle;

InstaBoxSandboxProvider provider = InstaBoxSandboxProvider.fromEnv();

// Pod A：创建远端沙箱、运行工具、挂起并持久化无凭证句柄
SandboxHandle handle;
try (InstaBoxSandbox sandbox = provider.create(RemoteSandboxSpec.builder()
        .name("coding-agent-ws")
        .workspaceRoot("/data/home/workspace")
        .vcpus(2)
        .memoryMb(4096)
        .autoSuspendAfterSeconds(1800)
        .build())) {
    // 通过 SandboxToolkit.tools(sandbox) 挂载至 AgentRuntime
    sandbox.suspend();
    handle = sandbox.handle();
}

// Pod B：从持久化 JSON 还原句柄并无缝重新挂载（零密钥落盘）
SandboxHandle restored = SandboxHandle.fromJson(handle.toJson());
try (InstaBoxSandbox reattached = provider.attach(restored)) {
    byte[] data = reattached.readBytes("notes.txt", 4096);
}
provider.destroy(restored);
```

---

## 只读挂载 Skills 并在安全策略下协同运行

将 `SkillRegistry` 导出的技能包挂载至 `AgentSandbox`，同时通过 `SkillToolkit.builder(registry).workspacePathResolver(...)` 告知模型技能在沙箱内的路径，并结合 `PermissionPolicy` 控制写操作与命令执行权限：

```java
SkillRegistry skills = SkillRegistry.builder()
        .addDirectory(Path.of("./skills"))
        .build();

try (AgentSandbox sandbox = LocalOsSandbox.of(workspaceDir)) {
    // 将技能包写入沙箱只读约定的 .openhusky/skills/<skill-name>/ 目录
    sandbox.mountBundles(".openhusky/skills", skills.exportAllFiles());

    List<AgentTool> skillTools = SkillToolkit.builder(skills)
            .workspacePathResolver(meta -> ".openhusky/skills/" + meta.name())
            .build();

    AgentRuntime runtime = AgentRuntime.builder()
            .llmClient(llmClient)
            .model(modelSpec)
            .tools(SandboxToolkit.tools(sandbox))
            .tools(skillTools)
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allowReadOnlyTools() // 自动放行 read_file, glob_files, grep_files, load_skill, read_skill_resource
                    .requireApproval("write_file", "edit_file", "shell_exec")
                    .build())
            .approvalHandler(approvalHandler)
            .build();
}
```
