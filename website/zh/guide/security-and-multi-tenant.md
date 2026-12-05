# 安全权限与多租户隔离

OpenHusky 在工具授权、人工审批、跨租户会话访问与 HTTP 接入层全部贯彻 **默认拒绝**（Fail-Closed）设计基线：未经显式允许的操作与未经过校验的身份访问均在内核边界被拒绝。

---

## 默认拒绝（Fail-Closed）工具权限控制（`PermissionPolicy`）

每次工具调用执行前（以及向大模型发送工具清单前），`AgentRuntime` 都会依据当前生效的 `PermissionPolicy` 进行判定。

### 规则求值优先级

`PermissionPolicy.evaluate(tool)` 严格按以下四级顺序求值（命中即返回）：

1. **`deny` 模式列表** → 命中直接返回 `Decision.DENY`（且该工具甚至不会出现在传给大模型的 `ToolSpec` 列表中）。
2. **`requireApproval` 模式列表** → 命中返回 `Decision.REQUIRE_APPROVAL`（触发 HITL 人工审批流程）。
3. **`allow` 模式列表** → 命中返回 `Decision.ALLOW`。
4. **默认回退规则** → 若 `tool.readOnly() == true`，返回 `readOnlyDefault`；否则返回 `writeDefault`。在 `PermissionPolicy.failClosed()` 默认构造下，**二者默认值均为 `Decision.DENY`**。

### 通配符语法与 4 种内置预设

模式字符串支持精确工具名、`*` 全匹配以及末尾前缀通配符（例如 `mcp__github__*` 匹配所有以 `mcp__github__` 开头的 MCP 工具）。

| 工厂预设 | 行为说明 | 适用场景 |
|---|---|---|
| `PermissionPolicy.failClosed()` | 构造器起点：`readOnlyDefault = DENY`，`writeDefault = DENY` | 生产环境精细化白名单基线 |
| `PermissionPolicy.readOnly()` | 放行所有 `readOnly == true` 工具，拒绝其余全部工具 | 只读检索、客服问答、调研子 Agent |
| `PermissionPolicy.requireApprovalForWrites()` | 放行所有 `readOnly == true` 工具，所有非只读工具均要求人工审批 | 交互式编码工作台、人工复核业务写操作 |
| `PermissionPolicy.allowAll()` | 等价于 `.allow("*")` | 受控 L2/L3 强隔离容器沙箱或离线测试 |

```java
PermissionPolicy policy = PermissionPolicy.failClosed()
        .allowReadOnlyTools()
        .allow("remember_customer_fact")
        .requireApproval("issue_refund", "grant_account_credit", "mcp__billing__*")
        .deny("shell_exec")
        .build();
```

---

## 人工审批（HITL / `ApprovalDecision.Handler`）

当工具判定为 `Decision.REQUIRE_APPROVAL` 时，`ToolInvocationRunner` 执行标准化的非竞态人工审批协议：

1. **预注册钩子（`prepareApproval(Request)`）**：在发射 `AgentEvent.ApprovalRequested` 事件**之前**同步回调。异步协调器（如 `AgUiApprovalBroker`）在此阶段将 `approvalId` 写入等待表，彻底消除前端在收到 SSE 事件后瞬时回传 `/approve` 导致的竞态丢失问题。
2. **广播审批事件**：发射 `AgentEvent.ApprovalRequested(sessionId, runId, approvalId, toolCallId, toolName, argumentsJson, reason, timestamp)`。
3. **虚拟线程挂起等待（`requestApproval(Request, AbortSignal)`）**：当前工具所在虚拟线程阻塞等待 `ApprovalDecision` 返回（不占用操作系统内核线程），同时监听 `AbortSignal` 与可选的 `AgentRuntime.Builder.approvalTimeout(Duration)`。
4. **中断清理（`cancelApproval(approvalId, reason)`）**：若运行在 `prepareApproval` 与 `requestApproval` 之间被取消或异常终止，回调此钩子释放挂起状态。

### 三种审批决策（`ApprovalDecision.Kind`）

