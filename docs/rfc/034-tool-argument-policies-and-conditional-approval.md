# RFC-034 工具参数级权限与条件审批

- **状态**　已按 Astra 独立审阅意见修订，完成实现和[独立验收](../guides/rfc-034-argument-policies-verification.md#6-2026-12-27-实测记录)。基线为 RFC-033 提交 ef6a677d。
- **目标**　同一个工具根据本次实际操作、当前主体和业务状态作出放行、一次审批或拒绝决定。覆盖 Direct 和 Durable。延续 Java 17、零新增依赖、现有审批及交互协议。
- **关联**　[RFC-013 改参](013-multitenant-run-options-hitl-and-agui-dx.md)、[RFC-029 统一执行](029-unified-agent-loop-and-execution-host.md)、[RFC-032 工具发现](032-progressive-tool-discovery.md)、[RFC-033 等待与恢复](033-resumable-interactions-and-async-tools.md)。

## 1. 用户场景与边界

客服在 RFC-033 的订单选择表单中选定订单，模型随后调用 refund。假设订单归属由业务服务校验，人民币金额用整数分表示。

| 操作 | 结果 |
|---|---|
| 退款 100 元及以下 | 基础权限允许时直接执行 |
| 超过 100 元、至多 10,000 元 | 本次审批，授权仅覆盖这一笔 |
| 非正数、非整数、缺金额或超过 10,000 元 | 拒绝，工具没有副作用 |
| 审批人将 500 元改为 50,000 元 | 对新金额复核后拒绝 |
| 已批准 500 元，拦截器更换收款对象 | 阻断，要求重新发起调用 |
| 异步退款停放后撤权 | 首次外调前阻断，已尝试则停止重发，按 RFC-033 独立接收回执并控制披露 |

[AgentScope 的 PermissionEngine](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-core/src/main/java/io/agentscope/core/permission/PermissionEngine.java#L142) 把输入交给检查逻辑。[ADK Java 的 ConfirmationPredicate](https://github.com/google/adk-java/blob/v2.0.1/core/src/main/java/com/google/adk/workflow/ConfirmationPredicate.java) 能按节点输入触发确认。这里复用现有 PermissionPolicy、ToolApprovalGate 和恢复日志，策略在本地同步判定。资源归属、事务内额度校验、沙箱隔离和工具内部产生的额外操作由业务系统继续负责。范围限于 OpenHusky Agent 执行的客户端工具，不拦截模型厂商托管工具或宿主直接调用 Java 方法。无规则语言、远程授权服务、审批工作流或新消息中间件。

## 2. 接入契约

在 dev.openhusky.core.policy 增加函数式接口 ToolArgumentPolicy，其 evaluate(ToolArgumentRequest) 返回现有 PermissionPolicy.Decision。Builder 注册示例，使用静态导入的决策常量。

```java
var policy = PermissionPolicy.failClosed()
    .allow("refund")
    .argumentPolicy("refund", "refund-v1", request -> {
        long cents = request.requireLong("amountInCents");
        if (cents <= 0 || cents > 1_000_000) return DENY;
        return cents > 10_000 ? REQUIRE_APPROVAL : ALLOW;
    })
    .build();
```

1. 请求提供 toolName、arguments、principal、sessionId、runId、profileId（无 Profile 时 null）、readOnly 和当前投影 state。arguments 是保留 JSON null 的深只读快照，state 为隔离的只读投影，不能通过策略写回运行时。requireLong 只接受精确的 JSON 整数，缺值、浮点、字符串、布尔、溢出均失败。使用原调用者身份和运行时投影，不接受模型自报身份。Durable 的 runId 沿用 Turn 标识。Durable 跨节点只持久化主体 ID 和租户，不能依赖 attributes 自动恢复。涉及角色时由宿主在 RunOptionsResolver 等可信入口按原身份重载授权快照，供本地策略判断，缺失授权信息须拒绝。
2. argumentPolicy(pattern, ruleId, policy) 按现有精确名、末尾星号前缀或全匹配规则匹配。拒绝空项、非法模式、空策略、同一 builder 重复 ruleId。ruleId 是可披露的稳定版本号，限定 ASCII 字母数字及点、下划线、短横线，1 至 64 字符。规则语义或捕获配置变更必须改版本，集群节点配置一致。规则可被并发、多次调用，要求线程安全、纯计算、无外部 I/O。策略异常、null 结果、无效输入一律阻断，输出固定安全错误，取消和中断保持原语义。
3. 基础决策沿用现有名称、读写、Profile、RunOptions 和显式规则语义。名称 DENY 先短路。匹配的参数规则和基础决策取最严格值，DENY 高于 REQUIRE_APPROVAL 高于 ALLOW。参数 ALLOW 不能给未授权工具授权。保留 PermissionPolicy.strictest 两侧参数规则和现有 Profile 替换/RunOptions 组合语义，使用当前**有效**策略。含参数规则时，即使两个策略指纹相同也必须执行两侧判断，只有同一对象可以直接去重。相同强度按稳定规则 ID 排序选取展示依据。策略指纹确定性纳入模式与 ruleId 的无歧义有序编码，不序列化 lambda，不用对象身份。没有规则时指纹逐字节不变。
4. 目录、toolFilter、BM25、原生加载仍只做名称级判断，禁止用虚构参数探测。动态 ToolProvider、MCP 客户端工具、普通工具、Handoff 和 InteractionTool 在真实调用时统一检查。合成 search_tools 继续遵守 RFC-032 不进入审批，要求审批时按拒绝处理。未匹配的调用保留原行为。
5. 通过原 permissionPolicy 入口接入 AgentDefinition、AgentRuntime 和 Spring 的运行时定制器。默认不注册规则，不新增配置开关。宿主为每个实际使用的 Profile 配置必要规则，文档中演示替换与组合关系。

## 3. 决策与执行顺序

1. ToolBatchExecutor、EagerToolDispatcher 在已经解析出工具及有效策略时识别可能命中的调用。命中项走顺序路径，禁止提前执行，避免并行线程产生待审批。保持既有 RFC-033 等待分段、Handoff 截断和无关工具并行能力。合并提前执行结果时如果当前策略已命中参数规则，丢弃该提前结果，沿用原先权限变化时的常规调用路径。最终执行仍重新取策略，不能把调度时的 ALLOW 当授权。
2. ToolInvocationRunner 的名称检查和严格 JSON 对象解析通过后、进入审批前，基于本次调用上下文评估。拒绝走现有派发前错误与 ledger，禁止执行、prepare 或写入已派发记录。需要审批时沿用 BLOCKING 和 SUSPEND 原路由。审批原因包含稳定规则 ID 和一次性提示，不包含业务参数或异常正文。
3. 对命中参数规则的工具，所有需要审批的调用统一按一次审批处理。即使由基础规则触发，也不读写按工具名的会话放行。APPROVE_SESSION 明确按本次批准处理，审批提示及文档写明。不产生进程缓存、步内授权、持久化 grant 或恢复补写。其他工具保持现有会话授权。拒绝、超时、异常和取消均不派发。
4. 审批人可通过原 approveOnceWithModifiedArgs 显式批准修改后的整份参数。解析后按当前策略重判。DENY 阻断，REQUIRE_APPROVAL 可由当前这次明确批准满足。批准依据绑定本次调用、有效策略指纹及批准的完整参数规范化摘要，使用现有 Durable JSON 规范化方式，忽略对象键顺序，保留数组顺序。在任何审批 Handler（包括 prepareApproval）或拦截器可接触参数前，独立固定原始参数及其摘要。受控 Handler 只接收深只读副本，显式批准改参后重新固定快照与摘要，禁止通过共享引用修改授权内容。恢复使用 PendingApprovalEntry 中的原有效指纹，不能以提交审批时运行时默认指纹替代。匹配规则的审批在策略版本不符时失效，返回可重新发起的错误，禁止旧批准跨版本使用。
5. ToolInterceptor 链终点在普通执行的写前日志和 RFC-033 的 prepare **之前**重新检查真实工具、当前身份、实际参数和权限，即使策略 generation 未变也检查匹配规则。已批准的受控调用改变工具、身份或参数即阻断。未批准时若最终参数触发新审批，阻断并提示重新发起，禁止在拦截链内部嵌套审批或重放拦截器。未审批且最终仍放行的合法改参可执行。终点先严格规范化并固定隔离快照，不能序列化的参数直接拒绝，禁止使用 safeSerializeArgs 的空对象回退。评估、审批比较、日志、执行和停放使用该快照和同一摘要，禁止 prepare 后再读取可能变化的参数作为依据。现有纯名称策略路径保持不变。
6. 既有非受控低风险工具保留快速路径。受控工具的失败只产生一个配对的工具结果，后续工具遵守原批次协议。已提交结果按日志复用，不能为了复核再次执行已生效的写入。批准后的重新执行或对账重试仍需经过最终检查和 RFC-028 原有参数一致性栅栏。

## 4. 恢复、协议与运维

- 对受控挂起，复用 PendingApprovalEntry.metadata 保存版本标记、原租户、原主体 ID 和 Profile（可区别无 Profile），沿用其 policyFingerprint 和原始参数。状态转换保留元数据。Direct 换主体时在消费审批前拒绝，原用户仍可继续。Durable 保留原审批人授权规则，审批人不能替换执行主体。当前或原审批任一侧受控时都禁止会话授权，受控批准要求标记有效、原执行主体和 Profile 一致、有效策略指纹相同。旧待办新增限制、规则移除或版本变更一律不沿用批准，按明确错误结束该调用，不能让新审批覆盖已有结果。
- 覆盖 ApprovalCheckpointRecovery、DurableTurnHost 批准路径及崩溃恢复补写。使用 pending 原参数或批准人显式改参和当前有效策略复核，原审批的 RESOLVED、markApplied、结果配对保持幂等。错误不能导致悬挂审批或无限重试。命中规则的操作不能凭历史同名或通配授权放行。
- 对 RFC-033 查询问题、接受新答案、领取、每次实际发单和 W3 披露，复用 permitsInteraction 的当前目录、主体、Profile 和状态，按 JournalEntry.effectiveArgumentsJson 重新判定并校验摘要。需审批时只认同次调用已应用的明确批准、相同有效参数和策略指纹。继续验证 kind、adapterId 与 incarnation。按 RFC-033 §4.4 区分外调前拒绝、外调后停止重发、结果披露拒绝。独立 callbackPolicy 和 resultDisclosurePolicy 继续有效。等待事务内不调用宿主策略。
- 使用现有 approval reason 将安全原因传给 Handler、待审批查询、AG-UI 与 A2A 的审批展示，保留现有协议字段和审批决策。Durable A2A 在现有 approval DataPart 中为受控请求增加可选 reason，按已授权的 Turn、incarnation 与 activeApprovalId 匹配读取，禁止直接暴露内部 metadata。通过低开销可选观察入口或既有事件记录决策、阶段、耗时与稳定原因，接入现有 OTel 统计。指标标签仅限有限枚举，禁止将参数、身份、状态、异常正文、规则 ID 作为指标维度。现有审批原文、轨迹、日志的访问保护仍由宿主管理。
- 复用 pending、会话策略指纹、工具日志及交互表，无表变更，旧数据可读。发布时先升级所有 worker，再统一启用新规则，不能让旧节点处理受控调用。变更或移除规则、回滚前暂停相关提交，排空或取消相关待审批和等待，核对已发单结果，避免旧策略授权重新生效。未启用时不影响已有部署。模块 README 和接入指南给出准确例子、版本责任、审批范围、性能影响、监控和回滚步骤。

## 5. 验收

| 范围 | 必须验证 |
|---|---|
| 策略单测 | 金额边界和异常类型、主体和状态、嵌套只读与 null、通配及多规则顺序、组合、稳定指纹及旧快照、异常脱敏 |
| 运行时 | Direct 阻塞及挂起、Durable、动态工具和真实本地 MCP、Profile/RunOptions、发现、提前及并行执行、跨主体恢复、Handler 修改嵌套参数、批准改参和拦截器原地改参、不可序列化改参、提前执行合并前撤权与重复批准。用实际执行计数和持久化结果验证 |
| 恢复 | 同会话第二笔仍需审批，旧 grant 无效。审批后跨 worker 接手、规则升级、RFC-033 停放后发单前撤权、发单后不重发、拒绝披露、回调去重。真实 PostgreSQL 和 MySQL 运行跨节点用例 |
| 协议与回归 | AG-UI、A2A 安全原因、Spring 定制器、OTel 低基数、无规则旧行为。JDK 17 和 21 全量离线 verify 及架构守卫。外部实测使用 live 标签及环境守卫，验收报告区分实跑与未跑 |
