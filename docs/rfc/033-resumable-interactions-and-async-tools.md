# RFC-033 可恢复交互与异步工具

- **状态**　用户已批准含可选 A2A 的完整方案。Neon 已完成两轮设计审阅，初审 6 项阻塞意见均已关闭。实现及独立验收已完成，默认关闭。见[接入指南和实测范围](../guides/rfc-033-interactions-verification.md#6-本次验收记录)。
- **范围**　Java 17+，复用 [RFC-028](028-lightweight-durable-turn-runtime.md) 的队列与日志、[RFC-029](029-unified-agent-loop-and-execution-host.md) 的统一执行循环、[RFC-030](030-durable-wakeup-seam-and-jdbc-polling-optimization.md) 和 [RFC-031](031-redis-hybrid-cluster-overlay.md) 的唤醒通道。零新增依赖，无需另部署消息队列。

## 1. 用户能得到什么

一位用户要求退货。查到三笔订单后，Agent 留下一张有订单选项和原因栏的表单。用户关闭网页，第二天从另一台设备填好表单。原任务拿到答案，按原权限规则请求退款审批。审批通过后，物流平台受理取件，二十分钟后才返回预约号。期间服务可以重启，另一个节点可以接手，用户无需重新描述需求。

| 现在需要什么 | 谁能提供 | 交付后发生什么 |
|---|---|---|
| 补充订单、原因等资料 | 经授权的原用户 | 成为提问工具的结果，Agent 继续处理 |
| 批准退款或修改金额 | 现有审批流程 | 按当前策略复核后才允许执行 |
| 物流平台的预约号 | 宿主验证过的指定服务 | 成为原异步工具的结果，无需模型轮询物流平台 |
| 发单后无法确认是否已受理 | 有权处理未知副作用的操作员 | 按 RFC-028 对账，不凭超时认定失败并再次下单 |

用户回答只提供数据。对订单归属、金额、库存等业务事实，后续工具必须重新核验。上传证件、密码、授权码等敏感输入留给宿主专用页面处理，只回传可公开给模型的引用。

### 1.1 已确认的设计取舍

1. 默认关闭。开启后只在 Durable Turn 中支持等待。单机可使用内存 Durable，进程退出会丢失状态。跨进程、跨节点恢复须用共享 JDBC 持久化。Direct 的普通聊天、审批、修改参数和即时工具保持原行为。
2. 一个 Turn 同时只有一个待处理请求。默认最多等 24 小时，受宿主设置的任务总时限约束。挂起释放执行线程、会话物理租约、推理配额，不占模型连接，保留逻辑队头。同会话后来的普通消息在后面排队，不能充当答案。另开会话可以独立工作。
3. 答案结束原工具调用。框架不保存 Java 栈，也不重新执行提问工具。需要分两段执行的业务拆成“采集资料”和“执行操作”两个工具。一次回答多个字段可以减少往返。
4. 只有支持按键幂等受理的外部服务，或提供同等保证的业务适配器，才能接自动发单。上游重复投递不导致第二次业务受理的保证依赖该契约。取消本地等待不会撤销已经受理的订单。
5. 一并提供可独立开启的 A2A 任务状态、问答和审批接口（§6.3）。代价是任务表需增加一个服务端绑定字段。无需跨节点逐字推送。
6. 不引入工作流引擎、任意信号总线、通用 Webhook 服务或表单设计器。既有审批和未知副作用对账各自保留入口、身份和审计语义。

### 1.2 同一次退货如何恢复

| 时间 | 发生的事 | 运行时动作 |
|---|---|---|
| 周一 16:00 | 查到三笔订单，用户尚未选择 | 提问工具留下表单，提交等待记录后释放执行资源 |
| 周二 09:00 | 用户选了订单 B | 在另一节点校验并接收答案。原提问工具完成，模型据此提出退款，重新检查权限 |
| 周二 09:05 | 获得必要审批，提交物流预约 | 保存预约请求后才发给物流服务。此时用户可以离线 |
| 周二 09:25 | 物流服务回传预约号两次 | 两次相同提交只接收一份结果。模型拿到预约号后给出总结 |

等待期间不会持续调用模型，也没有为每笔订单单独启动轮询。数据库仍有集群级的到期和故障补查。若外部服务无法确认订单是否生效，先交给有权限的人核对，避免再次下单。

## 2. Java 对标与本项目选择

| 参考实现 | 可验证的行为 | OpenHusky 的决定 |
|---|---|---|
| AgentScope Java 2.0.5 [ToolSuspendException](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-core/src/main/java/io/agentscope/core/tool/ToolSuspendException.java#L19) | 工具可请求由外部执行，框架暴露待处理结果并等待补交 | 提供显式可等待工具类型。挂起期间不写占位工具消息，维持本项目单批完整配对 |
| AgentScope Java 2.1.0-beta2 **预发布** [DurableTurn](https://github.com/agentscope-ai/agentscope-java/blob/v2.1.0-beta2/agentscope-durable/durable-runtime/src/main/java/io/agentscope/durable/DurableTurn.java#L190) 和 [交互说明](https://java.agentscope.io/v2.1.0-beta2/en/docs/durable/core/interactions) | 区分请求 ID、交互 ID、审批、工具结果与信号，回执表示已受理 | 分开请求身份与提交幂等键，支持查待办。沿用 Turn 队头和工具调用身份，限制为明确的两类等待 |
| Google ADK Java 2.0.1 [RequestInput](https://github.com/google/adk-java/blob/v2.0.1/core/src/main/java/com/google/adk/workflow/RequestInput.java#L35) | 工作流节点以 interruptId、问题、载荷和响应 Schema 请求输入，同 ID 的函数响应继续流程 | 将提问放在普通工具批次，表单只支持有限字段，服务端按持久化约束校验 |
| Google ADK Java 2.0.1 [LongRunningFunctionTool](https://github.com/google/adk-java/blob/v2.0.1/core/src/main/java/com/google/adk/tools/LongRunningFunctionTool.java#L24) | 显式声明异步返回结果的函数工具 | 将本地准备、外部发单、接收结果分开，各有独立的失败处理 |

这些 Java 接口能说明交互方式。下面的数据库事务、租约、重放与恢复保证由 OpenHusky 自己实现和验证。

## 3. 开发者接入

### 3.1 工具和宿主

`AgentDefinition` 仅声明工具及其业务绑定 ID。不可变 `interactionConfig(...)` 仅置于 `AgentRuntime.Builder`，随运行环境注入开关、时限、适配器、回调授权与输入防护。定义复制及 toBuilder 不携带这些运行时资源。以下是建议签名，省略构造校验。

```java
interface InteractionTool extends AgentTool {
    InteractionKind kind();  // USER 或 EXTERNAL，在工具注册时确定
    default String adapterId() { return null; }  // EXTERNAL 必须覆盖
    InteractionPlan prepare(ToolContext context, Map<String, Object> effectiveArgs);
    // 默认 execute 拒绝直接执行，由 Durable 的执行器识别该类型。
}
sealed interface InteractionPlan permits Question, ExternalJob {}
record Question(String prompt, List<Field> fields, Duration ttl) implements InteractionPlan {}
record ExternalJob(String adapterId, JsonNode payload, Duration ttl) implements InteractionPlan {}

interface ExternalJobAdapter {
    DispatchOutcome submit(DispatchRequest request, AbortSignal signal);
}
```

- 提供可显式注册的 `AskUserTool`，默认名 `ask_user`，ToolSpec 接受 §3.2 的 prompt 和 fields，不接受 TTL、回调地址、身份或工具名。宿主可只注册业务专用提问工具，例如依据已经核验的订单生成候选项。普通 AgentTool 签名不变。
- `InteractionTool` 必须顺序执行，关闭 eager 和成功即结束。Direct 或未启用时从模型、动态目录和 RFC-032 搜索候选中排除，猜名调用返回不支持，不能进入 prepare 或发单。开启时仍走重名检测、Profile、工具过滤、参数校验、权限与审批。提问工具可声明只读，外部工具固定按写操作处理，禁止以模型参数选择服务、URL 或凭证。
- prepare 只构造不可变计划，禁止外部副作用。执行器按原工具超时运行准备阶段，失败按原工具错误返回。宿主注册的外部工具固定绑定一个 adapterId，运行时校验计划的类型和绑定一致，USER 工具绝不能产生外部任务。无论开关如何，拒绝重复注册和非法工具声明。关闭时允许预注册工具和适配器，不检查缺失的适配器与回调策略，不调用适配器。开启时在构建或动态解析时检查绑定，缺少适配器或授权策略立即拒绝。
- 每次解析 ResolvedToolCatalog 显式传入 `durableMode && enabled && authenticated`。不符合时先排除 InteractionTool，覆盖静态缓存快路径、Profile、动态工具、extraTools、重试、压缩和 RFC-032 原生声明。不得原地修改共享静态目录。Direct 的 A2A 自动生成 AgentCard 同样过滤。
- `DispatchRequest` 包含 interactionId、turnId、durableIdempotencyKey、过期时间、租户及业务载荷。凭证由适配器自行获取。定义三种返回值，已受理、明确拒绝且未发生副作用、结果不确定。只有回调能提交最终业务结果。发单线程不得等待业务完成。

建议使用方式如下，业务示例省略常规模型、存储和工具注册代码。

```java
var config = InteractionConfig.builder()
    .enabled(true)
    .adapter("pickup", pickupAdapter)
    .callbackPolicy(verifiedPickupServicePolicy)
    .build();
var runtime = AgentRuntime.builder().interactionConfig(config)
    .tool(new AskUserTool()).tool(new BookPickupTool()).build();

// 查询和提交来自已认证的用户。提交成功只表示数据库已接收。
var question = durable.pendingInteraction(user, turnId).orElseThrow();
var receipt = durable.answer(user, turnId, question.interactionId(), requestId, answer);

// 宿主已验证外部请求签名、时效、来源和租户，构造服务身份。
durable.completeExternal(service, turnId, interactionId, requestId, externalResult);
```

### 3.2 表单和回填格式

问题示例及一次合法回答如下，字段 ID 和选项值跨重连保持稳定。

```json
{
  "prompt": "请选择退货订单并填写原因",
  "fields": [
    {"id":"order","type":"single","label":"订单","required":true,
     "options":[{"value":"o1","label":"耳机"},{"value":"o2","label":"数据线"}]},
    {"id":"reason","type":"text","label":"原因","required":true}
  ]
}
```

```json
{"order":"o2","reason":"买错型号"}
```

- 单个文本框也使用同一对象格式。字段 1–16 个，ID 为唯一 ASCII 标识符，最长 64 字符。类型限 text、single 和 multi。选择项每字段 1–50 个，value 为唯一非空字符串。文本上限 4096 码点，必填禁止空白或空数组。多选必须是无重复的合法值数组，单选必须是单个合法值。可选项允许省略。拒绝未知字段、重复 JSON 键、错误类型和 null，服务端以已保存定义校验。提示、标签和答案按纯数据转义，不执行标记或脚本。
- 计划和回答各限 64 KiB 紧凑 UTF-8 JSON，HTTP 解码前另限请求体 128 KiB。外部结果只允许 `{ "isError": false, "content": "预约号 A123" }` 这类有界文本或同等形式的脱敏错误。禁止提交状态补丁、权限、任意 details、handoff 或伪造 ToolResult。大文件使用受控 Artifact 引用。
- 先验证字段结构与枚举值。仅对 text 值按表单顺序同步处理，每项包装成单个 TextBlock 交给 AdmissionInputSanitizer，再作为临时 UserMessage 传入 BLOCKING 输入护栏，新增 INTERACTION_ANSWER 来源，使用授权会话的只读快照。对配置为 PARALLEL_TRIPWIRE 的护栏也在提交前串行调用 evaluate，仅接受 Allow/Block，不启动并行模式。所有清洗和 Modify 必须确定且只输出一个文本块。重新校验整个对象，拒绝或处理失败均不写历史、不落原文、允许重答。回调文本由宿主在提交前做脱敏。回答以紧凑 JSON 文本进入原 toolCallId 的工具结果，外部结果按 isError 映射。两者均视为不可信内容，不拼入系统提示、用户消息或控制指令。恢复不重跑工具或其拦截链。在 W3 前显式执行结果披露检查、宿主脱敏与 64 KiB 限制，未通过只写固定错误。框架不会自动触发 OutputOffloadToolInterceptor，超大内容由业务先转为 Artifact 引用。

## 4. 运行时与持久化

### 4.1 状态和原子边界

新增 `TurnStatus.SUSPENDED_WAITING_INTERACTION`，计入 isSuspended、活跃队头和观察统计。TurnQuotas 仍只限制 QUEUED 的新入队，挂起不计入排队数，恢复不重复申请入队资格。等待期间不占执行配额，恢复执行时重新申请。保留 `ContinuationPhase.EXECUTE_TOOLS_PENDING`。新增日志状态 `JournalEntryStatus.WAITING`，仅表示有对应等待记录，既不可重新调度，也不能当作已有结果或 UNKNOWN。

```text
RUNNING / EXECUTE_TOOLS_PENDING
    └─ 原子保存计划、WAITING 日志、检查点并释放租约
       SUSPENDED_WAITING_INTERACTION
           ├─ 回答、明确拒绝、已知结果或普通超时 → QUEUED / EXECUTE_TOOLS_PENDING
           ├─ 已尝试发单且到期仍不明确 → QUEUED / EXECUTE_TOOLS_PENDING → UNKNOWN 对账
           └─ 取消 → QUEUED / CANCEL_CLEANUP_PENDING
```

1. **准备。** 在 ToolBatchExecutor 分配并行组前，以首个等待工具或 Handoff 为界，只并行执行前缀，后缀按顺序处理。恢复时同样分段。含等待能力的 Durable 批次禁止 eager 抢跑后缀。复用 ToolInvocationRunner 的拦截链、最终权限和有效参数摘要。仅在链终点识别 InteractionTool，替换常规 W2 外部调用为纯 prepare。使用内部类型化挂起信号向 ToolBatchExecutor、批准后执行路径和 DurableTurnHost 传递计划，逐层透传，避免通用异常处理将其转成 FAILED。拦截器提前拒绝或超时未取得有效计划时不创建等待。不得从工具文本、details 或用户参数识别挂起。
2. **批准过的调用。** `ApprovalCheckpointRecovery` 和 `DurableTurnHost.applyDecision` 同样处理该信号。按 RFC-029 先确保 RESOLVED、markApplied 和授权记录幂等落地，保存审批 ID、最终修改参数与最新分支叶，清除检查点的 activeApprovalId。若此时崩溃且尚未停放，按原审批决定恢复，仅可重复纯准备步骤。拒绝审批不产生等待或发单。
3. **停放。** 通过 ExecutionOutcome 把计划交回 DurableTurnRuntime，在一次受 fencing 保护的存储操作中校验 RUNNING、incarnation、generation、owner、lease token、取消标记和原调用，写等待记录、WAITING 日志、助手锚点和完整检查点，转挂起并释放物理所有权。取消已胜出则只走清理。数据库提交前不可发布问题或发单。超时、提交响应丢失先重读同一 incarnation 及调用证据，失去所有权的节点停止。
4. **等待。** 保留 active_turn_id，禁止普通 claim 越过。沿用 attempt 结束时的心跳、监听与配额释放。既不追加半条 TOOL_BATCH，也不发送逻辑 RunFinished。等待不增加模型步数、恢复失败次数或 yield 次数。`awaitCompletion` 仍等终态，查询待办用独立 API。
5. **回填。** 事务内锁定并核对当前请求，保存结果与回执，将挂起队头改成 QUEUED，next_attempt_at 设为存储当前时间。提交后沿用本地通知和 TurnWakeupChannel 工作提示。提交端无物理租约，不追加会话、不执行模型。通知失败由既有有界复查兜底。
6. **续跑。** 新持有者在执行后续工具之前按原 ToolInvocationId 读取 WAITING 及最终记录。经原会话、分支和当前结果披露权限复核，拒绝披露时只提交脱敏错误。通过 §4.3 的专用 W3 一次性转为 COMPLETED 或 FAILED，发出结果事件。保留审批改参信息。WAITING 缺记录或身份不匹配按存储不一致隔离，不得重发。W3 后崩溃复用已提交结果。
7. **同批。** 例如同轮调用 A、B、C，B 等待，A 已完成。恢复时 ledger 复用 A，补入 B 的结果，只调度尚未处理的 C。C 可以再次提问、审批或交接。同批参数已由模型生成，不会自动代入 B 的回答。依赖回答的操作必须等下一次推理生成。保持原调用顺序、策略重检、steer 跳过及 Handoff 截断语义。所有调用有结果后只写一次 W4，再按 RFC-029 继续模型循环。

### 4.2 存储与版本

沿用 TurnStore 负责跨记录原子操作。新增可选能力查询和默认拒绝的操作，包含 parkInteraction、查询待办、提交结果并恢复、领取发单、记录发单结果、处理到期。旧第三方实现保持可编译，开启但缺能力时启动失败。内存实现和 JDBC 实现遵守相同状态机。Redis 的 WakeupTurnStore 完整转发新操作，不能意外回落到接口默认值。

新增 `V6__openhusky_turn_interactions.sql`，覆盖 PostgreSQL、MySQL、generic/H2 以及 JdbcClusterSchema 初始化、表前缀和校验路径。不修改 V5 脚本。核心等待只新增一张 `openhusky_turn_interactions` 表，一行同时保存待办与发单进度。§6.3 的可选 A2A 接入另需在既有任务表增加一列。

| 字段组 | 内容与约束 |
|---|---|
| 身份 | interaction_id 为服务端随机 UUID 主键。turn_id、execution_incarnation、assistant_message_entry_id、tool_call_id 联合唯一，类型和大小对齐 V5。原租户、会话和主体以关联 Turn 为准 |
| 定义 | kind 为 USER 或 EXTERNAL，version、plan_json、policy_fingerprint（停放时的有效权限策略）、active_profile_id、created_at、expires_at，外部请求额外保存 adapter_id。有效参数、审批 ID、幂等键和工具名沿用原日志 |
| 处理 | state 取 OPEN、ANSWERED、FAILED、EXPIRED、CANCELLED 或 UNCERTAIN。dispatch_state 取 NONE、READY、SENDING、ACCEPTED。保存 next_dispatch_at、attempts、claim_token、claim_until |
| 回执 | actor_id、request_id、payload_digest、result_json、resolved_at、脱敏原因码。请求 ID 作用域为单个 interaction，按二进制语义比较，最长 128 字符 |
| 索引 | (turn_id, execution_incarnation, state)、(state, expires_at)、(state, dispatch_state, next_dispatch_at)，仅对可重试行设置非空 next_dispatch_at，末次领取即清空，详见 §5.1 |

- 遵循 JdbcTurnStore 的既有锁序，在队头、Turn、工具日志及审批之后锁等待行。候选查询只取有限 ID，再按规范锁序重检。事务内不访问外部服务。内存 TurnStore 与日志共享一个提交锁和等待记录索引，避免独立提交。
- 记录跟随原 Turn 终态保留和统一清理，删除时匹配 incarnation，挂起和隔离期间保留。V6 的 turn_id 外键引用同前缀 turns 主键并使用 ON DELETE CASCADE，字符集与排序规则一致。旧版回滚后仍能随父行清理，避免旧版清理器遗留表单与回执。存储模型可见数据的权限、加密和保留要求与会话正文相同。删除等待行不会删除已进入会话历史的答案，需遵循现有会话清理策略。

### 4.3 挂起后的工具日志

原有 recordFinishedAtomic 要求 DISPATCHED 和同一代租约，不能直接提交上一代的等待结果。ToolExecutionJournal 增加以下可选原子操作和能力检查。内存和 JDBC 语义一致，启用时确认 TurnStore、日志与审批库能共享对应的原子边界。普通工具的栅栏条件不变。

- **完成等待。** 新持有者锁定当前队头、Turn、对应日志和等待行，校验当前有效 ownership、incarnation、ToolInvocationId、WAITING 和已决等待状态。以当前 generation 和 fencing token 执行一次条件更新，写入结果并转 COMPLETED 或 FAILED，无需沿用停放时的旧租约。旧节点不得写入。已提交的结果直接复用。若 journal.approvalId 非空，按该 ID 从 ApprovalStore 恢复原审批及 modifiedArgumentsJson，复用原改参标注与 approvalModifications 元数据，不能依赖已清空的检查点字段。证据不一致按 §4.1 隔离。
- **未知副作用。** 仅同一调用的 UNCERTAIN 允许在当前所有权下将 WAITING 原子转 UNKNOWN。若此后、正式转挂起前崩溃，按已存在的 UNKNOWN 重新进入对账。对账事务按调用身份查询持久化的交互关联，禁止 ALLOW_RETRY（409），不依赖工具当前是否注册。允许 SUPPLY_RESULT、FAIL_TO_MODEL 和 CANCEL_TURN。交互工具的人工结果同样必须经过披露检查与改参标注还原。关闭态不查 V6，须先满足 §8 的无遗留条件。
- **结束与清理。** executeCleanupPending 先处理 WAITING。已提交的答案或回调按同一 W3 规则闭合，其他等待停止派发，补一个错误并记录是否可能有外部副作用。清理与回调按同一锁序判定先后，禁止删除记录替代闭合。已进入 UNKNOWN 的保留对账证据。不得因清理重放准备、发单或续跑后缀。

### 4.4 跨节点权限检查

停放时取真正通过执行前检查的有效 PermissionPolicy 指纹，不能直接使用 resumeApproval 记录的运行时默认指纹。保存最终参数摘要、批准依据和 Profile。领取前、实际外调前、读取问题及接受新答案时、W3 披露结果前，执行下列检查。

1. 从当前 Turn 还原原租户与用户，按 Durable 的 RunOptionsResolver、当前 Profile、会话投影、动态 ToolProvider、toolFilter 和有效 PermissionPolicy 重新解析同名工具，匹配 kind、adapterId 和原调用。Principal.attributes 不落盘，宿主从可信身份源恢复必需的授权信息。不能用默认工具目录或默认权限代替解析结果。
2. 先要求 SessionAccessPolicy 允许原主体。缺失工具、绑定变化或 DENY 都阻断。ALLOW 可继续。REQUIRE_APPROVAL 须有本次调用已批准且已应用的匹配记录（同一调用、有效参数、停放指纹与当前指纹相同），或当前指纹下仍有效的会话授权。不得把进程本地的临时放行带到其他节点。
3. 首次发单前撤权，记 FAILED 并返回脱敏错误。已尝试后撤权，清空 next_dispatch_at，停止再次发单，仍可按独立服务授权收取结果，到期未确认则对账。查询和新回答被拒绝时对外隐藏请求。恢复时若不再允许披露，账务结果保留供授权审计，模型只收到脱敏错误。临时解析故障不视为授权，按有界退避重查且不发单，回填端返回 503。身份、时限和队头在事务内复核，外部解析和网络请求均在事务外。

## 5. 外部发单、超时、取消

### 5.1 外部任务如何真正发出去

1. 停放事务将外部请求保存为 OPEN / READY。提交后触发本机一次有界派发，在支持通知的节点复用工作提示。启用交互的 Durable worker 复用现有 reaper 周期作为丢通知、进程重启、到期与重试的兜底，默认 5 秒。支持手动运行一次维护，便于嵌入式和测试。没有给每个待办创建定时器。
2. 到期与派发各取至多 32 条，分别按 expires_at、next_dispatch_at 升序并以 interaction_id 打破平局。自动 worker 要求正周期维护，纯写入节点不参与。派发查询在 LIMIT 之前筛选 OPEN、未到期、READY 或 SENDING、attempts < 3、next_dispatch_at 非空且已到及无有效领取租约。到期扫描独立于尝试次数和派发时间。权限按 §4.4 复核。
3. 外部工具的日志固定采用 SUSPEND_FOR_RECONCILIATION。仅当有执行容量时才领取。事务内按相同条件 CAS 写 SENDING、递增 attempts、生成 claim_token 和 30 秒 claim_until。**第 3 次领取就在此事务内将 next_dispatch_at 置 NULL**，前两次设为 claim_until。即使领取后立即崩溃，末次记录也不会占用派发窗口。提交后用 HuskyExecutors 有界派发（每个运行时默认 8 并发），超时默认 10 秒并受剩余等待时间限制。关闭通知在途调用取消，禁止阻塞心跳及回收器。
4. 适配器把 interactionId 带给回调方，使用 RFC-028 的 durableIdempotencyKey 在下游去重。宿主须确保去重窗口覆盖等待期和在途重试，不满足则禁止自动发单。已受理转 ACCEPTED 并清空 next_dispatch_at。仅有明确证据整笔任务从未受理才可转 FAILED 并唤醒。网络超时、进程退出、受理响应丢失均不能视为明确拒绝。
5. 适配器回写必须匹配 OPEN、SENDING 和有效的当前领取令牌。结果不确定时释放令牌，保持 SENDING，前两次分别将下次领取时间设为当前存储时间加 1 秒、5 秒，第三次保持 NULL。令牌过期的旧领取者不能覆盖新状态。停止重发后仍接受回调至到期。
6. **早回调。** 外部调用开始之前已有已提交的 SENDING 行。SENDING 或 ACCEPTED 都允许授权服务完成，先于受理响应或原进程崩溃后到达的回调同样有效。提交结果的事务胜出后派发器回写无效。OPEN / READY 尚未发单，禁止回调注入。未提交的本地计划绝不触发外部调用。

### 5.2 时限与取消

- TTL 由宿主决定，默认 24 小时，可为具体工具设置正值，上限默认 7 天。统一按存储时钟，以 `min(停放时间 + TTL, 已有 deadlineAt)` 为截止，无 deadlineAt 时只取前者。maxRunDuration 包含等待，不能靠恢复重置。计划跨天的业务必须事先设置足够预算。到期以 now >= expiresAt 为准，收到回填时也检查，不依赖扫描及时性。
- 纯问题或尚未领取的外部任务超时记 EXPIRED，返回 `INTERACTION_TIMEOUT` 工具错误。已尝试发单且未拿到最终结果记 UNCERTAIN。新持有者把 WAITING 转 UNKNOWN，沿用 `SUSPENDED_UNKNOWN_EFFECT` 对账，不自动重新执行工具。人工可提交核实结果、确认失败或取消。此类调用禁用原地 RETRY_APPROVED，防止覆盖已有请求或重复业务。
- runJournaledBatch 在恢复 WAITING 和对账结果后、调度剩余调用前再次检查绝对期限。到期先处理不明确副作用，已有结果照常闭合，剩余调用记 SKIPPED，写 W4 后进入 FINALIZATION_PENDING，按 DURATION_BUDGET_EXHAUSTED 收束。不得再次调用模型或发起新工具。
- 用户取消沿用 cancelTurn，原子关闭 OPEN 记录并进入 CANCEL_CLEANUP_PENDING。清理时已受理答案按原调用闭合，其余等待及未执行调用补齐错误，保留已尝试发单的审计和“外部可能继续执行”提示。已领取的请求可能在取消提交后才到达下游。已发生的外部动作由宿主按业务撤单或人工核查。失败清理同样不得遗留可派发的请求。任何迟到结果不能复活 Turn。

## 6. 身份、幂等与协议

### 6.1 接收答案

- 匿名 Turn 不暴露可等待工具，猜名也不得停放。查询及回答必须同时满足现有会话访问策略、同租户与原用户身份。匿名指主体为空、ID 空白或忽略大小写等于 anonymous。默认拒绝匿名和跨用户代答，即使宿主放宽会话读取也不放宽。授权前不返回问题、选项或存在性。回填只接受当前 interactionId，不能凭 sessionId、toolCallId 或“最近一次问题”推断目标。
- 外部入口只提供宿主 Java API。独立 callbackPolicy 默认拒绝，校验已认证服务、租户、适配器、目标 Turn 和操作，业务适配器验证实际任务关联。启用外部工具但未提供策略时启动失败。用户会话令牌和审批权限不能代替该身份。未经认证的原始请求不得进入持久化或日志。
- 每次写入先验证提交者身份与目标访问权限，再匹配原 incarnation、调用与请求类型。仅对通过 §3.2 校验的请求，随结果保存清洗前输入经 DurableJsonCodec.encodeCanonicalJson 规范化的 payload_digest（对象键顺序无关，数组顺序保留）。不留未清洗正文。已受理请求只比较提交者、requestId 和该摘要，三者相同即返回原回执，即使队头已前进或已终止。重试不重新运行清洗规则。任一不同均冲突。新提交还须当前队头有效、OPEN、未取消且未到期。竞争以存储锁内的检查及提交为准。回执只给 requestId、interactionId 和受理时间，保留期限与原记录一致。
- 无权或不存在统一 404，未认证 401，格式错误 400，过大 413，状态冲突 409，已过期 410，可重试存储故障 503。提交响应丢失时客户端使用同一 requestId 和内容重试。取消和回填并发时最多接受一次答案，已受理回执不能阻止随后合法取消。

### 6.2 AG-UI

- AgUiRunner、JDK HttpHandler 与 Spring MVC 同时支持 `GET /turns/{turnId}/interaction` 和 `POST /turns/{turnId}/interaction/answer`。后者提交 interactionId、requestId、answer，成功返回 202。GET 无待办返回 204，用户问题返回脱敏表单及到期时间，外部等待仅返回等待状态和到期时间。审批和对账仍走原路由。
- JDK、MVC 和命名 Agent 前缀路由共享专用解析与异常映射。先鉴别主体，匿名 401。对交互路由将 SessionAccessDeniedException 和不存在折叠为同一 404 响应，先于 204 判断。认证后限制请求体 128 KiB，分块传输也有界。使用独立 Jackson reader 启用 FAIL_ON_READING_DUP_TREE_KEY 和尾随内容拒绝，不改共享 ObjectMapper 或其他端点的 403 规则。
- TurnView 沿用既有字段，仅新增 status 枚举值。GET /threads/{threadId}/status 在鉴权后查 Durable 活跃队头，允许访问待办时返回 SUSPENDED_WAITING_INTERACTION 与 runId，不含表单内容，不因无物理租约误报空闲。
- 扩展 DurableTurnObserver 默认回调。在挂起事务成功后，DurableAgUiStreamBridge 在当前 attempt 关闭前以 CUSTOM 发送 `openhusky.interaction.pending` 提示，只含关联 ID、类别和期限。仅由取得新一代 writer 的恢复 worker 提示 `openhusky.interaction.resolved`，无租约提交端不写流。事件可能丢失、重复或晚于回填，客户端按 ID 去重并查询权威状态。不得在停放前暴露未提交问题，不得写入完整载荷或提前发送 RUN_FINISHED。
- 保持 RFC-031 的 writer fencing、刷写证明和缺流处理。onBeforeTurnOutcomeCommit 已确认本批必需事件刷写，提交后追加的 pending 仅为提示，必须仍持有对应流写入代次。提示写入失败时放弃该提示，不撤销原证明、不将已确认的流标记为损坏。必需事件仍遵循原失败处理。提示在正常流无法安全追加时允许省略，不得重建已丢失的流。断开 SSE 不视为取消。重连按原接口补读事件，再查待办，数据库可用但事件后端不可用时仍可独立查询和回答。

### 6.3 可选 A2A 接入（默认关闭）

现有 A2aTaskRunner 只连接 Direct。提供独立开关，允许其他 Agent 查询进度和回答问题。其代价是新增服务端绑定和一次迁移。协议模块只调用 core，不能依赖 AG-UI、EventStreamLog 或 JDBC。默认 Direct 的请求格式、审批、存储和流式输出不变。

1. **选择与身份。** 仅显式启用 Durable 的入口接受新 Durable 任务。要求认证用户、稳定的 contextId（对应 sessionId）和 messageId（作为幂等键，最长 128 字符），缺失或非法时在补默认值前返回 INVALID_PARAMS。首次提交不指定 taskId。服务端用新 UUID 提议 turnId，来源由服务端固定，禁止从客户端 metadata 传入绑定、来源和身份。实际 taskId 等于提交返回的 turnId，候选 UUID 不写入摘要。已存在的 Direct 会话不允许隐式迁移。
2. **服务端关联。** 在已有 A2aTaskStore 增加可选的服务端绑定读写能力，内存、JdbcA2aTaskStore 同步实现。完整的 V1–V6 迁移在 V6 中为 V2 已建立的 a2a_tasks 表增加可空的 durable_incarnation VARCHAR(64)，不修改 V2。使用 JdbcClusterSchema 分模块初始化的宿主可以仅建交互表，启用 A2A Durable 前须在对应前缀初始化任务表、幂等补列并校验。NULL 表示旧 Direct 任务，只能从原 Direct 入口访问。关闭时不得访问新列。使用独立 Durable 入口和表前缀，关闭前排空并归档或移除绑定投影，不能让 Direct 接管原 Durable 任务。
3. **一致性。** 由服务端首次写入任务、owner 和绑定，禁止覆盖冲突绑定。Durable 入口不得以 Direct 的 save 覆写已绑定任务。任务元数据不包含 incarnation。提交后投影写入失败，客户端持相同 contextId、messageId 和输入重试，由原 Turn 重建缺失投影。查询、回答与取消必须校验绑定、原用户、租户、会话、来源和 incarnation，以当前 Turn 为准。缓存不能决定续跑，不按最近会话猜测。Turn 已清理或身份不符时返回任务不存在，不还原旧投影。绑定投影随宿主任务清理，禁止复用过期绑定。
4. **问答与审批。** 用户问题映射 INPUT_REQUIRED，DataPart 携带明确类型、interactionId、问题和期限。仅接受同 taskId 和 contextId 的单个显式回答 DataPart，messageId 作为 requestId，复用 §6.1 的授权及回执去重，拒绝普通文本和审批缩写。审批另用标记为 approval 的 DataPart，要求 approvalId 和审批决策，通过 resumeApproval 处理。外部等待或人工对账显示 WORKING，禁止 A2A 提供外部结果或代操作员对账。取消调用 cancelTurn。
5. **跨节点。** message/send 和 message/stream 在提交后读取一次权威状态，立即返回任务快照。流式请求发送 Task 和本次传输的最终状态帧即结束，不承诺逐字输出，也不将传输结束当作业务完成。客户端以 tasks/get 获取后续状态或最终结果，无需等待跨节点挂起通知。终态文本按固定 ID 投影为一个 Artifact，读取不写历史、不重复追加。

### 6.4 Spring、监控和兼容

- Starter 使用 `openhusky.durable.interactions.enabled`，可选 A2A 绑定使用 `openhusky.a2a.durable-enabled`，均默认关闭。OpenHuskyA2aAutoConfiguration 在 OpenHuskyDurableAutoConfiguration 之后，启用绑定须有 DurableTurnRuntime、交互能力、可信身份解析与支持绑定的任务库。可选协议类型留在隔离配置中，核心独立可用。
- 沿用单候选 AgentRuntime 的 Durable 自动装配，使用 AgentRuntimeCustomizer 配置工具及适配器。多 Agent 需显式装配各自的 DurableTurnRuntime、独立 JDBC 表前缀、协议路由、适配器与策略，NamedAgentRuntimeCustomizer 只负责单个 Agent 的运行配置。绑定缺失或冲突时拒绝启动，禁止跨 Agent 回退。
- 观察器统计等待数、等待时长、结果类别、超时、发单尝试与幂等命中。OTel 标签仅用类别、状态和结果码。已有模型输入、工具调用参数及工具结果会进入授权会话与常规轨迹，启用前需配置宿主脱敏和访问控制。新增日志、指标与异常不记录表单、答案、外部载荷、访问令牌、原始服务错误或高基数用户数据。审计按权限查看请求身份、提交者、时间和结果码。
- 新增枚举值要更新所有 switch、健康统计、观察器和协议映射。内存与 JDBC 均单列交互数，不计入待审批数。TurnStoreMetrics 保留四参构造器和旧工厂，旧入口新增计数默认为 0。记录第三方穷举 switch 重编译注意事项。禁止旧 worker 与启用新状态的 worker 混跑。关闭时 V5 存储不访问 V6，也不启动新维护操作或声明新工具。

## 7. 实施与验收门槛

先补失败用例，再按执行器、共享存储、外部发单、协议、Starter 顺序实现。所有测试使用真实运行时驱动和下游调用计数。以下为待执行计划，不代表已经通过。

| 验收场景 | 可观察结果 |
|---|---|
| 关闭功能、Direct、旧 ToolProvider、第三方 TurnStore、V5 库 | 旧用例和旧接线正常，未出现额外工具、SQL、调度线程或外部请求 |
| 表单、权限、输入防护 | 文本、单选、多选、多字段成功，伪造选项、越权、匿名、跨租户、撤权和超限请求无泄露，合法用户仍可回答 |
| 同批与恢复 | A 已执行、B 等待、C 待执行，跨节点后每个调用只有一个结果，原顺序完全配对。覆盖多次补问、并行安全后缀不抢跑、审批改参再等待、拒绝、Handoff、steer、取消、deadline |
| 崩溃窗口 | 停放事务前后、发单前后、回调已提交但响应丢失、W3/W4 前后逐点中断。旧持有者失效，重启不重放已提交工具，不多计模型用量 |
| 并发与故障 | 相同答案重复、不同答案竞争、回答与取消或到期并发、不同 incarnation 复用 ID、早回调、错误服务身份、适配器断链、无法确认受理。正常幂等下游仅受理一次，未知副作用阻止继续执行 |
| 派发公平性 | 至少 32 条末次领取后崩溃的 SENDING 行不占新 READY 的名额。前者仍接受回调且能独立到期。 |
| 授权与恢复 | Profile 动态工具跨节点使用一次审批和当前会话授权，撤权或换绑不派发。新代可完成 WAITING，旧代不可写。覆盖 G1 改参、G2 接管及标注恢复。 |
| 真实协议 | JDK HTTP、Spring MVC 验证匿名 401、越权与不存在同 404、重复键、清洗、重放和命名路由。断线后跨节点读问题、提交答案、查询结果。Redis 断连或流丢失不改变权威待办，不生成虚假终态 |
| 可选 A2A | 两节点发送、状态流、查询、回答、审批与取消。伪造绑定、缺 ID、旧任务和跨用户均不误路由。模拟提交成功但投影写失败，重试后只有一个 Turn。 |
| 灰度 | V5 关闭态注册交互工具但不配置适配器，Direct/匿名不曝光。升级 V6 后开启，验证缺配置启动失败、正确配置可恢复、独立前缀无串用及回滚。 |
| 资源与运维 | 挂起期间无活跃执行租约、推理配额或每请求定时器。队头未被越过，其他会话可用。统计维护 SQL、待办量、通知丢失时的恢复延迟、终态清理和回滚结果，含旧版清理器删除终态 Turn 后 V6 无孤立数据 |

- 离线默认跑 JDK 17/21 全仓 `./mvnw -B -ntp clean verify`，覆盖架构守卫、内存、H2 双方言、JDK 回环 HTTP 服务、假时钟、故障注入与 starter 条件装配。遵循 HuskyExecutors 和模块依赖边界。
- 真实联调单独使用 `@Tag("live")`、环境变量守卫和 `-Plive-tests`。PostgreSQL、MySQL 各起两进程共享数据库，验证纯 JDBC、PG 通知和 Redis 加速。实际中止节点、切断通知、重启并交换回调节点。两种数据库均实测 UNCERTAIN → SUSPENDED_UNKNOWN_EFFECT → 拒绝 ALLOW_RETRY → SUPPLY_RESULT 跨节点继续。对幂等测试服务记录请求数与实际受理数，单独说明模拟服务范围。
- 通过已配置的 LiteLLM 真实模型跑“查单 → 提问 → 用户答复 → 审批 → 异步预约 → 收到回调 → 总结”。检查真实工具调用、结果 ID、模型往返和等待期间零推理请求。使用合成业务数据，不改网关配置。保存脱敏报告，列明实测环境、通过数、跳过和失败项。

## 8. 发布和回滚

1. 实现负责人同步更新 core、JDBC、Redis、AG-UI、A2A 和 Starter README，给出最小 Java 及 Spring 示例、幂等适配器接线、权限边界与迁移脚本。验收负责人复核 §7，记录真实执行数据。
2. 先备份，按方言评估加列与外键的锁表影响并演练 V6 增量迁移。所有共享队列节点先以功能关闭方式升级。确认旧版本已退出，运行配置一致、模式与适配器可用后，再按隔离的队列开启。需要关闭新请求时先从入口停止接纳，保留已有等待的查询、回填、发单和清理能力。
3. 回滚前停止新交互任务，等待在途工作结束，必要时由授权人员核对外部结果并取消或对账。确认无新挂起状态、WAITING 日志、未处理发单、未解决对账或仍依赖新绑定的 A2A 任务，旧版本可正常读取保留记录后才能降级。保留 V6 数据直至审计期限结束。不得删除等待行解锁队头或直接重置正在处理的订单。
