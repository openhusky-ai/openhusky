# 安全权限与多租户隔离

OpenHusky 在工具执行与多租户会话访问两个维度均坚持 **Fail-Closed（默认拒绝）** 安全基线。

## Fail-Closed 工具权限策略（`PermissionPolicy`）

`AgentRuntime` 在执行任何工具前都会先通过 `PermissionPolicy` 进行判定。启用 `PermissionPolicy.failClosed()` 后，所有未显式放行或要求审批的工具均**默认拒绝**：

```java
PermissionPolicy policy = PermissionPolicy.failClosed()
        .allowReadOnlyTools()                 // 自动放行标记了 readOnly = true 的只读工具
        .allow("remember_customer_fact")      // 显式加入白名单的写工具
        .requireApproval("issue_refund", "grant_account_credit", "escalate_to_human")
        .deny("shell_exec")
        .build();
```

框架同时内置了常见场景预设：
- `PermissionPolicy.readOnly()` — 仅放行 `readOnly = true` 工具，拒绝所有写入操作
- `PermissionPolicy.requireApprovalForWrites()` — 只读工具直接放行，写入工具触发 HITL 人工审批
- `PermissionPolicy.allowAll()` — 允许全部工具（仅建议在受控 L2/L3 沙箱或测试中使用）

## 人工审批（HITL / `ApprovalDecision.Handler`）

当工具判定为 `REQUIRE_APPROVAL` 时，`AgentLoop` 会发出 `AgentEvent.ApprovalRequested` 并在当前虚拟线程上安全挂起，等待 `ApprovalDecision.Handler` 返回审批结果（全程支持 `AbortSignal` 取消与 `approvalTimeout` 超时）：

- **进程内服务 / CLI**：实现 `(req, signal) -> ApprovalDecision.approveOnce()`（或 `ApprovalDecision.reject("理由")`）。
- **Web / SSE 应用**：配合 `openhusky-agui` 的 `AgUiApprovalBroker`，将 `approvalId` 映射为 `CompletableFuture<ApprovalDecision>`，待前端向 `/approve` 提交决策后立即恢复执行。

## 多租户 `Principal` 与 `SessionAccessPolicy` <VersionBadge />

::: info 已在 `0.2.0` 发布
`SessionAccessPolicy` 与 `AgUiHttpPrincipalResolver` 已包含在 Maven Central 的 `dev.openhusky:0.2.0` 中。
:::

每个 `AgentSession` 都绑定了不可变身份 `Principal`（`Principal.of(userId, tenantId)`）。当多个租户共享同一个 `SessionStore`（例如共用的数据库或 `InMemorySessionStore`）时，`AgentRuntime` 会在每次 `openSession`、`prompt`、`compactNow`、`fork` 和 `rewindTo` 调用时强制校验 `SessionAccessPolicy`（默认值为 **`TENANT_ISOLATED`**）：

| 策略枚举 | 隔离规则 |
|---|---|
| `TENANT_ISOLATED` *（默认）* | 调用方的 `principal.tenantId()` 必须与 `SessionHeader.tenantId()` 一致。 |
| `PRINCIPAL_ISOLATED` | `tenantId` 与 `principalId` 必须同时与会话所有者一致。 |
| `UNRESTRICTED` | 关闭租户与主体校验（适用于单租户嵌入式迁移场景）。 |

跨租户访问会抛出 `SessionAccessDeniedException`（异常消息有意隐藏目标会话所属租户与主体，防止侧信道元数据泄露），并在 `AgUiJdkHttpHandler` 中自动映射为 HTTP `403 Forbidden`。

## HTTP 鉴权 SPI（`AgUiHttpPrincipalResolver`） <VersionBadge />

在 `openhusky-agui` 中，向 `AgUiJdkHttpHandler.builder(runner)` 注入 `AgUiHttpPrincipalResolver`，即可在请求进入 `AgUiRunner` 前统一完成 `/run`、`/steer`、`/abort` 与 `/approve` 的身份解析：

```java
AgUiHttpPrincipalResolver resolver = exchange -> {
    String auth = exchange.getRequestHeaders().getFirst("Authorization");
    if (auth == null || !auth.startsWith("Bearer ")) {
        throw AgUiAuthException.unauthorized("缺少 Bearer Token");
    }
    JwtClaims claims = jwtVerifier.verify(auth.substring(7).trim());
    if (!tenantRegistry.isActive(claims.tenantId())) {
        throw AgUiAuthException.forbidden("未知或已停用的租户");
    }
    return Principal.of(claims.subject(), claims.tenantId());
};

AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
        .principalResolver(resolver)
        .heartbeatInterval(Duration.ofSeconds(15))
        .build();
```

- 抛出 `AgUiAuthException.unauthorized(...)` 返回 HTTP `401 Unauthorized`。
- 抛出 `AgUiAuthException.forbidden(...)` 返回 HTTP `403 Forbidden`。
- `AgUiRunner` 还会将线程追踪键与 HITL `approvalId` 绑定至当前 `Principal`，从根源上杜绝跨租户会话劫持与审批伪造。
