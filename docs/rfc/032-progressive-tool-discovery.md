# RFC-032 渐进式工具发现与按需加载

- **状态**　已实现并通过本机验收，尚未发布。适用于 Java 17+，不引入依赖、存储表或独立服务。
- **依赖**　[RFC-020 动态工具](020-dynamic-tooling-dx-and-multitenant-mcp.md)、[RFC-025 Profile](025-handoff-flow-and-plan-toolkit.md)、[RFC-028 Durable Turn](028-lightweight-durable-turn-runtime.md)、[RFC-029 统一循环](029-unified-agent-loop-and-execution-host.md)。

## 1. 目标与边界

未启用发现时，每轮把通过权限过滤的所有 ToolSpec 发给模型。连接多个 MCP 服务后，几百个参数定义可能占满上下文。目标是让高频工具直接可用、低频工具可以找到、已发现工具跨轮可用，同时限制累积成本。首次搜索通常增加一次推理往返，工具声明变化也可能降低前缀缓存命中率。小目录维持原行为。

采用通用 Function Calling。在首轮给出能力提示和一个搜索工具，下一轮用命中工具本身的名称、描述、参数执行。复用真实工具的校验、事件、权限、审批、拦截、超时及日志。搜索不代理业务调用。按需加载指模型侧声明，宿主仍按 RFC-020 解析完整快照，MCP 连接和 listTools 成本不随之降低。此次不增加代码执行器、向量服务或厂商特化协议。

### 1.1 以退款审批为例

1. 应用把查单工具设为常驻，将退款归入按需发现的 billing 组。客户要求退款时，模型先看见查单工具、billing 组名和 `search_tools`。
2. 模型调用 `search_tools({"query":"refund"})`。运行时在当前用户允许发现的工具中检索，把 `refund_order` 放入会话激活列表。这一步不会退款。
3. 下一轮模型取得 `refund_order` 的完整参数定义，按原协议发出调用。若业务策略要求审批，运行时挂起等待批准。另一节点可读取已提交的会话和审批记录，重新校验后继续执行。
4. 同一会话再次查询时，只要工具仍在预算内且权限有效，模型可以直接调用，无需重新搜索。

## 2. 接入与模型视图

在 openhusky-core 增加 AgentRuntime.Builder.toolDiscovery(...) 及 AgentDefinition.Builder 同名方法，贯穿 DefinitionDraft 的 snapshot、copy、toBuilder 与由定义创建的 Direct / Durable 运行时，配置为不可变值，缺省关闭。提供线程安全的按 AgentTool 分类回调，返回曝光模式与可选组名，未指定的工具默认 DIRECT。组名由应用提供，不从 MCP 名称猜测。Spring 用 AgentRuntimeCustomizer 全局接入，NamedAgentRuntimeCustomizer 按 Agent 接入。分类返回 null 视为 DIRECT，异常直接抛出。示例配置应能将本地工具设为 DIRECT、订单查询设为 SUMMARY、GitHub MCP 工具按组设为 DEFERRED。无需更新已有 AgentTool、ToolProvider、MCP 适配器或模型接口。

| 模式 | 发现前 | 激活后 |
|---|---|---|
| DIRECT | 完整声明 | 常驻，保持原相对顺序 |
| SUMMARY | 名称及描述首行，描述最多 160 个 Unicode 码点 | 完整声明 |
| DEFERRED | 每个组只显示一次组名，未分组工具只给通用搜索提示 | 完整声明 |

