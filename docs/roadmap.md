# OpenHusky 生产级演进路线图（Roadmap）

> **背景**：本路线图基于 OpenHusky 当前 `0.4.x` 架构（至 RFC-013），结合对业界主流 Agent Runtime 的系统调研（包括小红书自研 Java Harness **Leto**、**LangGraph Server**、**OpenAI Agents SDK**、**Anthropic Managed Agents**、**Cloudflare Agents**、**Mastra**、**Temporal / Restate**，以及 Java/JVM 生态的 **Google ADK Java**、**Spring AI / Spring AI Alibaba**、**LangChain4j**、**Koog**、**Embabel**、**Akka**）整理而成。
>
> **核心原则（不可突破的架构铁律）**：
> 1. **微内核零框架**：`openhusky-ai`、`openhusky-session`、`openhusky-core`、`openhusky-mcp`、`openhusky-agui`、`openhusky-skills`、`openhusky-sandbox` 继续严格保持零 Spring、零 Reactor、零 Netty、零 JDBC（ArchUnit 自动守卫）。
> 2. **SPI 在内核，重实现放外环**：分布式租约、跨节点控制面、关系型数据库/Redis 存储、可续传事件流、A2A 协议等能力均通过极简零依赖 SPI 暴露，具体依赖下沉至独立外环模块。
> 3. **克制与取舍**：吸收经过验证的 **Hybrid（B + A）无状态多 Pod 架构**；**不引入** Temporal/Restate 式的确定性回放引擎进内核（避免回放税与运维重力），**不依赖**有状态 Actor 集群（如 Akka Cluster / BSL 许可），也**不在 `openhusky-core` 内塞入重型 DAG/图编排 DSL**。

---

## 一、业界对标总览与 Java 生态机会窗口

调研整个 Java / JVM Agent 生态发现一个显著断层：
- **无状态库派**（Spring AI、LangChain4j、Google ADK Java、Koog、Embabel、Solon AI）基本止步于“持久化历史/快照 + 可选事后乐观锁”，**没有一个框架能在无状态多 Pod 之间同时解决活跃轮次 Fencing 租约、跨 Pod HITL 挂起恢复、跨 Pod 实时取消/纠偏与断连可续传 SSE**；
- **有状态集群派**（Akka Agentic AI）虽解决了路由与并发，却强制要求运维有状态集群且采用 **BSL 1.1 商业许可**。

