# OpenHusky 能力地图

基于 OpenHusky `0.7.3-SNAPSHOT`。按使用者要解决的问题划分，层号表示从模型到应用的阅读顺序。协议、存储、沙箱等模块可按需组合。本文依据源码、模块说明和 RFC 盘点，未做运行测试。

**核心概念**　Agent 定义谁来做、可以做什么。Session 记录对话历史与状态。Turn 表示从一次输入到本轮结束的工作，其中可以包含多个模型步骤和多次工具调用。

| 能力层 | 开发者的问题 | 主要模块（省略 openhusky-） |
|---|---|---|
| L1 模型接入 | 如何用同一套调用方式切换模型？ | ai |
| L2 会话、上下文与知识 | 哪些信息要保存，下一步让模型看到什么？ | session、core、session-sqlite、session-jdbc |
| L3 Agent 运行内核 | 一轮任务如何推进、干预、停止？ | core |
| L4 工具、技能与沙箱 | Agent 能做什么动作，动作在哪执行？ | core、skills、sandbox、sandbox-instabox |
| L5 协作与编排 | 谁接手、谁并行、何时再继续？ | core、flow |
| L6 协议互操作 | 如何连接工具生态、远程 Agent 和前端？ | mcp、a2a、agui |
| L7 应用集成 | 如何嵌入业务、调试、交付？ | spring-boot-starter、devui、harness、examples、bom |

五项横向能力贯穿运行过程。**权限与治理**决定是否放行，**分布式协调**决定哪个实例推进会话，**持久化执行**决定中断后从哪里继续，**可观测性**帮助理解线上发生了什么，**评测**验证修改后的表现。

## L1　模型接入与网关

| 能力项 | 当前实现 |
|---|---|
| 原生协议 | OpenAI Chat Completions、OpenAI Responses、Anthropic Messages、Google Gemini 四套请求编码与响应解析。 |
| 云平台与兼容端点 | Azure OpenAI、Vertex AI Gemini、火山方舟。通过兼容配置连接 DeepSeek、Qwen、智谱、Mistral、OpenRouter、Ollama、vLLM、LiteLLM 等。 |
| 消息与流式输出 | 统一文本、思考块、图片、文档、工具调用与结果。支持流式增量、停止原因和用量，处理跨厂商历史消息转换。 |
| 模型特性 | 按厂商能力传递推理强度、思考签名、响应格式、提示缓存选项及厂商托管的搜索、代码执行等工具。 |
| 调用可靠性 | 动态请求鉴权、错误分类、取消、退避重试、按序故障切换、冷却期、部分输出后的切换保护。 |
| 模型目录与成本 | 可加载和覆盖的模型目录，记录输入输出 Token、缓存读写与按配置价格估算的费用。 |

查阅 [模型模块](../core/openhusky-ai/README.md) · [Providers](../core/openhusky-ai/src/main/java/dev/openhusky/ai/transport/Providers.java) · [FallbackProvider](../core/openhusky-ai/src/main/java/dev/openhusky/ai/gateway/FallbackProvider.java)

## L2　会话、上下文与知识

| 能力项 | 当前实现 |
|---|---|
| 会话树 | 只追加历史，记录消息、模型切换、角色移交、审批和元数据。支持查看历史、从指定节点分叉和回退。 |
| 状态投影 | 沿当前分支重建状态，按命名空间应用增量，支持删除键和只读快照，可把业务状态同步给前端。 |
| 上下文窗口 | Token 估算、保留近期轮次、工具调用与结果配对、按安全切点摘要压缩、手动压缩与溢出重试。压缩保留原始历史。 |
| 长期记忆 | 按租户、用户、Agent 与命名空间组织记忆，提供记住、召回、遗忘工具和可接入的异步提取流程。 |
| 知识检索与引用 | 通过 KnowledgeRetriever 对接业务检索系统，向模型返回知识片段和结构化引用。检索后端由应用提供。 |
| 大结果与制品 | 大工具输出可外存，按会话、用户、租户设可见范围，支持列表、分段读取。可用内存、本地文件或 JDBC。 |
| 会话存储 | 内存、JSONL、SQLite WAL 与 FTS5 检索、JDBC（PostgreSQL、MySQL、H2），可扩展 SQL 方言。 |

