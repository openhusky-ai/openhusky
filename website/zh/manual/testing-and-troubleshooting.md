# 测试、异常体系与故障排查手册

高质量 Agent 系统的核心工程纪律是：**所有核心测试 100% 离线、确定、快速，零真实 API Key 与零外部副作用**。本手册整理了 OpenHusky 推荐的离线测试套路、完整异常分类速查表与高频生产排错指南。

## 1. 100% 离线测试套路

### 套路 A：脚本化 Mock `LlmProvider` 验证工具循环与状态机

编写内存确定性 `LlmProvider` 驱动 `AgentRuntime`，在毫秒级内验证多步工具调用、状态补丁、护栏拦截、挂起审批与参数改写：

```java
LlmProvider scriptedProvider = (request, signal, onEvent) -> {
    onEvent.accept(new StreamEvent.TextDelta("订单 ORD-1001 已发货。"));
    Message.AssistantMessage msg = Message.AssistantMessage.ofText("订单 ORD-1001 已发货。");
    return new ChatResponse(msg, StopReason.END_TURN, new TokenUsage(120, 18, 0, 0), request.model().id());
};
```

### 套路 B：Fail-Closed 轨迹回放 + 故障注入（`openhusky-eval`）

对已有生产/预发录制轨迹，使用 `ReplayLlmProvider` + `ReplayToolProvider` + `ReplayToolInterceptor` 进行零副作用回归验证，并叠加 `FaultInjector` 测试工具超时与异常恢复路径：

```java
TrajectoryCassette cassette = TrajectoryCodec.readJson(cassetteJson);
ReplayToolProvider stubTools = ReplayToolProvider.fromCassette(cassette);
FaultInjector chaos = FaultInjector.builder()
        .rule(FaultRule.returnError("lookup_invoice", 1, "simulated timeout"))
        .build();
```

### 套路 C：声明式 `EvalSetRunner` 作为 PR 合并门禁

使用 `EvalSetLoader.fromResource(...)` 加载回归用例集，在离线或受控 CI 环境中通过 `EvalSetDiff.compute(baseline, candidate)` 与 `HtmlEvalReportRenderer.writeDiff(...)` 自动阻断退化合并。

### 套路 D：基于 H2 兼容模式验证真实 JDBC 集群与迁移

无需启动 Docker PostgreSQL/MySQL，在单元测试中即可用 H2 的 PostgreSQL / MySQL 兼容模式验证 `JdbcSessionStore`、`JdbcSessionLeaseManager`、`JdbcRunControlPlane`、`JdbcArtifactStore` 与 `JdbcMemoryStore` 的完整 SQL 与并发锁行为：

```java
JdbcDataSource ds = new JdbcDataSource();
ds.setURL("jdbc:h2:mem:openhusky_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
```

### 套路 E：纯 JDK `HttpServer` 测试协议与 SSE 断点续传

对 AG-UI、A2A 与 MCP Streamable HTTP 集成测试，直接使用 JDK 内置 `com.sun.net.httpserver.HttpServer` 绑定 `127.0.0.1:0`（随机空闲端口），避免端口冲突与外部网络依赖；确实需要调用真实云端模型的集成测试应统一标注 `@Tag("live")` 并用 `Assumptions.assumeTrue(...)` 守卫。

---

## 2. 完整异常体系与处理策略

