# 模块矩阵与依赖边界（`0.7.2`）

OpenHusky `0.7.2` 仓库共包含 **21 个 Maven Reactor 模块**（含根父 POM `openhusky-parent` 与 20 个子模块），对外通过 `openhusky-bom` 统一发布 **18 个 Maven 制品**（BOM 本身 + 17 个可组合库模块）。所有模块间的依赖方向与零框架约束均由 15 套 ArchUnit 守卫测试在每次构建时自动强制校验。

## 21 模块完整矩阵（`0.7.2`）

| # | 模块路径 | ArtifactId | 层级 | BOM 发布 | 职责与核心能力 |
| --- | :--- | :--- | :--- | :---: | :--- |
| 1 | `.` | `openhusky-parent` | 根父 POM | — | 统一构建插件、Java 17 编译基线与依赖版本管理 |
| 2 | `openhusky-bom` | `openhusky-bom` | 版本清单 | ✓ | 统一锁定全部 17 个库制品版本（共 18 个发布制品） |
| 3 | `core/openhusky-ai` | `openhusky-ai` | 模型网关 | ✓ | 流式 `LlmProvider`、云网关、`RequestAuth`、`DocumentBlock`、`ServerTool`、`ModelCatalog`、`FallbackProvider`、`HuskyExecutors` |
| 4 | `core/openhusky-session` | `openhusky-session` | 会话引擎 | ✓ | 不可变树状会话 `SessionStore`、JSONL/内存存储、`BranchSnapshot`、`ActiveSessionWindow`、OCC |
| 5 | `core/openhusky-core` | `openhusky-core` | 运行时内核 | ✓ | 统一 `AgentLoop`、`AgentRuntime`、`AgentSession`、工具与动态挂载、`DurableTurnRuntime`、`DurableExecutionBridge`、`TurnStore`、`ToolExecutionJournal`、`ApprovalStore`、护栏、配额、产物/记忆/知识检索、Handoff、子代理、定时唤醒、`PlanToolkit` |
| 6 | `cluster/openhusky-session-sqlite` | `openhusky-session-sqlite` | 单机存储 | ✓ | 基于 SQLite JDBC 的单机持久化 `SqliteSessionStore` |
| 7 | `cluster/openhusky-session-jdbc` | `openhusky-session-jdbc` | 关系存储 | ✓ | 纯 JDBC `JdbcSessionStore`（`V1`）与可扩展 `SqlDialect` SPI（PG/MySQL/H2 及商业/国产库） |
| 8 | `cluster/openhusky-cluster-jdbc` | `openhusky-cluster-jdbc` | 多 Pod 集群 | ✓ | `JdbcCluster` 门面（`V2–V5`）：`JdbcSessionLeaseManager`、`JdbcRunControlPlane`、`JdbcTurnStore`、`JdbcToolExecutionJournal`、`JdbcApprovalStore`、`JdbcEventStreamLog`、`JdbcScheduleStore`、`JdbcBackgroundTaskStore`、`JdbcArtifactStore`、`JdbcMemoryStore`、`JdbcA2aTaskStore` |
| 9 | `protocols/openhusky-otel` | `openhusky-otel` | 可观测性 | ✓ | OpenTelemetry GenAI Spans、`OtelDurableTurnObserver`（`durable_turn` 链路与持久指标）及低基数 OTel Metrics |
| 10 | `protocols/openhusky-mcp` | `openhusky-mcp` | 工具协议 | ✓ | MCP 2025-11-25 双向协议：多租户客户端（Tools/Resources/Prompts/OAuth2）+ 纯 JDK 无状态 MCP Server |
| 11 | `protocols/openhusky-agui` | `openhusky-agui` | 前端协议 | ✓ | AG-UI v1.0 SSE（`AgUiRunner`、`DurableAgUiStreamBridge`、`AgUiRunStreamTailer`、`Last-Event-ID` 续传、纯 JDK HTTP 处理器及 `/turns` 持久端点） |
| 12 | `protocols/openhusky-a2a` | `openhusky-a2a` | 代理协议 | ✓ | Agent2Agent 协议客户端（`A2aToolkit`）与纯 JDK JSON-RPC/SSE 服务端 |
| 13 | `protocols/openhusky-skills` | `openhusky-skills` | 技能规范 | ✓ | Agent Skills 渐进式披露与 `AGENTS.md` 加载（零 SnakeYAML、零进程执行） |
| 14 | `sandbox/openhusky-sandbox` | `openhusky-sandbox` | 执行沙箱 | ✓ | L0 内存 / L1 本机 / L2 OS / L3 Docker 沙箱 + L4 `RemoteSandboxProvider` SPI + `SandboxToolkit` |
| 15 | `sandbox/openhusky-sandbox-instabox` | `openhusky-sandbox-instabox` | 远端沙箱 | ✓ | L4 云端微虚机 `InstaBoxSandboxProvider` 适配器 |
| 16 | `extensions/openhusky-eval` | `openhusky-eval` | 回放与评测 | ✓ | Fail-Closed 轨迹回放、`FaultInjector`、多数投票 `LlmJudgeGrader`、声明式 `EvalSet` 与离线 HTML Diff |
| 17 | `extensions/openhusky-flow` | `openhusky-flow` | 确定性编排 | ✓ | 零外部依赖：`Flows.agent/step/sequential/parallel/route/loop/whileLoop`、`FlowObserver` |
| 18 | `extensions/openhusky-devui` | `openhusky-devui` | 开发调试台 | ✓ | 一行启动 `OpenHuskyDevUi.serve(runtime, 8089)`、零 OTel 瀑布流、State Diff、审批与评测导出 |
| 19 | `integrations/openhusky-spring-boot-starter` | `openhusky-spring-boot-starter` | 框架集成 | ✓ | Spring Boot 3.x 外层自动装配（`OpenHuskyDurableAutoConfiguration`、多 Provider/Model/Agent、MVC 路由、Micrometer 与 Fail-Closed 安全默认） |
| 20 | `openhusky-harness` | `openhusky-harness` | 参考工作台 | 顶层应用 | 组合全部核心与协议模块的 Coding Agent Harness 桌面/Web 工作台 |
| 21 | `openhusky-examples` | `openhusky-examples` | 示例集合 | 示例模块 | 7 套端到端可运行离线/在线参考示例（含 `DurableOrderRefundDemoServer` 与 `OpenHuskyShowcaseApp`） |

