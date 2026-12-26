# OpenHusky 生产级演进路线图（Roadmap · `0.7.x – 1.0`）

> **当前基线**：OpenHusky `0.7.2`（开发分支 `0.7.3-SNAPSHOT`）已全面完成旧版 Roadmap 的 Phase 1–5、异步唤醒（RFC-014 ~ RFC-019）、企业准入与生态闭环（RFC-020 ~ RFC-027）、持久化执行与统一主循环（RFC-028 ~ RFC-029），以及面向 1.0 的核心收敛（`AgentDefinition`、`RuntimeInfrastructure`、`DurableInfrastructure`，详见 [architecture-towards-1.0.md](architecture-towards-1.0.md) 与 [api-freeze-1.0.md](api-freeze-1.0.md)）。
>
> **本版目标**：面向 **企业级规模化落地（ToB 多租户合规 / 高并发 ToC 治理）** 与 **一线开发者体验（DX / DevUI / Eval 闭环）**，系统性补齐对标 **Google ADK (Java/Python)、AgentScope (Java/Python)、OpenAI Agents SDK、LangGraph、PydanticAI** 的关键能力短板。
>
> **不可突破的架构铁律（ArchUnit 自动守卫）**：
> 1. **微内核零框架**：`core/*`、`protocols/*`、`sandbox/*`、`cluster/*`、`extensions/*` 严禁引入 Spring、Reactor、Netty、JPA/Hibernate、`TransmittableThreadLocal`；编译基线保持 **Java 17+**（JDK 21+ 自动启用原生虚拟线程，全部经由 `HuskyExecutors` + `ReentrantLock`）。
> 2. **SPI 在内核，重生态放外环**：动态工具、动态鉴权、内容护栏、配额、产物与长期记忆仅在微内核定义极简零依赖 SPI 与纯 JDK 基础实现；云厂商 SDK（如 AWS Bedrock）、Redis 加速层、Mem0/S3 适配、轻工作流与通用 DevUI 严格隔离在独立外环模块。
> 3. **克制与取舍**：坚决不做重型 DAG/图虚拟机、不做确定性回放引擎、不做重型 VectorStore/ETL RAG 生态、不做 `MsgHub` 群聊广播、不做已被 MCP `2026-07-28`（SEP-2577）废弃的 Sampling/Roots、不在 Spring Boot Starter 中默认自动装配高危 `AgentSandbox`。

---

## 一、历史里程碑归档（`0.5.0 – 0.6.0` · 已全部交付）

旧版 Roadmap 的全部 5 个阶段及 `0.6.0` 异步唤醒体系均已上线（详见 [CHANGELOG.md](../CHANGELOG.md)）：

| 阶段 / RFC | 交付内容 | 状态 |
| :--- | :--- | :--- |
| **RFC-014** | 无状态多 Pod 分布式运行时（`openhusky-session-jdbc` + `openhusky-cluster-jdbc`、Fencing Lease、跨 Pod `steer`/`followUp`/`abort`、`ApprovalMode.SUSPEND`、可续传 `Last-Event-ID` SSE、`SIGTERM` 优雅停机） | ✅ 已发布 (`0.5.0`) |
| **RFC-015** | `protocols/openhusky-a2a` Agent2Agent Client & Server + Spring Boot MVC 自动装配 | ✅ 已发布 (`0.5.0`) |
| **RFC-016** | 流式 Eager Tool Execution、TTFT/三阶段取消埋点、`RunTerminationReason.NO_PROGRESS` | ✅ 已发布 (`0.5.0`) |
| **RFC-017** | OTel GenAI 2025–2026 升级 + `extensions/openhusky-eval`（轨迹录制、Fail-Closed 离线回放、混沌 `FaultInjector`、ATIF v1.2 / OpenAI RL 导出、`pass@k`/`pass^k`） | ✅ 已发布 (`0.5.0`) |
| **L4 SPI & Phase 5** | 厂商中立 L4 远端沙箱 SPI + `sandbox/openhusky-sandbox-instabox`；全仓按能力域目录收拢（19 Reactor / 15 发布库 + BOM） | ✅ 已发布 (`0.5.0`) |
| **RFC-018 / RFC-019** | 非破坏性步边界 `Command.Inject`、统一同步/异步 `SubagentTool`（`wait_seconds`）、纯 JDK 持久化定时唤醒 `ScheduleDispatcher` + `JdbcScheduleStore`、零往返展示型工具 `endsTurnOnSuccess()`、O(window) 会话加载与 `ContextStrategy` SPI | ✅ 已发布 (`0.6.0`) |

> 旧版 Roadmap 遗留的 2 项低优可选项（`cluster/openhusky-cluster-redis` 与跨会话长期记忆）已重新评估并并入下方新版 Roadmap。

---

## 二、新版 Roadmap 总览与优先级分层（RFC-020 ~ RFC-028+）

