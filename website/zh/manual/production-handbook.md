# 生产部署与运维手册

将 Agent 从本地 Demo 推向高并发、多副本 Kubernetes 生产环境，关键在于**无状态扩展、受控数据库迁移、优雅停机排空、低基数监控告警与延迟/成本调优**。本手册提供可直接落地的上线清单与运维配置。

## 1. K8s 无状态多 Pod 上线清单

在发布到生产集群前，逐项核对以下必选配置：

| 检查项 | 生产推荐值 | 原因 |
| :--- | :--- | :--- |
| **集群协调模式** | `openhusky.cluster.mode=jdbc` | 启用 Fencing Lease、跨 Pod 控制面与事件流日志 |
| **HITL 审批模式** | `openhusky.cluster.approval-mode=suspend` | 审批等待不占线程与连接，审批回调可命中任意 Pod |
| **自动建表开关** | `schema-auto-init=false` | 严禁应用启动自动执行 DDL，改由 Flyway / Liquibase 管控 |
| **认证防线** | `allow-anonymous=false` + 注册 `PrincipalResolver` | 防止 AG-UI / A2A 接口暴露匿名访问 |
| **嵌入式 DevUI** | `openhusky.devui.enabled=false` | 生产环境默认关闭；如需内网巡检必须配 `read-only=true` + 认证 |
| **OTel 隐私策略** | `content-capture-mode=no-content` | 防止用户 Prompt 与工具 PII 写入公共链路平台 |
| **租户与运行预算** | 配置 `QuotaPolicy` + `maxStepsPerTurn` + `maxTotalTokensPerRun` + `maxRunDuration` | 防止恶意流量或异常循环击穿模型账单 |
| **JDK 与虚拟线程** | JDK 21+ + `spring.threads.virtual.enabled=true` | 高并发 SSE 长连接与并行工具零线程池饥饿 |

## 2. 数据库迁移（PostgreSQL / MySQL `V1–V4`）与国产库扩展

### 使用 Flyway 执行官方迁移脚本

`openhusky-session-jdbc` 与 `openhusky-cluster-jdbc` 随 JAR 发布了统一无冲突的 `V1–V4` 标准 SQL 迁移脚本，按三个平级方言目录组织，可直接通过 Flyway 加载（或复制到你的项目 `db/migration` 目录）：

- `classpath:META-INF/openhusky/sql/postgresql`（PostgreSQL 14+）
- `classpath:META-INF/openhusky/sql/mysql`（MySQL 8.0+）
- `classpath:META-INF/openhusky/sql/generic`（通用标准 SQL / H2）

> **注意**：Flyway 配置中必须**仅选择其中一个**方言子目录，**切勿**直接指向父目录 `classpath:META-INF/openhusky/sql`（Flyway 默认递归扫描子目录，会导致不同方言间的 `V1–V4` 版本冲突）。

```yaml
spring:
  flyway:
    enabled: true
    locations:
      - classpath:db/migration
      # 仅选择单个方言子目录：postgresql、mysql 或 generic（切勿指向父目录 sql/）
      - classpath:META-INF/openhusky/sql/postgresql
```

脚本涵盖全部表结构：
- `V1__openhusky_session.sql` — 会话头与不可变事件树表
- `V2__openhusky_cluster.sql` — 租约表、控制面指令/审批认领表、AG-UI 事件流日志表、A2A 任务表
- `V3__openhusky_scheduling.sql` — 后台子代理任务表、定时唤醒表、无人值守自主唤醒计数表、定时唤醒配额并发串行化锁表
- `V4__openhusky_artifacts_and_memory.sql` — 多 Pod 产物存储与长期记忆表

::: tip 连接池容量建议
由于 SSE 事件流追尾与控制面轮询采用短事务查询（默认 `eventStreamPollInterval=100ms`、`controlPollInterval=200ms`），建议每个 Pod 的 HikariCP `maximumPoolSize` 配置为 `20–40`，并配合 `JdbcNudgeDispatcher`（如 PostgreSQL `LISTEN/NOTIFY`）在超大规模集群中进一步降低轮询开销。
:::

### 对接 Oracle / SQL Server / 达梦（DM8）/ OceanBase

当企业数据库非 PostgreSQL / MySQL 时，实现 `dev.openhusky.session.jdbc.SqlDialect` 并通过 SPI 注册即可复用全部 JDBC 存储与集群能力：

1. 实现 `SqlDialect` 接口，覆写 `name()`、`matches(productName, jdbcUrl)`、`priority()` 及对应的 DDL/分页/锁方言方法（如 Oracle 使用 `CLOB` / `BLOB` / `NUMBER(1)` / `1` / `0`，SQL Server 使用 `NVARCHAR(MAX)` / `VARBINARY(MAX)` / `BIT`）。
2. 在类路径创建 `META-INF/services/dev.openhusky.session.jdbc.SqlDialect`，写入实现类全限定名。
3. 所有 `JdbcSessionStore`、`JdbcSessionLeaseManager`、`JdbcRunControlPlane`、`JdbcArtifactStore`、`JdbcMemoryStore` 将自动按最高优先级匹配激活该方言。

