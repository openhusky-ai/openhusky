# 测试、异常体系与故障排查手册

OpenHusky `0.7.2` 从内核设计上保证**100% 的智能体逻辑、持久执行崩溃恢复、护栏、编排流、开放协议与 JDBC 持久化均可离线确定性测试**，零真实 API Key、零外部网络依赖。

## 1. 100% 离线测试套路

### 套路 A：脚本化 Mock `LlmProvider` 验证工具循环与状态机
编写内存确定性 `LlmProvider` 驱动 `AgentRuntime`，在毫秒级内验证多步工具调用、状态补丁、护栏拦截、挂起审批与参数改写：

```java
LlmProvider scriptedProvider = (request, signal, onEvent) -> {
    onEvent.accept(new StreamEvent.TextDelta("订单 ORD-1001 已发货。"));
    Message.AssistantMessage msg = Message.AssistantMessage.text("订单 ORD-1001 已发货。");
    return new ChatResponse(msg, StopReason.END_TURN, new TokenUsage(120, 18, 0, 0), request.model().id());
};
```

### 套路 B：持久执行故障注入与 H2 PG/MySQL 兼容模式验证
使用 `DurableTurnRuntime.builder(runtime).autoStart(false)` 配合手动推进 `processNextTurnOnce()`、`reclaimStaleOnce()` 与 `purgeExpiredOnce()`，可在内存或 H2（PostgreSQL / MySQL 兼容模式）下 100% 确定性地验证 `V1–V5` 事务、中途崩溃挂起与未知副作用对账（无需 `Thread.sleep` 轮询或 Docker）：

```java
// 1. 使用 H2 的 PostgreSQL 或 MySQL 兼容模式验证真实 V1-V5 SQL 事务
JdbcDataSource ds = new JdbcDataSource();
ds.setURL("jdbc:h2:mem:durable_pg;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
// MySQL 模式: "jdbc:h2:mem:durable_mysql;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"

try (JdbcCluster cluster = JdbcCluster.builder(ds).schemaAutoInit(true).build();
     AgentRuntime runtime = AgentRuntime.builder()
             .llmClient(LlmClient.of(scriptedProvider))
             .model(testModel)
             .sessionStore(cluster.sessionStore())
             .leaseManager(cluster.leaseManager())
             .controlPlane(cluster.controlPlane())
             .turnStore(cluster.turnStore())
             .toolExecutionJournal(cluster.toolExecutionJournal())
             .approvalStore(cluster.approvalStore())
             .tool(failingWriteTool) // 在 DISPATCHED 落盘后模拟抛出 DurableInfrastructureException
             .permissionPolicy(PermissionPolicy.failClosed().allow("charge_card").build())
             .build();
     DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime)
             .autoStart(false)
             .reconciliationPolicy((op, t, u, r) -> "ops-admin".equals(op.id()))
             .build()) {

    TurnRecord submitted = durable.submit(caller, TurnSubmission.text("s-1", "Charge ORD-1"));
    assertTrue(durable.processNextTurnOnce());

    TurnRecord suspended = durable.getTurn(caller, submitted.turnId()).orElseThrow();
    assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, suspended.status());

    // 校验普通用户对账被 Fail-Closed 拒绝（403）
    List<UnknownEffectInfo> effects = durable.listUnknownEffects(caller, submitted.turnId());
    assertThrows(ReconciliationDeniedException.class, () ->
            durable.reconcileUnknownEffect(caller, submitted.turnId(),
                    effects.get(0).invocationId(), ReconciliationResolution.allowRetry("try")));

    // 授权运维人员录入已核对账本凭证 -> 轮次无缝完成且零重复执行
    durable.reconcileUnknownEffect(Principal.of("ops-admin", caller.tenantId()),
            submitted.turnId(), effects.get(0).invocationId(),
            ReconciliationResolution.supplyResult(
                    JournalResultPayload.fromToolResult(ToolResult.ok("{\"receipt\":\"RCP-1\"}"), null),
                    "已核对支付账本"));
    assertTrue(durable.processNextTurnOnce());
    assertEquals(TurnStatus.COMPLETED, durable.getTurn(caller, submitted.turnId()).orElseThrow().status());
}
```