| 优先级 | RFC | 主题 | 涉及模块 | 核心解决的落地 / 体验痛点 |
| :--- | :--- | :--- | :--- | :--- |
| **P0** | **RFC-020** | **动态工具集、`ToolContext.state()`、Schema DX 与多租户 MCP 闭环** | `openhusky-core`, `openhusky-mcp`, `openhusky-eval` | ✅ **已实现**（[RFC-020](rfc/020-dynamic-tooling-dx-and-multitenant-mcp.md)）：解除工具集构建期写死与 MCP 跨租户 Session 串号；一等暴露 `ToolContext.state()` 与 `ToolContextKey<T>`；修复 `Map.copyOf` 缓存漂移与 `@ToolParam` Target Bug；增强 Schema 注解与参数校验 |
| **P0** | **RFC-021** | **企业云模型网关基座、多模态文档与 `ModelCatalog` 外置化** | `openhusky-ai` (+ 下游序列化/投影/OTel/A2A 联动) | ✅ **已实现**（[RFC-021](rfc/021-cloud-gateway-multimodal-and-catalog.md)）：`RequestAuth` 动态鉴权/签名 SPI；纯 JDK 零依赖支持 Azure OpenAI、Vertex AI Gemini、火山方舟 Ark；新增 `DocumentBlock`（PDF/文档）；`ChatRequest.serverTools` + `AgentRuntime`/`RunOptions` 透传；`ModelCatalog` JSON 外置化与前缀匹配 |
| **P0** | **RFC-022** | **内容安全护栏（同步 / 并行 / 流式拦截）与跨 Run 租户配额** | `openhusky-core`, `openhusky-agui`, `openhusky-otel` | ✅ **已实现**（[RFC-022](rfc/022-guardrails-and-tenant-quotas.md)）：补齐内核级 `InputGuardrail`（`BLOCKING` + `PARALLEL_TRIPWIRE`）、`OutputStreamGuardrail`（流式滑窗实时掐断与一致落盘）、`QuotaPolicy`（跨 Run/子代理/唤醒统一账本 + HTTP 429）；防 BYOK 旁路 |
| **P0** | **RFC-023** | **OTel GenAI Metrics、Spring Boot 多模型/多 Agent 装配与 JDBC 方言开放** | `openhusky-otel`, `openhusky-spring-boot-starter`, `openhusky-session-jdbc`, `openhusky-cluster-jdbc` | ✅ **已实现**（[RFC-023](rfc/023-otel-metrics-spring-multiagent-and-sql-dialect.md)）：补齐 OTel `Meter` 指标（TTFT/Token/Tool/HITL/DoomLoop/Guardrail/Quota/Run/Retry）；Starter 打破单模型/单 Agent 假设并解耦单机 JDBC SessionStore；补齐 MySQL/PG 独立迁移脚本与可扩展 `SqlDialect` SPI |
| **P1** | **RFC-024** | **`ArtifactStore` 产物存储（修复多 Pod Offload）、极简长期记忆与 `KnowledgeRetriever` + Citation** | `openhusky-core`, `openhusky-cluster-jdbc`, `openhusky-spring-boot-starter` | ✅ **已实现**（[RFC-024](rfc/024-artifacts-memory-and-knowledge-citation.md)）：根治 `OutputOffloadToolInterceptor` 默认丢原文与多 Pod 本地磁盘失效；提供零中间件多 Pod `JdbcArtifactStore` / `JdbcMemoryStore` + `ArtifactToolkit` / `MemoryToolkit` / `AsyncMemoryIngestionListener`；标准化 `KnowledgeRetriever` + AG-UI `Citation` 溯源 |
| **P1** | **RFC-025** | **同 Session `Handoff`（`AgentProfile`）与轻量确定性编排（`extensions/openhusky-flow`）** | `openhusky-session`, `openhusky-core`, `extensions/openhusky-flow`, `openhusky-agui`, `openhusky-otel` | ✅ **已实现**（[RFC-025](rfc/025-handoff-flow-and-plan-toolkit.md)）：补齐零二次复述延迟的同 Session 角色移交（0 DDL、全兼容多 Pod 与 `SUSPEND` HITL）；新增零依赖外环 `openhusky-flow` 提供 `Sequential`/`Parallel`/`Router`/`Loop` + `outputKey`；轻量 `PlanToolkit` |
| **P1** | **RFC-026** | **通用嵌入式 DevUI（`extensions/openhusky-devui`）与 Eval LLM-Judge 闭环** | `extensions/openhusky-devui`, `extensions/openhusky-eval`, `openhusky-spring-boot-starter`, `openhusky-harness` | ✅ **已实现**（[RFC-026](rfc/026-eval-llm-judge-and-embedded-devui.md)）：`openhusky-eval` 补齐 `LlmJudgeGrader`、声明式 `EvalSet` JSON 与离线 HTML A/B Diff 报告；推出可挂任意 `AgentRuntime` 的通用 `OpenHuskyDevUi`（Trace 瀑布流 / State Diff / Compaction / 一键导出 EvalSet）与 Spring Boot 默认关闭 `/openhusky-ui` 挂载 |
| **P1** | **RFC-027** | **MCP 生态完整闭环（Resources/Prompts 桥接 + 纯 JDK MCP Server）** | `protocols/openhusky-mcp` | ✅ **已实现**（[RFC-027](rfc/027-mcp-resources-prompts-and-pure-jdk-server.md)）：`McpResourceToolkit`（按需只读资源）+ `serverInstructions()` 聚合 + `McpPromptMapper`；新增 `dev.openhusky.mcp.server`（纯 JDK `HttpServer` + Stdio，Stateless-first，将 `@Tool`/`AgentRuntime` 暴露为 MCP Server）与 Starter 装饰器组合修复 |
| **P0** | **RFC-028** | **轻量持久化 Turn 运行时、权威崩溃恢复与工具预写日志** | `openhusky-session`, `openhusky-core`, `openhusky-session-jdbc`, `openhusky-cluster-jdbc`, `openhusky-agui`, `openhusky-otel`, `openhusky-spring-boot-starter` | ✅ **已实现**（[RFC-028](rfc/028-lightweight-durable-turn-runtime.md)）：`DurableTurnRuntime`、11 阶段 `ContinuationCheckpoint`、Fail-Closed `ToolRecoveryPolicy`（默认 `SUSPEND_FOR_RECONCILIATION`）与对账审计、DB 时钟 + 立即递增 Fencing Lease、统一 `openhusky_approvals`、两阶段 `RunControlPlane`、逻辑单流 `DurableAgUiStreamBridge` |
| **P0** | **RFC-029** | **统一 Direct 与 Durable 主循环（`TurnExecutionHost`）** | `openhusky-core` | ✅ **已实现**（[RFC-029](rfc/029-unified-agent-loop-and-execution-host.md)）：Direct 与 Durable 共享同一套 4 阶段 `AgentLoop.runTurn` 推理内核（`PROCESS_INPUT → CALL_MODEL → EXECUTE_TOOLS → ROUTE_AFTER_TOOLS`），退场重复的 `DurableTurnExecutor`，零 Direct 额外开销 |
| **P1** | **RFC-030** | **Durable 跨 Pod 唤醒接缝与纯 JDBC 高频轮询降压** | `openhusky-core`, `openhusky-cluster-jdbc`, `openhusky-agui`, `openhusky-spring-boot-starter` | ✅ **已实现**（[RFC-030](rfc/030-durable-wakeup-seam-and-jdbc-polling-optimization.md)）：微内核新增极简跨 Pod 唤醒接缝 `TurnWakeupChannel` 与 Worker 空载指数退避；`ScheduleDispatcher` 按 `nextDueAt` 动态睡眠；`JdbcEventStreamPoller` 批量 `IN (...)` 拉取 + `DurableAgUiStreamBridge` 高频 token 微批合并；PG `LISTEN/NOTIFY` 健康态自动降频兜底并统一唤醒 Durable Worker；补齐本机 H2 文件模式一键开发实践 |
| **P1** | **RFC-031** | **PG/MySQL + Redis 混合集群加速** | `cluster/openhusky-cluster-redis`, `openhusky-agui`, `openhusky-spring-boot-starter`, `openhusky-bom` | 🧪 [已实现，待发布](rfc/031-redis-hybrid-cluster-overlay.md)。JDBC 负责业务持久化，Redis 加速事件回放、控制通知、任务唤醒和跨 Pod 租户配额。 |
| **P1** | **RFC-032** | **渐进式工具发现与按需加载** | `core/openhusky-core`、`core/openhusky-ai` | [扩展修订已通过本机验收，待发布](rfc/032-progressive-tool-discovery.md)。支持按权限发现、激活预算与会话恢复，可自定义检索和按模型启用原生加载。 |
| **P0** | **RFC-033** | **[可恢复交互与异步工具](rfc/033-resumable-interactions-and-async-tools.md)** | `openhusky-core`、`openhusky-cluster-jdbc`、`openhusky-cluster-redis`、`openhusky-agui`、`openhusky-otel`、`openhusky-spring-boot-starter`、可选 `openhusky-a2a` | 已实现并通过[独立验收](guides/rfc-033-interactions-verification.md)，默认关闭。让原任务等待用户补充资料或外部系统返回结果，收到后继续执行。 |
| **P1** | **[RFC-034](rfc/034-tool-argument-policies-and-conditional-approval.md)** | **工具参数级权限与条件审批（已验收，按需注册）** | core、AG-UI、A2A、OTel | 按实际参数决定放行、一次审批或拒绝，覆盖改参、跨节点恢复与异步派发 |
| **P2** | **RFC-035+** | **多云 / 多模态 / 生态外环扩展池（按需触发）** | `providers/openhusky-ai-bedrock`, `extensions/*`, `protocols/openhusky-agui`, `cluster/openhusky-cluster-sqlite` | AWS Bedrock Converse 外环模块（`aws-sdk-auth` + 纯 JDK `HttpClient` + `AwsEventStreamDecoder`）；`AudioBlock`/`VideoBlock`；单机 `cluster/openhusky-cluster-sqlite`；Vercel AI SDK v5/v6 UI Stream & OpenAI Compat 可选适配；S3 Artifact / Mem0 Memory / `EmbeddingModel` SPI / 商业与国产 DB 方言包 |

