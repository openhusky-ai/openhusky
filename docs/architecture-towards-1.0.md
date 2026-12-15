# OpenHusky 面向 1.0 的架构总纲与开发者体验

> **状态**　定稿（面向 1.0 架构总纲）。基线为 `d013bfc4`，承接 [RFC-028 持久化执行](rfc/028-lightweight-durable-turn-runtime.md) 与 [RFC-029 统一主循环](rfc/029-unified-agent-loop-and-execution-host.md)。本文中标注为「1.0 交付」的新增 API 与内部重构按第 5 节顺序逐步落地；明确标注为「暂缓」的抽象不作为 1.0 前置条件。

**OpenHusky 1.0 的核心原则：三个核心概念，两种执行方式，一个推理循环。**

写第一个工具时，开发者只需要理解 Agent、Session 和 Turn。部署到多实例或需要任务跨进程重启恢复时，再按需组合基础设施或提取业务定义。替换运行环境时保留同一套工具、权限规则与测试，不靠隐式魔法升级执行语义。

```text
               AgentDefinition（可选：跨环境复用时提取）
                         │
                         ▼
                   AgentRuntime      ← ① Agent：谁在做事（模型 / 指令 / 工具 / 权限）
                         │
             ┌───────────┴────────────┐
             ▼                        ▼
        AgentSession           DurableTurnRuntime   ← ② 两种执行方式
        prompt(...)                submit(...)         Direct 同步 vs Durable 持久
             │                        │                （管理 Session & Turn）
             └───────────┬────────────┘
                         ▼
                     AgentLoop       ← ③ 同一个推理循环（模型 → 权限 → 工具 → 模型）
                         │
                         ▼
                 会话与执行基础设施
                   内存 / JDBC
```

对外讲解整个框架只需要四句话：

1. **Agent（`AgentRuntime`）决定能做什么**：承载模型、指令、工具与权限规则。
2. **Session（`AgentSession`）保存已经发生了什么**：承载树状对话历史、分支与上下文状态。
3. **Turn（`prompt()` / `submit()`）表达这一次要完成什么**：一次用户请求到完成的多步推理与工具执行过程。
4. **Direct 与 Durable 共享同一个 `AgentLoop`**：区别只在于任务由谁推进、何时返回，以及进程中断后如何恢复。

---

## 1. 使用者应该看到什么

以下 Java 示例省略导入与业务对象创建，假设应用已具备模型客户端 `client`、模型描述 `model`、工具 `lookupOrder` / `refundOrder`（工具名分别为 `lookup_order`、`refund_order`）以及来自可信请求上下文的 `principal`。

### 1.1 最短路径：直接运行一个工具（现有 API）

入门不要求先学习 `AgentDefinition`、集群或 Durable。默认使用内存会话存储：

```java
try (AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .tool(lookupOrder)
        .permissionPolicy(PermissionPolicy.failClosed().allow("lookup_order").build())
        .build()) {
    AgentSession session = runtime.openSession("support-local", principal);
    RunResult result = session.prompt("帮我查一下订单 A123 的物流状态");
    System.out.println(result.finalText());
}
```

服务端应在应用启动时创建 `AgentRuntime` 并在请求之间复用；请求处理器只传入当前 `principal` 与 `sessionId`。

### 1.2 跨环境复用：提取精简的 `AgentDefinition`（031B）

当同一份业务 Agent 需要复用于单测、本地 CLI、Spring Web 或 Durable Worker 时，提取 `AgentDefinition`（纯业务声明，不绑客户端或存储）：

```java
AgentDefinition support = AgentDefinition.builder("support")
        .model(model)
        .systemPrompt("先核对订单，再按售后政策处理退款。")
        .tool(lookupOrder)
        .tool(refundOrder)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("lookup_order")
                .requireApproval("refund_order")
                .build())
        .maxStepsPerTurn(12)
        .build();

try (AgentRuntime runtime = AgentRuntime.builder(support)
        .llmClient(client)
        .approvalMode(ApprovalMode.SUSPEND)
        .build()) {
    RunResult result = runtime.openSession("support-dev", principal)
            .prompt("申请退回订单 A123 的运费");
    result.pendingApproval().ifPresent(approvalQueue::publish);
}
```

业务规则（“退款需要审批”、“最多 12 步”）属于 `AgentDefinition`；交互与宿主机制（`ApprovalMode.SUSPEND`、客户端、存储）属于 `AgentRuntime`。

