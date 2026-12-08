<p align="center">
  <a href="https://openhusky.dev/zh/">
    <img src="docs/assets/logo.svg" width="88" height="88" alt="OpenHusky Logo" />
  </a>
</p>

<h1 align="center">OpenHusky</h1>

<p align="center">
  <strong>面向 Java 的生产级 Agent Harness 与可嵌入 Agent 运行时。</strong><br/>
  <sub>兼容 JDK 17+（JDK 21+ 自动启用原生虚拟线程）的零框架微内核，专为高并发 ToC 应用、电商导购/商家助手、编程工作台与企业级 ToB 自动化而设计。</sub>
</p>

<p align="center">
  <a href="https://github.com/openhusky-ai/openhusky/actions/workflows/ci.yml"><img src="https://github.com/openhusky-ai/openhusky/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="https://central.sonatype.com/search?q=g:dev.openhusky"><img src="https://img.shields.io/maven-central/v/dev.openhusky/openhusky-core.svg?label=Maven%20Central" alt="Maven Central" /></a>
  <a href="https://openjdk.org/projects/jdk/17/"><img src="https://img.shields.io/badge/JDK-17%2B%20(21%2B%20Virtual%20Threads)-ED8B00?logo=openjdk&logoColor=white" alt="JDK 17+ (21+ Virtual Threads)" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-10b981.svg" alt="License: MIT" /></a>
  <a href="https://openhusky.dev/zh/"><img src="https://img.shields.io/badge/Website-openhusky.dev-2563eb.svg" alt="Website" /></a>
  <a href="https://demo.openhusky.dev"><img src="https://img.shields.io/badge/Live%20Demo-demo.openhusky.dev-0ea5e9.svg" alt="Live Demo" /></a>
</p>

<p align="center">
  <a href="README.md">English</a> · <strong>简体中文</strong> · <a href="https://openhusky.dev/zh/guide/getting-started">快速开始</a> · <a href="https://openhusky.dev/zh/manual/spring-boot-integration">Spring Boot 手册</a> · <a href="https://openhusky.dev/zh/reference/api-core">接口文档</a> · <a href="https://demo.openhusky.dev">在线演示</a>
</p>

**OpenHusky** 是一款独立工程化打造的**Java 生产级 Agent Harness 与可嵌入 Agent 运行时**，专注填平「玩具级 LLM Demo」到**高并发 C 端（ToC）产品与严苛企业级（ToB）系统**之间的工程鸿沟——覆盖电商导购与商家助手、AI 搜索、多租户企业客服台、编程工作台及企业流程自动化等核心场景。

---

## 为什么选择 OpenHusky？

1. **真正的 Agent Harness，而非又一个 LLM/RAG 封装（零框架微内核）**
   - 通用 LLM SDK 聚焦于模型调用与 RAG 管线；而生产级 Agent 真正容易失控的是**运行时治理**——多步工具编排、运行中人工介入、故障恢复、权限边界与离线回归验证。
   - OpenHusky 将运行时收敛为一套零框架的 **Java 17+** 微内核（在 **JDK 21+** 上自动启用原生虚拟线程；核心、协议、沙箱、集群与评测模块**零 Spring、零 Reactor、零 Netty、零 JPA**，由 **13 套 ArchUnit 架构测试**自动守卫），同时提供超薄 `openhusky-spring-boot-starter`，无缝嵌入现有 Spring Boot 业务服务、事务与 AOP 代理。
2. **专为高并发 C 端与电商延迟优化而生**
   - **并行 + 流式提前工具执行（`eagerToolExecution(true)`）**：模型流式输出每完成一个 `ToolCallEnd`，立即提前派发 `PARALLEL_SAFE` + `ALLOW` 工具并行执行，显著压缩关键路径尾延迟。
   - **零额外轮次的展示型工具（`endsTurnOnSuccess()`）与双轨 UI 同步**：原生支持 *「UI 组件即强类型工具」* 模式（商品卡片、参数对比表、上下文 Next Actions 推荐胶囊）。模型只需决策轻量 ID，服务端校验归属并回填权威业务事实到 `ToolResult.details`（经 AG-UI `TOOL_CALL_RESULT` 携带 `metadata.toolName` + `metadata.details` 推送、不占用模型 Token，且页面刷新后通过 `MESSAGES_SNAPSHOT` 原位还原）；购物车、筛选器、结账抽屉等全局状态经 `STATE_SNAPSHOT` / RFC 6902 `STATE_DELTA` 增量同步。单个工具可同时返回模型文本 `content` + `stateDelta` + 前端 `details`；纯展示型工具批若全部成功且声明 `endsTurnOnSuccess() == true`，会先落盘 `ToolMessage` 再直接正常结束本轮（`END_TURN`），**整整省去一轮 LLM 往返**。
   - **Prompt Caching + 渐进式 Skills（`agentskills.io`）**：原生缓存记账与按需技能披露，保持系统提示精简、TTFT 稳定低延迟。
