# 示例与编程工作台

OpenHusky `0.7.2` 在仓库内内置了可直接运行的端到端示例集（`openhusky-examples`）和全功能编码智能体工作台（`openhusky-harness`）。所有核心示例均提供 **100% 离线确定性演示模式**，无需 API Key 即可在几秒内本地运行验证，也支持随时切换真实 LLM 网关。

## 两大参考应用套件

- **`openhusky-examples`**：包含 7 套聚焦不同生产主题的可运行示例，覆盖 **持久执行与副作用对账（`DurableOrderRefundDemoServer`）**、**Interactive Showcase（`OpenHuskyShowcaseApp`）**、电商导购最小闭环（`EcommerceGuideExample`）、企业多租户运维助手（`EnterpriseAssistantExample`）、多 Agent Handoff 与 Flow 编排（`MultiAgentHandoffAndFlowExample`）、嵌入式 DevUI 与离线评测闭环（`DevUiAndEvalLoopExample`），以及纯 JDK 双向 MCP 联调（`McpBidirectionalExample`）。
- **`openhusky-harness`**：基于 `openhusky-core`、`openhusky-session-sqlite`、`openhusky-agui`、`openhusky-mcp`、`openhusky-skills` 与 `openhusky-sandbox` 拼装的完整纯 JDK 编码 Agent 工作台，集成树状会话、L0–L4 执行沙箱、MCP 客户端（含 OAuth）、Agent Skills 与可视化前端界面。

## 重点推荐：持久订单退款与对账服务（`DurableOrderRefundDemoServer`）

源码位于 `openhusky-examples/src/main/java/dev/openhusky/examples/durable/DurableOrderRefundDemoServer.java`，基于纯 JDK `HttpServer` 完整演示 RFC-028/029 持久执行闭环（默认离线脚本模型驱动；配置 `LITELLM_BASE_URL` 与 `LITELLM_API_KEY` 后自动接入真实模型）：

- **幂等 AG-UI 轮次接口**：`POST /agui/turns`（支持 JSON `202` 异步受理或 `Accept: text/event-stream` 实时流）、`GET /agui/turns/{turnId}`（租户隔离的 `TurnView`）与 `GET /agui/runs/{turnId}/stream`（由 `DurableAgUiStreamBridge` 驱动的 `Last-Event-ID` 可续传 SSE）。
- **跨节点挂起退款审批**：`refund_order` 挂起进入 `SUSPENDED_WAITING_APPROVAL` 并释放线程与租约，通过 `POST /demo/approvals` 完成审批续跑。
- **抗崩溃 `charge_card` 副作用对账**：模拟支付中途抛出 `DurableInfrastructureException`，轮次自动 Fail-Closed 进入 `SUSPENDED_UNKNOWN_EFFECT`，再由具备 `TurnReconciliationPolicy` 权限的运维账号（`X-User: ops-admin`）调用 `POST /demo/reconcile` 完成核销。

完整的交互式演练步骤请参阅 [持久执行端到端示例](/zh/durable/demo)；全部 7 套示例与 Harness 工作台的启动命令及源码导航请查阅实战手册：

- **[示例项目与工作台手册](/zh/manual/examples-and-harness)** — 获取全部示例与 `openhusky-harness` 的启动命令与架构拆解。

## 下一步

- [持久执行端到端示例](/zh/durable/demo) — 运行 `DurableOrderRefundDemoServer`，逐步体验 HITL 挂起审批与未知副作用对账。
- [快速开始](/zh/guide/getting-started) — 5 分钟搭建你自己的流式与持久执行 Agent。
- [端到端场景配方](/zh/manual/recipes) — 直接复用的生产架构代码模板。
