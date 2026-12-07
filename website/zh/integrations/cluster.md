# 无状态多 Pod 集群与 JDBC 持久化 (`openhusky-session-jdbc` & `openhusky-cluster-jdbc`)

OpenHusky `0.5.0` 正式推出 **无状态多 Pod 分布式运行时**（RFC-014），专为部署在 Kubernetes 任意 L7 无状态负载均衡器（Nginx、Envoy、ALB、Higress、Spring Cloud Gateway）之后的生产服务打造——**无需粘性会话（Sticky Sessions）**，也无需引入额外中间件，复用企业现有的 PostgreSQL 或 MySQL 数据库即可开箱即用。

`openhusky-core`、`openhusky-session` 与 `openhusky-agui` 通过干净的 SPI 接口（`SessionStore`、`SessionLeaseManager`、`RunControlPlane`、`EventStreamLog`）继续保持零 JDBC、零 Spring 依赖；分布式 JDBC 实现位于 `cluster/` 目录下的两个外圈模块中：

::: code-group

```xml [Maven]
<!-- 建议在 <dependencyManagement> 中引入 openhusky-bom:0.5.0 统一管理版本 -->
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-session-jdbc</artifactId>
    <version>0.5.1</version>
</dependency>
<dependency>
    <groupId>dev.openhusky</groupId>
    <artifactId>openhusky-cluster-jdbc</artifactId>
    <version>0.5.1</version>
</dependency>
```

```kotlin [Gradle (Kotlin)]
implementation("dev.openhusky:openhusky-session-jdbc:0.5.1")
implementation("dev.openhusky:openhusky-cluster-jdbc:0.5.1")
```

:::

---

## Hybrid (B + A) 多 Pod 架构

```text
                  无状态 L7 网关（无需 Sticky Sessions）
                 ┌──────────────────────┴──────────────────────┐
      Turn 1 /run │                                             │ Turn 2 /run、/approve、
    (SSE 流式输出) ▼                                             ▼ /steer、/follow-up、/abort
         ┌─────────────────┐                           ┌─────────────────┐
         │      Pod A      │                           │      Pod B      │
         │  openhusky-agui │                           │  openhusky-agui │
         │  openhusky-core │                           │  openhusky-core │
         └────────┬────────┘                           └────────┬────────┘
                  │  SessionStore · SessionLeaseManager         │
                  │  RunControlPlane · EventStreamLog           │
                  └──────────────────────┬──────────────────────┘
                                         ▼
           PostgreSQL / MySQL / H2（openhusky-session-jdbc + openhusky-cluster-jdbc）
           • openhusky_sessions & openhusky_session_entries  （行锁 CAS + fencing_epoch）
           • openhusky_session_leases                        （单调递增 fencing_token + TTL）
           • openhusky_control_commands & approval_claims    （持久化收件箱 + 仅一次消费审批）
           • openhusky_run_streams & openhusky_run_events    （Last-Event-ID 可续传 SSE 日志）
           • openhusky_a2a_tasks                             （可选多 Pod A2A 任务存储）
```

OpenHusky 不强迫团队引入重量级有状态 Actor 集群或确定性重放引擎，而是采用 **Hybrid (B + A)** 混合架构：

1. **活跃执行期（Archetype A — 带 Fencing 的单写租约 + 持久化控制面）**：
   - `SessionLeaseManager` 为正在运行的会话授予带严格单调递增 `fencingToken`（`>= 1`）的独占租约。
   - 后台守护心跳每 `ttl / 3` 自动续约，**与 LLM Token 输出完全解耦**（慢推理模型不会丢租约）。若因长时间 GC 暂停导致续约失败且已被其他 Pod 接管，旧 Pod 会立即触发本地 `AbortSignal` 止损，滞后的落盘写入也会被 `SessionStore.appendToLeafFenced(...)`（抛出 `StaleSessionWriteException`）直接阻断。
   - `RunControlPlane` 采用 **持久化写入 + 瞬时快速唤醒（Durable Write + Ephemeral Nudge）**：跨 Pod 的 `Abort`、`Steer` 与 `FollowUp` 指令均可靠写入 `openhusky_control_commands` 表（PostgreSQL 环境可选启用 `LISTEN/NOTIFY` 低延迟唤醒）；`AgentLoop` 在释放租约前会原子检查 `pollFollowUp`，彻底消除追问消息蒸发竞态。
