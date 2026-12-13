# 安全护栏、权限与配额

OpenHusky `0.7.2` 将**纵深防御、默认拒绝（Fail-Closed）**的安全栈直接内建在运行时内核。身份透传、会话隔离、工具权限、人工审批、持久运维对账 RBAC、实时流式护栏以及跨 Run 租户配额全部作为第一公民不变量存在。

## 1. 身份透传与会话隔离：`Principal` & `TENANT_ISOLATED`

OpenHusky 不依赖易在虚拟线程与异步回调中泄漏的 `ThreadLocal`，而是通过不可变 `Principal`（`id`、`tenantId`、`roles`、`attributes`）贯穿会话、工具、MCP、知识检索、产物与记忆全链路。`AgentRuntime` 默认启用 **`SessionAccessPolicy.TENANT_ISOLATED`**：

| 策略 | 规则说明 |
| --- | --- |
| `TENANT_ISOLATED`（默认） | 调用方必须同时匹配 `tenantId` **与**会话所有者 `principalId`；越权抛出 `SessionAccessDeniedException`。 |
| `PRINCIPAL_ISOLATED` | 严格匹配 `principalId`，不区分租户分组。 |
| `SHARED_TENANT` | 同租户内任意主体均可访问会话（适合团队共享客服台）。 |
| `OPEN` | 关闭归属校验（仅限本地开发或单用户 CLI）。 |

## 2. Fail-Closed 工具权限：`PermissionPolicy`

`AgentRuntime` 默认采用 `PermissionPolicy.failClosed()`——未显式匹配 `allow(...)` 或 `requireApproval(...)` 的工具一律 **DENY**：

- **严格优先级**：`DENY > REQUIRE_APPROVAL > ALLOW`。
- **单调收紧合并**：使用 `PermissionPolicy.strictest(base, override)` 合并全局安全底线、Profile 策略与单次 `RunOptions` 覆盖策略，确保请求级配置**永远无法越权提权**。

```java
PermissionPolicy platformBaseline = PermissionPolicy.failClosed()
        .allowReadOnlyTools()
        .allow("search_*", "lookup_order")
        .requireApproval("issue_refund", "delete_*")
        .deny("drop_database")
        .build();

PermissionPolicy effective = PermissionPolicy.strictest(platformBaseline, tenantOverridePolicy);
```

## 3. HITL 人工审批：`BLOCKING` vs. `SUSPEND` 与参数改写

当工具权限判定为 `REQUIRE_APPROVAL` 时，支持两种执行模式（`ApprovalMode`）：

| 模式 | 工作机制 | 适用场景 |
| --- | --- | --- |
| `ApprovalMode.BLOCKING` | 暂停当前虚拟线程等待 `ApprovalDecision.Handler`（或 `AgUiApprovalBroker`）回调。 | 本地 CLI、单机应用、30 秒内完成确认的交互式审批。 |
| `ApprovalMode.SUSPEND` | 持久化 `PendingApprovalEntry`（持久模式下同时落库 `openhusky_approvals`），立即释放线程与租约并返回 `SUSPENDED_WAITING_APPROVAL`。 | 无状态多 Pod K8s 集群、耗时数分钟甚至数天的审批流程。 |

### 参数改写与会话级授权

审批人可在批准前审查并**安全改写工具参数**（如将 `$150` 退款上限调整为 `$50`）：

```java
ApprovalDecision edited = ApprovalDecision.approveOnceWithModifiedArgs(
        Map.of("orderId", "ORD-901", "refundUsd", 50.00)
);

// 也可选择会话级授权或附带原因拒绝：
// ApprovalDecision.approveForSession()
// ApprovalDecision.reject("超出客服一线退款额度")

RunResult resumed = session.resumeApproval(approvalId, edited);
// 在持久模式下使用：durableRuntime.resumeApproval(approver, turnId, approvalId, edited);
```

## 4. 运维副作用对账 RBAC：`TurnReconciliationPolicy`

在持久模式（`DurableTurnRuntime`）下，若工作节点在执行非 `readOnly` 写工具期间崩溃（默认 `ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION`），轮次会失败关闭并停留在 `SUSPENDED_UNKNOWN_EFFECT`，彻底阻断重复扣款或重复写入。

列举与核销这些不确定副作用的权限由独立的 **`TurnReconciliationPolicy`** 控制（与 `SessionAccessPolicy` 分离，默认 **`TurnReconciliationPolicy.denyAll()`**）：

```java
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnReconciliationPolicy;

DurableTurnRuntime durable = DurableTurnRuntime.builder(agentRuntime)
        .reconciliationPolicy((operator, turn, unknownEffect, resolution) ->
                operator.roles().contains("OPS_RECONCILER")
                        && operator.tenantId().equals(turn.tenantId()))
        .build();
```

授权运维人员先调用 `durable.listUnknownEffects(opsPrincipal, turnId)`，依据 `unknownEffect.durableIdempotencyKey()`（`ohv1:...`）核查外部支付/业务账本，再通过 `reconcileUnknownEffect(...)` 提交四种标准核销动作之一（`supplyResult`、`allowRetry`、`failToModel` 或 `cancelTurn`），并自动写入不可变审计条目 `ReconciliationAuditEntry`。完整流程请参见 [人工审批与副作用对账](/zh/durable/interactions)。

## 5. 内核级安全护栏：输入与流式输出

