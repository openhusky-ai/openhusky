# End-to-End Demo: Durable Order Refund Service

`DurableOrderRefundDemoServer` (`openhusky-examples/src/main/java/dev/openhusky/examples/durable/DurableOrderRefundDemoServer.java`) is a runnable, zero-framework JDK 17+ HTTP/SSE service demonstrating OpenHusky's durable turn runtime end to end. It runs 100% offline with a deterministic scripted LLM by default, or switches automatically to a live LiteLLM / OpenAI-compatible gateway when `LITELLM_BASE_URL` and `LITELLM_API_KEY` are set.

## Architecture & Configured Tools

```text
HTTP Client (X-User / X-Tenant)
  │
  ├─► POST /agui/turns            (202 TurnView or Accept: text/event-stream SSE)
  ├─► GET  /agui/turns/{turnId}   (Sanitized TurnView, TENANT_ISOLATED)
  ├─► GET  /agui/turns/{turnId}/events  (Resumable SSE with Last-Event-ID)
  ├─► POST /demo/approvals        (HITL approve / reject)
  └─► POST /demo/reconcile        (Ops reconciliation, requires X-User: ops-admin)
           │
           ▼
   AgUiJdkHttpHandler + AgUiRunner + DurableAgUiStreamBridge
           │
           ▼
   DurableTurnRuntime (ApprovalMode.SUSPEND · TENANT_ISOLATED)
     ├─ lookup_order   (readOnly = true,  PermissionPolicy: allow)
     ├─ charge_card    (readOnly = false, PermissionPolicy: allow, SUSPEND_FOR_RECONCILIATION)
     └─ refund_order   (readOnly = false, PermissionPolicy: requireApproval)
```

| Tool | `readOnly` | Permission | Recovery Policy | Behavior in Demo |
| --- | --- | --- | --- | --- |
| `lookup_order` | `true` | `allow` | `AUTO_RETRY` | Returns `{"order_id":"ORD-555","amount_usd":180,"status":"PAID"}`. |
| `charge_card` | `false` | `allow` | `SUSPEND_FOR_RECONCILIATION` | Throws `DurableInfrastructureException` when `armNextChargeCrash()` is armed; otherwise returns receipt `RCP-DEMO-DIRECT`. |
| `refund_order` | `false` | `requireApproval` | `SUSPEND_FOR_RECONCILIATION` | Parks turn in `SUSPENDED_WAITING_APPROVAL`; emits `StatePatchEntry` (`billing.lastRefundRef = "RF-DEMO-2026"`) on approval. |

## Running the Demo Server

Run the demo offline from the repository root (`DEMO_PORT` defaults to `18090`):

```bash
./mvnw -B -ntp -pl openhusky-examples exec:java \
  -Dexec.mainClass="dev.openhusky.examples.durable.DurableOrderRefundDemoServer"
```

Or verify all scenarios automatically via the integration test:

```bash
./mvnw -B -ntp -pl openhusky-examples -Dtest=DurableOrderRefundDemoServerTest test
```

## Scenario 1: Idempotent Submit, Live AG-UI SSE & `Last-Event-ID` Resume

Submit a lookup turn with `Accept: text/event-stream` and an `idempotencyKey`, then replay or reconnect using `Last-Event-ID`:

```bash
# 1. Submit and stream live AG-UI SSE events
curl -N -X POST http://127.0.0.1:18090/agui/turns \
  -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" \
  -H "X-User: alice" \
  -H "X-Tenant: acme" \
  -d '{"sessionId":"demo-s1","prompt":"Lookup ORD-555","idempotencyKey":"demo-k1"}'

# 2. Re-submit the exact same idempotencyKey -> returns 202 with the identical turnId (lookupCalls stays 1)
TURN_ID=$(curl -s -X POST http://127.0.0.1:18090/agui/turns \
  -H "Content-Type: application/json" \
  -H "X-User: alice" \
  -H "X-Tenant: acme" \
  -d '{"sessionId":"demo-s1","prompt":"Lookup ORD-555","idempotencyKey":"demo-k1"}' \
  | jq -r .turnId)

# 3. Reconnect after event #2 via Last-Event-ID
curl -N http://127.0.0.1:18090/agui/turns/${TURN_ID}/events \
  -H "Last-Event-ID: 2" \
  -H "X-User: alice" \
  -H "X-Tenant: acme"
```

Check `GET /demo/stats`: `lookupCalls` remains `1`.

## Scenario 2: Mid-`charge_card` Crash → `SUSPENDED_UNKNOWN_EFFECT` → Reconcile (Zero Double Charge)

In `DurableOrderRefundDemoServerTest`, `demo.armNextChargeCrash()` simulates a mid-flight failure inside `charge_card` after the write-ahead `DISPATCHED` row has persisted:

