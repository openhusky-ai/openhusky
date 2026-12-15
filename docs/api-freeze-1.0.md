# OpenHusky 1.0 公开 API 冻结清单

Stage C（032）在 Stage B 的 `AgentDefinition` 基础上新增 `RuntimeInfrastructure`、`DurableInfrastructure`。`core/openhusky-core` 0.7.2-SNAPSHOT 的 `dev.openhusky.core` 共 18 个包、170 个公开顶层类型，其中 `runtime` 26 个、`durable` 45 个。公开嵌套类型、构造器、重载、常量及 record 组件随所属类型归类，下文单列例外和关键方法。兼容保留不表示计划删除。

1.0 冻结前，四个公开的 `ContinuationPhase` 常量已按 [RFC-029](rfc/029-unified-agent-loop-and-execution-host.md) 的主循环动作重新命名。引用这些常量的代码需要更新并重新编译。JDBC 存储值、恢复事件与追踪属性同步变化，详见[名称对照表](../CHANGELOG.md#breaking-changes)。[RFC-028](rfc/028-lightweight-durable-turn-runtime.md) V5 表结构、会话格式与工具幂等键保持不变。

## 1. 稳定业务 API

| 场景 | 类型和关键入口 |
|---|---|
| 可复用定义 | `AgentDefinition.builder(String id)` 要求非空白标识，去除首尾空白后最多 128 个字符。`Builder.build()` 校验角色、交接和静态工具声明，不接受携带显式 `LlmClient` 的 Profile。环境绑定使用 `AgentRuntime.Builder.modelBindingResolver(...)`。`id()`、`model()`（同 `modelSpec()`）及[其余定义字段](architecture-towards-1.0.md#22-agentdefinition-与-agentruntime-的严格字段切分单归属)提供只读访问。`toBuilder()` 复制配置结构，工具、策略与回调对象共享。 |
| 工具筛选 | `AgentDefinition.filterTools(Predicate<String>)` 返回新定义。两个 Builder 的同名方法原地筛选已登记的根工具，静态工具保留顺序和同名覆盖规则，动态提供者在解析时筛选。后续登记的工具、角色自有工具、`ServerTool` 与 `RunOptions` 不受影响。 |
| 逻辑标识 | `AgentRuntime.Builder.agentId(String)` 设置逻辑标识。`AgentRuntime.agentId()`、`AgentRuntime.Builder.agentId()`、`DurableTurnRuntime.Builder.agentId()` 在未指定时返回 `null`。`toBuilder()` 保留逻辑标识，实例标识仍由新运行时分配或显式指定。 |
| 运行时装配与生命周期 | `AgentRuntime.builder()`、`AgentRuntime.builder(AgentDefinition)`、`toBuilder()`、`Builder.build()`、`openSession()`、`listSessions()`、`isShuttingDown()`、`shutdownGracefully()`、`close()`。优雅停机拒绝新运行，在步边界排空，超时后协作中止。即便释放租约失败，关闭时仍回收自建工具执行器，外部执行器由调用方管理。 |
| 基础设施 | `dev.openhusky.core.runtime.RuntimeInfrastructure` 提供 `builder()`、`inMemory()` 和 record 构造器。`sessionStore`、`leaseManager`、`controlPlane`、`approvalStore` 四项均必填，仅需部分组件时可沿用逐项设置。 |
| Durable 基础设施 | 同包 `DurableInfrastructure.builder(RuntimeInfrastructure)` 和 record 构造器要求 `runtime`、`turnStore`、`toolExecutionJournal` 非空。`inMemory()` 与 `inMemory(Clock)` 创建独立的进程内存储，共用会话、租约、审批与时钟。Worker 构建时连接控制平面，进程退出即丢失数据。 |
| 组合入口 | `AgentRuntime.Builder.infrastructure(RuntimeInfrastructure)` 仅绑定四项基础组件。`infrastructure(DurableInfrastructure)` 还绑定队列和工具日志，`DurableTurnRuntime.builder(runtime)` 直接复用。组合不启动 Worker。 |
| JDBC 装配 | `openhusky-cluster-jdbc` 的 `JdbcCluster.infrastructure()` 与 `durableInfrastructure()` 复用当前集群各项存储，关闭后调用抛出 `IllegalStateException`。 |
| Direct 会话 | `AgentSession.prompt()`、`promptStructured()`、`subscribe()`、`steer()`、`followUp()`、`inject()`、`abort()`、`resumeApproval()`、`cancelPendingApproval()`、模型与权限设置、`history()`、`projectedState()`、`compactNow()`、`fork()`、`rewindTo()`。 |
| 单次执行与结果 | `RunOptions`、`RunResult`、`RunTerminationReason`、`StructuredOutputOptions`、`StructuredRunResult`、`StructuredOutputException`、`PendingApprovalInfo`、`AbortCause`、`CancelTiming`。 |
| 策略与身份 | `Principal`、`AgentProfile`、`PermissionPolicy`、`ApprovalDecision`、`ApprovalMode`、`PendingApprovalPolicy`、`ConcurrentRunPolicy`、`SessionAccessPolicy`。调用方可处理 `PendingApprovalConflictException`、`RuntimeShuttingDownException`、`SessionAccessDeniedException`、`SessionBusyException`、`QuotaExceededException`。 |
| Durable 任务 | `DurableTurnRuntime.builder(runtime)`、`start()`、`submit()`、`getTurn()`、`getTurnView()`、`listTurns()`、`awaitCompletion()`、`steerTurn()`、`injectTurn()`、`cancelTurn()`、`resumeApproval()`、`shutdownGracefully()`、`close()`。使用 `TurnSubmission`、`TurnQuotas`、`TurnRecord`、`TurnStatus`，对外展示优先用 `TurnView`。 |
| 未知副作用与错误 | `listUnknownEffects()`、`reconcileUnknownEffect()` 使用 `UnknownEffectInfo`、`ReconciliationResolution`、`ReconciliationResolutionType`、`ReconciliationOutcome`。错误包括 `DurableException`、`DurableInfrastructureException`、`DurableSessionConflictException`、`SessionQuarantinedException`、`TurnIdempotencyConflictException`、`ReconciliationDeniedException`、`StaleTurnOwnershipException`。 |
| 工具与计划 | `Tool`、`ToolParam`、`ToolResult`、`ToolContextKey`、`HandoffTool`、`PlanToolkit`、`PlanSnapshot`、`PlanStep`、`PlanStepStatus`。 |
| 制品 | `ArtifactToolkit`、`ArtifactScope`、`ArtifactVisibility`、`ArtifactPutRequest`、`ArtifactListQuery`、`ArtifactMetadata`、`ArtifactSlice`、`ArtifactException`、`ArtifactTooLargeException`。 |
| 知识与记忆 | `KnowledgeToolkit`、`KnowledgeRequest`、`KnowledgeChunk`、`Citation`、`MemoryToolkit`、`MemoryScope`、`MemoryPutRequest`、`MemoryQuery`、`MemoryRecord`。 |
| 调度 | `ScheduleToolkit`、`ScheduleRecord`、`ScheduleKind`、`ScheduleStatus`、`ScheduleDeliveryMode`、`ScheduleQuotas`、`OverlapPolicy`、`CronExpression`、`TimerCondition`。 |
| 子任务 | `SubagentTool`、`SubagentControlToolkit`、`SubagentDeliveryMode`、`ParentClosePolicy`、`BackgroundTaskRecord`、`BackgroundTaskStatus`。 |

## 2. 稳定集成 SPI

| 集成边界 | 类型和关键入口 |
|---|---|
| 运行配置 | `ModelBindingResolver.resolve()` 恢复模型绑定。`RunOptionsResolver.resolve(ResolveContext)` 解析唤醒或 Durable 执行配置。优先使用 `AgentRuntime.Builder.runOptionsResolver()`，Durable 可单独覆盖。宿主可通过 `AgentSession.restoreModelBinding()`、`promptWithParentSignal()` 传递绑定及取消信号。 |
| 监听与高级集成 | `AgentEvent`、`EventContext`、`Builder.eventListener()`、`addEventListener()`、`addInjectListener()`、`addHumanTurnListener()`。Direct 运行事件依次通知本次调用、会话订阅者、静态及动态运行时监听器。动态注册关闭句柄后移除，`eventListeners()` 和 `toBuilder()` 只包含静态监听器。 |
| 唤醒 | `AgentRuntime.deliverInject()` 只报告是否提交了异步唤醒，`deliverInjectAsync()` 返回 `WakeupOutcome`。等待审批时保留输入。停机仍允许仅入队。未领取的命令保持去重，首步前暂时失败允许已领取的触发命令重试，永久失败提交该命令，两种情况均退回同批其他输入。 |
| 租约与控制 | `SessionStore` 来自 `openhusky-session`。本模块提供 `SessionLeaseManager`、`SessionLease`、`RunControlPlane` 及 `InMemoryRunControlPlane`、`InMemorySessionLeaseManager`。按命令 ID 幂等发布，按代次领取、提交和释放，Durable 定向操作还需校验执行实例。 |
| Durable 执行与观测 | 编排器首选 `AgentRuntime.durableExecutionBridge()`，通过 `DurableExecutionBridge.executeTurn(ExecutionRequest)` 获取 `ExecutionOutcome` 和 `OutcomeKind`，调用方持有租约并提交结果。`DurableTurnRuntime` 提供 `addObserver()`、`notifyStaleWriterRejected()`、`processNextTurnOnce()`、`reclaimStaleOnce()`、`purgeExpiredOnce()`。扩展点为 `DurableTurnObserver`、`AdmissionInputSanitizer`、`TurnReconciliationPolicy`。 |
| Durable 存储 | `TurnStore.submit()`、`claimNextRunnable()`、`renewHeartbeat()`、`updateCheckpoint()`、`markTerminal()` 等，`ToolExecutionJournal.recordDispatched()`、`recordFinishedAtomic()`、`reconcile()`，`ApprovalStore.recordDecision()`、`markApplied()`，以及 `InMemoryTurnStore`、`InMemoryToolExecutionJournal`、`InMemoryApprovalStore`。 |
| 存储协议与工具恢复 | `ClaimedTurn`、`DurableOwnership`、`ContinuationCheckpoint`、`ContinuationPhase`、`GuardrailDecision`、`TurnStoreMetrics`、`DurableApprovalRecord`、`ApprovalDecisionKind`、`ToolInvocationId`、`ToolRecoveryPolicy`、`JournalEntry`、`JournalEntryStatus`、`JournalResultPayload`、`JournalCommitResult`、`HandoffCommitSpec`、`ReconciliationAuditEntry`、`DurableJsonCodec`、`DurableErrorSanitizer`、`DurableSessionAdoptionGuard`。 |
| 工具与审批 | `AgentTool.spec()`、`AgentTool.execute()`、`AgentTool.recoveryPolicy()`、`ToolProvider.resolve()`、`ToolResolutionContext`、`ToolContext.idempotencyKey()`、`ToolExecutionMode`、`AnnotatedToolScanner`、`ApprovalDecision.Handler`、`JsonSchemaGenerator`。 |
| 上下文 | `ContextStrategy.prepare()`、`ContextPipeline`、`TokenEstimator`、`HeuristicTokenEstimator`、`StructuredCompactor`、`CompactionCutPoint`、`ToolPairSanitizer`。 |
| 拦截与配额 | `StepInterceptor.intercept()`、`ToolInterceptor.intercept()`、`DoomLoopGuardInterceptor`、`OutputOffloadToolInterceptor`、`QuotaPolicy`、`InMemoryTenantQuotaPolicy`。 |
| 输入输出检查 | `InputGuardrail`、`OutputStreamGuardrail`、`GuardrailAction`、`GuardrailDirection`、`KeywordBlocklistGuardrail`、`RegexPiiGuardrail`、`SlidingWindowBatchOutputGuardrail`。 |
| 制品、检索与记忆 | `ArtifactStore`、`ArtifactSliceReader`、`InMemoryArtifactStore`、`LocalFileArtifactStore`、`KnowledgeRetriever`、`MemoryStore`、`InMemoryMemoryStore`、`MemoryExtractor`、`MemoryQueryScorer`、`AsyncMemoryIngestionListener`。 |
| 调度与后台任务 | `ScheduleStore`、`InMemoryScheduleStore`、`ScheduleDispatcher`、`TimeContextInterceptor`、`BackgroundTaskStore`、`InMemoryBackgroundTaskStore`、`BackgroundSubagentManager`。 |

**高级集成方法**仅供宿主补充运行时信号。`isNoActionSentinel()` 识别文本末尾的静默标记，实际静默结果看 `WakeupOutcome.suppressedNoAction()`。`recordHumanUserTurn()` 通知真人输入监听器，常规会话无需重复调用。`emitRuntimeEvent()` 只通知运行时监听器。三者均不追加会话历史。

## 3. 兼容保留 API

| 保留入口 | 新代码推荐 |
|---|---|
| `WakeupRunOptionsResolver`、`wakeupRunOptionsResolver()` 及同名 Builder 设置 | 使用 `RunOptionsResolver` 和 `runOptionsResolver()`。统一解析器优先，旧接口通过 `fromWakeupResolver()` 适配，只接收会话、主体、来源和元数据。旧 getter 只返回显式配置的旧解析器。 |
| `DurableExecutionBridge.forRuntime(runtime)` | 使用 `runtime.durableExecutionBridge()`。两个入口都创建新桥。业务提交使用 `DurableTurnRuntime.submit()`。 |
| `DurableTurnRuntime.submitStructured()` | 当前固定抛出 `UnsupportedOperationException`。结构化结果用 Direct 的 `AgentSession.promptStructured()`，需要 Durable 时提交普通任务。 |
| `AgentRuntime`、`RunOptions` 及各自 Builder 的 `contextPipeline()` | 使用 `contextStrategy()`。自定义策略可能使旧 getter 返回 `null`。 |
| `ToolContext.ATTR_PROJECTED_STATE`、旧版 `ToolContext` 与 `StepInterceptor.Context` 短构造器 | 通过 `state()`、`stateValue()` 读状态，构造时优先使用完整 record 参数。 |
| `SubagentTool.isLegacySubagentSessionId()`，未带执行实例的 Durable 定向操作 | 子会话使用 `isSubagentSession(header)`。取消、审批恢复以及定向控制优先使用传入已授权 `executionIncarnation` 的重载。 |

## 4. 包内内部实现

`runtime` 的 `AgentLoop`、`TurnExecutionHost`、`TurnFrame`、`EffectiveRunConfig`、`DurableTurnHost`、`SessionLeaseRunner`、`ControlPlaneBridge`、模型与工具执行器均不对外开放。包内 `DefinitionDraft` 统一维护定义默认值、集合副本、工具筛选和结构校验。运行时构建时校验最终工具目录与角色模型绑定，通过后才分配默认工具执行器。030 提取的 `WakeupDispatcher` 负责投递与失败回退，`RunRegistry` 管理活跃运行与停机，`RuntimeEvents` 管理监听器与异常隔离。外部代码继续使用 `AgentRuntime`。

## 装配与回滚

`AgentRuntime.builder(definition)` 从隔离副本开始，后续设置仅影响该 Builder。Direct 与 Durable 只在创建新会话时写入 `SessionHeader.agentId`。既有会话保留原值（含 `null`），租户、用户访问策略及租约所有者语义不变，无需回填数据。

Spring 自动装配先使用注册名（单 Agent 为 `default`）设置逻辑标识，再依次应用全局和具名 Customizer，允许覆盖标识。按工具模式筛选后只构建一次。`OpenHuskyOtel.install(...)` 优先使用显式名称，缺省时读取安装时的 Builder 逻辑标识，因此应先设置标识再安装。Spring 单 Agent 沿用 `openhusky.otel.agent-name` 及其原默认值 `openhusky-agent`，多 Agent 可通过 `openhusky.agents.<name>.otel-agent-name` 覆盖。

### 组合与隔离

同一 Builder 可重复传入组合，也可混用 `sessionStore(...)`、`leaseManager(...)`、`controlPlane(...)`、`approvalStore(...)`、`turnStore(...)`、`toolExecutionJournal(...)`。组合覆盖的每一项必须是同一实例，顺序不限。引用冲突或显式清空时，`build()` 抛出含组件名的 `IllegalStateException`。逐项装配以最后一次设置为准。`toBuilder()` 保留组合绑定约束，普通逐项组件仍可覆盖。自定义组合由调用方保证所有组件指向同一存储命名空间。

Direct 与 Durable 共用会话时，使用 `DurableInfrastructure` 或在 `AgentRuntime` 上配置同一 `TurnStore`。Worker 设置的队列、审批存储和工具日志必须与 Runtime 已经绑定的对应实例一致。只在 Durable Builder 上配置不会启用 Direct 侧模式检查。已接管的会话拒绝 Direct 写入，即使任务已完成。通过 `getTurnView` 观察状态，使用 `DurableTurnObserver` 监听执行与恢复事件。

[1.0 拓扑契约](architecture-towards-1.0.md#24-多-agent--durable-的-10-拓扑契约)支持两种部署方式。

- 同一业务的多角色共用一个运行时与队列，使用 `AgentProfile` Handoff。重启后从检查点恢复当前角色和审批。
- 独立业务各自构建运行时与 Worker。共用 `DataSource` 时，每个业务的 `tablePrefix` 和 `sessionTablePrefix` 都要隔离。后者未设置时沿用前者。`agentId` 用于追踪，领取任务时不按它过滤，异构 Agent 禁止共享未分区队列。

### Spring 与资源生命周期

Spring 可提供一个组合 Bean，Starter 将其组件作为借用引用暴露给各 SPI，已有单项 Bean 继续生效，与组合重叠时必须引用相同实例。自定义 `AgentRuntime` Bean 也须完整绑定组合中的每个实例。缺省仍按单项条件装配。只有 `openhusky.durable.enabled=true` 才为默认 Agent 装配 Durable Worker。多个独立 Durable Agent 用显式 Java 装配或独立部署。

组合不持有资源所有权。先关闭 `DurableTurnRuntime`，再关闭 `AgentRuntime`，最后由集群所有者关闭 `JdbcCluster` 及其控制平面。外部客户端、执行器与数据源仍由调用方或容器管理。运行时构建失败不关闭外部集群。

开发环境切换检查点命名版本时使用独立空库，并保留原库供回滚。新增命名空间要先准备对应前缀的表与索引，改前缀不会转移旧数据。回滚前先停止接收新任务，排空或让出在途任务，确认目标版本兼容 V5 与工具集。可恢复原六项设置，保持存储与前缀不变。未知副作用仍需对账。

## 提交前 Javadoc 回归检查

在仓库根目录执行以下检查，覆盖相对 HEAD 修改和新增的生产 Java 文件。公共 API 的 Javadoc 使用英文，普通实现注释不受影响。

```bash
python3 - <<'CHECK_JAVADOC'
import re
import subprocess
from pathlib import Path

changed = subprocess.check_output(["git", "diff", "--name-only", "--diff-filter=ACMR", "HEAD"], text=True)
added = subprocess.check_output(["git", "ls-files", "--others", "--exclude-standard"], text=True)
files = [Path(p) for p in (changed + added).splitlines() if "/src/main/" in p and p.endswith(".java")]
assert files, "No changed Java sources to check"
for path in files:
    for comment in re.findall(r"/\*\*.*?\*/", path.read_text(encoding="utf-8"), re.S):
        assert not re.search(r"[\u3400-\u9fff]", comment), (path, comment)
print(f"Checked Javadoc in {len(files)} Java files")
CHECK_JAVADOC
```