3. **无状态多 Pod 集群与严格的取消 / 恢复边界**
   - **纯 JDBC 多 Pod 集群（`openhusky-session-jdbc` + `openhusky-cluster-jdbc`）**：基于 PostgreSQL / MySQL 无状态部署，**无需额外中间件**。单调递增 **Fencing 租约**杜绝故障切换后僵尸节点/脑裂覆写会话状态，支持跨 Pod 持久化 `steer()`、`followUp()` 与 `abort()`。
   - **确定性取消与容错恢复**：请求级联取消 `AbortSignal`、**三阶段 `CancelTiming`**（*接受取消 → 停止输出 → 清理完成*）、流前安全重试（杜绝半截流式拼接）与 `SIGTERM` 优雅排空。
   - **默认拒绝（Fail-Closed）权限与零密钥跨 Pod 挂起式 HITL（`ApprovalMode.SUSPEND`）**：工具执行默认拒绝；高风险写操作（下单、退款、调价、改代码）零密钥持久化挂起，立即释放虚拟线程与租约，支持审批时修改参数放行，数小时后可在任意 Pod 恢复续跑——并搭配**可续传 `Last-Event-ID` AG-UI SSE 流**实现移动端与 Web 无缝断线重连。
4. **模型上下文与执行事实彻底解耦 + 全栈开放协议**
   - 事件溯源的只追加**会话树**（`fork`、`rewindTo`、工具配对自修复、切点安全压缩），让完整审计/回放历史与受控模型窗口完全分离。
   - 全栈开放协议覆盖：**AG-UI v1.0**、**A2A**（既可将远端专家 Agent 挂载为受控工具，也可将本地 Agent 暴露为标准 A2A 服务）、**MCP 2025-11-25**（Stdio 与 Streamable HTTP + OAuth 2.1 PKCE）、**Agent Skills**，以及**厂商中立的 L0–L4 沙箱执行面**（内存、宿主机边界、OS 沙箱、Docker、L4 远端沙箱 SPI 与 InstaBox Firecracker 适配器）。
5. **生产级稳定性：细粒度观测、防副作用离线回放与 RL / 评测闭环**
   - 独立分项延迟统计（TTFT、生成、审批等待、工具执行、取消清理）+ 跨虚拟线程传播的 **OpenTelemetry GenAI 2025–2026** 追踪。
   - **`openhusky-eval`**：默认敏感脱敏的 JSONL 轨迹录制、**Fail-Closed 零副作用离线回放**（不触碰任何真实外部系统即可安全复现线上故障）、混沌 `FaultInjector` 回归测试、ATIF v1.2 与 **OpenAI RL JSONL 导出**，以及确定性 `pass@k` / `pass^k` 评测。

### 一览对比：OpenHusky vs. 通用 Java LLM SDK

OpenHusky 与 **Spring AI**、**LangChain4j** 等通用 LLM/RAG SDK 天然互补（可将既有 `VectorStore` / `EmbeddingStore` 直接包装为 `PARALLEL_SAFE` `@Tool`）：