### 1.3 本地开发与单测：一键装配内存 Durable（032）

无需逐项设置六个 SPI，使用 `DurableInfrastructure.inMemory()` 即可快速验证提交、审批挂起与恢复逻辑（仅进程内有效，不提供跨进程重启持久性）：

```java
DurableInfrastructure infra = DurableInfrastructure.inMemory();

try (AgentRuntime runtime = AgentRuntime.builder(support)
        .llmClient(client)
        .infrastructure(infra)
        .approvalMode(ApprovalMode.SUSPEND)
        .build();
     DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
             .autoStart(true)
             .build()) {
    TurnRecord accepted = durable.submit(principal,
            TurnSubmission.builder("support-local-durable", "退回订单 A123 的运费")
                    .idempotencyKey(refundRequestId)
                    .build());
}
```

### 1.4 多实例部署：按一致性边界装配 JDBC（032）

**多实例 Direct**（共享会话、租约、控制平面与审批存储，不自动升级为 Durable）：

```java
try (JdbcCluster cluster = JdbcCluster.builder(dataSource).build();
     AgentRuntime runtime = AgentRuntime.builder(support)
             .llmClient(client)
             .infrastructure(cluster.infrastructure())
             .approvalMode(ApprovalMode.SUSPEND)
             .build()) {
    RunResult result = runtime.openSession("support-direct", principal)
            .prompt("帮我查一下订单 A123");
}
```

**多实例 Durable**（跨进程重启继续执行，显式提交、查询与恢复）：

```java
try (JdbcCluster cluster = JdbcCluster.builder(dataSource).build();
     AgentRuntime runtime = AgentRuntime.builder(support)
             .llmClient(client)
             .infrastructure(cluster.durableInfrastructure())
             .approvalMode(ApprovalMode.SUSPEND)
             .build();
     DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
             .autoStart(true)
             .build()) {
    TurnRecord accepted = durable.submit(principal,
            TurnSubmission.builder("support-durable", "退回订单 A123 的运费")
                    .idempotencyKey(refundRequestId)
                    .build());
    // 前端断连后可通过 getTurnView 查询；审批挂起时调用 resumeApproval；
    // 外部副作用未知时由有权限的操作员调用 reconcileUnknownEffect。
}
```

**复用定义与切换活跃会话的执行方式是两件事。** 已由 Durable 接管的会话遵守既有写入隔离规则；提交幂等键用于请求去重，外部副作用工具仍需透传稳定的调用幂等键或提供对账能力。

---

## 2. 概念分层、字段边界与多 Agent 拓扑

### 2.1 概念按阅读层次组织

不把所有内部名词一次性摊给初学者；文档与 API 严格区分三层，且不因白板上称呼“Agent”而额外造一个冗余的 `Agent` 类（`AgentRuntime` 即运行态 Agent）：

| 阅读层次 | 概念 | 定位 |
|---|---|---|
| **入门必学** | `AgentRuntime`、`AgentSession`、`Turn`（`prompt` / `submit`） | 3 分钟掌握框架基本用法 |
| **按需进阶** | `AgentDefinition`、`AgentProfile`、`RunOptions`、`RuntimeInfrastructure` / `DurableInfrastructure`、`JdbcCluster`、`DurableTurnRuntime` | 复用定义、同会话多角色交接、单次覆盖、多实例与持久化执行 |
| **内核实现** | `EffectiveRunConfig`、`AgentLoop`、`TurnExecutionHost`、`TurnFrame`、Checkpoint、Journal | 包内可见，不向业务代码暴露内部状态机 |

`openhusky-harness` 是构建在框架之上的编码工作台应用，不属于核心概念图。

> 精确语义备忘：一次模型调用是一个 **Step**，一个 **Turn** 可以经历多个 Step。Direct 的一次 Run 可消费后续输入，Durable 的一个 Turn 可跨多次执行尝试接续；不要将 `Run` 与 `Turn` 混为一谈。

### 2.2 `AgentDefinition` 与 `AgentRuntime` 的严格字段切分（单归属）

判定标准：**替换部署环境之后，该配置是否通常应随业务 Agent 一起保留？** 同时检查是否绑定运行资源、请求身份或跨请求可变状态。

