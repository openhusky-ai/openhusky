# 人工审批与副作用对账

持久执行场景下，Agent 经常会触发退款、扣款、工单变更等高敏感外部写操作。OpenHusky 通过两道正交防线守护副作用安全：派发前的**零密钥跨 Pod 挂起审批（HITL）**，以及执行中途崩溃后的**默认失败关闭不确定副作用对账（Unknown-Effect Reconciliation）**。

## 零密钥跨 Pod 挂起审批（`ApprovalMode.SUSPEND`）

启用 `ApprovalMode.SUSPEND` 后，等待人工审批数小时甚至数天均**不占用任何 Worker 线程、不持有 JVM 内存上下文，也不锁定会话租约**：

```text
Pod A（Worker）                        共享数据库                         Pod B（审批接入节点）
  │                                       │                                       │
  ├─ 写工具触发审批                        │                                       │
  ├─ 追加 PendingApprovalEntry            │                                       │
  ├─ TurnStore.suspend(                   │                                       │
  │   SUSPENDED_WAITING_APPROVAL) ───────►│                                       │
  │  （立即释放租约，fencing_token + 1，   │                                       │
  │    保留队头 active_turn_id）           │                                       │
  └─ 释放虚拟线程                          │   POST /approve 或 resumeApproval()   │
                                          │◄──────────────────────────────────────┤
                                          │  单事务原子提交：                       │
                                          │   1. 校验 SessionAccessPolicy         │
                                          │   2. 写入 openhusky_approvals         │
                                          │   3. 状态转 QUEUED                    │
                                          │      （APPROVAL_DECISION_READY）       │
Pod C（任意健康 Worker）                   │                                       │
  ├─ claimNextRunnable() ────────────────►│                                       │
  ├─ RunOptionsResolver 动态水合          │                                       │
  │  租户 BYOK 客户端与动态工具            │                                       │
  ├─ 派发前先核查 ToolExecutionJournal     │                                       │
  └─ 执行工具并继续剩余批次                ▼                                       ▼
```

### 从任意 Pod 恢复审批

通过 `DurableTurnRuntime.resumeApproval(Principal, turnId, approvalId, ApprovalDecision)`（或 HTTP `POST /agui/approve`）提交审批结论：

```java
// 1. 单次批准（按原始参数执行）
durableRuntime.resumeApproval(approver, turnId, approvalId, ApprovalDecision.approveOnce());

// 2. 单次批准并修改参数（例如人工下调退款金额）
durableRuntime.resumeApproval(
        approver, turnId, approvalId,
        ApprovalDecision.approveOnceWithModifiedArgs("{\"order_id\":\"ORD-555\",\"amount_usd\":50}"));

// 3. 本会话内免批授权（写入 ApprovalGrantEntry）
durableRuntime.resumeApproval(approver, turnId, approvalId, ApprovalDecision.approveForSession());

// 4. 拒绝执行并将原因反馈给大模型
durableRuntime.resumeApproval(approver, turnId, approvalId,
        ApprovalDecision.reject("已超过 7 天退款期，请改用代金券补偿方案。"));
```

### 统一审批表 `openhusky_approvals` 与防重入保护

- **单表原子落盘**：`ApprovalStore`（`JdbcApprovalStore` → `openhusky_approvals`）将 `decision_kind`（`APPROVED`、`REJECTED`、`CANCELLED`）、`grant_scope`（`ONCE`、`SESSION`）、`modified_arguments_json`、`actor_principal_id` 与 `policy_fingerprint` 和轮次状态切换（`SUSPENDED_WAITING_APPROVAL → QUEUED / APPROVAL_DECISION_READY`）在同一事务内提交。
- **幂等与冲突拦截**：重复提交相同决策幂等返回已有 `TurnRecord`；提交冲突决策或对已 `CANCELLED` 的轮次执行审批将抛出 `DurableSessionConflictException`（HTTP `409`）。
- **零密钥水合**：持久层绝不保存任何 `LlmClient` 凭证或访问令牌；任意接管恢复的 Pod 均通过 `RunOptionsResolver` 实时加载租户密钥与策略。
- **`APPROVAL_DECISION_READY` 崩溃保护**：恢复执行被批准的工具前，`DurableTurnHost` 会先查询 `ToolExecutionJournal` 中的 `ToolInvocationId`：
  - 若前一个 Worker 在批准工具**派发后**崩溃（状态已处于 `DISPATCHED` 或 `UNKNOWN`），OpenHusky 会遵循 `recoveryPolicySnapshot`——将 `SUSPEND_FOR_RECONCILIATION` 工具直接转入 `SUSPENDED_UNKNOWN_EFFECT`，**绝不会**盲目重发已批准的外部写操作。