| 能力维度 | OpenHusky (`0.5.1`) | 通用 Java LLM SDK（Spring AI / LangChain4j） |
|---|---|---|
| **核心定位** | **生产级 Agent Harness 与运行时**（持久循环、治理、多 Pod 状态、开放协议、回放评测） | 模型客户端、Prompt 模板、RAG 与 `VectorStore` / `EmbeddingStore` 管线 |
| **框架耦合度** | 核心、协议、沙箱、集群与评测**零框架依赖**（13 套 ArchUnit 守卫）+ 超薄 Spring Boot Starter | 绑定 Spring 或工具链自有抽象 |
| **延迟与生成式 UI** | **流式提前工具执行**、**`endsTurnOnSuccess()`** 零额外轮次展示工具、AG-UI `details` + RFC 6902 `STATE_DELTA` 双轨同步 | 常规顺序/阻塞工具轮次；前端协议需自行定制 |
| **集群、取消与 HITL** | 纯 JDBC **Fencing 租约**、跨 Pod `steer`/`followUp`/`abort`、三阶段 `CancelTiming`、零密钥 **`ApprovalMode.SUSPEND`** 挂起审批、可续传 `Last-Event-ID` SSE | 扁平 `ChatMemory`；多节点协调、取消边界与挂起审批需业务自建 |
| **协议与执行沙箱** | 原生 **AG-UI v1.0**、**A2A**、**MCP 2025-11-25**、**Agent Skills**、厂商中立 **L0–L4 沙箱** | MCP 与基础回调；AG-UI、A2A、Skills 与分级沙箱需自行集成 |
| **回放、混沌与 RL 评测** | 内置 **`openhusky-eval`**：脱敏 JSONL 轨迹、**Fail-Closed 零副作用离线回放**、混沌 `FaultInjector`、ATIF v1.2 / OpenAI RL 导出、`pass@k` / `pass^k` | 需依赖外部工具链 |

---

## 基于 OpenHusky 构建的上游应用演示

