# 协议、集群与扩展体系概览

OpenHusky 的外围能力层全部基于标准 **JDK 17+** 构建（JDK 21+ 自动启用原生虚拟线程），将 `openhusky-core` 微内核连接至无状态多 Pod JDBC 集群、前端流式与跨服务 Agent 协议、外部工具生态、渐进式技能知识规范、L0–L4 沙箱执行层、OpenTelemetry GenAI 观测体系以及无损轨迹回放评测引擎。各模块按能力域组织（`cluster/`、`protocols/`、`sandbox/`、`extensions/`、`integrations/`）并保持平级 Maven 坐标（`0.5.1`），按实际业务边界按需引入。

## 8 大集成、集群与扩展专题导航

| 模块 | Maven 坐标 | 核心能力与规范 | 专题文档 |
|---|---|---|---|
| **`openhusky-session-jdbc` & `openhusky-cluster-jdbc`** | `dev.openhusky:openhusky-*-jdbc:0.5.0` | **无状态多 Pod 集群（RFC-014）**：PostgreSQL / MySQL / H2 分布式会话存储、单调 Fencing 租约、持久化跨 Pod `RunControlPlane`、可续传 `JdbcEventStreamLog` 与 `JdbcA2aTaskStore`。 | [多 Pod 集群与 JDBC](/zh/integrations/cluster) |
| **`openhusky-agui`** | `dev.openhusky:openhusky-agui:0.5.1` | **AG-UI v1.0 流式协议**：可续传 SSE（`EventStreamLog` + `Last-Event-ID`）、RFC 6902 `STATE_DELTA` 状态增量、`AgUiSessionProjector`、阻塞与挂起恢复式 HITL 审批及 `AgUiJdkHttpHandler`。 | [AG-UI v1.0 流式协议](/zh/integrations/ag-ui) |
| **`openhusky-a2a`** | `dev.openhusky:openhusky-a2a:0.5.1` | **Agent2Agent（A2A）协议（RFC-015）**：客户端 `A2aClient`/`A2aToolkit` 挂载远端 Agent 为受控工具；服务端 `A2aTaskRunner`/`A2aJdkHttpHandler` 暴露 `AgentCard`、JSON-RPC 2.0 / SSE 与 `input-required` ↔ 挂起审批。 | [Agent2Agent 协议](/zh/integrations/a2a) |
| **`openhusky-mcp`** | `dev.openhusky:openhusky-mcp:0.5.1` | **Model Context Protocol (`2025-11-25`)**：`StdioMcpTransport` 与 `StreamableHttpMcpTransport`（SSE、`Mcp-Session-Id`、HTTP 404 会话重建与 OAuth 2.1 PKCE）、`McpToolkit` 与 `McpToolAdapter`。 | [MCP 客户端集成](/zh/integrations/mcp) |
| **`openhusky-skills`** | `dev.openhusky:openhusky-skills:0.5.1` | **渐进式 Agent Skills 与 `AGENTS.md`**：零 SnakeYAML 解析、`agentskills.io` 三阶段按需披露（`<available_skills>` → `load_skill` → `read_skill_resource`）、`Directory`/`Classpath`/`InMemory` 技能源与层级化 `InstructionLoader`。 | [Agent Skills 与 AGENTS.md](/zh/integrations/skills) |
| **`openhusky-sandbox` & `openhusky-sandbox-instabox`** | `dev.openhusky:openhusky-sandbox*:0.5.0` | **沙箱执行层**：100% 厂商中立的 L0–L3 本地/容器沙箱与 L4 远端沙箱 SPI（`SandboxHandle` / `RemoteSandboxProvider`），附带 Firecracker 远端参考扩展 `openhusky-sandbox-instabox`。 | [沙箱执行层](/zh/integrations/sandbox) |
| **`openhusky-otel`** | `dev.openhusky:openhusky-otel:0.5.1` | **OpenTelemetry GenAI 2025–2026 可观测性**：`ContentCaptureMode`、`parts[]` JSON、`gen_ai.truncated`、RFC-016 细粒度耗时/取消指标与轨迹 `_ref` 双向关联。 | [OpenTelemetry 可观测性](/zh/integrations/otel) |
| **`openhusky-eval`** | `dev.openhusky:openhusky-eval:0.5.1` | **轨迹录制、回放与评测（RFC-017）**：默认脱敏 JSONL 录制 + 尾采样、Fail-Closed 零副作用回放、混沌 `FaultInjector`、ATIF v1.2 / OpenAI RL 导出及 `pass@k`/`pass^k` 评测。 | [轨迹录制、回放与评测](/zh/integrations/eval) |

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