### 套路 C：Fail-Closed 轨迹回放 + 混沌故障注入（`openhusky-eval`）
对已有生产/预发录制轨迹，使用 `ReplayLlmProvider` + `ReplayToolProvider` + `ReplayToolInterceptor` 进行零副作用回归验证，并叠加 `FaultInjector` 测试工具超时与异常恢复路径；在 CI 中通过 `EvalSetRunner` + `EvalSetDiff.compute(...)` + `HtmlEvalReportRenderer.writeDiff(...)` 自动阻断退化合并。

### 套路 D：纯 JDK `HttpServer` 测试协议与 SSE 断点续传
对 AG-UI、A2A 与 MCP Streamable HTTP 集成测试，直接使用 JDK 内置 `com.sun.net.httpserver.HttpServer` 绑定 `127.0.0.1:0`（随机空闲端口）。需要调用真实云端模型的集成测试应统一标注 `@Tag("live")` 并用 `Assumptions.assumeTrue(...)` 守卫。

---

## 2. 完整异常体系与 HTTP 状态码映射

| 异常类 | 所属模块 | 对应 HTTP 状态码 | 是否可重试 | 触发原因与处理动作 |
| :--- | :--- | :--- | :--- | :--- |
| **`AuthException`** | `openhusky-ai` | `502` / `RUN_ERROR` | 否 | API Key 无效或 `RequestAuth` 令牌过期；检查密钥或刷新逻辑 |
| **`RateLimitException`** | `openhusky-ai` | —（`RetryInterceptor` 处理） | **是**（尊重 `Retry-After`） | 上游模型限流；由 `RetryInterceptor` / `FallbackProvider` / 持久重试退避处理 |
| **`TransientLlmException`** | `openhusky-ai` | —（`RetryInterceptor` 处理） | **是** | 上游瞬态故障、建连超时或流式空闲断流；自动重试或故障转移 |
| **`ContextOverflowException`** | `openhusky-ai` | —（自动压缩重试） | **由内核压缩后重试** | 输入 Token 超过窗口；内核自动触发压缩并重试 |
| **`QuotaExceededException`** / `TURN_QUOTA_EXCEEDED` | `openhusky-core` | **`429`**（带 `Retry-After`） | 退避后可重试 | 命中 `QuotaPolicy` 或持久 `TurnQuotas`（单会话/单租户排队上限） |
| **`SessionAccessDeniedException`** | `openhusky-core` | **`403 Forbidden`** | 否 | 跨租户或非归属 `Principal` 访问受保护会话或持久轮次 |
| **`ReconciliationDeniedException`** | `openhusky-core` | **`403 Forbidden`** | 否 | 未知副作用对账未通过 `TurnReconciliationPolicy`（默认 `denyAll()`） |
| **`AgUiAuthException` / `A2aAuthException`** | `agui` / `a2a` | **`401` / `403`** | 否 | 缺少或无效的认证凭据 |
| **`StaleTurnOwnershipException`** | `openhusky-core` | **`409 Conflict`** | 内部退避 / 接管 | Worker 持有的代际与 `lease_fencing_token` 已过期；旧 Worker 立即触发 `LEASE_LOST` 退出 |
| **`DurableSessionConflictException`** | `openhusky-core` | **`409 Conflict`** | 否 | 对已进入持久模式的会话发起 Direct 内联写入，或审批与取消并发冲突 |
| **`SessionQuarantinedException`** | `openhusky-core` | **`409 Conflict`** | 否 | 会话因 `SESSION_BRANCH_DIVERGED` 或 `CLEANUP_FAILED_QUARANTINED` 被隔离；排查并 Fork 后方可恢复 |
| **`TurnIdempotencyConflictException`** | `openhusky-core` | **`409 Conflict`** | 否 | 相同 `(sessionId, idempotencyKey)` 携带了不同的请求体摘要 |
| **`ConcurrentRunException` / `PendingApprovalConflictException`** | `agui` / `core` | **`409 Conflict`** | 视策略 | 并发运行冲突或审批已被处理/取消 |
| **`ApprovalNotFoundException` / `TURN_NOT_FOUND`** | `agui` / `core` | **`404 Not Found`** | 否 | 审批 ID、Turn ID 或日志条目不存在 |
| **`StaleSessionWriteException`** | `openhusky-session` | 内部 OCC 冲突 | 内部 | 乐观并发或 Fencing Token 过期拦截 |
| **`RuntimeShuttingDownException` / `DurableInfrastructureException`** | `core` | **`503 Service Unavailable`** | **是**（切健康 Pod） | Pod 正在执行 `SIGTERM` 停机排空，或底层基础设施瞬态不可用 |
| **`StructuredOutputException`** / `ReplayMissException` | `core` / `eval` | `RUN_ERROR` / 测试失败 | 否 | 结构化输出校验失败，或 Fail-Closed 轨迹回放出现偏差 |

