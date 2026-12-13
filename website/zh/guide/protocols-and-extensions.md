# 协议与扩展总览

OpenHusky `0.7.2` 将核心运行时（`openhusky-core`）与所有外部协议、持久执行存储、执行沙箱和工程扩展严格解耦。每个模块都遵循零框架约束并由 ArchUnit 自动守卫——你可以按需按模块引入，绝不为用不到的能力支付依赖税。

## 1. 开放协议与可观测性（`protocols/*`）

| 模块 | 解决的问题 | 关键能力 | 深入阅读 |
| :--- | :--- | :--- | :--- |
| **`openhusky-agui`** | 前端实时与断点续传交互 | AG-UI v1.0 SSE、`Last-Event-ID` 断点续传、**`DurableAgUiStreamBridge`**（持久轮次跨 Pod 续传）、HTTP `429` 配额、Handoff / Guardrail / Citation / Plan 事件映射 | [AG-UI 流式协议](/zh/integrations/ag-ui) |
| **`openhusky-mcp`** | 双向工具与上下文生态 | 客户端（多租户上下文、热刷新、Resources/Prompts）+ 纯 JDK 零 Servlet 无状态 MCP Server（暴露 `@Tool` 与 `AgentRuntime`） | [MCP 双向协议](/zh/integrations/mcp) |
| **`openhusky-a2a`** | 跨服务多代理互操作 | AgentCard 发现、JSON-RPC 2.0 + SSE 服务端、`A2aToolkit` 远端代理调用 | [A2A 多代理协作](/zh/integrations/a2a) |
| **`openhusky-skills`** | 渐进式技能包注入 | 遵循 Agent Skills 规范与 `AGENTS.md`、零 SnakeYAML 零进程执行、按需按资源懒加载 | [Agent Skills](/zh/integrations/skills) |
| **`openhusky-otel`** | 标准可观测性 | OpenTelemetry GenAI Spans、动态 `gen_ai.agent.name`、**`OtelDurableTurnObserver`**（持久轮次观测）与 13 项低基数 Metrics | [OTel 链路与指标](/zh/integrations/otel) |

::: tip 开箱即用的持久 SSE 与链路观测
在 `openhusky-spring-boot-starter` 中开启 `openhusky.durable.enabled=true` 后，Starter 会自动装配 `DurableAgUiStreamBridge`（基于 `Last-Event-ID` 跨 Pod 重启续传）与 `OtelDurableTurnObserver`（当类路径存在 `openhusky-otel` 时）。详见 [可续传 SSE 与事件流](/zh/durable/events)。
:::

## 2. 持久化、持久执行集群与沙箱（`cluster/*` & `sandbox/*`）

| 模块 | 解决的问题 | 关键能力 | 深入阅读 |
| :--- | :--- | :--- | :--- |
| **`openhusky-session-sqlite`** | 单机 / 桌面本地树状存储 | 零运维本地 SQLite WAL + FTS5 会话树，服务 CLI、桌面端与 `openhusky-harness` | [模块与 BOM 矩阵](/zh/reference/modules) |
| **`openhusky-session-jdbc` & `openhusky-cluster-jdbc`** | 无状态多 Pod 与持久执行集群 | **`JdbcCluster`** 装配 **`V1`–`V5` Durable Turn Store**（`JdbcTurnStore`、`JdbcToolExecutionJournal`、`JdbcApprovalStore`）、DB 时钟 Fencing Leases、跨 Pod 控制面、事件流回放、定时唤醒、产物与记忆，支持 `SqlDialect` SPI | [多 Pod JDBC 集群](/zh/integrations/cluster) · [多节点部署](/zh/durable/deployment) |
| **`openhusky-sandbox` & `openhusky-sandbox-instabox`** | 安全隔离执行命令与文件操作 | L0 内存 → L1 本机 → L2 OS 隔离 → L3 Docker CLI → L4 远端微虚机（含 InstaBox 适配器） | [L0–L4 执行沙箱](/zh/integrations/sandbox) |

## 3. 编排、调试与评测扩展（`extensions/*`）

| 模块 | 解决的问题 | 关键能力 | 深入阅读 |
| :--- | :--- | :--- | :--- |
| **`openhusky-flow`** | 确定性业务流编排 | 零第三方依赖：`sequential` / 隔离 `parallel` / `route` / 有界 `loop`、`SUSPENDED_WAITING_APPROVAL` 透传与 `FlowObserver` | [轻量编排 Flow](/zh/integrations/flow) |
| **`openhusky-devui`** | 本地可视化调试与排障 | 一行启动 `OpenHuskyDevUi.serve(runtime, 8089)`、零 OTel 瀑布流、State Diff、HITL 审批与一键导出 `EvalSet` | [嵌入式 DevUI](/zh/integrations/devui) |
| **`openhusky-eval`** | 离线回放、混沌测试与 CI 评测 | Fail-Closed 轨迹回放、`FaultInjector`、3 票 `LlmJudgeGrader`、声明式 `EvalSet` 与单文件 HTML A/B Diff | [离线回放与评测](/zh/integrations/eval) |

## 按需组合建议

- **最小嵌入式 Agent**：仅引入 `openhusky-core`。
- **前后端流式对话服务**：`openhusky-core` + `openhusky-agui`（或 `openhusky-spring-boot-starter`）+ `openhusky-devui`（开发环境）。
- **抗崩溃多 Pod 持久集群**：追加 `openhusky-cluster-jdbc`（`V1`–`V5` 数据库表结构）+ `openhusky-otel` + 对应 PostgreSQL/MySQL JDBC 驱动。
- **CI 持续评测门禁**：在 `test` scope 引入 `openhusky-eval`。

## 下一步

- [AG-UI 流式协议](/zh/integrations/ag-ui) — 了解前端 SSE 流式输出、`STATE_DELTA` 同步与 HITL 审批。
- [可续传 SSE 与事件流](/zh/durable/events) — 深入 `DurableAgUiStreamBridge` 如何实现跨 Pod `Last-Event-ID` 断点续传。
- [Spring Boot 集成手册](/zh/manual/spring-boot-integration) — 通过 `openhusky-spring-boot-starter` 一键装配协议、持久执行与扩展能力。
- [模块与 BOM 矩阵](/zh/reference/modules) — 查看全部 21 个 Reactor 模块、18 个发布制品与 ArchUnit 依赖规则。
