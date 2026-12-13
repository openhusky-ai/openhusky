# 端到端示例：抗崩溃订单退款服务

`DurableOrderRefundDemoServer`（位于 `openhusky-examples/src/main/java/dev/openhusky/examples/durable/DurableOrderRefundDemoServer.java`）是一个可直接运行的纯 JDK 17+ HTTP/SSE 参考服务。默认使用确定性离线脚本模型 100% 离线运行；当检测到 `LITELLM_BASE_URL` 与 `LITELLM_API_KEY` 环境变量时，会自动切换至真实的 LiteLLM / OpenAI 兼容网关。

## 服务端架构与内置工具

```text
HTTP 客户端（携带 X-User / X-Tenant）
  │
  ├─► POST /agui/turns                   （返回 202 TurnView 或 Accept: text/event-stream 实时 SSE）
  ├─► GET  /agui/turns/{turnId}          （返回脱敏 TurnView，受 TENANT_ISOLATED 隔离保护）
  ├─► GET  /agui/turns/{turnId}/events   （支持 Last-Event-ID 的可续传 SSE 流）
  ├─► POST /demo/approvals               （人工批准 / 拒绝退款审批）
  └─► POST /demo/reconcile               （运维对账，要求 X-User: ops-admin）
           │
           ▼
   AgUiJdkHttpHandler + AgUiRunner + DurableAgUiStreamBridge
           │
           ▼
   DurableTurnRuntime（ApprovalMode.SUSPEND · TENANT_ISOLATED）
     ├─ lookup_order   （readOnly = true,  PermissionPolicy: allow）
     ├─ charge_card    （readOnly = false, PermissionPolicy: allow, SUSPEND_FOR_RECONCILIATION）
     └─ refund_order   （readOnly = false, PermissionPolicy: requireApproval）
```

| 工具名称 | `readOnly` | 权限策略 | 恢复策略 | 示例中的行为 |
| --- | --- | --- | --- | --- |
| `lookup_order` | `true` | `allow` | `AUTO_RETRY` | 查询订单，返回 `{"order_id":"ORD-555","amount_usd":180,"status":"PAID"}`。 |
| `charge_card` | `false` | `allow` | `SUSPEND_FOR_RECONCILIATION` | 调用 `armNextChargeCrash()` 后模拟中途抛出 `DurableInfrastructureException`；正常执行返回 `RCP-DEMO-DIRECT`。 |
| `refund_order` | `false` | `requireApproval` | `SUSPEND_FOR_RECONCILIATION` | 触发 `SUSPENDED_WAITING_APPROVAL` 挂起；审批通过后写入 `StatePatchEntry`（`billing.lastRefundRef = "RF-DEMO-2026"`）。 |

## 启动示例服务

在仓库根目录启动离线示例服务（默认端口 `DEMO_PORT=18090`）：

```bash
./mvnw -B -ntp -pl openhusky-examples exec:java \
  -Dexec.mainClass="dev.openhusky.examples.durable.DurableOrderRefundDemoServer"
```

也可以直接运行自动化集成测试验证全部核心场景：

```bash
./mvnw -B -ntp -pl openhusky-examples -Dtest=DurableOrderRefundDemoServerTest test
```

## 场景 1：幂等提交、实时 AG-UI SSE 与 `Last-Event-ID` 断点续传

使用 `Accept: text/event-stream` 与 `idempotencyKey` 发起查询轮次，并通过 `Last-Event-ID` 演练断线续传：

```bash
# 1. 提交并开启实时 AG-UI SSE 事件流
curl -N -X POST http://127.0.0.1:18090/agui/turns \
  -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" \
  -H "X-User: alice" \
  -H "X-Tenant: acme" \
  -d '{"sessionId":"demo-s1","prompt":"Lookup ORD-555","idempotencyKey":"demo-k1"}'

# 2. 使用同一 idempotencyKey 重复提交 -> 返回 202 与完全相同的 turnId（lookupCalls 仍为 1）
TURN_ID=$(curl -s -X POST http://127.0.0.1:18090/agui/turns \
  -H "Content-Type: application/json" \
  -H "X-User: alice" \
  -H "X-Tenant: acme" \
  -d '{"sessionId":"demo-s1","prompt":"Lookup ORD-555","idempotencyKey":"demo-k1"}' \
  | jq -r .turnId)

# 3. 携带 Last-Event-ID 从第 2 帧之后断点续传
curl -N http://127.0.0.1:18090/agui/turns/${TURN_ID}/events \
  -H "Last-Event-ID: 2" \
  -H "X-User: alice" \
  -H "X-Tenant: acme"
```

查询 `GET /demo/stats` 可确认 `lookupCalls` 保持为 `1`。

## 场景 2：`charge_card` 途中崩溃 → `SUSPENDED_UNKNOWN_EFFECT` → 人工对账（零重复扣款）

在 `DurableOrderRefundDemoServerTest` 中，`demo.armNextChargeCrash()` 模拟预写日志 `DISPATCHED` 落盘后、外部扣款接口途中发生崩溃：

