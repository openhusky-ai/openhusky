# Model Context Protocol 集成 (`openhusky-mcp`)

`openhusky-mcp` 是基于 JDK 21 标准库实现的 **Model Context Protocol（MCP `2025-11-25`）** 客户端模块，无需引入外部 MCP SDK 或响应式框架即可接入任意本地或远程 MCP 工具服务器。

::: code-group

```xml [Maven]
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-mcp</artifactId>
    <version>0.3.0</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-mcp:0.3.0")
```

:::

---

## 传输层对比：`StdioMcpTransport` vs `StreamableHttpMcpTransport`

| 特性维度 | `StdioMcpTransport` | `StreamableHttpMcpTransport` |
|---|---|---|
| **通信机制** | 启动本地子进程，通过 `stdin` / `stdout` 传输换行分隔的 JSON-RPC 2.0 消息（`stderr` 写入 64 行环形缓冲区用于异常诊断） | 基于 JDK 21 `HttpClient` + `SseReader`，支持 `application/json` 单次响应与 `text/event-stream` 流式推送 |
| **会话管理** | 进程生命周期即会话 | 自动捕获并携带 `Mcp-Session-Id` 与 `MCP-Protocol-Version`（`2025-11-25`）；收到服务端 HTTP `404` 会话过期响应时，在 `ReentrantLock` 保护下自动重新执行 `initialize` 握手并重试一次 |
| **认证支持** | 通过进程环境变量 `env` 传递凭据 | 支持静态自定义请求头及动态 `McpAuthProvider`（内置 `OAuthMcpAuthProvider`，支持 **OAuth 2.1 + PKCE**、RFC 9728 / RFC 8414 元数据发现、RFC 7591 动态客户端注册与 HTTP `401` 刷新重放） |
| **进度与取消** | 监听 `notifications/progress` 回调 `ToolContext.emitProgress(...)`；支持 `AbortSignal` 中断等待 | 解析 SSE 流中的 `notifications/progress` 通知；`AbortSignal` 触发时立即取消异步请求并关闭底层响应流 |
| **代理与关闭** | `close()` 关闭 `stdin` 后等待 `shutdownGracePeriod`（默认 2 秒）再优雅/强制终止子进程 | 默认复用 `EnvProxySelector` 环境变量代理；`close()` 时尽力向服务端发送 `HTTP DELETE` 注销 `Mcp-Session-Id` |

---

## `mcp.json` 声明式配置与编程式构造

### 1. 标准 `mcp.json` 配置文件

`McpServerConfig.parseMcpJson(...)` 兼容行业标准的 `mcpServers` JSON 结构，并内置 `${VAR}` 与 `${VAR:-default}` 环境变量占位符展开、`"disabled": true` 跳过、`timeoutMs` / `timeoutSeconds` 解析以及 `oauth` 配置段：

```json
{
  "mcpServers": {
    "filesystem": {
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-filesystem", "${WORKSPACE_DIR:-/tmp/workspace}"],
      "env": {
        "NODE_ENV": "production"
      },
      "cwd": "${WORKSPACE_DIR:-/tmp/workspace}",
      "timeoutSeconds": 30,
      "trustReadOnlyHint": false
    },
    "enterprise-crm": {
      "url": "https://mcp.internal.example.com/mcp",
      "headers": {
        "Authorization": "Bearer ${CRM_MCP_TOKEN}"
      },
      "timeoutMs": 60000,
      "trustReadOnlyHint": true
    },
    "oauth-saas": {
      "url": "https://mcp.saas.example.com/v1/mcp",
      "oauth": {
        "scopes": ["mcp:read", "mcp:write"],
        "redirectUri": "http://127.0.0.1:3080/api/mcp/oauth/callback"
      }
    }
  }
}
```

使用 `McpToolkit.fromJsonFile(Path)` 一键初始化全部服务端并聚合为 `List<AgentTool>`：

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.mcp.McpToolkit;

import java.nio.file.Path;

try (McpToolkit mcp = McpToolkit.fromJsonFile(Path.of("mcp.json"));
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(llmClient)
             .model(modelSpec)
             .tools(mcp.tools())
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("mcp__filesystem__read_file", "mcp__enterprise-crm__*")
                     .requireApproval("mcp__filesystem__write_file")
                     .build())
             .build()) {
    // 运行期调用 runtime.openSession(...)
}
```

### 2. 编程式构建 `McpToolkit`（支持容错启动与动态 OAuth）

在生产环境中，若某些非关键外部 MCP 服务器可能临时不可达，可开启 `.resilientStartup(true)`，并通过 `startupErrors()` 检查失败明细而不阻断主应用启动：

```java
import dev.openhusky.mcp.McpServerConfig;
import dev.openhusky.mcp.McpToolNaming;
import dev.openhusky.mcp.McpToolkit;