## 3. `SIGTERM` 优雅停机与 K8s 排空

滚动发布或 HPA 缩容时，K8s 会向 Pod 发送 `SIGTERM`。OpenHusky 通过 `AgentRuntime.shutdownGracefully(Duration)` 与 Spring Boot `SmartLifecycle` 协作排空：

1. 立即拒绝新发起的 Run（抛出 `RuntimeShuttingDownException`），由负载均衡转发至健康 Pod。
2. 允许在途 Run 执行到最近的**步骤边界（Step Boundary）**完成持久化提交后优雅释放 Fencing Lease。
3. 超过 `openhusky.cluster.graceful-shutdown-timeout`（默认 `15s`）仍未完成的 Run 会被优雅中止，客户端可凭借 `Last-Event-ID` 无缝重连其他 Pod。

K8s Deployment 与 Spring Boot 建议协同配置如下时间阶梯（`terminationGracePeriodSeconds` > `spring.lifecycle.timeout-per-shutdown-phase` > `graceful-shutdown-timeout`）：

```yaml
# application.yml
server:
  shutdown: graceful
spring:
  lifecycle:
    timeout-per-shutdown-phase: 25s
openhusky:
  cluster:
    graceful-shutdown-timeout: 15s
    lease-ttl: 30s
```

```yaml
# K8s Deployment 关键片段
spec:
  terminationGracePeriodSeconds: 45
  containers:
    - name: agent-service
      lifecycle:
        preStop:
          exec:
            command: ["sh", "-c", "sleep 5"] # 等待 Service Endpoint 摘除流量
```

## 4. 监控与告警（基于 OTel Metrics 的 PromQL 指南）

借助 `openhusky-otel` 或自动桥接的 Micrometer 指标（见 [OTel 链路与指标](/zh/integrations/otel)），推荐在 Grafana / Prometheus 中建立以下核心告警与 SLO 看板：

```text
# 1. LLM 首字延迟 P95（TTFT > 5s 预警）
histogram_quantile(0.95,
  sum by (le, gen_ai_provider_name, gen_ai_request_model) (
    rate(gen_ai_client_operation_time_to_first_chunk_seconds_bucket[5m])
  )
)

# 2. Agent 异常终止率（ERROR / NO_PROGRESS / GUARDRAIL_BLOCKED）
sum by (gen_ai_agent_name, openhusky_termination_reason) (
  rate(openhusky_run_completed_total{openhusky_termination_reason=~"ERROR|NO_PROGRESS"}[5m])
)
/
sum by (gen_ai_agent_name) (rate(openhusky_run_completed_total[5m]))

# 3. 租户配额触发拒绝速率（用于扩容或通知客户升级套餐）
sum by (openhusky_quota_type) (rate(openhusky_quota_exceeded_count_total[5m]))

# 4. 护栏拦截与死循环告警
sum by (openhusky_guardrail_direction, openhusky_guardrail_name) (
  rate(openhusky_guardrail_triggered_count_total{openhusky_guardrail_action="BLOCK"}[5m])
)

# 5. 工具执行 P95 耗时（已剔除人工审批等待时间）
histogram_quantile(0.95,
  sum by (le, gen_ai_tool_name) (rate(openhusky_tool_execution_duration_seconds_bucket[5m]))
)

# 6. 每分钟 Token 消耗与成本趋势
sum by (gen_ai_request_model, gen_ai_token_type) (
  rate(gen_ai_client_token_usage_sum[5m]) * 60
)
```

## 5. 性能与成本调优指南

| 优化方向 | 具体措施 | 预期收益 |
| :--- | :--- | :--- |
| **Prompt Cache 命中率最大化** | 保持静态工具与系统提示稳定不变；易变数据通过动态 `ToolProvider`（自动按字典序排在静态工具后）或用户消息注入；合理配置 `cacheRetention=SHORT/LONG` 与 `cacheKey` | 输入 Token 成本降低 50%–80%，TTFT 明显下降 |
| **压缩多工具延迟** | 为所有无副作用查库/检索工具标注 `ToolExecutionMode.PARALLEL_SAFE` 并开启 `eagerToolExecution(true)` | 工具执行与模型流式输出重叠，端到端延迟降低 30%–50% |
| **消除冗余总结轮次** | 对纯卡片/图表渲染类工具开启 `endsTurnOnSuccess = true` | 直接省去整整一次 LLM 往返耗时与输出 Token |
| **控制上下文膨胀** | 配置 `OutputOffloadToolInterceptor.spillingTo(jdbcArtifactStore, 8_000)` + 合理的 `ContextStrategy` 压缩阈值 | 避免单条大日志拖慢全会话后续所有步骤 |
| **分级路由降本** | 在 `openhusky.models.*` 中拆分低价路由模型（如分类/分诊 Profile）与高阶推理模型（复杂账单/代码 Profile） | 在保持核心任务准确率的同时大幅降低平均单次会话成本 |

## 下一步

- [测试、异常体系与故障排查手册](/zh/manual/testing-and-troubleshooting) — 排查线上高频问题与理解完整异常分类
- [Spring Boot 配置参考](/zh/reference/configuration) — 精调超时、轮询间隔与安全参数
