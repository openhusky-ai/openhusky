# 示例与工作台概览

OpenHusky 仓库内置了可直接运行的端到端示例集（`openhusky-examples`）和全功能编码智能体工作台（`openhusky-harness`）。所有核心示例均提供 100% 离线确定性演示模式，无需 API Key 即可在几秒内本地运行验证。

## 两个开箱即用的参考应用

- **Interactive Showcase（`OpenHuskyShowcaseApp`）**：单端口纯 JDK 虚拟线程 Web 应用，同时托管 **HuskyGear 电商导购 Copilot**（流式提前执行 + 0-RTT 商品卡片 + 购物车状态同步 + 订单审批）与 **Enterprise Support Desk**（多租户工单客服 + Skills + OTel 实时观测）。
- **Coding Agent Harness（`openhusky-harness`）**：基于 OpenHusky 全部核心与协议模块拼装的完整编码 Agent 工作台，集成树状会话、L0–L4 沙箱、MCP 客户端（含 OAuth）、Agent Skills 与可视化前端界面。

## 6 套端到端代码参考示例

`openhusky-examples` 模块包含 6 套聚焦不同生产主题的可运行示例：

1. **交互式双场景 Showcase**（`OpenHuskyShowcaseApp`）— 电商导购与企业多租户客服 Web 演示。
2. **电商导购最小闭环**（`EcommerceGuideExample`）— 百行纯 Java 实现并行查库、`StateDelta` 购物车与 HITL 审批。
3. **企业多租户运维助手**（`EnterpriseAssistantExample`）— `ToolContextKey`、动态 `ToolProvider`、PII/关键词护栏、租户配额、产物溢出、长期记忆、带引用 RAG 与 `PlanToolkit`。
4. **多 Agent Handoff 与 Flow 编排**（`MultiAgentHandoffAndFlowExample`）— 同会话 `triage → billing` 零复述交接 + 并行分析/路由/评审循环 Flow。
5. **嵌入式 DevUI 与持续评测闭环**（`DevUiAndEvalLoopExample`）— 启动 DevUI → 实时检视 → 导出 `EvalSet` → 3 票 LLM Judge → HTML A/B Diff 报告。
6. **纯 JDK 双向 MCP 集成**（`McpBidirectionalExample`）— 无状态纯 JDK MCP Server（暴露 `@Tool`、`agentTool`、Resources、Prompts）与 MCP Client 端到端联调。

## 下一步

详细的运行命令、目录结构与各示例内部架构拆解，请前往实战手册专章：

- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 获取全部 6 套示例与 Harness 工作台的启动命令与源码导航
- [端到端场景配方](/zh/manual/recipes) — 直接复用的生产架构代码模板
