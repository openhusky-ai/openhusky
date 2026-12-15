# 什么是 OpenHusky

OpenHusky `0.7.2` 是面向 Java 生态的**零框架 Agent Harness 与可嵌入持久运行时**（Java 17+ 基线，JDK 21+ 自动启用原生虚拟线程），专为高并发 ToC 应用、多租户企业级 SaaS 平台与抗崩溃长周期工作流而设计。

OpenHusky 并不把 Agent 视作松散的 Prompt 串联脚本，而是将其工程化为一个**有状态、事件溯源、默认安全关闭的运行时**：底层由统一的 `AgentLoop` 驱动，可以从单机进程平滑演进至基于纯 JDBC 的抗崩溃多 Pod 集群。

## 三层渐进式架构

所有 OpenHusky 应用都围绕同一套 `AgentRuntime` 与 `@Tool` 代码构建，只需按需叠加治理与持久层能力：

1. **L1 · 统一执行内核（`AgentLoop` + `TurnExecutionHost`）** — 遵循 RFC-029，同一套四阶段推理循环（`PROCESS_INPUT → CALL_MODEL → EXECUTE_TOOLS → ROUTE_AFTER_TOOLS`）同时驱动进程内 `DirectTurnHost`（`AgentSession.prompt()`）与分布式 `DurableTurnHost`（`DurableTurnRuntime.submit()`）。
2. **L2 · 治理与工作台层** — 只追加树状会话、切点安全的上下文压缩、`ArtifactStore`、按需召回的 `MemoryStore`、轻量 `KnowledgeRetriever` + `Citation`、`AgentProfile` 同会话交接、`SubagentTool`、`ScheduleDispatcher`、L0–L4 执行沙箱、默认拒绝 `PermissionPolicy`、输入/流式输出护栏与租户配额 `QuotaPolicy`。
3. **L3 · 持久执行层（`DurableTurnRuntime` & `DurableTurnHost`）** — 遵循 RFC-028/029，提供按会话严格 FIFO 轮次队列、基于 DB 时钟的 Fencing Leases、预写工具日志（`ohv1:` 幂等键）、不确定副作用的 `SUSPENDED_UNKNOWN_EFFECT` 失败关闭对账、零密钥跨 Pod `ApprovalMode.SUSPEND` 审批，以及基于 `Last-Event-ID` 的可续传 SSE 流。

## 核心设计哲学

- **零框架微内核**：核心、会话、协议、沙箱、评测、编排、DevUI 与集群模块仅依赖 JDK、Jackson 与 SLF4J——零 Spring、Project Reactor、Netty、JPA 或 Servlet API。Spring Boot 3.x 作为独立的外层适配器（`openhusky-spring-boot-starter`）按需引入。
- **Java 17+ 基线与 JDK 21+ 原生虚拟线程**：全部并发调度统一经由 `HuskyExecutors` 执行。在 JDK 21+ 环境中自动切换为原生虚拟线程并严格使用 `ReentrantLock`（避免在阻塞 I/O 上产生载体线程 Pinning）；在 JDK 17 环境中平滑回退为命名守护线程池。
- **事件溯源树状会话**：每轮对话、工具调用、状态补丁、模型切换、Profile 交接、压缩检查点与审批授权均以只追加 `SessionEntry` 持久化在树结构中并受乐观并发控制（OCC）保护，原生支持分支（Fork）、回溯（Rewind）与跨 Pod 重放。
- **默认安全关闭（Fail-Closed）**：工具权限（`PermissionPolicy.failClosed()`）、多租户会话隔离（`SessionAccessPolicy.TENANT_ISOLATED`）、工具故障恢复（`ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`）、运维对账（`TurnReconciliationPolicy.denyAll()`）、AG-UI/A2A/DevUI 端点、产物/记忆/RAG 作用域以及离线轨迹回放均遵循默认拒绝原则。
- **协议原生与厂商中立**：原生实现 **AG-UI v1.0**（含可续传 `DurableAgUiStreamBridge`）、**双向 MCP `2025-11-25`（客户端与纯 JDK 服务端）**、**Agent2Agent（A2A）**、**Agent Skills（`agentskills.io`）** 与 **OpenTelemetry GenAI** 链路及指标。

## 架构分层图谱

以下四层单向依赖边界均由 **15 套 ArchUnit 测试**在构建期对全仓库 **21 个 Reactor 模块**（**18 个由 `openhusky-bom` 管理的发布制品**）自动守卫：

```text
                                         ┌── protocols/openhusky-mcp      ◄──┐
core/openhusky-ai ◄── core/openhusky-session ◄── core/openhusky-core ◄── protocols/openhusky-agui  ◄── openhusky-harness
                           ▲          ▲          ▲   ◄── protocols/openhusky-skills ◄──┘
       cluster/openhusky-session-sqlite│          │   ◄── sandbox/openhusky-sandbox ◄──┘
       cluster/openhusky-session-jdbc  │          │               ▲
                                                  │               └── sandbox/openhusky-sandbox-instabox
                                                  │   ◄── protocols/openhusky-otel
                                                  │   ◄── protocols/openhusky-a2a
                                                  │   ◄── extensions/openhusky-eval
                                                  │   ◄── extensions/openhusky-flow
                                                  │   ◄── extensions/openhusky-devui (agui + 可选 eval)
                                                  │   ◄── cluster/openhusky-cluster-jdbc (可选 agui/a2a)
                                                  │
                                         integrations/openhusky-spring-boot-starter (外层 Spring Boot 3.x 适配器)
                                         openhusky-bom (统一管理全部 18 个发布制品版本)
```