| 异常类 | 所属模块 | 对应 HTTP 状态码 | 是否可自动重试 | 触发原因与处理动作 |
| :--- | :--- | :--- | :--- | :--- |
| **`AuthException`** | `openhusky-ai` | `401` / `403` | 否 | API Key 无效或 `RequestAuth` 返回空 Token；检查密钥、IAM 角色或云端点权限 |
| **`RateLimitException`** | `openhusky-ai` | `429` | **是**（尊重 `Retry-After`） | 上游模型限流；由 `RetryInterceptor` 指数退避重试或由 `FallbackProvider` 切换备用路由 |
| **`TransientLlmException`** | `openhusky-ai` | `500` / `502` / `503` / `504` / 网络超时 | **是** | 上游瞬态故障、建连超时或流式空闲断流；自动重试或故障转移 |
| **`InvalidRequestException`** | `openhusky-ai` | `400` / `422` | 否 | 模型名不存在、Schema 格式不合法或参数越界；核对 `ModelSpec` 与工具参数定义 |
| **`ContextOverflowException`** | `openhusky-ai` | `400`（上下文超限） | **由内核压缩后重试** | 输入 Token 超过模型上下文窗口；内核自动触发紧急 `ContextStrategy` 压缩后重试，若仍超限请调小 `outputOffloadMaxBytes` |
| **`QuotaExceededException`** | `openhusky-core` | **`429`**（带 `Retry-After`） | 退避后可重试 | 命中 `QuotaPolicy`（并发/RPM/TPM/日成本）；引导前端提示限流或调高租户配额 |
| **`SessionAccessDeniedException`** | `openhusky-core` | `403` | 否 | 跨租户或非归属 `Principal` 访问受保护会话；核查 `PrincipalResolver` 的 `tenantId` 解析逻辑 |
| **`StaleSessionWriteException`** | `openhusky-session` | `409` | 否（需重新加载） | Fencing Token 过期或乐观并发冲突；说明该会话已被其他 Pod 接管，放弃当前写入 |
| **`ConcurrentRunException`** | `openhusky-agui` | `409` | 视业务策略 | 同一会话在 `ConcurrentRunPolicy.REJECT` 下收到并发 `/run`；改用 `/steer`、`/follow-up` 或调整并发策略 |
| **`ApprovalNotFoundException` / `ApprovalConflictException`** | `openhusky-agui` | `404` / `409` | 否 | 审批 ID 不存在、已过期或已被其他审批人并发处理；刷新线程状态 `GET /threads/{id}/status` |
| **`RuntimeShuttingDownException`** | `openhusky-core` | `503` | **是**（切其他 Pod） | 当前 Pod 正在执行 `SIGTERM` 优雅停机；由网关重试至健康副本 |
| **`StructuredOutputException`** | `openhusky-core` | `500` / `422` | 否 | 结构化输出在达到 `maxValidationRetries` 后仍无法通过 Schema 校验；简化目标 Record 结构或补充字段描述 |
| **`ArtifactTooLargeException`** | `openhusky-core` | `413` | 否 | 单个产物超过 `maxObjectBytes` 上限；调大配额或改用流式截断 |
| **`ReplayMissException`** | `openhusky-eval` | N/A（测试期） | 否 | 回放测试中候选逻辑发出了录制轨迹中不存在的请求或工具调用；检查 Prompt 变更或更新 Cassette |

---

## 3. 高频生产故障排查手册

### 故障 1：工具明明注册了，模型调用时却提示被拒绝（Denied）
- **根因**：OpenHusky 默认采用 `PermissionPolicy.failClosed()`，未显式放行的工具一律拒绝。
- **排查**：检查 `openhusky.permissions.allow`（或 `PermissionPolicy.Builder#allow(...)`）；若使用 MCP 工具，注意默认命名带前缀 `mcp__<server>__<tool>`；若使用同会话 Handoff，确认已放行 `transfer_to_<profileId>`。

### 故障 2：Spring Boot 启动报错，提示 AG-UI / A2A 缺少 `PrincipalResolver`
- **根因**：安全默认项 `allow-anonymous=false` 生效，阻止在无鉴权情况下暴露 HTTP 接口。
- **解决**：生产环境注册 `SpringAgUiPrincipalResolver` / `SpringA2aPrincipalResolver` Bean；仅在本地开发 Demo 中显式设置 `openhusky.agui.mvc.allow-anonymous=true`。

### 故障 3：开启 `eagerToolExecution(true)` 后，某个工具没有提前并发执行
- **根因**：流式提前执行仅对同时满足三项条件的工具生效：(1) `executionMode == PARALLEL_SAFE`；(2) `PermissionPolicy` 直接返回 `ALLOW`（非 `REQUIRE_APPROVAL`）；(3) 未被 `PARALLEL_TRIPWIRE` 并行输入护栏暂存门控阻塞。
- **解决**：检查 `@Tool(executionMode = ToolExecutionMode.PARALLEL_SAFE)` 与权限策略配置。

### 故障 4：跨 Pod 点击“批准”后报错或无响应
- **根因**：在多 Pod 集群中误用了 `ApprovalMode.BLOCKING`（审批回调在原 Pod 内存中等待），而非无状态 `ApprovalMode.SUSPEND`。
- **解决**：配置 `openhusky.cluster.mode=jdbc` 与 `openhusky.cluster.approval-mode=suspend`。

### 故障 5：浏览器访问 `/openhusky-ui` 返回 404 或 403
- **根因**：`openhusky.devui.enabled` 默认为 `false`（404）；若开启后经 Nginx / K8s Ingress 代理访问，默认 `allow-remote=false` 会拦截非 `127.0.0.1` 或带转发头的请求（403）。
- **解决**：仅在受控开发/内网环境显式开启 `openhusky.devui.enabled=true`，远端访问需同时配置 `allow-remote=true` 与 `SpringDevUiPrincipalResolver`。

### 故障 6：MCP 客户端在不同租户请求间返回了上一个租户的数据
- **根因**：误将 `openhusky.mcp.session-mode` 设为 `shared-stateful`。
- **解决**：切回默认的 `tenant-scoped-stateful`（或 `stateless`），并确保下游凭证通过 `McpAuthProvider.perRequest(...)` 从 `McpRequestContext` 动态签发。

## 下一步

- [示例项目与 Harness 工作台](/zh/manual/examples-and-harness) — 查看 6 套内置离线测试与运行范例
- [API 速查参考](/zh/reference/api-core) — 快速查阅所有核心类、枚举与异常定义
