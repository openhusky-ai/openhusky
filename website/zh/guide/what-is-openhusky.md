# 什么是 OpenHusky？

**OpenHusky** 是独立工程化打造的**面向 Java 17+ 的生产级 Agent Harness 与可嵌入 Agent 运行时**（在 **JDK 21+** 上自动启用原生虚拟线程）。它专注填平「玩具级 LLM Demo」到**高并发 C 端（ToC）应用与严苛企业级（ToB）系统**之间的工程鸿沟——覆盖电商导购与商家助手、AI 搜索、多租户企业客服台、编程工作台与企业流程自动化——并以低侵入微内核方式直接嵌入现有 JVM 服务。

---

## 为什么生产级 Agent 需要真正的 Harness？

通用 LLM SDK 主要解决模型调用与 RAG 管线问题；而生产环境里的 Agent 真正面临的挑战在于**运行时治理**——多步工具尾延迟、运行中人工介入、多副本脑裂竞争、不可控副作用、取消清理边界以及线上故障无法复现。OpenHusky 在运行时层面原生解决这 5 大核心难题：

1. **零框架微内核，无缝嵌入既有服务**：`openhusky-core` 及全部协议、沙箱、集群与评测模块**零 Spring、零 Reactor、零 Netty、零 JPA**（由 **13 套 ArchUnit 架构守卫**自动验证），同时通过超薄 `openhusky-spring-boot-starter` 无缝接入现有 Spring Boot 3.4+ 服务、`@Transactional` 事务与 AOP 代理。
2. **高并发 C 端与电商延迟优化**：可选流式提前执行（`eagerToolExecution(true)`）在流式收到每个 `ToolCallEnd` 时立即并发调度 `PARALLEL_SAFE` + `ALLOW` 工具；声明 `endsTurnOnSuccess() == true` 的展示型工具在成功落盘 `ToolMessage` 后直接以 `END_TURN` 结束本轮，**省去一整轮 LLM 往返**，并配合 Prompt Caching 与渐进式 `agentskills.io` Skills 持续压低 TTFT。
3. **模型上下文与执行事实彻底解耦（双轨 UI + 会话树）**：只追加事件溯源**会话树**（`fork`、`rewindTo`、工具配对自修复、切点安全压缩）将完整审计与前端展示历史从受控模型窗口中剥离。在**双轨 UI** 模式下，模型只决策轻量业务 ID，服务端校验归属并回填权威事实至 `ToolResult.details`（随 AG-UI `TOOL_CALL_RESULT` 下发、不占用模型 Token、页面刷新由 `MESSAGES_SNAPSHOT` 原位还原），购物车与筛选器等全局工作区状态则经 `STATE_SNAPSHOT` / RFC 6902 `STATE_DELTA` 同步。
4. **无状态多 Pod 集群与严格的取消 / 恢复边界**：基于纯 JDBC PostgreSQL/MySQL（`openhusky-session-jdbc` + `openhusky-cluster-jdbc`，零额外中间件）提供**单调 Fencing 租约**杜绝脑裂覆写、持久化跨 Pod `steer()` / `followUp()` / `abort()`、请求级联 `AbortSignal` 与**三阶段 `CancelTiming`**（*接受取消 → 停止输出 → 清理完成*）、流前安全重试（绝不拼接半截流式输出）、`SIGTERM` 优雅排空、默认拒绝权限与零密钥跨 Pod **`ApprovalMode.SUSPEND`** 挂起审批，以及可续传 `Last-Event-ID` AG-UI SSE 流。
5. **细粒度观测、防副作用离线回放与 RL / 评测闭环**：独立统计 TTFT / 生成 / 审批等待 / 工具执行 / 取消清理耗时并接入 OpenTelemetry GenAI 2025–2026 追踪；配合 `openhusky-eval` 提供默认敏感脱敏的 JSONL 轨迹录制、**Fail-Closed 零副作用离线回放**、混沌 `FaultInjector` 回归、ATIF v1.2 / OpenAI RL JSONL 导出及确定性 `pass@k` / `pass^k` 评测。