## ArchUnit 架构守卫硬约束

以下边界由 15 套 `*ArchitectureGuardrailTest` 在每次 `./mvnw test` 时强制验证：

1. **零框架污染**：除 `openhusky-spring-boot-starter` 外，所有 core、protocol、sandbox、eval、flow、devui、cluster 与 harness 模块**严禁**依赖 Spring、Project Reactor（`reactor.*`）、Netty（`io.netty.*`）、JPA/Hibernate 或 `TransmittableThreadLocal`；Starter 本身同样严禁依赖 Reactor、Netty、JPA/Hibernate、TTL、`openhusky-eval`、`openhusky-flow`、`openhusky-harness` 或反向污染核心层。
2. **JDBC 隔离**：仅 `cluster/*`（`session-sqlite`、`session-jdbc`、`cluster-jdbc`）允许导入 `java.sql.*` / `javax.sql.*`。
3. **零 Servlet API**：`openhusky-mcp`、`openhusky-agui`、`openhusky-a2a`、`openhusky-devui`、`openhusky-harness` 仅使用 JDK 内置 `com.sun.net.httpserver`，严禁导入 `jakarta.servlet.*` 或 `javax.servlet.*`。
4. **Skills 与 Sandbox 纯净化**：`openhusky-skills` 严禁依赖 SnakeYAML 或调用进程执行；`sandbox/*` 严禁依赖 `docker-java` 或 `zt-exec`。
5. **同层互不依赖**：`protocols/*`、`sandbox/openhusky-sandbox`、`extensions/openhusky-eval`、`extensions/openhusky-flow` 之间保持主源码零交叉依赖（`openhusky-devui` 仅依赖 `openhusky-core`、`openhusky-agui` 与 `<optional>true</optional>` 的 `openhusky-eval`）。

## Maven / Gradle 坐标片段

::: code-group

```xml [Maven]
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.openhusky</groupId>
            <artifactId>openhusky-bom</artifactId>
            <version>0.7.2</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

```kotlin [Gradle (Kotlin DSL)]
dependencies {
    implementation(platform("dev.openhusky:openhusky-bom:0.7.2"))
    implementation("dev.openhusky:openhusky-core")
    // 按需追加其他模块，无需填写版本号
}
```

:::

## 下一步

- [Spring Boot 配置参考](/zh/reference/configuration) — 查阅全部 `openhusky.*` 与 `openhusky.durable.*` 配置属性
- [核心、模型与持久执行 API](/zh/reference/api-core) — 查阅 `openhusky-ai`、`openhusky-core`、`durable`、`flow` 与 `eval` 核心 API
- [会话、集群与协议 API](/zh/reference/api-session-and-agui) — 查阅 `JdbcCluster`、`DurableAgUiStreamBridge` 与开放协议 API