| 层级 | 核心模块 | 职责说明 |
| :--- | :--- | :--- |
| **模型网关层** | `openhusky-ai` | 统一流式 LLM 客户端、云厂商网关（OpenAI Responses/Chat、Anthropic、Gemini、Azure、Vertex AI、火山方舟 Ark、DeepSeek、Qwen、Ollama、LiteLLM）、动态 `RequestAuth`、`DocumentBlock`、`ServerTool`、`ModelCatalog`、`FallbackProvider` 与 `RetryInterceptor`。 |
| **会话持久层** | `openhusky-session`、`openhusky-session-sqlite`、`openhusky-session-jdbc` | Append-Only 事件溯源树状会话、分支/回退快照、`ActiveSessionWindow` 与可扩展 `SqlDialect` SPI。 |
| **内核与持久执行** | `openhusky-core` | 统一 `AgentLoop` + `TurnExecutionHost`、`AgentRuntime`、`DurableTurnRuntime`、动态 `@Tool` 与 `ToolProvider`、及早并行与 0-RTT 工具、`ToolRecoveryPolicy`、护栏与配额、产物/记忆/RAG 引用、同会话 Handoff、`PlanToolkit`、`SubagentTool` 与定时唤醒。 |
| **协议与沙箱层** | `openhusky-agui`、`openhusky-mcp`、`openhusky-a2a`、`openhusky-skills`、`openhusky-otel`、`openhusky-sandbox`、`openhusky-sandbox-instabox` | 可续传前端 SSE（`DurableAgUiStreamBridge`）、双向 MCP、跨代理协作、渐进式技能注入、OTel 链路与指标（`OtelDurableTurnObserver`）以及 L0–L4 执行沙箱。 |
| **扩展与集群层** | `openhusky-flow`、`openhusky-eval`、`openhusky-devui`、`openhusky-cluster-jdbc` | 轻量确定性编排、Fail-Closed 离线回放与 LLM Judge 评测门禁、嵌入式 DevUI，以及纯 JDBC 无状态多 Pod 持久协调（`V1`–`V5` 表结构）。 |
| **外层集成层** | `openhusky-spring-boot-starter`、`openhusky-bom`、`openhusky-harness` | Spring Boot 3.x 自动装配与持久执行集成、统一 BOM、以及开箱即用的 Coding Agent Harness 工作台。 |

## 典型适用场景

| 场景 | 关键能力组合 |
| :--- | :--- |
| **高并发电商导购与 ToC Copilot** | `eagerToolExecution(true)` 边流式输出边并发查库 + `endsTurnOnSuccess()` 0-RTT 卡片展示 + AG-UI SSE + 虚拟线程 |
| **抗崩溃事务型与资金工作流** | `DurableTurnRuntime` + 按会话 FIFO 队列 + 工具 WAL 预写日志 + `SUSPENDED_UNKNOWN_EFFECT` 防重入对账 + 跨 Pod 挂起审批 |
| **企业级多租户 SaaS 助手** | `Principal` + `TENANT_ISOLATED` + 动态 `ToolProvider` + 输入/流式输出护栏 + `QuotaPolicy` (HTTP 429) + Fail-Closed 记忆/知识库与 GDPR 删除 |
| **确定性流水线与可验证交付** | `openhusky-flow`（顺序/隔离并行/路由/有界循环）+ `PlanToolkit` 实时进度推送 + `openhusky-eval` CI 回归门禁 |
| **编码助手与自动化运维** | `openhusky-sandbox`（L0–L4 沙箱）+ `openhusky-skills` + 双向 MCP 服务端/客户端 |

::: tip 正在使用 Spring Boot 3.x？
你无需在纯 JDK 微内核与 Spring 便利性之间二选一。引入 `openhusky-spring-boot-starter` 即可获得完整的 `openhusky.*` YAML 配置绑定、`openhusky.durable.enabled=true` 一键开启持久执行、多 Agent 注册表与 Spring MVC SSE 端点。
:::

## 下一步

- [快速开始](/zh/guide/getting-started) — 5 分钟引入 `0.7.2` BOM 运行首个流式 Agent，并了解如何平滑扩展至 `DurableTurnRuntime`。
- [架构与设计原则](/zh/guide/architecture) — 深入三层渐进式架构、四层模块依赖与部署模式选型指南。
- [持久执行总览](/zh/durable/) — 探索基于纯 JDBC 的抗崩溃持久执行引擎。
- [架构取舍与设计边界](/zh/guide/comparison) — 了解 OpenHusky 核心架构决策背后的工程权衡。