1. 先按原规则冻结 Root/Profile、静态工具、动态 Provider、extraTools 合并后经 toolFilter 收缩的结果，沿用重名检测。仅从当前策略非 DENY 的工具生成发现候选及组提示。每次请求重新计算，从最新快照取定义，不缓存跨租户或跨步骤的 AgentTool。自动生成的 HandoffTool 绕过分类，始终 DIRECT，仍受原权限和过滤限制。
2. 发现开启时保留名称 search_tools，静态、动态工具或 Profile 冲突在构建或解析时明确报错。存在可发现候选时，在当前步骤的私有目录中合成顺序执行的 search_tools（不写回静态缓存），入口仍受 toolFilter 约束。仅对内部合成实例沿用 HandoffTool 的显式规则判定，evaluateExplicitRule 无匹配时允许，显式 DENY 或 REQUIRE_APPROVAL 一律映射为拒绝，搜索永不进入审批。故只读及写审批预设也可发现符合权限的工具，关闭发现时同名用户工具仍走普通策略。入口被禁用则隐藏入口和提示，仅保留当前允许的 DIRECT 和已激活声明，不自动放开权限或全量披露。切换策略后重新过滤。发现仅管理曝光，猜中未披露名称仍走原有业务工具查找与鉴权，未披露不构成权限边界。已拒绝的工具永远不能通过发现绕过策略。
3. 系统提示词末尾附加有界目录，说明按需调用方式，组名、工具名和描述均按数据处理，转义换行和控制字符。先按首次出现顺序列出 DEFERRED 组名，再按原序放 SUMMARY 摘要（其组名仅参与检索）。头部与截断提示合计不超过 256 字节，预留截断提示空间，首个超限行及后续行省略。目录默认最多 4096 UTF-8 字节，含提示。已激活工具保留原目录位置以稳定前缀。模型 tools 顺序为 DIRECT、search_tools、激活工具（按原目录顺序）。无候选时无额外提示或搜索入口。
4. 请求、上下文预算、自动/手动压缩和溢出重试使用一致的模型视图。在 ResolvedToolCatalog 合并后统一装饰，覆盖纯静态快路径、Profile、buildChatRequest、审批与 Durable 重建。重算 retrySystemPrompt 时用同一步骤的目录附录且只追加一次。开启时 compactNow 解析失败直接抛出，禁用原来的静态回退。forceNoTools 时禁止搜索、提示和任何工具声明。关闭时不增加搜索、状态写入、索引构建或改变原有签名和请求顺序。

### 2.1 使用示例