| 能力域 | OpenHusky 现状 | 本路线图定位 |
| :--- | :--- | :--- |
| **Java 嵌入式定位 + 零框架微内核** | ✅ 已完备（JDK 17+ / 21+ 虚拟线程 + 薄 `openhusky-spring-boot-starter`） | 保持核心差异化优势 |
| **Append-Only 树形会话 + 上下文与存储解耦** | ✅ 已完备（`openhusky-session` + `CompactionEntry` + `ContextPipeline`） | 补齐跨 Pod 共享库与 Fencing/CAS |
| **Skill 渐进式披露 & Prompt Cache 友好** | ✅ 已完备（`openhusky-skills` / `agentskills.io`） | 持续维护 |
| **流式首包保护重试 + 并行读/串行写 + 死循环守卫** | ✅ 已完备（`RetryInterceptor`、`ToolBatchExecutor`、`DoomLoopGuardInterceptor`） | 升级流式 Eager 触发与细粒度耗时埋点 |
| **单会话实时调控（`steer` / `followUp` / `fork` / `rewind`）** | ✅ 已领先（`AgUiJdkHttpHandler` 已支持 `DisconnectPolicy`） | 升级为跨 Pod 分布式控制面与可续传 SSE |
| **无状态多 Pod + 无状态网关集群部署** | ✅ **已实现（RFC-014）**：`cluster/openhusky-session-jdbc` + `cluster/openhusky-cluster-jdbc` + `ApprovalMode.SUSPEND` + 可续传 `EventStreamLog` + Spring Boot 集群自动装配 | **P0（RFC-014，已完成，详见 [014-distributed-stateless-runtime.md](rfc/014-distributed-stateless-runtime.md)）** |
| **跨服务 Agent 协作（A2A 协议）** | ✅ **已实现（RFC-015）**：`extensions/openhusky-a2a`（Client `A2aToolkit` + Server `A2aTaskRunner`/`A2aJdkHttpHandler`）+ Spring Boot MVC 自动装配 | **P1（RFC-015，已完成，详见 [015-openhusky-a2a-spec.md](rfc/015-openhusky-a2a-spec.md)）** |
| **流式 Eager Tool Execution & 细粒度耗时埋点** | ✅ **已实现（RFC-016）**：`OpenAiChatCompletionsProvider` 流中 `ToolCallEnd` + `AbortSignal.abortedAt()` + 可开关 `EagerToolDispatcher` + `StepFinished`/`ToolCallFinished`/`CancelTiming` 细粒度耗时与三阶段取消埋点 + `RunTerminationReason.NO_PROGRESS` + `openhusky-otel` Span 属性/事件 | **P2（RFC-016，已完成，详见 [016-eager-tool-execution-and-telemetry.md](rfc/016-eager-tool-execution-and-telemetry.md)）** |
| **线上轨迹录制 & 防副作用回放评测（Record / Replay）** | ✅ **已实现（RFC-017）**：`openhusky-otel` OTel GenAI 2025-2026 `ContentCaptureMode`/`parts[]`/轨迹 `_ref` 关联 + 独立外环模块 `extensions/openhusky-eval`（无损 JSONL 录制与尾采样脱敏、Fail-Closed 回放与混沌故障注入、ATIF v1.2 / OpenAI RL JSONL 导出、确定性断言与 `pass@k`/`pass^k` 评测） | **P3（RFC-017，已完成，详见 [017-trajectory-recording-replay-and-eval.md](rfc/017-trajectory-recording-replay-and-eval.md)）** |
| **L4 远端弹性沙箱池 / 跨会话长期记忆参考模块** | ✅ **L4 Remote SPI 与独立扩展已落地**（`openhusky-sandbox` `dev.openhusky.sandbox.remote` 保持 100% 厂商中立：`SandboxHandle` / `RemoteSandboxSpec` / `RemoteAgentSandbox` / `RemoteSandboxProvider`；纯 JDK 适配器位于独立扩展模块 `extensions/openhusky-sandbox-instabox`，已收录至 16 模块 BOM / 19 模块 Reactor）；跨会话记忆按需演进 | **P4（L4 SPI 与参考扩展已落地，后续可按同一模式扩展 E2B/Daytona/Runloop/K8s 等 Provider）** |
| **重型内置 DAG / Dynamic Workflow 或确定性回放引擎** | 🚫 刻意不做进微内核 | 保持克制；编排留给普通 Java 代码或外环适配器 |

---

## 二、分阶段演进计划

### P0 · RFC-014：无状态多 Pod 分布式运行时（✅ 已实现；详细设计：[RFC-014](rfc/014-distributed-stateless-runtime.md)）

#### 1. 核心架构选择：业界验证的 Hybrid（B + A）模型
- **活跃执行期（Archetype A）**：Pod A 抢占带单调递增 **`fencingToken` (`epoch`)** 和独立后台心跳续租的分布式 Lease；跨 Pod 的 `/abort`、`/steer`、`/follow-up` 采用 **Durable Write + Ephemeral Nudge（耐久写入真源 + 易失快速唤醒 + 步边界兜底检查）**，彻底消除纯 Pub/Sub 丢消息与 PgBouncer 失效风险。
- **HITL 审批边界（Archetype B，一等公民）**：采用业界共识的 **Checkpoint 挂起 → 释放线程/SSE/租约 → 任意 Pod B 原子消费并续跑**（对 LLM 透明，不破坏 `Assistant(tool_calls) → Tool(tool_results)` 协议，同时向后兼容现有单机同步阻塞式 `ApprovalDecision.Handler`）。
- **流式体验解耦（Resumable SSE）**：执行生命周期与客户端 Socket 解耦（`DisconnectPolicy.DETACH`），SSE 帧带单调序号 `id: <seq>`，支持任意 Pod 通过 `Last-Event-ID` 补帧续传（缓冲过期自动回退 `STATE_SNAPSHOT`）。