查阅 [会话模型](../core/openhusky-session/README.md) · [ContextPipeline](../core/openhusky-core/src/main/java/dev/openhusky/core/context/ContextPipeline.java) · [记忆与引用](rfc/024-artifacts-memory-and-knowledge-citation.md) · [SQLite](../cluster/openhusky-session-sqlite/README.md) · [JDBC](../cluster/openhusky-session-jdbc/README.md)

## L3　Agent 运行内核

| 能力项 | 当前实现 |
|---|---|
| 定义与装配 | AgentDefinition 复用模型、指令、工具、权限与预算配置。AgentRuntime 绑定客户端和基础设施，AgentSession 提供会话操作，RunOptions 支持按次覆盖。 |
| 统一主循环 | Direct 与 Durable 共用四个阶段。`PROCESS_INPUT` 处理本轮输入，`CALL_MODEL` 调用模型。若模型请求工具，`EXECUTE_TOOLS` 执行调用，`ROUTE_AFTER_TOOLS` 根据结果决定结束本轮或再次调用模型。 |
| 执行入口 | Direct 通过 prompt 同步返回结果，也可订阅实时事件。Durable 通过 submit 获得任务记录，之后按 turnId 查询或观察。 |
| 结构化结果 | Direct 的 promptStructured 支持按 Java 类型生成 Schema、解码与校验，失败时可进行纠正重试。 |
| 运行中控制 | steer 调整当前方向，followUp 排入下一轮，inject 注入补充信息，abort 取消。并发请求可拒绝、改作引导、排队或打断。 |
| 扩展与生命周期 | 模型、步骤、工具拦截器，AgentEvent 事件订阅，级联取消、终止原因、优雅停机。JDK 17 可运行，JDK 21+ 自动使用虚拟线程。 |

查阅 [AgentDefinition](../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/AgentDefinition.java) · [AgentSession](../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/AgentSession.java) · [AgentLoop](../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/AgentLoop.java) · [DirectVsDurableParityTest](../core/openhusky-core/src/test/java/dev/openhusky/core/runtime/DirectVsDurableParityTest.java) · [统一主循环设计](rfc/029-unified-agent-loop-and-execution-host.md)

## L4　工具、技能与沙箱

| 能力项 | 当前实现 |
|---|---|
| 工具声明 | AgentTool 接口、Java 注解扫描、JSON Schema 生成与参数校验，支持记录类型、多态类型以及部分校验与 Swagger 元数据。 |
| 动态工具目录 | ToolProvider 按步骤解析当前请求和会话可用的工具，冻结本步骤的目录。工具可读取类型化属性与只读状态，返回状态增量。 |
| 工具调度 | 允许安全并行的工具并发运行，其他工具按序执行，结果按调用顺序回填。支持超时、取消和进度回调。 |
| 降低等待时间 | Direct 可选在模型仍流式输出时提前启动符合条件的工具。展示类工具可声明成功后直接结束本轮，省去一次模型调用。 |
| 技能与项目指令 | 从目录、类路径或内存发现技能，按目录摘要、完整指令、参考文件逐步加载。支持热刷新、层级项目指令与技能文件导出。 |
| 工作区工具 | 读、写、编辑文件，按路径匹配、按内容检索、执行命令。实际可用动作取决于后端。 |
| 执行环境 | L0 内存工作区不运行命令。L1 限定宿主文件路径，命令仍在宿主运行。L2 操作系统沙箱，L3 Docker，L4 远程沙箱接口。 |
| 远程工作区 | InstaBox 适配器支持创建、挂起、恢复、重新连接、销毁和流式命令输出。可用不含凭证的句柄跨实例重新连接。 |

查阅 [ToolBatchExecutor](../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/ToolBatchExecutor.java) · [ToolInvocationRunner](../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/ToolInvocationRunner.java) · [Skills](../protocols/openhusky-skills/README.md) · [沙箱](../sandbox/openhusky-sandbox/README.md) · [InstaBox](../sandbox/openhusky-sandbox-instabox/README.md)

## L5　任务协作、调度与编排