| 配置项 | 归属 | 原因 |
|---|---|---|
| `id`（即 `agentId`） | **Definition** | 稳定的逻辑业务 Agent 标识，去除首尾空白后最多 128 个字符 |
| `model`、`systemPrompt`、`systemPromptSupplier`、`temperature`、`maxOutputTokens`、`reasoningEffort`、`cacheRetention`、`cacheKey` | **Definition** | 模型偏好与推理行为 |
| `tools`、`toolProviders`、`serverTools` | **Definition** | Agent 能力声明 |
| `permissionPolicy` | **Definition** | 业务授权规则（“退款需审批”） |
| `contextStrategy`（含 `contextPipeline`） | **Definition** | 上下文压缩与组织策略 |
| `maxStepsPerTurn`、`maxTotalTokensPerRun`、`maxRunDuration`、`toolTimeout` | **Definition** | 单次任务的业务预算 |
| `inputGuardrails`、`outputStreamGuardrails`、`bufferOutputUntilParallelGuardrailsPass` | **Definition** | 业务行为护栏 |
| `profiles`、`defaultProfileId`、`maxHandoffsPerRun` | **Definition** | Agent 内部专家角色与交接规则 |
| `llmClient`、`provider`、`modelBindingResolver` | **Runtime** | 客户端、凭据与环境绑定 |
| `sessionStore`、`leaseManager`、`controlPlane`、`approvalStore`、`turnStore`、`toolExecutionJournal`（及 `infrastructure`） | **Runtime** | 部署基础设施 |
| `instanceId`、`toolExecutor`、`leaseTtl` | **Runtime** | 实例生命周期与执行资源 |
| `quotaPolicy` | **Runtime** | 跨 Run、跨租户的额度与并发治理 |
| `sessionAccessPolicy` | **Runtime** | 宿主所处的身份与租户信任边界 |
| `approvalHandler`、`approvalMode`、`approvalTimeout`、`pendingApprovalPolicy` | **Runtime** | 审批交互方式与会话等待策略 |
| `concurrentRunPolicy`、`interruptGracePeriod` | **Runtime** | 并发调度与中断控制 |
| `eagerToolExecution` | **Runtime** | 执行优化，受实际宿主能力约束 |
| `runOptionsResolver`（兼容 `wakeupRunOptionsResolver`） | **Runtime** | 恢复/唤醒时重新绑定请求资源 |
| `stepInterceptors`、`toolInterceptors`、`eventListeners` | **Runtime（1.0）** | 常见实现（OTel、输出卸载、异步记忆入库）绑定实例状态或外部资源 |

**实现与不可变性约束**：
- `AgentDefinition.Builder` 与 `AgentRuntime.Builder` 共享同一个包内 `DefinitionDraft`，**绝不维护两套默认值、两套校验逻辑或自引用泛型 Builder 继承树**。
- `AgentDefinition` 承诺配置结构不可变、构建阶段**零运行资源副作用**（不建线程池、不拿租约、不碰数据库）；不承诺其中工具或回调对象深度不可变或可序列化。
- 校验分两阶段：Definition 构建时校验角色结构、交接目标与静态声明一致性；Runtime 构建时校验最终工具目录、模型协议与 `llmClient` / `modelBindingResolver` 绑定。
- 现有 `EffectiveRunConfig` 与 `ProfileResolver` 的解析优先级与权限从严合并规则保持不变。

### 2.3 四个核心标识的语义分工

| 标识 | 含义 | 1.0 落地范围 |
|---|---|---|
| `agentId` | 稳定的逻辑业务 Agent 身份（如 `support`） | 来自 `AgentDefinition.id()`（或 `AgentRuntime.Builder.agentId(...)`）；写入新建 `SessionHeader.agentId`，包括同步和后台子 Agent 新建或继承历史的会话。复用会话保留原值。该标识作为 Spring Registry 逻辑名与 OTel Agent 名称默认值（不覆盖显式配置） |
| `instanceId` | 本次运行的节点/Pod 实例标识 | 用于租约持有者、心跳与停机释放 |
| `profileId` | 同一 Agent 内部的专家角色 | 用于同会话 Handoff 与最小权限控制 |
| `sessionId` | 一段独立对话会话的身份 | 会话事实与分支的主键 |

> **安全边界提醒**：1.0 中写入 `SessionHeader.agentId` 用于元数据追踪与观测，**不改变 `SessionAccessPolicy` 当前的租户/用户访问校验语义**，并保持对历史 `agentId == null` 会话的完全兼容。不得假设“换一个 `agentId` 即自动获得数据隔离”。

