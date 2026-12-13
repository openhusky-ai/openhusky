# 示例项目与 Harness 工作台

OpenHusky `0.7.2` 在仓库内内置了 **Coding Agent Harness 工作台（`openhusky-harness`）** 以及 **7 套覆盖全栈能力的端到端可运行示例（`openhusky-examples`）**。所有示例默认自带确定性离线演示模式，无需配置任何云端 API Key 即可一键运行体验。

## 快速克隆与编译

```bash
git clone https://github.com/openhusky-ai/openhusky.git
cd openhusky

# 运行全部离线单测与架构守卫（纯 JDK 17+，零外网依赖）
./mvnw -B -ntp test
```

## 1. 全部 7 套端到端示例（`openhusky-examples`）

| 示例 | 入口类 | 演示核心能力（`0.7.2`） | 一键运行命令 |
| :--- | :--- | :--- | :--- |
| **抗崩溃订单退款服务** | `dev.openhusky.examples.durable.DurableOrderRefundDemoServer` | **RFC-028/029 旗舰示例**：纯 JDK HTTP/SSE 持久执行、`POST /agui/turns`、`Last-Event-ID` 断点续传、`ApprovalMode.SUSPEND`、`charge_card` 崩溃 → `SUSPENDED_UNKNOWN_EFFECT` → `TurnReconciliationPolicy` 运维对账（`/demo/reconcile`）与严格会话 FIFO *（详见 [持久执行端到端示例](/zh/durable/demo)）* | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass="dev.openhusky.examples.durable.DurableOrderRefundDemoServer"` |
| **双场景 Interactive Showcase** | `dev.openhusky.examples.showcase.OpenHuskyShowcaseApp` | 单端口纯 JDK 虚拟线程 Web 应用，托管 **HuskyGear 电商导购**（Eager + 0-RTT 卡片 + 购物车 StateDelta + 审批）与 **Enterprise Support Desk**（多租户 + Skills + OTel） | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass="dev.openhusky.examples.showcase.OpenHuskyShowcaseApp"` |
| **电商导购最小闭环** | `dev.openhusky.examples.ecommerce.EcommerceGuideExample` | 百行纯 Java 实现 `PARALLEL_SAFE` 查商品、AG-UI `StateDelta` 购物车同步、Fail-Closed 审批与审计拦截器 | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass="dev.openhusky.examples.ecommerce.EcommerceGuideExample"` |
| **企业多租户运维助手** | `dev.openhusky.examples.enterprise.EnterpriseAssistantExample` | `ToolContextKey`、动态 `ToolProvider`、PII 脱敏 & 关键词掩码护栏、`InMemoryTenantQuotaPolicy`、产物溢出与切片读、长期记忆、带 `Citation` RAG、`PlanToolkit` | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass="dev.openhusky.examples.enterprise.EnterpriseAssistantExample"` |
| **多 Agent Handoff 与 Flow** | `dev.openhusky.examples.multiagent.MultiAgentHandoffAndFlowExample` | Part 1：`triage → billing` 同会话零复述交接（`ProfileChangeEntry`）；Part 2：`Flows.sequential` + 隔离 `parallel` + `route` + 有界 `loop` + `FlowObserver` | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass="dev.openhusky.examples.multiagent.MultiAgentHandoffAndFlowExample"` |
| **嵌入式 DevUI 与评测闭环** | `dev.openhusky.examples.evaldevui.DevUiAndEvalLoopExample` | 启动 `OpenHuskyDevUi` → 检视瀑布流与 State Diff → 导出 `EvalSet` → `EvalSetRunner` + 3 票 LLM Judge → `EvalSetDiff` + 离线 HTML 对比报告 | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass="dev.openhusky.examples.evaldevui.DevUiAndEvalLoopExample"` |
| **纯 JDK 双向 MCP 联调** | `dev.openhusky.examples.mcp.McpBidirectionalExample` | 服务端：无状态纯 JDK `McpServer` + `McpHttpServer`（`@Tool`、`agentTool`、静态/模板 Resources、Prompts）；客户端：`McpToolkit`、进度流、`McpResourceToolkit`、`McpPromptMapper` | `./mvnw -pl openhusky-examples exec:java -Dexec.mainClass="dev.openhusky.examples.mcp.McpBidirectionalExample"` |

### 运行 `DurableOrderRefundDemoServer` 持久执行示例

默认在 `http://127.0.0.1:18090` 以离线确定性模型启动（若配置 `LITELLM_BASE_URL` 与 `LITELLM_API_KEY` 则自动接入真实模型），也可直接运行集成测试一键验证四大恢复场景：

```bash
./mvnw -B -ntp -pl openhusky-examples -Dtest=DurableOrderRefundDemoServerTest test
```

完整 `curl` 演练步骤请参阅 [持久执行端到端示例](/zh/durable/demo)。

::: tip 切换真实模型体验 Showcase
启动 `OpenHuskyShowcaseApp` 时，默认使用确定性脚本模型实现零成本体验；若环境变量中设置了 `OPENAI_API_KEY`、`ANTHROPIC_API_KEY`、`GOOGLE_AI_STUDIO_API_KEY` 或 `DEEPSEEK_API_KEY`，即可在界面右上角直接切换为真实云端模型实时对话。
:::

## 2. Coding Agent Harness 工作台（`openhusky-harness`）

`openhusky-harness` 是 OpenHusky 顶层组合模块，演示如何把 `openhusky-core`、`openhusky-agui`、`openhusky-mcp`、`openhusky-skills`、`openhusky-sandbox` 与 `openhusky-session-sqlite` 组装为完整的本地/团队级编码智能体工作台（零 Spring / 零 Node 后端依赖）：

- **多 Provider 与多 Profile 切换**：内置模型探测与配置热管理，支持离线 Demo 模式与多家云端模型即时切换。
- **L0–L4 沙箱执行与权限档位**：支持按模式切换只读/审批/自动执行权限档位，安全读写仓库与运行命令。
- **MCP 客户端与 OAuth 2.1**：图形化管理外部 MCP Server（Stdio / Streamable HTTP），内置 OAuth 回调与 Token 刷新流程。
- **树状会话与可视化前端**：支持对话分支 Fork / Rewind、实时 Steer / Abort 与内置技能包管理。

### 启动 Coding Harness

```bash
./mvnw -pl openhusky-harness exec:java -Dexec.mainClass="dev.openhusky.harness.HarnessMain"
```

启动后按控制台输出的地址打开浏览器（默认仅绑定本机回环地址）即可体验完整工作台。

## 下一步

- [持久执行端到端示例](/zh/durable/demo) — 逐步演练 `DurableOrderRefundDemoServer` 的审批与未知副作用对账
- [模块矩阵与依赖边界](/zh/reference/modules) — 了解全部 21 个 Reactor 模块如何按依赖边界协同工作
- [端到端场景配方](/zh/manual/recipes) — 将上述示例中的架构模式直接复用到你的业务项目