2. **人工审批边界（Archetype B — 检查点挂起与跨 Pod 恢复）**：
   - 开启 `ApprovalMode.SUSPEND` 后，遇到需要人工审批的工具时，`ToolBatchExecutor` 会持久化一条 **零密钥** `SessionEntry.PendingApprovalEntry` 检查点（记录 `completedResults`、`pendingToolCall`、`remainingToolCalls`、`completedToolDetails`、`completedApprovalModifications` 及路由提示——**绝不持久化** `LlmClient` 凭证或 BYOK API Key），以 `RunTerminationReason.SUSPENDED_WAITING_APPROVAL` 结束本次运行，并 **立即释放虚拟线程、SSE 长连接与会话租约**。
   - 数分钟乃至数天后（即使经历了多次滚动发版），`POST /approve` 可落在 **集群任意 Pod B**。Pod B 先通过 `RunControlPlane.tryClaimApproval(...)`（`openhusky_approval_claims` 主键防重）确保全集群仅执行一次，随后按当前请求重新解析 `RunOptions`（BYOK 安全）并复核 `PermissionPolicy`，执行已批准（或经参数改写）的工具及同批剩余工具，写入完整 `ToolMessage` 后无缝续跑 `AgentLoop`。

---

## 核心集群策略与自愈机制

| 能力 | 配置项 / API | 行为说明 |
|---|---|---|
| **并发运行策略** | `ConcurrentRunPolicy`：`REJECT`（默认）、`STEER`、`FOLLOW_UP`、`INTERRUPT` | 控制目标会话正在其他 Pod 运行时收到新 `/run` 的处理方式（返回 `409 Conflict`、转为运行中纠偏、加入持久化追问队列，或中断旧运行并接管）。支持在 `RunOptions` 中按请求覆盖。 |
| **HITL 审批模式** | `ApprovalMode`：`BLOCKING`（配置 Handler 时默认）、`SUSPEND` | `SUSPEND` 在审批边界落盘检查点并释放线程/租约，后续在任意 Pod 上调用 `AgentSession.resumeApproval(...)` 恢复执行。 |
| **悬空审批自愈** | `PendingApprovalPolicy`：`SUPERSEDE_AND_CONTINUE`（默认）、`REJECT_UNTIL_RESOLVED` | 当用户忽略审批卡片直接输入新消息时，`SUPERSEDE_AND_CONTINUE` 自动将旧审批标记为 `SUPERSEDED`，补齐悬空 `AssistantMessage(tool_calls)` 对应的完整 `ToolMessage`，避免 LLM 报 `HTTP 400`。 |
| **宕机自愈与工具幂等键** | 自动补齐 + `ToolContext.idempotencyKey()` | 若某 Pod 在写入 `AssistantMessage(tool_calls)` 后 OOM 崩溃，下一接管 Pod 自动补齐失败恢复 `ToolMessage`；所有工具均可通过 `ctx.idempotencyKey()` 获取确定性幂等键 `sessionId:runId:toolCallId` 对接下游支付/订单防重。 |
| **跨 Pod 会话级授权** | `SessionEntry.ApprovalGrantEntry` | 将 `APPROVE_SESSION` 授权连同 `policyFingerprint` 持久化进会话树，跨 Pod 跳转不丢失授权，且严格隔离不同 per-run `PermissionPolicy`。 |
| **模型绑定自动重建** | `ModelBindingResolver` | 会话冷切换到其他 Pod 时，若未通过 `RunOptions` 覆盖模型，自动依据会话投影中的 `activeModel` 重建 `ModelBinding`。 |
| **优雅停机（`SIGTERM`）** | `AgentRuntime.shutdownGracefully(Duration)` | 立即拒绝新请求（`RuntimeShuttingDownException` → `HTTP 503`），等待活跃运行在下一个 Step 边界安全排空并落盘，超时后触发中止并释放当前节点持有的全部租约。 |

---

## 原生 Java 接入示例（无 Spring 依赖）

```java
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.jdbc.JdbcSessionLeaseManager;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.PendingApprovalPolicy;
import dev.openhusky.session.jdbc.JdbcSessionStore;

JdbcSessionStore sessionStore = JdbcSessionStore.builder(dataSource)
        .schemaAutoInit(false) // 生产环境建议通过 Flyway / Liquibase 执行建表脚本
        .build();

JdbcSessionLeaseManager leaseManager = JdbcSessionLeaseManager.builder(dataSource)
        .schemaAutoInit(false)
        .build();

JdbcRunControlPlane controlPlane = JdbcRunControlPlane.builder(dataSource)
        .schemaAutoInit(false)
        .pollInterval(Duration.ofMillis(200))
        .build();

JdbcEventStreamLog eventStreamLog = JdbcEventStreamLog.builder(dataSource)
        .schemaAutoInit(false)
        .pollInterval(Duration.ofMillis(100))
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(llmClient)
        .model(modelSpec)
        .sessionStore(sessionStore)
        .leaseManager(leaseManager)
        .controlPlane(controlPlane)
        .approvalMode(ApprovalMode.SUSPEND)
        .concurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP)
        .pendingApprovalPolicy(PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE)
        .leaseTtl(Duration.ofSeconds(30))
        .toolsFrom(domainTools)
        .permissionPolicy(policy)
        .build();

AgUiRunner runner = AgUiRunner.builder(runtime)
        .eventStreamLog(eventStreamLog)
        .build();
```

