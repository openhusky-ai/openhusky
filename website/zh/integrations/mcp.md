# MCP 双向协议（`openhusky-mcp`）

`openhusky-mcp` 完整实现 **Model Context Protocol（MCP `2025-11-25`）** 的**客户端与纯 JDK 服务端**双向能力，零 Servlet、零 Netty、零 Reactor 依赖。你的 Java Agent 既可以安全消费外部 MCP 生态（Tools / Resources / Prompts / Server Instructions / OAuth 2.1），也可以作为无状态优先（Stateless-first）的标准 MCP Server 把内部 `@Tool` 与整个 `AgentRuntime` 暴露给 Claude Code、Cursor 等外部主机。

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
    <dependency>
        <groupId>dev.openhusky</groupId>
        <artifactId>openhusky-mcp</artifactId>
    </dependency>
</dependencies>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-mcp")
}
```

:::

## 第一部分：双向 MCP 客户端（`dev.openhusky.mcp`）

### 传输层与多租户会话隔离（`SessionMode`）

`openhusky-mcp` 支持 `StdioMcpTransport`（子进程 stdio）与 `StreamableHttpMcpTransport`（Streamable HTTP + SSE，内置 `OAuthMcpAuthProvider`）。为防止 SaaS 后端多租户会话串台，`StreamableHttpMcpTransport` 提供三种明确模式：

| `SessionMode` | 行为说明 |
| :--- | :--- |
| `TENANT_SCOPED_STATEFUL`（Spring Boot 默认） | 按调用方 `Principal` 隔离独立 MCP Session，配合 `maxScopedSessions` LRU 淘汰与 `sessionIdleTtl` 空闲过期，彻底杜绝租户互相可见。 |
| `STATELESS` | 每次 JSON-RPC 请求不依赖持久会话状态，适合水平扩展的无状态 MCP 服务端。 |
| `SHARED_STATEFUL` | 所有调用共享单一 MCP Session（适合单租户服务或本地 CLI 工具）。 |

`McpRequestContext` 在无 `ThreadLocal` 的前提下显式透传调用方 `Principal` 与 `ToolContext` 属性，供 `McpAuthProvider` 按租户动态签发鉴权请求头或 OAuth Token。

### 工具热刷新、资源读取、`serverInstructions` 与 Prompt 映射

```java
import dev.openhusky.ai.model.Message;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.mcp.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;

StreamableHttpMcpTransport transport = StreamableHttpMcpTransport.builder("https://mcp.internal/mcp")
        .sessionMode(StreamableHttpMcpTransport.SessionMode.TENANT_SCOPED_STATEFUL)
        .maxScopedSessions(1024)
        .sessionIdleTtl(Duration.ofMinutes(30))
        .build();