---

## 核心架构原则：运行时内核与执行面解耦

传统 Agent 框架常将模型调用、提示词工程、会话持久化以及本地文件或命令执行耦合在单一执行链中。OpenHusky 采用严格分层的微内核架构，并通过 ArchUnit 自动化测试守护全部模块间的依赖方向：

- **Agent 运行时微内核（`core/openhusky-core`）**：兼容 JDK 17+ 且在 JDK 21+ 自动启用虚拟线程的轻量执行内核，负责 `AgentLoop` 推理步与工具调度循环、可选流式提前工具执行（`eagerToolExecution`）、零额外轮次展示型工具（`endsTurnOnSuccess`）、双队列实时纠偏与追问、分布式租约与控制面 SPI、默认拒绝（Fail-Closed）权限策略与阻塞/挂起式 HITL 审批、细粒度耗时与三阶段 `CancelTiming`、切点安全上下文压缩、强类型结构化输出以及有界子 Agent 委派（`SubagentTool`）。微内核本身不包含任何硬编码的本地 I/O 或业务假设。
- **基础底座与集群层（`core/` 与 `cluster/`）**：`openhusky-ai` 覆盖 4 种原生线协议的统一流式模型网关（支持流前安全重试、降级与 Prompt Cache 记账）；`openhusky-session` 提供支持 Fencing CAS 与挂起审批检查点的只追加事件溯源会话树 SPI；`openhusky-session-sqlite` 提供单机 SQLite WAL + FTS5；`openhusky-session-jdbc` 与 `openhusky-cluster-jdbc` 提供基于 PostgreSQL / MySQL / H2 的无状态多 Pod 集群持久化、单调 Fencing 租约、持久化控制面、可续传 SSE 日志与 `JdbcA2aTaskStore`。
- **可插拔协议、沙箱与评测扩展层（`protocols/`、`sandbox/`、`extensions/`、`integrations/`）**：
  - `protocols/openhusky-agui`：AG-UI v1.0 可续传 SSE 流式协议（`EventStreamLog` + `Last-Event-ID`）、`TOOL_CALL_RESULT`（`metadata.toolName` + `metadata.details`）、RFC 6902 `STATE_DELTA` 状态增量与阻塞/挂起式 HTTP 审批协调器
  - `protocols/openhusky-a2a` <VersionBadge />：Agent2Agent（A2A）客户端（`A2aClient` / `A2aToolkit`）与服务端（`A2aTaskRunner` / `A2aJdkHttpHandler` / `input-required` ↔ 挂起审批）
  - `protocols/openhusky-mcp`：外部 MCP（`2025-11-25`）客户端（Stdio 与 Streamable HTTP，支持 OAuth 2.1 PKCE）
  - `protocols/openhusky-skills`：符合 [`agentskills.io`](https://agentskills.io) 规范的渐进式 `SKILL.md` 与层级化 `AGENTS.md` 指令加载
  - `protocols/openhusky-otel`：OpenTelemetry GenAI 2025–2026 语义规范链路追踪（`ContentCaptureMode`、`parts[]` JSON、`gen_ai.truncated` 与轨迹 `_ref` 关联）
  - `sandbox/openhusky-sandbox` 与 `sandbox/openhusky-sandbox-instabox` <VersionBadge />：100% 厂商中立的 L0–L3 沙箱与 L4 远端沙箱 SPI（`SandboxHandle` / `RemoteSandboxProvider`），附带 Firecracker 远端参考扩展
  - `extensions/openhusky-eval` <VersionBadge />：无损 JSONL 轨迹录制（默认脱敏 + 尾采样）、Fail-Closed 零副作用回放、混沌 `FaultInjector`、ATIF v1.2 / OpenAI RL 导出及 `pass@k` / `pass^k` 评测引擎
  - `integrations/openhusky-spring-boot-starter` 与 `openhusky-bom`：超薄 Spring Boot 3.4+ 自动装配（含 `SmartLifecycle` 优雅停机与 AG-UI / A2A / JDBC 集群装配）及统一管理 16 个发布制品的 Maven BOM

## 模块分层与 ArchUnit 边界不变量

```text
                                         ┌──  protocols/openhusky-mcp       ◄──┐
core/openhusky-ai ◄── core/openhusky-session ◄── core/openhusky-core ◄── protocols/openhusky-agui   ◄── openhusky-harness
                           ▲          ▲          ▲    ◄── protocols/openhusky-skills ◄──┘
       cluster/openhusky-session-sqlite│          │    ◄── sandbox/openhusky-sandbox  ◄──┘
       cluster/openhusky-session-jdbc  │          │                ▲
                                                  │                └── sandbox/openhusky-sandbox-instabox
                                                  │    ◄── protocols/openhusky-otel
                                                  │    ◄── protocols/openhusky-a2a
                                                  │    ◄── extensions/openhusky-eval
                                                  │    ◄── cluster/openhusky-cluster-jdbc
                                                  │
                                         integrations/openhusky-spring-boot-starter (Spring Boot 3.x 外围适配层)
                                         openhusky-bom (统一管理全部 16 个可发布制品版本；Reactor 共 19 模块)
```

全部 13 套 ArchUnit 架构守卫测试强制约束以下核心不变量：

1. **核心、协议、沙箱、评测与集群模块零框架依赖**：`core/*`、`protocols/*`、`sandbox/*`、`cluster/*`、`extensions/*` 与 `openhusky-harness` 严禁依赖 Spring、`reactor.*`、`io.netty.*`、LangGraph4j、JPA/Hibernate 或 `TransmittableThreadLocal`。
2. **核心与协议层零 JDBC 依赖**：纯 JDBC 仅允许出现在 `cluster/openhusky-session-sqlite`、`cluster/openhusky-session-jdbc` 与 `cluster/openhusky-cluster-jdbc`。
3. **零 Servlet API 依赖**：`openhusky-agui`、`openhusky-a2a`、`openhusky-eval` 与 `openhusky-harness` 仅使用标准 JDK 内置 `com.sun.net.httpserver`，严禁导入 `jakarta.servlet.*`；Spring MVC 桥接严格隔离在 `openhusky-spring-boot-starter`。
4. **领域知识与执行隔离**：`openhusky-skills` 严禁依赖 `org.yaml.snakeyaml.*`、`ProcessBuilder` 或 `Runtime.exec`；进程执行职责严格归属 `openhusky-sandbox`。
5. **零重型容器 SDK**：`sandbox/*` 仅使用标准 JDK `ProcessBuilder` / `HttpClient` / `HuskyExecutors` 与 `docker` CLI，严禁引入 `docker-java` 或 `zt-exec`。
6. **遥测与评测零耦合**：`openhusky-eval` 主源码严禁依赖 `io.opentelemetry.*` 或 JUnit，`openhusky-otel` 严禁依赖 `openhusky-eval`。

## 三轨正交运行时模型

`openhusky-core` 将每个会话的运行时生命周期拆分为三条正交轨道：

1. **控制轨（`AgentSession`）**：提供基于 `SessionExecutionCoordinator` 与集群 Fencing 租约的单会话互斥控制、联动 `AbortSignal` 与三阶段 `CancelTiming` 协作取消、运行中实时纠偏 `steer(...)`、后续指令队列 `followUp(...)`、会话中途原子切换模型与推理深度（`setModel(...)` / `setReasoningEffort(...)`）、无损历史分叉与回溯（`fork(...)` / `rewindTo(...)`）以及手动上下文压缩（`compactNow()`）。
2. **扩展轨（`LlmInterceptor`、`StepInterceptor`、`ToolInterceptor`）**：面向大模型传输调用、单步推理决策与单个工具执行的三层同步瀑布拦截链，承载流前安全重试、成本记账、死循环防护（`DoomLoopGuardInterceptor`）、超大输出溢写（`OutputOffloadToolInterceptor`）、轨迹录制、Fail-Closed 回放与业务审计。
3. **事件与持久化轨（`AgentEvent` + `SessionStore`）**：全部运行时状态变迁以强类型 `sealed interface AgentEvent` 实时广播至会话级订阅者与运行时全局 `eventListener`，并将对话消息、压缩锚点、状态补丁与模型切换事件持久化至事件溯源会话树。

## `AgentLoop` 单步执行生命周期

每次调用 `AgentSession.prompt(...)` 时，`AgentLoop` 在虚拟线程上按以下状态流转执行：

```text
1. 鉴权与单调 Fencing 租约获取
   └─► 校验 SessionAccessPolicy ─► SessionExecutionCoordinator / SessionLeaseManager 获取租约（防止脑裂覆写）
   └─► 创建联动 AbortSignal.Controller ─► 广播 AgentEvent.RunStarted
2. 轮次启动（Turn Loop，支持 followUpQueue 自动续接）
   └─► 广播 TurnStarted ─► 将 UserMessage 原子 Fencing 追加至 SessionStore
3. 推理步循环（Step Loop，受 maxStepsPerTurn / maxTotalTokensPerRun / maxRunDuration 约束）
   ├─► 读取当前活跃分支 SessionStore.getActiveBranch(sessionId)
   ├─► SessionProjector.project(branch) 单遍折叠 messages / state / activeModel
   ├─► ContextPipeline.prepareBranch(...)：L1 工具成对修复 ─► L2 历史工具输出微裁剪 ─► L3 切点安全压缩
   ├─► 构造 ChatRequest（过滤 PermissionPolicy 为 DENY 的工具，注入 systemPromptSupplier 与 ResponseFormat）
   ├─► 执行 StepInterceptor 链 ─► LlmClient.stream(...)
   │     ├─► 仅流前安全重试（绝不拼接半截流式输出）
   │     ├─► ContextOverflowException 触发紧急压缩并重放一次
   │     └─► 若开启 eagerToolExecution=true：流式收到 ToolCallEnd 即提前并发派发 PARALLEL_SAFE & ALLOW 工具
   ├─► 追加 AssistantMessage ─► 广播 StepFinished(TokenUsage)
   └─► 若无工具调用：排空 late steering / 执行 promptStructured 校验重试或结束本轮
4. 工具批调度（ToolBatchExecutor）
   ├─► 归集提前执行任务，并将其余 PARALLEL_SAFE（且 ALLOW）工具提交虚拟线程并发执行，按调用序原子落账
   ├─► SEQUENTIAL / REQUIRE_APPROVAL 工具逐个鉴权：
   │     ├─► BLOCKING 模式：prepareApproval -> ApprovalRequested -> 挂起等待 ApprovalDecision.Handler
   │     └─► SUSPEND 模式：零密钥持久化 PendingApprovalEntry -> 立即释放虚拟线程与租约，待任意 Pod 恢复
   ├─► 原子落盘 Message.ToolMessage（含持久化 toolDetails）与 StatePatchEntry
   ├─► 在工具边界检查 steeringQueue：若存在纠偏指令，为剩余未执行工具合成跳过结果并注入下一推理步
   └─► 零额外轮次快路径：若本批全部工具执行成功（!isError）且均声明 endsTurnOnSuccess()==true
       （无挂起审批、无纠偏且非 structuredTask），直接以 END_TURN 干净结束本轮——省去整轮 LLM 往返！
5. 轮次与运行收尾
   └─► 广播 TurnFinished ─► 轮询 followUpQueue 开启下一轮或广播 RunFinished（若取消则附带三阶段 CancelTiming）
   └─► 释放租约并清理队列
```

## JDK 17+ 兼容与 JDK 21+ 自动虚拟线程保证

OpenHusky 以 **JDK 17（`class version 61.0`）** 为编译基线，并通过 `HuskyExecutors` 在类加载期做一次性 `MethodHandle` 探测：**在 JDK 21+ 上自动满血启用原生虚拟线程，在 JDK 17 上自动降级为命名守护线程池**，同一份 JAR 无缝适配两个 LTS 版本，同时满足以下并发安全保证：

- **零载体线程固定（Zero Pinning）**：所有涉及网络 I/O、数据库事务、子进程读写或文件落盘的临界区（如 `SqliteSessionStore`、`JsonlSessionStore`、`StdioMcpTransport`、`StreamableHttpMcpTransport`、`AgUiEventMapper`、`AgUiJdkHttpHandler`）均采用 `ReentrantLock` 或无锁并发结构，严禁在 `synchronized` 块内执行阻塞操作。
- **确定性协作取消与三阶段 `CancelTiming`**：`AbortSignal` 支持父子级联注册（`AbortSignal.createLinked(parent)`），在 HTTP 断连、用户中止或父 Agent 终止时同步关闭活跃 SSE 流、终止子进程并释放挂起的审批等待，同时精确记录*接受取消 → 停止输出 → 清理完成*三阶段耗时。

## `0.5.0` 发布矩阵概览

::: info Maven Central 坐标（`dev.openhusky:0.5.1`）
OpenHusky `0.5.0` 在 **Maven Central**（统一 Java 17 字节码 `61.0`，JDK 21+ 自动启用原生虚拟线程）发布全部 **16 个 BOM 管理的公共制品**（`openhusky-ai`、`openhusky-session`、`openhusky-session-sqlite`、`openhusky-session-jdbc`、`openhusky-cluster-jdbc`、`openhusky-core`、`openhusky-otel`、`openhusky-mcp`、`openhusky-agui`、`openhusky-a2a`、`openhusky-skills`、`openhusky-sandbox`、`openhusky-sandbox-instabox`、`openhusky-eval`、`openhusky-harness`、`openhusky-spring-boot-starter`）及 `openhusky-bom` / `openhusky-parent`（Reactor 共 19 个模块，仓库内另含不发布的 `openhusky-examples`）。

标注 <VersionBadge /> 的能力为核心扩展特性，涵盖无状态多 Pod JDBC 集群（RFC-014）、A2A 协议适配器（RFC-015）、可选流式提前工具执行与零额外轮次展示工具及细粒度耗时/取消观测（RFC-016）、OTel GenAI 2025–2026 升级与 `openhusky-eval` 无损回放评测（RFC-017），以及 L4 远端沙箱 SPI 与 InstaBox 参考实现。
:::

## 下一步

- [快速开始](/zh/guide/getting-started) — 基于标准 Java 17+ 或 Spring Boot 3.4+ 在 5 分钟内运行首个持久化 Agent。
- [工具与结构化输出](/zh/guide/tools-and-structured-output) — 构建 `PARALLEL_SAFE` 并行工具、流式提前执行与 `endsTurnOnSuccess()` 零额外轮次展示型工具。
- [无状态多 Pod 集群与 JDBC](/zh/integrations/cluster) — 无需粘性会话，使用 PostgreSQL/MySQL 部署高可用多副本 Agent。
- [AG-UI v1.0 流式协议](/zh/integrations/ag-ui) — 接入可续传 SSE 事件流、双轨 `details` + `STATE_DELTA` 状态同步与阻塞/挂起式 HTTP 审批。
- [19 模块矩阵（16 BOM）](/zh/reference/modules) — 查阅全部模块的能力域分组、Maven 坐标、Javadoc 与核心类型。
