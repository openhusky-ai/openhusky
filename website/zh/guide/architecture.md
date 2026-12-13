# 架构与设计原则

OpenHusky `0.7.2` 采用基于 **Java 17+（JDK 21+ 自动启用原生虚拟线程）的零框架微内核**设计，围绕**三层渐进式架构**与**四层严格单向模块边界**构建，全仓库共 21 个 Reactor 模块（18 个发布制品），并由 15 套 ArchUnit 架构守卫测试在构建期自动校验。

::: info 核心理念（RFC-028 & RFC-029）
从本地单机对话演进到抗崩溃的多 Pod 分布式集群，你**无需重写**任何智能体定义、`@Tool` 工具、安全护栏或权限策略。统一的 `AgentLoop` 同时驱动进程内直连与持久执行两种运行时。
:::

## 三层渐进式架构

OpenHusky 将**推理循环机制**、**生产治理能力**与**抗崩溃持久执行**拆分为三层可渐进开启的架构：

```text
┌──────────────────────────────────────────────────────────────────────────────┐
│  L3 · 持久执行层（DurableTurnRuntime & DurableTurnHost）                     │
│  按会话严格 FIFO 轮次队列 · DB 时钟 Fencing Leases · 工具 WAL 与记忆化         │
│  不确定副作用 Fail-Closed 对账 · 跨 Pod SUSPEND HITL ·                       │
│  Last-Event-ID 可续传 SSE（DurableAgUiStreamBridge）                        │
├──────────────────────────────────────────────────────────────────────────────┤
│  L2 · 治理与工作台层（openhusky-core + protocols + extensions）              │
│  只追加树状会话 · StructuredCompactor · 产物 / 记忆 / RAG 引用               │
│  Fail-Closed 权限策略 · 输入/流式输出护栏 · 租户配额（QuotaPolicy）          │
│  AgentProfile 同会话交接 · SubagentTool · ScheduleDispatcher · L0-L4 沙箱    │
├──────────────────────────────────────────────────────────────────────────────┤
│  L1 · 统一执行内核（AgentLoop + TurnExecutionHost）                          │
│  共享四阶段推理循环（INPUT -> MODEL -> BATCH -> POST_BATCH）                 │
│  DirectTurnHost（进程内直连）与 DurableTurnHost（检查点持久执行）            │
│  多协议流式网关（LlmClient）· 及早并行与 0-RTT @Tool 执行                    │
└──────────────────────────────────────────────────────────────────────────────┘
```

### L1 · 统一执行内核（`AgentLoop` + `TurnExecutionHost`）

遵循 RFC-029 设计，OpenHusky 彻底规避了"交互式引擎与异步持久引擎各自维护两套循环导致语义漂移"的陷阱。无论是 `AgentSession.prompt()` 还是 `DurableTurnRuntime.submit()`，底层都运行完全相同的 `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)` 状态机（涵盖 `INPUT`、`MODEL`、`BATCH`、`POST_BATCH` 四个阶段）：

| Host 实现 | 适用模式 | 边界行为 |
| --- | --- | --- |
| **`DirectTurnHost`** | 进程内 `AgentSession.prompt()` / `promptStructured()` | 直接在调用方虚拟线程上执行，零额外持久库往返；完整支持 `EagerToolDispatcher`、`ParallelGuardrailGate` 与 `StructuredOutputTask<T>`。 |
| **`DurableTurnHost`** | 分布式 `DurableTurnRuntime` 工作节点 | 校验分支血缘一致性，在阶段边界同步提交 `ContinuationCheckpoint`，强制执行预写 `ToolExecutionJournal`，并在 v1 中显式关闭投机及早执行与结构化直出快路径。 |

### L2 · 治理与工作台层

围绕 `AgentLoop` 展开的 Harness 治理能力在直连模式与持久模式下保持完全一致的执行顺序与语义：

- **事件溯源树状会话**：每条消息、`StatePatchEntry`、`CompactionEntry`、`ModelChangeEntry`、`ProfileChangeEntry` 与 `PendingApprovalEntry` 均以只追加方式写入 `SessionStore` 树结构，并受乐观并发控制（OCC）保护。
- **Fail-Closed 安全与租户配额**：默认拒绝的 `PermissionPolicy.failClosed()`、`SessionAccessPolicy.TENANT_ISOLATED`、输入护栏（`BLOCKING` 与 `PARALLEL_TRIPWIRE`）、流式输出护栏（`RegexPiiGuardrail`、`KeywordBlocklistGuardrail`）以及跨 Run 租户配额 `QuotaPolicy`（自动映射 HTTP `429`）。
- **上下文、状态与多 Agent 原语**：切点安全的 `StructuredCompactor`、`ArtifactStore`、按需召回的 `MemoryStore`、轻量 `KnowledgeRetriever` + `Citation`、同会话 `AgentProfile` 交接、`SubagentTool`、`PlanToolkit` 与持久化 `ScheduleDispatcher`。