| 工厂方法 | 决策类型 | 运行时效果 |
|---|---|---|
| `ApprovalDecision.approveOnce()` | `APPROVE_ONCE` | 仅放行当前这一次工具调用。 |
| `ApprovalDecision.approveOnceWithModifiedArgs(...)` | `APPROVE_ONCE` | 在用户改写参数后仅放行本次调用：Fail-Closed 校验 JSON 对象（非法 JSON 直接拒绝且不执行工具）；保留原始 `ToolCallBlock` 作为不可变审计日志；在返回给大模型的 `ToolResult` 前置 `[Approved with user-modified arguments: ...]` 说明；发射 `ApprovalResolved(modified=true, effectiveArgumentsJson=...)` 并持久化至 `ToolMessage.metadata().approvalModifications`。 |
| `ApprovalDecision.approveForSession()` | `APPROVE_SESSION` | 放行本次调用，并在当前 `AgentSession` 的同一策略代次内对同名工具免除后续重复审批；当调用 `session.setPermissionPolicy(...)` 或单次传入不同 `RunOptions.permissionPolicy()` 时自动隔离失效。 |
| `ApprovalDecision.reject(String reason)` | `REJECT` | 拒绝执行并返回 `ToolResult.error(...)`，告知模型操作被人工驳回及原因。 |

### 跨 Pod 挂起恢复式 HITL（`ApprovalMode.SUSPEND`，RFC-014）

在无状态多 Pod 集群中，推荐将 `ApprovalMode` 设为 `SUSPEND`（而非阻塞等待）：
- **零密钥检查点**：触发审批时落盘 `SessionEntry.PendingApprovalEntry`（绝不持久化 `LlmClient` 或 BYOK API Key），以 `RunTerminationReason.SUSPENDED_WAITING_APPROVAL` 结束并立即释放虚拟线程、SSE 流与会话租约。
- **全集群防重与复核恢复**：任意 Pod B 收到 `/approve` 后，通过 `RunControlPlane.tryClaimApproval` 保证全集群仅执行一次，重新解析当次 `RunOptions` 并复核 `PermissionPolicy` 后调用 `AgentSession.resumeApproval(...)` 续跑。
- **悬空审批策略（`PendingApprovalPolicy`）**：默认 `SUPERSEDE_AND_CONTINUE` 自动关闭被用户忽略的旧审批，亦可选 `REJECT_UNTIL_RESOLVED`。详见[多 Pod 集群与 JDBC](/zh/integrations/cluster)。

---

## 多租户身份与隔离策略（`Principal` & `SessionAccessPolicy`）

每个 `AgentSession` 在创建时即绑定不可变身份 `Principal(id, tenantId)`（默认为 `Principal.anonymous()`，即 `("anonymous", "default")`）。当多个租户共用同一 `SessionStore`（例如单一 SQLite / PostgreSQL 实例）时，所有读写控制入口均执行 `SessionAccessPolicy` 校验：

| `SessionAccessPolicy` 枚举 | 校验逻辑 | 说明 |
|---|---|---|
| `TENANT_ISOLATED` *（默认值）* | `Objects.equals(header.tenantId(), caller.tenantId())` | 同租户内各主体可按应用权限协作访问，严格禁止跨租户访问。 |
| `PRINCIPAL_ISOLATED` | `tenantId` 与 `principalId` 均必须与会话创建者一致 | 严格个人私有会话隔离（例如个人工作台与隐私对话）。 |
| `UNRESTRICTED` | 跳过租户与主体匹配校验 | 仅限单租户嵌入式工具或内部数据迁移使用。 |

### 防枚举安全设计与租户安全检索

- **抗侧信道错误消息**：越权访问或越权列举会话时抛出 `SessionAccessDeniedException`，其异常信息仅记录 `"Access denied to session '<id>' under policy <policy>"`，**有意隐藏目标会话真实归属的 `tenantId` 与 `principalId`**，防止攻击者探测跨租户数据。
- **强制作用域查询**：调用 `AgentRuntime.listSessions(principal, query)` 时，运行时会根据当前 `SessionAccessPolicy` 自动校验并覆写 `SessionQuery` 的 `tenantId` / `principalId` 过滤条件；若调用方显式请求其他租户的数据，立即抛出 `SessionAccessDeniedException`。

---

### 多租户 BYOK 动态运行时与 `RunOptions`

在多租户 BYOK 架构中，构建共享 `AgentRuntime` 时允许不设置默认 `llmClient` 与 `model`，并在每次运行时通过 `RunOptions` 按请求注入模型、客户端、权限策略、系统提示词、滑窗轮数、预算与工具属性：

```java
AgentRuntime sharedRuntime = AgentRuntime.builder()
        .sessionStore(store)
        .toolsFrom(orderTools)
        .permissionPolicy(PermissionPolicy.failClosed().build())
        .build();

AgentSession session = sharedRuntime.openSession(threadId, Principal.of(userId, tenantId));

RunOptions tenantRun = RunOptions.builder()
        .llmClient(tenantLlmClient)
        .model(tenantModel)
        .permissionPolicy(tenantPolicy) // 单次运行独立策略代次，隔离 APPROVE_SESSION 缓存
        .systemPrompt("租户规则：" + tenantRules)
        .maxRecentTurns(12)
        .toolAttribute("region", "cn-east-1")
        .build();

RunResult res = session.prompt("汇总近期订单", tenantRun, event -> { ... });
```