### 2.4 多 Agent + Durable 的 1.0 拓扑契约

当前 `TurnStore.claimNextRunnable(ownerInstanceId, leaseTtl, nowOverride)` 不按 `agentId` 分区路由，**禁止让多个异构 Agent 的 `DurableTurnRuntime` 共用同一个未分区的 `TurnStore`**（否则 Worker 可能领走属于其他 Agent 的任务）。1.0 明确支持以下拓扑：

| 场景 | 推荐拓扑 | 说明 |
|---|---|---|
| **A. 同业务多角色协作**（售前/售后/退款专家） | **1 个 `AgentRuntime` + `DurableTurnRuntime` + 多 `AgentProfile` Handoff** | 首选方案。共享定义、队列与会话，天然沿用现有 Profile 检查点恢复 |
| **B. 多个独立业务 Agent 均需 Durable** | **各自独立的 `AgentRuntime` + `DurableTurnRuntime` + 独立存储命名空间** | 可共用同一个数据库 / `DataSource`，通过 `JdbcCluster.tablePrefix` 与 `sessionTablePrefix` 严格隔离会话表、审批、任务队列与工具日志。Spring Starter 1.0 自动装配默认 Durable Agent，多独立 Durable Agent 使用显式 Java 装配或独立部署 |
| **C. 异构多 Agent 共享单一 Durable 队列** | **1.0 不支持，留待独立 RFC** | 需独立设计提交时 Agent 路由、领取过滤、幂等隔离、索引与滚动升级 |

[JDBC 离线验收](../cluster/openhusky-cluster-jdbc/src/test/java/dev/openhusky/cluster/jdbc/JdbcDurableTurnRuntimeIntegrationTest.java)在 Handoff 后等待审批时重建集群，验证恢复后的角色、审批和工具日志。分表场景使用同一会话 ID、Turn ID 和幂等键，并在一个业务关闭后继续处理另一个业务的任务。共享队列的反例验证了 `invoices` Worker 能领取并执行 `orders` 会话的任务，即使会话头明确记录了 `orders`。

---

## 3. 1.0 内核与装配收敛范围（P0 / P1）

### 3.1 公开 API 冻结审计（P0）

在 1.0 承诺源码与二进制兼容前，梳理 `core/openhusky-core` 公开面，形成明确分层清单（见 [API 冻结清单](api-freeze-1.0.md)）：
- **稳定业务 API**：普通应用直接使用的核心入口（`AgentRuntime`、`AgentDefinition`、`AgentSession`、`DurableTurnRuntime`、`PermissionPolicy`、`AgentProfile`、`RunOptions`、`RuntimeInfrastructure`、`DurableInfrastructure` 等）。
- **稳定集成 SPI**：供协议、存储、遥测和工具扩展实现（`SessionStore`、`TurnStore`、`ToolExecutionJournal`、`ApprovalStore`、`RunOptionsResolver`、`StepInterceptor`、`ToolInterceptor` 等）。
- **兼容保留 API**：保留二进制/源码兼容，但在 Javadoc 与文档中标注推荐替代（例如统一推荐 `runOptionsResolver`，`wakeupRunOptionsResolver` 标注兼容适配；明确 `durableExecutionBridge()` 与 `DurableExecutionBridge.forRuntime()` 的首选入口；明确 `isNoActionSentinel`、`recordHumanUserTurn`、`emitRuntimeEvent` 属于高级集成能力）。
- **内部实现**：保持包内可见（`AgentLoop`、`TurnExecutionHost`、`TurnFrame`、`EffectiveRunConfig`、`DefinitionDraft` 等）。

### 3.2 030：收敛 `AgentRuntime` 内部职责（P0）

将 [AgentRuntime.java](../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/AgentRuntime.java)（约 1,593 行）中已成组出现的运行态逻辑拆分为三个包内协作者，公开 API 零破坏：

| 包内协作者 | 迁移的状态与行为 | 验收重点 |
|---|---|---|
| `WakeupDispatcher` | 输入投递、空闲唤醒、失败回退与哨兵判断 | 无重复消费，首步拒绝语义不变 |
| `RunRegistry` | 活跃运行登记、步边界停止、优雅排空与停机 | 关闭期间拒绝新任务，既有任务按原规则完成或释放租约 |
| `RuntimeEvents` | 静态/动态事件监听、Inject/HumanTurn 监听注册与分发 | 事件顺序、可见范围与异常隔离保持原样 |

