# 架构取舍与设计边界

OpenHusky `0.7.2` 的定位是**可嵌入的 Agent 运行时与持久执行 Harness**，而非薄弱的提示词串联库或强绑定的应用框架。每一条模块边界与默认策略背后，都对应着面向长生命周期、多租户与抗崩溃 Java 生产服务的明确工程取舍。

::: info 本文定位
OpenHusky 并不试图把所有数据库驱动或应用容器打包进内核，而是在"运行时内核职责"与"可插拔 SPI 边界"之间划出清晰界线。本文阐述这些架构决策背后的取舍逻辑。
:::

## 1. 零框架微内核 vs. 重型容器绑定

- **决策**：`openhusky-core`、`openhusky-ai`、`openhusky-session`、全部协议模块、`openhusky-flow`、`openhusky-eval`、`openhusky-devui` 与 `openhusky-cluster-jdbc` 仅依赖 **Java 17+**、**Jackson** 与 **SLF4J**——完全不依赖 Spring、Project Reactor、Netty、JPA/Hibernate 或 Servlet API；Spring Boot 3.x 自动装配严格隔离在外层 `openhusky-spring-boot-starter` 中。
- **原因**：企业级 Java 服务形态多样，既有独立后台 Worker、CLI 工具，也有非 Spring 微服务与 Spring Boot 应用。零框架内核能彻底避免依赖冲突、保持极快启动速度，也不强迫团队为了流式调用 LLM 而切换响应式编程模型。
- **取舍**：在不使用 `openhusky-spring-boot-starter` 的场景下，开发者需要通过流畅的 Java Builder 显式装配 `AgentRuntime` 与 `DurableTurnRuntime`，而非依赖类路径自动扫描。

## 2. Java 17+ 与原生虚拟线程（`HuskyExecutors`）vs. 响应式回调链

- **决策**：编译基线锁定 **Java 17 LTS**，所有并发调度统一经过 `HuskyExecutors`（在 **JDK 21+** 下自动启用原生虚拟线程），且严禁在阻塞 I/O 期间持有 `synchronized` 锁，全面采用 `ReentrantLock`。
- **原因**：Agent 运行时天然包含长连接 SSE 流、并行工具调用、数据库租约心跳与人工审批等待。基于虚拟线程的同步直觉代码兼顾高并发吞吐与清晰可读的堆栈追踪，同时不切断 JDK 17 存量系统的兼容路径。
- **取舍**：仍运行在 JDK 17 上的服务会回退为命名守护线程池，升级至 JDK 21+ 后无需改代码即可自动获得原生虚拟线程收益。

## 3. 轻量 `KnowledgeRetriever` SPI vs. 内置海量向量库驱动

- **决策**：OpenHusky 的全部 RAG 契约（`KnowledgeRetriever`、`KnowledgeRequest`、`KnowledgeChunk`、`KnowledgeToolkit`、`Citation`）控制在 300 行纯 Java 代码以内，不内置文档 ETL 解析器、Embedding SDK 或几十种向量数据库客户端。
- **原因**：生产团队通常已选定 PostgreSQL `pgvector`、Elasticsearch、OpenSearch 或内部混合检索微服务。在运行时内核捆绑大量存储驱动只会带来沉重的传递依赖与版本冲突。
- **取舍**：接入检索后端时需要编写约 15 行的 `KnowledgeRetriever` 适配代码（参见 [产物、记忆与知识检索](/zh/guide/memory-and-knowledge)），换取零依赖包袱与显式租户隔离控制。

## 4. 纯 JDBC 集群 + SPI vs. 强依赖外部消息中间件