关键安全不变量：
- 若 `prompt(...)` 或 `compactNow()` 时有效 `llmClient` 或 `model` 为 `null`，在写入任何 `SessionHeader` / `SessionEntry` **之前**立即抛出 `IllegalStateException`。
- `RunOptions` 单次覆盖绝不修改会话持久化绑定，也不写入 `ModelChangeEntry`。
- 每次传入非空 `RunOptions.permissionPolicy()` 都会分配单调递增的策略代次，确保 `APPROVE_SESSION` 授权绝不跨策略泄漏。
- `RunOptions.toolAttributes()` 会合并注入 `ToolContext.attributes()`（可通过 `context.attribute("region", String.class)` 读取），但绝不允许覆盖内部 `"projectedState"`。

---

## HTTP 入口鉴权 SPI

OpenHusky 在容器无关层与 Spring MVC 层分别提供了默认拒绝的身份解析 SPI：

| 层级 | SPI 接口 | 失败映射行为 |
|---|---|---|
| JDK 内置 `HttpServer`（`openhusky-agui` / `openhusky-a2a`） | `AgUiHttpPrincipalResolver` / `A2aHttpPrincipalResolver` | 返回 `null` 或抛出 `unauthorized(...)` 返回 HTTP `401`；抛出 `forbidden(...)` 返回 HTTP `403`。 |
| Spring Boot MVC（`openhusky-spring-boot-starter`） | `SpringAgUiPrincipalResolver` / `SpringA2aPrincipalResolver` | 默认未注册对应 Bean 时，Starter **自动拒绝激活 MVC 控制器**（除非显式设置 `allow-anonymous=true`）；鉴权失败在开启 SSE 流之前直接返回 JSON 错误响应 `401` / `403`。 |

此外，`AgUiRunner` 会针对 `/run`、`/steer`、`/abort` 以及 `/approve` 全部控制端点执行 `SessionAccessPolicy` 归属校验：仅持有同一租户（或同一主体）凭证的调用方才能向运行中的 `threadId` 注入纠偏指令或提交 `approvalId` 审批决策，彻底阻断审批伪造与跨租户会话劫持。

```java
AgUiHttpPrincipalResolver resolver = exchange -> {
    String auth = exchange.getRequestHeaders().getFirst("Authorization");
    if (auth == null || !auth.startsWith("Bearer ")) {
        throw AgUiAuthException.unauthorized("缺少 Bearer Token");
    }
    JwtClaims claims = jwtVerifier.verify(auth.substring(7).trim());
    if (!tenantRegistry.isActive(claims.tenantId())) {
        throw AgUiAuthException.forbidden("租户不存在或已停用");
    }
    return Principal.of(claims.subject(), claims.tenantId());
};
```

---

## 生产安全检查清单

1. **显式配置工具权限白名单**：生产环境严禁使用 `PermissionPolicy.allowAll()`，保持 `PermissionPolicy.failClosed()` 并逐项声明 `allow` 与 `requireApproval`。
2. **确保 `Principal` 来源于可信服务端凭证**：仅从经过签名校验的 JWT、OAuth2 Token 或 Spring Security `Authentication` 提取 `Principal.of(userId, tenantId)`，切勿直接信任未验证的客户端自定义头。
3. **在业务 `@Tool` 中注入 `Principal`**：对于访问数据库或下游微服务的工具方法，在方法签名中注入 `Principal` 作为数据权限过滤的最终防线。
4. **保持默认 `SessionAccessPolicy`**：多租户服务保持 `TENANT_ISOLATED` 或升级至 `PRINCIPAL_ISOLATED`，并统一使用 `AgentRuntime.listSessions(principal, query)` 而非绕过运行时直接检索 `SessionStore`。
5. **在容器/OS/远端隔离层启用沙箱**：若 Agent 需要访问文件或执行命令，优先选用 `LocalOsSandbox`（默认 `FallbackPolicy.FAIL_CLOSED`）、`DockerSandbox`（默认 `--network none`、`--cap-drop ALL`、`no-new-privileges`）或 L4 远端沙箱（凭证不进入 `SandboxHandle`）。
6. **配置预算、脱敏与超时护栏**：务必设置 `maxStepsPerTurn`、`maxTotalTokensPerRun`、`maxRunDuration`、`toolTimeout` 与 `approvalTimeout`；保持 `openhusky-otel` 默认 `ContentCaptureMode.NO_CONTENT` 以及 `openhusky-eval` 默认 `DefaultSensitiveKeyRedactor` 敏感脱敏。