### L3 · 持久执行层（`DurableTurnRuntime` & `DurableTurnHost`）

通过 `openhusky-cluster-jdbc` 或自定义 SPI 开启 L3 持久执行后，`AgentRuntime` 会被平滑托管至 `DurableTurnRuntime`：

- **权威 DB 时钟 Fencing Leases**：`SessionLeaseManager` 基于数据库服务端时钟（`CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)`）原子递增 `fencing_token`，从存储层直接拦截旧节点或脑裂节点的过期写入。
- **预写工具日志（WAL）与 Fail-Closed 对账**：所有非 `readOnly` 写工具默认采用 `ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`。调度执行前，`ToolInvocationRunner` 会先写入携带步级唯一 69 字符 `ToolContext.idempotencyKey()`（`ohv1:<sha256>`）的 `DISPATCHED` 日志；若节点在写操作中途崩溃，轮次会自动挂起为 `SUSPENDED_UNKNOWN_EFFECT`，直至具备 `TurnReconciliationPolicy`（默认 `denyAll()`）权限的运维人员核销确认。
- **零密钥跨 Pod HITL 与可续传 SSE**：`ApprovalMode.SUSPEND` 在等待审批期间释放虚拟线程与租约且不在数据库保存任何 LLM 密钥；`DurableAgUiStreamBridge` 与 `EventStreamLog` 支持跨 Pod 的 `Last-Event-ID` 断点续传。

## 四层模块化微内核与 ArchUnit 边界

OpenHusky 将 **21 个 Reactor 模块**（其中 **18 个发布制品**由 `openhusky-bom` 统一管理）划分为四个严格无环的依赖层级，并由 **15 套 ArchUnit 测试**在构建期强制守卫：

```text
                                         ┌── protocols/openhusky-mcp       ◄──┐
core/openhusky-ai ◄── core/openhusky-session ◄── core/openhusky-core ◄── protocols/openhusky-agui   ◄── openhusky-harness
                           ▲          ▲          ▲    ◄── protocols/openhusky-skills ◄──┘
       cluster/openhusky-session-sqlite│          │    ◄── sandbox/openhusky-sandbox  ◄──┘
       cluster/openhusky-session-jdbc  │          │                ▲
                                                  │                └── sandbox/openhusky-sandbox-instabox
                                                  │    ◄── protocols/openhusky-otel
                                                  │    ◄── protocols/openhusky-a2a
                                                  │    ◄── extensions/openhusky-eval
                                                  │    ◄── extensions/openhusky-flow
                                                  │    ◄── extensions/openhusky-devui (agui + 可选 eval)
                                                  │    ◄── cluster/openhusky-cluster-jdbc (可选 agui/a2a)
                                                  │
                                         openhusky-examples
                                         integrations/openhusky-spring-boot-starter (外层 Spring Boot 3.x 适配器)
                                         openhusky-bom (统一管理全部 18 个发布制品)
```

| 层级 | 包含模块 | 严格架构约束 |
| --- | --- | --- |
| **1. 核心微内核** | `openhusky-ai`、`openhusky-session`、`openhusky-core` | 零 Spring、Reactor、Netty、JPA、Servlet API 与 `java.sql.*`。`ai` 不得依赖 `session`/`core`；`session` 不得依赖 `core`。 |
| **2. 协议与沙箱平面** | `openhusky-agui`、`openhusky-mcp`、`openhusky-a2a`、`openhusky-skills`、`openhusky-otel`、`openhusky-sandbox`、`openhusky-sandbox-instabox` | 仅依赖 `openhusky-core`（`instabox` 额外依赖 `sandbox`）。同级协议零相互耦合，独立 HTTP 仅使用 JDK 内置 `HttpServer`，`skills` 禁用 SnakeYAML 与进程执行，`sandbox` 禁用 `docker-java`/`zt-exec`。 |
| **3. 持久层、集群与工程扩展** | `openhusky-session-sqlite`、`openhusky-session-jdbc`、`openhusky-cluster-jdbc`、`openhusky-flow`、`openhusky-eval`、`openhusky-devui` | `java.sql.*` 严格隔离在 `session-sqlite`、`session-jdbc` 与 `cluster-jdbc` 中；`flow`/`eval`/`devui` 保持 100% 纯 JDK 无框架（`devui` 仅通过 `<optional>true</optional>` 桥接 `eval`）。 |
| **4. 外层适配与工作台** | `openhusky-spring-boot-starter`、`openhusky-harness`、`openhusky-examples`、`openhusky-bom` | Spring Boot 3.x 自动装配与 Spring MVC 控制器严格收敛在 `openhusky-spring-boot-starter`，对内层零反向污染。 |