#### 2. 必须覆盖的 9 类真实生产用户 Case
1. **跨轮次切换**：Turn 1 打到 Pod A 完成后，Turn 2 打到 Pod B 无缝接续上下文、状态、`APPROVE_SESSION` 授权与模型绑定；
2. **同轮次双队列（`steer` / `followUp`）与并发策略**：Pod A 运行中，Pod B 收到 `/steer`、`/follow-up` 或统一 `/run`（按 `ConcurrentRunPolicy: REJECT | STEER | FOLLOW_UP | INTERRUPT` 处理），并通过 **Lease 释放前原子交接** 彻底消除“A 刚退出、B 刚入队导致消息蒸发”的毫秒级竞态；
3. **跨 Pod HITL 审批挂起与恢复**：多工具混合批次中部分已执行、遇敏感工具挂起释放 Pod A，数秒或数天后 `/approve`（含修改参数）打到 Pod B 精准执行该工具及批次剩余工具并重入内层循环；
4. **悬空审批时用户直接发新消息**：自动将未决审批标为 `SUPERSEDED` 并补齐 `ToolMessage`，避免下次调 LLM 必报 400 死锁；
5. **弱网双击 / 重试防重放**：`approvalId` 在共享存储做原子 `PENDING → CONSUMED` 单次消费，防止敏感工具重复执行；
6. **移动端切后台 / 刷新页面断连重连**：断连不杀 Run，重连任意 Pod 通过 `GET /runs/{runId}/stream` + `Last-Event-ID` 无缝补帧；
7. **K8s 滚动发布 `SIGTERM` 优雅停机**：拒接新 `/run`，等待在途 Step 到达安全检查点后退出并主动释放 Lease；
8. **Pod A OOM/断电崩溃自愈 + 幂等键**：新 Pod 接管时检测到无活跃 Lease 且末尾存在未闭合 `tool_calls` 时自动补全崩溃错误 `ToolResult` 自愈，并为 `ToolContext` 注入确定性 `idempotencyKey`；
9. **BYOK / 多租户凭证安全**：挂起检查点严禁明文落盘 `LlmClient`/API Key，`/approve` 恢复时通过 `AgUiRunOptionsResolver` 动态重建租户凭证与权限策略。

#### 3. 外环官方实现分两步推进（按能力目录分组，不再平铺根目录）
- **第一批必做（零新增中间件即可多 Pod 上生产）**：
  - `cluster/openhusky-session-jdbc`（纯标准 JDBC，仅依赖 `openhusky-session`，与 `openhusky-session-sqlite` 对称）：PostgreSQL / MySQL / H2 的原子 `JdbcSessionStore`；
  - `cluster/openhusky-cluster-jdbc`（外环协调模块，依赖 `openhusky-session-jdbc` + `openhusky-core`，`openhusky-agui` 设为 `<optional>true</optional>`）：基于标准 `DataSource` 的 `JdbcSessionLeaseManager`、`JdbcRunControlPlane`（含可选 PG `LISTEN/NOTIFY` 快唤醒）、`JdbcEventStreamLog`；
  - `openhusky-spring-boot-starter` 自动装配与 `openhusky-bom` 收录。
- **第二批可选加速（高并发 C 端增强）**：
  - `cluster/openhusky-cluster-redis`：基于 Redis Lua 的低延迟租约、Redis Pub/Sub 1ms 唤醒，以及 **Redis Streams + 共享 Pub/Sub 扇出**（避免单连接 `XREAD BLOCK` 耗尽连接数）的 `RedisEventStreamLog`。

---

