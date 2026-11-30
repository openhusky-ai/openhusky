# 什么是 OpenHusky？

**OpenHusky** 是面向 **Java 21+** 的持久化、可嵌入 **AI Agent 运行时基座**。

OpenHusky 不绑定单一垂直场景，也不强制捆绑重量级应用框架，而是为你提供构建**各类**生产级 AI Agent（智能客服、电商导购、研发助手、运维排查、数据分析、企业流程自动化等）所需的底层运行时原语，让你可以无侵入地嵌入任何现有 JVM 服务。

## 核心设计理念：手脑分离，外设按需插拔

许多 Agent 框架会把大模型调度、提示词约定、持久化以及本地文件/命令行执行耦合在一起。OpenHusky 则采用严格的模块化微内核设计，并通过 ArchUnit 守护依赖边界：

- **大脑（`openhusky-core`）**：纯净的 Java 21 虚拟线程微内核，负责 `AgentLoop` 执行循环、双队列实时纠偏（`steer` / `followUp`）、同步拦截器链、Fail-Closed 权限策略与人工审批（HITL）、切点安全压缩、强类型结构化输出与有界子 Agent（`SubagentTool`）。内核本身**不包含任何硬编码 I/O 或业务假设**。
- **底座（`openhusky-ai`、`openhusky-session`、`openhusky-session-sqlite`）**：4 协议统一流式模型网关与只追加可分叉 `SessionStore` SPI（内置内存、JSONL 与 SQLite WAL + FTS5，也可接入任意自有数据库）。
- **可插拔外设（手）与开放协议**：按需引入所需能力模块：
  - `openhusky-sandbox`：隔离的文件读写与命令行执行平面（L0 内存 → L3 Docker）
  - `openhusky-mcp`：外部 MCP（`2025-11-25`）服务端接入（Stdio 与 Streamable HTTP）
  - `openhusky-skills`：基于 [`agentskills.io`](https://agentskills.io) 的渐进式 `SKILL.md` 与 `AGENTS.md` 加载
  - `openhusky-agui`：AG-UI v1.0 标准 SSE 流式协议、RFC 6902 状态增量与 HTTP 审批桥接
  - `openhusky-otel` <VersionBadge />：OpenTelemetry GenAI 语义规范分布式追踪

## 三轨分离运行时模型

`openhusky-core` 将每个 Agent 会话清晰划分为三条正交轨道：

1. **控制轨（`AgentSession`）**：单会话并发租约保护、联动 `AbortSignal` 协作式取消、运行中 `steer(...)` 纠偏、`followUp(...)` 排队追问、中途无损切换模型 `setModel(...)` / `setReasoningEffort(...)` 以及手动压缩 `compactNow()`。
2. **扩展轨（`LlmInterceptor`、`StepInterceptor`、`ToolInterceptor`）**：覆盖大模型调用、推理步与工具执行的同步瀑布拦截链，驱动重试、成本记账、死循环防护（Doom Loop）、大输出溢写与审计日志。
3. **事件与持久化轨（`AgentEvent` + `SessionStore`）**：统一的 `sealed interface` 运行时事件流，同时推送给调用方与运行时全局 `eventListener` <VersionBadge />，并持久化至支持 `fork` 和 `rewind` 的事件溯源会话树。

## 为什么坚持 JDK 标准库优先？

OpenHusky 直接构建在 **JDK 21** 原生能力之上（虚拟线程、`java.net.http.HttpClient`、`jdk.httpserver` 与 `sealed` 类型），极少引入三方依赖（仅依赖 Jackson 及可选的 `sqlite-jdbc` / OpenTelemetry API）。你可以把它轻松嵌入 Spring Boot、Quarkus、Micronaut、Ktor、Vert.x 甚至纯 `main()` 进程，彻底告别依赖冲突。

## 版本矩阵说明（`0.1.0` 与 `v0.2 / main`）

::: info Maven Central 已发布版本与 `main` 分支新特性
**`0.1.0`** 版本的核心与外围模块（`openhusky-ai`、`openhusky-session`、`openhusky-session-sqlite`、`openhusky-core`、`openhusky-mcp`、`openhusky-agui`、`openhusky-skills`、`openhusky-sandbox`、`openhusky-harness`）已发布至 **Maven Central**（GroupId：`dev.openhusky`）。

文档中标注 <VersionBadge /> 的特性（包括 `openhusky-otel`、`promptStructured(...)`、`SessionAccessPolicy`、`AgUiHttpPrincipalResolver` 以及 `AgentRuntime.Builder.eventListener(...)`）目前位于 `main` 分支，并将在即将发布的 **`0.2.0`** 版本中随包发布。
:::

## 下一步

- [快速开始](/zh/guide/getting-started) — 5 分钟引入 `openhusky-core` 并运行你的第一个 `@Tool` 智能体。
- [模型网关 (`openhusky-ai`)](/zh/guide/providers) — 配置 OpenAI、Anthropic、Gemini、DeepSeek、Qwen 或 LiteLLM 网关与自动降级。
- [11 模块全景矩阵](/zh/reference/modules) — 查阅全部模块的 Maven 坐标与核心类型。