---

## 三、分阶段详细规划

### 第一梯队（P0）：解除企业落地硬阻塞

#### RFC-020 · 动态工具集、`ToolContext.state()`、Schema DX 与多租户 MCP 闭环（✅ 已实现，详见 [RFC-020](rfc/020-dynamic-tooling-dx-and-multitenant-mcp.md)）
- **核心问题**：
  1. `AgentRuntime.tools` 构建期静态冻结（且 `Map.copyOf` 导致工具顺序跨 JVM 漂移，隐蔽击穿 Anthropic/OpenAI Prompt Cache）；
  2. `ToolContext` 底层已通过 `BatchResultLedger` 透传 CoW 状态快照，却隐藏在无类型 `"projectedState"` 魔法键中，且缺少嵌套可变容器深冻结；
  3. `@ToolParam` 的 `@Target` 缺失 `RECORD_COMPONENT` / `FIELD`（与 `JsonSchemaGenerator` 现有扫描逻辑不一致），且 Schema 不支持 Jakarta Bean Validation / Swagger `@Schema` / `sealed` 多态；
  4. `McpAuthProvider` 无法感知请求级 `Principal`/`toolAttributes`，`StreamableHttpMcpTransport` 单一全局 `sessionId` 在多租户 SaaS 下存在跨租户会话串号风险，`tools/list_changed` 无法热更新到 `AgentRuntime`。
- **关键交付**：
  1. **即刻缺陷修复**：`AgentRuntime.tools` 改为确定性有序不可变 Map；修复 `@ToolParam` `@Target` 注解目标；`BatchResultLedger` / `SessionProjector` 增加嵌套集合 `deepFreeze`。
  2. **一等 `ToolContext.state()` 与 `ToolContextKey<T>`**：保留旧 7 参构造兼容，新增 `state()` / `state(namespace)` / `stateValue(...)` 固化 *Snapshot Isolation + Sequential Read-Your-Writes* 契约；引入类似 gRPC `Context.Key` 的 `ToolContextKey<T>`（避免泛型化 `AgentRuntime<D>` 引发通配符灾难）。
  3. **动态工具 SPI（`ToolProvider`）**：
     - `AgentRuntime.Builder.toolProvider(ToolProvider)` + `RunOptions.Builder.extraTools(...)` / `.toolProvider(...)` / `.toolFilter(...)`；
     - Step 入口解析并冻结为 Prefix-Preserving 的 `ResolvedToolCatalog`，统一透传至 `ModelStepExecutor`、`EagerToolDispatcher`、`ToolBatchExecutor`、`ToolInvocationRunner`、`ApprovalCheckpointRecovery`（动态工具禁止覆盖静态内置工具，Fail-Closed）；
     - `openhusky-eval` 配套新增 `ReplayToolProvider.fromCassette(...)` 保障动态/MCP 轨迹离线回放。
  4. **多租户 MCP 与热刷新**：
     - `McpRequestContext(serverName, principal, toolAttributes)` 显式透传至 `McpAuthProvider` 重载方法与 `StreamableHttpMcpTransport`（零 ThreadLocal）；
     - `StreamableHttpMcpTransport` 新增 `SessionMode`（`SHARED_STATEFUL` / `STATELESS` / `TENANT_SCOPED_STATEFUL` 有界 LRU+TTL）并支持复用共享 JDK `HttpClient` 连接池；
     - `McpToolkit` 实现 `ToolProvider`，将 `onToolsChanged` 接线到防抖单 Server 虚拟线程增量刷新 + 可选惰性 TTL 刷新。
  5. **零依赖 Schema 与参数校验增强**：
     - `@ToolParam` 补充 `defaultValue` / `pattern` / `minimum` / `maximum` / `minLength` / `maxLength` / `notBlank`；
     - `JsonSchemaGenerator` 反射按类名可选识别 Jakarta/Javax Validation 与 Swagger `@Schema`（0 新增依赖），支持 `sealed interface`/`class` 生成跨厂商兼容的 `anyOf`；
     - `AnnotatedToolScanner` 预编译约束并在执行前返回结构化自纠错 `ToolResult.error(...)`，补 `@JsonProperty` 参数名回退与清晰 `-parameters` 报错引导。