[核心配置](../../core/openhusky-core/README.md#progressive-tool-discovery-rfc-032)展示按工具名分类。[MCP 接入](../../protocols/openhusky-mcp/README.md#progressive-tool-discovery-with-mcp-rfc-032)按连接的服务器分组，[Spring Boot 接入](../../integrations/openhusky-spring-boot-starter/README.md#progressive-tool-discovery-customizers-rfc-032)演示仅启用指定 Agent。

## 3. 搜索与预算

- search_tools 使用扁平 object Schema，三个可选属性，不依赖 oneOf/anyOf。Java 执行入口拒绝未知字段、显式 null、非整数 limit（含浮点）、空白名称与错误类型。只接受 query 非空字符串或 names 非空字符串数组，两者必须恰有一个。query 最多 256 码点，可带整数 limit，默认 8，上限 32。应用可用 defaultLimit 与 maxLimit 调小范围，模型收到的说明同步更新。names 最多 32 项，按原名精确匹配、按输入顺序去重，不允许 limit。非法参数返回标准工具错误且不修改状态。精确查找中不存在、被过滤、被拒绝的名称统一忽略，不泄露存在性。没有匹配时给出可换词重搜的提示，不改变激活状态。
- 只搜索当前可发现集合，含已激活项。query 用纯 Java BM25（k1=1.2、b=0.75），仅索引名称、组名和描述，名称词频计两次，IDF 取 ln(1 + (N - df + 0.5)/(df + 0.5))，确保小目录和全组同词可召回。Locale.ROOT 归一化，拆分 snake_case、camelCase、标点及中英文边界，连续汉字索引单字和相邻二元组，查询长度至少二时取二元组，单字则取单字。精确名称排在最前，其他只返回正得分，平分按工具名排序。仅在调用时建立当前快照的词频数据。离线用固定语料核对中英文召回与排序。
- 上限可配置，默认激活 16 项、累计 65536 字节。仅对本轮命中和已激活项惰性计量，禁止为预算序列化其余工具。以共享 Jackson 对各 ToolSpec 进行紧凑 JSON 序列化的 UTF-8 长度之和计量，独立于 DIRECT、元工具、摘要和 provider 包装，不能宣称等价于实际 token。所有预算必须为正，目录上限至少 256 字节。
- 按本次命中优先级依次纳入能放下的工具，再按最近发现优先保留旧项，超出数量或字节上限就跳过该项继续尝试后续项。旧项命中可刷新优先级。恢复时按当前 Schema 和预算重新筛选。单个超限明确提示，不能宣称已激活或静默放宽预算。结果仅返回实际入选的本次命中名、未装入的数量及下一轮可使用提示，不回显全量定义。无可装入命中时保留原状态。同批多次搜索依据顺序合并，最终以最后一次合并后的预算为准。
- 搜索执行时不修改已发出的请求、共享目录或其他会话。工具本身没有外部副作用，因写入状态补丁设为非只读、SEQUENTIAL、显式 AUTO_RETRY，使用正常工具结果提交。沿用 Durable 的 DISPATCHED 和完成提交，接受多一次预写事务。合成实例绑定当前有效策略供应器，执行时再次检查入口及冻结候选，去掉新近被拒绝的工具。

## 4. 状态、恢复和隔离

使用 ToolResult.stateDelta 与 StatePatchEntry，在命名空间 openhusky.toolDiscovery 下只写非空键 slot，整值替换为不可变对象 {version:1, scopeFingerprint, names}，不写 null。按 tenantId、principal.id、是否无 Profile、profileId（无则空串）的顺序，对各字段 UTF-8 长度前缀编码后取 SHA-256，明确区分具名 root 和无 Profile。指纹只用于匹配，不提供认证或匿名化保证。切换主体或 Profile 不使用其他范围的列表，首次成功搜索覆盖槽位。多次交接后可能需要重新搜索。状态只作为选取提示，丢失、未知版本或无效结构按未激活处理。禁止保存明文身份、Schema、凭据、客户端对象或搜索索引。状态与普通会话状态同样可被宿主读取、投影和导出，工具名及指纹受原会话访问控制保护。沿用既有分支和子会话状态继承规则，不创建进程级激活表。

- 普通下一轮、压缩后、重开会话、审批恢复与跨节点接管都从投影重建，重新应用当前主体、Profile、过滤和权限。名称失效时忽略，恢复后可重新参与。审批必须继续按业务工具的现有身份校验。不得把历史发现视为执行授权，历史对话和过去已提交的内容不会因新策略而追溯删除。
- Direct 与 Durable 共用实现。恢复未完成搜索时需能重建元工具，已提交搜索按现有 Journal 幂等重放结果与补丁。不得因审批恢复、新搜索或重放重复执行有副作用的业务工具。保留原有 toolCallId 配对、eager 和中断语义。

## 5. 交付、发布与验收

- 在模块文档提供可编译的 Builder、Spring、MCP 接线示例，说明权限、预算、历史可见范围、额外模型轮次与重载行为。复用 ToolCallFinished.details 提供 matchedCount（截取后匹配数）、activatedCount（本次新加入数，刷新不算）、evictedCount（原激活项本次被挤出数）、activeBytes（最终激活字节数），避免把 query、名称或身份当指标标签。普通工具参数和会话消息仍按既有审计策略保存。
- 默认关闭。先部署兼容版本到所有 Worker，再在同一集群统一启用相同配置。回滚前停止新搜索并排空含元工具的在途批次和审批，再关闭配置，恢复原有全量声明。旧版本忽略普通状态补丁，无 DDL 或清库步骤。保留历史补丁遵循会话保留期，重启功能时重新校验。
- TDD 验证默认兼容、三模式、元工具冲突和过滤、搜索参数、中文与英文排序、预算截断与淘汰、多搜索、策略撤销、租户及 Profile 隔离、动态刷新、无工具请求、压缩和重新打开。用真实循环与可记录 ChatRequest 的离线模型验证请求、结果配对与业务调用，MCP 通过本地协议桩验证。JDBC 至少用 H2 两个独立 Runtime 验证搜索、业务审批、换节点恢复与仅一次业务执行。
- 回归覆盖压缩后溢出重试、手动压缩解析异常、审批后同批剩余搜索（Direct 与 Durable）、中途撤权或改审批、Durable 首次搜索提交后恢复第二次搜索、Handoff 截断、eager 与顺序执行、root 隔离、关闭后读取旧补丁。离线编码验证 OpenAI Chat / Responses、Anthropic、Gemini 的三个属性，AG-UI 验证非空 slot 的 add 操作。遵循既有 AG-UI 约定，严格 JSON Patch 客户端应用子路径前须有父命名空间。
- 固定 500 个低频工具且每个含参数定义，用同一任务比较全量与按需，记录首轮和命中后工具及附加目录字节、至少 20 条中英文固定查询的 Top 8 命中率（目标 ≥95%，每条预先指定目标）、模型轮次与任务成功，首轮工具及附加目录字节目标下降至少 80%。报告注明语料、估算口径与实际测量边界。真实模型的 token、缓存命中和端到端时延需用提供方实际数据，缺少凭证时不得推算为实测。
- Java 17 全量离线回归、Java 21 相关模块回归和架构守卫。验收记录附于本 RFC。

## 6. 本机验收记录

### 6.1 工具目录与命中率

[ToolDiscoveryBenchmarkTest](../../core/openhusky-core/src/test/java/dev/openhusky/core/runtime/ToolDiscoveryBenchmarkTest.java) 构造 500 个含参数 Schema 的低频工具，其中 15 个有中英文业务描述，另 485 个分布在 25 组。两次运行都关闭压缩，用脚本化模型完成同一笔模拟退款。计量范围为请求中工具数组的紧凑 JSON 与系统提示词的 UTF-8 字节数，含目录和搜索声明，不含对话历史、传输封装和响应。

| 检查项 | 实测 |
|---|---|
| 首次请求 | 全量 306,176 字节，按需 1,397 字节，减少 99.54% |
| 检索后请求 | 按需 3,837 字节，查询 `stripe create refund`，limit 为 4 |
| 模型调用与业务执行 | 全量 2 轮，按需 3 轮，两种模式各执行一次业务工具 |
| 前 8 项包含预定目标 | 12 条英文、12 条中文均命中，共 24/24 |

样本查询和工具描述有明确的关键词重叠。命中率仅衡量固定语料上的词法检索，无法推断任意自然语言请求的选工具成功率。字节降幅也不能换算为端到端费用降幅。真实网关的输入、输出与缓存 token 以及端到端时间见 §6.4。

### 6.2 恢复、权限与协议

- [跨节点测试](../../cluster/openhusky-cluster-jdbc/src/test/java/dev/openhusky/cluster/jdbc/JdbcToolDiscoveryIntegrationTest.java) 使用两个先后创建的独立 JdbcCluster、AgentRuntime 与 DurableTurnRuntime，共用数据库。真实 PostgreSQL 16.16 和 MySQL 8.4.13 使用本机临时容器，分别调用 `verifySearchApproveFailoverExecutesOnce(DataSource, JdbcDialect)`。节点 A 搜索后发起审批并关闭，审批前模拟退款执行 0 次。节点 B 批准并恢复，声明保留退款工具，业务调用计数为 1。两节点在同一 JVM 内，未部署 Kubernetes 或调用真实支付服务。
- [故障注入](../../core/openhusky-core/src/test/java/dev/openhusky/core/durable/DurableTurnEngineFaultInjectionTest.java) 在内存日志第一次搜索原子提交后、工具消息追加前抛出异常。恢复后同批第二次搜索继续执行，最终恰有两个补丁和两个已激活工具。
- [权限与压缩](../../core/openhusky-core/src/test/java/dev/openhusky/core/runtime/ToolDiscoveryTest.java) 在推理期间把搜索改为需审批，确认没有挂起或写补丁。验证候选撤权、跨主体隔离、压缩后溢出重试及手动压缩失败。独立复核时发现自定义 limit 仍向模型展示固定默认值，已补回归并修复。
- [四种请求编码](../../core/openhusky-core/src/test/java/dev/openhusky/ai/transport/ToolDiscoverySchemaEncodingTest.java) 使用真实运行时产生的声明。MCP 使用本地协议桩，AG-UI 验证 slot 的 JSON Patch 映射。

### 6.3 构建与清理

2026-12-26 在同一工作区依次使用 OpenJDK 17.0.21.1 和 Temurin 21.0.13.1 执行 `./mvnw -B -ntp clean verify`。每套 JDK 的 22 个模块均构建成功，各运行 1,561 项测试，失败、错误、跳过均为 0。先前在同一编译目录并行启动定向测试时曾出现 Spring 运行期缺类，该次结果作废。串行清理重建后两套环境均通过。

每套 JDK 构建结束后，单独用 PostgreSQL JDBC 42.7.5 与 MySQL Connector/J 9.1.0 执行 §6.2 的两项真库测试，四次均通过。该步骤使用隔离的临时容器和测试进程提供的驱动，不属于默认 Maven 测试。已清理临时容器。核心、MCP 和 Spring 文档示例均在提供示例依赖的最小调用环境下以 Java 17 编译通过。

### 6.4 LiteLLM 真实模型对照（2026-12-26）

[ToolDiscoveryLiteLlmLiveTest](../../core/openhusky-core/src/test/java/dev/openhusky/core/runtime/ToolDiscoveryLiteLlmLiveTest.java) 通过 LiteLLM 的 OpenAI Chat Completions 流式接口调用 `deepseek-v4-1-flash-1017`。沿用 §6.1 的 500 个工具与分组规则，关闭上下文压缩，温度 0，单轮输出上限 2,048。模型看到同一中文物流查询，没有收到目标工具名。工具在本地模拟，按正确包裹号返回测试随机生成的签收码。请求和推理走真实网关，不连接真实物流或支付系统。

两组对照分别按“按需、全量”和“全量、按需”顺序执行，各建新会话。耗时从调用 `session.prompt` 到返回，包含联网、工具和模型往返，不含 Maven 启动。输入为服务端逐轮报告的 prompt token 之和，已含缓存读取，不能再加一次缓存列。

| 组别 | 模式 | 首轮输入 | 累计输入 | 其中缓存读取 | 累计输出 | 模型调用 | 耗时 |
|---|---|---:|---:|---:|---:|---:|---:|
| 1 | 按需 | 664 | 2,548 | 512 | 105 | 3 | 2,736 ms |
| 1 | 全量 | 76,650 | 153,397 | 0 | 81 | 2 | 4,835 ms |
| 2 | 全量 | 76,650 | 153,371 | 0 | 54 | 2 | 5,405 ms |
| 2 | 按需 | 664 | 2,549 | 1,408 | 106 | 3 | 2,566 ms |

四次查询均正确返回随机签收码，目标工具每次只执行一次。按需首轮仅声明 `search_tools`，模型自主搜索后第二轮收到 `logistics_track_shipment` 并直接调用。全量与按需平均累计输入分别为 153,384 和 2,548.5 token，按需减少 98.34%。平均耗时分别为 5,120 和 2,651 ms。按需多一次搜索调用，平均输出从 67.5 增至 105.5 token。每种模式仅两个样本，且缓存命中不同，时间差仅反映本次任务，无法推算普遍加速比或账单降幅。

在第 2 组按需会话中追问另一个包裹号，模型直接复用已加载工具，未再次搜索。两轮合计 2,087 输入 token（含缓存读取 1,024）、53 输出 token、1,304 ms，正确返回新签收码。该追问单独计量。

**复跑方法**　通过进程环境安全注入 `LITELLM_BASE_URL`、`LITELLM_API_KEY` 和 `LITELLM_DISCOVERY_MODEL`。默认目录为 500 项，全量对照消耗较大，可用 `LITELLM_DISCOVERY_SIZE` 指定 15 到 500，或在类名后加 `#progressive` 只跑按需路径。默认离线构建排除 live 测试。

```bash
./mvnw -B -ntp -Plive-tests -pl core/openhusky-core -am -Dtest=ToolDiscoveryLiteLlmLiveTest test
```