1. Submit `"Charge ORD-777"` on session `demo-s3`:
   ```bash
   CHARGE_TURN=$(curl -s -X POST http://127.0.0.1:18090/agui/turns \
     -H "Content-Type: application/json" \
     -H "X-User: alice" -H "X-Tenant: acme" \
     -d '{"sessionId":"demo-s3","prompt":"Charge ORD-777"}' | jq -r .turnId)
   ```
2. `charge_card` increments `chargeCalls` to `1` and throws `DurableInfrastructureException`. Because `charge_card` is non-`readOnly` (`SUSPEND_FOR_RECONCILIATION`), the turn enters `SUSPENDED_UNKNOWN_EFFECT` **without** re-invoking `charge_card` or letting the LLM retry.
3. Non-operator reconciliation fails closed with `403 Forbidden`:
   ```bash
   curl -i -X POST http://127.0.0.1:18090/demo/reconcile \
     -H "Content-Type: application/json" \
     -H "X-User: alice" -H "X-Tenant: acme" \
     -d "{\"turnId\":\"${CHARGE_TURN}\",\"receipt\":\"RCP-VERIFIED\"}"
   # HTTP/1.1 403 Forbidden
   ```
4. Authorized operator (`X-User: ops-admin`) supplies the ledger-verified receipt:
   ```bash
   curl -s -X POST http://127.0.0.1:18090/demo/reconcile \
     -H "Content-Type: application/json" \
     -H "X-User: ops-admin" -H "X-Tenant: acme" \
     -d "{\"turnId\":\"${CHARGE_TURN}\",\"receipt\":\"RCP-VERIFIED\"}"
   # {"turnId":"...","toolName":"charge_card","turnResumed":true}
   ```
5. `GET /agui/turns/${CHARGE_TURN}` completes with `status: "COMPLETED"` and `finalOutputText` containing `"RCP-VERIFIED"`. Checking `/demo/stats` confirms `chargeCalls == 1` (**zero double charge**).

## Scenario 3: Multi-Pod Suspended HITL Refund Approval

1. Submit a refund request on session `demo-s2`:
   ```bash
   REFUND_TURN=$(curl -s -X POST http://127.0.0.1:18090/agui/turns \
     -H "Content-Type: application/json" \
     -H "X-User: alice" -H "X-Tenant: acme" \
     -d '{"sessionId":"demo-s2","prompt":"Please refund ORD-555"}' | jq -r .turnId)
   ```
2. Poll `GET /agui/turns/${REFUND_TURN}`: status is `SUSPENDED_WAITING_APPROVAL` with `activeApprovalId`, and `refundCalls == 0`.
3. Approve via `/demo/approvals` (or `/agui/approve` in production clusters):
   ```bash
   APPROVAL_ID=$(curl -s http://127.0.0.1:18090/agui/turns/${REFUND_TURN} \
     -H "X-User: alice" -H "X-Tenant: acme" | jq -r .activeApprovalId)

   curl -s -X POST http://127.0.0.1:18090/demo/approvals \
     -H "Content-Type: application/json" \
     -H "X-User: alice" -H "X-Tenant: acme" \
     -d "{\"turnId\":\"${REFUND_TURN}\",\"approvalId\":\"${APPROVAL_ID}\",\"approved\":true}"
   ```
4. The turn resumes cleanly, executes `refund_order` once (`refundCalls == 1`), commits `billing.lastRefundRef = "RF-DEMO-2026"`, and finishes `COMPLETED`.

## Scenario 4: Strict Per-Session FIFO & Multi-Tenant `403` Isolation

- **Strict FIFO**: Submitting a second turn on `demo-s2` while the first turn is `SUSPENDED_WAITING_APPROVAL` places it in `QUEUED` with `seqNo = 2`. It remains parked behind `active_turn_id` until the first turn is approved and reaches `COMPLETED` (or cancelled).
- **Multi-tenant `403` isolation**: Because the server configures `SessionAccessPolicy.TENANT_ISOLATED`, any request from another tenant is rejected before deduplication or execution:
  ```bash
  curl -i http://127.0.0.1:18090/agui/turns/${TURN_ID} \
    -H "X-User: mallory" \
    -H "X-Tenant: other-tenant"
  # HTTP/1.1 403 Forbidden
  ```

## Next Steps

- [Durable Quickstart](/durable/quickstart) — Adapt this server pattern to PostgreSQL or MySQL with `JdbcCluster`.
- [Crash Recovery Matrix](/durable/recovery) — Review all failure windows W0–W5 covered by the demo.
- [Multi-Pod Deployment & SPI](/durable/deployment) — Prepare your Kubernetes deployment for production traffic.