## 不确定副作用默认失败关闭（`SUSPENDED_UNKNOWN_EFFECT`）

如果 Worker 在调用 `charge_card` 等外部写工具途中遭遇 `kill -9` 或网络超时，**系统无法确认远端网关是否已实际扣款**。此时若自动重放工具，或把异常抛给模型让它重新生成新 `toolCallId` 再次调用，都会引发重复扣款事故。

OpenHusky 通过三层防线彻底杜绝此类风险：

### 1. 步级唯一 69 字符 `ToolContext.idempotencyKey()`

模型开始流式输出前，OpenHusky 会预分配 `assistantMessageEntryId`。每个 `ToolContext` 通过 `ToolInvocationId.computeIdempotencyKey(...)` 生成受限 69 字符规范化幂等键：

```text
"ohv1:" + lowerHex(SHA-256(utf8(sessionId + "\0" + logicalRunId + "\0" + assistantMessageEntryId + "\0" + toolCallId)))
```

在 Durable 模式下，`logicalRunId == turnId`，且 `assistantMessageEntryId` 在所有崩溃恢复尝试中保持不变。即使大模型在不同步骤中多次生成相同的 `call_0`，每次调用也都会获得唯一且稳定的幂等键，供下游支付或订单系统直接校验。

### 2. 预写日志与 `ToolRecoveryPolicy`

通过 `AgentTool.recoveryPolicy()` 或 `@Tool(recoveryPolicy = ...)` 声明工具在崩溃或超时后的恢复策略：

| `ToolRecoveryPolicy` | 默认适用范围 | 是否预写 `DISPATCHED` 行 | 执行途中崩溃 / 超时行为 |
| --- | --- | --- | --- |
| `AUTO_RETRY` | 可信 `readOnly() == true` 工具 | 跳过预写（完成后仍记忆化结果） | 恢复时使用同一 `ToolInvocationId` 自动重跑。 |
| `SUSPEND_FOR_RECONCILIATION` | **所有非 `readOnly` 工具（默认 Fail-Closed）** | **是**，在 `ToolInvocationRunner` 最内层拦截器落盘（位于参数变换与最终权限校验之后） | 将日志行标记为 `UNKNOWN`，轮次挂起为 `SUSPENDED_UNKNOWN_EFFECT`（保留 `active_turn_id` 并释放租约）。 |
| `FAIL_TO_MODEL` | 显式声明的低风险写操作 | **是** | 标记日志行为 `UNKNOWN`，并向模型注入结构化错误 `ToolResult` 由模型决策补救。 |

```java
@Tool(
    name = "send_notification_email",
    description = "发送非关键通知邮件。",
    readOnly = false,
    recoveryPolicy = { ToolRecoveryPolicy.FAIL_TO_MODEL } // 显式放宽；未指定时默认 SUSPEND_FOR_RECONCILIATION
)
public ToolResult sendNotification(ToolContext ctx, @ToolParam(name = "to") String to) {
    // ...
    return ToolResult.ok("sent");
}
```

::: tip `DurableInfrastructureException` 透明逃逸通道
当工具内部抛出 `DurableInfrastructureException`（例如外部网关超时且结果未明）时，OpenHusky 允许该异常穿透 `ToolInvocationRunner`、`ToolBatchExecutor` 与 `ApprovalCheckpointRecovery`，不会被包装成普通 `ToolResult.error(...)`，从而准确触发 `ToolRecoveryPolicy` 或瞬态退避机制。
:::