- **决策**：`openhusky-cluster-jdbc` 直接基于 PostgreSQL、MySQL 或 H2 实现分布式会话租约、按会话严格 FIFO 轮次队列、两阶段控制面（`steer`/`abort`/`inject`）、工具 WAL 日志、跨 Pod 挂起审批与 `Last-Event-ID` 可续传事件流——**无需额外部署** Redis、Kafka 或独立工作流服务器；同时 `openhusky-core` 零 `java.sql.*` 依赖，所有持久边界均以纯 Java SPI 暴露。
- **原因**：绝大多数 Java 生产服务本身就依赖 ACID 关系型数据库。借助数据库服务器时钟的 Fencing 机制（`CURRENT_TIMESTAMP` / `UTC_TIMESTAMP(6)`）可以消灭额外中间件带来的脑裂风险与运维成本。
- **取舍**：若业务吞吐超出单套关系型集群上限，需自行实现纯 Java SPI（`TurnStore`、`ToolExecutionJournal`、`SessionLeaseManager`、`RunControlPlane`、`EventStreamLog`），或通过 `DurableExecutionBridge` 将单轮执行嵌入现有分布式调度系统。

## 5. 统一 `AgentLoop` vs. 进程内与持久双引擎

- **决策**：`AgentSession.prompt()`（`DirectTurnHost`）与 `DurableTurnRuntime.submit()`（`DurableTurnHost`）运行完全同一套 `AgentLoop.runTurn(TurnFrame, Phase, TurnExecutionHost)` 状态机（RFC-029）。
- **原因**：一旦为交互式对话和异步持久任务维护两套独立的推理循环，安全护栏、租户配额、同会话交接、上下文压缩和事件顺序很快就会出现难以察觉的行为漂移。
- **取舍**：依赖单机内存投机状态的特性（v1 中的 `EagerToolDispatcher` 与 `promptStructured()`）在 `DurableTurnHost` 中显式关闭，以换取每个步骤边界在跨 Pod 崩溃恢复时的绝对确定性。

## 6. Fail-Closed 副作用对账 vs. 盲目自动重试

- **决策**：当工作节点在执行非 `readOnly` 写工具期间发生崩溃（`kill -9`）或网络超时，默认的 `ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION` 会将轮次停在 `SUSPENDED_UNKNOWN_EFFECT`，既不盲目重试，也不将错误抛回给模型让其换个参数重调。
- **原因**：一旦请求已离开 JVM，运行时与模型都无法判断远端支付、退款或外部变更究竟是否已经落库。盲目重试或交由模型重新发起调用极易造成重复扣款或脏数据。
- **取舍**：具备真实外部副作用的工具在遇到进程意外终止时，需要通过授权运维工作流（`TurnReconciliationPolicy` + `reconcileUnknownEffect(...)`）完成核销；只有下游严格幂等或可安全容错的工具才会显式配置 `AUTO_RETRY` 或 `FAIL_TO_MODEL`。

## 设计边界总览

| 维度 | OpenHusky 优先保障 | 明确边界 / 非目标 |
| --- | --- | --- |
| **运行时耦合度** | 可嵌入、ArchUnit 守卫的微内核 + 可选 Spring Boot 3.x Starter | 接管宿主 JVM 的 Web 容器或依赖注入容器 |
| **RAG 与数据接入** | 强制租户隔离的 `KnowledgeRetriever` SPI + 结构化 `Citation` | 内置文档解析器或绑定几十种向量数据库客户端 |
| **分布式持久能力** | 纯 JDBC ACID 协调（`V1`–`V5`）+ 纯 Java SPI | 强制要求部署外部消息中间件或独立编排集群 |
| **写工具崩溃安全** | 零重复副作用（`ohv1:` 幂等键 + `SUSPENDED_UNKNOWN_EFFECT`） | 在 `kill -9` 后对结果未知的写操作静默重试 |
| **安全默认项** | 默认拒绝权限、租户隔离与默认全拒的运维对账策略（`denyAll()`） | 隐式放行工具执行或依赖易泄漏的 `ThreadLocal` 身份 |

## 下一步

- [架构与设计原则](/zh/guide/architecture) — 深入三层渐进式架构与 21 模块 ArchUnit 依赖图谱。
- [持久执行总览](/zh/durable/) — 了解 `DurableTurnRuntime` 与 `DurableTurnHost` 如何基于纯 JDBC 实现抗崩溃运行。
- [产物、记忆与知识检索](/zh/guide/memory-and-knowledge) — 15 行代码实现多租户隔离的 `KnowledgeRetriever`。