#### RFC-021 · 企业云模型网关基座、多模态文档与 `ModelCatalog` 外置化（✅ 已实现，详见 [RFC-021](rfc/021-cloud-gateway-multimodal-and-catalog.md)）
- **架构四象限边界**：
  - **内核内置（`core/openhusky-ai`，0 新增依赖）**：`RequestAuth` SPI、Azure OpenAI、Vertex AI Gemini、Volcengine Ark、`DocumentBlock`、`ChatRequest.serverTools`、`ModelCatalog` JSON 外置化；
  - **外环可选模块（P2）**：`providers/openhusky-ai-bedrock`（隔离 AWS IAM 凭证链与二进制 EventStream 帧协议）；
  - **SPI 留给接入方**：Azure Entra ID (`azure-identity`)、GCP ADC (`google-auth-library`)、企业内网 OAuth/STS/HMAC 均以 3–5 行代码对接 `RequestAuth`；
  - **暂不内置**：全双工 WebSocket Realtime 语音（未来独立 `protocols/openhusky-realtime`）、独立 `EmbeddingModel`（延后至语义记忆扩展按需引入）。
- **关键交付**：
  1. **`RequestAuth` 动态鉴权/请求签名 SPI**：`Map<String, String> headers(RequestContext(providerId, method, uri, body))`，内置 `bearer(Supplier<String>)` / `header(...)` / `dynamicHeaders(...)` 工厂，接入 `ProviderConfig` 与 `TransportSupport`。
  2. **Azure OpenAI & Vertex AI Gemini & 火山方舟 Ark**：
     - `Providers.azureOpenAi(...)`（v1 统一端点 + legacy deployment 模板 + `api-key`/Bearer 双支持）；
     - `GoogleGeminiProvider` 支持可配置模型路径模板 + `Providers.vertexAiGemini(project, location, RequestAuth)` / `vertexAiGeminiExpress(apiKey)`；
     - `OpenAiCompat.volcengineArk()` + `Providers.volcengineArk(...)`。
  3. **`ContentBlock.DocumentBlock`（PDF / 文档多模态）**：
     - 完整映射 OpenAI Responses (`input_file`)、OpenAI Chat (`file`)、Anthropic (`document`)、Gemini (`inlineData`/`fileData`)；
     - 同步联动 `SessionJsonCodec`、`HeuristicTokenEstimator`、`StructuredCompactor`、`OtelGenAiContentMapper`、`A2aMessageMapper`。
  4. **Provider 服务端内置工具通道（`ChatRequest.serverTools`）**：
     - 解决 `extraOptions` 覆盖 `tools` 的冲突；提供 `ServerTool.webSearch()` / `codeExecution()` / `urlContext()` + `ServerTool.raw(JsonNode)` 逃生舱；响应端 grounding/citations 统一落入 `AssistantMessage.metadata()`，绝不伪造 `ToolCallBlock`。
  5. **`ModelCatalog` 外置化与智能匹配**：
     - 内置模型清单迁入 `META-INF/openhusky/models.json`（补齐主流新模型与国产模型），新增 `fromJson` / `mergeFromJson` 分层覆盖 API，以及剥离网关前缀（`openai/`、`anthropic/`、`us.anthropic.` 等）的别名回退匹配。