import java.time.Duration;
import java.util.List;
import java.util.Map;

McpToolkit toolkit = McpToolkit.builder()
        .server(new McpServerConfig.Stdio(
                "git-tools",
                List.of("uvx", "mcp-server-git", "--repository", "/srv/repo"),
                Map.of(),
                null,
                Duration.ofSeconds(30),
                true // trustReadOnlyHint
        ))
        .server(new McpServerConfig.StreamableHttp(
                "docs",
                "https://docs-mcp.example.com/mcp",
                Map.of("X-API-Key", System.getenv("DOCS_KEY")),
                Duration.ofSeconds(20),
                true
        ))
        .naming(McpToolNaming.MCP_PREFIXED)
        .resilientStartup(true)
        .authProviderFactory(httpConfig -> resolveOAuthProvider(httpConfig))
        .build();

if (!toolkit.startupErrors().isEmpty()) {
    toolkit.startupErrors().forEach((server, err) ->
            log.warn("MCP 服务 '{}' 初始化失败: {}", server, err.getMessage()));
}
```

当上游 MCP 服务端通过 `notifications/tools/list_changed` 推送工具变更后，可调用 `toolkit.refreshAllTools()` 动态刷新工具列表。

---

## 工具命名规范、`McpToolAdapter` 与安全策略

### `McpToolNaming` 命名策略

为满足 OpenAI、Anthropic 与 Google Gemini 对工具标识符的字符与长度约束（`[a-zA-Z0-9_-]`，最大 64 字符），`McpToolNaming` 提供三种策略（默认为 `MCP_PREFIXED`）：

| 策略枚举 | 输出格式 | 超长处理 |
|---|---|---|
| `MCP_PREFIXED` *（默认）* | `mcp__<server>__<tool>` | 超出 64 字符时截取前 55 字符并拼接 `_<8位SHA256>` 防碰撞 |
| `SERVER_PREFIXED` | `<server>__<tool>` | 同上 |
| `RAW` | `<tool>` | 同上（注意多服务端同名工具可能冲突） |

### `McpToolAdapter` 适配语义

`McpToolAdapter` 将 MCP `ToolDefinition` 桥接为 `AgentTool`：

- **并发调度映射**：当 MCP 工具注解 `annotations.readOnlyHint == true` 时，`executionMode()` 自动映射为 `ToolExecutionMode.PARALLEL_SAFE`；否则映射为 `ToolExecutionMode.SEQUENTIAL`。
- **Default Fail-Closed `readOnly()`**：尽管调度模式会参考 `readOnlyHint`，但 **`AgentTool.readOnly()` 默认返回 `false`**，仅当配置中显式设置 `trustReadOnlyHint = true` 且服务端声明 `readOnlyHint == true` 时才返回 `true`。这保证了不可信第三方 MCP 服务无法仅凭自报注解绕过 `PermissionPolicy.allowReadOnlyTools()` 安全边界。
- **多模态与结构化内容保真**：MCP 返回的 `TextItem`、`ImageItem`（Base64）、`EmbeddedResourceItem`、`ResourceLinkItem` 与 `structuredContent` 均无损转换为 OpenHusky `ContentBlock`（含 `ContentBlock.ImageBlock`）与 `ToolResult.details`。
- **进度与取消联动**：工具执行传入 `ToolContext` 的 `AbortSignal`；服务端下发的 `notifications/progress` 实时转发至 `context.emitProgress(...)`。

### MCP 工具权限配置最佳实践

```java
PermissionPolicy policy = PermissionPolicy.failClosed()
        .allowReadOnlyTools()                      // 仅当 trustReadOnlyHint=true 的只读 MCP 工具才自动放行
        .allow("mcp__docs__*")                     // 显式按前缀通配放行可信只读服务
        .requireApproval("mcp__github__*", "mcp__postgres__execute_sql") // 外部写入需人工审批
        .deny("mcp__filesystem__delete_*")         // 显式禁止高危删除工具
        .build();
```

`McpToolkit` 实现了 `AutoCloseable`，应用关闭时务必通过 `try-with-resources` 或容器停机钩子调用 `toolkit.close()`，确保所有子进程与远程 HTTP 会话 cleanly 回收。