## 核心架构不变量

1. **Java 17+ 基线与 JDK 21+ 自动原生虚拟线程（`HuskyExecutors`）**：编译目标锁定 Java 17 LTS（`<maven.compiler.release>17</maven.compiler.release>`）。所有并发执行统一经由 `HuskyExecutors` 调度：在 JDK 21+ 下自动启用原生虚拟线程，在 JDK 17 下平滑回退至命名的守护线程。
2. **虚拟线程安全的锁策略（`ReentrantLock`）**：禁止在阻塞网络、子进程、数据库或文件 I/O 期间持有 `synchronized` 锁，全面采用 `ReentrantLock` 避免载体线程 Pinning。
3. **只追加事件溯源与可空状态补丁**：会话条目、工具日志、审批记录与对账审计均为只追加或 CAS 状态机；`StatePatchEntry` 与 `ToolResult.stateDelta` 保留显式 `null` 键值以表达字段删除语义。
4. **全链路 Fail-Closed**：工具权限（`PermissionPolicy.failClosed()`）、多租户隔离（`SessionAccessPolicy.TENANT_ISOLATED`）、工具故障恢复（`ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`）、运维对账（`TurnReconciliationPolicy.denyAll()`）、产物作用域（`allowTenantScope = false`）以及本地 DevUI（默认绑定 `127.0.0.1`）均遵循默认拒绝原则。
5. **纯 JDBC 集群 + 纯 Java SPI 可扩展性**：`openhusky-cluster-jdbc` 开箱即用提供 PostgreSQL、MySQL 与 H2 的 `V1`–`V5` 官方 SQL 迁移脚本及 `SqlDialect` `ServiceLoader` SPI；同时 `openhusky-core` 零 `java.sql.*` 依赖，允许通过纯 Java SPI 替换任意存储后端。

## 部署模式选型指南

根据延迟预算、持久化要求与容错等级选择合适的运行形态：

| 评估维度 | 进程内直连（`InMemory` / `Jsonl`） | 单节点嵌入式（`openhusky-session-sqlite`） | 多 Pod 持久执行（`openhusky-cluster-jdbc` + `DurableTurnRuntime`） |
| --- | --- | --- | --- |
| **典型场景** | 低延迟对话 API、单元测试、短生命周期脚本 | 桌面端应用、本地 CLI、Coding Harness、单机工具 | 多副本 K8s 企业 SaaS、支付/退款变更、长时挂起审批工作流 |
| **外部存储要求** | 无（内存或本地 `.jsonl` 文件） | 单个本地 SQLite 文件（WAL + FTS5） | 共享 PostgreSQL 13+、MySQL 8+ 或 H2（`V1`–`V5` 表结构） |
| **延迟优化特性** | 完整支持 `eagerToolExecution(true)` 与 `promptStructured()` | 支持直连优化特性 + 本地树状持久化 | 同步检查点与工具 WAL（v1 禁用及早工具执行） |
| **节点崩溃（`kill -9`）** | 运行中轮次终止 | 历史会话保留；需调用方重试当前轮次 | 健康节点抢占租约并递增 `fencing_token`，自动断点续跑或安全挂起 |
| **写工具中途崩溃** | 外部结果未知 | 外部结果未知 | **Fail-Closed**（进入 `SUSPENDED_UNKNOWN_EFFECT`）+ 审计级对账恢复 |
| **HITL 审批等待** | `BLOCKING`（线程挂起）或单机 `SUSPEND` | 本地持久化 `SUSPEND` | 跨 Pod 无状态 `SUSPEND`，零线程/租约占用、零密钥落库 |
| **延伸阅读** | [快速开始](/zh/guide/getting-started) | [模块与 BOM 矩阵](/zh/reference/modules) | [持久执行总览](/zh/durable/) |

## 下一步

- [架构取舍与设计边界](/zh/guide/comparison) — 深入了解 OpenHusky 为何选择零框架微内核、轻量检索 SPI 与纯 JDBC 协调。
- [持久执行总览](/zh/durable/) — 深入 `DurableTurnRuntime`、数据库时钟租约、工具 WAL 与 Fail-Closed 对账机制。
- [模块与 BOM 矩阵](/zh/reference/modules) — 查看全部 21 个 Reactor 模块、Maven 坐标与 ArchUnit 依赖守卫规则。