#### RFC-022 · 内容安全护栏（同步 / 并行 / 流式拦截）与跨 Run 租户配额（✅ 已实现，详见 [RFC-022](rfc/022-guardrails-and-tenant-quotas.md)）
- **核心架构结论**：护栏必须落在 **`openhusky-core`（挂在 `AgentRuntime`）**，绝不能挂在 `openhusky-ai`（易被 BYOK `RunOptions.llmClient()` 旁路且缺失 `Principal`/`SessionState`）或仅挂在 `openhusky-agui`（漏检 `prompt()`/A2A/`steer`/`followUp`/`Inject`）。`RunOptions` 仅允许叠加更严护栏，不允许跳过 Runtime 底线。
- **关键交付**：
  1. **`InputGuardrail` SPI（同步 + 并行 Tripwire）**：
     - 卡在 `AgentLoop` 持久化 `UserMessage` 之前，统一覆盖 `USER_PROMPT` / `FOLLOW_UP` / `STEERING` / `CONTEXT_INJECT`；
     - 支持 `BLOCKING`（`Allow` / `Modify` PII 脱敏后落盘 / `Block` 返回安全拒答）与 `PARALLEL_TRIPWIRE`（`HuskyExecutors` 与主模型并发执行 + 延迟落盘 Staged Commit + `EagerToolDispatcher` 门控防抢跑副作用 + 可选首段输出闸门 + 触发即 `AbortSignal` 熔断）。
  2. **`OutputStreamGuardrail` SPI（流式输出实时审核）**：
     - 嵌入 `ModelStepExecutor.invokeStepChain` 的 `StreamEvent -> AgentEvent` 翻译管道（每次尝试含重试自动新建 `Session`，区分 `TEXT` 与 `THINKING` 通道）；
     - 支持 `Emit` / `Hold`（滑窗防跨 chunk 拆词）/ `Block(replacementText, retractPrevious)`（立即通过每步子 `AbortSignal` 掐断上游 SSE + 取消 Eager 工具），并在终态用干净文本回写 `ChatResponse`，确保 **前端所见 == 落盘所存 == 下轮上下文所读**。
  3. **`QuotaPolicy` SPI（跨 Run / 多 Pod 租户配额与限流）**：
     - 完整闭环 `acquireRun` → `checkBeforeStep`（`Allow` / 可中断 `Throttle` / `Deny`）→ `recordStepUsage` → `releaseRun`，统一归集主 Run、`SubagentTool` 子 Run 与定时/异步唤醒；
     - 新增 `RunTerminationReason.GUARDRAIL_BLOCKED` / `QUOTA_EXCEEDED`、`AgentEvent.GuardrailTriggered` / `QuotaExceeded`、`AgUiHttpProtocol` 映射 **HTTP 429 + `Retry-After`**；同步向后兼容补齐 `StepInterceptor.Context` 的 `Principal` / `AbortSignal` / `turnIndex`。
  4. **零依赖内置基础实现**（第三方审核服务留给接入方扩展）：
     - `RegexPiiGuardrail`、`KeywordBlocklistGuardrail`（纯 Java AC 自动机滑窗）、`SlidingWindowBatchOutputGuardrail`（通用分片滑窗骨架，10 行代码对接阿里云绿网/OpenAI Moderation/Model Armor）、`InMemoryTenantQuotaPolicy`。

#### RFC-023 · OTel GenAI Metrics、Spring Boot 多模型/多 Agent 装配与 JDBC 方言开放（✅ 已实现，详见 [RFC-023](rfc/023-otel-metrics-spring-multiagent-and-sql-dialect.md)）
- **关键交付**：
  1. **`protocols/openhusky-otel` 补齐 OTel GenAI Metrics（0 新增依赖）**：
     - 复用已有 `opentelemetry-api` 的 `Meter`，严格控制低基数属性，暴露标准指标：`gen_ai.client.token.usage`、`gen_ai.client.operation.duration`、`gen_ai.client.operation.time_to_first_chunk`（TTFT），以及 OpenHusky 扩展指标：`openhusky.tool.execution.duration`、`openhusky.tool.calls`、`openhusky.hitl.approvals.pending`、`openhusky.hitl.approval.wait.duration`、`openhusky.guardrail.doom_loop.count`、`openhusky.run.completed`、`openhusky.llm.retries`。
  2. **`integrations/openhusky-spring-boot-starter` 生产级升级（100% 向下兼容单 Bean 写法）**：
     - **单机 JDBC SessionStore 解耦**：`openhusky.session.store` 新增 `JDBC`，拆出 `OpenHuskyJdbcSessionAutoConfiguration`，无需开启 Cluster 即可使用 PostgreSQL/MySQL 持久化；
     - **多 Provider / 多 Model / Fallback**：新增 `openhusky.providers.*` + `openhusky.models.*`（内置 `FallbackProvider` 冷却配置）+ `OpenHuskyModelRegistry` + 默认 `ModelBindingResolver` Bean（自动打通跨 Pod/重启模型热切换恢复）；
     - **多 `AgentRuntime` 支持**：新增 `openhusky.agents.<name>.*` + `OpenHuskyAgentRegistry` + `NamedAgentRuntimeCustomizer` + `@OpenHuskyTools(agents = ...)`，支持 AG-UI/A2A 多路径路由（如 `/agui/{agentName}/run`），同时维持默认主 `@Primary AgentRuntime` 零破坏；
     - **补齐高频属性与可选模块**：暴露 `eagerToolExecution` 与全量 `Otel` 属性；新增可选 `OpenHuskyMcpAutoConfiguration`、`OpenHuskySkillsAutoConfiguration`、`OpenHuskyMicrometerAutoConfiguration`（服务纯 `/actuator/prometheus` 存量集群）；**刻意不自动装配 `AgentSandbox` 与 `Eval`**。
  3. **JDBC 迁移脚本与方言扩展**：
     - 在 `META-INF/openhusky/sql/` 按方言提供开箱即用的 `postgresql/` 与 `mysql/` 独立迁移脚本；
     - 将 `JdbcDialect` 演进为可扩展接口 `SqlDialect`（保留旧 `JdbcDialect` 枚举实现该接口，100% 兼容，支持 `ServiceLoader` 或显式注入，让企业零修改扩展 Oracle / SQL Server / 达梦 / OceanBase）。

---

#### RFC-033 · [可恢复交互与异步工具](rfc/033-resumable-interactions-and-async-tools.md)（已验收，默认关闭）

复用 Durable Turn 和工具执行日志。等待期间释放执行资源，保留同一会话的任务顺序。用户回答、工具审批和外部服务回调分别鉴权。

---

### 第二梯队（P1）：核心体验跃升与生态闭环

