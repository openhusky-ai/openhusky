# 什么是 OpenHusky

OpenHusky 是面向 Java 生态的生产级 **Agent Harness 与可嵌入 Agent 运行时**。它以零框架微内核为核心，提供统一的模型网关、事件溯源树状会话、流式工具执行、安全护栏、多 Pod 无状态集群以及完整的开放协议支持（AG-UI、MCP、A2A、Agent Skills、OTel GenAI）。

无论你是将 AI 导购嵌入高并发电商网关，还是在企业级 Spring Boot 微服务中构建多租户合规智能体，OpenHusky 都能像普通 Java 库一样直接嵌入你的 JVM 进程，无需引入 Reactor、Netty 或独立 Python Sidecar。

## 设计哲学

构建生产级 Agent 时，真正的工程难点从来不只是"调通一次模型"，而在于并发吞吐、长会话可控性、跨节点故障恢复与安全边界。OpenHusky 围绕四个核心原则设计：

- **零框架微内核**：核心模块仅依赖 JDK 17+、Jackson 与 SLF4J。不强绑定 Spring、Project Reactor、Netty 或 JPA，确保任意 Java 应用均可无冲突嵌入；Spring Boot 3.x 自动装配作为可选外层适配器独立维护。
- **Java 17 基线与原生虚拟线程**：编译基线锁定 JDK 17 LTS，所有并发调度统一经过 `HuskyExecutors`。在 JDK 21+ 环境中自动切换为原生虚拟线程（Virtual Threads），同步代码风格即可承载高并发 SSE 流式连接与并行工具调用，同时严格使用 `ReentrantLock` 避免虚拟线程 Pinning。
- **默认安全关闭（Fail-Closed）**：工具权限、多租户会话隔离、挂起审批、跨 Pod 产物与记忆读取、嵌入式 DevUI 及远程端点均遵循默认拒绝原则——未显式授权的操作一律拦截。
- **协议原生与可观测**：原生实现 AG-UI v1.0、双向 MCP（客户端与纯 JDK 服务端）、A2A、Agent Skills、L0–L4 沙箱与 OpenTelemetry GenAI 语义规范，不锁定任何私有协议或单一云厂商。

## 架构分层

OpenHusky 采用严格单向依赖的分层架构，所有模块边界均由 **ArchUnit** 在构建期自动校验：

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
                                         openhusky-bom (统一管理全部发布制品版本)
```

| 层级 | 核心模块 | 职责说明 |
| :--- | :--- | :--- |
| **模型网关层** | `openhusky-ai` | 统一流式 LLM 客户端、云厂商网关（OpenAI / Anthropic / Gemini / Azure / Vertex / Ark 等）、动态 `RequestAuth`、`ModelCatalog` 与故障转移 |
| **会话持久层** | `openhusky-session`、`openhusky-session-sqlite`、`openhusky-session-jdbc` | Append-Only 事件溯源树状会话、分支快照、乐观并发控制与可扩展 `SqlDialect` SPI |
| **运行时内核** | `openhusky-core` | Agent 循环、动态工具与校验、护栏与租户配额、产物/记忆/知识检索、同会话 Handoff、子代理与定时唤醒 |
| **协议适配层** | `openhusky-agui`、`openhusky-mcp`、`openhusky-a2a`、`openhusky-skills`、`openhusky-otel` | 前端 SSE 流式交互、双向 MCP 生态、跨代理协作、渐进式技能注入与 OTel 链路/指标 |
| **集群与沙箱** | `openhusky-cluster-jdbc`、`openhusky-sandbox`、`openhusky-sandbox-instabox` | 无状态多 Pod Fencing Lease、跨节点控制面与事件流回放；L0–L4 代码与命令隔离执行 |
| **工程扩展层** | `openhusky-flow`、`openhusky-eval`、`openhusky-devui` | 轻量确定性编排、离线回放与 LLM Judge 评测门禁、一行启动的嵌入式开发者调试台 |
| **外层集成层** | `openhusky-spring-boot-starter`、`openhusky-harness` | Spring Boot 3.x 多模型/多 Agent 自动装配与开箱即用的 Coding Agent Harness 工作台 |

## 典型适用场景

| 场景 | 关键能力组合 |
| :--- | :--- |
| **高并发电商导购与 ToC Copilot** | `eagerToolExecution(true)` 边流式输出边并发查库 + `endsTurnOnSuccess()` 0-RTT 卡片展示 + AG-UI SSE + 虚拟线程 |
| **企业级多租户 SaaS 助手** | `Principal` + `TENANT_ISOLATED` + 动态 `ToolProvider` + 输入/流式输出护栏 + `QuotaPolicy` (HTTP 429) + Fail-Closed 记忆/知识库 |
| **复杂客服与工单协同** | 同会话零复述 `AgentProfile` Handoff + `ApprovalMode.SUSPEND` 跨 Pod 挂起退款审批 + `openhusky-cluster-jdbc` |
| **确定性流水线与研究工作流** | `openhusky-flow`（顺序/隔离并行/路由/有界循环）+ `PlanToolkit` 实时进度推送 + `openhusky-eval` CI 回归门禁 |
| **编码助手与自动化运维** | `openhusky-sandbox`（L0–L4 沙箱）+ `openhusky-skills` + 双向 MCP（对接 Claude Code / Cursor 或消费外部工具） |

## 下一步

- [快速开始](/zh/guide/getting-started) — 5 分钟引入 `0.7.1` BOM，运行首个流式 Agent 并打开嵌入式 DevUI
- [框架选型对比](/zh/guide/comparison) — 客观对比 OpenHusky 与主流 Java Agent 框架的设计取舍
- [模型与云网关](/zh/guide/providers) — 深入了解统一模型接入、动态鉴权与企业级容错