以下 3 套完全不同形态的应用均基于同一套 `AgentRuntime` 微内核构建（可在仓库一键本地运行，或直接访问 [demo.openhusky.dev](https://demo.openhusky.dev) 体验）：

| 编程智能体工作台（`openhusky-harness`） | C 端电商智能导购（`openhusky-examples`） |
| :---: | :---: |
| ![OpenHusky Harness 演示](docs/assets/demos/harness-coding-agent-zh.gif) | ![HuskyGear 电商导购演示](docs/assets/demos/ecommerce-shop-agent-zh.gif) |
| *读代码 → HITL 编辑审批与彩色 Diff → `javac` 编译验证* | *并行检索库存/评价 → `STATE_DELTA` 商城状态与展示卡片 → HITL 审批下单* |

**B 端多租户电商售后客服台（`openhusky-examples`）** — *租户隔离 → 渐进式 SOP 技能与跨会话记忆 → 主管 HITL 退款审批 → OpenTelemetry 调用链瀑布图*

![TrailPeak 多租户售后客服台演示](docs/assets/demos/ecommerce-support-hitl-zh.gif)

---

## 整体架构

```mermaid
%%{init: {'flowchart': {'htmlLabels': false}}}%%
flowchart TD
    subgraph Apps["上层参考应用（第一方消费者）"]
        Harness["openhusky-harness<br/>编程智能体工作台"]
        Examples["openhusky-examples<br/>业务 Agent 样例"]
    end

    subgraph Capabilities["外圈能力 — 可插拔执行面、外设与协议"]
        MCP["openhusky-mcp<br/>MCP 客户端"]
        Skills["openhusky-skills<br/>Skills / AGENTS.md"]
        Sandbox["openhusky-sandbox<br/>执行沙箱 L0-L3 + L4 SPI"]
        InstaBox["openhusky-sandbox-instabox<br/>L4 远端沙箱扩展"]
        AGUI["openhusky-agui<br/>AG-UI SSE 协议"]
        A2A["openhusky-a2a<br/>A2A 客户端与服务端"]
        OTel["openhusky-otel<br/>OTel GenAI 追踪"]
        Eval["openhusky-eval<br/>轨迹录制、防副作用回放与评测"]
    end

    subgraph Kernel["脑 — 纯净 Agent 微内核"]
        Core["openhusky-core<br/>AgentLoop · 双队列 · 权限审批 · 压缩"]
    end

    subgraph Foundation["底层底座 — 大模型网关、会话存储与集群"]
        AI["openhusky-ai<br/>统一流式模型网关"]
        Session["openhusky-session<br/>会话树与存储 SPI"]
        SQLite["openhusky-session-sqlite<br/>SQLite WAL + FTS5"]
        SessionJdbc["openhusky-session-jdbc<br/>PostgreSQL/MySQL 会话存储"]
        ClusterJdbc["openhusky-cluster-jdbc<br/>租约 · 控制面 · 可续传 SSE"]
    end

    Harness --> Capabilities
    Examples --> Core
    MCP --> Core
    Skills --> Core
    Sandbox --> Core
    InstaBox --> Sandbox
    AGUI --> Core
    A2A --> Core
    OTel --> Core
    Eval --> Core
    ClusterJdbc --> Core
    ClusterJdbc --> SessionJdbc
    Core --> AI
    Core --> Session
    SQLite --> Session
    SessionJdbc --> Session
```

> **`openhusky-harness` 是构建在 OpenHusky 底座之上的编程智能体工作台，而不是框架本身的边界。** 其下的每一个底层模块均已独立发布至 Maven Central，可按需组合引入。

---

## 快速开始

### 1. 引入 Maven 依赖

按需引入所需模块（Maven Central `dev.openhusky:0.5.1`；支持 **JDK 17+** 编译运行，在 **JDK 21+** 上自动启用原生虚拟线程）：

```xml
<!-- 核心运行时内核（自动传递引入 openhusky-ai 与 openhusky-session） -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-core</artifactId>
    <version>0.5.1</version>
</dependency>

<!-- 可选：SQLite WAL + FTS5 持久化插件（多 Pod 部署可换用 openhusky-session-jdbc + openhusky-cluster-jdbc） -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-session-sqlite</artifactId>
    <version>0.5.1</version>
</dependency>

<!-- 按需追加：openhusky-otel / openhusky-sandbox / openhusky-sandbox-instabox / openhusky-mcp / openhusky-skills / openhusky-agui / openhusky-a2a / openhusky-eval / openhusky-spring-boot-starter -->
```

> **在 Spring Boot 3.4+ 中集成或同时引入多个模块？** 引入 `dev.openhusky:openhusky-bom:0.5.1` 与超薄 `dev.openhusky:openhusky-spring-boot-starter`，即可获得自动装配、支持 AOP 代理的 `@OpenHuskyTools` 扫描与默认拒绝的 AG-UI / A2A Spring MVC SSE 桥接。详见 [integrations/openhusky-spring-boot-starter/README.md](integrations/openhusky-spring-boot-starter/README.md)。

### 2. 在 Java 应用中嵌入支持双轨 UI 与零额外轮次展示工具的 Agent

```java
public final class CommerceTools {

    @Tool(name = "add_to_cart", description = "将已校验 SKU 加入当前购物车。",
          mode = ToolExecutionMode.SEQUENTIAL, readOnly = false)
    public ToolResult addToCart(ToolContext ctx, @ToolParam(name = "sku") String sku) {
        CartState cart = cartService.add(ctx.principal(), sku);
        // 一次调用同时推送 AG-UI STATE_DELTA 全局状态增量与时间线卡片 details
        return ToolResult.okWithState("已将 " + sku + " 加入购物车。", "storefront", Map.of("cart", cart))
                .withDetails(Map.of("action", "cart_updated", "sku", sku, "itemCount", cart.itemCount()));
    }

    @Tool(name = "present_products", description = "渲染已核验的商品卡片并结束本轮回复。",
          mode = ToolExecutionMode.PARALLEL_SAFE, readOnly = true, endsTurnOnSuccess = true)
    public ToolResult presentProducts(ToolContext ctx, @ToolParam(name = "skus") List<String> skus) {
        // 模型只决策轻量 ID；服务端校验来源并回填权威价格、库存与图片
        List<ProductCard> cards = catalogService.verifyAndEnrich(ctx.sessionId(), skus);
        // 纯展示工具批成功后自动落盘 ToolMessage 并以 END_TURN 收尾——省去整轮 LLM 往返！
        return ToolResult.okWithDetails("已展示 " + cards.size() + " 张商品卡片。",
                Map.of("kind", "product_cards", "cards", cards));
    }
}

try (SqliteSessionStore store = SqliteSessionStore.open(Path.of("sessions.db"));
     McpToolkit mcp = McpToolkit.fromJsonFile(Path.of("mcp.json"));
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(Providers.openai(System.getenv("OPENAI_API_KEY"))))
             .model(ModelSpec.custom("gpt-4.1", 1_047_576, 32_768))
             .sessionStore(store)
             .eagerToolExecution(true)           // 流式收到 ToolCallEnd 即提前并行调度只读工具
             .toolsFrom(new CommerceTools())     // 注册业务与展示型 @Tool 方法
             .tools(mcp.tools())                 // 接入外部 MCP 工具
             .permissionPolicy(PermissionPolicy.failClosed()
                     .allow("present_products", "mcp__catalog__*")
                     .requireApproval("add_to_cart", "place_order")
                     .build())
             .build()) {

    AgentSession session = runtime.openSession("shop-1042", Principal.of("buyer-42", "huskygear"));
    RunResult result = session.prompt("推荐 3 双 160 美元以内的防水越野跑鞋并用卡片展示。");
    System.out.println(result.stopReason()); // END_TURN —— 省去一次完整 LLM 往返
}
```

需要隔离的文件/命令行执行能力、多租户 BYOK 单次覆盖或无状态多 Pod 集群？只需按需组合模块，无需改动核心逻辑：
- **多租户 BYOK 与单次运行覆盖（`RunOptions`）**：共享同一个 `AgentRuntime`（甚至无需配置默认 `llmClient`/`model`），通过 `session.prompt(msg, runOptions, listener)` 或 `AgUiJdkHttpHandler.builder(runner).runOptionsResolver(...)` 按请求注入 `llmClient`、`model`、`permissionPolicy`（隔离 `APPROVE_SESSION` 授权作用域）、`systemPrompt`、`maxRecentTurns`、预算与 `toolAttributes`。
- **HITL 参数改写审批与历史回放**：通过 `ApprovalDecision.approveOnceWithModifiedArgs(...)`（或 `/approve` 的 `modifiedArguments`）在放行前修改工具参数，持久化 `ToolResult.okWithDetails(...)` 与 `approvalModifications` 至 `Message.ToolMessage`，并通过 `AgUiSessionProjector` 无损回放未压缩完整历史。
- **连通性探针与滑窗截断**：使用非抛出异常的 `LlmClient.ping(model)` 探测 BYOK 密钥连通性，使用 `ContextPipeline.builder().maxRecentTurns(n)` 在内存中按真实用户轮次滑窗裁剪上下文。
- **接入执行沙箱（手）**：`.tools(SandboxToolkit.tools(LocalOsSandbox.builder(workspace).build()))`（可自由切换 `InMemorySandbox` / `LocalHostSandbox` / `LocalOsSandbox` / `DockerSandbox` 或 `sandbox/` 下的 L4 `RemoteAgentSandbox` 厂商适配器如 `sandbox/openhusky-sandbox-instabox`）。
- **暴露标准 AG-UI SSE 接口**：将 `AgUiJdkHttpHandler.builder(runner).runOptionsResolver(...).inputTransformer(...).build()` 挂载到 JDK 内置 `HttpServer`，或把容器无关的 `AgUiRunner` 适配进任意现有 HTTP 服务。
- **无状态多 Pod Kubernetes 部署（RFC-014）**：按需引入 `openhusky-session-jdbc` + `openhusky-cluster-jdbc`（纯 JDBC，支持 PostgreSQL/MySQL，无需额外中间件），在 Spring Boot 中启用 `openhusky.cluster.mode=jdbc` 与 `openhusky.cluster.approval-mode=suspend`，即可获得带 Fencing 租约的跨 Pod 会话协调、跨 Pod `/steer`/`/follow-up`/`/abort`、挂起恢复式 HITL `/approve`、`Last-Event-ID` 断线续传与 `SIGTERM` 优雅停机。
- **跨服务 Agent2Agent 协作（RFC-015）**：引入 `openhusky-a2a`，既可通过 `A2aToolkit` 将远端 A2A Agent 直接挂载为受 `PermissionPolicy` 与 `AbortSignal` 管控的标准 `AgentTool`，也可通过 `A2aJdkHttpHandler` 或 Spring Boot 自动装配一键暴露 `/.well-known/agent-card.json` 与 JSON-RPC 2.0 / SSE `/a2a` 服务。
- **可选流式提前工具执行与细粒度观测（RFC-016）**：在 `AgentRuntime` 或 `RunOptions` 中开启 `.eagerToolExecution(true)`，可在流式响应收到每个 `ToolCallEnd` 时立即提前调度 `PARALLEL_SAFE` + `ALLOW` 工具；同时内置 TTFT/生成/审批等待/工具执行耗时、三阶段 `CancelTiming` 与 `RunTerminationReason.NO_PROGRESS`。
- **无损轨迹录制、防副作用回放与评测（RFC-017）**：引入 `openhusky-eval`（`extensions/openhusky-eval`），支持默认敏感脱敏与尾采样的 JSONL 轨迹录制（与 `openhusky-otel` 双向 `_ref` 关联）、Fail-Closed 工具与流式 LLM 离线回放、混沌 `FaultInjector` 故障注入、ATIF v1.2 / OpenAI RL JSONL 导出及 `pass@k` / `pass^k` 确定性评测。

### 3. 本地构建测试或启动交互式演示

```bash
# 运行全量离线测试套件（支持 JDK 17+；在 JDK 21+ 上自动启用原生虚拟线程）
./mvnw -B -ntp verify

# 一键启动统一交互式 Showcase（集成「电商导购助手」与「多租户企业客服台」，访问 http://localhost:8080）
./mvnw -B -ntp -pl openhusky-examples -am compile exec:java

# 启动 OpenHusky Harness 编程智能体工作台（自动发现环境变量中的 API Key，无 Key 时可离线体验演示模式）
./mvnw -B -ntp -pl openhusky-harness -am compile dependency:build-classpath -Dmdep.outputFile=/tmp/harness.cp
java -cp "openhusky-harness/target/classes:$(cat /tmp/harness.cp)" dev.openhusky.harness.HarnessMain --port 3080 --workspace ./workspace
```

---

## 模块总览

仓库源码按 6 个能力域目录分组（`core/`、`protocols/`、`sandbox/`、`cluster/`、`extensions/`、`integrations/`），对外发布的 Maven 坐标始终保持平级简洁（`dev.openhusky:openhusky-*`）并统一由 `openhusky-bom` 管理版本。如需扩展自定义 L4 远端沙箱厂商，可参考 [`sandbox/openhusky-sandbox-instabox`](sandbox/openhusky-sandbox-instabox/README.md) 在 `sandbox/openhusky-sandbox-<vendor>` 下新增模块。

| 能力域 | 模块（ArtifactId） | 目录路径 | 核心职责 | 文档 |
|---|---|---|---|---|
| **微内核 (`core/`)** | **`openhusky-ai`** | `core/openhusky-ai` | 统一流式大模型网关（OpenAI Chat & Responses、Anthropic Messages、Google Gemini 及 DeepSeek / Qwen / Zhipu / Mistral / Ollama / LiteLLM 兼容网关），内置跨厂商消息转换、重试、降级与成本/缓存统计。 | [README](core/openhusky-ai/README.md) |
| **微内核 (`core/`)** | **`openhusky-session`** | `core/openhusky-session` | 只追加可分叉会话树模型（`fork`、`rewind`、无损压缩、状态 Patch）与 `SessionStore` SPI，内置内存与 JSONL 两种默认存储实现。 | [README](core/openhusky-session/README.md) |
| **微内核 (`core/`)** | **`openhusky-core`** | `core/openhusky-core` | 纯净 Agent 微内核：虚拟线程 `AgentLoop`、流式提前并行与零额外轮次展示工具（`endsTurnOnSuccess`）、双队列 `steer`/`followUp`、三级同步拦截器、Fail-Closed 权限策略与 HITL 审批、多租户 `SessionAccessPolicy`、全局 `eventListener`、强类型 `promptStructured` 输出、声明式 `@Tool` 扫描、切点安全压缩与 `SubagentTool`。 | [README](core/openhusky-core/README.md) |
| **协议与观测 (`protocols/`)** | **`openhusky-mcp`** | `protocols/openhusky-mcp` | MCP（`2025-11-25`）客户端（Stdio 与 Streamable HTTP，支持 SSE、会话管理、OAuth 2.1 PKCE、进度回报与取消），将外部 MCP Server 桥接为 `AgentTool`。 | [README](protocols/openhusky-mcp/README.md) |
| **协议与观测 (`protocols/`)** | **`openhusky-agui`** | `protocols/openhusky-agui` | AG-UI v1.0 标准流式协议适配层（SSE 编解码、`TOOL_CALL_RESULT` `metadata.toolName` + `metadata.details`、RFC 6902 状态增量、阻塞与挂起恢复式 HITL 审批、可续传 `EventStreamLog`、HTTP 鉴权 `AgUiHttpPrincipalResolver` SPI、可配置心跳保活与断连策略）。 | [README](protocols/openhusky-agui/README.md) |
| **协议与观测 (`protocols/`)** | **`openhusky-a2a`** | `protocols/openhusky-a2a` | Agent2Agent（A2A）客户端与服务端协议适配层（`A2aToolkit` 远端 Agent 工具桥接、`A2aTaskRunner`、`A2aJdkHttpHandler`、JSON-RPC 2.0 + SSE、`input-required` ↔ 挂起恢复式 HITL）。 | [README](protocols/openhusky-a2a/README.md) |
| **协议与观测 (`protocols/`)** | **`openhusky-skills`** | `protocols/openhusky-skills` | 支持 `agentskills.io` 渐进式技能披露与 `AGENTS.md` 规范加载，并对 Prompt Cache 友好地组装系统上下文。 | [README](protocols/openhusky-skills/README.md) |
| **协议与观测 (`protocols/`)** | **`openhusky-otel`** | `protocols/openhusky-otel` | 可选 OpenTelemetry GenAI 2025-2026 语义规范追踪插件（`invoke_agent` / `chat` / `execute_tool`、可选 `ContentCaptureMode`/`parts[]`/`gen_ai.truncated` 与轨迹 `_ref` 关联），支持并发虚拟线程工具与子 Agent 自动嵌套 Span 传递。 | [README](protocols/openhusky-otel/README.md) |
| **沙箱内核 (`sandbox/`)** | **`openhusky-sandbox`** | `sandbox/openhusky-sandbox` | 100% 厂商中立的统一 `AgentSandbox` 执行隔离平面（L0 内存、L1 宿主机路径边界、L2 OS 沙箱 `bwrap`/Seatbelt、L3 Docker、L4 远端沙箱 SPI）及 6 个沙箱工具（`read_file`、`write_file`、`edit_file`、`glob_files`、`grep_files`、`shell_exec`）。 | [README](sandbox/openhusky-sandbox/README.md) |
| **沙箱厂商适配 (`sandbox/`)** | **`openhusky-sandbox-instabox`** | `sandbox/openhusky-sandbox-instabox` | 可选纯 JDK Tier L4 远端沙箱适配器（InstaBox：`RemoteSandboxProvider` / `RemoteAgentSandbox`、SSE 流式 `exec`、`409` 自动唤醒重试、活动租约与无凭证 `SandboxHandle` 跨 Pod 接管）。 | [README](sandbox/openhusky-sandbox-instabox/README.md) |
| **持久化与集群 (`cluster/`)** | **`openhusky-session-sqlite`** | `cluster/openhusky-session-sqlite` | 可选单机 `SessionStore` 插件实现，基于 SQLite WAL 模式与 FTS5 中英文全文检索。 | [README](cluster/openhusky-session-sqlite/README.md) |
| **持久化与集群 (`cluster/`)** | **`openhusky-session-jdbc`** | `cluster/openhusky-session-jdbc` | 纯 JDBC `SessionStore`（支持 PostgreSQL/MySQL/H2），提供行锁 `FOR UPDATE` CAS 与单调递增 Fencing Epoch。 | [RFC-014](docs/rfc/014-distributed-stateless-runtime.md) |
| **持久化与集群 (`cluster/`)** | **`openhusky-cluster-jdbc`** | `cluster/openhusky-cluster-jdbc` | 纯 JDBC 分布式 `SessionLeaseManager`、持久化 `RunControlPlane`、可续传 `EventStreamLog` 与 `JdbcA2aTaskStore`，支撑无状态多 Pod K8s。 | [RFC-014](docs/rfc/014-distributed-stateless-runtime.md) |
| **评测与扩展 (`extensions/`)** | **`openhusky-eval`** | `extensions/openhusky-eval` | 纯 JDK 无损轨迹录制（敏感脱敏 + 尾采样 + 零 OTel 依赖 `TraceContextSupplier`）、Fail-Closed 防副作用工具与流式 LLM 离线回放、混沌 `FaultInjector`、ATIF v1.2 / OpenAI RL JSONL 导出及 `pass@k`/`pass^k` 评测引擎。 | [README](extensions/openhusky-eval/README.md) |
| **框架集成 (`integrations/`)** | **`openhusky-spring-boot-starter`** | `integrations/openhusky-spring-boot-starter` | 超薄 Spring Boot 3.4+ 自动装配：`@OpenHuskyTools`（支持 CGLIB/JDK AOP 代理）、`AgentRuntimeCustomizer`，可选 OTel / SQLite / JDBC 集群 / AG-UI / A2A MVC SSE 桥接与 `SmartLifecycle` 优雅停机。 | [README](integrations/openhusky-spring-boot-starter/README.md) |
| **BOM 与参考应用（顶层）** | **`openhusky-bom`** | `openhusky-bom` | 统一管理全部 16 个可发布 `dev.openhusky` 模块版本的 Maven BOM（Reactor 共 19 个模块）。 | [POM](openhusky-bom/pom.xml) |
| **BOM 与参考应用（顶层）** | **`openhusky-harness`** | `openhusky-harness` | 官方第一方编程智能体工作台（JDK HTTP 守护进程 + React 前端），用于展示与端到端验证多会话流式对话、权限审批、Diff 视图、会话树分叉、Skills 与 MCP 管理。 | [README](openhusky-harness/README.md) |
| **BOM 与参考应用（顶层）** | **`openhusky-examples`** | `openhusky-examples` | 统一交互式 Web 演示合集（**HuskyGear 电商导购** + **多租户企业客服与分诊台**，串联多租户 403、Skills、HITL 审批、旁路记忆、结构化输出与实时 OTel Trace）及精简 CLI 样例（不发布至 Maven Central）。 | [README](openhusky-examples/README.md) |

---

## 架构设计文档（RFC）

完整设计规范位于 [`docs/rfc/`](docs/rfc/)：

- [RFC-001: Architecture & Developer Experience](docs/rfc/001-architecture-and-dx.md)
- [RFC-002: Internal Protocols, Events & Interceptors](docs/rfc/002-protocol-and-events.md)
- [RFC-003: `openhusky-ai` Model Gateway Specification](docs/rfc/003-openhusky-ai-spec.md)
- [RFC-004: `openhusky-ai` Provider Parity & Utilities](docs/rfc/004-openhusky-ai-parity-polish.md)
- [RFC-005: `openhusky-session` & `openhusky-session-sqlite`](docs/rfc/005-openhusky-session-spec.md)
- [RFC-006: `openhusky-core` Production Runtime](docs/rfc/006-openhusky-core-spec.md)
- [RFC-007: `openhusky-mcp` Client & Tool Bridge](docs/rfc/007-openhusky-mcp-spec.md)
- [RFC-008: `openhusky-agui` AG-UI v1.0 Protocol Adapter](docs/rfc/008-openhusky-agui-spec.md)
- [RFC-009: Universal Permission Modes & `openhusky-skills`](docs/rfc/009-openhusky-skills-spec.md)
- [RFC-010: `openhusky-sandbox` Unified Execution Plane](docs/rfc/010-openhusky-sandbox-spec.md)
- [RFC-010.1: Sandbox Tool Parity & `SubagentTool` Hardening](docs/rfc/010.1-sandbox-tools-hardening.md)
- [RFC-011: `openhusky-harness` 参考 Web 工作台（原 `openhusky-studio`）](docs/rfc/011-openhusky-studio-spec.md)
- [RFC-012: `openhusky-bom` & Thin `openhusky-spring-boot-starter`](docs/rfc/012-spring-boot-starter-spec.md)
- [RFC-013: 多租户 `RunOptions`、BYOK 运行时、HITL 参数改写与 AG-UI DX](docs/rfc/013-multitenant-run-options-hitl-and-agui-dx.md)
- [RFC-014: 无状态多 Pod 分布式运行时、挂起式 HITL 与可续传 AG-UI 流](docs/rfc/014-distributed-stateless-runtime.md)
- [RFC-015: `protocols/openhusky-a2a` — Agent2Agent（A2A）协议适配器（客户端与服务端）](docs/rfc/015-openhusky-a2a-spec.md)
- [RFC-016: 流式 Eager Tool Execution、细粒度耗时与取消三阶段埋点及 `NO_PROGRESS`](docs/rfc/016-eager-tool-execution-and-telemetry.md)
- [RFC-017: 无损轨迹录制、Fail-Closed 防副作用回放、混沌故障注入与 OTel GenAI 2025-2026 统一设计](docs/rfc/017-trajectory-recording-replay-and-eval.md)

---

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
