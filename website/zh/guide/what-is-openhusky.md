# 什么是 OpenHusky？

**OpenHusky** 是面向 **Java 17+** 的持久化、可嵌入 **AI Agent 运行时基座**（在 **JDK 21+** 上自动启用原生虚拟线程）。

OpenHusky 不绑定单一垂直场景，也不强制捆绑特定 Web 或响应式框架，而是提供构建生产级 AI Agent（企业客服、导购助手、研发工作台、运维诊断、数据分析与业务流程自动化）所需的底层运行时原语，支持以低侵入方式嵌入任意现有 JVM 服务。

## 核心架构原则：运行时内核与执行面解耦

传统 Agent 框架常将模型调用、提示词工程、会话持久化以及本地文件或命令执行耦合在单一执行链中。OpenHusky 采用严格分层的微内核架构，并通过 ArchUnit 自动化测试守护全部模块间的依赖方向：

- **Agent 运行时微内核（`openhusky-core`）**：兼容 JDK 17+ 且在 JDK 21+ 自动启用虚拟线程的纯执行内核，负责 `AgentLoop` 推理步与工具调度循环、运行中实时纠偏（Steering）与后续指令队列（Follow-Up）、同步拦截器责任链、默认拒绝（Fail-Closed）权限控制与人工审批（HITL）、切点安全上下文压缩、强类型结构化输出以及有界子 Agent 委派（`SubagentTool`）。微内核本身不包含任何硬编码的本地 I/O 或业务假设。
- **基础能力底座（`openhusky-ai`、`openhusky-session`、`openhusky-session-sqlite`）**：覆盖 4 种原生线协议的统一流式模型网关，以及只追加、事件溯源会话树 `SessionStore` SPI（内置内存、`JsonlSessionStore` 与 SQLite WAL + FTS5 实现，并可接入任意关系型数据库）。
- **可插拔协议与沙箱执行层**：按业务边界按需引入独立适配器模块：
  - `openhusky-agui`：AG-UI v1.0 标准 SSE 流式协议、RFC 6902 `STATE_DELTA` 状态增量与 HTTP 审批协调器
  - `openhusky-mcp`：外部 MCP（`2025-11-25`）客户端（Stdio 与 Streamable HTTP，支持 OAuth 2.1 PKCE）
  - `openhusky-skills`：符合 [`agentskills.io`](https://agentskills.io) 规范的渐进式 `SKILL.md` 与层级化 `AGENTS.md` 指令加载
  - `openhusky-sandbox`：沙箱执行层（L0 内存工作区至 L3 Docker 容器隔离与 `SandboxToolkit` 6 项原语）
  - `openhusky-otel`：OpenTelemetry GenAI 语义规范分布式链路追踪
  - `openhusky-spring-boot-starter` <VersionBadge /> 与 `openhusky-bom` <VersionBadge />：超薄 Spring Boot 3.4+ 自动装配与版本清单管理

## 模块分层与 ArchUnit 边界不变量

```text
                                ┌──  openhusky-mcp       ◄──┐
openhusky-ai  ◄──  openhusky-session  ◄──  openhusky-core  ◄──  openhusky-agui   ◄──  openhusky-harness
                    ▲                  ▲       ◄──  openhusky-skills ◄──┘
         openhusky-session-sqlite    openhusky-examples◄──  openhusky-sandbox◄──┘
                                       ▲
                              openhusky-spring-boot-starter  (外围 Spring Boot 3.x 适配层)
                              openhusky-bom                  (统一管理全部已发布模块版本)
```

架构守护规则由以下核心不变量强制约束：

1. **核心与协议模块零框架依赖**：`openhusky-ai`、`openhusky-session`、`openhusky-session-sqlite`、`openhusky-core`、`openhusky-otel`、`openhusky-mcp`、`openhusky-agui`、`openhusky-skills`、`openhusky-sandbox` 与 `openhusky-harness` 严禁依赖 Spring、`reactor.*`、`io.netty.*`、LangGraph4j 或 `TransmittableThreadLocal`。
2. **核心层零 JDBC 依赖**：`openhusky-session-sqlite` 之外的所有核心及协议模块严禁导入 `java.sql.*`、`javax.sql.*` 或 `org.sqlite.*`。
3. **零 Servlet API 依赖**：`openhusky-agui` 与 `openhusky-harness` 的独立 HTTP 宿主仅使用标准 JDK 内置 `com.sun.net.httpserver`，不依赖 `jakarta.servlet.*`；Spring MVC 桥接严格隔离在 `openhusky-spring-boot-starter` 中。
4. **领域知识与执行隔离**：`openhusky-skills` 严禁依赖 `org.yaml.snakeyaml.*`、`ProcessBuilder` 或 `Runtime.exec`；进程执行职责严格归属 `openhusky-sandbox`。
5. **原生 JDK 容器调度**：`openhusky-sandbox` 仅使用标准 JDK `ProcessBuilder` 与 `docker` CLI，不引入 `docker-java` 或 `zt-exec` 等重型 SDK。

## 三轨正交运行时模型

`openhusky-core` 将每个会话的运行时生命周期拆分为三条正交轨道：

1. **控制轨（`AgentSession`）**：提供基于 `SessionExecutionCoordinator` 的单会话活跃租约互斥、联动 `AbortSignal` 协作式取消、运行中实时纠偏 `steer(...)`、后续指令队列 `followUp(...)`、会话中途原子切换模型与推理深度（`setModel(...)` / `setReasoningEffort(...)`）、无损历史分叉与回溯（`fork(...)` / `rewindTo(...)`）以及手动上下文压缩（`compactNow()`）。
2. **扩展轨（`LlmInterceptor`、`StepInterceptor`、`ToolInterceptor`）**：面向大模型传输调用、单步推理决策与单个工具执行的三层同步瀑布拦截链，承载指数退避重试、成本记账、死循环防护（`DoomLoopGuardInterceptor`）、超大输出溢写（`OutputOffloadToolInterceptor`）与业务审计。
3. **事件与持久化轨（`AgentEvent` + `SessionStore`）**：全部运行时状态变迁以强类型 `sealed interface AgentEvent` 实时广播至会话级订阅者与运行时全局 `eventListener`，并将对话消息、压缩锚点、状态补丁与模型切换事件持久化至事件溯源会话树。

## `AgentLoop` 单步执行生命周期

每次调用 `AgentSession.prompt(...)` 时，`AgentLoop` 在虚拟线程上按以下状态流转执行：

```text
1. 鉴权与租约获取
   └─► 校验 SessionAccessPolicy ─► SessionExecutionCoordinator.acquire(store, sessionId, "prompt")
   └─► 创建联动 AbortSignal.Controller ─► 广播 AgentEvent.RunStarted
2. 轮次启动（Turn Loop，支持 followUpQueue 自动续接）
   └─► 广播 TurnStarted ─► 将 UserMessage 原子追加至 SessionStore
3. 推理步循环（Step Loop，受 maxStepsPerTurn / maxTotalTokensPerRun / maxRunDuration 约束）
   ├─► 读取当前活跃分支 SessionStore.getActiveBranch(sessionId)
   ├─► SessionProjector.project(branch) 单遍折叠 messages / state / activeModel
   ├─► ContextPipeline.prepareBranch(...)：L1 工具成对修复 ─► L2 历史工具输出微裁剪 ─► L3 切点安全压缩
   ├─► 构造 ChatRequest（过滤 PermissionPolicy 为 DENY 的工具，注入 systemPromptSupplier 与 ResponseFormat）
   ├─► 执行 StepInterceptor 链 ─► LlmClient.stream(...)（支持 ContextOverflowException 紧急压缩重放）
   ├─► 追加 AssistantMessage ─► 广播 StepFinished(TokenUsage)
   └─► 若无工具调用：排空 late steering / 执行 promptStructured 校验重试或结束本轮
4. 工具批调度（ToolBatchExecutor）
   ├─► 按 ToolExecutionMode 与权限判定划分 PARALLEL_SAFE 与 SEQUENTIAL
   ├─► PARALLEL_SAFE（且 ALLOW）工具：提交至虚拟线程 toolExecutor 并发执行，按调用序原子落账
   ├─► SEQUENTIAL / REQUIRE_APPROVAL 工具：逐个检查权限 ─► 必要时挂起等待 ApprovalDecision.Handler ─► ToolInterceptor 链 ─► 落账
   └─► 在工具边界检查 steeringQueue：若存在纠偏指令，为剩余未执行工具合成跳过结果并立即注入下一推理步
5. 轮次与运行收尾
   └─► 广播 TurnFinished ─► 轮询 followUpQueue 开启下一轮或广播 RunFinished
   └─► 释放租约并清理队列
```

## JDK 17+ 兼容与 JDK 21+ 自动虚拟线程保证

OpenHusky 以 **JDK 17（`class version 61.0`）** 为编译基线，并通过 `HuskyExecutors` 在类加载期做一次性 `MethodHandle` 探测：**在 JDK 21+ 上自动满血启用原生虚拟线程，在 JDK 17 上自动降级为命名守护线程池**，同一份 JAR 无缝适配两个 LTS 版本，同时满足以下并发安全保证：

- **零载体线程固定（Zero Pinning）**：所有涉及网络 I/O、数据库事务、子进程读写或文件落盘的临界区（如 `SqliteSessionStore`、`JsonlSessionStore`、`StdioMcpTransport`、`StreamableHttpMcpTransport`、`AgUiEventMapper`、`AgUiJdkHttpHandler`）均采用 `ReentrantLock` 或无锁并发结构，严禁在 `synchronized` 块内执行阻塞操作。
- **确定性协作取消**：`AbortSignal` 支持父子级联注册（`AbortSignal.createLinked(parent)`），在 HTTP 断连、用户中止或父 Agent 终止时同步关闭活跃 SSE 流、终止子进程并释放挂起的审批等待。

## `0.3.1` 发布矩阵概览

::: info Maven Central 坐标（`dev.openhusky:0.3.1`）
OpenHusky `0.3.1` 已在 **Maven Central**（统一 Java 17 字节码 `61.0`，JDK 21+ 自动启用原生虚拟线程） 发布全部 12 个公共制品（`openhusky-bom`、`openhusky-ai`、`openhusky-session`、`openhusky-session-sqlite`、`openhusky-core`、`openhusky-otel`、`openhusky-mcp`、`openhusky-agui`、`openhusky-skills`、`openhusky-sandbox`、`openhusky-spring-boot-starter`、`openhusky-harness`）及父 POM；仓库内另包含参考样例模块 `openhusky-examples`。

标注 <VersionBadge /> 的能力为 `0.3.0` 版本新增特性，涵盖 `openhusky-bom`、支持 Spring AOP 代理的 `@OpenHuskyTools`、`AgentRuntimeCustomizer` 与默认拒绝的 AG-UI Spring MVC 流式控制器。
:::

## 下一步

- [快速开始](/zh/guide/getting-started) — 基于标准 Java 17+ 或 Spring Boot 3.4+ 在 5 分钟内运行首个持久化 Agent。
- [模型网关 (`openhusky-ai`)](/zh/guide/providers) — 深入了解 4 种原生线协议、故障转移路由与跨模型消息归一化。
- [AG-UI v1.0 流式协议](/zh/integrations/ag-ui) — 接入容器无关的 SSE 事件流、状态增量与 HTTP 人工审批。
- [13 模块全景矩阵](/zh/reference/modules) — 查阅全部模块的 Maven 坐标、Javadoc 与核心类型。
