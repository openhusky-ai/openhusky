# 框架选型对比与融合指南

Java 生态已有 **Spring AI**、**LangChain4j** 与 **Google ADK (Java)** 等成熟方案。OpenHusky 的工程定位与它们形成互补：专注于提供**生产级 Agent Harness 与零框架可嵌入 Agent 运行时微内核（`openhusky-core`）**，在兼容 Java 17+（JDK 21+ 自动启用原生虚拟线程）的前提下，系统性解决高并发 C 端低延迟渲染、无状态多 Pod 集群协调、取消与恢复边界、默认拒绝权限审批、多租户隔离、沙箱执行与离线防副作用回放等生产难题。

---

## 横向架构能力对比

| 能力维度 | OpenHusky (`0.5.1`) | Spring AI | LangChain4j | Google ADK (Java) |
|---|---|---|---|---|
| **核心架构定位** | 生产级 **Agent Harness 与可嵌入运行时微内核**（持久循环、治理、多 Pod 集群、实时控制、HITL 审批、会话树、沙箱、协议适配、回放与 RL 评测） | Spring 生态 AI 集成层（`ChatClient`、Advisor、VectorStore、Starter） | 通用大模型 / RAG / `AiServices` 开发工具箱 | 面向多 Agent 编排与 Gemini 生态的 Java ADK |
| **框架耦合度** | 核心、集群、评测与协议模块 **零 Spring / 零 Reactor / 零 Netty / 零 JPA**（13 套 ArchUnit 守卫）；可选超薄 `openhusky-spring-boot-starter` | 深度绑定 Spring Framework / Spring Boot | 核心模块较轻，提供独立 Spring Boot Starter | 依赖 RxJava / Jackson 等特定生态栈 |
| **并发模型与延迟优化** | **JDK 17+ 兼容**且在 **JDK 21+ 自动启用原生虚拟线程**（`HuskyExecutors`）+ 流式 **`eagerToolExecution(true)`** 提前工具执行 + `ReentrantLock` 零固定并发控制 | 兼顾阻塞式与 Reactor 响应式流 | 以同步阻塞与异步回调流为主 | 基于 RxJava 响应式事件流 |
| **展示型工具与双轨 UI** | **一等公民支持**：**`endsTurnOnSuccess()`** 纯展示批直接 `END_TURN`（零额外 LLM 往返）+ `ToolResult.details`（AG-UI `TOOL_CALL_RESULT` `metadata.toolName` + `metadata.details`，刷新由 `MESSAGES_SNAPSHOT` 原位还原）+ RFC 6902 `STATE_DELTA` | 需自行封装 SSE / Flux 协议 | 需自行映射 `TokenStream` | 需自行设计前端载荷协议 |
| **会话持久化与多 Pod 集群** | **事件溯源会话树**（原生 `fork`、`rewindTo`、`StatePatchEntry`、切点安全压缩）+ **无状态多 Pod JDBC**（PostgreSQL/MySQL，零额外中间件，可续传 `Last-Event-ID` SSE） | 扁平 `ChatMemory` 消息队列 | 扁平 `ChatMemory` 消息列表 | Session 事件列表与状态键值 |
| **取消、Fencing 与恢复边界** | 单调 **Fencing 租约**（防脑裂覆写）、跨 Pod `steer()` / `followUp()` / `abort()`、请求级联 `AbortSignal`、**三阶段 `CancelTiming`**、流前安全重试与 `SIGTERM` 优雅排空 | 需业务自行实现队列与状态协调 | 需业务自行实现 | 支持运行中回调中断，缺少 Fencing 租约与三阶段取消观测 |
| **权限与 HITL 审批** | **默认拒绝（Fail-Closed）`PermissionPolicy`** + 阻塞式与零密钥 **跨 Pod `ApprovalMode.SUSPEND` 挂起审批**（含参数改写）+ AG-UI `/approve` 与 A2A `input-required` | 需通过自定义 Advisor 实现 | 需通过拦截器自行封装 | 提供工具确认回调机制 |
| **多租户隔离** | 内置 `Principal(id, tenantId)` + `TENANT_ISOLATED` / `PRINCIPAL_ISOLATED` + 按请求 BYOK `RunOptions` + `401`/`403` 鉴权 SPI | 需业务层自行维护租户隔离 | 需业务层自行维护 | 需结合上层网关自行实现 |
| **前端流式与 Agent 协作协议** | 原生 **AG-UI v1.0** 可续传 SSE + RFC 6902 `STATE_DELTA` + **Agent2Agent（A2A）** 客户端与服务端 | 需自行设计 SSE/Flux 协议 | 需自行映射 `TokenStream` | 提供内置开发 UI 与 A2A |
| **沙箱执行层** | 内置厂商中立 **L0–L4 `AgentSandbox`**（内存、宿主机路径约束、`bwrap`/Seatbelt、Docker、L4 远端 SPI + `openhusky-sandbox-instabox`） | 无内置多级隔离沙箱 | 仅提供有限代码执行工具 | 依赖外部容器/代码执行器集成 |
| **离线回放与 RL 闭环** | 内置 **`openhusky-eval`**：脱敏 JSONL 轨迹、**Fail-Closed 零副作用离线回放**、混沌 `FaultInjector`、ATIF v1.2 与 **OpenAI RL JSONL 导出**、`pass@k` / `pass^k` + OTel GenAI 2025–2026 | 需外部集成 | 需外部集成 | 内置 ADK 评测工具 |
| **渐进式 Skills** | 原生 `agentskills.io` 三阶段 `SKILL.md` 与层级 `AGENTS.md` 加载（对 Prompt Cache 友好） | 无内置支持 | 无内置支持 | 无内置 `agentskills.io` 规范支持 |
| **MCP 协议支持** | 原生 **MCP `2025-11-25`** 客户端（Stdio + Streamable HTTP + OAuth 2.1 PKCE） | 支持（基于 MCP Java SDK） | 支持 | 支持 |
| **RAG / 向量数据库** | 刻意留在微内核之外（可将任意检索服务包装为 `PARALLEL_SAFE` `@Tool`） | 内置丰富的 `VectorStore` 抽象与实现 | 内置丰富的 `EmbeddingStore` 生态 | 侧重检索工具扩展 |