1. 在会话 `demo-s3` 提交扣款指令 `"Charge ORD-777"`：
   ```bash
   CHARGE_TURN=$(curl -s -X POST http://127.0.0.1:18090/agui/turns \
     -H "Content-Type: application/json" \
     -H "X-User: alice" -H "X-Tenant: acme" \
     -d '{"sessionId":"demo-s3","prompt":"Charge ORD-777"}' | jq -r .turnId)
   ```
2. `charge_card` 使 `chargeCalls` 递增为 `1` 后抛出 `DurableInfrastructureException`。由于该工具为非只读操作（`SUSPEND_FOR_RECONCILIATION`），轮次直接挂起至 `SUSPENDED_UNKNOWN_EFFECT`，**绝不**自动重放或交给模型重新调用。
3. 普通用户尝试对账将被 `TurnReconciliationPolicy` 拒绝并返回 `403 Forbidden`：
   ```bash
   curl -i -X POST http://127.0.0.1:18090/demo/reconcile \
     -H "Content-Type: application/json" \
     -H "X-User: alice" -H "X-Tenant: acme" \
     -d "{\"turnId\":\"${CHARGE_TURN}\",\"receipt\":\"RCP-VERIFIED\"}"
   # HTTP/1.1 403 Forbidden
   ```
4. 授权运维人员（`X-User: ops-admin`）录入核实后的收据凭证：
   ```bash
   curl -s -X POST http://127.0.0.1:18090/demo/reconcile \
     -H "Content-Type: application/json" \
     -H "X-User: ops-admin" -H "X-Tenant: acme" \
     -d "{\"turnId\":\"${CHARGE_TURN}\",\"receipt\":\"RCP-VERIFIED\"}"
   # {"turnId":"...","toolName":"charge_card","turnResumed":true}
   ```
5. 查询 `GET /agui/turns/${CHARGE_TURN}` 可见状态变为 `COMPLETED`，最终答复包含 `"RCP-VERIFIED"`；检查 `/demo/stats` 可确认 `chargeCalls == 1`（**零重复扣款**）。

## 场景 3：跨节点挂起退款审批（HITL）

1. 在会话 `demo-s2` 提交退款请求：
   ```bash
   REFUND_TURN=$(curl -s -X POST http://127.0.0.1:18090/agui/turns \
     -H "Content-Type: application/json" \
     -H "X-User: alice" -H "X-Tenant: acme" \
     -d '{"sessionId":"demo-s2","prompt":"Please refund ORD-555"}' | jq -r .turnId)
   ```
2. 轮询 `GET /agui/turns/${REFUND_TURN}`：状态停留在 `SUSPENDED_WAITING_APPROVAL`，返回 `activeApprovalId`，此时 `refundCalls == 0`。
3. 通过 `/demo/approvals`（集群环境可直接调用 `/agui/approve`）下发批准决策：
   ```bash
   APPROVAL_ID=$(curl -s http://127.0.0.1:18090/agui/turns/${REFUND_TURN} \
     -H "X-User: alice" -H "X-Tenant: acme" | jq -r .activeApprovalId)

   curl -s -X POST http://127.0.0.1:18090/demo/approvals \
     -H "Content-Type: application/json" \
     -H "X-User: alice" -H "X-Tenant: acme" \
     -d "{\"turnId\":\"${REFUND_TURN}\",\"approvalId\":\"${APPROVAL_ID}\",\"approved\":true}"
   ```
4. 轮次恢复排队并仅执行一次 `refund_order`（`refundCalls == 1`），原子提交状态 `billing.lastRefundRef = "RF-DEMO-2026"` 后进入 `COMPLETED`。

## 场景 4：按会话严格 FIFO 排队与多租户 `403` 隔离

- **严格 FIFO**：当 `demo-s2` 的首个轮次处于 `SUSPENDED_WAITING_APPROVAL` 时，再向同一 `demo-s2` 提交第二个请求会得到 `seqNo = 2` 并保持 `QUEUED`，直到队头 `active_turn_id` 完成或取消后才会被认领。
- **多租户 `403` 隔离**：服务端配置了 `SessionAccessPolicy.TENANT_ISOLATED`，任何跨租户查询或操作均会在准入或读取阶段被直接拦截：
  ```bash
  curl -i http://127.0.0.1:18090/agui/turns/${TURN_ID} \
    -H "X-User: mallory" \
    -H "X-Tenant: other-tenant"
  # HTTP/1.1 403 Forbidden
  ```

## 下一步

- [快速上手](/zh/durable/quickstart) — 将同款模式接入基于 `JdbcCluster` 的 PostgreSQL 或 MySQL 集群。
- [崩溃恢复矩阵](/zh/durable/recovery) — 完整对照本示例演示的 W0–W5 恢复保障。
- [多节点部署与 SPI](/zh/durable/deployment) — 了解生产级 Kubernetes 集群配置与数据库迁移指南。
