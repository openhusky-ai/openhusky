# 协议与扩展体系概览

OpenHusky 的外围能力层全部构建在纯 **JDK 17+** 之上（JDK 21+ 自动启用原生虚拟线程），将 `openhusky-core` 微内核连接至标准化前端流式协议、外部工具生态、渐进式技能知识规范、隔离沙箱执行层与分布式可观测体系。各模块之间彼此解耦，按实际业务边界按需引入。

## 5 大集成与扩展模块导航

| 模块 | Maven 坐标 | 核心能力与规范 | 专题文档 |
|---|---|---|---|
| **`openhusky-agui`** | `dev.openhusky:openhusky-agui:0.3.1` | **AG-UI v1.0 流式协议**：21 种密封事件映射、RFC 6902 `STATE_DELTA` 状态增量、`AgUiRunner`、`AgUiApprovalBroker` 与基于 JDK `HttpServer` 的 `AgUiJdkHttpHandler`。 | [AG-UI v1.0 流式协议](/zh/integrations/ag-ui) |
| **`openhusky-mcp`** | `dev.openhusky:openhusky-mcp:0.3.1` | **Model Context Protocol (`2025-11-25`)**：`StdioMcpTransport` 与 `StreamableHttpMcpTransport`（SSE、`Mcp-Session-Id`、HTTP 404 会话重建与 OAuth 2.1 PKCE）、`McpToolkit` 与 `McpToolAdapter`。 | [MCP 客户端集成](/zh/integrations/mcp) |
| **`openhusky-skills`** | `dev.openhusky:openhusky-skills:0.3.1` | **渐进式 Agent Skills 与 `AGENTS.md`**：零 SnakeYAML 解析、`agentskills.io` 三阶段按需披露（`<available_skills>` → `load_skill` → `read_skill_resource`）、`Directory`/`Classpath`/`InMemory` 技能源与层级化 `InstructionLoader`。 | [Agent Skills 与 AGENTS.md](/zh/integrations/skills) |
| **`openhusky-sandbox`** | `dev.openhusky:openhusky-sandbox:0.3.1` | **沙箱执行层**：L0–L4 分级隔离（`InMemorySandbox`、`LocalHostSandbox`、`LocalOsSandbox` `bwrap`/Seatbelt、`DockerSandbox`）与 6 项 `SandboxToolkit` 标准原语。 | [沙箱执行层](/zh/integrations/sandbox) |
| **`openhusky-otel`** | `dev.openhusky:openhusky-otel:0.3.1` | **OpenTelemetry GenAI 可观测性**：`invoke_agent` / `chat` / `execute_tool` 标准 Span 树、跨虚拟线程与 `SubagentTool` 上下文穿透、PII 内容脱敏默认开关与生命周期 Span Events。 | [OpenTelemetry 可观测性](/zh/integrations/otel) |

## 典型的企业级组合装配模式

在生产系统中，外围集成模块通过 `AgentRuntime.Builder` 与微内核进行统一装配：

```java
try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("data/sessions.db"));
     AgentSandbox sandbox = LocalOsSandbox.of(workspaceDir);
     McpToolkit mcp = McpToolkit.fromJsonFile(Path.of("mcp.json"))) {

    SkillRegistry skills = SkillRegistry.builder()
            .addDirectory(workspaceDir.resolve(".skills"))
            .build();

    AgentRuntime.Builder runtimeBuilder = AgentRuntime.builder()
            .llmClient(LlmClient.of(Providers.openai(apiKey))
                    .withInterceptor(RetryInterceptor.defaults()))
            .model(ModelCatalog.defaults().require("gpt-4.1"))
            .sessionStore(store)
            .systemPromptSupplier(SkillContextComposer.builder()
                    .baseSystemPrompt("你是一位严格遵循项目规范的工程助手。")
                    .instructionLoader(InstructionLoader.builder()
                            .rootDir(workspaceDir)
                            .workingDir(workspaceDir)
                            .build())
                    .skillRegistry(skills)
                    .build())
            .tools(SandboxToolkit.tools(sandbox))
            .tools(SkillToolkit.tools(skills))
            .tools(mcp.tools())
            .permissionPolicy(PermissionPolicy.failClosed()
                    .allowReadOnlyTools()
                    .requireApproval("write_file", "edit_file", "shell_exec")
                    .build());

    OpenHuskyOtel.install(runtimeBuilder, GlobalOpenTelemetry.get(),
            OpenHuskyOtelConfig.builder()
                    .agentName("engineering-agent")
                    .captureContent(false)
                    .build());

    try (AgentRuntime runtime = runtimeBuilder.build()) {
        AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofMinutes(5));
        AgUiRunner runner = AgUiRunner.builder(runtime)
                .approvalBroker(broker)
                .build();
        // 挂载至 AgUiJdkHttpHandler 或 Spring MVC OpenHuskyAgUiMvcController
    }
}
```

请点击上方矩阵中的任意专题链接，查阅对应模块的架构原理、完整代码示例、安全模型与配置参数。