---

## Spring Boot 3.4+ 零样板代码装配

在 Spring Boot 项目中引入 `openhusky-spring-boot-starter`、`openhusky-session-jdbc`、`openhusky-cluster-jdbc` 及现有 PostgreSQL/MySQL `DataSource`，仅需在 `application.yml` 中配置：

```yaml
openhusky:
  cluster:
    mode: jdbc
    approval-mode: suspend
    concurrent-run-policy: follow-up
    pending-approval-policy: supersede-and-continue
    lease-ttl: 30s
    graceful-shutdown-timeout: 15s
    schema-auto-init: false   # 生产环境保持 false，使用 Flyway/Liquibase 管理 V1 SQL 脚本
    control-poll-interval: 200ms
    event-stream-poll-interval: 100ms
```

开启 `openhusky.cluster.mode=jdbc` 后，`OpenHuskyClusterAutoConfiguration` 会自动装配以下 Bean：
- `JdbcSessionStore`（`SessionStore`）
- `JdbcSessionLeaseManager`（`SessionLeaseManager`）
- `JdbcRunControlPlane`（`RunControlPlane`）
- `JdbcEventStreamLog`（`EventStreamLog`，当类路径存在 `openhusky-agui` 时自动激活）
- `JdbcA2aTaskStore`（`A2aTaskStore`，当类路径存在 `openhusky-a2a` 时自动激活）
- Spring `SmartLifecycle` 生命周期钩子，在收到 Kubernetes `SIGTERM` 时自动调用 `AgentRuntime.shutdownGracefully(gracefulShutdownTimeout)`。

---

## 生产 SQL 迁移脚本（PostgreSQL / MySQL / H2）

两个 JDBC 模块在 JAR 包类路径中均内置了标准版本化建表脚本，方便 Flyway / Liquibase 直接纳入版本管理：

- `META-INF/openhusky/sql/V1__openhusky_session.sql`（来自 `openhusky-session-jdbc`）：创建 `openhusky_sessions` 与 `openhusky_session_entries`。
- `META-INF/openhusky/sql/V1__openhusky_cluster.sql`（来自 `openhusky-cluster-jdbc`）：创建 `openhusky_session_leases`、`openhusky_control_commands`、`openhusky_approval_claims`、`openhusky_run_streams`、`openhusky_run_events` 与 `openhusky_a2a_tasks`。

`JdbcDialect`（`POSTGRESQL`、`MYSQL`、`H2`）通过 `DatabaseMetaData` 自动识别；如需共享库隔离表名，可通过 `.tablePrefix(...)` 或 `openhusky.cluster.table-prefix` 配置前缀。

---

## 多 Pod 场景下的可续传 AG-UI 接口

`AgUiJdkHttpHandler` 与 `OpenHuskyAgUiMvcController` 的所有端点均原生支持无状态跨 Pod 路由：

- `POST /run`：每帧 SSE 附带严格递增的 `id: <seq>`；命中会话并发冲突时按 `ConcurrentRunPolicy` 路由；触发 `ApprovalMode.SUSPEND` 时输出带 `SUSPENDED_WAITING_APPROVAL` 与 `approvalId` 元数据的 `RUN_FINISHED` 并优雅关闭流。
- `POST /approve`：在 `SUSPEND` 模式下，由接收到回调的任意 Pod 解析 `RunOptions`、执行全集群防重认领并调用 `AgentSession.resumeApproval(...)`，以 SSE 流式返回续跑结果（若请求头包含 `Accept: application/json` 则返回 `200 OK` JSON；重复提交返回 `409 Conflict`）。
- `POST /steer` 与 `POST /follow-up`：将纠偏与追问指令持久化至 `RunControlPlane`（返回 `202 Accepted`），并在租约释放边界无缝交接。
- `POST /abort`：写入持久化中止指令（返回 `202 Accepted`）并立即触发持有租约节点的取消信号。
- `GET /runs/{runId}/stream`：任意 Pod 均可通过 `Last-Event-ID` 请求头（或 `?afterSeq=` 参数）无漏帧续传活跃或刚结束的 SSE 事件流（采用“先订阅再回放去重”算法；若游标已过期则自动回退下发 `STATE_SNAPSHOT` + `MESSAGES_SNAPSHOT`）。
- `GET /threads/{threadId}/status`：返回 `{"threadId", "state": "IDLE|RUNNING|SUSPENDED_WAITING_APPROVAL", "activeRunId", "pendingApproval": {...}}`，便于前端刷新或断网重连后立即恢复界面状态。

延伸阅读：[AG-UI v1.0 流式协议](/zh/integrations/ag-ui)、[Spring Boot 配置属性参考](/zh/reference/configuration) 与 [RFC-014 完整规范](https://github.com/openhusky-ai/openhusky/blob/main/docs/rfc/014-distributed-stateless-runtime.md)。