`core.tool` 与 `core.durable` 之间的现有公开包名和序列化格式保持不变，不为了依赖图美观破坏 API。

### 3.3 031A + 031B：共享装配草稿、消除 Spring `probe` 与精简 `AgentDefinition`（P0 + P1）

拆为两个可独立验收的里程碑：

- **031A（P0 — 共享装配与工具过滤）**：
  - 引入包内 `DefinitionDraft`，由 `AgentRuntime.Builder` 持有。
  - 提供窄方法 `AgentRuntime.Builder.filterTools(Predicate<String>)`：过滤已登记静态工具、包装已登记动态 `ToolProvider`（构建期不触发动态解析），保留原有工具顺序、同名覆盖规则，不改变 `AgentProfile` / `ServerTool` / `RunOptions` 行为。
  - 重构 [OpenHuskyAutoConfiguration.java](../integrations/openhusky-spring-boot-starter/src/main/java/dev/openhusky/spring/OpenHuskyAutoConfiguration.java#L895) 工具过滤路径：**配置与自动扫描 → 全局 Customizer → `NamedAgentRuntimeCustomizer` → `builder.filterTools(...)` → 单次 `build()`**。彻底删除临时 `probe` Runtime 及其多余的 `probe.close()` 副作用，现有 MCP / Skills / OTel Customizer 无需改造。
  - 将可前置的校验移到分配默认 `toolExecutor` 之前，避免校验失败后泄漏或无谓创建执行器。

- **031B（P1 — 精简 `AgentDefinition`）**：
  - 在 `DefinitionDraft` 之上暴露不可变 `AgentDefinition`（含 `AgentDefinition.builder(String id)`、`toBuilder()`、`filterTools(...)`）及 `AgentRuntime.builder(AgentDefinition)`。
  - 贯通规范 `agentId`：写入新建 `SessionHeader.agentId`，对接 Spring `OpenHuskyAgentRegistry` 与 OTel 默认 Agent 名称。
  - `AgentDefinition` 中的 Profile 不能携带显式 `LlmClient`。请通过 `AgentRuntime.Builder.modelBindingResolver(...)` 绑定环境依赖。直接调用 `AgentRuntime.Builder.profile(...)` 仍可传入带客户端的 Profile。

### 3.4 032：一致性基础设施组合（P0）

在 `openhusky-core` 提供极简不可变值对象（只依赖核心 SPI，零 JDBC/Spring 依赖）：
- `RuntimeInfrastructure`：`sessionStore`、`leaseManager`、`controlPlane`、`approvalStore`。组合内四项均必填，部分配置仍可使用原逐项设置。
- `DurableInfrastructure`：组合 `RuntimeInfrastructure` + `turnStore` + `toolExecutionJournal`，并提供 `DurableInfrastructure.inMemory()` 和 `inMemory(Clock)`。租约、审批、队列与日志共用时钟。内存 Worker 默认沿用该时钟计算清理期限，显式设置的 Worker 时钟优先。
- 在 [JdbcCluster.java](../cluster/openhusky-cluster-jdbc/src/main/java/dev/openhusky/cluster/jdbc/JdbcCluster.java) 提供 `cluster.infrastructure()` 与 `cluster.durableInfrastructure()`。
- 在 `AgentRuntime.Builder` 提供 `infrastructure(RuntimeInfrastructure)` 与 `infrastructure(DurableInfrastructure)`；同时**保留逐项 SPI 设置**，组合与单项或多个组合之间的同一组件必须引用同一实例，顺序不限。逐项设置以最后一次为准，`toBuilder()` 保留组合约束。冲突时 `build()` 抛出包含组件名的 `IllegalStateException`。
- Worker 显式传入的队列、日志和审批存储须与 Runtime 已绑定的对应实例一致。校验通过后才会关联内存控制平面。
- 强制保证通过 `DurableInfrastructure` 装配时，`turnStore` 同步绑定至 `AgentRuntime`，确保 Direct 写入隔离检查不会静默失效。

**资源所有权表（谁创建、谁关闭）**：

| 资源 | 所有者 |
|---|---|
| 外部 `DataSource`、`LlmClient`、外部 `ExecutorService` | 调用方 / Spring 容器 |
| `JdbcCluster` 创建的 `JdbcRunControlPlane`（及订阅时启动的调度线程） | `JdbcCluster` |
| `RuntimeInfrastructure` / `DurableInfrastructure` | 无独立所有权（仅传递引用） |
| `AgentRuntime` 默认创建的 `toolExecutor` | `AgentRuntime` |
| `DurableTurnRuntime` 的 Worker、Poller、Reaper 与调度线程 | `DurableTurnRuntime` |

局部构建失败时，每个构建器只回收自己本次创建且尚未成功移交的资源，绝不替外部关闭共享的 `JdbcCluster`。Spring Starter 保留单项 Bean 覆盖能力，不重复创建冗余 JDBC 实例。

### 3.5 保持单一主循环

沿用 [RFC-029](rfc/029-unified-agent-loop-and-execution-host.md) 边界：[AgentLoop.runTurn](../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/AgentLoop.java#L381) 统一处理输入、模型调用、工具执行和后续路由（`PROCESS_INPUT → CALL_MODEL → EXECUTE_TOOLS → ROUTE_AFTER_TOOLS`）。Direct 与 Durable 各自通过包内 `TurnExecutionHost` 承接宿主差异，外部调度器通过 `DurableExecutionBridge` 推进内核。

---

## 4. 明确暂缓项（不进入 1.0 必做范围）

1.0 以「概念极简、契约可信」为最高目标。以下 4 项明确留待 1.0 之后由真实需求驱动：

| 暂缓项 | 暂缓理由与当前替代方案 | 未来重新触发条件 |
|---|---|---|
| **033 `AgentExtension`** | 现有 `OpenHuskyOtel.install(runtimeBuilder, ...)` 与 `OpenHuskyOtel.install(durableBuilder, ...)` 显式双端安装足够直观，避免引入资源关闭顺序、双端认知落差与 `toBuilder()` 状态共享复杂度 | 出现多个跨模块、需复用且无资源所有权歧义的组合扩展诉求 |
| **034 `Harness SDK`** | 仓库已有 18 个发布模块；单工作区绑定与多租户服务存在 API 引导张力。现阶段通过已有 Toolkit（`SandboxToolkit`/`SkillToolkit`/`McpToolkit`）+ 独立示例复用 | 除 Coding Workbench 外出现第二个独立真实应用，明确区分静态能力与按请求绑定 |
| **035 `ExecutionCapabilities`** | 业务调用方在编译期已区分 `session.prompt` 与 `durable.submit`；1.0 通过清晰能力对照表 + 调用前 fail-fast 报错保证透明 | 至少两个协议/UI 适配器（AG-UI / DevUI / A2A）出现重复的运行时能力协商逻辑 |
| **异构多 Agent 共享 Durable 队列** | 涉及 `TurnStore` 路由字段、领取过滤、索引、滚动升级等持久化协议变更 | 真实多 Agent 集群共享队列需求明确后以独立 RFC 推进 |

### 附：Direct 与 Durable 1.0 能力对照（透明契约）

| 调用方关心的问题 | Direct | Durable 当前边界 |
|---|---|---|
| 如何获得结果 | `prompt` 同步返回 `RunResult` | `submit` 返回 `TurnRecord`，按 `turnId` 查询或观察 |
| 进程退出后怎么办 | 已持久化会话可读回，普通执行栈不自动恢复 | 兼容 Worker 依据已提交事实与检查点接续任务 |
| 能否等待人工审批 | 支持；跨实例恢复依赖共享存储与控制平面 | 持久化挂起与决议，决议后恢复执行 |
| 能否使用结构化输出 | 支持 `promptStructured` | 当前拒绝 `submitStructured`（调用前明确报错） |
| 流式生成中提前启动工具 | 显式启用且满足条件时支持 | 当前禁用推测执行 |
| 能否恢复整个 Flow | 单次调用不保存流程进度 | 单个 Turn 恢复不覆盖 Flow 节点与汇合状态 |

---

## 5. 1.0 交付顺序、验收与兼容

### 5.1 交付清单

| 顺序 | 交付项 | 优先级 | 退出标准 |
|---|---|---|---|
| 1 | **公开 API 冻结审计** | P0 | 输出 `core` 公开 API 分层清单（稳定 API / SPI / 兼容 / 内部），统一推荐入口文档与 Javadoc，零破坏性变更 |
| 2 | **030 `AgentRuntime` 职责收敛** | P0 | 提取 `WakeupDispatcher`、`RunRegistry`、`RuntimeEvents`；既有单测与 Direct/Durable 对照测试全绿 |
| 3 | **031A 共享装配与工具过滤** | P0 | 引入 `DefinitionDraft` 与 `filterTools`；Spring 删除 `probe` Runtime，单次构建通过全局/具名 Customizer 与动态提供者测试 |
| 4 | **031B 精简 `AgentDefinition`** | P1 | 不可变 `AgentDefinition` 与 `AgentRuntime.builder(def)` 复用 `DefinitionDraft`；贯通 `agentId` 至新会话、Spring Registry 与 OTel 默认值；历史 `agentId == null` 会话完全兼容 |
| 5 | **032 基础设施组合** | P0 | `RuntimeInfrastructure`、`DurableInfrastructure`（含 `inMemory()`）、`JdbcCluster.infrastructure()` / `durableInfrastructure()`；冲突装配明确报错；验证 Direct 写入隔离、资源关闭顺序与 Spring 单项 Bean 覆盖 |
| 6 | **多 Agent + Durable 契约与验收** | P0 | 文档与集成测试覆盖 Profile Handoff、分表隔离拓扑，验证不支持的混用边界 |

### 5.2 四个验收应用与测试基线

1. **最短 Java 示例**：一个工具、一条权限规则、一段对话，零框架依赖。
2. **Spring 多 Agent 服务**：MCP、Skills、OTel、工具过滤（单次构建）、默认 Agent、优雅关闭全通过。
3. **售后退款 Durable 服务**：内存（`DurableInfrastructure.inMemory()`）切到 JDBC（`cluster.durableInfrastructure()`）只换基础设施，覆盖审批挂起、重启恢复、重复提交、租约接管与未知外部副作用对账。
4. **Coding Workbench（`openhusky-harness`）**：复杂组合、沙箱、技能与输出卸载无功能退化。

工程硬标准：
- 行为基线：复用 [DirectVsDurableParityTest](../core/openhusky-core/src/test/java/dev/openhusky/core/runtime/DirectVsDurableParityTest.java) 与故障注入测试 [DurableTurnEngineFaultInjectionTest](../core/openhusky-core/src/test/java/dev/openhusky/core/durable/DurableTurnEngineFaultInjectionTest.java)、[JdbcDurableTurnRuntimeIntegrationTest](../cluster/openhusky-cluster-jdbc/src/test/java/dev/openhusky/cluster/jdbc/JdbcDurableTurnRuntimeIntegrationTest.java)。
- 离线与架构守卫：在 JDK 17（及 CI JDK 21）上通过 `./mvnw -B -ntp test` 与全部 ArchUnit 守卫测试，新代码严格遵守 Java 17 基线与 `HuskyExecutors` 约束。
- 零额外开销：Direct 路径不增加任何数据库往返、检查点编码或后台任务；构建 `AgentDefinition` 不初始化任何运行资源。

### 5.3 兼容与回滚

- 既有 `builder()`、`toBuilder()`、逐项 SPI、Spring 配置、事件名、会话格式、工具幂等键与 V5 表结构保持不变。四个主循环检查点已[更名](../CHANGELOG.md#breaking-changes)，新旧 Worker 不能混用同一队列。
- 回滚 Durable 部署时，先停止新任务进入并排空/让出在途任务，确认目标版本兼容当前 V5 存储协议与工具集后再接管；回滚不能撤销已执行的外部副作用，也不能把未知结果任务重置为直接重试。

---

## 6. 长期评审守门标准

后续每一个面向 1.0 及 1.x 的 RFC，落地前用四个问题守门：

1. **是否让「3 概念 / 2 方式 / 1 循环」的白板图更容易理解？** 如果只是内部看上去统一，却逼业务开发者多学一个名词，应留在包内。
2. **接入一个业务工具，需要认识几个概念？** 最短路径永远保持为 `AgentRuntime`、工具、权限和 `AgentSession`。
3. **替换运行环境，需要改动哪些业务代码？** 内存切 JDBC 只换基础设施；Direct 切 Durable 显式改提交与结果处理，业务定义、工具与审批规则不动。
4. **新增一个能力，需要修改主循环吗？** 优先复用工具、策略、拦截器、事件或存储 SPI；只有改变模型与工具之间的推进规则，才进入共享循环评审。