---

## 3. 高频生产故障排查手册

| 线上现象 | 根因定位 | 解决措施 |
| :--- | :--- | :--- |
| **`StaleTurnOwnershipException` 或 `StaleStreamWriteException` 告警增多** | JVM 长 GC 停顿超过 `lease-ttl`，或 MySQL 时区偏差导致租约被误判过期 | 调优 GC 并适当放宽 `openhusky.cluster.lease-ttl`（如 `30s–60s`），保持 `heartbeat-interval <= lease-ttl / 3`，核查 MySQL UTC 时区参数 |
| **轮次停留在 `SUSPENDED_UNKNOWN_EFFECT` 未恢复** | 非只读工具（`SUSPEND_FOR_RECONCILIATION`）中途崩溃/超时，或同批次中有多个 `UNKNOWN` 工具尚未全部对账完成 | 调用 `listUnknownEffects(...)`，凭 `durableIdempotencyKey()` 核查外部账本后，使用授权操作员为**每一个**阻塞条目调用 `reconcileUnknownEffect(...)` |
| **`AgentSession.prompt()` 抛出 `DurableSessionConflictException`** | 该 `sessionId` 已开启 `durable_mode = TRUE`，内核禁止与 Direct 内联写入混用 | 统一改用 `DurableTurnRuntime.submit(...)` / `/agui/turns`，或使用 `fork()` 派生新会话后运行 Direct 模式 |
| **提交轮次报错 `SessionQuarantinedException`** | 触发 `SESSION_BRANCH_DIVERGED` 或清理重试耗尽 `maxCleanupAttempts`（`CLEANUP_FAILED_QUARANTINED`） | 调用 `turnStore.getQuarantineReason(sessionId)` 排查根因并修复/Fork 新会话 |
| **MySQL 滚动发布后租约被提前回收** | 新旧 Pod 混跑且 Connector/J `connectionTimeZone` 与 MySQL 会话时区不一致 | 配置 `connectionTimeZone=SERVER&forceConnectionTimeZoneToSession=true` 及 DB `--default-time-zone=+00:00`，跨时区/跨 `V5` 升级采用停旧起新切换 |
| **工具调用意外被拒绝（Denied）** | 默认 `PermissionPolicy.failClosed()`，且远程 MCP 工具默认 `trustReadOnlyHint = false` | 检查 `allow(...)` 通配符（`mcp__<server>__<tool>`、`transfer_to_<id>`），注意优先级 `DENY > REQUIRE_APPROVAL > ALLOW` |
| **Spring Boot 启动报 AG-UI / A2A / DevUI 鉴权错误** | `allow-anonymous` 默认为 `false`，且未注册对应的 `PrincipalResolver` Bean | 注册 `SpringAgUiPrincipalResolver` / `SpringA2aPrincipalResolver`（或远程 DevUI 的 `SpringDevUiPrincipalResolver`） |
| **跨 Pod 点击“批准”无响应或报 `SessionBusyException`** | 多 Pod 环境下误用了 `ApprovalMode.BLOCKING` | 设置 `openhusky.cluster.mode=jdbc` 与 `openhusky.cluster.approval-mode=suspend` |

## 下一步

- [崩溃恢复矩阵](/zh/durable/recovery) — 完整查阅 W0–W5 崩溃恢复窗口与基础设施故障对照表
- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 一键运行仓库内全套离线示例与测试
- [核心、模型与持久执行 API](/zh/reference/api-core) — 快速查阅所有持久执行类、枚举与异常定义
