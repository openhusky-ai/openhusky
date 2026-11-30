# AG-UI、Skills、MCP、沙箱与 OTel

OpenHusky 外圈能力层全部基于纯 JDK 21 构建，用于将微内核接入流式前端协议、领域知识规范、外部工具生态、隔离执行平面与分布式可观测体系。

## 1. AG-UI v1.0 流式协议适配（`openhusky-agui`）

`openhusky-agui` 将 `openhusky-core` 原生适配至开放协议 [AG-UI v1.0](https://docs.ag-ui.com)，零 Spring、零 Servlet API、零 Netty 与 Reactor。

::: code-group
```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-agui</artifactId>
    <version>0.3.0</version>
</dependency>
```
```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-agui:0.3.0")
```
:::

- **完整 21 种事件模型（`AgUiEvent`）**：涵盖 `RUN_*`、`STEP_*`、`TEXT_MESSAGE_*`、`REASONING_*`、`TOOL_CALL_*`、`STATE_SNAPSHOT`、RFC 6902 `STATE_DELTA`、`MESSAGES_SNAPSHOT` 与 `CUSTOM`（包括 `openhusky:tool_progress` 与审批事件）。
- **容器无关 `AgUiRunner` + `AgUiApprovalBroker`**：统一管理按线程索引的会话状态、运行中 `steer()` / `abort()` 以及基于 `CompletableFuture` 的 HITL 审批恢复。
- **内置 `AgUiJdkHttpHandler`**：可直接挂载至 JDK 内置 `com.sun.net.httpserver.HttpServer`（提供 `POST /run`、`/steer`、`/abort`、`/approve`），支持心跳保活与客户端断连 `AbortSignal` 级联取消。

## 2. 渐进式技能与 `AGENTS.md`（`openhusky-skills`）

`openhusky-skills` 以纯 JDK 21（零 SnakeYAML 依赖）实现了 [`agentskills.io`](https://agentskills.io) `SKILL.md` 规范与层级化 `AGENTS.md` 指令加载。

::: code-group
```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-skills</artifactId>
    <version>0.3.0</version>
</dependency>
```
```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-skills:0.3.0")
```
:::

**三阶段渐进式披露**在保持 Prompt Cache 命中的同时避免一次性塞入过长系统提示词：
1. 通过 `SkillContextComposer` 注入精简 `<available_skills>` XML 目录
2. 调用 `load_skill`（`readOnly = true`、`PARALLEL_SAFE`）获取完整 `SKILL.md` 正文与资源清单
3. 调用 `read_skill_resource`（`readOnly = true`、`PARALLEL_SAFE`）按需读取受路径穿越与符号链接防护保护的 `references/*.md`

支持 `DirectorySkillSource`、`ClasspathSkillSource` 与 `InMemorySkillSource`（非常适合多租户 SaaS 动态加载租户 SOP）。

## 3. MCP 客户端与工具桥接（`openhusky-mcp`）

`openhusky-mcp` 完整实现 **MCP (`2025-11-25`)** 客户端，覆盖 **Stdio**（`StdioMcpTransport`）与 **Streamable HTTP**（`StreamableHttpMcpTransport`，支持 SSE、`Mcp-Session-Id`、HTTP `404` 会话失效重连与 OAuth 2.1 PKCE）。

```java
try (McpToolkit mcp = McpToolkit.fromJsonFile(Path.of("mcp.json"))) {
    AgentRuntime runtime = AgentRuntime.builder()
            .provider(provider)
            .model(model)
            .tools(mcp.tools())
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allow("mcp__weather__*")
                    .build())
            .build();
}
```

`McpToolAdapter` 完整保留多模态 `ImageBlock`、`structuredContent`、进度通知以及 `readOnlyHint -> ToolExecutionMode.PARALLEL_SAFE` 并发映射。

## 4. 统一执行沙箱平面（`openhusky-sandbox`）

通过 `AgentSandbox` 抽象将 Agent 的文件与命令执行能力（“手”）解耦为 5 个安全隔离等级：

| 等级 | 实现类 | 隔离机制 | `supportsExec()` |
|---|---|---|---|
| **L0** | `InMemorySandbox` | 基于 `ConcurrentHashMap<String, byte[]>` 的纯内存虚拟工作区 | `false` |
| **L1** | `LocalHostSandbox` | 宿主机目录（`toRealPath()` 越界防护）+ JDK 21 `ProcessBuilder` | `true` |
| **L2** | `LocalOsSandbox` | Linux `bubblewrap` (`bwrap`) / macOS Seatbelt (`sandbox-exec`)，默认 Fail-Closed | `true` |
| **L3** | `DockerSandbox` | 纯 JDK 21 驱动 `docker` CLI 生命周期（无需 `docker-java`/Netty） | `true` |
| **L4** | 自定义 `AgentSandbox` | 云端沙箱（E2B、Modal、Daytona、Kubernetes Pods） | 由实现决定 |

`SandboxToolkit.tools(sandbox)` 提供 6 个标准工具原语：`read_file`、`glob_files`、`grep_files`（`PARALLEL_SAFE`）以及 `write_file`、`edit_file`、`shell_exec`（`SEQUENTIAL`）。

## 5. OpenTelemetry GenAI 追踪（`openhusky-otel`）

::: code-group
```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-otel</artifactId>
    <version>0.3.0</version>
</dependency>
```
```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-otel:0.3.0")
```
:::

只需一行配置即可接入 OpenTelemetry 追踪，同时保持 `openhusky-core` 本身零 OTel 依赖污染：

```java
AgentRuntime.Builder builder = AgentRuntime.builder()
        .provider(myProvider)
        .model(myModel)
        .toolsFrom(myTools);

OpenHuskyOtel.install(builder, GlobalOpenTelemetry.get(),
        OpenHuskyOtelConfig.builder()
                .agentName("support-desk")
                .captureContent(false)
                .build());

AgentRuntime runtime = builder.build();
```

`OpenHuskyOtel.install(...)` 自动采集 `invoke_agent`、`chat <model>` 与 `execute_tool <tool>` Span——完整打通虚拟线程并发工具与嵌套 `SubagentTool` 的父子上下文传播——并记录生命周期 Span Events（`CompactionApplied`、`SteeringApplied`、`ApprovalRequested`、`ApprovalResolved`、`DoomLoopDetected`、`ModelRetryScheduled`）。
