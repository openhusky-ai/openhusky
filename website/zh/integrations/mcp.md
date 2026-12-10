# MCP 双向协议

`openhusky-mcp` 完整实现 **Model Context Protocol（MCP 2025-11-25）** 的**客户端与纯 JDK 服务端**双向能力，零 Servlet 依赖、零框架依赖。你的 Java Agent 既可以安全消费外部 MCP 生态（Tools / Resources / Prompts / Server Instructions），也可以直接作为标准 MCP Server 把内部 `@Tool` 和整个 `AgentRuntime` 暴露给 Claude Code、Cursor 等外部客户端。

## 依赖引入

```xml
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-mcp</artifactId>
</dependency>
```

## 客户端：消费外部 MCP 工具、资源与提示词

### 传输层与多租户隔离

`openhusky-mcp` 支持 `StdioMcpTransport`（子进程 stdio）与 `StreamableHttpMcpTransport`（Streamable HTTP + SSE，含 OAuth 2.1 `OAuthMcpAuthProvider`）。

面向多租户生产环境，客户端内置两项核心安全能力：

- **显式上下文透传（`McpRequestContext`）**：无需 `ThreadLocal`，每次调用自动携带当前调用方 `Principal` 与 `ToolContext` 属性，可供 `McpAuthProvider` 动态签发按租户隔离的下游 Token 或请求头。
- **三种会话模式（`StreamableHttpMcpTransport.SessionMode`）**：
  - `TENANT_SCOPED_STATEFUL`（Spring Boot 默认）：按 `(tenantId, principalId)` 隔离独立 MCP Session，配套最大会话数与空闲 TTL 淘汰，彻底杜绝租户串台。
  - `STATELESS`：每次请求独立无状态发送，适合无状态 K8s 后端。
  - `SHARED_STATEFUL`：所有调用共享单一 MCP Session（仅适合单租户或本地 CLI）。

### 工具热刷新、资源读取与 Prompt 映射

```java
import dev.openhusky.mcp.*;
import dev.openhusky.core.runtime.AgentRuntime;

StreamableHttpMcpTransport transport = StreamableHttpMcpTransport.builder("https://mcp.internal/mcp")
        .sessionMode(StreamableHttpMcpTransport.SessionMode.TENANT_SCOPED_STATEFUL)
        .build();

McpClient client = McpClient.builder("catalog", transport).build();

try (McpToolkit toolkit = McpToolkit.builder()
        .client(client)
        .naming(McpToolNaming.MCP_PREFIXED) // mcp__catalog__<toolName>
        .build()) {

    // 1. 获取 MCP Server 握手阶段返回的 serverInstructions，并追加至系统提示
    String systemPrompt = toolkit.appendServerInstructions("你是企业采购与运维助手。");

    // 2. 暴露 MCP Resources 只读工具（mcp__list_resources / mcp__read_resource）
    McpResourceToolkit resourceToolkit = toolkit.resourceToolkit();

    // 3. 拉取远端 MCP Prompt 并无损映射为 openhusky-ai Message
    McpModels.PromptResult prompt = toolkit.getPrompt("catalog", "incident_triage", Map.of("service", "checkout"));
    Message.UserMessage userMsg = McpPromptMapper.toSingleUserMessage(prompt);

    AgentRuntime runtime = AgentRuntime.builder()
            .provider(provider)
            .model(model)
            .systemPrompt(systemPrompt)
            .toolProvider(toolkit.asToolProvider()) // 自动响应 notifications/tools/list_changed 热刷新 + TTL 缓存
            .toolProvider(resourceToolkit)
            .build();
}
```

## 服务端：纯 JDK 零 Servlet 无状态 MCP Server

`dev.openhusky.mcp.server` 允许你在任意 Java 应用中直接托管符合 MCP 2025-11-25 规范的服务端：

- **Stateless-first 架构**：默认无状态运行（可横向扩展至任意 K8s 副本），亦支持开启有状态会话注册表（`McpServerSessionRegistry`）。
- **多形态暴露**：同时支持暴露 `@Tool` Bean（`toolsFrom`）、动态 `ToolProvider`、**嵌入式 `AgentRuntime`（`agentTool`）**、静态 `McpServerResource`、RFC 6570 模板 `McpServerResourceTemplate` 与 `McpServerPrompt`。
- **完整治理链路**：服务端内置 Fail-Closed `PermissionPolicy`（默认拒绝未放行工具并支持按 `Principal` 动态决策）、`ToolInterceptor` 链、协作式 `AbortSignal` 取消（`notifications/cancelled`）以及流式 `notifications/progress` 实时进度推送。
- **双传输承载**：
  - **Streamable HTTP / Lazy SSE**：`McpHttpServer`（基于 JDK `com.sun.net.httpserver`，默认严格绑定 `127.0.0.1`、带 Origin 校验与 `McpHttpPrincipalResolver`）。
  - **Stdio**：`StdioMcpServerTransport`，可直接作为 Claude Code / Cursor / Claude Desktop 的本地 MCP 命令行服务。

```java
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.mcp.McpModels;
import dev.openhusky.mcp.server.*;

McpServer mcpServer = McpServer.builder()
        .serverInfo("acme-catalog-mcp", "0.7.0")
        .instructions("使用 catalog 工具查询 SKU 价格，使用 runbook:// 资源读取 SLA。")
        .toolsFrom(new CatalogTools())
        .agentTool("pricing_advisor", "咨询内置企业定价专家 Agent", advisorRuntime)
        .resource(McpServerResource.text(
                "runbook://sla/tier1", "Tier-1 SLA", "核心服务 SLA 规范", "text/markdown",
                () -> "# Tier-1 SLA\n- 可用性目标: 99.99%\n"))
        .resourceTemplate(McpServerResourceTemplate.of(
                "runbook://services/{serviceId}", "Service Runbook", "按服务查询手册", "text/plain",
                (vars, ctx) -> new McpModels.ResourceContent(
                        null, "text/plain", "Service: " + vars.get("serviceId"), null)))
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("lookup_sku", "pricing_advisor")
                .build())
        .stateless(true)
        .build();

// 方式 A：启动纯 JDK Streamable HTTP 服务端
try (McpHttpServer http = McpHttpServer.builder(mcpServer)
        .host("127.0.0.1")
        .port(8088)
        .start()) {
    System.out.println("MCP Server endpoint: " + http.endpointUrl());
}

// 方式 B：以 Stdio 模式启动供 Claude Code / Cursor 直接挂载
// new StdioMcpServerTransport(mcpServer).serve();
```

## 下一步

- [端到端场景配方](/zh/manual/recipes) — 查看将 Java 工具与 Agent 通过 MCP Server 暴露给 Claude Code / Cursor 的完整配方
- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 一键运行仓库自带的 `McpBidirectionalExample`
- [Spring Boot 配置参考](/zh/reference/configuration) — 查看 `openhusky.mcp.*` 全部自动装配选项