#### RFC-024 · `ArtifactStore` 产物存储、极简长期记忆与 `KnowledgeRetriever` + Citation（✅ 已实现，详见 [RFC-024](rfc/024-artifacts-memory-and-knowledge-citation.md)）
- **设计定位**：遵循 OpenHusky 既有「`openhusky-core` 极简 SPI + `cluster-jdbc` 零中间件多 Pod 实现」四件套范式，**绝不自研 VectorStore / Embedding / PDF 解析 / Chunking 生态**。
- **关键交付**：
  1. **`ArtifactStore` SPI（`dev.openhusky.core.artifact`）与多 Pod Offload 根治**：
     - 强类型 `ArtifactScope(tenantId, principalId, sessionId, visibility)`（内置 Fail-Closed 鉴权）+ 流式读写 + `readUtf8Slice` 分页回读 + 幂等 key 与 TTL 清理；
     - 内置零依赖 `InMemoryArtifactStore`、`LocalFileArtifactStore`、`ArtifactToolkit`（`read_artifact` / `list_artifacts`，`PARALLEL_SAFE`）；
     - `cluster/openhusky-cluster-jdbc` 新增 `JdbcArtifactStore`（带单对象大小护栏，延续零中间件多 Pod 优势）；
     - 升级 `OutputOffloadToolInterceptor.spillingTo(ArtifactStore, maxInlineChars)`，不再泄露宿主机绝对路径，解决多 Pod 漂移丢失原文问题（Spring Boot 自动优先绑定 `ArtifactStore` Bean）。
  2. **极简长期记忆（`dev.openhusky.core.memory`）**：
     - `MemoryStore` SPI（强绑定 `MemoryScope(tenantId, principalId, agentId, namespace)`，支持 `key` 幂等 `upsert` / `search` / `delete` / `deleteByScope`）+ `InMemoryMemoryStore` + `JdbcMemoryStore`（`cluster-jdbc`）；
     - `MemoryToolkit`（`memory_remember` / `memory_recall` / `memory_forget`）：默认按需工具召回保护 Prompt Cache，并杜绝 LLM 伪造 `tenantId`/`userId`；
     - 轻量 `AsyncMemoryIngestionListener`（在 `RunFinished`/`CompactionApplied` 虚拟线程异步调用业务自定义 `MemoryExtractor`）。
  3. **标准化知识检索与溯源（`dev.openhusky.core.knowledge`，< 300 LOC）**：
     - `@FunctionalInterface KnowledgeRetriever`（强透传 `Principal` 防租户越权）+ `KnowledgeChunk` + `Citation` + `KnowledgeToolkit`（自动将结构化 `List<Citation>` 写入 `ToolResult.details`，零改动打通 AG-UI 溯源卡片与 `openhusky-eval` 离线回放）；
     - 提供 Spring AI `VectorStore` / LangChain4j `ContentRetriever` / Elasticsearch 20 行桥接文档与示例。

#### RFC-025 · 同 Session `Handoff`（`AgentProfile`）与轻量确定性编排（`extensions/openhusky-flow`）（✅ 已实现，详见 [RFC-025](rfc/025-handoff-flow-and-plan-toolkit.md)）
- **核心设计**：
  1. **同 Session `Handoff`（不打破单 `AgentSession` / 单 Lease / 单 AG-UI SSE 流）**：
     - `core/openhusky-session` 新增 `SessionEntry.ProfileChangeEntry`（与 `ModelChangeEntry` 对称，纳入 `BranchSnapshot`，**0 DDL 变更**）；
     - `core/openhusky-core` 新增不可变 `AgentProfile`（角色专属 `systemPrompt` / `tools` / 可选 `PermissionPolicy` / 可选 `ModelSpec` / `handoffTargets` 白名单 / `sticky` 粘性 / 只读 `historyFilter`）与 `maxHandoffsPerRun` 防乒乓护栏；
     - 自动生成的 `transfer_to_<profile>` 强制 `SEQUENTIAL` + `readOnly=false`（禁止 Eager 抢跑），同批次首个 Handoff 生效后跳过剩余工具（维持配对不变量），同 Turn 下一步立刻由目标专家直出流式回复（**零二次复述延迟**）；全兼容跨 Pod `ApprovalMode.SUSPEND` 恢复与 `AgentEvent.AgentHandoff`（AG-UI `openhusky:agent_handoff` + OTel `gen_ai.agent.name` 更新）。
  2. **独立外环模块 `extensions/openhusky-flow`（纯 JDK 17+，0 第三方依赖，收录入 BOM）**：
     - 提供 `Flows.sequential` / `Flows.parallel`（**强制每个并行分支运行在隔离派生子 Session**，彻底根治并行写共享 State 的竞态，联动 `AbortSignal` 支持 `FAIL_FAST`）/ `Flows.route` / `Flows.loop`（强制 `maxIterations`）+ 声明式 `outputKey` + 纯 Java 确定性节点混编 + 透传 `SUSPENDED_WAITING_APPROVAL` + 零 OTel 依赖 `FlowObserver` SPI。
  3. **轻量任务规划 `PlanToolkit`**：
     - 单工具 `update_plan` 写 `StatePatchEntry(namespace="plan")`（天然跨 Pod、跨 Compaction 存活并直推 AG-UI `STATE_DELTA`）+ `planning` Skill，替代重型对象式 `PlanNotebook`。
  4. **明确不做**：重型 DAG/StateGraph 引擎、第二套 Checkpointer、群聊广播 `MsgHub`。

#### RFC-026 · 通用嵌入式 DevUI（`extensions/openhusky-devui`）与 Eval LLM-Judge 闭环（✅ 已实现，详见 [RFC-026](rfc/026-eval-llm-judge-and-embedded-devui.md)）
- **关键交付**：
  1. **`extensions/openhusky-eval` 闭环升级**：
     - **`LlmJudgeGrader`**：复用 `LlmClient` + `JsonSchemaGenerator`/`ResponseFormat.JsonSchema`（0 新依赖），内置 `rubric`、`responseEquivalence`、`hallucinationCheck` 预设与多数投票，支持与确定性断言 `.and(...)` 串联（先 fast-fail 省钱）；
     - **声明式 `EvalSet` JSON 加载器与 `EvalSetRunner`**：支持多轮用例、期望/禁用工具、参考答案、Rubric 与可选离线磁带路径，让 QA/PM 直接维护 JSON 回归集；
     - **`HtmlEvalReportRenderer`**：零外部依赖单文件离线 HTML 报告 + Baseline vs Candidate A/B Diff 对比视图。
  2. **可发布通用嵌入式 DevUI（`extensions/openhusky-devui`）**：
     - 仅依赖 `openhusky-core` + `openhusky-agui`（可选依赖 `openhusky-eval`），**严禁依赖 `openhusky-harness` / `sandbox` / `sqlite` / `Spring` / `Servlet`**；
     - 一行启动 `OpenHuskyDevUi.serve(runtime, 8089)`（默认绑定 `127.0.0.1`），支持多 Agent 注册与切换；
     - 与 `openhusky-harness` 通过 capability-driven (`GET /api/meta`) 共用 React 前端组件源码，预打包静态资源（保持 `./mvnw test` 100% 离线纯 JDK）；
     - 补齐业务 Agent 专属调试视图：**Event/Trace 甘特瀑布流**（无需 OTel）、**逐步 `StatePatchEntry` JSON Diff**、**Context/Compaction 透视与 Fork/Rewind**、**HITL 参数改写审批**，以及基于 `SessionTrajectoryImporter` 的**一键导出 `EvalSet` / 离线回放磁带**；
     - `openhusky-spring-boot-starter` 提供默认关闭（`openhusky.devui.enabled=false`）、本地/鉴权 Fail-Closed 的可选 `/openhusky-ui` Spring MVC 挂载。