## 特权管理员对账流程

不确定副作用的核查与裁决受 **`TurnReconciliationPolicy`** 独立鉴权保护——它与租户级 `SessionAccessPolicy` 分离，且默认配置为 **`TurnReconciliationPolicy.denyAll()`**（Fail-Closed）。

```java
// 在 DurableTurnRuntime 中配置特权对账授权策略
DurableTurnRuntime durable = DurableTurnRuntime.builder(agentRuntime)
        .reconciliationPolicy((operator, turn, unknownEffect, resolution) ->
                "ops-admin".equals(operator.id()))
        .build();
```

### 四种对账裁决动作（`ReconciliationResolutionType`）

运维人员可先调用 `durable.listUnknownEffects(operator, turnId)` 获取阻塞列表，依据 `unknownEffect.durableIdempotencyKey()` 在外部账本核实实际状态，再提交以下四种 `ReconciliationResolution` 之一：

| `ReconciliationResolutionType` | 工厂方法 | 日志状态流转 | 轮次流转效果 |
| --- | --- | --- | --- |
| `SUPPLY_RESULT` | `ReconciliationResolution.supplyResult(JournalResultPayload, auditReason)` | `UNKNOWN → RECONCILED` | 注入人工核实的外部结果（若包含 `stateDelta`，将在下一 Worker 持有租约时原子落盘 `StatePatchEntry`）。 |
| `ALLOW_RETRY` | `ReconciliationResolution.allowRetry(auditReason)` | `UNKNOWN → RETRY_APPROVED` | 授权 Worker 通过 CAS `RETRY_APPROVED → DISPATCHED`（校验 `toolName` 与 `effectiveArgsDigest`）安全重跑一次。 |
| `FAIL_TO_MODEL` | `ReconciliationResolution.failToModel(failureMessage, auditReason)` | `UNKNOWN → FAILED` | 将管理员确认的失败说明作为 `ToolResult.error(...)` 交给大模型继续推理。 |
| `CANCEL_TURN` | `ReconciliationResolution.cancelTurn(auditReason)` | 保留 `UNKNOWN` 证据 | 立即将轮次转入 `QUEUED`（`CANCEL_CLEANUP_PENDING`），闭合会话历史并终结为 `CANCELLED`。 |

```java
List<UnknownEffectInfo> unknowns = durable.listUnknownEffects(opsPrincipal, turnId);
UnknownEffectInfo effect = unknowns.get(0);

// 示例：凭借 effect.durableIdempotencyKey() 在支付系统查明已扣款成功
ReconciliationOutcome outcome = durable.reconcileUnknownEffect(
        opsPrincipal,
        turnId,
        effect.invocationId(),
        ReconciliationResolution.supplyResult(
                JournalResultPayload.fromToolResult(
                        ToolResult.ok("{\"charged\":true,\"receipt\":\"RCP-9910\"}"), null),
                "已在支付对账后台确认凭证 RCP-9910"));
```

每次对账操作都会向 `openhusky_turn_reconciliation_audit` 写入不可变审计记录（`ReconciliationAuditEntry`）。若同一步骤存在多个阻塞的 `UNKNOWN` / `DISPATCHED` 调用，只有在最后一个阻塞项结清后，`outcome.turnResumed()` 才会返回 `true` 并把轮次从 `SUSPENDED_UNKNOWN_EFFECT` 推进至 `QUEUED`（`EXECUTE_TOOLS_PENDING`）。

## 下一步

- [可续传 SSE 与事件流](/zh/durable/events) — 了解如何在跨 Pod 场景下流式推送审批事件与 `Last-Event-ID` 断点恢复。
- [崩溃恢复矩阵](/zh/durable/recovery) — 查阅审批途中或写工具派发途中崩溃的精确恢复结果。
- [端到端示例](/zh/durable/demo) — 在 `DurableOrderRefundDemoServer` 上亲手演练挂起审批与 `charge_card` 对账流程。
