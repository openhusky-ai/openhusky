# Examples & Coding Harness

OpenHusky `0.7.2` ships runnable end-to-end applications inside the repository so you can verify real architectures locally — **100% offline with zero API keys** or connected to your preferred live LLM gateway:

1. **`openhusky-examples`** — Seven self-contained reference applications covering **Durable Execution & Unknown-Effect Reconciliation (`DurableOrderRefundDemoServer`)**, Enterprise Operations (Guardrails, Quotas, Artifacts, Memory, RAG Citations, Plans), Multi-Agent Handoffs & Flows, DevUI + Eval CI Regression Loops, Bidirectional MCP Client/Server, E-Commerce Shopping Copilot, and the Unified Interactive Showcase Web App (`OpenHuskyShowcaseApp`).
2. **`openhusky-harness`** — A standalone, pure-JDK Coding Agent Harness workbench combining `openhusky-core`, `openhusky-session-sqlite`, `openhusky-agui`, `openhusky-mcp`, `openhusky-skills`, and `openhusky-sandbox` with a workspace explorer, terminal execution, and live AG-UI streaming UI.

## Highlight: Durable Order & Refund Demo (`DurableOrderRefundDemoServer`)

Located at `openhusky-examples/src/main/java/dev/openhusky/examples/durable/DurableOrderRefundDemoServer.java`, this pure-JDK HTTP/SSE service demonstrates RFC-028/029 Durable Execution end to end—offline with a deterministic scripted LLM by default, or live when `LITELLM_BASE_URL` and `LITELLM_API_KEY` are set:

- **Idempotent AG-UI turn endpoints**: `POST /agui/turns` (JSON `202` or live `text/event-stream`), `GET /agui/turns/{turnId}` (`TurnView` with tenant isolation), and `GET /agui/runs/{turnId}/stream` (resumable SSE via `DurableAgUiStreamBridge` + `Last-Event-ID`).
- **Suspended HITL refund approval**: `refund_order` parks in `SUSPENDED_WAITING_APPROVAL` and resumes via `POST /demo/approvals` without losing turn state or holding worker threads.
- **Crash-safe `charge_card` reconciliation**: Simulates a mid-payment `DurableInfrastructureException`, parks fail-closed in `SUSPENDED_UNKNOWN_EFFECT`, and resolves cleanly through `POST /demo/reconcile` (requires `X-User: ops-admin` under `TurnReconciliationPolicy`).

See the interactive walkthrough in [Durable End-to-End Demo](/durable/demo), and head to the manual chapter for launch commands across all seven examples and `openhusky-harness`:

- **[Examples & Coding Harness Manual](/manual/examples-and-harness)** — Complete guide to running all reference apps and `openhusky-harness`.

## Next Steps

- [Durable End-to-End Demo](/durable/demo) — Run `DurableOrderRefundDemoServer` and walk through HITL approval & unknown-effect reconciliation step by step.
- [Getting Started](/guide/getting-started) — Build your own streaming & durable agent in 5 minutes.
- [Production Recipes](/manual/recipes) — Copy-paste production patterns for Enterprise SaaS, Cross-Pod Handoffs, Flows, CI Eval Gates, and MCP Servers.