#### RFC-027 · MCP 生态完整闭环（Resources/Prompts 桥接 + 纯 JDK MCP Server）（✅ 已实现，详见 [RFC-027](rfc/027-mcp-resources-prompts-and-pure-jdk-server.md)）
- **行业边界校准**：基于 MCP `2026-07-28`（SEP-2577）规范转向，**正式放弃 Sampling 与 Roots**（保持 `-32601` 礼貌拒绝）；聚焦高频生产需求：
- **关键交付**：
  1. **Resources & Instructions & Prompts 桥接（`protocols/openhusky-mcp`）**：
     - `McpResourceToolkit`（可选开启，仅当 Server 声明 resources 能力时暴露 2 个 `PARALLEL_SAFE` 只读元工具：`mcp__list_resources`、`mcp__read_resource`，带字节上限防撑爆上下文）；
     - `McpToolkit.serverInstructions()` 便捷聚合各 Server 指令；
     - `McpToolkit` 提供 `listPrompts` / `getPrompt` 与 `McpPromptMapper`（转换 `openhusky-ai` 消息，面向斜杠命令/应用层调用，不与 `openhusky-skills` 冲突）。
  2. **纯 JDK MCP Server（`dev.openhusky.mcp.server` 子包，0 Servlet / 0 Spring）**：
     - 与 `openhusky-a2a` 定位严格互补（A2A = Agent 间长任务协作；MCP Server = 向 Claude Code / Cursor / 企业 MCP Gateway 暴露 `@Tool` 或封装后的 `AgentRuntime`）；
     - 传输无关的核心分发器 `McpServer`（复用 `AnnotatedToolScanner`、`PermissionPolicy`、`AbortSignal`、`emitProgress`，默认 **Stateless-first** 适配 K8s 多副本）+ `StdioMcpServerTransport` + `JdkHttpMcpServerHandler`（`com.sun.net.httpserver`，含 `McpHttpPrincipalResolver`）。

#### RFC-030 · Durable 跨 Pod 唤醒接缝与纯 JDBC 高频轮询降压（✅ 已实现，详见 [RFC-030](rfc/030-durable-wakeup-seam-and-jdbc-polling-optimization.md)）
- **核心目标**：不引入任何额外模块或第三方中间件，让「套餐 2（纯 JDBC 零中间件多 Pod）」与「套餐 1（本机 H2 文件模式）」在默认配置下即可获得低 DB 负载与低唤醒延迟，同时为外环 Redis/MQ 扩展补齐最后半块纯 Java SPI 接缝。
- **关键交付**：
  1. **内核极简跨 Pod 唤醒接缝（`core/openhusky-core`）**：
     - 暴露零依赖的跨 Pod 唤醒扩展点（如 `TurnWakeupChannel` / 可外部触发的唤醒接口），使外部 PG `LISTEN/NOTIFY`、Redis PubSub 或 MQ 消费者可直接唤醒 `DurableTurnRuntime.pollLoop()` 与 `awaitCompletion()`，无需另写调度壳子；
     - `DurableTurnRuntime` Worker 内置**空载指数退避**（连续空领时从 `pollInterval` 自动退避至上限，收到唤醒或新任务立即归位），并在本地提交带空闲槽位时支持本地优先触发；
     - `ScheduleDispatcher` 升级支持利用 `ScheduleStore.nextDueAt()` 动态睡眠（新插入更早调度时提前唤醒），并可选轻量单 Leader 触发模式（Leader 仅负责到期投递，不承担重执行）。
  2. **纯 JDBC 轮询与流式热路径降压（`cluster/openhusky-cluster-jdbc`）**：
     - `JdbcEventStreamPoller` 读端改为按 `runId` 分块 `IN (...)` 批量拉取，消除多并发 SSE 下的 N 次循环单查；
     - `JdbcEventStreamLog` 写端支持高频文本 delta 微批刷写（20–50ms 合并提交），显著降低 DB 行锁事务 IOPS；
     - `JdbcNudgeDispatcher` 在 PostgreSQL `LISTEN/NOTIFY` 连接健康时自动将兜底轮询降频至 3–5s，并复用该通道支持 `DurableTurnRuntime` 跨 Pod 唤醒；
     - 补充本机开发 **H2 文件模式 + `JdbcCluster`** 一键运行全功能（含跨重启 Durable）的实践文档与示例。

#### RFC-031 · PG/MySQL + Redis 混合集群加速（[已实现，待发布](rfc/031-redis-hybrid-cluster-overlay.md)）
- 在 RFC-030 的基础上，面向流式读写压力较高或需要跨 Pod 共享配额的集群。保留 JDBC 会话、执行租约、任务、工具日志和审批，默认关闭 Redis。
- 新增可选的 `cluster/openhusky-cluster-redis` 模块。纯 Java 使用 `JdbcRedisOverlay.wrap(jdbc, config)`，Spring Boot 按功能装配。Jedis 客户端按 standalone、sentinel、cluster 选择，隔离可选依赖。
- **事件流**使用 Redis Streams 保存有限历史。保护长期挂起的审批，历史丢失后由 AG-UI 在鉴权后返回已提交的会话快照与明确的重同步提示。
- **控制通知与任务唤醒**使用 Pub/Sub 降低延迟，保留健康时的低频补查和异常时的轮询。指令先写 JDBC，Worker 仍由 TurnStore 授予执行权。
- **租户配额**独立开启，支持并发租约续期、RPM、TPM 和日费用计量。以 RFC-030 为压测基线，分别验收三种 Redis 拓扑、故障恢复和回滚。