| 能力项 | 何时使用 | 当前实现 |
|---|---|---|
| Plan | 用户要看到任务进展 | update_plan 维护结构化步骤和状态，写入当前会话。 |
| Handoff | 当前对话要交给专家继续 | 切换 AgentProfile，保留会话和事件流，按目标角色调整指令与工具，合并权限时取更严格规则。 |
| Subagent | 主 Agent 要把一部分工作委派出去 | 同步等待或后台执行，查询、取回结果、取消。后台完成后可通知并唤醒父会话，也可静默保存。 |
| Schedule | 任务要等到未来某个时间 | 延迟、指定时刻、固定间隔、Cron。支持列出与取消、条件取消、忙时跳过或注入、主动唤醒或静默投递。 |
| Flow | 业务代码要规定执行顺序 | 组合 Agent 节点与普通 Java 步骤，支持顺序、条件路由、并行汇合、有界循环、隔离会话、共享结果和失败策略。 |

查阅 [PlanToolkit](../core/openhusky-core/src/main/java/dev/openhusky/core/plan/PlanToolkit.java) · [HandoffTool](../core/openhusky-core/src/main/java/dev/openhusky/core/handoff/HandoffTool.java) · [SubagentTool](../core/openhusky-core/src/main/java/dev/openhusky/core/subagent/SubagentTool.java) · [ScheduleDispatcher](../core/openhusky-core/src/main/java/dev/openhusky/core/schedule/ScheduleDispatcher.java) · [Flow](../extensions/openhusky-flow/README.md)

## L6　协议互操作

| 能力项 | 连接对象 | 当前实现 |
|---|---|---|
| MCP Client | 外部工具与上下文 | Stdio、Streamable HTTP，工具发现与变更刷新、资源列表与读取、提示模板和服务端指令、多租户连接与按请求鉴权。 |
| MCP Server | 外部 MCP 宿主 | 将 Java 工具、动态工具、Agent、只读资源和提示模板发布为 MCP 服务。 |
| A2A Client | 远程 Agent | 发现 Agent Card，将远程 Agent 挂载为本地工具，转发进度和取消。 |
| A2A Server | 调用本系统的其他 Agent | JSON-RPC 与 SSE，消息、任务查询和取消、制品流、上下文与会话映射、用 input-required 表达审批等待。 |
| AG-UI | Web 或其他交互端 | 流式文本、推理和工具事件，消息与状态快照、JSON Patch、审批改参、引导和中止。配合事件日志可断线续传，另有 Durable Turn 接口。 |

查阅 [MCP](../protocols/openhusky-mcp/README.md) · [A2A](../protocols/openhusky-a2a/README.md) · [AG-UI](../protocols/openhusky-agui/README.md) · [DurableAgUiStreamBridge](../protocols/openhusky-agui/src/main/java/dev/openhusky/agui/DurableAgUiStreamBridge.java)

## L7　应用集成与开发体验

| 能力项 | 当前实现 |
|---|---|
| Java 嵌入与版本管理 | 核心可独立嵌入。Maven BOM 统一管理版本，协议服务可通过 JDK HTTP 托管。 |
| Spring Boot Starter | 多模型、多 Agent 注册，工具扫描，按配置装配会话与集群、Durable、协议端点、观测和开发界面，支持生命周期管理。 |
| DevUI | 嵌入式调试界面，切换 Agent、实时对话、审批、查看会话树、状态与工具，可选导出轨迹和评测集。 |
| Harness | 编程 Agent 工作台，提供工作区、文件差异、权限模式、模型切换、会话搜索与分叉、技能和 MCP 检视。 |
| 参考应用 | 电商导购、企业客服分诊、多 Agent 协作、双向 MCP、评测闭环、持久化订单退款示例。 |

查阅 [Starter](../integrations/openhusky-spring-boot-starter/README.md) · [DevUI](../extensions/openhusky-devui/README.md) · [Harness](../openhusky-harness/README.md) · [Examples](../openhusky-examples/README.md) · [BOM](../openhusky-bom/pom.xml)

## A　权限、安全与资源治理

