# 框架选型对比

Java 生态已经涌现出多个优秀的 AI 与 Agent 框架。不同的框架在定位、依赖模型和运行时假设上各有侧重。本文基于 OpenHusky `0.7.1` 的真实能力，从架构和生产工程视角给出客观对比，帮助你做出最适合团队的选型。

## 核心能力全景对比

| 维度 | OpenHusky `0.7.1` | Spring AI | LangChain4j | Google ADK for Java | AgentScope Java |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **核心定位** | 零框架可嵌入 Agent 运行时 & Harness | Spring 生态 AI 抽象层与 Starter 集 | 通用 Java LLM 应用开发工具箱 | Google 出品的多 Agent 开发套件（偏 Gemini/Vertex） | 面向多智能体消息协作的 Actor 风格框架 |
| **框架与运行时依赖** | 零框架核心（JDK 17+，JDK 21+ 原生虚拟线程）；无 Reactor/Netty 强绑 | 强绑定 Spring Framework / Spring Boot | 独立库，各扩展引入对应 HTTP/SDK 依赖 | 依赖 RxJava / Vert.x 等异步栈与 Google 生态组件 | 依赖 Project Reactor 响应式栈 |
| **会话与状态模型** | 事件溯源树状会话（Fork / Rewind / Compaction / `StatePatchEntry`） | 线性 `ChatMemory` 窗口 | 线性 `ChatMemory` 窗口 | 线性 `Session` + `State` 键值 | 基于消息历史的 Memory 抽象 |
| **并发与低延迟执行** | 流式提前执行（`eagerToolExecution`）+ 0-RTT 展示工具（`endsTurnOnSuccess`） | 标准请求-响应工具循环 | 标准同步/流式工具循环 | 事件驱动异步循环 | Reactor 响应式管道 |
| **HITL 人工审批** | `BLOCKING` + 无状态跨 Pod `SUSPEND` + 审批参数改写 | 需业务自行封装 | 需业务自行封装 | 支持长时工具确认回调 | 支持钩子与人工介入 |
| **无状态多 Pod 集群** | 原生 JDBC Fencing Lease、控制面、事件流回放（支持自定义 `SqlDialect`） | 无内置多 Pod Agent 运行时协调 | 无内置多 Pod 集群协调 | 依赖外部数据库/Vertex Agent Engine | 需结合外部分布式设施 |
| **安全护栏与治理** | 内核级同步/并行 Tripwire 护栏、流式滑窗输出拦截、`QuotaPolicy` (HTTP 429) | Advisors 链（需自建流式滑窗与配额） | 输入/输出 Guardrails | Callbacks / Plugins 拦截 | Hook 机制 |
| **多 Agent 协作** | 同会话零复述 `Handoff` + `SubagentTool` + 轻量 `openhusky-flow` + A2A | 依赖外部编排或自定义 Chain | AI Services 组合 | 层级 Sub-Agent / Sequential / Parallel / Loop | MsgHub + 多 Agent 对话编排 |
| **开放协议支持** | AG-UI v1.0、双向 MCP（含纯 JDK Server）、A2A、Agent Skills、OTel GenAI | MCP（Client/Server）、OTel | MCP（Client）、部分协议扩展 | A2A、MCP、OTel | MCP、A2A、OTel |
| **离线评测与调试台** | Fail-Closed 轨迹回放 + 故障注入 + 多数投票 LLM Judge + 嵌入式 DevUI | 基础 Evaluator | 基础测试辅助 | ADK Web UI + Eval | Studio 可视化工具 |

## 什么时候优先选 OpenHusky？

- **你需要嵌入式、低侵入的运行时**：团队不希望为了引入 Agent 能力而被迫切换响应式框架（Reactor/RxJava）或引入沉重依赖树；或者核心服务是非 Spring 的自研网关/微服务。
- **高并发 ToC 或多租户 ToB 生产诉求明确**：需要 `Principal` 全链路隔离、`TENANT_ISOLATED` 会话安全、租户级配额限流（HTTP 429）、流式 PII 脱敏与无状态 K8s 多 Pod 部署。
- **重视长会话与人工协同可控性**：需要树状回退（Rewind/Fork）、运行中实时纠偏（Steer）、跨节点挂起式审批（Suspend HITL）以及参数改写审批。
- **需要开箱即用的 CI 回归门禁与本地调试**：希望在无网络、无真实外部副作用的前提下，用轨迹回放、故障注入和 LLM Judge 验证每次 Prompt 或模型升级。

## 什么时候可以考虑其他框架或与 OpenHusky 混用？

- **已经重度使用 Spring AI 的 RAG / VectorStore 生态**：Spring AI 拥有覆盖数十种向量数据库的 `VectorStore` 适配器。OpenHusky 的 `KnowledgeRetriever` SPI 不到 300 行代码，你可以**直接复用 Spring AI 的 `VectorStore` 作为 OpenHusky 的检索后端**，兼得 Spring AI 的向量库生态与 OpenHusky 的运行时能力（见 [产物、记忆与检索](/zh/guide/memory-and-knowledge)）。
- **只需要极简的"单次文本补全 / 摘要"**：如果业务只是做静态表单提取或单轮摘要，不需要多步工具循环、会话树、审批或协议暴露，任何轻量 LLM SDK 或直接调用 `openhusky-ai` 模块即可满足需求。
- **深度绑定单一云平台托管运行时**：如果明确决定将 Agent 运行时完全托管在 Vertex AI Agent Engine，Google ADK 是最直接的配套方案；若希望保持云中立（同时支持 Azure OpenAI、Vertex AI、Anthropic、火山方舟 Ark 与私有网关），OpenHusky 提供更一致的迁移自由度。

## 下一步

- [模型与云网关](/zh/guide/providers) — 查看 OpenHusky 如何统一接入 16+ 种模型与云厂商网关
- [快速开始](/zh/guide/getting-started) — 动手构建你的第一个 OpenHusky Agent
- [模块矩阵与依赖边界](/zh/reference/modules) — 按需裁剪依赖，只引入你真正需要的模块