OpenHusky `0.7.2` 在内核直接提供不依赖外部网关的输入与流式输出护栏，触发时发出 `AgentEvent.GuardrailTriggered`（AG-UI 映射为 `openhusky:guardrail_triggered`）并计入 OTel 指标：

### `InputGuardrail`（`BLOCKING` 与 `PARALLEL_TRIPWIRE`）

- **`ExecutionMode.BLOCKING`（默认）**：在写入会话日志与调用 LLM 前同步运行，支持 `Allow`、`Modify`（如先做 PII 脱敏再入库）与 `Block`（返回 `RunTerminationReason.GUARDRAIL_BLOCKED`）。
- **`ExecutionMode.PARALLEL_TRIPWIRE`**：在虚拟线程上与主 LLM 请求**并行执行**，避免增加首字延迟（TTFT）；配合默认输出缓冲（`bufferOutputUntilParallelGuardrailsPass(true)`），一旦触发 Tripwire 立即中止主请求。*（注：`DurableTurnHost` 为保障落盘一致性，同步评估所有输入护栏后再持久化 `INITIAL_USER`。）*

### `OutputStreamGuardrail`（实时滑窗脱敏 / 熔断）

实时评估流式 `TextDelta`（及可选 `ThinkingDelta`）分片，支持 `ChunkAction`（`Emit`、`Hold`、`Block`）与 `FinalAction`（`Pass`、`Rewrite`、`Block`）：

- **`RegexPiiGuardrail`**（同时实现输入与流式输出护栏）：检测并脱敏邮箱、手机号、校验位验证的身份证号、Luhn 校验银行卡号、SSN 与自定义正则——通过暂存窗口跨 SSE 分片边界准确识别。
- **`KeywordBlocklistGuardrail`**（同时实现输入与流式输出护栏）：基于 Aho-Corasick 自动机跨分片掩码或阻断敏感关键词/密钥。
- **`SlidingWindowBatchOutputGuardrail`**：按重叠滑窗异步对接外部审核模型（`ModerationEvaluator`）。

```java
RegexPiiGuardrail pii = RegexPiiGuardrail.builder()
        .mode(RegexPiiGuardrail.Mode.REDACT)
        .build();

KeywordBlocklistGuardrail secrets = KeywordBlocklistGuardrail.builder()
        .keywords("INTERNAL_SECRET_99", "PROD_MASTER_KEY")
        .mode(KeywordBlocklistGuardrail.Mode.MASK)
        .maskText("[REDACTED]")
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .inputGuardrail(pii)
        .outputStreamGuardrail(secrets)
        .build();
```

## 6. 跨 Run 租户配额：`QuotaPolicy` → HTTP `429`

`QuotaPolicy`（内置 `InMemoryTenantQuotaPolicy`，并可按 SPI 扩展 Redis/JDBC 实现）统一约束跨普通 Run、后台子代理与定时唤醒的并发数、RPM、TPM 与日美元预算：

```java
InMemoryTenantQuotaPolicy quota = InMemoryTenantQuotaPolicy.builder()
        .maxConcurrentRuns(4)
        .maxConcurrentSubagentRuns(2)
        .requestsPerMinute(60)
        .tokensPerMinute(100_000)
        .maxDailyCostUsd(25.0)
        .build();
```

租户超限时抛出 `QuotaExceededException(quotaType, reason, retryAfter)`：
- 运行时发出 `AgentEvent.QuotaExceeded` 并以 `RunTerminationReason.QUOTA_EXCEEDED` 终止；
- AG-UI HTTP / Spring MVC 端点自动返回 **HTTP `429 Too Many Requests`** 与标准 `Retry-After` 响应头；
- OTel 递增 `openhusky.quota.exceeded.count{openhusky.quota.type=...}`。

## 7. 全链路 Fail-Closed 边界总览

- **产物（`ArtifactScope`）**：严格校验 `(tenantId, principalId, sessionId)`；`allowTenantScope` 默认为 `false`。
- **记忆（`MemoryScope`）**：按 `(tenantId, principalId, agentId, namespace)` 隔离，支持 `deleteByPrincipal(tenantId, principalId)` 一键清除。
- **知识检索（`KnowledgeToolkit`）**：强制携带 `Principal`，`allowedFilterKeys` 白名单过滤模型传入条件。
- **MCP（`StreamableHttpMcpTransport`）**：默认 `SessionMode.TENANT_SCOPED_STATEFUL` 且 `trustReadOnlyHint = false`。
- **AG-UI / A2A / DevUI**：Spring MVC 控制器未配置身份解析且未显式开启 `allow-anonymous: true` 时拒绝启动；`OpenHuskyDevUi` 默认仅绑定 `127.0.0.1` 并拒绝代理转发流量（`HTTP 403`）。

## 下一步

- [人工审批与副作用对账](/zh/durable/interactions) — 深入了解持久模式下的 `ApprovalMode.SUSPEND` 与运维核销全流程。
- [多租户 SaaS 架构实战](/zh/manual/multi-tenant-saas) — 将认证、隔离、计量与数据抹除串联为生产级多租户方案。
- [AG-UI 流式协议](/zh/integrations/ag-ui) — 了解 `Principal`、`RunOptions`、HTTP `429` 与 HITL 如何在 HTTP/SSE 上流转。
- [部署与运维手册](/zh/manual/production-handbook) — 使用 PromQL 监控护栏拦截与配额超限告警。