| 能力项 | 当前实现 |
|---|---|
| 身份与会话访问 | 通过 Principal、SessionAccessPolicy 和协议入口的身份解析器约束租户与用户访问。agentId 用于标识 Agent，单独更换它不会产生数据隔离。 |
| 工具授权 | 允许、拒绝、要求审批三种决策，支持精确名、前缀通配、只读与写入默认值、策略取严和执行前复核。 |
| 人工审批（HITL） | 阻塞等待或挂起恢复，支持单次批准、修改参数后批准、会话授权、拒绝。挂起时保留原调用与批次进度。 |
| 输入输出护栏 | 同步输入检查、并行检查与可选输出缓冲、流式输出检查、滑动窗口检查，提供关键词和个人信息规则。 |
| 运行预算与循环保护 | 每轮最大步骤、每次运行 Token 和时间预算、工具超时、重复调用模式检测、提醒与终止。 |
| 租户配额 | 并发运行数、子 Agent 并发数、每分钟请求数与 Token 数、每日费用。内置租户配额策略在进程内计数，集群统一额度需要接入共享策略。 |

查阅 [PermissionPolicy](../core/openhusky-core/src/main/java/dev/openhusky/core/policy/PermissionPolicy.java) · [ApprovalDecision](../core/openhusky-core/src/main/java/dev/openhusky/core/policy/ApprovalDecision.java) · [SessionAccessPolicy](../core/openhusky-core/src/main/java/dev/openhusky/core/runtime/SessionAccessPolicy.java) · [InMemoryTenantQuotaPolicy](../core/openhusky-core/src/main/java/dev/openhusky/core/quota/InMemoryTenantQuotaPolicy.java) · [护栏与配额](rfc/022-guardrails-and-tenant-quotas.md)

## B　分布式协调

| 能力项 | 当前实现 |
|---|---|
| 会话所有权 | 实例通过租约取得会话执行权，持续续约。接管后以递增的 fencing token 拒绝旧实例继续写入。 |
| 跨实例命令 | 通过共享控制平面传递取消、引导、后续消息、注入和审批，支持持久化命令与唤醒通知。 |
| 可恢复事件流 | 共享事件日志保存顺序，客户端可以带 Last-Event-ID 从其他实例继续接收保留期内的事件。 |
| 共享业务数据 | JDBC 适配会话、A2A 任务、审批、后台任务、定时计划、记忆与制品。可分别装配普通运行和持久化执行所需的组件。 |

查阅 [集群模块](../cluster/openhusky-cluster-jdbc/README.md) · [JdbcCluster](../cluster/openhusky-cluster-jdbc/src/main/java/dev/openhusky/cluster/jdbc/JdbcCluster.java) · [JdbcSessionLeaseManager](../cluster/openhusky-cluster-jdbc/src/main/java/dev/openhusky/cluster/jdbc/JdbcSessionLeaseManager.java) · [JdbcRunControlPlane](../cluster/openhusky-cluster-jdbc/src/main/java/dev/openhusky/cluster/jdbc/JdbcRunControlPlane.java) · [JdbcEventStreamLog](../cluster/openhusky-cluster-jdbc/src/main/java/dev/openhusky/cluster/jdbc/agui/JdbcEventStreamLog.java)

## C　持久化执行（Durable Execution）

| 能力项 | 当前实现 |
|---|---|
| 提交与排队 | 按幂等键识别重复提交和内容冲突，同一会话按提交顺序处理。支持状态查询、列举、取消、引导与注入。 |
| Worker 调度 | 领取任务、心跳续租、到期回收、退避重试、保留期清理，对多次清理失败的会话隔离处理。 |
| 检查点恢复 | 通过 11 个检查点阶段区分输入、模型、工具、审批、结果未知、批次后处理、收尾与清理等状态。结合已提交的记录决定从何处继续。 |
| 工具执行日志 | 为工具调用提供幂等键，记录派发和结果，恢复时复用已提交的结果。外部服务需要配合幂等键或提供查询能力。 |
| 人工等待 | 持久化审批请求和决议，恢复后从原工具批次继续。 |
| 外部结果未知 | 默认只有可信只读工具自动重试。写操作结果无法确认时默认挂起，授权人员可以补录结果、允许重试、向模型返回失败或取消任务，并保留处置记录。 |

查阅 [DurableTurnRuntime](../core/openhusky-core/src/main/java/dev/openhusky/core/durable/DurableTurnRuntime.java) · [ContinuationPhase](../core/openhusky-core/src/main/java/dev/openhusky/core/durable/ContinuationPhase.java) · [ToolRecoveryPolicy](../core/openhusky-core/src/main/java/dev/openhusky/core/durable/ToolRecoveryPolicy.java) · [JdbcTurnStore](../cluster/openhusky-cluster-jdbc/src/main/java/dev/openhusky/cluster/jdbc/JdbcTurnStore.java) · [JdbcToolExecutionJournal](../cluster/openhusky-cluster-jdbc/src/main/java/dev/openhusky/cluster/jdbc/JdbcToolExecutionJournal.java) · [持久化执行设计](rfc/028-lightweight-durable-turn-runtime.md)