### P1 · RFC-015：`openhusky-a2a` 协议适配器（✅ 已实现；详细设计：[RFC-015](rfc/015-openhusky-a2a-spec.md)）

#### 1. 目标与价值
补齐 OpenHusky 的开放协议矩阵：**MCP（调工具）+ AG-UI（接前端）+ Agent Skills（接知识）+ OTel GenAI（接观测）+ A2A（Agent 互调）**，兑现 [RFC-002](rfc/002-protocol-and-events.md#L27) 预留的跨服务 Agent 协作能力。

#### 2. 架构边界与核心能力
- 新增独立外环模块 **`openhusky-a2a`**，与 `openhusky-mcp`、`openhusky-agui` 平级，仅依赖 `openhusky-core`，纯 JDK `HttpClient` + `com.sun.net.httpserver`（零 Spring / 零 Netty / 零 Servlet），并在 `openhusky-spring-boot-starter` 提供可选 Spring MVC 端点。
- **A2A Client**：发现 `/.well-known/agent-card.json`，提供 `A2aToolkit` 将远端 Agent 桥接为 `AgentTool`，支持 `message/send` & SSE `message/stream`，透传 `AbortSignal` 至 `tasks/cancel` 与 W3C `traceparent`。
- **A2A Server**：托管 AgentCard，提供容器无关的 `A2aTaskRunner` 与 `A2aJdkHttpHandler`，映射 A2A Task 状态机（`submitted` / `working` / `input-required` ↔ RFC-014 Suspend HITL / `completed` / `canceled` / `failed`）到 `AgentSession`。

---

### P2 · RFC-016：流式 Eager Tool Execution 与细粒度耗时埋点（✅ 已实现；详细设计：[RFC-016](rfc/016-eager-tool-execution-and-telemetry.md)）

#### 1. 核心能力
1. **流式 Eager Tool Execution（可开关，安全优先）**：
   - 在 `AgentLoop.invokeStepChain()` 中监听已有的 `StreamEvent.ToolCallEnd`，对满足 **`ToolExecutionMode.PARALLEL_SAFE` + `PermissionPolicy.Decision.ALLOW`** 的只读工具立即在虚拟线程中提前派发，将模型后半段吐字延迟与只读工具 I/O 延迟重叠。
   - 严格不变式：绝不对 `SEQUENTIAL` 或 `REQUIRE_APPROVAL` 提前派发；按原始 `toolCalls` 顺序通过 `BatchResultLedger` 原子提交；若 LLM 流中途报错或中止，取消并丢弃所有提前发射的工具结果，严禁落盘。
2. **细粒度耗时与取消三阶段埋点**：
   - 模型层拆分 `ttftMs`（首包延迟）、`generationMs`、`totalMs`；
   - 工具层拆分 `approvalWaitMs` 与 `executionMs`；
   - 取消层记录 `cancelAcceptedAt` → `outputStoppedAt` → `cleanupCompletedAt`，并透出至 `AgentEvent` 与 `openhusky-otel` Span Attributes。
3. **死循环护栏增强**：
   - 在现有 `DoomLoopGuardInterceptor` 基础上支持将持续无进展的终止显式标记为 `RunTerminationReason.NO_PROGRESS` 便于指标统计与告警。

---

### P3 · RFC-017：轨迹录制、防副作用回放与故障回归套件（✅ 已实现；详细设计：[RFC-017](rfc/017-trajectory-recording-replay-and-eval.md)）

#### 1. 核心能力
1. **OTel GenAI 2025-2026 双平面关联（`openhusky-otel`）**：
   - 新增 `ContentCaptureMode`（`NO_CONTENT` / `SPAN_ONLY` / `EVENT_ONLY` / `SPAN_AND_EVENT`）、官方 `parts[]` 结构化消息/工具定义序列化、`gen_ai.truncated` 截断标记，以及 `openhusky.trajectory.uri` / `openhusky.trajectory.id` 轨迹 `_ref` 关联属性。
2. **`TrajectoryRecorder`（基于三轨拦截器，`extensions/openhusky-eval`）**：
   - 挂载于 `StepInterceptor` + `ToolInterceptor` + `eventListener`，录制每步**真实渲染后的完整 `ChatRequest`**（含动态 `systemPrompt`、实际可见 `tools` schema、裁剪后 `messages`、采样参数）+ `ChatResponse` + 工具原始/规范/改写参数、完整 `ToolResult`（含保留 `null` 删除语义的 `stateDelta`）、审批决策与 RFC-016 耗时；内置敏感字段默认脱敏、尾采样过滤器（`errorsOrSampled` / `errorsOrSlow`）与零 OTel 依赖 `TraceContextSupplier` SPI，落盘 crash-safe 追加式 JSONL。
3. **`ReplayToolInterceptor` & `ReplayLlmProvider`（防副作用回放与混沌故障注入）**：
   - 按 `(toolName, canonicalArgs(ignoredPaths))` 命中录制轨迹的 FIFO 返回与 `stateDelta`，阻断对数据库/支付/外部 API/Shell 的真实写操作；未命中默认 Fail-Closed（`FAIL_CLOSED_THROW` / `FAIL_CLOSED_ERROR`，仅白名单显式放行）；内置 `FaultInjector`（可协作取消的延迟、错误、异常、中止竞态）及流式 `ReplayLlmProvider` 用于 100% 离线 CI 回归。
4. **标准轨迹导出器 & 轻量评测引擎（Eval / RL Rollout）**：
   - 支持 **ATIF v1.2** JSON 导出、`OpenAiJsonlTrajectoryExporter`（`FINAL_TURN` & `PER_STEP` 保留压缩切点）、`SessionTrajectoryImporter`，以及零依赖确定性断言（`EXACT` / `IN_ORDER` / `ANY_ORDER`）与 `EvalRunner`（`pass@k` / `pass^k`）。

---

### P4 · 后续探索专项（按业务诉求择机启动）

1. **L4 远端弹性沙箱 SPI 与纯 JDK 扩展模块（✅ 已完成 SPI 与厂商扩展解耦）**：
   - `openhusky-sandbox`（`dev.openhusky.sandbox.remote`）保持 100% 厂商中立，定义凭证无关、可序列化入 `SessionStore` / `StatePatchEntry` 的 `SandboxHandle`、`RemoteSandboxSpec`、`RemoteAgentSandbox`（`suspend`/`resume`/`isRunning`）与 `RemoteSandboxProvider`（`create`/`attach`/`destroy`）及 `SandboxPaths` 远端 POSIX 路径隔离工具；
   - 首个官方纯 JDK 零新增依赖适配器独立于 **`extensions/openhusky-sandbox-instabox`**（`dev.openhusky.sandbox.instabox.InstaBoxSandbox` / `InstaBoxSandboxProvider`，支持异步 `operations` 轮询、SSE `exec` + `AbortSignal` 协作取消、`409` 自动唤醒重试与活动租约），使代码执行类 Agent 可在无状态多 Pod 间无缝漂移，并作为后续扩展 Daytona / Runloop / E2B / K8s `agent-sandbox` 的标准模板。
2. **跨会话长期记忆参考模块（外环可选）**：
   - 保持 `openhusky-core` 不绑定记忆模型，在可选模块或 `openhusky-examples` 中沉淀按 `Principal` / `tenantId` 隔离的长期记忆最佳实践。

---

## 三、仓库多模块目录组织规范与全仓重组计划

随着外环扩展模块从最初的 13 个增长至 18+ 个（未来至 20+ 个），为避免根目录无限平铺膨胀，OpenHusky 采用**两阶段目录演进策略**：

### 1. 不变原则（Virtual Grouping，对外零破坏）
- **纯目录分组（无多余中间聚合 POM）**：根 `pom.xml` 直接声明 `<module>dir/openhusky-xxx</module>` 子路径，子模块 `<parent>` 通过 `<relativePath>../../pom.xml</relativePath>` 直接继承 `openhusky-parent`；
- **Maven 坐标与包名完全不变**：发布到 Maven Central 的制品坐标始终保持平级简洁（如 `dev.openhusky:openhusky-core`、`dev.openhusky:openhusky-sandbox-instabox`），不发布无意义的中间父 POM，统一由 `openhusky-bom` 管理版本；
- **ArchUnit 架构护栏基于 Java 包名守卫**：目录移动不影响任何包边界与编译/运行行为。

### 2. 当前过渡布局（`0.4.x`，已执行）
- 既有 13 个顶层模块在 `0.4.x` 迭代期内暂不搬家，避免在密集推进 RFC-014 ~ RFC-017 期间频繁扰动文档链接、PR diff 与 git blame；
- 所有新增外环模块直接按能力域归入 `cluster/` 与 `extensions/`：
  ```text
  cluster/                           # 分布式存储与多 Pod 集群协调
    ├── openhusky-session-jdbc/      # RFC-014：纯 JDBC SessionStore（仅依赖 openhusky-session）
    ├── openhusky-cluster-jdbc/      # RFC-014：JDBC Lease + ControlPlane + EventStreamLog + A2A TaskStore
    └── openhusky-cluster-redis/     # RFC-014 Phase 2：Redis Lua Lease + PubSub + Streams
  extensions/                        # 新增协议、远端执行与评测外环扩展
    ├── openhusky-a2a/               # RFC-015：A2A 协议适配器（Client + Server）
    ├── openhusky-sandbox-instabox/  # P4：L4 远端沙箱 InstaBox 纯 JDK 扩展
    └── openhusky-eval/              # RFC-017：轨迹录制与防副作用回放测试套件
  ```

### 3. 全仓既有模块统一收拢方案（Phase 5 · `1.0.0` 前专项重构）

在 RFC-016 / RFC-017 稳定后（`1.0.0` 发布前），执行一次性、纯结构性的目录收拢提交（`refactor(repo): organize all modules by capability domain`），将根目录平铺的 13 个既有模块与外环模块统一收敛为 6 个能力域目录 + 3 个顶层入口，目标目录树如下：

```text
openhusky/
├── pom.xml                                  # openhusky-parent（全仓唯一聚合父 POM）
├── openhusky-bom/                           # Maven BOM（保留顶层，业界惯例）
│
├── core/                                    # 零框架微内核（Model / Session / Runtime）
│   ├── openhusky-ai/                        # 跨协议 LLM 传输层 + HuskyExecutors
│   ├── openhusky-session/                   # Append-Only 树形会话 + Compaction + ContextPipeline
│   └── openhusky-core/                      # AgentLoop / Tooling / Permissions / Cluster SPI
│
├── protocols/                               # 开放协议与可观测适配层（零框架，彼此隔离）
│   ├── openhusky-mcp/                       # Model Context Protocol (stdio + Streamable HTTP)
│   ├── openhusky-agui/                      # AG-UI SSE 协议 + 可续传事件流 + 独立 HTTP Handler
│   ├── openhusky-a2a/                       # Agent2Agent 协议（Client + Server）
│   ├── openhusky-skills/                    # Agent Skills（agentskills.io）渐进式披露
│   └── openhusky-otel/                      # OpenTelemetry GenAI 语义约定埋点
│
├── sandbox/                                 # 执行面（L0–L3 本地/容器 + L4 厂商中立 SPI + 厂商适配）
│   ├── openhusky-sandbox/                   # 100% 厂商中立核心与 L4 SPI
│   ├── openhusky-sandbox-instabox/          # InstaBox Firecracker 纯 JDK 适配器
│   └── openhusky-sandbox-<vendor>/          # 后续按需扩展（Daytona / Runloop / E2B / K8s 等）
│
├── cluster/                                 # 持久化 SessionStore 与多 Pod 分布式集群实现
│   ├── openhusky-session-sqlite/            # 单机嵌入式 SQLite SessionStore
│   ├── openhusky-session-jdbc/              # 多 Pod 关系型数据库 SessionStore（PG / MySQL / H2）
│   ├── openhusky-cluster-jdbc/              # JDBC 租约 / 控制面 / 可续传事件流 / A2A TaskStore
│   └── openhusky-cluster-redis/             # 可选 Redis Lua 租约 + PubSub + Streams 加速
│
├── extensions/                              # 质量评测与可选生态外环扩展
│   └── openhusky-eval/                      # RFC-017：轨迹录制、防副作用回放与混沌故障注入
│
├── integrations/                            # 外部应用框架集成（与微内核严格隔离）
│   └── openhusky-spring-boot-starter/       # Spring Boot 3.x 自动装配与 MVC 端点（未来可并列 Quarkus 等）
│
├── openhusky-harness/                       # 顶层 Coding Agent 工作台 + Web UI（不进 BOM）
├── openhusky-examples/                      # 端到端参考示例（不进 BOM）
├── docs/                                    # Roadmap 与 RFC 规范文档
└── website/                                 # 官网与文档站
```

#### 迁移执行任务清单（Checklist）
1. **独立重构提交（禁止混入功能改动）**：使用 `git mv` 批量迁移模块目录，最大限度保留 `git log --follow` 历史。
2. **Maven 构建文件更新**：
   - 更新根 [pom.xml](../pom.xml) `<modules>` 路径顺序（维持依赖拓扑序）；
   - 将所有迁入二级目录的模块 `pom.xml` 中 `<parent><relativePath>` 统一调整为 `../../pom.xml`；
   - 核验 [openhusky-bom/pom.xml](../openhusky-bom/pom.xml) 坐标完全不变。
3. **CI / 发布流水线与模板同步**：
   - 核查 `.github/workflows/ci.yml`、`.github/workflows/release.yml` 及 `.github/ISSUE_TEMPLATE/` 中的路径引用（若 `openhusky-harness/` 留在顶层则前端 CI 路径零改动；若调整则同步更新 `working-directory` 与 `cache-dependency-path`）。
4. **文档与 Agent 规则链接刷新**：
   - 批量更新 [AGENTS.md](../AGENTS.md)、各模块 `AGENTS.md`、[README.md](../README.md)、[README.zh-CN.md](../README.zh-CN.md)、`docs/rfc/*.md` 及 `website/` 中指向旧顶层模块目录的相对链接与命令示例（如 `-pl` 路径）。
5. **全量验证门槛**：
   - JDK 17 与 JDK 21 双版本通过 `./mvnw -B -ntp clean verify`（全量单元测试 + 全部 ArchUnit 架构护栏）；
   - `openhusky-harness/web` 通过 `pnpm run build`；
   - 执行 `./mvnw -B -ntp -Prelease -DskipTests package` 验证源码包、Javadoc 包与 BOM 打包正常；
   - 确认发布至本地仓库（`install`）后的所有 `dev.openhusky:openhusky-*` 坐标与重构前 100% 一致。

---

## 四、推进节奏

```text
Phase 1 (核心必做)     ──►  ✅ RFC-014：无状态多 Pod 分布式运行时（内核 SPI + Suspend HITL + JDBC 集群实现）
Phase 2 (协议闭环)     ──►  ✅ RFC-015：openhusky-a2a 协议适配器（Client + Server + Spring Boot Starter）
Phase 3 (体验打磨)     ──►  ✅ RFC-016：流式 Eager Tool Execution + 细粒度耗时埋点 + NO_PROGRESS
Phase 4 (质量闭环)     ──►  ✅ RFC-017：OTel GenAI 2025-2026 升级 + 轨迹录制、防副作用回放、混沌注入与 pass@k/pass^k 评测套件
Phase 5 (结构收拢)     ──►  1.0.0 仓库全量模块目录统一重组（Virtual Grouping，零 Maven 坐标破坏）
```