---

## 选型决策指南

### 适合选择 OpenHusky 的场景

1. **高并发 C 端与电商导购 / 商家助手**：对首字与端到端延迟极度敏感，需要流式提前并行工具执行（`eagerToolExecution(true)`）、零额外轮次生成式 UI 卡片（`endsTurnOnSuccess()` + `ToolResult.details` + AG-UI `STATE_DELTA`）、Prompt Caching 以及移动端可续传 `Last-Event-ID` SSE 流。
2. **无状态多 Pod 集群与严苛取消/恢复边界**：部署在 Kubernetes L7 负载均衡之后，需要单调 Fencing 租约防僵尸节点覆写、跨 Pod `steer()`/`followUp()`/`abort()`、三阶段 `CancelTiming` 观测与 `SIGTERM` 优雅排空，且不愿额外引入 Redis/Kafka 等编排中间件。
3. **涉及高风险写操作与企业合规审计**：下单、退款、调价、基础设施变更或代码修改必须经过默认拒绝（Fail-Closed）白名单判定、租户隔离（`TENANT_ISOLATED`）与零密钥跨 Pod `ApprovalMode.SUSPEND` 挂起式人工审批（支持参数改写）。
4. **工程稳定性、离线回放与 RL 评测闭环**：需要录制脱敏后的生产轨迹、在零外部副作用前提下安全复现线上故障并叠加混沌注入测试、导出 ATIF v1.2 / OpenAI RL 数据集并以 `pass@k` / `pass^k` 守卫发版质量。
5. **追求轻量化嵌入与无依赖冲突**：希望将 Agent 运行时直接嵌入现有 Spring Boot、Quarkus、Micronaut、Ktor、Vert.x 或独立 Java 微服务，而不引入 Reactor、Netty 或重型编排图引擎。

### 适合选择 Spring AI 或 LangChain4j 的场景

- 业务核心是**单轮文本生成、批量文档摘要或标准化 RAG 管线**，主要诉求是开箱即用的几十种向量数据库（PgVector、Milvus、Pinecone、Qdrant）与文档切分器（Document Splitter）。
- 团队已深度使用 Spring AI 的 `ChatClient` Advisors 体系，且暂无运行中纠偏、零额外轮次展示工具、Fencing 多 Pod 集群、多级沙箱或零副作用离线回放需求。

---

## 混合架构融合模式

OpenHusky 的零框架微内核定位使其可以无缝复用其他生态的既有基础设施：

### 模式一：OpenHusky + Spring Boot 事务与业务服务

使用 `openhusky-spring-boot-starter` 自动装配 `AgentRuntime`，将现有标注了 `@Transactional`、`@Cacheable` 或安全切面的 Spring `@Service` 通过 `@OpenHuskyTools` 暴露为 Agent 工具。`SpringAnnotatedToolScanner` 会自动解包 AOP 代理注解并保持代理切面完整执行。参见 [Spring Boot 集成实战手册](/zh/manual/spring-boot-integration)。

### 模式二：OpenHusky + 现有 VectorStore / RAG 检索引擎

保留现有的 Spring AI `VectorStore`、Elasticsearch、OpenSearch 或 LangChain4j `EmbeddingStore` 作为底层知识库，只需在工具类中将其包装为标注 `mode = ToolExecutionMode.PARALLEL_SAFE, readOnly = true` 的 `@Tool` 方法：

```java
@OpenHuskyTools
public class KnowledgeBaseTools {

    private final VectorStore vectorStore; // 复用现有 Spring AI / 自研检索客户端

    public KnowledgeBaseTools(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    @Tool(
            name = "search_knowledge_base",
            description = "基于向量相似度检索当前租户的企业知识库文档。",
            mode = ToolExecutionMode.PARALLEL_SAFE,
            readOnly = true
    )
    public ToolResult searchKnowledgeBase(
            Principal principal,
            @ToolParam(name = "query", description = "检索关键词或问题") String query
    ) {
        // 利用运行时注入的 Principal 强制限定租户知识库过滤条件
        List<Document> docs = vectorStore.similaritySearch(
                SearchRequest.builder()
                        .query(query)
                        .topK(5)
                        .filterExpression("tenantId == '" + principal.tenantId() + "'")
                        .build()
        );
        return ToolResult.ok(formatDocs(docs));
    }
}
```

由此，业务既可充分利用既有 RAG 资产，又能获得 OpenHusky 提供的流式提前并行调度、零额外轮次展示工具、跨模型网关容灾、切点安全上下文压缩、AG-UI 双轨状态同步与离线回放评测能力。