### 四种容易混淆的恢复需求

| 场景 | 所需能力 | 恢复范围 |
|---|---|---|
| 用户明天回来继续聊天 | 持久化 Session | 已保存的消息、分支和状态 |
| 浏览器断线，服务仍在运行 | AG-UI 事件日志 | 客户端错过的事件 |
| 请求被转发到其他实例 | 共享存储、租约与控制平面 | 定位会话、协调写入、传递指令 |
| 工作者在一轮任务中崩溃 | Durable Turn 与持久存储 | 由兼容 Worker 依据已提交记录接续该轮任务 |

**例子**　退款工具已发出请求，进程在收到或保存结果前退出。新实例可以取得会话租约，但租约无法证明退款是否成功。Durable 根据工具日志识别结果未知的调用，默认挂起等待核对。若支付系统已退款，操作员可以补录结果继续，避免直接再退一次。

**当前边界**　内存版 Durable 仅在进程内有效。共享 JDBC 会话也能运行 Direct，跨进程续跑需要显式使用 Durable 和持久后端。当前恢复单位是单个 Turn，未覆盖整个 Flow 的节点与并行汇合进度。结构化结果入口与流式提前执行工具只在 Direct 可用。异构 Agent 共用同一个 Durable 队列仍受限制。详见[架构总纲](architecture-towards-1.0.md)。

## D　可观测性

| 能力项 | 当前实现 |
|---|---|
| 运行事件 | 订阅运行、步骤、模型增量、工具、审批、状态变更与终止事件，供 UI、日志或业务监听器使用。 |
| 分布式追踪 | OpenTelemetry 将 Agent、模型和工具调用关联，支持跨线程、子 Agent 的上下文传播。Durable 额外关联轮次、尝试次数和恢复标识。 |
| 运行指标 | 模型耗时、首个输出块延迟、Token、重试、工具耗时和调用量、审批等待、护栏、配额与角色移交等。 |
| 内容采集 | 可配置采集模式，支持用引用关联轨迹。应用可按数据治理要求决定采集范围。 |

查阅 [AgentEvent](../core/openhusky-core/src/main/java/dev/openhusky/core/event/AgentEvent.java) · [OpenTelemetry](../protocols/openhusky-otel/README.md) · [OtelDurableTurnObserver](../protocols/openhusky-otel/src/main/java/dev/openhusky/otel/OtelDurableTurnObserver.java)

## E　评测与回归

| 能力项 | 当前实现 |
|---|---|
| 轨迹录制 | 记录模型请求与响应、工具调用、审批和生命周期事件，可脱敏、过滤、从会话导入或保存为 JSONL。 |
| 回放与故障注入 | 支持真实运行、仅回放工具、完全离线回放。回放未命中时可报错或返回错误，防止意外调用真实工具。可注入故障验证异常路径。 |
| 确定性断言 | 校验预期及禁用工具、参数、文本与正则、终止原因、最终状态、步数、Token 与时长上限。 |
| 模型评分 | 按参考答案和评分标准进行结构化打分，支持幻觉检查、阈值和多次投票。 |
| 回归与导出 | 声明式 EvalSet、重复试验、pass@k 与 pass^k、版本差异门禁、离线 HTML 报告、ATIF 和 OpenAI 格式导出。 |

查阅 [Eval](../extensions/openhusky-eval/README.md) · [EvalExpectation](../extensions/openhusky-eval/src/main/java/dev/openhusky/eval/EvalExpectation.java) · [ReplayToolProvider](../extensions/openhusky-eval/src/main/java/dev/openhusky/eval/ReplayToolProvider.java) · [LlmJudgeGrader](../extensions/openhusky-eval/src/main/java/dev/openhusky/eval/LlmJudgeGrader.java) · [EvalSetDiff](../extensions/openhusky-eval/src/main/java/dev/openhusky/eval/EvalSetDiff.java)
