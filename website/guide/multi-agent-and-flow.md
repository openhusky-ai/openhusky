# Multi-Agent & Flow Orchestration

OpenHusky `0.7.1` provides **four distinct multi-agent mechanisms** — each engineered for a specific ownership, isolation, and latency pattern. Picking the right primitive prevents unnecessary token overhead and keeps session state clean.

## Decision Guide

| Pattern | Mechanism | Session Model | Best For |
| --- | --- | --- | --- |
| **Isolated Task Delegation** | `SubagentTool` (`openhusky-core`) | Separate child session (`parent` + `child`) | Deep research, background jobs, recursive delegation where the parent only needs the distilled result. |
| **Same-Session Specialist Transfer** | `AgentProfile` Handoff (`openhusky-core`) | **Single shared session** (`ProfileChangeEntry`, 0 extra DDL) | Frontline `triage` → `billing` / `technical` support where the user must never repeat themselves. |
| **Deterministic DAG / Pipeline** | `openhusky-flow` (`Flows.*`) | Sequential shared or mandatory **isolated child sessions** in `parallel` | Reproducible enterprise workflows: normalize → parallel research → risk router → draft/critique loop. |
| **Cross-Service / Cross-Org Mesh** | `openhusky-a2a` (A2A JSON-RPC + SSE) | Remote independent service & `A2aTaskStore` | Calling external agents across microservice, language, or organizational boundaries. |

## 1. Same-Session Handoffs (`AgentProfile` + `HandoffTool`)

When a frontline agent routes a conversation to a specialist, creating a new session forces the specialist to re-read summaries or forces the user to repeat context. OpenHusky's same-session handoff swaps the active `AgentProfile` (system prompt, least-privilege tools, optional model/reasoning effort, optional `PermissionPolicy`, and optional `historyFilter`) **inside the exact same session and turn**:

- **Zero extra DDL**: Transitions are recorded as `SessionEntry.ProfileChangeEntry` in the existing `SessionStore`.
- **Sticky vs. non-sticky**: `sticky(true)` (default) keeps the specialist active on subsequent user turns; `sticky(false)` returns control to `defaultProfileId` on the next turn.
- **Safe execution barriers**: `HandoffTool` (`transfer_to_<id>`) is marked `SEQUENTIAL` and enforces eager/batch barriers so in-flight tools from the previous profile finish cleanly before the new profile's prompt and tools take effect.
- **Cross-Pod `SUSPEND` HITL compatible**: If a specialist triggers a suspended approval, `SessionProjector` restores the exact `activeProfileId` on whichever Pod resumes the approval.
- **Observability & AG-UI**: Emits `AgentEvent.AgentHandoff` → AG-UI `openhusky:agent_handoff`, updates OTel `gen_ai.agent.name` dynamically, and increments the `openhusky.agent.handoffs` counter.

```java
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;

AgentProfile triage = AgentProfile.builder("triage")
        .displayName("Frontline Triage")
        .description("Classifies inquiries and transfers to billing or technical specialists.")
        .systemPrompt("Classify the inquiry and call transfer_to_billing or transfer_to_technical.")
        .tool(checkAccountTierTool())
        .handoffTargets("billing", "technical")
        .build();

AgentProfile billing = AgentProfile.builder("billing")
        .displayName("Billing Specialist")
        .description("Investigates invoices, duplicate charges, and credits.")
        .systemPrompt("Inspect invoices using lookup_invoice and resolve billing issues.")
        .tool(lookupInvoiceTool())
        .handoffTarget("triage")
        .sticky(true)
        .build();

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .profiles(List.of(triage, billing))
        .defaultProfileId("triage")
        .maxHandoffsPerRun(4)
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow("transfer_to_billing", "transfer_to_triage", "check_account_tier", "lookup_invoice")
                .build())
        .build();
```

## 2. Deterministic Orchestration (`openhusky-flow`)

When business compliance requires a guaranteed execution order — or when you need zero-token Java preprocessing, deterministic fan-out/join, conditional routing, and bounded critique loops — compose `AgentRuntime` nodes with `extensions/openhusky-flow` (zero third-party dependencies):

- `Flows.sequential(...)` — Runs steps in strict order; immediately short-circuits on `SUSPENDED_WAITING_APPROVAL`, `ABORTED`, or `FAILED`.
- `Flows.parallel(...)` — Fans out on `HuskyExecutors` Virtual Threads with **mandatory isolated child sessions** (`<=128` chars), `FailurePolicy.FAIL_FAST` or `COLLECT_ALL`, and compile/build-time guardrails against sibling `outputKey` collisions.
- `Flows.route(...)` — Deterministic or LLM-classifier routing with fail-closed fallback handling.
- `Flows.loop(...)` / `Flows.whileLoop(...)` — Bounded iteration loops (`maxIterations >= 1`) for draft → critique → revise workflows.
- `Flows.step(...)` — Pure Java functions writing directly to the `FlowContext` blackboard (0 LLM tokens).
- `FlowObserver` — Emits `FlowStarted`, `NodeStarted`, `NodeFinished`, and `FlowFinished` lifecycle callbacks for tracing and metrics.

See the dedicated [Deterministic Flow Orchestration (`/integrations/flow`)](/integrations/flow) guide for the full API and `SUSPENDED_WAITING_APPROVAL` resume mechanics.

## 3. Structured Task Planning (`PlanToolkit`)

Long-horizon agents stay far more reliable when they maintain an explicit, inspectable task plan. `PlanToolkit` registers a single `update_plan` tool that writes validated `PlanSnapshot` / `PlanStep` state into the `"plan"` session namespace (`StatePatchEntry`):

```java
import dev.openhusky.core.plan.PlanToolkit;

AgentRuntime runtime = AgentRuntime.builder()
        .llmClient(client)
        .model(model)
        .systemPrompt("You are an enterprise cloud ops assistant.\n" + PlanToolkit.guidance())
        .tools(PlanToolkit.tools())
        .permissionPolicy(PermissionPolicy.failClosed()
                .allow(PlanToolkit.TOOL_UPDATE_PLAN)
                .build())
        .build();
```

Every `update_plan` call automatically emits `AgentEvent.StateDelta("plan", ...)` — rendered live as AG-UI `STATE_DELTA` JSON Patch events and visualized natively in `OpenHuskyDevUi`.

## 4. Subagents & Agent2Agent (A2A)

- Use **`SubagentTool`** (covered in [Sessions & Live Control](/guide/sessions-and-control)) when an agent dynamically decides to delegate sub-tasks inside the same JVM/cluster with optional background promotion (`wait_seconds`).
- Use **`openhusky-a2a`** (covered in [Agent2Agent Protocol](/integrations/a2a)) when calling remote agents over HTTP JSON-RPC 2.0 + SSE with `AgentCard` discovery.

## Next Steps

- [Deterministic Flow Orchestration](/integrations/flow) — Deep dive into `Flows.*`, child session isolation, and HITL suspension passthrough.
- [Agent2Agent Protocol (A2A)](/integrations/a2a) — Connect remote A2A services as tools or publish OpenHusky runtimes as A2A servers.
- [Production Recipes](/manual/recipes) — Copy complete Handoff + Cross-Pod HITL and Parallel Research/Critique Flow recipes.