try (McpToolkit toolkit = McpToolkit.builder()
        .client(McpClient.builder("catalog", transport).build())
        .naming(McpToolNaming.MCP_PREFIXED)     // mcp__catalog__lookup_sku
        .autoRefreshOnToolsChanged(true)        // 自动响应 notifications/tools/list_changed
        .refreshDebounce(Duration.ofMillis(200))
        .refreshTtl(Duration.ofMinutes(5))      // 可选 Stale-While-Revalidate 缓存刷新
        .build()) {

    // 1. 动态工具发现（服务端触发 tools/list_changed 时自动热刷新）
    ToolProvider mcpTools = toolkit.asToolProvider();

    // 2. 按需读取 MCP Resources（注册 mcp__list_resources & mcp__read_resource）
    McpResourceToolkit resourceToolkit = toolkit.resourceToolkit();

    // 3. 获取 MCP initialize 握手阶段返回的 serverInstructions
    String instructions = toolkit.serverInstructions();
    String systemPrompt = toolkit.appendServerInstructions("你是企业采购与 SRE 运维助手。");

    // 4. 无损将远端 MCP Prompt 映射为 openhusky-ai Message 列表
    McpModels.PromptResult prompt =
            toolkit.getPrompt("catalog", "incident_triage", Map.of("service", "checkout-api"));
    List<Message> messages = McpPromptMapper.toMessages(prompt);
    Message.UserMessage singlePrompt = McpPromptMapper.toSingleUserMessage(prompt);
}
```

::: warning Fail-Closed：`trustReadOnlyHint` 默认关闭
OpenHusky 默认不信任远端 MCP 声明的 `readOnlyHint`（`trustReadOnlyHint = false`），防止不可信服务端绕过 `PermissionPolicy.failClosed()`。请在策略中显式放行允许的远端工具名（如 `mcp__catalog__*`）。
:::

## 第二部分：纯 JDK 无状态优先 MCP 服务端（`dev.openhusky.mcp.server`）

将已有 Java `@Tool` Bean、动态 `ToolProvider`、嵌入式 `AgentRuntime`（`agentTool`）、静态 `McpServerResource`、RFC 6570 `McpServerResourceTemplate` 与 `McpServerPrompt` 暴露为标准 MCP `2025-11-25` 服务端——默认无状态运行（`stateless(true)`）：

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.mcp.McpModels;
import dev.openhusky.mcp.server.*;

import java.util.List;

McpServer mcpServer = McpServer.builder()
        .serverInfo("husky-catalog-mcp", "0.7.2")
        .instructions("使用 catalog 工具查询 SKU 价格，通过 runbook:// 资源读取 SLA 规范。")
        .toolsFrom(new CatalogMcpTools())
        .agentTool("pricing_advisor", "咨询内置企业定价专家 Agent。", advisorRuntime)
        .resource(McpServerResource.text(
                "runbook://sla/tier1",
                "Tier-1 SLA Policy",
                "核心服务可用性与故障升级 SLA",
                "text/markdown",
                () -> "# Tier-1 SLA\n- Uptime: 99.99%\n- P1 response: <= 15m\n"))
        .resourceTemplate(McpServerResourceTemplate.of(
                "runbook://services/{serviceId}",
                "Service Runbook",
                "按服务 ID 查询运维手册",
                "text/plain",
                (vars, ctx) -> new McpModels.ResourceContent(
                        null, "text/plain", "Runbook for " + vars.get("serviceId"), null)))
        .prompt(McpServerPrompt.of(
                "incident_triage",
                "结构化故障排查引导提示词",
                List.of(new McpModels.PromptArgument("service", "受影响服务 ID", true)),
                (args, ctx) -> new McpModels.PromptResult(
                        "Triage " + args.get("service"),
                        List.of(new McpModels.PromptMessage("user",
                                new McpModels.TextItem("Investigate " + args.get("service")))))))
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("lookup_sku", "pricing_advisor")
                .build())
        .stateless(true)
        .build();
```

### 传输层托管方式

::: code-group

```java [Streamable HTTP (`McpHttpServer`)]
// 纯 JDK HTTP 服务端（默认严格绑定 127.0.0.1，内置 Origin 校验与 Principal 解析）
try (McpHttpServer http = McpHttpServer.builder(mcpServer)
        .host("127.0.0.1")
        .port(8088)
        .principalResolver(exchange -> resolveBearerPrincipal(exchange))
        .start()) {
    System.out.println("MCP endpoint: " + http.endpointUrl()); // http://127.0.0.1:8088/mcp
}
```

```java [Stdio (`StdioMcpServerTransport`)]
// 纯 JDK Stdio 传输——日志务必输出到 stderr，确保 stdout 仅传输 JSON-RPC 帧
try (StdioMcpServerTransport stdio = StdioMcpServerTransport.builder(mcpServer)
        .principal(Principal.of("local-dev"))
        .build()) {
    stdio.runBlocking();
}
```

:::

服务端工具会自动把 `ctx.emitProgress(...)` 转为 MCP `notifications/progress` 实时回传给客户端，通过 `AbortSignal` 响应 `notifications/cancelled`，并按调用方 `Principal` 强制执行 `PermissionPolicy`（可选通过 `hideDeniedToolsFromList(true)` 在 `tools/list` 中隐藏未授权工具）。

## 下一步

- [端到端场景配方](/zh/manual/recipes) — 查看将 Java 工具与 `AgentRuntime` 暴露给 Claude Code / Cursor 的完整配方。
- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 离线运行 `McpBidirectionalExample`。
- [持久执行概览](/zh/durable/) — 了解暴露在 MCP 服务端背后的 `AgentRuntime` 运行时契约。
- [Spring Boot 配置参考](/zh/reference/configuration) — 查看 `openhusky.mcp.*` 全部自动装配配置项。
