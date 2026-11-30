# 选型对比：OpenHusky vs. Spring AI / LangChain4j

Java 生态已经有 **Spring AI** 与 **LangChain4j** 等优秀的大模型集成库。OpenHusky 切入的是另一个更底层的工程切面：**面向生产环境的 Agent 运行时微内核（Agent Runtime Microkernel）**。

OpenHusky 不把 Agent 简单视为一次 Prompt Chain，也不将运行时强绑定到某一特定 Web 框架，而是专注于**基于纯 Java 21 虚拟线程的长会话、可实时介入、可审计、默认安全（Fail-Closed）的智能体执行底座**。

## 架构能力横向对比

| 能力维度 | OpenHusky (`0.3.0`) | Spring AI | LangChain4j |
|---|---|---|---|
| **核心定位** | 可嵌入的 **Agent 运行时微内核**（持久化循环、实时控制、权限审批、沙箱与开放协议） | Spring 原生 AI 集成层（ChatClient、Advisor、VectorStore、Boot Starter） | 通用大模型 / RAG / AiServices 工具箱与生态集成 |
| **框架耦合度** | 核心/模型/会话/协议层 **零框架依赖**（纯 JDK 21，ArchUnit 自动守卫）+ 可选超薄 `openhusky-spring-boot-starter` | 深度绑定 Spring Framework / Spring Boot | 核心较轻，提供独立 Spring Boot Starter |
| **会话持久化模型** | **事件溯源只追加会话树**（原生 `fork`、`rewindTo`、`StatePatchEntry`、切点安全压缩） | 扁平 `ChatMemory` 消息列表 | 扁平 `ChatMemory` 消息列表 |
| **运行中实时控制** | **一等公民**：虚拟线程双队列 `steer` / `followUp` + 协作式 `abort` | 需业务自行实现 | 需业务自行实现 |
| **工具权限与 HITL 审批** | **Fail-Closed `PermissionPolicy`** + 虚拟线程挂起审批 + AG-UI `/approve` 协调器 | 需自行通过 Advisor 扩展 | 需自行通过拦截器扩展 |
| **多租户安全隔离** | 内置 `Principal(id, tenantId)` + 默认 `TENANT_ISOLATED` + HTTP `401`/`403` 鉴权 SPI | 需业务层自行保证 | 需业务层自行保证 |
| **流式前端协议** | 原生 **AG-UI v1.0** SSE + RFC 6902 `STATE_DELTA` 状态同步 + 工具进度推送 | 自定义 SSE / Flux 格式 | 自定义 TokenStream 格式 |
| **执行沙箱（“手”）** | 内置 **L0–L4 `AgentSandbox`**（内存、宿主机边界、`bwrap`/Seatbelt、Docker） | 需外部自建 | 需外部自建 |
| **渐进式技能（Skills）** | 原生三阶段 `agentskills.io` `SKILL.md` + `AGENTS.md` 加载 | 无内置支持 | 无内置支持 |
| **MCP 客户端** | 原生 **MCP `2025-11-25`**（Stdio 与 Streamable HTTP、OAuth 2.1 PKCE） | 支持（基于 MCP Java SDK） | 支持 |
| **RAG / 向量库生态** | 刻意留在微内核之外（可将任意检索服务封装为 `PARALLEL_SAFE` `@Tool`） | 丰富的内置 `VectorStore` 生态 | 丰富的内置 `EmbeddingStore` 生态 |

## 什么时候应该选择 OpenHusky？

当你在构建**交互式、长会话、多步骤、涉及真实业务动作的生产级 AI Agent** 时，OpenHusky 能帮你省去大量底层“脏活累活”：

- **需要运行中人工介入**：用户希望在 Agent 执行过程中随时纠偏（`steer`）、追加追问（`followUp`）或点击停止（`abort`），同时保持状态一致。
- **涉及高风险业务写入**：退款、发券、修改代码、操作基础设施等动作，需要默认拒绝的白名单机制与实时人工审批（HITL）。
- **多租户 B2B / SaaS 场景**：多个租户共享同一套服务与存储，必须在运行时内核与 HTTP 入口层强制隔离会话与审批权限。
- **需要分支回溯与完整审计**：希望支持时间旅行 `rewindTo`、实验性分支 `fork`、无损上下文压缩，以及标准 OpenTelemetry GenAI 链路追踪。
- **希望保持架构清爽**：无论是嵌入 Spring Boot、Quarkus、Micronaut、Vert.x、Ktor 还是独立后台进程，都不引入 Reactor/Netty 或依赖冲突。

## 可以和 Spring Boot 或现有 RAG 体系组合使用吗？

**完全可以，这正是 OpenHusky 零框架设计的核心初衷：**

- **嵌入 Spring Boot**：只需将 `AgentRuntime` 与 `AgUiRunner` 声明为普通 `@Bean`，再用约 30 行代码将事件流桥接到 Spring MVC `SseEmitter` 即可上线。详见 [Spring Boot 集成实战手册](/zh/manual/spring-boot-integration)。
- **复用现有向量检索 / RAG**：保留你现有的 Spring AI `VectorStore`、Elasticsearch 或自研检索服务，将其包装为 `readOnly = true, mode = ToolExecutionMode.PARALLEL_SAFE` 的 `@Tool` 注册进 `AgentRuntime` 即可实现强强联合。