---

#### RFC-032 · [渐进式工具发现](rfc/032-progressive-tool-discovery.md)

高频工具常驻，低频工具可按名称、摘要或分组发现。BM25 是可替换的默认策略，关键词搜索默认只查未激活项，支持按名称刷新、卸载与重置。运行时负责权限、激活预算和会话恢复。通用 Function Calling 保持默认，OpenAI Responses 和 Anthropic Messages 的原生加载需按模型显式开启。

---

### 第三梯队（P2）：多云、多模态与生态外环扩展池（RFC-035+，按需启动）

所有条目均严格隔离在独立外环模块或可选扩展点中，不增加核心复杂度：

1. **AWS Bedrock 外环模块（`providers/openhusky-ai-bedrock`）**：
   - 采用 `software.amazon.awssdk:auth` + `sts` + `regions`（原生支持 EKS IRSA / Pod Identity / STS 凭证链）+ 复用 OpenHusky 纯 JDK `HttpClient` + 纯 Java `AwsEventStreamDecoder`（避开 Netty/CRT，100% 虚拟线程原生与 `AbortSignal` 取消语义）。
2. **音频与视频多模态（`core/openhusky-ai`）**：
   - 新增 `ContentBlock.AudioBlock` / `VideoBlock`（Gemini 原生 + OpenAI `input_audio`，不支持的 Provider 显式抛 `InvalidRequestException` 而非静默丢弃）。
3. **单机本地 SQLite Durable（`cluster/openhusky-cluster-sqlite`）**：
   - 面向桌面 Coding Harness 或需单文件 `.db` + FTS5 检索一体化的轻量自托管场景（不破坏 `openhusky-session-sqlite` 的 ArchUnit 分层约束）。
4. **可选前端流式协议适配**：
   - Vercel AI SDK v5/v6 UI Message Stream（`x-vercel-ai-ui-message-stream: v1`）薄编码器 + 默认关闭的 Spring MVC 端点；
   - 可选 OpenAI-Compatible `/v1/chat/completions` Agent-as-Model 兼容网关（默认关闭，支持 `model` 字段路由到 `OpenHuskyAgentRegistry`）。
5. **外环专业存储 / 商业数据库按需扩展**：
   - `extensions/openhusky-artifact-s3`（纯 JDK 对接 S3 / MinIO / OSS）与 `extensions/openhusky-memory-mem0`（纯 JDK 对接 Mem0 / ReMe）；
   - `EmbeddingModel` 轻量 SPI（随语义记忆模块同步引入，不提前空建）；
   - `SqlDialect` 社区/企业方言包（Oracle / SQL Server / 达梦等）；
   - `McpElicitationHandler` 可选阻塞 Hook（视 MCP 无状态交互规范成熟度决定）；
   - `protocols/openhusky-realtime`（如需 WebSocket 全双工实时语音 Agent，作为独立协议模块演进）。

---

## 四、推荐推进节奏与依赖拓扑

```text
Wave 1 (P0 · 企业准入与内核补盲 — 已发布 0.7.0)
  ├── ✅ RFC-020：动态 ToolProvider + ToolContext.state() + Schema DX + 多租户 MCP 热刷新
  ├── ✅ RFC-021：RequestAuth SPI + Azure/Vertex/Ark + DocumentBlock + ServerTools + ModelCatalog JSON
  ├── ✅ RFC-022：Input/OutputStream Guardrails + 跨 Run QuotaPolicy + AG-UI 429
  └── ✅ RFC-023：OTel GenAI Metrics + Spring Boot 多模型/多 Agent/单机 JDBC + SqlDialect SPI

Wave 2 (P1 · 完整闭环、Durable 运行时与 1.0 收敛 — 已发布 0.7.0 / 0.7.2)
  ├── ✅ RFC-024：ArtifactStore（修复多 Pod Offload）+ MemoryStore + KnowledgeRetriever & Citation
  ├── ✅ RFC-025：同 Session Handoff (AgentProfile) + extensions/openhusky-flow + PlanToolkit
  ├── ✅ RFC-026：Eval LLM-Judge & HTML Diff + 通用嵌入式 extensions/openhusky-devui
  ├── ✅ RFC-027：MCP Resources/Prompts 桥接 + 纯 JDK MCP Server
  ├── ✅ RFC-028：Lightweight Durable Turn Runtime（Checkpoint + ToolJournal + Reconciliation）
  └── ✅ RFC-029：Unified AgentLoop & TurnExecutionHost + 1.0 架构收敛（AgentDefinition / Infrastructure）

Wave 3 (P1 · 分布式热路径降压与开箱即用集群套餐 — 下一步推进)
  ├── ✅ RFC-030：Durable 跨 Pod 唤醒接缝 + Worker 空载退避 + JDBC 批量读/写微批 + PG NOTIFY 降频
  ├── 🧪 RFC-031：cluster/openhusky-cluster-redis（RedisClusterOverlay + Streams/PubSub/Wakeup/Lua Quota）
  └── 🧪 RFC-032：渐进式工具发现与按需加载

当前实施 (P0 · 依赖 RFC-028 至 RFC-031)
  ├── ✅ RFC-033：可恢复交互与异步工具（已验收，默认关闭）
  └── ✅ RFC-034：工具参数级权限与条件审批（已验收，按需注册）

Wave 4 (P2 · 多云、多模态与生态外环扩展 — 按需启动)
  └── RFC-035+：openhusky-ai-bedrock / Audio & Video / cluster-sqlite / Vercel & OpenAI 适配 / S3 & Mem0
```
